package com.khjxiaogu.aiwuxia.vision;

import java.io.IOException;
import java.util.Base64;
import java.util.List;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.khjxiaogu.aiwuxia.modelproxy.AttachmentFetcher;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelEta;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient.ProgressReporter;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient.RequestHandler;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient.Response;
import com.khjxiaogu.aiwuxia.modelproxy.api.AttachmentRef;
import com.khjxiaogu.aiwuxia.modelproxy.api.H3Params;
import com.khjxiaogu.aiwuxia.modelproxy.api.LocalModelCall;
import com.khjxiaogu.aiwuxia.modelproxy.api.LocalModelCodec;
import com.khjxiaogu.aiwuxia.modelproxy.cache.LocalModelFileCache;
import com.khjxiaogu.aiwuxia.tools.ResourceLock;
import com.khjxiaogu.aiwuxia.tools.ResourceLock.ResourcePermit;
import com.khjxiaogu.aiwuxia.utils.JsonConfig;

/**
 * MiniMax H3（本地 ComfyUI）的请求处理器。
 * <p>
 * 只负责“把服务器请求翻译成 ComfyUI 调用”，不再持有网络连接；连接、重连、进度上报由
 * {@link LocalModelClient} 统一管理。资源锁按 H3 规则使用：int8 / NVFP4 两个档位都固定占用
 * {@value H3VideoApi#INT8_RESOURCE_AMOUNT} 份（默认总容量 14 份，等于独占）；Foley 配音固定占
 * {@value #FOLEY_RESOURCE_AMOUNT} 份。
 * </p>
 */
public final class H3LocalModelHandler {

	/** H3 生视频的最低资源要求。 */
	public static final int MIN_RESOURCE_AMOUNT = H3VideoApi.MIN_RESOURCE_AMOUNT;
	/** Foley 配音固定占用的资源份数。 */
	public static final int FOLEY_RESOURCE_AMOUNT = 10;
	/** 未传入资源锁时自建锁的容量：至少要能容纳 H3 档位的固定占用（14 份）。 */
	private static final int FALLBACK_LOCK_CAPACITY = 14;
	/** ComfyUI 健康检查路径（与 Qwen 共用同一个进程）。 */
	private static final String HEALTH_PATH = "/queue";
	/** ComfyUI 生成可能较慢，探活超时放宽。 */
	private static final int HEALTH_TIMEOUT_MS = 10_000;
	/** 视频生成 ETA 的安全系数：理论计算时间 × 1.15。 */
	private static final double VIDEO_ETA_SAFETY_FACTOR = 1.15d;
	/** 视频生成 ETA 默认额外增加的余量：30 秒（只影响预计时间，不影响计费）。 */
	private static final long DEFAULT_VIDEO_ETA_EXTRA_MS = 30_000L;

	/** 读取视频生成 ETA 的额外余量，可用 {@code -Dh3EtaExtraMs} 调整，0 表示不加。 */
	private static long videoEtaExtraMs() {
		String raw = System.getProperty("h3EtaExtraMs", "").trim();
		if (raw.isEmpty()) {
			return DEFAULT_VIDEO_ETA_EXTRA_MS;
		}
		try {
			long value = Long.parseLong(raw);
			return value >= 0L ? value : DEFAULT_VIDEO_ETA_EXTRA_MS;
		} catch (NumberFormatException ex) {
			return DEFAULT_VIDEO_ETA_EXTRA_MS;
		}
	}

	private H3LocalModelHandler() {
	}

	/** 把请求里的媒体字段解析成 ComfyUI 需要的字节。 */
	@FunctionalInterface
	private interface MediaReader {
		/**
		 * 读取一个媒体字段。
		 *
		 * @param field       字段名（{@code first_frame} / {@code video} 等）
		 * @param defaultName 没有文件名时使用的默认名
		 * @return 媒体；字段不存在时返回 null
		 * @throws IOException 拉取附件失败
		 */
		H3VideoApi.InputImage read(String field, String defaultName) throws IOException;
	}

	/**
	 * 创建处理器。
	 *
	 * @param lock    与其它本地模型共享的资源锁，null 时新建一个容量 {@value #FALLBACK_LOCK_CAPACITY} 的锁
	 * @param baseUrl ComfyUI 地址，空串表示按系统属性/环境变量/默认地址
	 * @return 请求处理器
	 */
	public static RequestHandler create(ResourceLock lock, String baseUrl) {
		final ResourceLock effectiveLock = lock == null ? new ResourceLock(FALLBACK_LOCK_CAPACITY) : lock;
		final String resolvedBaseUrl = H3VideoApi.resolveBaseUrl(baseUrl);
		return new RequestHandler() {
			@Override
			public Response handle(JsonObject request) {
				return H3LocalModelHandler.handle(request, legacyMedia(request), effectiveLock, resolvedBaseUrl,
						ProgressReporter.NOOP);
			}

			@Override
			public Response handle(JsonObject request, ProgressReporter progress) {
				return H3LocalModelHandler.handle(request, legacyMedia(request), effectiveLock, resolvedBaseUrl,
						progress);
			}

			@Override
			public Response handle(LocalModelCall<?> call, ProgressReporter progress, AttachmentFetcher fetcher) {
				return H3LocalModelHandler.handleTyped(call, effectiveLock, resolvedBaseUrl, progress, fetcher);
			}

			@Override
			public long estimateEtaMs(LocalModelCall<?> call) {
				// 按动作估算：截帧/读时长 15s、配音 5min、视频生成按理论计算时间动态算出
				try {
					return requestEtaMs(LocalModelCodec.encodeLegacyJson(call));
				} catch (RuntimeException ex) {
					return 0L;
				}
			}
		};
	}

	/**
	 * 本次 H3 请求的预计总耗时（毫秒）。
	 * <p>
	 * 截帧、读时长、配音按动作取各自的配置；视频生成按
	 * {@link H3VideoUsage#estimateSeconds} 的理论计算时间 × 1.15 动态算出。
	 * </p>
	 */
	private static long requestEtaMs(JsonObject request) {
		String action = JsonConfig.getTrimmed(request, "action");
		if ("extract_frame".equals(action)) {
			return LocalModelEta.resolve(15_000L, LocalModelEta.propertyName("h3", "extract_frame"),
					"h3FrameEtaMs");
		}
		if ("video_duration".equals(action)) {
			return LocalModelEta.resolve(15_000L, LocalModelEta.propertyName("h3", "video_duration"),
					"h3FrameEtaMs");
		}
		if ("foley".equals(action) || "foley_segment".equals(action)) {
			return LocalModelEta.resolve(300_000L, LocalModelEta.propertyName("h3", action), "h3FoleyEtaMs");
		}
		H3VideoApi.ModelTier tier = H3VideoApi.ModelTier.fromString(JsonConfig.getTrimmed(request, "model"));
		int steps = JsonConfig.getInt(request, "steps", tier.defaultSteps());
		boolean sparse = JsonConfig.getBool(request, "sparse", true);
		int width = JsonConfig.getInt(request, "width", 864);
		int height = JsonConfig.getInt(request, "height", 480);
		double seconds = JsonConfig.getDouble(request, "seconds", 5d);
		String prompt = JsonConfig.getTrimmed(request, "prompt");
		return videoEtaMs(width, height, seconds, steps, sparse, tier, prompt);
	}

	/** 旧报文的媒体解析器：直接读 JSON 里的 Base64。 */
	private static MediaReader legacyMedia(JsonObject request) {
		return (field, defaultName) -> readMedia(request, field, defaultName);
	}

	/** 类型化调用的入口：媒体字段是附件 id，按需向服务端拉取。 */
	private static Response handleTyped(LocalModelCall<?> call, ResourceLock lock, String baseUrl,
			ProgressReporter progress, AttachmentFetcher fetcher) {
		H3Params params = call.requireParams(H3Params.class);
		JsonObject request = LocalModelCodec.encodeLegacyJson(call);
		MediaReader media = (field, defaultName) -> readAttachment(call, request, field, defaultName, fetcher);
		return handle(request, media, lock, baseUrl, progress);
	}

	/** 类型化调用：把附件 id 解析成媒体字节。 */
	private static H3VideoApi.InputImage readAttachment(LocalModelCall<?> call, JsonObject request, String field,
			String defaultName, AttachmentFetcher fetcher) throws IOException {
		String id = JsonConfig.getString(request, field);
		if (id == null || id.isEmpty()) {
			return null;
		}
		AttachmentRef ref = call.attachment(id);
		if (ref == null) {
			throw new IOException("缺少附件：" + id);
		}
		if (fetcher == null) {
			throw new IOException("没有附件拉取器：" + id);
		}
		byte[] data = fetcher.fetch(call.reqid, ref);
		String filename = ref.filename == null || ref.filename.isEmpty() ? defaultName : ref.filename;
		return new H3VideoApi.InputImage(data, filename);
	}

	/** ComfyUI 健康检查（与 Qwen 同一个进程）。 */
	public static LocalModelClient.HealthCheck healthCheck(String baseUrl) {
		return LocalModelClient.httpHealthCheck(H3VideoApi.resolveBaseUrl(baseUrl) + HEALTH_PATH,
				HEALTH_TIMEOUT_MS);
	}

	/**
	 * 处理一次视频请求：占用资源锁 → 调 ComfyUI → 把 mp4 编码成 JSON。
	 * <p>
	 * 等待资源锁期间上报 {@code queued}（排队）；请求正式下发给 ComfyUI 时上报 {@code running}
	 * （执行中），生成各阶段再附带进度，服务端据此延长任务超时。错误通过 {@code error} 字段回传，
	 * 便于工具端展示真实原因。
	 * </p>
	 */
	private static Response handle(JsonObject request, MediaReader media, ResourceLock lock, String baseUrl,
			ProgressReporter progress) {
		H3VideoApi.ModelTier tier = H3VideoApi.ModelTier.fromString(JsonConfig.getTrimmed(request, "model"));
		int steps = JsonConfig.getInt(request, "steps", tier.defaultSteps());
		boolean sparse = JsonConfig.getBool(request, "sparse", true);
		// 视频 MCP 一律禁用音频；请求显式打开时也只按 false 处理
		boolean audio = false;
		String action = JsonConfig.getTrimmed(request, "action");
		progress.queued("等待本地模型资源");
		long queuedAt = System.currentTimeMillis();
		ResourcePermit permit = null;
		try {
			// Foley 配音固定占 10 份；int8 / NVFP4 两个档位都固定占 14 份
			// （默认锁容量也是 14，因此 H3 任务期间独占全部资源）；
			// resourceAmount 为 0 的档位（保留给将来）退回“至少 8 份后占满剩余”的旧规则
			long arrival = ProgressReporter.arrivalTimeOf(progress);
			permit = ("foley".equals(action) || "foley_segment".equals(action))
					? lock.acquire(FOLEY_RESOURCE_AMOUNT, arrival)
					: tier.resourceAmount() > 0
							? lock.acquire(tier.resourceAmount(), arrival)
							: lock.acquireAtLeast(MIN_RESOURCE_AMOUNT, arrival);
			if (request.has("reqid")) {
				System.out.println("[H3-LocalModel] 已获取资源锁（排队 "
						+ (System.currentTimeMillis() - queuedAt) + "ms，占用 " + permit.amount() + " 份）reqid="
						+ request.get("reqid").getAsString());
			}
			H3VideoApi api = new H3VideoApi(baseUrl).setModelTier(tier).setSteps(steps).setSparse(sparse)
					.setAudioEnabled(audio);
			api.setProgressListener(progress::progress);
			if (!action.isEmpty() && !"video".equals(action) && !"text2video".equals(action)
					&& !"image2video".equals(action) && !"extract_frame".equals(action)
					&& !"video_duration".equals(action) && !"foley".equals(action)
					&& !"foley_segment".equals(action)) {
				throw new IllegalArgumentException("unknown h3 action: " + action);
			}
			if ("extract_frame".equals(action)) {
				// 视频截帧：上传视频 → LoadVideo/ImageFromBatch → 返回 png
				H3VideoApi.InputImage video = media.read("video", "frame.mp4");
				int frame = JsonConfig.getInt(request, "frame", 0);
				// 截帧与视频生成是不同 API，可分别配置预计耗时
				progress.running("已下发 ComfyUI", requestEtaMs(request));
				H3VideoApi.ImageResult image = api.extractFrameUnlocked(video, frame);
				return new Response(image.data, "png");
			}
			if ("video_duration".equals(action)) {
				// 只读视频时长，供视频配音计费；返回 JSON 文本
				H3VideoApi.InputImage video = media.read("video", "video.mp4");
				// 只读时长，通常比生成快得多；单独给 video_duration 留覆盖项
				progress.running("已下发 ComfyUI", requestEtaMs(request));
				double duration = api.probeVideoDuration(video);
				JsonObject result = new JsonObject();
				result.addProperty("duration", duration);
				return new Response(result.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8), "json");
			}
			if ("foley".equals(action) || "foley_segment".equals(action)) {
				// HunyuanVideo-Foley 视频配音：整段或局部
				String foleyPrompt = JsonConfig.getTrimmed(request, "prompt");
				if (foleyPrompt.isEmpty()) {
					throw new IllegalArgumentException("missing foley prompt");
				}
				H3VideoApi.InputImage video = media.read("video", "video.mp4");
				String negative = JsonConfig.getTrimmed(request, "negative");
				// foley / foley_segment 是不同 API：段式配音可能比整段快，可分别配置
				progress.running("已下发 ComfyUI", requestEtaMs(request));
				H3VideoApi.FoleyResult result;
				if ("foley_segment".equals(action)) {
					double start = JsonConfig.getDouble(request, "start", 0d);
					double length = JsonConfig.getDouble(request, "length", 0d);
					result = api.foleySegment(video, start, length, foleyPrompt,
							negative.isEmpty() ? null : negative, true);
				} else {
					result = api.foley(video, foleyPrompt,
							negative.isEmpty() ? null : negative, true);
				}
				if (result.video != null && result.video.data != null && result.video.data.length > 0) {
					// 时长从 foley 图的 PreviewAny(10) 节点读取，随结果格式一起回传，避免再调一次 API
					String format = result.duration > 0d
							? String.format(java.util.Locale.ROOT, "mp4;duration=%.3f", result.duration)
							: "mp4";
					return new Response(result.video.data, format);
				}
				throw new IllegalStateException("ComfyUI 没有返回配音视频");
			}
			String prompt = JsonConfig.getTrimmed(request, "prompt");
			if (prompt.isEmpty()) {
				throw new IllegalArgumentException("missing h3 prompt");
			}
			int width = JsonConfig.getInt(request, "width", 864);
			int height = JsonConfig.getInt(request, "height", 480);
			double seconds = JsonConfig.getDouble(request, "seconds", 5d);
			int frames = JsonConfig.getInt(request, "frames", H3VideoApi.snapFrames(seconds));
			long seed = JsonConfig.getLong(request, "seed", H3VideoApi.randomSeed());
			H3VideoApi.InputImage firstFrame = media.read("first_frame", "frame.png");
			H3VideoApi.InputImage lastFrame = media.read("last_frame", "frame.png");
			H3VideoApi.InputImage firstVideo = media.read("first_video", "first.mp4");
			H3VideoApi.InputImage lastVideo = media.read("last_video", "last.mp4");
			int firstStart = JsonConfig.getInt(request, "first_start", 0);
			int firstLength = JsonConfig.getInt(request, "first_length", 0);
			int lastStart = JsonConfig.getInt(request, "last_start", 0);
			int lastLength = JsonConfig.getInt(request, "last_length", 0);
			H3VideoApi.VideoResult chosen;
			if (firstFrame != null && firstVideo != null) {
				throw new IllegalArgumentException("首帧不能同时提供图片和视频");
			}
			if (lastFrame != null && lastVideo != null) {
				throw new IllegalArgumentException("尾帧不能同时提供图片和视频");
			}
			boolean hasFirst = firstFrame != null || firstVideo != null;
			boolean hasLast = lastFrame != null || lastVideo != null;
			if (hasLast && !hasFirst) {
				throw new IllegalArgumentException("提供尾帧时必须同时提供首帧");
			}
			// 视频生成的预计总耗时按理论计算时间 × 1.15 动态算出，两个分支共用
			long etaMs = requestEtaMs(request);
			if (firstVideo != null || lastVideo != null) {
				// 视频生视频：首/尾可分别是图片或视频，由 h3-clips 工作流在 ComfyUI 内取帧/拼接
				progress.running("已下发 ComfyUI", etaMs);
				H3VideoApi.H3Output output = api.videoFromSources(prompt, width, height, frames, seed,
						firstFrame, firstVideo, firstStart, firstLength,
						lastFrame, lastVideo, lastStart, lastLength, true);
				chosen = output.stitched != null ? output.stitched : firstVideo(output.videos);
			} else {
				// 纯图片首尾帧：普通 H3 图生视频
				progress.running("已下发 ComfyUI", etaMs);
				chosen = firstVideo(api.video(prompt, width, height, frames, seed, firstFrame, lastFrame, true));
			}
			// 结果直接回传 mp4 原始字节：由连接器按二进制分块发送，不再包成 Base64 的 JSON
			if (chosen != null && chosen.data != null && chosen.data.length > 0) {
				return new Response(chosen.data, "mp4");
			}
			throw new IllegalStateException("ComfyUI 没有返回视频文件");
		} catch (Throwable ex) {
			// 参数错误、资源锁容量不足、ComfyUI 失败等：放进 error 字段回传，
			// 否则上层只会上报 “handler error”，工具端看不到真实原因
			JsonObject error = new JsonObject();
			error.addProperty("error", message(ex));
			return new Response(error.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8), "json");
		} finally {
			if (permit != null) {
				permit.release();
			}
		}
	}

	/**
	 * 视频生成的预计总耗时（毫秒）：理论计算时间 × {@value #VIDEO_ETA_SAFETY_FACTOR} + 额外余量。
	 * <p>
	 * 理论计算时间与计费口径一致，取自 {@link H3VideoUsage#estimateSeconds}：按档位系数、
	 * 分辨率、时长、采样步数与文本 token 推算“权重加载 + 文本编码 + 采样 + VAE 解码”的总和。
	 * 再乘 1.15 的安全系数，并额外加 {@value #DEFAULT_VIDEO_ETA_EXTRA_MS} 毫秒（默认 30 秒，
	 * {@code -Dh3EtaExtraMs} 可调），覆盖排队抖动、冷缓存与显存回收后的重新加载等偏差。
	 * 额外余量只影响预计时间，不参与计费（计费仍用 {@link H3VideoUsage}）。
	 * 显式配置仍然优先（{@code -Dh3VideoEtaMs} → {@code -Dh3EtaMs}），便于按机器实测校准。
	 * </p>
	 * <p>
	 * 只用于视频生成（int8 / NVFP4 两个档位都走这里）；Foley 配音、截帧、读时长不走本方法。
	 * </p>
	 *
	 * @param width   画面宽（32 的倍数）
	 * @param height  画面高（32 的倍数）
	 * @param seconds 目标时长（秒）
	 * @param steps   采样步数
	 * @param sparse  稀疏注意力开关（公式已按目标运行配置拟合，仅保留兼容）
	 * @param tier    主模型档位
	 * @param prompt  提示词，用于估算文本 token（决定文本编码耗时）
	 * @return 预计总耗时（毫秒，至少 1）
	 */
	private static long videoEtaMs(int width, int height, double seconds, int steps, boolean sparse,
			H3VideoApi.ModelTier tier, String prompt) {
		double theoreticalSeconds = H3VideoUsage.estimateSeconds(width, height, seconds, steps, sparse, tier,
				H3VideoUsage.textTokens(prompt), H3VideoUsage.diskMbps());
		long etaMs = (long) Math.ceil(theoreticalSeconds * VIDEO_ETA_SAFETY_FACTOR * 1000d) + videoEtaExtraMs();
		return LocalModelEta.resolve(etaMs, LocalModelEta.propertyName("h3", "video"), "h3EtaMs");
	}

	/** 取第一个有数据的视频结果。 */
	private static H3VideoApi.VideoResult firstVideo(List<H3VideoApi.VideoResult> videos) {
		if (videos != null) {
			for (H3VideoApi.VideoResult video : videos) {
				if (video != null && video.data != null && video.data.length > 0) {
					return video;
				}
			}
		}
		return null;
	}

	/** 取最内层异常的描述，便于回传给工具端。 */
	private static String message(Throwable ex) {
		Throwable cause = ex;
		while (cause != null && cause.getCause() != null && cause.getCause() != cause) {
			cause = cause.getCause();
		}
		if (cause == null) {
			return "unknown h3 error";
		}
		String message = cause.getMessage();
		return message == null || message.trim().isEmpty() ? cause.getClass().getSimpleName() : message;
	}

	/** 读取请求里的媒体（图片/视频，Base64 解码）。 */
	private static H3VideoApi.InputImage readMedia(JsonObject request, String field, String defaultName) {
		JsonElement element = request.get(field);
		if (element == null || !element.isJsonObject()) {
			return null;
		}
		JsonObject image = element.getAsJsonObject();
		String data = JsonConfig.getTrimmed(image, "data");
		if (data.isEmpty()) {
			return null;
		}
		String filename = JsonConfig.getTrimmed(image, "filename");
		byte[] bytes;
		try {
			bytes = Base64.getDecoder().decode(data);
		} catch (IllegalArgumentException ex) {
			throw new IllegalArgumentException("invalid h3 " + field + " data", ex);
		}
		// 输入文件也写入部署侧缓存（内容寻址，重复内容不会重复写），
		// 下次再拿到同一份输入时本地就有副本，不必重新落盘
		LocalModelFileCache cache = LocalModelFileCache.shared();
		if (cache != null) {
			LocalModelFileCache.StoreResult stored = cache.store(bytes);
			if (stored != null) {
				System.out.println("[LocalModelCache] 内联输入缓存：" + (stored.created ? "新写入" : "命中已存在")
						+ " key=" + stored.key.substring(0, 12) + "… 大小=" + bytes.length + "B");
			}
		}
		return new H3VideoApi.InputImage(bytes, filename.isEmpty() ? defaultName : filename);
	}

}
