package com.khjxiaogu.aiwuxia.modelproxy;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.google.gson.JsonObject;
import com.khjxiaogu.aiwuxia.modelproxy.api.AttachmentRef;
import com.khjxiaogu.aiwuxia.modelproxy.api.LocalModelCall;
import com.khjxiaogu.aiwuxia.modelproxy.api.LocalModelCodec;
import com.khjxiaogu.aiwuxia.modelproxy.cache.LocalModelFileCache;
import com.khjxiaogu.aiwuxia.modelproxy.protocol.FileChunkAssembler;
import com.khjxiaogu.aiwuxia.modelproxy.protocol.LocalModelProtocol;
import com.khjxiaogu.aiwuxia.modelproxy.protocol.LocalModelProtocol.FileChunk;
import com.khjxiaogu.aiwuxia.modelproxy.record.LocalModelInvocation;
import com.khjxiaogu.aiwuxia.modelproxy.transport.LocalModelTransport;
import com.khjxiaogu.aiwuxia.modelproxy.transport.LocalModelTransportFactory;
import com.khjxiaogu.aiwuxia.modelproxy.transport.WebSocketTransportFactory;
import com.khjxiaogu.aiwuxia.objectstorage.ObjectStorageFeeUsage;
import com.khjxiaogu.aiwuxia.objectstorage.ObjectStorageProvider;
import com.khjxiaogu.aiwuxia.utils.ContentHash;
import com.khjxiaogu.aiwuxia.utils.RemoteUrl;

/**
 * 本地模型连接客户端（统一会话管理器）。
 * <p>
 * 一条 {@link LocalModelTransport} 连接 + 一张“模型类型 → 请求处理器”表：所有本地模型
 * （SDXL / SVS / QWEN / H3 / AUDIO）共用同一个连接，由本类统一分发、上报进度、做健康检查与重连，
 * 不再由每个模型各持一条连接。
 * </p>
 * <ul>
 *   <li>模型类型通过连接 URL 的 {@code model_type} 参数初始声明，连接后可随时用
 *       {@link #setModelTypes(Collection)} 发送 {@code capabilities} 报文动态改变；</li>
 *   <li>收到服务器请求时按请求里的 {@code type} 字段挑选处理器；请求可以是文本 JSON，
 *       也可以是服务器分块下发的二进制帧（连接时声明 {@code flags=chunked}，组装完再按同样流程处理）；</li>
 *   <li>请求处理在独立线程池上执行，WebSocket 读线程只负责收发报文：长任务（生图/视频）
 *       不会因为读线程无法应答 ping/pong 而被判定掉线；</li>
 *   <li>每个请求都记住来源连接，结果、进度与错误只回给该连接；即使执行期间发生过重连，
 *       也不会把结果投递给另一个接收端；</li>
 *   <li>处理期间按固定间隔向服务器上报 {@code progress} 报文（状态 + 可选进度），
 *       服务器据此延长该任务的超时时间；</li>
 *   <li>收到服务器的 {@code cancel} 报文时按任务的实际状态回应：排队/未开始消费的任务直接取消并
 *       固定返还 1，已经开始执行的任务交给处理器的 {@link RequestHandler#cancel(CancelRequest)}
 *       判断，并用 {@code cancel.result} 回执“是否成功 + 返还比例”；取消后不再回传结果，
 *       调用记录标记为 {@code cancelled}；</li>
 *   <li>连接断开后按重连间隔自动重连，重连时会用当前最新的能力集合重建地址；</li>
 *   <li>每种模型可单独注册健康检查：连续失败只把该类型从能力集合移除，不影响连接与其它模型，
 *       恢复后自动重新加入。</li>
 * </ul>
 * <p>
 * 网络传输细节由 {@link LocalModelTransport} 负责（默认
 * {@link com.khjxiaogu.aiwuxia.modelproxy.transport.WebSocketLocalModelTransport}），报文格式由
 * {@link LocalModelProtocol} 负责，本类不直接依赖 WebSocket 或具体报文结构。
 * </p>
 */
public class LocalModelClient {

	/** 默认健康检查间隔：30 秒。 */
	public static final long DEFAULT_HEALTH_CHECK_INTERVAL_MS = 30_000L;
	/**
	 * 连上后的首次健康检查延迟：1.5 秒。
	 * <p>
	 * 首次检查放在连上后很快执行，服务器马上就能看到“哪些本地服务其实不可用”（例如本机 TTS
	 * 还没接入），而不是先按初始能力集合误报半分钟。
	 * </p>
	 */
	public static final long FIRST_HEALTH_CHECK_DELAY_MS = 1_500L;
	/** 默认单次健康检查超时：5 秒。 */
	public static final int DEFAULT_HEALTH_CHECK_TIMEOUT_MS = 5_000;
	/** 默认连续失败阈值：3 次（按默认间隔约 90 秒判定该模型不可用）。 */
	public static final int DEFAULT_HEALTH_CHECK_FAILURE_THRESHOLD = 3;
	/** 进度心跳默认间隔：20 秒。 */
	public static final long DEFAULT_PROGRESS_INTERVAL_MS = 20_000L;
	/** 排队状态上报默认间隔：5 秒。 */
	public static final long DEFAULT_QUEUE_REPORT_INTERVAL_MS = 5_000L;
	/** 结果改用对象存储 url+id 回传的默认阈值：128 KiB。 */
	public static final long DEFAULT_URL_RESULT_KIB = 128L;

	/**
	 * 详细调试开关：{@code -DlocalModelDebug=true} 时额外打印心跳、进度等高频日志。
	 * <p>
	 * 生命周期、请求分发、结果回传、连接断开这些关键节点无论开关都会打印，
	 * 用于定位“请求收到了、生成完了、结果却没回来”这类无日志的静默失败。
	 * </p>
	 */
	private static final boolean DEBUG = Boolean.parseBoolean(System.getProperty("localModelDebug", "false"));
	/** 单次处理超过该时长时打印一次“仍在生成”的提示。 */
	private static final long LONG_TASK_WARN_MS = 60_000L;
	/** 只用于合并连接抖动：恢复后该时间内再次掉线，不再重复提示。 */
	private static final long OUTAGE_LOG_INTERVAL_MS = 60_000L;
	/** 断线期间最多暂存多少个结果。 */
	private static final int MAX_BUFFERED_RESULTS = 8;
	/** 断线期间暂存结果的总字节上限。 */
	private static final long MAX_BUFFERED_BYTES = 256L * 1024 * 1024;
	/** 请求分块接收的空闲超时：超过这个时间没有新分块就丢弃已收到的块。 */
	private static final long REQUEST_ASSEMBLY_TIMEOUT_MS = 60_000L;
	/** 同时接收的请求分块上限，防止对端一次性塞入过多未完成的请求。 */
	private static final int MAX_PENDING_REQUESTS = 8;

	/**
	 * 本地服务健康检查接口。实现方在本地服务可用时返回 {@code true}。
	 */
	@FunctionalInterface
	public interface HealthCheck {
		/**
		 * 检查本地服务是否仍可用。
		 *
		 * @return {@code true} 表示本地服务可用；返回 {@code false} 或抛出异常都按失败计
		 * @throws Exception 探测过程中的任何异常都视为本次检查失败
		 */
		boolean isHealthy() throws Exception;
	}

	/**
	 * 调用记录监听器：请求开始与结束各回调一次。
	 * <p>
	 * 任务开始时 {@link #onStart(LocalModelInvocation)} 会先写一条 {@code running} 记录，
	 * 返回行主键；任务结束时 {@link #onFinish(long, LocalModelInvocation)} 用同一个主键更新成最终
	 * 状态。这样进程在任务中途崩溃时，数据库里仍能留下“这个任务开始了、但没有收尾”，
	 * 下次启动可以标记为 {@code interrupted}。
	 * </p>
	 * <p>
	 * 回调在请求处理线程上执行，实现方应只做少量工作；本项目的实现
	 * {@link com.khjxiaogu.aiwuxia.modelproxy.record.LocalModelServiceStore} 在开始时同步插入
	 * （保证崩溃前已落库），结束时把更新放到后台线程。
	 * </p>
	 */
	@FunctionalInterface
	public interface InvocationListener {
		/**
		 * 收到一条完整的调用记录（没有走开始/结束两段式时的兜底入口）。
		 *
		 * @param invocation 调用记录
		 */
		void onInvocation(LocalModelInvocation invocation);

		/**
		 * 任务开始：写一条 {@code running} 记录。
		 * <p>
		 * 默认不处理、返回 0；此时结束时会退回 {@link #onInvocation(LocalModelInvocation)} 插入
		 * 一条完整记录（兼容只实现单方法的监听器）。
		 * </p>
		 *
		 * @param invocation 任务开始时的记录（状态为 running）
		 * @return 记录行主键；0 表示没有落库或不需要更新
		 */
		default long onStart(LocalModelInvocation invocation) {
			return 0L;
		}

		/**
		 * 任务结束：把开始写的那条记录更新成最终状态。
		 * <p>
		 * {@code rowId<=0} 表示开始没有落库（例如记录在任务开始后才启用），退回
		 * {@link #onInvocation(LocalModelInvocation)} 插入一条完整记录。
		 * </p>
		 *
		 * @param rowId      开始记录的主键，可为 0
		 * @param invocation 任务结束时的完整记录
		 */
		default void onFinish(long rowId, LocalModelInvocation invocation) {
			if (rowId <= 0L) {
				onInvocation(invocation);
			}
		}
	}

	/**
	 * 请求处理器接口。收到服务端请求时回调。
	 */
	@FunctionalInterface
	public interface RequestHandler {
		/**
		 * 处理模型请求。
		 *
		 * @param request 完整的请求 JSON 对象
		 * @return 处理结果，包含数据和格式；返回 null 表示处理失败
		 */
		Response handle(JsonObject request);

		/**
		 * 处理模型请求，并可上报任务进度。
		 * <p>
		 * 默认忽略进度上报、退回 {@link #handle(JsonObject)}；需要“排队/执行中”协商的处理器
		 * 覆盖本方法即可（见 {@link ProgressReporter}）。
		 * </p>
		 *
		 * @param request  完整的请求 JSON 对象
		 * @param progress 进度上报入口，永不为 null
		 * @return 处理结果，包含数据和格式；返回 null 表示处理失败
		 */
		default Response handle(JsonObject request, ProgressReporter progress) {
			return handle(request);
		}

		/**
		 * 处理统一调用对象（新协议）。
		 * <p>
		 * 默认实现把统一对象压回旧格式后交给 {@link #handle(JsonObject, ProgressReporter)}，
		 * 未迁移的处理器因此可以继续工作；已经迁移的处理器直接覆盖本方法即可拿到类型化参数
		 * 与附件拉取器。
		 * </p>
		 *
		 * @param call     统一调用对象
		 * @param progress 进度上报入口，永不为 null
		 * @param fetcher  附件拉取器，永不为 null
		 * @return 处理结果，包含数据和格式；返回 null 表示处理失败
		 */
		default Response handle(LocalModelCall<?> call, ProgressReporter progress, AttachmentFetcher fetcher) {
			return handle(LocalModelCodec.encodeLegacyJson(call), progress);
		}

		/**
		 * 估算本次任务要跑多久（毫秒），供全局排队计算“排在前面的任务还要多久”。
		 * <p>
		 * 由各模型处理器按自己的 API/参数给出（例如 SDXL 按 action 与分辨率、H3 按档位与时长、
		 * 语音按固定估计）；默认返回 0 表示不提供估计，此时排队计算会把该任务当成 0 时长。
		 * 调用发生在任务开始之前，实现不要做网络请求或占用资源。
		 * </p>
		 *
		 * @param call 统一调用对象
		 * @return 预计总耗时（毫秒）；未知时返回 0
		 */
		default long estimateEtaMs(LocalModelCall<?> call) {
			return 0L;
		}

		/**
		 * 服务器请求取消该任务时回调：由处理器按任务的实际实现决定能不能停。
		 * <p>
		 * 默认实现返回 {@link CancelDecision#reject(String) 不可取消}，即老处理器保持原有行为；
		 * 支持取消的处理器覆盖本方法，在确认任务已经停下（或可以停下）后返回
		 * {@link CancelDecision#cancel(double, String)}，并给出未消费部分的返还比例。
		 * </p>
		 * <p>
		 * 回调在读线程上执行，实现必须快速返回，不要在这里等待任务真正结束：确认取消成功后，
		 * 本类会把任务标记为已取消、通知服务端并打断处理线程；处理器返回的结果会被丢弃，
		 * 不会再回传给服务器。
		 * </p>
		 *
		 * @param request 取消请求（reqid、模型类型、当前阶段与取消原因）
		 * @return 取消决策，永不为 null
		 */
		default CancelDecision cancel(CancelRequest request) {
			return CancelDecision.reject("该任务类型不支持取消");
		}
	}

	/**
	 * 一次取消请求的上下文，交给 {@link RequestHandler#cancel(CancelRequest)} 判断能否取消。
	 */
	public static final class CancelRequest {
		/** 请求 ID。 */
		public final String reqid;
		/** 模型类型；未知时为 null。 */
		public final ModelType type;
		/** 模型类型名（小写）。 */
		public final String typeName;
		/** 当前是否仍在排队（还没有开始调用本地模型）。 */
		public final boolean queued;
		/** 最近一次上报的任务状态（{@code queued} / {@code running}）。 */
		public final String status;
		/** 服务器给出的取消原因，可为空串。 */
		public final String reason;

		/**
		 * @param reqid    请求 ID
		 * @param type     模型类型，可为 null
		 * @param typeName 模型类型名
		 * @param queued   是否仍在排队
		 * @param status   最近一次上报的状态
		 * @param reason   取消原因，可为 null
		 */
		public CancelRequest(String reqid, ModelType type, String typeName, boolean queued, String status,
				String reason) {
			this.reqid = reqid;
			this.type = type;
			this.typeName = typeName == null ? "" : typeName;
			this.queued = queued;
			this.status = status;
			this.reason = reason == null ? "" : reason;
		}

		@Override
		public String toString() {
			return "CancelRequest[" + reqid + "," + typeName + "," + (queued ? "queued" : "running") + "]";
		}
	}

	/**
	 * 处理器对取消请求的答复。
	 * <p>
	 * {@link #cancel(double, String)} 表示任务已停止或可以立刻停止，并给出未消费部分的返还比例；
	 * {@link #reject(String)} 表示任务会继续执行，服务端不能按已取消处理、也不能退款。
	 * </p>
	 */
	public static final class CancelDecision {
		/** 是否取消成功。 */
		private final boolean cancelled;
		/** 未消费部分的返还比例（0~1）。 */
		private final double refund;
		/** 说明。 */
		private final String detail;

		private CancelDecision(boolean cancelled, double refund, String detail) {
			this.cancelled = cancelled;
			this.refund = Double.isNaN(refund) ? 0d : Math.max(0d, Math.min(1d, refund));
			this.detail = detail == null ? "" : detail.trim();
		}

		/**
		 * 确认可以取消。
		 *
		 * @param refund 未消费部分的返还比例（0~1）；已经消耗但没产出的部分应包含在“已消费”里
		 * @param detail 说明，可为 null
		 * @return 决策
		 */
		public static CancelDecision cancel(double refund, String detail) {
			return new CancelDecision(true, refund, detail);
		}

		/**
		 * 拒绝取消：任务继续执行。
		 *
		 * @param detail 说明，可为 null
		 * @return 决策
		 */
		public static CancelDecision reject(String detail) {
			return new CancelDecision(false, 0d, detail);
		}

		/** 是否取消成功。 */
		public boolean isCancelled() {
			return cancelled;
		}

		/** 未消费部分的返还比例（0~1）。 */
		public double getRefund() {
			return refund;
		}

		/** 说明，没有时为空串。 */
		public String getDetail() {
			return detail;
		}
	}

	/**
	 * 进度上报入口。
	 * <p>
	 * 处理器在处理任务期间可以用它向服务器汇报状态，服务器据此把该任务的超时时间延后。
	 * 状态语义是固定的：
	 * </p>
	 * <ul>
	 *   <li>{@link #queued(String)}：<b>排队</b>，即正在等待本地 {@link com.khjxiaogu.aiwuxia.tools.ResourceLock}，
	 *       或等待同一服务的上一任务结束/调用冷却（见 {@link ServiceBackoff}）；
	 *       配置了退避时，不占资源锁的任务（例如本机 TTS）同样会先上报排队；</li>
	 *   <li>{@link #running(String)}：<b>执行中</b>，即请求已经正式下发给对应的本地软件
	 *       （SD WebUI / localemp / ComfyUI / TTS）；</li>
	 *   <li>{@link #progress(double, String)}：执行中并附带可选进度。</li>
	 * </ul>
	 * <p>
	 * 状态/进度发生变化时会立即上报；与上次成功上报完全相同的内容不会重复发送。
	 * 如果空闲超过一个心跳间隔（{@code -DlocalModelProgressIntervalMs}，默认 20 秒），
	 * 本类会自动补一条心跳，即使处理器没有主动上报，长任务也不会被服务器判超时。
	 * </p>
	 */
	public interface ProgressReporter {
		/** 什么都不做的上报器，用于不需要协商的调用路径。 */
		ProgressReporter NOOP = new ProgressReporter() {
			@Override
			public void queued(String detail) {
			}

			@Override
			public void running(String detail) {
			}

			@Override
			public void progress(double ratio, String detail) {
			}
		};

		/**
		 * 汇报“排队中”：只表示正在排队（等待资源或服务退避），不包含生成时间。
		 *
		 * @param detail 说明，可为 null
		 */
		void queued(String detail);

		/**
		 * 汇报“排队中”并附带两个预计时间。
		 * <p>
		 * 默认忽略预计时间、退回 {@link #queued(String)}；支持排队预计的实现（服务退避门）会覆盖
		 * 本方法，把“还要等多久才开始”和“本任务预计耗时”一起上报，服务器据此显示
		 * 排队 eta 与任务完成 eta。
		 * </p>
		 *
		 * @param detail      说明，可为 null
		 * @param queueEtaMs  排队预计时长（毫秒，按队列里前面所有任务的预计耗时累加），非正数表示不提供
		 * @param taskEtaMs   本任务预计总耗时（毫秒），非正数表示不提供
		 */
		default void queued(String detail, long queueEtaMs, long taskEtaMs) {
			queued(detail);
		}

		/**
		 * 汇报“执行中”：请求已经正式下发给对应的本地软件（SD WebUI / localemp / ComfyUI / TTS）。
		 *
		 * @param detail 说明，可为 null
		 */
		void running(String detail);

		/**
		 * 汇报“执行中”并附带预计总耗时。
		 * <p>
		 * 没有真实进度时，服务器/前端会按预计时间每 10% 推进到 90%，因此本地部署端应该给一个
		 * 尽量接近实际的估计值。
		 * </p>
		 *
		 * @param detail 说明，可为 null
		 * @param etaMs  预计总耗时（毫秒），非正数表示不提供
		 */
		default void running(String detail, long etaMs) {
			running(detail);
		}

		/**
		 * 汇报“执行中”并附带进度。
		 *
		 * @param ratio  进度比例，0~1
		 * @param detail 说明，可为 null
		 */
		void progress(double ratio, String detail);

		/**
		 * 汇报“执行中”并附带进度与预计总耗时。
		 *
		 * @param ratio  进度比例，0~1
		 * @param detail 说明，可为 null
		 * @param etaMs  预计总耗时（毫秒），非正数表示沿用已有估计
		 */
		default void progress(double ratio, String detail, long etaMs) {
			progress(ratio, detail);
		}

		/**
		 * 当前任务是否已被取消。
		 * <p>
		 * 支持取消的处理器在耗时的等待/轮询里检查本方法，尽快放弃当前任务；本类确认取消后也会
		 * 打断处理线程，阻塞调用通常会以中断异常结束。默认返回 {@code false}，老处理器无需改动。
		 * </p>
		 *
		 * @return 已取消时返回 true
		 */
		default boolean isCancelled() {
			return false;
		}

		/**
		 * 当前请求的调用者标识（服务器下发的随机值，用于同类任务按调用者轮转排队）。
		 * <p>
		 * 老版本服务器不会下发该标识，默认返回空串，此时所有请求按同一个调用者排队。
		 * </p>
		 *
		 * @return 调用者标识，可能为空串
		 */
		default String callerId() {
			return "";
		}

		/**
		 * 请求到达本节点的时间（毫秒时间戳），用于跨处理器/资源锁按“先到达先执行”排序。
		 * <p>
		 * 老版本或非请求路径没有该信息时返回 0，调用方应按“当前时间”处理。
		 * </p>
		 *
		 * @return 到达时间（毫秒时间戳），未知时为 0
		 */
		default long arrivalTimeMs() {
			return 0L;
		}

		/**
		 * 取某个上报器的任务到达时间；为 null 或未知时返回 0，调用方按“当前时间”处理。
		 *
		 * @param progress 进度上报器，可为 null
		 * @return 到达时间（毫秒时间戳），未知时为 0
		 */
		static long arrivalTimeOf(ProgressReporter progress) {
			return progress == null ? 0L : progress.arrivalTimeMs();
		}
	}

	/**
	 * 排队状态快照提供方：把整个节点各本地服务队列的当前顺序交给连接器定期上报。
	 * <p>
	 * 服务器会核对已下发的任务是否仍在连接器上：连续两次上报都找不到的任务直接判定失败，
	 * 不必等到超时。实现方应返回“仍在排队、尚未开始执行”的请求 ID，并按节点计划执行顺序排列
	 * （不按模型类型分组）。
	 * </p>
	 */
	@FunctionalInterface
	public interface QueueSnapshotProvider {
		/**
		 * 取排队状态快照。
		 *
		 * @return 该节点排队中的请求 ID（按计划执行顺序）；永不为 null
		 */
		List<String> snapshotQueuedRequests();
	}

	/**
	 * 请求处理结果。
	 * <p>
	 * 默认带文件字节（{@link #data}）；也可以只带“对象存储 url + 文件 48 位 id”
	 * （{@link #urlBacked}），由服务器登记重定向、按 id 访问时直接跳转对象存储。
	 * </p>
	 */
	public static class Response {
		public final byte[] data;
		public final String format;
		/** 对象存储地址；只有 URL 模式非空。 */
		public final String url;
		/** 文件 id（48 位 Base64，可带扩展名）；只有 URL 模式非空。 */
		public final String fileId;
		/** 内容类型，可为空。 */
		public final String contentType;
		/** 文件大小，未知时为 -1。 */
		public final long size;
		/**
		 * 对象存储费（token）。
		 * <p>
		 * 只有客户端自行上传对象存储时才有值（按 {@code -DlocalModelStorageTokensPerMib}，默认
		 * 500 token/MiB 计算）；处理器直接给出 url+id、由外部服务上传的结果不带费用。
		 * </p>
		 */
		public final long storageTokens;
		/**
		 * true 表示结果由本地服务通过其它通道（例如 HTTP 回调）完成，本客户端不再回发响应。
		 * SVS 的 localemp.py 就是这种模式：它把音频直接 POST 回服务器，而不是回给本客户端。
		 */
		public final boolean external;

		public Response(byte[] data, String format) {
			this(data, format, null, null, null, -1L, 0L, false);
		}

		private Response(byte[] data, String format, String fileId, String url, String contentType, long size,
				long storageTokens, boolean external) {
			this.data = data;
			this.format = format;
			this.fileId = fileId;
			this.url = url;
			this.contentType = contentType;
			this.size = size;
			this.storageTokens = Math.max(0L, storageTokens);
			this.external = external;
		}

		/**
		 * 创建一个“对象存储 url + 文件 id”的响应：不向服务器传文件本身，也不带对象存储费。
		 *
		 * @param fileId      文件 id（48 位 Base64，可带扩展名）
		 * @param url         对象存储地址（http(s)，可被服务器 HEAD 访问）
		 * @param format      格式/扩展名，可为空
		 * @param contentType 内容类型，可为空
		 * @param size        文件大小，未知时为 -1
		 * @return URL 模式响应
		 */
		public static Response urlBacked(String fileId, String url, String format, String contentType, long size) {
			return urlBacked(fileId, url, format, contentType, size, 0L);
		}

		/**
		 * 创建一个“对象存储 url + 文件 id”的响应，并附带对象存储费。
		 *
		 * @param fileId        文件 id
		 * @param url           对象存储地址
		 * @param format        格式/扩展名，可为空
		 * @param contentType   内容类型，可为空
		 * @param size          文件大小，未知时为 -1
		 * @param storageTokens 对象存储费（token），0 表示不带
		 * @return URL 模式响应
		 */
		public static Response urlBacked(String fileId, String url, String format, String contentType, long size,
				long storageTokens) {
			return new Response(null, format, fileId, url, contentType, size, storageTokens, false);
		}

		/**
		 * 是否是“对象存储 url + 文件 id”的响应。
		 *
		 * @return url 与 fileId 都非空时返回 true
		 */
		public boolean isUrlBacked() {
			return url != null && !url.isEmpty() && fileId != null && !fileId.isEmpty();
		}

		/**
		 * 创建一个“由外部通道回传结果”的响应：不向服务器发送回复。
		 *
		 * @return 外部完成响应
		 */
		public static Response external() {
			return new Response(null, null, null, null, null, -1L, 0L, true);
		}
	}

	/** 传输工厂：替换实现即可切换协议。 */
	private final LocalModelTransportFactory transportFactory;
	/** 服务器地址（不含 {@code model_type}，重连时按当前能力集合重新拼接）。 */
	private final URI serverUri;
	/** 连接头等传输元数据。 */
	private final Map<String, String> headers;
	/** 断线后是否自动重连。 */
	private final boolean autoReconnect;
	/** 重连间隔（毫秒）。 */
	private final long reconnectIntervalMs;
	/** 进度心跳间隔（毫秒）。 */
	private final long progressIntervalMs = readProgressInterval();
	/** 排队状态上报间隔（毫秒）。 */
	private final long queueReportIntervalMs = readQueueReportInterval();
	/**
	 * 结果改用“对象存储 url + 文件 id”回传的大小阈值（字节）。
	 * <p>
	 * 超过该阈值且配置了结果对象存储时，连接器先把结果上传到对象存储，再回传 url+id，
	 * 不再把整份文件走 WebSocket。阈值本身不包含文件传输，所以只影响大文件。
	 * 配置见 {@link #readUrlResultThreshold()}，默认 128 KiB；负数表示关闭。
	 * </p>
	 */
	private final long urlResultThresholdBytes = readUrlResultThreshold();
	/**
	 * 对象存储费费率（token/MiB）：只在客户端自行上传对象存储时按文件大小计费。
	 * <p>
	 * 配置见 {@link #readStorageTokensPerMib()}，默认 500 token/MiB；0 表示不收费。
	 * </p>
	 */
	private final long storageTokensPerMib = readStorageTokensPerMib();
	/** 排队状态快照提供方；为 null 时只上报本类已知的“已接收未开始”任务。 */
	private volatile QueueSnapshotProvider queueSnapshotProvider;

	/** 模型类型 → 请求处理器。 */
	private final Map<ModelType, RequestHandler> handlers = new ConcurrentHashMap<>();
	/** 模型类型 → 本地服务健康检查（可选）。 */
	private final Map<ModelType, HealthCheck> healthChecks = new ConcurrentHashMap<>();
	/** 模型类型 → 连续健康检查失败次数。 */
	private final Map<ModelType, AtomicInteger> healthFailures = new ConcurrentHashMap<>();
	/** 当前连接声明的能力集合。 */
	private final Set<ModelType> modelTypes = ConcurrentHashMap.newKeySet();
	/**
	 * 本连接器声明的协议能力标记。
	 * <p>
	 * 与模型类型分开：模型类型说明“能跑什么模型”，能力标记说明“支持协议的哪些可选部分”。
	 * 本客户端实现分块收发，因此始终声明 {@link LocalModelProtocol#FLAG_CHUNKED}：
	 * 服务器据此把过大的请求按分块下发，也可以放心把图片等多媒体内容直接放进报文。
	 * </p>
	 */
	private final Set<String> flags = ConcurrentHashMap.newKeySet();

	/**
	 * 被管理页显式禁用的服务类型。
	 * <p>
	 * 与“本地服务暂时不可用”区分：这里代表运维在管理页上的明确选择，禁用后：
	 * 不向服务器声明该能力、健康检查不会把它重新加回、收到的残留请求直接拒绝并记录。
	 * </p>
	 */
	private final Set<ModelType> adminDisabled = ConcurrentHashMap.newKeySet();

	/** 调用记录监听器；未启用记录时为 null。 */
	private volatile InvocationListener invocationListener;

	/** 各服务当前正在执行的请求数（用于管理页展示“执行中”）。 */
	private final Map<ModelType, AtomicInteger> activeByType = new ConcurrentHashMap<>();

	/** 当前网络传输；重连时会被替换。 */
	private volatile LocalModelTransport transport;
	/** 是否已连接。 */
	private volatile boolean opened = false;
	/** 是否已被显式关闭。 */
	private volatile boolean closed = false;

	/** 保证重连任务只排一次。 */
	private final AtomicBoolean reconnectScheduled = new AtomicBoolean(false);
	/** 本次掉线是否已经提示过：断线期间的重连循环里只提示一次，避免每秒刷屏。 */
	private final AtomicBoolean outageLogged = new AtomicBoolean(false);
	/** 是否成功连上过：用于区分首次连接与重连。 */
	private volatile boolean everConnected = false;
	/** 上次打印掉线提示的时间：频繁抖动时把多条掉线合并成一条。 */
	private volatile long lastOutageLogAt = 0L;
	/** 是否已经启动过健康检查（重连后不重复启动）。 */
	private final AtomicBoolean healthMonitorStarted = new AtomicBoolean(false);
	/** 正在处理中的请求数：本地服务忙时跳过本轮检查，避免长任务被误判成掉线。 */
	private final AtomicInteger activeRequests = new AtomicInteger();

	private final ScheduledExecutorService reconnectTimer = daemonScheduler("local-model-client-reconnect");
	private final ScheduledExecutorService healthCheckTimer = daemonScheduler("local-model-client-health");
	private final ScheduledExecutorService progressTimer = daemonScheduler("local-model-client-progress");
	/** 请求处理线程池。
	 * <p>
	 * 处理器可能阻塞几分钟（SD 生图、视频合成），必须在线程池里跑：占住 WebSocket 读线程会让
	 * 连接无法应答 ping/pong，被 Java-WebSocket 的掉线检测以 1006 断开。
	 * </p>
	 */
	private final ExecutorService handlerExecutor = Executors.newCachedThreadPool(r -> {
		Thread t = new Thread(r, "local-model-client-handler");
		t.setDaemon(true);
		return t;
	});

	/**
	 * 客户端标识：同一进程内稳定，随连接握手带给服务器。
	 * <p>
	 * 服务器用它认出“重连后的还是同一个客户端”，从而接受断线期间暂存、重连后补发的结果。
	 * </p>
	 */
	private final String clientId = UUID.randomUUID().toString();
	/** 等待重连后补发的结果/错误报文；本对象只对应一个接收地址，所以缓冲区天然按地址隔离。 */
	private final Deque<PendingResult> outbox = new ArrayDeque<>();
	/** 保护 {@link #outbox} 与 {@link #outboxBytes}。 */
	private final Object outboxLock = new Object();
	/** 缓冲区当前占用字节数。 */
	private final AtomicLong outboxBytes = new AtomicLong();
	/** 正在接收的请求分块：reqid → 组装器。 */
	private final Map<String, FileChunkAssembler> pendingRequests = new ConcurrentHashMap<>();
	/**
	 * 正在执行/排队中的任务：reqid → 任务状态。
	 * <p>
	 * 服务器发来 {@code cancel} 报文时按 reqid 找到任务，按“是否已经开始消费本地模型”
	 * 决定返还比例（排队阶段固定为 1），已执行的任务再交给处理器的
	 * {@link RequestHandler#cancel(CancelRequest)} 判断能不能停。
	 * </p>
	 */
	private final Map<String, ActiveTask> activeTasks = new ConcurrentHashMap<>();
	/** 请求分块超时清理只启动一次。 */
	private final AtomicBoolean requestCleanupStarted = new AtomicBoolean(false);

	private static ScheduledExecutorService daemonScheduler(String name) {
		return Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, name);
			t.setDaemon(true);
			return t;
		});
	}

	/**
	 * 使用默认 WebSocket 传输。
	 *
	 * @param serverUri           部署通道地址
	 * @param httpHeaders         连接元数据（HTTP 头），可为 null
	 * @param autoReconnect       是否自动重连
	 * @param reconnectIntervalMs 重连间隔
	 */
	public LocalModelClient(URI serverUri, Map<String, String> httpHeaders, boolean autoReconnect,
			long reconnectIntervalMs) {
		this(WebSocketTransportFactory.INSTANCE, serverUri, httpHeaders, autoReconnect, reconnectIntervalMs);
	}

	/**
	 * 使用指定传输实现。
	 *
	 * @param transportFactory    传输工厂
	 * @param serverUri           部署通道地址
	 * @param headers             连接元数据，可为 null
	 * @param autoReconnect       是否自动重连
	 * @param reconnectIntervalMs 重连间隔
	 */
	public LocalModelClient(LocalModelTransportFactory transportFactory, URI serverUri,
			Map<String, String> headers, boolean autoReconnect, long reconnectIntervalMs) {
		if (transportFactory == null) {
			throw new IllegalArgumentException("transportFactory 不能为空");
		}
		this.transportFactory = transportFactory;
		this.serverUri = serverUri;
		this.headers = headers == null ? Collections.emptyMap() : headers;
		this.autoReconnect = autoReconnect;
		this.reconnectIntervalMs = reconnectIntervalMs;
		// 本客户端实现分块收发：始终声明分块/大报文能力（flags=chunked）
		this.flags.add(LocalModelProtocol.FLAG_CHUNKED);
		// 本客户端支持取消：服务器因此才会下发 cancel 报文（未声明的连接不会被要求取消）
		this.flags.add(LocalModelProtocol.FLAG_CANCEL);
		// 附件按需从同一条 WebSocket 连接拉取（LMA1 分块），不走额外 HTTP 端口
		this.attachmentFetcher = this::fetchAttachment;
		// 定期把排队状态（当前队列顺序 + 执行中任务）上报服务器：服务器据此核对已下发但
		// 在客户端队列里连续两次都找不到的任务，直接判定失败，不必等到超时。
		progressTimer.scheduleWithFixedDelay(this::reportQueueState, queueReportIntervalMs,
				queueReportIntervalMs, TimeUnit.MILLISECONDS);
	}

	/** 拉取附件的实现。 */
	private final AttachmentFetcher attachmentFetcher;

	/**
	 * 部署侧磁盘缓存：成功的生成结果按内容键落盘；拉取输入附件前先查缓存。
	 * <p>
	 * 由 {@link com.khjxiaogu.aiwuxia.LocalModelConnectionService} 统一创建并注入，
	 * 同一进程内的多条部署通道共用一份；null 表示不启用缓存。
	 * </p>
	 */
	private volatile LocalModelFileCache fileCache;

	/**
	 * 注入磁盘缓存。
	 *
	 * @param cache 缓存，null 表示不启用
	 * @return 本对象，便于链式调用
	 */
	public LocalModelClient setFileCache(LocalModelFileCache cache) {
		this.fileCache = cache;
		return this;
	}

	/** 当前使用的磁盘缓存，未启用时返回 null。 */
	public LocalModelFileCache getFileCache() {
		return fileCache;
	}

	/**
	 * 结果对象存储：结果超过阈值时上传到这里，只回传 url 与文件 id。
	 * <p>
	 * 由 {@link com.khjxiaogu.aiwuxia.LocalModelConnectionService} 按配置注入；null 表示不启用，
	 * 所有结果仍按字节回传。
	 * </p>
	 */
	private volatile ObjectStorageProvider resultStorage;

	/** 读取进度心跳间隔，非法值回退到默认值。 */
	private static long readProgressInterval() {
		String raw = System.getProperty("localModelProgressIntervalMs", "").trim();
		if (raw.isEmpty()) {
			return DEFAULT_PROGRESS_INTERVAL_MS;
		}
		try {
			long value = Long.parseLong(raw);
			return value >= 1000L ? value : DEFAULT_PROGRESS_INTERVAL_MS;
		} catch (NumberFormatException ex) {
			return DEFAULT_PROGRESS_INTERVAL_MS;
		}
	}

	/** 读取排队状态上报间隔，非法值回退到默认值。 */
	private static long readQueueReportInterval() {
		String raw = System.getProperty("localModelQueueReportMs", "").trim();
		if (raw.isEmpty()) {
			return DEFAULT_QUEUE_REPORT_INTERVAL_MS;
		}
		try {
			long value = Long.parseLong(raw);
			return value >= 1000L ? value : DEFAULT_QUEUE_REPORT_INTERVAL_MS;
		} catch (NumberFormatException ex) {
			return DEFAULT_QUEUE_REPORT_INTERVAL_MS;
		}
	}

	/**
	 * 读取“结果改用对象存储 url+id 回传”的大小阈值。
	 * <p>
	 * 配置：{@code -DlocalModelUrlResultKib}（KiB），默认 {@value #DEFAULT_URL_RESULT_KIB} KiB；
	 * 0 或负数表示关闭（结果始终按字节回传）。没有配置结果对象存储时该阈值不生效。
	 * </p>
	 *
	 * @return 阈值字节数；关闭时返回 -1
	 */
	private static long readUrlResultThreshold() {
		String raw = System.getProperty("localModelUrlResultKib", "").trim();
		long kib = DEFAULT_URL_RESULT_KIB;
		if (!raw.isEmpty()) {
			try {
				kib = Long.parseLong(raw);
			} catch (NumberFormatException ex) {
				kib = DEFAULT_URL_RESULT_KIB;
			}
		}
		return kib <= 0L ? -1L : kib * 1024L;
	}

	/**
	 * 读取对象存储费费率（token/MiB）。
	 * <p>
	 * 配置：{@code -DlocalModelStorageTokensPerMib}，默认
	 * {@value com.khjxiaogu.aiwuxia.objectstorage.ObjectStorageFeeUsage#DEFAULT_TOKENS_PER_MIB}；
	 * 0 或负数表示不收费（仍然可以走 url/id 回传，只是不带费用）。
	 * </p>
	 *
	 * @return 每 MiB 的 token 数；不收费时返回 0
	 */
	private static long readStorageTokensPerMib() {
		String raw = System.getProperty("localModelStorageTokensPerMib", "").trim();
		long rate = ObjectStorageFeeUsage.DEFAULT_TOKENS_PER_MIB;
		if (!raw.isEmpty()) {
			try {
				rate = Long.parseLong(raw);
			} catch (NumberFormatException ex) {
				rate = ObjectStorageFeeUsage.DEFAULT_TOKENS_PER_MIB;
			}
		}
		return Math.max(0L, rate);
	}

	/**
	 * 注入结果对象存储：结果超过 {@code localModelUrlResultKib} 阈值时上传到这里，
	 * 只回传 url 与文件 id。
	 *
	 * @param storage 对象存储，null 表示不上传（结果始终按字节回传）
	 * @return 本对象，便于链式调用
	 */
	public LocalModelClient setResultStorage(ObjectStorageProvider storage) {
		this.resultStorage = storage;
		return this;
	}

	/**
	 * 注入排队状态快照提供方。
	 *
	 * @param provider 快照提供方，null 表示只上报本类已知的排队任务
	 * @return 本对象，便于链式调用
	 */
	public LocalModelClient setQueueSnapshotProvider(QueueSnapshotProvider provider) {
		this.queueSnapshotProvider = provider;
		return this;
	}

	// ==================== 能力集合 / 处理器 ====================

	/**
	 * 注册一个模型类型的请求处理器（不带健康检查）。
	 *
	 * @param type    模型类型
	 * @param handler 处理器
	 * @return 本管理器
	 */
	public LocalModelClient register(ModelType type, RequestHandler handler) {
		return register(type, handler, null);
	}

	/**
	 * 注册一个模型类型的请求处理器与健康检查。
	 * <p>
	 * 注册即把该类型加入当前能力集合。健康检查连续失败达到阈值时只把该类型从能力集合移除
	 * （发送 {@code capabilities} 报文），连接与其它模型不受影响；恢复后自动重新加入。
	 * </p>
	 *
	 * @param type        模型类型
	 * @param handler     处理器
	 * @param healthCheck 健康检查，可为 null
	 * @return 本管理器
	 */
	public LocalModelClient register(ModelType type, RequestHandler handler, HealthCheck healthCheck) {
		if (type == null || handler == null) {
			return this;
		}
		handlers.put(type, handler);
		if (healthCheck != null) {
			healthChecks.put(type, healthCheck);
			healthFailures.put(type, new AtomicInteger());
		}
		// 已被管理页禁用时不声明能力：注册只影响“能不能处理”，最终能力集合由开关决定
		if (!adminDisabled.contains(type)) {
			modelTypes.add(type);
		}
		return this;
	}

	/**
	 * 注入调用记录监听器。
	 *
	 * @param listener 监听器，null 表示不记录
	 * @return 本对象，便于链式调用
	 */
	public LocalModelClient setInvocationListener(InvocationListener listener) {
		this.invocationListener = listener;
		return this;
	}

	/**
	 * 运行期在管理页启用或禁用一个服务。
	 * <p>
	 * 禁用会立即把该类型移出能力集合（发送 {@code capabilities} 报文），并让健康检查不再把它加回；
	 * 启用则重新加入能力集合。无论是否已连接都生效，重连时新的能力集会写进 {@code model_type} 参数。
	 * </p>
	 *
	 * @param type    服务类型
	 * @param enabled true 启用，false 禁用
	 */
	public void setAdminEnabled(ModelType type, boolean enabled) {
		if (type == null) {
			return;
		}
		boolean changed = enabled ? adminDisabled.remove(type) : adminDisabled.add(type);
		if (!changed) {
			return;
		}
		if (!enabled) {
			boolean removed = modelTypes.remove(type);
			System.out.println("[LocalModelClient] 管理页禁用服务：" + type
					+ (removed ? "，已从能力集合移除" : "（本地服务本来就没有声明该能力）")
					+ "，当前能力集合=" + getModelTypeNames());
			sendCapabilitiesIfOpen();
			return;
		}
		if (!handlers.containsKey(type)) {
			System.out.println("[LocalModelClient] 管理页启用服务：" + type + "（尚无处理器，注册后生效）");
			return;
		}
		// 健康检查仍以本地服务真实状态为准：本机服务不可用时，下一轮检查会再次移出
		boolean added = modelTypes.add(type);
		System.out.println("[LocalModelClient] 管理页启用服务：" + type
				+ (added ? "，已加入能力集合" : "（能力集合里已存在）") + "，当前能力集合=" + getModelTypeNames());
		sendCapabilitiesIfOpen();
	}

	/**
	 * 该服务是否被管理页显式启用（默认启用）。
	 *
	 * @param type 服务类型
	 * @return 未被管理页禁用时返回 true
	 */
	public boolean isAdminEnabled(ModelType type) {
		return type != null && !adminDisabled.contains(type);
	}

	/**
	 * 某个服务当前正在执行的请求数。
	 *
	 * @param type 服务类型
	 * @return 执行中的请求数
	 */
	public int getActiveCount(ModelType type) {
		if (type == null) {
			return 0;
		}
		AtomicInteger counter = activeByType.get(type);
		return counter == null ? 0 : counter.get();
	}

	/** 当前能力集合（只读快照，保持注册顺序）。 */
	public Set<ModelType> getModelTypes() {
		return Collections.unmodifiableSet(new LinkedHashSet<>(modelTypes));
	}

	/** 当前能力集合的字符串形式（小写），用于日志与报文。 */
	public List<String> getModelTypeNames() {
		List<String> names = new ArrayList<>();
		for (ModelType type : new LinkedHashSet<>(modelTypes)) {
			names.add(type.name().toLowerCase());
		}
		return names;
	}

	/**
	 * 改变当前连接的能力集合。
	 * <p>
	 * 已连接时会立即发送能力集合报文，服务器据此更新该连接在各模型类型连接池里的登记；
	 * 重连时新的能力集合会写进 {@code model_type} 参数，因此不需要主动断开重连。
	 * </p>
	 * <p>
	 * 注意：带健康检查的类型在本地服务可用时会被健康检查重新加回能力集合（本地服务的真实状态
	 * 是最终依据），因此暂时停用带检查的类型需要先停掉对应的本地服务，或使用
	 * {@link #setTypeEnabled(ModelType, boolean)} 只调整单个类型。
	 * </p>
	 *
	 * @param types 新的能力集合；只有已注册处理器的类型会被保留
	 */
	public void setModelTypes(Collection<ModelType> types) {
		Set<ModelType> updated = new LinkedHashSet<>();
		if (types != null) {
			for (ModelType type : types) {
				if (type != null && handlers.containsKey(type) && !adminDisabled.contains(type)) {
					updated.add(type);
				}
			}
		}
		modelTypes.clear();
		modelTypes.addAll(updated);
		System.out.println("[LocalModelClient] 能力集合更新：" + getModelTypeNames() + " flags=" + getFlags());
		sendCapabilitiesIfOpen();
	}

	/** 已连接时发送一次能力集合报文（模型类型 + 协议能力标记）。 */
	private void sendCapabilitiesIfOpen() {
		LocalModelTransport current = transport;
		if (current == null || !current.isOpen()) {
			return;
		}
		current.send(LocalModelProtocol.capabilities(getModelTypeNames(), getFlags()).toString());
	}

	/** 当前声明的协议能力标记（只读）。 */
	public Set<String> getFlags() {
		return Collections.unmodifiableSet(new LinkedHashSet<>(flags));
	}

	/**
	 * 运行期启用或停用某个已注册的模型类型。
	 * <p>
	 * 与 {@link #setModelTypes(Collection)} 不同，本方法只动一个类型，其它类型（包括被健康检查
	 * 暂时移除的类型）保持原状，因此适合“能力可随时出现/消失”的模型：例如 audio 由本机 TTS
	 * 客户端主动接入提供时，客户端一连上来就补报 {@code audio}，断开后由健康检查再移除。
	 * 已连接时会立即发送能力集合报文；重连时新的集合会写进 {@code model_type} 参数。
	 * </p>
	 *
	 * @param type    模型类型；未注册处理器时忽略
	 * @param enabled true 加入能力集合，false 移出
	 */
	public void setTypeEnabled(ModelType type, boolean enabled) {
		if (type == null || !handlers.containsKey(type)) {
			return;
		}
		// 管理页禁用是更高优先级的选择：内部逻辑（例如 audio 的初始判断）不能把它重新打开
		if (enabled && adminDisabled.contains(type)) {
			return;
		}
		boolean changed = enabled ? modelTypes.add(type) : modelTypes.remove(type);
		if (!changed) {
			return;
		}
		System.out.println("[LocalModelClient] 能力集合更新：" + getModelTypeNames() + " flags=" + getFlags()
				+ (enabled ? "（补报 " : "（移除 ") + type.name().toLowerCase() + "）");
		sendCapabilitiesIfOpen();
	}

	/** 某个已注册的模型类型当前是否在能力集合里。 */
	public boolean isTypeEnabled(ModelType type) {
		return type != null && modelTypes.contains(type);
	}

	/**
	 * 追加一个协议能力标记。
	 * <p>
	 * 已连接时会立即发送一次能力集合报文，服务器据此更新该连接的能力；重连时标记会写进
	 * 握手 URL 的 {@code flags} 参数。例如 {@link LocalModelProtocol#FLAG_CHUNKED} 表示
	 * 支持分块/大报文，服务器因此可以直接把多媒体内容放进报文而不是只给链接。
	 * </p>
	 *
	 * @param flag 能力标记，null 或空串忽略
	 */
	public void addFlag(String flag) {
		if (flag == null || flag.trim().isEmpty()) {
			return;
		}
		flags.add(flag.trim().toLowerCase(java.util.Locale.ROOT));
		sendCapabilitiesIfOpen();
	}

	// ==================== 连接生命周期 ====================

	/**
	 * 阻塞建立连接。
	 *
	 * @return 是否连接成功
	 * @throws InterruptedException 建连过程被中断
	 */
	public boolean connectBlocking() throws InterruptedException {
		if (closed) {
			return false;
		}
		boolean connected = createAndConnect();
		opened = connected;
		if (!connected && reportOutage()) {
			// onError 可能已经提示过同一次失败；这里保证一次连接失败只输出一条
			System.err.println("[LocalModelClient] 连接失败：" + serverUri + " types=" + getModelTypeNames()
					+ (autoReconnect ? "，稍后自动重连（本次掉线只提示这一条）" : ""));
		}
		return connected;
	}

	/** 按当前能力集合创建传输并连接。 */
	private boolean createAndConnect() throws InterruptedException {
		// client_id 让服务器把重连后的连接认成同一个客户端，断线期间暂存的结果才能在重连后补交
		String base = addQueryParam(serverUri.toString(), "client_id", clientId);
		// 声明协议能力标记：chunked 表示支持分块/大报文，服务器因此可以把过大的模型请求
		// 按分块下发，也可以把图片等多媒体内容直接放进报文。没有声明该标记的客户端
		// 仍然只按文本帧接收，也只会收到链接。
		Set<String> declaredFlags = getFlags();
		if (!declaredFlags.isEmpty()) {
			base = addQueryParam(base, "flags", String.join(",", declaredFlags));
		}
		LocalModelTransport created = transportFactory.create(
				addModelType(base, new LinkedHashSet<>(modelTypes)), headers);
		created.setListener(new LocalModelTransport.Listener() {
			@Override
			public void onOpen() {
				opened = true;
				// 掉线后恢复：只在这里提示一次；重连过程中的反复失败不逐次输出
				if (outageLogged.getAndSet(false)) {
					System.out.println("[LocalModelClient] 连接已恢复：" + created.getUri() + " types="
							+ getModelTypeNames());
				} else if (!everConnected) {
					System.out.println("[LocalModelClient] connected to " + created.getUri() + " types="
							+ getModelTypeNames());
				} else if (DEBUG) {
					System.out.println("[LocalModelClient] 已重新连接：" + created.getUri() + " types="
							+ getModelTypeNames());
				}
				everConnected = true;
				startHealthMonitor();
				// 断线期间暂存的结果在这里补发（只发给本客户端对应的接收地址）
				flushOutbox();
			}

			@Override
			public void onMessage(String message) {
				dispatch(message);
			}

			@Override
			public void onBinary(byte[] message) {
				// 服务器回传附件（LMA1）或把过大的模型请求分块下发（LMR1）
				if (!receiveAttachmentChunk(message)) {
					receiveRequestChunk(message);
				}
			}

			@Override
			public void onClose(int code, String reason, boolean remote) {
				opened = false;
				if (closed) {
					// 主动关闭：已经由 closeService() 提示过，不再重复
				} else if (reportOutage()) {
					System.err.println("[LocalModelClient] 连接断开：code=" + code + " reason=" + reason
							+ (remote ? "（远端关闭）" : "（本地关闭）")
							+ (autoReconnect ? "，将自动重连（本次掉线只提示这一条）" : "，不会自动重连") + "："
							+ serverUri);
				} else if (DEBUG) {
					System.err.println("[LocalModelClient] 连接再次断开：code=" + code + " reason=" + reason);
				}
				scheduleReconnect();
			}

			@Override
			public void onError(Throwable error) {
				opened = false;
				if (closed) {
					// 主动关闭：忽略随之而来的异常
				} else if (reportOutage()) {
					System.err.println("[LocalModelClient] 连接异常：" + error
							+ (autoReconnect ? "，将自动重连（本次掉线只提示这一条）" : "") + "：" + serverUri);
				} else if (DEBUG) {
					System.err.println("[LocalModelClient] 连接再次异常：" + error);
				}
				scheduleReconnect();
			}
		});
		transport = created;
		boolean connected = created.connectBlocking();
		if (connected) {
			opened = true;
			startHealthMonitor();
		}
		return connected;
	}

	/** 当前是否已连接。 */
	public boolean isOpen() {
		LocalModelTransport current = transport;
		return opened && current != null && current.isOpen();
	}

	/** 连接地址（不含能力集合参数）。 */
	public URI getUri() {
		return serverUri;
	}

	/**
	 * 客户端标识：同一进程内稳定，重连后保持不变，用于在管理页区分不同的部署通道。
	 *
	 * @return 客户端标识
	 */
	public String getClientId() {
		return clientId;
	}

	/**
	 * 安排一次重连。
	 * <p>
	 * 使用去重标志保证同一时刻只有一个重连任务；重连失败会在任务内再次安排，
	 * 直到连接成功或客户端被显式关闭。
	 * </p>
	 */
	private void scheduleReconnect() {
		if (!autoReconnect || closed || opened) {
			return;
		}
		if (!reconnectScheduled.compareAndSet(false, true)) {
			return;
		}
		reconnectTimer.schedule(() -> {
			reconnectScheduled.set(false);
			if (closed || opened) {
				return;
			}
			if (DEBUG) {
				System.out.println("[LocalModelClient] 尝试重连：" + serverUri + " types=" + getModelTypeNames());
			}
			try {
				boolean connected = createAndConnect();
				opened = connected;
				if (!connected) {
					// 掉线提示已经在断开时打过一次，重连周期性失败不再重复输出
					if (DEBUG) {
						System.err.println("[LocalModelClient] 重连失败，" + reconnectIntervalMs + "ms 后重试："
								+ serverUri);
					}
					scheduleReconnect();
				}
			} catch (Throwable t) {
				if (DEBUG) {
					System.err.println("[LocalModelClient] 重连异常：" + t + "：" + serverUri);
				}
				scheduleReconnect();
			}
		}, reconnectIntervalMs, TimeUnit.MILLISECONDS);
	}

	/**
	 * 判断本次掉线是否值得打印提示。
	 * <p>
	 * 同一次掉线只提示一次：断线期间每次重连失败都会走到这里，必须靠
	 * {@link #outageLogged} 一直保持“已提示”到下次 {@code onOpen}，否则按时间重新放行会变成
	 * 每分钟一条（服务端一直没起来时尤其明显）。
	 * </p>
	 * <p>
	 * 时间间隔只用于合并抖动：连接恢复后 {@value #OUTAGE_LOG_INTERVAL_MS} 毫秒内又断开，
	 * 说明是同一段不稳定状态，并到上一条提示里；直到真正稳定连接过一次才重新允许提示。
	 * </p>
	 *
	 * @return true 表示应该打印这一条掉线提示
	 */
	private boolean reportOutage() {
		if (!outageLogged.compareAndSet(false, true)) {
			return false;
		}
		long now = System.currentTimeMillis();
		if (now - lastOutageLogAt < OUTAGE_LOG_INTERVAL_MS) {
			return false;
		}
		lastOutageLogAt = now;
		return true;
	}

	/**
	 * 关闭连接，停止自动重连与健康检查；重复调用无副作用。
	 */
	public void closeService() {
		synchronized (this) {
			if (closed) {
				return;
			}
			closed = true;
		}
		System.err.println("[LocalModelClient] closed");
		reconnectTimer.shutdownNow();
		healthCheckTimer.shutdownNow();
		progressTimer.shutdownNow();
		handlerExecutor.shutdownNow();
		clearOutbox();
		pendingRequests.clear();
		activeTasks.clear();
		LocalModelTransport current = transport;
		if (current != null) {
			try {
				current.close();
			} catch (Throwable ignored) {
				// 关闭失败无需处理
			}
		}
	}

	// ==================== 健康检查（按模型类型） ====================

	/** 连接建立后启动健康检查；只检查注册了检查的类型。 */
	private void startHealthMonitor() {
		if (healthChecks.isEmpty() || closed) {
			return;
		}
		if (!healthMonitorStarted.compareAndSet(false, true)) {
			return;
		}
		System.out.println("[LocalModelClient] 本地服务健康检查已启动：连上后 " + FIRST_HEALTH_CHECK_DELAY_MS
				+ "ms 起每 " + DEFAULT_HEALTH_CHECK_INTERVAL_MS + "ms 检查一次，连续失败 "
				+ DEFAULT_HEALTH_CHECK_FAILURE_THRESHOLD + " 次把该类型移出能力集合");
		healthCheckTimer.scheduleWithFixedDelay(this::runHealthCheck, FIRST_HEALTH_CHECK_DELAY_MS,
				DEFAULT_HEALTH_CHECK_INTERVAL_MS, TimeUnit.MILLISECONDS);
	}

	/** 执行一轮健康检查：按模型类型分别计数，不影响连接本身。 */
	private void runHealthCheck() {
		if (closed) {
			return;
		}
		// 本地服务正在处理或排队任务时跳过本轮，避免把排队中的长任务当成掉线
		if (activeRequests.get() > 0 || !activeTasks.isEmpty()) {
			return;
		}
		for (Map.Entry<ModelType, HealthCheck> entry : healthChecks.entrySet()) {
			ModelType type = entry.getKey();
			// 管理页显式禁用时不探测、也不自动补报，避免用户的选择被健康检查覆盖
			if (adminDisabled.contains(type)) {
				continue;
			}
			boolean healthy;
			String failureReason = null;
			try {
				healthy = entry.getValue().isHealthy();
			} catch (Throwable t) {
				healthy = false;
				failureReason = t.toString();
			}
			AtomicInteger failures = healthFailures.computeIfAbsent(type, k -> new AtomicInteger());
			if (healthy) {
				failures.set(0);
				// 健康检查对“已注册的类型”拥有最终发言权：本地服务可用就把类型补进能力集合，
				// 即使它一开始因为“本机服务还没起来”而没有向服务器声明（例如本机 TTS 稍后才接入）
				if (!modelTypes.contains(type)) {
					modelTypes.add(type);
					System.out.println("[LocalModelClient] " + type + " 本地服务可用，已加入能力集合："
							+ getModelTypeNames());
					sendCapabilitiesIfOpen();
				}
				continue;
			}
			int count = failures.incrementAndGet();
			// 只在第一次失败时提示：之后每 30 秒一轮的重复失败不再刷屏，达到阈值再报一次“已移出”
			if (count == 1) {
				System.err.println("[LocalModelClient] " + type + " 健康检查失败，连续 "
						+ DEFAULT_HEALTH_CHECK_FAILURE_THRESHOLD + " 次后移出能力集合"
						+ (failureReason != null ? "：" + failureReason : ""));
			} else if (DEBUG) {
				System.err.println("[LocalModelClient] " + type + " 健康检查仍失败（" + count + "/"
						+ DEFAULT_HEALTH_CHECK_FAILURE_THRESHOLD + "）"
						+ (failureReason != null ? "：" + failureReason : ""));
			}
			if (count >= DEFAULT_HEALTH_CHECK_FAILURE_THRESHOLD && modelTypes.remove(type)) {
				System.err.println("[LocalModelClient] " + type + " 本地服务不可用，已从能力集合移除："
						+ getModelTypeNames());
				sendCapabilitiesIfOpen();
			}
		}
	}

	// ==================== 请求分块接收 ====================

	/**
	 * 接收服务器分块下发的模型请求。
	 * <p>
	 * 服务器在客户端声明 {@code flags=chunked} 后，会把超过阈值的请求拆成若干
	 * {@code LMR1} 二进制帧（结构与结果分块完全相同）；这里按 reqid 组装，收齐后转成 JSON
	 * 交给 {@link #dispatch(String)}，与普通文本请求走同一条处理流程。
	 * </p>
	 *
	 * @param frame 二进制帧
	 */
	private void receiveRequestChunk(byte[] frame) {
		FileChunk chunk = LocalModelProtocol.parseRequestChunk(frame);
		if (chunk == null) {
			System.err.println("[LocalModelClient] 丢弃无法解析的请求分块（"
					+ (frame == null ? 0 : frame.length) + " 字节）");
			return;
		}
		FileChunkAssembler assembler = pendingRequests.get(chunk.reqid);
		if (assembler == null) {
			if (pendingRequests.size() >= MAX_PENDING_REQUESTS) {
				System.err.println("[LocalModelClient] 同时接收的分块请求过多，丢弃：reqid=" + chunk.reqid
						+ "（上限 " + MAX_PENDING_REQUESTS + "）");
				return;
			}
			try {
				assembler = FileChunkAssembler.start(chunk,
						System.currentTimeMillis() + REQUEST_ASSEMBLY_TIMEOUT_MS);
			} catch (IllegalArgumentException ex) {
				System.err.println("[LocalModelClient] 请求分块非法：reqid=" + chunk.reqid + " 错误=" + ex.getMessage());
				return;
			}
			pendingRequests.put(chunk.reqid, assembler);
			startRequestCleanup();
			System.out.println("[LocalModelClient] 开始接收分块请求：reqid=" + chunk.reqid + " 分块="
					+ chunk.total + " 首块=" + chunk.content.length + "B 来源=" + serverUri);
		} else {
			try {
				assembler.accept(chunk);
				assembler.touch(System.currentTimeMillis() + REQUEST_ASSEMBLY_TIMEOUT_MS);
			} catch (IllegalArgumentException ex) {
				pendingRequests.remove(chunk.reqid);
				System.err.println("[LocalModelClient] 请求分块不匹配，已丢弃：reqid=" + chunk.reqid + " 错误="
						+ ex.getMessage());
				return;
			}
		}
		if (!assembler.isComplete()) {
			return;
		}
		pendingRequests.remove(chunk.reqid);
		byte[] data;
		try {
			data = assembler.assemble();
		} catch (IllegalStateException ex) {
			System.err.println("[LocalModelClient] 请求分块拼接失败：reqid=" + chunk.reqid + " 错误=" + ex.getMessage());
			return;
		}
		System.out.println("[LocalModelClient] 分块请求接收完成：reqid=" + chunk.reqid + " 大小=" + data.length
				+ "B 来源=" + serverUri);
		dispatch(new String(data, StandardCharsets.UTF_8));
	}

	// ==================== 附件按需拉取 ====================

	/** 附件拉取等待上限：60 秒。 */
	private static final long ATTACHMENT_TIMEOUT_MS = 60_000L;
	/** URL 直下的大小上限（MB）：默认 256；可用 {@code -DlocalModelUrlMaxMb} 覆盖。 */
	private static final long URL_MAX_BYTES = resolveUrlMaxBytes();

	/** 读取 URL 直下大小上限：{@code -DlocalModelUrlMaxMb}，未配置时回退旧参数。 */
	private static long resolveUrlMaxBytes() {
		String raw = System.getProperty("localModelUrlMaxMb", "").trim();
		if (raw.isEmpty()) {
			raw = System.getProperty("toolUrlAttachmentMaxMb", "").trim();
		}
		long mb = 256L;
		if (!raw.isEmpty()) {
			try {
				mb = Long.parseLong(raw);
			} catch (NumberFormatException ignored) {
				// 配置非法时使用默认值
			}
		}
		return mb <= 0 ? 0 : mb * 1024L * 1024L;
	}

	/** 等待中的附件拉取，key = reqid + "|" + 附件 id。 */
	private final Map<String, CompletableFuture<byte[]>> pendingAttachments = new ConcurrentHashMap<>();
	/** 附件分块组装，key 同上。 */
	private final Map<String, FileChunkAssembler> attachmentAssemblers = new ConcurrentHashMap<>();

	/**
	 * 按需获取附件字节。
	 * <p>
	 * 获取顺序（每一步命中都直接返回，不再向服务端发 {@code attachment.get}）：
	 * </p>
	 * <ol>
	 *   <li>附件自带内容键 / 从项目 URL 能解析出对象 id 时，查本地内容缓存；</li>
	 *   <li>同一个 URL 之前下载过，查 URL 索引指向的缓存；</li>
	 *   <li>附件带 URL 时直接下载（服务端不预先下载转存），下载成功后写入内容缓存并记录 URL 映射；</li>
	 *   <li>以上都没有或 URL 下载失败时，才向服务端发 {@code attachment.get} 拉取字节。</li>
	 * </ol>
	 * <p>
	 * 这样外部 URL 由部署侧自己下载，项目自身的对象存储链接先按内容键查本地缓存，
	 * 已有同一份文件时不再下载。
	 * </p>
	 *
	 * @param reqid 请求 ID
	 * @param ref   附件引用
	 * @return 附件字节
	 * @throws IOException 拉取失败或超时
	 */
	private byte[] fetchAttachment(String reqid, AttachmentRef ref) throws IOException {
		if (ref == null || ref.id == null || ref.id.isEmpty()) {
			throw new IOException(LocalModelProtocol.attachmentErrorMessage("缺少附件引用"));
		}
		LocalModelFileCache cache = fileCache;
		String url = RemoteUrl.isHttp(ref.url) ? ref.url.trim() : null;
		String contentKey = ContentHash.normalize(ref.key);
		if (contentKey == null && url != null) {
			contentKey = ContentHash.normalize(RemoteUrl.objectIdOf(url));
		}
		// 1. 内容键直接命中：项目对象存储链接也能从 URL 里解析出内容键
		if (cache != null && contentKey != null) {
			byte[] cached = cache.get(contentKey);
			if (cached != null) {
				System.out.println("[LocalModelCache] 命中本地缓存：reqid=" + reqid + " key="
						+ shortKey(contentKey) + " 大小=" + cached.length + "B，跳过附件拉取");
				return cached;
			}
			System.out.println("[LocalModelCache] 未命中本地缓存：reqid=" + reqid + " key="
					+ shortKey(contentKey) + (url == null ? "，向服务端拉取（id=" + ref.id + "）"
							: "，尝试直接下载 URL"));
		}
		// 2. 同一个 URL 之前下载过
		if (cache != null && url != null) {
			String mapped = cache.keyForUrl(url);
			if (mapped != null) {
				byte[] cached = cache.get(mapped);
				if (cached != null) {
					System.out.println("[LocalModelCache] 命中 URL 映射缓存：reqid=" + reqid + " key="
							+ shortKey(mapped) + " 大小=" + cached.length + "B，跳过下载 url="
							+ RemoteUrl.shortUrl(url));
					return cached;
				}
			}
		}
		// 3. 直接下载 URL：服务端不再预先下载/转存
		if (url != null) {
			System.out.println("[LocalModelCache] 直接下载附件 URL：reqid=" + reqid + " id=" + ref.id + " url="
					+ RemoteUrl.shortUrl(url));
			byte[] data;
			try {
				data = RemoteUrl.download(url, URL_MAX_BYTES);
			} catch (IOException ex) {
				System.err.println("[LocalModelCache] URL 下载失败，回退向服务端拉取：reqid=" + reqid + " id="
						+ ref.id + " url=" + RemoteUrl.shortUrl(url) + " 错误=" + ex.getMessage());
				data = null;
			}
			if (data != null) {
				if (cache != null && data.length > 0) {
					LocalModelFileCache.StoreResult stored = cache.store(data);
					if (stored != null) {
						cache.rememberUrl(url, stored.key);
						System.out.println("[LocalModelCache] URL 下载完成并缓存：reqid=" + reqid + " key="
								+ shortKey(stored.key) + " 大小=" + data.length + "B url="
								+ RemoteUrl.shortUrl(url));
						if (contentKey != null && !stored.key.equals(contentKey)) {
							System.err.println("[LocalModelCache] 附件内容与内容键不一致：声明=" + contentKey
									+ " 实际=" + stored.key + "（reqid=" + reqid + "）");
						}
					}
				}
				return data;
			}
			// 下载失败：继续走 attachment.get，服务端可能登记了兜底字节来源
		}
		// 4. 向服务端拉取；同一个 reqid+附件 id 的并发请求共用一次拉取
		String key = reqid + "|" + ref.id;
		CompletableFuture<byte[]> future = new CompletableFuture<>();
		CompletableFuture<byte[]> existing = pendingAttachments.putIfAbsent(key, future);
		boolean owner = existing == null;
		if (!owner) {
			future = existing;
		} else {
			sendReply(LocalModelProtocol.attachmentGet(reqid, ref.id));
		}
		byte[] data;
		try {
			data = future.get(ATTACHMENT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IOException(LocalModelProtocol.attachmentErrorMessage("拉取附件被中断：" + ref.id), ex);
		} catch (TimeoutException ex) {
			throw new IOException(LocalModelProtocol.attachmentErrorMessage("拉取附件超时：" + ref.id), ex);
		} catch (ExecutionException ex) {
			Throwable cause = ex.getCause() == null ? ex : ex.getCause();
			throw new IOException(LocalModelProtocol.attachmentErrorMessage("拉取附件失败："
					+ (cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage())), cause);
		} finally {
			// 拉取状态归发起请求的一方管理；共享同一 future 的等待方超时不能清掉发起方的状态
			if (owner) {
				pendingAttachments.remove(key, future);
				attachmentAssemblers.remove(key);
			}
		}
		if (cache != null && data != null && data.length > 0) {
			// 输入附件也落盘：同一份文件再次出现时（哪怕换了附件 id）可以直接命中
			LocalModelFileCache.StoreResult stored = cache.store(data);
			if (stored != null) {
				System.out.println("[LocalModelCache] 输入缓存：" + (stored.created ? "新写入" : "命中已存在")
						+ " reqid=" + reqid + " key=" + shortKey(stored.key) + " 大小=" + data.length + "B");
				if (contentKey != null && !stored.key.equals(contentKey)) {
					System.err.println("[LocalModelCache] 附件内容与内容键不一致：声明=" + contentKey + " 实际="
							+ stored.key + "（reqid=" + reqid + "）");
				}
			}
		}
		return data;
	}

	/**
	 * 接收一个附件分块。
	 *
	 * @param frame 二进制帧
	 * @return 是否是附件帧（false 表示调用方应按请求分块处理）
	 */
	private boolean receiveAttachmentChunk(byte[] frame) {
		FileChunk chunk = LocalModelProtocol.parseAttachmentChunk(frame);
		if (chunk == null) {
			return false;
		}
		String key = chunk.reqid + "|" + chunk.format;
		FileChunkAssembler assembler = attachmentAssemblers.get(key);
		if (assembler == null) {
			try {
				assembler = FileChunkAssembler.start(chunk,
						System.currentTimeMillis() + ATTACHMENT_TIMEOUT_MS);
			} catch (IllegalArgumentException ex) {
				System.err.println("[LocalModelClient] 附件分块非法：reqid=" + chunk.reqid + " id=" + chunk.format
						+ " 错误=" + ex.getMessage());
				completeAttachmentWithError(chunk.reqid, chunk.format, ex.getMessage());
				return true;
			}
			attachmentAssemblers.put(key, assembler);
		} else {
			try {
				assembler.accept(chunk);
				assembler.touch(System.currentTimeMillis() + ATTACHMENT_TIMEOUT_MS);
			} catch (IllegalArgumentException ex) {
				attachmentAssemblers.remove(key);
				completeAttachmentWithError(chunk.reqid, chunk.format, ex.getMessage());
				return true;
			}
		}
		if (!assembler.isComplete()) {
			return true;
		}
		attachmentAssemblers.remove(key);
		try {
			byte[] data = assembler.assemble();
			CompletableFuture<byte[]> future = pendingAttachments.get(key);
			if (future != null) {
				future.complete(data);
			}
			System.out.println("[LocalModelClient] 附件接收完成：reqid=" + chunk.reqid + " id=" + chunk.format
					+ " 大小=" + data.length + "B");
		} catch (IllegalStateException ex) {
			completeAttachmentWithError(chunk.reqid, chunk.format, ex.getMessage());
		}
		return true;
	}

	/** 处理服务器回传的附件拉取失败报文。 */
	private void completeAttachmentWithError(JsonObject message) {
		String reqid = LocalModelProtocol.reqid(message);
		String id = LocalModelProtocol.attachmentId(message);
		String error = message.has(LocalModelProtocol.FIELD_ERROR)
				&& !message.get(LocalModelProtocol.FIELD_ERROR).isJsonNull()
						? message.get(LocalModelProtocol.FIELD_ERROR).getAsString()
						: "attachment error";
		completeAttachmentWithError(reqid, id, error);
	}

	/** 让等待中的附件拉取失败。 */
	private void completeAttachmentWithError(String reqid, String id, String error) {
		String key = reqid + "|" + id;
		CompletableFuture<byte[]> future = pendingAttachments.get(key);
		if (future != null) {
			future.completeExceptionally(new IOException(error));
		}
	}

	/** 启动请求分块的超时清理（只启动一次）。 */
	private void startRequestCleanup() {
		if (!requestCleanupStarted.compareAndSet(false, true)) {
			return;
		}
		try {
			progressTimer.scheduleWithFixedDelay(this::cleanupPendingRequests, 30_000L, 30_000L,
					TimeUnit.MILLISECONDS);
		} catch (RejectedExecutionException ignored) {
			// 客户端正在关闭，不需要清理
		}
	}

	/** 丢弃超时未收齐的请求分块，避免半截请求长期占用内存。 */
	private void cleanupPendingRequests() {
		if (pendingRequests.isEmpty()) {
			return;
		}
		long now = System.currentTimeMillis();
		for (Map.Entry<String, FileChunkAssembler> entry : pendingRequests.entrySet()) {
			if (entry.getValue().isExpired(now) && pendingRequests.remove(entry.getKey(), entry.getValue())) {
				System.err.println("[LocalModelClient] 请求分块接收超时，已丢弃：reqid=" + entry.getKey()
						+ "（已收到 " + entry.getValue().received() + "/" + entry.getValue().total() + " 块）");
			}
		}
	}

	// ==================== 报文处理 ====================

	/** 处理一条服务器报文（应用协议见 {@link LocalModelProtocol}）。 */
	private void dispatch(String message) {
		JsonObject request = LocalModelProtocol.parse(message);
		if (request == null) {
			if (DEBUG) {
				System.err.println("[LocalModelClient] 收到无法解析的报文："
						+ (message == null ? "null"
								: (message.length() > 300 ? message.substring(0, 300) + "…" : message)));
			}
			return;
		}
		if (LocalModelProtocol.isCapabilities(request)) {
			System.out.println("[LocalModelClient] 服务器已确认能力集合：" + LocalModelProtocol.modelTypes(request) + " flags=" + LocalModelProtocol.flags(request));
			return;
		}
		if (LocalModelProtocol.isAttachmentError(request)) {
			completeAttachmentWithError(request);
			return;
		}
		if (LocalModelProtocol.isCancel(request)) {
			// 服务器请求取消任务：按任务实际状态与处理器的实现决定能否取消，并回执返还比例
			handleCancelRequest(request);
			return;
		}
		if (LocalModelProtocol.isCancelResult(request)) {
			// 取消回执只由连接器发给服务器；这里收到说明对端行为异常，忽略即可
			return;
		}
		String reqid = LocalModelProtocol.reqid(request);
		if (reqid.isEmpty()) {
			return;
		}
		String typeName = LocalModelProtocol.requestModelType(request);
		ModelType modelType = ModelType.fromString(typeName);
		int requestChars = message == null ? 0 : message.length();
		RequestHandler handler = modelType == null ? null : handlers.get(modelType);
		// 报文长度、path、来源服务器一并打印：连接器可能同时接入多个服务器，
		// 排查“结果投错接收端”时必须能看出这条任务是从哪来的
		System.out.println("[LocalModelClient] received request: " + reqid + " type=" + typeName
				+ " 报文=" + requestChars + "字 来源=" + serverUri
				+ (request.has("path") && !request.get("path").isJsonNull()
						? " path=" + request.get("path").getAsString() : ""));
		// 管理页显式禁用的服务：即使服务器还按旧能力集合发来请求，也直接拒绝并记录
		if (modelType != null && adminDisabled.contains(modelType)) {
			System.out.println("[LocalModelClient] 服务已在管理页禁用，拒绝请求：reqid=" + reqid + " type="
					+ typeName);
			record(modelType, reqid, LocalModelInvocation.STATUS_REJECTED, System.currentTimeMillis(), requestChars,
					0L, null, "服务已被管理页禁用");
			sendReply(LocalModelProtocol.error(reqid, "service disabled: " + typeName));
			return;
		}
		if (handler == null) {
			System.err.println("[LocalModelClient] 没有该模型类型的处理器，回错误：reqid=" + reqid + " type="
					+ typeName + " 已注册=" + getModelTypeNames());
			if (modelType != null) {
				record(modelType, reqid, LocalModelInvocation.STATUS_ERROR, System.currentTimeMillis(), requestChars,
						0L, null, "no handler for model type: " + typeName);
			}
			sendReply(LocalModelProtocol.error(reqid, "no handler for model type: " + typeName));
			return;
		}
		// 处理请求可能阻塞几分钟（SD 生图、视频合成）：必须离开 WebSocket 读线程，
		// 否则读线程无法应答 ping/pong，会被 Java-WebSocket 的掉线检测以 1006 断开。
		// 同时记住请求来自哪条连接：结果、进度、错误都必须回给同一个接收端，
		// 不能因为期间发生了重连就发到新连接上。
		final LocalModelTransport source = transport;
		// 先登记任务再提交线程：取消报文可能在任务开始执行前就到达，必须先找得到它
		ActiveTask task = new ActiveTask(reqid, modelType, typeName, source,
				LocalModelProtocol.caller(request));
		ActiveTask previous = activeTasks.put(reqid, task);
		if (previous != null) {
			System.err.println("[LocalModelClient] 同一个 reqid 有任务正在执行，取消将按最新任务处理：reqid=" + reqid);
		}
		try {
			handlerExecutor.execute(() -> handleRequest(handler, task, request, requestChars));
		} catch (RejectedExecutionException ex) {
			// 客户端已关闭：把失败回传给服务器，避免它白等到超时
			activeTasks.remove(reqid, task);
			System.err.println("[LocalModelClient] 处理线程已关闭，拒绝任务：reqid=" + reqid + " type=" + typeName);
			if (modelType != null) {
				record(modelType, reqid, LocalModelInvocation.STATUS_ERROR, System.currentTimeMillis(), requestChars,
						0L, null, "client is closing");
			}
			sendReply(source, LocalModelProtocol.error(reqid, "client is closing"));
		}
	}

	/**
	 * 处理服务器的取消请求。
	 * <p>
	 * 规则与协议一致：
	 * </p>
	 * <ol>
	 *   <li>任务不存在或已经结束：回执 {@code success=false}，服务端不能退款；</li>
	 *   <li>任务还在排队、没有开始调用本地模型：直接取消，返还比例<b>固定为 1</b>；</li>
	 *   <li>任务已经执行：交给处理器的 {@link RequestHandler#cancel(CancelRequest)} 判断
	 *       （例如本地软件支持中断就取消，不支持就拒绝），成功时使用处理器给出的返还比例。</li>
	 * </ol>
	 * <p>
	 * 回执与任务结果都回给请求来源连接：连接器可能同时接入多个服务器，取消结果不能投错接收端。
	 * </p>
	 *
	 * @param request 取消报文
	 */
	private void handleCancelRequest(JsonObject request) {
		String reqid = LocalModelProtocol.reqid(request);
		if (reqid.isEmpty()) {
			System.err.println("[LocalModelClient] 收到缺少 reqid 的取消报文，已忽略");
			return;
		}
		String reason = LocalModelProtocol.cancelReason(request);
		ActiveTask task = activeTasks.get(reqid);
		if (task == null) {
			System.out.println("[LocalModelClient] 取消请求找不到任务（可能已完成或已超时）：reqid=" + reqid
					+ " 来源=" + serverUri);
			sendReply(transport, LocalModelProtocol.cancelResult(reqid, false, 0d, "任务不存在或已经结束"));
			return;
		}
		// 幂等：重复取消直接回同一个结果，避免服务器重复等待
		if (task.cancelled.get()) {
			sendReply(task.source, LocalModelProtocol.cancelResult(reqid, true, task.refund, task.cancelDetail));
			return;
		}
		LocalModelTransport target = task.source == null ? transport : task.source;
		// 还没有开始调用本地模型（排队中，或被资源锁挡住）：没有产生消费，全额返还
		if (!task.consuming) {
			acceptCancel(task, 1d, reason.isEmpty() ? "排队中取消，未开始调用本地模型" : reason);
			return;
		}
		RequestHandler handler = task.type == null ? null : handlers.get(task.type);
		if (handler == null) {
			sendReply(target, LocalModelProtocol.cancelResult(reqid, false, 0d, "没有该模型类型的处理器，无法取消"));
			return;
		}
		CancelDecision decision;
		try {
			decision = handler.cancel(new CancelRequest(reqid, task.type, task.typeName, false, task.state.status,
					reason));
		} catch (Throwable t) {
			System.err.println("[LocalModelClient] 处理器取消回调出错，按不可取消处理：reqid=" + reqid + " 错误=" + t);
			decision = CancelDecision.reject("取消回调出错：" + rootMessage(t));
		}
		if (decision == null || !decision.isCancelled()) {
			String detail = decision == null || decision.getDetail().isEmpty() ? "执行方无法取消该任务"
					: decision.getDetail();
			System.out.println("[LocalModelClient] 任务无法取消：reqid=" + reqid + " type=" + task.typeName + "（"
					+ detail + "）");
			sendReply(target, LocalModelProtocol.cancelResult(reqid, false, 0d, detail));
			return;
		}
		acceptCancel(task, decision.getRefund(), decision.getDetail());
	}

	/**
	 * 接受一次取消：标记任务已取消、回执服务端并打断处理线程。
	 * <p>
	 * 处理线程被中断后，阻塞的本地调用通常会以中断异常结束；处理器返回的结果不会再回传
	 * （服务器已经按“已取消”结束等待），调用记录标记为 {@code cancelled}。
	 * </p>
	 *
	 * @param task   任务
	 * @param refund 未消费部分返还比例
	 * @param detail 说明，可为 null
	 */
	private void acceptCancel(ActiveTask task, double refund, String detail) {
		double ratio = Double.isNaN(refund) ? 0d : Math.max(0d, Math.min(1d, refund));
		task.refund = ratio;
		task.cancelDetail = detail == null ? "" : detail;
		task.cancelled.set(true);
		System.out.println("[LocalModelClient] 任务已取消：reqid=" + task.reqid + " type=" + task.typeName
				+ " 返还比例=" + Math.round(ratio * 100d) + "%" + (detail == null || detail.isEmpty() ? "" : "（" + detail + "）"));
		sendReply(task.source == null ? transport : task.source,
				LocalModelProtocol.cancelResult(task.reqid, true, ratio, detail));
		Thread thread = task.thread;
		if (thread != null && thread != Thread.currentThread()) {
			// 打断只是为了尽快放弃等待/轮询：处理器自己决定是否响应中断
			thread.interrupt();
		}
	}

	/**
	 * 在处理器线程上执行一条模型请求，并回传结果或错误。
	 * <p>
	 * 每次处理都会通过 {@link InvocationListener} 记录调用：开始时先落一条 {@code running} 记录
	 * （进程中途崩溃也能留下痕迹），结束时把同一条更新为最终状态（成功、外部回传、失败、取消）。
	 * 记录本身不参与结果回传；开始记录的写入是同步的，保证任务真正开始前已经落库。
	 * </p>
	 * <p>
	 * 任务执行期间可能被服务端取消（{@link #handleCancelRequest(JsonObject)}）：取消成功后
	 * 处理器产出的结果不再回传（服务端已经按“已取消”结束等待），避免一次已取消的任务又补上
	 * 一个结果、把服务端状态弄乱。
	 * </p>
	 *
	 * @param handler      模型类型的处理器
	 * @param task         任务状态（含 reqid、模型类型、来源连接）
	 * @param request      完整请求
	 * @param requestChars 请求文本长度（字符数）
	 */
	private void handleRequest(RequestHandler handler, ActiveTask task, JsonObject request, int requestChars) {
		final String reqid = task.reqid;
		final ModelType modelType = task.type;
		final String typeName = task.typeName;
		final LocalModelTransport source = task.source;
		task.thread = Thread.currentThread();
		long startedAt = System.currentTimeMillis();
		// 先落一条 running 记录：即使进程在任务中途崩溃，管理页也能看到这个任务开始过
		long recordId = startRecord(modelType, reqid, startedAt, requestChars);
		if (modelType != null) {
			activeByType.computeIfAbsent(modelType, k -> new AtomicInteger()).incrementAndGet();
		}
		String status = LocalModelInvocation.STATUS_ERROR;
		long resultBytes = 0L;
		String format = null;
		String error = null;
		try {
			activeRequests.incrementAndGet();
			if (task.cancelled.get()) {
				// 还没开始处理就已经被取消（例如排队期间取消）：不调用本地模型，直接结束
				System.out.println("[LocalModelClient] 任务在开始执行前已取消，跳过：reqid=" + reqid + " type=" + typeName);
				status = LocalModelInvocation.STATUS_CANCELLED;
				error = cancelRecordText(task);
				return;
			}
			// 同一个 Reporter 既负责处理器的即时上报，也负责空闲时的心跳，避免两边状态各自为政
			Reporter reporter = new Reporter(task);
			ScheduledFuture<?> heartbeat = progressTimer.scheduleWithFixedDelay(
					reporter::heartbeat, progressIntervalMs, progressIntervalMs, TimeUnit.MILLISECONDS);
			// 长任务提示：请求已经离开读线程，这里只用于说明本地软件仍在生成
			ScheduledFuture<?> longTaskWarning = progressTimer.schedule(
					() -> System.out.println("[LocalModelClient] 任务已执行 " + (LONG_TASK_WARN_MS / 1000)
							+ "s 仍未返回，本地软件仍在生成：reqid=" + reqid + " type=" + typeName),
					LONG_TASK_WARN_MS, TimeUnit.MILLISECONDS);
			long executeStart = System.currentTimeMillis();
			// 统一解码：新协议得到类型化参数与附件引用，旧报文由编解码器兜底解析
			LocalModelCall<?> call;
			try {
				call = LocalModelCodec.decode(request);
			} catch (RuntimeException ex) {
				System.err.println("[LocalModelClient] 请求参数无法解析：reqid=" + reqid + " type=" + typeName
						+ " 错误=" + ex);
				longTaskWarning.cancel(false);
				heartbeat.cancel(false);
				error = "bad request: " + rootMessage(ex);
				sendReply(source, LocalModelProtocol.error(reqid, error));
				return;
			}
			Response response;
			try {
				response = handler.handle(call, reporter, attachmentFetcher);
			} finally {
				longTaskWarning.cancel(false);
				heartbeat.cancel(false);
			}
			long elapsed = System.currentTimeMillis() - executeStart;
			if (task.cancelled.get()) {
				// 已取消：结果丢弃，服务端已按取消结束等待
				System.out.println("[LocalModelClient] 任务已取消，丢弃处理结果：reqid=" + reqid + " type=" + typeName
						+ " 用时=" + elapsed + "ms");
				status = LocalModelInvocation.STATUS_CANCELLED;
				error = cancelRecordText(task);
				return;
			}
			System.out.println("[LocalModelClient] 处理完成：reqid=" + reqid + " type=" + typeName + " 用时="
					+ elapsed + "ms 结果=" + (response == null ? "null"
							: (response.external ? "external"
									: (response.isUrlBacked() ? "url+id/" + response.size + "B"
											: (response.data == null ? "null"
													: response.data.length + "B/" + response.format)))));
			if (response != null && response.external) {
				// 结果由本地服务经其它通道回传（例如 localemp.py 的 HTTP 回调），这里不能回复
				status = LocalModelInvocation.STATUS_EXTERNAL;
				return;
			}
			if (response != null && response.isUrlBacked()) {
				// 处理器直接给出对象存储 url + 文件 id：不回传文件本身（也不是本客户端上传的，不带对象存储费）
				status = LocalModelInvocation.STATUS_OK;
				format = response.format;
				resultBytes = response.size > 0L ? response.size : 0L;
				System.out.println("[LocalModelClient] 结果按对象存储 url+id 回传：reqid=" + reqid + " id="
						+ response.fileId + " 大小=" + response.size + "B url=" + RemoteUrl.shortUrl(response.url));
				sendReply(source, LocalModelProtocol.resultUrl(reqid, response.fileId, response.url, response.format,
						response.contentType, response.size, response.storageTokens));
			} else if (response != null && response.data != null) {
				// 超过阈值且配置了结果对象存储时，改用 url+id 回传（大文件不再走 WebSocket）
				Response uploaded = uploadAsUrlResult(response);
				if (uploaded != null) {
					status = LocalModelInvocation.STATUS_OK;
					format = uploaded.format;
					resultBytes = uploaded.size > 0L ? uploaded.size : 0L;
					// 本地也留一份内容缓存：这个 id 以后作为附件复用时可以直接命中，不再下载 url
					cacheOutput(reqid, response.data, response.format);
					sendReply(source, LocalModelProtocol.resultUrl(reqid, uploaded.fileId, uploaded.url,
							uploaded.format, uploaded.contentType, uploaded.size, uploaded.storageTokens));
				} else {
					status = LocalModelInvocation.STATUS_OK;
					format = response.format;
					resultBytes = response.data.length;
					// 先落盘再回传：即使回传途中断开/重连，下一次用同一份内容做输入时也能直接命中
					cacheOutput(reqid, response.data, response.format);
					// 文件按二进制分块发送，每块内容体最大 5 MiB，不再塞进文本 JSON 的 Base64
					sendFileChunks(source, reqid, response.format, response.data);
				}
			} else {
				error = "handler returned null";
				System.err.println("[LocalModelClient] 处理器没有返回结果，回错误：reqid=" + reqid);
				sendReply(source, LocalModelProtocol.error(reqid, error));
			}
		} catch (Exception e) {
			if (task.cancelled.get()) {
				// 取消时本类会打断处理线程：阻塞中的本地调用以中断异常结束属于预期结果
				System.out.println("[LocalModelClient] 任务已取消（处理线程结束）：reqid=" + reqid + " type=" + typeName);
				status = LocalModelInvocation.STATUS_CANCELLED;
				error = cancelRecordText(task);
				return;
			}
			error = errorMessage(e);
			System.err.println("[LocalModelClient] 处理请求出错：reqid=" + reqid + " 错误=" + e);
			e.printStackTrace();
			if (!reqid.isEmpty()) {
				// 把真实原因回传给服务端，避免只看到笼统的 "handler error"；错误同样回到请求来源连接
				sendReply(source, LocalModelProtocol.error(reqid, error));
			}
		} finally {
			activeRequests.decrementAndGet();
			if (modelType != null) {
				AtomicInteger counter = activeByType.get(modelType);
				if (counter != null) {
					counter.decrementAndGet();
				}
			}
			activeTasks.remove(reqid, task);
			finishRecord(recordId, modelType, reqid, status, startedAt, requestChars, resultBytes, format, error);
		}
	}

	/**
	 * 结果超过阈值时上传到对象存储，改成“url + 文件 id”回传。
	 * <p>
	 * 只在上传成功且对象存储能给出 http(s) 地址时才返回结果；任何一步失败都返回 null，
	 * 调用方退回原来的分块字节回传，保证功能不会因为对象存储不可用而失败。
	 * </p>
	 *
	 * @param response 处理器的字节结果
	 * @return URL 模式响应；不满足条件或上传失败时返回 null
	 */
	private Response uploadAsUrlResult(Response response) {
		long threshold = urlResultThresholdBytes;
		ObjectStorageProvider storage = resultStorage;
		if (threshold < 0L || storage == null || response == null || response.data == null) {
			return null;
		}
		if (response.data.length <= threshold) {
			return null;
		}
		// Foley 等结果会把元数据附在 format 后面；对象键只使用格式的扩展名。
		String extension = response.format == null ? "" : response.format.split(";", 2)[0].trim();
		try {
			String id = storage.uploadIfNotExists(response.data, extension, null);
			if (id == null || id.isEmpty()) {
				return null;
			}
			String url = storage.getHttpUrl(id, null);
			if (url == null || url.trim().isEmpty()) {
				System.err.println("[LocalModelClient] 对象存储没有可访问的 http 地址，结果仍按字节回传：id=" + id);
				return null;
			}
			String contentType = "";
			try {
				contentType = storage.contentType(id, null);
			} catch (Exception ignored) {
				// 类型探测失败不影响回传，服务器会用 HEAD 再校验一次
			}
			// 对象存储费：只对“客户端自行上传”的 url/id 结果计费，按 MiB 向上取整
			long tokens = 0L;
			if (storageTokensPerMib > 0L) {
				tokens = (response.data.length * storageTokensPerMib + (1024L * 1024L - 1L)) / (1024L * 1024L);
			}
			System.out.println("[LocalModelClient] 结果超过阈值（" + response.data.length + "B > " + threshold
					+ "B），已上传对象存储，改用 url+id 回传：id=" + id + " url="
					+ RemoteUrl.shortUrl(url) + (tokens > 0L ? " 对象存储费=" + tokens + "token" : ""));
			return Response.urlBacked(id, url, response.format, contentType, response.data.length, tokens);
		} catch (Exception ex) {
			System.err.println("[LocalModelClient] 结果上传对象存储失败，退回字节回传：" + ex);
			return null;
		}
	}

	/**
	 * 取消任务的调用记录说明：带上执行方给出的返还比例，便于在管理页核对退款。
	 *
	 * @param task 被取消的任务
	 * @return 记录用说明
	 */
	private static String cancelRecordText(ActiveTask task) {
		String detail = task == null ? "" : task.cancelDetail;
		double ratio = task == null ? 0d : task.refund;
		return "任务已取消（返还比例 " + Math.round(ratio * 100d) + "%）"
				+ (detail == null || detail.isEmpty() ? "" : "：" + detail);
	}

	/**
	 * 任务开始：写入一条 {@code running} 记录，返回行主键（0 表示未落库）。
	 * <p>
	 * 同步调用：任务真正开始前记录已经落库，进程中途崩溃也不会完全查不到这个任务。
	 * 监听器未启用或写入失败时返回 0，结束时退回插入一条完整记录。
	 * </p>
	 *
	 * @param type         服务类型
	 * @param reqid        请求 ID
	 * @param startedAt    开始时间（毫秒时间戳）
	 * @param requestChars 请求文本长度（字符数）
	 * @return 记录行主键；0 表示没有开始记录
	 */
	private long startRecord(ModelType type, String reqid, long startedAt, int requestChars) {
		InvocationListener listener = invocationListener;
		if (listener == null) {
			return 0L;
		}
		try {
			return listener.onStart(new LocalModelInvocation(reqid, type, clientId, serverUri.toString(),
					LocalModelInvocation.STATUS_RUNNING, startedAt, startedAt, requestChars, 0L, null, null));
		} catch (Throwable t) {
			System.err.println("[LocalModelClient] 开始记录失败：" + t);
			return 0L;
		}
	}

	/**
	 * 任务结束：把开始记录更新为最终状态。
	 * <p>
	 * 开始没有落库（{@code recordId<=0}，例如记录在任务开始后才启用）时，监听器会退回插入一条
	 * 完整记录，保证每次调用仍有一条明细。
	 * </p>
	 *
	 * @param recordId     开始记录的行主键，可为 0
	 * @param type         服务类型
	 * @param reqid        请求 ID
	 * @param status       最终状态
	 * @param startedAt    开始时间（毫秒时间戳）
	 * @param requestChars 请求文本长度（字符数）
	 * @param resultBytes  结果大小（字节）
	 * @param format       结果格式
	 * @param error        失败原因
	 */
	private void finishRecord(long recordId, ModelType type, String reqid, String status, long startedAt,
			int requestChars, long resultBytes, String format, String error) {
		InvocationListener listener = invocationListener;
		if (listener == null) {
			return;
		}
		try {
			listener.onFinish(recordId, new LocalModelInvocation(reqid, type, clientId, serverUri.toString(), status,
					startedAt, System.currentTimeMillis(), requestChars, resultBytes, format, error));
		} catch (Throwable t) {
			System.err.println("[LocalModelClient] 结束记录失败：" + t);
		}
	}

	/**
	 * 直接写入一条完整调用记录（用于没有走开始/结束两段式的路径，例如被管理页禁用、
	 * 没有处理器等请求级拒绝）；未启用记录或监听器异常时静默忽略。
	 *
	 * @param type         服务类型
	 * @param reqid        请求 ID
	 * @param status       状态
	 * @param startedAt    开始时间（毫秒时间戳）
	 * @param requestChars 请求文本长度（字符数）
	 * @param resultBytes  结果大小（字节）
	 * @param format       结果格式
	 * @param error        失败原因
	 */
	private void record(ModelType type, String reqid, String status, long startedAt, int requestChars,
			long resultBytes, String format, String error) {
		InvocationListener listener = invocationListener;
		if (listener == null) {
			return;
		}
		try {
			listener.onInvocation(new LocalModelInvocation(reqid, type, clientId, serverUri.toString(), status,
					startedAt, System.currentTimeMillis(), requestChars, resultBytes, format, error));
		} catch (Throwable t) {
			System.err.println("[LocalModelClient] 调用记录失败：" + t);
		}
	}

	/**
	 * 把成功的结果写入部署侧磁盘缓存。
	 * <p>
	 * 只缓存媒体结果：{@code json}（反推提示词、视频时长等）不会作为输入复用。
	 * 写入失败只记日志，不影响结果回传。
	 * </p>
	 *
	 * @param reqid  请求 ID（日志用）
	 * @param data   结果字节
	 * @param format 结果格式
	 */
	private void cacheOutput(String reqid, byte[] data, String format) {
		LocalModelFileCache cache = fileCache;
		if (cache == null || isJsonFormat(format)) {
			return;
		}
		LocalModelFileCache.StoreResult result = cache.store(data);
		if (result != null) {
			System.out.println("[LocalModelCache] 输出缓存：" + (result.created ? "新写入" : "命中已存在")
					+ " reqid=" + reqid + " key=" + shortKey(result.key) + " 大小=" + data.length + "B");
		}
	}

	/** 是否是 JSON 结果（不缓存）。 */
	private static boolean isJsonFormat(String format) {
		return format != null && "json".equalsIgnoreCase(format.trim());
	}

	/** 日志里只显示内容键的前 12 位。 */
	private static String shortKey(String key) {
		return key == null || key.length() <= 12 ? key : key.substring(0, 12) + "…";
	}

	/** 发送一条报文到当前连接（只用于不绑定具体任务的报文）。 */
	private void sendReply(JsonObject reply) {
		sendReply(transport, reply);
	}

	/**
	 * 把一条报文发回它所属的连接；连接已断开时暂存，等重连后补发。
	 *
	 * @param target 目标连接；{@code null} 表示当时没有连接
	 * @param reply  报文
	 */
	private void sendReply(LocalModelTransport target, JsonObject reply) {
		if (target == null || !target.isOpen()) {
			String reqid = LocalModelProtocol.reqid(reply);
			if (!reqid.isEmpty()) {
				enqueueReply(reqid, reply);
			} else {
				System.err.println("[LocalModelClient] 接收端已断开，报文未发送：" + abbreviate(reply));
			}
			return;
		}
		if (DEBUG) {
			System.out.println("[LocalModelClient] 发送报文：" + abbreviate(reply));
		}
		try {
			target.send(reply.toString());
		} catch (Throwable t) {
			System.err.println("[LocalModelClient] 报文发送失败：" + t + " " + abbreviate(reply));
			String reqid = LocalModelProtocol.reqid(reply);
			if (!reqid.isEmpty()) {
				enqueueReply(reqid, reply);
			}
		}
	}

	/** 截断过长的报文，避免把大段数据写进日志。 */
	private static String abbreviate(JsonObject message) {
		if (message == null) {
			return "null";
		}
		String text = message.toString();
		return text.length() > 300 ? text.substring(0, 300) + "…" : text;
	}

	/**
	 * 把结果文件发回请求来源连接；连接已断开时暂存，等重连后补发。
	 *
	 * @param target 请求来源连接
	 * @param reqid  请求 ID
	 * @param format 结果格式
	 * @param data   完整文件字节
	 */
	private void sendFileChunks(LocalModelTransport target, String reqid, String format, byte[] data) {
		String resolvedFormat = format == null || format.trim().isEmpty() ? "bin" : format.trim();
		byte[] payload = data == null ? new byte[0] : data;
		if (target == null || !target.isOpen()) {
			enqueueResult(reqid, resolvedFormat, payload);
			return;
		}
		if (!writeChunks(target, reqid, resolvedFormat, payload)) {
			// 发送中途断开：整份结果重新入队，重连后从头再发（服务端会丢弃旧的不完整分块）
			enqueueResult(reqid, resolvedFormat, payload);
		}
	}

	/**
	 * 真正把分块写到连接上。
	 *
	 * @param target 目标连接
	 * @param reqid  请求 ID
	 * @param format 结果格式
	 * @param payload 结果字节
	 * @return 全部写完返回 true；连接在写入过程中失效返回 false
	 */
	private boolean writeChunks(LocalModelTransport target, String reqid, String format, byte[] payload) {
		int chunkSize = LocalModelProtocol.DEFAULT_FILE_CHUNK_SIZE;
		int total = LocalModelProtocol.fileChunkCount(payload.length, chunkSize);
		System.out.println("[LocalModelClient] 开始回传结果：reqid=" + reqid + " format=" + format
				+ " 大小=" + payload.length + "B 分块=" + total + " 接收端=" + serverUri);
		try {
			// 逐块构造并立即发送，避免一次性把整个文件复制成多份分块
			for (int index = 1; index <= total; index++) {
				int offset = (index - 1) * chunkSize;
				int length = Math.min(chunkSize, payload.length - offset);
				byte[] frame = LocalModelProtocol.encodeFileChunk(reqid, format, payload, offset,
						Math.max(0, length), index, total);
				target.sendBinary(frame);
				if (DEBUG) {
					System.out.println("[LocalModelClient] 已发送分块 " + index + "/" + total + "（内容 "
							+ Math.max(0, length) + "B，帧 " + frame.length + "B）：reqid=" + reqid);
				}
			}
			System.out.println("[LocalModelClient] 结果回传完成：reqid=" + reqid);
			return true;
		} catch (IllegalArgumentException ex) {
			System.err.println("[LocalModelClient] 结果分块失败：reqid=" + reqid + " 错误=" + ex.getMessage());
			sendReply(target, LocalModelProtocol.error(reqid, "文件分块失败：" + ex.getMessage()));
			return true;
		} catch (Throwable t) {
			System.err.println("[LocalModelClient] 结果发送中断：reqid=" + reqid + " 错误=" + t);
			return false;
		}
	}

	// ==================== 断线结果缓冲 ====================

	/** 一条等待重连补发的结果或错误报文。 */
	private static final class PendingResult {
		final String reqid;
		final String format;
		final byte[] data;
		final JsonObject reply;

		private PendingResult(String reqid, String format, byte[] data, JsonObject reply) {
			this.reqid = reqid;
			this.format = format;
			this.data = data;
			this.reply = reply;
		}

		long size() {
			return data == null ? 0 : data.length;
		}
	}

	/** 暂存一份结果，等本地址重连后补发。 */
	private void enqueueResult(String reqid, String format, byte[] data) {
		byte[] payload = data == null ? new byte[0] : data;
		synchronized (outboxLock) {
			trimOutboxLocked(payload.length);
			outbox.addLast(new PendingResult(reqid, format, payload, null));
			outboxBytes.addAndGet(payload.length);
		}
		System.err.println("[LocalModelClient] 接收端已断开，结果已暂存（" + payload.length + "B），重连后补发：reqid="
				+ reqid + " 接收端=" + serverUri);
	}

	/** 暂存一份错误/结束报文，等本地址重连后补发。 */
	private void enqueueReply(String reqid, JsonObject reply) {
		synchronized (outboxLock) {
			trimOutboxLocked(0);
			outbox.addLast(new PendingResult(reqid, null, null, reply));
		}
		System.err.println("[LocalModelClient] 接收端已断开，报文已暂存，重连后补发：reqid=" + reqid + " 接收端="
				+ serverUri);
	}

	/** 按条数与字节上限丢弃最早的结果，避免断线期间无限占用内存。 */
	private void trimOutboxLocked(long incomingBytes) {
		while (!outbox.isEmpty()
				&& (outbox.size() >= MAX_BUFFERED_RESULTS
						|| outboxBytes.get() + incomingBytes > MAX_BUFFERED_BYTES)) {
			PendingResult dropped = outbox.pollFirst();
			outboxBytes.addAndGet(-dropped.size());
			System.err.println("[LocalModelClient] 结果缓冲区已满，丢弃最早的结果：reqid=" + dropped.reqid
					+ " 接收端=" + serverUri);
		}
	}

	/**
	 * 正在补发的暂存结果 reqid。
	 * <p>
	 * 补发时这一条已经从暂存区取出，排队上报仍要把它算作“在本客户端”，
	 * 避免服务端在这几秒里把它误判成任务丢失。
	 * </p>
	 */
	private volatile String flushingReqid;

	/** 把缓冲区里的结果按顺序补发到当前连接；中途再次断开就停下，剩下的等下次重连。 */
	private void flushOutbox() {
		LocalModelTransport current = transport;
		if (current == null || !current.isOpen()) {
			return;
		}
		int sent = 0;
		while (true) {
			PendingResult pending;
			synchronized (outboxLock) {
				pending = outbox.pollFirst();
				if (pending == null) {
					break;
				}
				outboxBytes.addAndGet(-pending.size());
			}
			flushingReqid = pending.reqid;
			boolean ok;
			try {
				if (pending.reply != null) {
					current.send(pending.reply.toString());
					ok = true;
				} else {
					ok = writeChunks(current, pending.reqid, pending.format, pending.data);
				}
			} catch (Throwable t) {
				ok = false;
			} finally {
				flushingReqid = null;
			}
			if (!ok) {
				synchronized (outboxLock) {
					outbox.addFirst(pending);
					outboxBytes.addAndGet(pending.size());
				}
				System.err.println("[LocalModelClient] 补发中断，剩余结果继续等待重连：reqid=" + pending.reqid
						+ " 接收端=" + serverUri);
				return;
			}
			sent++;
		}
		if (sent > 0) {
			System.out.println("[LocalModelClient] 已补发 " + sent + " 条暂存结果：接收端=" + serverUri);
		}
	}

	/** 清空缓冲区（进程关闭时调用）。 */
	private void clearOutbox() {
		synchronized (outboxLock) {
			if (!outbox.isEmpty()) {
				System.err.println("[LocalModelClient] 连接已关闭，丢弃 " + outbox.size() + " 条暂存结果：接收端="
						+ serverUri);
			}
			outbox.clear();
			outboxBytes.set(0);
		}
	}

	/**
	 * 当前缓冲中等待补发的结果条数（诊断与自检用）。
	 *
	 * @return 暂存条数
	 */
	public int getBufferedResultCount() {
		synchronized (outboxLock) {
			return outbox.size();
		}
	}

	/**
	 * 定期把当前排队状态（各服务队列顺序 + 执行中任务）上报服务器。
	 * <p>
	 * 服务器据此核对已下发到本连接器的任务是否还在本地：一个“排队中”任务连续两次上报都不在
	 * 这里，即判定任务失败，不必等超时。任务刚收到、处理器线程尚未把它排进服务队列时也会出现在
	 * 上报里（按接收顺序排在对应类型后面）；已经执行完、但结果还在断线暂存区（等重连补发）的
	 * 任务同样会出现在 {@code running} 里，避免服务端把“结果正在补发”误判成任务丢失。
	 * </p>
	 */
	private void reportQueueState() {
		if (closed) {
			return;
		}
		reportQueueStateSafely();
	}

	/** 执行一次排队状态上报；任何异常都只记录，保证定时任务不会被中断。 */
	private void reportQueueStateSafely() {
		try {
			sendQueueState();
		} catch (Throwable t) {
			if (DEBUG) {
				System.err.println("[LocalModelClient] 排队状态上报异常：" + t);
			}
		}
	}

	/** 组装并发送当前排队状态（整个节点一条队列，不按模型类型分组）。 */
	private void sendQueueState() {
		LocalModelTransport target = transport;
		if (target == null || !target.isOpen()) {
			return;
		}
		List<String> queued = new ArrayList<>();
		Set<String> included = new HashSet<>();
		QueueSnapshotProvider provider = queueSnapshotProvider;
		if (provider != null) {
			try {
				List<String> snapshot = provider.snapshotQueuedRequests();
				if (snapshot != null) {
					for (String reqid : snapshot) {
						if (reqid != null && !reqid.isEmpty() && included.add(reqid)) {
							queued.add(reqid);
						}
					}
				}
			} catch (Throwable t) {
				System.err.println("[LocalModelClient] 读取排队快照失败：" + t);
			}
		}
		// 已经收到但还没进入服务队列（处理器线程尚未开始时）的任务同样算“排队中”
		List<ActiveTask> pending = new ArrayList<>();
		List<String> running = new ArrayList<>();
		for (ActiveTask task : activeTasks.values()) {
			if (task.cancelled.get()) {
				continue;
			}
			if (task.consuming) {
				running.add(task.reqid);
				continue;
			}
			if (included.add(task.reqid)) {
				pending.add(task);
			}
		}
		pending.sort((a, b) -> Long.compare(a.receivedAt, b.receivedAt));
		for (ActiveTask task : pending) {
			queued.add(task.reqid);
		}
		// 结果还在暂存区（任务已完成、但接收端断开，等重连补发）的 reqid 也要报上去：
		// 否则服务端重连后做排队核对时看不到它，会把还在补发路上的结果直接判成“任务丢失”。
		synchronized (outboxLock) {
			for (PendingResult buffered : outbox) {
				if (buffered.reqid != null && !buffered.reqid.isEmpty() && included.add(buffered.reqid)) {
					running.add(buffered.reqid);
				}
			}
		}
		// 正在补发的那一条已经从 outbox 取出，同样要算“在本客户端”
		String flushing = flushingReqid;
		if (flushing != null && !flushing.isEmpty() && included.add(flushing)) {
			running.add(flushing);
		}
		try {
			target.send(LocalModelProtocol.queueState(queued, running).toString());
			if (DEBUG) {
				System.out.println("[LocalModelClient] 排队状态上报：queued=" + queued + " running=" + running);
			}
		} catch (Throwable t) {
			if (DEBUG) {
				System.err.println("[LocalModelClient] 排队状态上报失败：" + t);
			}
		}
	}

	/**
	 * 把进度上报到请求来源连接。
	 *
	 * @param target   请求来源连接
	 * @param reqid    请求 ID
	 * @param status   状态
	 * @param progress 进度比例，可为 null
	 * @param detail   说明，可为 null
	 * @param etaMs    本任务预计总耗时（毫秒），可为 null
	 * @param queueEtaMs 排队预计时长（毫秒，仅排队状态），可为 null
	 * @return 是否成功发出
	 */
	private boolean reportProgress(LocalModelTransport target, String reqid, String status, Double progress,
			String detail, Long etaMs, Long queueEtaMs) {
		if (target == null) {
			if (DEBUG) {
				System.err.println("[LocalModelClient] 无连接，进度未上报：reqid=" + reqid + " status=" + status);
			}
			return false;
		}
		if (!target.isOpen()) {
			if (DEBUG) {
				System.err.println("[LocalModelClient] 来源连接已断开，进度未上报：reqid=" + reqid + " status=" + status);
			}
			return false;
		}
		try {
			target.send(LocalModelProtocol.progress(reqid, status, progress, detail, etaMs, queueEtaMs).toString());
			if (DEBUG) {
				System.out.println("[LocalModelClient] 进度上报：reqid=" + reqid + " status=" + status
						+ (progress == null ? "" : " " + Math.round(progress * 100) + "%")
						+ (etaMs == null || etaMs <= 0 ? "" : " eta=" + etaMs + "ms")
						+ (queueEtaMs == null || queueEtaMs <= 0 ? "" : " queueEta=" + queueEtaMs + "ms")
						+ (detail == null ? "" : "（" + detail + "）"));
			}
			return true;
		} catch (Throwable t) {
			// 进度只是协商信息，发送失败不影响任务本身，但失败会让服务端提前判超时，必须能看到
			System.err.println("[LocalModelClient] 进度上报失败：reqid=" + reqid + " status=" + status + " " + t);
			return false;
		}
	}

	/** 一次任务期间最近一次上报的状态，供心跳复用。 */
	private static final class ProgressState {
		private volatile String status = LocalModelProtocol.STATUS_RUNNING;
		private volatile Double progress;
		private volatile Long etaMs;
		private volatile Long queueEtaMs;
		private volatile String detail;
	}

	/**
	 * 一个正在处理的任务的状态：取消报文按 reqid 找到它。
	 * <p>
	 * {@link #consuming} 区分“排队/还没开始调用本地模型”与“已经开始执行”：前者取消时返还比例
	 * 固定为 1（没有产生任何消费），后者交给处理器的取消钩子决定。
	 * </p>
	 */
	private static final class ActiveTask {
		/** 请求 ID。 */
		final String reqid;
		/** 模型类型；未知时为 null。 */
		final ModelType type;
		/** 模型类型名（小写）。 */
		final String typeName;
		/** 收到请求的连接：取消结果与任务结果都只回这条连接。 */
		final LocalModelTransport source;
		/** 服务器下发的调用者标识（随机值，用于同类任务按调用者轮转排队）；没有时为空串。 */
		final String caller;
		/** 收到请求的时间（毫秒时间戳），用于排队状态按接收顺序补充未入队任务。 */
		final long receivedAt = System.currentTimeMillis();
		/** 进度状态：取消判断需要知道当前是 queued 还是 running。 */
		final ProgressState state = new ProgressState();
		/** 是否已经被取消。 */
		final AtomicBoolean cancelled = new AtomicBoolean(false);
		/** 是否已经开始调用本地模型（处理器上报过 running/进度）。 */
		private volatile boolean consuming;
		/** 处理线程：确认取消后打断它，让阻塞中的本地调用尽快结束。 */
		private volatile Thread thread;
		/** 取消成功时执行方给出的未消费部分返还比例。 */
		private volatile double refund;
		/** 取消说明。 */
		private volatile String cancelDetail = "";

		private ActiveTask(String reqid, ModelType type, String typeName, LocalModelTransport source,
				String caller) {
			this.reqid = reqid;
			this.type = type;
			this.typeName = typeName == null ? "" : typeName;
			this.source = source;
			this.caller = caller == null ? "" : caller;
		}

		/** 处理器开始真正执行（已经下发本地软件）：此后取消要按处理器实现判断。 */
		private void markConsuming() {
			this.consuming = true;
		}
	}

	/** 绑定 reqid 与来源连接的进度上报器。 */
	private final class Reporter implements ProgressReporter {
		private final ActiveTask task;
		private final LocalModelTransport target;
		private final String reqid;
		private final ProgressState state;
		/** 上一次成功发出的快照，用于抑制重复报文。 */
		private String lastStatus;
		private Double lastProgress;
		private Long lastEtaMs;
		private Long lastQueueEtaMs;
		private String lastDetail;
		/** 上一次成功发出的时间（毫秒）。 */
		private long lastSentAt;

		private Reporter(ActiveTask task) {
			this.task = task;
			this.target = task.source;
			this.reqid = task.reqid;
			this.state = task.state;
		}

		/**
		 * 按需上报进度。
		 * <p>
		 * 普通上报只在状态/进度/说明/预计时间变化时立即发出，没有变化就丢弃；
		 * 心跳只在距上次成功上报超过 {@code progressIntervalMs} 时补一条，用来延长服务端超时。
		 * 这样进度更新及时，又不会把同一个状态每隔 20 秒重复发一遍。
		 * </p>
		 *
		 * @param heartbeat true 表示定时心跳，false 表示处理器主动上报
		 */
		private synchronized void publish(boolean heartbeat) {
			long now = System.currentTimeMillis();
			boolean changed = !Objects.equals(state.status, lastStatus)
					|| !Objects.equals(state.progress, lastProgress)
					|| !Objects.equals(state.etaMs, lastEtaMs)
					|| !Objects.equals(state.queueEtaMs, lastQueueEtaMs)
					|| !Objects.equals(state.detail, lastDetail);
			if (heartbeat) {
				// 心跳只是为了续期：刚发过就不用再发
				if (lastSentAt > 0 && now - lastSentAt < progressIntervalMs) {
					return;
				}
				if (DEBUG) {
					System.out.println("[LocalModelClient] 心跳续期：reqid=" + reqid + " status=" + state.status
							+ (state.detail == null ? "" : "（" + state.detail + "）"));
				}
			} else if (!changed) {
				// 本地服务没有更新进度：不重复发
				return;
			}
			if (reportProgress(target, reqid, state.status, state.progress, state.detail, state.etaMs,
					state.queueEtaMs)) {
				lastStatus = state.status;
				lastProgress = state.progress;
				lastEtaMs = state.etaMs;
				lastQueueEtaMs = state.queueEtaMs;
				lastDetail = state.detail;
				lastSentAt = now;
			}
		}

		@Override
		public synchronized void queued(String detail) {
			state.status = LocalModelProtocol.STATUS_QUEUED;
			state.progress = null;
			state.etaMs = null;
			state.queueEtaMs = null;
			state.detail = detail;
			publish(false);
		}

		@Override
		public synchronized void queued(String detail, long queueEtaMs, long taskEtaMs) {
			state.status = LocalModelProtocol.STATUS_QUEUED;
			state.progress = null;
			state.queueEtaMs = queueEtaMs > 0L ? Long.valueOf(queueEtaMs) : null;
			state.etaMs = taskEtaMs > 0L ? Long.valueOf(taskEtaMs) : null;
			state.detail = detail;
			publish(false);
		}

		@Override
		public void running(String detail) {
			running(detail, 0L);
		}

		@Override
		public synchronized void running(String detail, long etaMs) {
			task.markConsuming();
			state.status = LocalModelProtocol.STATUS_RUNNING;
			state.progress = null;
			state.queueEtaMs = null;
			state.etaMs = etaMs > 0 ? Long.valueOf(etaMs) : null;
			state.detail = detail;
			publish(false);
		}

		@Override
		public void progress(double ratio, String detail) {
			progress(ratio, detail, 0L);
		}

		@Override
		public synchronized void progress(double ratio, String detail, long etaMs) {
			task.markConsuming();
			state.status = LocalModelProtocol.STATUS_RUNNING;
			state.progress = ratio;
			state.queueEtaMs = null;
			if (etaMs > 0) {
				state.etaMs = Long.valueOf(etaMs);
			}
			state.detail = detail;
			publish(false);
		}

		@Override
		public boolean isCancelled() {
			return task.cancelled.get();
		}

		@Override
		public String callerId() {
			return task.caller;
		}

		@Override
		public long arrivalTimeMs() {
			return task.receivedAt;
		}

		/** 定时心跳：长时间没有上报时补一条，避免服务端判超时。 */
		private synchronized void heartbeat() {
			publish(true);
		}
	}

	/** 取最内层异常的描述，便于回传给服务端。 */
	private static String rootMessage(Throwable ex) {
		Throwable cause = ex;
		while (cause != null && cause.getCause() != null && cause.getCause() != cause) {
			cause = cause.getCause();
		}
		if (cause == null) {
			return "unknown error";
		}
		String message = cause.getMessage();
		return message == null || message.trim().isEmpty() ? cause.getClass().getSimpleName() : message;
	}

	/**
	 * 取回传给服务端的错误说明。
	 * <p>
	 * 附件拉取失败时异常链里带有协议层的处理提示（{@link LocalModelProtocol#ATTACHMENT_UNAVAILABLE_HINT}），
	 * 但最内层往往只是没有描述的 {@link java.util.concurrent.TimeoutException}/InterruptedException，
	 * 直接按 {@link #rootMessage(Throwable)} 取会把提示丢掉；因此优先返回异常链里带提示的那一层
	 * （取最内层的一层，避免外层包装带来的类名前缀），找不到时再回退到最内层描述。
	 * </p>
	 *
	 * @param ex 异常
	 * @return 错误说明，永不为 null
	 */
	private static String errorMessage(Throwable ex) {
		String hinted = null;
		for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
			String message = cause.getMessage();
			if (message != null && message.contains(LocalModelProtocol.ATTACHMENT_UNAVAILABLE_HINT)) {
				hinted = message.trim();
			}
			if (cause.getCause() == cause) {
				break;
			}
		}
		return hinted != null ? hinted : rootMessage(ex);
	}

	// ==================== 工具方法 ====================

	/**
	 * 在地址后追加一个查询参数。
	 *
	 * @param uri   原地址
	 * @param name  参数名
	 * @param value 参数值（会做 URL 编码）
	 * @return 追加参数后的地址
	 */
	static String addQueryParam(String uri, String name, String value) {
		if (uri == null || name == null || value == null) {
			return uri;
		}
		String fragment = "";
		int fragmentIndex = uri.indexOf('#');
		if (fragmentIndex != -1) {
			fragment = uri.substring(fragmentIndex);
			uri = uri.substring(0, fragmentIndex);
		}
		String param = name + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8);
		int queryIndex = uri.indexOf('?');
		if (queryIndex == -1) {
			uri = uri + "?" + param;
		} else if (queryIndex == uri.length() - 1) {
			uri = uri + param;
		} else {
			uri = uri + "&" + param;
		}
		return uri + fragment;
	}

	/**
	 * 把一个能力集合写进连接地址的 {@code model_type} 参数。
	 *
	 * @param uri        服务器地址
	 * @param modelTypes 能力集合
	 * @return 带 {@code model_type} 的地址
	 */
	public static URI addModelType(String uri, Set<ModelType> modelTypes) {
		if (uri == null) {
			return null;
		}
		StringBuilder value = new StringBuilder();
		if (modelTypes != null) {
			for (ModelType type : modelTypes) {
				value.append(type.name().toLowerCase()).append(',');
			}
		}
		String encodedValue = URLEncoder.encode(value.toString(), StandardCharsets.UTF_8);
		String param = "model_type=" + encodedValue;

		String fragment = "";
		int fragmentIndex = uri.indexOf('#');
		if (fragmentIndex != -1) {
			fragment = uri.substring(fragmentIndex);
			uri = uri.substring(0, fragmentIndex);
		}
		int queryIndex = uri.indexOf('?');
		if (queryIndex != -1) {
			if (queryIndex == uri.length() - 1) {
				uri += param;
			} else {
				uri += "&" + param;
			}
		} else {
			uri += "?" + param;
		}
		return URI.create(uri + fragment);
	}

	/**
	 * 创建一个基于 HTTP GET 的健康检查。
	 * <p>
	 * 只要能收到状态码小于 500 的 HTTP 响应就认为本地服务还在：404/401 说明地址或鉴权配错了，
	 * 但服务本身并没有掉线；连接被拒绝、超时、5xx 等才算失败。
	 * </p>
	 *
	 * @param url       健康检查地址，例如 {@code http://127.0.0.1:7860/internal/ping}
	 * @param timeoutMs 连接与读取超时（毫秒），非正数时使用默认值
	 * @return 健康检查实现
	 */
	public static HealthCheck httpHealthCheck(String url, int timeoutMs) {
		if (url == null || url.trim().isEmpty()) {
			throw new IllegalArgumentException("健康检查地址不能为空");
		}
		final URL target;
		try {
			target = new URL(url.trim());
		} catch (MalformedURLException e) {
			throw new IllegalArgumentException("健康检查地址不合法：" + url, e);
		}
		final int timeout = timeoutMs > 0 ? timeoutMs : DEFAULT_HEALTH_CHECK_TIMEOUT_MS;
		return () -> {
			HttpURLConnection conn = null;
			try {
				conn = (HttpURLConnection) target.openConnection();
				conn.setRequestMethod("GET");
				conn.setConnectTimeout(timeout);
				conn.setReadTimeout(timeout);
				conn.setInstanceFollowRedirects(false);
				conn.setUseCaches(false);
				int code = conn.getResponseCode();
				return code > 0 && code < 500;
			} finally {
				if (conn != null) {
					conn.disconnect();
				}
			}
		};
	}
}
