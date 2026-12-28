package com.sap.abap.ai.completion.ui;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.Status;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.text.ITextViewer;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.StyledText;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Listener;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Widget;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IPartListener2;
import org.eclipse.ui.IViewPart;
import org.eclipse.ui.IViewReference;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.IWorkbenchPart;
import org.eclipse.ui.IWorkbenchPartReference;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.keys.IBindingService;
import org.eclipse.ui.navigator.CommonNavigator;
import org.eclipse.ui.texteditor.ITextEditor;
import org.osgi.framework.Bundle;

import com.sap.abap.ai.completion.Activator;
import com.sap.abap.ai.completion.codesearch.CodeSearchContext;
import com.sap.abap.ai.completion.recent.AdtObjectResolver;
import com.sap.abap.ai.completion.sap.AdtProjectRunSupport;
import com.sap.abap.ai.completion.logging.PluginLog;

/**
 * F8 运行增强：运行 ABAP 程序前询问使用哪个 SAP 项目（连接）。
 *
 * <p>两个入口共用同一套流程：</p>
 * <ol>
 *   <li>{@link #install()} 安装的 Display KeyDown 过滤器：捕获编辑器里真实按下的 F8；</li>
 *   <li>{@link RunAbapApplicationHandler}：ADT 运行命令
 *       {@code com.sap.adt.sapgui.ui.runApplication.run} 的 handler，
 *       F8 键绑定、工具栏/菜单的 Run 都会走到这里。</li>
 * </ol>
 *
 * <p>下拉框只列出"服务地址与当前 SAP 项目相同"的项目（同一系统的另一个 Client）。
 * 选择当前项目 → 走 ADT 原生 F8；选择其它项目 → 用该项目的连接运行程序。</p>
 */
public final class AbapRunClientHook {

    /** 流程结果：本次不处理，交给 ADT 标准逻辑。 */
    static final String OUTCOME_SKIP = "skip";
    /** 流程结果：使用当前项目标准运行。 */
    static final String OUTCOME_STANDARD = "standard";
    /** 流程结果：已在其它 SAP 项目中启动运行。 */
    static final String OUTCOME_CUSTOM = "custom";
    /** 流程结果：用户取消。 */
    static final String OUTCOME_CANCEL = "cancel";

    /** 同一按键可能同时经过键过滤器与命令 handler，用于去重。 */
    private static final long DEDUPE_WINDOW_MS = 800L;

    private static Listener keyFilter;
    private static long lastFlowAt;
    private static String lastFlowOutcome = OUTCOME_SKIP;

    /** 本次运行期间被临时关闭 Link with Editor 的导航视图。 */
    private static final List<CommonNavigator> LINK_DISABLED_NAVIGATORS = new ArrayList<>();

    /** 本次运行打开的 SAP GUI 编辑器：它们关闭前一直保持联动关闭。 */
    private static final List<IEditorPart> RUN_SAP_GUI_EDITORS = new ArrayList<>();

    private static IPartListener2 runEditorListener;
    private static IWorkbenchPage runEditorPage;
    /** 本次运行的目标项目名（用于识别运行打开的 SAP GUI 编辑器）。 */
    private static String runProjectName = "";

    private AbapRunClientHook() {
    }

    /**
     * 安装 F8 键过滤器（重复调用无副作用）。
     */
    public static void install() {
        Display display = Display.getDefault();
        if (display == null || display.isDisposed() || keyFilter != null) {
            return;
        }
        keyFilter = new Listener() {
            @Override
            public void handleEvent(Event event) {
                try {
                    onKeyDown(event);
                } catch (Throwable t) {
                    log("onKeyDown failed: " + t);
                }
            }
        };
        display.addFilter(SWT.KeyDown, keyFilter);
        log("hook installed");
    }

    private static void onKeyDown(Event event) {
        // 诊断：记录所有功能键事件，便于确认过滤器是否收到 F8
        if (event.keyCode >= SWT.F1 && event.keyCode <= SWT.F12) {
            log("function key keyCode=" + event.keyCode + " widget="
                    + (event.widget == null ? "null" : event.widget.getClass().getName()));
        }
        if (event.keyCode != SWT.F8) {
            return;
        }
        // 仅处理裸 F8（Ctrl+F8 / Alt+F8 等组合键保持原样）
        if ((event.stateMask & (SWT.CTRL | SWT.ALT | SWT.SHIFT)) != 0) {
            return;
        }
        IEditorPart editor = activeEditor();
        if (editor == null) {
            log("F8: no active editor");
            return;
        }
        StyledText textWidget = textWidgetOf(editor);
        if (textWidget == null) {
            log("F8: no text widget for editor " + editor.getClass().getName());
            return;
        }
        if (!isSameWidget(event.widget, textWidget)) {
            log("F8: widget mismatch, event.widget="
                    + (event.widget == null ? "null" : event.widget.getClass().getName())
                    + ", editor widget=" + textWidget.getClass().getName()
                    + ", focusControl=" + focusControlClass());
            return;
        }
        ScopedEditor scoped = resolve(editor);
        if (scoped == null) {
            return;
        }
        String outcome = showDialogAndRun(editor, scoped, textWidget.getShell());
        if (OUTCOME_CUSTOM.equals(outcome)) {
            // 已在其它项目中启动：屏蔽本次按键的键绑定派发，避免又在当前项目跑一遍
            suppressNativeKeyBindings();
        }
    }

    /**
     * ADT 运行命令的入口（F8 键绑定 / 工具栏 Run）。
     *
     * @param editor 当前编辑器，可为 null
     */
    public static void handleRunCommand(IEditorPart editor) {
        if (editor == null) {
            editor = activeEditor();
        }
        if (editor == null) {
            log("run command: no active editor");
            return;
        }
        // 本次按键已在键过滤器里处理过：只补齐标准运行，避免重复弹框
        if (System.currentTimeMillis() - lastFlowAt <= DEDUPE_WINDOW_MS) {
            String outcome = lastFlowOutcome;
            log("run command: reusing key filter outcome=" + outcome);
            if (OUTCOME_CUSTOM.equals(outcome) || OUTCOME_CANCEL.equals(outcome)) {
                return;
            }
            standardRun(editor);
            return;
        }
        ScopedEditor scoped = resolve(editor);
        if (scoped == null) {
            log("run command: not an ABAP program, using standard run");
            standardRun(editor);
            return;
        }
        String outcome = showDialogAndRun(editor, scoped, shellOf(editor));
        if (OUTCOME_STANDARD.equals(outcome) || OUTCOME_SKIP.equals(outcome)) {
            standardRun(editor);
        }
    }

    /** 可运行程序的最小上下文。 */
    private static final class ScopedEditor {
        final String name;
        final String type;
        final String uri;
        final IProject project;

        ScopedEditor(String name, String type, String uri, IProject project) {
            this.name = name;
            this.type = type;
            this.uri = uri;
            this.project = project;
        }
    }

    /**
     * 解析当前编辑器对应的可运行 ABAP 程序；不是程序时返回 null（保持标准行为）。
     */
    private static ScopedEditor resolve(IEditorPart editor) {
        AdtObjectResolver.AdtObjectInfo info = AdtObjectResolver.getAdtObject(editor);
        if (!isRunnableProgram(info)) {
            log("not a runnable program, info=" + (info == null ? "null"
                    : info.name + " type=" + info.type + " uri=" + info.uri));
            return null;
        }
        return new ScopedEditor(info.name, info.type, info.uri, info.project);
    }

    /**
     * 选择 SAP 项目并运行；只有一个候选项目时直接使用该项目，不再弹窗。
     *
     * @return {@link #OUTCOME_SKIP} / {@link #OUTCOME_STANDARD} /
     *         {@link #OUTCOME_CUSTOM} / {@link #OUTCOME_CANCEL}
     */
    private static String showDialogAndRun(IEditorPart editor, ScopedEditor scoped,
            Shell shell) {
        List<IProject> candidates =
                AdtProjectRunSupport.findProjectsOnSameServer(scoped.project);
        if (candidates.isEmpty()) {
            candidates = Collections.singletonList(scoped.project);
        }
        StringBuilder names = new StringBuilder();
        for (IProject project : candidates) {
            names.append(names.length() == 0 ? "" : ", ").append(project.getName());
        }
        log("project candidates for " + scoped.name + ", projects=[" + names + "]");

        String selected;
        if (candidates.size() == 1) {
            selected = candidates.get(0).getName();
            log("only one candidate project (" + selected + "), running directly");
        } else {
            // 默认选中上次为当前代码项目选择的运行项目（仍在候选列表里时才使用）
            String defaults = scoped.project.getName();
            String remembered =
                    AdtProjectRunSupport.getRememberedRunProject(scoped.project.getName());
            if (!remembered.isEmpty() && findByProjectName(candidates, remembered) != null) {
                defaults = remembered;
            }
            log("default selected project=" + defaults
                    + (remembered.isEmpty() ? "" : " (remembered=" + remembered + ")"));

            RunProgramProjectDialog dialog = new RunProgramProjectDialog(shell, scoped.name,
                    candidates, defaults);
            if (dialog.open() != org.eclipse.jface.window.Window.OK) {
                log("dialog cancelled");
                lastFlowAt = System.currentTimeMillis();
                lastFlowOutcome = OUTCOME_CANCEL;
                return OUTCOME_CANCEL;
            }
            selected = dialog.getSelectedProjectName();
        }

        if (selected != null) {
            AdtProjectRunSupport.rememberRunProject(scoped.project.getName(), selected);
        }
        String outcome;
        if (selected == null || selected.equals(scoped.project.getName())) {
            log("selected current project (" + selected + "), using standard run");
            outcome = OUTCOME_STANDARD;
        } else {
            final IProject target = findByProjectName(candidates, selected);
            if (target == null) {
                log("selected project not found: " + selected);
                outcome = OUTCOME_CANCEL;
            } else {
                Display.getDefault().asyncExec(() -> runInProject(editor, scoped, target));
                outcome = OUTCOME_CUSTOM;
            }
        }
        lastFlowAt = System.currentTimeMillis();
        lastFlowOutcome = outcome;
        return outcome;
    }

    private static IProject findByProjectName(List<IProject> projects, String name) {
        for (IProject project : projects) {
            if (project.getName().equals(name)) {
                return project;
            }
        }
        return null;
    }

    /** 当前编辑器对应的标准 ADT 运行（等同 ADT 原生 F8）。 */
    static void standardRun(IEditorPart editor) {
        try {
            Bundle bundle = Platform.getBundle("com.sap.adt.projectexplorer.ui");
            if (bundle == null) {
                log("standard run: ADT launch shortcut bundle not available");
                return;
            }
            Class<?> shortcutClass =
                    bundle.loadClass("com.sap.adt.projectexplorer.ui.launch.SapGuiLaunchShortcut");
            Object shortcut = shortcutClass.getConstructor().newInstance();
            shortcutClass.getMethod("launch", IEditorPart.class, String.class)
                    .invoke(shortcut, editor, "run");
            log("standard ADT run executed");
        } catch (Throwable t) {
            log("standard run failed: " + t);
        }
    }

    /** 在选定的 SAP 项目中运行程序。 */
    private static void runInProject(IEditorPart editor, ScopedEditor scoped,
            IProject target) {
        // 运行会在目标项目中打开 SAP GUI 编辑器（事务码 SADT_START_WB_URI），
        // Link with Editor 随后会把 Project Explorer 选中到该项目 SYSTEM LIBRARY
        // 下的同名对象；这里在该编辑器关闭前一直关闭联动，选中项保持原样
        IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
        IWorkbenchPage page = window == null ? null : window.getActivePage();
        if (page != null) {
            suspendLinkWithEditor(page, target.getName());
        }
        try {
            // 与 ADT 标准运行一致：先保存再运行
            if (editor != null && editor.isDirty()) {
                editor.doSave(new NullProgressMonitor());
            }
            AdtProjectRunSupport.runInProject(target, scoped.name, scoped.type, scoped.uri,
                    "EXECUTE");
            log("run " + scoped.name + " started in project " + target.getName());
        } catch (Throwable t) {
            if (RUN_SAP_GUI_EDITORS.isEmpty()) {
                // 运行没起来（不会再有 SAP GUI 编辑器打开），直接恢复联动
                restoreLinkWithEditor();
            }
            String message = t.getMessage() == null ? t.getClass().getSimpleName()
                    : t.getMessage();
            log("run in project " + target.getName() + " failed: " + message);
            showError(Messages.format("runClient.error.failed", target.getName(), message));
        }
    }

    /**
     * 运行前关闭导航视图的 Link with Editor，并跟踪本次运行打开的 SAP GUI 编辑器。
     *
     * <p>Eclipse 的 {@code LinkEditorAction} 只在联动开启时才注册编辑器监听，
     * 因此关闭联动后，SAP GUI 编辑器激活（包括之后反复切回）都不会再触发
     * {@code selectReveal} 选中 SYSTEM LIBRARY 下的程序。等该编辑器关闭后
     * 再恢复联动，用户的设置不会丢。</p>
     */
    private static void suspendLinkWithEditor(IWorkbenchPage page, String projectName) {
        runProjectName = projectName == null ? "" : projectName;
        disableNavigatorLinking(page);
        if (runEditorPage == page && runEditorListener != null) {
            return;
        }
        removeRunEditorListener();
        runEditorPage = page;
        runEditorListener = new IPartListener2() {
            @Override
            public void partOpened(IWorkbenchPartReference reference) {
                onRunEditorPart(reference);
            }

            @Override
            public void partActivated(IWorkbenchPartReference reference) {
                onRunEditorPart(reference);
            }

            @Override
            public void partClosed(IWorkbenchPartReference reference) {
                onRunEditorClosed(reference);
            }
        };
        page.addPartListener(runEditorListener);
    }

    /** 关闭所有已打开导航视图（含 Project Explorer）的 Link with Editor。 */
    private static void disableNavigatorLinking(IWorkbenchPage page) {
        for (IViewReference reference : page.getViewReferences()) {
            IViewPart view = reference.getView(false);
            if (!(view instanceof CommonNavigator)) {
                continue;
            }
            CommonNavigator navigator = (CommonNavigator) view;
            try {
                if (navigator.isLinkingEnabled()) {
                    navigator.setLinkingEnabled(false);
                    LINK_DISABLED_NAVIGATORS.add(navigator);
                    log("link with editor suspended for view " + reference.getId());
                }
            } catch (Throwable t) {
                log("suspending linking of view " + reference.getId() + " failed: " + t);
            }
        }
    }

    private static void removeRunEditorListener() {
        if (runEditorPage != null && runEditorListener != null) {
            try {
                runEditorPage.removePartListener(runEditorListener);
            } catch (Throwable t) {
                log("removing run editor listener failed: " + t);
            }
        }
        runEditorPage = null;
        runEditorListener = null;
    }

    /** 部件打开 / 激活：记录本次运行在目标项目中打开的 SAP GUI 编辑器。 */
    private static void onRunEditorPart(IWorkbenchPartReference reference) {
        if (reference == null) {
            return;
        }
        IWorkbenchPart part = reference.getPart(false);
        if (!(part instanceof IEditorPart) || !isSapGuiEditor((IEditorPart) part)) {
            return;
        }
        IEditorPart editor = (IEditorPart) part;
        if (RUN_SAP_GUI_EDITORS.contains(editor)) {
            return;
        }
        String projectName = projectNameOf(editor);
        if (!runProjectName.isEmpty() && !projectName.isEmpty()
                && !runProjectName.equals(projectName)) {
            return;
        }
        RUN_SAP_GUI_EDITORS.add(editor);
        log("run SAP GUI editor opened (" + editor.getClass().getName()
                + "), link with editor stays off");
    }

    /** 本次运行的 SAP GUI 编辑器关闭且没有其它运行编辑器时，恢复联动。 */
    private static void onRunEditorClosed(IWorkbenchPartReference reference) {
        IWorkbenchPart part = reference.getPart(false);
        if (!(part instanceof IEditorPart) || !RUN_SAP_GUI_EDITORS.remove(part)
                || !RUN_SAP_GUI_EDITORS.isEmpty()) {
            return;
        }
        final IWorkbenchPage page = runEditorPage;
        Display display = Display.getDefault();
        if (display == null || display.isDisposed()) {
            return;
        }
        // 关闭后工作台才会激活下一个部件，延后判断，避免用正在关闭的编辑器重新联动
        display.asyncExec(() -> {
            IEditorPart active = page == null ? null : page.getActiveEditor();
            if (active == null || !isSapGuiEditor(active)) {
                restoreLinkWithEditor();
            }
        });
    }

    /** 恢复之前临时关闭的 Link with Editor。 */
    private static void restoreLinkWithEditor() {
        removeRunEditorListener();
        for (CommonNavigator navigator : LINK_DISABLED_NAVIGATORS) {
            try {
                if (navigator.getSite() != null && !navigator.isLinkingEnabled()) {
                    navigator.setLinkingEnabled(true);
                    log("link with editor restored");
                }
            } catch (Throwable t) {
                log("restoring link with editor failed: " + t);
            }
        }
        LINK_DISABLED_NAVIGATORS.clear();
        RUN_SAP_GUI_EDITORS.clear();
    }

    /** 编辑器所属 SAP 项目名（取不到时返回空串）。 */
    private static String projectNameOf(IEditorPart editor) {
        Object project = invokeNoArg(editor, "getProject");
        if (!(project instanceof IProject)) {
            project = invokeNoArg(editor.getEditorInput(), "getProject");
        }
        return project instanceof IProject ? ((IProject) project).getName() : "";
    }

    private static Object invokeNoArg(Object target, String methodName) {
        if (target == null) {
            return null;
        }
        try {
            Method method = target.getClass().getMethod(methodName);
            method.setAccessible(true);
            return method.invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 是否 ADT 嵌入式 SAP GUI 编辑器（{@code com.sap.adt.sapgui.ui...} 下的编辑器）。 */
    private static boolean isSapGuiEditor(IEditorPart editor) {
        for (Class<?> type = editor.getClass(); type != null; type = type.getSuperclass()) {
            if (type.getName().startsWith("com.sap.adt.sapgui.")) {
                return true;
            }
        }
        return false;
    }

    /** 只有程序（PROG/P 等，不含 INCLUDE）才交由本插件处理。 */
    private static boolean isRunnableProgram(AdtObjectResolver.AdtObjectInfo info) {
        if (info == null || info.project == null || info.uri == null
                || info.uri.trim().isEmpty()) {
            return false;
        }
        String type = info.type == null ? "" : info.type.trim().toUpperCase();
        return type.startsWith("PROG/") && !"PROG/I".equals(type);
    }

    private static void showError(final String message) {
        Display display = Display.getDefault();
        if (display == null || display.isDisposed()) {
            return;
        }
        display.asyncExec(() -> {
            try {
                Shell shell = null;
                IWorkbenchWindow window = PlatformUI.getWorkbench()
                        .getActiveWorkbenchWindow();
                if (window != null) {
                    shell = window.getShell();
                }
                MessageDialog.openError(shell, Messages.get("runClient.dialog.title"),
                        message);
            } catch (Throwable t) {
                log("showError failed: " + t);
            }
        });
    }

    private static IEditorPart activeEditor() {
        try {
            IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
            if (window == null || window.getActivePage() == null) {
                return null;
            }
            return window.getActivePage().getActiveEditor();
        } catch (Throwable t) {
            return null;
        }
    }

    private static Shell shellOf(IEditorPart editor) {
        try {
            if (editor != null && editor.getSite() != null
                    && editor.getSite().getShell() != null) {
                return editor.getSite().getShell();
            }
        } catch (Throwable ignored) {
            // 退回工作台窗口的 shell
        }
        IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
        return window == null ? null : window.getShell();
    }

    /**
     * 判断按键事件的控件是否属于编辑器文本控件（不同 ADT 版本可能由子控件收到）。
     */
    private static boolean isSameWidget(Object eventWidget, StyledText textWidget) {
        if (eventWidget == textWidget) {
            return true;
        }
        if (!(eventWidget instanceof Widget)) {
            return false;
        }
        if (isInTree((Widget) eventWidget, textWidget)) {
            return true;
        }
        return isInTree(textWidget.getDisplay().getFocusControl(), textWidget);
    }

    private static boolean isInTree(Widget widget, Widget root) {
        for (Widget current = widget; current != null; current = parentOf(current)) {
            if (current == root) {
                return true;
            }
        }
        return false;
    }

    private static Widget parentOf(Widget widget) {
        return widget instanceof Control ? ((Control) widget).getParent() : null;
    }

    private static String focusControlClass() {
        try {
            Control focus = Display.getDefault().getFocusControl();
            return focus == null ? "null" : focus.getClass().getName();
        } catch (Throwable t) {
            return "unknown";
        }
    }

    private static StyledText textWidgetOf(IEditorPart editor) {
        try {
            ITextEditor textEditor = CodeSearchContext.textEditorOf(editor);
            if (textEditor == null) {
                return null;
            }
            ITextViewer viewer = textEditor.getAdapter(ITextViewer.class);
            return viewer == null ? null : viewer.getTextWidget();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 临时关闭当前按键事件的 Eclipse 键绑定派发。
     *
     * <p>Eclipse 的键绑定派发由 {@code KeyBindingDispatcher} 的 KeyDown 过滤器完成，
     * 它不检查 {@code Event.doit}，因此只能借助 {@link IBindingService#setKeyFilterEnabled}
     * 在本轮事件处理期间关闭该过滤器，并在本轮事件结束后（asyncExec）重新打开。</p>
     */
    private static void suppressNativeKeyBindings() {
        try {
            final IBindingService bindingService = PlatformUI.getWorkbench()
                    .getAdapter(IBindingService.class);
            if (bindingService == null) {
                log("binding service unavailable, standard F8 may run as well");
                return;
            }
            bindingService.setKeyFilterEnabled(false);
            Display.getDefault().asyncExec(() -> {
                try {
                    bindingService.setKeyFilterEnabled(true);
                } catch (Throwable ignored) {
                    // 恢复失败只影响键盘快捷键，不影响已开始的运行
                }
            });
            log("Eclipse key binding dispatch suppressed for this F8 event");
        } catch (Throwable t) {
            log("suppressNativeKeyBindings failed: " + t);
        }
    }

    private static void log(String message) {
        try {
            PluginLog.getLog()
                    .log(new Status(IStatus.INFO, Activator.PLUGIN_ID,
                            "[RunOnClient] " + message));
        } catch (Throwable ignored) {
            // 日志失败不影响主流程
        }
    }
}
