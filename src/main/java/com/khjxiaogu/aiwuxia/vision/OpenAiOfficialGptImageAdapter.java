package com.khjxiaogu.aiwuxia.vision;

/**
 * OpenAI 官方接口适配器。
 * <p>
 * 使用 {@code /images/generations} 与 {@code /images/edits}，按 API 返回的 usage/token
 * 成本结算，不使用中转站固定按张价。
 * </p>
 */
public class OpenAiOfficialGptImageAdapter extends OpenAiCompatibleGptImageAdapter {

	public OpenAiOfficialGptImageAdapter(boolean jsonEdit) {
		super(jsonEdit);
	}

	@Override
	public String getProvider() {
		return "openai";
	}

	@Override
	public boolean usesFixedPricing() {
		return false;
	}
}
