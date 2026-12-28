package com.sap.abap.ai.completion.recent;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.ILog;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.Status;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.navigator.CommonNavigator;
import org.eclipse.ui.navigator.CommonViewer;
import org.eclipse.ui.navigator.INavigatorContentDescriptor;
import org.eclipse.ui.navigator.INavigatorContentService;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.IViewReference;

import com.sap.abap.ai.completion.Activator;
import com.sap.abap.ai.completion.logging.PluginLog;

/**
 * 刷新/定位 Project Explorer 的工具方法。
 */
public final class NavigatorUtil {

    /** 本插件 navigatorContent 扩展 ID。 */
    public static final String RECENTLY_MODIFIED_EXTENSION_ID =
            "com.sap.abap.ai.completion.recentlyModifiedContent";

    private static final ILog LOG = PluginLog.getLog();

    private NavigatorUtil() {
    }

    /**
     * 刷新指定项目在 Project Explorer 中的显示。
     */
    public static void refreshProjectExplorer(IProject project) {
        if (project == null) return;
        try {
            CommonViewer viewer = findProjectExplorerViewer();
            if (viewer != null) {
                viewer.refresh(project);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 找到 Project Explorer 的 {@link CommonViewer}（本身是 TreeViewer）。
     *
     * <p>ADT 原生 Repository Object 节点的构造器需要传入宿主 TreeViewer，
     * 否则展开子节点时 NPE（{@code AbapRepositoryAsyncListLoaderBaseNode.viewer} 为空）。</p>
     */
    public static CommonViewer findProjectExplorerViewer() {
        CommonNavigator navigator = findProjectExplorerNavigator();
        if (navigator == null) return null;
        try {
            return navigator.getCommonViewer();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 找到 Project Explorer 视图（CommonNavigator）。 */
    public static CommonNavigator findProjectExplorerNavigator() {
        try {
            for (IWorkbenchWindow w : PlatformUI.getWorkbench().getWorkbenchWindows()) {
                if (w.getActivePage() == null) continue;
                for (IViewReference ref : w.getActivePage().getViewReferences()) {
                    String id = ref.getId();
                    if (id != null && (id.contains("ProjectExplorer")
                            || id.contains("projectexplorer"))) {
                        Object view = ref.getView(false);
                        if (view instanceof CommonNavigator) {
                            return (CommonNavigator) view;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 确保 CNF 已激活本插件的 "Recently Modified" navigatorContent 扩展。
     *
     * <p>注意：activateExtensions 只需做一次——后续不要再调用，否则会触发
     * CNF 重建整个 content pipeline，导致 ADT 的 Project Explorer 暂时清空
     * 所有连接（重启 Eclipse 才恢复）。</p>
     */
    public static void ensureExtensionActive(CommonNavigator navigator) {
        if (navigator == null) return;
        try {
            INavigatorContentService service = navigator.getNavigatorContentService();
            if (service == null) return;

            if (service.isActive(RECENTLY_MODIFIED_EXTENSION_ID)) {
                return; // 已激活过，不再重复
            }

            INavigatorContentDescriptor[] activated =
                    service.getActivationService().activateExtensions(
                            new String[] { RECENTLY_MODIFIED_EXTENSION_ID }, true);
            // 注意：不调 service.update()——它会重建整个 pipeline，可能影响 ADT
            logInfo("activateExtensions returned " + activated.length
                    + " descriptor(s), isActive now="
                    + service.isActive(RECENTLY_MODIFIED_EXTENSION_ID));
        } catch (Throwable t) {
            logInfo("ensureExtensionActive failed: " + t.getMessage());
        }
    }

    private static void logInfo(String msg) {
        try {
            LOG.log(new Status(IStatus.INFO, Activator.PLUGIN_ID,
                    "[RecentlyModified] " + msg));
        } catch (Exception ignored) {
        }
    }
}
