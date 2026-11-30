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

import com.khjxiaogu.aiwuxia.llm.AIRequest;
import com.khjxiaogu.aiwuxia.llm.ModelBudget;
import com.khjxiaogu.aiwuxia.llm.providers.volcano.VolcanoModelProvider;
import com.khjxiaogu.aiwuxia.llm.providers.volcano.VolcanoUsage;

/**
 * 火山方舟 Agent Plan 订阅模型提供商。
 * <p>
 * 机制与现有火山提供商完全一致：同样的 {@code volces/lite|pro|code|mini} 模型提示、
 * 同样的流式/非流式解析、同样的多模态输入与推理强度参数，只换两处：
 * </p>
 * <ul>
 *   <li>认证用套餐专属 Key：系统属性 {@value #TOKEN_PROPERTY}；</li>
 *   <li>数据面走套餐路径 {@code https://ark.cn-beijing.volces.com/api/plan/v3/chat/completions}，
 *       底层模型换成套餐目录中的 Seed 2.1 / Seed-Evolving / Seed 2.0-mini。</li>
 * </ul>
 * <p>
 * <b>计费：</b>按模型公示原价折算等效 token（{@link AgentPlanPricing}），
 * 不按订阅价、AFP 额度或活动折扣折算，套餐内外的用户扣费规则一致。
 * </p>
 * <p>
 * 与按量调用的火山提供商同时配置时，{@code volces} 提示会优先落在订阅套餐上
 * （{@code LLMConnector} 把本提供商排在火山之前），需要使用按量调用时不配
 * {@value #TOKEN_PROPERTY} 即可。
 * </p>
 */
public class AgentPlanModelProvider extends VolcanoModelProvider {

	/** 套餐专属 API Key 的系统属性名。 */
	public static final String TOKEN_PROPERTY = "agentplantoken";

	/** 默认轻量档：套餐中的 Seed 2.1 lite。 */
	private static final String DEFAULT_LITE_MODEL = "doubao-seed-2-1-lite-260915";
	/** 默认专业档：套餐中的 Seed 2.1 pro。 */
	private static final String DEFAULT_PRO_MODEL = "doubao-seed-2-1-pro-260915";
	/** 默认代码档：套餐中的 Seed-Evolving（旧的 code preview 已下线并迁移到此模型）。 */
	private static final String DEFAULT_CODE_MODEL = "doubao-seed-evolving";
	/** 默认迷你档：套餐中的 Seed 2.0 mini。 */
	private static final String DEFAULT_MINI_MODEL = "doubao-seed-2-0-mini-260428";

	@Override
	protected String getTokenProperty() {
		return TOKEN_PROPERTY;
	}

	@Override
	protected String getEndpointPath() {
		// Agent Plan 与按量调用的数据面分开：/api/plan/v3 才走套餐额度
		return "/api/plan/v3/chat/completions";
	}

	/**
	 * 模型提示沿用现有火山提供商的前缀，前端与协议书不需要改动。
	 *
	 * @param request 待检查的请求
	 * @return 提示以 {@code volces} 开头时返回 true
	 */
	@Override
	public boolean supportsHinted(AIRequest request) {
		return request.getModelName().startsWith(HINT_PREFIX);
	}

	/**
	 * 按提示档位选择套餐模型；未给提示时按任务类型兜底，与原火山提供商一致。
	 *
	 * @param request 请求
	 * @return 可直接写入 {@code model} 字段的套餐模型名
	 */
	@Override
	public String getModelType(AIRequest request) {
		if (request.hasModelProperty("lite"))
			return modelProperty("agentPlanModelLite", DEFAULT_LITE_MODEL);
		else if (request.hasModelProperty("pro"))
			return modelProperty("agentPlanModelPro", DEFAULT_PRO_MODEL);
		else if (request.hasModelProperty("code"))
			return modelProperty("agentPlanModelCode", DEFAULT_CODE_MODEL);
		else if (request.hasModelProperty("mini"))
			return modelProperty("agentPlanModelMini", DEFAULT_MINI_MODEL);
		switch (request.taskType) {
		case CODE:
			return modelProperty("agentPlanModelCode", DEFAULT_CODE_MODEL);
		case LOGIC:
		case ANALYSIS:
			return modelProperty("agentPlanModelPro", DEFAULT_PRO_MODEL);
		case STORY:
			break;
		}
		return modelProperty("agentPlanModelLite", DEFAULT_LITE_MODEL);
	}

	/**
	 * 按档位返回对应的套餐用量记录；代码档与专业档共用一条记录，与原提供商一致。
	 *
	 * @param request 请求
	 * @return 用量记录
	 */
	@Override
	public VolcanoUsage getModelUsage(AIRequest request) {
		if (request.hasModelProperty("mini"))
			return new AgentPlanUsageMini();
		else if (request.hasModelProperty("lite"))
			return new AgentPlanUsageLite();
		else if (request.hasModelProperty("pro") || request.hasModelProperty("code"))
			return new AgentPlanUsagePro();
		switch (request.taskType) {
		case CODE:
		case LOGIC:
		case ANALYSIS:
			return new AgentPlanUsagePro();
		case STORY:
			break;
		}
		return new AgentPlanUsageLite();
	}

	/**
	 * 预算倍率同样按套餐模型的公示原价估算，与原火山提供商的分档一致。
	 *
	 * @param request 请求
	 * @return 相对 DeepSeek Flash 的消费倍率
	 */
	@Override
	public double budget(AIRequest request) {
		AgentPlanPricing.Price price = priceFor(request);
		return ModelBudget.ratio(request, price.inputCoef(), price.outputCoef());
	}

	/** 取与 {@link #getModelUsage} 相同分档的单价。 */
	private static AgentPlanPricing.Price priceFor(AIRequest request) {
		if (request.hasModelProperty("mini"))
			return AgentPlanPricing.mini();
		if (request.hasModelProperty("lite"))
			return AgentPlanPricing.lite();
		if (request.hasModelProperty("pro") || request.hasModelProperty("code"))
			return AgentPlanPricing.pro();
		switch (request.taskType) {
		case CODE:
		case LOGIC:
		case ANALYSIS:
			return AgentPlanPricing.pro();
		case STORY:
			break;
		}
		return AgentPlanPricing.lite();
	}

	/**
	 * 读取套餐模型 ID 的系统属性覆盖；空值或空白时用默认模型。
	 *
	 * @param property     系统属性名
	 * @param defaultValue 默认模型 ID
	 * @return 模型 ID
	 */
	private static String modelProperty(String property, String defaultValue) {
		String value = System.getProperty(property);
		if (value == null || value.trim().isEmpty()) {
			return defaultValue;
		}
		return value.trim();
	}
}
