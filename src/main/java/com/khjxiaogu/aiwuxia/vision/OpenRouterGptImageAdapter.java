package com.khjxiaogu.aiwuxia.vision;

import java.nio.charset.StandardCharsets;
import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * OpenRouter 适配器。
 * <p>
 * 文生图与图生图都走 {@code POST /images}；参考图通过 {@code input_references} 的
 * data URL 提交，按 API 返回的 usage/cost 结算。
 * </p>
 */
public class OpenRouterGptImageAdapter implements GptImageAdapter {

	@Override
	public String getProvider() {
		return "openrouter";
	}

	@Override
	public boolean usesFixedPricing() {
		return false;
	}

	@Override
	public boolean supportsJsonEdit() {
		return true;
	}

	@Override
	public Request buildGenerate(String prompt, GptImageGenerator.Options options, String model) {
		JsonObject body = new JsonObject();
		body.addProperty("model", model);
		body.addProperty("prompt", prompt.trim());
		GptImageGenerator.applyCommon(body, options == null ? new GptImageGenerator.Options() : options);
		body.addProperty("response_format", "b64_json");
		return json(body);
	}

	@Override
	public Request buildEdit(List<GptImageGenerator.InputImage> images, byte[] mask, String prompt,
			GptImageGenerator.Options options, String model) {
		JsonObject body = new JsonObject();
		body.addProperty("model", model);
		body.addProperty("prompt", prompt.trim());
		GptImageGenerator.applyCommon(body, options == null ? new GptImageGenerator.Options() : options);
		JsonArray references = new JsonArray();
		for (GptImageGenerator.InputImage image : images) {
			JsonObject reference = new JsonObject();
			reference.addProperty("type", "image_url");
			JsonObject imageUrl = new JsonObject();
			imageUrl.addProperty("url", GptImageGenerator.toDataUrl(image));
			reference.add("image_url", imageUrl);
			references.add(reference);
		}
		body.add("input_references", references);
		body.addProperty("response_format", "b64_json");
		return json(body);
	}

	private Request json(JsonObject body) {
		return new Request("/images", "application/json", body.toString().getBytes(StandardCharsets.UTF_8));
	}
}
