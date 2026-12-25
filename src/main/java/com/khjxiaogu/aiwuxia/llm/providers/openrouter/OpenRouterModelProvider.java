package com.khjxiaogu.aiwuxia.llm.providers.openrouter;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.annotations.SerializedName;
import com.khjxiaogu.aiwuxia.AIChatService;
import com.khjxiaogu.aiwuxia.llm.AIOutput;
import com.khjxiaogu.aiwuxia.llm.AIOutput.StreamedAIOutput;
import com.khjxiaogu.aiwuxia.llm.AIRequest;
import com.khjxiaogu.aiwuxia.llm.AIRequest.ModelCategory;
import com.khjxiaogu.aiwuxia.llm.AIRequest.MultimodalType;
import com.khjxiaogu.aiwuxia.llm.AIRequest.ResponseFormat;
import com.khjxiaogu.aiwuxia.llm.HistoryRequestBuilder;
import com.khjxiaogu.aiwuxia.llm.ModelBudget;
import com.khjxiaogu.aiwuxia.llm.ModelProvider;
import com.khjxiaogu.aiwuxia.llm.SessionTitleGenerator;
import com.khjxiaogu.aiwuxia.llm.ToolData;
import com.khjxiaogu.aiwuxia.llm.providers.deepseek.DeepseekModelProvider;
import com.khjxiaogu.aiwuxia.llm.scheme.Choice;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallContext;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallContext.RoundEndReason;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallHistory;
import com.khjxiaogu.aiwuxia.state.history.message.PlainText;
import com.khjxiaogu.aiwuxia.utils.HttpRequestBuilder;
import com.khjxiaogu.aiwuxia.utils.JsonBuilder;

public class OpenRouterModelProvider implements ModelProvider {

	public static final String NAME = "openrouter";
	public static final String KEY_PROPERTY = "openrouterApiKey";
	static final double USD_TO_CNY = 7.2d;
	private static final String DEFAULT_BASE_URL = "https://openrouter.ai/api/v1";
	private static final String FLASH = "deepseek/deepseek-v4.1-flash-1214";
	private static final String PRO = "deepseek/deepseek-v4-pro-0813";
	private static final Gson GSON = new Gson();
	private final String completionsUrl;
	private final String authorization;

	// 端点按 2026-12-21 的公开报价选定，比较口径为 96% 缓存命中率、输入与输出 100:1。
	private enum Route {
		FLASH_DEFAULT(FLASH, "default", 0.075, 0.30, "pareto-inference/fp8", "stepfun/fp8"),
		FLASH_FLEX(FLASH, "flex", 0.0375, 0.30, "fireworks/spot/flex"),
		PRO_DEFAULT(PRO, "default", 1.05, 3.20, "pearl-research/fp8", "nebius/fp8"),
		PRO_FLEX(PRO, "flex", 1.04, 2.08, "deepinfra/fp8/flex");

		final String model;
		final String serviceTier;
		final double promptPrice;
		final double completionPrice;
		final String[] endpoints;

		Route(String model, String serviceTier, double promptPrice, double completionPrice, String... endpoints) {
			this.model = model;
			this.serviceTier = serviceTier;
			this.promptPrice = promptPrice;
			this.completionPrice = completionPrice;
			this.endpoints = endpoints;
		}

		static Route select(AIRequest request) {
			boolean flex = request.hasModelProperty("flex");
			if (request.hasModelProperty("pro")) {
				return flex ? PRO_FLEX : PRO_DEFAULT;
			}
			return flex ? FLASH_FLEX : FLASH_DEFAULT;
		}
	}

	public OpenRouterModelProvider() {
		String baseUrl = System.getProperty("openrouterBaseUrl", "").trim();
		if (baseUrl.isEmpty()) {
			baseUrl = DEFAULT_BASE_URL;
		}
		completionsUrl = baseUrl.replaceFirst("/+$", "") + "/chat/completions";
		String key = System.getProperty(KEY_PROPERTY, "").trim();
		authorization = key.regionMatches(true, 0, "Bearer ", 0, 7) ? key : "Bearer " + key;
	}

	@Override
	public boolean supports(AIRequest request) {
		return request.multimodal == MultimodalType.TEXT_ONLY;
	}

	@Override
	public boolean supportsHinted(AIRequest request) {
		return request.isModelNamed(NAME);
	}

	@Override
	public double budget(AIRequest request) {
		// 公示美元单价仅用于估算路由预算，实际扣费按 OpenRouter 返回的 cost。
		double equivalentPerUsdMillion = USD_TO_CNY * AIChatService.TOKENS_PER_YUAN / 1_000_000d;
		Route route = Route.select(request);
		return ModelBudget.ratio(request, route.promptPrice * equivalentPerUsdMillion,
				route.completionPrice * equivalentPerUsdMillion);
	}

	@Override
	public AIOutput execute(ExecutorService executor, AIRequest request) {
		Route route = Route.select(request);
		JsonObject body = createRequest(request, route);
		StreamedAIOutput output = new StreamedAIOutput();
		output.putResponseModel(route.model);
		SessionTitleGenerator.attach(output, request, this, NAME + "/flash/" + route.serviceTier);
		output.runGuarded(executor, () -> streamConversation(request, body, output));
		return output;
	}

	private static JsonObject createRequest(AIRequest request, Route route) {
		JsonObject body = new JsonObject();
		body.addProperty("model", route.model);
		body.addProperty("service_tier", route.serviceTier);
		JsonObject providers = JsonBuilder.object().add("only", GSON.toJsonTree(route.endpoints))
				.add("sort", "price").add("allow_fallbacks", false).add("require_parameters", true).end();
		// Flash Flex 只允许指定的 Fireworks Spot Flex，此端点当前未披露量化。
		if (route != Route.FLASH_FLEX) {
			providers.add("quantizations", JsonBuilder.array().add("fp8").end());
		}
		body.add("provider", providers);
		body.add("messages", HistoryRequestBuilder.createRequest(request));
		body.addProperty("stream", true);
		body.add("stream_options", JsonBuilder.object().add("include_usage", true).end());
		body.addProperty("temperature", request.temperature);
		body.addProperty("max_tokens", request.maxToken);
		body.add("reasoning", JsonBuilder.object("effort", reasoningEffort(request)));
		if (request.format == ResponseFormat.JSON) {
			body.add("response_format", JsonBuilder.object("type", "json_object"));
		}
		if (!request.getTools().isEmpty()) {
			JsonArray tools = new JsonArray();
			for (ToolData tool : request.getTools().values()) {
				tools.add(DeepseekModelProvider.createSchema(tool, false));
			}
			body.add("tools", tools);
		}
		return body;
	}

	private static String reasoningEffort(AIRequest request) {
		if (request.category != ModelCategory.REASONING) {
			return "none";
		}
		switch (request.strength) {
		case STRONG:
			return "max";
		case NONE:
		case WEAK:
			return "low";
		default:
			return "high";
		}
	}

	private void streamConversation(AIRequest request, JsonObject body, StreamedAIOutput output) throws IOException {
		JsonArray messages = body.getAsJsonArray("messages");
		boolean usesTools = body.has("tools");
		ToolCallContext tools = ToolCallContext.create(request.getToolCallManager(), output, ToolCallHistory.of(messages));
		boolean finished = false;
		try {
			while (!output.isInterrupted()) {
				prepareMessages(messages);
				Round round = new Round();
				try {
					new HttpRequestBuilder(completionsUrl).noRedirect()
							.header("Authorization", authorization).contenttype("application/json")
							.post(true).send(GSON.toJson(body)).readSSE((event, data) ->
									round.accept(data, output, tools, usesTools));
				} finally {
					if (round.usage != null) {
						output.addUsage(round.usage);
					}
				}
				if (output.isInterrupted()) {
					tools.flushInterrupted(round.reasoning.toString());
					break;
				}
				if (round.finishReason == null && !round.done) {
					throw new IOException("OpenRouter 流式响应提前结束");
				}
				if (!"tool_calls".equals(round.finishReason)) {
					break;
				}
				int assistantIndex = messages.size();
				ToolCallContext.ProcessResult result = tools.process(round.reasoning.toString());
				if (messages.size() > assistantIndex && round.content.length() > 0) {
					messages.get(assistantIndex).getAsJsonObject().addProperty("content", round.content.toString());
				}
				if (result == null || !result.shouldContinue()) {
					break;
				}
			}
			finished = true;
		} finally {
			tools.endRound(output.isInterrupted() ? RoundEndReason.INTERRUPTED
					: finished ? RoundEndReason.NORMAL : RoundEndReason.ERROR);
		}
	}

	private static void prepareMessages(JsonArray messages) {
		for (JsonElement element : messages) {
			JsonObject message = element.getAsJsonObject();
			// OpenRouter 用 reasoning 回传工具调用前的思考文本。
			JsonElement reasoning = message.remove("reasoning_content");
			if (reasoning != null) {
				message.add("reasoning", reasoning);
			}
			JsonArray calls = message.getAsJsonArray("tool_calls");
			if (calls != null) {
				for (JsonElement call : calls) {
					call.getAsJsonObject().remove("index");
				}
			}
		}
	}

	private static class Round {
		final StringBuilder reasoning = new StringBuilder();
		final StringBuilder content = new StringBuilder();
		OpenRouterUsage usage;
		String finishReason;
		boolean done;

		boolean accept(String data, StreamedAIOutput output, ToolCallContext tools, boolean usesTools) throws IOException {
			if ("[DONE]".equals(data.trim())) {
				done = true;
				return false;
			}
			Chunk chunk = GSON.fromJson(data, Chunk.class);
			if (chunk.usage != null) {
				usage = chunk.usage;
			}
			if (chunk.error != null) {
				JsonElement message = chunk.error.get("message");
				throw new IOException("OpenRouter 请求失败：" + (message == null ? chunk.error : message));
			}
			output.putResponseModel(chunk.model);
			if (chunk.choices == null || chunk.choices.isEmpty()) {
				return true;
			}
			StreamChoice choice = chunk.choices.get(0);
			Delta delta = choice.delta;
			if (delta != null) {
				if (delta.reasoning != null && !delta.reasoning.isEmpty()) {
					reasoning.append(delta.reasoning);
					output.putReasoner(new PlainText(delta.reasoning));
				}
				String text = delta.content == null ? delta.refusal : delta.content;
				if (text != null && !text.isEmpty()) {
					if (!usesTools) {
						output.getReasoner().setEnded();
					}
					content.append(text);
					output.putContent(text);
				}
				tools.collect(delta.tool_calls);
			}
			if (choice.finish_reason != null) {
				finishReason = choice.finish_reason;
				if ("error".equals(finishReason)) {
					throw new IOException("OpenRouter 流式响应出错");
				}
			}
			return true;
		}
	}

	private static class Chunk {
		String model;
		JsonObject error;
		OpenRouterUsage usage;
		List<StreamChoice> choices;
	}

	private static class StreamChoice {
		String finish_reason;
		Delta delta;
	}

	private static class Delta {
		@SerializedName(value = "reasoning", alternate = "reasoning_content")
		String reasoning;
		String content;
		String refusal;
		List<Choice.ToolCall> tool_calls;
	}
}
