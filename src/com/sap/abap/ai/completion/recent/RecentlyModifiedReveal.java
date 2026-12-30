package com.sap.abap.ai.completion.recent;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.ILog;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.Status;
import org.eclipse.jface.viewers.ILabelProvider;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Tree;
import org.eclipse.swt.widgets.TreeItem;
import org.eclipse.ui.navigator.CommonNavigator;
import org.eclipse.ui.navigator.CommonViewer;

import com.sap.abap.ai.completion.Activator;
import com.sap.abap.ai.completion.preferences.AIConfiguration;
import com.sap.abap.ai.completion.logging.PluginLog;

/**
 * 在 Project Explorer 树中定位 "Recently Modified" 下的对象节点。
 *
 * <p>CNF 的 LinkHelper 只能返回元素对象，而 "Recently Modified" 下的 ADT 节点
 * 每次 getChildren 都是新实例（没有按键值相等的 equals），直接把新实例交给
 * viewer 无法定位；因此这里按树上已生成的 {@link TreeItem} 逐个匹配名称/类型，
 * 再设置选择并滚动到该节点（与 ADT 自带 TreeExpanderJob 的
 * "展开 → 查找 → 选中" 思路一致）。</p>
 */
final class RecentlyModifiedReveal {

    private static final int MAX_ATTEMPTS = 20;

    private static final int RETRY_DELAY_MS = 150;

    private static final ILog LOG = PluginLog.getLog();

    private RecentlyModifiedReveal() {
    }

    /** 在 UI 线程异步执行定位（树展开可能跨多个 UI 事件，需要重试）。 */
    static void schedule(final IProject project, final String name, final String type) {
        if (project == null || name == null) return;
        // 未登录时 Recently Modified 节点本身不显示（见
        // RecentlyModifiedContentProvider#getChildren），定位必然失败，
        // 因此直接跳过，避免刷出 "could not reveal ..." 日志。
        if (!AdtNodeFactory.isProjectLoggedOn(project)) {
            return;
        }
        try {
            final Display display = Display.getDefault();
            if (display == null || display.isDisposed()) return;
            display.asyncExec(new Runnable() {
                @Override
                public void run() {
                    attempt(project, name, type, 0);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static void attempt(final IProject project, final String name,
            final String type, final int attemptNo) {
        boolean done = false;
        try {
            done = reveal(project, name, type, attemptNo);
        } catch (Throwable t) {
            logDebug("reveal failed: " + t);
        }
        if (done) return;
        if (attemptNo + 1 >= MAX_ATTEMPTS) {
            logInfo("could not reveal " + name + " (" + type
                    + ") under Recently Modified of " + project.getName());
            return;
        }
        try {
            final Display display = Display.getDefault();
            if (display == null || display.isDisposed()) return;
            display.timerExec(RETRY_DELAY_MS, new Runnable() {
                @Override
                public void run() {
                    attempt(project, name, type, attemptNo + 1);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /**
     * 展开 项目 → Recently Modified → 对象，并选中对象节点。
     *
     * @return true 表示已定位完成（或无需定位），false 表示需要重试
     */
    private static boolean reveal(IProject project, String name, String type, int attemptNo) {
        CommonNavigator navigator = NavigatorUtil.findProjectExplorerNavigator();
        if (navigator == null) return true;
        NavigatorUtil.ensureExtensionActive(navigator);

        CommonViewer viewer = navigator.getCommonViewer();
        if (viewer == null) return true;
        Tree tree = viewer.getTree();
        if (tree == null || tree.isDisposed()) return true;

        // 1. 项目节点
        TreeItem projectItem = findItem(tree.getItems(), project);
        if (projectItem == null) {
            // 项目节点尚未创建：先把顶层（项目）展开一层
            viewer.expandToLevel(1);
            projectItem = findItem(tree.getItems(), project);
            if (projectItem == null) return true; // 项目未显示在 Project Explorer 中
        }
        if (!projectItem.getExpanded()) {
            viewer.setExpandedState(projectItem.getData(), true);
            projectItem = findItem(tree.getItems(), project);
            if (projectItem == null) return false;
        }

        // 2. Recently Modified 根节点
        TreeItem rootItem = findRootItem(projectItem);
        if (rootItem == null) {
            // 节点可能在本次保存/添加前被缓存为"无子节点"，刷新项目让其重新计算
            // （内容提供器构造 ADT 节点会访问后端，仅前几次重试刷新）
            if (attemptNo < 3) viewer.refresh(project);
            return false;
        }

        // 3. 展开 Recently Modified（子节点由本插件的内容提供器同步构造）
        if (!rootItem.getExpanded()) {
            Object rootData = rootItem.getData();
            viewer.setExpandedState(rootData, true);
            // 展开后 TreeItem 可能被重建，按数据重新取一次
            projectItem = findItem(tree.getItems(), project);
            rootItem = projectItem == null ? null : findRootItem(projectItem);
            if (rootItem == null) return false;
        }

        // 4. 对象节点（展开可能是异步的，未找到时先刷新一次再轮询）
        TreeItem objectItem = findObjectItem(viewer, rootItem, name, type);
        if (objectItem == null) {
            if (attemptNo < 2) {
                Object rootData = rootItem.getData();
                viewer.refresh(rootData);
                viewer.setExpandedState(rootData, true);
            }
            return false;
        }

        // 已经选中时不重复设置，避免 "Link with Editor" 的选中 → 打开编辑器 →
        // 再次定位 的循环。
        TreeItem[] current = tree.getSelection();
        if (current.length != 1 || current[0] != objectItem) {
            tree.setSelection(objectItem);
        }
        tree.showItem(objectItem);
        logDebug("revealed " + name + " (" + type + ") under Recently Modified of "
                + project.getName());
        return true;
    }

    private static TreeItem findItem(TreeItem[] items, Object data) {
        if (items == null || data == null) return null;
        for (TreeItem item : items) {
            if (data.equals(item.getData())) return item;
        }
        return null;
    }

    private static TreeItem findRootItem(TreeItem projectItem) {
        for (TreeItem item : projectItem.getItems()) {
            if (item.getData() instanceof RecentlyModifiedRoot) return item;
        }
        return null;
    }

    private static TreeItem findObjectItem(CommonViewer viewer, TreeItem rootItem,
            String name, String type) {
        TreeItem nameOnlyMatch = null;
        for (TreeItem item : rootItem.getItems()) {
            Object data = item.getData();
            if (!nameMatches(viewer, data, name)) continue;
            if (typeMatches(data, type)) return item;
            if (nameOnlyMatch == null) nameOnlyMatch = item;
        }
        // 同名但 type 不同（如 CLAS/OC ↔ CLAS/I）时仍定位到该对象
        return nameOnlyMatch;
    }

    private static boolean nameMatches(CommonViewer viewer, Object data, String name) {
        if (data == null || name == null) return false;
        if (data instanceof IFile) {
            String fileName = ((IFile) data).getName();
            return fileName.equalsIgnoreCase(name)
                    || fileName.toLowerCase().startsWith(name.toLowerCase() + ".");
        }
        String nodeName = nodeName(data);
        if (nodeName != null && nodeName.equalsIgnoreCase(name)) return true;
        // 兜底：ADT 节点不一定暴露 technicalName，改用 viewer 的显示文本
        try {
            String text = ((ILabelProvider) viewer.getLabelProvider()).getText(data);
            if (text != null) {
                String trimmed = text.trim();
                return trimmed.equalsIgnoreCase(name)
                        || trimmed.toUpperCase().startsWith(name.toUpperCase() + " ");
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static String nodeName(Object data) {
        String name = invokeString(data, "getTechnicalName");
        if (name == null) name = invokeString(data, "getName");
        if (name == null) {
            Object value = invoke(data, "getValue");
            if (value != null) {
                name = invokeString(value, "getTechnicalName");
                if (name == null) name = invokeString(value, "getName");
            }
        }
        if (name == null) name = invokeString(data, "getDisplayName");
        return name;
    }

    private static boolean typeMatches(Object data, String type) {
        if (type == null || data instanceof IFile) return true;
        String nodeType = invokeString(data, "getType");
        if (nodeType == null) {
            Object value = invoke(data, "getValue");
            if (value != null) {
                nodeType = invokeString(value, "getType");
                if (nodeType == null) nodeType = invokeString(value, "getObjectType");
            }
        }
        return nodeType == null || nodeType.equalsIgnoreCase(type);
    }

    private static String invokeString(Object obj, String method) {
        Object value = invoke(obj, method);
        return value == null ? null : value.toString();
    }

    private static Object invoke(Object obj, String method) {
        if (obj == null) return null;
        try {
            return obj.getClass().getMethod(method).invoke(obj);
        } catch (Throwable t) {
            return null;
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
