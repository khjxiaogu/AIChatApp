package com.khjxiaogu.aiwuxia.llm.providers.openrouter;

import com.khjxiaogu.aiwuxia.AIChatService;
import com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf;

final class OpenRouterUsage implements UsageIntf<OpenRouterUsage> {
	/** OpenRouter 返回的本次调用美元成本，已计入实际端点价格与缓存折扣。 */
	private double cost;

	@Override
	public void add(OpenRouterUsage another) {
		cost += another.cost;
	}

	@Override
	public void set(OpenRouterUsage another) {
		cost = another.cost;
	}

	@Override
	public double getEquivantTokens() {
		return cost * OpenRouterModelProvider.USD_TO_CNY * AIChatService.TOKENS_PER_YUAN;
	}

	@Override
	public String getUsageName() {
		return "OpenRouter 对话";
	}
}
