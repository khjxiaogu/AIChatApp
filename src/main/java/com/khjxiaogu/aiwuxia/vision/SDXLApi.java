package com.khjxiaogu.aiwuxia.vision;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Iterator;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.khjxiaogu.aiwuxia.modelproxy.api.SdxlAction;
import com.khjxiaogu.aiwuxia.modelproxy.api.SdxlParams;
import com.khjxiaogu.aiwuxia.utils.HttpRequestBuilder;
import com.khjxiaogu.aiwuxia.utils.JsonBuilder;

/**
 * Stable Diffusion WebUI（SDXL）的 API 调用集合。
 * <p>
 * 与 H3 / Qwen 的处理器同一套架构：<b>服务器只下发 {@link SdxlParams} 语义参数</b>，
 * <b>真正的 SD WebUI 调用在本地模型客户端执行</b>（{@link SDXLLocalModelHandler}，
 * 浏览器端由 {@code save/localmodel.html} / {@code save/painter-local.html} 实现同样规则）。
 * </p>
 * <p>
 * 参考图以附件形式存放在服务器，接收端先拉取字节，再由本类编码成 SD WebUI 需要的 Base64；
 * 服务器直连模式（{@code mcp.SDXLMcp#localChannel}）也用同一个 {@link #dispatch}。
 * </p>
 */
public final class SDXLApi {

	/** WD1.4 反推模型名。 */
	private static final String TAGGER_MODEL = "wd-v1-4-moat-tagger.v2";

	/** “原比例”的目标像素总量：与内置尺寸（1920×1080 等，约 207 万像素）一致。 */
	private static final long ORIGINAL_TARGET_PIXELS = 1920L * 1080L;
	/** “原比例”换算后的边长对齐：与内置尺寸一致，按 8 对齐（1920×1080 的 1080 即为 8 的倍数）。 */
	private static final int ORIGINAL_SIZE_ALIGN = 8;

	/**
	 * SD WebUI 请求端点：入参是 SD WebUI 的路径与请求体，出参是解析好的响应 JSON。
	 */
	@FunctionalInterface
	public interface Endpoint {
		/**
		 * 向 SD WebUI 发一次 POST。
		 *
		 * @param path    SD WebUI 路径，例如 {@code /sdapi/v1/txt2img}
		 * @param payload 请求体 JSON 文本
		 * @return 解析好的响应 JSON
		 * @throws IOException 连接失败或响应无法解析
		 */
		JsonObject request(String path, String payload) throws IOException;
	}

	/** 只用静态方法，不允许实例化。 */
	private SDXLApi() {
	}

	/**
	 * 直接访问 SD WebUI 的端点。
	 *
	 * @param baseUrl SD WebUI 地址，例如 {@code 127.0.0.1:7860}（可带 http/https 前缀）
	 * @return 端点实现
	 */
	public static Endpoint direct(String baseUrl) {
		String value = baseUrl == null ? "" : baseUrl.trim();
		if (value.isEmpty()) {
			throw new IllegalStateException("未配置 SD WebUI 地址（-DsdwebuiUrl）");
		}
		String scheme = "http";
		if (value.regionMatches(true, 0, "https://", 0, 8)) {
			scheme = "https";
			value = value.substring(8);
		} else if (value.regionMatches(true, 0, "http://", 0, 7)) {
			value = value.substring(7);
		}
		while (value.endsWith("/")) {
			value = value.substring(0, value.length() - 1);
		}
		final String host = value;
		final String protocol = scheme;
		return (path, payload) -> HttpRequestBuilder.create(protocol, host)
				.header("Accept", "application/json")
				.header("Content-Type", "application/json; utf-8")
				.url(path)
				.post()
				.send(payload == null ? "" : payload)
				.readJson();
	}

	/**
	 * 执行一次 SDXL 调用，返回结果字节。
	 * <p>
	 * 图片类动作返回图片字节（PNG/JPEG），{@link SdxlAction#INTERROGATE} 返回提示词 JSON 的
	 * UTF-8 字节。参考图来自附件：{@code imageBytes} 非空时编码成 Base64，
	 * 否则 {@code params.image} 视为链接或已是 Base64 的兜底值。
	 * 宽高为 {@code 0} 表示“原比例”，在这里按参考图宽高比换算具体尺寸。
	 * </p>
	 *
	 * @param params     SDXL 参数
	 * @param imageBytes 参考图字节（从附件拉取），可为 null
	 * @param endpoint   SD WebUI 端点
	 * @return 结果字节
	 * @throws IOException SD WebUI 调用失败或没有返回图片
	 */
	public static byte[] dispatch(SdxlParams params, byte[] imageBytes, Endpoint endpoint) throws IOException {
		if (params == null) {
			throw new IllegalArgumentException("SDXL 参数为空");
		}
		params.validate();
		String image = imageBytes == null ? params.image : Base64.getEncoder().encodeToString(imageBytes);
		// 宽高为 0 表示“原比例”：在拿到参考图的执行端按参考图宽高比换算具体尺寸
		int width = params.width;
		int height = params.height;
		if (params.action != SdxlAction.INTERROGATE && (width <= 0 || height <= 0)) {
			int[] size = originalRatioSize(imageBytes, image);
			width = size[0];
			height = size[1];
		}
		if (params.action == SdxlAction.TXT2IMG) {
			return requireImage(generateImage(params.prompt, params.negativePrompt, params.steps, width, height,
					endpoint));
		}
		if (params.action == SdxlAction.IMG2IMG) {
			return requireImage(generateImage2Image(image, params.prompt, params.negativePrompt, params.steps,
					width, height, (float) params.denoising, endpoint));
		}
		if (params.action == SdxlAction.REGIONAL) {
			if (image == null || image.isEmpty()) {
				return requireImage(generateRegionalImage(params.prompt, params.negativePrompt, params.steps,
						width, height, params.isRow, params.ratio, endpoint));
			}
			return requireImage(generateRegionalImage2Image(image, params.prompt, params.negativePrompt, params.steps,
					width, height, params.isRow, params.ratio, (float) params.denoising, endpoint));
		}
		if (params.action == SdxlAction.INTERROGATE) {
			if (image == null || image.isEmpty()) {
				throw new IOException("反推提示词需要参考图");
			}
			return interrogate(image, endpoint).toString().getBytes(StandardCharsets.UTF_8);
		}
		throw new IllegalArgumentException("未知的 SDXL 动作：" + params.action);
	}

	/** 图片结果为空时按失败处理，避免把 null 回传给服务器。 */
	private static byte[] requireImage(byte[] image) throws IOException {
		if (image == null || image.length == 0) {
			throw new IOException("SD WebUI 没有返回图片");
		}
		return image;
	}

	/**
	 * 按参考图的宽高比换算生成尺寸（“原比例”）。
	 * <p>
	 * 参数里的宽高为 {@code 0} 时由执行端调用：先把像素总量缩放到与内置尺寸相近
	 * （约 {@value #ORIGINAL_TARGET_PIXELS}），再将宽高对齐到 {@value #ORIGINAL_SIZE_ALIGN} 的倍数。
	 * </p>
	 *
	 * @param imageBytes 已拉取的参考图字节，可为 null
	 * @param image      参数里的参考图取值（Base64 / data URL 兜底），可为 null
	 * @return {@code {宽, 高}}
	 * @throws IOException 参考图缺失、与内置尺寸无法解析
	 */
	private static int[] originalRatioSize(byte[] imageBytes, String image) throws IOException {
		byte[] data = imageBytes;
		if (data == null || data.length == 0) {
			data = base64Image(image);
		}
		if (data == null || data.length == 0) {
			throw new IOException("原比例需要可读取的参考图");
		}
		int[] source = imageSize(data);
		double scale = Math.sqrt(ORIGINAL_TARGET_PIXELS / ((double) source[0] * (double) source[1]));
		return new int[] {
				alignSide((int) Math.round(source[0] * scale)),
				alignSide((int) Math.round(source[1] * scale)) };
	}

	/**
	 * 把参数里的 Base64 / data URL 参考图解码成字节。
	 *
	 * @param image 参考图取值
	 * @return 图片字节；不是 Base64 时返回 null
	 */
	private static byte[] base64Image(String image) {
		if (image == null || image.isEmpty()) {
			return null;
		}
		String value = image.trim();
		if (value.regionMatches(true, 0, "data:", 0, 5)) {
			int comma = value.indexOf(',');
			if (comma < 0) {
				return null;
			}
			value = value.substring(comma + 1);
		}
		if (value.contains("://") || value.startsWith("/")) {
			// 链接形式由客户端按附件拉取，这里只处理可直接解码的内容
			return null;
		}
		try {
			return Base64.getDecoder().decode(value.replaceAll("\\s+", ""));
		} catch (RuntimeException ex) {
			return null;
		}
	}

	/**
	 * 读取图片的原始宽高：先用 ImageIO（PNG/JPEG/GIF 等），读不了时再按文件头解析。
	 * <p>
	 * JDK 默认不带 WebP 解码器，因此 WebP 参考图走文件头解析（支持 VP8X / VP8L / VP8）。
	 * </p>
	 *
	 * @param data 图片字节
	 * @return {@code {宽, 高}}
	 * @throws IOException 格式无法识别
	 */
	private static int[] imageSize(byte[] data) throws IOException {
		int[] size = imageSizeByReader(data);
		if (size != null) {
			return size;
		}
		size = imageSizeFromHeader(data);
		if (size == null || size[0] <= 0 || size[1] <= 0) {
			throw new IOException("原比例无法识别参考图格式");
		}
		return size;
	}

	/** 用 ImageIO 读尺寸；没有可用的 Reader 或读取失败时返回 null。 */
	private static int[] imageSizeByReader(byte[] data) {
		try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(data))) {
			if (input == null) {
				return null;
			}
			Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
			if (!readers.hasNext()) {
				return null;
			}
			ImageReader reader = readers.next();
			try {
				reader.setInput(input, true, true);
				int width = reader.getWidth(0);
				int height = reader.getHeight(0);
				return width > 0 && height > 0 ? new int[] { width, height } : null;
			} catch (RuntimeException ex) {
				return null;
			} finally {
				reader.dispose();
			}
		} catch (IOException ex) {
			return null;
		}
	}

	/** 按文件头解析尺寸，覆盖 ImageIO 不支持的格式（重点是 WebP）。 */
	private static int[] imageSizeFromHeader(byte[] data) {
		if (data == null || data.length < 16) {
			return null;
		}
		if (isPng(data) && data.length >= 24) {
			// PNG：IHDR 里的宽高（大端）
			int width = readIntBE(data, 16);
			int height = readIntBE(data, 20);
			return width > 0 && height > 0 ? new int[] { width, height } : null;
		}
		if (isRiffWebp(data)) {
			return webpSize(data);
		}
		if (isGif(data) && data.length >= 10) {
			int width = readUShortLE(data, 6);
			int height = readUShortLE(data, 8);
			return width > 0 && height > 0 ? new int[] { width, height } : null;
		}
		if (isJpeg(data)) {
			return jpegSize(data);
		}
		return null;
	}

	/** 是否 PNG 文件头。 */
	private static boolean isPng(byte[] data) {
		return (data[0] & 0xFF) == 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G'
				&& data[12] == 'I' && data[13] == 'H' && data[14] == 'D' && data[15] == 'R';
	}

	/** 是否 RIFF/WEBP 容器。 */
	private static boolean isRiffWebp(byte[] data) {
		return data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
				&& data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P';
	}

	/** 是否 GIF 文件头。 */
	private static boolean isGif(byte[] data) {
		return data[0] == 'G' && data[1] == 'I' && data[2] == 'F';
	}

	/** 是否 JPEG 文件头。 */
	private static boolean isJpeg(byte[] data) {
		return (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8;
	}

	/**
	 * WebP（RIFF 容器）尺寸：VP8X 取画布尺寸，VP8L 与 VP8 取帧尺寸。
	 *
	 * @param data 图片字节
	 * @return {@code {宽, 高}}；无法解析时返回 null
	 */
	private static int[] webpSize(byte[] data) {
		int offset = 12;
		while (offset + 8 <= data.length) {
			String fourCC = new String(data, offset, 4, StandardCharsets.US_ASCII);
			int chunkSize = readIntLE(data, offset + 4);
			int payload = offset + 8;
			if (chunkSize < 0) {
				return null;
			}
			if ("VP8X".equals(fourCC)) {
				if (payload + 10 > data.length) {
					return null;
				}
				// 画布宽高各占 3 字节，且都以“减 1”的形式存储
				int width = 1 + readUInt24LE(data, payload + 4);
				int height = 1 + readUInt24LE(data, payload + 7);
				return width > 0 && height > 0 ? new int[] { width, height } : null;
			}
			if ("VP8L".equals(fourCC)) {
				if (payload + 5 > data.length) {
					return null;
				}
				int bits = (data[payload + 1] & 0xFF) | ((data[payload + 2] & 0xFF) << 8)
						| ((data[payload + 3] & 0xFF) << 16) | ((data[payload + 4] & 0xFF) << 24);
				// 14 位宽、14 位高，均以“减 1”的形式存储
				int width = 1 + (bits & 0x3FFF);
				int height = 1 + ((bits >> 14) & 0x3FFF);
				return width > 0 && height > 0 ? new int[] { width, height } : null;
			}
			if ("VP8 ".equals(fourCC)) {
				if (payload + 10 > data.length) {
					return null;
				}
				// 3 字节帧标记之后是起始码 9D 01 2A，再是宽高（14 位有效）
				if ((data[payload + 3] & 0xFF) != 0x9D || (data[payload + 4] & 0xFF) != 0x01
						|| (data[payload + 5] & 0xFF) != 0x2A) {
					return null;
				}
				int width = readUShortLE(data, payload + 6) & 0x3FFF;
				int height = readUShortLE(data, payload + 8) & 0x3FFF;
				return width > 0 && height > 0 ? new int[] { width, height } : null;
			}
			int next = payload + chunkSize + (chunkSize & 1);
			if (next <= offset) {
				return null;
			}
			offset = next;
		}
		return null;
	}

	/**
	 * JPEG 尺寸：跳过各段，取 SOF 段里的宽高（高度在前、宽度在后）。
	 *
	 * @param data 图片字节
	 * @return {@code {宽, 高}}；无法解析时返回 null
	 */
	private static int[] jpegSize(byte[] data) {
		int offset = 2;
		while (offset + 4 <= data.length) {
			if ((data[offset] & 0xFF) != 0xFF) {
				offset++;
				continue;
			}
			int marker = data[offset + 1] & 0xFF;
			if (marker == 0xFF) {
				// 填充字节
				offset++;
				continue;
			}
			if (marker == 0xD8 || marker == 0xD9 || marker == 0x01
					|| (marker >= 0xD0 && marker <= 0xD7)) {
				// 没有长度字段的标记
				offset += 2;
				continue;
			}
			int length = readUShortBE(data, offset + 2);
			if (length < 2) {
				return null;
			}
			if (marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
				if (offset + 8 > data.length) {
					return null;
				}
				int height = readUShortBE(data, offset + 5);
				int width = readUShortBE(data, offset + 7);
				return width > 0 && height > 0 ? new int[] { width, height } : null;
			}
			offset += 2 + length;
		}
		return null;
	}

	/** 读取大端 32 位整数。 */
	private static int readIntBE(byte[] data, int offset) {
		return ((data[offset] & 0xFF) << 24) | ((data[offset + 1] & 0xFF) << 16)
				| ((data[offset + 2] & 0xFF) << 8) | (data[offset + 3] & 0xFF);
	}

	/** 读取小端 32 位整数。 */
	private static int readIntLE(byte[] data, int offset) {
		return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8)
				| ((data[offset + 2] & 0xFF) << 16) | ((data[offset + 3] & 0xFF) << 24);
	}

	/** 读取小端 24 位整数。 */
	private static int readUInt24LE(byte[] data, int offset) {
		return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8) | ((data[offset + 2] & 0xFF) << 16);
	}

	/** 读取大端 16 位整数。 */
	private static int readUShortBE(byte[] data, int offset) {
		return ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
	}

	/** 读取小端 16 位整数。 */
	private static int readUShortLE(byte[] data, int offset) {
		return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
	}

	/** 把边长对齐到 {@value #ORIGINAL_SIZE_ALIGN} 的倍数，且不小于该值。 */
	private static int alignSide(int value) {
		int aligned = (int) (Math.round((double) value / ORIGINAL_SIZE_ALIGN) * ORIGINAL_SIZE_ALIGN);
		return Math.max(ORIGINAL_SIZE_ALIGN, aligned);
	}

	/**
	 * 按图片内容猜格式。
	 *
	 * @param data 图片字节
	 * @return {@code png} 或 {@code jpg}
	 */
	public static String imageFormat(byte[] data) {
		if (data != null && data.length >= 3 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8
				&& (data[2] & 0xFF) == 0xFF) {
			return "jpg";
		}
		return "png";
	}

	// ==================== SD WebUI 调用 ====================

	/**
	 * 调用 WD1.4 反推图片提示词。
	 *
	 * @param image    图片内容（Base64，可带 {@code data:} 前缀）
	 * @param endpoint SD WebUI 端点
	 * @return 提示词 → 可能性，按可能性从大到小排列
	 * @throws IOException 服务异常
	 */
	public static JsonObject interrogate(String image, Endpoint endpoint) throws IOException {
		JsonObject payload = new JsonObject();
		payload.addProperty("image", image);
		payload.addProperty("model", TAGGER_MODEL);
		payload.addProperty("threshold", 0.2);

		JsonObject jsonResponse = endpoint.request("/tagger/v1/interrogate", payload.toString());
		try {
			// 反推模型占显存，拿到结果后立刻让 SD WebUI 卸载它。
			// 这个接口返回的是纯文本（例如 "Successfully unload 1 model(s)"），不能按 JSON 解析；
			// 卸载失败也不能影响已经拿到的反推结果。
			endpoint.request("/tagger/v1/unload-interrogators", "");
		} catch (IOException | RuntimeException ex) {
			System.err.println("[SDXL] 卸载反推模型失败：" + ex);
		}
		return jsonResponse.get("caption").getAsJsonObject().get("tag").getAsJsonObject();
	}

	/**
	 * 文生图。
	 *
	 * @param prompt         正面提示词
	 * @param negativePrompt 负面提示词
	 * @param steps          采样步数
	 * @param width          宽度
	 * @param height         高度
	 * @param endpoint       SD WebUI 端点
	 * @return 第一张图片的字节内容
	 * @throws IOException 服务异常
	 */
	public static byte[] generateImage(String prompt, String negativePrompt, int steps, int width, int height,
			Endpoint endpoint) throws IOException {
		JsonObject payload = new JsonObject();
		payload.addProperty("prompt", prompt);
		payload.addProperty("negative_prompt", negativePrompt);
		payload.addProperty("steps", steps);
		payload.addProperty("width", width);
		payload.addProperty("height", height);
		payload.addProperty("restore_faces", false);
		payload.addProperty("sampler_name", "Euler a");
		payload.addProperty("scheduler", "Karras");
		JsonObject jsonResponse = endpoint.request("/sdapi/v1/txt2img", payload.toString());
		return getFirstImage(jsonResponse.get("images").getAsJsonArray());
	}

	/**
	 * 图生图。
	 *
	 * @param baseImg        参考图（Base64）
	 * @param prompt         正面提示词
	 * @param negativePrompt 负面提示词
	 * @param steps          采样步数
	 * @param width          宽度
	 * @param height         高度
	 * @param denoising      重绘幅度
	 * @param endpoint       SD WebUI 端点
	 * @return 第一张图片的字节内容
	 * @throws IOException 服务异常
	 */
	public static byte[] generateImage2Image(String baseImg, String prompt, String negativePrompt, int steps,
			int width, int height, float denoising, Endpoint endpoint) throws IOException {
		JsonObject payload = new JsonObject();
		payload.add("init_images", JsonBuilder.array().add(baseImg).end());
		payload.addProperty("prompt", prompt);
		payload.addProperty("negative_prompt", negativePrompt);
		payload.addProperty("steps", steps);
		payload.addProperty("width", width);
		payload.addProperty("height", height);
		payload.addProperty("restore_faces", false);
		payload.addProperty("sampler_name", "DPM++ 2M");
		payload.addProperty("scheduler", "Karras");

		payload.addProperty("resize_mode", 0);
		payload.addProperty("denoising_strength", denoising);
		JsonObject jsonResponse = endpoint.request("/sdapi/v1/img2img", payload.toString());
		return getFirstImage(jsonResponse.get("images").getAsJsonArray());
	}

	/**
	 * 分区图生图（Regional Prompter）。
	 *
	 * @param baseImg        参考图（Base64）
	 * @param prompt         正面提示词（分区提示词用 {@code BREAK} 分隔）
	 * @param negativePrompt 负面提示词
	 * @param steps          采样步数
	 * @param width          宽度
	 * @param height         高度
	 * @param isRow          true 表示上下排布，false 表示左右排布
	 * @param ratio          区域比例（{@code x,y}）
	 * @param denoising      重绘幅度
	 * @param endpoint       SD WebUI 端点
	 * @return 第一张图片的字节内容
	 * @throws IOException 服务异常
	 */
	public static byte[] generateRegionalImage2Image(String baseImg, String prompt, String negativePrompt, int steps,
			int width, int height, boolean isRow, String ratio, float denoising, Endpoint endpoint)
			throws IOException {
		JsonObject payload = new JsonObject();
		payload.add("init_images", JsonBuilder.array().add(baseImg).end());
		payload.addProperty("prompt", prompt);
		payload.addProperty("negative_prompt", negativePrompt);
		payload.addProperty("steps", steps);
		payload.addProperty("width", width);
		payload.addProperty("height", height);
		payload.addProperty("restore_faces", false);
		payload.addProperty("sampler_name", "DPM++ 2M");
		payload.addProperty("scheduler", "Karras");
		payload.add("alwayson_scripts", regionalArgs(isRow, ratio));

		payload.addProperty("resize_mode", 0);
		payload.addProperty("denoising_strength", denoising);
		JsonObject jsonResponse = endpoint.request("/sdapi/v1/img2img", payload.toString());
		return getFirstImage(jsonResponse.get("images").getAsJsonArray());
	}

	/**
	 * 分区文生图（Regional Prompter）。
	 *
	 * @param prompt         正面提示词（分区提示词用 {@code BREAK} 分隔）
	 * @param negativePrompt 负面提示词
	 * @param steps          采样步数
	 * @param width          宽度
	 * @param height         高度
	 * @param isRow          true 表示上下排布，false 表示左右排布
	 * @param ratio          区域比例（{@code x,y}）
	 * @param endpoint       SD WebUI 端点
	 * @return 第一张图片的字节内容
	 * @throws IOException 服务异常
	 */
	public static byte[] generateRegionalImage(String prompt, String negativePrompt, int steps, int width, int height,
			boolean isRow, String ratio, Endpoint endpoint) throws IOException {
		JsonObject payload = new JsonObject();
		payload.addProperty("prompt", prompt);
		payload.addProperty("negative_prompt", negativePrompt);
		payload.addProperty("steps", steps);
		payload.addProperty("width", width);
		payload.addProperty("height", height);
		payload.addProperty("restore_faces", false);
		payload.addProperty("sampler_name", "DPM++ 2M");
		payload.addProperty("scheduler", "Karras");
		payload.add("alwayson_scripts", regionalArgs(isRow, ratio));
		JsonObject jsonResponse = endpoint.request("/sdapi/v1/txt2img", payload.toString());
		return getFirstImage(jsonResponse.get("images").getAsJsonArray());
	}

	/**
	 * Regional Prompter 的 {@code alwayson_scripts} 参数块，分区文生图与分区图生图共用。
	 *
	 * @param isRow true 表示上下排布，false 表示左右排布
	 * @param ratio 区域比例（{@code x,y}）
	 * @return {@code alwayson_scripts} 对象
	 */
	private static JsonObject regionalArgs(boolean isRow, String ratio) {
		return JsonBuilder.object().object("Regional Prompter").array("args")
				.add(true)
				.add(false)
				.add("Matrix")
				.add(isRow ? "Rows" : "Columns")
				.add("Mask")
				.add("Prompt")
				.add(ratio)
				.add("0.2")
				.add(false)
				.add(true)
				.add(false)
				.add("Attention")
				.array().add(false).end()
				.add("0")
				.add("0")
				.add("0.4")
				.add(JsonNull.INSTANCE)
				.add("0")
				.add("0")
				.add(false).end().end().end();
	}

	/**
	 * 取响应里的第一张图片。
	 *
	 * @param images Base64 图片数组
	 * @return 图片字节内容；没有可用图片时返回 null
	 */
	private static byte[] getFirstImage(JsonArray images) {
		for (int i = 0; i < images.size(); i++) {
			try {
				String base64Image = images.get(i).getAsString();

				if (base64Image.contains(",")) {
					base64Image = base64Image.split(",", 2)[1];
				}
				byte[] imageBytes = Base64.getDecoder().decode(base64Image);
				return imageBytes;
			} catch (Exception ex) {
				ex.printStackTrace();
			}
		}
		return null;
	}
}
