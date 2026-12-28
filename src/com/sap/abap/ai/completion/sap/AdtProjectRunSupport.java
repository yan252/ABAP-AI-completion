package com.sap.abap.ai.completion.sap;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.Status;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunchConfiguration;
import org.eclipse.debug.core.ILaunchConfigurationType;
import org.eclipse.debug.core.ILaunchConfigurationWorkingCopy;
import org.eclipse.debug.core.ILaunchManager;
import org.osgi.framework.Bundle;

import com.sap.abap.ai.completion.Activator;
import com.sap.abap.ai.completion.logging.PluginLog;

/**
 * 用"另一个已有 SAP ADT 项目"的连接运行 ABAP 程序。
 *
 * <p>ADT 的 F8 只能使用当前编辑器所属项目的连接。若代码维护在 Client 150、
 * 测试在 Client 130，通常是同一个 SAP 系统建了两个 SAP 项目。这里按
 * "服务地址相同"筛选出同系统的其它项目，并用该项目的连接运行程序。</p>
 *
 * <p>运行方式与 ADT 原生 F8 相同：创建/复用 ADT 的 SAP GUI 启动配置
 * （{@code com.sap.adt.sapgui.ui.launchConfigurationType}），
 * 属性为 PROJECT_NAME / OBJECT_NAME / OBJECT_TYPE / OBJECT_URI / WB_ACTION，
 * 因此在目标项目的连接（及其登录对话框）中打开并执行程序。</p>
 */
public final class AdtProjectRunSupport {

    /** ADT SAP GUI 启动配置属性（与 ADT 自身使用的名称一致）。 */
    public static final String ATTR_PROJECT_NAME = "PROJECT_NAME";
    public static final String ATTR_OBJECT_NAME = "OBJECT_NAME";
    public static final String ATTR_OBJECT_TYPE = "OBJECT_TYPE";
    public static final String ATTR_OBJECT_URI = "OBJECT_URI";
    public static final String ATTR_WB_ACTION = "WB_ACTION";

    private static final String LAUNCH_TYPE_ID = "com.sap.adt.sapgui.ui.launchConfigurationType";
    private static final String BUNDLE_ADT_PROJECT = "com.sap.adt.project";
    private static final String CLS_CORE_PROJECT = "com.sap.adt.project.IAdtCoreProject";
    /** 记住"代码项目 → 运行项目"选择的偏好键前缀。 */
    private static final String PREF_RUN_PROJECT_PREFIX = "runOnClient.runProject.";

    private AdtProjectRunSupport() {
    }

    /**
     * 读取上次为某个代码项目选择的运行项目。
     *
     * @return 未保存过时返回空串
     */
    public static String getRememberedRunProject(String codeProjectName) {
        if (codeProjectName == null || codeProjectName.isEmpty()) {
            return "";
        }
        try {
            org.eclipse.jface.preference.IPreferenceStore store =
                    Activator.staticGetPreferenceStore();
            if (store == null) {
                return "";
            }
            String value = store.getString(PREF_RUN_PROJECT_PREFIX + codeProjectName);
            return value == null ? "" : value.trim();
        } catch (Throwable t) {
            log("getRememberedRunProject failed: " + t);
            return "";
        }
    }

    /** 记住某个代码项目选择的运行项目（下次默认选中）。 */
    public static void rememberRunProject(String codeProjectName, String runProjectName) {
        if (codeProjectName == null || codeProjectName.isEmpty()
                || runProjectName == null || runProjectName.isEmpty()) {
            return;
        }
        try {
            org.eclipse.jface.preference.IPreferenceStore store =
                    Activator.staticGetPreferenceStore();
            if (store == null) {
                return;
            }
            store.setValue(PREF_RUN_PROJECT_PREFIX + codeProjectName, runProjectName);
            log("remembered run project " + runProjectName + " for " + codeProjectName);
        } catch (Throwable t) {
            log("rememberRunProject failed: " + t);
        }
    }

    /**
     * 返回与当前项目"服务地址相同"的已打开 SAP 项目（含当前项目本身，当前项目排第一）。
     */
    public static List<IProject> findProjectsOnSameServer(IProject current) {
        List<IProject> result = new ArrayList<>();
        if (current != null) {
            result.add(current);
        }
        String currentAddress = serverAddress(current);
        if (currentAddress.isEmpty()) {
            log("current project has no server address, only the current project is offered");
            return result;
        }
        for (IProject project : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
            if (project == null || !project.isOpen() || project.equals(current)) {
                continue;
            }
            if (!isAdtProject(project)) {
                continue;
            }
            if (currentAddress.equals(serverAddress(project))) {
                result.add(project);
            }
        }
        return result;
    }

    /** 项目是否是 SAP ADT 项目。 */
    public static boolean isAdtProject(IProject project) {
        return coreProject(project) != null;
    }

    /**
     * 项目的服务地址（优先应用服务器主机，其次消息服务器 + 登录组）。
     *
     * @return 无法读取时返回空串
     */
    public static String serverAddress(IProject project) {
        try {
            Object coreProject = coreProject(project);
            if (coreProject == null) {
                return "";
            }
            Object destination = invoke(coreProject, "getDestinationData");
            if (destination == null) {
                destination = invoke(coreProject, "getEffectiveDestinationData");
            }
            if (destination == null) {
                return "";
            }
            Object systemConfiguration = invoke(destination, "getSystemConfiguration");
            if (systemConfiguration == null) {
                return "";
            }
            String server = str(invoke(systemConfiguration, "getServer"));
            if (!server.isEmpty()) {
                return server.toLowerCase(java.util.Locale.ROOT);
            }
            String messageServer = str(invoke(systemConfiguration, "getMessageServer"));
            if (!messageServer.isEmpty()) {
                return (messageServer + "|"
                        + str(invoke(systemConfiguration, "getGroup")))
                        .toLowerCase(java.util.Locale.ROOT);
            }
        } catch (Throwable t) {
            log("serverAddress(" + (project == null ? "null" : project.getName())
                    + ") failed: " + t);
        }
        return "";
    }

    /**
     * 在指定 SAP 项目的连接中运行 ABAP 对象（等同该项目的 F8）。
     *
     * @param target 目标 SAP 项目
     * @param objectName 对象名（如 ZTEST）
     * @param objectType 对象类型（如 PROG/P）
     * @param objectUri 对象 ADT URI
     * @param wbAction 工作台动作，运行时为 EXECUTE
     */
    public static void runInProject(IProject target, String objectName, String objectType,
            String objectUri, String wbAction) throws Exception {
        if (target == null) {
            throw new IllegalArgumentException("No target SAP project selected.");
        }
        ILaunchManager launchManager = DebugPlugin.getDefault().getLaunchManager();
        ILaunchConfigurationType type =
                launchManager.getLaunchConfigurationType(LAUNCH_TYPE_ID);
        if (type == null) {
            throw new IllegalStateException(
                    "ADT launch configuration type is not available.");
        }
        ILaunchConfiguration configuration = findExisting(launchManager, type,
                target.getName(), objectUri);
        if (configuration == null) {
            configuration = type.newInstance(null,
                    "Run " + objectName + " (" + target.getName() + ")");
        }
        ILaunchConfigurationWorkingCopy workingCopy = configuration.getWorkingCopy();
        workingCopy.setAttribute(ATTR_PROJECT_NAME, target.getName());
        workingCopy.setAttribute(ATTR_OBJECT_NAME, objectName);
        workingCopy.setAttribute(ATTR_OBJECT_TYPE, objectType);
        workingCopy.setAttribute(ATTR_OBJECT_URI, objectUri);
        workingCopy.setAttribute(ATTR_WB_ACTION, wbAction);
        log("launching " + objectName + " in project " + target.getName()
                + " (uri=" + objectUri + ")");
        workingCopy.launch(ILaunchManager.RUN_MODE, new NullProgressMonitor());
    }

    private static ILaunchConfiguration findExisting(ILaunchManager launchManager,
            ILaunchConfigurationType type, String projectName, String objectUri) {
        try {
            for (ILaunchConfiguration configuration : launchManager
                    .getLaunchConfigurations(type)) {
                if (projectName.equals(configuration.getAttribute(ATTR_PROJECT_NAME, ""))
                        && objectUri.equals(configuration.getAttribute(ATTR_OBJECT_URI, ""))) {
                    return configuration;
                }
            }
        } catch (Throwable t) {
            log("findExisting launch configuration failed: " + t);
        }
        return null;
    }

    private static Object coreProject(IProject project) {
        if (project == null) {
            return null;
        }
        try {
            Bundle bundle = Platform.getBundle(BUNDLE_ADT_PROJECT);
            if (bundle == null) {
                return null;
            }
            Class<?> coreProjectClass = bundle.loadClass(CLS_CORE_PROJECT);
            return project.getAdapter(coreProjectClass);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object invoke(Object target, String methodName) {
        if (target == null) {
            return null;
        }
        try {
            Method method = target.getClass().getMethod(methodName);
            return method.invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String str(Object value) {
        return value instanceof String ? ((String) value).trim() : "";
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
