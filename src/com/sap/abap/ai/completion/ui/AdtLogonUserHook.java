package com.sap.abap.ai.completion.ui;

import java.lang.reflect.Field;

import org.eclipse.jface.text.TextViewer;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.StyledText;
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

/**
 * SAP 项目登录对话框中的用户名、Client、语言默认为只读（通常只能输入密码），本钩子
 * 让这些输入框可编辑，并可带入偏好设置中配置的默认用户名。
 *
 * <p>实现方式：在 Display 上注册 SWT.Show 过滤器，当 ADT 的登录对话框（重登录
 * LogonInputDialog 或新建项目向导）显示时，从控件树中找到
 * {@code com.sap.adt.destinations.ui.internal.logon.LogonDataComposite}，
 * 反射取出其中的 {@code textUser} / {@code textClient} / {@code textLanguage}
 * 控件（ADT 通过 {@code SWTUtil.setEditable} 关闭了可编辑性），重新打开可编辑，
 * 并写入默认用户名。</p>
 *
 * <p>该复合控件的输入框与 {@code IDestinationDataWritable} 双向绑定，因此修改后的
 * 用户名 / Client / 语言会随登录请求生效。这里不依赖任何 ADT 编译期依赖，全部通过
 * 控件实例与反射访问，ADT 版本变化导致找不到控件时静默跳过。</p>
 */
public final class AdtLogonUserHook {

    /** ADT 登录数据复合控件的完整类名（子类通过继承链匹配） */
    private static final String LOGON_COMPOSITE_CLASS =
            "com.sap.adt.destinations.ui.internal.logon.LogonDataComposite";

    /** 用户名输入框字段名 */
    private static final String USER_TEXT_FIELD = "textUser";

    /** Client 输入框字段名 */
    private static final String CLIENT_TEXT_FIELD = "textClient";

    /** 语言输入框字段名（TextViewer，实际控件为 StyledText） */
    private static final String LANGUAGE_TEXT_FIELD = "textLanguage";

    /** 标记该 Shell 已处理过，避免重复挂接 */
    private static final String APPLIED_KEY = "com.sap.abap.ai.completion.logonUserApplied";

    private static Listener showFilter;

    private AdtLogonUserHook() {
    }

    /**
     * 在当前 UI 线程安装全局 Show 过滤器（重复调用无副作用）。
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
                } catch (Throwable ignored) {
                    // 钩子失败不能影响 ADT 的登录流程
                }
            }
        };
        display.addFilter(SWT.Show, showFilter);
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
                } catch (Throwable ignored) {
                    // 同上，静默忽略
                }
            }
        });
    }

    private static void applyTo(Shell shell) {
        if (shell.isDisposed() || shell.getData(APPLIED_KEY) != null) {
            return;
        }
        Widget composite = findLogonComposite(shell);
        if (composite == null) {
            return;
        }
        Text textUser = asUserText(composite);
        if (textUser == null || textUser.isDisposed()) {
            return;
        }
        shell.setData(APPLIED_KEY, Boolean.TRUE);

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
    }

    /**
     * 恢复控件可编辑（Text / StyledText / TextViewer 三种形态）。
     */
    private static void makeEditable(Object target) {
        if (target instanceof Text) {
            Text text = (Text) target;
            if (text.isDisposed()) return;
            if (!text.getEditable()) text.setEditable(true);
            if (!text.getEnabled()) text.setEnabled(true);
        } else if (target instanceof StyledText) {
            StyledText text = (StyledText) target;
            if (text.isDisposed()) return;
            if (!text.getEditable()) text.setEditable(true);
            if (!text.getEnabled()) text.setEnabled(true);
        } else if (target instanceof TextViewer) {
            StyledText text = ((TextViewer) target).getTextWidget();
            if (text != null && !text.isDisposed()) {
                if (!text.getEditable()) text.setEditable(true);
                if (!text.getEnabled()) text.setEnabled(true);
            }
        }
    }

    private static Text asUserText(Widget composite) {
        Object value = readField(composite, USER_TEXT_FIELD);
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

    private static String getDefaultUser() {
        Activator activator = Activator.getDefault();
        if (activator == null) {
            return "";
        }
        String value = activator.getPreferenceStore()
                .getString(PreferenceConstants.DEFAULT_LOGON_USER);
        return value == null ? "" : value.trim();
    }
}
