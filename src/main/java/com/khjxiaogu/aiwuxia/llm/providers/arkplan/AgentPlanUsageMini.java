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

/**
 * Agent Plan 迷你档用量（模型提示 {@code volces/mini}）。
 * <p>
 * 用量名称与按量调用的火山迷你档保持一致。
 * </p>
 */
public class AgentPlanUsageMini extends AgentPlanUsage {

	@Override
	public String getUsageName() {
		return "豆包 Seed2 迷你";
	}

	@Override
	protected AgentPlanPricing.Price price() {
		return AgentPlanPricing.mini();
	}

	/**
	 * 长上下文加价按 Seed 2.0 mini 的官方分段价：输入超过 32K / 128K 时，
	 * 输入、缓存命中与输出单价整体乘 2 / 4（[0,32] 0.2/0.04/2.0，
	 * (32,128] 0.4/0.08/4.0，(128,256] 0.8/0.16/8.0）。
	 * <p>
	 * 基类对 2.1 系列是不折算的单一档计价，迷你档的分段曲线不同，必须单独覆盖。
	 * </p>
	 */
	@Override
	public void zoomEquivantly() {
		if (prompt_tokens > 128000) {
			total_tokens *= 4;
			prompt_tokens *= 4;
			completion_tokens *= 4;
			completion_tokens_details.multiply(4f);
			prompt_tokens_details.multiply(4f);
		} else if (prompt_tokens > 32000) {
			total_tokens *= 2;
			prompt_tokens *= 2;
			completion_tokens *= 2;
			completion_tokens_details.multiply(2);
			prompt_tokens_details.multiply(2);
		}
	}
}
