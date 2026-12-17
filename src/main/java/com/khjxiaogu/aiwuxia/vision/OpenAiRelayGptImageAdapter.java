package com.khjxiaogu.aiwuxia.vision;

import java.io.IOException;
import java.net.URI;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.utils.HttpRequestBuilder;

/**
 * 中转站适配器。
 * <p>
 * 协议与 OpenAI 兼容接口一致。中转站相关的计费逻辑都集中在这里：
 * 按 {@code 模型/尺寸/质量/张数} 分组排队，生成后查询计费日志并按 quota 结算；
 * quota 口径为 500000 quota = 1 USD，按项目汇率换算后应用折扣；
 * 查不到日志时回退固定按张价（4/5 输出 + 1/5 输入，每多一张参考图再增加 1/5 基准价）。
 * </p>
 */
public class OpenAiRelayGptImageAdapter extends OpenAiCompatibleGptImageAdapter {

	/** 计费日志 quota 口径：500000 quota = 1 USD。 */
	private static final double QUOTA_PER_USD = 500000d;
	/** 基准像素下的每像素质量系数；high=1。 */
	private static final double LOW_COEFFICIENT = 1.0384e-7;
	private static final double MEDIUM_COEFFICIENT = 2.2663e-7;
	private static final double HIGH_COEFFICIENT = 9.0422e-7;
	private static final double XHIGH_COEFFICIENT = 1.6197e-6;
	private static final double MAX_COEFFICIENT = 3.6723e-6;

	/** 相同（模型/尺寸/质量/张数）的中转站请求串行，其余请求并行。 */
	private static final ConcurrentHashMap<String, Object> GROUP_LOCKS = new ConcurrentHashMap<>();

	private final String fastModel;
	private final double fastQuota;
	private final double highQuota;
	private final double discount;

	public OpenAiRelayGptImageAdapter(boolean jsonEdit, String fastModel, double fastQuota, double highQuota,
			double discount) {
		super(jsonEdit);
		this.fastModel = fastModel;
		this.fastQuota = fastQuota;
		this.highQuota = highQuota;
		this.discount = Math.max(0d, Math.min(1d, discount));
	}

	@Override
	public String getProvider() {
		return "relay";
	}

	@Override
	public boolean usesFixedPricing() {
		return true;
	}

	@Override
	public double getFixedImageQuota(String model) {
		double base;
		if (model != null && fastModel != null && model.equalsIgnoreCase(fastModel)) {
			base = fastQuota;
		} else {
			base = highQuota;
		}
		return base <= 0d ? 0d : base;
	}

	@Override
	public double getFixedTotalQuota(String model, String size, String quality, int imageCount,
			int referenceCount) {
		double base = getFixedImageQuota(model);
		if (base <= 0d || imageCount <= 0) {
			return 0d;
		}
		int[] dimensions = parseDimensions(size);
		if (dimensions == null) {
			return 0d;
		}
		double multiplier = (double) dimensions[0] * dimensions[1] * qualityCoefficient(quality);
		double outputQuota = base * 0.8d * multiplier * imageCount;
		double inputQuota = base * 0.2d * (1d + Math.max(0, referenceCount));
		return (outputQuota + inputQuota) * discount;
	}

	@Override
	public Object requestLock(GptImageGenerator generator, GptImageGenerator.Options options, String model) {
		String size = options.size == null || options.size.trim().isEmpty() ? "auto"
				: options.size.trim().toLowerCase(Locale.ROOT);
		String quality = options.quality == null ? "high" : options.quality.trim().toLowerCase(Locale.ROOT);
		String key = generator.getBaseUrl() + "|" + model.toLowerCase(Locale.ROOT) + "|" + size + "|" + quality
				+ "|" + requestImageCount(options);
		return GROUP_LOCKS.computeIfAbsent(key, k -> new Object());
	}

	@Override
	public Object beginRequest(GptImageGenerator generator, GptImageGenerator.Options options, String model) {
		try {
			JsonArray logs = fetchLogs(generator);
			long maxCreatedAt = 0L;
			for (JsonElement element : logs) {
				if (element == null || !element.isJsonObject()) {
					continue;
				}
				long createdAt = (long) number(element.getAsJsonObject(), "created_at");
				if (createdAt > maxCreatedAt) {
					maxCreatedAt = createdAt;
				}
			}
			return Long.valueOf(maxCreatedAt);
		} catch (Throwable ex) {
			System.err.println("[GPT-Image] 计费日志快照失败：" + ex.getMessage());
			return null;
		}
	}

	@Override
	public double finishRequest(GptImageGenerator generator, GptImageGenerator.Options options, String model,
			Object state, int imageCount) {
		if (!(state instanceof Long)) {
			return 0d;
		}
		long beforeMaxCreatedAt = ((Long) state).longValue();
		for (int attempt = 0; attempt < 10; attempt++) {
			try {
				JsonArray logs = fetchLogs(generator);
				double quota = findQuota(logs, beforeMaxCreatedAt, options, model);
				if (quota > 0d) {
					return quota / QUOTA_PER_USD * generator.getUsdToCny() * discount;
				}
			} catch (Throwable ex) {
				System.err.println("[GPT-Image] 计费日志查询失败：" + ex.getMessage());
				return 0d;
			}
			try {
				Thread.sleep(500L);
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				return 0d;
			}
		}
		System.err.println("[GPT-Image] 未匹配到计费日志，回退固定价");
		return 0d;
	}

	/** 在计费日志里按 created_at 找到本次请求对应的记录。 */
	private double findQuota(JsonArray logs, long beforeMaxCreatedAt, GptImageGenerator.Options options,
			String model) {
		String size = options.size == null || options.size.trim().isEmpty() ? "auto"
				: options.size.trim().toLowerCase(Locale.ROOT);
		String quality = options.quality == null ? "high" : options.quality.trim().toLowerCase(Locale.ROOT);
		int count = requestImageCount(options);
		double bestQuota = 0d;
		long bestCreatedAt = -1L;
		for (JsonElement element : logs) {
			if (element == null || !element.isJsonObject()) {
				continue;
			}
			JsonObject record = element.getAsJsonObject();
			long createdAt = (long) number(record, "created_at");
			if (createdAt <= beforeMaxCreatedAt) {
				continue;
			}
			String recordModel = getString(record, "model_name");
			if (recordModel == null || !recordModel.equalsIgnoreCase(model)) {
				continue;
			}
			String content = getString(record, "content");
			if (content == null) {
				continue;
			}
			String lower = content.toLowerCase(Locale.ROOT);
			if (!lower.contains("size " + size) || !lower.contains("quality " + quality)
					|| !lower.contains("image count " + count)) {
				continue;
			}
			double quota = number(record, "quota");
			if (quota > 0d && createdAt > bestCreatedAt) {
				bestCreatedAt = createdAt;
				bestQuota = quota;
			}
		}
		return bestQuota;
	}

	/** 读取中转站计费日志：GET {protocol:host}/api/log/token。 */
	private JsonArray fetchLogs(GptImageGenerator generator) throws IOException {
		URI uri = URI.create(generator.getBaseUrl());
		if (uri.getScheme() == null || uri.getRawAuthority() == null) {
			throw new IOException("中转站地址无效");
		}
		String url = uri.getScheme() + "://" + uri.getRawAuthority() + "/api/log/token";
		HttpRequestBuilder builder = new HttpRequestBuilder(url)
				.header("Authorization", "Bearer " + generator.getApiKeyForAdapter())
				.readTimeout(Math.min(generator.getTimeoutMs(), 30_000));
		if (generator.getProxyForAdapter() != null) {
			builder.proxy(generator.getProxyForAdapter());
		}
		String text = builder.get().readString();
		JsonObject root = JsonParser.parseString(text).getAsJsonObject();
		if (root != null && root.has("data") && root.get("data").isJsonArray()) {
			return root.getAsJsonArray("data");
		}
		return new JsonArray();
	}

	/** 本次请求实际提交的张数（受上限约束）。 */
	private static int requestImageCount(GptImageGenerator.Options options) {
		return Math.min(Math.max(1, options == null ? 1 : options.n),
				GptImageGenerator.MAX_IMAGES_PER_REQUEST);
	}

	/** 每像素质量系数；基准 high=1。 */
	private static double qualityCoefficient(String quality) {
		String value = quality == null ? "high" : quality.trim().toLowerCase(Locale.ROOT);
		switch (value) {
		case "low":
			return LOW_COEFFICIENT;
		case "medium":
			return MEDIUM_COEFFICIENT;
		case "xhigh":
			return XHIGH_COEFFICIENT;
		case "max":
			return MAX_COEFFICIENT;
		case "high":
		default:
			return HIGH_COEFFICIENT;
		}
	}

	private static int[] parseDimensions(String size) {
		String value = size == null ? "" : size.trim().toLowerCase(Locale.ROOT);
		int x = value.indexOf('x');
		if (x <= 0 || x >= value.length() - 1) {
			return null;
		}
		try {
			int width = Integer.parseInt(value.substring(0, x).trim());
			int height = Integer.parseInt(value.substring(x + 1).trim());
			return new int[] { width, height };
		} catch (NumberFormatException ex) {
			return null;
		}
	}

	private static double number(JsonObject json, String key) {
		if (json == null || key == null || !json.has(key) || json.get(key).isJsonNull()) {
			return 0d;
		}
		try {
			return json.get(key).getAsDouble();
		} catch (RuntimeException ex) {
			return 0d;
		}
	}

	private static String getString(JsonObject json, String key) {
		if (json == null || key == null || !json.has(key) || json.get(key).isJsonNull()) {
			return null;
		}
		try {
			return json.get(key).getAsString();
		} catch (RuntimeException ex) {
			return null;
		}
	}
}
