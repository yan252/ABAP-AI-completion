package com.sap.abap.ai.completion.recent;

import java.lang.reflect.Method;
import java.util.List;

import org.eclipse.core.commands.Command;
import org.eclipse.core.commands.ExecutionEvent;
import org.eclipse.core.commands.ExecutionException;
import org.eclipse.core.commands.IExecutionListener;
import org.eclipse.core.commands.NotHandledException;
import org.eclipse.core.runtime.ILog;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.Status;
import org.eclipse.jface.viewers.IStructuredSelection;
import org.eclipse.jface.viewers.StructuredSelection;
import org.eclipse.ui.IEditorInput;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.commands.ICommandService;
import org.eclipse.ui.navigator.CommonNavigator;
import org.eclipse.ui.navigator.ILinkHelper;
import org.osgi.framework.Bundle;

import com.sap.abap.ai.completion.Activator;
import com.sap.abap.ai.completion.preferences.AIConfiguration;
import com.sap.abap.ai.completion.logging.PluginLog;

/**
 * 把 "Show In → Project Explorer" 与 Project Explorer 工具栏的
 * "Link with Editor" 重定向到本插件的 "Recently Modified" 节点。
 *
 * <p>默认（ADT 标准实现）会先在 Favorite Packages 中查找当前编辑器对象，
 * 找不到再到 System Library 中查找。本实现改为：</p>
 * <ol>
 *   <li>在 "Recently Modified" 中查找该对象，找到则直接定位；</li>
 *   <li>只有用户显式触发（Show In / 点击 Link with Editor）且对象不存在时，
 *       才把它加入 "Recently Modified" 并置于最前；</li>
 *   <li>展开 "Recently Modified" 并选中该对象节点。</li>
 * </ol>
 *
 * <p>ADT 的 link helper（{@code com.sap.adt.projectexplorer.ui.GenericLinkHelper}）
 * 在启动时从 CNF 的 LinkHelperManager 注册表中移除，避免它同时返回
 * Favorite Packages 下的节点导致定位冲突；非 ABAP 对象编辑器（如 SAP GUI
 * 编辑器）仍然委托给 ADT 的实现，保持原有行为。</p>
 */
public class RecentlyModifiedLinkHelper implements ILinkHelper {

    private static final ILog LOG = PluginLog.getLog();

    private static final String ADT_BUNDLE = "com.sap.adt.projectexplorer.ui";
    private static final String ADT_LINK_HELPER_CLASS =
            "com.sap.adt.projectexplorer.ui.internal.GenericLinkHelper";
    private static final String ADT_LINK_HELPER_ID =
            "com.sap.adt.projectexplorer.ui.GenericLinkHelper";
    private static final String CNF_BUNDLE = "org.eclipse.ui.navigator";
    private static final String CNF_LINK_HELPER_MANAGER =
            "org.eclipse.ui.internal.navigator.extensions.LinkHelperManager";
    private static final String SHOW_IN_COMMAND_ID = "org.eclipse.ui.navigate.showIn";

    /** Show In 命令执行后，视为"用户显式触发"的时间窗口。 */
    private static final long SHOW_IN_WINDOW_MS = 5000L;

    /** 委托目标（ADT 原 link helper），首次需要时反射创建。 */
    private static volatile ILinkHelper adtDelegate;

    private static volatile boolean adtDelegateResolved;

    /** 最近一次执行 "Show In" 命令的时间戳。 */
    private static volatile long lastShowInAt;

    private static volatile boolean showInListenerInstalled;

    // ==================== ILinkHelper ====================

    @Override
    public IStructuredSelection findSelection(IEditorInput input) {
        if (input == null) return StructuredSelection.EMPTY;
        installShowInListener();
        // SAP GUI 编辑器（例如在 ABAP 源码中双击 TABLES: LIKP 打开的表/对象）
        // 不参与自动联动定位，否则 Project Explorer 会跳到 SYSTEM LIBRARY 下的
        // 同名对象。与 F8 运行的处理保持一致：只有用户显式触发（Show In 命令，
        // 或 Project Explorer 处于激活状态时点击工具栏的 Link with Editor）
        // 才交给 ADT 原生实现对 SAP GUI 编辑器定位。
        if (isSapGuiEditorInput(input)
                && !isExplicitRequest(NavigatorUtil.findProjectExplorerNavigator())) {
            logDebug("findSelection skipped for SAP GUI editor input "
                    + input.getClass().getName());
            return StructuredSelection.EMPTY;
        }
        if (!isEnabled()) return delegateFindSelection(input);

        // Project Explorer 未打开时不做任何处理（避免无谓地向 Recently Modified 写入）
        CommonNavigator navigator = NavigatorUtil.findProjectExplorerNavigator();
        if (navigator == null) return StructuredSelection.EMPTY;

        try {
            IEditorPart editor = findEditor(input);
            AdtObjectResolver.AdtObjectInfo info = editor == null
                    ? null : AdtObjectResolver.getAdtObject(editor);
            if (info == null || info.project == null) {
                // 非 ABAP 对象编辑器：保持 ADT 原有定位行为
                return delegateFindSelection(input);
            }

            String projectName = info.project.getName();
            RecentlyModifiedStore store = RecentlyModifiedStore.getInstance();
            boolean exists = store.contains(projectName, info.name, info.type)
                    || store.containsName(projectName, info.name);

            if (!exists) {
                // 仅在用户显式触发（Show In / 点击 Link with Editor 按钮）时新增；
                // 切换编辑器导致的自动 link 只定位已存在的条目，不写入新条目。
                if (!isExplicitRequest(navigator)) {
                    return StructuredSelection.EMPTY;
                }
                store.add(info.project, info.name, info.type, info.filePath,
                        AdtNodeFactory.resolveRecordUri(info.project, info.filePath,
                                info.uri, info.name),
                        AdtNodeFactory.readDescriptionFromMetadata(info.filePath),
                        AdtNodeFactory.isExpandableType(info.type));
                logInfo("added " + info.name + " (" + info.type + ") to Recently Modified of "
                        + projectName);
            }

            // 树的展开/选中由异步任务完成：这里只返回一个非空选择，
            // 让 CNF 的 show() 认为定位成功（不触发系统提示音），
            // 实际的对象节点选择由 RecentlyModifiedReveal 完成。
            RecentlyModifiedReveal.schedule(info.project, info.name, info.type);
            return new StructuredSelection(new RecentlyModifiedRoot(info.project));
        } catch (Throwable t) {
            logDebug("findSelection failed: " + t);
            return delegateFindSelection(input);
        }
    }

    @Override
    public void activateEditor(IWorkbenchPage page, IStructuredSelection selection) {
        // CNF 的 "Link with Editor" 只使用 findSelection 方向，反向打开编辑器保持默认行为
    }

    // ==================== Show In 命令监听 ====================

    /**
     * 监听 "Show In" 命令执行，用于区分"用户点了 Show in → Project Explorer"
     * 与"切换编辑器时 Link with Editor 自动定位"。
     *
     * <p>命令执行（含 CommonNavigator.show → link helper → findSelection）在
     * preExecute/postExecute 之间同步完成，因此时间戳在 findSelection 内有效。</p>
     */
    public static void installShowInListener() {
        if (showInListenerInstalled) return;
        synchronized (RecentlyModifiedLinkHelper.class) {
            if (showInListenerInstalled) return;
            try {
                ICommandService service = PlatformUI.getWorkbench()
                        .getService(ICommandService.class);
                if (service == null) return;
                Command command = service.getCommand(SHOW_IN_COMMAND_ID);
                if (command == null) return;
                command.addExecutionListener(new IExecutionListener() {
                    @Override
                    public void preExecute(String commandId, ExecutionEvent event) {
                        lastShowInAt = System.currentTimeMillis();
                    }

                    @Override
                    public void postExecuteSuccess(String commandId, Object result) {
                    }

                    @Override
                    public void postExecuteFailure(String commandId, ExecutionException exception) {
                    }

                    @Override
                    public void notHandled(String commandId, NotHandledException exception) {
                    }
                });
                showInListenerInstalled = true;
                logDebug("show-in execution listener installed");
            } catch (Throwable t) {
                logDebug("installShowInListener failed: " + t);
            }
        }
    }

    /** 是否为用户显式请求（Show In 命令刚执行过，或 Project Explorer 处于激活状态）。 */
    private static boolean isExplicitRequest(CommonNavigator navigator) {
        try {
            if (navigator.getViewSite() != null) {
                IWorkbenchPage page = navigator.getViewSite().getPage();
                if (page != null && page.getActivePart() == navigator) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        long last = lastShowInAt;
        return last > 0 && System.currentTimeMillis() - last < SHOW_IN_WINDOW_MS;
    }

    // ==================== 启动时移除 ADT 的 link helper ====================

    /**
     * 从 CNF 的 LinkHelperManager 中移除 ADT 的 GenericLinkHelper 描述符，
     * 使 Project Explorer 只使用本插件的 link helper（否则两者会合并返回两个
     * 选择：Favorite Packages 下的节点 + Recently Modified 下的节点）。
     *
     * <p>在 {@link Activator#start} 中调用（早于任何视图恢复与定位操作）。</p>
     */
    public static void disableAdtProjectExplorerLinkHelper() {
        try {
            Bundle bundle = Platform.getBundle(CNF_BUNDLE);
            if (bundle == null) {
                logDebug("disableAdtLinkHelper: bundle " + CNF_BUNDLE + " not found");
                return;
            }
            Class<?> managerClass = bundle.loadClass(CNF_LINK_HELPER_MANAGER);
            Object manager = managerClass.getMethod("getInstance").invoke(null);
            Method getDescriptors = managerClass.getDeclaredMethod("getDescriptors");
            getDescriptors.setAccessible(true);
            Object value = getDescriptors.invoke(manager);
            if (!(value instanceof List)) return;

            @SuppressWarnings("unchecked")
            List<Object> descriptors = (List<Object>) value;
            boolean removed = descriptors.removeIf(descriptor ->
                    ADT_LINK_HELPER_ID.equals(idOf(descriptor)));
            logInfo("disableAdtProjectExplorerLinkHelper: removed=" + removed
                    + ", remainingLinkHelpers=" + descriptors.size());
        } catch (Throwable t) {
            // 移除失败时 ADT 的定位仍会执行，本插件的异步定位任务会覆盖它的结果
            logInfo("disableAdtProjectExplorerLinkHelper failed: " + t);
        }
    }

    private static String idOf(Object descriptor) {
        try {
            return (String) descriptor.getClass().getMethod("getId").invoke(descriptor);
        } catch (Throwable t) {
            return null;
        }
    }

    // ==================== 内部实现 ====================

    private static boolean isEnabled() {
        try {
            return AIConfiguration.isPluginEnabled()
                    && AIConfiguration.isRecentlyModifiedOnSaveEnabled();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 输入是否对应 ADT 嵌入式 SAP GUI 编辑器（{@code com.sap.adt.sapgui.*}）。 */
    private static boolean isSapGuiEditorInput(IEditorInput input) {
        IEditorPart editor = findEditor(input);
        if (editor != null && isSapGuiEditor(editor)) {
            return true;
        }
        // 编辑器实例可能尚未注册到页面，退而按输入实现的包名判断
        for (Class<?> type = input.getClass(); type != null; type = type.getSuperclass()) {
            if (type.getName().startsWith("com.sap.adt.sapgui.")) {
                return true;
            }
        }
        return false;
    }

    /** 是否 ADT 嵌入式 SAP GUI 编辑器。 */
    private static boolean isSapGuiEditor(IEditorPart editor) {
        for (Class<?> type = editor.getClass(); type != null; type = type.getSuperclass()) {
            if (type.getName().startsWith("com.sap.adt.sapgui.")) {
                return true;
            }
        }
        return false;
    }

    private static IEditorPart findEditor(IEditorInput input) {
        IWorkbenchPage page = null;
        try {
            CommonNavigator navigator = NavigatorUtil.findProjectExplorerNavigator();
            if (navigator != null && navigator.getViewSite() != null) {
                page = navigator.getViewSite().getPage();
            }
        } catch (Throwable ignored) {
        }
        if (page == null) {
            try {
                page = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage();
            } catch (Throwable ignored) {
            }
        }
        if (page == null) return null;
        try {
            return page.findEditor(input);
        } catch (Throwable t) {
            return null;
        }
    }

    private static IStructuredSelection delegateFindSelection(IEditorInput input) {
        try {
            ILinkHelper delegate = getAdtDelegate();
            if (delegate != null) {
                IStructuredSelection selection = delegate.findSelection(input);
                if (selection != null) return selection;
            }
        } catch (Throwable t) {
            logDebug("delegate findSelection failed: " + t);
        }
        return StructuredSelection.EMPTY;
    }

    private static ILinkHelper getAdtDelegate() {
        if (adtDelegateResolved) return adtDelegate;
        synchronized (RecentlyModifiedLinkHelper.class) {
            if (adtDelegateResolved) return adtDelegate;
            try {
                Bundle bundle = Platform.getBundle(ADT_BUNDLE);
                if (bundle != null) {
                    Class<?> cls = bundle.loadClass(ADT_LINK_HELPER_CLASS);
                    Object instance = cls.getDeclaredConstructor().newInstance();
                    if (instance instanceof ILinkHelper) {
                        adtDelegate = (ILinkHelper) instance;
                    }
                }
            } catch (Throwable t) {
                logDebug("ADT link helper unavailable: " + t);
            }
            adtDelegateResolved = true;
            return adtDelegate;
        }
    }

    private static void logInfo(String msg) {
        try {
            LOG.log(new Status(IStatus.INFO, Activator.PLUGIN_ID,
                    "[RecentlyModified] " + msg));
        } catch (Exception ignored) {
        }
    }

    private static void logDebug(String msg) {
        try {
            if (AIConfiguration.isInterfaceLogDebugEnabled()) {
                LOG.log(new Status(IStatus.INFO, Activator.PLUGIN_ID,
                        "[RecentlyModified] " + msg));
            }
        } catch (Exception ignored) {
        }
    }
}
