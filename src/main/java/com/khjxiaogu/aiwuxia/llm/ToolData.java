package com.khjxiaogu.aiwuxia.llm;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallContext;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallPresenter;

/**
 * 一个工具的完整定义。
 * <p>
 * 本类只描述工具本身，不再充当多工具集合的容器。多个工具如果需要共享配置或状态，
 * 由实现 {@link ToolProvider} 的类统一提供；相互独立的工具直接使用本类即可。
 * </p>
 * <p>
 * {@link #async} 与 {@link #maxCalls} 是工具的默认注册参数，注册时可被
 * {@code ToolCallManager} 的重载覆盖；{@link #orderSensitive} 声明本工具是顺序屏障
 * （默认整批并发执行）。
 * </p>
 */
public class ToolData {
	public final Tool tool;
	public final String name;
	public final String description;
	public final Map<String, String> params;
	/**
	 * 可选参数名集合。
	 * <p>
	 * 这些参数仍然出现在工具说明里，但不会写进 JSON Schema 的 {@code required} 列表，
	 * 因此模型/MCP 客户端可以省略它们。未声明时全部参数都是必填的。
	 * </p>
	 */
	public final Set<String> optionalParams;
	/**
	 * 参数的人可读显示名：参数名 → 显示名。
	 * <p>
	 * 面向用户的界面（例如工具调用审核）用它替代机器参数名；未声明显示名的参数
	 * 回退为参数名本身，见 {@link #getParamLabel(String)}。
	 * </p>
	 */
	public final Map<String, String> paramLabels;
	/**
	 * URL 参数声明：参数名 → 基础说明。
	 * <p>
	 * 通过 {@link Builder#putUrlParam(String, String)} 声明。声明后：
	 * </p>
	 * <ul>
	 *   <li>对象存储上下文（内部 AI 工具）显示“基础说明，内容为对象存储id”；</li>
	 *   <li>URL 上下文（MCP 服务端）显示“基础说明，内容为http或者https链接”；</li>
	 *   <li>MCP 服务端 / 会话执行前会把该参数的 URL 下载并转存成对象存储 ID。</li>
	 * </ul>
	 * <p>
	 * 对象存储 id：LLM/URL 边界用短 id，程序内部用完整 id（见
	 * {@link com.khjxiaogu.aiwuxia.utils.ObjectId}）。
	 * </p>
	 */
	public final Map<String, String> urlParams;
	/**
	 * 交给接收端下载的 URL 参数名集合（{@link #urlParams} 的子集）。
	 * <p>
	 * 通过 {@link Builder#putDeferredUrlParam(String, String)} 声明。这些参数的值不会在
	 * 服务端下载转存，而是保持原样交给工具执行；工具把它们登记成本地模型附件后，由部署侧的
	 * 本地模型客户端直接下载 URL（项目对象存储链接会先按内容键查本地缓存）。
	 * 适用于最终把文件交给本地模型处理的工具，例如 Qwen 改图、SDXL 图生图、H3 视频参考图。
	 * 需要服务端字节的工具（发送图片、Codex、云端 API、服务器直连 ComfyUI）不要使用。
	 * </p>
	 */
	public final Set<String> deferredUrlParams;
	/**
	 * 工具调用显示转换器：把原始调用信息转换为用户友好的简述与具体内容。
	 * <p>默认转换器随工具一起创建：简述为工具名称、具体内容为空。</p>
	 */
	public final ToolCallPresenter presenter;
	/** 默认是否异步：true 时管理器立即返回“任务已创建”，完成时通知会话。 */
	public final boolean async;
	/** 默认单工具最大调用次数，-1 表示不限。 */
	public final int maxCalls;
	/**
	 * 是否为会话专属工具。
	 * <p>会话专属工具不会通过公共 MCP 服务端暴露给远程用户，例如群聊/绘画会话的发送图片工具。</p>
	 */
	public final boolean sessionOnly;
	/**
	 * 调用顺序是否重要。
	 * <p>
	 * 一批工具调用默认并发执行。声明顺序重要的工具是<b>屏障</b>：
	 * 启动它之前先等此前所有同步调用结束，它（若为同步工具）真正执行完成后
	 * 才启动后续调用；声明为异步的工具只返回任务回执，不会被等待。
	 * 发送图片/语音这类用户可见的副作用、以及“先下载再使用”这类有前后依赖的
	 * 工具应当声明顺序重要。
	 * </p>
	 */
	public final boolean orderSensitive;
	/**
	 * 额度预估器：按工具完整入参估算本次调用需要的配额（等效 token）。
	 * <p>
	 * 为 {@code null} 或返回负数时，MCP 服务器不做前置额度检查，只在调用完成后按实际用量结算。
	 * </p>
	 */
	public final QuotaEstimator quotaEstimator;

	public ToolData(Tool tool, String name, String description, Map<String, String> params) {
		this(tool, name, description, params, ToolCallPresenter.defaults());
	}

	public ToolData(Tool tool, String name, String description, Map<String, String> params,
			ToolCallPresenter presenter) {
		this(tool, name, description, params, presenter, false, -1, false, false);
	}

	public ToolData(Tool tool, String name, String description, Map<String, String> params,
			ToolCallPresenter presenter, boolean async, int maxCalls, boolean sessionOnly) {
		this(tool, name, description, params, presenter, async, maxCalls, sessionOnly, false);
	}

	public ToolData(Tool tool, String name, String description, Map<String, String> params,
			ToolCallPresenter presenter, boolean async, int maxCalls, boolean sessionOnly, boolean orderSensitive) {
		this(tool, name, description, params, presenter, async, maxCalls, sessionOnly, orderSensitive,
				Collections.emptyMap());
	}

	/**
	 * @param paramLabels 参数的人可读显示名（参数名 → 显示名），可为 null
	 */
	public ToolData(Tool tool, String name, String description, Map<String, String> params,
			ToolCallPresenter presenter, boolean async, int maxCalls, boolean sessionOnly, boolean orderSensitive,
			Map<String, String> paramLabels) {
		this(tool, name, description, params, presenter, async, maxCalls, sessionOnly, orderSensitive, paramLabels,
				Collections.emptySet());
	}

	/**
	 * @param optionalParams 可选参数名集合，可为 null
	 */
	public ToolData(Tool tool, String name, String description, Map<String, String> params,
			ToolCallPresenter presenter, boolean async, int maxCalls, boolean sessionOnly, boolean orderSensitive,
			Map<String, String> paramLabels, Set<String> optionalParams) {
		this(tool, name, description, params, presenter, async, maxCalls, sessionOnly, orderSensitive, paramLabels,
				optionalParams, Collections.emptyMap());
	}

	/**
	 * @param urlParams URL 参数声明（参数名 → 基础说明），可为 null
	 */
	public ToolData(Tool tool, String name, String description, Map<String, String> params,
			ToolCallPresenter presenter, boolean async, int maxCalls, boolean sessionOnly, boolean orderSensitive,
			Map<String, String> paramLabels, Set<String> optionalParams, Map<String, String> urlParams) {
		this(tool, name, description, params, presenter, async, maxCalls, sessionOnly, orderSensitive, paramLabels,
				optionalParams, urlParams, Collections.emptySet());
	}

	/**
	 * @param deferredUrlParams 交给接收端下载的 URL 参数名，可为 null
	 */
	public ToolData(Tool tool, String name, String description, Map<String, String> params,
			ToolCallPresenter presenter, boolean async, int maxCalls, boolean sessionOnly, boolean orderSensitive,
			Map<String, String> paramLabels, Set<String> optionalParams, Map<String, String> urlParams,
			Set<String> deferredUrlParams) {
		this(tool, name, description, params, presenter, async, maxCalls, sessionOnly, orderSensitive, paramLabels,
				optionalParams, urlParams, deferredUrlParams, null);
	}

	/**
	 * @param quotaEstimator 额度预估器，可为 null
	 */
	public ToolData(Tool tool, String name, String description, Map<String, String> params,
			ToolCallPresenter presenter, boolean async, int maxCalls, boolean sessionOnly, boolean orderSensitive,
			Map<String, String> paramLabels, Set<String> optionalParams, Map<String, String> urlParams,
			Set<String> deferredUrlParams, QuotaEstimator quotaEstimator) {
		super();
		this.tool = tool;
		this.name = name;
		this.description = description;
		this.params = params;
		this.paramLabels = paramLabels == null ? Collections.emptyMap() : paramLabels;
		this.optionalParams = optionalParams == null ? Collections.emptySet()
				: Collections.unmodifiableSet(new HashSet<>(optionalParams));
		this.urlParams = urlParams == null ? Collections.emptyMap()
				: Collections.unmodifiableMap(new HashMap<>(urlParams));
		this.deferredUrlParams = deferredUrlParams == null ? Collections.emptySet()
				: Collections.unmodifiableSet(new HashSet<>(deferredUrlParams));
		this.presenter = presenter == null ? ToolCallPresenter.defaults() : presenter;
		this.async = async;
		this.maxCalls = maxCalls;
		this.sessionOnly = sessionOnly;
		this.orderSensitive = orderSensitive;
		this.quotaEstimator = quotaEstimator;
	}

	/**
	 * 取参数的人可读显示名，未声明时回退为参数名本身。
	 *
	 * @param paramName 参数名（JSON 字段名）
	 * @return 人可读显示名
	 */
	public String getParamLabel(String paramName) {
		if (paramName == null) {
			return "";
		}
		String label = paramLabels.get(paramName);
		return label == null || label.isEmpty() ? paramName : label;
	}

	/**
	 * 判断一个参数是否可选。
	 *
	 * @param paramName 参数名（JSON 字段名）
	 * @return true 表示可以省略
	 */
	public boolean isOptionalParam(String paramName) {
		return paramName != null && optionalParams.contains(paramName);
	}

	/** 是否声明了 URL 参数。 */
	public boolean hasUrlParams() {
		return !urlParams.isEmpty();
	}

	/**
	 * 判断某个参数是否声明为 URL 参数。
	 *
	 * @param paramName 参数名
	 * @return true 表示该参数可按 URL 传入
	 */
	public boolean isUrlParam(String paramName) {
		return paramName != null && urlParams.containsKey(paramName);
	}

	/**
	 * 判断某个 URL 参数是否交给接收端下载。
	 *
	 * @param paramName 参数名
	 * @return true 表示服务端不下载、URL 原样交给工具执行
	 */
	public boolean isDeferredUrlParam(String paramName) {
		return paramName != null && deferredUrlParams.contains(paramName);
	}

	/**
	 * 返回 URL 上下文使用的工具副本：URL 参数说明改为“内容为http或者https链接”。
	 * <p>
	 * 对象存储上下文继续使用当前实例（“内容为对象存储id”）。副本与原工具共享执行函数，
	 * 只有参数说明不同，因此 MCP 服务端可以安全地对外暴露 URL 版本。
	 * </p>
	 *
	 * @return URL 上下文的工具副本；没有 URL 参数时返回当前实例
	 */
	public ToolData forUrlContext() {
		if (urlParams.isEmpty()) {
			return this;
		}
		Map<String, String> urlDescriptions = new HashMap<>(params == null ? Collections.emptyMap() : params);
		for (Map.Entry<String, String> entry : urlParams.entrySet()) {
			String base = entry.getValue() == null ? "" : entry.getValue();
			urlDescriptions.put(entry.getKey(), base + "，内容为http或者https链接或文件id");
		}
		return new ToolData(tool, name, description, urlDescriptions, presenter, async, maxCalls, sessionOnly,
				orderSensitive, paramLabels, optionalParams, urlParams, deferredUrlParams, quotaEstimator);
	}

	/**
	 * 把模型给出的 JSON 参数整理成面向用户的文本，用于工具调用审核等界面。
	 * <p>
	 * 参数名按 {@link #getParamLabel(String)} 换成可读名称，每行一个参数，例如：
	 * </p>
	 * <pre>
	 * 提示词：一个女孩站在海边
	 * 参考图：图1、图2
	 * </pre>
	 * <p>
	 * 无法解析为 JSON 对象（空串、数组、解析失败）时原样返回，保证审核界面至少能看到原始参数。
	 * </p>
	 *
	 * @param arguments 模型给出的原始参数（JSON 字符串），可为 null
	 * @return 面向用户的参数文本；没有参数时返回空串
	 */
	public String formatArguments(String arguments) {
		if (arguments == null || arguments.trim().isEmpty()) {
			return "";
		}
		JsonObject json;
		try {
			JsonElement parsed = JsonParser.parseString(arguments);
			if (!parsed.isJsonObject()) {
				return arguments.trim();
			}
			json = parsed.getAsJsonObject();
		} catch (RuntimeException ex) {
			return arguments.trim();
		}
		StringBuilder sb = new StringBuilder();
		for (Map.Entry<String, JsonElement> entry : json.entrySet()) {
			if (sb.length() > 0) {
				sb.append('\n');
			}
			sb.append(getParamLabel(entry.getKey())).append('：').append(formatParamValue(entry.getValue()));
		}
		return sb.toString();
	}

	/** 把单个参数值整理成一行可读文本；数组用顿号连接，嵌套结构保留 JSON。 */
	private static String formatParamValue(JsonElement value) {
		if (value == null || value.isJsonNull()) {
			return "（空）";
		}
		if (value.isJsonArray()) {
			JsonArray array = value.getAsJsonArray();
			if (array.size() == 0) {
				return "（空）";
			}
			StringBuilder sb = new StringBuilder();
			for (JsonElement item : array) {
				if (sb.length() > 0) {
					sb.append('、');
				}
				if (item == null || item.isJsonNull()) {
					sb.append("（空）");
				} else if (item.isJsonPrimitive()) {
					sb.append(item.getAsString());
				} else {
					sb.append(item);
				}
			}
			return sb.toString();
		}
		if (value.isJsonPrimitive()) {
			String text = value.getAsString();
			return text == null || text.isEmpty() ? "（空）" : text;
		}
		return value.toString();
	}

	/** 三参数、直接返回文本的简单工具实现。 */
	@FunctionalInterface
	public interface TextTool {
		/**
		 * @param params  模型给出的参数
		 * @param output  本次生成的输出对象，可为 null
		 * @param context 本次生成的工具调用上下文，可为 null（服务端直调时）
		 * @return 结果文本
		 */
		String run(String params, AIOutput output, ToolCallContext context);
	}

	public static class Builder {
		private Tool tool;
		private String name;
		private String description;
		private Map<String, String> params = new HashMap<>();
		private Map<String, String> paramLabels = new HashMap<>();
		private Set<String> optionalParams = new HashSet<>();
		private Map<String, String> urlParams = new HashMap<>();
		private Set<String> deferredUrlParams = new HashSet<>();
		private ToolCallPresenter presenter;
		private boolean async;
		private int maxCalls = -1;
		private boolean sessionOnly;
		private boolean orderSensitive;
		private QuotaEstimator quotaEstimator;

		public Builder tool(Tool tool) {
			this.tool = tool;
			return this;
		}

		/**
		 * 设置只使用参数的简单工具实现。
		 * <p>内部会适配为返回已完成的 {@link ToolResult}。</p>
		 *
		 * @param simple 参数文本到结果文本的转换
		 * @return 当前 Builder
		 */
		public Builder tool(Function<String, String> simple) {
			this.tool = (params, output, context) -> CompletableFuture
					.completedFuture(ToolResult.text(simple.apply(params)));
			return this;
		}

		/**
		 * 设置三参数、直接返回文本的工具实现。
		 * <p>内部会适配为返回已完成的 {@link ToolResult}。</p>
		 *
		 * @param textTool 参数、输出与管理器到结果文本的转换
		 * @return 当前 Builder
		 */
		public Builder toolText(TextTool textTool) {
			this.tool = (params, output, context) -> CompletableFuture
					.completedFuture(ToolResult.text(textTool.run(params, output, context)));
			return this;
		}

		/**
		 * 设置返回纯文本 future 的工具实现。
		 *
		 * @param futureTool 参数文本到文本 future 的转换
		 * @return 当前 Builder
		 */
		public Builder toolFuture(Function<String, CompletableFuture<String>> futureTool) {
			this.tool = (params, output, context) -> futureTool.apply(params)
					.thenApply(ToolResult::text);
			return this;
		}

		/**
		 * 设置返回完整结果 future 的工具实现。
		 *
		 * @param resultTool 参数文本到结果 future 的转换
		 * @return 当前 Builder
		 */
		public Builder toolResult(Function<String, CompletableFuture<ToolResult>> resultTool) {
			this.tool = (params, output, context) -> resultTool.apply(params);
			return this;
		}

		public Builder name(String name) {
			this.name = name;
			return this;
		}

		public Builder description(String description) {
			this.description = description;
			return this;
		}

		/**
		 * 设置默认是否异步。
		 *
		 * @param async true 表示异步
		 * @return 当前 Builder
		 */
		public Builder async(boolean async) {
			this.async = async;
			return this;
		}

		/** 将工具标记为异步。 */
		public Builder async() {
			return async(true);
		}

		/** 将工具标记为同步（默认值）。 */
		public Builder sync() {
			return async(false);
		}

		/**
		 * 设置默认单工具最大调用次数。
		 *
		 * @param maxCalls 最大次数，-1 表示不限
		 * @return 当前 Builder
		 */
		public Builder maxCalls(int maxCalls) {
			this.maxCalls = maxCalls < 0 ? -1 : maxCalls;
			return this;
		}

		public Builder callLimit(int maxCalls) {
			return maxCalls(maxCalls);
		}

		/**
		 * 标记为会话专属工具（不通过公共 MCP 服务端暴露）。
		 *
		 * @return 当前 Builder
		 */
		public Builder sessionOnly() {
			this.sessionOnly = true;
			return this;
		}

		public Builder sessionOnly(boolean sessionOnly) {
			this.sessionOnly = sessionOnly;
			return this;
		}

		/**
		 * 声明本工具的调用顺序重要。
		 * <p>
		 * 同一批工具调用默认并发执行；只要其中含有顺序重要的工具，整批就按模型给出的顺序
		 * 逐个执行。有前后依赖（先下载再使用）或用户可见副作用（发送图片/语音）的工具应声明本项。
		 * </p>
		 *
		 * @return 当前 Builder
		 */
		public Builder orderSensitive() {
			return orderSensitive(true);
		}

		/**
		 * 设置调用顺序是否重要。
		 *
		 * @param orderSensitive {@code true} 表示同一批工具调用必须按顺序逐个执行
		 * @return 当前 Builder
		 */
		public Builder orderSensitive(boolean orderSensitive) {
			this.orderSensitive = orderSensitive;
			return this;
		}

		/**
		 * 设置额度预估器：MCP 服务器会在调用前用它判断用户额度是否足够。
		 *
		 * @param quotaEstimator 预估器，可为 null
		 * @return 当前 Builder
		 */
		public Builder quotaEstimator(QuotaEstimator quotaEstimator) {
			this.quotaEstimator = quotaEstimator;
			return this;
		}

		/**
		 * 设置工具调用显示转换器（简述替代工具名称，具体内容用于展示）。
		 * <p>不设置时使用默认转换器：简述为工具名称、具体内容为空。</p>
		 *
		 * @param presenter 显示转换器
		 * @return 当前 Builder
		 */
		public Builder presenter(ToolCallPresenter presenter) {
			this.presenter = presenter;
			return this;
		}

		/**
		 * 添加一个参数（未声明人可读名称，审核等界面显示参数名本身）。
		 *
		 * @param key   参数名（给模型看的 JSON 字段名）
		 * @param value 参数说明（写进给模型的工具描述）
		 * @return 当前 Builder
		 */
		public Builder putParam(String key, String value) {
			return putParam(key, value, null);
		}

		/**
		 * 添加一个参数，并声明它在审核等界面中的人可读名称。
		 * <p>
		 * 参数名（{@code key}）是模型看到的 JSON 字段名，只用于机器交互；
		 * {@code label} 是给人看的名称（例如“提示词”“参考图”），仅在工具调用审核、
		 * 前端确认框等界面替代参数名显示。
		 * </p>
		 *
		 * @param key   参数名（给模型看的 JSON 字段名）
		 * @param value 参数说明（写进给模型的工具描述）
		 * @param label 人可读名称；为 null 或空时回退为参数名
		 * @return 当前 Builder
		 */
		public Builder putParam(String key, String value, String label) {
			this.params.put(key, value);
			this.urlParams.remove(key);
			this.deferredUrlParams.remove(key);
			this.optionalParams.remove(key);
			if (label != null && !label.trim().isEmpty()) {
				this.paramLabels.put(key, label.trim());
			} else {
				this.paramLabels.remove(key);
			}
			return this;
		}

		/**
		 * 添加一个可选参数（可以省略）。
		 *
		 * @param key   参数名（给模型看的 JSON 字段名）
		 * @param value 参数说明（写进给模型的工具描述）
		 * @return 当前 Builder
		 */
		public Builder putOptionalParam(String key, String value) {
			return putOptionalParam(key, value, null);
		}

		/**
		 * 添加一个可选参数，并声明它在审核等界面中的人可读名称。
		 *
		 * @param key   参数名（给模型看的 JSON 字段名）
		 * @param value 参数说明（写进给模型的工具描述）
		 * @param label 人可读名称；为 null 或空时回退为参数名
		 * @return 当前 Builder
		 */
		public Builder putOptionalParam(String key, String value, String label) {
			this.params.put(key, value);
			this.urlParams.remove(key);
			this.deferredUrlParams.remove(key);
			this.optionalParams.add(key);
			if (label != null && !label.trim().isEmpty()) {
				this.paramLabels.put(key, label.trim());
			} else {
				this.paramLabels.remove(key);
			}
			return this;
		}

		/**
		 * 添加一个 URL 参数：值可以是对象存储 ID，也可以是 http(s)/data URL。
		 * <p>
		 * 对象存储上下文的参数说明为“基础说明，内容为对象存储id”；URL 上下文
		 * （MCP 服务端）为“基础说明，内容为http或者https链接”。执行时由
		 * {@code ToolCallManager} 的文件解析器把 URL 转成对象存储 ID。对象存储 id 默认是
		 * 对象存储 id 写法（短 id 与完整 id 都接受）。
		 * </p>
		 *
		 * @param key         参数名（给模型看的 JSON 字段名）
		 * @param description 基础说明，例如“输入图片”
		 * @return 当前 Builder
		 */
		public Builder putUrlParam(String key, String description) {
			return putUrlParam(key, description, null);
		}

		/**
		 * 添加一个 URL 参数，并声明它在审核等界面中的人可读名称。
		 *
		 * @param key         参数名
		 * @param description 基础说明，例如“输入图片”
		 * @param label       人可读名称；为 null 或空时回退为参数名
		 * @return 当前 Builder
		 */
		public Builder putUrlParam(String key, String description, String label) {
			putUrlParamInternal(key, description, label, false);
			return this;
		}

		/**
		 * 添加一个可选的 URL 参数。
		 *
		 * @param key         参数名
		 * @param description 基础说明，例如“参考图”
		 * @return 当前 Builder
		 */
		public Builder putOptionalUrlParam(String key, String description) {
			return putOptionalUrlParam(key, description, null);
		}

		/**
		 * 添加一个可选的 URL 参数，并声明它在审核等界面中的人可读名称。
		 *
		 * @param key         参数名
		 * @param description 基础说明，例如“参考图”
		 * @param label       人可读名称；为 null 或空时回退为参数名
		 * @return 当前 Builder
		 */
		public Builder putOptionalUrlParam(String key, String description, String label) {
			putUrlParamInternal(key, description, label, true);
			return this;
		}

		/**
		 * 添加一个由本地模型接收端下载的 URL 参数。
		 * <p>
		 * 与 {@link #putUrlParam(String, String)} 的区别：服务端不会下载这个 URL，
		 * 而是把值原样交给工具执行；工具把它登记成本地模型附件后，部署侧会直接下载 URL
		 * （项目对象存储链接会先按内容键查本地缓存）。适用于最终把文件交给本地模型的工具。
		 * </p>
		 *
		 * @param key         参数名（给模型看的 JSON 字段名）
		 * @param description 基础说明，例如“参考图”
		 * @return 当前 Builder
		 */
		public Builder putDeferredUrlParam(String key, String description) {
			return putDeferredUrlParam(key, description, null);
		}

		/**
		 * 添加一个由本地模型接收端下载的 URL 参数，并声明人可读名称。
		 *
		 * @param key         参数名
		 * @param description 基础说明，例如“参考图”
		 * @param label       人可读名称；为 null 或空时回退为参数名
		 * @return 当前 Builder
		 */
		public Builder putDeferredUrlParam(String key, String description, String label) {
			putDeferredUrlParamInternal(key, description, label, false);
			return this;
		}

		/**
		 * 添加一个可选的、由本地模型接收端下载的 URL 参数。
		 *
		 * @param key         参数名
		 * @param description 基础说明，例如“参考图”
		 * @return 当前 Builder
		 */
		public Builder putOptionalDeferredUrlParam(String key, String description) {
			return putOptionalDeferredUrlParam(key, description, null);
		}

		/**
		 * 添加一个可选的、由本地模型接收端下载的 URL 参数，并声明人可读名称。
		 *
		 * @param key         参数名
		 * @param description 基础说明，例如“参考图”
		 * @param label       人可读名称；为 null 或空时回退为参数名
		 * @return 当前 Builder
		 */
		public Builder putOptionalDeferredUrlParam(String key, String description, String label) {
			putDeferredUrlParamInternal(key, description, label, true);
			return this;
		}

		/** 延迟下载 URL 参数：值可以是链接或 id，服务端两种都原样保留。 */
		private void putDeferredUrlParamInternal(String key, String description, String label, boolean optional) {
			String base = description == null ? "" : description.trim();
			setUrlParam(key, base + "，内容为http或者https链接或对象存储id", base, label,
					optional, true);
		}

		/** URL 参数统一写入：对象存储上下文的默认说明 + 可选标记。 */
		private void putUrlParamInternal(String key, String description, String label, boolean optional) {
			String base = description == null ? "" : description.trim();
			setUrlParam(key, base + "，内容为对象存储id", base, label, optional, false);
		}

		/** URL 参数的公共写入逻辑。 */
		private void setUrlParam(String key, String storageDescription, String base, String label, boolean optional,
				boolean deferred) {
			this.params.put(key, storageDescription);
			this.urlParams.put(key, base);
			if (deferred) {
				this.deferredUrlParams.add(key);
			} else {
				this.deferredUrlParams.remove(key);
			}
			if (optional) {
				this.optionalParams.add(key);
			} else {
				this.optionalParams.remove(key);
			}
			if (label != null && !label.trim().isEmpty()) {
				this.paramLabels.put(key, label.trim());
			} else {
				this.paramLabels.remove(key);
			}
		}

		// 批量添加参数（覆盖已有键）
		public Builder params(Map<String, String> params) {
			if (params != null) {
				for (String key : params.keySet()) {
					this.urlParams.remove(key);
					this.deferredUrlParams.remove(key);
				}
				this.params.putAll(params);
			}
			return this;
		}

		public ToolData build() {
			// 防御性复制 + 不可变视图，保证外部无法修改 ToolData 内部的 Map
			Map<String, String> immutableParams = new HashMap<>(params);
			Map<String, String> immutableLabels = new HashMap<>(paramLabels);
			Set<String> immutableOptional = new HashSet<>(optionalParams);
			Map<String, String> immutableUrlParams = new HashMap<>(urlParams);
			Set<String> immutableDeferredUrlParams = new HashSet<>(deferredUrlParams);
			return new ToolData(tool, name, description, immutableParams, presenter, async, maxCalls, sessionOnly,
					orderSensitive, immutableLabels, immutableOptional, immutableUrlParams, immutableDeferredUrlParams,
					quotaEstimator);
		}

		public Builder(String name, String description) {
			super();
			this.name = name;
			this.description = description;
		}
	}
}
