package com.khjxiaogu.aiwuxia;

import java.io.File;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.modelproxy.AttachmentFetcher;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient.CancelDecision;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient.CancelRequest;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient.ProgressReporter;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient.Response;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelGateway;
import com.khjxiaogu.aiwuxia.modelproxy.ModelType;
import com.khjxiaogu.aiwuxia.modelproxy.ServiceBackoff;
import com.khjxiaogu.aiwuxia.modelproxy.api.AttachmentRef;
import com.khjxiaogu.aiwuxia.modelproxy.api.LocalModelCall;
import com.khjxiaogu.aiwuxia.modelproxy.cache.LocalModelFileCache;
import com.khjxiaogu.aiwuxia.modelproxy.protocol.LocalModelProtocol;
import com.khjxiaogu.aiwuxia.modelproxy.record.LocalModelAdmin;
import com.khjxiaogu.aiwuxia.modelproxy.record.LocalModelServiceStore;
import com.khjxiaogu.aiwuxia.objectstorage.Base64IdStorage;
import com.khjxiaogu.aiwuxia.objectstorage.ObjectStorageProvider;
import com.khjxiaogu.aiwuxia.objectstorage.TOStorage;
import com.khjxiaogu.aiwuxia.tools.ResourceLock;
import com.khjxiaogu.aiwuxia.utils.ConfigPaths;
import com.khjxiaogu.aiwuxia.utils.FileUtil;
import com.khjxiaogu.aiwuxia.utils.SiteConfig;
import com.khjxiaogu.aiwuxia.vision.H3LocalModelHandler;
import com.khjxiaogu.aiwuxia.vision.QwenLocalModelHandler;
import com.khjxiaogu.aiwuxia.vision.SDXLLocalModelHandler;
import com.khjxiaogu.aiwuxia.vision.SvsLocalModelHandler;
import com.khjxiaogu.aiwuxia.voice.AudioLocalModelHandler;
import com.khjxiaogu.aiwuxia.voice.MingSvsTtsHandler;
import com.khjxiaogu.aiwuxia.voice.MingTtsApi;
import com.khjxiaogu.aiwuxia.voice.VoiceModelLocalServer;

/**
 * 本地模型服务：管理“怎么调用本机模型”，不关心网络细节。
 * <p>
 * 与旧实现不同，本服务不再为每种模型各建一条连接，而是：
 * </p>
 * <ul>
 *   <li>为每条部署通道创建一个 {@link LocalModelClient}（统一管理器），
 *       网络传输由 {@link com.khjxiaogu.aiwuxia.modelproxy.transport.LocalModelTransport} 负责；</li>
 *   <li>把所有模型的请求处理器（SDXL / SVS / QWEN / H3 / AUDIO）注册到同一个管理器上，
 *       由它按请求的 {@code type} 分发；AUDIO 既可以把朗读请求转发给主动接入本机的 TTS 客户端
 *       （例如 GPT-SoVITS 的 {@code localemp.py}），也可以在配置了 {@code -DttsUrl} 时调用本机
 *       HTTP TTS；</li>
 *   <li>能力集合通过连接 URL 的 {@code model_type} 初始声明，运行期可用
 *       {@link #setModelTypes(Collection)} 发送能力集合变更报文。</li>
 * </ul>
 * <p>
 * 两条部署通道：
 * </p>
 * <ul>
 *   <li><b>配置的远端</b>：{@code -D}{@value #SERVER_PROPERTY}（{@code host:port} 或完整地址），
 *       未配置时按 {@link SiteConfig}；</li>
 *   <li><b>本机聊天进程</b>：{@code ws://127.0.0.1:}{@value LocalModelGateway#DEFAULT_PORT}，
 *       由 {@code NapCatAIConnector} 启动的 {@link LocalModelGateway} 提供。</li>
 * </ul>
 * <p>
 * 生成的图片/音频等结果由各处理器回传；本服务本身只负责“调用本地模型”，
 * 资源锁也在这里统一持有，聊天进程不再加锁。
 * </p>
 */
public class LocalModelConnectionService implements AutoCloseable {

	/** 服务器侧本地模型部署通道（WebSocket 端点）。 */
	public static final String DEPLOY_PATH = "/aichat/kh$localModelDeploy";
	/** 指定服务器地址的系统属性：{@code host:port} 或带协议的完整地址；缺省时按站点配置。 */
	public static final String SERVER_PROPERTY = "localModelServer";
	/** 默认断线重连间隔：1 秒。 */
	public static final long DEFAULT_RECONNECT_INTERVAL_MS = 1000L;
	/** 单独运行时的默认数据目录，与 {@code NapCatAIConnector} 保持一致。 */
	private static final String DEFAULT_DATA_FOLDER = "save";
	/** 未传入资源锁时自建锁的资源总量，与聊天控制器的默认值保持一致。 */
	private static final int DEFAULT_RESOURCE_AMOUNT = 14;

	/** 运行数据目录，用于读取站点配置。 */
	private final File dataFolder;
	/** 与其它本地模型调用共享的资源锁；只有模型服务一侧持有。 */
	private final ResourceLock resourceLock;
	/** 每种服务的调用退避门（冷却），配置见 {@link ServiceBackoff}。 */
	private final Map<ModelType, ServiceBackoff> backoffs = new EnumMap<>(ModelType.class);
	/** 断线后是否自动重连。 */
	private final boolean autoReconnect;
	/** 自动重连间隔（毫秒）。 */
	private final long reconnectIntervalMs;
	/** 已托管的统一连接管理器，持有引用避免长连接被回收。 */
	private final List<LocalModelClient> clients = new ArrayList<>();
	/** 部署侧磁盘缓存：输出落盘、输入附件命中时跳过拉取；null 表示不启用。 */
	private LocalModelFileCache fileCache;
	/** 调用记录与开关状态（SQLite）；null 表示记录未启用。 */
	private LocalModelServiceStore recordStore;
	/** 管理页开关的内存快照：只有显式关闭的服务才有 {@code false}。 */
	private final Map<ModelType, Boolean> serviceEnabled = new EnumMap<>(ModelType.class);
	/** 是否已经建过连接。 */
	private boolean started;

	/**
	 * 使用默认参数：自动重连、间隔 {@value #DEFAULT_RECONNECT_INTERVAL_MS} 毫秒。
	 *
	 * @param dataFolder   运行数据目录（save/）
	 * @param resourceLock 与其它本地模型调用共享的资源锁，为 null 时自建一个
	 */
	public LocalModelConnectionService(File dataFolder, ResourceLock resourceLock) {
		this(dataFolder, resourceLock, true, DEFAULT_RECONNECT_INTERVAL_MS);
	}

	/**
	 * @param dataFolder          运行数据目录（save/）
	 * @param resourceLock        与其它本地模型调用共享的资源锁，为 null 时自建一个
	 * @param autoReconnect       是否自动重连
	 * @param reconnectIntervalMs 重连间隔（毫秒），非正数时使用默认值
	 */
	public LocalModelConnectionService(File dataFolder, ResourceLock resourceLock, boolean autoReconnect,
			long reconnectIntervalMs) {
		this.dataFolder = dataFolder;
		this.resourceLock = resourceLock == null ? new ResourceLock(DEFAULT_RESOURCE_AMOUNT) : resourceLock;
		this.autoReconnect = autoReconnect;
		this.reconnectIntervalMs = reconnectIntervalMs > 0 ? reconnectIntervalMs : DEFAULT_RECONNECT_INTERVAL_MS;
		// 每种服务一个退避门：系数来自系统属性，等待期间由处理器上报“排队中”
		for (ModelType type : ModelType.values()) {
			backoffs.put(type, ServiceBackoff.forService(type, LocalModelAdmin.displayName(type)));
		}
	}

	/**
	 * 某个服务的调用退避门（冷却）。退避系数通过系统属性配置，见 {@link ServiceBackoff}。
	 *
	 * @param type 服务类型
	 * @return 退避门；未知类型返回 null
	 */
	public ServiceBackoff getBackoff(ModelType type) {
		return type == null ? null : backoffs.get(type);
	}

	/** 各服务的退避门快照（诊断/日志用）。 */
	public Map<ModelType, ServiceBackoff> getBackoffs() {
		return Collections.unmodifiableMap(new EnumMap<>(backoffs));
	}

	/**
	 * 整个节点当前的排队顺序：合并各服务队列，保持每个服务自己的公平顺序，
	 * 并在不同服务之间按“队首任务到达时间”决定谁先（多个处理器同时有任务时先到达的先处理）。
	 * <p>
	 * 供连接器定期上报服务器核对与编号；空队列的服务不参与合并。
	 * </p>
	 *
	 * @return 排队请求 ID 列表，永不为 null
	 */
	private List<String> snapshotQueuedRequests() {
		List<List<ServiceBackoff.QueuedTask>> lists = new ArrayList<>();
		for (ServiceBackoff backoff : backoffs.values()) {
			List<ServiceBackoff.QueuedTask> tasks = backoff.queuedSnapshot();
			if (!tasks.isEmpty()) {
				lists.add(tasks);
			}
		}
		// 每个服务队列内部顺序保持不变，只在不同服务的队首之间比较到达时间
		int[] indexes = new int[lists.size()];
		List<String> merged = new ArrayList<>();
		while (true) {
			int best = -1;
			ServiceBackoff.QueuedTask bestTask = null;
			for (int i = 0; i < lists.size(); i++) {
				List<ServiceBackoff.QueuedTask> tasks = lists.get(i);
				if (indexes[i] >= tasks.size()) {
					continue;
				}
				ServiceBackoff.QueuedTask head = tasks.get(indexes[i]);
				if (bestTask == null || head.arrivedBefore(bestTask)) {
					best = i;
					bestTask = head;
				}
			}
			if (best < 0) {
				break;
			}
			merged.add(bestTask.reqid);
			indexes[best]++;
		}
		return merged;
	}

	/**
	 * 创建服务并立即接入本地模型部署通道。
	 *
	 * @param dataFolder   运行数据目录（save/）
	 * @param resourceLock 与其它本地模型调用共享的资源锁，为 null 时自建一个
	 * @return 已发起连接的服务实例
	 * @throws InterruptedException 建连过程被中断
	 */
	public static LocalModelConnectionService start(File dataFolder, ResourceLock resourceLock)
			throws InterruptedException {
		LocalModelConnectionService service = new LocalModelConnectionService(dataFolder, resourceLock);
		service.connect();
		return service;
	}

	/**
	 * 要接入的全部本地模型部署通道：配置的远端 + 本机回环网关。
	 * <p>
	 * 远端优先取 {@code -D}{@value #SERVER_PROPERTY}（可写 {@code host:port}、{@code ws://...}、
	 * {@code wss://...}；未写协议时按 {@code ws} 处理）；未配置时按 {@link SiteConfig}：
	 * 默认读 {@code save/site.json}，可用 {@code --site-host} / {@code -Dsite_host} 覆盖。
	 * 远端和本机地址相同（例如显式指向本机网关）时只保留一条。
	 * </p>
	 *
	 * @return 部署通道地址列表，至少包含本机网关
	 */
	public List<URI> deployUris() {
		Set<URI> uris = new LinkedHashSet<>();
		URI remote = configuredRemoteUri();
		if (remote != null) {
			uris.add(remote);
		}
		uris.add(LocalModelGateway.deployUri());
		return new ArrayList<>(uris);
	}

	/**
	 * 配置的远端部署通道地址；没有显式配置站点/服务器时返回 {@code null}。
	 *
	 * @return 远端地址或 {@code null}
	 */
	private URI configuredRemoteUri() {
		String override = System.getProperty(SERVER_PROPERTY, "").trim();
		if (!override.isEmpty()) {
			return URI.create(serverUrl(override));
		}
		SiteConfig site = SiteConfig.resolve(dataFolder);
		if (!site.isConfigured()) {
			return null;
		}
		return URI.create(site.webSocketUrl(SiteConfig.DEFAULT_HOST, DEPLOY_PATH));
	}

	/**
	 * 首选部署通道地址（配置了远端时是远端，否则是本机网关）。
	 *
	 * @return 形如 {@code wss://example.com/aichat/kh$localModelDeploy} 的地址
	 */
	public URI deployUri() {
		return deployUris().get(0);
	}

	/**
	 * 把 {@value #SERVER_PROPERTY} 的值拼成部署通道地址。
	 * <p>
	 * 支持 {@code host:port}、{@code ws://host:port}、{@code wss://host:port}；{@code http://}
	 * 与 {@code https://} 分别按 {@code ws} / {@code wss} 处理。未写协议时用 {@code ws}。
	 * </p>
	 *
	 * @param raw 属性值
	 * @return 部署通道地址
	 */
	private static String serverUrl(String raw) {
		String value = raw.trim();
		String scheme = "ws";
		if (value.regionMatches(true, 0, "wss://", 0, 6)) {
			scheme = "wss";
			value = value.substring(6);
		} else if (value.regionMatches(true, 0, "ws://", 0, 5)) {
			value = value.substring(5);
		} else if (value.regionMatches(true, 0, "https://", 0, 8)) {
			scheme = "wss";
			value = value.substring(8);
		} else if (value.regionMatches(true, 0, "http://", 0, 7)) {
			value = value.substring(7);
		}
		while (value.endsWith("/")) {
			value = value.substring(0, value.length() - 1);
		}
		return scheme + "://" + value + DEPLOY_PATH;
	}

	/**
	 * 接入全部本地模型部署通道。
	 * <p>
	 * 每条通道只建一个 {@link LocalModelClient}，所有模型处理器注册在它上面；重复调用直接返回，
	 * 不会重复建连。
	 * </p>
	 *
	 * @throws InterruptedException 建连过程被中断
	 */
	public synchronized void connect() throws InterruptedException {
		if (started) {
			return;
		}
		clients.clear();
		// 先置位再建连：即使建连被中断，close() 也能把这些客户端关掉
		started = true;
		Map<ModelType, LocalModelClient.RequestHandler> handlers = createHandlers();
		Map<ModelType, LocalModelClient.HealthCheck> healthChecks = createHealthChecks();
		// 部署侧缓存：所有通道共用一份，输出与输入都按内容哈希落盘。
		// 服务端登记附件时会带上同一个内容键（对象存储 id），后续“用上次的输出继续处理”可以直接命中。
		if (fileCache == null) {
			fileCache = LocalModelFileCache.open(dataFolder);
			// 处理器（H3/Qwen 旧报文路径）通过静态入口把输入文件也写进这份缓存
			LocalModelFileCache.install(fileCache);
			if (fileCache == null) {
				System.out.println("[LocalModelCache] 已禁用（-D" + LocalModelFileCache.ENABLED_PROPERTY
						+ "=off/false/0 或 -D" + LocalModelFileCache.MAX_MB_PROPERTY + " 为负数）");
			} else {
				System.out.println("[LocalModelCache] 目录：" + fileCache.directory() + "，上限："
						+ (fileCache.maxBytes() <= 0 ? "不限" : fileCache.maxBytes() / (1024L * 1024L) + " MB"));
			}
		}
		// 调用记录与服务开关：SQLite 明细供管理页查看，开关状态重启后保持。
		// 记录被关闭（-DlocalModelRecordLimit=0）或数据库打开失败时不影响模型调用本身。
		if (recordStore == null) {
			recordStore = LocalModelServiceStore.open(dataFolder);
			if (recordStore == null) {
				System.out.println("[LocalModelRecord] 已禁用（-D" + LocalModelServiceStore.LIMIT_PROPERTY
						+ "=0/负数，或 SQLite 打开失败）；管理页不可用");
			} else {
				loadServiceStates();
				LocalModelAdmin.install(this, recordStore);
				System.out.println("[LocalModelRecord] SQLite 记录已启用：" + recordStore.file().getAbsolutePath()
						+ "，上限 " + recordStore.maxRecords() + " 条；管理页 " + LocalModelAdmin.BASE_PATH);
			}
		}
		// 打印实际注册的处理器与健康检查：用于核对服务端看到的 provider 列表为什么是某个集合
		System.out.println("[LocalModelDeploy] 注册处理器：" + names(handlers.keySet()) + "，健康检查："
				+ names(healthChecks.keySet()));
		System.out.println("[LocalModelDeploy] 服务退避系数（上一次耗时 × 系数 = 冷却时长，0 表示关闭）："
				+ describeBackoffs(this) + "；同一处理器两次执行间隔 " + ServiceBackoff.resolveDelayMs()
				+ "ms（-D" + ServiceBackoff.DELAY_PROPERTY + " 可调）");
		// audio 是否立刻向服务器声明：本机已有 TTS 客户端接入、或配置了 HTTP TTS 才算可用。
		// 两者都没有时先不声明（避免远端误以为语音可用），之后本机 TTS 上线由健康检查补报。
		// 启用串联链路时改为看 ming-TTS 是否可达。
		boolean chainEnabled = MingSvsTtsHandler.isEnabled();
		boolean audioAvailable = chainEnabled ? MingSvsTtsHandler.available(dataFolder)
				: AudioLocalModelHandler.availableLocally();
		if (!audioAvailable) {
			System.out.println("[LocalModelDeploy] 本机 TTS 未就绪，暂不向服务器声明 audio 能力"
					+ (chainEnabled
							? "（ming-TTS + SVS 链路已启用，但 ming-TTS 当前不可达；检查 -D"
									+ MingTtsApi.HOST_PROPERTY + " / " + ConfigPaths.ttsChain(dataFolder).getPath()
									+ "，其上线后会自动补报）"
							: "（可用 -D" + AudioLocalModelHandler.URL_PROPERTY + " 配置 HTTP TTS，"
									+ "或让 TTS 客户端以 model_type=audio 接入本进程）"));
		}
		// 结果对象存储：结果超过阈值时上传到这里，只回传 url+id（文件不再走 WebSocket）
		ObjectStorageProvider resultStorage = openResultStorage();
		for (URI uri : deployUris()) {
			LocalModelClient client = new LocalModelClient(uri, headers(), autoReconnect, reconnectIntervalMs)
					.setFileCache(fileCache)
					// 排队状态快照：连接器定期上报，服务器据此核对已下发任务是否还在本客户端
					.setQueueSnapshotProvider(this::snapshotQueuedRequests);
			if (resultStorage != null) {
				client.setResultStorage(resultStorage);
			}
			for (Map.Entry<ModelType, LocalModelClient.RequestHandler> entry : handlers.entrySet()) {
				client.register(entry.getKey(), entry.getValue(), healthChecks.get(entry.getKey()));
			}
			// 管理页显式关闭的服务：注册后立即移出能力集合，健康检查也不会把它加回来
			for (Map.Entry<ModelType, Boolean> state : serviceEnabled.entrySet()) {
				if (Boolean.FALSE.equals(state.getValue())) {
					client.setAdminEnabled(state.getKey(), false);
				}
			}
			// 调用记录：所有部署通道共用一个 SQLite 记录库（开始时写 running、结束时更新）
			client.setInvocationListener(recordStore == null ? null : recordStore.listener());
			if (!audioAvailable) {
				client.setTypeEnabled(ModelType.AUDIO, false);
			}
			clients.add(client);
			if (client.connectBlocking()) {
				System.out.println("[LocalModelDeploy] 已接入本地模型服务：" + client.getModelTypeNames()
						+ "（" + uri + "）");
			} else {
				System.err.println("[LocalModelDeploy] 接入本地模型服务失败：" + client.getModelTypeNames()
						+ "（" + uri + "），稍后自动重连");
			}
		}
	}

	/**
	 * 打开“结果对象存储”：用于把超过阈值的结果上传后只回传 url + 文件 id。
	 * <p>
	 * 复用聊天进程同一份 {@code save/objectstorage.json}（TOS 配置）：有配置才启用，
	 * 没有配置则结果始终按字节回传，功能不受影响。阈值见
	 * {@code -DlocalModelUrlResultKib}（默认 128 KiB，0/负数关闭）。
	 * </p>
	 *
	 * @return 结果对象存储；未配置或初始化失败时返回 null
	 */
	private ObjectStorageProvider openResultStorage() {
		File config = ConfigPaths.objectStorage(dataFolder);
		if (config == null || !config.isFile()) {
			return null;
		}
		try {
			JsonObject json = JsonParser.parseString(FileUtil.readString(config)).getAsJsonObject();
			ObjectStorageProvider storage = Base64IdStorage.wrap(new TOStorage(json));
			System.out.println("[LocalModelDeploy] 结果 URL 模式已启用：超过 " + urlResultThresholdKib()
					+ " KiB 的结果上传对象存储后只回传 url+id（" + config.getPath() + "）");
			return storage;
		} catch (Throwable ex) {
			System.err.println("[LocalModelDeploy] 结果对象存储初始化失败，结果仍按字节回传：" + ex);
			return null;
		}
	}

	/** 结果 URL 模式的阈值（KiB，仅用于启动日志）。 */
	private static String urlResultThresholdKib() {
		String raw = System.getProperty("localModelUrlResultKib", "").trim();
		return raw.isEmpty() ? String.valueOf(LocalModelClient.DEFAULT_URL_RESULT_KIB) : raw;
	}

	/** 从记录库加载服务开关；没有记录的服务视为启用。 */
	private void loadServiceStates() {		serviceEnabled.clear();
		if (recordStore == null) {
			return;
		}
		Map<ModelType, Boolean> loaded = recordStore.loadEnabledStates();
		for (ModelType type : ModelType.values()) {
			Boolean enabled = loaded.get(type);
			serviceEnabled.put(type, enabled == null ? Boolean.TRUE : enabled);
		}
	}

	/**
	 * 启用或禁用某个本地模型服务（管理页使用）。
	 * <p>
	 * 选择会写入 SQLite 并立即下发到当前所有部署通道：禁用后该服务从能力集合移除，
	 * 服务器不再把对应请求路由过来；启用后重新声明能力（本地服务真实不可用时，
	 * 仍会被健康检查按实际情况移出）。
	 * </p>
	 *
	 * @param type    服务类型
	 * @param enabled true 启用，false 禁用
	 */
	public synchronized void setServiceEnabled(ModelType type, boolean enabled) {
		if (type == null) {
			return;
		}
		serviceEnabled.put(type, enabled);
		if (recordStore != null) {
			recordStore.saveEnabled(type, enabled);
		}
		for (LocalModelClient client : clients) {
			client.setAdminEnabled(type, enabled);
		}
		System.out.println("[LocalModelDeploy] 服务开关已更新：" + type + "=" + (enabled ? "启用" : "禁用"));
	}

	/**
	 * 各服务当前的开关状态（默认全部启用）。
	 *
	 * @return 服务类型 → 是否启用
	 */
	public synchronized Map<ModelType, Boolean> getServiceEnabled() {
		Map<ModelType, Boolean> snapshot = new EnumMap<>(ModelType.class);
		for (ModelType type : ModelType.values()) {
			snapshot.put(type, !Boolean.FALSE.equals(serviceEnabled.get(type)));
		}
		return snapshot;
	}

	/**
	 * 某个服务当前是否启用。
	 *
	 * @param type 服务类型
	 * @return 未被管理页禁用时返回 true
	 */
	public synchronized boolean isServiceEnabled(ModelType type) {
		return type != null && !Boolean.FALSE.equals(serviceEnabled.get(type));
	}

	/**
	 * 调用记录库；未启用记录时为 null。
	 *
	 * @return 记录库实例或 null
	 */
	public synchronized LocalModelServiceStore getRecordStore() {
		return recordStore;
	}

	/** 模型类型集合转可读名称列表，用于日志。 */
	private static String names(Collection<ModelType> types) {
		if (types == null || types.isEmpty()) {
			return "[]";
		}
		List<String> list = new ArrayList<>(types.size());
		for (ModelType type : types) {
			list.add(type.name().toLowerCase());
		}
		return list.toString();
	}

	/** 各服务退避系数的可读描述（启动日志用），例如 {@code sdxl=0.5, qwen=0, ...}。 */
	private static String describeBackoffs(LocalModelConnectionService service) {
		StringBuilder text = new StringBuilder();
		for (Map.Entry<ModelType, ServiceBackoff> entry : service.getBackoffs().entrySet()) {
			if (text.length() > 0) {
				text.append("，");
			}
			text.append(entry.getKey().name().toLowerCase()).append('=')
					.append(entry.getValue().enabled() ? entry.getValue().getFactor() : 0d);
		}
		return text.toString();
	}

	/**
	 * 构建模型请求处理器表：这里只关心“怎么调用本机模型”，网络与分发全部交给
	 * {@link LocalModelClient}。
	 * <p>
	 * {@code audio} 总是注册：它既可以把朗读请求转发给主动接入本机的 TTS 客户端
	 * （例如 GPT-SoVITS 的 {@code localemp.py}），也可以在配置了 {@code -DttsUrl} 时调用本机
	 * HTTP TTS。是否向服务器声明这项能力由 {@link #connect()} 按当时的真实状态决定。
	 * </p>
	 *
	 * @return 模型类型 → 处理器
	 */
	private Map<ModelType, LocalModelClient.RequestHandler> createHandlers() {
		Map<ModelType, LocalModelClient.RequestHandler> handlers = new EnumMap<>(ModelType.class);
		handlers.put(ModelType.SDXL, SDXLLocalModelHandler.create(resourceLock));
		handlers.put(ModelType.SVS,
				SvsLocalModelHandler.create(resourceLock, System.getProperty("svsHost", "")));
		handlers.put(ModelType.QWEN, QwenLocalModelHandler.create(resourceLock, ""));
		handlers.put(ModelType.H3, H3LocalModelHandler.create(resourceLock, ""));
		// 朗读有两种实现，用 -DttsChain=mingsvs 切换：
		//   开：ming-TTS 逐句合成 → 拼接 → SVS（split=false）变声，结果作为朗读音频；
		//   关：原来的本机 TTS（已接入的 audio 客户端，或 -DttsUrl 的 HTTP TTS）。
		handlers.put(ModelType.AUDIO, MingSvsTtsHandler.isEnabled()
				? MingSvsTtsHandler.create(resourceLock, dataFolder, System.getProperty("svsHost", ""))
				: AudioLocalModelHandler.create(resourceLock, null, null, null));
		// 每个处理器套一层“服务执行队列”：同一处理器一次只跑一个任务，两次执行之间至少间隔
		// 500ms（-DlocalModelServiceDelayMs 可调），另外可按服务配置退避冷却（上次耗时 × 系数）。
		// 排队期间上报“排队中”和两个预计时间；资源争用仍由资源锁负责。
		Map<ModelType, LocalModelClient.RequestHandler> wrapped = new EnumMap<>(ModelType.class);
		for (Map.Entry<ModelType, LocalModelClient.RequestHandler> entry : handlers.entrySet()) {
			wrapped.put(entry.getKey(), new BackoffRequestHandler(backoffs.get(entry.getKey()),
					entry.getValue()));
		}
		return wrapped;
	}

	/**
	 * 服务执行队列处理器：同一处理器一次只执行一个任务，两次执行之间至少间隔固定时间
	 * （默认 500ms，另加可选的退避冷却）。
	 * <p>
	 * 排队期间上报 {@code queued(queue_eta, eta)}：{@code queue_eta} 是还要等多久才开始
	 * （正执行任务的剩余 + 间隔/退避冷却 + 排在前面任务的预计耗时及间隔之和），
	 * {@code eta} 是处理器 {@link LocalModelClient.RequestHandler#estimateEtaMs} 估算的本任务耗时。
	 * </p>
	 */
	private static final class BackoffRequestHandler implements LocalModelClient.RequestHandler {
		/** 附件预取线程：让下载发生在任务拿到执行权之前，不占执行队列。 */
		private static final ExecutorService ATTACHMENT_PREFETCH = Executors.newFixedThreadPool(4, runnable -> {
			Thread thread = new Thread(runnable, "localmodel-attachment-prefetch");
			thread.setDaemon(true);
			return thread;
		});
		private final ServiceBackoff backoff;
		private final LocalModelClient.RequestHandler delegate;

		private BackoffRequestHandler(ServiceBackoff backoff, LocalModelClient.RequestHandler delegate) {
			this.backoff = backoff;
			this.delegate = delegate;
		}

		@Override
		public Response handle(JsonObject request) {
			return handle(request, LocalModelClient.ProgressReporter.NOOP);
		}

		@Override
		public Response handle(JsonObject request, ProgressReporter progress) {
			// 旧格式请求拿不到类型化参数，按未知耗时（0）排队
			WatchedReporter watched = new WatchedReporter(progress, backoff);
			long startAt = backoff.awaitTurn(watched, 0L, LocalModelProtocol.reqid(request), callerOf(progress),
					arrivalOf(progress));
			try {
				return delegate.handle(request, watched);
			} finally {
				backoff.release(runStart(watched, startAt));
			}
		}

		@Override
		public Response handle(LocalModelCall<?> call, ProgressReporter progress, AttachmentFetcher fetcher) {
			long estimate = estimateEta(call);
			WatchedReporter watched = new WatchedReporter(progress, backoff);
			// 附件必须在任务获得执行权之前取完；取附件期间任务照常入队，但按队尾处理
			AtomicBoolean ready = prefetchAttachments(call, fetcher);
			long startAt = backoff.awaitTurn(watched, estimate, call.reqid, callerOf(progress),
					arrivalOf(progress), ready == null ? null : ready::get);
			try {
				return delegate.handle(call, watched, fetcher);
			} finally {
				backoff.release(runStart(watched, startAt));
			}
		}

		/**
		 * 在后台把所有附件取到本地缓存，返回就绪标记；没有附件时返回 null（始终就绪）。
		 * 取完或失败后都会置位并唤醒队列，避免任务一直卡在队尾。
		 */
		private AtomicBoolean prefetchAttachments(LocalModelCall<?> call, AttachmentFetcher fetcher) {
			List<AttachmentRef> attachments = call == null ? null : call.attachments;
			if (attachments == null || attachments.isEmpty()) {
				return null;
			}
			AtomicBoolean ready = new AtomicBoolean(false);
			ATTACHMENT_PREFETCH.execute(() -> {
				try {
					for (AttachmentRef ref : attachments) {
						if (ref != null) {
							fetcher.fetch(call.reqid, ref);
						}
					}
				} catch (Throwable ex) {
					System.out.println("[LocalModel] 附件预取失败 reqid=" + call.reqid + "：" + ex);
				} finally {
					ready.set(true);
					backoff.wake();
				}
			});
			return ready;
		}

		@Override
		public long estimateEtaMs(LocalModelCall<?> call) {
			return estimateEta(call);
		}

		@Override
		public CancelDecision cancel(CancelRequest request) {
			return delegate.cancel(request);
		}

		/** 本次实际运行起点：处理器第一次上报 running/进度的时间，没有上报时退回开始时间。 */
		private static long runStart(WatchedReporter watched, long startAt) {
			return watched.runningAt() > 0L ? watched.runningAt() : startAt;
		}

		/** 取当前请求的调用者标识；老版本服务器没有下发时返回空串（按未知调用者排队）。 */
		private static String callerOf(ProgressReporter progress) {
			if (progress == null) {
				return "";
			}
			try {
				return progress.callerId();
			} catch (Throwable t) {
				return "";
			}
		}

		/** 取当前请求的到达时间；未知时返回 0（资源锁会按当前时间处理）。 */
		private static long arrivalOf(ProgressReporter progress) {
			if (progress == null) {
				return 0L;
			}
			try {
				return progress.arrivalTimeMs();
			} catch (Throwable t) {
				return 0L;
			}
		}

		/** 取处理器的耗时估计，异常或非法值按 0 处理。 */
		private long estimateEta(LocalModelCall<?> call) {
			try {
				long eta = delegate.estimateEtaMs(call);
				return eta > 0L ? eta : 0L;
			} catch (Throwable t) {
				System.err.println("[LocalModelDeploy] 估算任务耗时失败，按未知处理：" + t);
				return 0L;
			}
		}
	}

	/**
	 * 记录“第一次真正开始执行”的时间点：处理器上报 {@code running} 或进度时打点，
	 * 其它上报原样透传。这样退避冷却按真实运行耗时算，而不是从排队开始时算；
	 * 同时把处理器上报的预计总耗时转给服务队列，供排队任务计算“前面任务还要多久”。
	 */
	private static final class WatchedReporter implements ProgressReporter {
		private final ProgressReporter delegate;
		private final ServiceBackoff backoff;
		private volatile long runningAt;

		private WatchedReporter(ProgressReporter delegate, ServiceBackoff backoff) {
			this.delegate = delegate == null ? ProgressReporter.NOOP : delegate;
			this.backoff = backoff;
		}

		/** 第一次进入执行时的时间戳；处理器没有上报过 running/进度时为 0。 */
		private long runningAt() {
			return runningAt;
		}

		/** 记录开始执行的时间（只记第一次）。 */
		private void markRunning() {
			if (runningAt == 0L) {
				runningAt = System.currentTimeMillis();
			}
		}

		@Override
		public void queued(String detail) {
			delegate.queued(detail);
		}

		@Override
		public void queued(String detail, long queueEtaMs, long taskEtaMs) {
			delegate.queued(detail, queueEtaMs, taskEtaMs);
		}

		@Override
		public void running(String detail) {
			markRunning();
			delegate.running(detail);
		}

		@Override
		public void running(String detail, long etaMs) {
			markRunning();
			if (backoff != null) {
				backoff.updateRunningEta(etaMs);
			}
			delegate.running(detail, etaMs);
		}

		@Override
		public void progress(double ratio, String detail) {
			markRunning();
			delegate.progress(ratio, detail);
		}

		@Override
		public void progress(double ratio, String detail, long etaMs) {
			markRunning();
			if (backoff != null) {
				backoff.updateRunningEta(etaMs);
			}
			delegate.progress(ratio, detail, etaMs);
		}

		@Override
		public boolean isCancelled() {
			return delegate.isCancelled();
		}

		@Override
		public String callerId() {
			return delegate.callerId();
		}

		@Override
		public long arrivalTimeMs() {
			return delegate.arrivalTimeMs();
		}
	}

	/** 每种模型的本地服务健康检查；没有检查器的类型不放入。 */
	private Map<ModelType, LocalModelClient.HealthCheck> createHealthChecks() {
		Map<ModelType, LocalModelClient.HealthCheck> checks = new EnumMap<>(ModelType.class);
		putIfPresent(checks, ModelType.SDXL, SDXLLocalModelHandler.healthCheck());
		putIfPresent(checks, ModelType.QWEN, QwenLocalModelHandler.healthCheck(""));
		putIfPresent(checks, ModelType.H3, H3LocalModelHandler.healthCheck(""));
		// audio 的检查永远存在：本机有 TTS 客户端在线或 HTTP TTS 可达都算健康，
		// 因此本机 TTS 上线/下线会自动反映到服务器看到的能力集合上。
		// 启用 ming-TTS + SVS 串联链路时，改用 ming-TTS 的可达性作为 audio 能力判据。
		checks.put(ModelType.AUDIO, MingSvsTtsHandler.isEnabled()
				? MingSvsTtsHandler.healthCheck(dataFolder)
				: AudioLocalModelHandler.serviceHealthCheck());
		return checks;
	}

	private static void putIfPresent(Map<ModelType, LocalModelClient.HealthCheck> checks, ModelType type,
			LocalModelClient.HealthCheck check) {
		if (check != null) {
			checks.put(type, check);
		}
	}

	/** 连接头：本地模型部署通道统一用 Bearer Token 鉴权。 */
	private static Map<String, String> headers() {
		return Map.of("authorization", "Bearer " + System.getProperty("localVoiceToken", ""));
	}

	/**
	 * 运行期改变所有连接的能力集合（发送能力集合变更报文）。
	 * <p>
	 * 只有已经注册了处理器的类型才会保留；传空集合表示暂时不接任何任务（连接保留）。
	 * </p>
	 *
	 * @param types 新的能力集合
	 */
	public synchronized void setModelTypes(Collection<ModelType> types) {
		for (LocalModelClient client : clients) {
			client.setModelTypes(types);
		}
	}

	/**
	 * 是否已经发起过连接（不代表当前一定在线，运行期掉线由管理器重连）。
	 *
	 * @return {@code true} 表示连接已发起
	 */
	public synchronized boolean isStarted() {
		return started;
	}

	/**
	 * 当前托管的连接管理器快照，便于查询连接状态与能力集合。
	 *
	 * @return 只读的客户端列表
	 */
	public synchronized List<LocalModelClient> getClients() {
		return Collections.unmodifiableList(new ArrayList<>(clients));
	}

	/**
	 * 部署侧磁盘缓存（输出落盘 / 输入附件命中），未启用时返回 null。
	 *
	 * @return 缓存实例或 null
	 */
	public synchronized LocalModelFileCache getFileCache() {
		return fileCache;
	}

	/**
	 * 断开与服务器的连接并释放客户端；重复调用无副作用。
	 */
	@Override
	public synchronized void close() {
		for (LocalModelClient client : clients) {
			try {
				client.closeService();
			} catch (Throwable t) {
				t.printStackTrace();
			}
		}
		clients.clear();
		started = false;
		LocalModelServiceStore store = recordStore;
		if (store != null) {
			LocalModelAdmin.uninstall(store);
			store.close();
			recordStore = null;
		}
		serviceEnabled.clear();
		if (fileCache != null) {
			System.out.println("[LocalModelCache] 关闭：" + fileCache.summary());
		}
	}

	/**
	 * 单独运行本地模型服务。
	 * <p>
	 * 启动参数与 {@code NapCatAIConnector.main} 完全相同：站点域名同样支持
	 * {@code --site-host=example.com} / {@code -Dsite_host=example.com}（缺省读
	 * {@code save/site.json}），本地模型相关配置仍是 {@code -DlocalVoiceToken}、
	 * {@code -DsdwebuiUrl}、{@code -DsvsHost}、{@code -DqwenImageUrl}、{@code -Dh3VideoUrl}。
	 * </p>
	 * <pre>
	 * java -DlocalVoiceToken=TOKEN -Dsite_host=example.com \
	 *      -cp target/AIWuxia-0.0.1-SNAPSHOT.jar:target/aiwx_lib/* \
	 *      com.khjxiaogu.aiwuxia.voice.LocalModelConnectionService
	 * </pre>
	 * <p>
	 * 会同时接入两条通道（远端 + 本机网关），每个通道一条连接，所有模型共用该连接。
	 * 进程常驻：连接断开由管理器自动重连；收到终止信号时关闭连接后退出。
	 * </p>
	 *
	 * @param args 与 {@code NapCatAIConnector.main} 相同的启动参数
	 * @throws Exception 建连或等待过程被打断
	 */
	public static void main(String[] args) throws Exception {
		SiteConfig.applyArgs(args);
		File dataFolder = new File(DEFAULT_DATA_FOLDER);
		// 本地模型服务由本进程独有：部署端点 + 回调端点，聊天入口只启回环网关
		VoiceModelLocalServer.startInBackground(dataFolder);
		LocalModelConnectionService service = LocalModelConnectionService.start(dataFolder,
				new ResourceLock(DEFAULT_RESOURCE_AMOUNT));
		Runtime.getRuntime().addShutdownHook(new Thread(service::close, "local-model-deploy-shutdown"));
		System.out.println("[LocalModelDeploy] 已单独启动本地模型服务（未启动聊天适配器）");
		System.out.println("[LocalModelDeploy] 服务退避系数（上一次耗时 × 系数 = 冷却时长，0 表示关闭）："
				+ describeBackoffs(service) + "；同一处理器两次执行间隔 " + ServiceBackoff.resolveDelayMs()
				+ "ms（-D" + ServiceBackoff.DELAY_PROPERTY + " 可调）");
		for (URI uri : service.deployUris()) {
			System.out.println("[LocalModelDeploy] 服务器地址：" + uri);
		}
		System.out.println("[LocalModelDeploy] 管理页：http://127.0.0.1:" + VoiceModelLocalServer.DEFAULT_PORT
				+ LocalModelAdmin.BASE_PATH + "（查看各服务开关与调用情况；非本机访问需带 ?token=<localVoiceToken>）");
		System.out.println("[LocalModelDeploy] 调用记录：SQLite " + System.getProperty("user.dir") + File.separator
				+ DEFAULT_DATA_FOLDER + File.separator + LocalModelServiceStore.FILE_NAME
				+ "（可用 -D" + LocalModelServiceStore.LIMIT_PROPERTY + "=N 调整上限，0 表示关闭）");
		System.out.println("[LocalModelDeploy] 远端地址可用 -D" + SERVER_PROPERTY
				+ " 覆盖；本机网关端口可用 -D" + LocalModelGateway.PORT_PROPERTY + " 覆盖");
		System.out.println("[LocalModelDeploy] 回调服务：0.0.0.0:" + VoiceModelLocalServer.DEFAULT_PORT
				+ VoiceModelLocalServer.DEPLOY_DATA_PATH + "（localemp 的 TARGET_URL 指到这里）");
		System.out.println("[LocalModelDeploy] 本地模型由 -DlocalVoiceToken / -DsdwebuiUrl / -DsvsHost / "
				+ "-DqwenImageUrl / -Dh3VideoUrl 配置（H3 未单独配置时复用 qwenImageUrl）");
		// 语音能力两种来源：本机 TTS 客户端主动接入（推荐），或 -DttsUrl 的 HTTP TTS
		if (MingSvsTtsHandler.isEnabled()) {
			System.out.println("[LocalModelDeploy] 语音合成（TTS）已切换到 ming-TTS + SVS 串联链路："
					+ "-D" + MingSvsTtsHandler.SWITCH_PROPERTY + "=mingsvs（配置 "
					+ ConfigPaths.ttsChain(dataFolder).getPath() + "，中间文件 "
					+ MingSvsTtsHandler.CACHE_DIR + "）；原来的本机 TTS 实现保留未删除");
		} else {
			System.out.println("[LocalModelDeploy] 语音合成（TTS）" + (AudioLocalModelHandler.isConfigured()
					? "已启用 HTTP TTS：-D" + AudioLocalModelHandler.URL_PROPERTY + "="
							+ AudioLocalModelHandler.resolveUrl()
					: "未配置 HTTP TTS（如需由本进程调用 " + AudioLocalModelHandler.DEFAULT_TTS_URL + "，"
							+ "设置 -D" + AudioLocalModelHandler.URL_PROPERTY + "）"));
			System.out.println("[LocalModelDeploy] 也可以让 TTS 客户端主动接入本进程提供语音（例如 GPT-SoVITS 的 "
					+ "localemp.py）：WebSocket 连到 ws://<本机>:" + VoiceModelLocalServer.DEFAULT_PORT
					+ "/aichat/kh$localModelDeploy?model_type=audio，再把音频 POST 回 http://<本机>:"
					+ VoiceModelLocalServer.DEFAULT_PORT + VoiceModelLocalServer.DEPLOY_DATA_PATH
					+ "；本机 TTS 上线后会自动把 audio 能力报给远端服务器");
			System.out.println("[LocalModelDeploy] 如需改用 ming-TTS 逐句合成 + SVS 变声，启动时加 -D"
					+ MingSvsTtsHandler.SWITCH_PROPERTY + "=mingsvs");
		}
		// 逐项打印实际生效的本地服务地址：地址配错时请求会发到错误的地方，日志里能直接看出来
		System.out.println("[LocalModelDeploy] 本地模型地址：sdwebuiUrl=" + property("sdwebuiUrl") + " svsHost="
				+ property("svsHost") + " qwenImageUrl=" + property("qwenImageUrl") + " h3VideoUrl="
				+ property("h3VideoUrl"));
		// 常驻等待：连接状态由管理器自己维护，进程只响应终止信号
		CountDownLatch stop = new CountDownLatch(1);
		stop.await();
	}

	/** 读取系统属性；未配置时返回“(未配置)”，仅用于启动日志。 */
	private static String property(String name) {
		String value = System.getProperty(name, "").trim();
		return value.isEmpty() ? "(未配置)" : value;
	}
}
