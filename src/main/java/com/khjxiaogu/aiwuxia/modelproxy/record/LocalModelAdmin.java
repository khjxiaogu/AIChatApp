package com.khjxiaogu.aiwuxia.modelproxy.record;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.khjxiaogu.aiwuxia.LocalModelConnectionService;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient;
import com.khjxiaogu.aiwuxia.modelproxy.ModelType;
import com.khjxiaogu.webserver.web.lowlayer.Request;
import com.khjxiaogu.webserver.web.lowlayer.Response;

/**
 * 本地模型服务管理页与 JSON 接口。
 * <p>
 * 由 {@link com.khjxiaogu.aiwuxia.voice.VoiceModelLocalServer} 挂在本地模型服务的 HTTP 端口上，
 * 页面地址 {@code /aichat/localmodel/admin}：
 * </p>
 * <ul>
 *   <li>{@code GET  /aichat/localmodel/admin}：管理页面；</li>
 *   <li>{@code GET  /aichat/localmodel/admin/status}：各服务开关、能力与调用统计；</li>
 *   <li>{@code GET  /aichat/localmodel/admin/calls}：最近调用明细（可按服务过滤）；</li>
 *   <li>{@code POST /aichat/localmodel/admin/toggle?service=xxx&enabled=true}：启用/禁用服务；</li>
 *   <li>{@code POST /aichat/localmodel/admin/clear}：清空调用记录。</li>
 * </ul>
 * <p>
 * 访问控制：本机回环地址直接放行；其它来源必须带 {@code ?token=} 且等于系统属性
 * {@code localVoiceToken}（未配置该属性时只允许本机）。
 * </p>
 */
public final class LocalModelAdmin {

    /** 管理页与接口的公共前缀。 */
    public static final String BASE_PATH = "/aichat/localmodel/admin";
    /** 访问令牌的系统属性名，与本地模型部署通道共用。 */
    private static final String TOKEN_PROPERTY = "localVoiceToken";
    /** 默认每页调用条数。 */
    private static final int DEFAULT_CALL_LIMIT = 100;
    /** 当前安装的管理器；管理页只在本地模型服务进程里可用。 */
    private static volatile LocalModelAdmin instance;
    /** 管理页 HTML（类路径资源，只读取一次）。 */
    private static final String PAGE = loadPage();

    /** 启动失败时的占位页面。 */
    private static final String FALLBACK_PAGE = "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"UTF-8\">"
            + "<title>本地模型服务管理</title></head><body><h1>本地模型服务管理</h1>"
            + "<p>管理页资源缺失（localmodel-admin.html 未打包），JSON 接口仍可正常使用。</p></body></html>";

    private final LocalModelConnectionService service;
    private final LocalModelServiceStore store;

    private LocalModelAdmin(LocalModelConnectionService service, LocalModelServiceStore store) {
        this.service = service;
        this.store = store;
    }

    /**
     * 安装管理入口。由 {@link LocalModelConnectionService} 打开记录库后调用。
     *
     * @param service 本地模型服务
     * @param store   记录库
     */
    public static void install(LocalModelConnectionService service, LocalModelServiceStore store) {
        if (service == null || store == null) {
            return;
        }
        instance = new LocalModelAdmin(service, store);
    }

    /**
     * 卸载管理入口（只卸载指定记录库对应的实例）。
     *
     * @param store 记录库
     */
    public static void uninstall(LocalModelServiceStore store) {
        LocalModelAdmin current = instance;
        if (current != null && current.store == store) {
            instance = null;
        }
    }

    /** 当前管理入口；本地模型服务未启动时为 null。 */
    public static LocalModelAdmin current() {
        return instance;
    }

    // ==================== HTTP 入口 ====================

    /** 管理页面。 */
    public void page(Request req, Response res) {
        if (!authorized(req)) {
            /* 页面的未授权提示直接返回文本，避免浏览器把 JSON 转义显示成一行 */
            writeText(res, 403, "无权限访问：非本机访问需要在地址后附加 ?token=<localVoiceToken>");
            return;
        }
        res.setHeader("Content-Type", "text/html; charset=utf-8");
        res.setHeader("Cache-Control", "no-store");
        res.write(200, PAGE.getBytes(StandardCharsets.UTF_8));
    }

    /** 各服务状态与调用统计。 */
    public void status(Request req, Response res) {
        if (!requireAllowed(req, res, "GET")) {
            return;
        }
        try {
            writeJson(res, 200, buildStatus());
        } catch (Throwable t) {
            writeJson(res, 500, failure("读取服务状态失败：" + t));
        }
    }

    /** 最近调用明细。 */
    public void calls(Request req, Response res) {
        if (!requireAllowed(req, res, "GET")) {
            return;
        }
        try {
            ModelType type = parseService(query(req, "service"));
            if (query(req, "service") != null && !query(req, "service").trim().isEmpty() && type == null) {
                writeJson(res, 400, failure("未知服务：" + query(req, "service")));
                return;
            }
            int limit = parseInt(query(req, "limit"), DEFAULT_CALL_LIMIT, 1, 500);
            int offset = parseInt(query(req, "offset"), 0, 0, Integer.MAX_VALUE);
            JsonObject out = new JsonObject();
            out.addProperty("ok", true);
            out.addProperty("total", store.countCalls(type));
            out.addProperty("limit", limit);
            out.addProperty("offset", offset);
            JsonArray rows = new JsonArray();
            for (LocalModelServiceStore.CallRow row : store.recentCalls(type, limit, offset)) {
                JsonObject item = new JsonObject();
                item.addProperty("id", row.id);
                item.addProperty("reqid", row.reqid);
                item.addProperty("service", row.service);
                item.addProperty("client_id", row.clientId);
                item.addProperty("source", row.source);
                item.addProperty("status", row.status);
                item.addProperty("started_at", row.startedAt);
                item.addProperty("duration_ms", row.durationMs);
                item.addProperty("request_chars", row.requestChars);
                item.addProperty("result_bytes", row.resultBytes);
                item.addProperty("format", row.format);
                item.addProperty("error", row.error);
                rows.add(item);
            }
            out.add("calls", rows);
            writeJson(res, 200, out);
        } catch (Throwable t) {
            writeJson(res, 500, failure("读取调用记录失败：" + t));
        }
    }

    /** 启用或禁用某个服务。 */
    public void toggle(Request req, Response res) {
        if (!requireAllowed(req, res, "POST")) {
            return;
        }
        try {
            ModelType type = parseService(query(req, "service"));
            if (type == null) {
                writeJson(res, 400, failure("缺少或未知的 service 参数"));
                return;
            }
            Boolean enabled = parseBoolean(query(req, "enabled"));
            if (enabled == null) {
                writeJson(res, 400, failure("enabled 必须是 true/false、1/0 或 on/off"));
                return;
            }
            service.setServiceEnabled(type, enabled);
            JsonObject out = new JsonObject();
            out.addProperty("ok", true);
            out.addProperty("service", type.toString());
            out.addProperty("enabled", enabled);
            out.add("service_state", serviceJson(type, buildStatusData()));
            writeJson(res, 200, out);
        } catch (Throwable t) {
            writeJson(res, 500, failure("切换服务开关失败：" + t));
        }
    }

    /** 清空调用记录。 */
    public void clear(Request req, Response res) {
        if (!requireAllowed(req, res, "POST")) {
            return;
        }
        try {
            int deleted = store.clearCalls();
            JsonObject out = new JsonObject();
            out.addProperty("ok", true);
            out.addProperty("deleted", deleted);
            writeJson(res, 200, out);
        } catch (Throwable t) {
            writeJson(res, 500, failure("清空调用记录失败：" + t));
        }
    }

    /** 未安装记录库时返回 503。 */
    public static void writeUnavailable(Response res) {
        writeJson(res, 503, failure("本地模型服务未启动：记录库未打开，管理页不可用"));
    }

    // ==================== 状态组装 ====================

    /** 状态聚合结果，供状态接口与开关接口复用。 */
    private static final class StatusData {
        final Map<ModelType, Boolean> enabled;
        final Map<String, LocalModelServiceStore.ServiceStats> stats;
        final List<LocalModelClient> clients;

        StatusData(Map<ModelType, Boolean> enabled, Map<String, LocalModelServiceStore.ServiceStats> stats,
                List<LocalModelClient> clients) {
            this.enabled = enabled;
            this.stats = stats;
            this.clients = clients;
        }
    }

    /** 收集一次状态快照。 */
    private StatusData buildStatusData() {
        Map<ModelType, Boolean> enabled = service.getServiceEnabled();
        Map<String, LocalModelServiceStore.ServiceStats> stats = new HashMap<>();
        for (LocalModelServiceStore.ServiceStats item : store.stats()) {
            stats.put(item.service, item);
        }
        return new StatusData(enabled, stats, new ArrayList<>(service.getClients()));
    }

    /** 组装状态接口的完整 JSON。 */
    private JsonObject buildStatus() {
        StatusData data = buildStatusData();
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("now", System.currentTimeMillis());
        out.addProperty("database", store.file().getAbsolutePath());
        out.addProperty("record_limit", store.maxRecords());
        out.addProperty("records", store.totalRecords());
        int connections = 0;
        for (LocalModelClient client : data.clients) {
            if (client.isOpen()) {
                connections++;
            }
        }
        out.addProperty("connections", connections);
        JsonArray services = new JsonArray();
        for (ModelType type : ModelType.values()) {
            services.add(serviceJson(type, data));
        }
        out.add("services", services);
        return out;
    }

    /** 单个服务在状态快照里的 JSON 对象。 */
    private JsonObject serviceJson(ModelType type, StatusData data) {
        boolean advertised = false;
        int onlineConnections = 0;
        int active = 0;
        for (LocalModelClient client : data.clients) {
            if (!client.isOpen()) {
                continue;
            }
            if (client.isTypeEnabled(type)) {
                advertised = true;
                onlineConnections++;
            }
            active += client.getActiveCount(type);
        }
        JsonObject out = new JsonObject();
        out.addProperty("service", type.toString());
        out.addProperty("name", displayName(type));
        out.addProperty("description", description(type));
        out.addProperty("enabled", !Boolean.FALSE.equals(data.enabled.get(type)));
        out.addProperty("advertised", advertised);
        out.addProperty("online", onlineConnections > 0);
        out.addProperty("connections", onlineConnections);
        out.addProperty("active", active);
        LocalModelServiceStore.ServiceStats stats = data.stats.get(type.name().toLowerCase(Locale.ROOT));
        out.addProperty("total", stats == null ? 0L : stats.total);
        out.addProperty("ok", stats == null ? 0L : stats.ok);
        out.addProperty("error", stats == null ? 0L : stats.error);
        out.addProperty("rejected", stats == null ? 0L : stats.rejected);
        out.addProperty("external", stats == null ? 0L : stats.external);
        // 数据库里仍在执行（running）与上次进程退出时未收尾（interrupted）的记录数
        out.addProperty("running", stats == null ? 0L : stats.running);
        out.addProperty("interrupted", stats == null ? 0L : stats.interrupted);
        out.addProperty("result_bytes", stats == null ? 0L : stats.resultBytes);
        out.addProperty("avg_ms", stats == null ? 0L : stats.avgMs);
        out.addProperty("last_at", stats == null ? 0L : stats.lastAt);
        out.addProperty("last_status", stats == null ? null : stats.lastStatus);
        return out;
    }

    /** 服务显示名。 */
    public static String displayName(ModelType type) {
        switch (type) {
        case SDXL:
            return "SDXL 生图";
        case QWEN:
            return "Qwen 生图";
        case H3:
            return "H3 视频生成";
        case SVS:
            return "歌声合成";
        case AUDIO:
            return "语音合成";
        default:
            return type.toString();
        }
    }

    /** 服务说明（管理页展示）。 */
    public static String description(ModelType type) {
        switch (type) {
        case SDXL:
            return "Stable Diffusion 生图";
        case QWEN:
            return "ComfyUI Qwen-Image 生图";
        case H3:
            return "ComfyUI MiniMax H3 视频生成";
        case SVS:
            return "RVC歌声合成";
        case AUDIO:
            return "GPT-SoVITS TTS服务";
        default:
            return "";
        }
    }

    // ==================== 工具方法 ====================

    /** 校验访问权限；不通过时已经写出响应。 */
    private boolean requireAllowed(Request req, Response res, String method) {
        if (!authorized(req)) {
            writeJson(res, 403, failure("无权限访问：非本机访问需要在地址后附加 ?token=<localVoiceToken>"));
            return false;
        }
        String actual = req.getMethod();
        if (actual == null || !method.equalsIgnoreCase(actual)) {
            res.setHeader("Allow", method);
            writeJson(res, 405, failure("仅支持 " + method));
            return false;
        }
        return true;
    }

    /** 是否允许访问：本机回环地址，或携带正确的访问令牌。 */
    private static boolean authorized(Request req) {
        if (isLoopback(req)) {
            return true;
        }
        String expected = System.getProperty(TOKEN_PROPERTY, "").trim();
        if (expected.isEmpty()) {
            return false;
        }
        String token = query(req, "token");
        return token != null && expected.equals(token.trim());
    }

    /** 请求是否来自本机回环地址。 */
    private static boolean isLoopback(Request req) {
        try {
            InetSocketAddress remote = req.getRemote();
            if (remote == null) {
                return false;
            }
            if (remote.getAddress() != null) {
                return remote.getAddress().isLoopbackAddress();
            }
            String host = remote.getHostString();
            return "127.0.0.1".equals(host) || "::1".equals(host) || "localhost".equalsIgnoreCase(host);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 读取查询参数。 */
    private static String query(Request req, String key) {
        Map<String, String> query = req.getQuery();
        return query == null ? null : query.get(key);
    }

    /** 解析服务名；空或未知返回 null。 */
    private static ModelType parseService(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        return ModelType.fromString(raw.trim());
    }

    /** 解析布尔查询参数。 */
    private static Boolean parseBoolean(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(value) || "1".equals(value) || "on".equals(value) || "yes".equals(value)) {
            return Boolean.TRUE;
        }
        if ("false".equals(value) || "0".equals(value) || "off".equals(value) || "no".equals(value)) {
            return Boolean.FALSE;
        }
        return null;
    }

    /** 解析并限制整数参数。 */
    private static int parseInt(String raw, int fallback, int min, int max) {
        if (raw == null || raw.trim().isEmpty()) {
            return fallback;
        }
        try {
            int value = Integer.parseInt(raw.trim());
            return Math.max(min, Math.min(max, value));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    /** 写 JSON 响应。 */
    private static void writeJson(Response res, int status, JsonElement body) {
        byte[] bytes = (body == null ? "{}" : body.toString()).getBytes(StandardCharsets.UTF_8);
        res.setHeader("Content-Type", "application/json; charset=utf-8");
        res.setHeader("Cache-Control", "no-store");
        res.write(status, bytes);
    }

    /** 写纯文本响应。 */
    private static void writeText(Response res, int status, String body) {
        res.setHeader("Content-Type", "text/plain; charset=utf-8");
        res.setHeader("Cache-Control", "no-store");
        res.write(status, body.getBytes(StandardCharsets.UTF_8));
    }

    /** 失败响应包装。 */
    private static JsonObject failure(String message) {
        JsonObject json = new JsonObject();
        json.addProperty("ok", false);
        json.addProperty("error", message == null ? "未知错误" : message);
        return json;
    }

    /** 从类路径读取管理页。 */
    private static String loadPage() {
        try (InputStream in = LocalModelAdmin.class.getResourceAsStream("/localmodel-admin.html")) {
            if (in == null) {
                System.err.println("[LocalModelAdmin] 未找到 localmodel-admin.html，使用占位页面");
                return FALLBACK_PAGE;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            System.err.println("[LocalModelAdmin] 读取管理页失败：" + ex);
            return FALLBACK_PAGE;
        }
    }
}
