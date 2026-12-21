package com.sap.abap.ai.completion.ui;

import org.eclipse.jface.preference.IPreferenceStore;

import com.sap.abap.ai.completion.Activator;

/**
 * 按 SAP 项目（ADT destination）保存登录信息，供下次打开该项目时预填密码。
 *
 * <p>数据存放在插件偏好存储中，键分别为
 * {@code sapLogonPassword.<destinationId>} 与 {@code sapLogonUser.<destinationId>}，
 * 因此每个项目（destination）各自独立，互不影响。同时记录用户名，用于避免把
 * A 用户的密码填到 B 用户的登录框里。</p>
 *
 * <p>注意：偏好存储位于工作区 {@code .metadata/.plugins/org.eclipse.core.runtime/.settings/}
 * 下，为明文保存，与「SAP 连接配置」页保存连接密码的方式一致。</p>
 */
final class SapLogonPasswordStore {

    private static final String PASSWORD_PREFIX = "sapLogonPassword.";
    private static final String USER_PREFIX = "sapLogonUser.";

    private SapLogonPasswordStore() {
    }

    /**
     * 读取指定项目保存的密码，未保存时返回空串。
     */
    static String getPassword(String destinationId) {
        return get(PASSWORD_PREFIX + normalize(destinationId));
    }

    /**
     * 读取保存密码时对应的用户名，未保存时返回空串。
     */
    static String getUser(String destinationId) {
        return get(USER_PREFIX + normalize(destinationId));
    }

    /**
     * 登录成功后保存该项目的用户名与密码。
     */
    static void save(String destinationId, String user, String password) {
        IPreferenceStore store = store();
        if (store == null || destinationId == null || destinationId.trim().isEmpty()) {
            return;
        }
        String suffix = normalize(destinationId);
        store.setValue(PASSWORD_PREFIX + suffix, password == null ? "" : password);
        store.setValue(USER_PREFIX + suffix, user == null ? "" : user.trim());
    }

    /**
     * 删除指定项目保存的密码（登录失败时回滚）。
     */
    static void clear(String destinationId) {
        IPreferenceStore store = store();
        if (store == null || destinationId == null || destinationId.trim().isEmpty()) {
            return;
        }
        String suffix = normalize(destinationId);
        store.setValue(PASSWORD_PREFIX + suffix, "");
        store.setValue(USER_PREFIX + suffix, "");
    }

    private static String get(String key) {
        IPreferenceStore store = store();
        if (store == null) {
            return "";
        }
        String value = store.getString(key);
        return value == null ? "" : value;
    }

    private static String normalize(String destinationId) {
        return destinationId == null ? "" : destinationId.trim();
    }

    private static IPreferenceStore store() {
        Activator activator = Activator.getDefault();
        return activator == null ? null : activator.getPreferenceStore();
    }
}
