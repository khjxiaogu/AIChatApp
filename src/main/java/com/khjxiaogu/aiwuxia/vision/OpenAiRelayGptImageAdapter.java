package com.khjxiaogu.aiwuxia.vision;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * 中转站适配器。
 * <p>
 * 协议与 OpenAI 兼容接口一致。中转站相关的计费逻辑都集中在这里：
 * 按 {@code 模型/尺寸/质量/张数} 分组排队，首次计费查询时登录并缓存 Cookie，
 * 之后读取动态的 Key 用量记录，优先使用记录里的美元 {@code cost}，没有时按
 * {@code quota / 500000} 换算；最后按项目汇率和折扣结算。查不到日志时保留固定按张价估算。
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

	/** 同一中转站下相同模型的请求串行，避免计费记录缺少细分字段时无法区分。 */
	private static final ConcurrentHashMap<String, Object> GROUP_LOCKS = new ConcurrentHashMap<>();

	private final String fastModel;
	private final double fastQuota;
	private final double highQuota;
	private final double discount;
	/** 新计费接口的登录 Cookie，跨请求复用，失效后才重新登录。 */
	private static final ConcurrentHashMap<String, UsageSession> USAGE_SESSIONS = new ConcurrentHashMap<>();
	private static final ConcurrentHashMap<String, Object> USAGE_SESSION_LOCKS = new ConcurrentHashMap<>();

	private static final class UsageSession {
		final String cookie;

		UsageSession(String cookie) {
			this.cookie = cookie;
		}
	}

	private static final class UsageUnauthorizedException extends IOException {
		private static final long serialVersionUID = 1L;

		UsageUnauthorizedException(int status) {
			super("计费接口未授权，HTTP " + status);
		}
	}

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
		String key = generator.getBaseUrl() + "|" + model.toLowerCase(Locale.ROOT);
		return GROUP_LOCKS.computeIfAbsent(key, k -> new Object());
	}

	@Override
	public Object beginRequest(GptImageGenerator generator, GptImageGenerator.Options options, String model) {
		billingDebug("begin model=" + model + ", base=" + billingOrigin(generator));
		try {
			JsonArray logs = fetchLogs(generator);
			long maxCreatedAt = 0L;
			for (JsonElement element : logs) {
				if (element == null || !element.isJsonObject()) {
					continue;
				}
				long createdAt = recordTime(element.getAsJsonObject());
				if (createdAt > maxCreatedAt) {
					maxCreatedAt = createdAt;
				}
			}
			billingDebug("begin snapshot records=" + logs.size() + ", maxCreatedAt=" + maxCreatedAt);
			return Long.valueOf(maxCreatedAt);
		} catch (Throwable ex) {
			billingDebug("begin snapshot failed: " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
			// 快照失败不能让 finishRequest 跳过查询。模型锁保证同模型请求串行，
			// 生成完成后仍可按同模型的最新记录尝试结算。
			return Long.valueOf(0L);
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
				double costUsd = findCostUsd(logs, beforeMaxCreatedAt, options, model);
				billingDebug("finish attempt=" + (attempt + 1) + ", records=" + logs.size() + ", before="
						+ beforeMaxCreatedAt + ", model=" + model + ", costUsd=" + costUsd);
				if (costUsd > 0d) {
					return costUsd * generator.getUsdToCny() * discount;
				}
			} catch (Throwable ex) {
				billingDebug("finish query failed: " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
				return 0d;
			}
			try {
				Thread.sleep(500L);
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				return 0d;
			}
		}
		billingDebug("no billing record matched after 10 attempts, fallback fixed price");
		return 0d;
	}

	/** 在新计费记录里按时间和模型找到本次请求的美元费用。 */
	private double findCostUsd(JsonArray logs, long beforeMaxCreatedAt, GptImageGenerator.Options options,
			String model) {
		double bestNewCostUsd = 0d;
		long bestNewCreatedAt = -1L;
		double bestModelCostUsd = 0d;
		long bestModelCreatedAt = -1L;
		int modelMismatch = 0;
		int statusMismatch = 0;
		int contentMismatch = 0;
		int costMissing = 0;
		for (JsonElement element : logs) {
			if (element == null || !element.isJsonObject()) {
				continue;
			}
			JsonObject record = element.getAsJsonObject();
			long createdAt = recordTime(record);
			String recordModel = firstString(record, "model_name", "modelName", "model", "model_id");
			// 新接口缺少模型字段时，模型锁已经保证当前没有同模型并发请求，可以继续使用该记录。
			if (recordModel != null && !sameModel(recordModel, model)) {
				modelMismatch++;
				continue;
			}
			if (!isSuccessful(record)) {
				statusMismatch++;
				continue;
			}
			String content = firstString(record, "content", "billingContent", "billing_content", "description");
			if (content != null && !matchesBillingContent(content, options)) {
				contentMismatch++;
				continue;
			}
			double costUsd = firstNumber(record, "billing.totalAmountDisplay", "billing.standardAmountDisplay",
					"cost", "costUsd", "cost_usd", "totalCost", "total_cost",
					"price", "priceUsd", "price_usd", "amount", "fee", "feeAmount", "fee_amount", "charge",
					"chargedCost", "charged_cost", "chargedAmount", "charged_amount", "usage.cost",
					"usage.totalCost", "usage.total_cost", "billing.cost", "billing.amount");
			if (costUsd <= 0d) {
				double quota = number(record, "quota");
				costUsd = quota / QUOTA_PER_USD;
			}
			if (costUsd <= 0d) {
				costUsd = findCostLike(record);
			}
			if (costUsd <= 0d) {
				costMissing++;
			}
			if (costUsd > 0d && createdAt >= bestModelCreatedAt) {
				bestModelCreatedAt = createdAt;
				bestModelCostUsd = costUsd;
			}
			if (costUsd > 0d && (beforeMaxCreatedAt <= 0L || createdAt <= 0L || createdAt > beforeMaxCreatedAt)
					&& createdAt >= bestNewCreatedAt) {
				bestNewCreatedAt = createdAt;
				bestNewCostUsd = costUsd;
			}
		}
		double result = bestNewCostUsd > 0d ? bestNewCostUsd : bestModelCostUsd;
		billingDebug("match records=" + logs.size() + ", modelMismatch=" + modelMismatch + ", statusMismatch="
				+ statusMismatch + ", contentMismatch=" + contentMismatch + ", costMissing=" + costMissing
				+ ", strictCost=" + bestNewCostUsd + ", fallbackModelCost=" + bestModelCostUsd + ", result=" + result);
		return result;
	}

	private static boolean matchesBillingContent(String content, GptImageGenerator.Options options) {
		if (content == null || options == null) {
			return true;
		}
		String size = options.size == null || options.size.trim().isEmpty() ? "auto"
				: options.size.trim().toLowerCase(Locale.ROOT);
		String quality = options.quality == null ? "high" : options.quality.trim().toLowerCase(Locale.ROOT);
		String lower = content.toLowerCase(Locale.ROOT);
		if (lower.contains("size ") && !lower.contains("size " + size)) {
			return false;
		}
		if (lower.contains("quality ") && !lower.contains("quality " + quality)) {
			return false;
		}
		if (lower.contains("image count ")) {
			return lower.contains("image count " + requestImageCount(options));
		}
		return true;
	}

	/** 读取中转站计费记录，登录 Cookie 只在首次请求或失效后更新。 */
	private JsonArray fetchLogs(GptImageGenerator generator) throws IOException {
		String sessionKey = usageSessionKey(generator);
		Object lock = USAGE_SESSION_LOCKS.computeIfAbsent(sessionKey, key -> new Object());
		synchronized (lock) {
			UsageSession session = USAGE_SESSIONS.get(sessionKey);
			if (session == null) {
				billingDebug("usage session cache miss, logging in origin=" + billingOrigin(generator));
				session = loginUsage(generator);
				USAGE_SESSIONS.put(sessionKey, session);
			} else {
				billingDebug("usage session cache hit, origin=" + billingOrigin(generator));
			}
			try {
				return requestUsageRecords(generator, session);
			} catch (UsageUnauthorizedException ex) {
				billingDebug("usage session expired, logging in again: " + ex.getMessage());
				USAGE_SESSIONS.remove(sessionKey, session);
				UsageSession refreshed = loginUsage(generator);
				USAGE_SESSIONS.put(sessionKey, refreshed);
				return requestUsageRecords(generator, refreshed);
			}
		}
	}

	private static String usageSessionKey(GptImageGenerator generator) {
		URI uri = URI.create(generator.getBaseUrl());
		return uri.getScheme() + "://" + uri.getRawAuthority() + "|" + normalizeApiKey(generator.getApiKeyForAdapter());
	}

	private static String billingOrigin(GptImageGenerator generator) {
		try {
			URI uri = URI.create(generator.getBaseUrl());
			return uri.getScheme() + "://" + uri.getRawAuthority();
		} catch (RuntimeException ex) {
			return "<invalid-url>";
		}
	}

	private static void billingDebug(String message) {
		System.err.println("[GPT-Image][billing] " + message);
	}

	/** 登录计费接口并保存 Set-Cookie。 */
	private UsageSession loginUsage(GptImageGenerator generator) throws IOException {
		HttpURLConnection connection = openUsageConnection(generator, "/api/auth/login");
		try {
			connection.setRequestMethod("POST");
			connection.setDoOutput(true);
			connection.setRequestProperty("Content-Type", "application/json");
			connection.setRequestProperty("Accept", "application/json");
			JsonObject body = new JsonObject();
			body.addProperty("mode", "key");
			body.addProperty("apiKey", normalizeApiKey(generator.getApiKeyForAdapter()));
			byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
			connection.setFixedLengthStreamingMode(bytes.length);
			try (OutputStream output = connection.getOutputStream()) {
				output.write(bytes);
			}
			int status = connection.getResponseCode();
			String response = readBody(connection, status);
			billingDebug("login response status=" + status + ", bodyLength=" + response.length());
			if (status < 200 || status >= 300) {
				throw new IOException("计费接口登录失败，HTTP " + status + "：" + abbreviate(response));
			}
			String cookie = cookieHeader(connection.getHeaderFields());
			billingDebug("login cookie received=" + (!cookie.isEmpty()));
			if (cookie.isEmpty()) {
				throw new IOException("计费接口登录成功但没有返回 Cookie");
			}
			return new UsageSession(cookie);
		} finally {
			connection.disconnect();
		}
	}

	/** 使用已缓存的 Cookie 读取最近 7 天计费记录。 */
	private JsonArray requestUsageRecords(GptImageGenerator generator, UsageSession session) throws IOException {
		HttpURLConnection connection = openUsageConnection(generator,
				"/api/key-usage/records?period=7d&currentPage=1&pageSize=100");
		try {
			connection.setRequestMethod("GET");
			connection.setRequestProperty("Accept", "application/json");
			connection.setRequestProperty("Cookie", session.cookie);
			int status = connection.getResponseCode();
			String response = readBody(connection, status);
			billingDebug("records response status=" + status + ", bodyLength=" + response.length());
			if (status == HttpURLConnection.HTTP_UNAUTHORIZED || status == HttpURLConnection.HTTP_FORBIDDEN) {
				throw new UsageUnauthorizedException(status);
			}
			if (status < 200 || status >= 300) {
				throw new IOException("计费记录查询失败，HTTP " + status + "：" + abbreviate(response));
			}
			try {
				JsonElement root = JsonParser.parseString(response);
				JsonArray records = recordsArray(root);
				billingDebug("records parsed count=" + records.size());
				for (int i = 0; i < records.size() && i < 20; i++) {
					JsonElement element = records.get(i);
					if (element != null && element.isJsonObject()) {
						JsonObject record = element.getAsJsonObject();
						billingDebug("record[" + i + "] keys=" + record.keySet() + ", time=" + recordTime(record) + ", model="
								+ firstString(record, "model_name", "modelName", "model", "model_id")
								+ ", status=" + firstString(record, "status", "state", "result")
								+ ", statusCode=" + number(record, "statusCode") + ", cost="
								+ firstNumber(record, "billing.totalAmountDisplay", "billing.standardAmountDisplay", "cost",
										"costUsd", "cost_usd", "totalCost", "total_cost", "price",
										"priceUsd", "price_usd", "amount", "fee", "feeAmount", "fee_amount", "charge",
										"chargedCost", "charged_cost", "chargedAmount", "charged_amount", "usage.cost",
										"usage.totalCost", "usage.total_cost", "billing.cost", "billing.amount")
								+ ", quota=" + number(record, "quota") + ", fields=" + billingFields(record)
								+ ", raw=" + abbreviate(record.toString()));
					}
				}
				return records;
			} catch (RuntimeException ex) {
				throw new IOException("计费记录响应不是有效 JSON", ex);
			}
		} finally {
			connection.disconnect();
		}
	}

	/** 根据生图 API 地址取同一协议和主机，不写死中转站域名。 */
	private static HttpURLConnection openUsageConnection(GptImageGenerator generator, String path)
			throws IOException {
		URI uri = URI.create(generator.getBaseUrl());
		if (uri.getScheme() == null || uri.getRawAuthority() == null) {
			throw new IOException("生图 API 地址无效");
		}
		URL url = new URL(uri.getScheme() + "://" + uri.getRawAuthority() + path);
		HttpURLConnection connection = generator.getProxyForAdapter() == null
				? (HttpURLConnection) url.openConnection()
				: (HttpURLConnection) url.openConnection(generator.getProxyForAdapter());
		connection.setConnectTimeout(Math.min(generator.getTimeoutMs(), 30_000));
		connection.setReadTimeout(Math.min(generator.getTimeoutMs(), 30_000));
		return connection;
	}

	private static JsonArray recordsArray(JsonElement root) {
		if (root != null && root.isJsonArray()) {
			return root.getAsJsonArray();
		}
		if (root == null || !root.isJsonObject()) {
			return new JsonArray();
		}
		JsonObject object = root.getAsJsonObject();
		JsonElement data = object.get("data");
		if (data != null && data.isJsonArray()) {
			return data.getAsJsonArray();
		}
		if (data != null && data.isJsonObject()) {
			JsonObject nested = data.getAsJsonObject();
			for (String key : new String[] { "records", "rows", "items", "list" }) {
				JsonElement array = nested.get(key);
				if (array != null && array.isJsonArray()) {
					return array.getAsJsonArray();
				}
			}
		}
		for (String key : new String[] { "records", "rows", "items", "list" }) {
			JsonElement array = object.get(key);
			if (array != null && array.isJsonArray()) {
				return array.getAsJsonArray();
			}
		}
		return new JsonArray();
	}

	private static String normalizeApiKey(String raw) {
		String value = raw == null ? "" : raw.trim();
		return value.regionMatches(true, 0, "Bearer ", 0, 7) ? value.substring(7).trim() : value;
	}

	private static String cookieHeader(Map<String, List<String>> headers) {
		StringBuilder result = new StringBuilder();
		if (headers != null) {
			for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
				if (entry.getKey() == null || !"set-cookie".equalsIgnoreCase(entry.getKey())
						|| entry.getValue() == null) {
					continue;
				}
				for (String value : entry.getValue()) {
					if (value == null || value.trim().isEmpty()) {
						continue;
					}
					int semicolon = value.indexOf(';');
					String pair = (semicolon < 0 ? value : value.substring(0, semicolon)).trim();
					if (pair.isEmpty()) {
						continue;
					}
					if (result.length() > 0) {
						result.append("; ");
					}
					result.append(pair);
				}
			}
		}
		return result.toString();
	}

	private static String readBody(HttpURLConnection connection, int status) throws IOException {
		InputStream input = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
		if (input == null) {
			return "";
		}
		try (InputStream stream = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
			byte[] buffer = new byte[4096];
			int count;
			while ((count = stream.read(buffer)) >= 0) {
				if (count > 0) {
					output.write(buffer, 0, count);
				}
			}
			return new String(output.toByteArray(), StandardCharsets.UTF_8);
		}
	}

	private static String abbreviate(String text) {
		if (text == null) {
			return "";
		}
		String value = text.replaceAll("\\s+", " ").trim();
		return value.length() > 4000 ? value.substring(0, 4000) + "…" : value;
	}

	/** 记录时间统一转换为毫秒，兼容秒级时间戳和 ISO 日期字符串。 */
	private static long recordTime(JsonObject record) {
		for (String key : new String[] { "created_at", "createdAt", "timestamp", "time", "request_time" }) {
			JsonElement value = record == null ? null : record.get(key);
			if (value == null || value.isJsonNull()) {
				continue;
			}
			try {
				double number = value.getAsDouble();
				return number < 100000000000d ? (long) (number * 1000d) : (long) number;
			} catch (RuntimeException ignored) {
			}
			try {
				String text = value.getAsString().trim();
				try {
					return Instant.parse(text).toEpochMilli();
				} catch (DateTimeParseException ignored) {
					return LocalDateTime.parse(text.replace(' ', 'T'), DateTimeFormatter.ISO_LOCAL_DATE_TIME)
							.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
				}
			} catch (RuntimeException ignored) {
			}
		}
		return 0L;
	}

	private static String firstString(JsonObject record, String... keys) {
		for (String key : keys) {
			String value = getString(record, key);
			if (value != null && !value.trim().isEmpty()) {
				return value.trim();
			}
		}
		return null;
	}

	private static double firstNumber(JsonObject record, String... keys) {
		for (String key : keys) {
			double value = numberPath(record, key);
			if (value > 0d) {
				return value;
			}
		}
		return 0d;
	}

	/** 兼容网关新增的嵌套费用字段，例如 billing.total.amount。 */
	private static double findCostLike(JsonElement element) {
		if (element == null || element.isJsonNull()) {
			return 0d;
		}
		if (element.isJsonObject()) {
			JsonObject object = element.getAsJsonObject();
			for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
				String key = entry.getKey().toLowerCase(Locale.ROOT);
				if (key.contains("cost") || key.contains("price") || key.contains("fee")
						|| key.contains("charge") || key.equals("amount")) {
					double value = parseNumber(entry.getValue());
					if (value > 0d) {
						return value;
					}
				}
			}
			for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
				double value = findCostLike(entry.getValue());
				if (value > 0d) {
					return value;
				}
			}
		}
		if (element.isJsonArray()) {
			for (JsonElement child : element.getAsJsonArray()) {
				double value = findCostLike(child);
				if (value > 0d) {
					return value;
				}
			}
		}
		return 0d;
	}

	private static String billingFields(JsonObject record) {
		StringBuilder fields = new StringBuilder();
		collectBillingFields(record, "", fields, 0);
		return fields.length() == 0 ? "{}" : fields.toString();
	}

	private static void collectBillingFields(JsonElement element, String path, StringBuilder fields, int depth) {
		if (element == null || element.isJsonNull() || depth > 5) {
			return;
		}
		if (element.isJsonObject()) {
			for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) {
				String childPath = path.isEmpty() ? entry.getKey() : path + "." + entry.getKey();
				String lower = entry.getKey().toLowerCase(Locale.ROOT);
				if (lower.contains("cost") || lower.contains("price") || lower.contains("fee")
						|| lower.contains("charge") || lower.contains("amount") || lower.contains("quota")
						|| lower.contains("token")) {
					if (fields.length() > 0) {
						fields.append(", ");
					}
					fields.append(childPath).append("=").append(abbreviate(entry.getValue().toString()));
				}
				collectBillingFields(entry.getValue(), childPath, fields, depth + 1);
			}
		} else if (element.isJsonArray()) {
			int index = 0;
			for (JsonElement child : element.getAsJsonArray()) {
				collectBillingFields(child, path + "[" + index++ + "]", fields, depth + 1);
			}
		}
	}

	private static double numberPath(JsonObject record, String path) {
		if (record == null || path == null) {
			return 0d;
		}
		String[] parts = path.split("\\.");
		JsonObject current = record;
		for (int i = 0; i < parts.length - 1; i++) {
			JsonElement value = current.get(parts[i]);
			if (value == null || !value.isJsonObject()) {
				return 0d;
			}
			current = value.getAsJsonObject();
		}
		return number(current, parts[parts.length - 1]);
	}

	private static boolean sameModel(String left, String right) {
		if (left == null || right == null) {
			return false;
		}
		String a = left.trim().toLowerCase(Locale.ROOT);
		String b = right.trim().toLowerCase(Locale.ROOT);
		if (a.startsWith("openai/")) {
			a = a.substring("openai/".length());
		}
		if (b.startsWith("openai/")) {
			b = b.substring("openai/".length());
		}
		return a.equals(b);
	}

	private static boolean isSuccessful(JsonObject record) {
		if (record == null) {
			return false;
		}
		for (String key : new String[] { "success", "ok" }) {
			if (record.has(key) && !record.get(key).isJsonNull()) {
				try {
					return record.get(key).getAsBoolean();
				} catch (RuntimeException ignored) {
				}
			}
		}
		for (String key : new String[] { "statusCode", "status_code", "httpStatus", "http_status" }) {
			double status = number(record, key);
			if (status > 0d) {
				return status >= 200d && status < 300d;
			}
		}
		String status = firstString(record, "status", "state", "result");
		if (status == null) {
			return true;
		}
		String lower = status.toLowerCase(Locale.ROOT);
		return lower.contains("success") || lower.contains("ok") || lower.contains("成功")
				|| lower.matches("2\\d{2}");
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
			return parseNumber(json.get(key));
		} catch (RuntimeException ex) {
			return 0d;
		}
	}

	private static double parseNumber(JsonElement element) {
		if (element == null || element.isJsonNull()) {
			return 0d;
		}
		if (element.isJsonObject()) {
			JsonObject object = element.getAsJsonObject();
			for (String nestedKey : new String[] { "amount", "value", "usd", "total", "cost" }) {
				if (object.has(nestedKey)) {
					return parseNumber(object.get(nestedKey));
				}
			}
			return 0d;
		}
		String text = element.getAsString().replace(",", "").replace("$", "").trim();
		return Double.parseDouble(text);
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
