package com.sap.abap.ai.completion.preferences;

import org.eclipse.core.runtime.preferences.AbstractPreferenceInitializer;
import org.eclipse.jface.preference.IPreferenceStore;

import com.sap.abap.ai.completion.Activator;

public class PreferenceInitializer extends AbstractPreferenceInitializer {

    @Override
    public void initializeDefaultPreferences() {
        IPreferenceStore store = Activator.getDefault().getPreferenceStore();

        store.setDefault(PreferenceConstants.API_BASE_URL, PreferenceConstants.DEFAULT_API_BASE_URL);
        store.setDefault(PreferenceConstants.API_MODEL, PreferenceConstants.DEFAULT_API_MODEL);
        store.setDefault(PreferenceConstants.API_KEY, "");
        store.setDefault(PreferenceConstants.MAX_TOKENS, PreferenceConstants.DEFAULT_MAX_TOKENS);
        store.setDefault(PreferenceConstants.TEMPERATURE, PreferenceConstants.DEFAULT_TEMPERATURE);

        store.setDefault(PreferenceConstants.PLUGIN_ENABLED, PreferenceConstants.DEFAULT_PLUGIN_ENABLED);
        store.setDefault(PreferenceConstants.AUTO_COMPLETION_ENABLED, PreferenceConstants.DEFAULT_AUTO_COMPLETION_ENABLED);
        store.setDefault(PreferenceConstants.RECENTLY_MODIFIED_ON_SAVE_ENABLED,
                PreferenceConstants.DEFAULT_RECENTLY_MODIFIED_ON_SAVE_ENABLED);
        store.setDefault(PreferenceConstants.RECENTLY_MODIFIED_MAX_ENTRIES,
                PreferenceConstants.DEFAULT_RECENTLY_MODIFIED_MAX_ENTRIES);
        store.setDefault(PreferenceConstants.AUTO_COMPLETE_DELAY, PreferenceConstants.DEFAULT_AUTO_COMPLETE_DELAY);
        store.setDefault(PreferenceConstants.PLUGIN_LANGUAGE,
                PreferenceConstants.DEFAULT_PLUGIN_LANGUAGE);

        store.setDefault(PreferenceConstants.COMPLETION_COLOR, PreferenceConstants.DEFAULT_COMPLETION_COLOR);
        store.setDefault(PreferenceConstants.MANUAL_COMPLETION_MODE, PreferenceConstants.DEFAULT_MANUAL_COMPLETION_MODE);
        store.setDefault(PreferenceConstants.OVERLAY_OPACITY, PreferenceConstants.DEFAULT_OVERLAY_OPACITY);
        store.setDefault(PreferenceConstants.COMPLETION_DISPLAY_TYPE,
                PreferenceConstants.DEFAULT_COMPLETION_DISPLAY_TYPE);

        store.setDefault(PreferenceConstants.SKILL_ENABLED,
                PreferenceConstants.DEFAULT_SKILL_ENABLED);
        store.setDefault(PreferenceConstants.SKILL_DIR, PreferenceConstants.DEFAULT_SKILL_DIR);
        store.setDefault(PreferenceConstants.SYSTEM_PROMPT, PreferenceConstants.DEFAULT_SYSTEM_PROMPT);

        store.setDefault(PreferenceConstants.PARENT_PROGRAM_RESOLUTION_ENABLED,
                PreferenceConstants.DEFAULT_PARENT_PROGRAM_RESOLUTION_ENABLED);
        store.setDefault(PreferenceConstants.ABAP_SEARCH_DEPTH,
                PreferenceConstants.DEFAULT_ABAP_SEARCH_DEPTH);
        store.setDefault(PreferenceConstants.MAX_CONTEXT_CHARS,
                PreferenceConstants.DEFAULT_MAX_CONTEXT_CHARS);

        store.setDefault(PreferenceConstants.WORKSPACE_CODE_REFERENCE_ENABLED,
                PreferenceConstants.DEFAULT_WORKSPACE_CODE_REFERENCE_ENABLED);
        store.setDefault(PreferenceConstants.MAX_WORKSPACE_CODE_CHARS,
                PreferenceConstants.DEFAULT_MAX_WORKSPACE_CODE_CHARS);
        store.setDefault(PreferenceConstants.WORKSPACE_CODE_FILE_LIMIT,
                PreferenceConstants.DEFAULT_WORKSPACE_CODE_FILE_LIMIT);

        store.setDefault(PreferenceConstants.INTERFACE_LOG_LEVEL,
                PreferenceConstants.DEFAULT_INTERFACE_LOG_LEVEL);

        store.setDefault(PreferenceConstants.PROMPT_CACHE_ENABLED,
                PreferenceConstants.DEFAULT_PROMPT_CACHE_ENABLED);

        // === Auto Completion Trigger Characters ===
        store.setDefault(PreferenceConstants.AUTO_COMPLETE_TRIGGER_CHARS,
                TriggerChar.defaultsJson());

        // === AI Multi-Connection Settings ===
        store.setDefault(PreferenceConstants.AI_CONNECTIONS, "");
        store.setDefault(PreferenceConstants.AI_DEFAULT_CONNECTION_NAME, "");

        // === SAP 项目登录 ===
        store.setDefault(PreferenceConstants.DEFAULT_LOGON_USER, "");

        // === SAP 连接配置(JCo) ===
        store.setDefault(PreferenceConstants.SAP_HOST, "");
        store.setDefault(PreferenceConstants.SAP_SYSTEM_NUMBER,
                PreferenceConstants.DEFAULT_SAP_SYSTEM_NUMBER);
        store.setDefault(PreferenceConstants.SAP_CLIENT,
                PreferenceConstants.DEFAULT_SAP_CLIENT);
        store.setDefault(PreferenceConstants.SAP_LANGUAGE,
                PreferenceConstants.DEFAULT_SAP_LANGUAGE);
        store.setDefault(PreferenceConstants.SAP_USER, "");
        store.setDefault(PreferenceConstants.SAP_PASSWORD, "");
        store.setDefault(PreferenceConstants.SAP_NATIVE_LIB_DIR, "");
    }
}
