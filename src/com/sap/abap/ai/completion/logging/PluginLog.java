package com.sap.abap.ai.completion.logging;

import org.eclipse.core.runtime.ILog;
import org.eclipse.core.runtime.ILogListener;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Platform;
import org.osgi.framework.Bundle;

import com.sap.abap.ai.completion.Activator;
import com.sap.abap.ai.completion.preferences.AIConfiguration;

/**
 * 受日志级别控制的插件平台日志入口。
 *
 * <p>插件的所有诊断输出（Eclipse Error Log / .metadata/.log）都经由本类：
 * 当首选项「接口日志 → 日志级别」为 0（不记录日志）时，写入被直接丢弃，
 * 不再产生任何 Error Log 记录；级别为 1 / 2 时照常写入。</p>
 *
 * <p>{@link #getLog()} 返回一个包装过的 {@link ILog}，因此调用方可以继续
 * 使用 {@code PluginLog.getLog().log(new Status(...))} 的原有写法。</p>
 */
public final class PluginLog {

    /** 真实平台日志（本类直接使用，绕过级别判断）。 */
    private static final ILog REAL =
            Platform.getLog(Platform.getBundle(Activator.PLUGIN_ID));

    private static final ILog GUARDED = new GuardedLog();

    private PluginLog() {
    }

    /** 受日志级别控制的 {@link ILog}，级别为 0 时所有写入被丢弃。 */
    public static ILog getLog() {
        return GUARDED;
    }

    /** 当前是否允许写平台日志（日志级别 &gt;= 1）。 */
    public static boolean isEnabled() {
        try {
            return AIConfiguration.isInterfaceLogNormalEnabled();
        } catch (Throwable t) {
            // 偏好未就绪时按"不记录"处理
            return false;
        }
    }

    private static final class GuardedLog implements ILog {

        @Override
        public void addLogListener(ILogListener listener) {
            if (REAL != null) {
                REAL.addLogListener(listener);
            }
        }

        @Override
        public Bundle getBundle() {
            return REAL != null ? REAL.getBundle() : Platform.getBundle(Activator.PLUGIN_ID);
        }

        @Override
        public void log(IStatus status) {
            if (status == null || !isEnabled() || REAL == null) {
                return;
            }
            REAL.log(status);
        }

        @Override
        public void removeLogListener(ILogListener listener) {
            if (REAL != null) {
                REAL.removeLogListener(listener);
            }
        }
    }
}
