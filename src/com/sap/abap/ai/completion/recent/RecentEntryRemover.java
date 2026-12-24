package com.sap.abap.ai.completion.recent;

import java.util.LinkedHashSet;
import java.util.Set;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Tree;
import org.eclipse.swt.widgets.TreeItem;
import org.eclipse.ui.navigator.CommonViewer;

/**
 * "移除记录" 的实际执行逻辑：只把选中的条目从 "最近修改" 的本地列表
 * （{@link RecentlyModifiedStore}）中删除，不删除 SAP 服务器上的对象，
 * 也不影响项目树中的真实资源。
 */
public final class RecentEntryRemover {

    /** 父链向上最多查找的层数，防御异常环链。 */
    private static final int MAX_DEPTH = 16;

    private RecentEntryRemover() {
    }

    /** 移除 Project Explorer 中当前选中的 "最近修改" 条目。 */
    public static void removeSelection(Tree tree) {
        if (tree == null || tree.isDisposed()) {
            return;
        }
        TreeItem[] selection = tree.getSelection();
        if (selection == null || selection.length == 0) {
            return;
        }

        Set<IProject> changedProjects = new LinkedHashSet<>();
        for (TreeItem item : selection) {
            Object element = item.getData();
            if (element == null || element instanceof RecentlyModifiedRoot) {
                continue;
            }
            IProject project = projectOf(element);
            String name = objectName(element);
            if (project == null || name == null || name.isEmpty()) {
                continue;
            }
            // 同一项目下按名称去重（add 的去重规则也是按 name），
            // type 传 null 表示不限制类型，避免节点类型串与存储值不完全一致时漏删。
            RecentlyModifiedStore.getInstance().remove(project.getName(), name, null);
            changedProjects.add(project);
        }

        for (IProject project : changedProjects) {
            refreshProjectExplorer(project);
        }
    }

    /** 由元素找到所属项目：沿 getParent() 链找到 "最近修改" 根节点；IFile 用其项目。 */
    private static IProject projectOf(Object element) {
        Object node = element;
        for (int depth = 0; node != null && depth < MAX_DEPTH; depth++) {
            if (node instanceof RecentlyModifiedRoot) {
                return ((RecentlyModifiedRoot) node).getProject();
            }
            if (node instanceof IFile) {
                return ((IFile) node).getProject();
            }
            node = parentOf(node);
        }
        return null;
    }

    private static Object parentOf(Object node) {
        try {
            return node.getClass().getMethod("getParent").invoke(node);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 取节点对应的对象名（与存储时的 name 一致）。
     *
     * <p>ADT 节点通过 getValue() 暴露 IRepositoryObject，其 technicalName/name
     * 即存储的对象名；兜底用节点自身的 getTechnicalName/getName/getDisplayName。
     * IFile 兜底节点则去掉扩展名（如 zabc.asprog → zabc）。</p>
     */
    private static String objectName(Object element) {
        if (element instanceof IFile) {
            String fileName = ((IFile) element).getName();
            int dot = fileName.lastIndexOf('.');
            return dot > 0 ? fileName.substring(0, dot) : fileName;
        }
        Object value = invoke(element, "getValue");
        String name = invokeString(value, "getTechnicalName");
        if (name == null) name = invokeString(value, "getName");
        if (name == null) name = invokeString(element, "getTechnicalName");
        if (name == null) name = invokeString(element, "getName");
        if (name == null) name = invokeString(element, "getDisplayName");
        return name;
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

    /**
     * 在 UI 线程刷新项目节点：条目移除后根节点可能消失（无条目时不显示），
     * 因此刷新项目层而不是根节点。
     */
    private static void refreshProjectExplorer(final IProject project) {
        try {
            Display display = Display.getDefault();
            if (display == null || display.isDisposed()) return;
            Runnable refresh = () -> {
                CommonViewer viewer = NavigatorUtil.findProjectExplorerViewer();
                if (viewer != null && viewer.getControl() != null
                        && !viewer.getControl().isDisposed()) {
                    viewer.refresh(project);
                }
            };
            if (Display.getCurrent() != null) {
                refresh.run();
            } else {
                display.asyncExec(refresh);
            }
        } catch (Throwable ignored) {
        }
    }
}
