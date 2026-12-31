package com.sap.abap.ai.completion.recent;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.ILog;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Path;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.Status;
import org.osgi.framework.Bundle;

import com.sap.abap.ai.completion.Activator;
import com.sap.abap.ai.completion.logging.PluginLog;

/**
 * 通过反射构造 ADT 原生的 Repository Object 树节点。
 *
 * <p>反射路径：</p>
 * <pre>
 *   1. 如果 uri 为空，尝试从 filePath 构造 URI（无远程调用）
 *   2. RepositoryObjectListItem ← IRepositoryObject 实现（跨类继承链反射设字段）
 *   3. AbapRepositoryObjectGenericNode(IProject, IRepositoryObject)
 *   4. ADT semanticfs provider 自动接管显示/双击/子节点展开
 * </pre>
 */
public final class AdtNodeFactory {

    private static final ILog LOG = PluginLog.getLog();

    private static final String BUNDLE_RIS_SEARCH = "com.sap.adt.ris.search";
    private static final String BUNDLE_PROJECT_EXPLORER_UI = "com.sap.adt.projectexplorer.ui";
    private static final String BUNDLE_TOOLS_CORE = "com.sap.adt.tools.core";
    private static final String BUNDLE_ADT_PROJECT = "com.sap.adt.project";
    private static final String CLS_ADT_CORE_PROJECT = "com.sap.adt.project.IAdtCoreProject";
    private static final String BUNDLE_ADT_DESTINATIONS = "com.sap.adt.destinations";
    private static final String CLS_LOGON_SERVICE_FACTORY =
            "com.sap.adt.destinations.logon.AdtLogonServiceFactory";
    private static final String CLS_LOGON_SERVICE =
            "com.sap.adt.destinations.logon.IAdtLogonService";

    private static final String CLS_URI_MAPPING_FACTORY =
            "com.sap.adt.tools.core.urimapping.AdtUriMappingServiceFactory";
    private static final String CLS_URI_MAPPING_SERVICE =
            "com.sap.adt.tools.core.urimapping.IAdtUriMappingService";

    private static final String CLS_REPOSITORY_OBJECT_LIST_ITEM =
            "com.sap.adt.ris.search.repositoryservice.RepositoryObjectListItem";
    private static final String CLS_REPOSITORY_OBJECT =
            "com.sap.adt.ris.search.repositoryservice.IRepositoryObject";
    // 收藏夹(VirtualFolder)用的是 AbapRepositoryObjectGenericLaunchableNode
    // （实现 ILaunchableNode），不是 AbapRepositoryObjectGenericNode。
    // 实测用基类节点时 PROG/I 展开返回空树，换成 Launchable 子类后与收藏夹行为一致。
    private static final String CLS_ABAP_NODE =
            "com.sap.adt.projectexplorer.ui.internal.node.AbapRepositoryObjectGenericLaunchableNode";
    private static final String CLS_ABAP_NODE_BASE =
            "com.sap.adt.projectexplorer.ui.internal.node.AbapRepositoryObjectGenericNode";

    /** 文件扩展名 → ADT URI 基础路径映射（小写对象名 + /source/main）。 */
    private static final Map<String, String> EXT_TO_URI_BASE = new HashMap<>();
    static {
        // 注意：程序的工作区路径是 .adt/programs/programs/{name}/{name}.asprog，
        // 对应 URI 必须也是 programs/programs 两级，否则 ADT 找不到处理器
        // （报 "<uri>" is not installed.）。
        EXT_TO_URI_BASE.put(".asprog", "/sap/bc/adt/programs/programs/");
        EXT_TO_URI_BASE.put(".asinc",  "/sap/bc/adt/programs/includes/");
        EXT_TO_URI_BASE.put(".asclas", "/sap/bc/adt/oo/classes/");
        EXT_TO_URI_BASE.put(".asintf", "/sap/bc/adt/oo/interfaces/");
        EXT_TO_URI_BASE.put(".asfunc", "/sap/bc/adt/functions/groups/");
        EXT_TO_URI_BASE.put(".astabl", "/sap/bc/adt/ddic/tables/");
        // 新版 ADT 的数据库表(TABL/DT)工作区路径是 .adt/wbobj2/dictionary/tabldt/{name}/，
        // URI 与之一致（source 关系见 .aptabldt 中的 sourceUri="./{name}/source/main"）。
        EXT_TO_URI_BASE.put(".astabldt", "/sap/bc/adt/wbobj2/dictionary/tabldt/");
        EXT_TO_URI_BASE.put(".asstru", "/sap/bc/adt/ddic/structures/");
        EXT_TO_URI_BASE.put(".asdom",  "/sap/bc/adt/ddic/domains/");
        EXT_TO_URI_BASE.put(".asdtel", "/sap/bc/adt/ddic/datatypes/");
        EXT_TO_URI_BASE.put(".asls",   "/sap/bc/adt/lockobjects/");
        EXT_TO_URI_BASE.put(".asauth", "/sap/bc/adt/objects/");
    }

    private AdtNodeFactory() {
    }

    /**
     * 检查 SAP ADT 项目当前是否已登录。
     *
     * <p>使用 ADT 自己的 {@code IAdtLogonService.isLoggedOn(destinationId)}——
     * 纯本地状态查询，不产生任何后端调用。</p>
     *
     * @return 已登录返回 true；未登录返回 false；无法判定（ADT 缺失/非 ADT 项目）
     *         时返回 true，避免误把节点隐藏
     */
    public static boolean isProjectLoggedOn(IProject project) {
        if (project == null || !project.isAccessible()) return false;
        try {
            Class<?> coreProjectClass = loadClass(BUNDLE_ADT_PROJECT, CLS_ADT_CORE_PROJECT);
            if (coreProjectClass == null) return true;
            Object coreProject = project.getAdapter(coreProjectClass);
            if (coreProject == null) return true;

            Object destinationId = invokeNoArg(coreProject, "getDestinationId");
            if (!(destinationId instanceof String) || ((String) destinationId).isEmpty()) {
                return true;
            }
            Class<?> factoryClass = loadClass(BUNDLE_ADT_DESTINATIONS, CLS_LOGON_SERVICE_FACTORY);
            Class<?> serviceClass = loadClass(BUNDLE_ADT_DESTINATIONS, CLS_LOGON_SERVICE);
            if (factoryClass == null || serviceClass == null) return true;
            Object service = factoryClass.getMethod("createLogonService").invoke(null);
            if (service == null) return true;
            Object loggedOn = serviceClass.getMethod("isLoggedOn", String.class)
                    .invoke(service, destinationId);
            return Boolean.TRUE.equals(loggedOn);
        } catch (Throwable t) {
            logDebug("isProjectLoggedOn failed for " + project.getName() + ": " + t.getMessage());
            return true;
        }
    }

    private static Object invokeNoArg(Object target, String methodName) {
        if (target == null) return null;
        try {
            return target.getClass().getMethod(methodName).invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 计算记录时要保存的对象 URI（此时项目已登录，允许本地 URI 映射服务参与）。
     *
     * <p>顺序：编辑器对象引用给出的 URI → ADT URI 映射服务 → 工作区路径推导。
     * 保存后，显示 Recently Modified 时不再需要任何解析。</p>
     */
    static String resolveRecordUri(IProject project, String filePath, String uri, String name) {
        if (uri != null && !uri.isEmpty()) return uri;
        String resolved = resolveAdtUri(project, filePath);
        if (resolved != null && !resolved.isEmpty()) return resolved;
        return buildUriFromFilePath(filePath, name);
    }

    /**
     * 构造一个 ADT 原生的可展开/可双击的 Repository Object 树节点。
     *
     * <p>优先使用 4 参构造器
     * {@code AbapRepositoryObjectGenericNode(TreeViewer, IProject, TreeNode, IRepositoryObject)}：
     * ADT 展开子节点时会访问节点的 viewer 字段，2 参构造器会留下 null viewer 导致 NPE。</p>
     *
     * @param viewer 宿主 TreeViewer（Project Explorer 的 CommonViewer），可为 null（退回 2 参构造器）
     * @param parent 父 TreeNode（RecentlyModifiedRoot），可为 null
     * @param description 记录时保存的对象描述，可为空
     * @param expandable 记录时保存的可展开标志
     * @return 可直接放进 CNF 的节点对象，失败返回 null
     */
    public static Object createObjectNode(Object viewer, IProject project, Object parent,
            String name, String type, String filePath, String uri,
            String description, boolean expandable) {
        if (project == null || name == null || name.isEmpty()) return null;

        // 显示阶段只用"记录时保存的数据"和本地工作区信息，不访问 SAP：
        // uri 在第一次记录时已保存（见 RecentlyModifiedOnSaveListener），
        // 缺失时按工作区文件路径本地推导。
        if (uri == null || uri.isEmpty()) {
            uri = buildUriFromFilePath(filePath, name);
        }
        // 无法确定对象 URI 时绝不能构造 ADT 节点：ADT 内部取图标/标签/展开/打开
        // 都会校验 URI，抛 "Parameter adtUri must not be null"（用户可见的错误框）。
        // 返回 null 让调用方退回 IFile 节点，至少双击还能打开。
        if (uri == null || uri.isEmpty()) {
            logDebug("skip node without uri: " + name + " (" + type + "), file=" + filePath);
            return null;
        }
        // 关键：收藏夹(VirtualFolder)用的是对象自链接 URI（不含 /source/main），
        // 如 /sap/bc/adt/programs/includes/zewme00120_dyn。
        // 我们之前传的是 source URI（.../source/main），虽然后端 readTreeContent
        // 请求参数不直接用 URI，但对象自链接 URI 才是 ADT 内部各环节（标签、
        // 导航、类型解析）公认的对象标识。统一为自链接 URI 与收藏夹行为对齐。
        if (uri != null && uri.endsWith("/source/main")) {
            uri = uri.substring(0, uri.length() - "/source/main".length());
        }

        try {
            Class<?> listItemClass = loadClass(BUNDLE_RIS_SEARCH, CLS_REPOSITORY_OBJECT_LIST_ITEM);
            Class<?> repoObjClass = loadClass(BUNDLE_RIS_SEARCH, CLS_REPOSITORY_OBJECT);
            if (listItemClass == null || repoObjClass == null) {
                logDebug("RepositoryObjectListItem/IRepositoryObject not available");
                return null;
            }
            final URI uriObj = (uri != null && !uri.isEmpty()) ? URI.create(uri) : null;

            // 本地手动构造 RepositoryObjectListItem（与收藏夹 7 参构造器等价），
            // 显示时不做任何后端搜索调用。
            Object repoObj = createRepoObjManually(listItemClass, uriObj, type, name);
            if (repoObj == null) {
                logDebug("Failed to create RepositoryObjectListItem for " + name);
                return null;
            }

            // 注意：不设 parentName，与收藏夹(VirtualFolderContentProvider.createObjects)
            // 完全一致——收藏夹的 7 参构造器不设 parentName（留 null）。
            // AbapRepositoryObjectGenericNode.getParentName() 会回退到 getDisplayName()=getName()，
            // 效果与显式设 parentName=name 相同，但保持字段为 null 可避免后端
            // accept 解析时与 parentName 非空产生的差异。

            // 对象描述：与 "Favorite Objects" 一致，在名称后显示 ADT 对象描述。
            // 优先用记录时保存的描述；旧记录没有该字段时退回读取工作区属性文件
            // （zewme00120.asprog ↔ zewme00120.approg），同样是本地读取。
            if (description == null || description.isEmpty()) {
                description = readDescriptionFromMetadata(filePath);
            }
            if (description != null && !description.isEmpty()) {
                try {
                    listItemClass.getMethod("setDescription", String.class)
                            .invoke(repoObj, description);
                } catch (Throwable ignored) {
                    setFieldCrossHierarchy(repoObj, listItemClass, "description", description);
                }
            }
            // 注意：不要自造 nodeId！展开子节点时 AbapRepositoryObjectGenericNode
            // 会把 RepositoryObjectListItem.nodeId 作为 parentNodeIds 传给后端
            // readTreeContent；自造 id 后端无法解析 → 子节点为空。
            // 留空时 ADT 回退为 ["000000"]，后端按 parentName+parentType 解析顶层对象。

            // hasChildren() 读的是 expandable 字段：展开时 ADT 异步走
            // RepositoryTreeService.readTreeContent 加载子节点（字典结构/类型组/
            // 类/字段等），与 "Favorite Objects" 下的对象树一致。
            try {
                listItemClass.getMethod("setExpandable", boolean.class)
                        .invoke(repoObj, expandable || isExpandableType(type));
            } catch (Throwable ignored) { }

            // 反射设 URI —— 关键：AdtObjectReference.getUri() 读的是父类 .uri 字段，
            // 不是 RepositoryObjectListItem.vitUri！6 参构造器已设好两者；
            // 回退路径（无参构造器）需要在这里补上。
            if (uriObj != null) {
                boolean uriSet = false;
                try {
                    listItemClass.getMethod("setUri", URI.class).invoke(repoObj, uriObj);
                    uriSet = true;
                } catch (Throwable ignored) { }
                if (!uriSet) {
                    // 反射设父类 AdtObjectReference.uri
                    setFieldCrossHierarchy(repoObj, listItemClass, "uri", uriObj);
                }
                // RepositoryObjectListItem 的 vitUri 也设一下（某些内部逻辑会用）
                setFieldCrossHierarchy(repoObj, listItemClass, "vitUri", uriObj);
            }

            // 收藏夹用 AbapRepositoryObjectGenericLaunchableNode（实现 ILaunchableNode），
            // 不是基类 AbapRepositoryObjectGenericNode。优先用 Launchable 子类，
            // 不可用时回退到基类（基类有 2 参构造器，Launchable 只有 4 参）。
            Class<?> nodeClass = loadClass(BUNDLE_PROJECT_EXPLORER_UI, CLS_ABAP_NODE);
            if (nodeClass == null) {
                nodeClass = loadClass(BUNDLE_PROJECT_EXPLORER_UI, CLS_ABAP_NODE_BASE);
            }
            if (nodeClass == null) {
                logDebug("AbapRepositoryObjectGeneric(Launchable)Node not available");
                return null;
            }
            Object node = null;
            // 优先 4 参构造器（带 TreeViewer + 父 TreeNode），展开子节点不 NPE。
            // AbapRepositoryObjectGenericLaunchableNode 只有 4 参构造器。
            if (viewer instanceof org.eclipse.jface.viewers.TreeViewer
                    && parent instanceof org.eclipse.jface.viewers.TreeNode) {
                try {
                    java.lang.reflect.Constructor<?> ctor4 = nodeClass.getConstructor(
                            org.eclipse.jface.viewers.TreeViewer.class,
                            IProject.class,
                            org.eclipse.jface.viewers.TreeNode.class,
                            repoObjClass);
                    node = ctor4.newInstance(viewer, project, parent, repoObj);
                } catch (NoSuchMethodException e) {
                    logDebug("4-arg constructor not found for " + nodeClass.getSimpleName());
                }
            }
            if (node == null) {
                // 回退到基类的 2 参构造器（Launchable 子类没有 2 参构造器）
                Class<?> baseClass = loadClass(BUNDLE_PROJECT_EXPLORER_UI, CLS_ABAP_NODE_BASE);
                if (baseClass != null) {
                    java.lang.reflect.Constructor<?> ctor = baseClass
                            .getConstructor(IProject.class, repoObjClass);
                    node = ctor.newInstance(project, repoObj);
                }
            }
            if (node == null) {
                logDebug("Failed to create ADT node for " + name);
                return null;
            }
            // 对齐 ADT 收藏夹做法（TreeContentAndLabelProvider.getObjectNodes）：
            // 构造后显式 setParent，保证 getParent() 链完整——RecentlyModifiedNodeTester
            // 靠它判定节点位于 Recently Modified 根下（hasChildren 聚合的前提）。
            if (parent instanceof org.eclipse.jface.viewers.TreeNode) {
                try {
                    node.getClass().getMethod("setParent",
                            org.eclipse.jface.viewers.TreeNode.class)
                            .invoke(node, parent);
                } catch (Throwable ignored) { }
            }
            logDebug("created ADT node for " + name + " (" + type + "), src=local, uri=" + uri
                    + ", description=" + description);
            return node;
        } catch (Throwable t) {
            logDebug("createObjectNode failed for " + name + " (" + type + "): " + t.getMessage());
            return null;
        }
    }

    /**
     * 本地手动构造 RepositoryObjectListItem（显示阶段唯一路径，不访问 SAP）。
     *
     * <p>与收藏夹 6 参构造器等价：uri=vitUri=记录时保存的 URI、technicalName=name、
     * userName=""、expandable=true（6 参构造器硬编码）。</p>
     */
    private static Object createRepoObjManually(Class<?> listItemClass, URI uriObj,
            String type, String name) {
        try {
            Object repoObj = null;
            if (uriObj != null) {
                try {
                    repoObj = listItemClass.getConstructor(URI.class, URI.class,
                            String.class, String.class, String.class, String.class)
                            .newInstance(uriObj, uriObj, type, name, name, "");
                } catch (NoSuchMethodException e) {
                    logDebug("6-arg RepositoryObjectListItem ctor not found, fallback to no-arg");
                }
            }
            if (repoObj == null) {
                repoObj = listItemClass.getDeclaredConstructor().newInstance();
                setFieldCrossHierarchy(repoObj, listItemClass, "name", name);
                setFieldCrossHierarchy(repoObj, listItemClass, "technicalName", name);
                setFieldCrossHierarchy(repoObj, listItemClass, "type", type);
                setFieldCrossHierarchy(repoObj, listItemClass, "userName", "");
            }
            return repoObj;
        } catch (Throwable t) {
            logDebug("createRepoObjManually failed: " + t.getMessage());
            return null;
        }
    }

    /**
     * 让 ADT 的 URI 映射服务解析对象文件对应的 ADT URI。
     *
     * <p>ADT 按对象类型注册不同的映射（programs/includes、oo/classes、
     * wbobj2/dictionary/tabldt 等），因此比本地硬编码更可靠。</p>
     *
     * @return ADT URI 字符串；不可用返回 null
     */
    static String resolveAdtUri(IProject project, String filePath) {
        if (project == null || filePath == null || filePath.isEmpty()) return null;
        try {
            Class<?> factoryClass = loadClass(BUNDLE_TOOLS_CORE, CLS_URI_MAPPING_FACTORY);
            Class<?> serviceClass = loadClass(BUNDLE_TOOLS_CORE, CLS_URI_MAPPING_SERVICE);
            if (factoryClass == null || serviceClass == null) {
                logDebug("resolveAdtUri: ADT URI mapping service unavailable");
                return null;
            }
            Object service = factoryClass.getMethod("createUriMappingService").invoke(null);
            if (service == null) return null;

            // /PROJECT/.adt/... → 项目内相对路径
            IFile file = project.getFile(new Path(filePath).removeFirstSegments(1));
            Object uri = serviceClass.getMethod("getAdtUri", IResource.class).invoke(service, file);
            if (uri == null) {
                logDebug("resolveAdtUri: null for " + filePath);
                return null;
            }
            return uri.toString();
        } catch (Throwable t) {
            logDebug("resolveAdtUri failed for " + filePath + ": " + t);
            return null;
        }
    }

    /**
     * 从 ADT 工作区文件路径构造对象 URI。
     *
     * <p>路径规律：{project}/.adt/{category}/{type}/{name-dir}/{name}{ext}</p>
     * <p>URI 规律：/sap/bc/adt/{uri-base}/{name-lower}/source/main</p>
     */
    static String buildUriFromFilePath(String filePath, String name) {
        if (filePath == null || filePath.isEmpty()) return null;
        String lower = filePath.toLowerCase();
        // 找最后一个扩展名
        int dotIdx = lower.lastIndexOf('.');
        if (dotIdx < 0) return null;
        String ext = lower.substring(dotIdx);
        String base = EXT_TO_URI_BASE.get(ext);
        if (base == null) return null;

        // 从 filePath 里提取小写对象名（取最后一段目录名）
        String lowerPath = filePath.toLowerCase();
        // 去掉扩展名
        String pathNoExt = lowerPath.substring(0, dotIdx);
        // 取最后一个 / 后的部分
        int slash = pathNoExt.lastIndexOf('/');
        String lowerName = slash >= 0 ? pathNoExt.substring(slash + 1) : pathNoExt;
        if (lowerName.isEmpty()) {
            lowerName = name != null ? name.toLowerCase() : "";
        }

        // 函数模块(FUGR/FF) 的路径是
        // .adt/functions/groups/{group}/fmodules/{name}/{name}.asfunc，
        // URI 需要带上函数组：/sap/bc/adt/functions/groups/{group}/fmodules/{name}/source/main
        int fmIdx = lower.indexOf("/fmodules/");
        int grpIdx = lower.indexOf("/functions/groups/");
        if (fmIdx > 0 && grpIdx > 0 && fmIdx > grpIdx) {
            String group = lower.substring(grpIdx + "/functions/groups/".length(), fmIdx);
            return "/sap/bc/adt/functions/groups/" + group + "/fmodules/" + lowerName + "/source/main";
        }

        return base + lowerName + "/source/main";
    }

    /** 该类型在 ADT 对象树中是否有下级子节点（叶子类型如函数模块返回 false）。
     *
     * <p>注意：INCLUDE 程序（PROG/I）在标准 "Favorite Objects" 下同样可展开
     * （子节点为全局变量、FORM、dynpro 状态等 include 组成对象），这里与之一致；
     * 是否真的有子节点由后端 readTreeContent 决定，expandable 只控制展开箭头。</p> */
    static boolean isExpandableType(String type) {
        if (type == null) return false;
        return type.startsWith("PROG/P")     // 可执行程序（字典结构/类型组等）
                || type.startsWith("PROG/I") // INCLUDE 程序（变量/FORM/状态等）
                || type.startsWith("CLAS/")  // 类（方法/属性等）
                || type.startsWith("INTF/")  // 接口
                || type.startsWith("TABL/")  // 表（字段）
                || type.startsWith("STRU/")  // 结构（字段）
                || type.startsWith("DDLS/")  // CDS 视图
                || type.startsWith("FUGR/F");// 函数组（函数模块）
    }

    /**
     * 从 ADT 工作区属性文件读取对象描述。
     *
     * <p>源文件 {@code name.asXxx} 的属性文件是同目录的 {@code name.apXxx}
     * （如 {@code zewme00120.asprog ↔ zewme00120.approg}），其中含有
     * {@code adtcore:description="..."} 属性。文件不存在或解析失败返回 null，
     * 节点照常显示，只是名称后没有描述。</p>
     */
    static String readDescriptionFromMetadata(String filePath) {
        if (filePath == null || filePath.isEmpty()) return null;
        try {
            IResource src = ResourcesPlugin.getWorkspace().getRoot()
                    .findMember(new Path(filePath));
            if (src == null) return null;
            String name = src.getName();
            int dot = name.lastIndexOf('.');
            if (dot < 0) return null;
            String ext = name.substring(dot + 1);   // 如 "asprog"
            if (!ext.startsWith("as")) return null;
            String metaName = name.substring(0, dot) + ".ap" + ext.substring(2);

            // 优先按工作区资源读；semantic FS 资源可能尚未在索引中，退回本地磁盘文件
            String xml = null;
            if (src instanceof IFile && src.getParent() != null) {
                IFile meta = src.getParent().getFile(new Path(metaName));
                if (meta.exists()) {
                    try (java.io.InputStream in = meta.getContents()) {
                        xml = new String(in.readAllBytes(),
                                java.nio.charset.StandardCharsets.UTF_8);
                    }
                }
                if (xml == null && src.getParent().getLocation() != null) {
                    java.io.File raw = new java.io.File(
                            src.getParent().getLocation().toFile(), metaName);
                    if (raw.isFile()) {
                        xml = new String(java.nio.file.Files.readAllBytes(raw.toPath()),
                                java.nio.charset.StandardCharsets.UTF_8);
                    }
                }
            }
            return extractDescription(xml);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 从 ADT 属性 XML 中提取 {@code adtcore:description} 的值。 */
    static String extractDescription(String xml) {
        if (xml == null) return null;
        String marker = "adtcore:description=\"";
        int idx = xml.indexOf(marker);
        if (idx < 0) return null;
        int start = idx + marker.length();
        int end = xml.indexOf('"', start);
        if (end < 0) return null;
        return unescapeXml(xml.substring(start, end)).trim();
    }

    private static String unescapeXml(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    /** 跨类继承链反射设字段：子类没有就找父类。 */
    private static void setFieldCrossHierarchy(Object obj, Class<?> cls, String fieldName, Object value) {
        Class<?> current = cls;
        while (current != null && current != Object.class) {
            try {
                java.lang.reflect.Field f = current.getDeclaredField(fieldName);
                f.setAccessible(true);
                f.set(obj, value);
                return;
            } catch (NoSuchFieldException e) {
                current = current.getSuperclass();
            } catch (Throwable t) {
                return;
            }
        }
    }

    private static Class<?> loadClass(String bundleId, String className) {
        try {
            Bundle bundle = Platform.getBundle(bundleId);
            return bundle == null ? null : bundle.loadClass(className);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void logDebug(String msg) {
        try {
            LOG.log(new Status(IStatus.INFO, Activator.PLUGIN_ID,
                    "[RecentlyModified] " + msg));
        } catch (Exception ignored) {
        }
    }
}
