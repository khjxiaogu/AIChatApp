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
package com.khjxiaogu.aiwuxia.llm.providers.arkplan;

import com.khjxiaogu.aiwuxia.llm.providers.volcano.VolcanoUsage;

/**
 * Agent Plan 各档模型的用量基类。
 * <p>
 * 响应结构与按量调用的火山模型完全一致（同属 Chat Completions），因此直接复用
 * {@link VolcanoUsage} 的字段、累加与长上下文折算；只把
 * {@link VolcanoUsage#getEquivantTokens()} 换成按该档公示原价折算的系数
 * （见 {@link AgentPlanPricing}），保证计费按模型原价而不是套餐折扣。
 * </p>
 */
public abstract class AgentPlanUsage extends VolcanoUsage {

	/** 本档模型的公示单价。 */
	protected abstract AgentPlanPricing.Price price();

	/**
	 * Seed 2.1 lite/pro 与 Seed-Evolving 的公示价都是单一档：输入 ≤ 1024K 时所有 token
	 * 都按同一单价计费，没有按输入长度加价的档位，所以这里不做长上下文折算。
	 * <p>
	 * 分段计价只出现在 mini（2.0 系列），在 {@code AgentPlanUsageMini} 里单独覆盖。
	 * </p>
	 */
	@Override
	public void zoomEquivantly() {
		// 单一档计价：不按输入长度乘系数
	}

	@Override
	public double getEquivantTokens() {
		AgentPlanPricing.Price price = price();
		long cached = prompt_tokens_details == null ? 0 : prompt_tokens_details.cached_tokens;
		long uncached = prompt_tokens - cached;
		if (uncached < 0) {
			uncached = 0;
		}
		return completion_tokens * price.outputCoef()
				+ cached * price.cachedInputCoef()
				+ uncached * price.inputCoef();
	}
}
