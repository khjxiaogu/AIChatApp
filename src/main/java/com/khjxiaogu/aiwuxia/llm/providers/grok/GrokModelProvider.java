/*
 * MIT License
 *
 * Copyright (c) 2026 khjxiaogu
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 * 
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 * 
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package com.khjxiaogu.aiwuxia.llm.providers.grok;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.util.Map.Entry;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.khjxiaogu.aiwuxia.llm.AIOutput;
import com.khjxiaogu.aiwuxia.llm.AIOutput.StreamedAIOutput;
import com.khjxiaogu.aiwuxia.llm.AIRequest;
import com.khjxiaogu.aiwuxia.llm.SessionTitleGenerator;
import com.khjxiaogu.aiwuxia.llm.AIRequest.ModelCategory;
import com.khjxiaogu.aiwuxia.llm.AIRequest.ResponseFormat;
import com.khjxiaogu.aiwuxia.llm.HistoryRequestBuilder;
import com.khjxiaogu.aiwuxia.llm.ModelBudget;
import com.khjxiaogu.aiwuxia.llm.ModelProvider;
import com.khjxiaogu.aiwuxia.llm.ToolData;
import com.khjxiaogu.aiwuxia.llm.scheme.Choice;
import com.khjxiaogu.aiwuxia.llm.scheme.Choice.Message;
import com.khjxiaogu.aiwuxia.llm.scheme.RespScheme;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallContext;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallHistory;
import com.khjxiaogu.aiwuxia.state.history.message.MutableMessageContents;
import com.khjxiaogu.aiwuxia.state.history.message.PlainText;
import com.khjxiaogu.aiwuxia.utils.HttpRequestBuilder;
import com.khjxiaogu.aiwuxia.utils.JsonBuilder;
import com.khjxiaogu.webserver.loging.SimpleLogger;

public class GrokModelProvider implements ModelProvider {
	SimpleLogger logger = new SimpleLogger("Grok");

	// Proxy px=new Proxy(Proxy.Type.SOCKS,new InetSocketAddress("127.0.0.1",1008));
	Proxy px = new Proxy(Proxy.Type.HTTP, new InetSocketAddress(System.getProperty("grokproxyhost"),
			Integer.parseInt(System.getProperty("grokproxyport"))));

	@Override
	public boolean supports(AIRequest request) {
		return request.multimodal.canSupport(true, false, false, false);
	}

	@Override
	public AIOutput execute(ExecutorService exec, AIRequest request) throws IOException {
		// if(request.stream) {
		// 总是使用流式来加速网络
		AIOutput output = sendAIStreamedRequest(exec, request);
		// Grok 没有官方 title 能力：需要时用非推理档（该系列最便宜）、关闭思维链补生成
		SessionTitleGenerator.attach(output, request, this, "grok");
		return output;
		// }
		// return sendAIRequest(request).toOutput();
	}

	/**
	 * 构造一个 OpenAI 兼容的函数工具声明。
	 * <p>
	 * xAI 官方的 {@code tools} 结构只包含 {@code type/function(name/description/parameters)}，
	 * 没有声明 {@code strict} 支持，因此这里不下发该字段：带 {@code strict} 的请求在部分
	 * 兼容实现上会被直接拒绝，而工具定义本身已经用 {@code required} 表达了必填参数。
	 * </p>
	 *
	 * @param schema 工具定义
	 * @return 工具 JSON
	 */
	public static JsonObject createSchema(ToolData schema) {
		JsonObject outer = new JsonObject();
		outer.addProperty("type", "function");
		JsonObject main = new JsonObject();
		main.addProperty("name", schema.name);
		main.addProperty("description", schema.description);
		JsonObject parameters = new JsonObject();
		parameters.addProperty("type", "object");
		parameters.addProperty("additionalProperties", false);
		JsonObject properties = new JsonObject();
		JsonArray required = new JsonArray();
		for (Entry<String, String> ent : schema.params.entrySet()) {
			JsonObject prop = new JsonObject();
			prop.addProperty("type", "string");
			prop.addProperty("description", ent.getValue());
			properties.add(ent.getKey(), prop);
			if (!schema.isOptionalParam(ent.getKey()))
				required.add(ent.getKey());
		}
		parameters.add("properties", properties);
		parameters.add("required", required);
		main.add("parameters", parameters);
		outer.add("function", main);
		return outer;
	}

	/**
	 * 构造 Chat Completions 请求体。
	 * <p>
	 * messages 统一交给 {@link HistoryRequestBuilder}：工具调用轮次需要的
	 * {@code assistant(tool_calls)} 与 {@code tool} 结果消息、思考内容回传、附件地址解析和
	 * 续写前缀都在那里构造。Grok 与服务端同为 OpenAI 兼容协议，直接复用即可，避免这里再手写
	 * 一套只有 {@code content} 的消息，导致模型看不到上一轮的工具结果。
	 * </p>
	 *
	 * @param request 请求
	 * @return 请求体
	 */
	private static JsonObject createRequest(AIRequest request) {
		JsonObject jo = new JsonObject();
		jo.add("messages", HistoryRequestBuilder.createRequest(request));
		jo.addProperty("model", request.category == ModelCategory.REASONING ? "grok-4-1-fast-reasoning"
				: "grok-4-1-fast-non-reasoning");
		/*
		 * if(request.category==ModelCategory.REASONING) {
		 * jo.add("thinking", JsonBuilder.object("type","enabled"));
		 * jo.addProperty("reasoning_effort", getEffort(request));
		 * }
		 */
		// 本轮可用的客户端工具：由 ToolCallManager 提供，提供者只负责序列化下发
		if (!request.getTools().isEmpty()) {
			JsonArray ja = new JsonArray();
			for (ToolData tool : request.getTools().values()) {
				ja.add(createSchema(tool));
			}
			jo.add("tools", ja);
		}
		if (request.format == ResponseFormat.JSON)
			jo.add("response_format", JsonBuilder.object("type", "json_object"));
		jo.addProperty("temperature", request.temperature);
		jo.addProperty("max_tokens", request.maxToken);
		return jo;
	}

	Gson gs = new Gson();

	public RespScheme sendAIRequest(AIRequest request) throws IOException {
		JsonObject jo = createRequest(request);
		String tosend = gs.toJson(jo);
		logger.info("trigger generation");
		JsonObject retjs = HttpRequestBuilder.create("api.x.ai").url("/v1/chat/completions").proxy(px)
				.header("Content-Type", "application/json")
				.header("Authorization", "Bearer " + System.getProperty("groktoken")).defUA().post().send(tosend)
				.readJson();
		// System.out.println(ppgs.toJson(retjs));
		RespScheme resp = gs.fromJson(retjs, RespScheme.class);
		logger.info("=================Usage===============");
		logger.info(resp.getUsage());
		return resp;
	}

	/**
	 * Grok SSE 的读超时：与火山方舟一致，避免对端挂住连接时长时间停在“生成中”。
	 */
	private static final int SSE_READ_TIMEOUT_MS = 5 * 60 * 1000;

	public AIOutput sendAIStreamedRequest(ExecutorService exec, AIRequest request) throws IOException {
		JsonObject jo = createRequest(request);
		// 与其它 OpenAI 兼容提供者一致：用 jo 里的 messages 数组作为工具历史写入位置，
		// 每轮发送前重新序列化请求体，上一轮的调用与结果才会随本轮一起发给模型
		JsonArray messages = jo.get("messages").getAsJsonArray();
		jo.addProperty("stream", true);
		jo.add("stream_options", JsonBuilder.object().add("include_usage", true).end());
		logger.info("trigger generation");

		StreamedAIOutput readable = new StreamedAIOutput();
		readable.putResponseModel(jo.get("model").getAsString());
		GrokUsage usage = new GrokUsage();
		// 有工具时推理流要一直开着：工具调用与结果由 ToolCallContext 实时写进推理流
		boolean usesTool = !request.getTools().isEmpty();
		// 工具调用的收集、次数限制、权限、许可与执行统一交给 ToolCallManager
		ToolCallContext toolContext = ToolCallContext.create(request.getToolCallManager(), readable,
				ToolCallHistory.of(messages));

		// 任务体交给 runGuarded：断流、读超时、协议解析异常都会写进输出流，结束时一定关闭流
		readable.runGuarded(exec, () -> {
			// 本轮工具调用上下文是否以失败收尾；由 endRound 交给需要感知轮次的工具子系统
			boolean failed = false;
			try {
				AtomicBoolean shouldContinueRequest = new AtomicBoolean(true);
				while (shouldContinueRequest.get()) {
					// 用户已停止生成：不再发起新的请求。本轮流式输出照常读完，
					// 已经生成的内容与工具调用都保留进历史
					if (readable.isInterrupted()) {
						logger.info("interrupted generation");
						break;
					}
					shouldContinueRequest.set(false);

					// 每轮发送前按最新的 messages 重新序列化请求体：
					// 上一轮的 assistant(tool_calls) 与 tool 结果已由 ToolCallHistory 写进 messages，
					// 若沿用同一个字符串，模型就看不到工具结果，只会反复请求同一次调用（死循环）
					String body = gs.toJson(jo);

					GrokUsage roundUsage = new GrokUsage();
					// 本轮是否已经收到过用量：收到过就说明计费数据是完整的，中断时可以提前结束
					AtomicBoolean usageReported = new AtomicBoolean(false);
					// 本轮是否读到结束标记（[DONE] 或流结束）
					AtomicBoolean sawDone = new AtomicBoolean(false);
					// 拒答按最高档输出计费：同一轮只加一次
					AtomicBoolean refused = new AtomicBoolean(false);
					// 本轮收集到的工具调用是否已经处理（防止重复执行）
					AtomicBoolean toolProcessed = new AtomicBoolean(false);
					MutableMessageContents reasoner = new MutableMessageContents();

					HttpRequestBuilder.create("api.x.ai").url("/v1/chat/completions").proxy(px)
							.header("Content-Type", "application/json")
							.header("Accept", "text/event-stream")
							.header("Authorization", "Bearer " + System.getProperty("groktoken")).defUA()
							.readTimeout(SSE_READ_TIMEOUT_MS)
							// 用 post() 而不是 post(true)：send() 能在连接前写入 Content-Length，
							// 避免带图片/大量工具声明时请求体较大、网关提前断开导致 “Error writing to server”
							.post().send(body).readSSE((ev, s) -> {
								// Grok 随分块返回用量：已经收到过用量时中断可以提前结束，立即把当前消耗记进输出再停读。
								// 还没收到过用量就继续读下去，等用量到达（或整轮结束）再收尾，保证计费不错账
								if (readable.isInterrupted() && usageReported.get()) {
									// 用户主动停止：属于正常收尾，不再提示“没有收到 [DONE]”
									sawDone.set(true);
									logger.info("interrupted generation");
									return false;
								}
								if (s == null || "[DONE]".equals(s)) {
									sawDone.set(true);
									return false;
								}
								GrokRespScheme scheme = gs.fromJson(s, GrokRespScheme.class);
								readable.putResponseModel(scheme.model);
								if (scheme.usage != null) {
									roundUsage.set(scheme.usage);
									usageReported.set(true);
								}
								if (scheme.choices != null && !scheme.choices.isEmpty()) {
									Choice choice = scheme.choices.get(0);
									Message delta = choice.delta;
									if (delta != null) {
										if (delta.reasoning_content != null && !delta.reasoning_content.isEmpty()) {
											putReasoner(readable, delta.reasoning_content);
											reasoner.append(delta.reasoning_content);
										}
										if (delta.content != null && !delta.content.isEmpty()) {
											// 有工具时不能结束推理流：这一轮的工具调用/结果还要继续写进去
											if (!usesTool)
												readable.getReasoner().setEnded();
											readable.putContent(delta.content);
											reasoner.append(delta.content);
										}
										if (delta.refusal != null && !delta.refusal.isEmpty()) {
											if (!usesTool)
												readable.getReasoner().setEnded();
											readable.putContent(delta.refusal);
											// 拒答按最高档输出计费（与原有规则一致），同一轮只加一次
											if (refused.compareAndSet(false, true))
												roundUsage.completion_tokens += 100000;
										}
										toolContext.collect(delta.tool_calls);
									}
									// finish_reason 与 delta 可能不在同一个分块里下发：这里不依赖 delta
									if ("tool_calls".equals(choice.finish_reason)) {
										processToolCalls(toolContext, reasoner, toolProcessed,
												shouldContinueRequest);
									}
								}
								return true;
							});

					// 兼容没有把 finish_reason 标成 tool_calls、但仍然下发了工具调用的流：
					// 本轮已经收集到调用就必须执行，否则下一轮拿不到工具结果，
					// 历史里的 tool_calls 也没有配对的 tool 消息
					if (!toolProcessed.get() && !readable.isInterrupted() && toolContext.hasCollectedCalls()) {
						processToolCalls(toolContext, reasoner, toolProcessed, shouldContinueRequest);
					}
					if (readable.isInterrupted()) {
						// 中断时流可能没有走到 finish_reason=tool_calls：把已经收到的工具调用补写进历史，
						// 结果统一为“用户已停止生成。”，保证 tool_calls 与 tool 消息成对
						toolContext.flushInterrupted(reasoner.toText());
					}
					// 断流时已经收到的用量同样保留在累计值里，避免漏账
					if (!sawDone.get() && !readable.isInterrupted())
						logger.warning("Grok 流式请求没有收到结束标记 [DONE]，按流结束处理");
					// 多轮请求的用量逐轮累加，整轮生成结束后一次性记账（与其它提供者一致，
					// 避免按轮拆分后每轮单独取整带来的计费偏差）
					usage.add(roundUsage);
				}
			} catch (Exception e) {
				failed = true;
				logger.severe("Grok 流式请求失败：" + e);
				// 失败原因写进输出流：读取方据此结束等待并拿到真实错误，而不是被当成正常结束
				readable.exception(e);
			}
			logger.info("=================Usage===============\n");
			logger.info(usage);
			logger.info("finish generation");
			try {
				readable.addUsage(usage);
			} finally {
				// 本轮工具调用结束：先回调轮次监听器（文档库在这里提交草稿并解锁），再由 runGuarded 关闭输出流
				toolContext.endRound(readable.isInterrupted() ? ToolCallContext.RoundEndReason.INTERRUPTED
						: failed ? ToolCallContext.RoundEndReason.ERROR : ToolCallContext.RoundEndReason.NORMAL);
			}
		});

		return readable;
	}

	/**
	 * 处理本轮收集到的工具调用：执行工具、写回历史，并决定是否继续下一轮请求。
	 *
	 * @param toolContext            工具调用上下文
	 * @param reasoner               本轮累积的思维链/正文文本
	 * @param processed              本轮是否已经处理过的标记
	 * @param shouldContinueRequest  下一轮请求是否需要继续
	 */
	private static void processToolCalls(ToolCallContext toolContext, MutableMessageContents reasoner,
			AtomicBoolean processed, AtomicBoolean shouldContinueRequest) {
		processed.set(true);
		ToolCallContext.ProcessResult result = toolContext.process(reasoner.toText());
		shouldContinueRequest.set(result != null && result.shouldContinue());
	}

	/**
	 * 写入一段推理内容；推理流已经结束时直接丢弃（避免 putCh 抛 IllegalStateException 中断整条流）。
	 *
	 * @param output 输出流
	 * @param text   本次推理内容，可为 null
	 */
	private static void putReasoner(StreamedAIOutput output, String text) {
		if (text == null || text.isEmpty())
			return;
		if (!output.getReasoner().isEnded())
			output.putReasoner(new PlainText(text));
	}

	@Override
	public boolean supportsHinted(AIRequest request) {
		return request.isModelNamed("grok");
	}

	@Override
	public double budget(AIRequest request) {
		// 与 GrokUsage 的单价保持一致：输出 2.5×3.5，提示未命中 1.25×3.5
		return ModelBudget.ratio(request, 4.375, 8.75);
	}
}
