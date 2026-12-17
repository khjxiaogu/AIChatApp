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

import com.khjxiaogu.aiwuxia.llm.ModelDiscounts;

/**
 * 火山方舟按量调用的 DeepSeek V4 Pro 用量（模型提示 {@code volces/ds4pro}）。
 * <p>
 * 按 DeepSeek V4 Pro 官方价计费；官方价基数为缓存命中 {@code 0.075}、未命中输入
 * {@code 2.25}、输出 {@code 6.75}，折扣取自 {@code save/config/model-discounts.json}
 * （未配置时按原价）。
 * </p>
 */
public class VolcanoUsageDsPro extends VolcanoUsageDeepseek {

	/** 模型提示，用于查折扣配置。 */
	public static final String MODEL_HINT = "volces/ds4pro";

	public VolcanoUsageDsPro() {
		discount = ModelDiscounts.factor(MODEL_HINT);
	}

	@Override
	public String getUsageName() {
		return "DeepSeek V4 Pro";
	}

	@Override
	protected double cachedPromptCost() {
		return 0.075d;
	}

	@Override
	protected double promptCost() {
		return 2.25d;
	}

	@Override
	protected double completionCost() {
		return 6.75d;
	}
}
