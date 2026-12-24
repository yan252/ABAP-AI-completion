package com.sap.abap.ai.completion.recent;

import java.util.Locale;

import org.eclipse.jface.viewers.ISelection;
import org.eclipse.jface.viewers.IStructuredSelection;
import org.eclipse.jface.viewers.Viewer;
import org.eclipse.swt.SWT;
import org.eclipse.swt.events.SelectionAdapter;
import org.eclipse.swt.events.SelectionEvent;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Menu;
import org.eclipse.swt.widgets.MenuItem;
import org.eclipse.swt.widgets.Tree;
import org.eclipse.swt.widgets.TreeItem;
import org.eclipse.ui.navigator.CommonActionProvider;

/**
 * "Recently Modified" 节点右键菜单的守卫。
 *
 * <p>核心入口是 {@link #installMenuGuard(Viewer)}：直接监听宿主 Tree 的
 * SWT.MenuDetect，仅当选择的全部节点都位于 Recently Modified 根节点之下时：
 * 置灰 Delete（防止误删 SAP 对象）、并注入 "移除记录" 菜单项（只删本地记录）。
 * 选择离开后两者都会被撤销（通过菜单项标记识别本插件处理过的项），
 * 不影响 "Favorite Objects" 等普通节点的菜单。</p>
 */
public class RecentlyModifiedActionProvider extends CommonActionProvider {

    /**
     * 给 Project Explorer 的宿主 Tree 安装菜单守卫。
     *
     * <p>ADT 3.62 的 Delete 是 DeleteActionProvider 贡献的 DeleteResourceAction
     * （Action 式菜单项，priority=highest），不走 org.eclipse.ui.edit.delete 命令，
     * 因此基于命令的 disabled handler 够不着它；而本 provider 的 fillContextMenu
     * 对 ADT 子节点又不会被 CNF 调用（1.2.4 实测）。可靠的做法是直接监听宿主
     * Tree 的 SWT.MenuDetect：每次右键都会触发，与 CNF 的 provider 适用性无关。</p>
     *
     * <p>仅当当前选择的全部节点都位于 Recently Modified 根节点之下时才处理，
     * 普通项目树的 Delete 不受影响。Tree 销毁后允许重新安装。</p>
     */
    public static synchronized void installMenuGuard(Viewer viewer) {
        if (viewer == null) {
            return;
        }
        Control control = viewer.getControl();
        if (!(control instanceof Tree) || control.isDisposed()) {
            return;
        }
        final Tree tree = (Tree) control;
        if (tree == guardedTree) {
            return;
        }
        guardedTree = tree;
        tree.addDisposeListener(e -> {
            synchronized (RecentlyModifiedActionProvider.class) {
                if (guardedTree == tree) {
                    guardedTree = null;
                }
            }
        });
        tree.addListener(SWT.MenuDetect, event -> {
            installMenuShowHook(tree);
            Display display = tree.getDisplay();
            if (display == null) {
                return;
            }
            // MenuDetect 触发时菜单项尚未填充；排到事件队列末尾执行，此时
            // aboutToShow 已完成，所有贡献（含 ADT 的 Delete action）都已创建。
            display.asyncExec(() -> {
                if (tree.isDisposed()) {
                    return;
                }
                Menu menu = tree.getMenu();
                if (menu == null || menu.isDisposed()) {
                    return;
                }
                boolean underRecent = isSelectionUnderRecentlyModified(viewer)
                        || isTreeSelectionUnderRecentlyModified(tree);
                updateDeleteItems(menu, underRecent);
                updateRemoveItem(tree, menu, isRemoveTargetSelection(tree));
            });
        });
    }

    private static final String TAG_SHOW_HOOK =
            "com.sap.abap.ai.completion.recentMenuShowHook";

    /**
     * 给当前弹出菜单安装 SWT.Show 钩子。
     *
     * <p>ADT 对象节点的弹出菜单可能在 aboutToShow 阶段清空并重建全部菜单项，
     * 把 MenuDetect 里插入的项抹掉（1.2.96 实测：根节点有、子节点没有）。
     * Show 在菜单最终填充之后触发，在这里再确保一次 "移除记录" 存在。</p>
     */
    private static void installMenuShowHook(final Tree tree) {
        Menu menu = tree.getMenu();
        if (menu == null || menu.isDisposed()
                || Boolean.TRUE.equals(menu.getData(TAG_SHOW_HOOK))) {
            return;
        }
        menu.setData(TAG_SHOW_HOOK, Boolean.TRUE);
        menu.addListener(SWT.Show, event -> {
            if (menu.isDisposed() || tree.isDisposed()) {
                return;
            }
            updateRemoveItem(tree, menu, isRemoveTargetSelection(tree));
        });
    }

    /** 已安装守卫的 Tree；视图重建（dispose 后新建）时需要重新安装。 */
    private static Tree guardedTree;

    /** 当前选择非空且全部位于 Recently Modified 根节点之下。 */
    private static boolean isSelectionUnderRecentlyModified(Viewer viewer) {
        final ISelection selection;
        try {
            selection = viewer.getSelection();
        } catch (Throwable t) {
            return false;
        }
        if (!(selection instanceof IStructuredSelection) || selection.isEmpty()) {
            return false;
        }
        for (Object element : ((IStructuredSelection) selection).toArray()) {
            if (!RecentlyModifiedNodeTester.isUnderRecentlyModifiedRoot(element)) {
                return false;
            }
        }
        return true;
    }

    /**
     * SWT 树层判定：选中项自身或其任一上级 TreeItem 的数据是
     * {@link RecentlyModifiedRoot}（不依赖节点对象的 getParent 链，
     * 作为 {@link #isSelectionUnderRecentlyModified(Viewer)} 的兜底）。
     */
    private static boolean isTreeSelectionUnderRecentlyModified(Tree tree) {
        TreeItem[] selection = tree.getSelection();
        if (selection == null || selection.length == 0) {
            return false;
        }
        for (TreeItem item : selection) {
            if (!isTreeItemUnderRecentlyModifiedRoot(item)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isTreeItemUnderRecentlyModifiedRoot(TreeItem item) {
        for (TreeItem current = item; current != null;
                current = current.getParentItem()) {
            if (current.getData() instanceof RecentlyModifiedRoot) {
                return true;
            }
        }
        return false;
    }

    /**
     * "移除记录" 的适用选择：全部选中项都在 Recently Modified 根节点之下，
     * 且其中至少一项是该目录下的条目（选中根节点本身时不出该项）。
     */
    private static boolean isRemoveTargetSelection(Tree tree) {
        TreeItem[] selection = tree.getSelection();
        if (selection == null || selection.length == 0) {
            return false;
        }
        boolean hasEntry = false;
        for (TreeItem item : selection) {
            if (!isTreeItemUnderRecentlyModifiedRoot(item)) {
                return false;
            }
            if (!(item.getData() instanceof RecentlyModifiedRoot)) {
                hasEntry = true;
            }
        }
        return hasEntry;
    }

    /** 标记由本插件创建的 "移除记录" 菜单项，便于清理/复用。 */
    private static final String TAG_REMOVE_ITEM =
            "com.sap.abap.ai.completion.removeRecentItem";

    /**
     * 注入/清理 "移除记录" 菜单项（声明式菜单不可用时的兜底）。
     *
     * <p>ADT 节点不是本插件声明的类，声明式 popup 菜单（visibleWhen +
     * property tester）在这些节点上可能不出现，因此与 Delete 置灰一样
     * 直接在 SWT 菜单上插入该项：visible=true 时确保存在一项（插在 Delete
     * 之前），visible=false 时移除本插件插入的项，不影响其它菜单项。
     * 若声明式菜单项已经出现（文案相同），则不重复插入。</p>
     */
    private static void updateRemoveItem(final Tree tree, Menu menu, boolean visible) {
        String label = Messages.getString("recent.action.remove");
        boolean injected = false;
        boolean contributed = false;
        for (MenuItem item : menu.getItems()) {
            if (Boolean.TRUE.equals(item.getData(TAG_REMOVE_ITEM))) {
                if (visible) {
                    injected = true;
                } else if (!item.isDisposed()) {
                    item.dispose();
                }
            } else if (visible && sameText(item.getText(), label)) {
                contributed = true;
            }
        }
        if (!visible || injected || contributed) {
            return;
        }
        int index = indexBeforeFirstDeleteItem(menu);
        MenuItem item = index < 0
                ? new MenuItem(menu, SWT.PUSH)
                : new MenuItem(menu, SWT.PUSH, index);
        item.setText(label);
        item.setData(TAG_REMOVE_ITEM, Boolean.TRUE);
        item.addSelectionListener(new SelectionAdapter() {
            @Override
            public void widgetSelected(SelectionEvent e) {
                RecentEntryRemover.removeSelection(tree);
            }
        });
    }

    /** 忽略助记符与结尾省略号后比较菜单文案。 */
    private static boolean sameText(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return normalizeText(a).equals(normalizeText(b));
    }

    private static String normalizeText(String text) {
        String t = text.replace("&", "").trim();
        while (t.endsWith(".")) {
            t = t.substring(0, t.length() - 1).trim();
        }
        return t;
    }

    /** "移除记录" 放在第一个 Delete 项之前；没有 Delete 项时追加到末尾（-1）。 */
    private static int indexBeforeFirstDeleteItem(Menu menu) {
        MenuItem[] items = menu.getItems();
        for (int i = 0; i < items.length; i++) {
            if (isDeleteItem(items[i])) {
                return i;
            }
        }
        return -1;
    }

    /** 标记由本插件置灰的菜单项；选择离开 Recently Modified 时只恢复这些项。 */
    private static final String TAG_DISABLED_BY_US =
            "com.sap.abap.ai.completion.deleteDisabledByUs";

    /**
     * disable=true：置灰所有 Delete 项并打标记。
     * disable=false：只把带标记的项恢复可用——SWT 菜单项可能被跨次复用，
     * 不恢复的话 "Favorite Objects" 等普通节点的 Delete 会一直灰着；
     * 不带标记的项（本身就该灰的）保持原样。
     */
    private static void updateDeleteItems(Menu menu, boolean disable) {
        for (MenuItem item : menu.getItems()) {
            if (isDeleteItem(item)) {
                if (disable) {
                    item.setData(TAG_DISABLED_BY_US, Boolean.TRUE);
                    item.setEnabled(false);
                } else if (Boolean.TRUE.equals(item.getData(TAG_DISABLED_BY_US))) {
                    item.setData(TAG_DISABLED_BY_US, null);
                    item.setEnabled(true);
                }
            }
            Menu sub = item.getMenu();
            if (sub != null) {
                updateDeleteItems(sub, disable);
            }
        }
    }

    private static boolean isDeleteItem(MenuItem item) {
        String text = item.getText();
        if (text == null) {
            return false;
        }
        String t = text.replace("&", "").trim().toLowerCase(Locale.ROOT);
        return t.startsWith("delete") || t.startsWith("删除");
    }
}
