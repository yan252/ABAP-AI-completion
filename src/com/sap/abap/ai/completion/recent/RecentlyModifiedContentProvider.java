package com.sap.abap.ai.completion.recent;

import java.util.ArrayList;
import java.util.List;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.ILog;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Path;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.Status;
import org.eclipse.jface.viewers.ITreeContentProvider;
import org.eclipse.jface.viewers.Viewer;

import com.sap.abap.ai.completion.Activator;
import com.sap.abap.ai.completion.preferences.AIConfiguration;
import com.sap.abap.ai.completion.logging.PluginLog;

/**
 * "最近修改" 节点的内容提供器。
 *
 * <p>根节点返回 ADT 能处理的 {@link IFile} 对象数组——ADT 的 semanticfs
 * content provider 会为这些 IFile 提供图标、标签、双击打开和子节点展开
 * （字典结构/类型组/类/事物码等）的原生行为，不需要本插件重新实现。</p>
 */
public class RecentlyModifiedContentProvider implements ITreeContentProvider {

    private static final Object[] EMPTY = new Object[0];

    private static final ILog LOG = PluginLog.getLog();

    private static void logDebug(String msg) {
        try {
            if (AIConfiguration.isInterfaceLogDebugEnabled()) {
                LOG.log(new Status(IStatus.INFO, Activator.PLUGIN_ID,
                        "[RecentlyModified] " + msg));
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public Object[] getElements(Object inputElement) {
        return getChildren(inputElement);
    }

    @Override
    public Object[] getChildren(Object parentElement) {
        if (parentElement instanceof IProject) {
            IProject project = (IProject) parentElement;
            if (!project.isAccessible()) return EMPTY;
            // 未登录的 SAP 项目不显示 Recently Modified：避免构造 ADT 节点时
            // 触发虚拟文件夹搜索服务抛出 "destination is not registered" 错误。
            // 这是正常分支，不写日志，防止 CNF 反复调用时刷屏。
            if (!AdtNodeFactory.isProjectLoggedOn(project)) {
                return EMPTY;
            }
            boolean hasEntries = RecentlyModifiedStore.getInstance()
                    .hasEntries(project.getName());
            logDebug("getChildren(IProject=" + project.getName()
                    + ", hasEntries=" + hasEntries + ")");
            return hasEntries ? new Object[] { new RecentlyModifiedRoot(project) } : EMPTY;
        }
        if (parentElement instanceof RecentlyModifiedRoot) {
            RecentlyModifiedRoot root = (RecentlyModifiedRoot) parentElement;
            return getFilesForProject(root);
        }
        // 诊断：CNF 对 Recently Modified 下的 ADT 对象节点调用 getChildren 时，
        // 记录节点状态，定位展开无内容的断裂环节。
        if (RecentlyModifiedNodeTester.isUnderRecentlyModifiedRoot(parentElement)) {
            logAdtNodeDiagnostics(parentElement);
        }
        // 其他任何父节点（包括 ADT 的虚拟包装对象）一律返回空，避免套娃。
        return EMPTY;
    }

    /**
     * 诊断日志：输出 ADT 对象节点的关键状态，用于定位展开后无下级内容的根因。
     * 前缀 [RecentlyModified] DIAG，便于在 .metadata/.log 中检索。
     */
    private static void logAdtNodeDiagnostics(Object node) {
        try {
            StringBuilder sb = new StringBuilder("DIAG getChildren(ADT node) ");
            sb.append("class=").append(node.getClass().getName());
            // hasChildren
            try {
                Object hc = node.getClass().getMethod("hasChildren").invoke(node);
                sb.append(", node.hasChildren=").append(hc);
            } catch (Throwable t) {
                sb.append(", node.hasChildren=ERR(").append(t.getClass().getSimpleName()).append(")");
            }
            // viewer 字段（protected，在父类 AbapRepositoryAsyncListLoaderBaseNode）
            try {
                Object viewer = readField(node, "viewer");
                sb.append(", viewer=").append(viewer != null ? viewer.getClass().getName() : "null");
            } catch (Throwable t) {
                sb.append(", viewer=?(").append(t.getClass().getSimpleName()).append(")");
            }
            // containedRepositoryObjects / isLoading / loadFailed —— 判断异步作业是否执行过
            try {
                Object cro = readField(node, "containedRepositoryObjects");
                sb.append(", containedRepoObj=").append(cro != null ? cro.getClass().getSimpleName() : "null");
                Object il = readField(node, "isLoading");
                sb.append(", isLoading=").append(il);
                Object lf = readField(node, "loadFailed");
                sb.append(", loadFailed=").append(lf);
            } catch (Throwable t) {
                sb.append(", state=ERR(").append(t.getClass().getSimpleName()).append(")");
            }
            // getValue().getType() / expandable / nodeId / technicalName / objectType
            try {
                Object value = node.getClass().getMethod("getValue").invoke(node);
                if (value != null) {
                    Object type = value.getClass().getMethod("getType").invoke(value);
                    sb.append(", type=").append(type);
                    Object objType = value.getClass().getMethod("getObjectType").invoke(value);
                    sb.append(", objType=").append(objType);
                    Object exp = value.getClass().getMethod("hasChildren").invoke(value);
                    sb.append(", repoObj.hasChildren=").append(exp);
                    Object pn = value.getClass().getMethod("getParentName").invoke(value);
                    sb.append(", parentName=").append(pn);
                    Object tn = value.getClass().getMethod("getTechnicalName").invoke(value);
                    sb.append(", techName=").append(tn);
                    Object nid = value.getClass().getMethod("getNodeId").invoke(value);
                    sb.append(", nodeId=").append(nid);
                    Object un = value.getClass().getMethod("getUserName").invoke(value);
                    sb.append(", userName=").append(un);
                }
            } catch (Throwable t) {
                sb.append(", value=ERR(").append(t.getClass().getSimpleName()).append(")");
            }
            // getRepositoryObjectTree(true) 是否返回 EMPTY
            try {
                Object tree = node.getClass().getMethod("getRepositoryObjectTree", boolean.class)
                        .invoke(node, true);
                if (tree != null) {
                    Object types = tree.getClass().getMethod("getObjectTypes").invoke(tree);
                    int size = types instanceof java.util.Collection
                            ? ((java.util.Collection<?>) types).size() : -1;
                    sb.append(", tree.objectTypes.size=").append(size);
                } else {
                    sb.append(", tree=null");
                }
            } catch (Throwable t) {
                sb.append(", tree=ERR(").append(t.getClass().getSimpleName()).append(")");
            }
            logDebug(sb.toString());
        } catch (Throwable ignored) { }
    }

    /** 跨继承链反射读字段。 */
    private static Object readField(Object obj, String fieldName) {
        Class<?> cls = obj.getClass();
        while (cls != null && cls != Object.class) {
            try {
                java.lang.reflect.Field f = cls.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException e) {
                cls = cls.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    /**
     * 返回指定项目下最近修改的 ABAP 对象节点数组。
     *
     * <p>优先构造 ADT 原生的 Repository Object 节点（可双击打开、可展开子节点）；
     * ADT bundle 缺失时回退到返回 IFile（只能双击打开、不能展开）。</p>
     */
    private static Object[] getFilesForProject(RecentlyModifiedRoot root) {
        String projectName = root.getProject().getName();
        List<RecentlyModifiedEntry> entries = RecentlyModifiedStore.getInstance()
                .getEntries(projectName);
        if (entries.isEmpty()) return EMPTY;

        // ADT 原生节点构造需要宿主 TreeViewer（否则展开子节点 NPE）
        Object viewer = NavigatorUtil.findProjectExplorerViewer();
        // 兜底安装菜单守卫：正常情况下 inputChanged 已安装，此处防止漏装。
        if (viewer instanceof Viewer) {
            RecentlyModifiedActionProvider.installMenuGuard((Viewer) viewer);
            RecentlyModifiedOpenGuard.install((Viewer) viewer);
        }

        java.util.ArrayList<Object> nodes = new java.util.ArrayList<>();
        IProject project = ResourcesPlugin.getWorkspace().getRoot()
                .getProject(projectName);
        for (RecentlyModifiedEntry entry : entries) {
            // 路径 1：用记录时保存的信息构造 ADT 原生节点（支持展开/双击），
            // 显示阶段不再访问 SAP。
            Object node = AdtNodeFactory.createObjectNode(
                    viewer, project, root, entry.getName(), entry.getType(),
                    entry.getFilePath(), entry.getUri(),
                    entry.getDescription(), entry.isExpandable());
            if (node != null) {
                nodes.add(node);
                continue;
            }
            // 路径 2（兜底）：返回 IFile —— ADT 缺失时至少双击能打开
            if (entry.getFilePath() != null && !entry.getFilePath().isEmpty()) {
                IFile file = ResourcesPlugin.getWorkspace().getRoot()
                        .getFile(new Path(entry.getFilePath()));
                if (file != null && file.exists()) nodes.add(file);
            }
        }
        logDebug("getChildren(root of " + projectName + ") -> " + nodes.size() + " nodes");
        return nodes.toArray();
    }

    @Override
    public Object getParent(Object element) {
        if (element instanceof IFile) {
            IFile file = (IFile) element;
            if (file.getProject() != null) {
                return new RecentlyModifiedRoot(file.getProject());
            }
        }
        if (element instanceof RecentlyModifiedEntry) {
            String projectName = ((RecentlyModifiedEntry) element).getProjectName();
            IProject project = ResourcesPlugin.getWorkspace().getRoot()
                    .getProject(projectName);
            return project != null && project.exists()
                    ? new RecentlyModifiedRoot(project) : null;
        }
        if (element instanceof RecentlyModifiedRoot) {
            return ((RecentlyModifiedRoot) element).getProject();
        }
        return null;
    }

    @Override
    public boolean hasChildren(Object element) {
        if (element instanceof IProject || element instanceof RecentlyModifiedRoot) {
            return getChildren(element).length > 0;
        }
        // Recently Modified 下的 ADT 对象节点：由本扩展直接回答。CNF 的
        // hasChildren 是 OR 聚合语义，本扩展返回 true 箭头即出现，不依赖
        // ADT 扩展侧（v1.2.13 仅靠构造期设 expandable 实测无效）。
        if (RecentlyModifiedNodeTester.isUnderRecentlyModifiedRoot(element)) {
            return adtNodeHasChildren(element);
        }
        return false;
    }

    /**
     * 回答 Recently Modified 下 ADT 对象节点的 hasChildren。
     *
     * <p>可展开类型（PROG/I 等）直接返回 true，并防御性补设 expandable=true；
     * 其他类型反射调节点自身 hasChildren() 返回真实值；任何异常返回 false。</p>
     */
    private static boolean adtNodeHasChildren(Object node) {
        try {
            Object value = node.getClass().getMethod("getValue").invoke(node);
            if (value != null) {
                Object type = value.getClass().getMethod("getType").invoke(value);
                if (AdtNodeFactory.isExpandableType(type != null ? type.toString() : null)) {
                    try {
                        value.getClass().getMethod("setExpandable", boolean.class)
                                .invoke(value, true);
                    } catch (Throwable ignored) { }
                    return true;
                }
            }
            Object result = node.getClass().getMethod("hasChildren").invoke(node);
            return Boolean.TRUE.equals(result);
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public void dispose() {
    }

    @Override
    public void inputChanged(Viewer viewer, Object oldInput, Object newInput) {
        // 给宿主 Tree 安装 Delete 菜单守卫（置灰 Recently Modified 下的 Delete）。
        // 走这里而不是依赖 actionProvider.fillContextMenu：后者能否被 CNF 调用
        // 取决于对 ADT 子节点的适用性判断，1.2.4 实测对子节点不触发。
        RecentlyModifiedActionProvider.installMenuGuard(viewer);
        // INCLUDE 下的 FORM 子节点双击时 ADT 会按主程序路径打开并报 404，
        // 这里安装打开守卫，改为打开 INCLUDE 并定位到 FORM。
        RecentlyModifiedOpenGuard.install(viewer);
    }
}

