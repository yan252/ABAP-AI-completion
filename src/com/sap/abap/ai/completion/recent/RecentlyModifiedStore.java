package com.sap.abap.ai.completion.recent;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.ILog;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.Status;
import org.osgi.framework.Bundle;

import com.sap.abap.ai.completion.Activator;
import com.sap.abap.ai.completion.preferences.PreferenceConstants;
import com.sap.abap.ai.completion.logging.PluginLog;

/**
 * "最近修改" 本地存储：按项目名分组，持久化到工作区 .metadata 下。
 *
 * <p>格式（一行一条，竖线分隔）：</p>
 * <pre>projectName|objectName|type|timestamp|filePath|uri|description|expandable</pre>
 * <p>后两个字段（description / expandable）为 v1.2.110 起新增，旧文件缺少这两列时
 * 按空描述、类型默认值处理。</p>
 */
public final class RecentlyModifiedStore {

    private static final String LINE_SEP = "\n";
    private static final String FIELD_SEP = "|";

    private static final ILog LOG = PluginLog.getLog();

    private static volatile RecentlyModifiedStore INSTANCE;

    /** 按项目名分组的条目列表（队首 = 最近修改）。 */
    private final Map<String, List<RecentlyModifiedEntry>> projectEntries = new HashMap<>();

    private RecentlyModifiedStore() {
        load();
    }

    public static synchronized RecentlyModifiedStore getInstance() {
        if (INSTANCE == null) INSTANCE = new RecentlyModifiedStore();
        return INSTANCE;
    }

    // ==================== API ====================

    public synchronized boolean hasEntries(String projectName) {
        return !getEntries(projectName).isEmpty();
    }

    /** 返回该项目下的条目（队首 = 最近修改）。只读。 */
    public synchronized List<RecentlyModifiedEntry> getEntries(String projectName) {
        List<RecentlyModifiedEntry> list = projectEntries.get(projectName);
        return list == null ? Collections.emptyList() : new ArrayList<>(list);
    }

    /** 该项目下是否已记录指定对象（按 name + type 判定，与 add 的去重规则一致）。 */
    public synchronized boolean contains(String projectName, String name, String type) {
        List<RecentlyModifiedEntry> list = projectEntries.get(projectName);
        if (list == null || name == null) return false;
        for (RecentlyModifiedEntry entry : list) {
            if (entry.getName().equals(name)
                    && (type == null || type.equals(entry.getType()))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 该项目下是否已记录同名对象（忽略 type）。
     *
     * <p>同一对象可能以不同 type 记录（如类的 Global Class 页 CLAS/OC 与
     * Local Types 页 CLAS/I），按名称判断可避免 "Show In / Link with Editor"
     * 反复新增重复条目。</p>
     */
    public synchronized boolean containsName(String projectName, String name) {
        List<RecentlyModifiedEntry> list = projectEntries.get(projectName);
        if (list == null || name == null) return false;
        for (RecentlyModifiedEntry entry : list) {
            if (entry.getName().equals(name)) return true;
        }
        return false;
    }

    /**
     * 记录一次保存：存在则移除旧条目再插到队首（"移动到最前"）。
     * 类型过滤由调用方负责（这里只做存储 + 去重 + 截断）。
     */
    public synchronized void add(IProject project, String name, String type,
            String filePath, String uri, String description, boolean expandable) {
        if (project == null) return;
        add(project.getName(), name, type, filePath, uri, description, expandable);
    }

    /** 从指定项目下移除匹配条目（按 name + type）。 */
    public synchronized void remove(String projectName, String name, String type) {
        List<RecentlyModifiedEntry> list = projectEntries.get(projectName);
        if (list == null) return;
        list.removeIf(e -> e.getName().equals(name)
                && (type == null || type.isEmpty() || type.equals(e.getType())));
        if (list.isEmpty()) projectEntries.remove(projectName);
        save();
    }

    /** 按项目清空全部条目。 */
    public synchronized void clearProject(String projectName) {
        projectEntries.remove(projectName);
        save();
    }

    /** 按项目名添加（内部使用）。 */
    private synchronized void add(String projectName, String name, String type,
            String filePath, String uri, String description, boolean expandable) {
        List<RecentlyModifiedEntry> list = projectEntries.computeIfAbsent(
                projectName, k -> new ArrayList<>());

        // 去重：同 name+type+filePath 视为同一个对象
        list.removeIf(e -> e.getName().equals(name)
                && (type == null || type.equals(e.getType())));

        RecentlyModifiedEntry entry = new RecentlyModifiedEntry(
                projectName, name, type, System.currentTimeMillis(), filePath, uri,
                description, expandable);
        list.add(0, entry);

        trimList(list, getMaxEntries());

        save();
    }

    /** 配置的每个项目最大保留条数（默认 10，最小 1）。 */
    public static int getMaxEntries() {
        try {
            int max = Activator.getDefault().getPreferenceStore()
                    .getInt(PreferenceConstants.RECENTLY_MODIFIED_MAX_ENTRIES);
            return Math.max(1, max);
        } catch (Throwable t) {
            return PreferenceConstants.DEFAULT_RECENTLY_MODIFIED_MAX_ENTRIES;
        }
    }

    /**
     * 把所有项目的条目裁剪到当前配置的最大条数（移除最旧的对象）。
     *
     * @return 受影响（有裁减）的项目名列表，用于刷新 Project Explorer
     */
    public synchronized List<String> trimAllToMax() {
        int max = getMaxEntries();
        List<String> affected = new ArrayList<>();
        for (Map.Entry<String, List<RecentlyModifiedEntry>> e : projectEntries.entrySet()) {
            List<RecentlyModifiedEntry> list = e.getValue();
            if (list.size() > max) {
                trimList(list, max);
                affected.add(e.getKey());
            }
        }
        if (!affected.isEmpty()) save();
        return affected;
    }

    private static void trimList(List<RecentlyModifiedEntry> list, int max) {
        if (list.size() > max) {
            list.subList(max, list.size()).clear();
        }
    }

    // ==================== 持久化 ====================

    private File getStorageFile() {
        try {
            Path metadata = ResourcesPlugin.getWorkspace().getRoot()
                    .getLocation().toPath().resolve(".metadata");
            Path dir = metadata.resolve(".plugins").resolve(Activator.PLUGIN_ID);
            Files.createDirectories(dir);
            return dir.resolve("recentlyModified.txt").toFile();
        } catch (IOException e) {
            return null;
        }
    }

    private synchronized void load() {
        File file = getStorageFile();
        if (file == null || !file.exists()) return;

        try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
            String line;
            Map<String, List<RecentlyModifiedEntry>> loaded = new LinkedHashMap<>();
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] parts = line.split("\\" + FIELD_SEP, -1);
                if (parts.length < 5) continue;
                String projectName = parts[0];
                String name = parts[1];
                String type = parts[2];
                long timestamp;
                try { timestamp = Long.parseLong(parts[3]); }
                catch (NumberFormatException ignored) { continue; }
                String filePath = parts[4];
                String uri = parts.length >= 6 ? parts[5] : null;
                // v1.2.110 新增：描述 + 可展开标志（旧文件没有这两列 → 空/默认）
                String description = parts.length >= 7 ? parts[6] : null;
                boolean expandable = parts.length >= 8 && "1".equals(parts[7]);

                List<RecentlyModifiedEntry> list = loaded.computeIfAbsent(
                        projectName, k -> new ArrayList<>());
                list.add(new RecentlyModifiedEntry(
                        projectName, name, type, timestamp, filePath, uri,
                        description, expandable));
            }
            projectEntries.clear();
            projectEntries.putAll(loaded);
        } catch (IOException e) {
            logWarn("load failed: " + e.getMessage());
        }
    }

    private synchronized void save() {
        File file = getStorageFile();
        if (file == null) return;
        try (BufferedWriter writer = new BufferedWriter(new FileWriter(file))) {
            for (Map.Entry<String, List<RecentlyModifiedEntry>> e : projectEntries.entrySet()) {
                for (RecentlyModifiedEntry entry : e.getValue()) {
                    writer.write(entry.getProjectName());
                    writer.write(FIELD_SEP);
                    writer.write(entry.getName());
                    writer.write(FIELD_SEP);
                    writer.write(nullSafe(entry.getType()));
                    writer.write(FIELD_SEP);
                    writer.write(String.valueOf(entry.getTimestamp()));
                    writer.write(FIELD_SEP);
                    writer.write(nullSafe(entry.getFilePath()));
                    writer.write(FIELD_SEP);
                    writer.write(nullSafe(entry.getUri()));
                    writer.write(FIELD_SEP);
                    writer.write(sanitize(entry.getDescription()));
                    writer.write(FIELD_SEP);
                    writer.write(entry.isExpandable() ? "1" : "0");
                    writer.write(LINE_SEP);
                }
            }
            writer.flush();
        } catch (IOException e) {
            logWarn("save failed: " + e.getMessage());
        }
    }

    private static String nullSafe(String s) {
        return s == null ? "" : s;
    }

    /** 描述中不能出现字段分隔符/换行，否则会破坏单行存储格式。 */
    private static String sanitize(String s) {
        if (s == null) return "";
        return s.replace(FIELD_SEP, " ").replace("\r", " ").replace("\n", " ");
    }

    private static void logWarn(String msg) {
        LOG.log(new Status(IStatus.WARNING, Activator.PLUGIN_ID,
                "[RecentlyModified] " + msg));
    }
}
