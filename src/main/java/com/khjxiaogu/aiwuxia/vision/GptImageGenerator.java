package com.khjxiaogu.aiwuxia.vision;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf;
import com.khjxiaogu.aiwuxia.utils.HttpRequestBuilder;

/**
 * GPT-Image 图像客户端，支持 OpenRouter 与 OpenAI 官方兼容接口。
 * <p>
 * {@code gptImageProvider} 选择提供方：
 * </p>
 * <ul>
 *   <li>{@code openrouter}（默认）：{@code POST {baseUrl}/images}，参考图走 {@code input_references}；</li>
 *   <li>{@code openai}：OpenAI 官方接口，{@code POST {baseUrl}/images/generations}（文生图）与
 *       {@code POST {baseUrl}/images/edits}（multipart 图生图），按 usage/token 成本结算；</li>
 *   <li>{@code relay}：中转站，OpenAI 兼容协议，使用固定按张价结算。</li>
 * </ul>
 * <p>
 * OpenAI 兼容接口的 {@code openaiBaseUrl} 可以指向中转站，例如
 * {@code https://relay.example.com/v1}；路径由客户端拼接，末尾不要带 {@code /}。
 * 配置统一走系统属性（不读写 {@code save/config/image-generation.json}）：
 * </p>
 * <pre>
 * # OpenRouter
 * -DgptImageProvider=openrouter -DopenrouterApiKey=sk-or-...
 * # OpenAI 官方
 * -DgptImageProvider=openai -DopenaiApiKey=sk-...
 * # 中转站
 * -DgptImageProvider=relay -DopenaiApiKey=sk-...
 * -DopenaiBaseUrl=https://relay.example.com/v1 -DopenaiImageModel=gpt-image-2.5
 * </pre>
 * <table border="1">
 * <caption>可配置的系统属性</caption>
 * <tr><th>属性</th><th>默认值</th><th>含义</th></tr>
 * <tr><td>gptImageProvider</td><td>openrouter</td><td>openrouter / openai / relay；未填写时按 key 和 base 推断</td></tr>
 * <tr><td>openrouterApiKey</td><td>无</td><td>OpenRouter API Key，可带 {@code Bearer } 前缀</td></tr>
 * <tr><td>openrouterBaseUrl</td><td>https://openrouter.ai/api/v1</td><td>OpenRouter API 地址</td></tr>
 * <tr><td>gptImageModel</td><td>openai/gpt-image-2.5-sunburst</td><td>OpenRouter 默认模型名</td></tr>
 * <tr><td>gptImageFastModel</td><td>openai/gpt-image-2.5-flare</td><td>OpenRouter 快速档模型名</td></tr>
 * <tr><td>gptImageQualityModel</td><td>openai/gpt-image-2.5-sunburst</td><td>OpenRouter 质量档模型名</td></tr>
 * <tr><td>openaiApiKey</td><td>无</td><td>OpenAI 官方/中转站 API Key，可带 {@code Bearer } 前缀</td></tr>
 * <tr><td>openaiBaseUrl</td><td>https://api.openai.com/v1</td><td>OpenAI 兼容接口地址，可填中转站</td></tr>
 * <tr><td>openaiImageModel</td><td>gpt-image-2.5</td><td>OpenAI 兼容接口基础模型名</td></tr>
 * <tr><td>openaiFastModel</td><td>openaiImageModel-flare</td><td>OpenAI 快速档模型名；不填时自动加 -flare</td></tr>
 * <tr><td>openaiQualityModel</td><td>openaiImageModel-sunburst</td><td>OpenAI 质量档模型名；不填时自动加 -sunburst</td></tr>
 * <tr><td>openaiEditFormat</td><td>multipart</td><td>OpenAI 图生图格式：multipart / json</td></tr>
 * <tr><td>openaiFastQuota</td><td>100000</td><td>中转站 fast 档每张成功生成图片的固定配额（等效 token）</td></tr>
 * <tr><td>openaiHighQuota</td><td>150000</td><td>中转站质量/非 fast 档每张成功生成图片的固定配额（等效 token）</td></tr>
 * <tr><td>openaiRelayDiscount</td><td>1</td><td>中转站折扣比例：1 原价，0.8 为 8 折；兼容 gptImageRelayDiscount</td></tr>
 * <tr><td>openrouterProxyHost</td><td>127.0.0.1</td><td>OpenRouter 代理地址；兼容 openaiProxyHost</td></tr>
 * <tr><td>openrouterProxyPort</td><td>1009</td><td>OpenRouter 代理端口；兼容 openaiProxyPort</td></tr>
 * <tr><td>openrouterProxyType</td><td>http</td><td>OpenRouter 代理类型：http / socks</td></tr>
 * <tr><td>openaiProxyHost</td><td>127.0.0.1</td><td>OpenAI 代理地址；兼容 openrouterProxyHost</td></tr>
 * <tr><td>openaiProxyPort</td><td>1009</td><td>OpenAI 代理端口；兼容 openrouterProxyPort</td></tr>
 * <tr><td>openaiProxyType</td><td>http</td><td>OpenAI 代理类型：http / socks</td></tr>
 * <tr><td>openrouterReferer</td><td>无</td><td>OpenRouter 可选的 HTTP-Referer 请求头</td></tr>
 * <tr><td>openrouterTitle</td><td>无</td><td>OpenRouter 可选的 X-Title 请求头</td></tr>
 * <tr><td>openaiReferer</td><td>无</td><td>OpenAI 可选的 HTTP-Referer 请求头</td></tr>
 * <tr><td>openaiTitle</td><td>无</td><td>OpenAI 可选的 X-Title 请求头</td></tr>
 * <tr><td>gptImageTimeoutMs</td><td>300000</td><td>读超时毫秒数（图片生成通常需要数十秒）</td></tr>
 * <tr><td>gptImageUsdToCny</td><td>OpenRouter 7.2；OpenAI/中转站 7</td><td>美元兑人民币汇率，仅用于计费折算</td></tr>
 * <tr><td>gptImageTextInputPrice</td><td>5</td><td>文本输入单价（美元/百万 token，兜底用）</td></tr>
 * <tr><td>gptImageImageInputPrice</td><td>8</td><td>图片输入单价（美元/百万 token，兜底用）</td></tr>
 * <tr><td>gptImageOutputPrice</td><td>30</td><td>图片输出单价（美元/百万 token，试算用；实际结算优先用 usage.cost）</td></tr>
 * <tr><td>gptImageFallbackPriceYuan</td><td>0</td><td>接口不返回 usage 时的每张兜底价格（元）；0 表示按尺寸/质量估算</td></tr>
 * </table>
 * <p>
 * OpenAI 的图生图默认 multipart；{@code -DopenaiEditFormat=json} 时改为 JSON，
 * 参考图放在 {@code images} 数组里，每个元素是 {@code {"image_url":"data:..."}}；
 * mask 同样是 {@code {"image_url":"data:..."}}。
 * OpenAI 请求固定提交 {@code moderation=low}。
 * </p>
 * <p>
 * OpenAI 中转站按成功生成张数固定计费：基准为 1280 长边、2:3、高质量，
 * fast 档每张 {@code openaiFastQuota}，质量/非 fast 档每张 {@code openaiHighQuota}；
 * 4/5 基准价为输出部分（按像素数 × 质量系数缩放），1/5 为输入部分（基准一张参考图），
 * 每多一张参考图输入部分再增加 1/5 基准价；失败请求不计这笔固定费用。
 * </p>
 * <p>
 * 计费：中转站相关计费逻辑（分组排队、计费日志匹配、quota 换算、折扣）集中在
 * {@link OpenAiRelayGptImageAdapter}：登录后查询同一主机的 Key 用量记录接口
 * {@code GET {protocol:host}/api/key-usage/records}，优先使用记录里的 {@code cost}，
 * 没有时按 {@code quota / 500000} 换算，查不到日志时回退固定按张价。
 * OpenAI 官方与 OpenRouter 按响应里的 {@code usage.cost} 或 token 用量计算成本；
 * 默认汇率 OpenRouter 为 7.2，OpenAI/中转站为 7。
 * </p>
 */
public class GptImageGenerator {

	/** OpenRouter 提供方。 */
	public static final String PROVIDER_OPENROUTER = "openrouter";
	/** OpenAI 官方兼容接口提供方。 */
	public static final String PROVIDER_OPENAI = "openai";
	/** 中转站（OpenAI 兼容协议 + 固定按张价）。 */
	public static final String PROVIDER_RELAY = "relay";
	/** 默认 OpenRouter 接口地址。 */
	public static final String DEFAULT_BASE_URL = "https://openrouter.ai/api/v1";
	/** 默认 OpenAI 官方接口地址。 */
	public static final String DEFAULT_OPENAI_BASE_URL = "https://api.openai.com/v1";
	/** 默认图像模型。 */
	public static final String DEFAULT_MODEL = "openai/gpt-image-2.5-sunburst";
	/** OpenAI 官方接口默认模型（base 名）。 */
	public static final String DEFAULT_OPENAI_MODEL = "gpt-image-2.5";
	/** OpenAI 快速档默认后缀。 */
	public static final String DEFAULT_OPENAI_FAST_SUFFIX = "-flare";
	/** OpenAI 质量档默认后缀。 */
	public static final String DEFAULT_OPENAI_QUALITY_SUFFIX = "-sunburst";
	/** 快速档默认模型（flare：最快的高质量日常生成模型）。 */
	public static final String DEFAULT_FAST_MODEL = "openai/gpt-image-2.5-flare";
	/** 质量档默认模型（sunburst：最擅长编辑精度的模型）。 */
	public static final String DEFAULT_QUALITY_MODEL = "openai/gpt-image-2.5-sunburst";
	/** 默认本地代理地址。 */
	public static final String DEFAULT_PROXY_HOST = "127.0.0.1";
	/** 默认本地代理端口。 */
	public static final int DEFAULT_PROXY_PORT = 1009;
	/** OpenAI / 中转站默认美元兑人民币汇率。 */
	public static final double DEFAULT_USD_TO_CNY = 7d;
	/** OpenRouter 默认美元兑人民币汇率（含手续费）。 */
	public static final double DEFAULT_OPENROUTER_USD_TO_CNY = 7.2d;
	/** 官方文本输入单价（美元/百万 token）。 */
	public static final double DEFAULT_TEXT_INPUT_USD_PER_MILLION = 5d;
	/** 官方图片输入单价（美元/百万 token，GPT-Image-2.5）。 */
	public static final double DEFAULT_IMAGE_INPUT_USD_PER_MILLION = 8d;
	/** 官方图片输出单价（美元/百万 token，GPT-Image-2.5）。 */
	public static final double DEFAULT_OUTPUT_USD_PER_MILLION = 30d;
	/** 单次请求最多生成的图片张数（官方 n 上限为 10）。 */
	public static final int MAX_IMAGES_PER_REQUEST = 10;
	/** 单次改图最多参考图张数（官方上限为 16）。 */
	public static final int MAX_REFERENCE_IMAGES = 16;
	/** 单张参考图大小上限（官方 50MB）。 */
	public static final long MAX_REFERENCE_IMAGE_BYTES = 50L * 1024L * 1024L;
	/** OpenAI 中转站 fast 档每张成功生成图片的默认固定配额。 */
	public static final double DEFAULT_OPENAI_FAST_QUOTA = 100000d;
	/** OpenAI 中转站质量/非 fast 档每张成功生成图片的默认固定配额。 */
	public static final double DEFAULT_OPENAI_HIGH_QUOTA = 150000d;
	/** 中转站默认折扣比例（1 = 不打折）。 */
	public static final double DEFAULT_RELAY_DISCOUNT = 1d;

	/** 尺寸字符串：{@code 宽x高}，兼容中文乘号与空白。 */
	private static final Pattern SIZE_PATTERN = Pattern.compile("^(\\d{2,5})\\s*[xX×]\\s*(\\d{2,5})$");

	private final String provider;
	private final GptImageAdapter adapter;
	private final String apiKey;
	private final String baseUrl;
	private final String model;
	private final String fastModel;
	private final String qualityModel;
	private final String referer;
	private final String title;
	/** OpenAI 图生图强制走 JSON（否则 multipart）。 */
	private final boolean openaiEditJson;
	private final Proxy proxy;
	private final String proxyDescription;
	private final int timeoutMs;
	private final double usdToCny;
	private final double textInputPrice;
	private final double imageInputPrice;
	private final double outputPrice;
	private final double fallbackPriceYuan;

	/** 使用当前 JVM 的 {@link System#getProperties()} 构造。 */
	public GptImageGenerator() {
		this(System.getProperties());
	}

	/**
	 * 从给定属性构造（便于测试或从其它配置源注入）。
	 *
	 * @param properties 配置属性，可为 null
	 */
	public GptImageGenerator(Properties properties) {
		Properties props = properties == null ? new Properties() : properties;
		this.provider = resolveProvider(props);
		boolean openai = PROVIDER_OPENAI.equals(provider) || PROVIDER_RELAY.equals(provider);
		this.apiKey = normalizeApiKey(props.getProperty(openai ? "openaiApiKey" : "openrouterApiKey"));
		this.baseUrl = trimTrailingSlash(firstNonBlank(
				props.getProperty(openai ? "openaiBaseUrl" : "openrouterBaseUrl"),
				openai ? DEFAULT_OPENAI_BASE_URL : DEFAULT_BASE_URL));
		if (openai) {
			this.model = firstNonBlank(props.getProperty("openaiImageModel"), DEFAULT_OPENAI_MODEL);
			String openaiBase = stripOpenAiVariant(this.model);
			this.fastModel = firstNonBlank(props.getProperty("openaiFastModel"),
					openaiBase + DEFAULT_OPENAI_FAST_SUFFIX);
			this.qualityModel = firstNonBlank(props.getProperty("openaiQualityModel"),
					openaiBase + DEFAULT_OPENAI_QUALITY_SUFFIX);
			this.referer = trim(props.getProperty("openaiReferer"));
			this.title = trim(props.getProperty("openaiTitle"));
		} else {
			this.model = firstNonBlank(props.getProperty("gptImageModel"), DEFAULT_MODEL);
			this.fastModel = firstNonBlank(props.getProperty("gptImageFastModel"), DEFAULT_FAST_MODEL);
			this.qualityModel = firstNonBlank(props.getProperty("gptImageQualityModel"), DEFAULT_QUALITY_MODEL);
			this.referer = trim(props.getProperty("openrouterReferer"));
			this.title = trim(props.getProperty("openrouterTitle"));
		}
		this.timeoutMs = Math.max(10_000, parseInt(props.getProperty("gptImageTimeoutMs"), 300_000));
		double defaultRate = PROVIDER_OPENROUTER.equals(provider) ? DEFAULT_OPENROUTER_USD_TO_CNY
				: DEFAULT_USD_TO_CNY;
		this.usdToCny = positiveDouble(props.getProperty("gptImageUsdToCny"), defaultRate);
		this.textInputPrice = positiveDouble(props.getProperty("gptImageTextInputPrice"),
				DEFAULT_TEXT_INPUT_USD_PER_MILLION);
		this.imageInputPrice = positiveDouble(props.getProperty("gptImageImageInputPrice"),
				DEFAULT_IMAGE_INPUT_USD_PER_MILLION);
		this.outputPrice = positiveDouble(props.getProperty("gptImageOutputPrice"),
				DEFAULT_OUTPUT_USD_PER_MILLION);
		this.fallbackPriceYuan = positiveDouble(props.getProperty("gptImageFallbackPriceYuan"), 0d);
		this.openaiEditJson = openai && resolveOpenAiEditJson(props);
		double fastQuota = nonNegativeDouble(props.getProperty("openaiFastQuota"), DEFAULT_OPENAI_FAST_QUOTA);
		double highQuota = nonNegativeDouble(props.getProperty("openaiHighQuota"), DEFAULT_OPENAI_HIGH_QUOTA);
		double relayDiscount = resolveRelayDiscount(props);
		this.adapter = createAdapter(provider, this.openaiEditJson, fastModel, fastQuota, highQuota, relayDiscount);
		this.proxy = resolveProxy(props, openai);
		this.proxyDescription = describeProxy(proxy);
	}

	/** 解析中转站折扣比例：1 为原价，0.8 为 8 折。 */
	private static double resolveRelayDiscount(Properties props) {
		String raw = trim(props.getProperty("openaiRelayDiscount"));
		if (raw == null) {
			raw = trim(props.getProperty("gptImageRelayDiscount"));
		}
		if (raw == null) {
			return DEFAULT_RELAY_DISCOUNT;
		}
		double value;
		try {
			value = Double.parseDouble(raw);
		} catch (NumberFormatException ex) {
			throw new IllegalArgumentException("openaiRelayDiscount 必须是 0-1 之间的数字：" + raw);
		}
		if (value < 0d || value > 1d) {
			throw new IllegalArgumentException("openaiRelayDiscount 必须在 0-1 之间：" + raw);
		}
		return value;
	}

	/** 解析 OpenAI 图生图格式：multipart（默认）或 json。 */
	private static boolean resolveOpenAiEditJson(Properties props) {
		String raw = firstNonBlank(props.getProperty("openaiEditFormat"), "multipart").toLowerCase(Locale.ROOT);
		if ("json".equals(raw)) {
			return true;
		}
		if ("multipart".equals(raw)) {
			return false;
		}
		throw new IllegalArgumentException("openaiEditFormat 必须是 multipart 或 json：" + raw);
	}

	/** 去掉基础模型名末尾已有的 -flare/-sunburst，避免默认 fast/quality 重复后缀。 */
	private static String stripOpenAiVariant(String model) {
		String result = model;
		if (result.endsWith(DEFAULT_OPENAI_FAST_SUFFIX)
				&& result.length() > DEFAULT_OPENAI_FAST_SUFFIX.length()) {
			result = result.substring(0, result.length() - DEFAULT_OPENAI_FAST_SUFFIX.length());
		}
		if (result.endsWith(DEFAULT_OPENAI_QUALITY_SUFFIX)
				&& result.length() > DEFAULT_OPENAI_QUALITY_SUFFIX.length()) {
			result = result.substring(0, result.length() - DEFAULT_OPENAI_QUALITY_SUFFIX.length());
		}
		return result;
	}

	/**
	 * 解析提供方：显式 {@code gptImageProvider} 优先；未显式指定时按已配置的 key 推断，
	 * 两者都有则保持 OpenRouter。
	 * <p>
	 * 兼容旧配置：{@code gptImageProvider=openai} 且 {@code openaiBaseUrl} 不是官方默认地址时，
	 * 按中转站处理；要强制官方地址的兼容接口，写 {@code openai-official}。
	 * </p>
	 */
	private static String resolveProvider(Properties props) {
		String raw = trim(props.getProperty("gptImageProvider"));
		String customBase = trim(props.getProperty("openaiBaseUrl"));
		boolean hasCustomOpenAiBase = customBase != null
				&& !DEFAULT_OPENAI_BASE_URL.equals(trimTrailingSlash(customBase));
		if (raw != null) {
			String lower = raw.toLowerCase(Locale.ROOT);
			if ("relay".equals(lower) || "openai-relay".equals(lower) || "newapi".equals(lower)) {
				return PROVIDER_RELAY;
			}
			if ("openrouter".equals(lower) || "router".equals(lower) || "or".equals(lower)) {
				return PROVIDER_OPENROUTER;
			}
			if ("openai".equals(lower) || "official".equals(lower) || "openai-official".equals(lower)) {
				if ("openai".equals(lower) && hasCustomOpenAiBase) {
					return PROVIDER_RELAY;
				}
				return PROVIDER_OPENAI;
			}
			throw new IllegalArgumentException("gptImageProvider 必须是 openrouter、openai 或 relay：" + raw);
		}
		boolean hasOpenRouter = hasText(props.getProperty("openrouterApiKey"));
		boolean hasOpenAi = hasText(props.getProperty("openaiApiKey"));
		if (!hasOpenRouter && hasOpenAi) {
			return hasCustomOpenAiBase ? PROVIDER_RELAY : PROVIDER_OPENAI;
		}
		return PROVIDER_OPENROUTER;
	}

	/** 按提供方创建协议适配器。 */
	private static GptImageAdapter createAdapter(String provider, boolean openaiEditJson, String fastModel,
			double fastQuota, double highQuota, double relayDiscount) {
		if (PROVIDER_OPENROUTER.equals(provider)) {
			return new OpenRouterGptImageAdapter();
		}
		if (PROVIDER_RELAY.equals(provider)) {
			return new OpenAiRelayGptImageAdapter(openaiEditJson, fastModel, fastQuota, highQuota, relayDiscount);
		}
		return new OpenAiOfficialGptImageAdapter(openaiEditJson);
	}

	/** 当前提供方：{@code openrouter}、{@code openai} 或 {@code relay}。 */
	public String getProvider() {
		return provider;
	}

	/** 是否使用 OpenAI 官方或中转站的 OpenAI 兼容接口。 */
	public boolean isOpenAiProvider() {
		return PROVIDER_OPENAI.equals(provider) || PROVIDER_RELAY.equals(provider);
	}

	/** OpenAI 图生图是否强制走 JSON。 */
	public boolean isOpenAiEditJson() {
		return openaiEditJson;
	}

	/**
	 * 中转站每张成功生成图片的固定配额；OpenRouter/OpenAI 官方或固定配额未启用时返回 0。
	 *
	 * @param model 本次请求模型，可为 null
	 * @return 单张固定配额；0 表示不启用按张计费
	 */
	public double getImageQuota(String model) {
		return adapter.getFixedImageQuota(model);
	}

	/**
	 * 中转站一次请求的总配额（含输出/输入/参考图递增与折扣）；
	 * 其它提供方或未启用固定价时返回 0。
	 *
	 * @param model          本次请求模型
	 * @param size           实际尺寸 {@code 宽x高}
	 * @param quality        实际质量档
	 * @param imageCount     实际成功生成张数
	 * @param referenceCount 参考图数量
	 * @return 总配额；0 表示不启用固定按张价
	 */
	public double getRelayTotalQuota(String model, String size, String quality, int imageCount, int referenceCount) {
		return adapter.getFixedTotalQuota(model, size, quality, imageCount, referenceCount);
	}

	/** API Key 是否已配置。未配置时不应注册工具。 */
	public boolean isConfigured() {
		return apiKey != null && !apiKey.isEmpty();
	}

	/** 当前模型名。 */
	public String getModel() {
		return model;
	}

	/** 快速档模型名。 */
	public String getFastModel() {
		return fastModel;
	}

	/** 质量档模型名。 */
	public String getQualityModel() {
		return qualityModel;
	}

	/** 当前接口地址。 */
	public String getBaseUrl() {
		return baseUrl;
	}

	/** 当前代理的可读描述（直连时为“直连”）。 */
	public String getProxyDescription() {
		return proxyDescription;
	}

	/** 当前读超时毫秒数。 */
	public int getTimeoutMs() {
		return timeoutMs;
	}

	/** 本次请求使用的美元兑人民币汇率。 */
	public double getUsdToCny() {
		return usdToCny;
	}

	/** 供适配器读取的 API Key。 */
	String getApiKeyForAdapter() {
		return apiKey;
	}

	/** 供适配器读取的代理。 */
	Proxy getProxyForAdapter() {
		return proxy;
	}

	/** 图片输出单价（美元/百万 token），用于额度预估。 */
	public double getOutputPrice() {
		return outputPrice;
	}

	/**
	 * 文生图（没有参考图时使用）。
	 *
	 * @param prompt        提示词
	 * @param options       生成参数，可为 null（使用默认值）
	 * @param usageConsumer 用量接收器，成功返回图片后回调一次，可为 null
	 * @return 生成的图片与本次用量
	 * @throws IOException 网络或接口失败
	 */
	public Result generate(String prompt, Options options, Consumer<UsageIntf<?>> usageConsumer) throws IOException {
		Options opts = options == null ? new Options() : options;
		ensureReady(prompt);
		String model = resolveModel(opts);
		Object lock = adapter.requestLock(this, opts, model);
		if (lock != null) {
			synchronized (lock) {
				return generateInternal(prompt, opts, usageConsumer);
			}
		}
		return generateInternal(prompt, opts, usageConsumer);
	}

	private Result generateInternal(String prompt, Options opts, Consumer<UsageIntf<?>> usageConsumer)
			throws IOException {
		String model = resolveModel(opts);
		Object state = adapter.beginRequest(this, opts, model);
		GptImageAdapter.Request request = adapter.buildGenerate(prompt, opts, model);
		JsonObject response = post(request.path, request.contentType, request.body);
		return finishResult(response, opts, usageConsumer, 0, state, prompt, model);
	}

	/**
	 * 图生图 / 多参考图生成。
	 * <p>
	 * OpenRouter 走 {@code POST /images}，参考图编码成 {@code input_references} 的
	 * {@code data:image/...;base64,...}；OpenAI 兼容接口走 {@code POST /images/edits} multipart。
	 * OpenRouter 没有 mask 字段，{@code mask} 在 OpenRouter 下会被忽略。
	 * </p>
	 *
	 * @param images        参考图字节，至少一张
	 * @param mask          可选 mask；OpenAI 下作为 multipart 字段提交，OpenRouter 下忽略
	 * @param prompt        编辑指令
	 * @param options       生成参数，可为 null（使用默认值）
	 * @param usageConsumer 用量接收器，成功返回图片后回调一次，可为 null
	 * @return 生成的图片与本次用量
	 * @throws IOException 网络或接口失败
	 */
	public Result edit(List<InputImage> images, byte[] mask, String prompt, Options options,
			Consumer<UsageIntf<?>> usageConsumer) throws IOException {
		Options opts = options == null ? new Options() : options;
		ensureReady(prompt);
		validateImages(images);
		String model = resolveModel(opts);
		Object lock = adapter.requestLock(this, opts, model);
		if (lock != null) {
			synchronized (lock) {
				return editInternal(images, mask, prompt, opts, usageConsumer);
			}
		}
		return editInternal(images, mask, prompt, opts, usageConsumer);
	}

	private Result editInternal(List<InputImage> images, byte[] mask, String prompt, Options opts,
			Consumer<UsageIntf<?>> usageConsumer) throws IOException {
		String model = resolveModel(opts);
		Object state = adapter.beginRequest(this, opts, model);
		GptImageAdapter.Request request = adapter.buildEdit(images, mask, prompt, opts, model);
		JsonObject response = post(request.path, request.contentType, request.body);
		return finishResult(response, opts, usageConsumer, images.size(), state, prompt, model);
	}

	/** 解析响应并交给适配器补充实际计费，再回调一次用量。 */
	private Result finishResult(JsonObject response, Options opts, Consumer<UsageIntf<?>> usageConsumer,
			int referenceCount, Object state, String prompt, String model) throws IOException {
		final GptImageUsage[] collected = new GptImageUsage[1];
		Result result = parseResponse(response, opts, usage -> {
			if (usage instanceof GptImageUsage) {
				collected[0] = (GptImageUsage) usage;
			}
		}, referenceCount);
		double actualYuan = adapter.finishRequest(this, opts, model, state, result.images.size());
		GptImageUsage usage = collected[0];
		if (actualYuan > 0d && usage != null) {
			usage = new GptImageUsage(usage.images, usage.textInputTokens, usage.imageInputTokens,
					usage.outputTokens, actualYuan);
			result = new Result(result.images, usage);
		}
		if (usageConsumer != null && usage != null) {
			try {
				usageConsumer.accept(usage);
			} catch (Throwable ex) {
				// 计费上报失败不能反过来让已经生成的图片失败
				ex.printStackTrace();
			}
		}
		logCostComparison(prompt, referenceCount, opts, result.images.size(), actualYuan);
		return result;
	}

	/** 校验参考图数量与单张大小。 */
	private static void validateImages(List<InputImage> images) {
		if (images == null || images.isEmpty()) {
			throw new IllegalArgumentException("至少需要一张参考图");
		}
		if (images.size() > MAX_REFERENCE_IMAGES) {
			throw new IllegalArgumentException("参考图最多 " + MAX_REFERENCE_IMAGES + " 张");
		}
		for (int i = 0; i < images.size(); i++) {
			InputImage image = images.get(i);
			if (image == null || image.data == null || image.data.length == 0) {
				throw new IllegalArgumentException("第 " + (i + 1) + " 张参考图为空");
			}
			if (image.data.length > MAX_REFERENCE_IMAGE_BYTES) {
				throw new IllegalArgumentException(
						"第 " + (i + 1) + " 张参考图超过 " + (MAX_REFERENCE_IMAGE_BYTES / (1024 * 1024)) + "MB 上限");
			}
		}
	}

	/** 把参考图编码成 OpenRouter 接受的 base64 data URL。 */
	static String toDataUrl(InputImage image) {
		String mime = image.contentType == null || image.contentType.trim().isEmpty()
				? "image/png"
				: image.contentType.trim();
		return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(image.data);
	}

	/** 校验调用前提。 */
	private void ensureReady(String prompt) {
		if (!isConfigured()) {
			String keyName = isOpenAiProvider() ? "openaiApiKey" : "openrouterApiKey";
			throw new IllegalStateException(
					"缺少图像 API Key：请用 -D" + keyName + "=... 启动（模型 " + model + "）");
		}
		if (prompt == null || prompt.trim().isEmpty()) {
			throw new IllegalArgumentException("提示词不能为空");
		}
	}

	/** 本次请求实际使用的模型：Options 指定优先，否则用实例默认。 */
	private String resolveModel(Options options) {
		if (options != null && options.model != null && !options.model.trim().isEmpty()) {
			return options.model.trim();
		}
		return model;
	}

	/** 文生图 / 图生图共用的 JSON 字段。 */
	static void applyCommon(JsonObject body, Options options) {
		String size = normalizedSize(options.size);
		if (size != null) {
			body.addProperty("size", size);
		}
		if (options.n > 1) {
			body.addProperty("n", Math.min(options.n, MAX_IMAGES_PER_REQUEST));
		}
		body.addProperty("quality", normalizedQuality(options.quality));
		String background = trim(options.background);
		if (background != null) {
			body.addProperty("background", background);
		}
		String format = trim(options.outputFormat);
		if (format != null) {
			body.addProperty("output_format", format);
		}
		if (options.outputCompression != null && isLossyFormat(format)) {
			body.addProperty("output_compression", options.outputCompression.intValue());
		}
	}

	/** 是否为支持压缩率的格式。 */
	private static boolean isLossyFormat(String format) {
		if (format == null) {
			return false;
		}
		String lower = format.toLowerCase(Locale.ROOT);
		return "jpeg".equals(lower) || "jpg".equals(lower) || "webp".equals(lower);
	}

	/** 发送请求并解析 JSON 响应。 */
	private JsonObject post(String path, String contentType, byte[] body) throws IOException {
		HttpRequestBuilder builder = requestBuilder(path).contenttype(contentType);
		HttpRequestBuilder.OpenedConnectionBuilder connection = null;
		try {
			connection = builder.post();
			String text = connection.send(body).readString();
			return parseJson(text);
		} catch (IOException ex) {
			int status = connection == null ? -1 : connection.getResponseCode();
			String errorBody = findErrorBody(ex);
			int ellipsis = errorBody == null ? -1 : errorBody.indexOf('…');
			String detail = friendlyError(ex, status);
			System.err.println("[GPT-Image] 错误体长度=" + (errorBody == null ? 0 : errorBody.length())
					+ "，省略号位置=" + ellipsis);
			System.err.println("[GPT-Image] 请求失败 POST " + path
					+ (status > 0 ? "（HTTP " + status + "）" : "")
					+ "：" + detail);
			throw new GptImageApiException(detail, ex);
		}
	}

	/** 构造带鉴权、代理与超时的请求。 */
	private HttpRequestBuilder requestBuilder(String path) {
		HttpRequestBuilder builder = new HttpRequestBuilder(baseUrl + path)
				.header("Authorization", "Bearer " + apiKey)
				.readTimeout(timeoutMs);
		if (referer != null) {
			builder.header("HTTP-Referer", referer);
		}
		if (title != null) {
			builder.header("X-Title", title);
		}
		if (proxy != null) {
			builder.proxy(proxy);
		}
		return builder;
	}

	/** 解析响应并生成图片与用量。 */
	private Result parseResponse(JsonObject response, Options options, Consumer<UsageIntf<?>> usageConsumer,
			int referenceCount) throws IOException {
		if (response == null) {
			throw new IOException("GPT-Image 接口返回空响应");
		}
		List<ImageResult> images = new ArrayList<>();
		JsonArray data = response.has("data") && response.get("data").isJsonArray()
				? response.getAsJsonArray("data")
				: null;
		if (data != null) {
			for (JsonElement element : data) {
				if (element == null || !element.isJsonObject()) {
					continue;
				}
				JsonObject item = element.getAsJsonObject();
				byte[] bytes = null;
				String base64 = getString(item, "b64_json");
				if (base64 != null && !base64.isEmpty()) {
					bytes = decodeBase64(base64);
				}
				if (bytes == null || bytes.length == 0) {
					String url = getString(item, "url");
					if (url != null && !url.isEmpty()) {
						bytes = download(url);
					}
				}
				if (bytes != null && bytes.length > 0) {
					images.add(new ImageResult(bytes, getString(item, "revised_prompt")));
				}
			}
		}
		if (images.isEmpty()) {
			throw new IOException("GPT-Image 接口没有返回图片数据：" + response);
		}
		GptImageUsage usage = buildUsage(response, images.size(), options, referenceCount);
		if (usageConsumer != null) {
			try {
				usageConsumer.accept(usage);
			} catch (Throwable ex) {
				// 计费上报失败不能反过来让已经生成的图片失败
				ex.printStackTrace();
			}
		}
		return new Result(images, usage);
	}

	/** 按响应 usage 计算成本；没有 usage 时按尺寸/质量兜底。 */
	private GptImageUsage buildUsage(JsonObject response, int imageCount, Options options, int referenceCount) {
		double text = 0d;
		double imageIn = 0d;
		double output = 0d;
		JsonObject usage = response.has("usage") && response.get("usage").isJsonObject()
				? response.getAsJsonObject("usage")
				: null;
		if (usage != null) {
			JsonObject details = usage.has("input_tokens_details")
					&& usage.get("input_tokens_details").isJsonObject()
							? usage.getAsJsonObject("input_tokens_details")
							: null;
			if (details != null) {
				text = number(details, "text_tokens");
				imageIn = number(details, "image_tokens");
			}
			if (text <= 0d && imageIn <= 0d) {
				// OpenRouter 用 prompt_tokens；OpenAI 兼容实现可能用 input_tokens
				text = number(usage, "prompt_tokens");
				if (text <= 0d) {
					text = number(usage, "input_tokens");
				}
			}
			output = number(usage, "output_tokens");
			if (output <= 0d) {
				output = number(usage, "completion_tokens");
			}
			if (output <= 0d) {
				double total = number(usage, "total_tokens");
				double input = Math.max(text, number(usage, "input_tokens"));
				if (total > input) {
					output = total - input;
				}
			}
		}
		// 中转站固定价优先：4/5 输出部分 + 1/5 输入部分 + 每张参考图递增 1/5 基准价
		Options effectiveOptions = options == null ? new Options() : options;
		if (adapter.usesFixedPricing() && getImageQuota(effectiveOptions.model) > 0d) {
			double totalQuota = getRelayTotalQuota(effectiveOptions.model, effectiveOptions.size,
					effectiveOptions.quality, imageCount, referenceCount);
			return new GptImageUsage(imageCount, text, imageIn, output,
					totalQuota / GptImageUsage.TOKENS_PER_YUAN);
		}
		if (usage != null) {
			// OpenRouter 直接返回本次实际扣费（美元），优先使用
			double costUsd = number(usage, "cost");
			if (costUsd > 0d) {
				return new GptImageUsage(imageCount, text, imageIn, output, costUsd * usdToCny);
			}
		}
		double priceYuan;
		if (usage != null && (text > 0d || imageIn > 0d || output > 0d)) {
			double costUsd = text * textInputPrice / 1_000_000d
					+ imageIn * imageInputPrice / 1_000_000d
					+ output * outputPrice / 1_000_000d;
			priceYuan = costUsd * usdToCny;
		} else if (fallbackPriceYuan > 0d) {
			priceYuan = fallbackPriceYuan * imageCount;
		} else {
			priceYuan = estimateFallbackYuan(imageCount, options);
		}
		return new GptImageUsage(imageCount, text, imageIn, output, priceYuan);
	}

	/**
	 * 没有 usage 时的兜底成本估算：按 GPT-Image 系列 1024×1024 各质量档的输出 token 数
	 * 随像素数线性换算。2.5 的实际 token 消耗可能不同，接口返回 usage 时以 usage 为准，
	 * 也可以用 {@code -DgptImageFallbackPriceYuan} 直接指定每张价格。
	 */
	private double estimateFallbackYuan(int imageCount, Options options) {
		long pixels = pixelsOf(options == null ? null : options.size);
		String quality = normalizeQualityForEstimate(options == null ? null : options.quality);
		double tokensPerPixel;
		if ("low".equals(quality)) {
			tokensPerPixel = 272d / (1024d * 1024d);
		} else if ("high".equals(quality)) {
			tokensPerPixel = 4160d / (1024d * 1024d);
		} else {
			tokensPerPixel = 1056d / (1024d * 1024d);
		}
		double costUsd = pixels * tokensPerPixel * outputPrice / 1_000_000d * imageCount;
		return costUsd * usdToCny;
	}

	/** 图片远程下载（同样走代理）。 */
	private byte[] download(String url) throws IOException {
		if (url.startsWith("data:")) {
			int comma = url.indexOf(',');
			if (comma < 0) {
				throw new IOException("无法解析 data URL");
			}
			String meta = url.substring(5, comma).toLowerCase(Locale.ROOT);
			String payload = url.substring(comma + 1);
			if (!meta.contains(";base64")) {
				throw new IOException("只支持 base64 编码的 data URL 图片");
			}
			return decodeBase64(payload);
		}
		HttpRequestBuilder builder = new HttpRequestBuilder(url).readTimeout(timeoutMs);
		if (proxy != null) {
			builder.proxy(proxy);
		}
		return builder.get().readBytes();
	}

	/** 解析 JSON 响应体。 */
	private static JsonObject parseJson(String text) throws IOException {
		if (text == null || text.trim().isEmpty()) {
			throw new IOException("GPT-Image 接口返回空响应");
		}
		try {
			JsonElement element = JsonParser.parseString(text);
			if (element == null || !element.isJsonObject()) {
				throw new IOException("GPT-Image 接口返回的不是 JSON 对象：" + text);
			}
			return element.getAsJsonObject();
		} catch (RuntimeException ex) {
			throw new IOException("GPT-Image 接口响应解析失败：" + text, ex);
		}
	}

	/** 把底层异常转成便于模型理解的提示，尽量保留接口返回的具体错误信息。 */
	private String friendlyError(IOException ex, int status) {
		Throwable root = ex;
		while (root.getCause() != null && root.getCause() != root) {
			root = root.getCause();
		}
		String http = status > 0 ? "HTTP " + status : "";
		String body = findErrorBody(ex);
		String apiError = formatApiError(body);
		if (apiError != null) {
			return "GPT-Image 接口错误" + (http.isEmpty() ? "" : "（" + http + "）") + "：" + apiError;
		}
		if (root instanceof ConnectException) {
			return "无法连接 GPT-Image 接口（代理 " + proxyDescription + "）：" + root.getMessage()
					+ "；请确认本地代理已启动，或检查代理配置";
		}
		if (root instanceof SocketTimeoutException) {
			return "GPT-Image 接口请求超时（" + timeoutMs + "ms）：" + root.getMessage();
		}
		String message = body;
		if (message == null || message.trim().isEmpty()) {
			message = ex.getMessage();
		}
		if (message == null || message.trim().isEmpty()) {
			message = root.toString();
		}
		return "GPT-Image 接口请求失败" + (http.isEmpty() ? "" : "（" + http + "）")
				+ "（代理 " + proxyDescription + "）：" + message;
	}

	/**
	 * 从异常链里找接口返回的原始响应体。
	 * <p>
	 * {@code HttpRequestBuilder} 在 HTTP 错误时会把响应体作为 IOException 的 message 抛出，
	 * 外层再包一层友好提示；这里沿 cause 链找到第一个看起来像 JSON 的 message。
	 * </p>
	 */
	private static String findErrorBody(Throwable ex) {
		Throwable current = ex;
		String fallback = null;
		while (current != null) {
			String message = current.getMessage();
			if (message != null && !message.trim().isEmpty()) {
				if (fallback == null) {
					fallback = message;
				}
				String trimmed = message.trim();
				if (trimmed.startsWith("{") || trimmed.contains("\"error\"")) {
					return trimmed;
				}
			}
			current = current.getCause();
		}
		return fallback;
	}

	/**
	 * 只检查错误响应是否为 JSON，并原样返回，不再拼接 {@code (code ...)} 之类的后缀。
	 * <p>
	 * 这样模型看到的内容与接口返回一致，避免把服务端已有的字段和本地生成的提示混在一起。
	 * </p>
	 */
	private static String formatApiError(String raw) {
		if (raw == null || raw.trim().isEmpty()) {
			return null;
		}
		String text = raw.trim();
		int start = text.indexOf('{');
		if (start < 0) {
			return null;
		}
		try {
			JsonElement element = JsonParser.parseString(text.substring(start));
			if (element == null || !element.isJsonObject()) {
				return null;
			}
			return element.toString();
		} catch (RuntimeException ex) {
			return null;
		}
	}

	/** base64 图片解码，容忍换行与空白。 */
	private static byte[] decodeBase64(String raw) throws IOException {
		try {
			return Base64.getMimeDecoder().decode(raw);
		} catch (IllegalArgumentException ex) {
			throw new IOException("图片 base64 解码失败：" + ex.getMessage(), ex);
		}
	}

	/** 解析代理：优先当前提供方的 openrouter/openai 代理，其次另一个提供方，再次标准 https.proxy*，最后默认本地代理。 */
	private static Proxy resolveProxy(Properties props, boolean openai) {
		String firstHost = openai ? "openaiProxyHost" : "openrouterProxyHost";
		String secondHost = openai ? "openrouterProxyHost" : "openaiProxyHost";
		String firstPort = openai ? "openaiProxyPort" : "openrouterProxyPort";
		String secondPort = openai ? "openrouterProxyPort" : "openaiProxyPort";
		String firstType = openai ? "openaiProxyType" : "openrouterProxyType";
		String secondType = openai ? "openrouterProxyType" : "openaiProxyType";
		String host = trim(props.getProperty(firstHost));
		if (host == null) {
			host = trim(props.getProperty(secondHost));
		}
		if (host == null) {
			host = trim(props.getProperty("https.proxyHost"));
		}
		if (host == null) {
			host = DEFAULT_PROXY_HOST;
		}
		if ("none".equalsIgnoreCase(host) || "direct".equalsIgnoreCase(host) || "off".equalsIgnoreCase(host)) {
			return null;
		}
		int port = parseInt(props.getProperty(firstPort),
				parseInt(props.getProperty(secondPort),
						parseInt(props.getProperty("https.proxyPort"), DEFAULT_PROXY_PORT)));
		if (port <= 0 || port > 65535) {
			port = DEFAULT_PROXY_PORT;
		}
		String type = trim(props.getProperty(firstType));
		if (type == null) {
			type = trim(props.getProperty(secondType));
		}
		Proxy.Type proxyType = type != null && type.toLowerCase(Locale.ROOT).startsWith("socks")
				? Proxy.Type.SOCKS
				: Proxy.Type.HTTP;
		try {
			return new Proxy(proxyType, new InetSocketAddress(host, port));
		} catch (IllegalArgumentException ex) {
			return null;
		}
	}

	/** 代理的可读描述。 */
	private static String describeProxy(Proxy proxy) {
		if (proxy == null) {
			return "直连";
		}
		Object address = proxy.address();
		return proxy.type().name().toLowerCase(Locale.ROOT) + " " + String.valueOf(address);
	}

	/** 规范化 API Key：去空白并允许直接粘贴 {@code Bearer xxx}。 */
	private static String normalizeApiKey(String raw) {
		String key = trim(raw);
		if (key == null) {
			return null;
		}
		if (key.regionMatches(true, 0, "Bearer ", 0, 7)) {
			key = key.substring(7).trim();
		}
		return key.isEmpty() ? null : key;
	}

	/** 尺寸：auto/空返回 null（不发送），其余必须是 宽x高。 */
	private static String normalizedSize(String raw) {
		String size = trim(raw);
		if (size == null || "auto".equalsIgnoreCase(size)) {
			return null;
		}
		Matcher matcher = SIZE_PATTERN.matcher(size);
		if (!matcher.matches()) {
			throw new IllegalArgumentException("size 必须是 auto 或 宽x高（例如 1024x1024）");
		}
		int width = Integer.parseInt(matcher.group(1));
		int height = Integer.parseInt(matcher.group(2));
		if (width < 256 || height < 256 || width > 4096 || height > 4096) {
			throw new IllegalArgumentException("size 的宽高必须在 256-4096 之间");
		}
		return width + "x" + height;
	}

	/** 质量：默认 high；不支持 auto。2.5 的 sunburst/flare 额外支持 xhigh/max。 */
	private static String normalizedQuality(String raw) {
		String quality = trim(raw);
		if (quality == null) {
			return "high";
		}
		String lower = quality.toLowerCase(Locale.ROOT);
		if (!"low".equals(lower) && !"medium".equals(lower) && !"high".equals(lower) && !"xhigh".equals(lower)
				&& !"max".equals(lower)) {
			throw new IllegalArgumentException("quality 必须是 low/medium/high/xhigh/max（不支持 auto）");
		}
		return lower;
	}

	/** 兜底估算用的质量档位（默认 high；xhigh/max 按 high 估算）。 */
	private static String normalizeQualityForEstimate(String raw) {
		String quality = trim(raw);
		if (quality == null) {
			return "high";
		}
		String lower = quality.toLowerCase(Locale.ROOT);
		if ("low".equals(lower)) {
			return "low";
		}
		if ("high".equals(lower) || "xhigh".equals(lower) || "max".equals(lower)) {
			return "high";
		}
		return "medium";
	}

	/** 尺寸像素数；无法解析时按 1024×1024。 */
	private static long pixelsOf(String raw) {
		String size = trim(raw);
		if (size == null) {
			return 1024L * 1024L;
		}
		Matcher matcher = SIZE_PATTERN.matcher(size);
		if (!matcher.matches()) {
			return 1024L * 1024L;
		}
		try {
			long width = Long.parseLong(matcher.group(1));
			long height = Long.parseLong(matcher.group(2));
			return Math.max(1L, width * height);
		} catch (RuntimeException ex) {
			return 1024L * 1024L;
		}
	}

	/** 取 JSON 字符串字段。 */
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

	/** 取 JSON 数字字段。 */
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

	/** 去首尾空白；空白返回 null。 */
	private static String trim(String value) {
		if (value == null) {
			return null;
		}
		String trimmed = value.trim();
		return trimmed.isEmpty() ? null : trimmed;
	}

	/** 第一个非空白值。 */
	private static String firstNonBlank(String value, String fallback) {
		String trimmed = trim(value);
		return trimmed == null ? fallback : trimmed;
	}

	/** 是否包含非空白文本。 */
	private static boolean hasText(String value) {
		return trim(value) != null;
	}

	/** 去掉末尾斜杠。 */
	private static String trimTrailingSlash(String value) {
		String result = value;
		while (result.endsWith("/")) {
			result = result.substring(0, result.length() - 1);
		}
		return result;
	}

	/** 解析正整数；失败用默认值。 */
	private static int parseInt(String raw, int fallback) {
		String value = trim(raw);
		if (value == null) {
			return fallback;
		}
		try {
			return Integer.parseInt(value);
		} catch (NumberFormatException ex) {
			return fallback;
		}
	}

	/** 解析正浮点数；失败或非正数用默认值。 */
	private static double positiveDouble(String raw, double fallback) {
		String value = trim(raw);
		if (value == null) {
			return fallback;
		}
		try {
			double parsed = Double.parseDouble(value);
			return parsed > 0d && !Double.isNaN(parsed) && !Double.isInfinite(parsed) ? parsed : fallback;
		} catch (NumberFormatException ex) {
			return fallback;
		}
	}

	/** 非负 double；缺失/非法时用默认值，0 合法。 */
	private static double nonNegativeDouble(String raw, double fallback) {
		String value = trim(raw);
		if (value == null) {
			return fallback;
		}
		try {
			double parsed = Double.parseDouble(value);
			return parsed >= 0d && !Double.isNaN(parsed) && !Double.isInfinite(parsed) ? parsed : fallback;
		} catch (NumberFormatException ex) {
			return fallback;
		}
	}

	/**
	 * 估算 GPT-Image 一次生成的输出 token（额度预检用）。
	 * <p>
	 * 公式与线上额度试算保持一致：
	 * </p>
	 * <pre>
	 * BASE = low:16, medium:24, high:48, xhigh:64, max:96
	 * s = BASE[quality] / (max(w,h) / min(w,h))
	 * k = 对 s 做 half-to-even 取整
	 * t = ceil(BASE[quality] * k * (2,000,000 + w*h) / 4,000,000)
	 * 2.6 模型再乘 MULT_26（low:4.2, medium:3.3, 其它:1）
	 * </pre>
	 *
	 * @param width   宽（16 的倍数）
	 * @param height  高（16 的倍数）
	 * @param quality 质量档
	 * @param model   模型名
	 * @return 输出 token
	 */
	public static long estimateOutputTokens(int width, int height, String quality, String model) {
		if (width <= 0 || height <= 0 || width % 16 != 0 || height % 16 != 0) {
			throw new IllegalArgumentException("尺寸必须是 16 的倍数");
		}
		int longEdge = Math.max(width, height);
		int shortEdge = Math.min(width, height);
		long pixels = (long) width * height;
		if (longEdge > 3840 || (double) longEdge / shortEdge > 3d) {
			throw new IllegalArgumentException("尺寸超出支持范围");
		}
		if (pixels < 655_360L || pixels > 8_294_400L) {
			throw new IllegalArgumentException("总像素超出支持范围");
		}
		String q = quality == null ? "high" : quality.trim().toLowerCase(Locale.ROOT);
		int base;
		switch (q) {
		case "low":
			base = 16;
			break;
		case "medium":
			base = 24;
			break;
		case "xhigh":
			base = 64;
			break;
		case "max":
			base = 96;
			break;
		case "high":
		default:
			base = 48;
			q = "high";
			break;
		}
		double s = (double) base / ((double) longEdge / shortEdge);
		long k = (long) Math.floor(s);
		if (s - k == 0.5d) {
			// half-to-even，与 Python round / JS 行为一致
			k = k + (k % 2);
		} else {
			k = Math.round(s);
		}
		double f = (double) base * k;
		long tokens = (long) Math.ceil(f * (2_000_000d + (double) pixels) / 4_000_000d);
		if (model != null && model.contains("gpt-image-2.6")) {
			double mult;
			switch (q) {
			case "low":
				mult = 4.2d;
				break;
			case "medium":
				mult = 3.3d;
				break;
			default:
				mult = 1d;
				break;
			}
			tokens = (long) Math.ceil(tokens * mult);
		}
		return tokens;
	}

	/**
	 * 计费试算：按输出 token、文本输入和参考图输入折算本次人民币成本。
	 * <p>
	 * 口径：
	 * </p>
	 * <ul>
	 *   <li>输出 token 用 {@link #estimateOutputTokens(int, int, String, String)} 估算，再乘张数；</li>
	 *   <li>文本输入按 1 字 = 1 token；</li>
	 *   <li>图片输入按平均 1,500 token/张；</li>
	 *   <li>价格取 {@code gptImageOutputPrice / gptImageTextInputPrice / gptImageImageInputPrice}，
	 *       再乘汇率；不走 batch 折扣。</li>
	 * </ul>
	 *
	 * @param prompt         提示词，可为 null
	 * @param referenceCount 参考图数量
	 * @param width          宽（16 的倍数）
	 * @param height         高（16 的倍数）
	 * @param quality        质量档
	 * @param n              生成张数
	 * @param model          模型名
	 * @return 预计人民币成本（元）
	 */
	public double estimateCostYuan(String prompt, int referenceCount, int width, int height, String quality, int n,
			String model) {
		long outputPerImage = estimateOutputTokens(width, height, quality, model);
		double outputTokens = (double) outputPerImage * Math.max(1, n);
		double textTokens = prompt == null ? 0d : prompt.codePointCount(0, prompt.length());
		double imageTokens = Math.max(0, referenceCount) * 1500d;
		double costUsd = (outputTokens * outputPrice + textTokens * textInputPrice
				+ imageTokens * imageInputPrice) / 1_000_000d;
		return costUsd * usdToCny;
	}

	/**
	 * 计费试算的等效配额：人民币成本按本站 1 元 = 500000 等效 token 折算。
	 *
	 * @param prompt         提示词，可为 null
	 * @param referenceCount 参考图数量
	 * @param width          宽（16 的倍数）
	 * @param height         高（16 的倍数）
	 * @param quality        质量档
	 * @param n              生成张数
	 * @param model          模型名
	 * @return 预计配额（等效 token）
	 */
	public double estimateQuota(String prompt, int referenceCount, int width, int height, String quality, int n,
			String model) {
		return estimateCostYuan(prompt, referenceCount, width, height, quality, n, model)
				* GptImageUsage.TOKENS_PER_YUAN;
	}

	/**
	 * 后台打印本次请求的 token 试算成本与中转站固定成本的差额。
	 * <p>
	 * 只在启用了中转站固定按张价时打印；OpenRouter 等未配置固定价的情况跳过。
	 * </p>
	 */
	private void logCostComparison(String prompt, int referenceCount, Options options, int imageCount,
			double actualYuan) {
		Options opts = options == null ? new Options() : options;
		String model = resolveModel(opts);
		double perImageQuota = getImageQuota(model);
		if (perImageQuota <= 0d || imageCount <= 0) {
			return;
		}
		try {
			int[] size = parseDimensions(opts.size);
			double tokenYuan = estimateCostYuan(prompt, referenceCount, size[0], size[1],
					opts.quality, imageCount, model);
			double relayYuan;
			if (actualYuan > 0d) {
				relayYuan = actualYuan;
			} else {
				relayYuan = getRelayTotalQuota(model, opts.size, opts.quality, imageCount, referenceCount)
						/ GptImageUsage.TOKENS_PER_YUAN;
			}
			double ratio = tokenYuan > 0d ? relayYuan / tokenYuan * 100d : 0d;
			System.out.println("[GPT-Image] 实际扣除/试算价格="
					+ String.format(Locale.ROOT, "%.2f", ratio) + "%");
		} catch (RuntimeException ex) {
			System.out.println("[GPT-Image] 计费试算失败");
		}
	}

	/** 解析 {@code 宽x高} 尺寸。 */
	private static int[] parseDimensions(String size) {
		Matcher matcher = SIZE_PATTERN.matcher(size == null ? "" : size.trim());
		if (!matcher.matches()) {
			throw new IllegalArgumentException("尺寸格式错误");
		}
		return new int[] { Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)) };
	}

	/** 改图参数。 */
	public static class Options {
		/** 本次请求使用的模型；null/空时使用实例默认模型。 */
		public String model;
		/** 尺寸：由工具按长边 + 比例换算后的 {@code 宽x高}。 */
		public String size = "1024x1024";
		/** 质量：low/medium/high/xhigh/max，默认 high；不支持 auto。 */
		public String quality = "high";
		/** 生成张数，1-{@link GptImageGenerator#MAX_IMAGES_PER_REQUEST}。 */
		public int n = 1;
		/** 背景：auto/opaque/transparent。 */
		public String background;
		/** 输出格式：png/jpeg/webp；null 使用接口默认（png）。 */
		public String outputFormat;
		/** 输出压缩率 0-100，仅 jpeg/webp 有效。 */
		public Integer outputCompression;

		/** 输出图片的扩展名（用于对象存储键）。 */
		public String extension() {
			String format = outputFormat == null ? "" : outputFormat.trim().toLowerCase(Locale.ROOT);
			if ("jpeg".equals(format) || "jpg".equals(format)) {
				return "jpg";
			}
			if ("webp".equals(format)) {
				return "webp";
			}
			return "png";
		}

		/** 面向用户的压缩档位说明（明确标注有损）。 */
		public String compressionLabel() {
			String format = outputFormat == null ? "" : outputFormat.trim().toLowerCase(Locale.ROOT);
			if ("jpeg".equals(format) || "jpg".equals(format)) {
				return "有损 JPEG" + (outputCompression == null ? "" : "（压缩率 " + outputCompression + "）");
			}
			if ("webp".equals(format)) {
				return "WebP" + (outputCompression == null ? "" : "（压缩率 " + outputCompression + "）");
			}
			return "无损 PNG";
		}
	}

	/** 一张参考图。 */
	public static final class InputImage {
		public final byte[] data;
		public final String filename;
		public final String contentType;

		public InputImage(byte[] data, String filename, String contentType) {
			this.data = data;
			this.filename = filename;
			this.contentType = contentType;
		}
	}

	/** 一张生成结果。 */
	public static final class ImageResult {
		public final byte[] data;
		public final String revisedPrompt;

		public ImageResult(byte[] data, String revisedPrompt) {
			this.data = data;
			this.revisedPrompt = revisedPrompt;
		}
	}

	/** 一次请求的结果：图片与用量。 */
	public static final class Result {
		public final List<ImageResult> images;
		public final GptImageUsage usage;

		public Result(List<ImageResult> images, GptImageUsage usage) {
			this.images = images;
			this.usage = usage;
		}
	}

	/**
	 * 带完整接口错误信息的异常。
	 * <p>
	 * 工具层遇到本异常时直接把 {@link #getMessage()} 返回给模型，避免再走“取最底层异常”
	 * 而丢掉 HTTP 状态、OpenRouter 返回的 error.message/type/code/metadata 等信息。
	 * </p>
	 */
	public static class GptImageApiException extends IOException {
		public GptImageApiException(String message, Throwable cause) {
			super(message, cause);
		}
	}
}
