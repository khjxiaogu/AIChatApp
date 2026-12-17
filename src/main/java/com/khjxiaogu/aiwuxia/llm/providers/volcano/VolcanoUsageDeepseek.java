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
package com.khjxiaogu.aiwuxia.llm.providers.volcano;

import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * 火山方舟按量调用的 DeepSeek 系列用量记录。
 * <p>
 * 本站对火山提供的 DeepSeek 模型不另立一套方舟公示价，而是直接按 DeepSeek 官方价折算
 * 等效 token（缓存命中 {@code 0.01}、未命中输入 {@code 0.5}、输出 {@code 2}；专业版
 * {@code 0.075 / 2.25 / 6.75}），再乘以 {@link #discount}。
 * </p>
 * <p>
 * <b>折扣需要额外配置</b>：系取自 {@code save/config/model-discounts.json}（见
 * {@link com.khjxiaogu.aiwuxia.llm.ModelDiscounts}），未配置的模型按原价（系数 1）计费。
 * 构造用量记录时就把系数记进对象并随记录一起保存，之后改配置不会改写历史账单。
 * 折扣是本站对用户的计价口径，与方舟的活动价、套餐价或订阅额度无关。
 * </p>
 * <p>
 * 高峰时段（北京时间工作日 9:00-12:00、14:00-18:00）用量双倍计算，与 DeepSeek 系列的
 * {@code DeepseekV4Usage} 口径保持一致。
 * </p>
 */
public abstract class VolcanoUsageDeepseek extends VolcanoUsage {

	/**
	 * 本次用量的折扣系数（1 表示原价），由子类在构造时按模型提示查配置填写；
	 * 作为字段随用量记录一起序列化，保证历史账单不受后续配置改动影响。
	 */
	protected double discount = 1d;

	/** 缓存命中输入的每 token 等效价（DeepSeek 官方价）。 */
	protected abstract double cachedPromptCost();

	/** 缓存未命中输入的每 token 等效价（DeepSeek 官方价）。 */
	protected abstract double promptCost();

	/** 输出 token 的每 token 等效价（DeepSeek 官方价）。 */
	protected abstract double completionCost();

	@Override
	public double getEquivantTokens() {
		long uncached = prompt_tokens - prompt_tokens_details.cached_tokens;
		long cached = prompt_tokens_details.cached_tokens;
		return (cached * cachedPromptCost() + uncached * promptCost() + completion_tokens * completionCost())
				* discount;
	}

	@Override
	public void zoomEquivantly() {
		ZoneId shanghai = ZoneId.of("Asia/Shanghai");
		ZonedDateTime now = ZonedDateTime.now(shanghai);
		int hour = now.getHour();
		boolean isPeak = ((hour >= 9 && hour < 12) || (hour >= 14 && hour < 18))
				&& now.getDayOfWeek().getValue() < 6;
		if (!isPeak)
			return;
		// 高峰双倍：提示 token 与其中的缓存命中明细一起放大，保证
		// getEquivantTokens 里的“未命中 = 总提示 - 缓存命中”不会因为只放大总数而失真
		float factor = 2.0f;
		total_tokens = Math.round(total_tokens * factor);
		prompt_tokens = Math.round(prompt_tokens * factor);
		completion_tokens = Math.round(completion_tokens * factor);
		prompt_tokens_details.multiply(factor);
		completion_tokens_details.multiply(factor);
	}
}
