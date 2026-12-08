package com.khjxiaogu.aiwuxia.vision;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModel;
import com.khjxiaogu.aiwuxia.modelproxy.ModelGenerationResult;
import com.khjxiaogu.aiwuxia.utils.HttpRequestBuilder;
import com.khjxiaogu.aiwuxia.utils.JsonConfig;

/**
 * localemp.py（SVS / RVC 歌声转换）的 API 调用集合。
 * <p>
 * 从 {@code mcp.SvsMcp} 中抽出：MCP 只负责工具参数与结果展示，真正拼装 localemp 请求、
 * 注册回调任务并等待回调结果的逻辑集中在这里，由模型侧的 {@link SvsLocalModelHandler} 使用。
 * 聊天进程里的 SVS 工具不再直接访问 localemp，而是统一走 {@link LocalModel} 的 {@code svs}
 * 模型通道，由本类在模型服务进程内完成实际调用。
 * </p>
 * <p>
 * 请求参数按 {@code localemp_api.md}：{@code url}、{@code voice}（兼容旧 {@code timbre}）、
 * {@code reqid}、{@code name}（可选）、{@code pitch}（-24~24）、
 * {@code filter_radius}（兼容旧 {@code filter}，0~7）、{@code protect}（兼容旧 {@code strength}，
 * 0~1）、{@code do_split}（是否伴奏分离，默认 true）。
 * </p>
 * <p>
 * 请求固定带 {@code stream=true}：新版 localemp 会按 SSE 推送 {@code stage} / {@code end} 帧，
 * 每条 stage 帧都带从请求开始算的预计总耗时 {@code eta_total_seconds}。本类把 stage 帧转给调用方，
 * 由 {@link SvsLocalModelHandler} 上报成本地模型进度协议的 {@code eta}，从而在任务中途修正计划耗时。
 * 旧版 localemp 不认识 {@code stream}，会按未知参数忽略并照旧返回一次性纯文本，这里按响应的
 * Content-Type 自动退化，不需要额外开关。
 * </p>
 * <p>
 * 服务地址取构造参数或 {@code -DsvsHost=host:port}，默认 {@value #DEFAULT_HOST}。
 * </p>
 */
public final class SvsApi {

	/** localemp.py 默认地址。 */
	public static final String DEFAULT_HOST = "127.0.0.1:8064";
	/** 等 localemp 回调的超时。 */
	private static final long CALLBACK_TIMEOUT_MINUTES = 5;

	/** localemp.py 地址，形如 {@code 127.0.0.1:8064}。 */
	private final String host;

	/** 使用 {@code -DsvsHost} 或默认地址。 */
	public SvsApi() {
		this(null);
	}

	/**
	 * @param host localemp.py 地址；为空时取 {@code -DsvsHost}，再回落到默认地址
	 */
	public SvsApi(String host) {
		String value = host == null || host.trim().isEmpty()
				? System.getProperty("svsHost", DEFAULT_HOST) : host;
		value = value == null ? "" : value.trim();
		this.host = value.isEmpty() ? DEFAULT_HOST : value;
	}

	/**
	 * localemp 返回了错误文本。
	 * <p>
	 * 消息就是 localemp 的响应内容（例如“音频链接下载失败”），回传给服务器时可以保留；
	 * 原始 HTTP 异常挂在 cause 上，只用于本地日志。
	 * </p>
	 */
	public static final class RemoteErrorException extends RuntimeException {
		private static final long serialVersionUID = 1L;

		RemoteErrorException(String message, Throwable cause) {
			super(message, cause);
		}
	}

	/**
	 * localemp 流式响应的一条 {@code stage} 帧。
	 * <p>
	 * 各阶段的耗时口径不同（下载阶段是下载的总耗时，分离阶段是剩余处理时间），但
	 * {@link #etaTotalMs} 始终是“从请求开始算的预计总耗时”，正好是本地模型进度协议里
	 * {@code eta} 的含义，可以中途直接用新的值覆盖旧估计。
	 * </p>
	 */
	public static final class StageFrame {
		/** 阶段名：{@code download} / {@code separation} / {@code synthesis}。 */
		public final String stage;
		/** 从请求开始算的预计总耗时（毫秒）；帧里没有时 -1。 */
		public final long etaTotalMs;
		/** 预计剩余耗时（毫秒）；帧里没有时 -1。 */
		public final long etaRemainingMs;
		/** 从请求开始到本帧的已处理时间（毫秒）；帧里没有时 -1。 */
		public final long elapsedMs;
		/** 音频时长（秒）；下载完成前为 -1。 */
		public final double audioSeconds;
		/** 下载百分比（0~1）；下载阶段以外或拿不到文件大小时为 -1。 */
		public final double downloadPercent;

		private StageFrame(String stage, long etaTotalMs, long etaRemainingMs, long elapsedMs,
				double audioSeconds, double downloadPercent) {
			this.stage = stage;
			this.etaTotalMs = etaTotalMs;
			this.etaRemainingMs = etaRemainingMs;
			this.elapsedMs = elapsedMs;
			this.audioSeconds = audioSeconds;
			this.downloadPercent = downloadPercent;
		}

		/** 解析一条 stage 帧；没有 {@code stage} 字段时返回 null。 */
		static StageFrame from(JsonObject frame) {
			String stage = JsonConfig.getTrimmed(frame, "stage");
			if (stage.isEmpty()) {
				return null;
			}
			return new StageFrame(stage,
					secondsToMs(frame, "eta_total_seconds"),
					secondsToMs(frame, "eta_remaining_seconds"),
					secondsToMs(frame, "elapsed_seconds"),
					JsonConfig.getDouble(frame, "audio_seconds", -1d),
					JsonConfig.getDouble(frame, "download_percent", -1d));
		}

		/** 秒字段转毫秒；缺字段（负数）返回 -1，0 秒是合法值。 */
		private static long secondsToMs(JsonObject frame, String key) {
			double seconds = JsonConfig.getDouble(frame, key, -1d);
			return seconds < 0 ? -1L : Math.round(seconds * 1000d);
		}
	}

	/** @return 实际使用的 localemp.py 地址 */
	public String getHost() {
		return host;
	}

	/**
	 * 按语义请求调用 localemp.py 并等待回调结果。
	 * <p>
	 * 接受服务器下发的请求 JSON；{@code reqid} 只用于拼装本地回调 ID，避免与服务器已注册的
	 * 等待任务重名。不接收过程进度，只要结果。
	 * </p>
	 *
	 * @param request 语义请求，至少包含 {@code url} 与 {@code voice}/{@code timbre}
	 * @return 转换后的音频
	 * @throws Exception 参数缺失、HTTP 失败、回调超时或回调没有音频
	 */
	public ModelGenerationResult convert(JsonObject request) throws Exception {
		return convert(request, null);
	}

	/**
	 * 按语义请求调用 localemp.py，并把流式 stage 帧转给调用方。
	 *
	 * @param request 语义请求，至少包含 {@code url} 与 {@code voice}/{@code timbre}
	 * @param onStage stage 帧接收方，可为 null
	 * @return 转换后的音频
	 * @throws Exception 参数缺失、HTTP 失败、回调超时或回调没有音频
	 */
	public ModelGenerationResult convert(JsonObject request, Consumer<StageFrame> onStage) throws Exception {
		if (request == null) {
			throw new IllegalArgumentException("missing svs request");
		}
		String url = JsonConfig.getTrimmed(request, "url");
		if (url.isEmpty()) {
			throw new IllegalArgumentException("missing svs url");
		}
		String voice = firstNonEmpty(JsonConfig.getTrimmed(request, "voice"),
				JsonConfig.getTrimmed(request, "timbre"));
		if (voice.isEmpty()) {
			throw new IllegalArgumentException("missing svs voice");
		}
		String name = JsonConfig.getTrimmed(request, "name");
		int pitch = JsonConfig.getInt(request, "pitch", 0);
		int filterRadius = JsonConfig.getInt(request, "filter_radius",
				JsonConfig.getInt(request, "filter", 0));
		double protect = JsonConfig.getDouble(request, "protect",
				JsonConfig.getDouble(request, "strength", 0d));
		boolean doSplit = JsonConfig.getBool(request, "do_split", true);
		return convert(url, voice, name, pitch, filterRadius, protect, doSplit,
				JsonConfig.getTrimmed(request, "reqid"), onStage);
	}

	/**
	 * 调用 localemp.py 并等待回调结果。
	 *
	 * @param url          要转换的音频链接
	 * @param voice        音色（localemp 模型名）
	 * @param name         输出文件名，可为空（为空时不传，使用临时文件）
	 * @param pitch        变调半音
	 * @param filterRadius 中值滤波半径
	 * @param protect      防撕裂保护
	 * @param doSplit      是否执行伴奏分离与合成
	 * @param requestId    服务器请求 ID，仅用于生成本地回调 ID 与日志
	 * @return 转换后的音频
	 * @throws Exception HTTP 失败、回调超时或回调没有音频
	 */
	public ModelGenerationResult convert(String url, String voice, String name, int pitch, int filterRadius,
			double protect, boolean doSplit, String requestId) throws Exception {
		return convert(url, voice, name, pitch, filterRadius, protect, doSplit, requestId, null);
	}

	/**
	 * 调用 localemp.py 并等待回调结果，同时把流式 stage 帧转给调用方。
	 *
	 * @param url          要转换的音频链接
	 * @param voice        音色（localemp 模型名）
	 * @param name         输出文件名，可为空（为空时不传，使用临时文件）
	 * @param pitch        变调半音
	 * @param filterRadius 中值滤波半径
	 * @param protect      防撕裂保护
	 * @param doSplit      是否执行伴奏分离与合成
	 * @param requestId    服务器请求 ID，仅用于生成本地回调 ID 与日志
	 * @param onStage      stage 帧接收方，可为 null
	 * @return 转换后的音频
	 * @throws Exception HTTP 失败、回调超时、流式失败或回调没有音频
	 */
	private ModelGenerationResult convert(String url, String voice, String name, int pitch, int filterRadius,
			double protect, boolean doSplit, String requestId, Consumer<StageFrame> onStage) throws Exception {
		// 必须用独立的本地 reqid：服务器已经用原始 reqid 注册了等待任务，
		// 同一个 key 会把它覆盖，导致 MCP 一直等到超时。
		String localReqid = (requestId == null || requestId.isEmpty() ? "svs" : requestId)
				+ "-svs-" + UUID.randomUUID();
		CompletableFuture<ModelGenerationResult> callback = LocalModel.registerTask(localReqid);
		try {
			StringBuilder query = new StringBuilder("?url=").append(encode(url))
					.append("&voice=").append(encode(voice))
					.append("&reqid=").append(encode(localReqid));
			if (name != null && !name.isEmpty()) {
				query.append("&name=").append(encode(name));
			}
			query.append("&pitch=").append(pitch)
					.append("&filter_radius=").append(filterRadius)
					.append("&protect=").append(protect)
					.append("&do_split=").append(doSplit)
					// 新版 localemp 按 stage 帧持续推送阶段与预计总耗时；旧版按未知参数忽略
					.append("&stream=true");
			HttpRequestBuilder.OpenedConnectionBuilder conn = HttpRequestBuilder.create("http", host)
					.url(query.toString()).get();
			if (conn.isEventStream()) {
				String done = readStages(conn, onStage, callback);
				System.out.println("[SVS] localemp 流式完成" + (done.isEmpty() ? "" : "：" + done));
			} else {
				String response = conn.readString();
				System.out.println("[SVS] localemp 响应：" + response);
			}
		} catch (Exception ex) {
			// HTTP 失败时服务不会回调，主动让等待方结束，避免本地任务一直挂着
			callback.completeExceptionally(ex);
			// 有错误响应体说明 localemp 自己给了原因，可以原样回传；
			// 没有响应体（连接被拒、读超时等）只有本地实现细节，不能带出去
			if (ex instanceof IOException) {
				String remote = ex.getCause() == null ? "" : ex.getMessage();
				if (remote != null) {
					remote = remote.trim();
					// 响应体为空时 HttpURLConnection 的默认消息会带本机地址，不能回传
					if (!remote.isEmpty() && !remote.contains(host)) {
						throw new RemoteErrorException(remote, ex);
					}
				}
			}
			throw ex;
		}
		// localemp 只在回调成功后返回 200，此时本地任务应已由回调完成
		ModelGenerationResult result = callback.get(CALLBACK_TIMEOUT_MINUTES, TimeUnit.MINUTES);
		if (result == null || !result.hasData()) {
			throw new IllegalStateException("local SVS callback returned no audio");
		}
		// 本地 SVS 的回调 type 不可靠：有的实现直接回 type=response，不能拿它当扩展名
		// （否则会生成 .response 文件）。SVS 输出固定是 mp3，这里统一归一化。
		if (isUnknownFormat(result.format)) {
			return withFormat(result, DEFAULT_FORMAT);
		}
		return result;
	}

	/** SVS 输出格式：本地合成固定回传 mp3。 */
	private static final String DEFAULT_FORMAT = "mp3";

	/**
	 * 回调声明的格式是否不可用。
	 * <p>
	 * 空值、{@code response}（旧实现用接口名当 type）以及不是合法扩展名的值都算不可用；
	 * 其余的（例如 mp3、wav）原样保留。
	 * </p>
	 *
	 * @param format 回调声明的格式
	 * @return 不可用时返回 true
	 */
	private static boolean isUnknownFormat(String format) {
		if (format == null) {
			return true;
		}
		String value = format.trim();
		if (value.isEmpty() || "response".equalsIgnoreCase(value)) {
			return true;
		}
		return !value.matches("[0-9A-Za-z]{1,16}");
	}

	/**
	 * 复制结果并替换格式，保留 url/id 结果的其余信息。
	 *
	 * @param source 原结果
	 * @param format 新格式
	 * @return 替换格式后的结果
	 */
	private static ModelGenerationResult withFormat(ModelGenerationResult source, String format) {
		if (source.isUrlBacked()) {
			return ModelGenerationResult.redirect(source.fileId, source.url, format, source.contentType,
					source.size, source.storageTokens);
		}
		byte[] data = source.bodyData != null ? source.bodyData : source.data();
		return new ModelGenerationResult(data, format);
	}

	/**
	 * 读取 localemp 的 SSE {@code stage} / {@code end} 帧。
	 * <p>
	 * 每条 stage 帧交给 {@code onStage}（展示与耗时上报失败都不影响转换）；读到 {@code end}
	 * 帧即结束，{@code ok=false} 会转成 {@link RemoteErrorException} 保留 localemp 自己的错误
	 * 文本。流在 {@code end} 之前关闭时，如果音频回调已经到达仍按成功处理，否则报错，避免把
	 * 断流当成正常结束。
	 * </p>
	 *
	 * @param conn     已打开的连接（Content-Type 是 {@code text/event-stream}）
	 * @param onStage  stage 帧接收方，可为 null
	 * @param callback 正在等待音频回调的任务
	 * @return 成功时 {@code end} 帧的说明文本，可为空
	 * @throws IOException 读取失败，或流在 end 帧之前结束且回调还没有结果
	 */
	private static String readStages(HttpRequestBuilder.OpenedConnectionBuilder conn,
			Consumer<StageFrame> onStage, CompletableFuture<ModelGenerationResult> callback) throws IOException {
		final boolean[] ended = { false };
		final RuntimeException[] failure = { null };
		final String[] message = { "" };
		conn.readSSE((event, data) -> {
			JsonObject frame;
			try {
				frame = JsonParser.parseString(data).getAsJsonObject();
			} catch (RuntimeException ex) {
				// 坏帧不影响任务：localemp 的帧都是单行 JSON，解析不了就跳过
				return true;
			}
			String type = JsonConfig.getTrimmed(frame, "type");
			if ("end".equals(type)) {
				ended[0] = true;
				if (JsonConfig.getBool(frame, "ok", true)) {
					message[0] = JsonConfig.getTrimmed(frame, "message");
				} else {
					failure[0] = new RemoteErrorException(endError(frame), null);
				}
				return false;
			}
			if ("stage".equals(type) && onStage != null) {
				StageFrame stage = StageFrame.from(frame);
				if (stage != null) {
					try {
						onStage.accept(stage);
					} catch (Throwable t) {
						// 只是展示与估算，上报失败不能影响转换
						t.printStackTrace();
					}
				}
			}
			return true;
		});
		if (failure[0] != null) {
			throw failure[0];
		}
		if (!ended[0] && !callback.isDone()) {
			throw new IOException("localemp 流式响应在 end 帧之前结束");
		}
		return message[0];
	}

	/** end 帧里的错误文本；没有时给一句通用说明。 */
	private static String endError(JsonObject frame) {
		String error = JsonConfig.getTrimmed(frame, "error");
		return error.isEmpty() ? "本地变声失败" : error;
	}

	private static String firstNonEmpty(String first, String second) {
		return first != null && !first.isEmpty() ? first : second == null ? "" : second;
	}

	private static String encode(String value) throws IOException {
		return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8.name());
	}
}
