package com.sap.abap.ai.completion.ui;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;

import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.Status;
import org.eclipse.jface.dialogs.IDialogConstants;
import org.eclipse.jface.text.TextViewer;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.StyledText;
import org.eclipse.swt.events.ModifyListener;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Listener;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;
import org.eclipse.swt.widgets.Widget;

import com.sap.abap.ai.completion.Activator;
import com.sap.abap.ai.completion.preferences.PreferenceConstants;
import com.sap.abap.ai.completion.logging.PluginLog;

/**
 * SAP 项目登录对话框中的用户名、Client、语言默认为只读（通常只能输入密码），本钩子
 * 让这些输入框可编辑，并可带入偏好设置中配置的默认用户名；同时按项目保存
 * 登录时输入的密码，下次打开同一项目时自动带入。
 *
 * <p>实现方式：在 Display 上注册 SWT.Show 过滤器，当 ADT 的登录对话框（重登录
 * LogonInputDialog 或新建项目向导）显示时，从控件树中找到
 * {@code com.sap.adt.destinations.ui.internal.logon.LogonDataComposite}，
 * 反射取出其中的 {@code textUser} / {@code textClient} / {@code textLanguage} /
 * {@code textPassword} 控件（ADT 通过 {@code SWTUtil.setEditable} 关闭了可编辑性，
 * 并在只读状态下把文字画成灰色），重新打开可编辑、把配色恢复成普通输入框
 * 并写入默认用户名 / 已保存的密码。</p>
 *
 * <p>密码保存：ADT 的「登录」按钮由 JFace 先注册监听，点击后对话框会同步关闭并销毁控件，
 * 因此在按钮上追加的监听读不到密码。这里改为在 Display 上注册 SWT.Selection 过滤器
 * （Display 过滤器先于控件自身的监听执行，此时控件仍有效），并额外用 ModifyListener
 * 缓存密码框内容，点击「登录」时把该项目（destination）的密码写入偏好存储。</p>
 *
 * <p>登录失败时 ADT 会关闭对话框并重新弹出登录框，因此若同一项目在刚保存后（30 秒内）
 * 又出现登录对话框，就视为上一次登录失败，删除刚保存的密码，避免下次带入错误密码。</p>
 *
 * <p>该复合控件的输入框与 {@code IDestinationDataWritable} 双向绑定，因此修改后的
 * 用户名 / Client / 语言 / 密码会随登录请求生效。这里不依赖任何 ADT 编译期依赖，
 * 全部通过控件实例与反射访问，ADT 版本变化导致找不到控件时静默跳过。</p>
 */
public final class AdtLogonUserHook {

    /** ADT 登录数据复合控件的完整类名（子类通过继承链匹配） */
    private static final String LOGON_COMPOSITE_CLASS =
            "com.sap.adt.destinations.ui.internal.logon.LogonDataComposite";

    /** 复合控件中绑定的目标数据字段名（IDestinationDataWritable） */
    private static final String DESTINATION_DATA_FIELD = "destinationData";

    /** 用户名输入框字段名 */
    private static final String USER_TEXT_FIELD = "textUser";

    /** 密码输入框字段名 */
    private static final String PASSWORD_TEXT_FIELD = "textPassword";

    /** Client 输入框字段名 */
    private static final String CLIENT_TEXT_FIELD = "textClient";

    /** 语言输入框字段名（TextViewer，实际控件为 StyledText） */
    private static final String LANGUAGE_TEXT_FIELD = "textLanguage";

    /** 标记该 Shell 已处理过，避免重复挂接 */
    private static final String APPLIED_KEY = "com.sap.abap.ai.completion.logonUserApplied";

    /** 刚保存密码后又出现登录对话框的时间窗（毫秒），视为上次登录失败 */
    private static final long REOPEN_INVALIDATION_MS = 30_000L;

    /** 登录框「登录」按钮 -> 该对话框的密码采集上下文 */
    private static final Map<Button, LogonCapture> CAPTURES = new WeakHashMap<>();

    /** destination id -> 最近一次保存密码的时间戳 */
    private static final Map<String, Long> LAST_SAVED_AT = new HashMap<>();

    private static Listener showFilter;
    private static Listener selectionFilter;

    private AdtLogonUserHook() {
    }

    /**
     * 在当前 UI 线程安装全局 Show / Selection 过滤器（重复调用无副作用）。
     */
    public static void install() {
        Display display = Display.getDefault();
        if (display == null || display.isDisposed() || showFilter != null) {
            return;
        }
        showFilter = new Listener() {
            @Override
            public void handleEvent(Event event) {
                try {
                    onShow(event);
                } catch (Throwable t) {
                    logThrown("onShow", t);
                }
            }
        };
        selectionFilter = new Listener() {
            @Override
            public void handleEvent(Event event) {
                try {
                    onSelection(event);
                } catch (Throwable t) {
                    logThrown("onSelection", t);
                }
            }
        };
        display.addFilter(SWT.Show, showFilter);
        display.addFilter(SWT.Selection, selectionFilter);
        log("hook installed");
    }

    private static void onShow(Event event) {
        if (!(event.widget instanceof Shell)) {
            return;
        }
        final Shell shell = (Shell) event.widget;
        if (shell.isDisposed() || shell.getData(APPLIED_KEY) != null) {
            return;
        }
        // Show 事件早于 LogonDataComposite.setVisible()，其中首次显示会用已保存的
        // 用户名回填绑定；等本轮事件处理结束后再改，避免默认用户名被覆盖。
        shell.getDisplay().asyncExec(new Runnable() {
            @Override
            public void run() {
                try {
                    applyTo(shell);
                } catch (Throwable t) {
                    logThrown("applyTo", t);
                }
            }
        });
    }

    /**
     * 「登录」按钮点击：Display 过滤器先于控件监听执行，此时对话框尚未关闭，
     * 可以直接读取密码框内容并保存到该项目名下。
     */
    private static void onSelection(Event event) {
        if (!(event.widget instanceof Button)) {
            return;
        }
        LogonCapture capture = CAPTURES.get(event.widget);
        if (capture == null) {
            return;
        }
        capture.save();
    }

    private static void applyTo(Shell shell) {
        if (shell.isDisposed() || shell.getData(APPLIED_KEY) != null) {
            return;
        }
        Widget composite = findLogonComposite(shell);
        if (composite == null) {
            return;
        }
        Text textUser = asText(readField(composite, USER_TEXT_FIELD));
        if (textUser == null || textUser.isDisposed()) {
            return;
        }
        shell.setData(APPLIED_KEY, Boolean.TRUE);

        Text textPassword = asText(readField(composite, PASSWORD_TEXT_FIELD));

        // Client / 语言与用户名一样，ADT 按登录模式通过 SWTUtil.setEditable(false)
        // 置为只读，这里统一恢复可编辑
        makeEditable(readField(composite, CLIENT_TEXT_FIELD));
        makeEditable(textUser);
        makeEditable(readField(composite, LANGUAGE_TEXT_FIELD));

        String defaultUser = getDefaultUser();
        if (!defaultUser.isEmpty()) {
            textUser.setText(defaultUser);
            textUser.setSelection(defaultUser.length());
        }

        // 按项目（ADT destination）带入上次登录时保存的密码
        String destinationId = readDestinationId(composite);
        if (destinationId.isEmpty()) {
            return;
        }
        invalidateAfterFailedLogon(destinationId);
        prefillPassword(textPassword, textUser, destinationId);
        hookLogonButton(shell, textUser, textPassword, destinationId);
    }

    /**
     * 刚保存密码后又弹出同一项目的登录框，说明上一次登录失败，删除刚保存的密码。
     */
    private static void invalidateAfterFailedLogon(String destinationId) {
        Long savedAt = LAST_SAVED_AT.get(destinationId);
        if (savedAt == null) {
            return;
        }
        if (System.currentTimeMillis() - savedAt.longValue() > REOPEN_INVALIDATION_MS) {
            LAST_SAVED_AT.remove(destinationId);
            return;
        }
        LAST_SAVED_AT.remove(destinationId);
        SapLogonPasswordStore.clear(destinationId);
        log("logon failed for '" + destinationId + "', saved password removed");
    }

    /**
     * 带入该项目上次登录时保存的密码。
     *
     * <p>保存时记录的 username 与当前对话框中的用户名不一致时不带入，
     * 避免把其他账号的密码填进来；用户名一致或任意一方为空时才带入。</p>
     */
    private static void prefillPassword(Text textPassword, Text textUser, String destinationId) {
        if (textPassword == null || textPassword.isDisposed()) {
            return;
        }
        if (!textPassword.getText().isEmpty()) {
            return;
        }
        String savedPassword = SapLogonPasswordStore.getPassword(destinationId);
        if (savedPassword.isEmpty()) {
            return;
        }
        String savedUser = SapLogonPasswordStore.getUser(destinationId);
        String currentUser = textUser == null || textUser.isDisposed()
                ? "" : textUser.getText().trim();
        if (!savedUser.isEmpty() && !currentUser.isEmpty()
                && !savedUser.equalsIgnoreCase(currentUser)) {
            return;
        }
        textPassword.setText(savedPassword);
        textPassword.setSelection(savedPassword.length());
        log("password prefilled for '" + destinationId + "'");
    }

    /**
     * 记录「登录」按钮，并在密码框内容变化时持续缓存（对话框销毁前最后一次输入）。
     */
    private static void hookLogonButton(Shell shell, Text textUser, Text textPassword,
            String destinationId) {
        Button logonButton = findButton(shell, IDialogConstants.OK_ID);
        if (logonButton == null || logonButton.isDisposed() || CAPTURES.containsKey(logonButton)) {
            return;
        }
        LogonCapture capture = new LogonCapture(textUser, textPassword, destinationId);
        CAPTURES.put(logonButton, capture);
    }

    /**
     * 一次登录对话框的密码采集上下文。
     */
    private static final class LogonCapture {

        private final Text textUser;
        private final Text textPassword;
        private final String destinationId;
        private String cachedPassword = "";

        LogonCapture(Text textUser, Text textPassword, String destinationId) {
            this.textUser = textUser;
            this.textPassword = textPassword;
            this.destinationId = destinationId;
            if (textPassword != null && !textPassword.isDisposed()) {
                cachedPassword = textPassword.getText();
                ModifyListener cache = e -> cachedPassword = textPassword.getText();
                textPassword.addModifyListener(cache);
            }
        }

        void save() {
            String password = currentPassword();
            if (password.isEmpty()) {
                return;
            }
            String user = textUser == null || textUser.isDisposed()
                    ? "" : textUser.getText().trim();
            SapLogonPasswordStore.save(destinationId, user, password);
            LAST_SAVED_AT.put(destinationId, Long.valueOf(System.currentTimeMillis()));
            log("password saved for '" + destinationId + "' (length " + password.length() + ")");
        }

        private String currentPassword() {
            if (textPassword != null && !textPassword.isDisposed()) {
                cachedPassword = textPassword.getText();
            }
            return cachedPassword == null ? "" : cachedPassword;
        }
    }

    /**
     * 读取该项目（destination）的标识，取不到时返回空串。
     */
    private static String readDestinationId(Widget composite) {
        Object data = readField(composite, DESTINATION_DATA_FIELD);
        if (data == null) {
            return "";
        }
        Object id = invokeNoArg(data, "getId");
        return id instanceof String ? ((String) id).trim() : "";
    }

    /**
     * 恢复控件可编辑（Text / StyledText / TextViewer 三种形态）。
     */
    private static void makeEditable(Object target) {
        if (target instanceof Text) {
            makeEditable((Text) target);
        } else if (target instanceof StyledText) {
            makeEditable((StyledText) target);
        } else if (target instanceof TextViewer) {
            makeEditable(((TextViewer) target).getTextWidget());
        }
    }

    private static void makeEditable(Text text) {
        if (text == null || text.isDisposed()) {
            return;
        }
        if (!text.getEditable()) {
            text.setEditable(true);
        }
        if (!text.getEnabled()) {
            text.setEnabled(true);
        }
        restoreInputColors(text);
    }

    private static void makeEditable(StyledText text) {
        if (text == null || text.isDisposed()) {
            return;
        }
        if (!text.getEditable()) {
            text.setEditable(true);
        }
        if (!text.getEnabled()) {
            text.setEnabled(true);
        }
        restoreInputColors(text);
    }

    /**
     * 把 ADT 只读状态下的灰色文字 / 灰色背景恢复成普通输入框的配色。
     *
     * <p>ADT 关闭可编辑性时会把控件前景改成灰色（Windows 上只读输入框的背景
     * 也会画成灰色），只恢复可编辑性文字仍然是灰色。这里按当前主题的
     * 「列表前景 / 列表背景」重新着色，即普通可编辑输入框的颜色。</p>
     */
    private static void restoreInputColors(Control control) {
        if (control == null || control.isDisposed()) {
            return;
        }
        Display display = control.getDisplay();
        control.setForeground(display.getSystemColor(SWT.COLOR_LIST_FOREGROUND));
        control.setBackground(display.getSystemColor(SWT.COLOR_LIST_BACKGROUND));
    }

    private static Text asText(Object value) {
        return value instanceof Text ? (Text) value : null;
    }

    private static Widget findLogonComposite(Widget widget) {
        if (isLogonComposite(widget)) {
            return widget;
        }
        if (widget instanceof Composite) {
            for (Control child : ((Composite) widget).getChildren()) {
                Widget found = findLogonComposite(child);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static boolean isLogonComposite(Widget widget) {
        for (Class<?> type = widget.getClass(); type != null; type = type.getSuperclass()) {
            if (LOGON_COMPOSITE_CLASS.equals(type.getName())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 按 JFace 对话框按钮 ID 查找按钮（JFace 会把按钮 ID 作为 Integer 放在按钮的 data 上）。
     */
    private static Button findButton(Widget widget, int id) {
        if (widget instanceof Button) {
            Object data = widget.getData();
            if (data instanceof Integer && ((Integer) data).intValue() == id) {
                return (Button) widget;
            }
        }
        if (widget instanceof Composite) {
            for (Control child : ((Composite) widget).getChildren()) {
                Button found = findButton(child, id);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static Object readField(Object target, String name) {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException e) {
                // 继续向父类查找
            } catch (Throwable e) {
                return null;
            }
        }
        return null;
    }

    private static Object invokeNoArg(Object target, String methodName) {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                java.lang.reflect.Method method = type.getDeclaredMethod(methodName);
                method.setAccessible(true);
                return method.invoke(target);
            } catch (NoSuchMethodException e) {
                // 继续向父类查找
            } catch (Throwable e) {
                return null;
            }
        }
        return null;
    }

    private static String getDefaultUser() {
        Activator activator = Activator.getDefault();
        if (activator == null) {
            return "";
        }
        String value = activator.getPreferenceStore()
                .getString(PreferenceConstants.DEFAULT_LOGON_USER);
        return value == null ? "" : value.trim();
    }

    private static void log(String message) {
        try {
            Activator activator = Activator.getDefault();
            if (activator == null || activator.getBundle() == null) {
                return;
            }
            PluginLog.getLog()
                    .log(new Status(IStatus.INFO, Activator.PLUGIN_ID, "[logon] " + message));
        } catch (Throwable ignored) {
            // 日志失败不影响登录流程
        }
    }

    private static void logThrown(String where, Throwable t) {
        try {
            Activator activator = Activator.getDefault();
            if (activator == null || activator.getBundle() == null) {
                return;
            }
            PluginLog.getLog().log(new Status(IStatus.WARNING,
                    Activator.PLUGIN_ID, "[logon] " + where + " failed: " + t, t));
        } catch (Throwable ignored) {
            // 同上
        }
    }
}
