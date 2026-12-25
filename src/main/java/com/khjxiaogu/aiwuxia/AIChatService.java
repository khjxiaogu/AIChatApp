/*
 * MIT License
 *
 * Copyright (c) 2026 khjxiaogu
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 * 
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 * 
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package com.khjxiaogu.aiwuxia;

import com.khjxiaogu.aiwuxia.utils.JsonConfig;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import com.khjxiaogu.aiwuxia.apps.AIApplication;
import com.khjxiaogu.aiwuxia.apps.AIApplicationRegistry;
import com.khjxiaogu.aiwuxia.apps.AIWorldMain;
import com.khjxiaogu.aiwuxia.apps.ApplicationAttributes;
import com.khjxiaogu.aiwuxia.apps.WorldSaveCache;
import com.khjxiaogu.aiwuxia.llm.LLMConnector;
import com.khjxiaogu.aiwuxia.llm.ModelDiscounts;
import com.khjxiaogu.aiwuxia.llm.providers.arkplan.AgentPlanConfig;
import com.khjxiaogu.aiwuxia.llm.ToolData;
import com.khjxiaogu.aiwuxia.llm.ToolResult;
import com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf;
import com.khjxiaogu.aiwuxia.mcp.CharacterSettingMcp;
import com.khjxiaogu.aiwuxia.mcp.CodexMcp;
import com.khjxiaogu.aiwuxia.mcp.DeepseekSearchMcp;
import com.khjxiaogu.aiwuxia.mcp.FetchMcp;
import com.khjxiaogu.aiwuxia.mcp.GptImageMcp;
import com.khjxiaogu.aiwuxia.mcp.H3VideoMcp;
import com.khjxiaogu.aiwuxia.mcp.HistorySearchMcp;
import com.khjxiaogu.aiwuxia.mcp.SeedreamMcp;
import com.khjxiaogu.aiwuxia.mcp.LocalVoiceMcp;
import com.khjxiaogu.aiwuxia.mcp.MediaOutputMcp;
import com.khjxiaogu.aiwuxia.mcp.MultiModalMcp;
import com.khjxiaogu.aiwuxia.mcp.QwenLocalModelMcp;
import com.khjxiaogu.aiwuxia.mcp.SDXLMcp;
import com.khjxiaogu.aiwuxia.mcp.SvsMcp;
import com.khjxiaogu.aiwuxia.mcp.client.McpClientManager;
import com.khjxiaogu.aiwuxia.mcp.server.McpAccessTokenStore;
import com.khjxiaogu.aiwuxia.mcp.server.McpBuiltinTools;
import com.khjxiaogu.aiwuxia.mcp.server.McpFileRegistry;
import com.khjxiaogu.aiwuxia.mcp.server.McpServer;
import com.khjxiaogu.aiwuxia.mcp.server.McpServerEndpoint;
import com.khjxiaogu.aiwuxia.mcp.server.McpUrlAttachmentTool;
import com.khjxiaogu.aiwuxia.mcp.server.McpToolRegistry;
import com.khjxiaogu.aiwuxia.mcp.harness.HarnessMcp;
import com.khjxiaogu.aiwuxia.mcp.harness.HarnessMcpConfig;
import com.khjxiaogu.aiwuxia.mcp.harness.HarnessMcpService;
import com.khjxiaogu.aiwuxia.codex.CodexConfig;
import com.khjxiaogu.aiwuxia.codex.CodexRuntime;
import com.khjxiaogu.aiwuxia.codex.CodexService;
import com.khjxiaogu.aiwuxia.mcp.server.McpToolSource;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModel;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelHandshaker;
import com.khjxiaogu.aiwuxia.mcp.SDXLMcp.LoraConfigurations;
import com.khjxiaogu.aiwuxia.objectstorage.Base64IdStorage;
import com.khjxiaogu.aiwuxia.objectstorage.DelegatingStorage;
import com.khjxiaogu.aiwuxia.objectstorage.LocalStorage;
import com.khjxiaogu.aiwuxia.objectstorage.ObjectRedirects;
import com.khjxiaogu.aiwuxia.objectstorage.ObjectStorageProvider;
import com.khjxiaogu.aiwuxia.objectstorage.ShortIdIndex;
import com.khjxiaogu.aiwuxia.objectstorage.TOStorage;
import com.khjxiaogu.aiwuxia.state.history.message.ImageContent;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContent;
import com.khjxiaogu.aiwuxia.state.history.message.VideoContent;
import com.khjxiaogu.aiwuxia.state.session.AISession;
import com.khjxiaogu.aiwuxia.state.session.AISession.ExtraData;
import com.khjxiaogu.aiwuxia.state.session.ChatIdentity;
import com.khjxiaogu.aiwuxia.state.session.FrameAckCache;
import com.khjxiaogu.aiwuxia.state.session.PainterSession;
import com.khjxiaogu.aiwuxia.state.session.WebSocketAISession;
import com.khjxiaogu.aiwuxia.state.session.WorldSession;
import com.khjxiaogu.aiwuxia.tools.NameTranslator;
import com.khjxiaogu.aiwuxia.tts.TtsApiEndpoint;
import com.khjxiaogu.aiwuxia.utils.AdminConfig;
import com.khjxiaogu.aiwuxia.utils.ConfigPaths;
import com.khjxiaogu.aiwuxia.utils.FileUtil;
import com.khjxiaogu.aiwuxia.utils.HttpRequestBuilder;
import com.khjxiaogu.aiwuxia.utils.JsonBuilder;
import com.khjxiaogu.aiwuxia.utils.JsonBuilder.JsonObjectBuilder;
import com.khjxiaogu.aiwuxia.utils.ObjectId;
import com.khjxiaogu.aiwuxia.utils.SiteConfig;
import com.khjxiaogu.aiwuxia.vision.GptImageGenerator;
import com.khjxiaogu.aiwuxia.voice.VoiceModelHandler;
import com.khjxiaogu.webserver.annotations.Adapter;
import com.khjxiaogu.webserver.annotations.GetBy;
import com.khjxiaogu.webserver.annotations.Header;
import com.khjxiaogu.webserver.annotations.HttpMethod;
import com.khjxiaogu.webserver.annotations.HttpPath;
import com.khjxiaogu.webserver.annotations.PostQuery;
import com.khjxiaogu.webserver.annotations.Query;
import com.khjxiaogu.webserver.command.CommandHandler;
import com.khjxiaogu.webserver.command.CommandSender;
import com.khjxiaogu.webserver.loging.SimpleLogger;
import com.khjxiaogu.webserver.web.FilePageService;
import com.khjxiaogu.webserver.web.ServiceClass;
import com.khjxiaogu.webserver.web.lowlayer.Request;
import com.khjxiaogu.webserver.web.lowlayer.Response;
import com.khjxiaogu.webserver.web.lowlayer.WebsocketEvents;
import com.khjxiaogu.webserver.wrappers.ResultDTO;
import com.khjxiaogu.webserver.wrappers.inadapters.DataIn;
import com.khjxiaogu.webserver.wrappers.inadapters.FullPathIn;
import com.khjxiaogu.webserver.wrappers.inadapters.JsonIn;

import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.multipart.FileUpload;
import io.netty.handler.codec.http.multipart.HttpData;

/**
 * AI对话核心服务，负责管理AI对话会话、用户权限、历史记录以及与前端WebSocket通信。 该类实现了 {@link ServiceClass} 和
 * {@link CommandHandler} 接口，提供HTTP端点供前端调用， 并管理多个AI应用实例（如武侠、文章、Galgame等）。
 * <p>
 * 注意：该服务本身不包含登录验证，需要调用方自行添加代理进行验证。
 * </p>
 */
public class AIChatService implements ServiceClass, CommandHandler {

	/**
	 * 获取数据库连接对象。
	 *
	 * @return SQLite数据库连接
	 */
	public Connection getDatabase() {
		return database;
	}

	/**
	 * 获取数据目录（通常是 {@code save}）。
	 * <p>
	 * 供需要读取运行时配置文件（如角色设定、角色列表）的工具使用。
	 * </p>
	 *
	 * @return 数据目录
	 */
	public File getDataFolder() {
		return parent;
	}

	/** SQLite数据库连接，用于存储对话列表、权限、费用等信息 */
	protected Connection database;
	/** 世界存档列表缓存（world_saves 表）；读档界面直接查它，不再扫描存档目录。 */
	private WorldSaveCache worldSaveCache;

	/** 日志记录器，标签为"聊天" */
	public final SimpleLogger logger = new SimpleLogger("聊天");


	/** 当前活跃的WebSocket会话映射，键为对话ID，值为对应的WebSocket会话对象 */
	protected Map<String, AISession> uidsockets = new ConcurrentHashMap<>();

	/**
	 * chatId → 会话加载锁。
	 * <p>
	 * 「查缓存 → 没有就加载 → 放缓存」必须对同一个 chatId 串行：两个并发握手（多标签页同时打开、
	 * 重连和初次打开撞在一起）各自都会看到缓存为空并各建一个会话实例。两个实例各自持有自己的
	 * 连接与历史，断开后会各自输出一次 {@code UnLoaded}，还会互相覆盖同一份存档。
	 * </p>
	 */
	private final Map<String, Object> sessionLoadLocks = new ConcurrentHashMap<>();

	/**
	 * 会话引用归零后到真正卸载之间的等待时间（毫秒）。
	 * <p>
	 * 断线/刷新时先不卸载，留一个窗口给重连：窗口内连接恢复（引用增加）会取消计时，
	 * 计时到点仍然没有引用才关闭会话。可用 {@code -DsessionReleaseDelayMs} 覆盖，
	 * 设为 0 或负数表示立即卸载。
	 * </p>
	 */
	private static final long SESSION_RELEASE_DELAY_MS = Math.max(0L,
			Long.getLong("sessionReleaseDelayMs", 10_000L));

	/** 延迟卸载线程命名序号。 */
	private static final AtomicInteger RELEASE_THREAD_SEQ = new AtomicInteger();

	/** 延迟卸载计时器：少量线程即可，计时到点后复核引用并关闭会话。 */
	private final ScheduledExecutorService sessionReleaseTimer = Executors.newScheduledThreadPool(2, r -> {
		Thread thread = new Thread(r, "session-release-" + RELEASE_THREAD_SEQ.incrementAndGet());
		thread.setDaemon(true);
		return thread;
	});

	/** chatId → 待执行的卸载任务；同一个会话只保留一个计时器，重连时取消。 */
	private final Map<String, ScheduledFuture<?>> pendingReleases = new ConcurrentHashMap<>();

	/**
	 * 上行帧回执缓存：按 {@code chatId + seq} 去重，重发命中时只补回执、不重复执行。
	 * <p>
	 * 放在服务级而不是会话级，是为了让会话卸载（默认 10 秒）后重连补发仍然安全；
	 * 有效期见 {@link FrameAckCache#TTL_MS}。
	 * </p>
	 */
	private final FrameAckCache frameAcks = new FrameAckCache();
	/** 绘画师图片存储，使用DelegatingStorage（本地+TOS）持久化存储 */
	protected ObjectStorageProvider painterStorage;
	/** MCP 生成内容统一使用的本地存储（save/mcp_files），图片、语音等都放在这里 */
	protected ObjectStorageProvider mcpStorage;

	// ==================== 绘画会话共享工具 ====================
	// 这些工具只依赖服务级配置（图片存储、Lora、角色提示词），与具体会话无关，
	// 因此在服务启动时创建一次，所有绘画会话复用同一批定义，不再每个会话重复创建。

	/** 图片识别工具（查看图片），所有绘画会话共享 */
	private ToolData painterImageRecognitionTool;
	/** 绘画会话的发送图片工具，所有绘画会话共享 */
	private ToolData painterSendImageTool;
	/**
	 * 绘画页的 Qwen 文生图工具（{@code qwen_gen_image}，同步）。
	 * <p>
	 * 走本地模型通道的 {@code qwen} 客户端，生成结果写入 {@link #painterStorage}，图片 id 可直接
	 * 用作 SDXL 图生图/分区出图的参考图。与 SDXL 图片工具共享每轮最多 5 次图片生成额度。
	 * </p>
	 */
	private ToolData painterQwenTextToImageTool;
	/** 绘画页专用的同步 GPT 工具，使用绘画存储，独立于外部 MCP 服务开关。 */
	private GptImageMcp painterGptImage;
	/** 与生图工具共用同一次加载的配置，提示词中只保留名称。 */
	private String gptPainterReferencePrompt = "";
	/**
	 * 按用户缓存的 SDXL 图片生成工具集（文生图/图生图/分区/反推）。
	 * <p>
	 * 工具与用户的本地模型绑定：用户通过 {@code /painter-local} 页面接入自己的 SD WebUI 后，
	 * 该用户的本地版绘画会话优先使用用户自己的模型，未接入或离线时回退到服务器共享模型。
	 * 同一用户的多个会话共用同一份工具定义，因此模型切换对已打开的会话同样立即生效。
	 * </p>
	 */
	private final Map<String, SDXLMcp> painterImageGenerators = new ConcurrentHashMap<>();
	/**
	 * 按用户缓存的 MCP 版 SDXL 图片工具集。
	 * <p>
	 * 与绘画会话使用同一套模型选择与参数，但生成结果统一写入 {@link #mcpStorage}，
	 * 并且结果里放对象存储 id，由 MCP 服务端转换成统一的媒体访问入口。
	 * </p>
	 */
	private final Map<String, SDXLMcp> mcpImageGenerators = new ConcurrentHashMap<>();
	/** 角色提示词搜索工具，服务未配置角色列表时为 null */
	private ToolData painterSearchCharacterTool;
	/** 网页抓取工具，所有绘画会话共享 */
	private ToolData painterWebViewTool;
	/** 萌娘百科搜索工具，所有绘画会话共享 */
	private ToolData painterMoegirlSearchTool;
	/** DeepSeek 网页搜索工具，未配置 deepseektoken 时为 null */
	private ToolData painterWebSearchTool;
	/**
	 * 绘画会话的本地 H3 直连生成工具（{@code h3_gen_video} / {@code h3_gen_anim}）。
	 * <p>
	 * 两件工具共用同一轮视频额度：绘画页每轮最多生成 1 段 H3 视频。
	 * 两件工具都是同步工具，视频生成完成后在工具结果里把视频 id 返回给模型；
	 * 视频本身不自动附加到回复，仍保存在 {@link #painterStorage}，可按 id 通过
	 * {@code /painter/video} 取用，或调用 {@code send_video} 显式发送。
	 * </p>
	 */
	private List<ToolData> painterH3VideoGeneratorTools = Collections.emptyList();
	/** 绘画页 H3 视频工具的同步说明：结果只给视频 id，需要展示时再调用 send_video。 */
	private static final String PAINTER_SYNC_VIDEO_NOTE = "本工具在绘画页同步执行：等待视频生成/配音完成后只返回视频 id，"
			+ "不会自动把视频文件附加到回复里；如果要让用户直接看到视频，请把该 id 传给 send_video；"
			+ "否则请在最终回复中把视频 id 告诉用户。";
	/**
	 * 绘画会话的发送视频工具：把已生成/上传的视频作为附件写回当前回复。
	 * <p>
	 * H3 生成工具只返回视频 id，不自动附加视频；模型需要展示视频时显式调用本工具。
	 * </p>
	 */
	private ToolData painterSendVideoTool;
	/**
	 * 绘画会话的即梦视频工具（云端 Seedance）。
	 * <p>
	 * 只有 {@code config/image-generation.json} 配置了视频 {@code apiKey} 时才创建；
	 * 生成结果是远端视频地址，前端可以直接播放。
	 * 未配置时保持 null，不注册该工具，避免模型调用一个必然失败的工具。
	 * </p>
	 */
	private ToolData painterJimengVideoTool;

	/** 可用的AI应用映射，键为应用ID（如"wuxia"），值为对应的AI应用实例 */
	private Map<String, ApplicationAttributes> apps = new HashMap<>();

	public Map<String,NameTranslator> modelTranslations=new HashMap<>();
	
	String defaultRule="";

	/** 服务数据根目录 */
	File parent;

	/** 对话数据保存目录（存放每个对话的JSON文件） */
	File saveData;

	/** 静态资源文件服务（用于提供图片、CSS等） */
	private FilePageService resource;

	/** 语音资源文件服务（用于提供音频文件） */
	private FilePageService voice;

	/** MCP 服务端端点（挂在 /aichat/mcp 上），初始化失败时为 null */
	private McpServerEndpoint mcpEndpoint;
	/** MCP 客户端管理器（读取 save/mcp-client.json），未启用时为 null */
	private McpClientManager mcpClients;
	/** MCP 访问令牌与计费存储 */
	private McpAccessTokenStore mcpTokenStore;
	/** OpenAI 兼容 TTS 接口套件（挂在 /aichat/tts 上，令牌延迟取自 mcpTokenStore） */
	private final TtsApiEndpoint ttsApi = new TtsApiEndpoint(() -> mcpTokenStore);
	// 默认每个用户每天的免费token额度
	private static final int DEFAULT_FREE_DAILY_LIMIT = 400_000;
	/** 每日签到一次可获得的补充额度（token） */
	public static final int DAILY_CHECKIN_REWARD = 50_000;
	/** 新用户首次获取今日配额时赠送的补充额度（token），赠送不做任何提示 */
	public static final int NEW_USER_GIFT = 100_000;
	/** 配额增加来源：系统充值 */
	public static final String INCREASE_SOURCE_RECHARGE = "充值";
	/** 配额增加来源：每日签到获取 */
	public static final String INCREASE_SOURCE_CHECKIN = "签到获取";
	/** 配额增加来源：兑换码获取 */
	public static final String INCREASE_SOURCE_CDK = "兑换码获取";
	/** 配额增加来源：新用户赠送 */
	public static final String INCREASE_SOURCE_NEW_USER = "新用户赠送";

	// ==================== DeepSeek 开放平台充值 ====================

	/**
	 * 充值金额与补充配额的换算比例：1 元 = 500000 token。
	 * <p>
	 * 与 {@code UsageTracker.calculatePrice()} 中"每百万 token 2 元"的现有换算比保持一致：
	 * 充值金额（元）× {@code TOKENS_PER_YUAN} 即为到账的补充配额。
	 * </p>
	 */
	public static final int TOKENS_PER_YUAN = 500_000;
	/** 单次充值的最小金额（元） */
	public static final BigDecimal MIN_RECHARGE_AMOUNT = new BigDecimal("0.01");
	/** 单次充值上限的默认值（元），可在配置中修改 */
	public static final BigDecimal DEFAULT_MAX_RECHARGE_AMOUNT = new BigDecimal("50");
	/**
	 * 补充配额总量上限的默认值（token），可在配置中修改。
	 * <p>
	 * 默认 2500 万 token（按现有 1 元 = 500000 token 的换算比相当于 50 元）。
	 * 达到该值（或本次充值会让余额超过该值）时禁止继续充值；已支付的订单仍正常到账。
	 * </p>
	 */
	public static final int DEFAULT_MAX_PAID_BALANCE = 25_000_000;

	/** 充值订单状态：已创建（等待支付） */
	private static final String PAYMENT_STATUS_CREATED = "CREATED";
	/** 充值订单状态：支付成功 */
	private static final String PAYMENT_STATUS_SUCCESS = "SUCCESS";
	/** 充值订单状态：支付失败 */
	private static final String PAYMENT_STATUS_FAILED = "FAILED";

	/** DeepSeek 开放平台创建支付链接接口 */
	private static final String DEEPSEEK_PAYMENT_CREATE_URL = "https://platform.deepseek.com/api/v1/payments";
	/** DeepSeek 开放平台查询全部支付订单（发票）接口 */
	private static final String DEEPSEEK_INVOICE_URL = "https://platform.deepseek.com/auth-api/v0/users/get_all_invoice";
	/** 充值主支付方式：固定为云闪付，微信/支付宝通过 {@code fallback_method_type} 切换 */
	private static final String PAYMENT_PRIMARY_METHOD = "CMB_UNIONPAY";
	/** 支付方式 ID：支付宝（沿用原有默认值） */
	public static final String PAYMENT_METHOD_ALIPAY = "ALIPAY";
	/** 支付方式 ID：微信支付（替换原来的 ALIPAY 位置，即 {@code fallback_method_type}） */
	public static final String PAYMENT_METHOD_WECHAT = "WECHAT";
	/**
	 * 未配置 shumei_device_id 时使用的默认设备指纹。
	 * <p>
	 * 该值可以在 {@code config/deepseek-payment.json} 中覆盖，见 {@link ConfigPaths#deepseekPayment(File)}。
	 * </p>
	 */
	private static final String DEFAULT_SHUMEI_DEVICE_ID = "BAgl4gambcpToWwN1UPWKeJtQ8PkFVdBFAetr6DQr7NjLv1LitQigWskKS5dHXe2N+f25GwIDb+kgwH5Xgvtp6g==";
	/** 后台检查未支付订单的基础间隔（毫秒），实际间隔为 5 秒 + 0~5 秒随机 */
	private static final long PAYMENT_POLL_BASE_INTERVAL_MS = 5000;
	/** 前端状态查询触发远端检查的最小间隔，避免前端轮询把请求全部打到 DeepSeek */
	private static final long PAYMENT_STATUS_REFRESH_INTERVAL_MS = 4000;

	/** 充值配置中的 Cookie（访问 DeepSeek 开放平台时使用），为空表示未配置 */
	private volatile String paymentCookie = "";
	/** 充值配置中的数美设备指纹 */
	private volatile String paymentShumeiDeviceId = DEFAULT_SHUMEI_DEVICE_ID;
	/** 充值配置中的 Authorization 头（形如 {@code Bearer xxx}），为空表示不发送 */
	private volatile String paymentAuthorization = "";
	/** 单次充值上限（元），由 {@link #loadPaymentConfig(File)} 读取，默认 {@link #DEFAULT_MAX_RECHARGE_AMOUNT} */
	private volatile BigDecimal maxRechargeAmount = DEFAULT_MAX_RECHARGE_AMOUNT;
	/** 补充配额总量上限（token），由 {@link #loadPaymentConfig(File)} 读取，默认 {@link #DEFAULT_MAX_PAID_BALANCE} */
	private volatile int maxPaidBalance = DEFAULT_MAX_PAID_BALANCE;
	/** 充值相关数据库/网络操作的串行锁，保证同一用户不会并发创建同金额订单 */
	private final Object paymentLock = new Object();
	/** 每个用户最近一次远端订单检查时间，用于限制状态查询触发远端请求的频率 */
	private final Map<String, Long> paymentRefreshedAt = new ConcurrentHashMap<>();
	/** 后台检查未支付订单的线程 */
	private Thread paymentPoller;
	/** 后台检查线程是否继续运行 */
	private volatile boolean paymentPollerRunning = true;

	public void initModelNames() {
		modelTranslations.put("deepseek",new NameTranslator().add("deepseek", "Deepseek")
				.add("pro", "专家").add("flash", "对话")
				.add("reasoning", "推理型").add("non-reasoning", "非推理型")
				);
		modelTranslations.put("openrouter",new NameTranslator().add("openrouter", "OpenRouter")
				.add("flash", "DeepSeek V4.1 Flash").add("pro", "DeepSeek V4 Pro")
				.add("default", "可信低价").add("flex", "全网最低"));
		modelTranslations.put("grok",new NameTranslator().add("grok", "Grok")
				.add("reasoning", "推理型").add("non-reasoning", "非推理型")
				);
		modelTranslations.put("silicon",new NameTranslator().add("silicon", "硅基流动")
			.add("deepseek3", "Deepseek V3")
			.add("deepseek3.2", "Deepseek V3.2").add("reasoning", "推理型").add("non-reasoning", "非推理型")
			);
		modelTranslations.put("volces",new NameTranslator().add("volces", "火山").add("seed2.0", "豆包Seed2.0")
				.add("reasoning", "推理型").add("non-reasoning", "对话型")
				.add("pro", "专业").add("lite", "普通").add("code", "代码").add("mini", "轻量")
				.add("ds4.1flash", "DeepSeek V4.1 Flash")
				.add("ds4.1flash-economy", "DeepSeek V4.1 Flash 经济版")
				.add("ds4pro", "DeepSeek V4 Pro")
				.add("none-strength", "（最简推理）").add("weak-strength", "（轻度推理）").add("medium-strength", "（中度推理）").add("strong-strength", "（重度推理）")
				);
	}
	public final Map<String, LoraConfigurations> lora = new LinkedHashMap<>();
	public final List<String> chara;
	public final String urlbase;
	/**
	 * 构造AI对话服务，初始化数据库连接、文件目录和AI应用。
	 *
	 * @param path 服务数据根目录
	 * @throws SQLException           如果数据库初始化失败
	 * @throws ClassNotFoundException 如果找不到SQLite JDBC驱动
	 * @throws IOException 
	 */
	public AIChatService(String urlbase,File path) throws SQLException, ClassNotFoundException, IOException {
		try {
			Class.forName("org.sqlite.JDBC");
		} catch (ClassNotFoundException e) {
			logger.severe("SQLITE链接失败！");
			throw e;
		}
		this.urlbase=urlbase;
		initModelNames();
		// 全局短 id 索引（save/object_ids.db）：只服务 LLM 与 URL 边界，必须早于对象存储初始化
		ShortIdIndex.init(new File(path, "object_ids.db"));
		defaultRule=FileUtil.readString(new File(path,"apps/custom/prompt.txt"));
		
		File lfn=ConfigPaths.sdxlLoras(path);
		if(lfn.exists()) {
			JsonObject refimg=JsonParser.parseString(FileUtil.readString(lfn)).getAsJsonObject();
			for(String key:refimg.keySet()) {
				JsonObject jo=refimg.get(key).getAsJsonObject();
				lora.put(key, new LoraConfigurations(jo.get("key").getAsString(),jo.get("weight").getAsFloat()));
			}
		}
		chara=SDXLMcp.readLinesFromFile(ConfigPaths.sdxlCharacterTags(path));
		logger.info("正在链接SQLITE信息数据库...");
		try {
			database = DriverManager.getConnection("jdbc:sqlite:" + new File(path, "messages.db"));
			try (Statement stmt = database.createStatement()) {

				/** 创建对话记录表的SQL语句（price 直接并入主表，status 为存档状态） */
				String createMsg = "CREATE TABLE IF NOT EXISTS chats (" +
					"uid	 TEXT(40)   NOT NULL, " + // 用户ID
					"brief TEXT, " + // 对话简述（对话名称）
					"app TEXT NOT NULL, " + // 智能体名称
					"chatid TEXT NOT NULL, " + // 对话ID
					"time	BIGINT(64), " + // 时间戳（毫秒）
					"price TEXT DEFAULT '0.00', " + // 累计消耗（原 price 表字段）
					"status TEXT DEFAULT '" + STATUS_NORMAL + "', " + // 存档状态：normal/archived/removed
					"name_fixed INTEGER DEFAULT 0, " + // 名称是否被用户手动重命名（1 表示不再由AI自动改写）
					"attribute TEXT DEFAULT ''" + // 历史遗留附加信息（已由 status 取代，仅保留兼容）
					");";

				/** 创建权限表的SQL语句 */
				String createPerm = "CREATE TABLE IF NOT EXISTS permission (" +
					"uid	 TEXT(40)   NOT NULL, " + // 用户ID
					"app TEXT NOT NULL, " + // 智能体
					"state TEXT NOT NULL" + // 许可状态（如'1'表示允许）
					");";

				/** 创建备注/选中表的SQL语句（存档状态中的"当前存档"与备注仍保存在此表） */
				String createRemark = "CREATE TABLE IF NOT EXISTS chatdata (" +
					"chatid TEXT PRIMARY KEY, " +		   // 对话ID
					"remark TEXT, " +					   // 备注字符串
					"selected TEXT " +					   // 是否选中字符串
					");";
				String createPaidBalanceTable = "CREATE TABLE IF NOT EXISTS user_paid_balance ("
					+ "user_id TEXT PRIMARY KEY,"
					+ "balance INTEGER NOT NULL DEFAULT 0)";
				String createDailyUsageTable = "CREATE TABLE IF NOT EXISTS daily_usage ("
					+ "user_id TEXT,"
					+ "date TEXT,"
					+ "free_used INTEGER NOT NULL DEFAULT 0,"
					+ "paid_used INTEGER NOT NULL DEFAULT 0,"
					+ "PRIMARY KEY (user_id, date))";
				String createFreeLimitOverrideTable = "CREATE TABLE IF NOT EXISTS user_free_limit_override ("
					+ "user_id TEXT PRIMARY KEY,"
					+ "free_limit INTEGER NOT NULL)";
		        String createCDKTable = "CREATE TABLE IF NOT EXISTS cdk ("
		        		+ "code TEXT PRIMARY KEY,"
		        		+ "cost INTEGER NOT NULL,"
		        		+ "remaining_uses INTEGER NOT NULL,"
		        		+ "created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)";

		        String createLogTable = "CREATE TABLE IF NOT EXISTS redemption_log ("
		        		+ "id INTEGER PRIMARY KEY AUTOINCREMENT,"
		        		+ "cdk_code TEXT NOT NULL,"
		        		+ "user_id TEXT NOT NULL,"
		        		+ "cost INTEGER NOT NULL,"
		        		+ "redeemed_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,"
		        		+ "UNIQUE(cdk_code, user_id))";

		        /** 每日签到记录表：主键保证同一用户同一天只能签到一次 */
		        String createCheckinTable = "CREATE TABLE IF NOT EXISTS daily_checkin ("
		        		+ "user_id TEXT NOT NULL,"
		        		+ "date TEXT NOT NULL,"
		        		+ "amount INTEGER NOT NULL DEFAULT 0,"
		        		+ "checked_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,"
		        		+ "PRIMARY KEY (user_id, date))";

		        /** 补充配额消费明细表：记录使用量类型、日期（到天）、聊天ID、用户ID与消耗量 */
		        String createPaidUsageTable = "CREATE TABLE IF NOT EXISTS paid_usage_record ("
		        		+ "id INTEGER PRIMARY KEY AUTOINCREMENT,"
		        		+ "user_id TEXT NOT NULL,"
		        		+ "chat_id TEXT,"
		        		+ "usage_type TEXT NOT NULL DEFAULT '其他',"
		        		+ "date TEXT NOT NULL,"
		        		+ "tokens INTEGER NOT NULL DEFAULT 0,"
		        		+ "created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)";
		        /** 按用户+日期查询的索引 */
		        String createPaidUsageIndex = "CREATE INDEX IF NOT EXISTS idx_paid_usage_user_date"
		        		+ " ON paid_usage_record(user_id, date)";

		        /**
		         * 免费体验（freeNow）用量表：应用配置 freeNow 时完全不扣额度，但真实产生了模型成本，
		         * 因此单独记账，只用于管理页的“总用量/总成本”统计，不参与免费额度或补充配额的扣减。
		         */
		        String createFreeNowUsageTable = "CREATE TABLE IF NOT EXISTS free_now_usage_record ("
		        		+ "id INTEGER PRIMARY KEY AUTOINCREMENT,"
		        		+ "user_id TEXT NOT NULL,"
		        		+ "chat_id TEXT,"
		        		+ "usage_type TEXT NOT NULL DEFAULT '其他',"
		        		+ "date TEXT NOT NULL,"
		        		+ "tokens INTEGER NOT NULL DEFAULT 0,"
		        		+ "created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)";
		        /** 免费体验用量按用户+日期查询的索引 */
		        String createFreeNowUsageIndex = "CREATE INDEX IF NOT EXISTS idx_free_now_usage_user_date"
		        		+ " ON free_now_usage_record(user_id, date)";

		        /** 配额增加记录表：记录补充配额的每一次增加及其来源（充值/签到获取/兑换码获取/新用户赠送） */
		        String createQuotaIncreaseTable = "CREATE TABLE IF NOT EXISTS quota_increase_record ("
		        		+ "id INTEGER PRIMARY KEY AUTOINCREMENT,"
		        		+ "user_id TEXT NOT NULL,"
		        		+ "source TEXT NOT NULL,"
		        		+ "amount INTEGER NOT NULL DEFAULT 0,"
		        		+ "detail TEXT,"
		        		+ "date TEXT NOT NULL,"
		        		+ "created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)";
		        /** 配额增加记录按用户+日期查询的索引 */
		        String createQuotaIncreaseIndex = "CREATE INDEX IF NOT EXISTS idx_quota_increase_user_date"
		        		+ " ON quota_increase_record(user_id, date)";
		        /** 充值订单表：保存本地订单号、DeepSeek 支付订单号、支付链接与到账状态 */
		        String createPaymentOrderTable = "CREATE TABLE IF NOT EXISTS payment_order ("
		        		+ "order_id TEXT PRIMARY KEY,"
		        		+ "user_id TEXT NOT NULL,"
		        		+ "amount TEXT NOT NULL,"
		        		+ "currency TEXT NOT NULL DEFAULT 'CNY',"
		        		+ "payment_order_id TEXT,"
		        		+ "url TEXT,"
		        		+ "status TEXT NOT NULL DEFAULT '" + PAYMENT_STATUS_CREATED + "',"
		        		+ "tokens INTEGER NOT NULL DEFAULT 0,"
		        		+ "credited INTEGER NOT NULL DEFAULT 0,"
		        		+ "created_at TEXT NOT NULL,"
		        		+ "updated_at TEXT NOT NULL,"
		        		+ "paid_at TEXT)";
		        /** 按用户+金额+状态查询未支付订单的索引（重复发起同金额充值时复用旧链接） */
		        String createPaymentOrderUserIndex = "CREATE INDEX IF NOT EXISTS idx_payment_order_user_amount"
		        		+ " ON payment_order(user_id, amount, status)";
		        /** 按状态扫描未支付订单的索引（后台轮询使用） */
		        String createPaymentOrderStatusIndex = "CREATE INDEX IF NOT EXISTS idx_payment_order_status"
		        		+ " ON payment_order(status)";
		        /** 按 DeepSeek 支付订单号查询的索引 */
		        String createPaymentOrderPidIndex = "CREATE INDEX IF NOT EXISTS idx_payment_order_pid"
		        		+ " ON payment_order(payment_order_id)";
		        /** GPT 图像生成记录：只保存页面生成的结果与用户参数，不保存接口来源 */
		        String createGptImageRecordTable = "CREATE TABLE IF NOT EXISTS gpt_image_record ("
		        		+ "id INTEGER PRIMARY KEY AUTOINCREMENT,"
		        		+ "user_id TEXT NOT NULL,"
		        		+ "prompt TEXT,"
		        		+ "images TEXT,"
		        		+ "charged INTEGER NOT NULL DEFAULT 0,"
		        		+ "options TEXT,"
		        		+ "status TEXT NOT NULL DEFAULT 'pending',"
		        		+ "error TEXT,"
		        		+ "created_at INTEGER NOT NULL,"
		        		+ "updated_at INTEGER)";
		        String createGptImageRecordIndex = "CREATE INDEX IF NOT EXISTS idx_gpt_image_record_user_time"
		        		+ " ON gpt_image_record(user_id, created_at DESC)";
				stmt.execute(createMsg);
				stmt.execute(createPerm);
				stmt.execute(createRemark);
				stmt.execute(createPaidBalanceTable);
				stmt.execute(createDailyUsageTable);
				stmt.execute(createFreeLimitOverrideTable);
				stmt.execute(createCDKTable);
				stmt.execute(createLogTable);
				stmt.execute(createCheckinTable);
				stmt.execute(createPaidUsageTable);
				stmt.execute(createPaidUsageIndex);
				stmt.execute(createFreeNowUsageTable);
				stmt.execute(createFreeNowUsageIndex);
				stmt.execute(createQuotaIncreaseTable);
				stmt.execute(createQuotaIncreaseIndex);
				stmt.execute(createPaymentOrderTable);
				stmt.execute(createPaymentOrderUserIndex);
				stmt.execute(createPaymentOrderStatusIndex);
				stmt.execute(createPaymentOrderPidIndex);
				stmt.execute(createGptImageRecordTable);
				stmt.execute(createGptImageRecordIndex);
				ensureGptImageRecordColumns();
			}
			migrateChatsSchema();
			worldSaveCache = new WorldSaveCache(database);
		} catch (SQLException e) {
			logger.severe("信息数据库初始化失败！");
			throw e;
		}
		LLMConnector.initDefault();
		VoiceModelHandler.init(path);
		parent = path;
		saveData = new File(path, "saveData");
		saveData.mkdirs();
		resource = new FilePageService(new File(parent, "resource"));
		voice = new FilePageService(new File(parent, "voice"));
		try {
			File tosConfigFile = ConfigPaths.objectStorage(parent);
			if (tosConfigFile.exists()) {
				JsonObject tosCfg = JsonParser.parseString(FileUtil.readString(tosConfigFile)).getAsJsonObject();
				painterStorage = Base64IdStorage
						.wrap(new DelegatingStorage(new File(parent, "painter_images"), new TOStorage(tosCfg)));
				logger.info("绘画图片存储: 本地+TOS");
			} else {
				painterStorage = Base64IdStorage.wrap(new LocalStorage(new File(parent, "painter_images")));
				logger.info("绘画图片存储: 仅本地");
			}
		} catch (Exception e) {
			painterStorage = Base64IdStorage.wrap(new LocalStorage(new File(parent, "painter_images")));
			logger.info("绘画图片存储: 仅本地 (TOS初始化失败)");
		}
		// MCP 生成的所有内容（图片、语音等）只使用本地存储，统一通过 /aichat/mcp/media 访问
		// 存储层 id 默认是完整 Base64（程序内部流转用）；磁盘键是内容哈希；
		// 短 id 只在 LLM/URL 边界由链接构造器生成
		mcpStorage = Base64IdStorage.wrap(new LocalStorage(new File(parent, "mcp_files")));
		logger.info("MCP 内容存储: 仅本地（save/mcp_files）");
		initPainterTools();
		// MCP 服务端（把本地 ToolData 暴露给外部）与客户端（把外部 ToolData 接入本地）初始化。
		// 放在绘画存储与 SDXL 工具初始化之后，MCP 服务端可以直接暴露按用户创建的 SDXL 图片工具。
		initMcp(path);
		reload();
		// 未支付充值订单的后台检查线程：启动后按 5 秒 + 0~5 秒随机间隔检查支付状态。
		startPaymentPoller();
	}

	/**
	 * 创建绘画会话使用的共享工具。
	 * <p>
	 * 工具定义只依赖服务级配置（图片存储、Lora、角色提示词），不携带任何会话状态，
	 * 因此在服务启动时创建一次即可，所有绘画会话复用同一批 {@link ToolData}，
	 * 避免每个会话都重新构建工具、参数表与显示转换器。
	 * </p>
	 */
	private void initPainterTools() {
		painterImageRecognitionTool = MultiModalMcp.createImageRecognition(painterStorage);
		painterSendImageTool = MediaOutputMcp.createSendImage(painterStorage);
		// Qwen 文生图与 SDXL 共用同一套图片存储，生成结果可直接作为后续图生图的参考图
		painterQwenTextToImageTool = asPainterImageTool(
				QwenLocalModelMcp.createTextToImageTool(painterStorage));
		try {
			GptImageGenerator generator = new GptImageGenerator();
			if (generator.isConfigured()) {
				Map<String, String> references = loadPainterReferenceImages();
				painterGptImage = GptImageMcp.createPainter(generator, painterStorage, references);
				if (!references.isEmpty())
					gptPainterReferencePrompt = "\n\n【内置参考图清单】\n" + String.join("\n", references.keySet());
			}
		} catch (IllegalArgumentException ex) {
			logger.warning("GPT 绘画配置无效：" + ex.getMessage());
		}
		// SDXL 图片工具按用户创建（见 painterImageGeneratorFor），这里不再创建全局实例：
		// 图片 id 直接通过 /painter/image 取图，与具体会话无关，URL 构造器在各用户的工具里共用
		painterSearchCharacterTool = chara == null ? null : SDXLMcp.createSearchCharacter(chara);
		painterWebViewTool = FetchMcp.createWebView(painterStorage);
		painterMoegirlSearchTool = FetchMcp.createMoegirlSearch(painterStorage);
		painterWebSearchTool = DeepseekSearchMcp.createWebSearch();
		// 视频：本地 H3 走本地模型通道，不需要云端凭据；即梦需要配置视频 apiKey
		painterH3VideoGeneratorTools = createPainterH3VideoGeneratorTools();
		painterJimengVideoTool = createPainterJimengVideoTool();
		// 发送视频：把已生成/上传的视频 id 作为附件写回当前回复
		painterSendVideoTool = MediaOutputMcp.createSendVideo(painterStorage);
	}

	/**
	 * 创建绘画会话的本地 H3 视频工具（{@code h3_gen_video} / {@code h3_gen_anim} / {@code video_foley}，同步版）。
	 * <p>
	 * 这两件工具把提示词、参考图/视频、画面比例和时长直接交给本地模型通道，适合模型已经
	 * 确定参数的场合。生成会同步等待完成，工具结果只把视频 id 返回给模型；视频不自动附加到
	 * 回复，两件工具共用“每轮最多 1 次”的视频额度，额度在
	 * {@link #registerPainterTools(AISession)} 里统一绑定。需要展示视频时由模型再调用
	 * {@code send_video}。
	 * </p>
	 *
	 * @return 直连生成工具列表，永不为 null
	 */
	private List<ToolData> createPainterH3VideoGeneratorTools() {
		List<ToolData> tools = new ArrayList<>();
		ToolData h3 = H3VideoMcp.createGenerateTool(painterStorage, false, H3VideoMcp.Mode.H3);
		if (h3 != null) {
			tools.add(asPainterSyncVideoTool(h3, h3.description + " " + PAINTER_SYNC_VIDEO_NOTE));
		}
		ToolData anim = H3VideoMcp.createGenerateTool(painterStorage, false, H3VideoMcp.Mode.NVFP4);
		if (anim != null) {
			tools.add(asPainterSyncVideoTool(anim, anim.description + " " + PAINTER_SYNC_VIDEO_NOTE));
		}
		// 视频配音（Foley）：给已有视频换音效，同样只返回视频 id，由 send_video 决定是否展示
		ToolData foley = H3VideoMcp.createFoleyTool(painterStorage, false);
		if (foley != null) {
			tools.add(asPainterSyncVideoTool(foley, foley.description + " " + PAINTER_SYNC_VIDEO_NOTE));
		}
		return Collections.unmodifiableList(tools);
	}

	/**
	 * 把 H3 视频工具改造成绘画页使用的同步版本：强制同步执行，并且只把视频 id 文本返回给模型。
	 * <p>
	 * 原始 H3 直连工具会在结果附件里带 {@link VideoContent}，同步工具一旦保留附件，会话就会把视频
	 * 直接写进本轮助手回复。绘画页改为“生成只返回视频 id”，因此这里去掉附件，并把结果文本裁剪成
	 * 文本（缺少 id 时从附件里补上）。需要展示视频时由模型调用 {@code send_video}。
	 * </p>
	 *
	 * @param source      原始工具
	 * @param description 绘画页展示的工具说明，可为 null（回退到原始说明）
	 * @return 同步、无附件的工具；source 为 null 时返回 null
	 */
	private static ToolData asPainterSyncVideoTool(ToolData source, String description) {
		if (source == null) {
			return null;
		}
		ToolData.Builder builder = new ToolData.Builder(source.name,
				description == null ? source.description : description)
						.sync()
						.presenter(source.presenter)
						.maxCalls(source.maxCalls)
						.sessionOnly(source.sessionOnly)
						.orderSensitive(source.orderSensitive);
		for (Map.Entry<String, String> param : source.params.entrySet()) {
			if (source.isOptionalParam(param.getKey())) {
				builder.putOptionalParam(param.getKey(), param.getValue(), source.getParamLabel(param.getKey()));
			} else {
				builder.putParam(param.getKey(), param.getValue(), source.getParamLabel(param.getKey()));
			}
		}
		return builder.tool((data, output, context) -> {
			CompletableFuture<ToolResult> future = source.tool.run(data, output, context);
			return future == null ? CompletableFuture.completedFuture(null)
					: future.thenApply(AIChatService::toVideoIdOnlyResult);
		}).build();
	}

	/**
	 * 给绘画页的图片生成工具补一句发送约定。
	 * <p>
	 * Qwen 文生图工具原本面向子 agent（只返回图片 id 供后续生成参考），描述里没有
	 * “生成后发给用户”；绘画页的图片同样只存在于工具结果里，需要模型再调用
	 * {@code send_image} 才会出现在回复中，因此注册前补上这句说明。
	 * </p>
	 *
	 * @param source 原始工具，可为 null
	 * @return 带绘画页发送说明的工具；source 为 null 时返回 null
	 */
	private static ToolData asPainterImageTool(ToolData source) {
		if (source == null) {
			return null;
		}
		ToolData.Builder builder = new ToolData.Builder(source.name,
				source.description + " 生成后请调用 send_image 把图片发给用户；返回的图片 id 也可以"
						+ "作为图生图/分区出图的参考图。")
				.sync()
				.presenter(source.presenter)
				.maxCalls(source.maxCalls)
				.sessionOnly(source.sessionOnly)
				.orderSensitive(source.orderSensitive);
		for (Map.Entry<String, String> param : source.params.entrySet()) {
			if (source.isOptionalParam(param.getKey())) {
				builder.putOptionalParam(param.getKey(), param.getValue(), source.getParamLabel(param.getKey()));
			} else {
				builder.putParam(param.getKey(), param.getValue(), source.getParamLabel(param.getKey()));
			}
		}
		return builder.tool(source.tool).build();
	}

	/**
	 * 把视频工具结果压缩成“给模型看的视频 id 文本”：去掉给用户的视频附件，保留成功/失败状态。
	 * <p>
	 * H3 工具的结果文本本来就带“视频id为：...”，这里只在文本缺少 id 时从附件补一句，
	 * 保证模型一定拿得到视频 id；视频文件本身仍留在对象存储里，按 id 取用。
	 * </p>
	 *
	 * @param result 原始工具结果，可为 null
	 * @return 只含文本、无附件的工具结果
	 */
	private static ToolResult toVideoIdOnlyResult(ToolResult result) {
		if (result == null) {
			return null;
		}
		String text = result.getText();
		String videoId = lastVideoId(result);
		// 文本是给模型看的（LLM 边界）→ 用短 id；附件/历史里的仍是完整 id
		if (videoId != null && (text == null || text.isEmpty() || !text.contains(ObjectId.shortId(videoId)))) {
			text = text == null || text.isEmpty() ? "视频生成成功，视频id为：" + ObjectId.shortId(videoId) + "。"
					: text + "\n视频id为：" + ObjectId.shortId(videoId) + "。";
		}
		return ToolResult.text(text).withSuccess(result.isSuccess());
	}

	/** 从工具结果的内容与附件中取最后一个视频 id；没有时返回 null。 */
	private static String lastVideoId(ToolResult result) {
		String videoId = null;
		for (MessageContent attachment : result.getAttachments()) {
			if (attachment instanceof VideoContent) {
				videoId = ((VideoContent) attachment).getVideoUrl();
			}
		}
		if (videoId != null) {
			return videoId;
		}
		for (MessageContent content : result.getContent()) {
			if (content instanceof VideoContent) {
				videoId = ((VideoContent) content).getVideoUrl();
			}
		}
		return videoId;
	}

	/**
	 * 创建绘画会话的即梦视频工具（火山方舟 Seedance）。
	 * <p>
	 * 凭据与图片共用 {@code config/image-generation.json}，其中视频需要 {@code apiKey}；
	 * 没有 apiKey 时不创建工具（该工具调用必然失败），图片工具不受影响。
	 * 视频脚本提示词取 {@code config/jimeng-video.txt}，缺失时工具内部退回内置提示词。
	 * </p>
	 *
	 * @return 视频工具，未配置或创建失败时为 null
	 */
	private ToolData createPainterJimengVideoTool() {
		try {
			File configFile = ConfigPaths.imageGeneration(parent);
			if (!configFile.isFile()) {
				return null;
			}
			JsonObject config = JsonParser.parseString(FileUtil.readString(configFile)).getAsJsonObject();
			if (JsonConfig.getTrimmed(config, "apiKey").isEmpty()) {
				logger.info("未配置火山方舟 apiKey，绘画页不注册即梦视频工具");
				return null;
			}
			File promptFile = ConfigPaths.jimengVideo(parent);
			String prompt = promptFile.isFile() ? FileUtil.readString(promptFile) : "";
			return SeedreamMcp.createVideo(config, loadPainterReferenceImages(), painterStorage, prompt);
		} catch (Throwable ex) {
			logger.printStackTrace(ex);
			logger.warning("绘画视频工具（即梦）初始化失败：" + ex.getMessage());
			return null;
		}
	}

	/**
	 * 读取 GPT 绘画与即梦视频共用的内置参考图（{@code config/sdxl/reference-images.json}）。
	 * <p>
	 * 与群聊侧使用同一份配置：键是参考图名称，值是可直接访问的图片地址。
	 * 文件缺失或格式错误时返回空表。
	 * </p>
	 *
	 * @return 参考图名称到地址的映射，永不为 null
	 */
	private Map<String, String> loadPainterReferenceImages() {
		Map<String, String> references = new LinkedHashMap<>();
		File file = ConfigPaths.sdxlReferenceImages(parent);
		if (!file.isFile()) {
			return references;
		}
		try {
			JsonObject config = JsonParser.parseString(FileUtil.readString(file)).getAsJsonObject();
			for (String name : config.keySet()) {
				JsonElement value = config.get(name);
				if (value != null && value.isJsonPrimitive()) {
					references.put(name, value.getAsString());
				}
			}
		} catch (Throwable ex) {
			logger.printStackTrace(ex);
			logger.warning("参考图配置读取失败：" + ex.getMessage());
		}
		return references;
	}

	/**
	 * 取指定用户的 SDXL 图片工具集（不存在时创建并缓存）。
	 * <p>
	 * 工具只依赖服务级配置与用户标识，因此每个用户创建一次即可，该用户的所有绘画会话复用同一份定义。
	 * 工具内部的本地模型调用会在每次执行时按用户选择连接，用户的本地模型上线或离线都会立即生效。
	 * </p>
	 *
	 * @param uid 用户标识，可为 null 或空（使用共享本地模型池）
	 * @return 该用户的 SDXL 图片工具集
	 */
	private SDXLMcp painterImageGeneratorFor(String uid) {
		String key = uid == null ? "" : uid;
		return painterImageGenerators.computeIfAbsent(key, k -> SDXLMcp.createRemoteLocalModel(
				k.isEmpty() ? null : k, painterStorage, lora,
				// 对外链接里的图片 id 统一用 Base64 写法；该入口同时兼容旧的十六进制 id
				(imageId, output) -> urlbase + "/painter/image?image_id=" + ObjectId.shortId(imageId), true));
	}

	/**
	 * 取指定用户的 MCP 版 SDXL 图片工具集（不存在时创建并缓存）。
	 * <p>
	 * 与绘画会话使用同一套模型选择，但生成结果统一写入 {@link #mcpStorage}，结果内容里放
	 * 对象存储 id（不是直接链接），由 MCP 服务端统一转换成
	 * {@code /aichat/mcp/media?file_id=...} 访问入口。
	 * </p>
	 *
	 * @param uid 用户标识，可为 null 或空（使用共享本地模型池）
	 * @return 该用户的 MCP 版 SDXL 图片工具集
	 */
	private SDXLMcp mcpImageGeneratorFor(String uid) {
		String key = uid == null ? "" : uid;
		return mcpImageGenerators.computeIfAbsent(key, k -> SDXLMcp.createRemoteLocalModel(
				k.isEmpty() ? null : k, mcpStorage, lora,
				(imageId, output) -> mcpMediaUrl(imageId), true, true));
	}

	/** MCP 统一媒体访问入口：同一个入口 + 文件 id 参数。 */
	private String mcpMediaUrl(String id) {
		return resolveMcpMediaUrl(extractMcpFileId(id), null);
	}

	/**
	 * 从统一媒体链接中取出文件 id；传入的本来就是 id 时原样返回。
	 * <p>
	 * 这样 SDXL 的图生图/分区工具既接受原始图片 id，也接受 MCP 结果里返回的
	 * {@code /aichat/mcp/media?file_id=...} 链接。
	 * </p>
	 */
	private static String extractMcpFileId(String value) {
		if (value == null) {
			return null;
		}
		int index = value.indexOf("file_id=");
		if (index < 0) {
			return value;
		}
		String id = value.substring(index + "file_id=".length());
		int amp = id.indexOf('&');
		if (amp >= 0) {
			id = id.substring(0, amp);
		}
		try {
			return java.net.URLDecoder.decode(id, "UTF-8");
		} catch (java.io.UnsupportedEncodingException ex) {
			return id;
		}
	}

	public boolean isGptPainterConfigured() {
		return painterGptImage != null;
	}

	public String getGptPainterReferencePrompt() {
		return gptPainterReferencePrompt;
	}

	/**
	 * 把绘画会话的共享工具注册到指定会话。
	 * <p>
	 * 除 SDXL 图片工具外的工具定义由 {@link #initPainterTools()} 在服务启动时创建一次；
	 * SDXL 图片工具按会话所属用户取用（见 {@link #painterImageGeneratorFor(String)}），
	 * 本地版的 SDXL、提示词反推和 Qwen 共享每轮 5 次限制。GPT 版只注册 GPT-Image 生图，
	 * 每轮最多 5 次。图片识别另计 5 次。本地 H3 视频（两件直连生成工具）
	 * 是同步工具：本轮内等待生成完成，只把视频 id 返回给模型，不把视频附件写进回复；需要展示视频时
	 * 由模型调用 {@code send_video}。即梦视频仍是异步长任务，由 {@link PainterSession} 在完成后作为新的
	 * 助手消息下发。本地 H3 视频**每轮最多生成 1 段**。
	 * </p>
	 *
	 * @param session 目标会话
	 */
	public void registerPainterTools(AISession session) {
		if (session == null) {
			return;
		}
		session.registerTool(painterImageRecognitionTool, 5);
		session.registerTool(painterSendImageTool);
		if (session instanceof PainterSession && ((PainterSession) session).isGptPainter()) {
			if (painterGptImage != null)
				session.registerTools(painterGptImage, 5);
		} else {
			List<ToolData> imageTools = new ArrayList<>(painterImageGeneratorFor(session.user).getTools());
			if (painterQwenTextToImageTool != null)
				imageTools.add(painterQwenTextToImageTool);
			session.registerTools(imageTools, 5);
		}
		session.registerTool(painterSearchCharacterTool);
		session.registerTool(painterWebViewTool);
		session.registerTool(painterMoegirlSearchTool);
		session.registerTool(painterWebSearchTool);
		// 本地 H3 视频：两件直连工具都是同步工具，生成完成后只把视频 id 返回给模型，视频文件不自动
		// 附加到回复。两者绑定同一个共享额度：同一轮最多调用 1 次，下一轮重新计数。
		for (ToolData tool : painterH3VideoGeneratorTools) {
			session.registerTool(tool, 1);
		}
		session.bindTools(1, H3VideoMcp.TOOL_GENERATE, H3VideoMcp.TOOL_ANIM);
		// 发送视频：显式把视频 id 对应的视频作为附件写回当前回复；发送动作本身不限次
		session.registerTool(painterSendVideoTool);
		// 即梦视频仍是异步工具，完成后由会话把视频作为新消息下发
		session.registerTool(painterJimengVideoTool);
		// 记录检索：绘画会话本来就会注册工具，压缩历史后可用 history_search / history_get
		// 找回已从上下文隐藏但没有删除的旧记录
		session.registerTools(HistorySearchMcp.forSession(session));
	}

	/**
	 * 初始化 MCP 服务端与客户端。
	 * <p>
	 * 服务端读取 {@code save/mcp.json}（可选）：是否暴露在线会话工具、写入用量统计的类型；
	 * 然后创建访问令牌存储（与主库共用 {@code messages.db}）、工具注册表并注册内置自检工具、
	 * 角色设定工具与按用户创建的 SDXL 图片工具。
	 * 每次工具调用固定扣除 {@link McpServer#CALL_COST} 额外配额，工具内部产生的用量另行结算。
	 * 客户端读取 {@code save/mcp-client.json}，在后台线程连接配置中的 MCP 服务端，
	 * 连接成功后把远程工具注册到在线会话。
	 * </p>
	 * <p>
	 * 任何一步失败都只记录日志，不影响主服务启动（MCP 功能不可用）。
	 * </p>
	 *
	 * @param path 服务数据根目录
	 */
	private void initMcp(File path) {
		JsonObject config = new JsonObject();
		File configFile = new File(path, "mcp.json");
		if (configFile.isFile()) {
			try {
				config = JsonParser.parseString(FileUtil.readString(configFile)).getAsJsonObject();
			} catch (Exception ex) {
				logger.warning("MCP 服务端配置解析失败，使用默认配置：" + ex.getMessage());
			}
		}
		if (config.has("enabled") && !config.get("enabled").getAsBoolean()) {
			logger.info("MCP 服务端已在 mcp.json 中禁用");
		} else {
			try {
				initMcpServer(path, config);
			} catch (Throwable ex) {
				logger.printStackTrace(ex);
				logger.warning("MCP 服务端初始化失败：" + ex.getMessage());
				mcpEndpoint = null;
			}
		}
		// 客户端与服务端互相独立：即使服务端禁用，也允许连接外部 MCP 服务端
		try {
			mcpClients = new McpClientManager(new File(path, "mcp-client.json"));
			mcpClients.addChangeListener(this::applyMcpClientTools);
			mcpClients.startAsync();
		} catch (Throwable ex) {
			logger.printStackTrace(ex);
			logger.warning("MCP 客户端初始化失败：" + ex.getMessage());
			mcpClients = null;
		}
	}

	/**
	 * 初始化 MCP 服务端：令牌存储、工具注册表与端点。
	 *
	 * @param path   数据目录（用于定位角色设定等运行时配置文件）
	 * @param config {@code save/mcp.json} 解析结果
	 * @throws Exception 初始化失败（调用方记录日志并降级为不启用）
	 */
	private void initMcpServer(File path, JsonObject config) throws Exception {
		String usageType = config.has("usageType") ? config.get("usageType").getAsString()
				: McpAccessTokenStore.DEFAULT_USAGE_TYPE;
		boolean exposeSessionTools = config.has("exposeSessionTools")
				&& config.get("exposeSessionTools").getAsBoolean();

		mcpTokenStore = new McpAccessTokenStore(database, usageType);
		McpToolRegistry registry = new McpToolRegistry();
		McpBuiltinTools.register(registry);
		// DeepSeek Harness 监督工具：列工作区/聊天、发任务、读最新输出与思维链、处理提问与审批。
		// 配置来自 mcp.json 的 harness 段（或 save/harness-mcp.json / -Ddsh_mcp_*）；
		// DSH 实例在后台拉起，MCP 初始化不会被它阻塞。
		try {
			HarnessMcpConfig harnessConfig = HarnessMcpConfig.from(path, config);
			if (harnessConfig != null) {
				HarnessMcpService harnessService = new HarnessMcpService(harnessConfig);
				registry.registerAll(new HarnessMcp(harnessService).getTools());
				harnessService.startAsync();
				logger.info("Harness MCP 已启用：工作区 " + harnessConfig.workspaces.size()
						+ " 个，DSH 正在后台启动");
			}
		} catch (Throwable ex) {
			logger.printStackTrace(ex);
			logger.warning("Harness MCP 初始化失败：" + ex.getMessage());
		}
		// Codex 编程代理：把 codex_* 工具暴露给外部 MCP 客户端（每个令牌一个归属键、一套线程）。
		// 只有 save/mcp.json 里显式写了 codex 段才启用，避免默认拉起 Codex 进程。
		try {
			if (config.has("codex") && config.get("codex").isJsonObject()) {
				CodexConfig codexConfig = CodexConfig.from(path, config);
				CodexService codexService = CodexRuntime.ensureService(codexConfig, mcpStorage);
				if (codexService != null) {
					registry.addSource(new McpToolSource() {
						@Override
						public String getName() {
							return "codex";
						}

						@Override
						public Collection<ToolData> getTools(String uid) {
							String codexOwner = "mcp:" + (uid == null ? "anonymous" : uid);
							// 外部 MCP 没有按用户配置模型的位置：把 mcp.json / -Dcodex_model 的模型
							// 按归属键下发，保证每个 MCP 用户都用这套配置里的模型
							codexService.setOwnerModel(codexOwner, codexConfig.model);
							codexService.setOwnerEffort(codexOwner, codexConfig.effort);
							codexService.setOwnerAllowedModels(codexOwner, codexConfig.models);
							return new CodexMcp(codexService, codexOwner).getTools();
						}
					});
					logger.info("Codex MCP 已启用：工作目录 " + codexConfig.cwd.getPath()
							+ "，沙箱 " + codexConfig.sandbox);
				}
			}
		} catch (Throwable ex) {
			logger.printStackTrace(ex);
			logger.warning("Codex MCP 初始化失败：" + ex.getMessage());
		}
		// 角色设定查询工具：数据来自绘画 agent 目录下的人类可读索引 character-list.txt
		registry.registerAll(new CharacterSettingMcp(path).getTools());
		// 本地语音合成：列出可用说话人 + 用 VoiceTagger 标注后合成并存入 MCP 统一对象存储
		registry.registerAll(new LocalVoiceMcp(mcpStorage).getTools());
		// 本地 SVS（歌声转换）：统一走 LocalModel 的 svs 模型通道，不直接访问 localemp；
		// audio 参数按项目通用的链接/文件id处理，由本地模型端解析成 localemp 可下载的地址。
		registry.registerAll(new SvsMcp(mcpStorage, ConfigPaths.svsVoices(path)).getTools());
		// 本地 H3 视频：生成、简单动图、视频截帧、视频配音直接暴露给 MCP 服务端。
		// 不包含 h3_video_agent 子 agent（它需要会话/子 agent 上下文，不适合外部直调）。
		// 生成类工具是异步的：MCP 端返回 task_id，由 mcp_task_result 查询；结果视频写入
		// mcpStorage，文本里的“视频id为：...”会被 MCP 服务端统一转换成 /mcp/media 链接。
		registry.registerAll(new H3VideoMcp(mcpStorage).getTools());
		// GPT-Image（带自动参考图 agent）：provider、凭据、代理与模型来自
		// -DgptImageProvider=openrouter|openai|relay、-DopenrouterApiKey / -DopenaiApiKey、
		// -DopenrouterBaseUrl / -DopenaiBaseUrl、-DopenrouterProxy* / -DopenaiProxy*；
		// 内置参考图沿用生图配置 config/sdxl/reference-images.json。未配置对应 key 时不注册。
		try {
			GptImageGenerator gptImage = new GptImageGenerator();
			if (gptImage.isConfigured()) {
				Map<String, String> refs = loadPainterReferenceImages();
				GptImageMcp gpt = new GptImageMcp(gptImage, mcpStorage, refs, true, true, true);
				registry.registerAll(gpt.getTools());
				logger.info("GPT-Image MCP 工具已注册：provider=" + gptImage.getProvider()
						+ "，模型 " + gptImage.getQualityModel()
						+ "，接口 " + gptImage.getBaseUrl()
						+ "，图生图=" + (gptImage.isOpenAiProvider() && !gptImage.isOpenAiEditJson() ? "multipart"
								: "json")
						+ (refs.isEmpty() ? "（无内置参考图，退回直接版）" : "，内置参考图 " + refs.size() + " 张"));
			} else {
				logger.info("未配置 GPT-Image API Key（provider=" + gptImage.getProvider() + "，需要 -D"
						+ (gptImage.isOpenAiProvider() ? "openaiApiKey" : "openrouterApiKey")
						+ "），跳过 GPT-Image MCP 工具");
			}
		} catch (Throwable ex) {
			logger.printStackTrace(ex);
			logger.warning("GPT-Image MCP 工具初始化失败：" + ex.getMessage());
		}
		// 把 AIChatService 中按用户创建的 SDXL 图片工具暴露给 MCP：
		// 外部调用与绘画会话使用同一套工具，用户接入自己的本地绘画模型时同样优先使用该用户的模型。
		registry.addSource(new McpToolSource() {
			@Override
			public String getName() {
				return "sdxl";
			}

			@Override
			public Collection<ToolData> getTools(String uid) {
				List<ToolData> tools = new ArrayList<>(mcpImageGeneratorFor(uid).getTools());
				if (painterSearchCharacterTool != null) {
					tools.add(painterSearchCharacterTool);
				}
				return tools;
			}
		});
		if (exposeSessionTools) {
			// 可选：让令牌所属用户调用自己在线会话中的工具（默认关闭，避免远程触发聊天副作用）
			registry.addSource(new McpToolSource() {
				@Override
				public String getName() {
					return "active-sessions";
				}

				@Override
				public Collection<ToolData> getTools(String uid) {
					if (uid == null || uid.isEmpty()) {
						return Collections.emptyList();
					}
					Map<String, ToolData> result = new LinkedHashMap<>();
					for (AISession session : uidsockets.values()) {
						if (session == null || !uid.equals(session.user)) {
							continue;
						}
						ObjectStorageProvider sessionStorage = session.getObjectStorage();
						if (sessionStorage == null) {
							sessionStorage = mcpStorage;
						}
						for (ToolData tool : session.getToolCallManager().getTools().values()) {
							// 会话专属工具（例如群聊/绘画的发送图片）不暴露给远程 MCP 调用
							if (!tool.sessionOnly && !result.containsKey(tool.name)) {
								// 每个会话的媒体存储可能不同：按会话自己的存储转存 URL 附件，
								// 否则 Qwen/H3 等工具会拿到 mcpStorage 里不存在的 id。
								result.put(tool.name, McpUrlAttachmentTool.wrap(tool, sessionStorage));
							}
						}
					}
					return result.values();
				}
			});
		}
		String toolPrefix = config.has("toolPrefix") && !config.get("toolPrefix").isJsonNull()
				? config.get("toolPrefix").getAsString() : null;
		mcpEndpoint = new McpServerEndpoint(registry, mcpTokenStore, "MCP", "0.0.1",
				this::resolveMcpMediaUrl, mcpStorage, true, openMcpFileRegistry(path), urlbase + "/mcp", toolPrefix);
		logger.info("MCP 服务端已启用：/aichat/mcp，固定调用费 " + McpServer.CALL_COST + " 额外配额 + 工具内部用量"
				+ "，已暴露 SDXL 图片工具、本地语音工具、H3 视频工具与 GPT-Image 工具"
				+ (exposeSessionTools ? "，并暴露在线会话工具" : ""));
	}

	/**
	 * 打开 MCP 文件登记表（上传与工具产出共用）。
	 * <p>
	 * 打不开只影响上传/文件列表与保留期清理，不影响 MCP 工具调用。
	 * </p>
	 *
	 * @param path 服务数据根目录
	 * @return 文件登记表；不可用时返回 null
	 */
	private McpFileRegistry openMcpFileRegistry(File path) {
		try {
			McpFileRegistry registry = McpFileRegistry.open(new File(path, "mcp_file_index.db"));
			if (registry != null) {
				logger.info("MCP 文件登记已启用：保留 " + (registry.getRetentionMs() / 3600000d) + " 小时");
			}
			return registry;
		} catch (Throwable ex) {
			logger.printStackTrace(ex);
			logger.warning("MCP 文件登记初始化失败：" + ex.getMessage());
			return null;
		}
	}

	/**
	 * MCP 服务端的多媒体 id → 统一访问入口解析。
	 * <p>
	 * MCP 生成的所有内容统一存放在 {@link #mcpStorage}，对外只暴露同一个入口
	 * {@code /aichat/mcp/media?file_id=...}，不再区分为图片/语音或直接返回 TOS/本地链接。
	 * 链接里的 id 由服务端生成（{@link ObjectId}）；不管是短 id、完整 id 还是历史写法，都先归一化再输出。
	 * </p>
	 *
	 * @param id       多媒体 id
	 * @param addUsage 解析过程中产生的用量接收方，可为 null
	 * @return 统一的媒体访问链接；id 为空时原样返回
	 */
	private String resolveMcpMediaUrl(String id, Consumer<UsageIntf<?>> addUsage) {
		if (id == null || id.isEmpty()) {
			return id;
		}
		// 链接里只放 id 主体：扩展名（例如旧 SVS 回传的 .response）不该出现在 file_id 里
		String displayId = ObjectId.shortIdOrNull(ObjectId.bodyOf(id));
		if (displayId == null) {
			return id;
		}
		try {
			return urlbase + "/mcp/media?file_id=" + java.net.URLEncoder.encode(displayId, "UTF-8");
		} catch (java.io.UnsupportedEncodingException ex) {
			// UTF-8 一定可用；这里只是编译期受检异常兜底
			return urlbase + "/mcp/media?file_id=" + displayId;
		}
	}

	/** MCP 服务端端点（由 {@code /aichat/mcp} 转发），未启用时为 null。 */
	public McpServerEndpoint getMcpEndpoint() {
		return mcpEndpoint;
	}

	/** MCP 客户端管理器，未启用时为 null。 */
	public McpClientManager getMcpClientManager() {
		return mcpClients;
	}

	/** MCP 访问令牌与消费记录存储，未启用时为 null。 */
	public McpAccessTokenStore getMcpTokenStore() {
		return mcpTokenStore;
	}

	/**
	 * 把 MCP 客户端当前提供的工具注册到所有在线会话。
	 * <p>由 {@link McpClientManager} 在后台连接完成时回调；同名工具覆盖。</p>
	 */
	private void applyMcpClientTools() {
		if (mcpClients == null) {
			return;
		}
		Collection<ToolData> tools = mcpClients.getTools();
		if (tools.isEmpty() || uidsockets.isEmpty()) {
			return;
		}
		for (AISession session : uidsockets.values()) {
			try {
				session.registerTools(tools);
			} catch (Throwable ex) {
				logger.printStackTrace(ex);
			}
		}
		logger.info("已向在线会话注册 " + tools.size() + " 个 MCP 客户端工具");
	}

	/** 存档状态：正常，在聊天页与存档管理页均可见 */
	public static final String STATUS_NORMAL="normal";
	/** 存档状态：已归档，聊天页不再显示，仅在存档管理页的"已归档"中可见并可恢复 */
	public static final String STATUS_ARCHIVED="archived";
	/** 存档状态：已移除，任何界面都不再显示（软删除） */
	public static final String STATUS_REMOVED="removed";

	/** 对话名称（chats.brief）的最大长度，超过部分在重命名时截断 */
	public static final int MAX_CHAT_NAME_LENGTH=40;

	/**
	 * 判断列是否存在于指定表中。
	 *
	 * @param table  表名
	 * @param column 列名
	 * @return 存在返回true
	 * @throws SQLException 查询失败
	 */
	private boolean hasColumn(String table, String column) throws SQLException {
		try (PreparedStatement ps = database.prepareStatement("PRAGMA table_info(" + table + ")")) {
			try (ResultSet rs = ps.executeQuery()) {
				while (rs.next()) {
					if (column.equalsIgnoreCase(rs.getString("name")))
						return true;
				}
			}
		}
		return false;
	}

	/**
	 * 判断表是否存在。
	 *
	 * @param table 表名
	 * @return 存在返回true
	 * @throws SQLException 查询失败
	 */
	private boolean hasTable(String table) throws SQLException {
		try (PreparedStatement ps = database.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
			ps.setString(1, table);
			try (ResultSet rs = ps.executeQuery()) {
				return rs.next();
			}
		}
	}

	/**
	 * 升级历史数据库结构，使 chats 表成为唯一的对话主表。
	 * <p>
	 * 处理三件事：
	 * <ol>
	 * <li>把原 {@code price} 表的费用并入 {@code chats.price}（费用归位到主表）；</li>
	 * <li>补齐 {@code chats.price} / {@code chats.status} 列；</li>
	 * <li>把历史 {@code attribute} 标记迁移为明确的 {@code status}：hide → archived，
	 * removed/deleted → removed，其余 → normal。</li>
	 * </ol>
	 * 迁移是幂等的，可以重复执行。
	 * </p>
	 *
	 * @throws SQLException 迁移失败
	 */
	private void migrateChatsSchema() throws SQLException {
		boolean addedPrice=false;
		boolean addedStatus=false;
		try (Statement stmt = database.createStatement()) {
			if (!hasColumn("chats", "price")) {
				stmt.execute("ALTER TABLE chats ADD COLUMN price TEXT DEFAULT '0.00'");
				addedPrice=true;
			}
			if (!hasColumn("chats", "status")) {
				stmt.execute("ALTER TABLE chats ADD COLUMN status TEXT DEFAULT '" + STATUS_NORMAL + "'");
				addedStatus=true;
			}
			if (!hasColumn("chats", "name_fixed")) {
				stmt.execute("ALTER TABLE chats ADD COLUMN name_fixed INTEGER DEFAULT 0");
			}
			if (!hasTable("chatdata")) {
				stmt.execute("CREATE TABLE IF NOT EXISTS chatdata (chatid TEXT PRIMARY KEY, remark TEXT, selected TEXT)");
			}
		}
		// 1. 费用迁移：原 price 表的数据并入 chats.price
		if (hasTable("price")) {
			try (Statement stmt = database.createStatement()) {
				int moved=stmt.executeUpdate("UPDATE chats SET price = COALESCE((SELECT p.price FROM price p WHERE p.chatid=chats.chatid), price)"
					+ " WHERE EXISTS(SELECT 1 FROM price p WHERE p.chatid=chats.chatid AND p.price IS NOT NULL)");
				if (moved>0)
					logger.info("存档费用迁移完成：" + moved + " 条记录并入 chats.price");
			}
		}
		if (addedPrice) {
			try (Statement stmt = database.createStatement()) {
				stmt.executeUpdate("UPDATE chats SET price='0.00' WHERE price IS NULL");
			}
		}
		// 2. 状态迁移：历史 attribute 标记 → status
		boolean hasAttribute=hasColumn("chats", "attribute");
		try (Statement stmt = database.createStatement()) {
			long archived=0;
			long removed=0;
			if (addedStatus&&hasAttribute) {
				// 首次补齐 status 列：按 attribute 语义整体迁移
				removed=stmt.executeUpdate("UPDATE chats SET status='" + STATUS_REMOVED
					+ "' WHERE attribute IN ('removed','deleted')");
				archived=stmt.executeUpdate("UPDATE chats SET status='" + STATUS_ARCHIVED
					+ "' WHERE attribute='hide' AND status='" + STATUS_NORMAL + "'");
			} else if (hasAttribute) {
				// 已存在 status 的库：仅补齐空值，避免覆盖用户已经设置的归档状态
				archived=stmt.executeUpdate("UPDATE chats SET status='" + STATUS_ARCHIVED
					+ "' WHERE (status IS NULL OR status='') AND attribute='hide'");
				removed=stmt.executeUpdate("UPDATE chats SET status='" + STATUS_REMOVED
					+ "' WHERE (status IS NULL OR status='') AND attribute IN ('removed','deleted')");
			}
			stmt.executeUpdate("UPDATE chats SET status='" + STATUS_NORMAL + "' WHERE status IS NULL OR status=''");
			if (archived>0||removed>0)
				logger.info("存档状态迁移完成：归档 " + archived + " 条，移除 " + removed + " 条");
		}
	}

	/**
	 * 重新加载所有AI应用配置。 扫描根目录下的所有子目录，根据meta.json元数据动态加载AI应用（如talk类型、trpg类型），
	 * 并更新apps映射与各应用的可见性（access）。
	 */
	@SuppressWarnings("unchecked")
	public void reload() {
		apps.clear();
		Gson gson=new Gson();
		// apps.put("fengyitalk", new AICharaTalkMain(parent,"fengyitalk","姚枫怡"));
		for (File fn : new File(parent, "apps").listFiles(File::isDirectory)) {
			try {
				String name = fn.getName();
				File metaFile = new File(fn, "meta.json");
				if (metaFile.exists()) {
					JsonObject meta = JsonParser.parseString(FileUtil.readString(metaFile)).getAsJsonObject();
					if (meta.has("name") && (!meta.has("enabled") || meta.get("enabled").getAsBoolean())) {
						getLogger().info("正在加载AI：" + name);

						try {
							ApplicationAttributes attr;
							AIApplication instance = AIApplicationRegistry.createInstance(parent, fn, meta);
							if (instance instanceof AIWorldMain) {
								AIWorldMain world = (AIWorldMain) instance;
								world.setSaveCache(worldSaveCache);
								// 启动时只补齐缓存里没有的槽；之后菜单/读档操作只查 SQLite，不载入存档 JSON
								world.backfillSaveCache();
							}
							apps.put(name, attr=new ApplicationAttributes(instance,name));
							// 可见性：优先读取新的 access 字段；为兼容旧配置回退到 trial 标记
							if (meta.has("access")) {
								attr.access=ApplicationAttributes.normalizeAccess(meta.get("access").getAsString());
							} else if (meta.has("trial")) {
								attr.access=meta.get("trial").getAsBoolean()
									? ApplicationAttributes.ACCESS_PUBLIC
									: ApplicationAttributes.ACCESS_PERMISSION;
								getLogger().info("AI " + name + " 使用已弃用的 trial 标记，等价 visibility=" + attr.access
									+ "（建议改为 access 字段）");
							}
							
							if(meta.has("paidOnly"))
								attr.paidOnly=meta.get("paidOnly").getAsBoolean();
							if(meta.has("models"))
								attr.models=gson.fromJson(meta.get("models"), List.class);
							if(meta.has("defaultModel"))
								attr.defaultModel=meta.get("defaultModel").getAsString();
							// 应用默认模型必须在模型白名单里：不在时告警并回退到第一个模型，
							// 避免前端“默认模型”指向一个选不到的标识
							if(attr.hasInvalidDefaultModel())
								getLogger().warning("AI " + name + " 的 defaultModel「" + attr.defaultModel
									+ "」不在 models 列表中，已回退到「" + attr.getDefaultModelHint() + "」");
							if(meta.has("url"))
								attr.url=meta.get("url").getAsString();
							if(meta.has("freeNow"))
								attr.freeNow=meta.get("freeNow").getAsBoolean();
							if(meta.has("ui"))
								attr.ui=meta.get("ui").getAsString();
							getLogger().info("AI加载成功：" + name);
						} catch (Throwable e) {
							getLogger().printStackTrace(e);
							getLogger().info("AI加载失败：" + name);
						}
					} else {
						getLogger().info("忽视AI：" + name + " 出于配置原因");
					}
				} else {
					getLogger().info("忽视AI：" + name + " 由于找不到元数据");
				}
			} catch (Exception e) {
				getLogger().error(e);
			}
		}
		// 充值凭据属于运行期配置，reload 命令同时刷新，修改文件后无需重启服务。
		if (parent != null) {
			loadPaymentConfig(parent);
			// 模型折扣与 Agent Plan 套餐开关同样属于运行期配置：
			// 改 config/model-discounts.json / config/agent-plan.json 后 reload 即生效
			ModelDiscounts.load(parent);
			AgentPlanConfig.load(parent);
		}
	}

	/**
	 * 获取指定用户在权限表中已授权的应用ID集合（state='1'）。
	 *
	 * @param uid 用户ID
	 * @return 已授权的应用ID集合
	 */
	private Set<String> getPermittedApps(String uid) {
		Set<String> result = new HashSet<>();
		try (PreparedStatement ps = database.prepareStatement("SELECT app FROM permission WHERE uid = ? and state='1'")) {
			ps.setString(1, uid);
			try (ResultSet rs = ps.executeQuery()) {
				while (rs.next())
					result.add(rs.getString(1));
			}
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
		return result;
	}

	/**
	 * 获取指定用户可见的AI应用。
	 * <p>
	 * 可见性由应用的 access 配置决定：公开可见的应用对所有用户可见，仅权限可见的应用
	 * 需要权限表授权，不可见（hidden）的应用不出现在任何列表中。
	 * </p>
	 *
	 * @param uid 用户ID
	 * @return 可见的应用ID集合
	 */
	public Set<String> getVisibleApps(String uid) {
		Set<String> permitted = getPermittedApps(uid);
		Set<String> result = new HashSet<>();
		for (Map.Entry<String, ApplicationAttributes> e : apps.entrySet()) {
			ApplicationAttributes attr = e.getValue();
			if (attr == null || attr.isHidden())
				continue;
			if (attr.isPublic() || permitted.contains(e.getKey()))
				result.add(e.getKey());
		}
		return result;
	}

	/**
	 * 获取指定用户有权访问的AI应用列表。
	 * <p>
	 * 包含公开可见的应用，以及权限表中 state='1' 的应用；不可见应用被排除。
	 * </p>
	 *
	 * @param uid 用户ID
	 * @return JSON数组，每个元素包含应用名称和ID
	 */
	public JsonArray getChatApps(String uid) {
		JsonArray ja = new JsonArray();
		for (String appName : getVisibleApps(uid)) {
			ApplicationAttributes ent = apps.get(appName);
			if (ent != null)
				ja.add(JsonBuilder.object().add("name", ent.getName()).add("appid", appName).end());
		}
		return ja;
	}

	/**
	 * 检查指定用户是否有权使用指定的AI应用。
	 * <p>
	 * 公开可见的应用对所有用户开放；仅权限可见的应用需要权限表授权；不可见应用一律拒绝。
	 * </p>
	 *
	 * @param uid   用户ID
	 * @param appid 应用ID
	 * @return 允许使用返回true
	 */
	public boolean isChatAllow(String uid, String appid) {
		if (appid == null)
			return false;
		ApplicationAttributes attr = apps.get(appid);
		if (attr == null || attr.isHidden())
			return false;
		if (attr.isPublic())
			return true;
		return hasPermission(uid, appid);
	}

	/**
	 * 查询权限表中是否存在授权记录。
	 *
	 * @param uid   用户ID
	 * @param appid 应用ID
	 * @return 存在 state='1' 的记录返回true
	 */
	private boolean hasPermission(String uid, String appid) {
		if (uid == null)
			return false;
		try (PreparedStatement ps = database.prepareStatement("SELECT count(1) FROM permission WHERE uid = ? and state='1' and app = ?")) {
			ps.setString(1, uid);
			ps.setString(2, appid);
			try (ResultSet rs = ps.executeQuery()) {
				if (rs.next())
					return rs.getInt(1) > 0;
			}
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
		return false;
	}

	/**
	 * 获取指定用户的所有对话列表（仅包含未归档、未移除的对话）。
	 *
	 * @param uid 用户ID
	 * @return JSON数组，每个元素包含对话ID、应用ID、时间、应用名称和简述
	 */
	public JsonArray getChatListUser(String uid) {
		return queryChatList(uid, null, STATUS_NORMAL);
	}

	/**
	 * 按应用分类查询对话列表。
	 * <p>
	 * 这是各聊天页面拉取列表的统一入口：必须传入应用ID，保证每个页面的列表里只会出现
	 * 该应用自己的对话；隐藏应用与不可见应用下的对话不会被返回。
	 * </p>
	 *
	 * @param uid    用户ID
	 * @param app    应用ID，为空时返回该用户全部应用的对话
	 * @param status 存档状态过滤（{@link #STATUS_NORMAL} / {@link #STATUS_ARCHIVED}），
	 *               为空时默认查询未归档
	 * @return JSON数组，包含匹配的对话信息
	 */
	public JsonArray queryChatList(String uid, String app, String status) {
		if (status == null || status.isEmpty())
			status = STATUS_NORMAL;
		StringBuilder sql = new StringBuilder("SELECT c.chatid,c.brief,c.time,c.app FROM chats c"
			+ " WHERE c.uid = ? AND c.status = ?");
		if (app != null && !app.isEmpty())
			sql.append(" AND c.app = ?");
		sql.append(" ORDER BY c.time DESC");
		try (PreparedStatement ps = database.prepareStatement(sql.toString())) {
			ps.setString(1, uid);
			ps.setString(2, status);
			if (app != null && !app.isEmpty())
				ps.setString(3, app);
			try (ResultSet rs = ps.executeQuery()) {
				JsonArray ja = new JsonArray();
				while (rs.next()) {
					String appid = rs.getString(4);
					ApplicationAttributes ent = apps.get(appid);
					// 只返回仍可见的应用下的对话，避免聊天页面串到其它/已下线应用
					if (ent == null || ent.isHidden())
						continue;
					ja.add(JsonBuilder.object()
						.add("chatid", rs.getString(1))
						.add("appid", appid)
						.add("app", ent.getName())
						.add("time", rs.getString(3))
						.add("name", rs.getString(2) == null ? "新对话" : rs.getString(2))
						.end());
				}
				return ja;
			}
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
		return new JsonArray();
	}

	/**
	 * 查找指定用户在指定应用下的对话（兼容旧接口，等价于查询该应用下未归档的对话）。
	 *
	 * @param uid 用户ID
	 * @param app 应用ID
	 * @return JSON数组，包含匹配的对话信息
	 */
	public JsonArray findChat(String uid, String app) {
		return queryChatList(uid, app, STATUS_NORMAL);
	}

	/**
	 * 查询指定用户在指定应用下的"当前存档"。
	 * <p>
	 * 存档管理页选中的对话（chatdata.selected='1'）优先；没有选中标记时回退到最近一次的
	 * 未归档对话。各聊天页面用它决定进入时打开哪一个存档，而不是靠列表顺序猜。
	 * </p>
	 *
	 * @param uid 用户ID
	 * @param app 应用ID
	 * @return 当前存档信息，没有可用存档时返回null
	 */
	public JsonObject findCurrentChat(String uid, String app) {
		return findCurrentChat(uid, app, null);
	}

	/** 深链接中的存档号只在当前用户、当前应用内优先，比对失败时仍按当前存档规则选择。 */
	private JsonObject findCurrentChat(String uid, String app, String preferredChatId) {
		String sql = "SELECT c.chatid,c.brief,c.time,c.app FROM chats c LEFT JOIN chatdata cd ON c.chatid=cd.chatid"
			+ " WHERE c.uid = ? AND c.app = ? AND c.status = ?"
			+ " ORDER BY CASE WHEN c.chatid = ? THEN 0 WHEN cd.selected='1' THEN 1 ELSE 2 END, c.time DESC LIMIT 1";
		try (PreparedStatement ps = database.prepareStatement(sql)) {
			ps.setString(1, uid);
			ps.setString(2, app);
			ps.setString(3, STATUS_NORMAL);
			ps.setString(4, preferredChatId);
			try (ResultSet rs = ps.executeQuery()) {
				if (rs.next()) {
					String appid = rs.getString(4);
					ApplicationAttributes ent = apps.get(appid);
					if (ent == null || ent.isHidden())
						return null;
					return JsonBuilder.object()
						.add("chatid", rs.getString(1))
						.add("appid", appid)
						.add("app", ent.getName())
						.add("time", rs.getString(3))
						.add("name", rs.getString(2) == null ? "新对话" : rs.getString(2))
						.end();
				}
			}
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
		return null;
	}

	/**
	 * 生成一个全局唯一的对话ID（UUID去除横线），并确保在数据库中不存在。
	 *
	 * @return 可用的对话ID
	 */
	public String getAvailableId() {
		while (true) {
			String id = UUID.randomUUID().toString().replaceAll("-", "");
			try (PreparedStatement ps = database.prepareStatement("SELECT * FROM chats WHERE chatid = ?")) {
				ps.setString(1, id);
				ResultSet rs = ps.executeQuery();
				if (rs.next()) {
					continue;
				}
				return id;
			} catch (SQLException e) {
				getLogger().printStackTrace(e);
			}
		}
	}

	/**
	 * HTTP GET端点：公开原曲目录中的文件，供 SVS 合成器通过 HTTP 下载。
	 *
	 * @param file 文件名（不含路径）
	 * @return 文件内容
	 */
	@HttpMethod("GET")
	@HttpPath("/music/original")
	@Adapter
	public ResultDTO musicOriginal(@Query("file") String file) {
		return musicFile("original", file);
	}

	/**
	 * HTTP GET端点：公开合成目录中的文件。
	 *
	 * @param file 文件名（不含路径）
	 * @return 文件内容
	 */
	@HttpMethod("GET")
	@HttpPath("/music/output")
	@Adapter
	public ResultDTO musicOutput(@Query("file") String file) {
		return musicFile("output", file);
	}

	/** 安全地返回音乐目录中的单个文件，拒绝路径穿越与非文件名参数。 */
	private ResultDTO musicFile(String folder, String file) {
		if (file == null || file.trim().isEmpty() || file.contains("/") || file.contains("\\")
				|| file.contains("..")) {
			return new ResultDTO(400, "非法文件名");
		}
		File base = new File(parent, "music");
		if ("output".equals(folder)) {
			base = new File(base, "output");
		}
		File target = new File(base, file);
		if (!target.isFile() && file.indexOf('+') >= 0) {
			// 兼容少数未把查询串里的 '+' 还原成空格的框架
			target = new File(base, file.replace('+', ' '));
		}
		if (!target.isFile()) {
			System.out.println("[Music] 404 folder=" + folder + " file=" + file + " base=" + base.getAbsolutePath());
			return new ResultDTO(404, "文件不存在");
		}
		return new ResultDTO(200, target);
	}

	/**
	 * HTTP GET端点：根路径"/"重定向到"/aichat/index"。
	 *
	 * @param path 完整路径（由框架注入）
	 * @return 重定向结果
	 */
	@HttpMethod("GET")
	@HttpPath("/")
	@Adapter
	public ResultDTO red(@GetBy(FullPathIn.class) String path) {
		return ResultDTO.redirect("/aichat/index");
	}

	/**
	 * HTTP GET端点：获取指定用户的对话列表。
	 *
	 * @param uid 用户ID
	 * @return JSON格式的对话列表
	 */
	@HttpMethod("GET")
	@HttpPath("/chatlist")
	@Adapter
	public ResultDTO chats(@Query("uid") String uid) {
		return new ResultDTO(200, getChatListUser(uid));
	}
	@HttpMethod("GET")
	@HttpPath("/archive")
	@Adapter
	public ResultDTO archive(@Query("uid") String uid) {
		return new ResultDTO(200, new File(parent, "saveman.html"));
	}
	/**
	 * HTTP GET端点：查询指定用户在指定应用下的对话（按应用分类，只返回该应用的对话）。
	 *
	 * @param uid    用户ID
	 * @param app    应用ID
	 * @param status 存档状态过滤，缺省为进行中（normal）
	 * @return JSON格式的对话列表
	 */
	@HttpMethod("GET")
	@HttpPath("/querychat")
	@Adapter
	public ResultDTO findChats(@Query("uid") String uid, @Query("appid") String app, @Query("status") String status) {
		if (uid == null || uid.isEmpty())
			return new ResultDTO(400, "缺少用户ID");
		if (app == null || app.isEmpty())
			return new ResultDTO(400, "缺少应用ID");
		ApplicationAttributes attr = apps.get(app);
		if (attr == null || attr.isHidden())
			return new ResultDTO(400, "应用不存在");
		return new ResultDTO(200, queryChatList(uid, app, normalizeStatus(status)));
	}

	/**
	 * HTTP GET端点：查询指定用户在指定应用下的当前存档。
	 * <p>
	 * 存档管理页选中的存档优先，没有选中标记时回退到最近一次的存档。各聊天页面进入时
	 * 用它决定打开哪一个存档，避免依赖列表顺序。
	 * </p>
	 *
	 * @param uid 用户ID
	 * @param app 应用ID
	 * @return JSON格式的单个对话信息，没有存档时返回空对象
	 */
	@HttpMethod("GET")
	@HttpPath("/currentChat")
	@Adapter
	public ResultDTO currentChat(@Query("uid") String uid, @Query("appid") String app, @Query("chatid") String chatId) {
		if (uid == null || uid.isEmpty())
			return new ResultDTO(400, "缺少用户ID");
		if (app == null || app.isEmpty())
			return new ResultDTO(400, "缺少应用ID");
		ApplicationAttributes attr = apps.get(app);
		if (attr == null || attr.isHidden())
			return new ResultDTO(400, "应用不存在");
		JsonObject current = findCurrentChat(uid, app, chatId);
		return new ResultDTO(200, current == null ? new JsonObject() : current);
	}

	/**
	 * 规范化请求中的存档状态过滤值。
	 *
	 * @param status 请求参数
	 * @return {@link #STATUS_ARCHIVED} 或 {@link #STATUS_NORMAL}
	 */
	private static String normalizeStatus(String status) {
		if (status != null && STATUS_ARCHIVED.equalsIgnoreCase(status.trim()))
			return STATUS_ARCHIVED;
		return STATUS_NORMAL;
	}

	/**
	 * HTTP GET端点：生成一个可用的对话ID。
	 *
	 * @return 包含新ID的JSON结果
	 */
	@HttpMethod("GET")
	@HttpPath("/createid")
	@Adapter
	public ResultDTO createid(@Query("appid") String app, @Query("uid") String uid) {
		// GPT 新会话在握手前检查应用是否已加载，避免给出一个永远无法连接的会话号。
		if ("gptpainter".equals(app)) {
			ApplicationAttributes attr = apps.get(app);
			if (attr == null || !attr.isGptPainter())
				return new ResultDTO(503, "GPT 绘画应用未加载");
			if (!isChatAllow(uid, app))
				return new ResultDTO(403, "无权创建绘画会话");
		}
		ResultDTO result = new ResultDTO(200, getAvailableId());
		result.setHeader(HttpHeaderNames.CACHE_CONTROL, "no-store");
		return result;
	}

	/**
	 * HTTP GET端点：获取指定用户可用的AI应用列表。
	 *
	 * @param uid 用户ID
	 * @return 应用列表JSON
	 */
	@HttpMethod("GET")
	@HttpPath("/applist")
	@Adapter
	public ResultDTO apps(@Query("uid") String uid) {
		return new ResultDTO(200, getChatApps(uid));
	}
	/**
	 * HTTP GET端点：获取存档管理页的应用列表。
	 * <p>
	 * 列表 = 该用户可见的应用（公开可见 + 已授权）∪ 该用户已经有存档的应用，
	 * 后者保证即使用户后来失去权限，也不会看不到自己已有的存档。不可见应用始终被排除。
	 * </p>
	 *
	 * @param uid 用户ID
	 * @return 应用列表JSON，元素含 name/appid/url 以及存档数量统计
	 */
	@HttpMethod("GET")
	@HttpPath("/archiveApplist")
	@Adapter
	public ResultDTO archiveApps(@Query("uid") String uid) {
		Set<String> curApps=getVisibleApps(uid);
		if (uid != null && !uid.isEmpty()) {
			// 聊天分类：把用户已有对话的应用一并纳入存档管理范围
			try (PreparedStatement ps = database.prepareStatement("SELECT DISTINCT app FROM chats WHERE uid = ?")) {
				ps.setString(1, uid);
				try (ResultSet rs = ps.executeQuery()) {
					while (rs.next())
						curApps.add(rs.getString(1));
				}
			} catch (SQLException e) {
				getLogger().printStackTrace(e);
			}
		}
		// 统计各应用的进行中/已归档存档数量，供前端展示
		Map<String,int[]> counts=new HashMap<>();
		if (uid != null && !uid.isEmpty()) {
			try (PreparedStatement ps = database.prepareStatement(
				"SELECT app, status, count(1) FROM chats WHERE uid = ? GROUP BY app, status")) {
				ps.setString(1, uid);
				try (ResultSet rs = ps.executeQuery()) {
					while (rs.next()) {
						String appid = rs.getString(1);
						int[] c = counts.get(appid);
						if (c == null)
							counts.put(appid, c = new int[2]);
						if (STATUS_ARCHIVED.equals(rs.getString(2)))
							c[1] += rs.getInt(3);
						else if (STATUS_NORMAL.equals(rs.getString(2)))
							c[0] += rs.getInt(3);
					}
				}
			} catch (SQLException e) {
				getLogger().printStackTrace(e);
			}
		}
		JsonArray ja = new JsonArray();
		for (String appName : curApps) {
			ApplicationAttributes attr = apps.get(appName);
			if (attr == null || attr.isHidden())
				continue;
			String url=attr.url;
			JsonObjectBuilder<JsonObject> jb=JsonBuilder.object().add("name", attr.getName()).add("appid", appName);
			if(url!=null)
				jb.add("url", url);
			int[] c = counts.get(appName);
			jb.add("active", c == null ? 0 : c[0]);
			jb.add("archived", c == null ? 0 : c[1]);
			ja.add(jb.end());
		}
		return new ResultDTO(200, ja);
	}
	/**
	 * HTTP GET端点：提供静态资源文件（如图片、CSS等）。
	 *
	 * @param req 请求对象
	 * @param rep 响应对象
	 */
	@HttpMethod("GET")
	@HttpPath("/resource")
	public void resource(Request req, Response rep) {
		resource.call(req, rep);
	}

	/**
	 * HTTP GET端点：提供语音资源文件。
	 *
	 * @param req 请求对象
	 * @param rep 响应对象
	 */
	@HttpMethod("GET")
	@HttpPath("/voice")
	public void voice(Request req, Response rep) {
		voice.call(req, rep);
	}

	/**
	 * HTTP GET端点：返回chat.js文件。
	 *
	 * @return 包含文件内容的ResultDTO
	 * @throws IOException 如果文件读取失败
	 */
	@HttpMethod("GET")
	@HttpPath("/chat.js")
	@Adapter
	public ResultDTO chatjs() throws IOException {
		return new ResultDTO(200, new File(parent, "chat.js"));
	}
	/**
	 * HTTP GET端点：返回 MCP 访问令牌管理页面。
	 * <p>
	 * 页面通过 {@code /aichat/mcp/token}、{@code /aichat/mcp/usage} 等管理接口完成令牌的创建、停用与消费记录查看。
	 * 用户身份由外部框架通过 URL 查询参数注入，页面不展示，接口也不从请求体读取。
	 * </p>
	 *
	 * @return 包含页面文件的ResultDTO
	 * @throws IOException 文件读取失败
	 */
	@HttpMethod("GET")
	@HttpPath("/mcptoken")
	@Adapter
	public ResultDTO mcpTokenPage() throws IOException {
		return new ResultDTO(200, new File(parent, "mcptoken.html"));
	}

	/**
	 * HTTP端点：把 {@code /aichat/mcp} 及其子路径转发给 MCP 服务端端点。
	 * <p>
	 * MCP 的 JSON-RPC 端点（{@code /aichat/mcp}）与令牌管理接口（{@code /aichat/mcp/token} 等）
	 * 都由 {@link McpServerEndpoint} 按剩余路径分派，因此不需要在 {@code AIServerMain} 单独挂载。
	 * 未启用 MCP 服务端（{@code save/mcp.json} 中 {@code enabled=false}）时返回 404。
	 * </p>
	 *
	 * @param req 请求对象
	 * @param res 响应对象
	 */
	@HttpPath("/mcp")
	public void mcp(Request req, Response res) {
		if (mcpEndpoint == null) {
			res.write(404, "Not Found");
			return;
		}
		mcpEndpoint.call(req, res);
	}

	/**
	 * HTTP端点：把 {@code /aichat/tts} 及其子路径转发给 OpenAI 兼容 TTS 接口套件。
	 * <p>
	 * 对外路径与 OpenAI 官方一致（{@code /v1/audio/speech}、{@code /v1/audio/voices}、
	 * {@code /v1/models}），客户端的 {@code base_url} 填
	 * {@code http://<host>:8999/aichat/tts/v1}；鉴权复用 MCP 访问令牌。
	 * </p>
	 *
	 * @param req 请求对象
	 * @param res 响应对象
	 */
	@HttpPath("/tts")
	public void tts(Request req, Response res) {
		ttsApi.call(req, res);
	}
	@HttpMethod("GET")
	@HttpPath("/ptrpg")
	@Adapter
	public ResultDTO ptrpg() throws IOException {
		return new ResultDTO(200, new File(parent, "ptrpg.html"));
	}
	/**
	 * HTTP GET端点：返回vue.js文件。
	 *
	 * @return 包含文件内容的ResultDTO
	 * @throws IOException 如果文件读取失败
	 */
	@HttpMethod("GET")
	@HttpPath("/vue.js")
	@Adapter
	public ResultDTO vuejs() throws IOException {
		return new ResultDTO(200, new File(parent, "vue.js"));
	}

	/**
	 * HTTP GET端点：返回robots.txt文件。
	 *
	 * @return 包含文件内容的ResultDTO
	 * @throws IOException 如果文件读取失败
	 */
	@HttpMethod("GET")
	@HttpPath("/robots.txt")
	@Adapter
	public ResultDTO robots() throws IOException {
		return new ResultDTO(200, new File(parent, "robots.txt"));
	}

	/**
	 * HTTP GET端点：返回feather.min.js文件。
	 *
	 * @return 包含文件内容的ResultDTO
	 * @throws IOException 如果文件读取失败
	 */
	@HttpMethod("GET")
	@HttpPath("/feather.min.js")
	@Adapter
	public ResultDTO featherjs() throws IOException {
		return new ResultDTO(200, new File(parent, "feather.min.js"));
	}

	/**
	 * HTTP GET端点：返回二维码生成脚本 {@code qrcode.js}（充值弹窗用）。
	 * <p>
	 * 脚本为 Kazuhiko Arase 的 qrcode-generator（MIT），保存在数据目录下，避免依赖外部 CDN。
	 * </p>
	 *
	 * @return 包含文件内容的ResultDTO
	 * @throws IOException 如果文件读取失败
	 */
	@HttpMethod("GET")
	@HttpPath("/qrcode.js")
	@Adapter
	public ResultDTO qrcodejs() throws IOException {
		return new ResultDTO(200, new File(parent, "qrcode.js"));
	}

	/**
	 * HTTP GET端点：返回galgame、trpg、ptrpg、custom四个页面共用的样式表。
	 *
	 * @return 包含文件内容的ResultDTO
	 * @throws IOException 如果文件读取失败
	 */
	@HttpMethod("GET")
	@HttpPath("/chat-common.css")
	@Adapter
	public ResultDTO chatCommonCss() throws IOException {
		return new ResultDTO(200, new File(parent, "chat-common.css"));
	}
	@HttpMethod("GET")
	@HttpPath("/echarts.min.js")
	@Adapter
	public ResultDTO echartsjs() throws IOException {
		return new ResultDTO(200, new File(parent, "echarts.min.js"));
	}
	/**
	 * HTTP GET端点：返回各前端页面共用的模型选择组件脚本（目录树形式）。
	 *
	 * @return 包含文件内容的ResultDTO
	 * @throws IOException 如果文件读取失败
	 */
	@HttpMethod("GET")
	@HttpPath("/modeltree.js")
	@Adapter
	public ResultDTO modelTreeJs() throws IOException {
		return new ResultDTO(200, new File(parent, "modeltree.js"));
	}
	/**
	 * HTTP GET端点：返回各前端页面共用的白天/黑夜模式脚本。
	 *
	 * @return 包含文件内容的ResultDTO
	 * @throws IOException 如果文件读取失败
	 */
	@HttpMethod("GET")
	@HttpPath("/theme.js")
	@Adapter
	public ResultDTO themeJs() throws IOException {
		return new ResultDTO(200, new File(parent, "theme.js"));
	}
	@HttpMethod("GET")
	@HttpPath("/heartbeat.js")
	@Adapter
	public ResultDTO heartbeatJs() throws IOException {
		return new ResultDTO(200, new File(parent, "heartbeat.js"));
	}
	@HttpMethod("GET")
	@HttpPath("/ai-protocol.js")
	@Adapter
	public ResultDTO aiProtocolJs() throws IOException {
		return new ResultDTO(200, new File(parent, "ai-protocol.js"));
	}
	/**
	 * HTTP GET端点：返回前端站点配置 site-config.js。
	 * <p>
	 * 站点域名默认读取数据目录下的 {@code site.json}（{@code "host"} 字段，WebSocket 另可用
	 * {@code "ws_host"} 单独指定），
	 * 也可以用启动参数 {@code --site-host=example.com}（或 {@code -Dsite_host=example.com}）临时覆盖，
	 * 见 {@link SiteConfig}。未配置时下发空域名，前端各页面会自动跟随当前访问域名，
	 * 因此自建部署无需修改任何 HTML。
	 * </p>
	 *
	 * @return 包含配置脚本的ResultDTO
	 */
	@HttpMethod("GET")
	@HttpPath("/site-config.js")
	@Adapter
	public ResultDTO siteConfigJs() {
		ResultDTO res = new ResultDTO(200, SiteConfig.resolve(parent).toScript());
		// 脚本内容保持纯ASCII，Content-Length按字符数计算才不会截断
		res.addHeader(HttpHeaderNames.CONTENT_TYPE, "application/javascript; charset=UTF-8");
		res.addHeader(HttpHeaderNames.CACHE_CONTROL, "no-cache");
		return res;
	}
	@HttpMethod("GET")
	@HttpPath("/ai-ui.css")
	@Adapter
	public ResultDTO aiUiCss() throws IOException {
		return new ResultDTO(200, new File(parent, "ai-ui.css"));
	}
	/**
	 * HTTP GET端点：返回page-common.css（浅色卡片类页面的公共样式）。
	 *
	 * @return 包含文件内容的ResultDTO
	 * @throws IOException 如果文件读取失败
	 */
	@HttpMethod("GET")
	@HttpPath("/page-common.css")
	@Adapter
	public ResultDTO pageCommonCss() throws IOException {
		return new ResultDTO(200, new File(parent, "page-common.css"));
	}
	@HttpMethod("GET")
	@HttpPath("/sidebar.css")
	@Adapter
	public ResultDTO sidebarCss() throws IOException {
		return new ResultDTO(200, new File(parent, "sidebar.css"));
	}
	@HttpMethod("GET")
	@HttpPath("/usage")
	@Adapter
	public ResultDTO usage() throws IOException {
		return new ResultDTO(200, new File(parent, "usage.html"));
	}

	/**
	 * HTTP GET端点：全渠道 Token 消费统计管理页。
	 * <p>
	 * 只对管理员开放，名单由 {@link AdminConfig} 从 {@code -DadminUid=...} 与
	 * {@code save/config/admin.json} 读取。页面本身不访问数据库，数据由
	 * {@code GET /aichat/admin/usage/summary} 提供。
	 * </p>
	 *
	 * @param uid    外部框架注入的用户 ID
	 * @param userId 备用用户 ID 参数（部分部署使用该键名）
	 * @return 管理页文件；非管理员返回 403
	 * @throws IOException 页面文件读取失败
	 */
	@HttpMethod("GET")
	@HttpPath("/admin/usage")
	@Adapter
	public ResultDTO adminUsagePage(@Query("uid") String uid, @Query("userId") String userId) throws IOException {
		String admin = resolveAdminUid(uid, userId);
		if (!AdminConfig.isAdmin(parent, admin)) {
			return new ResultDTO(403,
				"无权限访问：请使用管理员账号打开本页。管理员名单可在 save/config/admin.json 或启动参数 -DadminUid=... 中配置。");
		}
		return new ResultDTO(200, new File(parent, "admin-usage.html"));
	}

	/**
	 * HTTP GET端点：全渠道 Token 消费统计聚合接口。
	 * <p>
	 * 数据全部来自 {@code messages.db}：{@code daily_usage} 给出免费额度与补充配额总量，
	 * {@code paid_usage_record} 给出补充配额的用量类型明细，{@code mcp_tool_call_log}
	 * 按工具名区分 MCP 工具与 TTS 语音两个付费渠道，{@code free_now_usage_record}
	 * 给出免费体验（freeNow）用量。成本按现有换算
	 * （{@link #TOKENS_PER_YUAN} 个 token = 1 元，即 2 元/百万 token）折算。
	 * </p>
	 * <p>
	 * {@code freeNow} 用量单独记账、不参与额度扣减，但会并入总用量与总成本，
	 * 并在返回结果的 {@code freeNow} 段提供明细。
	 * </p>
	 *
	 * @param uid       外部框架注入的用户 ID（仅管理员可用）
	 * @param userId    备用用户 ID 参数
	 * @param startDate 起始日期（yyyy-MM-dd，缺省为最近 30 天前）
	 * @param endDate   结束日期（yyyy-MM-dd，缺省为今天）
	 * @return 统计结果 JSON；非管理员返回 403
	 */
	@HttpMethod("GET")
	@HttpPath("/admin/usage/summary")
	@Adapter
	public ResultDTO adminUsageSummary(@Query("uid") String uid, @Query("userId") String userId,
			@Query("start") String startDate, @Query("end") String endDate) {
		String admin = resolveAdminUid(uid, userId);
		if (!AdminConfig.isAdmin(parent, admin)) {
			return new ResultDTO(403, adminError("无权限访问：需要管理员账号"));
		}
		LocalDate today = LocalDate.now();
		LocalDate start = parseDateOrDefault(startDate, today.minusDays(29));
		LocalDate end = parseDateOrDefault(endDate, today);
		if (start == null || end == null) {
			return new ResultDTO(400, adminError("日期格式错误，应为 yyyy-MM-dd"));
		}
		if (start.isAfter(end)) {
			return new ResultDTO(400, adminError("起始日期不能晚于结束日期"));
		}
		// 防止一次查询跨度过大：超过 366 天时只统计最近 366 天
		if (end.toEpochDay() - start.toEpochDay() >= 366) {
			start = end.minusDays(365);
		}
		try {
			return new ResultDTO(200, buildAdminUsageSummary(start, end));
		} catch (Throwable t) {
			getLogger().printStackTrace(t);
			return new ResultDTO(500, adminError("统计查询失败：" + t));
		}
	}

	/** 管理接口的错误响应。 */
	private static JsonObject adminError(String message) {
		JsonObject json = new JsonObject();
		json.addProperty("ok", false);
		json.addProperty("error", message == null ? "未知错误" : message);
		return json;
	}

	/** 取管理员 uid，过滤外部框架可能注入的占位值。 */
	private static String resolveAdminUid(String uid, String userId) {
		String[] values = { uid, userId };
		for (String value : values) {
			if (value == null) {
				continue;
			}
			String trimmed = value.trim();
			if (!trimmed.isEmpty() && !"undefined".equalsIgnoreCase(trimmed) && !"null".equalsIgnoreCase(trimmed)) {
				return trimmed;
			}
		}
		return null;
	}

	/** 成本换算：与 {@code UsageTracker.calculatePrice()} 的 2 元/百万 token 保持一致。 */
	private static double adminCostOf(long tokens) {
		return tokens <= 0 ? 0d : tokens / (double) TOKENS_PER_YUAN;
	}

	/** 渠道聚合桶：[0]=MCP 工具 token，[1]=MCP 调用次数，[2]=TTS token，[3]=TTS 调用次数。 */
	private static void accumulateAdminChannel(Map<String, long[]> map, String key, boolean tts, long cost,
			boolean success) {
		long[] slot = map.get(key);
		if (slot == null) {
			slot = new long[4];
			map.put(key, slot);
		}
		if (tts) {
			slot[2] += cost;
			if (success) {
				slot[3]++;
			}
		} else {
			slot[0] += cost;
			if (success) {
				slot[1]++;
			}
		}
	}

	/** 单个渠道的统计对象。 */
	private static JsonObject adminChannelJson(String name, long tokens, long calls) {
		JsonObject json = new JsonObject();
		json.addProperty("channel", name);
		json.addProperty("tokens", tokens);
		json.addProperty("cost", adminCostOf(tokens));
		json.addProperty("calls", calls);
		return json;
	}

	/** 判断 SQLite 表是否存在（MCP 服务端未启用时没有调用日志表）。 */
	private boolean tableExists(String table) throws SQLException {
		String sql = "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?";
		try (PreparedStatement stmt = database.prepareStatement(sql)) {
			stmt.setString(1, table);
			try (ResultSet rs = stmt.executeQuery()) {
				return rs.next();
			}
		}
	}

	/**
	 * 汇总指定日期范围内的全渠道消费。
	 * <p>
	 * 渠道拆分口径：{@code daily_usage} 的 {@code free_used} 全部算网页对话；
	 * {@code paid_used} 同时包含网页补充配额与 MCP/TTS 扣费，因此网页渠道的 token
	 * 用 {@code free + paid - MCP - TTS} 反推（不会为负）。{@code mcp_tool_call_log}
	 * 里 {@code tool = tts_speech} 的归为 TTS 语音，其余工具归为 MCP 工具。
	 * </p>
	 * <p>
	 * {@code freeNow} 应用的用量单独记在 {@code free_now_usage_record}：不扣额度，
	 * 但会并入总用量与总成本，同时在返回结果的 {@code freeNow} 段提供明细。
	 * </p>
	 *
	 * @param start 起始日期
	 * @param end   结束日期（含）
	 * @return 汇总 JSON
	 * @throws SQLException 查询失败
	 */
	private synchronized JsonObject buildAdminUsageSummary(LocalDate start, LocalDate end) throws SQLException {
		String startText = start.format(DateTimeFormatter.ISO_LOCAL_DATE);
		String endText = end.format(DateTimeFormatter.ISO_LOCAL_DATE);
		ZoneId zone = ZoneId.systemDefault();
		long fromMs = start.atStartOfDay(zone).toInstant().toEpochMilli();
		long toMs = end.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();

		// 每日免费额度 / 补充配额总量
		Map<String, long[]> dailyByDate = new LinkedHashMap<>();
		String dailySql = "SELECT date, SUM(free_used) AS free, SUM(paid_used) AS paid FROM daily_usage"
				+ " WHERE date >= ? AND date <= ? GROUP BY date";
		try (PreparedStatement stmt = database.prepareStatement(dailySql)) {
			stmt.setString(1, startText);
			stmt.setString(2, endText);
			try (ResultSet rs = stmt.executeQuery()) {
				while (rs.next()) {
					dailyByDate.put(rs.getString("date"),
							new long[] { rs.getLong("free"), rs.getLong("paid") });
				}
			}
		}

		// 每用户的免费额度 / 补充配额总量
		Map<String, long[]> usageByUser = new LinkedHashMap<>();
		String userSql = "SELECT user_id AS uid, SUM(free_used) AS free, SUM(paid_used) AS paid"
				+ " FROM daily_usage WHERE date >= ? AND date <= ? GROUP BY user_id";
		try (PreparedStatement stmt = database.prepareStatement(userSql)) {
			stmt.setString(1, startText);
			stmt.setString(2, endText);
			try (ResultSet rs = stmt.executeQuery()) {
				while (rs.next()) {
					String uid = rs.getString("uid");
					usageByUser.put(uid == null ? "" : uid,
							new long[] { rs.getLong("free"), rs.getLong("paid") });
				}
			}
		}

		// 免费体验（freeNow）：不扣额度但计入总用量；单独一张表，和计费数据分开
		long freeNowEvents = 0L;
		long freeNowUsers = 0L;
		Map<String, long[]> freeNowByDate = new LinkedHashMap<>();
		Set<String> freeNowActiveUsers = new HashSet<>();
		JsonArray freeNowTypes = new JsonArray();
		JsonArray freeNowUsersJson = new JsonArray();
		if (tableExists("free_now_usage_record")) {
			String totalSql = "SELECT COUNT(*) AS events, COUNT(DISTINCT user_id) AS users"
					+ " FROM free_now_usage_record WHERE date >= ? AND date <= ?";
			try (PreparedStatement stmt = database.prepareStatement(totalSql)) {
				stmt.setString(1, startText);
				stmt.setString(2, endText);
				try (ResultSet rs = stmt.executeQuery()) {
					if (rs.next()) {
						freeNowEvents = rs.getLong("events");
						freeNowUsers = rs.getLong("users");
					}
				}
			}
			String freeNowDailySql = "SELECT date, SUM(tokens) AS tokens FROM free_now_usage_record"
					+ " WHERE date >= ? AND date <= ? GROUP BY date";
			try (PreparedStatement stmt = database.prepareStatement(freeNowDailySql)) {
				stmt.setString(1, startText);
				stmt.setString(2, endText);
				try (ResultSet rs = stmt.executeQuery()) {
					while (rs.next()) {
						freeNowByDate.put(rs.getString("date"), new long[] { rs.getLong("tokens") });
					}
				}
			}
			String freeNowTypeSql = "SELECT usage_type, SUM(tokens) AS tokens, COUNT(*) AS cnt"
					+ " FROM free_now_usage_record WHERE date >= ? AND date <= ?"
					+ " GROUP BY usage_type ORDER BY SUM(tokens) DESC LIMIT 50";
			try (PreparedStatement stmt = database.prepareStatement(freeNowTypeSql)) {
				stmt.setString(1, startText);
				stmt.setString(2, endText);
				try (ResultSet rs = stmt.executeQuery()) {
					while (rs.next()) {
						String type = rs.getString("usage_type");
						long tokens = rs.getLong("tokens");
						JsonObject item = new JsonObject();
						item.addProperty("type", type == null || type.isEmpty() ? UsageIntf.DEFAULT_USAGE_NAME : type);
						item.addProperty("tokens", tokens);
						item.addProperty("count", rs.getLong("cnt"));
						item.addProperty("cost", adminCostOf(tokens));
						freeNowTypes.add(item);
					}
				}
			}
			String freeNowUserSql = "SELECT user_id AS uid, SUM(tokens) AS tokens, COUNT(*) AS cnt"
					+ " FROM free_now_usage_record WHERE date >= ? AND date <= ?"
					+ " GROUP BY user_id";
			List<JsonObject> freeNowUserList = new ArrayList<>();
			try (PreparedStatement stmt = database.prepareStatement(freeNowUserSql)) {
				stmt.setString(1, startText);
				stmt.setString(2, endText);
				try (ResultSet rs = stmt.executeQuery()) {
					while (rs.next()) {
						String uid = rs.getString("uid");
						uid = uid == null ? "" : uid;
						freeNowActiveUsers.add(uid);
						long tokens = rs.getLong("tokens");
						JsonObject item = new JsonObject();
						item.addProperty("uid", uid.isEmpty() ? "未记录用户" : uid);
						item.addProperty("tokens", tokens);
						item.addProperty("events", rs.getLong("cnt"));
						item.addProperty("cost", adminCostOf(tokens));
						freeNowUserList.add(item);
					}
				}
			}
			freeNowUserList.sort((a, b) -> Long.compare(b.get("tokens").getAsLong(), a.get("tokens").getAsLong()));
			int freeNowUserLimit = Math.min(50, freeNowUserList.size());
			for (int i = 0; i < freeNowUserLimit; i++) {
				freeNowUsersJson.add(freeNowUserList.get(i));
			}
		}

		// MCP / TTS 渠道：同一张调用日志按工具名区分；表不存在时按 0 处理
		Map<String, long[]> channelByDate = new LinkedHashMap<>();
		Map<String, long[]> channelByUser = new LinkedHashMap<>();
		long mcpCalls = 0L;
		long ttsCalls = 0L;
		if (tableExists("mcp_tool_call_log")) {
			String logSql = "SELECT uid, tool, cost, ok, created_at FROM mcp_tool_call_log"
					+ " WHERE created_at >= ? AND created_at < ?";
			try (PreparedStatement stmt = database.prepareStatement(logSql)) {
				stmt.setLong(1, fromMs);
				stmt.setLong(2, toMs);
				try (ResultSet rs = stmt.executeQuery()) {
					while (rs.next()) {
						String uid = rs.getString("uid");
						boolean tts = TtsApiEndpoint.TOOL_NAME.equals(rs.getString("tool"));
						boolean success = rs.getInt("ok") != 0;
						long cost = Math.max(0L, rs.getLong("cost"));
						long createdAt = rs.getLong("created_at");
						String day = Instant.ofEpochMilli(createdAt).atZone(zone).toLocalDate()
								.format(DateTimeFormatter.ISO_LOCAL_DATE);
						accumulateAdminChannel(channelByDate, day, tts, cost, success);
						if (uid != null && !uid.trim().isEmpty()) {
							accumulateAdminChannel(channelByUser, uid.trim(), tts, cost, success);
						}
						if (success) {
							if (tts) {
								ttsCalls++;
							} else {
								mcpCalls++;
							}
						}
					}
				}
			}
		}

		// 按天组装：网页 = 免费 + 补充配额 - MCP - TTS；已计费总额取两者较大值；总用量再加 freeNow
		JsonArray dailyArray = new JsonArray();
		long totalFree = 0L;
		long totalPaid = 0L;
		long totalMcp = 0L;
		long totalTts = 0L;
		long totalFreeNow = 0L;
		for (LocalDate date = start; !date.isAfter(end); date = date.plusDays(1)) {
			String key = date.format(DateTimeFormatter.ISO_LOCAL_DATE);
			long[] usage = dailyByDate.get(key);
			long free = usage == null ? 0L : usage[0];
			long paid = usage == null ? 0L : usage[1];
			long[] channel = channelByDate.get(key);
			long mcp = channel == null ? 0L : channel[0];
			long tts = channel == null ? 0L : channel[2];
			long[] freeNowSlot = freeNowByDate.get(key);
			long freeNow = freeNowSlot == null ? 0L : freeNowSlot[0];
			long webTokens = Math.max(0L, free + paid - mcp - tts);
			long chargedTokens = Math.max(free + paid, mcp + tts);
			long totalTokens = chargedTokens + freeNow;
			JsonObject item = new JsonObject();
			item.addProperty("date", key);
			item.addProperty("web", webTokens);
			item.addProperty("mcp", mcp);
			item.addProperty("tts", tts);
			item.addProperty("freeNow", freeNow);
			item.addProperty("charged", chargedTokens);
			item.addProperty("total", totalTokens);
			item.addProperty("cost", adminCostOf(totalTokens));
			dailyArray.add(item);
			totalFree += free;
			totalPaid += paid;
			totalMcp += mcp;
			totalTts += tts;
			totalFreeNow += freeNow;
		}

		long webTokens = Math.max(0L, totalFree + totalPaid - totalMcp - totalTts);
		long chargedTokens = Math.max(totalFree + totalPaid, totalMcp + totalTts);
		long totalTokens = chargedTokens + totalFreeNow;

		JsonObject totals = new JsonObject();
		totals.addProperty("tokens", totalTokens);
		totals.addProperty("cost", adminCostOf(totalTokens));
		totals.addProperty("chargedTokens", chargedTokens);
		totals.addProperty("chargedCost", adminCostOf(chargedTokens));
		totals.addProperty("freeNowTokens", totalFreeNow);
		totals.addProperty("freeNowCost", adminCostOf(totalFreeNow));
		totals.addProperty("freeNowEvents", freeNowEvents);
		totals.addProperty("freeNowUsers", freeNowUsers);
		totals.addProperty("freeTokens", totalFree);
		totals.addProperty("paidTokens", totalPaid);
		totals.addProperty("webTokens", webTokens);
		totals.addProperty("mcpTokens", totalMcp);
		totals.addProperty("ttsTokens", totalTts);
		totals.addProperty("mcpCalls", mcpCalls);
		totals.addProperty("ttsCalls", ttsCalls);
		Set<String> activeUsers = new HashSet<>(usageByUser.keySet());
		activeUsers.addAll(channelByUser.keySet());
		activeUsers.addAll(freeNowActiveUsers);
		totals.addProperty("users", activeUsers.size());

		JsonArray channels = new JsonArray();
		channels.add(adminChannelJson("网页对话", webTokens, 0L));
		channels.add(adminChannelJson("MCP 工具", totalMcp, mcpCalls));
		channels.add(adminChannelJson("TTS 语音", totalTts, ttsCalls));
		channels.add(adminChannelJson("免费体验（freeNow）", totalFreeNow, 0L));

		// 用户排行：row = [网页, MCP, TTS, 合计, MCP 调用数, TTS 调用数]
		Map<String, long[]> userRows = new LinkedHashMap<>();
		for (Map.Entry<String, long[]> entry : usageByUser.entrySet()) {
			String uid = entry.getKey();
			long free = entry.getValue()[0];
			long paid = entry.getValue()[1];
			long[] channel = channelByUser.get(uid);
			long mcp = channel == null ? 0L : channel[0];
			long tts = channel == null ? 0L : channel[2];
			long[] row = new long[6];
			row[0] = Math.max(0L, free + paid - mcp - tts);
			row[1] = mcp;
			row[2] = tts;
			row[3] = Math.max(free + paid, mcp + tts);
			row[4] = channel == null ? 0L : channel[1];
			row[5] = channel == null ? 0L : channel[3];
			userRows.put(uid, row);
		}
		for (Map.Entry<String, long[]> entry : channelByUser.entrySet()) {
			String uid = entry.getKey();
			if (userRows.containsKey(uid)) {
				continue;
			}
			long[] channel = entry.getValue();
			long[] row = new long[6];
			row[1] = channel[0];
			row[2] = channel[2];
			row[3] = channel[0] + channel[2];
			row[4] = channel[1];
			row[5] = channel[3];
			userRows.put(uid, row);
		}
		List<Map.Entry<String, long[]>> sortedUsers = new ArrayList<>(userRows.entrySet());
		sortedUsers.sort((a, b) -> Long.compare(b.getValue()[3], a.getValue()[3]));
		JsonArray usersArray = new JsonArray();
		int userLimit = Math.min(50, sortedUsers.size());
		for (int i = 0; i < userLimit; i++) {
			Map.Entry<String, long[]> entry = sortedUsers.get(i);
			String uid = entry.getKey();
			long[] row = entry.getValue();
			JsonObject item = new JsonObject();
			item.addProperty("uid", uid == null || uid.isEmpty() ? "未记录用户" : uid);
			item.addProperty("webTokens", row[0]);
			item.addProperty("mcpTokens", row[1]);
			item.addProperty("ttsTokens", row[2]);
			item.addProperty("tokens", row[3]);
			item.addProperty("cost", adminCostOf(row[3]));
			item.addProperty("mcpCalls", row[4]);
			item.addProperty("ttsCalls", row[5]);
			usersArray.add(item);
		}

		// 用量类型明细：paid_usage_record 是补充配额明细；免费额度没有类型拆分
		JsonArray types = new JsonArray();
		String typeSql = "SELECT usage_type, SUM(tokens) AS tokens, COUNT(*) AS cnt FROM paid_usage_record"
				+ " WHERE date >= ? AND date <= ? GROUP BY usage_type ORDER BY SUM(tokens) DESC LIMIT 50";
		try (PreparedStatement stmt = database.prepareStatement(typeSql)) {
			stmt.setString(1, startText);
			stmt.setString(2, endText);
			try (ResultSet rs = stmt.executeQuery()) {
				while (rs.next()) {
					String type = rs.getString("usage_type");
					long tokens = rs.getLong("tokens");
					JsonObject item = new JsonObject();
					item.addProperty("type", type == null || type.isEmpty() ? UsageIntf.DEFAULT_USAGE_NAME : type);
					item.addProperty("tokens", tokens);
					item.addProperty("count", rs.getLong("cnt"));
					item.addProperty("cost", adminCostOf(tokens));
					types.add(item);
				}
			}
		}

		// 免费体验（freeNow）专属明细：每日、类型、用户
		JsonObject freeNow = new JsonObject();
		freeNow.addProperty("tokens", totalFreeNow);
		freeNow.addProperty("cost", adminCostOf(totalFreeNow));
		freeNow.addProperty("userCount", freeNowUsers);
		freeNow.addProperty("eventCount", freeNowEvents);
		JsonArray freeNowDaily = new JsonArray();
		for (LocalDate date = start; !date.isAfter(end); date = date.plusDays(1)) {
			String key = date.format(DateTimeFormatter.ISO_LOCAL_DATE);
			long[] slot = freeNowByDate.get(key);
			long tokens = slot == null ? 0L : slot[0];
			JsonObject item = new JsonObject();
			item.addProperty("date", key);
			item.addProperty("tokens", tokens);
			item.addProperty("cost", adminCostOf(tokens));
			freeNowDaily.add(item);
		}
		freeNow.add("daily", freeNowDaily);
		freeNow.add("types", freeNowTypes);
		freeNow.add("users", freeNowUsersJson);

		JsonObject result = new JsonObject();
		result.addProperty("ok", true);
		result.addProperty("start", startText);
		result.addProperty("end", endText);
		result.addProperty("days", (int) (end.toEpochDay() - start.toEpochDay() + 1));
		result.addProperty("tokensPerYuan", TOKENS_PER_YUAN);
		result.add("totals", totals);
		result.add("channels", channels);
		result.add("daily", dailyArray);
		result.add("users", usersArray);
		result.add("types", types);
		result.add("freeNow", freeNow);
		return result;
	}

	/**
	 * HTTP GET端点：返回aiindex.html文件（主页）。
	 *
	 * @return 包含文件内容的ResultDTO
	 * @throws IOException 如果文件读取失败
	 */
	@HttpMethod("GET")
	@HttpPath("/index")
	@Adapter
	public ResultDTO indexHtm() throws IOException {
		return new ResultDTO(200, new File(parent, "aiindex.html"));
	}
	@HttpMethod("GET")
	@HttpPath("/aipaintindex")
	@Adapter
	public ResultDTO aiPaintIndex() throws IOException {
		return new ResultDTO(200, new File(parent, "paintindex.html"));
	}

	/**
	 * HTTP GET端点：返回chat.html文件（对话页面）。
	 *
	 * @return 包含文件内容的ResultDTO
	 * @throws IOException 如果文件读取失败
	 */
	@HttpMethod("GET")
	@HttpPath("/aichat")
	@Adapter
	public ResultDTO chat() throws IOException {
		return new ResultDTO(200, new File(parent, "chat.html"));
	}
	@HttpMethod("GET")
	@HttpPath("/pricing")
	@Adapter
	public ResultDTO pricing() throws IOException {
		return new ResultDTO(200, new File(parent, "pricing.html"));
	}
	/**
	 * HTTP GET端点：返回galgame.html文件（Galgame风格页面）。
	 *
	 * @return 包含文件内容的ResultDTO
	 * @throws IOException 如果文件读取失败
	 */
	@HttpMethod("GET")
	@HttpPath("/aigal")
	@Adapter
	public ResultDTO aigal() throws IOException {
		return new ResultDTO(200, new File(parent, "galgame.html"));
	}

	/**
	 * HTTP GET端点：世界模型演出页面（基于 galgame.html 的立绘/背景/对话协议）。
	 * <p>默认应用 fengxiworld，可用 ?app=应用目录名 覆盖；用户 ID 用 ?uid=... 传入。</p>
	 */
	@HttpMethod("GET")
	@HttpPath("/aiworld")
	@Adapter
	public ResultDTO aiworld() throws IOException {
		return new ResultDTO(200, new File(parent, "world.html"));
	}

	/**
	 * HTTP GET端点：返回trpg.html文件（TRPG风格页面）。
	 *
	 * @return 包含文件内容的ResultDTO
	 * @throws IOException 如果文件读取失败
	 */
	@HttpMethod("GET")
	@HttpPath("/aitrpg")
	@Adapter
	public ResultDTO aitrpg() throws IOException {
		return new ResultDTO(200, new File(parent, "trpg.html"));
	}
	@HttpMethod("GET")
	@HttpPath("/agentedit")
	@Adapter
	public ResultDTO agentedit() throws IOException {
		return new ResultDTO(200, new File(parent, "agentedit.html"));
	}
	@HttpMethod("GET")
	@HttpPath("/custom")
	@Adapter
	public ResultDTO custom() throws IOException {
		return new ResultDTO(200, new File(parent, "custom.html"));
	}

	/**
	 * HTTP GET端点：返回独立的 GPT 图像生成页面（{@code gptimage.html}）。
	 *
	 * @return 包含页面文件的 ResultDTO
	 * @throws IOException 如果文件读取失败
	 */
	@HttpMethod("GET")
	@HttpPath("/gptimage")
	@Adapter
	public ResultDTO gptImagePage() throws IOException {
		return new ResultDTO(200, new File(parent, "gptimage.html"));
	}

	/**
	 * HTTP POST端点：直接用当前网页账户生成 GPT 图像。
	 * <p>
	 * 请求体为 JSON：{@code uid}、{@code prompt}、{@code speed}、{@code quality}、
	 * {@code long_edge}、{@code aspect_ratio}、{@code n}、{@code compression}、
	 * {@code transparent}，以及可选的 {@code references}（data URL 数组）。
	 * 成功后按实际用量扣当前账户配额，图片写入绘画对象存储并返回图片 id。
	 * </p>
	 *
	 * @param req 原始请求（读取 JSON body）
	 * @param res 原始响应
	 */
	@HttpMethod("POST")
	@HttpPath("/gptimage/generate")
	public void gptImageGenerate(Request req, Response res) {
		try {
			String body = req.getBody() == null ? "" : req.getBody().toString(StandardCharsets.UTF_8);
			JsonObject jo;
			try {
				jo = JsonParser.parseString(body).getAsJsonObject();
			} catch (RuntimeException ex) {
				writeGptImageJson(res, 400, gptImageError("请求格式错误"));
				return;
			}
			// uid 优先取 URL 查询参数（与记录查询一致），没有再退回 JSON body
			Map<String, String> query = req.getQuery();
			String uid = query == null ? null : query.get("uid");
			if (uid == null || uid.trim().isEmpty()) {
				uid = query == null ? null : query.get("userId");
			}
			if (uid == null || uid.trim().isEmpty()) {
				uid = JsonConfig.getNonBlankString(jo, "uid", "");
			}
			uid = uid == null ? "" : uid.trim();
			if (uid.isEmpty()) {
				uid = "undefined";
			}
			String prompt = JsonConfig.getNonBlankString(jo, "prompt", "").trim();
			if (prompt.isEmpty()) {
				writeGptImageJson(res, 400, gptImageError("请填写画面提示词"));
				return;
			}
			GptImageGenerator generator = new GptImageGenerator();
			if (!generator.isConfigured()) {
				writeGptImageJson(res, 503, gptImageError("图像服务未配置"));
				return;
			}
			GptImageGenerator.Options options;
			try {
				options = GptImageMcp.parseOptions(jo, generator);
			} catch (IllegalArgumentException ex) {
				writeGptImageJson(res, 400, gptImageError(ex.getMessage()));
				return;
			}
			List<GptImageGenerator.InputImage> references;
			try {
				references = parseGptImageReferences(jo);
			} catch (IllegalArgumentException ex) {
				writeGptImageJson(res, 400, gptImageError(ex.getMessage()));
				return;
			}
			boolean smartReference = JsonConfig.getBool(jo, "smart_reference", true);
			if (painterStorage == null) {
				writeGptImageJson(res, 503, gptImageError("图片存储未启用"));
				return;
			}
			// 先落一条 pending 记录：页面中途关闭/失败也能在下次打开时看到
			long recordId = insertGptImageRecord(uid, prompt, buildGptImageRecordOptions(jo, smartReference));
			// 额度预检：OpenAI 固定按张计费时按单张配额 × 张数检查；其它情况只要求还有余额
			int needed = (int) Math.ceil(generator.getRelayTotalQuota(options.model, options.size, options.quality,
					Math.max(1, options.n), references.size()));
			String today = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);
			int freeRemaining = Math.max(0, getUserFreeLimit(uid) - getDailyFreeUsed(uid, today));
			int paidBalance = getPaidBalance(uid);
			if (needed > 0 ? freeRemaining + paidBalance < needed : freeRemaining + paidBalance <= 0) {
				finishGptImageRecord(recordId, "failed", null, 0, "配额不足，无法生成");
				writeGptImageJson(res, 402, gptImageError("配额不足，无法生成"));
				return;
			}
			List<UsageIntf<?>> usages = new ArrayList<>();
			if (smartReference) {
				Map<String, String> builtIns = loadPainterReferenceImages();
				if (!builtIns.isEmpty()) {
					try {
						GptImageMcp agent = new GptImageMcp(generator, painterStorage, builtIns, true, false, false);
						GptImageMcp.AgentResult resolved = agent.resolveAgentReferences(prompt, references,
								usages::add);
						prompt = resolved.prompt;
						references = resolved.inputs;
					} catch (Throwable ex) {
						int failedCharge = chargeGptImageUsage(uid, usages);
						finishGptImageRecord(recordId, "failed", null, failedCharge, "参考图处理失败");
						getLogger().printStackTrace(ex);
						writeGptImageJson(res, 500, gptImageError("参考图处理失败，请稍后重试。"));
						return;
					}
				}
			}
			GptImageGenerator.Result result;
			try {
				if (references.isEmpty()) {
					result = generator.generate(prompt, options, usages::add);
				} else {
					result = generator.edit(references, null, prompt, options, usages::add);
				}
			} catch (GptImageGenerator.GptImageApiException ex) {
				// 具体接口信息只记服务端日志，页面只给用户看通用失败提示
				int failedCharge = chargeGptImageUsage(uid, usages);
				finishGptImageRecord(recordId, "failed", null, failedCharge, "图片生成失败");
				getLogger().warning("GPT 图像生成失败：" + ex.getMessage());
				writeGptImageJson(res, 502, gptImageError("图片生成失败，请稍后重试。"));
				return;
			} catch (Throwable ex) {
				int failedCharge = chargeGptImageUsage(uid, usages);
				finishGptImageRecord(recordId, "failed", null, failedCharge, "生成失败");
				getLogger().printStackTrace(ex);
				writeGptImageJson(res, 500, gptImageError("生成失败，请稍后重试。"));
				return;
			}
			List<String> imageIds = new ArrayList<>();
			try {
				for (GptImageGenerator.ImageResult image : result.images) {
					String id = painterStorage.uploadIfNotExists(image.data, options.extension(), usages::add);
					imageIds.add(id);
				}
			} catch (Throwable ex) {
				int failedCharge = chargeGptImageUsage(uid, usages);
				finishGptImageRecord(recordId, "failed", imageIds, failedCharge, "图片保存失败");
				getLogger().printStackTrace(ex);
				writeGptImageJson(res, 500, gptImageError("图片保存失败，请稍后重试。"));
				return;
			}
			int charged = chargeGptImageUsage(uid, usages);
			finishGptImageRecord(recordId, "success", imageIds, charged, null);
			JsonObject reply = new JsonObject();
			reply.addProperty("code", 0);
			reply.addProperty("charged", charged);
			JsonArray images = new JsonArray();
			for (String id : imageIds) {
				images.add(id);
			}
			reply.add("images", images);
			writeGptImageJson(res, 200, reply);
		} catch (Throwable ex) {
			getLogger().printStackTrace(ex);
			writeGptImageJson(res, 500, gptImageError("生成失败，请稍后重试。"));
		}
	}

	/**
	 * HTTP GET端点：读取当前账户最近的 GPT 图像生成记录。
	 * <p>
	 * 返回 {@code {code:0, records:[...]}}；记录只包含提示词、图片 id、扣除配额、
	 * 用户参数与时间，不包含接口来源或模型信息。
	 * </p>
	 *
	 * @param req 原始请求（读取 uid 查询参数）
	 * @param res 原始响应
	 */
	@HttpMethod("GET")
	@HttpPath("/gptimage/history")
	public void gptImageHistory(Request req, Response res) {
		try {
			Map<String, String> query = req.getQuery();
			String uid = query == null ? null : query.get("uid");
			if (uid == null || uid.trim().isEmpty()) {
				uid = "undefined";
			}
			JsonObject reply = new JsonObject();
			reply.addProperty("code", 0);
			reply.add("records", listGptImageRecords(uid.trim(), 40));
			writeGptImageJson(res, 200, reply);
		} catch (Throwable ex) {
			getLogger().printStackTrace(ex);
			writeGptImageJson(res, 500, gptImageError("记录读取失败，请稍后重试。"));
		}
	}

	/** 解析页面提交的 data URL 参考图。 */
	private static List<GptImageGenerator.InputImage> parseGptImageReferences(JsonObject jo) {
		List<GptImageGenerator.InputImage> references = new ArrayList<>();
		if (!jo.has("references") || jo.get("references").isJsonNull()) {
			return references;
		}
		JsonElement element = jo.get("references");
		if (!element.isJsonArray()) {
			throw new IllegalArgumentException("参考图格式错误");
		}
		JsonArray array = element.getAsJsonArray();
		if (array.size() > GptImageGenerator.MAX_REFERENCE_IMAGES) {
			throw new IllegalArgumentException("参考图最多 " + GptImageGenerator.MAX_REFERENCE_IMAGES + " 张");
		}
		for (int i = 0; i < array.size(); i++) {
			JsonElement item = array.get(i);
			if (item == null || !item.isJsonPrimitive()) {
				throw new IllegalArgumentException("第 " + (i + 1) + " 张参考图格式错误");
			}
			String value = item.getAsString().trim();
			if (!value.startsWith("data:")) {
				throw new IllegalArgumentException("第 " + (i + 1) + " 张参考图不是 data URL");
			}
			int comma = value.indexOf(',');
			if (comma < 0) {
				throw new IllegalArgumentException("第 " + (i + 1) + " 张参考图格式错误");
			}
			String meta = value.substring(5, comma);
			int semicolon = meta.indexOf(';');
			String mime = semicolon >= 0 ? meta.substring(0, semicolon) : "image/png";
			if (!mime.toLowerCase().startsWith("image/")) {
				throw new IllegalArgumentException("第 " + (i + 1) + " 张参考图不是图片");
			}
			byte[] data;
			try {
				data = java.util.Base64.getDecoder().decode(value.substring(comma + 1));
			} catch (IllegalArgumentException ex) {
				throw new IllegalArgumentException("第 " + (i + 1) + " 张参考图解码失败");
			}
			if (data.length == 0) {
				throw new IllegalArgumentException("第 " + (i + 1) + " 张参考图为空");
			}
			if (data.length > GptImageGenerator.MAX_REFERENCE_IMAGE_BYTES) {
				throw new IllegalArgumentException("第 " + (i + 1) + " 张参考图超过 "
						+ (GptImageGenerator.MAX_REFERENCE_IMAGE_BYTES / (1024 * 1024)) + "MB 上限");
			}
			references.add(new GptImageGenerator.InputImage(data,
					"reference-" + (i + 1) + gptImageExtension(mime), mime));
		}
		return references;
	}

	/** 参考图 MIME 对应的扩展名。 */
	private static String gptImageExtension(String mime) {
		String lower = mime == null ? "" : mime.toLowerCase();
		if (lower.contains("jpeg") || lower.contains("jpg")) {
			return ".jpg";
		}
		if (lower.contains("webp")) {
			return ".webp";
		}
		if (lower.contains("gif")) {
			return ".gif";
		}
		return ".png";
	}

	/** 页面接口的错误 JSON。 */
	private static JsonObject gptImageError(String message) {
		JsonObject error = new JsonObject();
		error.addProperty("code", -1);
		error.addProperty("message", message == null ? "请求失败" : message);
		return error;
	}

	/** 页面接口写 JSON 响应。 */
	private static void writeGptImageJson(Response res, int status, JsonObject body) {
		res.setHeader("Content-Type", "application/json; charset=utf-8");
		res.setHeader("Cache-Control", "no-store");
		res.write(status, body.toString());
	}

	/** 结算页面生成产生的账户配额；返回实际扣除值。 */
	private int chargeGptImageUsage(String uid, List<UsageIntf<?>> usages) {
		int charged = 0;
		if (usages != null) {
			for (UsageIntf<?> usage : usages) {
				if (usage == null) {
					continue;
				}
				double tokens = usage.getEquivantTokens();
				if (tokens > 0d && !Double.isNaN(tokens) && !Double.isInfinite(tokens)) {
					charged += (int) Math.ceil(tokens);
				}
			}
		}
		if (charged > 0 && uid != null && !uid.isEmpty()) {
			consumeTokens(uid, charged, null, "GPT 图像生成");
		}
		return charged;
	}

	/** 页面生成记录里保存的用户参数；不写接口来源、模型名等内部信息。 */
	private static JsonObject buildGptImageRecordOptions(JsonObject jo, boolean smartReference) {
		JsonObject options = new JsonObject();
		options.addProperty("speed", JsonConfig.getNonBlankString(jo, "speed", "fast"));
		options.addProperty("quality", JsonConfig.getNonBlankString(jo, "quality", "high"));
		options.addProperty("aspect_ratio", JsonConfig.getNonBlankString(jo, "aspect_ratio", "1:1"));
		options.addProperty("long_edge", JsonConfig.getInt(jo, "long_edge", 1280));
		options.addProperty("n", JsonConfig.getInt(jo, "n", 1));
		options.addProperty("compression", JsonConfig.getNonBlankString(jo, "compression", "none"));
		options.addProperty("transparent", JsonConfig.getBool(jo, "transparent", false));
		options.addProperty("smart_reference", smartReference);
		return options;
	}

	/** 页面生成开始时插入 pending 记录，返回记录 id；失败返回 -1。 */
	private long insertGptImageRecord(String uid, String prompt, JsonObject options) {
		String sql = "INSERT INTO gpt_image_record (user_id, prompt, images, charged, options, status, created_at)"
				+ " VALUES (?, ?, ?, ?, ?, ?, ?)";
		try (PreparedStatement ps = database.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
			ps.setString(1, uid);
			ps.setString(2, prompt);
			ps.setString(3, "[]");
			ps.setInt(4, 0);
			ps.setString(5, options == null ? "{}" : options.toString());
			ps.setString(6, "pending");
			ps.setLong(7, System.currentTimeMillis());
			ps.executeUpdate();
			try (ResultSet keys = ps.getGeneratedKeys()) {
				if (keys.next()) {
					return keys.getLong(1);
				}
			}
		} catch (SQLException ex) {
			getLogger().printStackTrace(ex);
		}
		return -1L;
	}

	/** 完成或失败时更新页面生成记录。 */
	private void finishGptImageRecord(long recordId, String status, List<String> imageIds, int charged,
			String error) {
		if (recordId <= 0L) {
			return;
		}
		JsonArray images = new JsonArray();
		if (imageIds != null) {
			for (String id : imageIds) {
				images.add(id);
			}
		}
		String sql = "UPDATE gpt_image_record SET images = ?, charged = ?, status = ?, error = ?, updated_at = ?"
				+ " WHERE id = ?";
		try (PreparedStatement ps = database.prepareStatement(sql)) {
			ps.setString(1, images.toString());
			ps.setInt(2, charged);
			ps.setString(3, status);
			ps.setString(4, error);
			ps.setLong(5, System.currentTimeMillis());
			ps.setLong(6, recordId);
			ps.executeUpdate();
		} catch (SQLException ex) {
			getLogger().printStackTrace(ex);
		}
	}

	/** 旧库补列：status/error/updated_at。 */
	private void ensureGptImageRecordColumns() {
		try {
			if (!hasTableColumn("gpt_image_record", "status")) {
				executeSql("ALTER TABLE gpt_image_record ADD COLUMN status TEXT NOT NULL DEFAULT 'success'");
			}
			if (!hasTableColumn("gpt_image_record", "error")) {
				executeSql("ALTER TABLE gpt_image_record ADD COLUMN error TEXT");
			}
			if (!hasTableColumn("gpt_image_record", "updated_at")) {
				executeSql("ALTER TABLE gpt_image_record ADD COLUMN updated_at INTEGER");
			}
		} catch (SQLException ex) {
			getLogger().printStackTrace(ex);
		}
	}

	/** 判断表是否已有指定列。 */
	private boolean hasTableColumn(String table, String column) throws SQLException {
		try (Statement st = database.createStatement();
				ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
			while (rs.next()) {
				if (column.equalsIgnoreCase(rs.getString("name"))) {
					return true;
				}
			}
		}
		return false;
	}

	/** 执行一条 DDL。 */
	private void executeSql(String sql) throws SQLException {
		try (Statement st = database.createStatement()) {
			st.execute(sql);
		}
	}

	/** 读取某个账户最近的页面生成记录，按时间倒序。 */
	private JsonArray listGptImageRecords(String uid, int limit) throws SQLException {
		JsonArray records = new JsonArray();
		String sql = "SELECT id, prompt, images, charged, options, status, error, created_at"
				+ " FROM gpt_image_record WHERE user_id = ? ORDER BY created_at DESC LIMIT ?";
		try (PreparedStatement ps = database.prepareStatement(sql)) {
			ps.setString(1, uid);
			ps.setInt(2, Math.max(1, limit));
			try (ResultSet rs = ps.executeQuery()) {
				while (rs.next()) {
					JsonObject item = new JsonObject();
					item.addProperty("id", rs.getLong("id"));
					item.addProperty("prompt", rs.getString("prompt"));
					item.addProperty("charged", rs.getInt("charged"));
					long createdAt = rs.getLong("created_at");
					item.addProperty("createdAt", createdAt);
					String status = rs.getString("status");
					if (status == null || status.trim().isEmpty()) {
						status = "success";
					}
					String error = rs.getString("error");
					if ("pending".equals(status)
							&& System.currentTimeMillis() - createdAt > 30L * 60L * 1000L) {
						// 服务端中途退出等情况下 pending 会一直留着；超过 30 分钟视为中断
						status = "failed";
						if (error == null || error.trim().isEmpty()) {
							error = "生成中断";
						}
					}
					item.addProperty("status", status);
					item.addProperty("error", error == null ? "" : error);
					JsonElement images = parseJsonOrNull(rs.getString("images"));
					if (images != null && images.isJsonArray()) {
						item.add("images", images);
					} else {
						item.add("images", new JsonArray());
					}
					JsonElement options = parseJsonOrNull(rs.getString("options"));
					if (options != null && options.isJsonObject()) {
						item.add("options", options);
					} else {
						item.add("options", new JsonObject());
					}
					records.add(item);
				}
			}
		}
		return records;
	}

	/** 解析数据库里的 JSON 文本；损坏时返回 null。 */
	private static JsonElement parseJsonOrNull(String text) {
		if (text == null || text.trim().isEmpty()) {
			return null;
		}
		try {
			return JsonParser.parseString(text);
		} catch (RuntimeException ex) {
			return null;
		}
	}

	/**
	 * HTTP GET端点：返回painter.html文件（AI绘画页面）。
	 *
	 * @return 包含文件内容的ResultDTO
	 * @throws IOException 如果文件读取失败
	 */
	@HttpMethod("GET")
	@HttpPath("/painter")
	@Adapter
	public ResultDTO painter() throws IOException {
		return painterPage("painterirc");
	}

	/** GPT 绘画与本地绘画共用模板，服务端按入口绑定应用，避免网关改写路径后选错存档。 */
	@HttpMethod("GET")
	@HttpPath("/painter-gpt")
	@Adapter
	public ResultDTO gptPainter() throws IOException {
		return painterPage("gptpainter");
	}

	private ResultDTO painterPage(String appId) throws IOException {
		String html = FileUtil.readString(new File(parent, "painter.html"));
		String marker = "/* painter-entry */";
		if (!html.contains(marker))
			return new ResultDTO(500, "绘画页面版本过旧，请同步更新 save/painter.html。");
		String rendered = html.replace(marker, "window.AIWUXIA_PAINTER_APP = '" + appId + "';");
		ResultDTO page = new ResultDTO(200, rendered.getBytes(StandardCharsets.UTF_8));
		page.setHeader(HttpHeaderNames.CONTENT_TYPE, "text/html; charset=utf-8");
		page.setHeader(HttpHeaderNames.CACHE_CONTROL, "no-store");
		return page;
	}

	/**
	 * HTTP GET端点：返回本地绘画模型接入页面（{@code painter-local.html}）。
	 * <p>
	 * 该页面不再提供对话，只负责把用户本机的 Stable Diffusion WebUI 接入服务器：
	 * 在页面里配置本地地址并接入后，页面用浏览器 WebSocket 连接
	 * {@link #painterLocalModelDeploy(Request, Response)}，把服务器下发的生图请求转发到本机服务。
	 * 该用户的本地版绘画会话会优先使用这台机器上的模型，离线时回退到服务器共享模型。
	 * </p>
	 *
	 * @return 包含 painter-local.html 的 ResultDTO
	 * @throws IOException 如果文件读取失败
	 */
	@HttpMethod("GET")
	@HttpPath("/painter-local")
	@Adapter
	public ResultDTO painterLocal() throws IOException {
		return new ResultDTO(200, new File(parent, "painter-local.html"));
	}

	/**
	 * WebSocket端点：用户把自己的本地绘画模型（Stable Diffusion WebUI）接入服务器。
	 * <p>
	 * 页面用浏览器 WebSocket 连接本端点，查询参数必须带 {@code uid}（用户标识）与
	 * {@code model_type=sdxl}。{@link LocalModelHandshaker} 会把这连接登记为该用户专属的
	 * SDXL 连接：该用户的本地版绘画会话在生图时优先使用它，连接断开或本地服务离线时自动回退到
	 * 服务器共享的本地模型。
	 * </p>
	 * <p>
	 * 与面向运维的 {@code /kh$localModelDeploy} 不同，本端点不要求 {@code localVoiceToken}：
	 * 它面向普通用户，身份与聊天页一致，来自页面地址里的 {@code uid}。因此这里只允许接入
	 * {@code sdxl} 类型，避免用户连接被登记成其它模型类型。
	 * </p>
	 *
	 * @param req 请求对象
	 * @param res 响应对象
	 */
	@HttpPath("/painter/localModelDeploy")
	public void painterLocalModelDeploy(Request req, Response res) {
		Map<String, String> query = req.getQuery();
		String uid = resolveInjectedUid(query);
		if (uid == null) {
			res.write(400, "Missing uid");
			return;
		}
		String modelType = query.get("model_type");
		if (modelType == null || !"sdxl".equalsIgnoreCase(modelType.trim())) {
			res.write(400, "Only model_type=sdxl is supported");
			return;
		}
		// 把入口 Request 上取到的 uid 交给握手器，连接按它登记（握手 URL 里可能仍是占位值）
		System.err.println("[PainterLocal] connect uid=" + uid);
		res.suscribeWebsocketEvents(LocalModel.lhs.boundTo(uid));
	}

	/**
	 * 从入口 Request 的查询参数里取服务端注入的 uid。
	 * <p>
	 * 页面固定发送 {@code uid=undefined} 作为占位；生产环境可能以 {@code uid} 或
	 * {@code userId} 注入真实值。这里优先返回非占位值，只有全部缺失或都是占位值时才回退到
	 * 占位值（交给握手器按共享连接处理）。
	 * </p>
	 *
	 * @param query 入口 Request 的查询参数
	 * @return 注入的 uid；没有可用值时返回 null
	 */
	private static String resolveInjectedUid(Map<String, String> query) {
		if (query == null) {
			return null;
		}
		String[] candidates = { query.get("uid"), query.get("userId") };
		for (String candidate : candidates) {
			if (candidate == null) {
				continue;
			}
			String value = candidate.trim();
			if (!value.isEmpty() && !"undefined".equalsIgnoreCase(value) && !"null".equalsIgnoreCase(value)) {
				return value;
			}
		}
		for (String candidate : candidates) {
			if (candidate != null && !candidate.trim().isEmpty()) {
				return candidate.trim();
			}
		}
		return null;
	}

	/**
	 * HTTP POST端点：接收用户接入页回传的本地模型结果。
	 * <p>
	 * 浏览器通过 WebSocket 收到生图请求后，把本地服务的响应体直接 POST 到这里，
	 * 由 {@link LocalModelHandshaker#onMessage(String, byte[], String)} 唤醒等待中的请求。
	 * 结果走 HTTP 而不是 WebSocket 文本帧，避免大图 JSON 被 WebSocket 帧大小或压缩链路截断。
	 * </p>
	 *
	 * @param reqid  请求ID（WebSocket 下发请求时携带）
	 * @param format 数据格式，默认 json
	 * @param data   本地服务返回的原始响应体
	 * @return 成功返回 200；请求不存在返回 404
	 */
	@HttpPath("/painter/localModelResult")
	@Adapter
	@HttpMethod("POST")
	public ResultDTO painterLocalModelResult(@Query("reqid") String reqid,
		@Query("format") String format,
		@GetBy(DataIn.class) byte[] data) {
		if (reqid == null || reqid.isEmpty()) {
			return new ResultDTO(400, JsonBuilder.object().add("code", -1).add("message", "missing reqid").end());
		}
		if (data == null || data.length == 0) {
			return new ResultDTO(400, JsonBuilder.object().add("code", -1).add("message", "empty result").end());
		}
		String fmt = format == null || format.isEmpty() ? "json" : format;
		System.err.println("[PainterLocal] result reqid=" + reqid + " bytes=" + data.length + " format=" + fmt);
		if (LocalModel.lhs.onMessage(reqid, data, fmt)) {
			return new ResultDTO(200, JsonBuilder.object().add("code", 0).end());
		}
		return new ResultDTO(404, JsonBuilder.object().add("code", -1).add("message", "request not found").end());
	}

	/**
	 * WebSocket端点：本地模型终端页面（运维用）把本机的语音、绘画、歌声服务接入服务器。
	 * <p>
	 * 页面用浏览器 WebSocket 连接 {@code /kh$localModelDeploy}，并把服务器下发的
	 * 生成请求转发到本机服务；连接前与运行期间都会做健康检查。
	 * </p>
	 *
	 * @return 包含 localmodel.html 的 ResultDTO
	 * @throws IOException 如果文件读取失败
	 */
	@HttpMethod("GET")
	@HttpPath("/localmodel")
	@Adapter
	public ResultDTO localModelTerminal() throws IOException {
		return new ResultDTO(200, new File(parent, "localmodel.html"));
	}

	public ObjectStorageProvider getPainterStorage() {
		return painterStorage;
	}
	/**
	 * HTTP POST端点：接收绘画师前端上传的图片（multipart/form-data）。
	 * 使用DelegatingStorage持久化存储（本地+TOS），返回内容寻址的图片ID。
	 * <p>
	 * 只接受图片：按文件内容判断 MIME，非图片文件直接拒绝，避免把视频/文档写进图片上下文后
	 * 模型调用图片识别工具必然失败。
	 * </p>
	 *
	 * @param cid 对话ID（conversation_id）
	 * @param imageData 上传的图片文件数据
	 * @return 包含图片ID的JSON结果
	 */
	@HttpPath("/painter/uploadImage")
	@Adapter
	@HttpMethod("POST")
	public ResultDTO painterUploadImage(@PostQuery("conversation_id") String cid,
		@PostQuery("image") HttpData imageData) {
		try {
			if (cid == null || cid.isEmpty()) {
				return new ResultDTO(400, JsonBuilder.object().add("code", -1).add("message", "缺少会话ID（conversation_id）").end());
			}
			if (imageData == null) {
				return new ResultDTO(400, JsonBuilder.object().add("code", -1).add("message", "没有收到图片数据（image 字段为空）").end());
			}
			AISession session = uidsockets.get(cid);
			if (session != null&&session instanceof PainterSession) {

				byte[] data = imageData.get();
				String mime = LocalStorage.detectMimeType(data, uploadFilename(imageData));
				if (!mime.startsWith("image/")) {
					return new ResultDTO(415, JsonBuilder.object().add("code", -1)
							.add("message", "只支持上传图片文件（当前内容类型：" + mime + "）").end());
				}
				String imageId = painterStorage.uploadIfNotExists(data,session::addUsage);
				
				// 图片作为待生成的用户输入记录到会话历史：写入动作会排到会话命令线程，
				// 与正在进行的生成串行，避免与生成线程并发写历史（落盘也在一并在线程内完成）
				((PainterSession) session).addPendingUserMessage(new ImageContent(imageId));
				return new ResultDTO(200, JsonBuilder.object().add("code", 0).add("message", "success").add("imageId", imageId).end());
			}
			if (session == null) {
				return new ResultDTO(409, JsonBuilder.object().add("code", -1)
						.add("message", "对话连接不存在或已释放，请刷新页面后重试").end());
			}
			return new ResultDTO(409, JsonBuilder.object().add("code", -1)
					.add("message", "当前对话不是绘画会话，无法上传图片").end());
		} catch (Exception e) {
			getLogger().printStackTrace(e);
			String detail = e.getClass().getSimpleName();
			if (e.getMessage() != null && !e.getMessage().isEmpty()) {
				detail = detail + "：" + e.getMessage();
			}
			return new ResultDTO(500, JsonBuilder.object().add("code", -1)
					.add("message", "服务器上传失败（" + detail + "）").end());
		}
	}

	/**
	 * HTTP POST端点：接收绘画师前端上传的视频（multipart/form-data）。
	 * <p>
	 * 视频作为用户消息的<b>视频内容</b>写入会话历史（前端显示为可播放的视频卡片），
	 * 与图片上传一样不立即触发生成，用户可以在同一条消息里补充文字要求。
	 * 视频不会写进模型上下文以外的二进制：模型只看到带视频 id 与说明的占位文本。
	 * </p>
	 * <p>
	 * 只接受视频（按文件内容判断 MIME），并有大小上限：视频通常比图片大得多，
	 * 超限时直接拒绝，避免一次请求占用过多内存。
	 * </p>
	 *
	 * @param cid       对话ID（conversation_id）
	 * @param videoData 上传的视频文件数据
	 * @return 包含视频ID的JSON结果
	 */
	@HttpPath("/painter/uploadVideo")
	@Adapter
	@HttpMethod("POST")
	public ResultDTO painterUploadVideo(@PostQuery("conversation_id") String cid,
		@PostQuery("video") HttpData videoData) {
		try {
			if (cid == null || cid.isEmpty()) {
				return new ResultDTO(400, JsonBuilder.object().add("code", -1).add("message", "缺少会话ID（conversation_id）").end());
			}
			if (videoData == null) {
				return new ResultDTO(400, JsonBuilder.object().add("code", -1).add("message", "没有收到视频数据（video 字段为空）").end());
			}
			AISession session = uidsockets.get(cid);
			if (session == null) {
				return new ResultDTO(409, JsonBuilder.object().add("code", -1)
						.add("message", "对话连接不存在或已释放，请刷新页面后重试").end());
			}
			if (!(session instanceof PainterSession)) {
				return new ResultDTO(409, JsonBuilder.object().add("code", -1)
						.add("message", "当前对话不是绘画会话，无法上传视频").end());
			}
			byte[] data = videoData.get();
			if (data == null || data.length == 0) {
				return new ResultDTO(400, JsonBuilder.object().add("code", -1).add("message", "视频内容为空").end());
			}
			if (data.length > MAX_PAINTER_VIDEO_BYTES) {
				return new ResultDTO(413, JsonBuilder.object().add("code", -1)
						.add("message", "视频过大，最大支持 " + (MAX_PAINTER_VIDEO_BYTES / 1024 / 1024) + "MB")
						.end());
			}
			String mime = LocalStorage.detectMimeType(data, uploadFilename(videoData));
			if (!mime.startsWith("video/")) {
				return new ResultDTO(415, JsonBuilder.object().add("code", -1)
						.add("message", "只支持上传视频文件（当前内容类型：" + mime + "）").end());
			}
			String extension = mime.indexOf("webm") >= 0 ? ".webm" : ".mp4";
			String videoId = painterStorage.uploadIfNotExists(data, extension, session::addUsage);
			String filename = uploadFilename(videoData);
			String description = "用户上传的视频" + (filename == null || filename.isEmpty() ? "" : "：" + filename);
			((PainterSession) session).addPendingUserMessage(new VideoContent(videoId, description));
			return new ResultDTO(200, JsonBuilder.object().add("code", 0).add("message", "success")
					.add("videoId", videoId).end());
		} catch (Exception e) {
			getLogger().printStackTrace(e);
			String detail = e.getClass().getSimpleName();
			if (e.getMessage() != null && !e.getMessage().isEmpty()) {
				detail = detail + "：" + e.getMessage();
			}
			return new ResultDTO(500, JsonBuilder.object().add("code", -1)
					.add("message", "服务器上传失败（" + detail + "）").end());
		}
	}

	/** 绘画页上传视频的大小上限（字节）：200MB，足够 15 秒 1080p 视频。 */
	private static final int MAX_PAINTER_VIDEO_BYTES = 200 * 1024 * 1024;

	/**
	 * 取上传文件的原始文件名（仅用于 MIME 兜底与视频说明，缺失时返回 null）。
	 *
	 * @param data 上传数据
	 * @return 文件名，非文件上传或未携带文件名时返回 null
	 */
	private static String uploadFilename(HttpData data) {
		if (data instanceof FileUpload) {
			String filename = ((FileUpload) data).getFilename();
			return filename == null || filename.trim().isEmpty() ? null : filename.trim();
		}
		return null;
	}

	/**
	 * HTTP GET端点：根据图片ID获取已存储的图片数据。
	 * 优先从本地存储读取，若不存在则从TOS下载。
	 * <p>
	 * 对象键不带媒体后缀（内容哈希），因此 Content-Type 按文件内容推断，而不是按扩展名。
	 * 支持 HTTP Range，视频/大图在浏览器里可以边下边播、拖动进度。
	 * </p>
	 *
	 * @param imageId 图片ID（内容寻址的SHA-256哈希）
	 * @return 包含图片字节数据的ResultDTO
	 */
	@HttpMethod("GET")
	@HttpPath("/painter/image")
	@Adapter
	public ResultDTO painterGetImage(@Query("image_id") String imageId) {
		// 本地模型只回传了“对象存储 url + id”：按 id 访问时校验后直接 302 跳到对象存储
		ObjectRedirects.Redirect redirect = ObjectRedirects.get().redirectOf(imageId);
		if (redirect != null) {
			ResultDTO result = new ResultDTO(302);
			result.setHeader(HttpHeaderNames.LOCATION, redirect.url);
			result.setHeader(HttpHeaderNames.CACHE_CONTROL, "no-store");
			return result;
		}
		byte[] data = loadPainterMedia(imageId);
		if (data == null) {
			return new ResultDTO(404, "image not found");
		}
		ResultDTO result = new ResultDTO(200, data);
		result.addHeader(HttpHeaderNames.CONTENT_TYPE, LocalStorage.detectMimeType(data, storageKeyOf(imageId)));
		result.setHeader(HttpHeaderNames.CACHE_CONTROL, "public,max-age=2592000");
		// 图片 id 是公开内容哈希；允许跨域读取，前端才能 fetch 成 Blob 后触发下载
		// （<a download> 对跨域链接无效，站点配置成其它 host 时会变成直接打开图片）。
		result.addHeader(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN, "*");
		return result;
	}

	/**
	 * HTTP GET端点：按视频ID获取绘画页生成的视频。
	 * <p>
	 * 本地 H3 生成的视频只存在对象存储里（键是内容哈希），前端通过本入口播放：
	 * </p>
	 * <ul>
	 *   <li>{@code Content-Type} 按文件内容推断（无后缀的 mp4/webm 也能正确播放）；</li>
	 *   <li>支持单段 {@code Range} 请求，浏览器可以拖动进度条、只缓冲需要的片段；</li>
	 *   <li>id 只允许安全字符，拒绝 {@code ../} 等路径穿越。</li>
	 * </ul>
	 * <p>
	 * 即梦（云端）视频返回的是远端 http 地址，前端直接播放，不经过本入口。
	 * </p>
	 *
	 * @param req 原始请求（读取 Range 头）
	 * @param res 原始响应（按 200/206/416 写回视频字节）
	 */
	@HttpMethod("GET")
	@HttpPath("/painter/video")
	public void painterGetVideo(Request req, Response res) {
		Map<String, String> query = req.getQuery();
		String videoId = query == null ? null : query.get("video_id");
		if (videoId == null || videoId.trim().isEmpty()) {
			videoId = query == null ? null : query.get("id");
		}
		writePainterMediaResponse(req, res, videoId, "video");
	}

	/**
	 * 校验绘画媒体 id：只允许内容哈希与扩展名，避免路径穿越。
	 *
	 * @param id 对象存储 id
	 * @return 是否安全
	 */
	private static boolean isSafePainterMediaId(String id) {
		if (id == null || id.isEmpty() || id.length() > 200) {
			return false;
		}
		if (id.contains("..") || id.indexOf('/') >= 0 || id.indexOf('\\') >= 0) {
			return false;
		}
		return id.matches("[A-Za-z0-9._-]+");
	}

	/**
	 * 把绘画媒体入参（可能是 Base64 写法）归一化成存储使用的十六进制键。
	 * <p>
	 * 只用于按扩展名推断 MIME 等本地判断；真正的读取仍然由对象存储自己解码，
	 * 因此不是对象 id 的值原样返回。
	 * </p>
	 *
	 * @param id 媒体 id
	 * @return 十六进制存储键；识别不了时返回原值
	 */
	private static String storageKeyOf(String id) {
		if (id == null) {
			return null;
		}
		String key = ObjectId.toHexResolved(id);
		return key == null ? id : key;
	}

	/**
	 * 读取绘画媒体对象内容。
	 *
	 * @param id 对象存储键（两种 id 写法都可）
	 * @return 文件字节，id 非法或对象不存在时返回 null
	 */
	private byte[] loadPainterMedia(String id) {
		if (!isSafePainterMediaId(id)) {
			return null;
		}
		try {
			if (painterStorage == null || !painterStorage.exists(id, null)) {
				return null;
			}
			byte[] data = painterStorage.download(id, null);
			return data == null || data.length == 0 ? null : data;
		} catch (Exception e) {
			getLogger().printStackTrace(e);
			return null;
		}
	}

	/**
	 * 把绘画媒体按 HTTP 语义写回响应：完整响应或单段 Range 响应。
	 *
	 * @param req  原始请求，可为 null（此时忽略 Range）
	 * @param res  原始响应
	 * @param rawId 对象存储键
	 * @param kind 媒体类型名，仅用于错误文案
	 */
	private void writePainterMediaResponse(Request req, Response res, String rawId, String kind) {
		String id = rawId == null ? "" : rawId.trim();
		if (!isSafePainterMediaId(id)) {
			res.write(400, "invalid " + kind + " id");
			return;
		}
		// 本地模型只回传了“对象存储 url + id”：按 id 访问时校验后直接 302 跳到对象存储
		ObjectRedirects.Redirect redirect = ObjectRedirects.get().redirectOf(id);
		if (redirect != null) {
			res.setHeader(HttpHeaderNames.CACHE_CONTROL, "no-store");
			res.redirect(redirect.url);
			return;
		}
		byte[] data = loadPainterMedia(id);
		if (data == null) {
			res.write(404, kind + " not found");
			return;
		}
		Map<String, String> headers = new LinkedHashMap<>();
		headers.put(HttpHeaderNames.CONTENT_TYPE.toString(),
				LocalStorage.detectMimeType(data, storageKeyOf(id)));
		headers.put(HttpHeaderNames.CACHE_CONTROL.toString(), "public,max-age=2592000");
		headers.put(HttpHeaderNames.ACCEPT_RANGES.toString(), "bytes");
		headers.put("X-Content-Type-Options", "nosniff");
		// 与 /painter/image 一致：允许跨域读取，前端 fetch 成 Blob 后下载，
		// 不依赖对跨域链接无效的 <a download>。
		headers.put(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN.toString(), "*");
		String rangeHeader = req == null || req.getHeaders() == null ? null
				: req.getHeaders().get(HttpHeaderNames.RANGE);
		long[] range = parseHttpRange(rangeHeader, data.length);
		if (range != null && range[0] < 0) {
			// 无法满足的范围：按 RFC 7233 返回 416 并告知资源长度，浏览器会重新请求完整内容
			headers.put(HttpHeaderNames.CONTENT_RANGE.toString(), "bytes */" + data.length);
			res.write(416, headers, new byte[0]);
			return;
		}
		if (range != null) {
			int start = (int) range[0];
			int end = (int) range[1];
			headers.put(HttpHeaderNames.CONTENT_RANGE.toString(),
					"bytes " + start + "-" + end + "/" + data.length);
			res.write(206, headers, Arrays.copyOfRange(data, start, end + 1));
			return;
		}
		res.write(200, headers, data);
	}

	/**
	 * 解析单段 HTTP Range 请求头。
	 * <p>
	 * 只取第一段（视频播放器只会对单个文件发单段请求，多段请求按第一段处理）。
	 * 无法解析的值按“忽略 Range”处理，和常见静态文件服务一致。
	 * </p>
	 *
	 * @param header Range 头原文，可为 null
	 * @param length 资源长度
	 * @return {@code null} 表示按完整内容响应；{@code {-1,-1}} 表示无法满足；
	 *         否则为 {@code {start,end}}（闭区间）
	 */
	private static long[] parseHttpRange(String header, int length) {
		if (header == null || length <= 0) {
			return null;
		}
		String value = header.trim();
		if (!value.regionMatches(true, 0, "bytes=", 0, 6)) {
			return null;
		}
		value = value.substring(6).trim();
		int comma = value.indexOf(',');
		if (comma >= 0) {
			value = value.substring(0, comma).trim();
		}
		int dash = value.indexOf('-');
		if (dash < 0) {
			return null;
		}
		String startText = value.substring(0, dash).trim();
		String endText = value.substring(dash + 1).trim();
		try {
			long start;
			long end;
			if (startText.isEmpty()) {
				if (endText.isEmpty()) {
					return null;
				}
				long suffix = Long.parseLong(endText);
				if (suffix <= 0) {
					return new long[] { -1, -1 };
				}
				start = Math.max(0, length - suffix);
				end = length - 1L;
			} else {
				start = Long.parseLong(startText);
				end = endText.isEmpty() ? length - 1L : Long.parseLong(endText);
			}
			if (start < 0 || start >= length) {
				return new long[] { -1, -1 };
			}
			if (end >= length) {
				end = length - 1L;
			}
			if (end < start) {
				return new long[] { -1, -1 };
			}
			return new long[] { start, end };
		} catch (NumberFormatException ex) {
			return null;
		}
	}
	/**
	 * HTTP GET端点：移除指定对话（软删除）。
	 * <p>
	 * 把对话的 status 设置为 removed，任何界面都不再显示。若只是想从列表中隐藏，
	 * 应使用 {@code /archiveChat} 归档（归档后可在存档管理页恢复）。
	 * </p>
	 *
	 * @param userid 用户ID
	 * @param chatid 对话ID
	 * @return 成功返回"true"
	 */
	@HttpMethod("GET")
	@HttpPath("/remove")
	@Adapter
	public ResultDTO delDialog(@Query("uid") String userid, @Query("cid") String chatid) {
		return updateChatStatus(userid, chatid, STATUS_REMOVED, "true");
	}

	/**
	 * HTTP POST端点：归档指定对话。归档后聊天页面不再显示，仅在存档管理页的"已归档"中可见。
	 * <p>
	 * 被归档的对话同时取消"当前存档"标记，使该应用自动回退到其它进行中的存档。
	 * </p>
	 *
	 * @param uid    用户ID
	 * @param chatid 对话ID
	 * @return 成功返回"true"
	 */
	@HttpPath("/archiveChat")
	@Adapter
	@HttpMethod("POST")
	public ResultDTO archiveChat(@Query("uid") String uid,@PostQuery("chatid") String chatid) {
		ResultDTO result = updateChatStatus(uid, chatid, STATUS_ARCHIVED, "true");
		if (result.code == 200) {
			// 归档的存档不再作为当前存档，避免聊天页面打开一个已归档的对话
			try (PreparedStatement ps = database.prepareStatement("UPDATE chatdata SET selected='0' WHERE chatid=?")) {
				ps.setString(1, chatid);
				ps.executeUpdate();
			} catch (SQLException e) {
				getLogger().printStackTrace(e);
			}
		}
		return result;
	}

	/**
	 * HTTP POST端点：取消归档，把对话恢复为正常状态。
	 *
	 * @param uid    用户ID
	 * @param chatid 对话ID
	 * @return 成功返回"true"
	 */
	@HttpPath("/unarchiveChat")
	@Adapter
	@HttpMethod("POST")
	public ResultDTO unarchiveChat(@Query("uid") String uid,@PostQuery("chatid") String chatid) {
		return updateChatStatus(uid, chatid, STATUS_NORMAL, "true");
	}

	/**
	 * 更新指定对话的存档状态。
	 *
	 * @param uid    用户ID
	 * @param chatid 对话ID
	 * @param status 目标状态
	 * @param okBody 成功时返回的响应体
	 * @return 更新结果
	 */
	private ResultDTO updateChatStatus(String uid, String chatid, String status, String okBody) {
		if (uid == null || uid.isEmpty() || chatid == null || chatid.isEmpty())
			return new ResultDTO(400, "缺少用户ID或对话ID");
		try (PreparedStatement ps2 = database.prepareStatement("UPDATE chats SET status=? WHERE uid=? and chatid=?")) {
			ps2.setString(1, status);
			ps2.setString(2, uid);
			ps2.setString(3, chatid);
			if (ps2.executeUpdate() <= 0)
				return new ResultDTO(404, "对话不存在");
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
			return new ResultDTO(500, "内部错误");
		}
		return new ResultDTO(200, okBody);
	}

	/**
	 * HTTP POST端点：重命名对话（修改 chats.brief，即各页面列表中显示的名称）。
	 * <p>
	 * 绘画（图片生成）等页面用它给自己的对话起名，名称会写入主表并同步到所有列表。
	 * 名称长度限制 40 字符，超长会被截断；传入空名称时回退为"新对话"。
	 * </p>
	 *
	 * @param uid    用户ID
	 * @param chatid 对话ID
	 * @param name   新名称
	 * @return 保存后的名称
	 */
	@HttpPath("/renameChat")
	@Adapter
	@HttpMethod("POST")
	public ResultDTO renameChat(@Query("uid") String uid,@PostQuery("chatid") String chatid,@PostQuery("name") String name) {
		if (uid == null || uid.isEmpty() || chatid == null || chatid.isEmpty())
			return new ResultDTO(400, "缺少用户ID或对话ID");
		String newName = name == null ? "" : name.trim();
		if (newName.length() > MAX_CHAT_NAME_LENGTH)
			newName = newName.substring(0, MAX_CHAT_NAME_LENGTH);
		if (newName.isEmpty())
			newName = "新对话";
		try (PreparedStatement ps = database.prepareStatement("UPDATE chats SET brief=?, name_fixed=1 WHERE uid=? and chatid=?")) {
			ps.setString(1, newName);
			ps.setString(2, uid);
			ps.setString(3, chatid);
			if (ps.executeUpdate() <= 0)
				return new ResultDTO(404, "对话不存在");
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
			return new ResultDTO(500, "内部错误");
		}
		return new ResultDTO(200, newName);
	}

	/**
	 * 更新指定对话的消耗记录（price 已并入 chats 主表）。
	 *
	 * @param chatid 对话ID
	 * @param price  费用字符串
	 */
	public void setPrice(String chatid, String price) {
		try (PreparedStatement ps2 = database.prepareStatement("UPDATE chats SET price=? WHERE chatid=?")) {
			ps2.setString(1, price);
			ps2.setString(2, chatid);
			ps2.executeUpdate();
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
	}

	/**
	 * 判断指定存档是否还没有标题。
	 * <p>
	 * 绘画页用它决定是否要在下一轮顺带生成存档名：{@code brief} 为空（从未写过名字），
	 * 或仍是应用默认名且用户没手动改过（{@code name_fixed=0}）时，都算“没有标题”。
	 * 用户手动重命名过的存档（{@code name_fixed=1}）不会被视为缺标题，
	 * 自动生成的标题也永远不会覆盖它（见 {@link #updateBrief(String, String)}）。
	 * </p>
	 *
	 * @param chatid      对话ID
	 * @param defaultName 应用默认名，可为空
	 * @return 缺标题时返回 true
	 */
	public boolean chatTitleMissing(String chatid, String defaultName) {
		if (chatid == null || chatid.isEmpty())
			return false;
		try (PreparedStatement ps = database.prepareStatement(
				"SELECT brief, COALESCE(name_fixed,0) FROM chats WHERE chatid=?")) {
			ps.setString(1, chatid);
			try (ResultSet rs = ps.executeQuery()) {
				if (!rs.next())
					return false;
				String brief = rs.getString(1);
				boolean fixed = rs.getInt(2) == 1;
				if (brief == null || brief.trim().isEmpty())
					return true;
				// 仍是应用默认名：说明从未生成过标题、用户也没改过，按“没有标题”处理
				return !fixed && defaultName != null && !defaultName.trim().isEmpty()
						&& brief.trim().equals(defaultName.trim());
			}
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
			return false;
		}
	}

	/**
	 * 更新指定对话的简述（brief字段），由AI在生成结束时自动设置。
	 * <p>
	 * 已被用户手动重命名（name_fixed=1）的对话不会被自动名称覆盖，保证
	 * {@code /renameChat} 的结果稳定；名称超长时按 {@link #MAX_CHAT_NAME_LENGTH} 截断。
	 * </p>
	 *
	 * @param id   对话ID
	 * @param name 新的简述内容
	 */
	public void updateBrief(String id, String name) {
		if (name == null) return;
		if (name.length() > MAX_CHAT_NAME_LENGTH)
			name = name.substring(0, MAX_CHAT_NAME_LENGTH);
		try (PreparedStatement ps2 = database.prepareStatement("UPDATE chats SET brief=? WHERE chatid=? AND COALESCE(name_fixed,0)=0")) {
			ps2.setString(1, name);
			ps2.setString(2, id);
			ps2.executeUpdate();
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
	}

	/**
	 * 构造导出文件名。
	 * <p>
	 * 对话标题（{@link AISession#getBrief()}）可能为 null，也可能包含文件名或响应头里的非法字符
	 * （引号、路径分隔符、控制字符、Windows 保留字符），这里统一做兜底与清洗：
	 * 危险字符替换成下划线，去掉结尾的点，按 {@link #MAX_CHAT_NAME_LENGTH} 截断；
	 * 清洗后为空时用“未命名对话”，保证 {@code Content-Disposition} 始终合法。
	 * </p>
	 *
	 * @param prefix 文件名前缀（如“故事导出-”）
	 * @param title  对话标题，可为 null
	 * @return 安全的文件名，永不为空
	 */
	private static String exportFileName(String prefix, String title) {
		String value = title == null ? "" : title.trim();
		// 控制字符、引号、反斜杠、路径分隔符与 Windows 保留字符统一换成下划线
		value = value.replaceAll("[\\x00-\\x1f\\x7f\"\\\\/:*?<>|]", "_").trim();
		while (value.endsWith("."))
			value = value.substring(0, value.length() - 1).trim();
		if (value.length() > MAX_CHAT_NAME_LENGTH)
			value = value.substring(0, MAX_CHAT_NAME_LENGTH).trim();
		if (value.isEmpty())
			value = "未命名对话";
		return prefix + value + ".txt";
	}

	/**
	 * WebSocket端点：用于本地语音模型的部署（私有化部署）。 需要提供Bearer
	 * Token进行认证，Token通过系统属性"localVoiceToken"配置。
	 * <p>
	 * 浏览器无法为 WebSocket 设置 {@code Authorization} 请求头，因此除了标准请求头外，
	 * 也接受 {@code ?token=...} 查询参数（本地模型终端页面使用这种方式）。
	 * </p>
	 *
	 * @param req 请求对象
	 * @param res 响应对象
	 */
	@HttpPath("/kh$localModelDeploy")
	public void voiceWebSocket(Request req, Response res) {
		String auth = req.getHeaders().get(HttpHeaderNames.AUTHORIZATION);
		Map<String, String> query = req.getQuery();
		String queryToken = query == null ? null : query.get("token");
		if (isLocalVoiceAuthorized(auth, queryToken))
			res.suscribeWebsocketEvents(LocalModel.lhs);
		else
			res.write(404);
	}

	/**
	 * 校验本地模型 WebSocket 的访问令牌。
	 * <p>
	 * 优先使用 {@code Authorization: Bearer ...}；没有该请求头时回退到
	 * {@code ?token=...}，供浏览器端使用。未配置 {@code localVoiceToken} 时一律拒绝，
	 * 避免该端点在没有鉴权的情况下被任意注册假服务。
	 * </p>
	 *
	 * @param authorization Authorization 请求头，可为 null
	 * @param queryToken    查询参数里的 token，可为 null
	 * @return 令牌正确时返回 true
	 */
	private static boolean isLocalVoiceAuthorized(String authorization, String queryToken) {
		String expected = System.getProperty("localVoiceToken", "");
		if (expected == null || expected.isEmpty())
			return false;
		String provided = null;
		if (authorization != null && authorization.startsWith("Bearer "))
			provided = authorization.substring("Bearer ".length()).trim();
		if (provided == null && queryToken != null)
			provided = queryToken.trim();
		return provided != null && expected.equals(provided);
	}

	/**
	 * HTTP POST端点：接收本地语音模型产出的数据（如音频字节数组）。 需要Bearer Token认证。
	 *
	 * @param reqid 请求ID
	 * @param type  数据类型
	 * @param data  字节数据
	 * @param auth  Authorization头
	 * @return 成功返回200，失败返回404
	 */
	@HttpPath("/kh$localModelDeployData")
	@Adapter
	@HttpMethod("POST")
	public ResultDTO voicePost(@Query("reqid") String reqid,
		@Query("type") String type,
		@GetBy(DataIn.class) byte[] data,
		@Header("Authorization") String auth) {
		if (auth != null && auth.startsWith("Bearer ") && System.getProperty("localVoiceToken", "").equals(auth.split(" ")[1])) {
			if(LocalModel.lhs.onMessage(reqid, data, type))
			return new ResultDTO(200);
			return new ResultDTO(500);
		}
		return new ResultDTO(404);
	}
	/**
	 * 按对话ID与用户ID加载会话（内存中已有则直接复用）。
	 * <p>
	 * 已移除（status=removed）的对话视为不存在；已归档的对话仍可加载，用于导出或按ID直连。
	 * </p>
	 *
	 * @param cid 对话ID
	 * @param uid 用户ID
	 * @return 会话对象，找不到或不属于该用户时返回null
	 * @throws SQLException 查询失败
	 */
	public AISession getOrLoadSession(String cid,String uid) throws SQLException{
		try (PreparedStatement ps = database.prepareStatement("SELECT uid,app FROM chats WHERE chatid = ? and status != ?")) {
			ps.setString(1, cid);
			ps.setString(2, STATUS_REMOVED);
			try (ResultSet rs = ps.executeQuery()) {
				if (rs.next() && rs.getString(1).equals(uid)) {
					AISession state = uidsockets.get(cid);
					if (state != null) {
						return state;
					}
					String app = rs.getString(2);
					ApplicationAttributes attr = apps.get(app);
					if (attr == null) {
						return null;
					}
					File data = new File(saveData, cid + ".json");
					if (!data.exists()) {
						return null;
					}
					// 与 /chatsocket 共用同一把加载锁，避免两边同时各加载一个实例；
					// 这里加载的是「临时会话」：不进活跃表，调用方用完自行决定是否关闭。
					Object loadLock = sessionLoadLocks.computeIfAbsent(cid, key -> new Object());
					synchronized (loadLock) {
						state = uidsockets.get(cid);
						if (state != null) {
							return state;
						}
						try {
							return loadSession(uid, cid, attr, data);
						} catch (JsonSyntaxException | IOException e) {
							getLogger().printStackTrace(e);
							logger.info("AI " + cid + " Load Error");
						}
					}
				}
			}
		}
		return null;
	}

	/**
	 * 关闭由 {@link #getOrLoadSession(String, String)} 临时加载、或由 {@link #createSession}
	 * 新建后未进活跃表的会话。
	 * <p>
	 * 这类会话没有连接，也不会被延迟卸载机制回收；如果调用方用完不关，每调用一次导出/配置接口
	 * 就会多留一个会话实例（命令执行器、历史容器、工具管理器）。活跃表里的会话（{@code uidsockets}
	 * 里就是它）由延迟卸载负责关闭，这里跳过，避免把正在用的会话关掉。
	 * </p>
	 *
	 * @param session 可能是 null、活跃会话或临时会话
	 */
	private void closeTemporarySession(AISession session) {
		if (session == null || !(session instanceof ChatIdentity)) {
			return;
		}
		String chatId = ((ChatIdentity) session).getChatId();
		if (uidsockets.get(chatId) == session) {
			return;
		}
		try {
			session.close();
		} catch (Throwable t) {
			logger.printStackTrace(t);
		}
	}

	/**
	 * HTTP POST端点：导出指定对话的历史记录为UTF-8文本文件（带BOM头）。
	 * 文件内容由AI应用提供的{@link AIApplication#constructBackLog(AISession)}生成。
	 * 返回的文件会添加适当的下载响应头。
	 *
	 * @param uid 用户ID
	 * @param cid 对话ID
	 * @return 包含文本文件内容的ResultDTO，如果验证失败返回错误码
	 */
	@HttpPath("/exportChat")
	@Adapter
	@HttpMethod("POST")
	public ResultDTO export(@Query("uid") String uid, @Query("chatid") String cid) {
		AISession state = null;
		try {
			state = this.getOrLoadSession(cid, uid);
			if(state!=null) {
				ByteArrayOutputStream baos = new ByteArrayOutputStream();
				try {
					baos.write(0xEF);
					baos.write(0xBB);
					baos.write(0xBF); // UTF-8 BOM
					baos.write(state.constructBackLog().getBytes(StandardCharsets.UTF_8));
				} catch (IOException e) {
					getLogger().printStackTrace(e);
					return new ResultDTO(500, "内部服务器错误");
				}
				ResultDTO res = new ResultDTO(200, baos.toByteArray());
				res.addHeader(HttpHeaderNames.CONTENT_DISPOSITION,
					"attachment; filename=\"" + new String(exportFileName("故事导出-", state.getBrief())
						.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1) + "\"");
				res.addHeader(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=utf-8");
				res.addHeader(HttpHeaderNames.CACHE_CONTROL, "private, no-store, no-cache, must-revalidate");
				res.addHeader(HttpHeaderNames.PRAGMA, "no-cache");
				res.addHeader(HttpHeaderNames.EXPIRES, "0");
				return res;
			}
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
			return new ResultDTO(500, "Internal Server Error");
		} finally {
			// 临时加载出来的会话用完即关，避免每导出一次就漏一个会话实例
			closeTemporarySession(state);
		}
		return new ResultDTO(401, "Unauthorized");
	}
	@HttpPath("/exportMemory")
	@Adapter
	@HttpMethod("POST")
	public ResultDTO exportMemory(@Query("uid") String uid, @Query("chatid") String cid) {
		AISession state = null;
		try {
			state = this.getOrLoadSession(cid, uid);
			if(state!=null) {
				String memory=state.getMemory();
				if(memory==null) {
					ResultDTO res = new ResultDTO(200, "<html><head></head><body><script>alert('暂无记忆')</script></body>");
					res.addHeader(HttpHeaderNames.CONTENT_TYPE, "text/html; charset=utf-8");
					res.addHeader(HttpHeaderNames.CACHE_CONTROL, "private, no-store, no-cache, must-revalidate");
					res.addHeader(HttpHeaderNames.PRAGMA, "no-cache");
					res.addHeader(HttpHeaderNames.EXPIRES, "0");
					return res;
				}
				ByteArrayOutputStream baos = new ByteArrayOutputStream();
				try {
					baos.write(0xEF);
					baos.write(0xBB);
					baos.write(0xBF); // UTF-8 BOM
					baos.write(memory.getBytes(StandardCharsets.UTF_8));
				} catch (IOException e) {
					getLogger().printStackTrace(e);
					return new ResultDTO(500, "内部服务器错误");
				}
				ResultDTO res = new ResultDTO(200, baos.toByteArray());
				res.addHeader(HttpHeaderNames.CONTENT_DISPOSITION,
					"attachment; filename=\"" + new String(exportFileName("记忆导出-", state.getBrief())
						.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1) + "\"");
				res.addHeader(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=utf-8");
				res.addHeader(HttpHeaderNames.CACHE_CONTROL, "private, no-store, no-cache, must-revalidate");
				res.addHeader(HttpHeaderNames.PRAGMA, "no-cache");
				res.addHeader(HttpHeaderNames.EXPIRES, "0");
				return res;
			}
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
			return new ResultDTO(500, "Internal Server Error");
		} finally {
			// 临时加载出来的会话用完即关，避免每导出一次就漏一个会话实例
			closeTemporarySession(state);
		}
		return new ResultDTO(401, "Unauthorized");
	}
	@HttpPath("/chatconfig")
	@Adapter
	@HttpMethod("GET")
	public ResultDTO getChatConfig(@Query("uid") String uid, @Query("chatid") String cid) {
		if(cid==null) {
			return new ResultDTO(200,JsonBuilder.object().add("gameSetting", "").add("brief", "新建智能体").add("coreRule", defaultRule).add("contextLimit",50000).end());		
		}
		try (PreparedStatement ps = database.prepareStatement("SELECT uid,app FROM chats WHERE chatid = ? AND app='custom'")) {
			ps.setString(1, cid);
			try (ResultSet rs = ps.executeQuery()) {
				if (rs.next() && rs.getString(1).equals(uid)) {
					AISession state = uidsockets.get(cid);
					String app = rs.getString(2);
					ApplicationAttributes attr = apps.get(app);
					ExtraData exd;
					if (state == null) {
						if (attr == null) {
							return new ResultDTO(400, "App does not exist");
						}
						File data = new File(saveData, cid + ".json");
						if (data.exists()) {
							try {
								exd = AIApplication.dataFromJson(data);
							} catch (JsonSyntaxException | IOException e) {
								getLogger().printStackTrace(e);
								logger.info("AI " + cid + " Load Error");
								return new ResultDTO(500, "Chat Load Error");
							}
						} else
							return new ResultDTO(404, "Chat does not exist");
					}else
						exd=state.getExtraData();
					return new ResultDTO(200,JsonBuilder.object().add("brief", exd.extraData.get("brief")).add("gameSetting", exd.extraData.get("charaset")).add("coreRule", exd.extraData.get("rules")).add("contextLimit",Integer.parseInt(exd.extraData.get("limit"))).add("url", "custom?chatid="+cid).end());		
					
				}
			}
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
		return new ResultDTO(404);
	}
	public ApplicationAttributes getAttribute(String app) {
		return apps.get(app);
	}
	/**
	 * 新建一个对话（存档）。
	 * <p>
	 * 对话主表 chats 一次性写入用户、应用、时间、名称、状态与费用（price 已并入主表），
	 * 同时初始化 chatdata 中的备注与"当前存档"标记。
	 * </p>
	 *
	 * @param uid        用户ID
	 * @param rcid       对话ID
	 * @param attribute  应用属性
	 * @param data       对话数据文件
	 * @param visibility 初始存档状态，见 {@link #STATUS_NORMAL} 等
	 * @return 加载完成的会话对象
	 * @throws IOException 会话数据读取失败
	 */
	public AISession createSession(String uid, String rcid,ApplicationAttributes attribute, File data,String visibility) throws IOException{
		long time = new Date().getTime();
		String status = visibility == null || visibility.isEmpty() ? STATUS_NORMAL : visibility;
		try (PreparedStatement ps2 = database.prepareStatement("INSERT INTO chats(uid,chatid,app,time,price,status,attribute) VALUES(?,?,?,?,?,?,'')")) {
			ps2.setString(1, uid);
			ps2.setString(2, rcid);
			ps2.setString(3, attribute.appid);
			ps2.setLong(4, time);
			ps2.setString(5, "0.00");
			ps2.setString(6, status);
			ps2.executeUpdate();
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
		try (PreparedStatement ps2 = database.prepareStatement("INSERT INTO chatdata(chatid,remark,selected) VALUES(?,?,?)")) {
			ps2.setString(1, rcid);
			ps2.setString(2, "");
			ps2.setString(3, "1");
			ps2.executeUpdate();
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
		// 新存档即该应用的"当前存档"：清掉同一应用下其它存档的选中标记，保证唯一
		try (PreparedStatement ps2 = database.prepareStatement("UPDATE chatdata SET selected='0' WHERE chatid != ?"
			+ " AND chatid IN (SELECT chatid FROM chats WHERE uid = ? AND app = ?)")) {
			ps2.setString(1, rcid);
			ps2.setString(2, uid);
			ps2.setString(3, attribute.appid);
			ps2.executeUpdate();
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
		return loadSession(uid,rcid,attribute,data);
	}
	public AISession loadSession(String uid, String rcid,ApplicationAttributes attribute, File data) throws IOException{
		AISession session;
		if("painter".equals(attribute.ui) || attribute.isGptPainter())
			session = new PainterSession(this, uid, rcid, attribute.app, attribute, data,
					AIApplication.saveDataFromJson(data));
		else
			session = new WebSocketAISession(this, uid, rcid, attribute.app,attribute, data,
				AIApplication.saveDataFromJson(data));
		// 把 MCP 客户端当前提供的远程工具注册进会话，AI 可像本地工具一样调用
		if (mcpClients != null) {
			try {
				session.registerTools(mcpClients.getTools());
			} catch (Throwable ex) {
				logger.printStackTrace(ex);
			}
		}
		return session;
	}
	@HttpPath("/chatconfig")
	@Adapter
	@HttpMethod("POST")
	public ResultDTO setChatConfig(@Query("uid") String uid, @GetBy(JsonIn.class) JsonObject obj) {
		String rcid = null;
		String app="custom";
		if(obj.has("chatid"))
			try (PreparedStatement ps = database.prepareStatement("SELECT uid,app FROM chats WHERE chatid = ? AND app='custom'")) {
				ps.setString(1, obj.get("chatid").getAsString());
				try (ResultSet rs = ps.executeQuery()) {
					if (rs.next() && rs.getString(1).equals(uid)) {
						rcid=obj.get("chatid").getAsString();
					}
				}
			} catch (SQLException e) {
				getLogger().printStackTrace(e);
			}
		if(rcid==null) {
			rcid=this.getAvailableId();	
		}
		AISession state =null;
		try {
			try {
				state = this.getOrLoadSession(rcid, uid);
			} catch (SQLException e) {
				// TODO Auto-generated catch block
				e.printStackTrace();
			}
			ApplicationAttributes attr=apps.get(app);
			if(attr.paidOnly&&!this.hasAnyPaidTokenRemaining(uid)) {
				return new ResultDTO(403,"补充配额不足，无法创建存档");
			}
			File data = new File(saveData, rcid + ".json");
			if (state == null) {
				try {
					state=createSession(uid,rcid,attr,data,"");
				} catch (IOException e) {
					e.printStackTrace();
					return new ResultDTO(500,"加载失败");
				}
			}
			if(state.onModifyAttempt()) {
				try {
					state.getExtra().put("charaset",obj.get("gameSetting").getAsString());
					state.getExtra().put("rules",obj.get("coreRule").getAsString());
					state.getExtra().put("limit",obj.get("contextLimit").getAsString());
					state.getExtra().put("brief",obj.get("brief").getAsString());
					state.flush();
				}finally {
					state.onModifyComplete();
				}
			
				
				return new ResultDTO(200,JsonBuilder.object().add("brief", state.getExtra().get("brief")).add("gameSetting", state.getExtra().get("charaset")).add("coreRule", state.getExtra().get("rules")).add("contextLimit",Integer.parseInt(state.getExtra().get("limit"))).add("url", "custom?chatid="+rcid).add("chatid",rcid).end());		
			}
			return new ResultDTO(400,"该对话正在生成中，禁止修改");
		} finally {
			// 临时加载/新建的会话用完即关；活跃表里的会话由延迟卸载机制负责
			closeTemporarySession(state);
		}
	}
	/**
	 * WebSocket端点：建立与前端对话页面的WebSocket连接。
	 * <p>
	 * 根据提供的chatid、app和userId进行验证：已存在的对话必须是本人的且未被移除；
	 * 不存在的对话只有在应用对当前用户可见（公开可见或已授权）时才允许创建，
	 * 新建的对话一律是正常的存档状态（不再有"隐藏"的新建对话）。
	 * 成功后将WebSocket会话与{@link WebSocketAISession}绑定。
	 * </p>
	 *
	 * @param req 请求对象
	 * @param res 响应对象
	 */
	@HttpPath("/chatsocket")
	public void webSocket(Request req, Response res) {
		String cid = req.getQuery().get("chatid");
		String app = req.getQuery().get("app");
		String uid = req.getQuery().get("userId");

		boolean isCreate = false;
		try (PreparedStatement ps = database.prepareStatement("SELECT uid,app FROM chats WHERE chatid = ? and status != ?")) {
			ps.setString(1, cid);
			ps.setString(2, STATUS_REMOVED);
			try (ResultSet rs = ps.executeQuery()) {
				if (rs.next()) {
					if (!rs.getString(1).equals(uid)) {
						res.write(401, "Unauthorized");
						return;
					}
					String savedApp = rs.getString(2);
					// 旧链接带错存档时，不能在 GPT 页面静默使用本地模型，反之亦然。
					ApplicationAttributes requested = apps.get(app);
					ApplicationAttributes saved = apps.get(savedApp);
					if (requested != null && saved != null && requested.isGptPainter() != saved.isGptPainter()) {
						res.write(400, "绘画版本与存档不匹配");
						return;
					}
					app = savedApp;
				} else {
					if (isChatAllow(uid, app)) {
						isCreate = true;
					}
					if (!isCreate) {
						res.write(400, "App does not exist");
						return;
					}
				}
			}
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
		// 世界应用走专用端点：不允许再用聊天存档机制为它建会话
		ApplicationAttributes appAttr = apps.get(app);
		if (appAttr != null && appAttr.app instanceof AIWorldMain) {
			res.write(400, "世界应用请通过 /aiworld 页面进入");
			return;
		}
		AISession state;
		// 同一个 chatid 的「查缓存→加载→放缓存」串行执行：避免并发握手各建一个会话实例
		Object loadLock = sessionLoadLocks.computeIfAbsent(cid, key -> new Object());
		synchronized (loadLock) {
			state = uidsockets.get(cid);
			if (state == null) {
				ApplicationAttributes attr = apps.get(app);
				if (attr == null) {
					res.write(400, "App does not exist");
					return;
				}
				File data = new File(saveData, cid + ".json");
				if (data.exists())
					try {
						state = loadSession(uid, cid, attr, data);
						state.onLoad();
						logger.info("AI " + cid + " Loaded");
					} catch (JsonSyntaxException | IOException e) {
						getLogger().printStackTrace(e);
						logger.info("AI " + cid + " Load Error");
					}
				if (state == null) {
					try{
						if (isCreate) {
							state = createSession(uid, cid, attr, data,STATUS_NORMAL);
							state.flush();
							logger.info("AI " + cid + " Created");
						}else {
							state = loadSession(uid,cid,attr,data);
							state.flush();
							logger.info("AI " + cid + " Created");
						}
					}catch(IOException e) {
						e.printStackTrace();
						res.write(500,"加载失败");
						return;
					}
					
				}
				uidsockets.put(cid, state);
			}
		}
		
		res.suscribeWebsocketEvents((WebsocketEvents) state);
	}

	// ==================== 世界应用专用端点 ====================
	// 世界应用（AIWorldMain）不再走 chatid / chats 表 / saveData/<chatid>.json：
	// 会话 id 为 world:<appId>:<uid>:<slot>，世界、快照、会话都在各自的存档槽目录里。
	// 主界面/读档/游戏都在同一个页面（/aiworld）里切换视图；
	// 主界面与读档界面只读磁盘清单，不创建会话，只有进入游戏（/worldsocket）才建立会话。

	/**
	 * 接口传入的存档槽：空串表示默认槽；非法值返回 {@code null}，调用方必须拒绝。
	 * <p>
	 * 拒绝的包括路径字符、超长名和内部保留名（{@code snapshots}/{@code slots}），
	 * 保证撤回用的回合快照不会被当成存档读取。
	 * </p>
	 *
	 * @param slot 原始参数
	 * @return 规范化槽名；非法时返回 null
	 */
	private static String requestedSlot(String slot) {
		if (slot == null || slot.trim().isEmpty()) {
			return AIWorldMain.DEFAULT_SLOT;
		}
		return AIWorldMain.isValidSlot(slot) ? AIWorldMain.normalizeSlot(slot) : null;
	}

	/**
	 * 世界存档列表 + 主界面配置（只读磁盘，不创建会话）。
	 * <p>
	 * 返回 {@code menu}（{@code meta.json} 的 {@code menu} 字段，背景/图层等）与
	 * 该用户全部存档槽的摘要，供主界面与读档界面渲染。
	 * </p>
	 *
	 * @param app 应用目录名
	 * @param uid 用户 ID
	 * @return 世界应用信息与存档列表
	 */
	@HttpPath("/world/saves")
	@Adapter
	@HttpMethod("GET")
	public ResultDTO worldSaves(@Query("app") String app, @Query("uid") String uid) {
		ApplicationAttributes attr = apps.get(app);
		if (attr == null || !(attr.app instanceof AIWorldMain)) {
			return new ResultDTO(400, "应用不存在");
		}
		AIWorldMain world = (AIWorldMain) attr.app;
		// 兼容旧版单存档：根目录有存档文件的先整理成新格式的存档槽（列表前执行）
		migrateLegacyWorldSave(world, app, uid);
		// 列表只查 SQLite 缓存；不在菜单/读档操作里载入任何存档 JSON
		List<JsonObject> saves = worldSaveCache == null ? new ArrayList<>() : worldSaveCache.list(app, uid);
		JsonArray savesJson = new JsonArray();
		for (JsonObject save : saves) {
			savesJson.add(save);
		}
		return new ResultDTO(200, JsonBuilder.object()
				.add("app", app)
				.add("name", attr.getName())
				.add("menu", readWorldMenuMeta(app))
				.add("maxSaves", AIWorldMain.MAX_SAVES)
				.add("saves", savesJson)
				.end());
	}

	/**
	 * 旧版单存档迁移（读档列表 / 进入默认槽 / 删除默认槽前触发）：
	 * 把用户根目录的旧存档整理进 {@code slots/default/}（默认槽已被占用时改用空闲的
	 * {@code slots/legacy} 槽位），并把旧聊天记录复制成该槽的 {@code session.json}。
	 * <p>
	 * 迁移只搬用户根目录下的旧文件，新格式存档都在 {@code slots/} 下，
	 * 因此不会影响任何正在运行的会话，可以每次列表都尝试一次。
	 * </p>
	 */
	private void migrateLegacyWorldSave(AIWorldMain world, String app, String uid) {
		String slot = null;
		try {
			slot = world.migrateLegacySave(uid);
		} catch (Throwable t) {
			logger.printStackTrace(t);
		}
		// 旧聊天记录迁到刚整理的槽；已经迁移过世界存档的默认槽/legacy 槽也补一次
		if (slot != null) {
			migrateLegacyChat(world, app, uid, slot);
		}
		migrateLegacyChat(world, app, uid, AIWorldMain.DEFAULT_SLOT);
		migrateLegacyChat(world, app, uid, "legacy");
	}

	/**
	 * 旧版聊天记录迁移：世界应用以前的玩家对话存在 {@code save/saveData/<chatid>.json}，
	 * 复制成该存档槽的 {@code session.json}。
	 * <p>只在槽里还没有会话存档、且槽里已经有世界存档（说明这局开过场）时执行，
	 * 避免把旧记录塞进一个还没开始的新槽；已经有会话存档时绝不覆盖。</p>
	 */
	private void migrateLegacyChat(AIWorldMain world, String app, String uid, String slot) {
		File session = world.sessionFile(uid, slot);
		if (session.isFile()) {
			return;
		}
		if (!new File(world.worldSlotDir(uid, slot), "save.json").isFile()) {
			return;
		}
		String chatId = findLatestLegacyWorldChat(app, uid);
		if (chatId == null) {
			return;
		}
		File source = new File(saveData, chatId + ".json");
		if (!source.isFile()) {
			return;
		}
		try {
			File dir = session.getParentFile();
			if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
				return;
			}
			Files.copy(source.toPath(), session.toPath(), StandardCopyOption.REPLACE_EXISTING);
			logger.info("世界旧聊天记录已迁移：" + source.getPath() + " -> " + session.getPath());
		} catch (Throwable t) {
			logger.printStackTrace(t);
		}
	}

	/** 该用户在世界应用下最近的一条旧聊天 id；没有则返回 null。 */
	private String findLatestLegacyWorldChat(String app, String uid) {
		try (PreparedStatement ps = database.prepareStatement(
				"SELECT chatid FROM chats WHERE uid = ? AND app = ? AND status != ? ORDER BY time DESC LIMIT 1")) {
			ps.setString(1, uid);
			ps.setString(2, app);
			ps.setString(3, STATUS_REMOVED);
			try (ResultSet rs = ps.executeQuery()) {
				if (rs.next()) {
					return rs.getString(1);
				}
			}
		} catch (SQLException e) {
			logger.printStackTrace(e);
		}
		return null;
	}

	/**
	 * 新建一个空存档槽。
	 * <p>只生成槽位 id，不创建会话也不创建世界；进入游戏、第一次连上 {@code /worldsocket} 时才创建。
	 * 每个用户最多 {@link AIWorldMain#MAX_SAVES} 个存档，达到上限时返回 {@code code=save_limit}。</p>
	 *
	 * @param app 应用目录名
	 * @param uid 用户 ID
	 * @return 新槽位 id
	 */
	@HttpPath("/world/new")
	@Adapter
	@HttpMethod("POST")
	public ResultDTO worldNew(@Query("app") String app, @Query("uid") String uid) {
		ApplicationAttributes attr = apps.get(app);
		if (attr == null || !(attr.app instanceof AIWorldMain)) {
			return new ResultDTO(400, "应用不存在");
		}
		AIWorldMain world = (AIWorldMain) attr.app;
		// 先整理旧版单存档，避免“旧存档没算进数量”导致能多建一个
		migrateLegacyWorldSave(world, app, uid);
		if (countWorldSaves(world, uid) >= AIWorldMain.MAX_SAVES) {
			return new ResultDTO(400, JsonBuilder.object()
					.add("code", "save_limit")
					.add("error", "存档数量已达上限（" + AIWorldMain.MAX_SAVES + "），请先删除一个存档")
					.end());
		}
		File slotsDir = new File(world.worldUserDir(uid), "slots");
		if (!slotsDir.isDirectory() && !slotsDir.mkdirs()) {
			return new ResultDTO(500, "创建存档目录失败");
		}
		String slot = Long.toString(System.currentTimeMillis(), 36);
		for (int i = 0; i < 100 && new File(slotsDir, slot).exists(); i++) {
			slot = Long.toString(System.currentTimeMillis() + i + 1, 36);
		}
		return new ResultDTO(200, JsonBuilder.object().add("slot", slot).end());
	}

	/** 统计该用户当前有多少个可读档的存档槽（含默认槽）。 */
	private int countWorldSaves(AIWorldMain world, String uid) {
		int count = 0;
		if (worldSlotHasSave(world.worldSlotDir(uid, AIWorldMain.DEFAULT_SLOT))) {
			count++;
		}
		File[] dirs = new File(world.worldUserDir(uid), "slots").listFiles();
		if (dirs != null) {
			for (File dir : dirs) {
				if (dir == null || !dir.isDirectory() || !AIWorldMain.isValidSlot(dir.getName())
						|| AIWorldMain.DEFAULT_SLOT.equals(dir.getName())) {
					continue;
				}
				if (worldSlotHasSave(dir)) {
					count++;
				}
			}
		}
		return count;
	}

	/** 存档槽里是否有可读档的数据。 */
	private static boolean worldSlotHasSave(File dir) {
		return new File(dir, "save.json").isFile() || new File(dir, "session.json").isFile();
	}

	/**
	 * 重命名存档：更新该槽的 {@code save.json} 与列表缓存。
	 * <p>传空名称表示恢复用玩家名显示；名称最长 30 字。</p>
	 *
	 * @param app  应用目录名
	 * @param uid  用户 ID
	 * @param slot 存档槽
	 * @param name 新名称
	 * @return 重命名结果
	 */
	@HttpPath("/world/rename")
	@Adapter
	@HttpMethod("POST")
	public ResultDTO worldRename(@Query("app") String app, @Query("uid") String uid,
			@Query("slot") String slot, @Query("name") String name) {
		ApplicationAttributes attr = apps.get(app);
		if (attr == null || !(attr.app instanceof AIWorldMain)) {
			return new ResultDTO(400, "应用不存在");
		}
		if (!AIWorldMain.isValidSlot(slot)) {
			return new ResultDTO(400, "存档槽不合法");
		}
		AIWorldMain world = (AIWorldMain) attr.app;
		try {
			world.renameSave(uid, slot, name);
			String title = name == null ? "" : name.trim();
			if (title.length() > 30) {
				title = title.substring(0, 30);
			}
			return new ResultDTO(200, JsonBuilder.object().add("title", title).end());
		} catch (IOException e) {
			logger.printStackTrace(e);
			return new ResultDTO(500, "重命名失败");
		}
	}

	/**
	 * 删除一个存档槽：先关闭该槽的活动会话，再删除槽目录。
	 * <p>默认槽是用户根目录，只删除存档文件，保留其下的 {@code slots/}。</p>
	 *
	 * @param app  应用目录名
	 * @param uid  用户 ID
	 * @param slot 存档槽
	 * @return 删除结果
	 */
	@HttpPath("/world/delete")
	@Adapter
	@HttpMethod("POST")
	public ResultDTO worldDelete(@Query("app") String app, @Query("uid") String uid, @Query("slot") String slot) {
		ApplicationAttributes attr = apps.get(app);
		if (attr == null || !(attr.app instanceof AIWorldMain)) {
			return new ResultDTO(400, "应用不存在");
		}
		if (!AIWorldMain.isValidSlot(slot)) {
			return new ResultDTO(400, "存档槽不合法");
		}
		AIWorldMain world = (AIWorldMain) attr.app;
		String sid = world.sessionId(app, uid, slot);
		// 删除旧版默认槽前先迁移，保证删到的是真正的存档文件
		if (AIWorldMain.DEFAULT_SLOT.equals(slot)) {
			migrateLegacyWorldSave(world, app, uid);
		}
		cancelRelease(sid);
		AISession active = uidsockets.remove(sid);
		if (active != null) {
			// 强制结束：连接要先断开，否则另一个页面会一直连着一个已关闭的会话
			if (active instanceof WebSocketAISession) {
				((WebSocketAISession) active).closeConnections();
			}
			try {
				active.close();
			} catch (Throwable t) {
				logger.printStackTrace(t);
			}
		}
		deleteWorldSlot(world.worldSlotDir(uid, slot));
		if (worldSaveCache != null) {
			worldSaveCache.delete(app, uid, AIWorldMain.normalizeSlot(slot));
		}
		return new ResultDTO(200, JsonBuilder.object().add("deleted", true).end());
	}

	/**
	 * WebSocket端点：世界模型专用连接。
	 * <p>
	 * 只按 {@code app + userId + slot} 建连：不创建 {@code chats}/{@code chatdata} 记录，
	 * 也不读写 {@code save/saveData/<chatid>.json}。会话存档位于该存档槽目录下的
	 * {@code session.json}；{@code slot} 省略时使用默认槽（旧版单存档目录）。
	 * </p>
	 *
	 * @param req 请求对象
	 * @param res 响应对象
	 */
	@HttpPath("/worldsocket")
	public void worldSocket(Request req, Response res) {
		String app = req.getQuery().get("app");
		String uid = req.getQuery().get("userId");
		String slot = requestedSlot(req.getQuery().get("slot"));
		if (slot == null) {
			res.write(400, "存档槽不合法");
			return;
		}
		ApplicationAttributes attr = apps.get(app);
		if (attr == null || !(attr.app instanceof AIWorldMain)) {
			res.write(400, "World app does not exist");
			return;
		}
		AIWorldMain world = (AIWorldMain) attr.app;
		String sid = world.sessionId(app, uid, slot);
		// 与聊天会话共用加载锁语义：同一个世界会话只加载一次
		Object loadLock = sessionLoadLocks.computeIfAbsent(sid, key -> new Object());
		AISession state;
		synchronized (loadLock) {
			state = uidsockets.get(sid);
			if (state == null) {
				// 旧版单存档：进入默认槽前先把它整理成 slots/default（此时肯定没有活动会话）
				if (AIWorldMain.DEFAULT_SLOT.equals(slot)) {
					migrateLegacyWorldSave(world, app, uid);
				}
				File data = world.sessionFile(uid, slot);
				boolean existed = data.isFile();
				try {
					state = loadWorldSession(uid, sid, attr, data, slot);
					// 已有存档才走 onLoad；全新槽位由 onOpen 的 provideInitial 负责开场，避免重复弹命名
					if (existed) {
						state.onLoad();
					}
					logger.info("AI " + sid + " Loaded");
				} catch (JsonSyntaxException | IOException e) {
					getLogger().printStackTrace(e);
					res.write(500, "加载失败");
					return;
				}
				uidsockets.put(sid, state);
			}
		}
		res.suscribeWebsocketEvents((WebsocketEvents) state);
	}

	/**
	 * 世界会话状态：给页面提供显示名，并告诉它该槽是否已有会话存档。
	 *
	 * @param app  应用目录名
	 * @param uid  用户 ID
	 * @param slot 存档槽
	 * @return 世界应用信息
	 */
	@HttpPath("/worldstatus")
	@Adapter
	@HttpMethod("GET")
	public ResultDTO worldStatus(@Query("app") String app, @Query("uid") String uid, @Query("slot") String slot) {
		ApplicationAttributes attr = apps.get(app);
		if (attr == null || !(attr.app instanceof AIWorldMain)) {
			return new ResultDTO(400, "应用不存在");
		}
		String resolvedSlot = requestedSlot(slot);
		if (resolvedSlot == null) {
			return new ResultDTO(400, "存档槽不合法");
		}
		AIWorldMain world = (AIWorldMain) attr.app;
		return new ResultDTO(200, JsonBuilder.object()
				.add("app", app)
				.add("name", attr.getName())
				.add("slot", resolvedSlot)
				.add("hasSave", world.sessionFile(uid, resolvedSlot).isFile())
				.end());
	}

	/**
	 * 世界会话的历史导出（不依赖 chatid）。
	 *
	 * @param uid  用户 ID
	 * @param app  应用目录名
	 * @param slot 存档槽
	 * @return UTF-8 文本文件
	 */
	@HttpPath("/world/export")
	@Adapter
	@HttpMethod("POST")
	public ResultDTO worldExport(@Query("uid") String uid, @Query("app") String app, @Query("slot") String slot) {
		String resolvedSlot = requestedSlot(slot);
		if (resolvedSlot == null) {
			return new ResultDTO(400, "存档槽不合法");
		}
		AISession state = null;
		try {
			state = getOrLoadWorldSession(app, uid, resolvedSlot);
			if (state != null) {
				ByteArrayOutputStream baos = new ByteArrayOutputStream();
				try {
					baos.write(0xEF);
					baos.write(0xBB);
					baos.write(0xBF); // UTF-8 BOM
					baos.write(state.constructBackLog().getBytes(StandardCharsets.UTF_8));
				} catch (IOException e) {
					getLogger().printStackTrace(e);
					return new ResultDTO(500, "内部服务器错误");
				}
				ResultDTO res = new ResultDTO(200, baos.toByteArray());
				res.addHeader(HttpHeaderNames.CONTENT_DISPOSITION,
						"attachment; filename=\"" + new String(exportFileName("故事导出-", state.getBrief())
								.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1) + "\"");
				res.addHeader(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=utf-8");
				res.addHeader(HttpHeaderNames.CACHE_CONTROL, "private, no-store, no-cache, must-revalidate");
				res.addHeader(HttpHeaderNames.PRAGMA, "no-cache");
				res.addHeader(HttpHeaderNames.EXPIRES, "0");
				return res;
			}
		} catch (IOException e) {
			getLogger().printStackTrace(e);
			return new ResultDTO(500, "Internal Server Error");
		} finally {
			closeTemporarySession(state);
		}
		return new ResultDTO(401, "Unauthorized");
	}

	/** 世界专用会话：不存在就加载一份（不放进活跃表，调用方负责关闭）。 */
	private AISession getOrLoadWorldSession(String app, String uid, String slot) throws IOException {
		ApplicationAttributes attr = apps.get(app);
		if (attr == null || !(attr.app instanceof AIWorldMain)) {
			return null;
		}
		AIWorldMain world = (AIWorldMain) attr.app;
		String sid = world.sessionId(app, uid, slot);
		AISession state = uidsockets.get(sid);
		if (state != null) {
			return state;
		}
		Object loadLock = sessionLoadLocks.computeIfAbsent(sid, key -> new Object());
		synchronized (loadLock) {
			state = uidsockets.get(sid);
			if (state != null) {
				return state;
			}
			return loadWorldSession(uid, sid, attr, world.sessionFile(uid, slot), slot);
		}
	}

	/** 构造世界专用会话（{@link WorldSession}），存档读写对应的存档槽目录。 */
	private AISession loadWorldSession(String uid, String sid, ApplicationAttributes attr, File data, String slot)
			throws IOException {
		AISession session = new WorldSession(this, uid, sid, attr.app, attr, data,
				AIApplication.saveDataFromJson(data));
		// 世界应用通过会话 extra 里的 worldSlot 决定读写哪个存档槽
		session.getExtra().put("worldSlot", AIWorldMain.normalizeSlot(slot));
		return session;
	}

	/** 读取应用 {@code meta.json} 里的 {@code menu} 配置（主界面背景/图层等），失败返回空对象。 */
	private JsonObject readWorldMenuMeta(String app) {
		File metaFile = new File(new File(parent, "apps"), app + "/meta.json");
		if (!metaFile.isFile()) {
			return new JsonObject();
		}
		try {
			JsonObject meta = JsonParser.parseString(FileUtil.readString(metaFile)).getAsJsonObject();
			JsonElement menu = meta.get("menu");
			return menu != null && menu.isJsonObject() ? menu.getAsJsonObject() : new JsonObject();
		} catch (Throwable t) {
			getLogger().printStackTrace(t);
			return new JsonObject();
		}
	}

	/** 删除一个存档槽目录（默认槽现在也是 slots/default，不再需要特殊保留逻辑）。 */
	private void deleteWorldSlot(File dir) {
		if (dir == null || !dir.isDirectory()) {
			return;
		}
		File[] files = dir.listFiles();
		if (files == null) {
			return;
		}
		for (File file : files) {
			deleteRecursively(file);
		}
	}

	/** 递归删除文件/目录。 */
	private void deleteRecursively(File file) {
		if (file == null) {
			return;
		}
		if (file.isDirectory()) {
			File[] children = file.listFiles();
			if (children != null) {
				for (File child : children) {
					deleteRecursively(child);
				}
			}
		}
		if (!file.delete()) {
			logger.warning("删除存档文件失败：" + file);
		}
	}

	/**
	 * 根据用户 ID、对话 ID 修改备注。
	 * 若对应的 chats 记录存在且未被移除，且 chatdata 中已有记录则更新，否则插入新记录。
	 */
	@HttpPath("/updateRemark")
	@Adapter
	@HttpMethod("POST")
	public ResultDTO updateRemark(@Query("uid") String userId, @PostQuery("chatid") String chatId,@PostQuery("remark") String newRemark) {
		  // 1. 校验对话是否存在且未被移除
	    String checkChatSql = "SELECT 1 FROM chats WHERE uid = ? AND chatid = ? AND status != '" + STATUS_REMOVED + "'";
	    try (PreparedStatement ps = database.prepareStatement(checkChatSql)) {
	        ps.setString(1, userId);
	        ps.setString(2, chatId);
	        try (ResultSet rs = ps.executeQuery()) {
	            if (!rs.next()) {
	                return new ResultDTO(404,"对话不存在或已被移除");
	            }
	        }
	    } catch (SQLException e) {
			getLogger().printStackTrace(e);
			return new ResultDTO(500,"内部错误");
		}

	    // 2. 检查chatdata中是否已有记录
	    String checkDataSql = "SELECT 1 FROM chatdata WHERE chatid = ?";
	    boolean exists;
	    try (PreparedStatement ps = database.prepareStatement(checkDataSql)) {
	        ps.setString(1, chatId);
	        try (ResultSet rs = ps.executeQuery()) {
	            exists = rs.next();
	        }
	    } catch (SQLException e) {
			getLogger().printStackTrace(e);

			return new ResultDTO(500,"内部错误");
		}

	    // 3. 更新或插入
	    if (exists) {
	        String updateSql = "UPDATE chatdata SET remark = ? WHERE chatid = ?";
	        try (PreparedStatement ps = database.prepareStatement(updateSql)) {
	            ps.setString(1, newRemark);
	            ps.setString(2, chatId);
	            ps.executeUpdate();
	        } catch (SQLException e) {
				getLogger().printStackTrace(e);

				return new ResultDTO(500,"内部错误");
			}
	    } else {
	        String insertSql = "INSERT INTO chatdata (chatid, remark, selected) VALUES (?, ?, ?)";
	        try (PreparedStatement ps = database.prepareStatement(insertSql)) {
	            ps.setString(1, chatId);
	            ps.setString(2, newRemark);
	            ps.setString(3, "");   // selected默认为空字符串
	            ps.executeUpdate();
	        } catch (SQLException e) {
				getLogger().printStackTrace(e);
				return new ResultDTO(500,"内部错误");
			}
	    }
	    String remarkSql = "SELECT remark FROM chatdata WHERE chatid = ?";
	    try (PreparedStatement remarkStmt = database.prepareStatement(remarkSql)) {
	    	remarkStmt.setString(1, chatId);
	        try (ResultSet rs = remarkStmt.executeQuery()) {
	            if (rs.next()) {
	                return new ResultDTO(200,rs.getString(1));
	            }
	        }
	    } catch (SQLException e) {
			getLogger().printStackTrace(e);
			return new ResultDTO(500,"内部错误");
	    }
	    return new ResultDTO(404,"对话不存在或已被移除");
	}

	/**
	 * 根据用户 ID、对话 ID、智能体名称，将该用户该智能体下所有未归档、未移除对话的
	 * selected 设为 0，并将指定对话的 selected 设为 1。若 chatdata 中缺少记录则自动插入。
	 */
	@HttpPath("/updateSelection")
	@Adapter
	@HttpMethod("POST")
	public ResultDTO updateSelected(@Query("uid") String userId,@PostQuery("chatid") String chatId,@PostQuery("appid") String appName) {
		 // 开启事务（保证原子性）
	    try {
			database.setAutoCommit(false);
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
	    try {
	        // 1. 获取该用户该智能体所有进行中的对话ID（归档与移除的存档不参与选中）
	        String selectChatsSql = "SELECT chatid FROM chats WHERE uid = ? AND app = ? AND status = '" + STATUS_NORMAL + "'";
	        java.util.List<String> chatids = new java.util.ArrayList<>();
	        try (PreparedStatement ps = database.prepareStatement(selectChatsSql)) {
	            ps.setString(1, userId);
	            ps.setString(2, appName);
	            try (ResultSet rs = ps.executeQuery()) {
	                while (rs.next()) {
	                    chatids.add(rs.getString("chatid"));
	                }
	            }
	        }

	        // 2. 确保每个对话在chatdata中都有记录，并设置selected=0
	        for (String chatid : chatids) {
	            // 检查是否存在
	            String checkSql = "SELECT 1 FROM chatdata WHERE chatid = ?";
	            boolean exists;
	            try (PreparedStatement ps = database.prepareStatement(checkSql)) {
	                ps.setString(1, chatid);
	                try (ResultSet rs = ps.executeQuery()) {
	                    exists = rs.next();
	                }
	            }
	            if (exists) {
	                String updateSql = "UPDATE chatdata SET selected = '0' WHERE chatid = ?";
	                try (PreparedStatement ps = database.prepareStatement(updateSql)) {
	                    ps.setString(1, chatid);
	                    ps.executeUpdate();
	                }
	            } else {
	                String insertSql = "INSERT INTO chatdata (chatid, remark, selected) VALUES (?, ?, ?)";
	                try (PreparedStatement ps = database.prepareStatement(insertSql)) {
	                    ps.setString(1, chatid);
	                    ps.setString(2, "");   // remark默认空字符串
	                    ps.setString(3, "0");
	                    ps.executeUpdate();
	                }
	            }
	        }
	        if(chatId.isEmpty()) {
	        	 database.commit();
	        	return new ResultDTO(200,"");
	        }
	        // 3. 验证目标对话是否属于上述集合（即进行中、属于该用户与该智能体）
	        if (!chatids.contains(chatId)) {
	        	throw new IllegalStateException("目标对话不存在、已归档或不属于指定智能体");
	        }

	        // 4. 将目标对话的selected设为1
	        String checkTargetSql = "SELECT 1 FROM chatdata WHERE chatid = ?";
	        boolean targetExists;
	        try (PreparedStatement ps = database.prepareStatement(checkTargetSql)) {
	            ps.setString(1, chatId);
	            try (ResultSet rs = ps.executeQuery()) {
	                targetExists = rs.next();
	            }
	        }
	        if (targetExists) {
	            String updateSql = "UPDATE chatdata SET selected = '1' WHERE chatid = ?";
	            try (PreparedStatement ps = database.prepareStatement(updateSql)) {
	                ps.setString(1, chatId);
	                ps.executeUpdate();
	            }
	        } else {
	            String insertSql = "INSERT INTO chatdata (chatid, remark, selected) VALUES (?, ?, ?)";
	            try (PreparedStatement ps = database.prepareStatement(insertSql)) {
	                ps.setString(1, chatId);
	                ps.setString(2, "");
	                ps.setString(3, "1");
	                ps.executeUpdate();
	            }
	        }

	        database.commit();
	    } catch (SQLException e) {
	        try {
				database.rollback();
			} catch (SQLException e1) {
				getLogger().printStackTrace(e1);
			}
	        return new ResultDTO(500,"内部错误");
	    }catch(IllegalStateException ex) {
	    	 try {
					database.rollback();
				} catch (SQLException e1) {
					getLogger().printStackTrace(e1);
				}
		        return new ResultDTO(400,ex.getMessage());
	    	
	    } finally {
	        try {
				database.setAutoCommit(true);
			} catch (SQLException e) {
				getLogger().printStackTrace(e);
			}
	    }
	    return new ResultDTO(200,chatId);
	}

	/**
	 * 查询存档管理页所需的对话详情：应用名称、对话名称、时间、消耗（chats.price 主表字段）、
	 * 备注与"当前存档"选中标记。
	 * <p>
	 * 通过 {@code archived} 参数切换查看进行中或已归档的存档；两种状态都排除已移除的存档。
	 * 结果按时间倒序，方便前端直接渲染。
	 * </p>
	 *
	 * @param uid      用户ID
	 * @param appName  应用ID
	 * @param archived 为 "1" 时返回已归档存档，否则返回进行中的存档
	 * @return JSON数组，每个元素为一个存档
	 * @throws SQLException 查询失败
	 */
	@HttpPath("/queryArchives")
	@Adapter
	@HttpMethod("GET")
	public ResultDTO queryChats(@Query("uid") String uid,@Query("appid") String appName,
		@Query("archived") String archived) throws SQLException {
	    if (appName == null || appName.isEmpty())
	    	return new ResultDTO(400,"缺少应用ID");
	    ApplicationAttributes attr = apps.get(appName);
		if(attr==null)
			return new ResultDTO(400,"应用不存在");
	    String status = "1".equals(archived) || "true".equalsIgnoreCase(archived)
	    	? STATUS_ARCHIVED : STATUS_NORMAL;
	    // price 直接读主表，不再连 price 表
	    String sql = "SELECT c.chatid, c.brief, c.time, c.price, c.status, d.remark, d.selected " +
	                 "FROM chats c " +
	                 "LEFT JOIN chatdata d ON c.chatid = d.chatid " +
	                 "WHERE c.uid = ? AND c.app = ? AND c.status = ? " +
	                 "ORDER BY c.time DESC";

	    JsonArray ja = new JsonArray();
	    try (PreparedStatement ps = database.prepareStatement(sql)) {
	        ps.setString(1, uid);
	        ps.setString(2, appName);
	        ps.setString(3, status);
	        try (ResultSet rs = ps.executeQuery()) {
	            while (rs.next()) {
	                JsonObject obj = new JsonObject();
	                obj.addProperty("chatid", rs.getString("chatid"));
	                obj.addProperty("appname", appName);
	                obj.addProperty("app", appName);
	                obj.addProperty("time", rs.getString("time")); // 时间戳转为字符串
	                String brief = rs.getString("brief");
	                obj.addProperty("name", brief == null ? "新对话" : brief);
	                String price = rs.getString("price");
	                obj.addProperty("price", price == null || price.isEmpty() ? "0.00" : price);
	                obj.addProperty("status", rs.getString("status") == null ? STATUS_NORMAL : rs.getString("status"));
	                obj.addProperty("remark", rs.getString("remark") == null ? "" : rs.getString("remark"));
	                obj.addProperty("selected", rs.getString("selected") == null ? "" : rs.getString("selected"));
	                ja.add(obj);
	            }
	        }
	    }
	    return new ResultDTO(200,ja);
	}

	/**
	 * 请求卸载会话：引用（连接/生成/后台任务）归零后开始计时。
	 * <p>
	 * 延迟卸载的语义：
	 * </p>
	 * <ul>
	 *   <li>引用归零时排一个 {@link #SESSION_RELEASE_DELAY_MS} 的计时器，同一个会话只保留一个；</li>
	 *   <li>计时期间引用恢复（例如刷新后重连）由 {@link #cancelRelease(String)} 取消计时，会话继续复用；</li>
	 *   <li>计时到点后再复核一次引用，仍为 0 才真正关闭并从活跃会话表移除。</li>
	 * </ul>
	 * <p>
	 * 延迟窗口内复用同一个会话对象，可以避免「断开→立刻卸载→重连又加载」的抖动，
	 * 也保证朗读等后台任务能把迟到的帧补发给重连后的连接。
	 * </p>
	 *
	 * @param session 要释放的会话对象
	 */
	public void markRelease(ChatIdentity session) {
		if (session == null)
			return;
		if (SESSION_RELEASE_DELAY_MS <= 0L) {
			// 配置为立即卸载：直接走复核+关闭
			releaseNow(session);
			return;
		}
		final String chatId = session.getChatId();
		pendingReleases.compute(chatId, (id, running) -> {
			// 已有计时器就不重置：引用归零的时间点才是计时起点
			if (running != null && !running.isDone() && !running.isCancelled())
				return running;
			try {
				return sessionReleaseTimer.schedule(() -> releaseIfStillIdle(session),
						SESSION_RELEASE_DELAY_MS, TimeUnit.MILLISECONDS);
			} catch (RejectedExecutionException ex) {
				// 服务正在关闭：退化为立即卸载，避免会话残留
				releaseNow(session);
				return null;
			}
		});
	}

	/**
	 * 取消待执行的卸载计时器（连接重新建立 / 会话被重新使用时调用）。
	 *
	 * @param chatId 对话ID
	 */
	public void cancelRelease(String chatId) {
		if (chatId == null)
			return;
		ScheduledFuture<?> pending = pendingReleases.remove(chatId);
		if (pending != null) {
			pending.cancel(false);
			logger.info("AI " + chatId + " 取消卸载（引用恢复）");
		}
	}

	/**
	 * 上行帧回执缓存（应用层重传去重）。
	 *
	 * @return 服务级的回执缓存
	 */
	public FrameAckCache getFrameAcks() {
		return frameAcks;
	}

	/** 计时到点：复核引用，仍然为空才卸载。 */
	private void releaseIfStillIdle(ChatIdentity session) {
		pendingReleases.remove(session.getChatId());
		releaseNow(session);
	}

	/** 真正卸载：认领成功（仍无引用且未被卸载过）后关闭会话并从活跃会话表移除。 */
	private void releaseNow(ChatIdentity session) {
		if (!session.claimRelease())
			return;
		String chatId = session.getChatId();
		// 只有表里还是同一个会话实例时才摘除；同一存档被新实例接管时不碰它
		uidsockets.remove(chatId, session);
		logger.info("AI " + chatId + " UnLoaded");
		try {
			session.close();
		} catch (IOException e) {
			e.printStackTrace();
		}
	}

	@Override
	public SimpleLogger getLogger() {
		return logger;
	}

	@Override
	public String getName() {
		return "聊天";
	}



	/**
	 * 设置用户免费限额覆盖（若freeLimit <= 0则删除覆盖记录，恢复使用默认值）
	 * 
	 * @param userId    用户ID
	 * @param freeLimit 自定义免费限额（>0表示设置，<=0表示删除覆盖）
	 * @throws SQLException 数据库操作异常
	 */
	public synchronized void setFreeLimitOverride(String userId, int freeLimit){
		if (freeLimit > 0) {
			String sql = "INSERT INTO user_free_limit_override (user_id, free_limit) VALUES (?, ?) "
				+ "ON CONFLICT(user_id) DO UPDATE SET free_limit = ?";
			try (PreparedStatement pstmt = database.prepareStatement(sql)) {
				pstmt.setString(1, userId);
				pstmt.setInt(2, freeLimit);
				pstmt.setInt(3, freeLimit);
				pstmt.executeUpdate();
			} catch (SQLException e) {
				getLogger().printStackTrace(e);
			}
		} else {
			String sql = "DELETE FROM user_free_limit_override WHERE user_id = ?";
			try (PreparedStatement pstmt = database.prepareStatement(sql)) {
				pstmt.setString(1, userId);
				pstmt.executeUpdate();
			} catch (SQLException e) {
				getLogger().printStackTrace(e);
			}
		}
	}

	/**
	 * 获取用户的实际免费每日限额（优先使用覆盖表，否则返回全局默认值）
	 * 
	 * @param userId 用户ID
	 * @return 免费每日限额
	 * @throws SQLException 数据库操作异常
	 */
	private int getUserFreeLimit(String userId) {
		String sql = "SELECT free_limit FROM user_free_limit_override WHERE user_id = ?";
		try (PreparedStatement pstmt = database.prepareStatement(sql)) {
			pstmt.setString(1, userId);
			ResultSet rs = pstmt.executeQuery();
			if (rs.next()) {
				return rs.getInt("free_limit");
			}
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
		return DEFAULT_FREE_DAILY_LIMIT;
	}

	/**
	 * 增加付费token（系统充值），并写入来源为"充值"的配额增加记录
	 * 
	 * @param userId 用户ID
	 * @param amount 增加数量（必须为正数）
	 * @throws SQLException 数据库操作异常
	 */
	public synchronized void increasePaidTokens(String userId, int amount){
		if (amount <= 0) {
			throw new IllegalArgumentException("增加数量必须为正数");
		}
		addPaidBalance(userId, amount, INCREASE_SOURCE_RECHARGE, null);
	}

	/**
	 * 直接为用户增加付费（补充）额度，并写入配额增加记录
	 * 
	 * @param userId 用户ID
	 * @param amount 增加数量
	 * @param source 增加来源（充值/签到获取/兑换码获取/新用户赠送）
	 * @param detail 增加详情（可为null，如兑换使用的兑换码）
	 * @return true表示写入成功
	 */
	private boolean addPaidBalance(String userId, int amount, String source, String detail) {
		String sql = "INSERT INTO user_paid_balance (user_id, balance) VALUES (?, ?) "
			+ "ON CONFLICT(user_id) DO UPDATE SET balance = balance + ?";
		try (PreparedStatement pstmt = database.prepareStatement(sql)) {
			pstmt.setString(1, userId);
			pstmt.setInt(2, amount);
			pstmt.setInt(3, amount);
			pstmt.executeUpdate();
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
			return false;
		}
		// 增加成功后写入配额增加记录
		recordQuotaIncrease(userId, source, amount, detail);
		return true;
	}

	/**
	 * 写入一条配额增加记录
	 * 
	 * @param userId 用户ID
	 * @param source 增加来源（充值/签到获取/兑换码获取/新用户赠送）
	 * @param amount 增加数量（小于等于0时不记录）
	 * @param detail 增加详情（可为null）
	 */
	private void recordQuotaIncrease(String userId, String source, int amount, String detail) {
		if (amount <= 0 || userId == null || userId.trim().isEmpty() || source == null) {
			return;
		}
		String date = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);
		String sql = "INSERT INTO quota_increase_record (user_id, source, amount, detail, date) VALUES (?, ?, ?, ?, ?)";
		try (PreparedStatement pstmt = database.prepareStatement(sql)) {
			pstmt.setString(1, userId);
			pstmt.setString(2, source);
			pstmt.setInt(3, amount);
			pstmt.setString(4, detail == null ? "" : detail);
			pstmt.setString(5, date);
			pstmt.executeUpdate();
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
	}

	/**
	 * 判断用户是否已存在指定来源的配额增加记录
	 * 
	 * @param userId 用户ID
	 * @param source 增加来源
	 * @return true表示已存在
	 */
	private boolean hasQuotaIncrease(String userId, String source) {
		if (userId == null || source == null) {
			return false;
		}
		String sql = "SELECT 1 FROM quota_increase_record WHERE user_id = ? AND source = ? LIMIT 1";
		try (PreparedStatement pstmt = database.prepareStatement(sql)) {
			pstmt.setString(1, userId);
			pstmt.setString(2, source);
			try (ResultSet rs = pstmt.executeQuery()) {
				return rs.next();
			}
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
		return false;
	}

	/**
	 * 获取用户剩余token（免费+付费）
	 * 
	 * @param userId 用户ID
	 * @return TokenRemaining对象，包含免费总额度、付费剩余和今日免费已使用量，
	 *         以及新用户福利是否已领取（未领取时前端显示"新用户领取"入口，领取后不再显示）
	 * @throws SQLException 数据库操作异常
	 */
	@HttpMethod("GET")
	@HttpPath("/useToday")
	@Adapter
	public ResultDTO getRemainingTokens(@Query("uid")String userId) {
		// 获取当天已使用的免费token和用户免费限额
		String today = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);
		int freeUsed = getDailyFreeUsed(userId, today);
		int freeLimit = getUserFreeLimit(userId);
		int paidUsed = getDailyPaidUsed(userId);
		// 获取付费余额
		int paidRemaining = getPaidBalance(userId);
		// 今日是否已签到
		boolean checkedIn = hasCheckedIn(userId, today);
		// 新用户福利是否已被领取（领取过则前端不再显示领取入口）
		boolean newUserClaimed = hasQuotaIncrease(userId, INCREASE_SOURCE_NEW_USER);
		// 充值上限：补充配额总量达到上限后禁止继续充值
		int rechargeRemainingTokens = Math.max(0, maxPaidBalance - paidRemaining);
		boolean rechargeAllowed = rechargeRemainingTokens >= tokensForAmount(MIN_RECHARGE_AMOUNT);

		return new ResultDTO(200,JsonBuilder.object().add("freeTotal", freeLimit).add("paidRemaining", paidRemaining)
				.add("freeCost", freeUsed).add("paidCost", paidUsed)
				.add("checkedIn", checkedIn).add("checkinReward", DAILY_CHECKIN_REWARD)
				.add("newUserClaimed", newUserClaimed).add("newUserGift", NEW_USER_GIFT)
				// 充值入口配置：是否可用、金额与配额换算比、单次金额范围、是否还能继续充值
				.add("rechargeEnabled", !paymentCookie.isEmpty())
				.add("tokensPerYuan", TOKENS_PER_YUAN)
				.add("minRecharge", MIN_RECHARGE_AMOUNT.toPlainString())
				.add("maxRecharge", maxRechargeAmount.toPlainString())
				.add("rechargeAllowed", rechargeAllowed));
	}

	/**
	 * 领取新用户福利：每个用户只能领取一次，成功后获得固定数量的补充额度（{@link #NEW_USER_GIFT}）。
	 * <p>
	 * 以配额增加记录中是否已存在"新用户赠送"记录作为是否已领取的标记，领取后前端不再显示该入口。
	 * </p>
	 * 
	 * @param userId 用户ID
	 * @return 领取结果，成功时返回提示信息
	 */
	@HttpMethod("GET")
	@HttpPath("/claimNewUserGift")
	@Adapter
	public ResultDTO claimNewUserGift(@Query("uid")String userId) {
		if (userId == null || userId.trim().isEmpty()) {
			return new ResultDTO(400, "缺少用户ID");
		}
		synchronized (lock) {
			// 1. 校验是否已经领取过
			if (hasQuotaIncrease(userId, INCREASE_SOURCE_NEW_USER)) {
				return new ResultDTO(400, "新用户福利已领取");
			}
			// 2. 发放补充额度并写入来源为"新用户赠送"的配额增加记录
			if (!addPaidBalance(userId, NEW_USER_GIFT, INCREASE_SOURCE_NEW_USER, null)) {
				return new ResultDTO(500, "领取失败，系统错误，请稍后再试");
			}
			return new ResultDTO(200, "领取成功，获得 " + NEW_USER_GIFT + " 补充额度");
		}
	}

	/**
	 * 每日签到：每个用户每天只能签到一次，成功后获得固定数量的补充额度。
	 *
	 * @param userId 用户ID
	 * @return 签到结果，成功时返回提示信息
	 */
	@HttpMethod("GET")
	@HttpPath("/checkin")
	@Adapter
	public ResultDTO dailyCheckIn(@Query("uid")String userId) {
		if (userId == null || userId.trim().isEmpty()) {
			return new ResultDTO(400, "缺少用户ID");
		}
		String today = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);
		synchronized (lock) {
			// 1. 校验今日是否已经签到
			if (hasCheckedIn(userId, today)) {
				return new ResultDTO(400, "今日已签到，明天再来吧");
			}
			// 2. 写入签到记录，主键冲突（并发下已被签到）则忽略
			String insertCheckin = "INSERT OR IGNORE INTO daily_checkin (user_id, date, amount) VALUES (?, ?, ?)";
			try (PreparedStatement pstmt = database.prepareStatement(insertCheckin)) {
				pstmt.setString(1, userId);
				pstmt.setString(2, today);
				pstmt.setInt(3, DAILY_CHECKIN_REWARD);
				if (pstmt.executeUpdate() != 1) {
					return new ResultDTO(400, "今日已签到，明天再来吧");
				}
			} catch (SQLException e) {
				getLogger().printStackTrace(e);
				return new ResultDTO(500, "签到失败，系统错误，请稍后再试");
			}
			// 3. 发放补充额度（记录来源为"签到获取"），发放失败则撤销签到记录，保证当天还能重试
			if (!addPaidBalance(userId, DAILY_CHECKIN_REWARD, INCREASE_SOURCE_CHECKIN, null)) {
				removeCheckinRecord(userId, today);
				return new ResultDTO(500, "签到失败，系统错误，请稍后再试");
			}
			return new ResultDTO(200, "签到成功，获得 " + DAILY_CHECKIN_REWARD + " 补充额度");
		}
	}

	/**
	 * 删除签到记录（用于发放额度失败时回滚）
	 *
	 * @param userId 用户ID
	 * @param date   日期（格式：yyyy-MM-dd）
	 */
	private void removeCheckinRecord(String userId, String date) {
		String sql = "DELETE FROM daily_checkin WHERE user_id = ? AND date = ?";
		try (PreparedStatement pstmt = database.prepareStatement(sql)) {
			pstmt.setString(1, userId);
			pstmt.setString(2, date);
			pstmt.executeUpdate();
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
	}

	/**
	 * 检查用户指定日期是否已经签到
	 *
	 * @param userId 用户ID
	 * @param date   日期（格式：yyyy-MM-dd）
	 * @return true表示已签到
	 */
	private boolean hasCheckedIn(String userId, String date) {
		if (userId == null) {
			return false;
		}
		String sql = "SELECT 1 FROM daily_checkin WHERE user_id = ? AND date = ?";
		try (PreparedStatement pstmt = database.prepareStatement(sql)) {
			pstmt.setString(1, userId);
			pstmt.setString(2, date);
			try (ResultSet rs = pstmt.executeQuery()) {
				return rs.next();
			}
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
		return false;
	}

	/**
	 * 检查用户是否还有任何token剩余（免费或付费）
	 * 
	 * @param userId 用户ID
	 * @return true表示还有剩余，false表示已无可用token
	 * @throws SQLException 数据库操作异常
	 */
	public synchronized boolean hasAnyTokenRemaining(String userId) {
		String today = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);
		int freeUsed = getDailyFreeUsed(userId, today);
		int freeLimit = getUserFreeLimit(userId);
		int freeRemaining = freeLimit - freeUsed;
		int paidRemaining = getPaidBalance(userId);
		return freeRemaining + paidRemaining > 0;
	}
	public synchronized boolean hasAnyPaidTokenRemaining(String userId) {
		int paidRemaining = getPaidBalance(userId);
		return  paidRemaining > 2000;
	}
	/**
	 * 消耗token（优先消耗免费，不足时消耗付费）
	 * 
	 * @param userId 用户ID
	 * @param tokens 需要消耗的token数量（必须为正数）
	 * @return true表示消耗成功，false表示总余额不足
	 * @throws SQLException 数据库操作异常
	 */
	public synchronized void consumeTokens(String userId, int tokens) {
		consumeTokens(userId, tokens, null, null);
	}

	/**
	 * 消耗token（优先消耗免费，不足时消耗付费），并记录补充配额消费明细
	 * 
	 * @param userId    用户ID
	 * @param tokens    需要消耗的token数量（必须为正数）
	 * @param chatId    聊天ID（可为null）
	 * @param usageType 使用量类型（可为null）
	 * @throws SQLException 数据库操作异常
	 */
	public synchronized void consumeTokens(String userId, int tokens, String chatId, String usageType) {
		if (tokens <= 0) {
			throw new IllegalArgumentException("消耗数量必须为正数");
		}

		// 开始事务
		try {
			String today = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);

			// 获取当天已使用免费token、用户免费限额和付费余额
			int freeUsed = getDailyFreeUsed(userId, today);
			int freeLimit = getUserFreeLimit(userId);
			int freeRemaining = Math.max(0, freeLimit - freeUsed);
			int paidBalance = getPaidBalance(userId);

			// 计算实际可消耗的免费和付费数量
			int freeConsume = Math.min(tokens, freeRemaining);
			int paidConsume = tokens - freeConsume;

			if(paidConsume>paidBalance) {
				int reminder=paidConsume-paidBalance;
				paidConsume=paidBalance;
				freeConsume+=reminder;
			}

			// 更新daily_usage表（免费消耗）
			if (freeConsume > 0) {
				String upsertFreeSql = "INSERT INTO daily_usage (user_id, date, free_used, paid_used) VALUES (?, ?, ?, 0)"
					+ " ON CONFLICT(user_id, date) DO UPDATE SET free_used = free_used + ?";
				try (PreparedStatement pstmt = database.prepareStatement(upsertFreeSql)) {
					pstmt.setString(1, userId);
					pstmt.setString(2, today);
					pstmt.setInt(3, freeConsume);
					pstmt.setInt(4, freeConsume);
					pstmt.executeUpdate();
				} catch (SQLException e) {
					getLogger().printStackTrace(e);
				}
			}

			// 更新daily_usage表（付费消耗）
			if (paidConsume > 0) {
				String upsertPaidSql = "INSERT INTO daily_usage (user_id, date, free_used, paid_used) VALUES (?, ?, 0, ?)"
					+ " ON CONFLICT(user_id, date) DO UPDATE SET paid_used = paid_used + ?";
				try (PreparedStatement pstmt = database.prepareStatement(upsertPaidSql)) {
					pstmt.setString(1, userId);
					pstmt.setString(2, today);
					pstmt.setInt(3, paidConsume);
					pstmt.setInt(4, paidConsume);
					pstmt.executeUpdate();
				} catch (SQLException e) {
					getLogger().printStackTrace(e);
				}
			}

			// 更新付费余额
			if (paidConsume > 0) {
				String updatePaidSql = "UPDATE user_paid_balance SET balance = balance - ? WHERE user_id = ?";
				try (PreparedStatement pstmt = database.prepareStatement(updatePaidSql)) {
					pstmt.setInt(1, paidConsume);
					pstmt.setString(2, userId);
					pstmt.executeUpdate();
				}
			}

			// 记录补充配额消费明细（仅记录实际消耗补充配额的部分）
			recordPaidUsage(userId, chatId, usageType, paidConsume);
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
	}
	public synchronized void consumePaidTokens(String userId, int tokens) {
		consumePaidTokens(userId, tokens, null, null);
	}

	/**
	 * 消耗补充（付费）配额，并记录补充配额消费明细
	 * 
	 * @param userId    用户ID
	 * @param tokens    需要消耗的token数量（必须为正数）
	 * @param chatId    聊天ID（可为null）
	 * @param usageType 使用量类型（可为null）
	 * @throws SQLException 数据库操作异常
	 */
	public synchronized void consumePaidTokens(String userId, int tokens, String chatId, String usageType) {
		if (tokens <= 0) {
			throw new IllegalArgumentException("消耗数量必须为正数");
		}

		// 开始事务
		try {
			String today = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);
			// 更新daily_usage表（付费消耗）
			if (tokens > 0) {
				String upsertPaidSql = "INSERT INTO daily_usage (user_id, date, free_used, paid_used) VALUES (?, ?, 0, ?)"
					+ " ON CONFLICT(user_id, date) DO UPDATE SET paid_used = paid_used + ?";
				try (PreparedStatement pstmt = database.prepareStatement(upsertPaidSql)) {
					pstmt.setString(1, userId);
					pstmt.setString(2, today);
					pstmt.setInt(3, tokens);
					pstmt.setInt(4, tokens);
					pstmt.executeUpdate();
				} catch (SQLException e) {
					getLogger().printStackTrace(e);
				}
				String updatePaidSql = "UPDATE user_paid_balance SET balance = balance - ? WHERE user_id = ?";
				try (PreparedStatement pstmt = database.prepareStatement(updatePaidSql)) {
					pstmt.setInt(1, tokens);
					pstmt.setString(2, userId);
					pstmt.executeUpdate();
				}
				// 记录补充配额消费明细
				recordPaidUsage(userId, chatId, usageType, tokens);
			}
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
	}

	/**
	 * 写入一条补充配额消费明细记录
	 * 
	 * @param userId    用户ID
	 * @param chatId    聊天ID
	 * @param usageType 使用量类型
	 * @param tokens    消耗的补充配额（小于等于0时不记录）
	 */
	private void recordPaidUsage(String userId, String chatId, String usageType, int tokens) {
		if (tokens <= 0 || userId == null) {
			return;
		}
		String date = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);
		String sql = "INSERT INTO paid_usage_record (user_id, chat_id, usage_type, date, tokens) VALUES (?, ?, ?, ?, ?)";
		try (PreparedStatement pstmt = database.prepareStatement(sql)) {
			pstmt.setString(1, userId);
			pstmt.setString(2, chatId);
			pstmt.setString(3, usageType == null || usageType.trim().isEmpty() ? UsageIntf.DEFAULT_USAGE_NAME : usageType);
			pstmt.setString(4, date);
			pstmt.setInt(5, tokens);
			pstmt.executeUpdate();
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
	}

	/**
	 * 记录免费体验（{@code freeNow}）应用产生的用量。
	 * <p>
	 * freeNow 不扣任何额度（既不用免费额度也不用补充配额），但模型成本真实发生，
	 * 因此单独写入 {@code free_now_usage_record}，只供管理页的“总用量/总成本”统计使用；
	 * 这条记录不参与免费额度、补充配额余额或消费明细的任何计算。
	 * </p>
	 *
	 * @param userId    用户ID
	 * @param chatId    聊天ID（可为 null）
	 * @param usageType 使用量类型（可为 null）
	 * @param tokens    本次用量（等效配额 token，小于等于0时不记录）
	 */
	public synchronized void recordFreeNowUsage(String userId, String chatId, String usageType, long tokens) {
		if (tokens <= 0 || userId == null) {
			return;
		}
		String date = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);
		String sql = "INSERT INTO free_now_usage_record (user_id, chat_id, usage_type, date, tokens) VALUES (?, ?, ?, ?, ?)";
		try (PreparedStatement pstmt = database.prepareStatement(sql)) {
			pstmt.setString(1, userId);
			pstmt.setString(2, chatId);
			pstmt.setString(3, usageType == null || usageType.trim().isEmpty() ? UsageIntf.DEFAULT_USAGE_NAME : usageType);
			pstmt.setString(4, date);
			pstmt.setLong(5, tokens);
			pstmt.executeUpdate();
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
	}
	/**
	 * 查询指定日期范围内每天的免费和付费token用量
	 * 
	 * @param userId    用户ID
	 * @param startDate 起始日期（格式：yyyy-MM-dd）
	 * @param endDate   结束日期（格式：yyyy-MM-dd）
	 * @return 每日用量列表，包含日期、免费用量、付费用量
	 * @throws SQLException 数据库操作异常
	 */
	@HttpMethod("GET")
	@HttpPath("/useHistory")
	@Adapter
	public ResultDTO getDailyUsage(@Query("uid")String userId,@Query("start")String startDate,@Query("end")String endDate){
		LocalDate start = LocalDate.parse(startDate);
		LocalDate end = LocalDate.parse(endDate);
		if (start.isAfter(end)) {
			return new ResultDTO(500,"起始日期不能晚于结束日期");
		}

		// 查询数据库中已有的记录
		String sql = "SELECT date, free_used, paid_used FROM daily_usage WHERE user_id = ? AND date BETWEEN ? AND ?";
		JsonArray ja=new JsonArray();
		try (PreparedStatement pstmt = database.prepareStatement(sql)) {
			pstmt.setString(1, userId);
			pstmt.setString(2, startDate);
			pstmt.setString(3, endDate);
			ResultSet rs = pstmt.executeQuery();
			// 将查询结果存入临时map
			while (rs.next()) {
				String date = rs.getString("date");
				int freeUsed = rs.getInt("free_used");
				int paidUsed = rs.getInt("paid_used");
				ja.add(JsonBuilder.object().add("date", date).add("freeUsed", freeUsed).add("paidUsed", paidUsed).end());
			}
			// 填充所有日期（没有记录的用量为0）
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
			return new ResultDTO(500,"内部错误");
		}
		return new ResultDTO(200,ja);
	}

	/**
	 * 按对话聚合查询补充配额消费记录，用于前端饼图展示。
	 * <p>
	 * 返回数组元素形如：
	 * {@code {"chatId":"...","name":"对话名称","tokens":1234,"count":3,"types":[{"type":"豆包 Seed2 专业","tokens":100}]}}
	 * </p>
	 * 
	 * @param userId    用户ID
	 * @param startDate 起始日期（格式：yyyy-MM-dd，缺省为当月1日）
	 * @param endDate   结束日期（格式：yyyy-MM-dd，缺省为当天）
	 * @return 按对话聚合的消费记录，按消耗量从高到低排序
	 */
	@HttpMethod("GET")
	@HttpPath("/paidUsageRecords")
	@Adapter
	public ResultDTO getPaidUsageRecords(@Query("uid")String userId,@Query("start")String startDate,@Query("end")String endDate){
		if (userId == null || userId.trim().isEmpty()) {
			return new ResultDTO(400,"缺少用户ID");
		}
		LocalDate today = LocalDate.now();
		LocalDate start = parseDateOrDefault(startDate, today.withDayOfMonth(1));
		LocalDate end = parseDateOrDefault(endDate, today);
		if (start == null || end == null) {
			return new ResultDTO(400,"日期格式错误，应为 yyyy-MM-dd");
		}
		if (start.isAfter(end)) {
			return new ResultDTO(400,"起始日期不能晚于结束日期");
		}
		String s = start.format(DateTimeFormatter.ISO_LOCAL_DATE);
		String e = end.format(DateTimeFormatter.ISO_LOCAL_DATE);

		// 对话名称映射：chatid -> brief
		Map<String,String> chatNames = new HashMap<>();
		String nameSql = "SELECT chatid, brief FROM chats WHERE uid = ?";
		try (PreparedStatement pstmt = database.prepareStatement(nameSql)) {
			pstmt.setString(1, userId);
			try (ResultSet rs = pstmt.executeQuery()) {
				while (rs.next()) {
					chatNames.put(rs.getString("chatid"), rs.getString("brief"));
				}
			}
		} catch (SQLException ex) {
			getLogger().printStackTrace(ex);
			return new ResultDTO(500,"内部错误");
		}

		// 按对话 + 使用量类型聚合
		Map<String,JsonObject> byChat = new LinkedHashMap<>();
		String sql = "SELECT chat_id, usage_type, SUM(tokens) AS tokens, COUNT(*) AS cnt FROM paid_usage_record"
			+ " WHERE user_id = ? AND date BETWEEN ? AND ? GROUP BY chat_id, usage_type";
		try (PreparedStatement pstmt = database.prepareStatement(sql)) {
			pstmt.setString(1, userId);
			pstmt.setString(2, s);
			pstmt.setString(3, e);
			try (ResultSet rs = pstmt.executeQuery()) {
				while (rs.next()) {
					String chatId = rs.getString("chat_id");
					String type = rs.getString("usage_type");
					int tokens = rs.getInt("tokens");
					int count = rs.getInt("cnt");
					String key = chatId == null ? "" : chatId;
					JsonObject entry = byChat.get(key);
					if (entry == null) {
						entry = new JsonObject();
						entry.addProperty("chatId", chatId);
						entry.addProperty("name", resolveChatName(chatId, chatNames));
						entry.addProperty("tokens", 0);
						entry.addProperty("count", 0);
						entry.add("types", new JsonArray());
						byChat.put(key, entry);
					}
					entry.addProperty("tokens", entry.get("tokens").getAsInt() + tokens);
					entry.addProperty("count", entry.get("count").getAsInt() + count);
					JsonObject typeObj = new JsonObject();
					typeObj.addProperty("type", type == null || type.isEmpty() ? UsageIntf.DEFAULT_USAGE_NAME : type);
					typeObj.addProperty("tokens", tokens);
					entry.getAsJsonArray("types").add(typeObj);
				}
			}
		} catch (SQLException ex) {
			getLogger().printStackTrace(ex);
			return new ResultDTO(500,"内部错误");
		}

		// 按消耗量从高到低排序
		List<JsonObject> list = new ArrayList<>(byChat.values());
		list.sort((a,b) -> Integer.compare(b.get("tokens").getAsInt(), a.get("tokens").getAsInt()));
		JsonArray ja = new JsonArray();
		for (JsonObject o : list) {
			ja.add(o);
		}
		return new ResultDTO(200,ja);
	}

	/**
	 * 按来源聚合查询指定日期范围内的配额增加记录（充值/签到获取/兑换码获取/新用户赠送），用于前端展示。
	 * <p>
	 * 返回对象形如：
	 * {@code {"total":200000,"sources":[{"source":"签到获取","tokens":50000,"count":1}],
	 * "records":[{"date":"2026-01-01","source":"签到获取","tokens":50000,"detail":""}]}}
	 * </p>
	 * 
	 * @param userId    用户ID
	 * @param startDate 起始日期（格式：yyyy-MM-dd，缺省为当月1日）
	 * @param endDate   结束日期（格式：yyyy-MM-dd，缺省为当天）
	 * @return 配额增加记录，来源按增加量从高到低排序，明细按日期从新到旧排序
	 */
	@HttpMethod("GET")
	@HttpPath("/quotaIncreaseRecords")
	@Adapter
	public ResultDTO getQuotaIncreaseRecords(@Query("uid")String userId,@Query("start")String startDate,@Query("end")String endDate){
		if (userId == null || userId.trim().isEmpty()) {
			return new ResultDTO(400,"缺少用户ID");
		}
		LocalDate today = LocalDate.now();
		LocalDate start = parseDateOrDefault(startDate, today.withDayOfMonth(1));
		LocalDate end = parseDateOrDefault(endDate, today);
		if (start == null || end == null) {
			return new ResultDTO(400,"日期格式错误，应为 yyyy-MM-dd");
		}
		if (start.isAfter(end)) {
			return new ResultDTO(400,"起始日期不能晚于结束日期");
		}
		String s = start.format(DateTimeFormatter.ISO_LOCAL_DATE);
		String e = end.format(DateTimeFormatter.ISO_LOCAL_DATE);

		// 按来源聚合，同时收集明细记录
		Map<String,JsonObject> bySource = new LinkedHashMap<>();
		JsonArray records = new JsonArray();
		int total = 0;
		String sql = "SELECT source, amount, detail, date FROM quota_increase_record"
			+ " WHERE user_id = ? AND date BETWEEN ? AND ? ORDER BY date DESC, id DESC";
		try (PreparedStatement pstmt = database.prepareStatement(sql)) {
			pstmt.setString(1, userId);
			pstmt.setString(2, s);
			pstmt.setString(3, e);
			try (ResultSet rs = pstmt.executeQuery()) {
				while (rs.next()) {
					String source = rs.getString("source");
					int amount = rs.getInt("amount");
					String detail = rs.getString("detail");
					String date = rs.getString("date");
					total += amount;

					JsonObject entry = bySource.get(source);
					if (entry == null) {
						entry = new JsonObject();
						entry.addProperty("source", source);
						entry.addProperty("tokens", 0);
						entry.addProperty("count", 0);
						bySource.put(source, entry);
					}
					entry.addProperty("tokens", entry.get("tokens").getAsInt() + amount);
					entry.addProperty("count", entry.get("count").getAsInt() + 1);

					JsonObject rec = new JsonObject();
					rec.addProperty("date", date);
					rec.addProperty("source", source);
					rec.addProperty("tokens", amount);
					rec.addProperty("detail", detail == null ? "" : detail);
					records.add(rec);
				}
			}
		} catch (SQLException ex) {
			getLogger().printStackTrace(ex);
			return new ResultDTO(500,"内部错误");
		}

		// 来源按增加量从高到低排序
		List<JsonObject> list = new ArrayList<>(bySource.values());
		list.sort((a,b) -> Integer.compare(b.get("tokens").getAsInt(), a.get("tokens").getAsInt()));
		JsonArray sources = new JsonArray();
		for (JsonObject o : list) {
			sources.add(o);
		}
		JsonObject result = new JsonObject();
		result.addProperty("total", total);
		result.add("sources", sources);
		result.add("records", records);
		return new ResultDTO(200,result);
	}

	/**
	 * 解析日期字符串，为空时返回默认日期
	 * 
	 * @param text    日期字符串（yyyy-MM-dd）
	 * @param defaultDate 默认日期
	 * @return 解析结果，格式错误返回null
	 */
	private static LocalDate parseDateOrDefault(String text, LocalDate defaultDate) {
		if (text == null || text.trim().isEmpty()) {
			return defaultDate;
		}
		try {
			return LocalDate.parse(text.trim());
		} catch (Exception ex) {
			return null;
		}
	}

	/**
	 * 解析对话展示名称：优先使用对话简述，其次按记录是否存在给出兜底名称
	 * 
	 * @param chatId    对话ID
	 * @param chatNames 对话名称映射
	 * @return 展示名称
	 */
	private static String resolveChatName(String chatId, Map<String,String> chatNames) {
		if (chatId == null || chatId.isEmpty()) {
			return "其他消费";
		}
		if (chatNames.containsKey(chatId)) {
			String brief = chatNames.get(chatId);
			if (brief != null && !brief.trim().isEmpty()) {
				return brief;
			}
			return "未命名对话";
		}
		return "已删除对话";
	}

	// ---------- 辅助方法 ----------

	/**
	 * 获取指定用户指定日期的免费已使用量
	 */
	private int getDailyFreeUsed(String userId, String date) {
		String sql = "SELECT free_used FROM daily_usage WHERE user_id = ? AND date = ?";
		try (PreparedStatement pstmt = database.prepareStatement(sql)) {
			pstmt.setString(1, userId);
			pstmt.setString(2, date);
			ResultSet rs = pstmt.executeQuery();
			if (rs.next()) {
				return rs.getInt("free_used");
			}
			return 0;
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
		return 0;
	}
	private int getDailyPaidUsed(String userId) {
		String date = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);
		String sql = "SELECT paid_used FROM daily_usage WHERE user_id = ? AND date = ?";
		try (PreparedStatement pstmt = database.prepareStatement(sql)) {
			pstmt.setString(1, userId);
			pstmt.setString(2, date);
			ResultSet rs = pstmt.executeQuery();
			if (rs.next()) {
				return rs.getInt("paid_used");
			}
			return 0;
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
		return 0;
	}
	/**
	 * 获取用户付费余额
	 */
	private int getPaidBalance(String userId){
		String sql = "SELECT balance FROM user_paid_balance WHERE user_id = ?";
		try (PreparedStatement pstmt = database.prepareStatement(sql)) {
			pstmt.setString(1, userId);
			ResultSet rs = pstmt.executeQuery();
			if (rs.next()) {
				return rs.getInt("balance");
			}
			return 0;
		} catch (SQLException e) {
			getLogger().printStackTrace(e);
		}
		return 0;
	}

	// ---------- DeepSeek 开放平台充值 ----------

	/**
	 * 读取充值凭据（{@code config/deepseek-payment.json}）。
	 * <p>
	 * 取值优先级从高到低为：系统属性 {@code -Ddeepseek_cookie=...}/{@code -Dshumei_device_id=...}、
	 * 配置文件里的 {@code cookie}/{@code shumei_device_id} 字段、内置默认设备指纹。
	 * cookie 没有默认值，未配置时充值功能不可用（相关接口会返回明确的未配置提示）。
	 * </p>
	 *
	 * @param dataFolder 数据目录
	 */
	private void loadPaymentConfig(File dataFolder) {
		JsonObject config = new JsonObject();
		File configFile = ConfigPaths.deepseekPayment(dataFolder);
		if (configFile.isFile()) {
			try {
				config = JsonParser.parseString(FileUtil.readString(configFile)).getAsJsonObject();
			} catch (Throwable ex) {
				logger.warning("充值配置解析失败，改用系统属性/默认值：" + ex.getMessage());
			}
		}
		String cookie = firstNonBlank(System.getProperty("deepseek_cookie"), JsonConfig.getString(config, "cookie"));
		String deviceId = firstNonBlank(System.getProperty("shumei_device_id"),
			JsonConfig.getString(config, "shumei_device_id"), DEFAULT_SHUMEI_DEVICE_ID);
		String authorization = firstNonBlank(System.getProperty("deepseek_authorization"),
			JsonConfig.getString(config, "authorization"));
		paymentCookie = normalizeCookie(cookie);
		paymentShumeiDeviceId = deviceId == null ? DEFAULT_SHUMEI_DEVICE_ID : deviceId;
		paymentAuthorization = normalizeAuthorization(authorization);
		// 充值限额：两个值都可以在配置文件或系统属性中调整
		maxRechargeAmount = readPositiveAmount(config, "max_recharge_amount",
			"deepseek_max_recharge_amount", DEFAULT_MAX_RECHARGE_AMOUNT);
		maxPaidBalance = readPositiveInt(config, "max_paid_balance",
			"deepseek_max_paid_balance", DEFAULT_MAX_PAID_BALANCE);
		if (!paymentAuthorization.isEmpty()) {
			logger.info("DeepSeek 充值已配置 Authorization Bearer");
		}
		if (paymentCookie.isEmpty()) {
			logger.info("DeepSeek 充值未配置 cookie（" + configFile.getPath() + "），充值入口将不可用");
		} else {
			logger.info("DeepSeek 充值已启用：单次最多 " + maxRechargeAmount.toPlainString()
				+ " 元，补充配额总量上限 " + maxPaidBalance + " token");
		}
	}

	/**
	 * 读取正数配置项（系统属性优先，其次配置文件）。
	 *
	 * @param config   配置 JSON
	 * @param key      配置文件字段名
	 * @param property 系统属性名
	 * @param fallback 未配置或配置非法时的默认值
	 * @return 正数配置值
	 */
	private BigDecimal readPositiveAmount(JsonObject config, String key, String property, BigDecimal fallback) {
		String text = firstNonBlank(System.getProperty(property), JsonConfig.getString(config, key));
		if (text == null) {
			return fallback;
		}
		try {
			BigDecimal value = new BigDecimal(text.trim());
			if (value.signum() > 0) {
				return value;
			}
		} catch (NumberFormatException ex) {
			// 统一在下面记录告警
		}
		logger.warning("充值配置 " + key + " 不是正数，使用默认值 " + fallback.toPlainString() + "：" + text);
		return fallback;
	}

	/**
	 * 读取正整数配置项（系统属性优先，其次配置文件）。
	 *
	 * @param config   配置 JSON
	 * @param key      配置文件字段名
	 * @param property 系统属性名
	 * @param fallback 未配置或配置非法时的默认值
	 * @return 正整数配置值
	 */
	private int readPositiveInt(JsonObject config, String key, String property, int fallback) {
		String text = firstNonBlank(System.getProperty(property), JsonConfig.getString(config, key));
		if (text == null) {
			return fallback;
		}
		try {
			long value = Long.parseLong(text.trim());
			if (value > 0 && value <= Integer.MAX_VALUE) {
				return (int) value;
			}
		} catch (NumberFormatException ex) {
			// 统一在下面记录告警
		}
		logger.warning("充值配置 " + key + " 不是正整数，使用默认值 " + fallback + "：" + text);
		return fallback;
	}

	/**
	 * 启动未支付充值订单的后台检查线程。
	 * <p>
	 * 线程按"5 秒 + 0~5 秒随机"的间隔检查所有 {@code CREATED} 订单；支付成功的订单会按
	 * {@link #TOKENS_PER_YUAN} 的换算比增加到对应用户的补充配额。没有未支付订单时不会访问远端接口。
	 * </p>
	 */
	private void startPaymentPoller() {
		if (paymentPoller != null) {
			return;
		}
		paymentPoller = new Thread(this::paymentPollLoop, "deepseek-payment-poller");
		paymentPoller.setDaemon(true);
		paymentPoller.start();
	}

	/** 后台检查循环：固定 5 秒 + 0~5 秒随机的节奏，异常只记录日志，不影响后续检查。 */
	private void paymentPollLoop() {
		while (paymentPollerRunning) {
			try {
				Thread.sleep(PAYMENT_POLL_BASE_INTERVAL_MS + ThreadLocalRandom.current().nextInt(5001));
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				return;
			}
			try {
				pollPendingPaymentOrders();
			} catch (Throwable ex) {
				logger.printStackTrace(ex);
			}
		}
	}

	/** 扫描所有用户的未支付订单，每个用户只拉取一次远端的全部支付订单并更新状态。 */
	private void pollPendingPaymentOrders() {
		Set<String> users = new HashSet<>();
		synchronized (paymentLock) {
			// 未支付订单需要检查；已成功但还没发放配额的订单需要补发
			try (PreparedStatement pstmt = database.prepareStatement(
					"SELECT DISTINCT user_id FROM payment_order WHERE status = ? OR (status = ? AND credited = 0)")) {
				pstmt.setString(1, PAYMENT_STATUS_CREATED);
				pstmt.setString(2, PAYMENT_STATUS_SUCCESS);
				try (ResultSet rs = pstmt.executeQuery()) {
					while (rs.next()) {
						String uid = rs.getString("user_id");
						if (uid != null && !uid.isEmpty()) {
							users.add(uid);
						}
					}
				}
			} catch (SQLException ex) {
				logger.printStackTrace(ex);
				return;
			}
		}
		for (String uid : users) {
			synchronized (paymentLock) {
				refreshPendingPaymentOrders(uid);
			}
		}
	}

	/**
	 * 立即检查指定用户的全部未支付订单。
	 *
	 * @param userId 用户ID
	 * @return true 表示远端检查成功（不代表订单已支付）；false 表示配置缺失或请求失败
	 */
	private boolean refreshPendingPaymentOrders(String userId) {
		// 先把已判定成功但尚未发放配额的订单补发（发放失败或进程中断后的重试）
		creditUncreditedPaymentOrders(userId);
		List<PaymentOrder> pending = listPaymentOrders(
			"SELECT * FROM payment_order WHERE user_id = ? AND status = ?", userId, PAYMENT_STATUS_CREATED);
		if (pending.isEmpty()) {
			return true;
		}
		// 先记录检查时间：状态查询接口据此节流，即使远端请求失败也不会被前端轮询反复触发
		paymentRefreshedAt.put(userId, System.currentTimeMillis());
		Map<String, JsonObject> remoteOrders;
		try {
			remoteOrders = fetchRemotePaymentOrders();
		} catch (Throwable ex) {
			logger.warning("检查充值订单失败：" + ex.getMessage());
			return false;
		}
		String now = Instant.now().toString();
		for (PaymentOrder order : pending) {
			if (order.paymentOrderId == null || order.paymentOrderId.isEmpty()) {
				continue;
			}
			JsonObject remote = remoteOrders.get(order.paymentOrderId);
			if (remote == null) {
				continue;
			}
			String status = JsonConfig.getString(remote, "payment_order_status");
			if (PAYMENT_STATUS_SUCCESS.equalsIgnoreCase(status)) {
				String paidAt = firstNonBlank(JsonConfig.getString(remote, "paid_at"), now);
				updatePaymentOrderStatus(order.orderId, PAYMENT_STATUS_SUCCESS, paidAt);
				creditPaymentOrder(order.orderId);
			} else if (PAYMENT_STATUS_FAILED.equalsIgnoreCase(status)) {
				updatePaymentOrderStatus(order.orderId, PAYMENT_STATUS_FAILED, null);
			}
			// CREATED 以及未知状态保持未支付，等待下一次检查
		}
		return true;
	}

	/**
	 * 在 DeepSeek 开放平台请求上附加可配置的 {@code Authorization: Bearer ...} 头。
	 *
	 * @param builder 请求构造器
	 * @return 同一个构造器，便于继续链式调用
	 */
	private HttpRequestBuilder withPaymentAuthorization(HttpRequestBuilder builder) {
		if (paymentAuthorization != null && !paymentAuthorization.isEmpty()) {
			builder.header("Authorization", paymentAuthorization);
		}
		return builder;
	}

	/**
	 * 拉取 DeepSeek 开放平台上当前账号的全部支付订单。
	 *
	 * @return DeepSeek 支付订单号 → 订单 JSON
	 * @throws IOException 未配置 cookie、请求失败或响应结构不符合预期
	 */
	private Map<String, JsonObject> fetchRemotePaymentOrders() throws IOException {
		if (paymentCookie == null || paymentCookie.trim().isEmpty()) {
			throw new IOException("充值功能未配置：请在 config/deepseek-payment.json 中填写 cookie");
		}
		HttpRequestBuilder builder = new HttpRequestBuilder(DEEPSEEK_INVOICE_URL)
			.defUA()
			.cookie(paymentCookie)
			.contenttype("application/json")
			.header("accept", "application/json")
			.header("referer", "https://platform.deepseek.com/usage");
		withPaymentAuthorization(builder);
		String text = builder
			.readTimeout(20000)
			.get()
			.readString();
		JsonObject resp = parseJsonObject(text, "获取支付订单");
		int code = JsonConfig.getInt(resp, "code", -1);
		if (code != 0) {
			throw new IOException("获取支付订单失败：" + JsonConfig.getString(resp, "msg") + "（code=" + code + "）");
		}
		JsonObject data = JsonConfig.getObject(resp, "data");
		if (data == null) {
			throw new IOException("获取支付订单失败：响应缺少 data");
		}
		int bizCode = JsonConfig.getInt(data, "biz_code", 0);
		if (bizCode != 0) {
			throw new IOException("获取支付订单失败：" + JsonConfig.getString(data, "biz_msg") + "（biz_code=" + bizCode + "）");
		}
		JsonObject biz = JsonConfig.getObject(data, "biz_data");
		if (biz == null) {
			throw new IOException("获取支付订单失败：响应缺少 biz_data");
		}
		JsonArray orders = JsonConfig.getArray(JsonConfig.getObject(biz, "invoices"), "payment_orders");
		Map<String, JsonObject> result = new LinkedHashMap<>();
		if (orders != null) {
			for (JsonElement element : orders) {
				if (!element.isJsonObject()) {
					continue;
				}
				JsonObject order = element.getAsJsonObject();
				String orderId = JsonConfig.getString(order, "payment_order_id");
				if (orderId != null && !orderId.isEmpty()) {
					result.put(orderId, order);
				}
			}
		}
		return result;
	}

	/**
	 * 在 DeepSeek 开放平台创建支付链接。
	 * <p>
	 * 请求里的主支付方式固定为云闪付（{@code CMB_UNIONPAY}）。微信支付与支付宝只替换
	 * {@code fallback_method_type}：选微信时填 {@code WECHAT}，选支付宝时填 {@code ALIPAY}，
	 * 其余字段与原有请求完全一致。
	 * </p>
	 *
	 * @param amountText     规范化后的金额（如 {@code 2}）
	 * @param fallbackMethod 支付方式（{@link #PAYMENT_METHOD_WECHAT} 或 {@link #PAYMENT_METHOD_ALIPAY}）
	 * @return 响应中的 {@code biz_data}（包含 payment_order_id、url、amount 等）
	 * @throws IOException 未配置 cookie、请求失败或响应结构不符合预期
	 */
	private JsonObject requestRemotePayment(String amountText, String fallbackMethod) throws IOException {
		if (paymentCookie == null || paymentCookie.trim().isEmpty()) {
			throw new IOException("充值功能未配置：请在 config/deepseek-payment.json 中填写 cookie");
		}
		JsonObject orderInfo = new JsonObject();
		orderInfo.addProperty("payment_method_type", PAYMENT_PRIMARY_METHOD);
		orderInfo.addProperty("fallback_method_type", fallbackMethod);
		orderInfo.addProperty("amount", amountText);
		orderInfo.addProperty("currency", "CNY");
		orderInfo.addProperty("request_id", UUID.randomUUID().toString());
		JsonObject body = new JsonObject();
		body.add("order_info", orderInfo);
		body.addProperty("shumei_device_id", paymentShumeiDeviceId);

		HttpRequestBuilder builder = new HttpRequestBuilder(DEEPSEEK_PAYMENT_CREATE_URL)
			.defUA()
			.cookie(paymentCookie)
			.contenttype("application/json")
			.header("accept", "application/json")
			.header("origin", "https://platform.deepseek.com")
			.header("referer", "https://platform.deepseek.com/usage");
		withPaymentAuthorization(builder);
		String text = builder
			.readTimeout(20000)
			.post()
			.send(body.toString())
			.readString();
		JsonObject resp = parseJsonObject(text, "创建支付订单");
		int code = JsonConfig.getInt(resp, "code", -1);
		if (code != 0) {
			throw new IOException("创建支付订单失败：" + JsonConfig.getString(resp, "msg") + "（code=" + code + "）");
		}
		JsonObject data = JsonConfig.getObject(resp, "data");
		if (data == null) {
			throw new IOException("创建支付订单失败：响应缺少 data");
		}
		int bizCode = JsonConfig.getInt(data, "biz_code", 0);
		if (bizCode != 0) {
			throw new IOException("创建支付订单失败：" + JsonConfig.getString(data, "biz_msg") + "（biz_code=" + bizCode + "）");
		}
		JsonObject biz = JsonConfig.getObject(data, "biz_data");
		if (biz == null) {
			throw new IOException("创建支付订单失败：响应缺少 biz_data");
		}
		int payCode = JsonConfig.getInt(biz, "code", 0);
		if (payCode != 0) {
			throw new IOException("创建支付订单失败：" + JsonConfig.getString(biz, "msg") + "（code=" + payCode + "）");
		}
		return biz;
	}

	/**
	 * 创建充值订单：用户输入金额并点击支付后调用。
	 * <p>
	 * 如果该用户存在相同金额、仍未支付的旧订单，先立即检查旧订单是否已经支付：
	 * </p>
	 * <ul>
	 * <li>旧订单已支付：发放配额并把到账结果直接返回前端，本次不再创建新链接，避免重复付款；</li>
	 * <li>旧订单未支付（且不是失败）：直接复用旧订单的付款链接，避免重复下单；</li>
	 * <li>旧订单已失败或不存在：创建新的支付链接（同一金额可以再次发起充值）。</li>
	 * </ul>
	 *
	 * @param userId     用户ID
	 * @param amountText 充值金额（元，默认由前端填 2）
	 * @param methodText 支付方式（{@code WECHAT} 或 {@code ALIPAY}，缺省为支付宝）
	 * @return 订单信息（含支付链接，前端用 {@code url} 生成二维码）
	 */
	@HttpMethod("GET")
	@HttpPath("/createRechargeOrder")
	@Adapter
	public ResultDTO createRechargeOrder(@Query("uid") String userId, @Query("amount") String amountText,
			@Query("method") String methodText) {
		if (userId == null || userId.trim().isEmpty()) {
			return new ResultDTO(400, "缺少用户ID");
		}
		BigDecimal amount = parseRechargeAmount(amountText, maxRechargeAmount);
		if (amount == null) {
			return new ResultDTO(400, "请输入正确的充值金额（" + MIN_RECHARGE_AMOUNT.toPlainString()
				+ " ~ " + maxRechargeAmount.toPlainString() + " 元，最多两位小数）");
		}
		String paymentMethod = normalizePaymentMethod(methodText);
		if (paymentMethod == null) {
			return new ResultDTO(400, "不支持的支付方式，仅支持 "
				+ PAYMENT_METHOD_WECHAT + " / " + PAYMENT_METHOD_ALIPAY);
		}
		String uid = userId.trim();
		String amountValue = amount.toPlainString();
		int tokens = tokensForAmount(amount);
		if (tokens <= 0) {
			return new ResultDTO(400, "充值金额超出可兑换范围");
		}
		synchronized (paymentLock) {
			// 0. 先补发此前已成功但未到账的订单，避免历史订单因异常中断而漏发
			creditUncreditedPaymentOrders(uid);
			// 0.5 充值上限：补充配额总量不得超过配置的上限
			int paidBalance = getPaidBalance(uid);
			if (paidBalance >= maxPaidBalance) {
				return new ResultDTO(400, "补充配额已达到上限，暂时无法继续充值");
			}
			if ((long) paidBalance + tokens > maxPaidBalance) {
				return new ResultDTO(400, "本次充值后将超过补充配额上限，请减少充值金额");
			}
			// 1. 相同金额的未支付订单：立即检查旧付款链接，仍未支付且未失败时优先复用
			PaymentOrder existing = findPendingPaymentOrder(uid, amountValue);
			if (existing != null) {
				String existingOrderId = existing.orderId;
				refreshPendingPaymentOrders(uid);
				PaymentOrder checked = getPaymentOrderById(existingOrderId);
				if (checked != null && PAYMENT_STATUS_CREATED.equals(checked.status)) {
					// 未支付且未失败：直接复用旧付款链接，避免重复下单
					return new ResultDTO(200, paymentOrderJson(checked, true));
				}
				if (checked != null && PAYMENT_STATUS_SUCCESS.equals(checked.status)) {
					// 刚刚发现旧订单其实已经支付：把到账结果返回给前端，本次不再创建新链接，避免重复付款
					return new ResultDTO(200, paymentOrderJson(checked, true));
				}
				// 旧订单已失败：继续创建新的支付链接
			}
			// 2. 创建新的支付链接
			JsonObject remote;
			try {
				remote = requestRemotePayment(amountValue, paymentMethod);
			} catch (Throwable ex) {
				logger.warning("创建充值订单失败：" + ex.getMessage());
				return new ResultDTO(500, "创建支付订单失败：" + ex.getMessage());
			}
			String paymentOrderId = JsonConfig.getString(remote, "payment_order_id");
			String payUrl = JsonConfig.getString(remote, "url");
			if (paymentOrderId == null || paymentOrderId.isEmpty()
				|| payUrl == null || payUrl.isEmpty()) {
				return new ResultDTO(500, "创建支付订单失败：响应缺少支付订单号或支付链接");
			}
			String currency = firstNonBlank(JsonConfig.getString(remote, "currency"), "CNY");
			try {
				PaymentOrder order = insertPaymentOrder(uid, amountValue, currency, paymentOrderId, payUrl, tokens);
				paymentRefreshedAt.put(uid, System.currentTimeMillis());
				logger.info("已创建充值订单：" + order.orderId + "，用户 " + uid + "，金额 " + amountValue
					+ " 元，支付方式 " + paymentMethod);
				return new ResultDTO(200, paymentOrderJson(order, false));
			} catch (SQLException ex) {
				logger.printStackTrace(ex);
				return new ResultDTO(500, "保存支付订单失败：" + ex.getMessage());
			}
		}
	}

	/**
	 * 查询充值订单状态：前端展示二维码后轮询该接口。
	 * <p>
	 * 为避免前端轮询把请求全部打到 DeepSeek，只有当该用户最近一次远端检查超过
	 * {@link #PAYMENT_STATUS_REFRESH_INTERVAL_MS} 时才会立即检查；支付成功后在此处完成配额发放，
	 * 即使前端关闭页面，后台线程也会继续检查并发放。
	 * </p>
	 *
	 * @param userId  用户ID
	 * @param orderId 本地订单ID
	 * @return 订单状态（CREATED/SUCCESS/FAILED）及到账信息
	 */
	@HttpMethod("GET")
	@HttpPath("/rechargeOrderStatus")
	@Adapter
	public ResultDTO rechargeOrderStatus(@Query("uid") String userId, @Query("orderId") String orderId) {
		if (userId == null || userId.trim().isEmpty()) {
			return new ResultDTO(400, "缺少用户ID");
		}
		if (orderId == null || orderId.trim().isEmpty()) {
			return new ResultDTO(400, "缺少订单ID");
		}
		String uid = userId.trim();
		String oid = orderId.trim();
		synchronized (paymentLock) {
			PaymentOrder order = getPaymentOrder(oid, uid);
			if (order == null) {
				return new ResultDTO(404, "订单不存在");
			}
			if (PAYMENT_STATUS_CREATED.equals(order.status)) {
				Long last = paymentRefreshedAt.get(uid);
				long now = System.currentTimeMillis();
				if (last == null || now - last >= PAYMENT_STATUS_REFRESH_INTERVAL_MS) {
					refreshPendingPaymentOrders(uid);
					order = getPaymentOrder(oid, uid);
					if (order == null) {
						return new ResultDTO(404, "订单不存在");
					}
				}
			}
			if (PAYMENT_STATUS_SUCCESS.equals(order.status) && !order.credited) {
				creditPaymentOrder(oid);
				order = getPaymentOrder(oid, uid);
			}
			return new ResultDTO(200, paymentOrderJson(order, false));
		}
	}

	/**
	 * 规范化支付方式：只接受微信支付与支付宝，未传时默认支付宝。
	 *
	 * @param method 支付方式 ID（{@code WECHAT}/{@code ALIPAY}，大小写不敏感）
	 * @return 规范化后的支付方式；传入不支持的值时返回 null
	 */
	private static String normalizePaymentMethod(String method) {
		if (method == null || method.trim().isEmpty()) {
			return PAYMENT_METHOD_ALIPAY;
		}
		String value = method.trim();
		if (PAYMENT_METHOD_WECHAT.equalsIgnoreCase(value)) {
			return PAYMENT_METHOD_WECHAT;
		}
		if (PAYMENT_METHOD_ALIPAY.equalsIgnoreCase(value)) {
			return PAYMENT_METHOD_ALIPAY;
		}
		return null;
	}

	/**
	 * 解析并校验充值金额：只接受 {@link #MIN_RECHARGE_AMOUNT} ~ {@code maxAmount} 元、最多两位小数的普通十进制写法。
	 *
	 * @param amountText 用户输入的金额
	 * @param maxAmount  单次充值上限（元）
	 * @return 去掉多余 0 的金额；非法时返回 null
	 */
	private static BigDecimal parseRechargeAmount(String amountText, BigDecimal maxAmount) {
		if (amountText == null || amountText.trim().isEmpty()) {
			return null;
		}
		String text = amountText.trim();
		if (!text.matches("\\d+(\\.\\d{1,2})?")) {
			return null;
		}
		BigDecimal amount;
		try {
			amount = new BigDecimal(text).stripTrailingZeros();
		} catch (NumberFormatException ex) {
			return null;
		}
		BigDecimal max = maxAmount == null ? DEFAULT_MAX_RECHARGE_AMOUNT : maxAmount;
		if (amount.signum() <= 0
			|| amount.compareTo(MIN_RECHARGE_AMOUNT) < 0
			|| amount.compareTo(max) > 0) {
			return null;
		}
		return amount;
	}

	/**
	 * 按现有换算比把金额换算成补充配额。
	 *
	 * @param amount 金额（元）
	 * @return 配额数量，超出 int 范围时截断
	 */
	private static int tokensForAmount(BigDecimal amount) {
		if (amount == null) {
			return 0;
		}
		long tokens = amount.multiply(BigDecimal.valueOf(TOKENS_PER_YUAN)).longValue();
		if (tokens <= 0) {
			return 0;
		}
		return (int) Math.min(tokens, Integer.MAX_VALUE);
	}

	/**
	 * 按现有换算比把数据库里保存的金额字符串换算成补充配额（用于兼容 tokens 列为 0 的旧订单）。
	 *
	 * @param amountText 金额字符串
	 * @return 配额数量，无法解析时返回 0
	 */
	private static int tokensForAmountSafe(String amountText) {
		if (amountText == null || amountText.trim().isEmpty()) {
			return 0;
		}
		try {
			return tokensForAmount(new BigDecimal(amountText.trim()).stripTrailingZeros());
		} catch (Throwable ex) {
			return 0;
		}
	}

	/**
	 * 查找指定用户、指定金额、仍处于未支付状态且带支付链接的订单。
	 *
	 * @param userId 用户ID
	 * @param amount 规范化后的金额
	 * @return 最新的一条未支付订单，没有时返回 null
	 */
	private PaymentOrder findPendingPaymentOrder(String userId, String amount) {
		List<PaymentOrder> orders = listPaymentOrders(
			"SELECT * FROM payment_order WHERE user_id = ? AND amount = ? AND status = ?"
				+ " AND url IS NOT NULL AND url <> '' ORDER BY created_at DESC LIMIT 1",
			userId, amount, PAYMENT_STATUS_CREATED);
		return orders.isEmpty() ? null : orders.get(0);
	}

	/**
	 * 按本地订单ID与用户ID读取订单（同时校验订单归属）。
	 *
	 * @param orderId 本地订单ID
	 * @param userId  用户ID
	 * @return 订单，不存在或不属于该用户时返回 null
	 */
	private PaymentOrder getPaymentOrder(String orderId, String userId) {
		List<PaymentOrder> orders = listPaymentOrders(
			"SELECT * FROM payment_order WHERE order_id = ? AND user_id = ?", orderId, userId);
		return orders.isEmpty() ? null : orders.get(0);
	}

	/**
	 * 按本地订单ID读取订单。
	 *
	 * @param orderId 本地订单ID
	 * @return 订单，不存在时返回 null
	 */
	private PaymentOrder getPaymentOrderById(String orderId) {
		List<PaymentOrder> orders = listPaymentOrders(
			"SELECT * FROM payment_order WHERE order_id = ?", orderId);
		return orders.isEmpty() ? null : orders.get(0);
	}

	/**
	 * 执行订单查询并转换结果。
	 *
	 * @param sql  查询语句（占位符按顺序绑定 {@code args}）
	 * @param args 字符串参数
	 * @return 订单列表，SQL 出错时返回空列表
	 */
	private List<PaymentOrder> listPaymentOrders(String sql, String... args) {
		List<PaymentOrder> result = new ArrayList<>();
		try (PreparedStatement pstmt = database.prepareStatement(sql)) {
			for (int i = 0; i < args.length; i++) {
				pstmt.setString(i + 1, args[i]);
			}
			try (ResultSet rs = pstmt.executeQuery()) {
				while (rs.next()) {
					result.add(readPaymentOrder(rs));
				}
			}
		} catch (SQLException ex) {
			logger.printStackTrace(ex);
		}
		return result;
	}

	/**
	 * 把结果集当前行转换成订单对象。
	 *
	 * @param rs 结果集
	 * @return 订单对象
	 * @throws SQLException 读取列失败
	 */
	private static PaymentOrder readPaymentOrder(ResultSet rs) throws SQLException {
		PaymentOrder order = new PaymentOrder();
		order.orderId = rs.getString("order_id");
		order.userId = rs.getString("user_id");
		order.amount = rs.getString("amount");
		order.currency = rs.getString("currency");
		order.paymentOrderId = rs.getString("payment_order_id");
		order.url = rs.getString("url");
		order.status = rs.getString("status");
		order.tokens = rs.getInt("tokens");
		order.credited = rs.getInt("credited") != 0;
		order.createdAt = rs.getString("created_at");
		order.updatedAt = rs.getString("updated_at");
		order.paidAt = rs.getString("paid_at");
		return order;
	}

	/**
	 * 插入一条新的充值订单。
	 *
	 * @param userId         用户ID
	 * @param amount         规范化后的金额
	 * @param currency       币种
	 * @param paymentOrderId DeepSeek 支付订单号
	 * @param url            支付链接（二维码内容）
	 * @param tokens         支付成功后应增加的配额
	 * @return 插入后的订单对象
	 * @throws SQLException 写入失败
	 */
	private PaymentOrder insertPaymentOrder(String userId, String amount, String currency,
			String paymentOrderId, String url, int tokens) throws SQLException {
		PaymentOrder order = new PaymentOrder();
		order.orderId = UUID.randomUUID().toString();
		order.userId = userId;
		order.amount = amount;
		order.currency = currency == null || currency.isEmpty() ? "CNY" : currency;
		order.paymentOrderId = paymentOrderId;
		order.url = url;
		order.status = PAYMENT_STATUS_CREATED;
		order.tokens = tokens;
		order.credited = false;
		order.createdAt = Instant.now().toString();
		order.updatedAt = order.createdAt;
		String sql = "INSERT INTO payment_order (order_id, user_id, amount, currency, payment_order_id, url,"
			+ " status, tokens, credited, created_at, updated_at, paid_at)"
			+ " VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, NULL)";
		try (PreparedStatement pstmt = database.prepareStatement(sql)) {
			pstmt.setString(1, order.orderId);
			pstmt.setString(2, order.userId);
			pstmt.setString(3, order.amount);
			pstmt.setString(4, order.currency);
			pstmt.setString(5, order.paymentOrderId);
			pstmt.setString(6, order.url);
			pstmt.setString(7, order.status);
			pstmt.setInt(8, order.tokens);
			pstmt.setString(9, order.createdAt);
			pstmt.setString(10, order.updatedAt);
			pstmt.executeUpdate();
		}
		return order;
	}

	/**
	 * 把未支付订单更新为终态；已经进入终态的订单不会被覆盖。
	 *
	 * @param orderId 本地订单ID
	 * @param status  目标状态（SUCCESS/FAILED）
	 * @param paidAt  支付时间，null 表示不更新
	 */
	private void updatePaymentOrderStatus(String orderId, String status, String paidAt) {
		String sql = "UPDATE payment_order SET status = ?, updated_at = ?, paid_at = COALESCE(?, paid_at)"
			+ " WHERE order_id = ? AND status = ?";
		try (PreparedStatement pstmt = database.prepareStatement(sql)) {
			pstmt.setString(1, status);
			pstmt.setString(2, Instant.now().toString());
			pstmt.setString(3, paidAt);
			pstmt.setString(4, orderId);
			pstmt.setString(5, PAYMENT_STATUS_CREATED);
			pstmt.executeUpdate();
		} catch (SQLException ex) {
			logger.printStackTrace(ex);
		}
	}

	/**
	 * 补发指定用户下所有"已支付但未发放配额"的订单。
	 * <p>
	 * 用于发放配额失败、或进程在"标记成功"和"增加余额"之间中断后的自动重试。
	 * </p>
	 *
	 * @param userId 用户ID
	 */
	private void creditUncreditedPaymentOrders(String userId) {
		List<PaymentOrder> orders = listPaymentOrders(
			"SELECT * FROM payment_order WHERE user_id = ? AND status = ? AND credited = 0",
			userId, PAYMENT_STATUS_SUCCESS);
		for (PaymentOrder order : orders) {
			creditPaymentOrder(order.orderId);
		}
	}

	/**
	 * 给已支付的订单发放补充配额。
	 * <p>
	 * 先用条件更新抢占 {@code credited} 标记，保证同一个订单只会发放一次；发放失败时回滚标记，
	 * 等下一次后台检查重试。到账金额按订单里的 {@code tokens} 计算，旧数据缺失时按金额换算。
	 * </p>
	 *
	 * @param orderId 本地订单ID
	 * @return true 表示本次成功发放
	 */
	private boolean creditPaymentOrder(String orderId) {
		PaymentOrder order = getPaymentOrderById(orderId);
		if (order == null || !PAYMENT_STATUS_SUCCESS.equals(order.status) || order.credited) {
			return false;
		}
		int tokens = order.tokens > 0 ? order.tokens : tokensForAmountSafe(order.amount);
		if (tokens <= 0) {
			logger.warning("充值订单 " + orderId + " 金额无效，无法发放配额：" + order.amount);
			return false;
		}
		try (PreparedStatement pstmt = database.prepareStatement(
				"UPDATE payment_order SET credited = 1, updated_at = ? WHERE order_id = ? AND credited = 0")) {
			pstmt.setString(1, Instant.now().toString());
			pstmt.setString(2, orderId);
			if (pstmt.executeUpdate() != 1) {
				return false;
			}
		} catch (SQLException ex) {
			logger.printStackTrace(ex);
			return false;
		}
		String detail = "DeepSeek支付订单 "
			+ (order.paymentOrderId == null || order.paymentOrderId.isEmpty() ? orderId : order.paymentOrderId);
		if (!addPaidBalance(order.userId, tokens, INCREASE_SOURCE_RECHARGE, detail)) {
			try (PreparedStatement pstmt = database.prepareStatement(
					"UPDATE payment_order SET credited = 0 WHERE order_id = ?")) {
				pstmt.setString(1, orderId);
				pstmt.executeUpdate();
			} catch (SQLException ex) {
				logger.printStackTrace(ex);
			}
			return false;
		}
		logger.info("充值到账：用户 " + order.userId + " 支付 " + order.amount + " 元，增加补充配额 " + tokens);
		return true;
	}

	/**
	 * 订单信息转前端 JSON。
	 *
	 * @param order  订单
	 * @param reused 是否为复用旧付款链接
	 * @return JSON 对象
	 */
	private static JsonObject paymentOrderJson(PaymentOrder order, boolean reused) {
		JsonObject json = new JsonObject();
		json.addProperty("orderId", order.orderId);
		json.addProperty("paymentOrderId", order.paymentOrderId == null ? "" : order.paymentOrderId);
		json.addProperty("amount", order.amount);
		json.addProperty("currency", order.currency);
		json.addProperty("status", order.status);
		json.addProperty("url", order.url == null ? "" : order.url);
		json.addProperty("tokens", order.tokens > 0 ? order.tokens : tokensForAmountSafe(order.amount));
		json.addProperty("credited", order.credited);
		json.addProperty("reused", reused);
		json.addProperty("createdAt", order.createdAt == null ? "" : order.createdAt);
		json.addProperty("paidAt", order.paidAt == null ? "" : order.paidAt);
		return json;
	}

	/** 把响应文本解析成 JSON 对象，失败时抛出带动作名的 IO 异常。 */
	private static JsonObject parseJsonObject(String text, String action) throws IOException {
		JsonElement element;
		try {
			element = JsonParser.parseString(text);
		} catch (Throwable ex) {
			throw new IOException(action + "失败：响应不是合法 JSON（" + shortenForLog(text) + "）", ex);
		}
		if (element == null || !element.isJsonObject()) {
			throw new IOException(action + "失败：响应不是 JSON 对象（" + shortenForLog(text) + "）");
		}
		return element.getAsJsonObject();
	}

	/** 截断过长的响应文本，避免把整段错误页写进异常和日志。 */
	private static String shortenForLog(String text) {
		if (text == null) {
			return "";
		}
		return text.length() > 300 ? text.substring(0, 300) + "…" : text;
	}

	/** 返回第一个非空白字符串（已去除首尾空白），全部为空时返回 null。 */
	private static String firstNonBlank(String... values) {
		for (String value : values) {
			if (value != null && !value.trim().isEmpty()) {
				return value.trim();
			}
		}
		return null;
	}

	/**
	 * 规范化 Cookie 配置：去掉粘贴时可能带上的 {@code Cookie:} 前缀与换行。
	 *
	 * @param value 原始配置值
	 * @return 可直接放入请求头的 Cookie，未配置时为空串
	 */
	private static String normalizeCookie(String value) {
		if (value == null) {
			return "";
		}
		String cookie = value.trim();
		if (cookie.regionMatches(true, 0, "cookie:", 0, 7)) {
			cookie = cookie.substring(7).trim();
		}
		return cookie.replace('\r', ' ').replace('\n', ' ');
	}

	/**
	 * 规范化 Authorization 配置：允许只填 token，也允许直接填完整的 {@code Bearer xxx}。
	 *
	 * @param value 原始配置值
	 * @return 可直接放入 {@code Authorization} 请求头的值；未配置时为空串
	 */
	private static String normalizeAuthorization(String value) {
		if (value == null) {
			return "";
		}
		String authorization = value.trim().replace('\r', ' ').replace('\n', ' ');
		if (authorization.isEmpty()) {
			return "";
		}
		if (authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
			return authorization;
		}
		return "Bearer " + authorization;
	}

	/** 充值订单的数据库行。 */
	private static final class PaymentOrder {
		private String orderId;
		private String userId;
		private String amount;
		private String currency;
		private String paymentOrderId;
		private String url;
		private String status;
		private int tokens;
		private boolean credited;
		private String createdAt;
		private String updatedAt;
		private String paidAt;
	}

    /**
     * 生成10位随机CDK码（大写字母和数字）
     */
    private static String generateCDKCode() {
        String characters = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        SecureRandom random = new SecureRandom();
        StringBuilder sb = new StringBuilder(10);
        for (int i = 0; i < 10; i++) {
            sb.append(characters.charAt(random.nextInt(characters.length())));
        }
        return sb.toString();
    }

    /**
     * 确保CDK码唯一，如果冲突则重新生成
     */
    private String generateUniqueCDKCode() throws SQLException {
        String code;
        boolean exists;
        do {
            code = generateCDKCode();
            exists = checkCDKExists(code);
        } while (exists);
        return code;
    }

    /**
     * 检查CDK码是否已存在
     */
    private boolean checkCDKExists(String code) throws SQLException {
        String sql = "SELECT 1 FROM cdk WHERE code = ?";
        try (PreparedStatement pstmt = database.prepareStatement(sql)) {
            pstmt.setString(1, code);
            try (ResultSet rs = pstmt.executeQuery()) {
                return rs.next();
            }
        }
    }
    Object lock=new Object();
    /**
     * 创建CDK
     * @param cost 每次兑换的费用（整数）
     * @param uses 可使用次数
     * @return 生成的唯一CDK码
     * @throws SQLException 数据库操作异常
     */
    @HttpMethod("GET")
	@HttpPath("/gencdk")
	@Adapter
    public ResultDTO createCDK(@Query("cost")String cost,@Query("uses")String uses,@Query("token")String token) {
    	if(!System.getProperty("cdk_secret").equals(token))
    		return new ResultDTO(404);
        synchronized (lock) {
            // 生成唯一CDK码
            int ncost=Integer.parseInt(cost);
            int nuses=Integer.parseInt(uses);
        	
            String code = null;
            // 插入数据库
            String insertSQL = "INSERT INTO cdk (code, cost, remaining_uses) VALUES (?, ?, ?)";
            try (PreparedStatement pstmt = database.prepareStatement(insertSQL)) {
            	code=generateUniqueCDKCode();
                pstmt.setString(1, code);
                pstmt.setInt(2, ncost);
                pstmt.setInt(3, nuses);
                pstmt.executeUpdate();
            } catch (SQLException e) {
				getLogger().printStackTrace(e);
				 return new ResultDTO(500,e.getMessage());
			}

            return new ResultDTO(200,code);
        }
    }

    /**
     * 兑换CDK
     * @param code CDK码
     * @param userId 用户ID
     * @return 兑换成功返回的费用
     * @throws SQLException 数据库操作异常
     * @throws IllegalArgumentException 当CDK无效、已耗尽或用户已兑换过时抛出
     */
	@HttpMethod("GET")
	@HttpPath("/redeem")
	@Adapter
    public ResultDTO redeemCDK(@Query("cdk")String code,@Query("uid")String userId) {
        synchronized (lock) {
            // 1. 检查CDK是否存在且剩余次数>0
            String selectCDK = "SELECT cost, remaining_uses FROM cdk WHERE code = ?";
            int cost = -1;
            int remainingUses = -1;
            try (PreparedStatement pstmt = database.prepareStatement(selectCDK)) {
                pstmt.setString(1, code);
                try (ResultSet rs = pstmt.executeQuery()) {
                    if (!rs.next()) {
                        return new ResultDTO(400,"CDK不存在: " + code);
                    }
                    cost = rs.getInt("cost");
                    remainingUses = rs.getInt("remaining_uses");
                    if (remainingUses <= 0) {
                        return new ResultDTO(400,"CDK已耗尽: " + code);
                    }
                }
            } catch (SQLException e3) {
				getLogger().printStackTrace(e3);
				return new ResultDTO(500,"CDK兑换失败，系统错误，请稍后再试");
			}

            // 2. 检查用户是否已经兑换过此CDK
            String checkLog = "SELECT 1 FROM redemption_log WHERE cdk_code = ? AND user_id = ?";
            try (PreparedStatement pstmt = database.prepareStatement(checkLog)) {
                pstmt.setString(1, code);
                pstmt.setString(2, userId);
                try (ResultSet rs = pstmt.executeQuery()) {
                    if (rs.next()) {
                        return new ResultDTO(400,"已兑换过该CDK");
                    }
                }
            } catch (SQLException e2) {
				getLogger().printStackTrace(e2);
				return new ResultDTO(500,"CDK兑换失败，系统错误，请稍后再试");
			}

            // 3. 扣减次数（更新remaining_uses）
            String updateCDK = "UPDATE cdk SET remaining_uses = remaining_uses - 1 WHERE code = ? and remaining_uses>0";
            int rowsUpdated=0;
            try (PreparedStatement pstmt = database.prepareStatement(updateCDK)) {
                pstmt.setString(1, code);
                rowsUpdated = pstmt.executeUpdate();
            } catch (SQLException e1) {
				getLogger().printStackTrace(e1);
			}
            if (rowsUpdated != 1) {
            	return new ResultDTO(400,"CDK已失效");
            }
            if(cost>0) {
            	// 记录来源为"兑换码获取"，详情写入兑换码本身
            	this.addPaidBalance(userId, cost, INCREASE_SOURCE_CDK, code);
            }else {
            	return new ResultDTO(400,"CDK已耗尽: " + code);
            }
            // 4. 插入兑换日志
            String insertLog = "INSERT INTO redemption_log (cdk_code, user_id, cost) VALUES (?, ?, ?)";
            try (PreparedStatement pstmt = database.prepareStatement(insertLog)) {
                pstmt.setString(1, code);
                pstmt.setString(2, userId);
                pstmt.setInt(3, cost);
                pstmt.executeUpdate();
            } catch (SQLException e) {
                getLogger().printStackTrace(e);
                
            }

            return new ResultDTO(200,"CDK兑换成功");
        }
    }

	/**
	 * 处理控制台命令。 支持命令：
	 * <ul>
	 * <li>reload - 重新加载AI配置</li>
	 * </ul>
	 *
	 * @param msg    命令字符串
	 * @param sender 命令发送者
	 * @return 如果命令被处理返回true
	 */
	@Override
	public boolean dispatchCommand(String msg, CommandSender sender) {
		if ("reload".equals(msg)) {
			reload();
			return true;
		}
		return false;
	}

	@Override
	public String getHelp() {
		return "reload:重载AI配置";
	}

	@Override
	public String getCommandLabel() {
		return "AiChat";
	}
}
