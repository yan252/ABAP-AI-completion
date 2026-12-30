package com.sap.abap.ai.completion.recent;

/**
 * "最近修改" store 里的一条记录（纯数据类）。
 *
 * <p>记录时一次性保存显示所需的全部信息（名称/类型/URI/描述/可展开标志），
 * 之后显示节点时直接使用这些字段，不再访问 SAP。</p>
 */
public final class RecentlyModifiedEntry {

    private final String projectName;
    private final String name;
    private final String type;
    private final long timestamp;
    private final String filePath;
    private final String uri;
    /** 对象描述（记录时保存，可为空）。 */
    private final String description;
    /** 该类型对象在 ADT 对象树中是否可展开（记录时保存）。 */
    private final boolean expandable;

    public RecentlyModifiedEntry(String projectName, String name, String type,
            long timestamp, String filePath, String uri,
            String description, boolean expandable) {
        this.projectName = projectName;
        this.name = name;
        this.type = type;
        this.timestamp = timestamp;
        this.filePath = filePath;
        this.uri = uri;
        this.description = description;
        this.expandable = expandable;
    }

    public String getProjectName() {
        return projectName;
    }

    public String getName() {
        return name;
    }

    public String getType() {
        return type;
    }

    public long getTimestamp() {
        return timestamp;
    }

    public String getFilePath() {
        return filePath;
    }

    public String getUri() {
        return uri;
    }

    public String getDescription() {
        return description;
    }

    public boolean isExpandable() {
        return expandable;
    }

    @Override
    public String toString() {
        return name + " (" + type + ")";
    }
}
