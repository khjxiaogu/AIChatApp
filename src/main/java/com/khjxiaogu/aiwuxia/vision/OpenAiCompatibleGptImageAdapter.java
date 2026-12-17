package com.khjxiaogu.aiwuxia.vision;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * OpenAI 兼容接口的公共适配器（官方与中转站共用协议）。
 * <p>
 * 文生图走 {@code /images/generations} JSON；图生图走 {@code /images/edits}，
 * 默认 multipart，也可以启用 JSON 模式（参考图放在 {@code images} 对象数组里）。
 * 两种请求都固定提交 {@code moderation=low}。
 * </p>
 */
abstract class OpenAiCompatibleGptImageAdapter implements GptImageAdapter {

	private final boolean jsonEdit;

	protected OpenAiCompatibleGptImageAdapter(boolean jsonEdit) {
		this.jsonEdit = jsonEdit;
	}

	@Override
	public boolean supportsJsonEdit() {
		return true;
	}

	@Override
	public Request buildGenerate(String prompt, GptImageGenerator.Options options, String model) {
		JsonObject body = baseBody(prompt, options, model);
		return json("/images/generations", body);
	}

	@Override
	public Request buildEdit(List<GptImageGenerator.InputImage> images, byte[] mask, String prompt,
			GptImageGenerator.Options options, String model) throws IOException {
		if (jsonEdit) {
			JsonObject body = baseBody(prompt, options, model);
			JsonArray array = new JsonArray();
			for (GptImageGenerator.InputImage image : images) {
				JsonObject item = new JsonObject();
				item.addProperty("image_url", GptImageGenerator.toDataUrl(image));
				array.add(item);
			}
			body.add("images", array);
			if (mask != null && mask.length > 0) {
				JsonObject maskObject = new JsonObject();
				maskObject.addProperty("image_url",
						"data:image/png;base64," + Base64.getEncoder().encodeToString(mask));
				body.add("mask", maskObject);
			}
			return json("/images/edits", body);
		}
		return multipart(images, mask, prompt, options, model);
	}

	private Request json(String path, JsonObject body) {
		return new Request(path, "application/json", body.toString().getBytes(StandardCharsets.UTF_8));
	}

	private JsonObject baseBody(String prompt, GptImageGenerator.Options options, String model) {
		GptImageGenerator.Options opts = options == null ? new GptImageGenerator.Options() : options;
		JsonObject body = new JsonObject();
		body.addProperty("model", model);
		body.addProperty("prompt", prompt.trim());
		GptImageGenerator.applyCommon(body, opts);
		body.addProperty("moderation", "low");
		return body;
	}

	private Request multipart(List<GptImageGenerator.InputImage> images, byte[] mask, String prompt,
			GptImageGenerator.Options options, String model) throws IOException {
		String boundary = "----AIWuxia" + UUID.randomUUID().toString().replace("-", "");
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		JsonObject common = baseBody(prompt, options, model);
		for (String key : common.keySet()) {
			writeText(out, boundary, key, common.get(key).getAsString());
		}
		for (int i = 0; i < images.size(); i++) {
			GptImageGenerator.InputImage image = images.get(i);
			String filename = firstNonBlank(image.filename, "image-" + (i + 1) + extensionForMime(image.contentType));
			String mime = firstNonBlank(image.contentType, "image/png");
			writeFile(out, boundary, "image[]", sanitizeFilename(filename), mime, image.data);
		}
		if (mask != null && mask.length > 0) {
			writeFile(out, boundary, "mask", "mask.png", "image/png", mask);
		}
		writeAscii(out, "--" + boundary + "--\r\n");
		return new Request("/images/edits", "multipart/form-data; boundary=" + boundary, out.toByteArray());
	}

	private static void writeText(ByteArrayOutputStream out, String boundary, String name, String value)
			throws IOException {
		writeAscii(out, "--" + boundary + "\r\n");
		writeAscii(out, "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n");
		out.write(value.getBytes(StandardCharsets.UTF_8));
		writeAscii(out, "\r\n");
	}

	private static void writeFile(ByteArrayOutputStream out, String boundary, String field, String filename,
			String mime, byte[] data) throws IOException {
		writeAscii(out, "--" + boundary + "\r\n");
		writeAscii(out, "Content-Disposition: form-data; name=\"" + field + "\"; filename=\"" + filename + "\"\r\n");
		writeAscii(out, "Content-Type: " + mime + "\r\n\r\n");
		out.write(data);
		writeAscii(out, "\r\n");
	}

	private static void writeAscii(ByteArrayOutputStream out, String text) throws IOException {
		out.write(text.getBytes(StandardCharsets.UTF_8));
	}

	private static String sanitizeFilename(String raw) {
		if (raw == null) {
			return "image.png";
		}
		String name = raw.replace("\r", "").replace("\n", "").replace("\"", "_").trim();
		int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
		if (slash >= 0) {
			name = name.substring(slash + 1).trim();
		}
		return name.isEmpty() ? "image.png" : name;
	}

	private static String extensionForMime(String mime) {
		String lower = mime == null ? "" : mime.toLowerCase(Locale.ROOT);
		if (lower.contains("jpeg") || lower.contains("jpg")) {
			return ".jpg";
		}
		if (lower.contains("webp")) {
			return ".webp";
		}
		if (lower.contains("gif")) {
			return ".gif";
		}
		return ".png";
	}

	private static String firstNonBlank(String value, String fallback) {
		if (value == null || value.trim().isEmpty()) {
			return fallback;
		}
		return value.trim();
	}
}
