package com.sap.abap.ai.completion.tcode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jface.viewers.ITreeContentProvider;
import org.eclipse.jface.viewers.Viewer;
import org.eclipse.ui.navigator.CommonViewer;

import com.sap.abap.ai.completion.recent.AdtNodeFactory;

/**
 * "事务码收藏" 节点的内容提供器。
 *
 * <p>与 "Recently Modified" 不同：根节点<b>不依赖任何数据</b>，只要项目是可访问的
 * ABAP 项目（含 com.sap.adt.abapnature nature）即返回，保证 SAP 项目打开时
 * 节点就存在。子节点为 {@link TcodeFavoriteEntry}（本插件自有模型，不经过 ADT）。</p>
 */
public class TcodeFavoriteContentProvider implements ITreeContentProvider {

    private static final Object[] EMPTY = new Object[0];

    /** 已尝试回填事务文本的项目（每个会话一次，避免反复连 SAP）。 */
    private static final Set<String> TEXT_FETCH_ATTEMPTED = new HashSet<>();

    /** ADT ABAP 项目 nature（IAdtCoreProject.ABAP_PROJECT_NATURE 的常量值）。 */
    private static final String ABAP_PROJECT_NATURE = "com.sap.adt.abapnature";

    @Override
    public Object[] getElements(Object inputElement) {
        return getChildren(inputElement);
    }

    @Override
    public Object[] getChildren(Object parentElement) {
        if (parentElement instanceof IProject) {
            IProject project = (IProject) parentElement;
            if (!project.isAccessible() || !isAbapProject(project)) return EMPTY;
            return new Object[] { new TcodeFavoriteRoot(project) };
        }
        if (parentElement instanceof TcodeFavoriteRoot) {
            TcodeFavoriteRoot root = (TcodeFavoriteRoot) parentElement;
            ensureDefaultsIfNeeded(root);
            String projectName = root.getProject().getName();
            List<TcodeFavoriteStore.Entry> entries =
                    TcodeFavoriteStore.getInstance().getEntries(projectName);
            List<Object> nodes = new ArrayList<>(entries.size());
            for (TcodeFavoriteStore.Entry e : entries) {
                nodes.add(new TcodeFavoriteEntry(root, projectName,
                        e.getTcode(), e.getText()));
            }
            return nodes.toArray();
        }
        return EMPTY;
    }

    @Override
    public Object getParent(Object element) {
        if (element instanceof TcodeFavoriteRoot) {
            return ((TcodeFavoriteRoot) element).getProject();
        }
        if (element instanceof TcodeFavoriteEntry) {
            TcodeFavoriteEntry entry = (TcodeFavoriteEntry) element;
            IProject project = entry.getProject();
            return project != null && project.exists()
                    ? new TcodeFavoriteRoot(project) : null;
        }
        return null;
    }

    @Override
    public boolean hasChildren(Object element) {
        if (element instanceof IProject) {
            IProject project = (IProject) element;
            // 根节点始终存在，以便用户通过右键 "添加" 添加第一个事务码
            return project.isAccessible() && isAbapProject(project);
        }
        if (element instanceof TcodeFavoriteRoot) {
            TcodeFavoriteRoot root = (TcodeFavoriteRoot) element;
            ensureDefaultsIfNeeded(root);
            return TcodeFavoriteStore.getInstance().hasEntries(root.getProject().getName());
        }
        return false;
    }

    /**
     * 首次展示某项目的收藏节点时预置默认事务码；若项目已登录且仍有条目缺少
     * 事务文本，则调度后台 Job 通过 RFC 回填。
     *
     * <p>种子化本身只写本地存储，不访问 SAP；事务文本必须 RFC 连 SAP，
     * 因此未登录时直接跳过——登录后再次展开该节点会走到这里补取。</p>
     *
     * <p>每个项目每个会话最多尝试一次，避免后端不可用时反复连 SAP。</p>
     */
    private static void ensureDefaultsIfNeeded(TcodeFavoriteRoot root) {
        try {
            IProject project = root.getProject();
            if (project == null || !project.isAccessible()) return;
            String projectName = project.getName();
            TcodeFavoriteStore.getInstance().ensureDefaults(projectName);
            if (!AdtNodeFactory.isProjectLoggedOn(project)) return;
            synchronized (TEXT_FETCH_ATTEMPTED) {
                if (!TEXT_FETCH_ATTEMPTED.add(projectName)) return;
            }
            if (!hasMissingText(projectName)) return;
            scheduleDefaultTextFetch(project);
        } catch (Throwable ignored) {
        }
    }

    /** 是否存在尚无事务文本的收藏条目。 */
    private static boolean hasMissingText(String projectName) {
        for (TcodeFavoriteStore.Entry entry
                : TcodeFavoriteStore.getInstance().getEntries(projectName)) {
            String text = entry.getText();
            if (text == null || text.isEmpty()) return true;
        }
        return false;
    }

    /**
     * 后台读取默认事务码的事务文本（TSTCT），逐码写回存储并刷新节点。
     * 用户在此期间删除的条目不再回填（contains 校验）。
     */
    private static void scheduleDefaultTextFetch(final IProject project) {
        Job job = Job.create("Load favorite transaction texts", monitor -> {
            TcodeFavoriteStore store = TcodeFavoriteStore.getInstance();
            String projectName = project.getName();
            for (String tcode : TcodeFavoriteStore.DEFAULT_TCODES) {
                if (monitor.isCanceled()) return Status.CANCEL_STATUS;
                if (!store.contains(projectName, tcode)) continue;
                TcodeTextService.FetchResult result =
                        TcodeTextService.fetchText(project, tcode);
                if (result.status == TcodeTextService.FetchResult.Status.OK) {
                    store.add(projectName, tcode, result.text);
                }
            }
            TcodeFavoriteNavigator.refreshRoot(project);
            return Status.OK_STATUS;
        });
        job.setSystem(true);
        job.schedule();
    }

    /** 是否为 ABAP 项目（ADT 缺席或项目关闭时返回 false）。 */
    private static boolean isAbapProject(IProject project) {
        try {
            return project.hasNature(ABAP_PROJECT_NATURE);
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public void dispose() {
    }

    @Override
    public void inputChanged(Viewer viewer, Object oldInput, Object newInput) {
        // CNF 在把本 content provider 绑定到 Project Explorer 的 CommonViewer 时
        // 必然回调此方法——在这里挂"双击执行事务码"监听是最可靠的挂载点，
        // 不依赖启动时序。幂等（viewer 上有标记）。
        if (viewer instanceof CommonViewer) {
            TcodeFavoriteInitializer.attachDoubleClick((CommonViewer) viewer);
        }
    }
}
