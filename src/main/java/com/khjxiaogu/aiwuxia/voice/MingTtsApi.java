package com.khjxiaogu.aiwuxia.voice;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.utils.HttpRequestBuilder;
import com.khjxiaogu.aiwuxia.utils.JsonConfig;

/**
 * ming-3.0-tts（{@code C:\GPTSOVITS\ming-tts\API.md}）的 HTTP 调用集合。
 * <p>
 * 只封装串联朗读链路用得到的三个接口：
 * </p>
 * <ul>
 *   <li>{@code POST /tts}：按 {@code ip}（内置音色，可带情感后缀）合成一段 WAV；</li>
 *   <li>{@code GET /voices}：取内置音色 id 列表，用于把情感映射成 {@code 音色_情感} 变体；</li>
 *   <li>{@code GET /health}：健康检查，用来决定 audio 能力是否向服务器声明。</li>
 * </ul>
 * <p>
 * 服务地址取构造参数或 {@code -DmingTtsHost=host:port}，默认 {@value #DEFAULT_HOST}。
 * 该接口无鉴权，仅本机监听。单次耗时约为音频时长的 1.5~1.7 倍，进程刚启动后第一次调用
 * 还会额外加载模型 3~6 秒，因此读超时给得比较宽松。
 * </p>
 */
public final class MingTtsApi {

	/** ming-TTS 默认地址。 */
	public static final String DEFAULT_HOST = "127.0.0.1:8199";
	/** 地址系统属性名。 */
	public static final String HOST_PROPERTY = "mingTtsHost";
	/** 单次合成的读超时：生成耗时是音频时长的 1.5~1.7 倍，长句可能超过一分钟。 */
	private static final int SYNTHESIZE_READ_TIMEOUT_MS = 10 * 60 * 1000;
	/** 健康检查/音色列表的读超时。 */
	private static final int PROBE_READ_TIMEOUT_MS = 3_000;

	/** ming-TTS 地址，形如 {@code 127.0.0.1:8199}。 */
	private final String host;
	/** 音色 id 缓存；只在真的读到非空列表后才缓存，服务未就绪时下次会重试。 */
	private volatile Set<String> voiceIds;

	/** 使用 {@code -DmingTtsHost} 或默认地址。 */
	public MingTtsApi() {
		this(null);
	}

	/**
	 * @param host ming-TTS 地址；为空时取 {@code -DmingTtsHost}，再回落到默认地址
	 */
	public MingTtsApi(String host) {
		String value = host == null || host.trim().isEmpty()
				? System.getProperty(HOST_PROPERTY, DEFAULT_HOST) : host;
		value = value == null ? "" : value.trim();
		while (value.endsWith("/")) {
			value = value.substring(0, value.length() - 1);
		}
		this.host = value.isEmpty() ? DEFAULT_HOST : value;
	}

	/** @return 实际使用的 ming-TTS 地址 */
	public String getHost() {
		return host;
	}

	/**
	 * 调一次 {@code POST /tts}，拿到 WAV 字节。
	 *
	 * @param body 请求体（{@code text} 必填，其余按 doc 里的字段）
	 * @return WAV 字节
	 * @throws IOException 连接失败、非 2xx 或响应为空
	 */
	public byte[] synthesize(JsonObject body) throws IOException {
		if (body == null || !body.has("text")) {
			throw new IllegalArgumentException("ming-TTS 请求缺少 text");
		}
		try {
			HttpRequestBuilder.OpenedConnectionBuilder conn = HttpRequestBuilder.create("http", host)
					.url("/tts")
					.header("Content-Type", "application/json; charset=utf-8")
					.header("Accept", "audio/wav")
					.readTimeout(SYNTHESIZE_READ_TIMEOUT_MS)
					.post(true);
			conn.send(body.toString());
			byte[] data = conn.readBytes();
			if (data == null || data.length == 0) {
				throw new IOException("ming-TTS 没有返回音频数据");
			}
			return data;
		} catch (IOException ex) {
			throw new IOException("ming-TTS 合成失败：" + detailOf(ex), ex);
		}
	}

	/**
	 * 读取内置音色 id 列表（{@code GET /voices}）。
	 * <p>
	 * 仅供把情感映射成 {@code 基础音色_情感} 变体用：拿不到列表时返回空集合，调用方按基础音色
	 * 回退即可，不能因此中断朗读。空结果不缓存，下次会重新尝试。
	 * </p>
	 *
	 * @return 音色 id 集合（含情感变体），永不为 null
	 */
	public Set<String> voiceIds() {
		Set<String> cached = voiceIds;
		if (cached != null) {
			return cached;
		}
		Set<String> loaded = new LinkedHashSet<>();
		try {
			String text = HttpRequestBuilder.create("http", host)
					.url("/voices")
					.readTimeout(PROBE_READ_TIMEOUT_MS)
					.get()
					.readString();
			JsonObject root = JsonParser.parseString(text).getAsJsonObject();
			collectIds(root, "emotional", loaded);
			collectIds(root, "plain", loaded);
		} catch (Throwable ex) {
			System.out.println("[TTS-Chain] 读取 ming-TTS 音色列表失败（" + ex.getMessage()
					+ "），句子情感按基础音色处理");
			return Collections.emptySet();
		}
		if (!loaded.isEmpty()) {
			voiceIds = loaded;
		}
		return loaded;
	}

	/**
	 * 健康检查：{@code GET /health} 能正常返回即视为可用。
	 * <p>
	 * 模型未加载不算不健康：ming-TTS 会在下一次调用时自动加载，只是首句多等 3~6 秒。
	 * </p>
	 *
	 * @return 服务可达时返回 true
	 */
	public boolean isHealthy() {
		try {
			String text = HttpRequestBuilder.create("http", host)
					.url("/health")
					.readTimeout(PROBE_READ_TIMEOUT_MS)
					.get()
					.readString();
			return text != null && text.contains("ok");
		} catch (Throwable ex) {
			return false;
		}
	}

	private static void collectIds(JsonObject root, String key, Set<String> target) {
		JsonArray array = JsonConfig.getArray(root, key);
		if (array == null) {
			return;
		}
		for (JsonElement element : array) {
			if (element != null && element.isJsonPrimitive()) {
				String id = element.getAsString().trim();
				if (!id.isEmpty()) {
					target.add(id);
				}
			}
		}
	}

	/**
	 * 从异常里取对端给出的原因。
	 * <p>
	 * ming-TTS 的错误体是 {@code {"detail": "..."}}，直接把整段 JSON 抛给用户很难读；
	 * 能解析出 {@code detail} 就用它，否则退回原始消息。
	 * </p>
	 */
	private static String detailOf(IOException ex) {
		String message = ex.getMessage() == null ? "" : ex.getMessage().trim();
		if (message.isEmpty()) {
			return "未知错误";
		}
		String trimmed = message.startsWith("{") ? message : "";
		if (trimmed.isEmpty()) {
			return message;
		}
		try {
			JsonObject json = JsonParser.parseString(trimmed).getAsJsonObject();
			String detail = JsonConfig.getTrimmed(json, "detail");
			if (!detail.isEmpty()) {
				return detail;
			}
		} catch (RuntimeException ignored) {
			// 不是 JSON：原样返回
		}
		return message;
	}
}
