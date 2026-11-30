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

import java.util.concurrent.atomic.AtomicBoolean;

import com.khjxiaogu.webserver.loging.SimpleLogger;

/**
 * Agent Plan 订阅模型的计费口径。
 * <p>
 * 套餐本身是“包月 + AFP 额度”的订阅制，火山侧按指定模型的抵扣系数扣套餐额度；
 * 本站对用户的配额分摊不使用订阅价、活动折扣或 AFP 折算，而是统一<b>按模型公示原价</b>：
 * 本站配额按 {@code 2 元 / 百万等效 token} 折算（见 {@code UsageTracker#calculatePrice()}），
 * 因此每个 token 的等效用量 = 该模型每百万 token 公示价 / 2。
 * </p>
 * <p>
 * 这样套餐内、套餐外（超额后付费）以及和现有按量提供商之间的扣费规则完全一致，
 * 用户看到的“消耗”始终是模型原价对应的配额，不随套餐活动变化。
 * </p>
 * <p>
 * 默认单价取火山方舟《模型价格》的“在线推理（常规）”公示价（元 / 百万 token）：
 * </p>
 * <ul>
 *   <li>Seed 2.1 lite：0.8 / 缓存 0.16 / 输出 2.7，单一档，输入 ≤ 1024K 均按此价；</li>
 *   <li>Seed 2.1 pro、Seed-Evolving：6.0 / 缓存 1.2 / 输出 30.0，同样单一档 ≤ 1024K；</li>
 *   <li>Seed 2.0 mini：0.2 / 缓存 0.04 / 输出 2.0（≤ 32K 档），32K 以上按官方分段
 *       2 倍 / 4 倍加价（见 {@code AgentPlanUsageMini}）。</li>
 * </ul>
 * <p>
 * 来源：<a href="https://ark.volcengine.com/region:cn-beijing/docs/model-pricing">方舟《模型价格》</a>
 * 的“在线推理（常规）”表。该表里 2.1 lite 还有音频输入价（12.0 / 缓存 2.4），本提供商与现有
 * 火山提供商一样不接受音频输入，因此不纳入计价。
 * </p>
 * <p>
 * 套餐目录换价时不用改代码，用系统属性覆盖即可，格式为 {@code 输入,缓存命中,输出}：
 * </p>
 * <pre>
 * -DagentPlanPriceLite=0.8,0.16,2.7
 * -DagentPlanPricePro=6.0,1.2,30
 * -DagentPlanPriceMini=0.2,0.04,2
 * </pre>
 */
public final class AgentPlanPricing {

	/** 本站配额折算基准：每百万等效 token 计 2 元。 */
	public static final double YUAN_PER_MILLION_EQUIVANT = 2d;

	private static final SimpleLogger logger = new SimpleLogger("方舟AgentPlan");
	/** 单价配置格式错误只提示一次，避免每个请求都刷日志。 */
	private static final AtomicBoolean warned = new AtomicBoolean(false);

	private AgentPlanPricing() {}

	/**
	 * 一档模型的公示单价（元 / 百万 token）。
	 */
	public static final class Price {
		private final double input;
		private final double cachedInput;
		private final double output;

		private Price(double input, double cachedInput, double output) {
			this.input = input;
			this.cachedInput = cachedInput;
			this.output = output;
		}

		/** 缓存未命中输入 token 的等效系数。 */
		public double inputCoef() {
			return input / YUAN_PER_MILLION_EQUIVANT;
		}

		/** 缓存命中输入 token 的等效系数。 */
		public double cachedInputCoef() {
			return cachedInput / YUAN_PER_MILLION_EQUIVANT;
		}

		/** 输出 token 的等效系数。 */
		public double outputCoef() {
			return output / YUAN_PER_MILLION_EQUIVANT;
		}

		@Override
		public String toString() {
			return "输入 " + input + " 元/百万，缓存 " + cachedInput + " 元/百万，输出 " + output + " 元/百万";
		}
	}

	/** 轻量档（{@code volces/lite}）的单价。 */
	public static Price lite() {
		return read("agentPlanPriceLite", 0.8, 0.16, 2.7);
	}

	/** 专业档（{@code volces/pro}、{@code volces/code}）的单价。 */
	public static Price pro() {
		return read("agentPlanPricePro", 6.0, 1.2, 30.0);
	}

	/** 迷你档（{@code volces/mini}）的单价（≤ 32K 档，长上下文另按分段加价）。 */
	public static Price mini() {
		return read("agentPlanPriceMini", 0.2, 0.04, 2.0);
	}

	/**
	 * 读取一档单价；格式不合法或为负时退回默认公示价，并只提示一次。
	 *
	 * @param property 系统属性名
	 * @param input    默认输入价
	 * @param cached   默认缓存命中价
	 * @param output   默认输出价
	 * @return 单价
	 */
	private static Price read(String property, double input, double cached, double output) {
		String value = System.getProperty(property);
		if (value == null || value.trim().isEmpty()) {
			return new Price(input, cached, output);
		}
		String[] parts = value.split(",");
		if (parts.length == 3) {
			try {
				double in = Double.parseDouble(parts[0].trim());
				double ca = Double.parseDouble(parts[1].trim());
				double out = Double.parseDouble(parts[2].trim());
				if (in >= 0 && ca >= 0 && out >= 0) {
					return new Price(in, ca, out);
				}
			} catch (NumberFormatException ignored) {
				// 落到下面统一提示并使用默认价
			}
		}
		if (warned.compareAndSet(false, true)) {
			logger.warning("系统属性 " + property + " 应为“输入,缓存命中,输出”（元/百万 token），当前为“" 
					+ value + "”，已退回默认公示价");
		}
		return new Price(input, cached, output);
	}
}
