package com.khjxiaogu.aiwuxia.mcp.server;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.llm.AIOutput;
import com.khjxiaogu.aiwuxia.llm.ToolData;
import com.khjxiaogu.aiwuxia.llm.ToolJob;
import com.khjxiaogu.aiwuxia.llm.ToolResult;
import com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallContext;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallManager;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolFileResolver;
import com.khjxiaogu.aiwuxia.mcp.protocol.McpException;
import com.khjxiaogu.aiwuxia.mcp.protocol.McpJson;
import com.khjxiaogu.aiwuxia.mcp.protocol.McpProtocol;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModel;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelCancelledException;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelHandshaker;
import com.khjxiaogu.aiwuxia.state.history.message.AudioContent;
import com.khjxiaogu.aiwuxia.state.history.message.ImageContent;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContent;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContents;
import com.khjxiaogu.aiwuxia.state.history.message.MutableMessageContents;
import com.khjxiaogu.aiwuxia.state.history.message.PlainText;
import com.khjxiaogu.aiwuxia.state.history.message.VideoContent;
import com.khjxiaogu.aiwuxia.utils.ObjectId;
import com.khjxiaogu.aiwuxia.utils.ToolProgress;

/**
 * MCP 服务端的协议实现（与传输方式无关）。
 * <p>
 * 负责处理单条 JSON-RPC 消息：{@code initialize}、{@code ping}、{@code tools/list}、
 * {@code tools/call} 以及各类通知，并在 {@code tools/call} 前后完成计费：
 * </p>
 * <ol>
 *   <li>按 {@link McpToolRegistry} 查找当前用户可调用的 {@link ToolData}；</li>
 *   <li>按固定调用费 {@link #CALL_COST} 预扣费用（{@link McpAccessTokenStore#charge}）；</li>
 *   <li>执行工具（{@link ToolData#tool}，入参为 JSON 文本），并收集工具通过
 *       {@link AIOutput#addUsage} 写入的内部用量；</li>
 *   <li>成功则按内部用量结算“固定调用费 + 内部费用合计”
 *       （{@link McpAccessTokenStore#commit}），失败则退回固定调用费并以 {@code isError} 结果回传。</li>
 *   <li>工具明确标记为简单失败（{@link ToolResult#isSuccess()} 为 false，例如网络不可达、服务不存在）时，
 *       只免除固定调用费，工具内部已经产生的用量照常结算。</li>
 *   <li>声明为异步（{@code ToolData.async}）的工具不等待完成，立即返回任务 id 作为
 *       {@code task_id}；该 id 只对提交任务的用户生效、与任务本身无关，客户端用内置的
 *       {@value #TASK_RESULT_TOOL} 工具轮询结果。</li>
 *   <li>需要中止时用内置的 {@value #TASK_CANCEL_TOOL}：本地模型执行方按任务实际实现决定能否取消
 *       并回报未消费部分的返还比例；取消成功按该比例退还预扣的固定调用费，已消费部分仍然扣除，
 *       排队阶段取消固定全额返还。任务确实存在但执行方无法中止时直接返回
 *       {@value #TASK_RUNNING_CANNOT_CANCEL}，任务不存在/已过期与任务已结束各有独立提示，三者不混用。</li>
 *   <li>声明为同步的工具也会在后台线程执行，但最多等待 {@link #SYNC_WAIT_MS}（20 秒）；
 *       到时仍未完成就立即转为异步任务、返回任务 id，任务在后台继续执行，
 *       计费同样在任务真正完成时结算。</li>
 * </ol>
 * <p>
 * 计费公式为 {@code CALL_COST + Σ ceil(usage.getEquivantTokens())}：固定调用费与工具无关；
 * 工具内部产生的每一笔用量按与主流程补充配额一致的向上取整方式折算，执行完成后统一结算。
 * </p>
 * <p>
 * 成功执行后还会做一次固定的多媒体处理：把结果中的图片/音频/视频 id（以及
 * {@code 图片id：xxx} 这类文本引用）交给 {@link MediaUrlResolver} 换成可访问链接，
 * 不再把内部 id 直接返回给 MCP 客户端。
 * </p>
 * <p>
 * 本类不接触 HTTP、不解析 Authorization 头，认证结果（{@link McpAccessTokenStore.Token}）
 * 由传输层传入后调用 {@link #handle}，因此也可以被 stdio 等其他传输复用。
 * </p>
 */
public class McpServer {

    /** 每次工具调用的固定费用（额外配额单位），工具内部产生的用量在此基础上另行结算。 */
    public static final int CALL_COST = 100;
    /** 通用异步任务查询工具名。 */
    public static final String TASK_RESULT_TOOL = "mcp_task_result";
    /**
     * 异步任务取消工具名。
     * <p>
     * 只对仍在执行、且能定位到本地模型请求的异步任务有效：取消是否成功由本地模型连接器按任务
     * 实际实现决定。取消成功后按连接器返回的返还比例退还本次调用预扣的固定调用费，已经消费的
     * 部分仍然扣除；排队阶段取消固定全额返还。
     * </p>
     * <p>
     * 结果只有三种，互不混用：任务不存在或已过期时返回“任务不存在或已过期”；任务已经结束时返回
     * “任务已经结束，无法取消”；任务确实存在、仍在执行、但执行方无法中止时直接返回
     * {@value #TASK_RUNNING_CANNOT_CANCEL}，任务继续执行。
     * </p>
     */
    public static final String TASK_CANCEL_TOOL = "mcp_task_cancel";
    /** 任务确实存在且仍在执行、但执行方无法中止时的统一提示。 */
    private static final String TASK_RUNNING_CANNOT_CANCEL = "任务已在执行，无法取消";
    /** 当前配额查询工具名。 */
    public static final String QUOTA_TOOL = "mcp_quota";
    /** 用户名下文件列表工具名。 */
    public static final String FILES_TOOL = "mcp_files";
    /** 临时上传令牌签发工具名。 */
    public static final String UPLOAD_TOKEN_TOOL = "mcp_upload_token";
    /** 默认的 MCP 工具名前缀。 */
    public static final String DEFAULT_TOOL_PREFIX = "k_mm_";
    /** 工具名前缀系统属性（未在 mcp.json 配置时使用）。 */
    public static final String TOOL_PREFIX_PROPERTY = "mcpToolPrefix";
    /** 异步任务结果从任务完成时起保留 24 小时。 */
    private static final long FINISHED_TASK_TTL_MS = TimeUnit.HOURS.toMillis(24);
    /** 单次查询异步任务最多等待时间，避免 MCP 客户端超时。 */
    private static final long TASK_WAIT_SECONDS = 20L;
    /**
     * 剩余时间低于该值时不再显示具体秒数。
     * <p>
     * 已执行时间达到或超过上报的预计总耗时（折算后剩余为 0），或折算后不足 1 秒时，
     * 显示“0秒”对 AI 客户端没有信息量，改为提示“即将完成”。
     * </p>
     */
    private static final long MIN_REMAINING_DISPLAY_MS = 1000L;
    /**
     * 同步工具在 HTTP 请求内最多等待的时间：20 秒。
     * <p>
     * 任何工具（不区分是否声明为异步）只要从本次 {@code tools/call} 开始算已经超过该时间
     * 仍未完成，就立即转为异步任务并返回任务 id，由 {@value #TASK_RESULT_TOOL} 查询结果，
     * 避免把调用方连接卡住（网络、本地模型、数据库都可能长时间不返回）。
     * </p>
     */
    private static final long SYNC_WAIT_MS = 20_000L;

    /** 任务 id 长度：4 位。 */
    private static final int TASK_CODE_LENGTH = 4;
    /** 任务 id 字符集：base62（0-9、A-Z、a-z）。 */
    private static final String TASK_CODE_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    /**
     * 生成任务 id 时的随机重试次数。
     * <p>
     * id 空间为 {@code 62^4 ≈ 1.5 × 10^7}，正常情况下第一次就能拿到空位；这里只用随机数，
     * 与任务本身没有任何关联。重试耗尽后改为从随机起点顺序扫描，保证一定能登记成功。
     * </p>
     */
    private static final int TASK_CODE_RANDOM_ATTEMPTS = 64;

    /**
     * 同步工具的执行线程池。
     * <p>
     * 同步工具的 {@code run} 也可能阻塞（例如同步的 HTTP 调用），不能占用 HTTP 请求线程；
     * 线程为守护线程，不阻止进程退出。线程数不设上限，与 {@link ToolJob} 的线程池风格一致。
     * </p>
     */
    private static final AtomicInteger TOOL_THREAD_SEQUENCE = new AtomicInteger();
    private static final ExecutorService TOOL_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "mcp-tool-" + TOOL_THREAD_SEQUENCE.incrementAndGet());
        thread.setDaemon(true);
        return thread;
    });

    /**
     * 多媒体 id → 可访问链接的解析器。
     * <p>
     * MCP 服务端在返回工具结果前，会把多媒体内容里的裸 id（图片/音频/视频 id、以及
     * {@code 图片id：xxx} 这类文本引用）交给本解析器换成链接，避免把内部 id 直接发给外部客户端。
     * </p>
     */
    @FunctionalInterface
    public interface MediaUrlResolver {
        /**
         * 把多媒体 id 解析为可访问链接。
         *
         * @param id       多媒体 id
         * @param addUsage 解析过程中产生的用量接收方，可为 null
         * @return 可访问链接；解析失败时返回 null 或原 id 由调用方回退
         */
        String resolve(String id, Consumer<UsageIntf<?>> addUsage);
    }

    /**
     * 工具产出文件的登记回调。
     * <p>
     * MCP 工具返回的图片/音频/视频等会经本回调登记到文件登记表（归属当前令牌用户），
     * 供 {@value #FILES_TOOL} 列出并按保留期清理；为 null 时不登记。
     * </p>
     */
    @FunctionalInterface
    public interface FileRegistrar {
        /**
         * 登记一个工具产出的媒体文件。
         *
         * @param uid     归属用户（令牌用户），可为 null（不登记）
         * @param mediaId 媒体 id（任意写法，由实现归一化）
         */
        void register(String uid, String mediaId);
    }

    /** 工具注册表。 */
    private final McpToolRegistry registry;
    /** 令牌与计费存储。 */
    private final McpAccessTokenStore store;
    /** 服务名称，写入 initialize 响应的 serverInfo。 */
    private final String serverName;
    /** 服务版本，写入 initialize 响应的 serverInfo。 */
    private final String serverVersion;
    /** 多媒体 id → 链接解析器，可为 null（不处理多媒体 id）。 */
    private final MediaUrlResolver mediaUrlResolver;
    /** 工具入参文件引用解析器（URL → 对象存储 ID），可为 null。 */
    private final ToolFileResolver fileResolver;
    /** 文件登记表，可为 null（不启用文件列表）。 */
    private final McpFileRegistry fileRegistry;
    /** 工具产出文件登记回调，可为 null。 */
    private final FileRegistrar fileRegistrar;
    /** 临时上传令牌表，可为 null（不签发上传令牌）。 */
    private final McpUploadTokenStore uploadTokens;
    /** MCP 服务对外的真实基址（不含末尾斜杠）；未配置时为空串。 */
    private final String baseUrl;
    /** 发送给客户端的工具名前缀；空串表示不加前缀。 */
    private final String toolPrefix;
    /** 任务 id → 异步工具任务；键为「令牌用户 | 任务 id」，同名 id 在不同用户之间互不影响。 */
    private final Map<String, AsyncTask> asyncTasks = new ConcurrentHashMap<>();

    /** 外部直调轮次的空闲提交时间：20 秒内没有任何交互就结束本轮（提交并按正常结束处理）。 */
    private static final long ROUND_IDLE_MS = 20_000L;

    /** (令牌用户 | MCP session) → 临时轮次上下文；同组连续的工具调用合并成一轮。 */
    private final Map<String, DirectRound> directRounds = new ConcurrentHashMap<>();

    /** 空闲轮次清扫线程。 */
    private final ScheduledExecutorService roundSweeper;

    /**
     * 创建协议实现。
     *
     * @param registry      工具注册表
     * @param store         令牌与计费存储
     * @param serverName    服务名称，null 时使用 {@code MCP}
     * @param serverVersion 服务版本，null 时使用 {@code 0.0.1}
     */
    public McpServer(McpToolRegistry registry, McpAccessTokenStore store, String serverName, String serverVersion) {
        this(registry, store, serverName, serverVersion, null);
    }

    /**
     * 创建协议实现，并在返回工具结果前把多媒体 id 解析为链接。
     *
     * @param registry        工具注册表
     * @param store           令牌与计费存储
     * @param serverName      服务名称，null 时使用 {@code MCP}
     * @param serverVersion   服务版本，null 时使用 {@code 0.0.1}
     * @param mediaUrlResolver 多媒体 id → 链接解析器，可为 null
     */
    public McpServer(McpToolRegistry registry, McpAccessTokenStore store, String serverName, String serverVersion,
            MediaUrlResolver mediaUrlResolver) {
        this(registry, store, serverName, serverVersion, mediaUrlResolver, null);
    }

    /**
     * 创建协议实现，并指定工具入参的文件引用解析器。
     *
     * @param registry        工具注册表
     * @param store           令牌与计费存储
     * @param serverName      服务名称，null 时使用 {@code MCP}
     * @param serverVersion   服务版本，null 时使用 {@code 0.0.1}
     * @param mediaUrlResolver 多媒体 id → 链接解析器，可为 null
     * @param fileResolver    工具入参 URL → 对象存储 ID 的解析器，可为 null
     */
    public McpServer(McpToolRegistry registry, McpAccessTokenStore store, String serverName, String serverVersion,
            MediaUrlResolver mediaUrlResolver, ToolFileResolver fileResolver) {
        this(registry, store, serverName, serverVersion, mediaUrlResolver, fileResolver, null, null);
    }

    /**
     * 创建协议实现，并指定文件登记表与产出文件登记回调。
     *
     * @param registry        工具注册表
     * @param store           令牌与计费存储
     * @param serverName      服务名称，null 时使用 {@code MCP}
     * @param serverVersion   服务版本，null 时使用 {@code 0.0.1}
     * @param mediaUrlResolver 多媒体 id → 链接解析器，可为 null
     * @param fileResolver    工具入参 URL → 对象存储 ID 的解析器，可为 null
     * @param fileRegistry    文件登记表，可为 null（不注册 {@value #FILES_TOOL}）
     * @param fileRegistrar   工具产出文件登记回调，可为 null
     */
    public McpServer(McpToolRegistry registry, McpAccessTokenStore store, String serverName, String serverVersion,
            MediaUrlResolver mediaUrlResolver, ToolFileResolver fileResolver, McpFileRegistry fileRegistry,
            FileRegistrar fileRegistrar) {
        this(registry, store, serverName, serverVersion, mediaUrlResolver, fileResolver, fileRegistry, fileRegistrar,
                null, null);
    }

    /**
     * 创建协议实现，并指定文件登记表、产出登记回调、临时上传令牌表与服务基址。
     *
     * @param registry        工具注册表
     * @param store           令牌与计费存储
     * @param serverName      服务名称，null 时使用 {@code MCP}
     * @param serverVersion   服务版本，null 时使用 {@code 0.0.1}
     * @param mediaUrlResolver 多媒体 id → 链接解析器，可为 null
     * @param fileResolver    工具入参 URL → 对象存储 ID 的解析器，可为 null
     * @param fileRegistry    文件登记表，可为 null（不注册 {@value #FILES_TOOL}）
     * @param fileRegistrar   工具产出文件登记回调，可为 null
     * @param uploadTokens    临时上传令牌表，可为 null（不注册 {@value #UPLOAD_TOKEN_TOOL}）
     * @param baseUrl         MCP 服务对外的真实基址（例如 {@code http://host:8999/aichat/mcp}），可为 null
     */
    public McpServer(McpToolRegistry registry, McpAccessTokenStore store, String serverName, String serverVersion,
            MediaUrlResolver mediaUrlResolver, ToolFileResolver fileResolver, McpFileRegistry fileRegistry,
            FileRegistrar fileRegistrar, McpUploadTokenStore uploadTokens, String baseUrl) {
        this(registry, store, serverName, serverVersion, mediaUrlResolver, fileResolver, fileRegistry, fileRegistrar,
                uploadTokens, baseUrl, null);
    }

    /**
     * 创建协议实现。
     *
     * @param registry        工具注册表
     * @param store           令牌与计费存储
     * @param serverName      服务名称，null 时使用 {@code MCP}
     * @param serverVersion   服务版本，null 时使用 {@code 0.0.1}
     * @param mediaUrlResolver 多媒体 id → 链接解析器，可为 null
     * @param fileResolver    工具入参 URL → 对象存储 ID 的解析器，可为 null
     * @param fileRegistry    文件登记表，可为 null（不注册 {@value #FILES_TOOL}）
     * @param fileRegistrar   工具产出文件登记回调，可为 null
     * @param uploadTokens    临时上传令牌表，可为 null（不注册 {@value #UPLOAD_TOKEN_TOOL}）
     * @param baseUrl         MCP 服务对外的真实基址（例如 {@code http://host:8999/aichat/mcp}），可为 null
     * @param toolPrefix      工具名前缀；null 时取系统属性 {@value #TOOL_PREFIX_PROPERTY}，再缺省为
     *                        {@value #DEFAULT_TOOL_PREFIX}；空串表示不加前缀
     */
    public McpServer(McpToolRegistry registry, McpAccessTokenStore store, String serverName, String serverVersion,
            MediaUrlResolver mediaUrlResolver, ToolFileResolver fileResolver, McpFileRegistry fileRegistry,
            FileRegistrar fileRegistrar, McpUploadTokenStore uploadTokens, String baseUrl, String toolPrefix) {
        this.registry = registry == null ? new McpToolRegistry() : registry;
        this.store = store;
        this.serverName = serverName == null ? "MCP" : serverName;
        this.serverVersion = serverVersion == null ? "0.0.1" : serverVersion;
        this.mediaUrlResolver = mediaUrlResolver;
        this.fileResolver = fileResolver;
        this.fileRegistry = fileRegistry;
        this.fileRegistrar = fileRegistrar;
        this.uploadTokens = uploadTokens;
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.toolPrefix = resolveToolPrefix(toolPrefix);
        // 通用异步任务查询工具：所有 tool.async == true 的 MCP 工具都会返回任务 id
        this.registry.register(createTaskResultTool());
        this.registry.register(createTaskCancelTool());
        this.registry.register(createQuotaTool());
        if (fileRegistry != null) {
            this.registry.register(createFilesTool());
        }
        if (uploadTokens != null) {
            this.registry.register(createUploadTokenTool());
        }
        // 外部直调没有对话轮次：按 (令牌用户, session) 归组，空闲超时后统一提交
        this.roundSweeper = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "mcp-round-sweeper");
            t.setDaemon(true);
            return t;
        });
        this.roundSweeper.scheduleWithFixedDelay(this::sweepDirectRounds, 1L, 1L, TimeUnit.SECONDS);
        this.roundSweeper.scheduleWithFixedDelay(this::cleanupAsyncTasks, 5L, 5L, TimeUnit.MINUTES);
    }

    /**
     * 外部 MCP 直调的一轮。
     * <p>
     * 协议本身没有对话轮次，这里按“令牌用户 + {@code Mcp-Session-Id}”归组：同一组连续的工具调用
     * 共用同一个 {@link ToolCallContext}，工具放进上下文的本轮数据对象（例如文档库草稿）会在
     * 整组调用结束后统一提交。空闲超过 {@link #ROUND_IDLE_MS} 且没有在执行的调用即提交。
     * </p>
     */
    private static final class DirectRound {
        final String key;
        final ToolCallContext context;
        /** 最后一次交互时间（毫秒）。 */
        final AtomicLong lastActive = new AtomicLong();
        /** 正在执行的调用数；大于 0 时清扫不会提交本轮。 */
        final AtomicInteger inflight = new AtomicInteger();

        DirectRound(String key, ToolFileResolver fileResolver) {
            this.key = key;
            ToolCallManager manager = new ToolCallManager();
            manager.setFileResolver(fileResolver);
            this.context = ToolCallContext.create(manager, null, null);
            touch();
        }

        void touch() {
            lastActive.set(System.currentTimeMillis());
        }
    }

    /** 轮次键：同一令牌用户 + 同一 MCP session 视为同一轮。 */
    private static String directRoundKey(String sessionId, McpAccessTokenStore.Token token) {
        String uid = token == null ? "anon" : String.valueOf(token.getUid());
        return uid + "|" + (sessionId == null ? "" : sessionId);
    }

    /** 取得（必要时创建）本次直调的轮次；每次工具调用都会刷新空闲计时。 */
    private DirectRound acquireDirectRound(String sessionId, McpAccessTokenStore.Token token) {
        DirectRound round = directRounds.computeIfAbsent(directRoundKey(sessionId, token),
                key -> new DirectRound(key, fileResolver));
        round.touch();
        return round;
    }

    /**
     * 刷新某个会话的轮次空闲计时；没有轮次时什么都不做。
     * <p>
     * 传输层可以把它挂在任意请求上（包括 {@code tools/list}、{@code ping} 等“交互”），
     * 避免客户端还在活动时被空闲清扫提前提交。
     * </p>
     *
     * @param sessionId MCP session id，可为 null
     * @param token     已认证令牌，可为 null
     */
    public void touchDirectRound(String sessionId, McpAccessTokenStore.Token token) {
        DirectRound round = directRounds.get(directRoundKey(sessionId, token));
        if (round != null) {
            round.touch();
        }
    }

    /**
     * 立即提交并结束某个 MCP session 的轮次（客户端 DELETE 会话时调用）。
     *
     * @param sessionId MCP session id
     */
    public void closeDirectRounds(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return;
        }
        String suffix = "|" + sessionId;
        for (DirectRound round : new ArrayList<>(directRounds.values())) {
            if (round.key.endsWith(suffix) && directRounds.remove(round.key, round)) {
                finishDirectRound(round);
            }
        }
    }

    /** 空闲清扫：超过 {@link #ROUND_IDLE_MS} 没有交互、且没有在执行的调用就提交本轮。 */
    private void sweepDirectRounds() {
        try {
            long now = System.currentTimeMillis();
            for (DirectRound round : new ArrayList<>(directRounds.values())) {
                if (round.inflight.get() > 0) {
                    continue;
                }
                if (now - round.lastActive.get() < ROUND_IDLE_MS) {
                    continue;
                }
                if (directRounds.remove(round.key, round)) {
                    finishDirectRound(round);
                }
            }
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }

    /** 结束一轮：只回调本轮数据对象，异常只打印，不影响其它轮次。 */
    private void finishDirectRound(DirectRound round) {
        try {
            round.context.endRound(ToolCallContext.RoundEndReason.NORMAL);
            System.out.println("[MCP] 直调轮次已提交 key=" + round.key);
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }

    /**
     * 兼容旧构造：单工具价格已废弃，调用费固定为 {@link #CALL_COST}。
     *
     * @param registry      工具注册表
     * @param store         令牌与计费存储
     * @param defaultPrice  旧版默认价格，已忽略
     * @param serverName    服务名称
     * @param serverVersion 服务版本
     * @deprecated 计费改为“固定调用费 + 工具内部用量”，请使用
     *             {@link #McpServer(McpToolRegistry, McpAccessTokenStore, String, String)}
     */
    @Deprecated
    public McpServer(McpToolRegistry registry, McpAccessTokenStore store, int defaultPrice, String serverName,
            String serverVersion) {
        this(registry, store, serverName, serverVersion);
    }

    /** 通用异步任务查询工具：传入异步工具返回的任务 id。 */
    private ToolData createTaskResultTool() {
        return new ToolData.Builder(TASK_RESULT_TOOL,
                "查询异步 MCP 工具的任务结果。传入 task_id（异步工具返回的任务 ID，"
                        + "只对提交任务的用户有效）；任务未完成时只返回状态：排队中会显示排队预计"
                        + "（还要多久开始）与任务预计完成；执行中会显示进度与任务预计完成。"
                        + "传 immediate=true 不等待任务完成，直接返回当前状态。已完成的结果可在 24 小时内重复查询。")
                .putParam("task_id", "异步工具返回的任务 ID。", "任务 ID")
                .putOptionalParam("immediate", "是否立即返回。true 表示不等待任务完成，直接返回当前状态；默认 false，会短暂等待任务完成。",
                        "立即返回")
                .tool((data, output, manager) -> CompletableFuture.completedFuture(queryTask(data, null)))
                .build();
    }

    /**
     * 通用异步任务取消工具。
     * <p>
     * 取消是“请求中止”：本地模型连接器按任务的实际实现决定能否取消，排队阶段固定可以取消且
     * 全额返还。取消成功后按连接器返回的返还比例退还本次调用预扣的配额，已经消费的部分仍然
     * 扣除；任务确实存在但执行方无法中止时直接返回 {@value #TASK_RUNNING_CANNOT_CANCEL}，
     * 任务继续执行，可以用 {@value #TASK_RESULT_TOOL} 查询结果。任务不存在/已过期与任务已结束
     * 各有独立提示，不与“已在执行”混用。
     * </p>
     */
    private ToolData createTaskCancelTool() {
        return new ToolData.Builder(TASK_CANCEL_TOOL,
                "取消一个仍在执行的异步 MCP 任务。传入 task_id（异步工具返回的任务 ID，只对提交任务的用户有效）。"
                        + "任务不存在或已过期时返回“任务不存在或已过期”；任务已经结束时返回“任务已经结束，无法取消”；"
                        + "任务已在执行且执行方无法中止时直接返回“任务已在执行，无法取消”，任务继续执行，"
                        + "可以改用 " + exposedName(TASK_RESULT_TOOL) + " 查询结果。"
                        + "取消成功后按执行方返回的返还比例退还本次调用预扣的配额"
                        + "（已消费部分仍扣除，排队阶段取消固定全额返还）。")
                .putParam("task_id", "异步工具返回的任务 ID。", "任务 ID")
                .tool((data, output, manager) -> CompletableFuture.completedFuture(cancelTask(data, null)))
                .build();
    }

    /** 当前配额查询工具：只返回额外配额余额，不收费。 */
    private ToolData createQuotaTool() {
        return new ToolData.Builder(QUOTA_TOOL, "查询当前 MCP 令牌的额外配额余额。本工具免费。")
                .tool((data, output, manager) -> CompletableFuture.completedFuture(ToolResult.text("")))
                .build();
    }

    /** 生成当前令牌的配额文本：只返回额外配额余额。 */
    private String quotaText(McpAccessTokenStore.Token token) {
        if (store == null) {
            return "MCP 计费未启用，无法查询配额。";
        }
        if (!store.isBillingEnabled()) {
            return "本 MCP 服务未启用计费，工具调用不消耗配额。";
        }
        if (token == null) {
            return "当前连接没有访问令牌，无法查询配额。";
        }
        return "当前额外配额：" + store.getPaidBalance(token.getUid());
    }

    /**
     * 用户名下文件列表工具。
     * <p>
     * 只列出仍在保留期内的文件（上传 + 工具生成产出）；结果里只给 {@code file_id} 与
     * {@code url_template} 拼接规则，不预先拼出完整链接。工具描述同时说明上传方法，
     * 让模型知道“文件 id 可以像 URL 一样直接作为工具参数”。
     * </p>
     */
    private ToolData createFilesTool() {
        return new ToolData.Builder(FILES_TOOL,
                "查看当前用户名下仍保留的文件（含上传与生成产出）。"
                        + "上传：先调用 " + exposedName(UPLOAD_TOKEN_TOOL) + "，再 POST " + uploadUrl() + "；"
                        + "下载：GET " + mediaUrlTemplate() + "；file_id 可直接作为工具参数。")
                .putOptionalParam("limit", "最多返回多少个文件，默认 50，最大 200。", "数量")
                .tool((data, output, manager) -> CompletableFuture.completedFuture(ToolResult.text("")))
                .build();
    }

    /** 临时上传令牌签发工具。 */
    private ToolData createUploadTokenTool() {
        return new ToolData.Builder(UPLOAD_TOKEN_TOOL,
                "获取用于上传文件的临时令牌。上传：POST " + uploadUrl() + "（Authorization: Bearer <令牌>）。")
                .tool((data, output, manager) -> CompletableFuture.completedFuture(ToolResult.text("")))
                .build();
    }

    /**
     * 为当前用户签发临时上传令牌。
     *
     * @param token 当前访问令牌
     * @return 工具结果（JSON 文本，含 token、expires_at、upload_url）
     */
    private ToolResult issueUploadToken(McpAccessTokenStore.Token token) {
        if (uploadTokens == null) {
            return ToolResult.failure("临时上传令牌未启用。");
        }
        if (token == null) {
            return ToolResult.failure("需要访问令牌才能签发上传令牌。");
        }
        McpUploadTokenStore.Issued issued = uploadTokens.issue(token);
        JsonObject result = new JsonObject();
        result.addProperty("token", issued.token);
        result.addProperty("expires_at", issued.expiresAt);
        result.addProperty("upload_url", uploadUrl());
        return ToolResult.text(result.toString());
    }

    /**
     * 生成当前用户的文件列表结果。
     *
     * @param data  工具参数 JSON（可选 {@code limit}）
     * @param token 已认证令牌
     * @return 工具结果（JSON 文本）
     */
    private ToolResult listFiles(String data, McpAccessTokenStore.Token token) {
        if (fileRegistry == null) {
            return ToolResult.failure("文件列表未启用。");
        }
        if (token == null) {
            return ToolResult.failure("需要访问令牌才能查看用户名下的文件。");
        }
        int limit = McpFileRegistry.DEFAULT_LIST_LIMIT;
        if (data != null && !data.trim().isEmpty()) {
            try {
                JsonObject json = JsonParser.parseString(data).getAsJsonObject();
                JsonElement value = json.get("limit");
                if (value != null && !value.isJsonNull()) {
                    limit = value.getAsInt();
                }
            } catch (RuntimeException ex) {
                // limit 非法时使用默认值
                limit = McpFileRegistry.DEFAULT_LIST_LIMIT;
            }
        }
        long now = System.currentTimeMillis();
        List<McpFileRegistry.Entry> files = fileRegistry.list(token.getUid(), limit, now);
        JsonObject result = new JsonObject();
        JsonArray array = new JsonArray();
        for (McpFileRegistry.Entry entry : files) {
            JsonObject item = new JsonObject();
            item.addProperty("file_id", entry.fileId);
            item.addProperty("short_id", ObjectId.shortId(entry.fileId));
            item.addProperty("source", entry.source);
            if (entry.size > 0) {
                item.addProperty("size", entry.size);
            }
            if (!entry.contentType.isEmpty()) {
                item.addProperty("content_type", entry.contentType);
            }
            if (!entry.filename.isEmpty()) {
                item.addProperty("filename", entry.filename);
            }
            item.addProperty("created_at", entry.createdAt);
            item.addProperty("expires_at", entry.expiresAt);
            array.add(item);
        }
        result.add("files", array);
        result.addProperty("count", files.size());
        result.addProperty("retention_ms", fileRegistry.getRetentionMs());
        result.addProperty("url_template", mediaUrlTemplate());
        return ToolResult.text(result.toString());
    }

    /**
     * 查询异步任务。
     * <p>
     * 任务未完成时只返回简短的状态与两个预计时间：排队中显示“排队预计”（队列里前面任务的预计耗时
     * 累计）和“任务预计完成”（排队预计 + 本任务预计耗时）；执行中显示进度与“任务预计完成”。
     * 任何一项没有上报就不显示对应文本；预计完成时间按 {@code 理论剩余 × 0.9} 输出，不做基于时间
     * 或进度的额外估算；剩余不足 1 秒（包括已执行时间达到或超过上报的预计总耗时）时不显示“0秒”，
     * 改为“即将完成”的提示文本。
     * </p>
     * <p>
     * 任务只按当前令牌用户的任务 id 查找：id 仅在该用户内生成、在该用户内唯一，
     * 因此拿不到其他用户的任务。
     * </p>
     *
     * @param data  工具参数 JSON（{@code task_id} 为任务 id）
     * @param token 已认证令牌，可为 null（匿名任务共用一个 id 空间）
     * @return 工具结果
     */
    private ToolResult queryTask(String data, McpAccessTokenStore.Token token) {
        String taskId;
        boolean immediate = false;
        JsonObject json;
        try {
            json = JsonParser.parseString(data == null ? "{}" : data).getAsJsonObject();
        } catch (RuntimeException ex) {
            return ToolResult.text("参数错误：参数必须是 JSON 对象。");
        }
        try {
            JsonElement value = json.get("task_id");
            taskId = value == null || value.isJsonNull() ? "" : value.getAsString().trim();
        } catch (RuntimeException ex) {
            return ToolResult.text("参数错误：task_id 必须是字符串。");
        }
        if (taskId.isEmpty()) {
            return ToolResult.text("参数错误：缺少 task_id。");
        }
        if (!isTaskCode(taskId)) {
            return ToolResult.text("参数错误：task_id 必须是异步工具返回的任务 ID。");
        }
        try {
            JsonElement immediateValue = json.get("immediate");
            if (immediateValue != null && !immediateValue.isJsonNull()) {
                immediate = immediateValue.getAsBoolean();
            }
        } catch (RuntimeException ignored) {
            // immediate 非法时按默认值 false 处理
        }
        String key = taskKey(ownerUid(token), taskId);
        long now = System.currentTimeMillis();
        AsyncTask task = findActiveTask(key, now);
        if (task == null) {
            if (fileRegistry != null) {
                try {
                    ToolResult result = fileRegistry.findTaskResult(key, now);
                    if (result != null) {
                        return result;
                    }
                } catch (SQLException | RuntimeException ex) {
                    System.err.println("[MCP] 读取任务结果失败：task_id=" + taskId + " " + ex);
                    return ToolResult.failure("读取任务结果失败，请稍后重试：" + taskId);
                }
            }
            return ToolResult.failure("任务不存在或已过期：" + taskId);
        }
        if (immediate) {
            if (!task.processed.isDone()) {
                return ToolResult.text(task.statusText());
            }
        } else {
            try {
                // 等待任务完成并完成计费；查询本身不再把任务用量转进来，并发查询不会重复计费
                task.processed.get(TASK_WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (TimeoutException ex) {
                return ToolResult.text(task.statusText());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return ToolResult.failure("任务查询被中断：" + taskId);
            } catch (ExecutionException ex) {
                Throwable cause = ex.getCause() == null ? ex : ex.getCause();
                return ToolResult.failure("任务查询失败：" + describe(cause));
            }
        }
        return task.result;
    }

    /** 令牌所属用户；没有令牌时返回 null。 */
    private static String ownerUid(McpAccessTokenStore.Token token) {
        return token == null ? null : token.getUid();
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

    /**
     * 解析工具名前缀：显式配置优先，其次系统属性 {@value #TOOL_PREFIX_PROPERTY}，最后用
     * {@value #DEFAULT_TOOL_PREFIX}；显式空串表示不加前缀。非法字符回退默认值。
     *
     * @param configured 配置中的前缀，可为 null
     * @return 实际使用的前缀
     */
    public static String resolveToolPrefix(String configured) {
        String value;
        if (configured != null) {
            value = configured.trim();
        } else {
            String property = System.getProperty(TOOL_PREFIX_PROPERTY);
            value = property == null ? DEFAULT_TOOL_PREFIX : property.trim();
        }
        if (value.isEmpty()) {
            return "";
        }
        if (!value.matches("[A-Za-z0-9._-]+")) {
            System.err.println("[MCP] 工具名前缀含非法字符，已回退默认值：" + value);
            return DEFAULT_TOOL_PREFIX;
        }
        return value;
    }

    /** 当前对外使用的工具名前缀（空串表示不加前缀）。 */
    public String getToolPrefix() {
        return toolPrefix;
    }

    /** 内部工具名 → 发送给客户端的工具名。 */
    private String exposedName(String name) {
        return name == null ? "" : toolPrefix + name;
    }

    /** 客户端工具名 → 内部工具名（没有前缀时原样返回）。 */
    private String baseName(String name) {
        if (name == null) {
            return "";
        }
        if (!toolPrefix.isEmpty() && name.startsWith(toolPrefix)) {
            return name.substring(toolPrefix.length());
        }
        return name;
    }

    /** 对外的上传地址（真实地址；未配置基址时退回相对路径）。 */
    private String uploadUrl() {
        return baseUrl.isEmpty() ? "/upload" : baseUrl + "/upload";
    }

    /** 对外的下载规则（真实基址 + file_id 占位符）。 */
    private String mediaUrlTemplate() {
        return (baseUrl.isEmpty() ? "{mcp_base}" : baseUrl) + "/media?file_id={file_id}";
    }

    /** 异步任务表的键：同一用户的 id 唯一，不同用户互不影响。 */
    private static String taskKey(String ownerUid, String code) {
        return (ownerUid == null ? "0" : "1|" + ownerUid) + "|" + code;
    }

    /** 判断参数是否是合法的任务 id：4 位 base62。 */
    private static boolean isTaskCode(String code) {
        if (code == null || code.length() != TASK_CODE_LENGTH) {
            return false;
        }
        for (int i = 0; i < code.length(); i++) {
            if (TASK_CODE_ALPHABET.indexOf(code.charAt(i)) < 0) {
                return false;
            }
        }
        return true;
    }

    /** 随机生成一个任务 id（4 位 base62，不检查是否已被占用）。 */
    private static String randomTaskCode() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        char[] chars = new char[TASK_CODE_LENGTH];
        for (int i = 0; i < chars.length; i++) {
            chars[i] = TASK_CODE_ALPHABET.charAt(random.nextInt(TASK_CODE_ALPHABET.length()));
        }
        return new String(chars);
    }

    /**
     * 为新任务生成当前用户内唯一的任务 id，并登记到任务表。
     * <p>
     * id 只是随机数，与任务内容、提交顺序、内部对象都没有可推导的关联；同一用户并发提交时
     * 通过 {@link Map#computeIfAbsent} 检查内存中的任务与持久化的结果。随机重试失败后按随机
     * 起点顺序扫描整个 base62 空间，保证极端情况下也能登记。
     * </p>
     *
     * @param task 待登记任务
     * @return 返回给客户端的任务 id
     */
    private String registerTask(AsyncTask task) {
        for (int i = 0; i < TASK_CODE_RANDOM_ATTEMPTS; i++) {
            String code = randomTaskCode();
            if (reserveTaskCode(task, code)) {
                return code;
            }
        }
        int space = 1;
        for (int i = 0; i < TASK_CODE_LENGTH; i++) {
            space *= TASK_CODE_ALPHABET.length();
        }
        int start = ThreadLocalRandom.current().nextInt(space);
        for (int offset = 0; offset < space; offset++) {
            String code = taskCodeOf((start + offset) % space);
            if (reserveTaskCode(task, code)) {
                return code;
            }
        }
        throw new IllegalStateException("任务 id 空间已满，无法登记新任务");
    }

    private boolean reserveTaskCode(AsyncTask task, String code) {
        String key = taskKey(task.ownerUid, code);
        return asyncTasks.computeIfAbsent(key, ignored -> {
            try {
                if (fileRegistry != null && fileRegistry.hasTaskResult(key, System.currentTimeMillis())) {
                    return null;
                }
            } catch (SQLException ex) {
                System.err.println("[MCP] 检查任务编号失败：" + ex);
            }
            return task;
        }) == task;
    }

    /** 任务仍在执行时始终可查，内存中的完成结果与 SQLite 采用相同的过期规则。 */
    private AsyncTask findActiveTask(String key, long now) {
        AsyncTask task = asyncTasks.get(key);
        return task == null || task.isExpired(now) ? null : task;
    }

    /** 把 {@code 0 ~ 62^4-1} 的下标写成 4 位 base62（只在随机重试全部撞车时使用）。 */
    private static String taskCodeOf(int index) {
        char[] chars = new char[TASK_CODE_LENGTH];
        int value = index;
        for (int i = chars.length - 1; i >= 0; i--) {
            chars[i] = TASK_CODE_ALPHABET.charAt(value % TASK_CODE_ALPHABET.length());
            value /= TASK_CODE_ALPHABET.length();
        }
        return new String(chars);
    }

    /**
     * 取消一个仍在执行的异步任务。
     * <p>
     * 只有任务仍未结束、属于当前令牌用户、且能定位到本地模型请求（工具把 {@link ToolJob} 作为
     * 进度接收方传给了 {@code LocalModel.send/require}）时才会真正下发取消。结果按三种情况区分，
     * 互不混用：任务不存在或已过期（含不属于当前用户）→“任务不存在或已过期”；任务已经结束→
     * “任务已经结束，无法取消”；任务确实存在且仍在执行、但执行方无法中止（没有执行句柄、执行方
     * 拒绝、回执超时或取消请求异常）→{@value #TASK_RUNNING_CANNOT_CANCEL}，任务继续执行。
     * </p>
     * <p>
     * 取消成功后不在这里直接退费：任务完成回调会收到
     * {@link com.khjxiaogu.aiwuxia.modelproxy.LocalModelCancelledException}（或从 job 上取回取消
     * 结果），按其中的返还比例退还预扣配额并结算已经产生的用量。
     * </p>
     *
     * @param data  工具参数 JSON（{@code task_id} 为任务 id）
     * @param token 已认证令牌，可为 null（匿名任务共用一个 id 空间）
     * @return 工具结果
     */
    private ToolResult cancelTask(String data, McpAccessTokenStore.Token token) {
        String taskId;
        try {
            JsonObject json = JsonParser.parseString(data == null ? "{}" : data).getAsJsonObject();
            JsonElement value = json.get("task_id");
            taskId = value == null || value.isJsonNull() ? "" : value.getAsString().trim();
        } catch (RuntimeException ex) {
            return ToolResult.failure("参数错误：参数必须是包含 task_id 的 JSON 对象。");
        }
        if (taskId.isEmpty()) {
            return ToolResult.failure("参数错误：缺少 task_id。");
        }
        if (!isTaskCode(taskId)) {
            return ToolResult.failure("参数错误：task_id 必须是异步工具返回的任务 ID。");
        }
        String uid = ownerUid(token);
        String key = taskKey(uid, taskId);
        long now = System.currentTimeMillis();
        AsyncTask task = findActiveTask(key, now);
        if (task == null) {
            if (fileRegistry != null) {
                try {
                    if (fileRegistry.hasTaskResult(key, now)) {
                        return ToolResult.failure("任务已经结束，无法取消：" + taskId);
                    }
                } catch (SQLException ex) {
                    System.err.println("[MCP] 查询任务状态失败：task_id=" + taskId + " " + ex);
                    return ToolResult.failure("查询任务状态失败，请稍后重试：" + taskId);
                }
            }
            return ToolResult.failure("任务不存在或已过期：" + taskId);
        }
        if (task.settled.get()) {
            return ToolResult.failure("任务已经结束，无法取消：" + taskId);
        }
        ToolJob<?> job = task.job;
        if (job == null) {
            // 任务确实存在（不存在/不属于当前用户已在上面按“任务不存在或已过期”返回），
            // 只是没有可下发取消的本地模型执行句柄：统一按“已在执行无法取消”直接提示
            System.out.println("[MCP] 任务无法取消（没有本地模型执行句柄），任务继续执行：task_id=" + taskId);
            return cannotCancel(taskId);
        }
        LocalModelHandshaker.CancelOutcome outcome;
        try {
            // 取消是“一问一答”：本地模型连接器按任务实际实现决定能否停并返回返还比例
            outcome = LocalModel.cancelTask(job, "MCP 客户端取消任务").get(TASK_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException ex) {
            System.out.println("[MCP] 取消请求超时，任务继续执行：task_id=" + taskId);
            return cannotCancel(taskId);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return ToolResult.failure("取消请求被中断：" + taskId);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            System.out.println("[MCP] 取消请求失败，任务继续执行：task_id=" + taskId + "，原因："
                    + describe(cause));
            return cannotCancel(taskId);
        }
        if (outcome == null || !outcome.isCancelled()) {
            // 取消是“请求中止”：执行方拒绝后任务已经在跑；执行方不再把内部细节透给模型，
            // 只写日志便于排查。取消途中任务刚好结束时按“已经结束”返回，避免误报“仍在执行”
            if (task.settled.get()) {
                return ToolResult.failure("任务已经结束，无法取消：" + taskId);
            }
            String detail = outcome == null || outcome.getDetail().isEmpty() ? "执行方无法取消该任务"
                    : outcome.getDetail();
            System.out.println("[MCP] 任务无法取消（" + detail + "），任务继续执行：task_id=" + taskId);
            return cannotCancel(taskId);
        }
        return ToolResult.text("任务已取消：task_id=" + taskId + "，返还比例 "
                + Math.round(outcome.getRefundRatio() * 100d)
                + "%（按该比例退还本次调用预扣的配额，已经消费的部分仍然扣除）"
                + (outcome.getDetail().isEmpty() ? "" : "：" + outcome.getDetail()));
    }

    /**
     * “任务已经在执行、无法取消”的统一提示。
     * <p>
     * 只在任务确实存在、属于当前用户且还没有结束时使用：任务不存在、已过期或不属于当前用户时
     * 仍按“任务不存在或已过期”返回，两者不混用。执行方给出的内部细节只写日志，不透给模型。
     * </p>
     *
     * @param taskId 任务 id
     * @return 失败结果：直接提示无法取消，并给出继续查询结果的方式
     */
    private ToolResult cannotCancel(String taskId) {
        return ToolResult.failure(TASK_RUNNING_CANNOT_CANCEL + "：" + taskId + "。任务继续执行，可用 "
                + exposedName(TASK_RESULT_TOOL) + " 查询结果。");
    }

    /**
     * 异步任务完成回调：立即解析结果、收集用量并扣费。
     * <p>
     * 扣费发生在任务完成时而不是查询时，因此多个客户端并发查询同一任务不会重复计费。
     * 简单失败只免基础调用费，任务内部已经产生的用量仍然扣除。
     * </p>
     */
    private void finishTask(String taskCode, AsyncTask task, ToolResult result, Throwable error) {
        boolean success;
        String text;
        // 本地模型执行方确认取消：按它给出的未消费比例退还预扣费用，已经产生的用量照常结算
        LocalModelCancelledException cancelled = LocalModelCancelledException.find(error);
        // 工具常把取消异常包进自己的“生成失败”结果里，结算时取回 job 上记录的取消结果补上比例
        LocalModelHandshaker.CancelOutcome sinkCancel = cancelled == null && task.job != null
                ? LocalModel.takeCancelOutcome(task.job) : null;
        double cancelRatio = cancelled != null ? cancelled.getRefundRatio()
                : (sinkCancel != null && sinkCancel.isCancelled() ? sinkCancel.getRefundRatio() : -1d);
        boolean wasCancelled = cancelRatio >= 0d;
        String cancelDetail = cancelled != null ? describe(error)
                : (sinkCancel == null ? "" : sinkCancel.getDetail());
        try {
            if (error != null) {
                success = false;
                text = wasCancelled ? "任务已取消：" + cancelDetail : "任务执行失败：" + describe(error);
            } else {
                success = result == null || result.isSuccess();
                MessageContents content = result == null ? MessageContents.EMPTY : result.getContent();
                text = resolveMedia(content, usage -> task.output.addUsage(usage), task.ownerUid).toText();
                if (result != null) {
                    // 附件同样属于工具产出：登记到用户名下，供文件列表与保留期清理使用
                    registerProducedAttachments(task.ownerUid, result.getAttachments());
                }
                if (text == null) {
                    text = "";
                }
                if (!success && wasCancelled) {
                    // 被取消的任务即使工具返回了失败结果，也按取消处理（不退还已消费部分）
                    text = "任务已取消：" + (cancelDetail.isEmpty() ? text : cancelDetail);
                }
            }
        } catch (Throwable ex) {
            ex.printStackTrace();
            success = false;
            text = "任务执行失败：" + describe(ex);
        }
        task.result = success
                ? ToolResult.of(text, result == null ? null : result.getAttachments())
                : ToolResult.failure(text);
        // 记录完成时间：保留期从“完成”开始算，而不是从提交开始算，
        // 否则耗时超过保留期的长任务一完成就会被立刻清掉。
        task.finishedAt = System.currentTimeMillis();
        if (task.settled.compareAndSet(false, true)) {
            int usagePrice = usageCostOf(task.output);
            if (store != null && task.charge != null) {
                try {
                    if (wasCancelled) {
                        // 已消费的配额仍然扣除，未消费部分按执行方给出的比例返还
                        store.refundPartial(task.charge, cancelRatio, usagePrice,
                                "任务已取消：返还比例 " + Math.round(cancelRatio * 100d) + "%");
                    } else {
                        store.commit(task.charge, usagePrice, System.currentTimeMillis() - task.startedAt,
                                text.length(), success, success);
                    }
                } catch (Throwable ex) {
                    ex.printStackTrace();
                }
            }
        }
        String key = taskKey(task.ownerUid, taskCode);
        if (persistTaskResult(key, task)) {
            asyncTasks.remove(key, task);
        }
        task.processed.complete(null);
    }

    private boolean persistTaskResult(String key, AsyncTask task) {
        if (fileRegistry == null) {
            return false;
        }
        try {
            return fileRegistry.saveTaskResult(key, task.result, task.finishedAt + FINISHED_TASK_TTL_MS);
        } catch (SQLException | RuntimeException ex) {
            System.err.println("[MCP] 持久化任务结果失败，暂存于内存：" + ex);
            return false;
        }
    }

    /** 清理过期结果，并重试暂存在内存中的完成结果。 */
    private void cleanupAsyncTasks() {
        long now = System.currentTimeMillis();
        for (Entry<String, AsyncTask> entry : asyncTasks.entrySet()) {
            AsyncTask task = entry.getValue();
            if (task.processed.isDone()
                    && (task.isExpired(now) || persistTaskResult(entry.getKey(), task))) {
                asyncTasks.remove(entry.getKey(), task);
            }
        }
        if (fileRegistry != null) {
            try {
                fileRegistry.cleanupTaskResults(now);
            } catch (SQLException ex) {
                System.err.println("[MCP] 清理已过期的任务结果失败：" + ex);
            }
        }
    }

    /** 异步工具任务。 */
    private static final class AsyncTask {
        private final CompletableFuture<Void> processed = new CompletableFuture<>();
        private final AIOutput output;
        private final McpAccessTokenStore.Charge charge;
        private final long startedAt;
        /**
         * 工具返回的 {@link ToolJob}，可为 null。
         * <p>
         * 取消任务时用它定位本地模型请求：工具把 job 作为进度接收方传给
         * {@code LocalModel.send/require}，服务器据此把 job 与正在执行的 reqid 绑定。
         * </p>
         */
        private volatile ToolJob<?> job;
        /** 任务完成时间（由 {@link #finishTask} 写入）；0 表示还没完成。 */
        private volatile long finishedAt;
        private final AtomicBoolean settled = new AtomicBoolean(false);
        private volatile ToolResult result;
        /** 当前阶段：queued / running；默认按执行中，收到 queued 上报后回退为排队。 */
        private volatile String phase = ToolProgress.STATUS_RUNNING;
        /** 排队预计时长（毫秒，入队时按队列里前面所有任务的预计耗时累加）；没有时为 null。 */
        private volatile Long queueEtaMs;
        /** 本任务在服务队列中的序号（1 起，仅排队状态有意义）；未知时为 null。只显示序号，不显示队列长度。 */
        private volatile Integer queuePosition;
        /** 首次进入执行的时间；排队期间为 0。 */
        private volatile long runningStartedAt;
        /** 最近一次真实进度（0~1）；没有上报时为 null。 */
        private volatile Double progress;
        /** 本任务预计总耗时（毫秒）；排队时是估计值，执行后是处理器上报值。 */
        private volatile Long etaMs;
        /** 任务归属用户（令牌用户），用于限制只能取消自己的任务；未知时为 null。 */
        private final String ownerUid;

        AsyncTask(AIOutput output, McpAccessTokenStore.Charge charge, long startedAt, String ownerUid) {
            this.output = output;
            this.charge = charge;
            this.startedAt = startedAt;
            this.ownerUid = ownerUid;
        }

        boolean isExpired(long now) {
            long completedAt = finishedAt;
            return completedAt > 0L && now - completedAt >= FINISHED_TASK_TTL_MS;
        }

        /** 接收工具 job 上报的排队/执行进度。 */
        synchronized void updateProgress(ToolProgress progress) {
            if (progress == null || settled.get() || processed.isDone()) {
                return;
            }
            if (ToolProgress.STATUS_QUEUED.equals(progress.getStatus())) {
                // 尚未真正开始执行时才接受排队；已经开始后迟到的 queued 事件忽略
                if (runningStartedAt == 0) {
                    this.phase = ToolProgress.STATUS_QUEUED;
                    // 排队报文带不带预计时间都直接覆盖：离开服务队列（例如改为等资源锁）后，
                    // 旧的排队预计就不再准确，宁可先不显示
                    this.queueEtaMs = progress.getQueueEtaMs();
                    this.etaMs = progress.getEtaMs();
                    if (progress.getQueuePosition() != null) {
                        this.queuePosition = progress.getQueuePosition();
                    }
                }
                return;
            }
            this.phase = ToolProgress.STATUS_RUNNING;
            // 开始执行后不再显示排队序号
            this.queuePosition = null;
            if (runningStartedAt == 0) {
                runningStartedAt = System.currentTimeMillis();
            }
            if (progress.getProgress() != null) {
                this.progress = progress.getProgress();
            }
            if (progress.getEtaMs() != null) {
                this.etaMs = progress.getEtaMs();
            }
        }

        /**
         * 未完成任务的简短状态文本：只包含状态与两个预计时间——
         * 排队时给出“排队第 N 位”、排队预计（前面任务还要多久）与“任务预计完成”（排队 + 本任务预计耗时），
         * 执行中给出进度与“任务预计完成”。没有上报的字段直接省略，不做额外估算；
         * 只显示本任务排第几，不暴露队列总长度。
         */
        String statusText() {
            boolean queued = ToolProgress.STATUS_QUEUED.equals(phase);
            long now = System.currentTimeMillis();
            StringBuilder text = new StringBuilder("状态：").append(queued ? "排队中" : "执行中");
            if (queued) {
                Integer position = queuePosition;
                if (position != null) {
                    text.append("，排队第 ").append(position.intValue()).append(" 位");
                }
                Long queueEta = queueEtaMs;
                if (queueEta != null) {
                    text.append("，排队预计：").append(formatDuration(queueEta.longValue()));
                    Long taskEta = etaMs;
                    if (taskEta != null) {
                        // 任务预计完成 = 还要排队的时间 + 本任务预计耗时
                        text.append("，任务预计完成：")
                                .append(formatDuration(queueEta.longValue() + taskEta.longValue()));
                    }
                }
                return text.toString();
            }
            Double progress = this.progress;
            if (progress != null) {
                text.append("，进度：").append(Math.round(progress.doubleValue() * 100d)).append('%');
            }
            Long remaining = remainingMs(now);
            if (remaining != null) {
                if (remaining.longValue() >= MIN_REMAINING_DISPLAY_MS) {
                    text.append("，任务预计完成：").append(formatDuration(remaining.longValue()));
                } else {
                    // 已超时或只剩不足 1 秒：不要给 AI 返回没有意义的“0秒”
                    text.append("，任务预计完成：即将完成（已接近或超过预估耗时，任务通常很快就会结束，请稍后再查询）");
                }
            }
            return text.toString();
        }

        /**
         * 理论剩余 = 预计总耗时 - 已执行时间；输出时取理论值的 0.9 倍。
         * 已执行时间达到或超过预计总耗时后返回 0。
         */
        private Long remainingMs(long now) {
            Long eta = etaMs;
            long started = runningStartedAt;
            if (eta == null || started <= 0) {
                return null;
            }
            long theoretical = Math.max(0L, eta.longValue() - (now - started));
            return Long.valueOf(theoretical * 9L / 10L);
        }
    }

    /** 把毫秒格式化成尽量短的剩余时间文本。 */
    private static String formatDuration(long millis) {
        long seconds = Math.max(0L, millis) / 1000L;
        if (seconds < 60L) {
            return seconds + "秒";
        }
        long minutes = seconds / 60L;
        long restSeconds = seconds % 60L;
        if (minutes < 60L) {
            return restSeconds == 0L ? minutes + "分" : minutes + "分" + restSeconds + "秒";
        }
        long hours = minutes / 60L;
        long restMinutes = minutes % 60L;
        return restMinutes == 0L ? hours + "小时" : hours + "小时" + restMinutes + "分";
    }

    /** 工具注册表。 */
    public McpToolRegistry getRegistry() {
        return registry;
    }

    /** 每次工具调用的固定费用。 */
    public int getCallCost() {
        return effectiveCallCost();
    }

    /**
     * 本次服务实际的固定调用费。
     * <p>
     * 令牌存储启用计费时为 {@link #CALL_COST}；独立进程（例如 MultiAgent）使用免费令牌库时
     * 为 0，工具调用不再要求用户有网页余额。
     * </p>
     *
     * @return 实际固定调用费
     */
    private int effectiveCallCost() {
        return store != null && !store.isBillingEnabled() ? 0 : CALL_COST;
    }

    /**
     * 旧版默认单次调用价格。
     *
     * @return 固定调用费
     * @deprecated 计费改为“固定调用费 + 工具内部用量”，请使用 {@link #getCallCost()}
     */
    @Deprecated
    public int getDefaultPrice() {
        return effectiveCallCost();
    }

    /**
     * 某个工具的调用价格。
     *
     * @param tool 工具名称（已不参与定价）
     * @return 固定调用费
     * @deprecated 计费改为“固定调用费 + 工具内部用量”，请使用 {@link #getCallCost()}
     */
    @Deprecated
    public int priceOf(String tool) {
        return effectiveCallCost();
    }

    /**
     * 处理一条 JSON-RPC 请求（没有 session 信息时使用；内部按默认键归组）。
     *
     * @param token     已认证的访问令牌
     * @param request   JSON-RPC 请求对象
     * @param clientIp  客户端 IP（写入消费记录，可为 null）
     * @return 响应对象；请求是通知（无 id）时返回 null
     * @throws McpException 请求非法、方法不存在、未授权、配额不足等
     */
    public JsonObject handle(McpAccessTokenStore.Token token, JsonObject request, String clientIp) throws McpException {
        return handle(token, request, clientIp, null);
    }

    /**
     * 处理一条 JSON-RPC 请求。
     *
     * @param token     已认证的访问令牌
     * @param request   JSON-RPC 请求对象
     * @param clientIp  客户端 IP（写入消费记录，可为 null）
     * @param sessionId MCP session id（来自 {@code Mcp-Session-Id} 头），可为 null
     * @return 响应对象；请求是通知（无 id）时返回 null
     * @throws McpException 请求非法、方法不存在、未授权、配额不足等
     */
    public JsonObject handle(McpAccessTokenStore.Token token, JsonObject request, String clientIp, String sessionId)
            throws McpException {
        if (request == null) {
            throw new McpException(McpProtocol.ERROR_INVALID_REQUEST, "请求为空");
        }
        if (!request.has("method") || request.get("method").isJsonNull()
                || !request.get("method").isJsonPrimitive()) {
            throw new McpException(McpProtocol.ERROR_INVALID_REQUEST, "缺少 method 字段");
        }
        String method = request.get("method").getAsString();
        JsonObject params = request.has("params") && request.get("params").isJsonObject()
                ? request.getAsJsonObject("params")
                : new JsonObject();
        // 通知（无 id）不需要响应，也不做认证以外的任何事
        boolean notification = !request.has("id") || request.get("id").isJsonNull();
        switch (method) {
        case McpProtocol.METHOD_INITIALIZE:
            return handleInitialize(params);
        case McpProtocol.METHOD_PING:
            return McpJson.result(null, new JsonObject());
        case McpProtocol.METHOD_TOOLS_LIST:
            return handleToolsList(token);
        case McpProtocol.METHOD_TOOLS_CALL:
            return handleToolsCall(token, params, request.get("id"), clientIp, sessionId);
        case McpProtocol.METHOD_RESOURCES_LIST:
        case McpProtocol.METHOD_RESOURCES_TEMPLATES_LIST:
        case McpProtocol.METHOD_PROMPTS_LIST:
            return emptyListResult(method);
        case McpProtocol.METHOD_LOGGING_SET_LEVEL:
        case McpProtocol.METHOD_COMPLETION_COMPLETE:
            return McpJson.result(null, new JsonObject());
        default:
            if (notification || method.startsWith("notifications/")) {
                return null;
            }
            throw McpException.methodNotFound(method);
        }
    }

    /**
     * 处理 initialize：协商协议版本并返回服务能力。
     *
     * @param params 客户端参数（可含 protocolVersion）
     * @return initialize 结果
     */
    public JsonObject handleInitialize(JsonObject params) {
        String requested = params != null && params.has("protocolVersion") && !params.get("protocolVersion").isJsonNull()
                ? params.get("protocolVersion").getAsString()
                : null;
        JsonObject toolsCapability = new JsonObject();
        // 本服务端不主动发送 tools/list_changed 通知，客户端每次请求都会拿到最新工具表
        toolsCapability.addProperty("listChanged", false);
        JsonObject capabilities = new JsonObject();
        capabilities.add("tools", toolsCapability);
        JsonObject serverInfo = new JsonObject();
        serverInfo.addProperty("name", serverName);
        serverInfo.addProperty("version", serverVersion);
        JsonObject result = new JsonObject();
        result.addProperty("protocolVersion", McpProtocol.negotiate(requested));
        result.add("capabilities", capabilities);
        result.add("serverInfo", serverInfo);
        int callCost = effectiveCallCost();
        String charging = callCost <= 0
                ? "本服务未启用计费，所有工具调用免费。"
                : "每次调用固定扣除 " + callCost
                        + " 额外配额，工具内部产生的用量（模型调用、图片/视频生成、搜索、存储等）按实际用量另行结算。";
        result.addProperty("instructions", "本服务把本程序注册的 ToolData 以 MCP 工具形式提供。" + charging
                + "任何工具执行超过 " + (SYNC_WAIT_MS / 1000L) + " 秒会自动转为异步任务并返回 task_id"
                + "（仅当前用户可见、与任务本身无关），"
                + "此时请调用 " + exposedName(TASK_RESULT_TOOL) + " 并传入该 task_id 查询结果（不要重复提交）。"
                + "需要中止时调用 " + exposedName(TASK_CANCEL_TOOL) + "：排队阶段取消固定全额返还，执行中取消按执行方"
                + "给出的返还比例退还本次调用预扣的配额，已经消费的部分仍然扣除。任务不存在或已过期时返回"
                + "“任务不存在或已过期”；任务已经结束时返回“任务已经结束，无法取消”；任务已在执行且执行方"
                + "无法中止时直接返回“任务已在执行，无法取消”，此时任务会继续执行，改用 "
                + exposedName(TASK_RESULT_TOOL) + " 查询结果即可。"
                + (uploadTokens == null ? ""
                        : "上传文件：先调用 " + exposedName(UPLOAD_TOKEN_TOOL) + "，再 POST " + uploadUrl()
                                + "；下载 " + mediaUrlTemplate() + "；可用 " + exposedName(FILES_TOOL) + " 查看文件。"));
        return result;
    }

    /**
     * 处理 tools/list：返回当前令牌所属用户可见的工具及其 JSON Schema。
     *
     * @param token 已认证令牌
     * @return 工具列表结果
     */
    public JsonObject handleToolsList(McpAccessTokenStore.Token token) {
        List<ToolData> tools = registry.list(token == null ? null : token.getUid());
        JsonArray array = new JsonArray();
        for (ToolData tool : tools) {
            ToolData exposed = fileResolver != null && fileResolver.isUrlContext() ? tool.forUrlContext() : tool;
            array.add(toMcpTool(exposed, exposedName(exposed.name)));
        }
        JsonObject result = new JsonObject();
        result.add("tools", array);
        return result;
    }

    /**
     * 处理 tools/call：查找工具 → 预扣固定调用费 → 执行 → 结算内部用量 / 失败退款。
     *
     * @param token    已认证令牌
     * @param params   请求参数（name、arguments）
     * @param id       请求 ID（写入消费记录）
     * @param clientIp 客户端 IP
     * @return 工具调用结果
     * @throws McpException 参数错误、工具不存在、固定调用费不足
     */
    public JsonObject handleToolsCall(McpAccessTokenStore.Token token, JsonObject params, JsonElement id,
            String clientIp) throws McpException {
        return handleToolsCall(token, params, id, clientIp, null);
    }

    /**
     * 处理 tools/call：查找工具 → 预扣固定调用费 → 执行 → 结算内部用量 / 失败退款。
     * <p>
     * 同一次直调会挂在按 (令牌用户, MCP session) 归组的临时轮次上；协议本身没有轮次，
     * 同一组连续调用共用一轮，空闲 20 秒后由清扫线程统一提交。
     * </p>
     *
     * @param token     已认证令牌
     * @param params    请求参数（name、arguments）
     * @param id        请求 ID（写入消费记录）
     * @param clientIp  客户端 IP
     * @param sessionId MCP session id（来自 {@code Mcp-Session-Id} 头），可为 null
     * @return 工具调用结果
     * @throws McpException 参数错误、工具不存在、固定调用费不足
     */
    public JsonObject handleToolsCall(McpAccessTokenStore.Token token, JsonObject params, JsonElement id,
            String clientIp, String sessionId) throws McpException {
        // 20 秒同步等待从整个 tools/call 开始算起：入参 URL 解析等准备工作也属于本次调用耗时
        long start = System.currentTimeMillis();
        if (params == null || !params.has("name") || params.get("name").isJsonNull()) {
            throw McpException.invalidParams("缺少工具名称 name");
        }
        String requestedName = params.get("name").getAsString();
        // 工具名统一带对外前缀；收到调用时自动去掉前缀再查内部注册表
        String name = baseName(requestedName);
        JsonObject arguments;
        if (params.has("arguments") && params.get("arguments").isJsonObject()) {
            arguments = params.getAsJsonObject("arguments");
        } else {
            arguments = new JsonObject();
        }
        ToolData tool = registry.find(name, token == null ? null : token.getUid());
        if (tool == null || tool.tool == null) {
            throw McpException.invalidParams("工具不存在或当前不可用：" + requestedName);
        }
        DirectRound round = acquireDirectRound(sessionId, token);
        // 工具入参里的 URL 在计费/执行之前统一解析成对象存储 ID；
        // 解析失败不预扣费用，直接返回明确原因。
        String originalArguments = arguments.toString();
        try {
            String resolvedArguments = round.context.getManager().resolveToolArguments(tool, originalArguments);
            if (!resolvedArguments.equals(originalArguments)) {
                arguments = JsonParser.parseString(resolvedArguments).getAsJsonObject();
                System.out.println("[MCP] 附件 URL 已解析 name=" + name + " arguments=" + arguments);
            }
        } catch (Throwable ex) {
            return errorResult("附件 URL 解析失败：" + describe(ex), 0);
        }
        String requestId = id == null || id.isJsonNull() ? null : id.getAsString();
        System.out.println("[MCP] tools/call name=" + name + " arguments=" + arguments);
        int callCost = effectiveCallCost();
        boolean free = callCost <= 0;
        if (QUOTA_TOOL.equals(name)) {
            // 配额查询是免费工具：不预扣、不写消费记录
            boolean available = store != null && token != null;
            String text = quotaText(token);
            Integer balance = available ? Integer.valueOf(store.getPaidBalance(token.getUid())) : null;
            return successResult(text, 0, 0, Integer.valueOf(0), balance, available);
        }
        if (FILES_TOOL.equals(name)) {
            // 文件列表由服务端直接处理：按当前令牌用户列出仍在保留期内的文件，免费
            ToolResult listOutcome = listFiles(arguments.toString(), token);
            Integer listBalance = store == null || token == null ? null
                    : Integer.valueOf(store.getPaidBalance(token.getUid()));
            return successResult(listOutcome.getText(), 0, 0, Integer.valueOf(0), listBalance,
                    listOutcome.isSuccess());
        }
        if (UPLOAD_TOKEN_TOOL.equals(name)) {
            // 临时上传令牌由服务端直接签发：免费
            ToolResult issued = issueUploadToken(token);
            Integer issueBalance = store == null || token == null ? null
                    : Integer.valueOf(store.getPaidBalance(token.getUid()));
            return successResult(issued.getText(), 0, 0, Integer.valueOf(0), issueBalance,
                    issued.isSuccess());
        }
        if (TASK_RESULT_TOOL.equals(name)) {
            // 任务查询由服务端直接处理：只在当前令牌用户的任务 id 空间内查找，
            // 不预扣费用、不写消费记录；查询本身也不会再被转成新任务。
            ToolResult queryOutcome = queryTask(arguments.toString(), token);
            String queryText = queryOutcome.getText();
            Integer queryBalance = store == null || token == null ? null
                    : Integer.valueOf(store.getPaidBalance(token.getUid()));
            return successResult(queryText, 0, 0, Integer.valueOf(0), queryBalance,
                    queryOutcome.isSuccess());
        }
        if (TASK_CANCEL_TOOL.equals(name)) {
            // 任务取消由服务端直接处理：按当前用户的 id 空间校验任务归属，不预扣费用、不写消费记录
            ToolResult cancelOutcome = cancelTask(arguments.toString(), token);
            Integer cancelBalance = store == null || token == null ? null
                    : Integer.valueOf(store.getPaidBalance(token.getUid()));
            return successResult(cancelOutcome.getText(), 0, 0, Integer.valueOf(0), cancelBalance,
                    cancelOutcome.isSuccess());
        }
        // 前置额度检查：工具声明了预估器时，先按本次完整入参估算；
        // 用户可用额度不足就不预扣、不执行，直接返回额度不足。
        if (!free && store != null && token != null && tool.quotaEstimator != null) {
            double estimated = -1d;
            try {
                estimated = tool.quotaEstimator.estimate(arguments.toString());
            } catch (Throwable ex) {
                // 预估失败不阻断调用：交给工具自己校验参数并返回明确错误
                ex.printStackTrace();
            }
            if (estimated >= 0d && !Double.isNaN(estimated)) {
                long estimateCost = (long) Math.ceil(estimated);
                long needed = Math.max(0L, estimateCost) + Math.max(0, callCost);
                int balance = store.getPaidBalance(token.getUid());
                int remaining = token.getRemainingQuota();
                if (balance < needed || (remaining >= 0 && remaining < needed)) {
                    JsonObject data = new JsonObject();
                    data.addProperty("estimated", needed);
                    data.addProperty("balance", balance);
                    data.addProperty("callCost", Math.max(0, callCost));
                    if (remaining >= 0) {
                        data.addProperty("remainingQuota", remaining);
                    }
                    throw McpException.quotaExceeded("预计额度不足：本次调用预计需要 " + needed
                            + "，当前余额 " + balance
                            + (remaining >= 0 ? "，令牌剩余额度 " + remaining : ""), data);
                }
            }
        }
        McpAccessTokenStore.Charge charge = null;
        if (store != null) {
            // 先按固定调用费预扣：固定费用都不够时直接拒绝，不执行工具；免费模式费用为 0
            charge = store.charge(token, name, callCost, clientIp, requestId);
        }
        // 服务端调用没有会话，用一个只收集用量的输出对象传入；
        // 工具内部写入的用量在工具执行完成后统一换算成费用。
        AIOutput output = new AIOutput.FilledAIOutput(MessageContents.EMPTY, "", null);
        String text = "";
        boolean success = true;
        boolean deferredCommit = tool.async;
        if (tool.async) {
            // 所有 async 工具统一转为后台任务：立即返回任务 id，由 mcp_task_result 查询
            AIOutput taskOutput = new AIOutput.FilledAIOutput(MessageContents.EMPTY, "", null);
            CompletableFuture<ToolResult> future;
            round.inflight.incrementAndGet();
            try {
                future = tool.tool.run(McpJson.stringifyArguments(arguments), taskOutput, round.context);
            } catch (Throwable ex) {
                round.inflight.decrementAndGet();
                ex.printStackTrace();
                int failUsage = free ? 0 : usageCostOf(taskOutput);
                String failText = "工具执行失败：" + describe(ex);
                if (store != null && charge != null) {
                    if (failUsage > 0) {
                        store.commit(charge, failUsage, System.currentTimeMillis() - start, failText.length(), false,
                                false);
                    } else {
                        store.refund(charge, ex.toString());
                    }
                }
                Integer failBalance = store == null || token == null || free ? null
                        : Integer.valueOf(store.getPaidBalance(token.getUid()));
                return successResult(failText, 0, failUsage, Integer.valueOf(failUsage), failBalance, false);
            }
            if (future == null) {
                round.inflight.decrementAndGet();
                int failUsage = free ? 0 : usageCostOf(taskOutput);
                String failText = "工具执行失败：异步工具没有返回任务。";
                if (store != null && charge != null) {
                    if (failUsage > 0) {
                        store.commit(charge, failUsage, System.currentTimeMillis() - start, failText.length(), false,
                                false);
                    } else {
                        store.refund(charge, "async tool returned null future");
                    }
                }
                Integer failBalance = store == null || token == null || free ? null
                        : Integer.valueOf(store.getPaidBalance(token.getUid()));
                return successResult(failText, 0, failUsage, Integer.valueOf(failUsage), failBalance, false);
            }
            // 调用结束只减计数；本轮由空闲清扫统一提交
            future.whenComplete((ignored, error) -> round.inflight.decrementAndGet());
            // 本地模型未在线时工具通常会立即返回失败 Future，直接失败而不是先返回 task_id
            if (future.isDone()) {
                ToolResult immediate = null;
                Throwable failure = null;
                try {
                    immediate = future.getNow(null);
                } catch (CompletionException ex) {
                    failure = ex.getCause() == null ? ex : ex.getCause();
                } catch (CancellationException ex) {
                    failure = ex;
                }
                if (failure != null || (immediate != null && !immediate.isSuccess())) {
                    LocalModelCancelledException cancelled = LocalModelCancelledException.find(failure);
                    // 工具可能把取消异常吞成失败结果：再从 job 上取一次取消结果
                    LocalModelHandshaker.CancelOutcome sinkCancel = cancelled == null && future instanceof ToolJob
                            ? LocalModel.takeCancelOutcome((ToolJob<?>) future) : null;
                    double cancelRatio = cancelled != null ? cancelled.getRefundRatio()
                            : (sinkCancel != null && sinkCancel.isCancelled() ? sinkCancel.getRefundRatio() : -1d);
                    boolean wasCancelled = cancelRatio >= 0d;
                    String cancelDetail = cancelled != null ? describe(failure)
                            : (sinkCancel == null ? "" : sinkCancel.getDetail());
                    String failText = failure != null
                            ? (wasCancelled ? "任务已取消：" + cancelDetail : "工具执行失败：" + describe(failure))
                            : immediate.getText();
                    if (failText == null || failText.isEmpty()) {
                        failText = "服务无可用节点，请联系系统管理员。";
                    }
                    int failUsage = free ? 0 : usageCostOf(taskOutput);
                    if (store != null && charge != null) {
                        if (wasCancelled) {
                            // 任务在返回 task_id 之前就被取消：按返还比例退还预扣费用，已产生用量照常结算
                            store.refundPartial(charge, cancelRatio, failUsage,
                                    "任务已取消：返还比例 " + Math.round(cancelRatio * 100d) + "%");
                        } else {
                            // 简单失败免基础费，但任务已经产生的用量照常结算
                            store.commit(charge, failUsage, System.currentTimeMillis() - start,
                                    failText.length(), false, false);
                        }
                    }
                    Integer failCharged = store == null ? null : Integer.valueOf(failUsage);
                    Integer failBalance = store == null || token == null || free ? null
                            : Integer.valueOf(store.getPaidBalance(token.getUid()));
                    return successResult(failText, 0, failUsage, failCharged, failBalance, false);
                }
            }
            AsyncTask task = new AsyncTask(taskOutput, charge, start, ownerUid(token));
            // 工具返回 ToolJob 时，job 会缓存订阅前的事件，这里先订阅再放进任务表，
            // 查询时就能读到最新的排队/执行状态与 ETA。
            if (future instanceof ToolJob) {
                ToolJob<?> job = (ToolJob<?>) future;
                task.job = job;
                job.listen(task::updateProgress);
            }
            // 登记时生成随机任务 id：同一用户内唯一，与其他用户互不影响
            String taskCode = registerTask(task);
            // 完成时立即结算：并发查询不再承担任务用量，避免重复扣费
            future.whenComplete((result, error) -> finishTask(taskCode, task, result, error));
            text = pendingTaskText(taskCode, false);
        } else {
            // 同步工具也放到后台线程执行：请求线程最多等待 SYNC_WAIT_MS，
            // 超过 20 秒立即转成异步任务并返回 task_id，工具在后台继续跑。
            round.inflight.incrementAndGet();
            AtomicReference<ToolJob<?>> jobRef = new AtomicReference<>();
            CompletableFuture<ToolResult> future = runToolInBackground(tool, arguments, output, round, jobRef);
            // 调用结束（可能已经转为后台任务）只减计数；本轮由空闲清扫统一提交
            future.whenComplete((ignored, error) -> round.inflight.decrementAndGet());
            // 内置的任务查询与取消已在上面直接处理，这里都是真正执行工具的调用；
            // 请求线程最多等待剩余时间，超时后由 deferRunningTask 转成异步任务。
            long remainingMs = start + SYNC_WAIT_MS - System.currentTimeMillis();
            ToolResult result = null;
            Throwable failure = null;
            try {
                result = future.get(Math.max(1L, remainingMs), TimeUnit.MILLISECONDS);
            } catch (TimeoutException ex) {
                // 执行已超过 20 秒：立即转为异步任务，结果与计费留给任务完成时处理
                text = deferRunningTask(future, output, charge, start, jobRef.get(), ownerUid(token));
                deferredCommit = true;
            } catch (InterruptedException ex) {
                // 请求线程被中断时任务仍在后台执行，同样转成异步任务，避免退费后继续消耗资源
                Thread.currentThread().interrupt();
                text = deferRunningTask(future, output, charge, start, jobRef.get(), ownerUid(token));
                deferredCommit = true;
            } catch (ExecutionException ex) {
                failure = ex.getCause() == null ? ex : ex.getCause();
            } catch (CancellationException ex) {
                failure = ex;
            }
            if (!deferredCommit) {
                if (failure != null) {
                    failure.printStackTrace();
                    LocalModelCancelledException cancelled = LocalModelCancelledException.find(failure);
                    // 工具即使抛异常，已经产生的内部用量（例如参考图选择 agent）仍要结算；
                    // 固定调用费照旧退回。
                    int failUsage = free ? 0 : usageCostOf(output);
                    String failText = cancelled != null ? "任务已取消：" + describe(failure)
                            : "工具执行失败：" + describe(failure);
                    if (store != null && charge != null) {
                        if (cancelled != null) {
                            // 同步路径上被取消：预扣费用按执行方给出的比例退还，已消费部分照常扣除
                            store.refundPartial(charge, cancelled.getRefundRatio(), failUsage,
                                    "任务已取消：返还比例 " + Math.round(cancelled.getRefundRatio() * 100d) + "%");
                        } else if (failUsage > 0) {
                            store.commit(charge, failUsage, System.currentTimeMillis() - start,
                                    failText.length(), false, false);
                        } else {
                            store.refund(charge, failure.toString());
                        }
                    }
                    Integer failBalance = store == null || token == null || free ? null
                            : Integer.valueOf(store.getPaidBalance(token.getUid()));
                    return successResult(failText, 0, failUsage, Integer.valueOf(failUsage), failBalance, false);
                }
                success = result == null || result.isSuccess();
                // 固定处理：多媒体内容里的 id 统一通过 TOS 换成可访问链接，不再把内部 id 直接返回给客户端
                MessageContents content = result == null ? MessageContents.EMPTY : result.getContent();
                text = resolveMedia(content, usage -> output.addUsage(usage), ownerUid(token)).toText();
                if (result != null) {
                    // 附件同样属于工具产出：登记到用户名下，供文件列表与保留期清理使用
                    registerProducedAttachments(ownerUid(token), result.getAttachments());
                }
                if (text == null) {
                    text = "";
                }
                if (!success) {
                    // 工具把取消异常吞成了失败结果：按 job 上记录的取消比例退还预扣费用
                    LocalModelHandshaker.CancelOutcome sinkCancel = jobRef.get() == null ? null
                            : LocalModel.takeCancelOutcome(jobRef.get());
                    if (sinkCancel != null && sinkCancel.isCancelled()) {
                        double cancelRatio = sinkCancel.getRefundRatio();
                        int failUsage = free ? 0 : usageCostOf(output);
                        if (store != null && charge != null) {
                            store.refundPartial(charge, cancelRatio, failUsage,
                                    "任务已取消：返还比例 " + Math.round(cancelRatio * 100d) + "%");
                        }
                        Integer failBalance = store == null || token == null || free ? null
                                : Integer.valueOf(store.getPaidBalance(token.getUid()));
                        String cancelText = "任务已取消：" + (sinkCancel.getDetail().isEmpty() ? text
                                : sinkCancel.getDetail());
                        return successResult(cancelText, 0, failUsage, Integer.valueOf(failUsage), failBalance,
                                false);
                    }
                }
            }
        }
        // 已转异步任务的调用不动 output 里的用量：任务还在后台写，完成时由 finishTask 统一结算
        int usagePrice = free || deferredCommit ? 0 : usageCostOf(output);
        // 成功结果可能很长（图片链接、列表等），控制台只截断成功结果；失败时完整打印错误
        String loggedText = success && text.length() > 500 ? text.substring(0, 500) + "..." : text;
        System.out.println("[MCP] tools/call result name=" + name + " success=" + success + " usagePrice=" + usagePrice
                + " text=" + loggedText);
        if (store != null && charge != null && !deferredCommit) {
            // 简单失败不扣基础调用费，但工具内部已经产生的用量照常扣费
            store.commit(charge, usagePrice, System.currentTimeMillis() - start, text.length(), success, success);
        }
        int callPrice = success ? callCost : 0;
        Integer charged = store == null ? null : Integer.valueOf(totalCost(callPrice, usagePrice));
        Integer balance = store == null || token == null || free ? null
                : Integer.valueOf(store.getPaidBalance(token.getUid()));
        return successResult(text, callPrice, usagePrice, charged, balance, success);
    }

    // ==================== 内部实现 ====================

    /**
     * 在后台线程启动一次工具调用，返回其结果 future。
     * <p>
     * 同步工具的 {@code run} 本身也可能阻塞（例如同步 HTTP 请求、同步数据库操作），
     * 因此不占用 HTTP 请求线程：请求线程只等待最多 {@link #SYNC_WAIT_MS}，
     * 超时后由 {@link #deferRunningTask} 转成异步任务。
     * </p>
     *
     * @param tool      要执行的工具
     * @param arguments 调用参数
     * @param output    收集用量的输出对象
     * @param round     本次直调的轮次上下文
     * @param jobRef    工具返回 {@link ToolJob} 时写入，便于转为异步任务后订阅进度
     * @return 工具结果 future；工具同步抛错或没有返回任务时以异常完成
     */
    private CompletableFuture<ToolResult> runToolInBackground(ToolData tool, JsonObject arguments, AIOutput output,
            DirectRound round, AtomicReference<ToolJob<?>> jobRef) {
        CompletableFuture<ToolResult> result = new CompletableFuture<>();
        String params = McpJson.stringifyArguments(arguments);
        TOOL_EXECUTOR.execute(() -> {
            CompletableFuture<ToolResult> future;
            try {
                future = tool.tool.run(params, output, round.context);
            } catch (Throwable ex) {
                result.completeExceptionally(ex);
                return;
            }
            if (future == null) {
                result.completeExceptionally(new IllegalStateException("工具没有返回任务"));
                return;
            }
            if (future instanceof ToolJob) {
                jobRef.set((ToolJob<?>) future);
            }
            future.whenComplete((value, error) -> {
                if (error == null) {
                    result.complete(value);
                } else {
                    result.completeExceptionally(unwrapCompletion(error));
                }
            });
        });
        return result;
    }

    /**
     * 把执行超过 {@link #SYNC_WAIT_MS} 仍未完成的调用转成异步任务。
     * <p>
     * 任务完成时由 {@link #finishTask} 统一解析结果、换算用量并结算；未完成的任务不会被
     * {@link #cleanupAsyncTasks()} 清理。客户端用 {@value #TASK_RESULT_TOOL} 轮询结果。
     * </p>
     *
     * @param future 仍在执行的调用
     * @param output 该调用写入用量的输出对象
     * @param charge 预扣费用，可为 null（未启用计费）
     * @param start  本次 {@code tools/call} 的开始时间
     * @param job    工具返回的 {@link ToolJob}，可为 null
     * @param ownerUid 任务归属用户（令牌用户），可为 null
     * @return 返回给客户端的提示文本
     */
    private String deferRunningTask(CompletableFuture<ToolResult> future, AIOutput output,
            McpAccessTokenStore.Charge charge, long start, ToolJob<?> job, String ownerUid) {
        AsyncTask task = new AsyncTask(output, charge, start, ownerUid);
        task.job = job;
        if (job != null) {
            // job 会缓存订阅前的事件，此时订阅仍能拿到排队/执行进度与预计剩余时间
            job.listen(task::updateProgress);
        }
        // 转异步时同样生成随机任务 id：只有提交任务的用户能用它查询结果
        String taskCode = registerTask(task);
        future.whenComplete((result, error) -> finishTask(taskCode, task, result, error));
        System.out.println("[MCP] 调用超过 " + (SYNC_WAIT_MS / 1000L) + " 秒，已转为异步任务 task_id=" + taskCode);
        return pendingTaskText(taskCode, true);
    }

    /** 异步任务提交后返回给客户端的提示文本。 */
    private String pendingTaskText(String taskCode, boolean converted) {
        String prefix = converted ? "工具执行已超过 " + (SYNC_WAIT_MS / 1000L) + " 秒，已转为异步任务，task_id="
                : "任务已提交，task_id=";
        return prefix + taskCode + "。请调用 " + exposedName(TASK_RESULT_TOOL)
                + " 并传入该 task_id 查询结果；不要重复提交。";
    }

    /** 去掉 {@link CompletableFuture} 包装的完成异常（{@link CompletionException}）。 */
    private static Throwable unwrapCompletion(Throwable error) {
        Throwable result = error;
        while (result instanceof CompletionException && result.getCause() != null) {
            result = result.getCause();
        }
        return result;
    }

    /**
     * 把工具执行期间写入的全部用量换算成费用合计。
     * <p>
     * 与主流程补充配额（{@code paidOnly}）的计费方式一致：每一笔用量按
     * {@code ceil(getEquivantTokens())} 取整后累加，因此工具内部每产生一笔费用都会计入本次调用。
     * </p>
     *
     * @param output 工具执行时传入的输出对象，可为 null
     * @return 内部费用合计（额外配额单位），不小于 0
     */
    public static int usageCostOf(AIOutput output) {
        if (output == null) {
            return 0;
        }
        long total = 0L;
        for (UsageIntf<?> usage : output.getUsages()) {
            if (usage == null) {
                continue;
            }
            double tokens = usage.getEquivantTokens();
            if (Double.isNaN(tokens) || Double.isInfinite(tokens) || tokens <= 0) {
                continue;
            }
            total += (long) Math.ceil(tokens);
            if (total >= Integer.MAX_VALUE) {
                return Integer.MAX_VALUE;
            }
        }
        return (int) total;
    }

    /**
     * 多媒体 id 的通用格式：对象存储 id，可带音频/图片扩展名。
     * <p>
     * 这里刻意不使用捕获分组：该片段会被拼进带分组前缀/后缀的文本替换正则，分组序号必须可预测。
     * </p>
     */
    private static final String MEDIA_ID_REGEX = "(?:" + ObjectId.BODY_REGEX + ")"
            + "(?:\\.(?:png|jpe?g|gif|webp|mp3|wav|ogg|m4a|flac|aac|mp4|webm))?";
    /** 文本中的多媒体标签 id：{@code <image id=...>}、{@code <audio id=...>}、{@code <video id=...>}。 */
    private static final Pattern MEDIA_TAG_ID = Pattern.compile(
            "(?i)(<(?:image|audio|video)\\s+id=)(" + MEDIA_ID_REGEX + ")(>)");
    /** 文本中的多媒体 id 引用：{@code 图片id：...}、{@code 图片id为：...} 等。 */
    private static final Pattern MEDIA_TEXT_ID = Pattern.compile(
            "(?i)((?:图片|音频|视频)\\s*id\\s*(?:为|是)?\\s*[:：]?\\s*)(" + MEDIA_ID_REGEX + ")");

    /**
     * 固定处理工具结果中的多媒体 id：把图片/音频/视频内容以及文本中的裸 id 通过 TOS 解析成链接。
     *
     * @param contents 工具结果内容，可为 null
     * @param addUsage 解析过程中产生的用量接收方，可为 null
     * @param uid      结果归属用户（用于登记产出文件），可为 null（不登记）
     * @return 处理后的内容，永不为 null
     */
    private MessageContents resolveMedia(MessageContents contents, Consumer<UsageIntf<?>> addUsage, String uid) {
        if (contents == null) {
            return MessageContents.EMPTY;
        }
        // 先登记工具产出的文件（无论是否配置了链接解析器），供文件列表与保留期清理使用
        registerProducedMedia(uid, contents);
        if (contents.isEmpty() || mediaUrlResolver == null) {
            return contents;
        }
        MutableMessageContents resolved = new MutableMessageContents();
        for (MessageContent content : contents) {
            MessageContent item = resolveMediaContent(content, addUsage);
            if (item != null) {
                resolved.add(item);
            }
        }
        return resolved;
    }

    /** 登记工具产出的附件里的多媒体文件。 */
    private void registerProducedAttachments(String uid, List<MessageContent> attachments) {
        if (fileRegistrar == null || uid == null || attachments == null || attachments.isEmpty()) {
            return;
        }
        for (MessageContent content : attachments) {
            registerContentMedia(uid, content);
        }
    }

    /** 登记结果内容里的多媒体文件：媒体段本身 + 文本中的裸 id。 */
    private void registerProducedMedia(String uid, MessageContents contents) {
        if (fileRegistrar == null || uid == null || contents == null || contents.isEmpty()) {
            return;
        }
        for (MessageContent content : contents) {
            registerContentMedia(uid, content);
        }
    }

    /** 登记单个内容段里的多媒体文件。 */
    private void registerContentMedia(String uid, MessageContent content) {
        if (fileRegistrar == null || uid == null || content == null) {
            return;
        }
        if (content instanceof ImageContent) {
            registerProducedId(uid, ((ImageContent) content).getImageUrl());
        } else if (content instanceof AudioContent) {
            registerProducedId(uid, ((AudioContent) content).getAudioUrl());
        } else if (content instanceof VideoContent) {
            registerProducedId(uid, ((VideoContent) content).getVideoUrl());
        } else if (content.isPlainText()) {
            registerIdsInText(uid, content.toText());
        }
    }

    /** 登记文本中的多媒体 id（{@code <image id=...>}、{@code 图片id：...}）。 */
    private void registerIdsInText(String uid, String text) {
        if (fileRegistrar == null || uid == null || text == null || text.isEmpty()) {
            return;
        }
        registerMatchedIds(uid, MEDIA_TAG_ID.matcher(text));
        registerMatchedIds(uid, MEDIA_TEXT_ID.matcher(text));
    }

    private void registerMatchedIds(String uid, Matcher matcher) {
        while (matcher.find()) {
            registerProducedId(uid, matcher.group(2));
        }
    }

    /** 通过登记回调记录一个产出文件；链接、空值与解析失败都忽略。 */
    private void registerProducedId(String uid, String id) {
        if (fileRegistrar == null || uid == null || id == null || id.isEmpty() || isMediaLink(id)) {
            return;
        }
        try {
            fileRegistrar.register(uid, id);
        } catch (Throwable ex) {
            // 登记失败不影响结果返回
            ex.printStackTrace();
        }
    }

    /** 解析单个内容段中的多媒体 id。 */
    private MessageContent resolveMediaContent(MessageContent content, Consumer<UsageIntf<?>> addUsage) {
        if (content == null) {
            return null;
        }
        if (content instanceof ImageContent) {
            ImageContent media = (ImageContent) content;
            String url = resolveMediaUrl(media.getImageUrl(), addUsage);
            if (url == null || url.equals(media.getImageUrl())) {
                return media;
            }
            return new ImageContent(url, media.getDescription(), media.isCensored());
        }
        if (content instanceof AudioContent) {
            AudioContent media = (AudioContent) content;
            String url = resolveMediaUrl(media.getAudioUrl(), addUsage);
            if (url == null || url.equals(media.getAudioUrl())) {
                return media;
            }
            return new AudioContent(url, media.getDescription());
        }
        if (content instanceof VideoContent) {
            VideoContent media = (VideoContent) content;
            String url = resolveMediaUrl(media.getVideoUrl(), addUsage);
            if (url == null || url.equals(media.getVideoUrl())) {
                return media;
            }
            return new VideoContent(url, media.getDescription());
        }
        if (content.isPlainText()) {
            String text = content.toText();
            String resolved = resolveMediaIdsInText(text, addUsage);
            return resolved.equals(text) ? content : new PlainText(resolved);
        }
        return content;
    }

    /** 把文本中的多媒体 id 替换为链接。 */
    private String resolveMediaIdsInText(String text, Consumer<UsageIntf<?>> addUsage) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = replaceMediaIds(text, MEDIA_TAG_ID, 3, addUsage);
        return replaceMediaIds(result, MEDIA_TEXT_ID, 0, addUsage);
    }

    /**
     * 按正则替换多媒体 id。
     *
     * @param text        原始文本
     * @param pattern     匹配模式，group(1) 为前缀、group(2) 为 id、可选 group(suffixGroup) 为后缀
     * @param suffixGroup 后缀分组序号，0 表示没有后缀
     * @param addUsage    用量接收方，可为 null
     * @return 替换后的文本
     */
    private String replaceMediaIds(String text, Pattern pattern, int suffixGroup,
            Consumer<UsageIntf<?>> addUsage) {
        Matcher matcher = pattern.matcher(text);
        StringBuffer buffer = new StringBuffer();
        boolean changed = false;
        while (matcher.find()) {
            String id = matcher.group(2);
            String url = resolveMediaUrl(id, addUsage);
            if (url == null || url.equals(id)) {
                continue;
            }
            changed = true;
            String replacement = matcher.group(1) + url;
            if (suffixGroup > 0) {
                replacement += matcher.group(suffixGroup);
            }
            matcher.appendReplacement(buffer, Matcher.quoteReplacement(replacement));
        }
        if (!changed) {
            return text;
        }
        matcher.appendTail(buffer);
        return buffer.toString();
    }

    /**
     * 通过注册的解析器把媒体 id 换成链接；已经是链接的值原样返回。
     * <p>
     * id 在这里统一转成对外的 Base64 写法，链接里用的就是短 id；解析器内部按 Base64
     * 与十六进制都能识别的规则处理，因此旧 hex id 同样可用。
     * </p>
     */
    private String resolveMediaUrl(String value, Consumer<UsageIntf<?>> addUsage) {
        if (value == null || value.isEmpty() || isMediaLink(value)) {
            return value;
        }
        String displayId = ObjectId.shortIdOrNull(value);
        if (displayId == null) {
            return value;
        }
        try {
            String resolved = mediaUrlResolver.resolve(displayId, addUsage);
            return resolved == null || resolved.isEmpty() ? value : resolved;
        } catch (Throwable ex) {
            ex.printStackTrace();
            return value;
        }
    }

    /** 判断一个媒体地址是否已经是可直接访问的链接，而不是对象存储 id。 */
    private static boolean isMediaLink(String value) {
        if (value == null) {
            return false;
        }
        return value.startsWith("http://") || value.startsWith("https://") || value.startsWith("data:")
                || value.startsWith("file:") || value.startsWith("/") || value.contains("://")
                || (value.length() > 1 && value.charAt(1) == ':');
    }

    /** 固定调用费与内部费用相加，超过 int 上限时截断。 */
    private static int totalCost(int callCost, int usageCost) {
        long total = (long) Math.max(0, callCost) + Math.max(0, usageCost);
        return total > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) total;
    }

    /** 把 ToolData 转换为 MCP 工具描述。 */
    private JsonObject toMcpTool(ToolData tool) {
        return toMcpTool(tool, tool.name);
    }

    /** 把 ToolData 转换为 MCP 工具描述，并指定对外显示的工具名。 */
    private JsonObject toMcpTool(ToolData tool, String exposedName) {
        JsonObject json = new JsonObject();
        json.addProperty("name", exposedName);
        json.addProperty("description", tool.description == null ? "" : tool.description);
        JsonObject properties = new JsonObject();
        JsonArray required = new JsonArray();
        if (tool.params != null) {
            for (Entry<String, String> entry : tool.params.entrySet()) {
                JsonObject property = new JsonObject();
                property.addProperty("type", "string");
                property.addProperty("description", entry.getValue() == null ? "" : entry.getValue());
                properties.add(entry.getKey(), property);
                if (!tool.isOptionalParam(entry.getKey())) {
                    required.add(entry.getKey());
                }
            }
        }
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", properties);
        schema.add("required", required);
        schema.addProperty("additionalProperties", false);
        json.add("inputSchema", schema);
        // 计费方式通过 _meta 暴露，方便客户端在调用前展示；任务查询、任务取消与配额查询免费
        int callCost = (TASK_RESULT_TOOL.equals(tool.name) || TASK_CANCEL_TOOL.equals(tool.name)
                || QUOTA_TOOL.equals(tool.name) || FILES_TOOL.equals(tool.name)
                || UPLOAD_TOKEN_TOOL.equals(tool.name)) ? 0 : effectiveCallCost();
        JsonObject meta = new JsonObject();
        meta.addProperty("price", callCost);
        meta.addProperty("callPrice", callCost);
        meta.addProperty("usagePrice", 0);
        meta.addProperty("charging", callCost <= 0 ? "免费" : "每次调用固定 " + callCost + " + 工具内部实际用量");
        json.add("_meta", meta);
        return json;
    }

    /** 构造文本结果；{@code success=false} 时按 MCP 约定标记 isError。 */
    private static JsonObject successResult(String text, int callPrice, int usagePrice, Integer charged,
            Integer balance, boolean success) {
        JsonObject result = new JsonObject();
        JsonArray content = new JsonArray();
        JsonObject item = new JsonObject();
        item.addProperty("type", McpProtocol.CONTENT_TYPE_TEXT);
        item.addProperty("text", text);
        content.add(item);
        result.add("content", content);
        JsonObject meta = new JsonObject();
        meta.addProperty("price", totalCost(callPrice, usagePrice));
        meta.addProperty("callPrice", callPrice);
        meta.addProperty("usagePrice", usagePrice);
        if (charged != null) {
            meta.addProperty("charged", charged.intValue());
        }
        if (balance != null) {
            meta.addProperty("paidBalance", balance.intValue());
        }
        result.add("_meta", meta);
        if (!success) {
            // 简单失败：工具已经明确标记，基础调用费已免除，但内部用量费用仍可能计入
            result.addProperty("isError", true);
        }
        return result;
    }

    /** 构造文本错误结果（工具内部失败，按 MCP 约定用 isError 而不是 JSON-RPC 错误）。 */
    private static JsonObject errorResult(String text, int callPrice) {
        // 失败时固定调用费已退回，charged 为 0；price 仍给出本次调用的名义固定费用
        return successResult(text, callPrice, 0, Integer.valueOf(0), null, false);
    }

    /** 空列表结果（resources/prompts 等本服务不提供的类别）。 */
    private static JsonObject emptyListResult(String method) {
        JsonObject result = new JsonObject();
        String key = method.startsWith("resources/templates") ? "resourceTemplates"
                : method.startsWith("resources") ? "resources" : "prompts";
        result.add(key, new JsonArray());
        return result;
    }

    /** 工具异常的可读描述。 */
    private static String describe(Throwable ex) {
        if (ex == null) {
            return "未知错误";
        }
        String message = ex.getMessage();
        if (message == null || message.trim().isEmpty()) {
            return ex.getClass().getName();
        }
        return message;
    }

    /** 当前可见工具（供管理接口展示）。 */
    public Collection<ToolData> listToolsFor(String uid) {
        return registry.list(uid);
    }
}
