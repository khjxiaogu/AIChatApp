package com.khjxiaogu.aiwuxia.mcp.server;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.khjxiaogu.aiwuxia.llm.ToolData;
import com.khjxiaogu.aiwuxia.llm.toolcall.UrlFileResolver;
import com.khjxiaogu.aiwuxia.mcp.protocol.McpException;
import com.khjxiaogu.aiwuxia.mcp.protocol.McpJson;
import com.khjxiaogu.aiwuxia.mcp.protocol.McpProtocol;
import com.khjxiaogu.aiwuxia.objectstorage.ObjectRedirects;
import com.khjxiaogu.aiwuxia.objectstorage.ObjectStorageProvider;
import com.khjxiaogu.aiwuxia.utils.JsonConfig;
import com.khjxiaogu.aiwuxia.utils.ObjectId;
import com.khjxiaogu.webserver.loging.SimpleLogger;
import com.khjxiaogu.webserver.web.CallBack;
import com.khjxiaogu.webserver.web.lowlayer.Request;
import com.khjxiaogu.webserver.web.lowlayer.Response;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.multipart.FileUpload;
import io.netty.handler.codec.http.multipart.HttpPostRequestDecoder;
import io.netty.handler.codec.http.multipart.InterfaceHttpData;

/**
 * MCP 服务端的 HTTP 传输层（Streamable HTTP）与令牌管理 API。
 * <p>
 * 通常挂载在 {@code /aichat/mcp}（由 {@code AIChatService#mcp} 转发），也可以直接挂到独立路径
 * （MultiAgent 的 {@code /mcp}），按剩余路径分派：
 * </p>
 * <ul>
 *   <li>{@code /aichat/mcp}：MCP JSON-RPC 端点。POST 处理请求，GET/DELETE 按协议返回 405/200；</li>
 *   <li>{@code /aichat/mcp/token}、{@code /aichat/mcp/token/revoke}、{@code /aichat/mcp/token/delete}：令牌创建/列表/吊销/删除；</li>
 *   <li>{@code /aichat/mcp/usage}：消费记录查询；{@code /aichat/mcp/usage/charts}：按工具类型与按日的图表聚合；</li>
 *   <li>{@code /aichat/mcp/upload}：用 MCP 工具签发的临时令牌上传文件到 MCP 存储（原始字节或 multipart 表单，
 *       保留期默认 24 小时）；</li>
 *   <li>{@code /aichat/mcp/media?file_id=...}：MCP 生成内容的统一访问入口（图片、语音等）；
 *       id 由服务端生成，客户端拿到后原样回传即可；过期文件拒绝访问；</li>
 *   <li>{@code /aichat/mcp/status}、{@code /aichat/mcp/tools}：统计与工具列表；</li>
 *   <li>{@code /aichat/mcp/whoami}：用令牌自检（需要 Authorization）。</li>
 * </ul>
 * <p>
 * 鉴权：MCP 请求必须携带 {@code Authorization: Bearer mcp_xxx}（或 {@code X-MCP-Token}），
 * 令牌由 {@link McpAccessTokenStore} 校验；启用计费时每次工具调用固定扣除
 * {@link McpServer#CALL_COST} 额外配额（免费模式为 0），工具内部产生的用量按实际用量另行结算；
 * 工具结果中的多媒体 id 会通过 {@link McpServer.MediaUrlResolver} 换成可访问链接。
 * 管理 API 沿用本项目既有的“用户标识即身份”做法，身份只从请求 URL 的查询参数读取（由外部框架注入），
 * 不从请求体读取；不做额外登录校验，部署时请放在反向代理/内网之后，或只监听本机。
 * </p>
 * <p>
 * 构造时可关闭管理 API（{@code adminEnabled=false}）：此时只保留 MCP JSON-RPC 端点与
 * {@code /media}，令牌只能由 MCP 工具管理，不提供查看/编辑页面（MultiAgent 使用这种模式）。
 * </p>
 */
public class McpServerEndpoint implements CallBack {

    /** 工具注册表。 */
    private final McpToolRegistry registry;
    /** 令牌与计费存储。 */
    private final McpAccessTokenStore store;
    /** 协议实现。 */
    private final McpServer server;
    /** 服务名称（写入 initialize 响应与状态接口）。 */
    private final String serverName;
    /** MCP 生成内容的统一本地存储，供 {@code /media} 入口下载。 */
    private final ObjectStorageProvider mediaStorage;
    /** 文件登记表（上传/生成产出的归属、保留期）；为 null 时不开放上传与文件列表。 */
    private final McpFileRegistry fileRegistry;
    /** 临时上传令牌表（只存内存）。 */
    private final McpUploadTokenStore uploadTokens;
    /** MCP 服务对外的真实基址（不含末尾斜杠），用于工具描述与返回里的地址规则。 */
    private final String baseUrl;
    /** 过期文件清理线程：daemon，不阻止进程退出。 */
    private static final ScheduledExecutorService FILE_CLEANER = Executors
            .newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "mcp-file-cleaner");
                t.setDaemon(true);
                return t;
            });
    /** 上传大小上限系统属性名。 */
    public static final String UPLOAD_MAX_MB_PROPERTY = "mcpUploadMaxMb";
    /** 默认上传大小上限：64 MiB。 */
    private static final long DEFAULT_UPLOAD_MAX_BYTES = 64L * 1024L * 1024L;
    /** multipart 请求可以额外携带的表单字段、头部和分隔符大小。 */
    private static final long MULTIPART_OVERHEAD_BYTES = 1024L * 1024L;
    /**
     * 是否开放令牌/用量等管理接口。
     * <p>
     * 独立进程（例如 MultiAgent）只通过 MCP 工具创建/删除令牌，不提供网页或管理 HTTP 接口，
     * 此时为 {@code false}，除 {@code /media} 外的管理路径统一返回 404。
     * </p>
     */
    private final boolean adminEnabled;
    /** 日志记录器。 */
    private final SimpleLogger logger = new SimpleLogger("MCP");

    /**
     * 创建 HTTP 端点。
     *
     * @param registry      工具注册表
     * @param store         令牌与计费存储
     * @param serverName    服务名称
     * @param serverVersion 服务版本
     */
    public McpServerEndpoint(McpToolRegistry registry, McpAccessTokenStore store, String serverName,
            String serverVersion) {
        this(registry, store, serverName, serverVersion, null, null, true);
    }

    /**
     * 创建 HTTP 端点，并在返回工具结果前把多媒体 id 解析为链接。
     *
     * @param registry        工具注册表
     * @param store           令牌与计费存储
     * @param serverName      服务名称
     * @param serverVersion   服务版本
     * @param mediaUrlResolver 多媒体 id → 链接解析器，可为 null
     */
    public McpServerEndpoint(McpToolRegistry registry, McpAccessTokenStore store, String serverName,
            String serverVersion, McpServer.MediaUrlResolver mediaUrlResolver) {
        this(registry, store, serverName, serverVersion, mediaUrlResolver, null, true);
    }

    /**
     * 创建 HTTP 端点，并指定 MCP 生成内容的统一本地存储。
     *
     * @param registry        工具注册表
     * @param store           令牌与计费存储
     * @param serverName      服务名称
     * @param serverVersion   服务版本
     * @param mediaUrlResolver 多媒体 id → 链接解析器，可为 null
     * @param mediaStorage    统一媒体存储，供 {@code /media?file_id=...} 下载，可为 null
     */
    public McpServerEndpoint(McpToolRegistry registry, McpAccessTokenStore store, String serverName,
            String serverVersion, McpServer.MediaUrlResolver mediaUrlResolver,
            ObjectStorageProvider mediaStorage) {
        this(registry, store, serverName, serverVersion, mediaUrlResolver, mediaStorage, true);
    }

    /**
     * 创建 HTTP 端点，并指定是否开放令牌/用量管理接口。
     * <p>
     * {@code adminEnabled=false} 时只保留 MCP JSON-RPC 端点与 {@code /media}，不提供
     * {@code /token}、{@code /usage}、{@code /usage/charts}、{@code /status}、{@code /tools}、{@code /whoami}，
     * 适合 MultiAgent 这类“令牌只由 MCP 工具管理、不开放页面”的独立进程。
     * </p>
     *
     * @param registry        工具注册表
     * @param store           令牌与计费存储
     * @param serverName      服务名称
     * @param serverVersion   服务版本
     * @param mediaUrlResolver 多媒体 id → 链接解析器，可为 null
     * @param mediaStorage    统一媒体存储，供 {@code /media?file_id=...} 下载，可为 null
     * @param adminEnabled    是否开放令牌/用量等管理接口
     */
    public McpServerEndpoint(McpToolRegistry registry, McpAccessTokenStore store, String serverName,
            String serverVersion, McpServer.MediaUrlResolver mediaUrlResolver,
            ObjectStorageProvider mediaStorage, boolean adminEnabled) {
        this(registry, store, serverName, serverVersion, mediaUrlResolver, mediaStorage, adminEnabled, null);
    }

    /**
     * 创建 HTTP 端点，并指定文件登记表（开放上传与文件列表）。
     * <p>
     * {@code fileRegistry} 为 null 时不注册 {@code mcp_files}、{@code /upload} 返回未启用。
     * </p>
     *
     * @param registry        工具注册表
     * @param store           令牌与计费存储
     * @param serverName      服务名称
     * @param serverVersion   服务版本
     * @param mediaUrlResolver 多媒体 id → 链接解析器，可为 null
     * @param mediaStorage    统一媒体存储，可为 null
     * @param adminEnabled    是否开放令牌/用量等管理接口
     * @param fileRegistry    文件登记表，可为 null
     */
    public McpServerEndpoint(McpToolRegistry registry, McpAccessTokenStore store, String serverName,
            String serverVersion, McpServer.MediaUrlResolver mediaUrlResolver,
            ObjectStorageProvider mediaStorage, boolean adminEnabled, McpFileRegistry fileRegistry) {
        this(registry, store, serverName, serverVersion, mediaUrlResolver, mediaStorage, adminEnabled, fileRegistry,
                null);
    }

    /**
     * 创建 HTTP 端点，并指定文件登记表与 MCP 对外真实基址。
     *
     * @param registry        工具注册表
     * @param store           令牌与计费存储
     * @param serverName      服务名称
     * @param serverVersion   服务版本
     * @param mediaUrlResolver 多媒体 id → 链接解析器，可为 null
     * @param mediaStorage    统一媒体存储，可为 null
     * @param adminEnabled    是否开放令牌/用量等管理接口
     * @param fileRegistry    文件登记表，可为 null
     * @param baseUrl         MCP 服务对外的真实基址（例如 {@code http://host:8999/aichat/mcp}），可为 null
     */
    public McpServerEndpoint(McpToolRegistry registry, McpAccessTokenStore store, String serverName,
            String serverVersion, McpServer.MediaUrlResolver mediaUrlResolver,
            ObjectStorageProvider mediaStorage, boolean adminEnabled, McpFileRegistry fileRegistry, String baseUrl) {
        this(registry, store, serverName, serverVersion, mediaUrlResolver, mediaStorage, adminEnabled, fileRegistry,
                baseUrl, null);
    }

    /**
     * 创建 HTTP 端点，并指定文件登记表、对外基址与工具名前缀。
     *
     * @param registry        工具注册表
     * @param store           令牌与计费存储
     * @param serverName      服务名称
     * @param serverVersion   服务版本
     * @param mediaUrlResolver 多媒体 id → 链接解析器，可为 null
     * @param mediaStorage    统一媒体存储，可为 null
     * @param adminEnabled    是否开放令牌/用量等管理接口
     * @param fileRegistry    文件登记表，可为 null
     * @param baseUrl         MCP 服务对外的真实基址，可为 null
     * @param toolPrefix      发送给客户端的工具名前缀；null 时取系统属性/默认 {@code k_mm_}，空串表示不加
     */
    public McpServerEndpoint(McpToolRegistry registry, McpAccessTokenStore store, String serverName,
            String serverVersion, McpServer.MediaUrlResolver mediaUrlResolver,
            ObjectStorageProvider mediaStorage, boolean adminEnabled, McpFileRegistry fileRegistry, String baseUrl,
            String toolPrefix) {
        this.registry = registry;
        this.store = store;
        this.serverName = serverName == null ? "MCP" : serverName;
        this.mediaStorage = mediaStorage;
        this.adminEnabled = adminEnabled;
        this.fileRegistry = fileRegistry;
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.uploadTokens = fileRegistry == null || mediaStorage == null ? null : new McpUploadTokenStore();
        McpServer.FileRegistrar registrar = fileRegistry == null || mediaStorage == null ? null
                : this::registerGeneratedFile;
        this.server = new McpServer(registry, store, this.serverName, serverVersion, mediaUrlResolver,
                mediaStorage == null ? null : new UrlFileResolver(mediaStorage, true), fileRegistry, registrar,
                uploadTokens, this.baseUrl, toolPrefix);
        startFileCleaner();
    }

    /**
     * 兼容旧构造：单工具价格已废弃，调用费固定为 {@link McpServer#CALL_COST}。
     *
     * @param registry      工具注册表
     * @param store         令牌与计费存储
     * @param defaultPrice  旧版默认价格，已忽略
     * @param serverName    服务名称
     * @param serverVersion 服务版本
     * @deprecated 计费改为“固定调用费 + 工具内部用量”，请使用
     *             {@link #McpServerEndpoint(McpToolRegistry, McpAccessTokenStore, String, String)}
     */
    @Deprecated
    public McpServerEndpoint(McpToolRegistry registry, McpAccessTokenStore store, int defaultPrice, String serverName,
            String serverVersion) {
        this(registry, store, serverName, serverVersion);
    }

    /** 工具注册表（供宿主程序在运行期注册要暴露的工具）。 */
    public McpToolRegistry getRegistry() {
        return registry;
    }

    /** 令牌与计费存储。 */
    public McpAccessTokenStore getStore() {
        return store;
    }

    /** 协议实现（不含传输层，可用于 stdio 等其它接入方式）。 */
    public McpServer getServer() {
        return server;
    }

    /** 每次工具调用的固定费用。 */
    public int getCallCost() {
        return server.getCallCost();
    }

    /**
     * 旧版默认单次调用价格。
     *
     * @return 固定调用费 {@link McpServer#CALL_COST}
     * @deprecated 计费改为“固定调用费 + 工具内部用量”，请使用 {@link #getCallCost()}
     */
    @Deprecated
    public int getDefaultPrice() {
        return server.getCallCost();
    }

    @Override
    public void call(Request request, Response response) {
        try {
            String path = normalizePath(request.getCurrentPath());
            if (isRpcPath(path)) {
                handleRpc(request, response);
            } else {
                handleAdmin(request, response, path);
            }
        } catch (Throwable ex) {
            ex.printStackTrace();
            if (!response.isWritten()) {
                writeJson(response, 500, failure("服务端内部错误"));
            }
        }
    }

    // ==================== MCP 端点 ====================

    /** 处理 {@code /aichat/mcp} 上的请求。 */
    private void handleRpc(Request request, Response response) {
        String method = request.getMethod();
        if ("OPTIONS".equalsIgnoreCase(method)) {
            writeCorsPreflight(response);
            return;
        }
        if ("GET".equalsIgnoreCase(method)) {
            // 本服务不主动推送消息，按 Streamable HTTP 规范允许返回 405
            response.setHeader("Allow", "POST, DELETE");
            writeJson(response, 405, rpcError(McpException.nullId(),
                    new McpException(McpProtocol.ERROR_INVALID_REQUEST, "本服务端不支持 GET 流式通道，请使用 POST")));
            return;
        }
        if ("DELETE".equalsIgnoreCase(method)) {
            // 会话是无状态的，删除会话只需成功返回；顺带提交该 session 遗留的直调轮次
            server.closeDirectRounds(request.getHeaders().get(McpProtocol.HEADER_SESSION_ID));
            response.setHeader("Cache-Control", "no-store");
            response.write(200);
            return;
        }
        if (!"POST".equalsIgnoreCase(method)) {
            response.setHeader("Allow", "POST, DELETE");
            writeJson(response, 405, failure("仅支持 POST"));
            return;
        }
        String accept = request.getHeaders().get("Accept");
        if (accept != null && !accept.contains("application/json") && !accept.contains("text/event-stream")
                && !accept.contains("*/*")) {
            writeJson(response, 406, failure("Accept 头必须包含 application/json 或 text/event-stream"));
            return;
        }
        String contentType = request.getHeaders().get("Content-Type");
        if (contentType != null && !contentType.toLowerCase().contains("application/json")) {
            writeJson(response, 415, failure("Content-Type 必须为 application/json"));
            return;
        }
        String clientIp = remoteIp(request);
        McpAccessTokenStore.Token token;
        try {
            token = authenticate(request);
        } catch (McpException ex) {
            writeJson(response, 401, rpcError(McpException.nullId(), ex));
            return;
        }
        String body = readBody(request);
        JsonElement parsed;
        try {
            parsed = McpJson.parse(body);
        } catch (McpException ex) {
            writeJson(response, 400, rpcError(McpException.nullId(), ex));
            return;
        }
        if (parsed.isJsonArray()) {
            handleBatch(parsed.getAsJsonArray(), token, clientIp, request, response);
            return;
        }
        if (!parsed.isJsonObject()) {
            writeJson(response, 400, rpcError(McpException.nullId(),
                    new McpException(McpProtocol.ERROR_INVALID_REQUEST, "请求必须是 JSON 对象或数组")));
            return;
        }
        JsonObject requestObject = parsed.getAsJsonObject();
        JsonObject reply = dispatch(requestObject, token, clientIp,
                request.getHeaders().get(McpProtocol.HEADER_SESSION_ID));
        if (reply == null) {
            response.setHeader("Cache-Control", "no-store");
            response.write(202);
            return;
        }
        applySessionHeader(request, response,
                McpProtocol.METHOD_INITIALIZE.equals(JsonConfig.getString(requestObject, "method")));
        writeJson(response, 200, reply);
    }

    /** 处理批量请求。 */
    private void handleBatch(JsonArray batch, McpAccessTokenStore.Token token, String clientIp, Request request,
            Response response) {
        JsonArray replies = new JsonArray();
        boolean hasInitialize = false;
        for (JsonElement element : batch) {
            if (!element.isJsonObject()) {
                replies.add(rpcError(McpException.nullId(),
                        new McpException(McpProtocol.ERROR_INVALID_REQUEST, "批量请求中的元素必须是 JSON 对象")));
                continue;
            }
            JsonObject requestObject = element.getAsJsonObject();
            if (McpProtocol.METHOD_INITIALIZE.equals(JsonConfig.getString(requestObject, "method"))) {
                hasInitialize = true;
            }
            JsonObject reply = dispatch(requestObject, token, clientIp,
                    request.getHeaders().get(McpProtocol.HEADER_SESSION_ID));
            if (reply != null) {
                replies.add(reply);
            }
        }
        if (replies.size() == 0) {
            response.setHeader("Cache-Control", "no-store");
            response.write(202);
            return;
        }
        if (hasInitialize) {
            applySessionHeader(request, response, true);
        }
        writeJson(response, 200, replies);
    }

    /**
     * 处理单条 JSON-RPC 消息。
     *
     * @param sessionId MCP session id，用于把同组直调归到同一轮
     * @return 响应对象；通知返回 null
     */
    private JsonObject dispatch(JsonObject request, McpAccessTokenStore.Token token, String clientIp,
            String sessionId) {
        if (McpProtocol.METHOD_TOOLS_CALL.equals(JsonConfig.getString(request, "method"))) {
            // 调试：确认客户端到底发了什么 tools/call 请求；过长时截断，避免日志被大参数淹没
            String raw = request.toString();
            System.out.println("[MCP] <- tools/call " + (raw.length() > 2000 ? raw.substring(0, 2000) + "..." : raw));
        }
        JsonElement id = request.get("id");
        boolean notification = id == null || id.isJsonNull();
        try {
            // 任意请求都算一次交互：该 session 已有轮次时刷新空闲计时
            server.touchDirectRound(sessionId, token);
            JsonObject result = server.handle(token, request, clientIp, sessionId);
            if (notification || result == null) {
                return null;
            }
            return McpJson.result(id, result);
        } catch (McpException ex) {
            if (notification) {
                return null;
            }
            return McpJson.error(id, ex);
        } catch (Throwable ex) {
            ex.printStackTrace();
            if (notification) {
                return null;
            }
            return McpJson.error(id,
                    new McpException(McpProtocol.ERROR_INTERNAL, "服务端内部错误：" + ex.getMessage(), ex));
        }
    }

    // ==================== 管理 API ====================

    /** 处理令牌/用量/价格等管理接口。 */
    private void handleAdmin(Request request, Response response, String path) {
        String method = request.getMethod();
        if ("OPTIONS".equalsIgnoreCase(method)) {
            writeCorsPreflight(response);
            return;
        }
        try {
            if ("/media".equals(path) || "/file".equals(path)) {
                media(request, response);
                return;
            }
            if ("/upload".equals(path)) {
                upload(request, response);
                return;
            }
            if (!adminEnabled) {
                writeJson(response, 404, failure("此 MCP 服务端未开放管理接口"));
                return;
            }
            if ("/token".equals(path)) {
                if ("GET".equalsIgnoreCase(method)) {
                    listTokens(request, response);
                } else if ("POST".equalsIgnoreCase(method)) {
                    createToken(request, response);
                } else {
                    writeJson(response, 405, failure("仅支持 GET/POST"));
                }
                return;
            }
            if ("/token/revoke".equals(path)) {
                updateTokenState(request, response, false);
                return;
            }
            if ("/token/delete".equals(path)) {
                updateTokenState(request, response, true);
                return;
            }
            if ("/usage/charts".equals(path)) {
                usageCharts(request, response);
                return;
            }
            if ("/usage".equals(path)) {
                usage(request, response);
                return;
            }
            if ("/status".equals(path)) {
                status(request, response);
                return;
            }
            if ("/tools".equals(path)) {
                tools(request, response);
                return;
            }
            if ("/whoami".equals(path)) {
                whoami(request, response);
                return;
            }
            writeJson(response, 404, failure("未知接口：" + path));
        } catch (IllegalArgumentException ex) {
            writeJson(response, 400, failure(ex.getMessage()));
        } catch (McpException ex) {
            writeJson(response, ex.getCode() == McpProtocol.ERROR_UNAUTHORIZED ? 401 : 400, failure(ex.getMessage()));
        } catch (Throwable ex) {
            ex.printStackTrace();
            writeJson(response, 500, failure("服务端内部错误"));
        }
    }

    /**
     * MCP 生成内容的统一访问入口。
     * <p>
     * 所有 MCP 工具生成的图片、语音等都会写入同一个本地存储，对外只暴露
     * {@code GET /aichat/mcp/media?file_id=...}。文件 id 由工具写入存储时生成，默认是
     * 入口接受服务端发出的 id 与历史遗留写法（会先统一归一化）。
     * 入口按扩展名或文件魔数返回正确的 Content-Type。
     * </p>
     */
    private void media(Request request, Response response) {
        if (!"GET".equalsIgnoreCase(request.getMethod())) {
            response.setHeader("Allow", "GET");
            writeJson(response, 405, failure("仅支持 GET"));
            return;
        }
        String id = query(request, "file_id");
        if (id == null || id.trim().isEmpty()) {
            // 兼容简写 id 参数
            id = query(request, "id");
        }
        if (id == null || id.trim().isEmpty()) {
            writeJson(response, 400, failure("缺少文件 id（file_id）"));
            return;
        }
        id = id.trim();
        if (!isSafeMediaId(id)) {
            writeJson(response, 400, failure("非法的文件 id"));
            return;
        }
        // 任意写法都接受：短 id 走索引解析、完整 id 直接解码，旧 hex id 原样通过
        String storageId = ObjectId.toHexResolved(id);
        if (storageId == null) {
            storageId = id;
        }
        // 本地模型只回传了“对象存储 url + 文件 id”：按 id 访问时先做 HEAD 形式校验，通过则直接跳转
        ObjectRedirects.Redirect redirect = ObjectRedirects.get().redirectOf(storageId);
        if (redirect != null) {
            response.setHeader("Cache-Control", "no-store");
            response.redirect(redirect.url);
            return;
        }
        if (mediaStorage == null) {
            writeJson(response, 404, failure("MCP 媒体存储未启用"));
            return;
        }
        // 保留期校验：登记过且全部过期的文件拒绝访问（未登记的历史文件仍可访问）
        if (fileRegistry != null) {
            long now = System.currentTimeMillis();
            boolean accessible = fileRegistry.isAccessible(storageId, now);
            if (!accessible) {
                writeJson(response, 404, failure("文件已过期或已清理"));
                return;
            }
            // 同一个文件可能被带扩展名请求（例如 xxx.png）：扩展名不影响保留期判断
            int dot = storageId.indexOf('.');
            if (dot > 0 && !fileRegistry.isAccessible(storageId.substring(0, dot), now)) {
                writeJson(response, 404, failure("文件已过期或已清理"));
                return;
            }
        }
        try {
            byte[] data = mediaStorage.download(storageId, null);
            if (data == null || data.length == 0) {
                writeJson(response, 404, failure("文件不存在或已清理"));
                return;
            }
            response.setHeader("Content-Type", mediaContentType(storageId, data));
            response.setHeader("Cache-Control", "public, max-age=86400");
            response.setHeader("Access-Control-Allow-Origin", "*");
            response.write(200, data);
        } catch (Throwable ex) {
            writeJson(response, 404, failure("文件不存在或已清理：" + id));
        }
    }

    /**
     * 上传文件到 MCP 存储。
     * <p>
     * 只接受通过 {@code mcp_upload_token} 签发的临时令牌，支持文件原始字节和 multipart 单文件表单。
     * 上传成功后登记到用户名下，返回 {@code file_id} 与 {@code url_template}。
     * </p>
     */
    private void upload(Request request, Response response) {
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            response.setHeader("Allow", "POST");
            writeJson(response, 405, failure("仅支持 POST"));
            return;
        }
        if (mediaStorage == null || fileRegistry == null || uploadTokens == null) {
            writeJson(response, 503, failure("MCP 文件上传未启用"));
            return;
        }
        String plaintext = plaintextToken(request);
        McpUploadTokenStore.Entry entry = plaintext == null ? null : uploadTokens.find(plaintext);
        if (entry == null) {
            writeJson(response, 401, failure("上传令牌无效或已过期：请先调用 " + McpServer.UPLOAD_TOKEN_TOOL
                    + " 获取临时令牌"));
            return;
        }
        ByteBuf body = request.getBody();
        int bodySize = body == null ? 0 : body.readableBytes();
        if (bodySize <= 0) {
            writeJson(response, 400, failure("请求体为空：请上传文件"));
            return;
        }
        String filename = trimToNull(query(request, "filename"));
        String requestType = trimToNull(request.getHeaders().get(HttpHeaderNames.CONTENT_TYPE));
        String mediaType = requestType == null ? "" : requestType.split(";", 2)[0].trim();
        boolean multipart = HttpHeaderValues.MULTIPART_FORM_DATA.toString().equalsIgnoreCase(mediaType);
        long maxBytes = maxUploadBytes();
        if (bodySize > maxBytes + (multipart ? MULTIPART_OVERHEAD_BYTES : 0L)) {
            writeUploadTooLarge(response, maxBytes);
            return;
        }
        byte[] data;
        if (multipart) {
            HttpPostRequestDecoder decoder = null;
            try {
                decoder = request.getFullPost();
                FileUpload file = singleMultipartFile(decoder);
                if (file == null || file.length() == 0) {
                    writeJson(response, 400, failure("multipart 表单必须包含一个完整且非空的文件"));
                    return;
                }
                if (file.length() > maxBytes) {
                    writeUploadTooLarge(response, maxBytes);
                    return;
                }
                data = file.get();
                if (filename == null) {
                    filename = trimToNull(file.getFilename());
                }
                requestType = trimToNull(file.getContentType());
            } catch (DecoderException | IllegalArgumentException | IndexOutOfBoundsException | IOException ex) {
                writeJson(response, 400, failure("无法解析 multipart 表单，请检查 boundary 和文件字段"));
                return;
            } finally {
                if (decoder != null) {
                    decoder.destroy();
                }
            }
        } else {
            data = new byte[bodySize];
            body.getBytes(body.readerIndex(), data);
        }
        int size = data.length;
        long now = System.currentTimeMillis();
        int cost = uploadCost(size);
        McpAccessTokenStore.Token token = entry.token;
        String uid = entry.uid;
        boolean billing = store != null && store.isBillingEnabled();
        McpAccessTokenStore.Charge charge = null;
        if (billing) {
            if (store.getPaidBalance(uid) < cost) {
                writeJson(response, 402, failure("额外配额不足，无法上传"));
                return;
            }
            try {
                charge = store.charge(token, "upload", cost, remoteIp(request), null);
            } catch (McpException ex) {
                writeJson(response, ex.getCode() == McpProtocol.ERROR_UNAUTHORIZED ? 401 : 402,
                        failure(ex.getMessage()));
                return;
            }
        }
        try {
            String id = mediaStorage.uploadIfNotExists(data, uploadExtension(filename, requestType), null);
            String storageKey = ObjectId.toHexResolved(id);
            if (storageKey == null) {
                storageKey = id;
            }
            String fullId = ObjectId.toBase64(storageKey);
            String contentType = requestType;
            try {
                String detected = mediaStorage.contentType(storageKey, null);
                if (detected != null && !detected.isEmpty()
                        && !"application/octet-stream".equalsIgnoreCase(detected)) {
                    contentType = detected;
                }
            } catch (Throwable ignored) {
                // 类型识别失败时退回上传文件的 Content-Type
            }
            long expiresAt = now + fileRegistry.getRetentionMs();
            fileRegistry.registerUpload(uid, fullId, storageKey, size, contentType, filename, now, expiresAt);
            if (charge != null) {
                store.commit(charge, 0, System.currentTimeMillis() - now, fullId.length(), true, true);
            }
            JsonObject dataJson = new JsonObject();
            dataJson.addProperty("success", true);
            dataJson.addProperty("short_id", ObjectId.shortId(fullId));
            dataJson.addProperty("created_at", now);
            dataJson.addProperty("expires_at", expiresAt);
            dataJson.addProperty("note", "返回的 short_id 可直接作为工具参数（url 类参数也接受该 id）。");
            writeJson(response, 200, dataJson);
        } catch (Throwable ex) {
            ex.printStackTrace();
            if (charge != null) {
                try {
                    store.refund(charge, "上传失败：" + ex);
                } catch (Throwable ignored) {
                    // 退款失败只影响账单，不影响响应
                }
            }
            writeJson(response, 500, failure("文件上传失败：" + (ex.getMessage() == null ? "未知错误" : ex.getMessage())));
        }
    }

    /** 只接受一个文件字段，普通表单字段不参与存储。 */
    private static FileUpload singleMultipartFile(HttpPostRequestDecoder decoder) {
        if (!decoder.isMultipart() || decoder.currentPartialHttpData() != null) {
            return null;
        }
        FileUpload file = null;
        for (InterfaceHttpData part : decoder.getBodyHttpDatas()) {
            if (part instanceof FileUpload) {
                if (file != null) {
                    return null;
                }
                file = (FileUpload) part;
            }
        }
        return file;
    }

    private void writeUploadTooLarge(Response response, long maxBytes) {
        writeJson(response, 413, failure("文件过大：上限 " + (maxBytes / (1024L * 1024L)) + " MiB"));
    }

    /** 归一化服务基址：去空白与末尾斜杠；null 返回空串。 */
    private static String normalizeBaseUrl(String value) {
        if (value == null) {
            return "";
        }
        String text = value.trim();
        while (text.endsWith("/")) {
            text = text.substring(0, text.length() - 1);
        }
        return text;
    }

    /** 上传费用：每 MiB 100 token（向上取整），最少 100。 */
    private static int uploadCost(long bytes) {
        long mib = (Math.max(0L, bytes) + 1024L * 1024L - 1L) / (1024L * 1024L);
        long cost = Math.max(1L, mib) * 100L;
        return (int) Math.min(cost, Integer.MAX_VALUE);
    }

    /** 读取上传大小上限（字节）：{@code -DmcpUploadMaxMb}，默认 64 MiB，最大 1 GiB。 */
    private static long maxUploadBytes() {
        String raw = System.getProperty(UPLOAD_MAX_MB_PROPERTY, "").trim();
        if (raw.isEmpty()) {
            return DEFAULT_UPLOAD_MAX_BYTES;
        }
        try {
            long mb = Long.parseLong(raw);
            if (mb <= 0) {
                return DEFAULT_UPLOAD_MAX_BYTES;
            }
            return Math.min(mb, 1024L) * 1024L * 1024L;
        } catch (NumberFormatException ex) {
            return DEFAULT_UPLOAD_MAX_BYTES;
        }
    }

    /** 上传文件的后缀：优先文件名，其次 Content-Type，猜不到返回空串。 */
    private static String uploadExtension(String filename, String contentType) {
        if (filename != null) {
            int dot = filename.lastIndexOf('.');
            if (dot >= 0 && dot < filename.length() - 1) {
                String suffix = filename.substring(dot + 1);
                if (suffix.matches("[0-9A-Za-z]{1,16}")) {
                    return "." + suffix.toLowerCase(Locale.ROOT);
                }
            }
        }
        String type = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        int semicolon = type.indexOf(';');
        if (semicolon >= 0) {
            type = type.substring(0, semicolon).trim();
        }
        switch (type) {
            case "image/png":
                return ".png";
            case "image/jpeg":
            case "image/jpg":
                return ".jpg";
            case "image/webp":
                return ".webp";
            case "image/gif":
                return ".gif";
            case "image/svg+xml":
                return ".svg";
            case "audio/mpeg":
            case "audio/mp3":
                return ".mp3";
            case "audio/wav":
            case "audio/x-wav":
                return ".wav";
            case "audio/ogg":
                return ".ogg";
            case "video/mp4":
                return ".mp4";
            case "video/webm":
                return ".webm";
            case "application/json":
                return ".json";
            case "text/plain":
                return ".txt";
            default:
                return "";
        }
    }

    /** 去空白；空串返回 null。 */
    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String text = value.trim();
        return text.isEmpty() ? null : text;
    }

    /**
     * 登记 MCP 工具产出的文件：只登记本 MCP 存储里确实存在的媒体 id，保留期从产出时开始算。
     *
     * @param uid     归属用户
     * @param mediaId 工具结果里的媒体 id（任意写法）
     */
    private void registerGeneratedFile(String uid, String mediaId) {
        if (fileRegistry == null || mediaStorage == null || uid == null || mediaId == null || mediaId.isEmpty()) {
            return;
        }
        String storageKey = ObjectId.toHexResolved(mediaId);
        if (storageKey == null) {
            return;
        }
        try {
            if (!mediaStorage.exists(storageKey, null)) {
                return;
            }
        } catch (Throwable ex) {
            return;
        }
        String contentType = null;
        try {
            contentType = mediaStorage.contentType(storageKey, null);
        } catch (Throwable ignored) {
            // 类型识别失败不影响登记
        }
        long now = System.currentTimeMillis();
        String fullId = ObjectId.toBase64(storageKey);
        fileRegistry.registerGenerated(uid, fullId, storageKey, 0L, contentType, null, now,
                now + fileRegistry.getRetentionMs());
    }

    /** 启动过期文件清理：每 5 分钟清理一次过期登记，并尝试物理删除已无引用的对象。 */
    private void startFileCleaner() {
        if (fileRegistry == null || mediaStorage == null) {
            return;
        }
        try {
            FILE_CLEANER.scheduleWithFixedDelay(this::cleanupExpiredFiles, 120L, 300L, TimeUnit.SECONDS);
        } catch (Throwable ex) {
            System.err.println("[MCP] 过期文件清理启动失败：" + ex);
        }
    }

    private void cleanupExpiredFiles() {
        try {
            for (String key : fileRegistry.cleanupExpired(System.currentTimeMillis())) {
                try {
                    mediaStorage.delete(key);
                } catch (Throwable ignored) {
                    // 删除失败只影响磁盘占用
                }
            }
        } catch (Throwable ex) {
            ex.printStackTrace();
        }
    }

    /** 媒体 id 只允许安全字符，避免路径穿越。 */
    private static boolean isSafeMediaId(String id) {
        if (id == null || id.isEmpty() || id.contains("..") || id.indexOf('/') >= 0 || id.indexOf('\\') >= 0) {
            return false;
        }
        return id.matches("[A-Za-z0-9._-]+");
    }

    /** 根据扩展名或文件魔数推断 Content-Type。 */
    private static String mediaContentType(String id, byte[] data) {
        String lower = id.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".wav")) return "audio/wav";
        if (lower.endsWith(".ogg")) return "audio/ogg";
        if (lower.endsWith(".m4a")) return "audio/mp4";
        if (lower.endsWith(".flac")) return "audio/flac";
        if (lower.endsWith(".aac")) return "audio/aac";
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".txt")) return "text/plain";
        // 图片 id 通常没有扩展名（内容哈希），用文件头判断
        return sniffMediaType(data);
    }

    /** 通过文件头识别常见图片/音频/视频类型。 */
    private static String sniffMediaType(byte[] data) {
        if (data == null || data.length < 4) {
            return "application/octet-stream";
        }
        if ((data[0] & 0xFF) == 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G') {
            return "image/png";
        }
        if ((data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8 && (data[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if (data[0] == 'G' && data[1] == 'I' && data[2] == 'F' && data[3] == '8') {
            return "image/gif";
        }
        if (data.length >= 12 && data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F') {
            if (data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P') {
                return "image/webp";
            }
            if (data[8] == 'W' && data[9] == 'A' && data[10] == 'V' && data[11] == 'E') {
                return "audio/wav";
            }
        }
        if (data[0] == 'O' && data[1] == 'g' && data[2] == 'g' && data[3] == 'S') {
            return "audio/ogg";
        }
        if (data[0] == 'I' && data[1] == 'D' && data[2] == '3') {
            return "audio/mpeg";
        }
        if ((data[0] & 0xFF) == 0xFF
                && ((data[1] & 0xFF) == 0xFB || (data[1] & 0xFF) == 0xF3 || (data[1] & 0xFF) == 0xF2)) {
            return "audio/mpeg";
        }
        if (data.length >= 12 && data[4] == 'f' && data[5] == 't' && data[6] == 'y' && data[7] == 'p') {
            return "video/mp4";
        }
        return "application/octet-stream";
    }

    /**
     * 创建令牌。
     * <p>
     * 用户标识只取自 URL 查询参数（由外部框架注入），请求体不再携带；
     * 请求体仅提供备注名、额度上限与有效期。
     * </p>
     */
    private void createToken(Request request, Response response) throws McpException {
        JsonObject body = readJsonObject(request);
        String uid = requireUid(request);
        String name = JsonConfig.getString(body, "name");
        Integer quotaLimit = intField(body, "quotaLimit");
        Long expiresAt = longField(body, "expiresAt");
        Integer expiresInDays = intField(body, "expiresInDays");
        // 0 或负数表示不设置有效期，避免创建出“立即过期”的令牌
        if (expiresAt == null && expiresInDays != null && expiresInDays.intValue() > 0) {
            expiresAt = Long.valueOf(System.currentTimeMillis() + expiresInDays.longValue() * 86400000L);
        }
        try {
            McpAccessTokenStore.CreatedToken created = store.createToken(uid, name,
                    quotaLimit == null ? 0 : quotaLimit.intValue(), expiresAt);
            JsonObject data = created.getToken().toJson();
            // 明文只在此处返回一次，客户端需自行保存
            data.addProperty("token", created.getPlaintext());
            data.addProperty("paidBalance", store.getPaidBalance(uid));
            writeJson(response, 200, success(data));
            logger.info("为用户 " + uid + " 创建 MCP 访问令牌 #" + created.getToken().getId());
        } catch (java.sql.SQLException ex) {
            ex.printStackTrace();
            throw new McpException(McpProtocol.ERROR_INTERNAL, "创建令牌失败：" + ex.getMessage(), ex);
        }
    }

    /** 列出令牌（用户标识取自 URL 查询参数）。 */
    private void listTokens(Request request, Response response) {
        String uid = requireUid(request);
        JsonObject data = new JsonObject();
        JsonArray tokens = new JsonArray();
        for (McpAccessTokenStore.Token token : store.listTokens(uid)) {
            tokens.add(token.toJson());
        }
        data.add("tokens", tokens);
        data.addProperty("paidBalance", store.getPaidBalance(uid));
        data.addProperty("callCost", server.getCallCost());
        writeJson(response, 200, success(data));
    }

    /** 吊销或删除令牌（用户标识取自 URL 查询参数，请求体只带令牌 id）。 */
    private void updateTokenState(Request request, Response response, boolean delete) throws McpException {
        JsonObject body = readJsonObject(request);
        String uid = requireUid(request);
        Integer id = intField(body, "id");
        if (id == null) {
            throw new IllegalArgumentException("缺少令牌 id");
        }
        boolean changed = delete ? store.deleteToken(uid, id.longValue())
                : store.revokeToken(uid, id.longValue());
        JsonObject data = new JsonObject();
        data.addProperty("id", id.intValue());
        data.addProperty("changed", changed);
        writeJson(response, changed ? 200 : 404, changed ? success(data) : failure("令牌不存在或不属于该用户"));
    }

    /** 查询消费记录（用户标识取自 URL 查询参数）。 */
    private void usage(Request request, Response response) {
        String uid = requireUid(request);
        String tokenIdText = query(request, "tokenId");
        Integer limit = parseInt(query(request, "limit"));
        Long tokenId = null;
        if (tokenIdText != null && !tokenIdText.trim().isEmpty()) {
            try {
                tokenId = Long.valueOf(tokenIdText.trim());
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("tokenId 必须是数字");
            }
        }
        JsonArray records = new JsonArray();
        List<McpAccessTokenStore.UsageRecord> list = store.listUsage(uid, tokenId, limit == null ? 100 : limit.intValue());
        for (McpAccessTokenStore.UsageRecord record : list) {
            records.add(record.toJson());
        }
        JsonObject data = new JsonObject();
        data.add("records", records);
        data.addProperty("count", list.size());
        data.add("statistics", store.statistics(uid));
        writeJson(response, 200, success(data));
    }

    /** 查询消费图表聚合（按工具类型 + 按日；用户标识取自 URL 查询参数）。 */
    private void usageCharts(Request request, Response response) {
        String uid = requireUid(request);
        Integer days = parseInt(query(request, "days"));
        JsonObject data = store.usageCharts(uid, days == null ? 30 : days.intValue());
        data.add("statistics", store.statistics(uid));
        writeJson(response, 200, success(data));
    }

    /** 统计信息。 */
    private void status(Request request, Response response) {
        String uid = query(request, "uid");
        JsonObject data = new JsonObject();
        data.add("statistics", store.statistics(uid));
        data.addProperty("callCost", server.getCallCost());
        data.addProperty("serverName", serverName);
        JsonArray tools = new JsonArray();
        for (ToolData tool : registry.getStaticTools()) {
            tools.add(server.getToolPrefix() + tool.name);
        }
        data.add("staticTools", tools);
        writeJson(response, 200, success(data));
    }

    /** 工具列表（管理用途，不需要令牌）。 */
    private void tools(Request request, Response response) {
        String uid = query(request, "uid");
        JsonArray tools = new JsonArray();
        for (ToolData tool : registry.list(uid)) {
            // 管理页与 tools/list 保持一致：有媒体存储时展示 URL 上下文的参数说明。
            ToolData exposed = mediaStorage == null ? tool : tool.forUrlContext();
            JsonObject item = new JsonObject();
            item.addProperty("name", server.getToolPrefix() + exposed.name);
            item.addProperty("description", exposed.description);
            item.addProperty("price", server.getCallCost());
            item.addProperty("callPrice", server.getCallCost());
            JsonObject params = new JsonObject();
            if (exposed.params != null) {
                for (Map.Entry<String, String> entry : exposed.params.entrySet()) {
                    params.addProperty(entry.getKey(), entry.getValue());
                }
            }
            item.add("params", params);
            tools.add(item);
        }
        JsonObject data = new JsonObject();
        data.add("tools", tools);
        data.addProperty("callCost", server.getCallCost());
        writeJson(response, 200, success(data));
    }

    /** 用令牌自检：返回令牌信息、剩余额度与工具数量。 */
    private void whoami(Request request, Response response) throws McpException {
        McpAccessTokenStore.Token token = authenticate(request);
        JsonObject data = token.toJson();
        data.addProperty("paidBalance", store.getPaidBalance(token.getUid()));
        data.addProperty("callCost", server.getCallCost());
        data.addProperty("toolCount", registry.list(token.getUid()).size());
        writeJson(response, 200, success(data));
    }

    // ==================== 工具方法 ====================

    /**
     * 读取请求里的明文令牌：支持 {@code Authorization: Bearer/Token xxx} 与 {@code X-MCP-Token}。
     *
     * @param request 请求
     * @return 明文令牌；缺失时返回 null
     */
    private static String plaintextToken(Request request) {
        String plaintext = null;
        String authorization = request.getHeaders().get(McpProtocol.HEADER_AUTHORIZATION);
        if (authorization != null) {
            String trimmed = authorization.trim();
            if (trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
                plaintext = trimmed.substring(7).trim();
            } else if (trimmed.regionMatches(true, 0, "Token ", 0, 6)) {
                plaintext = trimmed.substring(6).trim();
            } else if (!trimmed.isEmpty() && trimmed.indexOf(' ') < 0) {
                plaintext = trimmed;
            }
        }
        if (plaintext == null || plaintext.isEmpty()) {
            plaintext = request.getHeaders().get(McpProtocol.HEADER_MCP_TOKEN);
        }
        return plaintext == null || plaintext.trim().isEmpty() ? null : plaintext.trim();
    }

    /** 取 Bearer 或 X-MCP-Token 令牌并校验。 */
    private McpAccessTokenStore.Token authenticate(Request request) throws McpException {
        String plaintext = plaintextToken(request);
        if (plaintext == null) {
            throw McpException.unauthorized("缺少访问令牌，请在 Authorization 头中提供 Bearer mcp_xxx");
        }
        McpAccessTokenStore.Token token = store.findByPlaintext(plaintext);
        if (token == null) {
            throw McpException.unauthorized("访问令牌无效");
        }
        if (!token.isUsable(System.currentTimeMillis())) {
            throw McpException.unauthorized("访问令牌已停用或已过期");
        }
        return token;
    }

    /** 在 initialize 请求时返回会话标识头。 */
    private void applySessionHeader(Request request, Response response, boolean initialize) {
        String existing = request.getHeaders().get(McpProtocol.HEADER_SESSION_ID);
        if (existing != null && !existing.isEmpty()) {
            response.setHeader(McpProtocol.HEADER_SESSION_ID, existing);
            return;
        }
        if (initialize) {
            response.setHeader(McpProtocol.HEADER_SESSION_ID, UUID.randomUUID().toString());
        }
        String protocolVersion = request.getHeaders().get(McpProtocol.HEADER_PROTOCOL_VERSION);
        if (protocolVersion != null && !protocolVersion.isEmpty()) {
            response.setHeader(McpProtocol.HEADER_PROTOCOL_VERSION, protocolVersion);
        }
    }

    /** 路径规范化：空串与带尾斜杠视为根路径。 */
    private static String normalizePath(String path) {
        if (path == null || path.isEmpty()) {
            return "/";
        }
        String normalized = path;
        while (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized.isEmpty() ? "/" : normalized;
    }

    /** 是否为 MCP 协议端点路径。 */
    private static boolean isRpcPath(String path) {
        return "/".equals(path);
    }

    /** 读取请求体文本。 */
    private static String readBody(Request request) {
        ByteBuf body = request.getBody();
        if (body == null) {
            return "";
        }
        try {
            return body.toString(StandardCharsets.UTF_8);
        } catch (Throwable ex) {
            return "";
        }
    }

    /** 读取 JSON 对象请求体。 */
    private static JsonObject readJsonObject(Request request) throws McpException {
        String body = readBody(request);
        if (body.trim().isEmpty()) {
            return new JsonObject();
        }
        return McpJson.parseObject(body);
    }

    /** 客户端 IP。 */
    private static String remoteIp(Request request) {
        try {
            InetSocketAddress remote = request.getRemote();
            if (remote != null && remote.getAddress() != null) {
                return remote.getAddress().getHostAddress();
            }
        } catch (Throwable ex) {
            // 忽略：部分连接（如本地文件）没有远端地址
        }
        return null;
    }

    /** 读取查询参数（URL 解码由框架完成）。 */
    private static String query(Request request, String key) {
        Map<String, String> query = request.getQuery();
        return query == null ? null : query.get(key);
    }

    /** 读取 URL 查询参数中的用户标识（由外部框架注入）；缺失时返回 400。 */
    private static String requireUid(Request request) {
        String uid = query(request, "uid");
        if (uid == null || uid.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少用户标识");
        }
        return uid.trim();
    }

    /** 读取整数字段。 */
    private static Integer intField(JsonObject object, String key) {
        String text = JsonConfig.getString(object, key);
        if (text == null) {
            return null;
        }
        try {
            return Integer.valueOf(text.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(key + " 必须是整数");
        }
    }

    /** 读取长整数字段。 */
    private static Long longField(JsonObject object, String key) {
        String text = JsonConfig.getString(object, key);
        if (text == null) {
            return null;
        }
        try {
            return Long.valueOf(text.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(key + " 必须是整数");
        }
    }

    /** 解析可空整数。 */
    private static Integer parseInt(String text) {
        if (text == null || text.trim().isEmpty()) {
            return null;
        }
        try {
            return Integer.valueOf(text.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("limit 必须是整数");
        }
    }

    /** 写 JSON 响应（状态码 + JSON 内容类型）。 */
    private void writeJson(Response response, int status, JsonElement body) {
        byte[] bytes = (body == null ? "{}" : body.toString()).getBytes(StandardCharsets.UTF_8);
        response.setHeader("Content-Type", McpProtocol.CONTENT_TYPE_JSON);
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Access-Control-Allow-Origin", "*");
        response.setHeader("Access-Control-Expose-Headers", McpProtocol.HEADER_SESSION_ID);
        response.write(status, bytes);
    }

    /** 写 CORS 预检响应。 */
    private void writeCorsPreflight(Response response) {
        response.setHeader("Access-Control-Allow-Origin", "*");
        response.setHeader("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
        response.setHeader("Access-Control-Allow-Headers",
                "Authorization, Content-Type, " + McpProtocol.HEADER_SESSION_ID + ", "
                        + McpProtocol.HEADER_PROTOCOL_VERSION + ", " + McpProtocol.HEADER_MCP_TOKEN);
        response.setHeader("Access-Control-Max-Age", "86400");
        response.write(204);
    }

    /** 成功响应包装：{@code {"ok":true,"data":...}}。 */
    private static JsonObject success(JsonObject data) {
        JsonObject json = new JsonObject();
        json.addProperty("ok", true);
        json.add("data", data == null ? new JsonObject() : data);
        return json;
    }

    /** 失败响应包装：{@code {"ok":false,"error":"..."}}。 */
    private static JsonObject failure(String message) {
        JsonObject json = new JsonObject();
        json.addProperty("ok", false);
        json.addProperty("error", message == null ? "未知错误" : message);
        return json;
    }

    /** JSON-RPC 错误响应（HTTP 层使用）。 */
    private static JsonObject rpcError(JsonElement id, McpException ex) {
        return McpJson.error(id, ex);
    }
}
