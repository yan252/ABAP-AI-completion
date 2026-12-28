package com.sap.abap.ai.completion.recent;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.ILog;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.Status;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.viewers.IOpenListener;
import org.eclipse.jface.viewers.IStructuredSelection;
import org.eclipse.jface.viewers.OpenEvent;
import org.eclipse.jface.viewers.Viewer;
import org.eclipse.swt.widgets.Display;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.texteditor.ITextEditor;

import com.sap.abap.ai.completion.Activator;
import com.sap.abap.ai.completion.codesearch.CodeSearchContext;
import com.sap.abap.ai.completion.preferences.AIConfiguration;
import com.sap.abap.ai.completion.logging.PluginLog;

/**
 * "最近修改" 下 INCLUDE 程序子节点的打开守卫。
 *
 * <p>ADT 的 Repository 树对 INCLUDE（PROG/I）展开后的 FORM 子节点，
 * 双击时会按主程序（PROG/P）的路径去打开 {@code programs/programs/<include>}，
 * 后端返回 404（"Resource PROGRAM ... does not exist."），编辑器无法打开。
 * 主程序（PROG/P）本身没有这个问题。</p>
 *
 * <p>本类在宿主 Project Explorer 的 open 监听链上接管这类节点：
 * 双击位于 INCLUDE 之下的对象时，改为用 INCLUDE 自身的 PROG/I URI 打开
 * INCLUDE 编辑器，并在打开后选中该 FORM 子例程。</p>
 *
 * <p>ADT 的打开动作由 {@code OpenAndLinkWithEditorHelper} 注册为
 * {@link IOpenListener}，本身没有"取消"机制，因此这里把宿主 viewer 的
 * open 监听列表替换为本守卫：非本插件处理的节点原样转交原监听器，
 * 行为与 ADT 原生完全一致。</p>
 */
public final class RecentlyModifiedOpenGuard {

    private static final ILog LOG = PluginLog.getLog();

    /** 向上查找 INCLUDE 祖先的最大层数（include → 子例程目录 → FORM）。 */
    private static final int MAX_DEPTH = 16;

    /** ADT 新建编辑器的重试次数与间隔（首次打开时编辑器初始化需要时间）。 */
    private static final int REVEAL_RETRY = 12;
    private static final int REVEAL_RETRY_MS = 500;

    private static final String BUNDLE_TOOLS_CORE_UI = "com.sap.adt.tools.core.ui";
    private static final String CLS_NAVIGATION_FACTORY =
            "com.sap.adt.tools.core.ui.navigation.AdtNavigationServiceFactory";
    private static final String INCLUDE_URI_PREFIX = "/sap/bc/adt/programs/includes/";
    /** 子例程定义行：FORM <name>。 */
    private static final Pattern FORM_PATTERN =
            Pattern.compile("(?im)^[ \\t]*FORM[ \\t]+([^\\s.]+)");

    /** 已安装守卫的 viewer（视图重建后需要重新安装）。 */
    private static final Map<Viewer, Guard> GUARDS = new WeakHashMap<>();

    private RecentlyModifiedOpenGuard() {
    }

    /**
     * 给宿主 viewer 安装打开守卫（重复调用无副作用）。
     *
     * <p>除了安装自身监听器，还会把随后新注册的 ADT open 监听器收编为
     * 委托对象，保证本守卫始终排在打开链的最前面。</p>
     */
    public static synchronized void install(Viewer viewer) {
        if (viewer == null) {
            return;
        }
        Guard guard = GUARDS.get(viewer);
        if (guard == null) {
            guard = new Guard();
            GUARDS.put(viewer, guard);
        }
        guard.sync(viewer);
    }

    /** 打开链守卫：先尝试本插件处理，其余原样转交 ADT 的原监听器。 */
    private static final class Guard implements IOpenListener {

        private final List<IOpenListener> delegates = new ArrayList<>();

        @Override
        public void open(OpenEvent event) {
            if (openIncludeChild(event)) {
                return;
            }
            for (IOpenListener delegate : new ArrayList<>(delegates)) {
                try {
                    delegate.open(event);
                } catch (Throwable t) {
                    log("delegate open failed: " + t);
                }
            }
        }

        /** 把自己放进 viewer 的 open 监听列表，并把其它监听器收为委托。 */
        synchronized void sync(Viewer viewer) {
            try {
                Object list = readField(viewer, "openListeners");
                if (list == null) {
                    return;
                }
                Object[] current = (Object[]) list.getClass().getMethod("getListeners")
                        .invoke(list);
                Method add = list.getClass().getMethod("add", Object.class);
                Method remove = list.getClass().getMethod("remove", Object.class);
                boolean present = false;
                for (Object listener : current) {
                    if (listener instanceof Guard) {
                        present = true;
                    }
                }
                if (!present) {
                    add.invoke(list, this);
                }
                for (Object listener : current) {
                    if (listener == this) {
                        continue;
                    }
                    remove.invoke(list, listener);
                    if (listener instanceof IOpenListener) {
                        delegates.add((IOpenListener) listener);
                    }
                }
            } catch (Throwable t) {
                logDebug("sync open listeners failed: " + t);
            }
        }
    }

    // ==================== 打开 INCLUDE 下的子节点 ====================

    /**
     * 若选中节点位于 INCLUDE（PROG/I）之下，则打开该 INCLUDE 并定位到该节点。
     *
     * @return true 表示已由本插件处理（不再交给 ADT，避免 404 报错）
     */
    private static boolean openIncludeChild(OpenEvent event) {
        try {
            Object element = firstElement(event);
            if (element == null || !RecentlyModifiedNodeTester.isUnderRecentlyModifiedRoot(element)) {
                return false;
            }
            NodeInfo self = nodeInfo(element);
            if (self == null) {
                // 子例程目录等容器节点：保持原生展开行为
                return false;
            }
            if (self.type.toUpperCase(Locale.ROOT).startsWith("PROG/I")) {
                // INCLUDE 节点本身：ADT 原生打开是正确的（programs/includes）
                return false;
            }
            NodeInfo include = findIncludeAncestor(element);
            if (include == null || include.project == null) {
                return false;
            }
            log("opening " + self.name + " in include " + include.name
                    + " of project " + include.project.getName());
            IEditorPart part = openInclude(include.project, include.name);
            if (part == null) {
                log("could not open include " + include.name + " for " + self.name);
                return true;
            }
            revealSubroutine(part, self.name, 0);
            return true;
        } catch (Throwable t) {
            log("openIncludeChild failed: " + t);
            return false;
        }
    }

    private static Object firstElement(OpenEvent event) {
        if (event == null || !(event.getSelection() instanceof IStructuredSelection)) {
            return null;
        }
        IStructuredSelection selection = (IStructuredSelection) event.getSelection();
        return selection.isEmpty() ? null : selection.getFirstElement();
    }

    /** 沿父链找到最近的 INCLUDE（PROG/I）节点。 */
    private static NodeInfo findIncludeAncestor(Object element) {
        Object parent = parentOf(element);
        for (int depth = 0; parent != null && depth < MAX_DEPTH; depth++) {
            if (parent instanceof RecentlyModifiedRoot) {
                return null;
            }
            NodeInfo info = nodeInfo(parent);
            if (info != null && info.type.toUpperCase(Locale.ROOT).startsWith("PROG/I")) {
                return info;
            }
            parent = parentOf(parent);
        }
        return null;
    }

    /** ADT 树节点的名称 / 类型 / 所属项目。 */
    private static final class NodeInfo {
        final String name;
        final String type;
        final IProject project;

        NodeInfo(String name, String type, IProject project) {
            this.name = name;
            this.type = type;
            this.project = project;
        }
    }

    private static NodeInfo nodeInfo(Object node) {
        try {
            Object value = node.getClass().getMethod("getValue").invoke(node);
            if (value == null) {
                return null;
            }
            Object nameObj = value.getClass().getMethod("getName").invoke(value);
            Object typeObj = value.getClass().getMethod("getType").invoke(value);
            String name = nameObj instanceof String ? ((String) nameObj).trim() : "";
            String type = typeObj instanceof String ? ((String) typeObj).trim() : "";
            if (name.isEmpty() || type.isEmpty()) {
                return null;
            }
            IProject project = null;
            try {
                Object projectObj = node.getClass().getMethod("getProject").invoke(node);
                if (projectObj instanceof IProject) {
                    project = (IProject) projectObj;
                }
            } catch (Throwable ignored) {
                // 项目无法取得时由调用方退回原生行为
            }
            return new NodeInfo(name, type, project);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object parentOf(Object node) {
        try {
            return node.getClass().getMethod("getParent").invoke(node);
        } catch (Throwable t) {
            return null;
        }
    }

    // ==================== 用 INCLUDE 自身 URI 打开 ====================

    /** 通过 ADT 导航服务打开 INCLUDE 编辑器，返回打开的编辑器。 */
    private static IEditorPart openInclude(IProject project, String includeName) {
        try {
            Class<?> factoryClass = loadClass(BUNDLE_TOOLS_CORE_UI, CLS_NAVIGATION_FACTORY);
            if (factoryClass == null) {
                logDebug("ADT navigation factory not available");
                return null;
            }
            Object service = factoryClass.getMethod("createNavigationService").invoke(null);
            if (service == null) {
                return null;
            }
            Method navigate = findNavigateMethod(service.getClass());
            if (navigate == null) {
                logDebug("ADT navigation method not found");
                return null;
            }
            String uri = INCLUDE_URI_PREFIX
                    + includeName.toLowerCase(Locale.ROOT).replace("/", "%2F");
            IEditorPart part = navigate(service, navigate, project, includeName, "PROG/I", uri);
            if (part == null) {
                part = navigate(service, navigate, project, includeName, "PROG/I",
                        uri + "/source/main");
            }
            return part;
        } catch (Throwable t) {
            log("openInclude failed for " + includeName + ": " + t);
            return null;
        }
    }

    private static Method findNavigateMethod(Class<?> serviceClass) {
        for (Method method : serviceClass.getMethods()) {
            if ("navigate".equals(method.getName()) && method.getParameterCount() == 3
                    && IProject.class.equals(method.getParameterTypes()[0])) {
                return method;
            }
        }
        return null;
    }

    private static IEditorPart navigate(Object service, Method navigate, IProject project,
            String name, String type, String uri) {
        try {
            Class<?> refClass = navigate.getParameterTypes()[1];
            Class<?> coreFactoryClass = Class.forName(
                    "com.sap.adt.tools.core.model.adtcore.IAdtCoreFactory", true,
                    refClass.getClassLoader());
            Object factory = coreFactoryClass.getField("eINSTANCE").get(null);
            Object reference = coreFactoryClass.getMethod("createAdtObjectReference")
                    .invoke(factory);
            refClass.getMethod("setName", String.class).invoke(reference, name);
            refClass.getMethod("setType", String.class).invoke(reference, type);
            refClass.getMethod("setUri", String.class).invoke(reference, uri);
            Object result = navigate.invoke(service, project, reference, Boolean.FALSE);
            return result instanceof IEditorPart ? (IEditorPart) result : null;
        } catch (Throwable t) {
            logDebug("navigate failed for " + name + " (" + type + ", " + uri + "): " + t);
            return null;
        }
    }

    // ==================== 打开后定位到 FORM ====================

    /**
     * 在打开的 INCLUDE 编辑器中选中 {@code FORM <formName>} 行。
     *
     * <p>新打开的 ADT 编辑器需要时间初始化文档，因此按固定间隔重试；
     * 找不到该 FORM（例如定义在别的 INCLUDE 里）时保持编辑器原状。</p>
     */
    private static void revealSubroutine(final IEditorPart part, final String formName,
            final int attempt) {
        Display display = Display.getDefault();
        if (display == null || display.isDisposed()) {
            return;
        }
        Runnable reveal = () -> {
            try {
                if (part.getSite() == null || part.getSite().getShell() == null
                        || part.getSite().getShell().isDisposed()) {
                    return;
                }
                IWorkbenchPage page = part.getSite().getPage();
                if (page != null) {
                    page.activate(part);
                }
                ITextEditor editor = CodeSearchContext.textEditorOf(part);
                IDocument document = documentOf(editor);
                if (document == null || document.getLength() == 0) {
                    if (attempt < REVEAL_RETRY) {
                        timerExec(display, REVEAL_RETRY_MS,
                                () -> revealSubroutine(part, formName, attempt + 1));
                    }
                    return;
                }
                int[] range = findForm(document, formName);
                if (range == null) {
                    log("FORM " + formName + " not found in opened include");
                    return;
                }
                editor.selectAndReveal(range[0], range[1]);
                part.setFocus();
                log("revealed FORM " + formName + " at offset " + range[0]);
            } catch (Throwable t) {
                log("revealSubroutine failed: " + t);
            }
        };
        if (display.getThread() == Thread.currentThread()) {
            reveal.run();
        } else {
            display.asyncExec(reveal);
        }
    }

    private static void timerExec(Display display, int delay, Runnable runnable) {
        try {
            display.timerExec(delay, runnable);
        } catch (Throwable ignored) {
            // display 已销毁时不再重试
        }
    }

    private static IDocument documentOf(ITextEditor editor) {
        if (editor == null) {
            return null;
        }
        try {
            return editor.getDocumentProvider().getDocument(editor.getEditorInput());
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 定位 {@code FORM <formName>} 定义行。
     *
     * @return {offset, length}（选中 FORM 名称）；未找到返回 null
     */
    private static int[] findForm(IDocument document, String formName) {
        try {
            Matcher matcher = FORM_PATTERN.matcher(document.get());
            while (matcher.find()) {
                if (formName.equalsIgnoreCase(matcher.group(1))) {
                    return new int[] { matcher.start(1), matcher.end(1) - matcher.start(1) };
                }
            }
        } catch (Throwable t) {
            logDebug("findForm failed: " + t);
        }
        return null;
    }

    // ==================== 工具方法 ====================

    private static Object readField(Object target, String fieldName) {
        Class<?> current = target.getClass();
        while (current != null && current != Object.class) {
            try {
                java.lang.reflect.Field field = current.getDeclaredField(fieldName);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException e) {
                current = current.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static Class<?> loadClass(String bundleId, String className) {
        try {
            org.osgi.framework.Bundle bundle = Platform.getBundle(bundleId);
            return bundle == null ? null : bundle.loadClass(className);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void log(String message) {
        try {
            LOG.log(new Status(IStatus.INFO, Activator.PLUGIN_ID,
                    "[RecentlyModified] " + message));
        } catch (Throwable ignored) {
            // 日志失败不影响主流程
        }
    }

    private static void logDebug(String message) {
        try {
            if (AIConfiguration.isInterfaceLogDebugEnabled()) {
                LOG.log(new Status(IStatus.INFO, Activator.PLUGIN_ID,
                        "[RecentlyModified] " + message));
            }
        } catch (Throwable ignored) {
            // 日志失败不影响主流程
        }
    }
}
