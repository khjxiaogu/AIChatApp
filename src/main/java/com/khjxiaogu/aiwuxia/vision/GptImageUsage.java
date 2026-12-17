package com.khjxiaogu.aiwuxia.vision;

import java.util.Locale;

import com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf;

/**
 * GPT-Image 图像生成用量。
 * <p>
 * 计费口径与本站其它云端工具一致：配额统一按 <b>1 元 = 500000 等效 token</b>
 * （即 {@code UsageTracker#calculatePrice()} 的 {@code token * 2 / 1000000} 元），
 * 因此本类直接保存本次请求折算后的人民币成本 {@link #priceYuan}，
 * {@link #getEquivantTokens()} 再按该比例换算成等效 token。
 * </p>
 * <p>
 * 成本优先按 OpenAI 返回的 {@code usage} 计算（文本输入 / 图片输入 / 图片输出 token
 * 各自乘以其美元单价，再乘汇率）；接口不返回 {@code usage} 时由
 * {@link GptImageGenerator} 按尺寸与质量的每张美元价兜底估算。
 * 只有生成成功的请求才会计入本用量，失败、审核拒绝和参数错误都不记账。
 * </p>
 */
public class GptImageUsage implements UsageIntf<GptImageUsage> {

	/** 价格口径：1 元对应的等效 token 数（1,000,000 token = 2 元）。 */
	public static final double TOKENS_PER_YUAN = 500000d;

	/** 文本输入 token（{@code usage.input_tokens_details.text_tokens}）。 */
	public double textInputTokens;
	/** 图片输入 token（{@code usage.input_tokens_details.image_tokens}），改图时才有。 */
	public double imageInputTokens;
	/** 图片输出 token（{@code usage.output_tokens}），GPT-Image 的主要计费项。 */
	public double outputTokens;
	/** 本次成功返回的图片张数。 */
	public long images;
	/** 本次请求折算后的人民币成本（元），已乘汇率。 */
	public double priceYuan;

	/** 供 Gson 反序列化使用。 */
	public GptImageUsage() {
	}

	/**
	 * @param images          成功返回的图片张数
	 * @param textInputTokens 文本输入 token
	 * @param imageInputTokens 图片输入 token
	 * @param outputTokens    图片输出 token
	 * @param priceYuan       本次成本（元）
	 */
	public GptImageUsage(long images, double textInputTokens, double imageInputTokens, double outputTokens,
			double priceYuan) {
		this.images = Math.max(0L, images);
		this.textInputTokens = Math.max(0d, textInputTokens);
		this.imageInputTokens = Math.max(0d, imageInputTokens);
		this.outputTokens = Math.max(0d, outputTokens);
		this.priceYuan = Math.max(0d, priceYuan);
	}

	@Override
	public void add(GptImageUsage another) {
		if (another == null) {
			return;
		}
		images += another.images;
		textInputTokens += another.textInputTokens;
		imageInputTokens += another.imageInputTokens;
		outputTokens += another.outputTokens;
		priceYuan += another.priceYuan;
	}

	@Override
	public void set(GptImageUsage another) {
		if (another == null) {
			images = 0L;
			textInputTokens = 0d;
			imageInputTokens = 0d;
			outputTokens = 0d;
			priceYuan = 0d;
			return;
		}
		images = another.images;
		textInputTokens = another.textInputTokens;
		imageInputTokens = another.imageInputTokens;
		outputTokens = another.outputTokens;
		priceYuan = another.priceYuan;
	}

	@Override
	public double getEquivantTokens() {
		return Math.max(0d, priceYuan) * TOKENS_PER_YUAN;
	}

	@Override
	public String getUsageName() {
		return "GPT 图像生成";
	}

	/** 本次成本（元）。 */
	public double getPriceYuan() {
		return priceYuan;
	}

	@Override
	public String toString() {
		return String.format(Locale.ROOT, "图片 %d 张，文本输入 %.0f token，图片输入 %.0f token，输出 %.0f token，约 %.4f 元",
				images, textInputTokens, imageInputTokens, outputTokens, priceYuan);
	}
}
