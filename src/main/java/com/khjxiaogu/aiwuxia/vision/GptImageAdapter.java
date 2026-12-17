package com.khjxiaogu.aiwuxia.vision;

import java.io.IOException;
import java.util.List;

/**
 * GPT-Image 请求适配器。
 * <p>
 * 不同提供方的协议、编辑方式和计费方式不同，由实现类负责构造请求；
 * HTTP 发送、响应解析和用量记录仍由 {@link GptImageGenerator} 统一处理。
 * </p>
 */
public interface GptImageAdapter {

	/** 提供方标识：openrouter / openai / relay。 */
	String getProvider();

	/** 是否使用中转站固定按张价（而不是 API 返回的 usage/token 成本）。 */
	boolean usesFixedPricing();

	/** 是否支持 OpenAI 兼容接口的 JSON 图生图。 */
	boolean supportsJsonEdit();

	/** 固定按张价（平台等效配额）；仅中转站实现，其它适配器返回 0。 */
	default double getFixedImageQuota(String model) {
		return 0d;
	}

	/** 固定按张价的一次请求总配额（含输入/参考图与折扣）；仅中转站实现。 */
	default double getFixedTotalQuota(String model, String size, String quality, int imageCount,
			int referenceCount) {
		return 0d;
	}

	/** 同组请求串行用的锁；返回 null 表示不排队。 */
	default Object requestLock(GptImageGenerator generator, GptImageGenerator.Options options, String model) {
		return null;
	}

	/** 请求前快照；返回后续匹配计费记录所需的状态。 */
	default Object beginRequest(GptImageGenerator generator, GptImageGenerator.Options options, String model) {
		return null;
	}

	/**
	 * 请求后返回实际计费（人民币，元）；返回 0 表示不覆盖默认成本。
	 *
	 * @param generator  生成器
	 * @param options    生成参数
	 * @param model      实际模型
	 * @param state      {@link #beginRequest} 返回的状态
	 * @param imageCount 实际成功返回张数
	 */
	default double finishRequest(GptImageGenerator generator, GptImageGenerator.Options options, String model,
			Object state, int imageCount) {
		return 0d;
	}

	/**
	 * 构造文生图请求。
	 *
	 * @param prompt  提示词
	 * @param options 生成参数
	 * @param model   实际模型
	 * @return 请求路径、Content-Type 和请求体
	 */
	Request buildGenerate(String prompt, GptImageGenerator.Options options, String model);

	/**
	 * 构造图生图请求。
	 *
	 * @param images  参考图
	 * @param mask    可选 mask
	 * @param prompt  编辑提示词
	 * @param options 生成参数
	 * @param model   实际模型
	 * @return 请求路径、Content-Type 和请求体
	 * @throws IOException 请求体构造失败
	 */
	Request buildEdit(List<GptImageGenerator.InputImage> images, byte[] mask, String prompt,
			GptImageGenerator.Options options, String model) throws IOException;

	/** 一个已经编码好的 HTTP 请求。 */
	final class Request {
		public final String path;
		public final String contentType;
		public final byte[] body;

		public Request(String path, String contentType, byte[] body) {
			this.path = path;
			this.contentType = contentType;
			this.body = body;
		}
	}
}
