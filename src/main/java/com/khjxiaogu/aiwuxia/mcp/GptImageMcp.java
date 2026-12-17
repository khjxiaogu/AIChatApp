package com.khjxiaogu.aiwuxia.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.llm.AIOutput;
import com.khjxiaogu.aiwuxia.llm.AIRequest;
import com.khjxiaogu.aiwuxia.llm.AIRequest.ReasoningStrength;
import com.khjxiaogu.aiwuxia.llm.AIRequest.TaskType;
import com.khjxiaogu.aiwuxia.llm.LLMConnector;
import com.khjxiaogu.aiwuxia.llm.ModelRouteException;
import com.khjxiaogu.aiwuxia.llm.ToolData;
import com.khjxiaogu.aiwuxia.llm.ToolJob;
import com.khjxiaogu.aiwuxia.llm.ToolProvider;
import com.khjxiaogu.aiwuxia.llm.ToolResult;
import com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallDisplay;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallPresenter;
import com.khjxiaogu.aiwuxia.objectstorage.ObjectStorageProvider;
import com.khjxiaogu.aiwuxia.state.Role;
import com.khjxiaogu.aiwuxia.state.history.message.ImageContent;
import com.khjxiaogu.aiwuxia.state.history.message.MutableMessageContents;
import com.khjxiaogu.aiwuxia.utils.FileUtil;
import com.khjxiaogu.aiwuxia.utils.JsonConfig;
import com.khjxiaogu.aiwuxia.utils.ObjectId;
import com.khjxiaogu.aiwuxia.vision.GptImageGenerator;
import com.khjxiaogu.aiwuxia.vision.GptImageUsage;

/**
 * GPT-Image 图像 MCP 工具，支持 OpenRouter 与 OpenAI 官方兼容接口。
 * <p>
 * 按调用场景选择参考图的处理方式：
 * </p>
 * <ul>
 *   <li>直接版：按是否提供参考图自动选择图生图 / 文生图；</li>
 *   <li>对话绘画：当前助手直接按名称选择内置图，可与用户图片 id 混排，不调用选图模型；</li>
 *   <li>agent 版：先从内置参考图中挑选画面需要的角色/服装参考图，再生成；agent 不查看图片，
 *       只根据提示词文本选择，并把参考图说明按实际图号追加在提示词末尾。</li>
 * </ul>
 * <p>
 * 生成结果上传到图片存储，工具结果里同时给出图片 id 与 {@link ImageContent}。
 * 凭据、代理与模型名全部来自 {@link GptImageGenerator} 读取的系统属性，
 * 未配置对应 provider 的 API Key 时调用方不应注册本工具。
 * </p>
 * <p>
 * 计费：生成成功后由 {@link GptImageGenerator} 回报一次 {@link GptImageUsage}
 * （按接口返回的 token 或尺寸/质量兜底估算），计入当前 {@link AIOutput} 的配额；
 * 失败、参数错误与审核拒绝不记账。
 * </p>
 */
public class GptImageMcp implements ToolProvider {

	/** 两个版本共用的工具名。 */
	public static final String TOOL_NAME = "gpt_edit_image";
	/** 兼容旧名：直接生成版本。 */
	public static final String TOOL_EDIT = TOOL_NAME;
	/** 兼容旧名：agent 版本，与实际工具名一致。 */
	public static final String TOOL_AGENT = TOOL_NAME;

	/** 低压缩档的 JPEG 质量（数值越高压缩越轻，仍是有损）。 */
	private static final int LOW_COMPRESSION_QUALITY = 90;
	/** 高压缩档的 JPEG 质量（体积更小，有损更明显）。 */
	private static final int HIGH_COMPRESSION_QUALITY = 60;
	/** 官方最小像素数：低于该值直接报错。 */
	private static final long MIN_PIXELS = 655_360L;
	/** 官方最大分辨率 3840×2160 的像素数。 */
	private static final long MAX_PIXELS = 3840L * 2160L;
	/** 官方最大边长。 */
	private static final int MAX_EDGE = 3840;
	/** 官方最大短边（3840×2160 的短边）。 */
	private static final int MAX_SHORT_EDGE = 2160;
	/** 长边默认值：1280，可保证所有支持比例都不低于最小像素数。 */
	private static final int DEFAULT_LONG_EDGE = 1280;
	private static final String DEFAULT_QUALITY = "high";
	/** 各入口共用的工具描述。 */
	private static final String TOOL_DESCRIPTION = "使用 GPT-Image 生成或编辑图片："
			+ "提供参考图时提示词中需要按顺序对应图1、图2等…"
			+ "生成结果会保存到图片存储并返回图片 id；需要在回复里展示时再调用发送图片工具。";

	private final GptImageGenerator generator;
	/** 工具说明、实际请求与配额预估共用同一默认画质。 */
	private final String defaultQuality;
	private final ObjectStorageProvider tos;
	/** 内置参考图：名称 → 图片地址。 */
	private final Map<String, String> builtInReferences;
	private enum ReferenceMode { DIRECT, PAINTER, AGENT }
	private final ReferenceMode referenceMode;
	/**
	 * MCP 模式：结果只放图片 Content，不再在文本里重复写图片 id。
	 * <p>
	 * 与 SDXL 的 contentIdMode 一致：MCP 服务端会把 ImageContent 的 id 统一转换成媒体链接，
	 * 文本里再写一次 id 会导致同一个图片链接出现两次。
	 * </p>
	 */
	private final boolean contentIdMode;
	/** 是否把工具声明为异步：MCP 服务端会返回 task_id，由 mcp_task_result 查询。 */
	private final boolean async;
	private final List<ToolData> tools = new ArrayList<>();

	/**
	 * 直接版：按是否有参考图自动选择文生图 / 图生图。
	 *
	 * @param generator OpenRouter 图像客户端
	 * @param tos       生成图片的对象存储，可为 null（此时工具返回失败）
	 */
	public GptImageMcp(GptImageGenerator generator, ObjectStorageProvider tos) {
		this(generator, tos, Collections.emptyMap(), false, false, false);
	}

	/**
	 * agent 版：先从内置参考图中挑选参考图，再生成。
	 *
	 * @param generator         OpenRouter 图像客户端
	 * @param tos               生成图片的对象存储，可为 null（此时工具返回失败）
	 * @param builtInReferences 内置参考图（名称 → 图片地址）
	 */
	public GptImageMcp(GptImageGenerator generator, ObjectStorageProvider tos,
			Map<String, String> builtInReferences) {
		this(generator, tos, builtInReferences, true, false, false);
	}

	/**
	 * @param generator         OpenRouter 图像客户端
	 * @param tos               生成图片的对象存储，可为 null（此时工具返回失败）
	 * @param builtInReferences 内置参考图（名称 → 图片地址）
	 * @param useAgent          是否使用 agent 版实现；没有内置参考图时自动退回直接版
	 */
	public GptImageMcp(GptImageGenerator generator, ObjectStorageProvider tos,
			Map<String, String> builtInReferences, boolean useAgent) {
		this(generator, tos, builtInReferences, useAgent, false, false);
	}

	/**
	 * @param generator         OpenRouter 图像客户端
	 * @param tos               生成图片的对象存储，可为 null（此时工具返回失败）
	 * @param builtInReferences 内置参考图（名称 → 图片地址）
	 * @param useAgent          是否使用 agent 版实现；没有内置参考图时自动退回直接版
	 * @param contentIdMode     true 表示结果里只放图片 Content，不在文本里重复写图片 id（MCP 模式）
	 */
	public GptImageMcp(GptImageGenerator generator, ObjectStorageProvider tos,
			Map<String, String> builtInReferences, boolean useAgent, boolean contentIdMode) {
		this(generator, tos, builtInReferences, useAgent, contentIdMode, false);
	}

	/**
	 * @param generator         OpenRouter 图像客户端
	 * @param tos               生成图片的对象存储，可为 null（此时工具返回失败）
	 * @param builtInReferences 内置参考图（名称 → 图片地址）
	 * @param useAgent          是否使用 agent 版实现；没有内置参考图时自动退回直接版
	 * @param contentIdMode     true 表示结果里只放图片 Content，不在文本里重复写图片 id（MCP 模式）
	 * @param async             true 表示注册为异步任务（MCP 服务端返回 task_id）
	 */
	public GptImageMcp(GptImageGenerator generator, ObjectStorageProvider tos,
			Map<String, String> builtInReferences, boolean useAgent, boolean contentIdMode, boolean async) {
		this(generator, tos, builtInReferences, useAgent ? ReferenceMode.AGENT : ReferenceMode.DIRECT,
				contentIdMode, async);
	}

	/** 对话绘画默认使用 low，独立生图页与外部 MCP 保留各自的默认值。 */
	public static GptImageMcp createPainter(GptImageGenerator generator, ObjectStorageProvider tos,
			Map<String, String> builtInReferences) {
		return new GptImageMcp(generator, tos, builtInReferences, ReferenceMode.PAINTER, false, false);
	}

	private GptImageMcp(GptImageGenerator generator, ObjectStorageProvider tos,
			Map<String, String> builtInReferences, ReferenceMode mode, boolean contentIdMode, boolean async) {
		this.generator = generator;
		this.defaultQuality = mode == ReferenceMode.PAINTER ? "low" : DEFAULT_QUALITY;
		this.tos = tos;
		this.builtInReferences = builtInReferences == null ? Collections.emptyMap()
				: Collections.unmodifiableMap(new LinkedHashMap<>(builtInReferences));
		this.referenceMode = mode;
		this.contentIdMode = contentIdMode;
		this.async = async;
		tools.add(mode == ReferenceMode.AGENT && !this.builtInReferences.isEmpty()
				? createAgentTool() : createEditTool());
	}

	/**
	 * 使用系统属性创建直接版工具集。
	 *
	 * @param tos 生成图片的对象存储
	 * @return MCP 工具集
	 */
	public static GptImageMcp create(ObjectStorageProvider tos) {
		return createDirect(tos);
	}

	/**
	 * 使用系统属性与内置参考图创建 agent 版工具集。
	 *
	 * @param tos               生成图片的对象存储
	 * @param builtInReferences 内置参考图（名称 → 图片地址）
	 * @return MCP 工具集
	 */
	public static GptImageMcp create(ObjectStorageProvider tos, Map<String, String> builtInReferences) {
		return createAgent(tos, builtInReferences);
	}

	/** 创建直接版（按参考图自动选择文生图 / 图生图）。 */
	public static GptImageMcp createDirect(ObjectStorageProvider tos) {
		return new GptImageMcp(new GptImageGenerator(), tos, Collections.emptyMap(), false);
	}

	/** 创建 agent 版（先从内置参考图挑选参考图，再生成）。 */
	public static GptImageMcp createAgent(ObjectStorageProvider tos, Map<String, String> builtInReferences) {
		return new GptImageMcp(new GptImageGenerator(), tos, builtInReferences, true);
	}

	@Override
	public Collection<ToolData> getTools() {
		return tools;
	}

	/**
	 * 对话绘画的内置图清单由会话提供，工具参数只说明输入格式。
	 *
	 * @param name 工具名
	 * @return 已填好描述与参数的 builder
	 */
	private ToolData.Builder commonImageTool(String name, boolean async) {
		String reference = "参考图（可选，多张用英文逗号分隔，最多 "
				+ GptImageGenerator.MAX_REFERENCE_IMAGES + " 张）";
		if (referenceMode == ReferenceMode.PAINTER)
			reference += "。用户上传图或历史作品";
		return new ToolData.Builder(name, TOOL_DESCRIPTION)
				.putOptionalUrlParam("reference", reference, "参考图")
				.putParam("prompt", "画面提示词，用中文自然语言描述。有参考图时先按顺序简要说明图1、图2…各自的作用，再用一两句话概括画面内容；没有参考图时直接概括画面。不要写角色特征和图片细节，人名保留原名，整体保持简练。", "提示词")
				.putOptionalParam("speed", "生成速度：fast 更快，quality 更精细；默认 quality。", "生成速度")
				.putOptionalParam("transparent", "是否生成透明背景；不填时由模型自动决定。", "透明背景")
				.putOptionalParam("long_edge", "长边像素数，默认 " + DEFAULT_LONG_EDGE
						+ "；不是 16 的倍数时向上取整。换算后的总像素至少 "
						+ MIN_PIXELS + " 。", "长边")
				.putOptionalParam("aspect_ratio",
						"比例：16:9/9:16/4:3/3:4/3:2/2:3/1:1，默认 1:1；"
								+ "换算后不得超过 3840x2160。",
						"比例")
				.putOptionalParam("quality", "质量：low/medium/high/xhigh/max，默认 " + defaultQuality + "。", "质量")
				.putOptionalParam("n", "生成张数，1-" + GptImageGenerator.MAX_IMAGES_PER_REQUEST + "，默认 1。", "张数")
				.putOptionalParam("compression",
						"压缩档位：none(无损 PNG)、low(低压缩，有损 JPEG)、high(高压缩，有损 JPEG)；默认 none。",
						"压缩档位")
				.async(async)
				.quotaEstimator(this::estimateQuota);
	}

	/** 图像工具：有参考图走图生图，没有参考图走文生图。 */
	private ToolData createEditTool() {
		return commonImageTool(TOOL_EDIT, async)
				.presenter(referenceMode == ReferenceMode.PAINTER
						? call -> painterDisplay(JsonParser.parseString(call.function.arguments).getAsJsonObject())
						: ToolCallPresenter.ofArgument("GPT 图像", "prompt"))
				.tool((data, output, context) -> ToolJob.supply(job -> {
					JsonObject jo;
					try {
						jo = JsonParser.parseString(data).getAsJsonObject();
					} catch (RuntimeException ex) {
						return ToolResult.text("参数错误：无法解析工具参数。");
					}
					String prompt = JsonConfig.getNonBlankString(jo, "prompt", "");
					if (prompt.isEmpty()) {
						return ToolResult.text("参数错误：缺少提示词 prompt。");
					}
					List<String> references = QwenImageMcp
							.splitReferences(JsonConfig.getNonBlankString(jo, "reference", ""));
					if (references.size() > GptImageGenerator.MAX_REFERENCE_IMAGES) {
						return ToolResult.text(
								"参数错误：参考图最多 " + GptImageGenerator.MAX_REFERENCE_IMAGES + " 张。");
					}
					if (tos == null) {
						return ToolResult.failure("图片存储不可用，无法保存图片。");
					}
					GptImageGenerator.Options options;
					try {
						options = parseOptions(jo, generator, defaultQuality);
					} catch (IllegalArgumentException ex) {
						return ToolResult.text("参数错误：" + ex.getMessage());
					}
					try {
						long etaMs = generationEtaMs(jo);
						if (!references.isEmpty())
							job.running(null, etaMs, "正在读取参考图");
						List<GptImageGenerator.InputImage> inputs = loadReferences(references, output);
						return runGeneration(prompt, inputs, options, output, job, etaMs);
					} catch (IllegalArgumentException ex) {
						return ToolResult.failure("参数错误：" + ex.getMessage());
					} catch (Throwable ex) {
						return failure(ex);
					}
				}))
				.build();
	}

	/** 带参考图选择 agent 的图像工具。 */
	private ToolData createAgentTool() {
		return commonImageTool(TOOL_AGENT, async)
				.presenter(ToolCallPresenter.ofArgument("GPT 图像", "prompt"))
				.tool((data, output, context) -> ToolJob.supply(job -> {
					JsonObject jo;
					try {
						jo = JsonParser.parseString(data).getAsJsonObject();
					} catch (RuntimeException ex) {
						return ToolResult.text("参数错误：无法解析工具参数。");
					}
					String prompt = JsonConfig.getNonBlankString(jo, "prompt", "");
					if (prompt.isEmpty()) {
						return ToolResult.text("参数错误：缺少提示词 prompt。");
					}
					List<String> references = QwenImageMcp
							.splitReferences(JsonConfig.getNonBlankString(jo, "reference", ""));
					if (references.size() > GptImageGenerator.MAX_REFERENCE_IMAGES) {
						return ToolResult.text(
								"参数错误：参考图最多 " + GptImageGenerator.MAX_REFERENCE_IMAGES + " 张。");
					}
					if (tos == null) {
						return ToolResult.failure("图片存储不可用，无法保存图片。");
					}
					GptImageGenerator.Options options;
					try {
						options = parseOptions(jo, generator, defaultQuality);
					} catch (IllegalArgumentException ex) {
						return ToolResult.text("参数错误：" + ex.getMessage());
					}
					try {
						long etaMs = generationEtaMs(jo);
						job.running(null, etaMs, "正在分析提示词并挑选参考图");
						List<GptImageGenerator.InputImage> userInputs = loadReferences(references, output);
						Map<String, String> selected = Collections.synchronizedMap(new LinkedHashMap<>());
						String refDescription = selectReferences(prompt, references, selected,
								output == null ? null : output::addUsage);
						String finalPrompt = prompt.trim();
						if (!refDescription.isEmpty()) {
							finalPrompt = finalPrompt + "\n\n" + refDescription;
						}
						List<GptImageGenerator.InputImage> inputs = new ArrayList<>(userInputs);
						int index = references.size();
						synchronized (selected) {
							for (Map.Entry<String, String> entry : selected.entrySet()) {
								inputs.add(loadBuiltInImage(entry.getKey(), entry.getValue(), ++index));
							}
						}
						return runGeneration(finalPrompt, inputs, options, output, job, etaMs);
					} catch (IllegalArgumentException ex) {
						return ToolResult.text("参数错误：" + ex.getMessage());
					} catch (Throwable ex) {
						return failure(ex);
					}
				}))
				.build();
	}

	/**
	 * 从工具参数解析生成选项；非法值抛 {@link IllegalArgumentException}。
	 *
	 * @param jo        工具参数
	 * @param generator 图像客户端，用于取 fast/quality 模型名
	 * @return 生成选项
	 */
	public static GptImageGenerator.Options parseOptions(JsonObject jo, GptImageGenerator generator) {
		return parseOptions(jo, generator, DEFAULT_QUALITY);
	}

	/** 速度决定模型和预计用时，独立于 low、high 等输出画质。 */
	private static boolean fastMode(JsonObject jo) {
		String speed = JsonConfig.getNonBlankString(jo, "speed", "quality").trim().toLowerCase(Locale.ROOT);
		switch (speed) {
		case "快速": case "速度优先": case "fast": return true;
		case "质量": case "质量优先": case "quality": return false;
		default: throw new IllegalArgumentException("speed 必须是 fast/quality");
		}
	}

	private static long generationEtaMs(JsonObject jo) {
		return fastMode(jo) ? 30_000L : 90_000L;
	}

	/** 只展示本次实际传入的参考图，保留图号顺序，不把存储地址放进详情。 */
	private ToolCallDisplay painterDisplay(JsonObject jo) {
		GptImageGenerator.Options options = parseOptions(jo, generator, defaultQuality);
		List<String> refs = QwenImageMcp.splitReferences(JsonConfig.getNonBlankString(jo, "reference", ""));
		String title = (refs.isEmpty() ? "GPT 文生图" : "GPT 图生图") + (fastMode(jo) ? " · 速度优先" : " · 质量优先");
		StringBuilder detail = new StringBuilder(options.size.replace('x', '×'))
				.append(" · 画质 ").append(options.quality).append(" · ").append(options.n).append(" 张");
		if ("transparent".equals(options.background))
			detail.append(" · 透明背景");
		for (int i = 0; i < refs.size(); i++) {
			String ref = refs.get(i);
			detail.append("\n图").append(i + 1).append("  ")
					.append(builtInReferences.containsKey(ref) ? ref : "用户参考图");
		}
		detail.append("\n\n").append(JsonConfig.getNonBlankString(jo, "prompt", ""));
		return ToolCallDisplay.of(title, new MutableMessageContents(detail.toString()));
	}

	private static GptImageGenerator.Options parseOptions(JsonObject jo, GptImageGenerator generator,
			String defaultQuality) {
		GptImageGenerator.Options options = new GptImageGenerator.Options();
		options.model = fastMode(jo) ? generator.getFastModel() : generator.getQualityModel();
		int longEdge = JsonConfig.getInt(jo, "long_edge", DEFAULT_LONG_EDGE);
		String ratio = JsonConfig.getNonBlankString(jo, "aspect_ratio", "1:1");
		options.size = computeSize(longEdge, ratio);
		String quality = JsonConfig.getNonBlankString(jo, "quality", defaultQuality);
		if ("auto".equalsIgnoreCase(quality)) {
			throw new IllegalArgumentException("quality 不支持 auto，可省略使用默认 " + defaultQuality + "，或使用 low/medium/high/xhigh/max");
		}
		options.quality = choice(quality, "quality", new String[] { "low", "medium", "high", "xhigh", "max" });
		options.n = JsonConfig.getInt(jo, "n", 1);
		if (options.n < 1 || options.n > GptImageGenerator.MAX_IMAGES_PER_REQUEST) {
			throw new IllegalArgumentException(
					"n 必须是 1-" + GptImageGenerator.MAX_IMAGES_PER_REQUEST + " 的整数");
		}
		// 是否透明：不填保持 null（由接口自动决定），true/false 映射到透明/不透明
		if (JsonConfig.has(jo, "transparent")) {
			options.background = JsonConfig.getBool(jo, "transparent", false) ? "transparent" : "opaque";
		}
		applyCompression(options, JsonConfig.getNonBlankString(jo, "compression", "none"));
		if ("transparent".equals(options.background) && !"png".equals(options.outputFormat)) {
			throw new IllegalArgumentException("透明背景必须使用 compression=none（无损 PNG）");
		}
		return options;
	}

	/**
	 * 额度预估：按工具完整入参估算本次生成需要的配额。
	 * <p>
	 * OpenAI 中转站按张固定计费时返回总配额（4/5 输出按像素/质量缩放 + 1/5 输入 +
	 * 每张参考图递增 1/5）；否则用
	 * {@link #parseOptions(JsonObject, GptImageGenerator)} 解析参数，再按
	 * {@link GptImageGenerator#estimateQuota(String, int, int, int, String, int, String)}
	 * 试算：输出 token × 张数 + 文本 1 字 1 token + 参考图 1500 token/张。
	 * 无法预估时返回负数。
	 * </p>
	 *
	 * @param arguments 工具完整入参 JSON 字符串
	 * @return 预计配额（等效 token）；负数表示无法预估
	 */
	double estimateQuota(String arguments) {
		try {
			JsonObject jo = JsonParser.parseString(arguments).getAsJsonObject();
			GptImageGenerator.Options options = parseOptions(jo, generator, defaultQuality);
			String prompt = JsonConfig.getNonBlankString(jo, "prompt", "");
			int referenceCount = QwenImageMcp
					.splitReferences(JsonConfig.getNonBlankString(jo, "reference", "")).size();
			// OpenAI 中转站：4/5 输出部分按像素/质量缩放 + 1/5 输入部分 + 每张参考图递增 1/5
			if (generator.getImageQuota(options.model) > 0d) {
				return generator.getRelayTotalQuota(options.model, options.size, options.quality,
						Math.max(1, options.n), referenceCount);
			}
			int[] size = parseSize(options.size);
			return generator.estimateQuota(prompt, referenceCount, size[0], size[1], options.quality,
					options.n, options.model);
		} catch (Throwable ex) {
			return -1d;
		}
	}

	/** 解析 {@code 宽x高}。 */
	private static int[] parseSize(String size) {
		String value = size == null ? "" : size.trim().toLowerCase(Locale.ROOT);
		int x = value.indexOf('x');
		if (x <= 0 || x >= value.length() - 1) {
			throw new IllegalArgumentException("尺寸格式错误");
		}
		return new int[] { Integer.parseInt(value.substring(0, x).trim()),
				Integer.parseInt(value.substring(x + 1).trim()) };
	}

	/**
	 * 长边 + 比例换算为实际尺寸。
	 * <p>
	 * 长边与算出的短边都向上取到 16 的倍数；总像素低于
	 * {@value #MIN_PIXELS} 或超过官方 3840×2160 限制时抛参数错误。
	 * </p>
	 *
	 * @param rawLongEdge 长边像素数
	 * @param ratioString 比例：16:9/9:16/4:3/3:4/3:2/2:3/1:1
	 * @return 实际尺寸字符串 {@code 宽x高}
	 */
	static String computeSize(int rawLongEdge, String ratioString) {
		if (rawLongEdge <= 0) {
			throw new IllegalArgumentException("long_edge 必须是正整数");
		}
		if (rawLongEdge > MAX_EDGE) {
			throw new IllegalArgumentException("long_edge 不能超过 " + MAX_EDGE);
		}
		int longEdge = roundUpTo16(rawLongEdge);
		String ratio = ratioString == null ? "1:1" : ratioString.trim().toLowerCase(Locale.ROOT);
		int width;
		int height;
		switch (ratio) {
		case "16:9":
			width = longEdge;
			height = ceilTo16((long) longEdge * 9 / 16);
			break;
		case "9:16":
			height = longEdge;
			width = ceilTo16((long) longEdge * 9 / 16);
			break;
		case "4:3":
			width = longEdge;
			height = ceilTo16((long) longEdge * 3 / 4);
			break;
		case "3:4":
			height = longEdge;
			width = ceilTo16((long) longEdge * 3 / 4);
			break;
		case "3:2":
			width = longEdge;
			height = ceilTo16((long) longEdge * 2 / 3);
			break;
		case "2:3":
			height = longEdge;
			width = ceilTo16((long) longEdge * 2 / 3);
			break;
		case "1:1":
			width = longEdge;
			height = longEdge;
			break;
		default:
			throw new IllegalArgumentException("aspect_ratio 必须是 16:9/9:16/4:3/3:4/3:2/2:3/1:1");
		}
		long pixels = (long) width * height;
		if (pixels < MIN_PIXELS) {
			throw new IllegalArgumentException("请求尺寸 " + width + "x" + height + " 只有 " + pixels
					+ " 像素，低于最小 " + MIN_PIXELS + " 像素；请增大 long_edge");
		}
		if (width > MAX_EDGE || height > MAX_EDGE || Math.min(width, height) > MAX_SHORT_EDGE
				|| pixels > MAX_PIXELS) {
			throw new IllegalArgumentException("请求尺寸 " + width + "x" + height
					+ " 超出官方上限（最大 3840x2160，短边不超过 2160）；请减小 long_edge 或更换比例");
		}
		return width + "x" + height;
	}

	/** 向上取到 16 的倍数。 */
	private static int ceilTo16(long value) {
		return (int) (((value + 15L) / 16L) * 16L);
	}

	/** 长边向上取到 16 的倍数。 */
	private static int roundUpTo16(int value) {
		return ceilTo16(value);
	}

	/**
	 * 压缩档位映射到输出格式与压缩率。
	 * <p>
	 * {@code none} 使用无损 PNG；{@code low}/{@code high} 使用有损 JPEG，
	 * 分别对应较高的画质和更小的体积。中文“无损/低/高”也接受。
	 * </p>
	 */
	static void applyCompression(GptImageGenerator.Options options, String raw) {
		String value = raw == null ? "none" : raw.trim().toLowerCase(Locale.ROOT);
		switch (value) {
		case "none":
		case "lossless":
		case "无损":
			options.outputFormat = "png";
			options.outputCompression = null;
			return;
		case "low":
		case "低":
			options.outputFormat = "jpeg";
			options.outputCompression = Integer.valueOf(LOW_COMPRESSION_QUALITY);
			return;
		case "high":
		case "高":
			options.outputFormat = "jpeg";
			options.outputCompression = Integer.valueOf(HIGH_COMPRESSION_QUALITY);
			return;
		default:
			throw new IllegalArgumentException(
					"compression 必须是 none/low/high（none 为无损 PNG，low/high 为有损 JPEG）");
		}
	}

	/**
	 * 按传入顺序加载参考图，不重排、不自动增补，以免图号与提示词错位。
	 *
	 * @param references 对象存储图片 id，对话绘画也接受配置中的内置图名称
	 * @param output     用量接收器，可为 null
	 * @return 参考图字节
	 * @throws IOException 读取失败
	 */
	private List<GptImageGenerator.InputImage> loadReferences(List<String> references, AIOutput output)
			throws IOException {
		List<GptImageGenerator.InputImage> inputs = new ArrayList<>();
		if (references == null || references.isEmpty()) {
			return inputs;
		}
		if (tos == null) {
			throw new IllegalStateException("图片存储不可用，无法读取参考图。");
		}
		for (int i = 0; i < references.size(); i++) {
			String id = references.get(i);
			if (referenceMode == ReferenceMode.PAINTER) {
				if (builtInReferences.containsKey(id)) {
					inputs.add(loadBuiltInImage(id, builtInReferences.get(id), i + 1));
					continue;
				}
				if (!ObjectId.isId(id)) {
					throw new IllegalArgumentException("图" + (i + 1) + "不是有效图片 id 或内置图名，请核对参考图清单。");
				}
			}
			if (!tos.exists(id, output == null ? null : output::addUsage)) {
				throw new IllegalArgumentException("参考图" + ObjectId.shortId(id) + "已清理或不存在。");
			}
			byte[] bytes = tos.download(id, output == null ? null : output::addUsage);
			if (bytes == null || bytes.length == 0) {
				throw new IllegalArgumentException("参考图" + ObjectId.shortId(id) + "为空。");
			}
			if (bytes.length > GptImageGenerator.MAX_REFERENCE_IMAGE_BYTES) {
				throw new IllegalArgumentException("参考图" + ObjectId.shortId(id) + "超过 "
						+ (GptImageGenerator.MAX_REFERENCE_IMAGE_BYTES / (1024 * 1024)) + "MB 上限，请压缩后再试。");
			}
			String contentType = tos.contentType(id, output == null ? null : output::addUsage);
			inputs.add(new GptImageGenerator.InputImage(bytes,
					"image-" + (i + 1) + "." + extensionOfMime(contentType), contentType));
		}
		return inputs;
	}

	private static GptImageGenerator.InputImage loadBuiltInImage(String name, String url, int index)
			throws IOException {
		byte[] bytes;
		try {
			bytes = fetchReferenceBytes(url);
		} catch (IOException ex) {
			// 地址可能包含签名，不向模型或网页返回底层下载异常。
			throw new IOException("无法读取内置参考图“" + name + "”。");
		}
		if (bytes == null || bytes.length == 0)
			throw new IllegalArgumentException("内置参考图“" + name + "”为空。");
		if (bytes.length > GptImageGenerator.MAX_REFERENCE_IMAGE_BYTES)
			throw new IllegalArgumentException("内置参考图“" + name + "”超过 "
					+ (GptImageGenerator.MAX_REFERENCE_IMAGE_BYTES / (1024 * 1024)) + "MB 上限，请更换参考图。");
		String contentType = contentTypeOfUrl(url);
		return new GptImageGenerator.InputImage(bytes, "builtin-" + index + "." + extensionOfMime(contentType),
				contentType);
	}

	/**
	 * 工具失败结果：接口异常直接使用完整错误信息，其它异常取根因。
	 */
	private static ToolResult failure(Throwable ex) {
		if (ex instanceof GptImageGenerator.GptImageApiException) {
			return ToolResult.failure("GPT-Image 生成失败：" + ex.getMessage());
		}
		return ToolResult.failure("GPT-Image 生成失败：" + QwenImageMcp.rootMessage(ex));
	}

	/**
	 * 按是否有参考图选择文生图 / 图生图并保存结果。
	 */
	private ToolResult runGeneration(String prompt, List<GptImageGenerator.InputImage> inputs,
			GptImageGenerator.Options options, AIOutput output, ToolJob<ToolResult> job, long etaMs) throws IOException {
		String finalPrompt = prompt;
		// 对话绘画由主助手写明图号与用途，不能根据台词里出现的名字另加角色提醒。
		String reminder = referenceMode == ReferenceMode.PAINTER ? "" : buildCharacterReminder(prompt);
		if (!reminder.isEmpty()) {
			finalPrompt = finalPrompt + "\n\n" + reminder;
		}
		boolean edit = inputs != null && !inputs.isEmpty();
		// 接口等待阶段没有真实百分比，让前端按预计总耗时显示估算进度。
		job.running(null, etaMs, edit ? "正在参考原图绘制" : "正在绘制");
		GptImageGenerator.Result result = edit
				? generator.edit(inputs, null, finalPrompt, options, output == null ? null : output::addUsage)
				: generator.generate(finalPrompt, options, output == null ? null : output::addUsage);
		job.running(0.9d, etaMs, "正在保存图片");
		return uploadResults(tos, result.images, options, output);
	}

	/**
	 * 提示词里提到内置参考图中的角色名时，在最终提示词末尾加一句角色提醒。
	 * <p>
	 * 只做名称匹配，不改写用户提示词；提醒用于防止图片模型漏掉已提到的角色。
	 * </p>
	 */
	private String buildCharacterReminder(String prompt) {
		if (prompt == null || prompt.trim().isEmpty() || builtInReferences.isEmpty()) {
			return "";
		}
		List<String> mentioned = new ArrayList<>();
		for (String name : builtInReferences.keySet()) {
			if (name == null) {
				continue;
			}
			int dash = name.indexOf('-');
			if (dash < 0) {
				dash = name.indexOf('－');
			}
			if (dash < 0) {
				dash = name.indexOf('—');
			}
			if (dash <= 0) {
				continue;
			}
			String character = name.substring(0, dash).trim();
			if (!character.isEmpty() && prompt.contains(character) && !mentioned.contains(character)) {
				mentioned.add(character);
			}
		}
		if (mentioned.isEmpty()) {
			return "";
		}
		return "角色提醒：提示词中提到了 " + String.join("、", mentioned)
				+ "，请仔细甄别这些角色及其对应的参考图。";
	}

	/**
	 * 运行参考图选择 agent：挑选内置参考图，并返回按实际图号编写的参考图说明。
	 *
	 * @param prompt   用户提示词
	 * @param userRefs 用户已附加的参考图 id
	 * @param selected 输出：本次选中的内置参考图（名称 → 地址）
	 * @param usageConsumer 用量接收器，可为 null
	 * @return 参考图说明；没有参考图时返回空串
	 */
	private String selectReferences(String prompt, List<String> userRefs, Map<String, String> selected,
			Consumer<UsageIntf<?>> usageConsumer) {
		int maxAttach = Math.max(0, GptImageGenerator.MAX_REFERENCE_IMAGES - userRefs.size());
		AIRequest.Builder builder = AIRequest.builder("gptImageAgent").modelHint("deepseek/pro")
				.taskType(TaskType.STORY).strength(ReasoningStrength.MEDIUM).temperature(0.2f).maxTokens(16384);
		builder.addHistoryItem(Role.SYSTEM, buildAgentSystemPrompt());
		builder.addHistoryItem(Role.USER, buildAgentUserMessage(prompt, userRefs));
		String raw = "";
		try {
			AIOutput inner = LLMConnector.call(builder.build());
			// 先记 agent 用量，再做内容解析：即使后面的 JSON 解析/图片生成失败，
			// agent 已经产生的模型费用也要保留在本次调用的用量收集器里。
			if (usageConsumer != null) {
				for (UsageIntf<?> usage : inner.getUsages()) {
					try {
						usageConsumer.accept(usage);
					} catch (Throwable t) {
						// 子 agent 的用量上报失败不能影响图片生成
						t.printStackTrace();
					}
				}
			}
			raw = FileUtil.printAndCollectContent(inner.getContent()).toText().trim();
		} catch (ModelRouteException | IOException ex) {
			// 选图失败不阻断生成：退回只描述用户已附加的参考图
			ex.printStackTrace();
		} catch (Throwable ex) {
			ex.printStackTrace();
		}
		Map<String, String> purposes = new LinkedHashMap<>();
		for (ReferenceChoice choice : parseReferenceChoices(raw)) {
			if (maxAttach <= 0 || selected.size() >= maxAttach) {
				break;
			}
			String url = builtInReferences.get(choice.name);
			if (url == null || selected.containsKey(choice.name)) {
				continue;
			}
			selected.put(choice.name, url);
			purposes.put(choice.name, choice.purpose);
		}
		return buildReferenceSection(userRefs, selected, purposes);
	}

	/**
	 * 页面直调用：用参考图选择 agent 从内置清单中挑选参考图，并把结果拼到最终提示词。
	 * <p>
	 * 用户上传的参考图会排在前面；agent 只会追加内置参考图。agent 的用量写入
	 * {@code usageConsumer}，调用方需要在失败时也结算这部分费用。
	 * </p>
	 *
	 * @param prompt        用户提示词
	 * @param userInputs    用户已上传的参考图，可为 null
	 * @param usageConsumer 用量接收器，可为 null
	 * @return 最终提示词与全部参考图
	 * @throws IOException 内置参考图读取失败
	 */
	public AgentResult resolveAgentReferences(String prompt, List<GptImageGenerator.InputImage> userInputs,
			Consumer<UsageIntf<?>> usageConsumer) throws IOException {
		List<GptImageGenerator.InputImage> inputs = new ArrayList<>();
		if (userInputs != null) {
			inputs.addAll(userInputs);
		}
		if (inputs.size() >= GptImageGenerator.MAX_REFERENCE_IMAGES) {
			return new AgentResult(prompt == null ? "" : prompt.trim(), inputs);
		}
		List<String> userRefs = new ArrayList<>();
		for (int i = 0; i < inputs.size(); i++) {
			userRefs.add("");
		}
		Map<String, String> selected = new LinkedHashMap<>();
		String refDescription = selectReferences(prompt, userRefs, selected, usageConsumer);
		int index = inputs.size();
		for (Map.Entry<String, String> entry : selected.entrySet()) {
			byte[] bytes = fetchReferenceBytes(entry.getValue());
			if (bytes == null || bytes.length == 0) {
				throw new IOException("内置参考图为空");
			}
			if (bytes.length > GptImageGenerator.MAX_REFERENCE_IMAGE_BYTES) {
				throw new IOException("内置参考图超过大小上限");
			}
			String contentType = contentTypeOfUrl(entry.getValue());
			inputs.add(new GptImageGenerator.InputImage(bytes,
					"builtin-" + (++index) + "." + extensionOfMime(contentType), contentType));
		}
		String finalPrompt = prompt == null ? "" : prompt.trim();
		if (!refDescription.isEmpty()) {
			finalPrompt = finalPrompt + "\n\n" + refDescription;
		}
		String reminder = buildCharacterReminder(finalPrompt);
		if (!reminder.isEmpty()) {
			finalPrompt = finalPrompt + "\n\n" + reminder;
		}
		return new AgentResult(finalPrompt, inputs);
	}

	/** 页面直调时 agent 解析出的最终提示词与参考图。 */
	public static final class AgentResult {
		public final String prompt;
		public final List<GptImageGenerator.InputImage> inputs;

		AgentResult(String prompt, List<GptImageGenerator.InputImage> inputs) {
			this.prompt = prompt;
			this.inputs = inputs;
		}
	}

	/** 参考图选择 agent 的系统提示词。 */
	private String buildAgentSystemPrompt() {
		StringBuilder sb = new StringBuilder();
		sb.append("你是一个参考图选择助手。你只负责根据用户提示词，从内置参考图清单中挑选画面需要的角色/服装参考图，"
				+ "并输出 JSON。\n");
		sb.append("规则：\n");
		sb.append("1. 只挑选用户提示词里明确出现或明显需要的角色/服装；画面中没有出现的角色不要选。\n");
		sb.append("2. 用户已附加的参考图已经占用图1..图N，不要为这些角色重复选择内置参考图；"
				+ "只根据用户提示词文本判断，不要查看或识别用户参考图。\n");
		sb.append("3. 角色优先：提示词明确给出角色名时，必须选该角色自己的参考图，同一角色只选一套。\n");
		sb.append("   - 提示词明确提到的服装与该角色的某个条目一致：选该条目；\n");
		sb.append("   - 提示词没有明确提到服装，或提到的服装在内置清单里完全没有对应条目："
				+ "选该角色的第一张参考图（清单中该角色最靠前的条目）。\n");
		sb.append("4. 不要猜服装：不能因为服装类型相近就换成其他角色；默认不借用其他角色的服装，"
				+ "只有第5条明确声明的情况才可借用。\n");
		sb.append("5. 借用服装限制：默认不要借用其他角色的服装。只有提示词明确声明以下两种情况之一时，"
				+ "才可借用同性别角色的同款服装：\n");
		sb.append("   - 某角色穿另一个角色的服装（例如“扬雨晴穿归海枫的校服”）；\n");
		sb.append("   - 使用某作品/设定的服装（例如“穿XX作品/XX设定的校服”）。\n");
		sb.append("   借用时 purpose 必须写明“借用<被借用角色>的<服装>作为<目标角色>的服装参考”；"
				+ "参考图清单里的参考图，除另行声明外默认都是女性，判断同性别时按此默认；"
				+ "只有提示词明确声明性别不同时，才不要借用。\n");
		sb.append("   没有上述明确声明时，即使该角色缺少对应服装条目，也不要借用，按第3条选该角色第一张图。\n");
		sb.append("   如果提示词提到的服装在内置清单里完全不存在，也不要借用。\n");
		sb.append("6. 参考图遵循必要原则：只附加画面确实需要的角色/服装，不要为了凑数、补全外观或泛泛补充而附加；"
				+ "没有必要时输出空数组。\n");
		sb.append("7. 只输出 JSON，不要输出原提示词、解释或 markdown。格式：\n");
		sb.append("{\"references\":[{\"name\":\"扬雨晴-校服\",\"purpose\":\"确定扬雨晴的校服造型\"}]}\n");
		sb.append("8. name 必须与内置参考图清单中的名称完全一致；purpose 只说明这张图的作用，"
				+ "不要写选择它的原因（例如不要写“因为提示词提到校服”，直接写“确定扬雨晴的校服造型”）。\n");
		sb.append("9. 没有需要补充的参考图时输出 {\"references\":[]}。\n");
		sb.append("10. 不要修改速度、尺寸、比例、质量、张数、透明背景、压缩等选项，这些由调用方决定。\n");
		sb.append("11. 你没有查看图片的工具，也不需要查看图片；所有判断只依据用户提示词文本和内置参考图名称。\n");
		sb.append("\n## 性别默认\n参考图清单里的参考图，除另行声明外默认都是女性；判断同性别时按此默认。\n");
		if (!builtInReferences.isEmpty()) {
			sb.append("\n## 内置参考图清单（名称格式：角色-服装）\n");
			for (String name : builtInReferences.keySet()) {
				sb.append("- ").append(name).append('\n');
			}
		}
		return sb.toString();
	}

	/** 参考图选择 agent 的用户消息。 */
	private static String buildAgentUserMessage(String prompt, List<String> userRefs) {
		StringBuilder sb = new StringBuilder();
		sb.append("用户提示词：\n").append(prompt.trim()).append("\n\n");
		if (userRefs.isEmpty()) {
			sb.append("用户已附加的参考图：无。\n");
		} else {
			sb.append("用户已附加了 ").append(userRefs.size()).append(" 张参考图，已按顺序占用图1..图")
					.append(userRefs.size()).append("；不要查看或识别这些图，只根据用户提示词文本判断。\n");
		}
		sb.append("\n请判断画面中出现的角色/元素，从内置参考图清单中选择必要的参考图，"
				+ "只输出 JSON：{\"references\":[{\"name\":\"名称\",\"purpose\":\"作用\"}]}。"
				+ "参考图遵循必要原则，只在必要时补充。"
				+ "如果提示词已经给出角色名，必须优先选择该角色自己的参考图；"
				+ "服装类型相同不能成为换成其他角色的理由。"
				+ "如果提示词没有明确服装，或提到的服装不在内置清单里，选该角色的第一张参考图。"
				+ "默认不要借用其他角色的服装；只有提示词明确声明“某角色穿另一个角色的服装”"
				+ "或“使用某作品/设定的服装”时，才可按同性别借用同款，并在 purpose 中注明。"
				+ "除提示词另行声明外，参考图清单里的参考图默认都是女性；判断同性别时按此默认。"
				+ "purpose 只写这张参考图的作用，不要写选择它的原因。");
		return sb.toString();
	}

	/**
	 * 解析 agent 输出的 JSON。
	 * <p>
	 * 容忍代码块围栏和前后解释，只取第一个 {@code {} 到最后一个 {@code }} 之间的内容；
	 * 兼容 name/reference、purpose/description/作用 这几种字段名。
	 * </p>
	 */
	private static List<ReferenceChoice> parseReferenceChoices(String raw) {
		List<ReferenceChoice> choices = new ArrayList<>();
		if (raw == null || raw.trim().isEmpty()) {
			return choices;
		}
		String text = raw.trim();
		int start = text.indexOf('{');
		int end = text.lastIndexOf('}');
		if (start < 0 || end <= start) {
			return choices;
		}
		try {
			JsonObject root = JsonParser.parseString(text.substring(start, end + 1)).getAsJsonObject();
			JsonArray references = JsonConfig.getArray(root, "references");
			if (references == null) {
				references = JsonConfig.getArray(root, "refs");
			}
			if (references == null) {
				return choices;
			}
			for (JsonElement element : references) {
				if (element == null || !element.isJsonObject()) {
					continue;
				}
				JsonObject item = element.getAsJsonObject();
				String name = JsonConfig.getNonBlankString(item, "name", "");
				if (name.isEmpty()) {
					name = JsonConfig.getNonBlankString(item, "reference", "");
				}
				if (name.isEmpty()) {
					continue;
				}
				String purpose = JsonConfig.getNonBlankString(item, "purpose", "");
				if (purpose.isEmpty()) {
					purpose = JsonConfig.getNonBlankString(item, "description", "");
				}
				if (purpose.isEmpty()) {
					purpose = JsonConfig.getNonBlankString(item, "作用", "");
				}
				choices.add(new ReferenceChoice(name, purpose));
			}
		} catch (RuntimeException ex) {
			// JSON 不合法时按没有选图处理，外层仍会为已附加参考图生成兜底说明
			ex.printStackTrace();
		}
		return choices;
	}

	/**
	 * 生成最终的“参考图说明”段落。
	 * <p>
	 * 用户参考图在前，agent 选中的内置参考图按选择顺序追加；图号按最终请求里的实际顺序生成。
	 * </p>
	 */
	private static String buildReferenceSection(List<String> userRefs, Map<String, String> selected,
			Map<String, String> purposes) {
		if (userRefs.isEmpty() && selected.isEmpty()) {
			return "";
		}
		StringBuilder sb = new StringBuilder("参考图说明：");
		for (int i = 1; i <= userRefs.size(); i++) {
			sb.append("\n图").append(i).append("：用户已附加的参考图");
		}
		int index = userRefs.size();
		for (String name : selected.keySet()) {
			String purpose = purposes == null ? "" : purposes.get(name);
			if (purpose == null || purpose.trim().isEmpty()) {
				purpose = "内置参考图“" + name + "”";
			}
			sb.append("\n图").append(++index).append("：").append(purpose.trim());
		}
		return sb.toString();
	}

	/** agent JSON 里的一条参考图选择。 */
	private static final class ReferenceChoice {
		final String name;
		final String purpose;

		ReferenceChoice(String name, String purpose) {
			this.name = name;
			this.purpose = purpose == null ? "" : purpose.trim();
		}
	}

	/** 读取内置参考图字节（支持 data URL 与 http(s)）。 */
	private static byte[] fetchReferenceBytes(String url) throws IOException {
		if (url == null || url.trim().isEmpty()) {
			throw new IOException("内置参考图地址为空");
		}
		String value = url.trim();
		if (value.startsWith("data:")) {
			int comma = value.indexOf(',');
			if (comma < 0) {
				throw new IOException("无法解析内置参考图 data URL");
			}
			String meta = value.substring(5, comma).toLowerCase(Locale.ROOT);
			if (!meta.contains(";base64")) {
				throw new IOException("只支持 base64 编码的内置参考图 data URL");
			}
			try {
				return Base64.getMimeDecoder().decode(value.substring(comma + 1));
			} catch (IllegalArgumentException ex) {
				throw new IOException("内置参考图 base64 解码失败", ex);
			}
		}
		try (InputStream in = FileUtil.fetch(value)) {
			return FileUtil.readAll(in);
		}
	}

	/** 按 URL 后缀猜内置参考图的 MIME。 */
	private static String contentTypeOfUrl(String url) {
		String lower = url == null ? "" : url.toLowerCase(Locale.ROOT);
		int query = lower.indexOf('?');
		if (query >= 0) {
			lower = lower.substring(0, query);
		}
		if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
			return "image/jpeg";
		}
		if (lower.endsWith(".webp")) {
			return "image/webp";
		}
		if (lower.endsWith(".gif")) {
			return "image/gif";
		}
		return "image/png";
	}

	/** 枚举值校验：去空白转小写后必须命中候选值。 */
	private static String choice(String raw, String name, String[] allowed) {
		String value = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
		for (String candidate : allowed) {
			if (candidate.equals(value)) {
				return value;
			}
		}
		throw new IllegalArgumentException(name + " 必须是 " + String.join("/", allowed));
	}

	/** 按 MIME 猜参考图扩展名。 */
	static String extensionOfMime(String mime) {
		String lower = mime == null ? "" : mime.toLowerCase(Locale.ROOT);
		if (lower.contains("jpeg") || lower.contains("jpg")) {
			return "jpg";
		}
		if (lower.contains("webp")) {
			return "webp";
		}
		if (lower.contains("gif")) {
			return "gif";
		}
		return "png";
	}

	/** 上传生成图片并把尺寸、压缩档位写入工具结果；MCP 模式不重复写图片 id。 */
	ToolResult uploadResults(ObjectStorageProvider tos, List<GptImageGenerator.ImageResult> images,
			GptImageGenerator.Options options, AIOutput output) throws IOException {
		if (images == null || images.isEmpty()) {
			return ToolResult.failure("图片生成失败：接口没有返回图片。");
		}
		if (tos == null) {
			return ToolResult.failure("图片生成失败：图片存储不可用。");
		}
		String extension = options.extension();
		String note = "尺寸 " + options.size + "，" + options.compressionLabel();
		MutableMessageContents content = new MutableMessageContents();
		for (GptImageGenerator.ImageResult image : images) {
			if (image == null || image.data == null || image.data.length == 0) {
				continue;
			}
			String id = tos.uploadIfNotExists(image.data, extension, output == null ? null : output::addUsage);
			// 与 SDXL 的 contentIdMode 一致：MCP 模式只靠 ImageContent 输出一次图片，
			// 文本里再写 id 会被 MCP 服务端再解析成一个链接，导致同一个图片出现两次。
			if (contentIdMode) {
				content.append("图片生成成功（" + note + "）。");
			} else {
				content.append("图片生成成功（" + note + "），图片id为：" + ObjectId.shortId(id) + "。");
			}
			if (image.revisedPrompt != null && !image.revisedPrompt.trim().isEmpty()) {
				content.append("实际提示词：" + image.revisedPrompt.trim());
			}
			content.addRaw(new ImageContent(id));
		}
		if (content.isEmpty()) {
			return ToolResult.failure("图片生成失败：没有可保存的图片数据。");
		}
		return ToolResult.content(content);
	}
}
