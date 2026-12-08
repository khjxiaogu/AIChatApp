package com.khjxiaogu.aiwuxia.voice;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModel;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient.ProgressReporter;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient.RequestHandler;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient.Response;
import com.khjxiaogu.aiwuxia.modelproxy.ModelGenerationResult;
import com.khjxiaogu.aiwuxia.modelproxy.ModelType;
import com.khjxiaogu.aiwuxia.modelproxy.api.LocalModelCall;
import com.khjxiaogu.aiwuxia.tools.ResourceLock;
import com.khjxiaogu.aiwuxia.tools.ResourceLock.ResourcePermit;
import com.khjxiaogu.aiwuxia.utils.FileUtil;
import com.khjxiaogu.aiwuxia.utils.RemoteUrl;

/**
 * 本地语音合成（TTS）的请求处理器。
 * <p>
 * 本机 TTS 有两种接法，本处理器都支持，并优先使用“主动接入本机”的客户端：
 * </p>
 * <ol>
 *   <li><b>本机 TTS 客户端主动连接</b>：例如 GPT-SoVITS 的 {@code localemp.py}，它以
 *       {@code model_type=audio} 连到本进程的部署通道（{@code /aichat/kh$localModelDeploy}），
 *       收到朗读请求后自己合成，再用
 *       {@code POST /aichat/kh$localModelDeployData?reqid=...&type=mp3} 回传音频。本处理器把请求
 *       按同一 {@code reqid} 转给这条连接，并等它的 HTTP 回调完成；</li>
 *   <li><b>本机 TTS HTTP 服务</b>：把请求 JSON 原样 POST 给 {@code -DttsUrl=http://127.0.0.1:9880}
 *       （也可用环境变量 {@code TTS_URL}），路径 {@code -DttsPath=/}（默认 {@code /}），回传格式
 *       {@code -DttsFormat=mp3}。</li>
 * </ol>
 * <p>
 * HTTP 方式的请求/响应契约与本地模型终端页面（{@code save/localmodel.html} 的“语音合成”卡片）
 * 一致：请求是服务器下发的完整 JSON（{@code chara}、{@code content}、{@code reqid} 等），响应是
 * 原始音频字节，或 JSON（在 {@code data} / {@code audio} / {@code audio_base64} /
 * {@code audioBase64} / {@code base64} 里放 Base64；支持 {@code data:audio/...;base64,} 前缀）。
 * </p>
 * <p>
 * 两种方式都不可用时，请求会以明确错误失败，且 {@link #serviceHealthCheck()} 会把该类型判为不健康，
 * 由 {@link LocalModelClient} 把它从能力集合移除。
 * </p>
 * <p>
 * 两种方式在真正开始合成前都会先申请共享资源锁（{@value #TTS_RESOURCE_AMOUNT} 份）：
 * 生图/视频正在占用本地模型时，朗读请求会在资源锁队列里排队（上报“排队中”），
 * 拿到资源后才下发，避免同时抢显存/算力。
 * </p>
 */
public final class AudioLocalModelHandler {

	/** 本机 TTS 服务默认地址（与本地模型终端页面的占位一致）。 */
	public static final String DEFAULT_TTS_URL = "http://127.0.0.1:9880";
	/** TTS 地址系统属性名。 */
	public static final String URL_PROPERTY = "ttsUrl";
	/** TTS 路径系统属性名。 */
	public static final String PATH_PROPERTY = "ttsPath";
	/** 回传音频格式系统属性名。 */
	public static final String FORMAT_PROPERTY = "ttsFormat";
	/** 连接本机 TTS 的超时。 */
	private static final int CONNECT_TIMEOUT_MS = 5_000;
	/** 等待 TTS 合成的超时；长文本可能较慢。 */
	private static final int READ_TIMEOUT_MS = 120_000;
	/** 朗读合成占用的资源份数：与生图/视频共享资源锁，按 1 份计算。 */
	private static final int TTS_RESOURCE_AMOUNT = 1;
	/** 允许从 JSON 响应里取音频的字段名。 */
	private static final String[] AUDIO_FIELDS = { "data", "audio", "audio_base64", "audioBase64", "base64" };

	private AudioLocalModelHandler() {
	}

	/**
	 * 创建处理器。
	 *
	 * @param lock    与其它本地模型调用共享的资源锁，null 时自建一个容量 {@value #TTS_RESOURCE_AMOUNT} 的锁
	 * @param ttsUrl  本机 TTS 地址，空串表示按 {@code -DttsUrl} / 环境变量
	 * @param ttsPath 请求路径，空值按 {@code /} 处理
	 * @param format  回传格式，空值按 {@code mp3} 处理
	 * @return 请求处理器
	 */
	public static RequestHandler create(ResourceLock lock, String ttsUrl, String ttsPath, String format) {
		final String base = normalizeBase(ttsUrl == null || ttsUrl.trim().isEmpty() ? resolveUrl() : ttsUrl);
		final String path = ttsPath == null || ttsPath.isEmpty() ? "/" : ttsPath;
		final String fallbackFormat = format == null || format.isEmpty() ? "mp3" : format;
		final ResourceLock effectiveLock = lock == null ? new ResourceLock(TTS_RESOURCE_AMOUNT) : lock;
		return new RequestHandler() {
			@Override
			public Response handle(JsonObject request) {
				return AudioLocalModelHandler.handle(request, effectiveLock, base, path, fallbackFormat,
						ProgressReporter.NOOP);
			}

			@Override
			public Response handle(JsonObject request, ProgressReporter progress) {
				return AudioLocalModelHandler.handle(request, effectiveLock, base, path, fallbackFormat, progress);
			}

			@Override
			public long estimateEtaMs(LocalModelCall<?> call) {
				// 本机 TTS 的预计耗时（-DttsEtaMs 可调）
				return Long.getLong("ttsEtaMs", 8000L);
			}
		};
	}

	/**
	 * 是否配置了本机 TTS 地址（{@code -DttsUrl} 或环境变量 {@code TTS_URL}）。
	 *
	 * @return 已配置返回 true
	 */
	public static boolean isConfigured() {
		return !resolveUrl().isEmpty();
	}

	/**
	 * 本机是否有 TTS 客户端主动接入。
	 * <p>
	 * 这类客户端以 {@code model_type=audio} 连到本进程的部署通道（远端服务器或本机网关），
	 * 由它自己合成音频并用 HTTP 回调回传结果；{@link LocalModel#hasOnlineService(ModelType)}
	 * 只统计本进程收到的连接，因此正好表示“本机现在能不能转发朗读请求”。
	 * </p>
	 *
	 * @return 本机有在线的 audio 客户端时返回 true
	 */
	public static boolean hasLocalClient() {
		return LocalModel.hasOnlineService(ModelType.AUDIO);
	}

	/**
	 * 本机当前是否具备提供朗读的能力（已接入的 TTS 客户端，或配置了 HTTP TTS）。
	 * <p>
	 * 供 {@code LocalModelConnectionService} 决定初始能力集合：两者都没有时先不向服务器声明
	 * {@code audio}，避免远端误以为语音可用；之后由 {@link #serviceHealthCheck()} 在本机 TTS
	 * 上线时自动补报。
	 * </p>
	 *
	 * @return 本机 TTS 可用（或至少已配置）时返回 true
	 */
	public static boolean availableLocally() {
		return hasLocalClient() || isConfigured();
	}

	/**
	 * 读取 TTS 地址：系统属性优先，其次环境变量，未配置时为空串。
	 *
	 * @return 原始地址（可能为空）
	 */
	public static String resolveUrl() {
		String value = System.getProperty(URL_PROPERTY, "").trim();
		if (value.isEmpty()) {
			String env = System.getenv("TTS_URL");
			value = env == null ? "" : env.trim();
		}
		return value;
	}

	/** 读取 TTS 请求路径，空值按 {@code /} 处理。 */
	public static String resolvePath() {
		String value = System.getProperty(PATH_PROPERTY, "").trim();
		if (value.isEmpty()) {
			return "/";
		}
		return value.charAt(0) == '/' ? value : "/" + value;
	}

	/** 读取回传格式，空值按 {@code mp3} 处理。 */
	public static String resolveFormat() {
		String value = System.getProperty(FORMAT_PROPERTY, "").trim();
		return value.isEmpty() ? "mp3" : value.toLowerCase();
	}

	/** TTS 健康检查；未配置地址时返回 null。 */
	public static LocalModelClient.HealthCheck healthCheck() {
		String base = normalizeBase(resolveUrl());
		if (base.isEmpty()) {
			return null;
		}
		return LocalModelClient.httpHealthCheck(joinUrl(base, resolvePath()), CONNECT_TIMEOUT_MS);
	}

	/**
	 * audio 能力的健康检查：本机有 TTS 客户端在线，或配置的 HTTP TTS 可达，就算健康。
	 * <p>
	 * 与 {@link #healthCheck()} 不同，本方法永远返回一个检查器：前一种方式是“有没有客户端连上来”，
	 * 后一种是原有的 HTTP 探测。{@link LocalModelClient} 会在连续失败时把 {@code audio} 从能力集合
	 * 移除，并通过能力集合报文告知服务器；本机 TTS 恢复后又会自动加回来，因此远端服务器看到的
	 * 语音能力始终跟随本机真实状态。
	 * </p>
	 *
	 * @return 健康检查，永不为 null
	 */
	public static LocalModelClient.HealthCheck serviceHealthCheck() {
		final LocalModelClient.HealthCheck http = healthCheck();
		return () -> {
			if (hasLocalClient()) {
				return true;
			}
			return http != null && http.isHealthy();
		};
	}

	/** 把一条朗读请求转发给本机 TTS：优先已接入的 TTS 客户端，其次 HTTP TTS。 */
	private static Response handle(JsonObject request, ResourceLock lock, String base, String path,
			String fallbackFormat, ProgressReporter progress) {
		if (!hasLocalClient() && base.isEmpty()) {
			throw new IllegalStateException("本机 TTS 未就绪：没有 model_type=audio 的客户端连接到本机，也没有配置 -D"
					+ URL_PROPERTY);
		}
		// 语音合成与其它本地模型共享资源锁（占 1 份）：等待期间上报排队，拿到锁后再下发
		progress.queued("等待本地语音资源");
		try (ResourcePermit permit = lock.acquire(TTS_RESOURCE_AMOUNT, ProgressReporter.arrivalTimeOf(progress))) {
			if (hasLocalClient()) {
				// 本机 TTS 客户端主动接入了部署通道：请求转给它，音频由它回调完成
				return relay(request, progress);
			}
			return requestHttp(request, base, path, fallbackFormat, progress);
		}
	}

	/**
	 * 把朗读请求转发给主动接入本进程的 TTS 客户端，并等待它的 HTTP 回调。
	 * <p>
	 * 转发走 {@link LocalModel#forward(ModelType, String, JsonObject)} 而不是普通请求：主动接入的
	 * TTS 客户端（例如 GPT-SoVITS 的 {@code localemp.py}）不会上报心跳和排队报文，所以不能套用
	 * 普通请求的 5 分钟超时与排队核对，否则合成稍慢就会被判失败。这里只把请求送出去并等回调，
	 * 任务存活由本连接器每 20 秒发往服务器的心跳负责续期。
	 * <p>
	 * 两种结束方式：合成结束后客户端回传音频；合成失败时它回传统一错误包（{@code type=json}，
	 * {@code {"type":"error","error":{"code":...,"message":...}}}），由服务端解析成任务失败。
	 * 另外连接一旦断开，等待中的任务也会立即判失败，不会无限期挂着。
	 * </p>
	 * </p>
	 * <p>
	 * 回调地址由客户端自己拼（{@code /aichat/kh$localModelDeployData?reqid=...&type=mp3}），本方法只
	 * 注册同一个 {@code reqid} 的本地任务后阻塞等待。请求里强制 {@code stream=false}：分段回调会
	 * 把同一 {@code reqid} 发多次，而服务端只认第一份结果，转发场景只能是整段音频。
	 * </p>
	 *
	 * @param request  服务器下发的朗读请求
	 * @param progress 进度上报
	 * @return 客户端回传的音频
	 */
	private static Response relay(JsonObject request, ProgressReporter progress) {
		String reqid = request.has("reqid") && !request.get("reqid").isJsonNull()
				? request.get("reqid").getAsString().trim()
				: "";
		if (reqid.isEmpty()) {
			throw new IllegalStateException("朗读请求缺少 reqid，无法转发给本机 TTS 客户端");
		}
		JsonObject forwarded = request.deepCopy();
		forwarded.addProperty("type", ModelType.AUDIO.toString());
		forwarded.addProperty("reqid", reqid);
		forceWholeAudio(forwarded);
		// 转发是串行的：还在等上一个任务结束时先报“排队中”，让服务器看到任务活着
		progress.queued("等待本机 TTS 客户端空闲");
		// 接管语义：外部合成服务不回心跳/排队，因此这里无限期等待回调，不设超时、不做检测
		CompletableFuture<ModelGenerationResult> pending = LocalModel.forward(ModelType.AUDIO, reqid, forwarded);
		progress.running("已下发本机 TTS 客户端", Long.getLong("ttsEtaMs", 8000L));
		System.out.println("[TTS-LocalModel] 转发朗读请求到本机 TTS 客户端（接管任务，心跳由本连接器发送）：reqid=" + reqid);
		ModelGenerationResult result;
		try {
			result = pending.get();
		} catch (InterruptedException ex) {
			// 任务被取消：放弃等待并清理本进程里的转发登记，避免留下无人认领的任务
			pending.cancel(true);
			Thread.currentThread().interrupt();
			throw new IllegalStateException("等待本机 TTS 客户端被中断", ex);
		} catch (ExecutionException ex) {
			// 只保留最内层的原因文本：合成服务的错误包（code/message）、连接中断等都在这层，
			// 上层（LocalModelClient）回传服务器时同样取最内层，避免拼接出重复前缀
			Throwable cause = ex.getCause() == null ? ex : ex.getCause();
			String message = cause.getMessage();
			if (message == null || message.trim().isEmpty()) {
				message = "本机 TTS 客户端合成失败（" + cause.getClass().getSimpleName() + "）";
			}
			throw new IllegalStateException(message, cause);
		}
		if (result == null) {
			throw new IllegalStateException("本机 TTS 客户端没有返回音频");
		}
		String format = result.format == null || result.format.trim().isEmpty() ? "mp3" : result.format.trim();
		if (result.isUrlBacked()) {
			// 合成服务把音频放进了对象存储：只把 url + 48 位 id 转回服务器，音频本身不过 WebSocket
			System.out.println("[TTS-LocalModel] 本机 TTS 客户端返回对象存储结果：reqid=" + reqid + " id="
					+ result.fileId + " 大小=" + result.size + "B 格式=" + format + " url="
					+ RemoteUrl.shortUrl(result.url));
			return Response.urlBacked(result.fileId, result.url, format, result.contentType, result.size);
		}
		byte[] data = result.data();
		if (data == null || data.length == 0) {
			throw new IllegalStateException("本机 TTS 客户端没有返回音频");
		}
		System.out.println("[TTS-LocalModel] 本机 TTS 客户端返回音频：reqid=" + reqid + " 大小="
				+ data.length + "B 格式=" + format);
		return new Response(data, format);
	}

	/** 强制整段合成：新协议写在 {@code params.stream}，旧协议写在顶层。 */
	private static void forceWholeAudio(JsonObject request) {
		request.addProperty("stream", false);
		if (request.has("params") && request.get("params").isJsonObject()) {
			request.getAsJsonObject("params").addProperty("stream", false);
		}
	}

	/** 把一条朗读请求 POST 给本机 TTS HTTP 服务，并把音频回传服务器。 */
	private static Response requestHttp(JsonObject request, String base, String path, String fallbackFormat,
			ProgressReporter progress) {
		// 已经拿到资源锁（见 handle）：正式发起请求时进入“执行中”
		progress.running("已下发本机 TTS", Long.getLong("ttsEtaMs", 8000L));
		String target = joinUrl(base, path);
		HttpURLConnection connection = null;
		try {
			connection = (HttpURLConnection) new URL(target).openConnection();
			connection.setRequestMethod("POST");
			connection.setDoOutput(true);
			connection.setDoInput(true);
			connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
			connection.setReadTimeout(READ_TIMEOUT_MS);
			connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
			connection.setRequestProperty("Accept", "*/*");
			try (OutputStream out = connection.getOutputStream()) {
				out.write(request.toString().getBytes(StandardCharsets.UTF_8));
			}
			int code = connection.getResponseCode();
			byte[] body = FileUtil.readAll(code >= 200 && code < 300 ? connection.getInputStream()
					: connection.getErrorStream());
			if (code < 200 || code >= 300) {
				throw new IOException("本机 TTS 返回 HTTP " + code + "：" + preview(body));
			}
			if (body == null || body.length == 0) {
				throw new IOException("本机 TTS 返回空响应");
			}
			String contentType = connection.getContentType() == null ? ""
					: connection.getContentType().toLowerCase();
			if (contentType.contains("json") || isJson(body)) {
				return decodeJson(body, fallbackFormat);
			}
			return new Response(body, sniffFormat(contentType, fallbackFormat));
		} catch (IOException ex) {
			throw new RuntimeException(ex);
		} finally {
			if (connection != null) {
				connection.disconnect();
			}
		}
	}

	/** 从 JSON 响应中取 Base64 音频。 */
	private static Response decodeJson(byte[] body, String fallbackFormat) {
		JsonElement parsed;
		try {
			parsed = JsonParser.parseString(new String(body, StandardCharsets.UTF_8));
		} catch (RuntimeException ex) {
			throw new IllegalArgumentException("本机 TTS 返回的 JSON 无法解析", ex);
		}
		if (parsed == null || !parsed.isJsonObject()) {
			throw new IllegalArgumentException("本机 TTS 返回的不是 JSON 对象");
		}
		JsonObject root = parsed.getAsJsonObject();
		JsonObject dataObject = root.has("data") && root.get("data").isJsonObject()
				? root.getAsJsonObject("data")
				: null;
		JsonObject[] candidates = dataObject == null ? new JsonObject[] { root }
				: new JsonObject[] { root, dataObject };
		for (JsonObject candidate : candidates) {
			for (String field : AUDIO_FIELDS) {
				if (!candidate.has(field) || candidate.get(field).isJsonNull()) {
					continue;
				}
				String value = candidate.get(field).getAsString();
				if (value == null || value.trim().isEmpty()) {
					continue;
				}
				String data = value.trim();
				String format = candidate.has("format") && !candidate.get("format").isJsonNull()
						? candidate.get("format").getAsString()
						: fallbackFormat;
				if (data.regionMatches(true, 0, "data:audio/", 0, 11)) {
					int semicolon = data.indexOf(';');
					int comma = data.indexOf(',');
					if (semicolon > 11 && comma > semicolon) {
						format = data.substring(11, semicolon);
						data = data.substring(comma + 1);
					}
				}
				data = data.replaceAll("\\s+", "");
				try {
					return new Response(Base64.getDecoder().decode(data), format);
				} catch (IllegalArgumentException ex) {
					throw new IllegalArgumentException("本机 TTS 返回的音频不是合法的 Base64", ex);
				}
			}
		}
		throw new IllegalArgumentException("本机 TTS 返回的 JSON 中没有音频字段（支持 " + String.join(" / ",
				AUDIO_FIELDS) + "）");
	}

	/** 根据 Content-Type 猜扩展名，猜不到时用配置值。 */
	private static String sniffFormat(String contentType, String fallback) {
		if (contentType.contains("wav")) {
			return "wav";
		}
		if (contentType.contains("mpeg") || contentType.contains("mp3")) {
			return "mp3";
		}
		if (contentType.contains("ogg")) {
			return "ogg";
		}
		return fallback;
	}

	/** 粗略判断响应体是不是 JSON（TTS 服务可能不返回 Content-Type）。 */
	private static boolean isJson(byte[] body) {
		for (byte value : body) {
			if (value == '{' || value == '[') {
				return true;
			}
			if (value != ' ' && value != '\r' && value != '\n' && value != '\t') {
				return false;
			}
		}
		return false;
	}

	/** 规整地址：补协议、去掉末尾斜杠；空值返回空串。 */
	private static String normalizeBase(String raw) {
		String value = raw == null ? "" : raw.trim();
		if (value.isEmpty()) {
			return "";
		}
		if (!value.startsWith("http://") && !value.startsWith("https://")) {
			value = "http://" + value;
		}
		while (value.endsWith("/")) {
			value = value.substring(0, value.length() - 1);
		}
		return value;
	}

	/** 拼接 base 与路径；路径为空时使用 {@code /}。 */
	private static String joinUrl(String base, String path) {
		if (path == null || path.isEmpty()) {
			return base + "/";
		}
		return base + (path.charAt(0) == '/' ? path : "/" + path);
	}

	/** 只截取错误响应前 200 字，避免日志被大段文本刷屏。 */
	private static String preview(byte[] body) {
		if (body == null) {
			return "";
		}
		String text = new String(body, StandardCharsets.UTF_8);
		return text.length() > 200 ? text.substring(0, 200) : text;
	}
}
