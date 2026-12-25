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
package com.khjxiaogu.aiwuxia.llm.providers.volcano;

import java.io.IOException;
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
import com.khjxiaogu.aiwuxia.llm.AIRequest.ReasoningStrength;
import com.khjxiaogu.aiwuxia.llm.AIRequest.ResponseFormat;
import com.khjxiaogu.aiwuxia.llm.AttachmentResolver;
import com.khjxiaogu.aiwuxia.llm.HistoryRequestBuilder;
import com.khjxiaogu.aiwuxia.llm.ModelProvider;
import com.khjxiaogu.aiwuxia.llm.ModelBudget;
import com.khjxiaogu.aiwuxia.llm.ModelDiscounts;
import com.khjxiaogu.aiwuxia.llm.ToolData;
import com.khjxiaogu.aiwuxia.llm.scheme.Choice;
import com.khjxiaogu.aiwuxia.llm.scheme.Choice.Message;
import com.khjxiaogu.aiwuxia.llm.scheme.RespScheme;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallContext;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallHistory;
import com.khjxiaogu.aiwuxia.state.history.message.ImageContent;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContent;
import com.khjxiaogu.aiwuxia.state.history.message.MutableMessageContents;
import com.khjxiaogu.aiwuxia.state.history.message.PlainText;
import com.khjxiaogu.aiwuxia.state.history.message.VideoContent;
import com.khjxiaogu.aiwuxia.utils.HttpRequestBuilder;
import com.khjxiaogu.aiwuxia.utils.JsonBuilder;
import com.khjxiaogu.webserver.loging.SimpleLogger;

public class VolcanoModelProvider implements ModelProvider{
	/**
	 * 火山方舟 SSE 的读超时。
	 * <p>
	 * 方舟偶尔会把请求挂住：连接建立后一个字节都不返回，既不断开也不报错。
	 * 沿用 30 分钟的默认读超时会让整轮对话长时间停在“生成中”，这里压到 5 分钟，
	 * 让失败尽早暴露；发送过程中两段输出之间的正常停顿远达不到这个量级。
	 * </p>
	 */
	private static final int SSE_READ_TIMEOUT_MS = 5 * 60 * 1000;
	/** 模型提示前缀：{@code volces/...} 的请求由本提供商处理。 */
	protected static final String HINT_PREFIX = "volces";
	/**
	 * 按量调用的 DeepSeek V4.1 Flash 模型 ID（提示 {@code volces/ds4.1flash}）。
	 * <p>
	 * 计费按 DeepSeek V4.1 Flash 官方价乘以 {@code config/model-discounts.json} 里配置的
	 * 折扣（未配置时按原价），见 {@link VolcanoUsageDsFlash}；模型 ID 随方舟版本更新，
	 * 可用系统属性 {@code volcModelDsFlash} 覆盖。
	 * </p>
	 */
	private static final String DEFAULT_DS_FLASH_MODEL = "deepseek-v4-1-flash-261214";
	/**
	 * 按量调用的 DeepSeek V4.1 Flash 经济版模型 ID
	 * （提示 {@code volces/ds4.1flash-economy}），折扣同样单独配置。
	 * <p>
	 * 可用系统属性 {@code volcModelDsFlashEconomy} 覆盖。
	 * </p>
	 */
	private static final String DEFAULT_DS_FLASH_ECONOMY_MODEL = "deepseek-v4-1-flash-economy-261017";
	/**
	 * 按量调用的 DeepSeek V4 Pro 模型 ID（提示 {@code volces/ds4pro}），折扣单独配置。
	 * <p>
	 * 可用系统属性 {@code volcModelDsPro} 覆盖。
	 * </p>
	 */
	private static final String DEFAULT_DS_PRO_MODEL = "deepseek-v4-pro-ga-260813";
	SimpleLogger logger=new SimpleLogger("火山方舟");
	/**
	 * 本提供商使用的 API Key 系统属性名。
	 * <p>
	 * 子类（例如 Agent Plan 订阅）可以覆盖为套餐专属 Key 的属性名，
	 * 其余请求构造、流式解析与用量统计逻辑完全复用。
	 * </p>
	 *
	 * @return 系统属性名，默认 {@code volcmodeltoken}
	 */
	protected String getTokenProperty() {
		return "volcmodeltoken";
	}
	/**
	 * 模型接口主机，默认火山方舟北京地域。
	 *
	 * @return 主机名
	 */
	protected String getEndpointHost() {
		return "ark.cn-beijing.volces.com";
	}
	/**
	 * 模型接口路径，默认按量调用；订阅套餐走 {@code /api/plan/v3}。
	 *
	 * @return 接口路径
	 */
	protected String getEndpointPath() {
		return "/api/v3/chat/completions";
	}
	/**
	 * 构造一次 Chat Completions 请求，已带上 JSON 与认证头。
	 * <p>
	 * 认证 Key 取 {@link #getTokenProperty()} 对应的系统属性，路径取
	 * {@link #getEndpointPath()}，子类只需覆盖这两个钩子即可换到别的数据面。
	 * </p>
	 *
	 * @return 尚未提交的请求构造器
	 */
	protected HttpRequestBuilder createChatRequest() {
		return HttpRequestBuilder.create(getEndpointHost()).url(getEndpointPath())
				.header("Content-Type", "application/json")
				.header("Authorization", "Bearer "+System.getProperty(getTokenProperty()));
	}
	@Override
	public boolean supports(AIRequest request) {
		return request.multimodal.canSupport(true, true, false, true);
	}

	@Override
	public AIOutput execute(ExecutorService exec,AIRequest request) throws IOException {
		AIOutput output;
		// 需要工具调用时一律走流式：工具调用的收集、执行、回写历史与多轮续跑都在流式路径里，
		// 非流式路径只做一次性请求（与 DeepSeek / MiMo 的既有做法一致）
		if(request.stream||!request.getTools().isEmpty()) {
			output=sendAIStreamedRequest(exec,request);
		}else {
			output=sendAIRequest(request).toOutput();
		}
		// 火山系列（含 Agent Plan 套餐）没有官方 title 能力：需要时用最便宜的 mini 档、
		// 关闭思维链、JSON 输出补生成一次会话标题（流式在主轮次结束后生成，非流式在主响应返回后生成）
		SessionTitleGenerator.attach(output, request, this, HINT_PREFIX+"/mini");
		return output;
	}


	public String getModelType(AIRequest request) {
		// DeepSeek 系列（按量调用）：经济版先判定，两档提示不互相包含，顺序只为可读性
		if(request.hasModelProperty("ds4.1flash-economy"))
			return modelProperty("volcModelDsFlashEconomy", DEFAULT_DS_FLASH_ECONOMY_MODEL);
		else if(request.hasModelProperty("ds4.1flash"))
			return modelProperty("volcModelDsFlash", DEFAULT_DS_FLASH_MODEL);
		else if(request.hasModelProperty("ds4pro"))
			return modelProperty("volcModelDsPro", DEFAULT_DS_PRO_MODEL);
		else if(request.hasModelProperty("lite"))
			return "doubao-seed-2-0-lite-260428";
		else if(request.hasModelProperty("pro"))
			return "doubao-seed-2-0-pro-260428";
		else if(request.hasModelProperty("code"))
			return "doubao-seed-2-0-code-260428";
		else if(request.hasModelProperty("mini"))
			return "doubao-seed-2-0-mini-260428";
		switch(request.taskType) {
		case CODE:return "doubao-seed-2-0-code-260428";
		case LOGIC:
		case ANALYSIS:return "doubao-seed-2-0-pro-260428";
		case STORY:
			return "doubao-seed-2-0-lite-260428";
		}
		return "doubao-seed-2-0-lite-260428";
	}
	public VolcanoUsage getModelUsage(AIRequest request) {
		// DeepSeek 系列按 config/model-discounts.json 配置的折扣计费，与豆包各档互不影响
		if(request.hasModelProperty("ds4.1flash-economy"))
			return new VolcanoUsageDsFlashEconomy();
		else if(request.hasModelProperty("ds4.1flash"))
			return new VolcanoUsageDsFlash();
		else if(request.hasModelProperty("ds4pro"))
			return new VolcanoUsageDsPro();
		else if(request.hasModelProperty("mini"))
			return new VolcanoUsageMini();
		else if(request.hasModelProperty("lite"))
			return new VolcanoUsageLite();
		else if(request.hasModelProperty("pro")||request.hasModelProperty("code"))
			return new VolcanoUsagePro();
		switch(request.taskType) {
		case CODE:
		case LOGIC:
		case ANALYSIS:return new VolcanoUsagePro();
		case STORY:
		default:break;
		}
		return new VolcanoUsageLite();
	}
	public String getEffort(AIRequest request) {
		ReasoningStrength strengh=request.strength;
		
		switch(strengh) {
		case NONE:return "minimal";   // 不需要思维链
		case WEAK:return "low";   // 简单推理
		case MEDIUM:return "medium"; // 中等推理
		case STRONG:return "high";  // 深度思考
		}
		return "low";
	}
	/**
	 * 火山的多模态内容项序列化策略：图片保持方舟接受的 {@code image_url} 字符串，
	 * 视频为 {@code video_url} 对象；其余类型返回 null，由公共构造器降级成文本标签。
	 */
	private static final HistoryRequestBuilder.MediaPartSerializer MEDIA_PARTS = VolcanoModelProvider::serializeMediaPart;

	/**
	 * 把历史消息里的图片或视频内容项转换成方舟 Chat Completions 要求的格式。
	 *
	 * @param msgc     内容项
	 * @param resolver 附件解析器：对象存储 ID → 可访问地址
	 * @return 内容项；不是火山支持的媒体时返回 null
	 */
	private static JsonObject serializeMediaPart(MessageContent msgc, AttachmentResolver resolver) {
		if (msgc instanceof VideoContent) {
			JsonObject msgjo = new JsonObject();
			msgjo.addProperty("type", "video_url");
			// 方舟 Chat Completions 的 video_url 是对象（{"url": ...}，可选 fps），
			// 与 Responses API 直接给字符串不同；对象存储 id 在这里解析成可访问地址
			JsonObject video = new JsonObject();
			video.addProperty("url", resolver.resolveUrl(((VideoContent) msgc).getVideoUrl()));
			msgjo.add("video_url", video);
			return msgjo;
		}
		if (msgc instanceof ImageContent) {
			JsonObject msgjo = new JsonObject();
			msgjo.addProperty("type", "image_url");
			String imageUrl = ((ImageContent) msgc).getImageUrl();
			String resolved = resolver.resolveUrl(imageUrl);
			String payload = imagePayload(resolved);
			// 有些存储拿不到 http 地址，或返回的是存储 id/本地路径；
			// 火山只接受 http(s)/base64，这里退回收取原始字节转 base64。
			if (!isHttpUrl(resolved) && (resolved == null || !resolved.regionMatches(true, 0, "data:", 0, 5))) {
				String base64 = resolver.resolveBase64(imageUrl);
				if (base64 != null && !base64.isEmpty() && !base64.equals(imageUrl)) {
					payload = imagePayload(base64);
				}
			}
			msgjo.addProperty("image_url", payload);
			return msgjo;
		}
		return null;
	}
	private JsonObject createRequest(AIRequest request) {
		// 历史消息统一交给 HistoryRequestBuilder 构造：除普通正文外，还要把会话历史里保存的
		// reasoning_content、assistant(tool_calls) 与工具结果（tool）成对重建；
		// 否则跨请求后模型只看到最终正文，看不到上一轮调用过什么工具、结果是什么。
		// 附件地址解析和纯文本/多模态内容项的降级也由公共构造器统一处理。
		JsonArray messages = HistoryRequestBuilder.createRequest(request, false, MEDIA_PARTS);
		// 方舟的续写前缀不需要官方续写的 prefix 标记（方舟原生请求没有这个字段）；
		// HISTORY 构造器把前缀消息追加在最后，这里只去掉该标记，保留其 role/content 与位置。
		if (request.prefix != null && request.category != ModelCategory.REASONING && messages.size() > 0
				&& messages.get(messages.size() - 1).isJsonObject()) {
			messages.get(messages.size() - 1).getAsJsonObject().remove("prefix");
		}
		
		JsonObject jo=new JsonObject();
		jo.addProperty("model", getModelType(request));
		jo.addProperty("service_tier", "default");
		if(request.category==ModelCategory.REASONING) {
			jo.add("thinking", JsonBuilder.object("type","enabled"));
			jo.addProperty("reasoning_effort", getEffort(request));
		}else {
			jo.add("thinking", JsonBuilder.object("type","disabled"));
			
		}
		jo.add("messages", messages);
		// 函数工具：火山方舟 Chat Completions 与 OpenAI 兼容，客户端执行工具并把结果回传
		if(!request.getTools().isEmpty()) {
			JsonArray tools=new JsonArray();
			for(ToolData tool:request.getTools().values())
				tools.add(createToolSchema(tool));
			jo.add("tools", tools);
		}
		if(request.format==ResponseFormat.JSON)
			jo.add("response_format", JsonBuilder.object("type", "json_object"));
		jo.addProperty("temperature", request.temperature);
		jo.addProperty("max_tokens", request.maxToken);
		return jo;
	}
	/**
	 * 构造一个 OpenAI 兼容的函数工具定义（火山方舟 Chat Completions 格式）。
	 * <p>
	 * 方舟的函数调用格式为 {@code {"type":"function","function":{name,description,parameters}}}；
	 * 与 DeepSeek 官方不同，方舟不接受 {@code strict} 字段，这里不声明。
	 * </p>
	 *
	 * @param tool 工具定义
	 * @return 可直接放进请求 {@code tools} 数组的 JSON
	 */
	static JsonObject createToolSchema(ToolData tool) {
		JsonObject outer=new JsonObject();
		outer.addProperty("type", "function");
		JsonObject function=new JsonObject();
		function.addProperty("name", tool.name);
		function.addProperty("description", tool.description);
		JsonObject parameters=new JsonObject();
		parameters.addProperty("type", "object");
		parameters.addProperty("additionalProperties", false);
		JsonObject properties=new JsonObject();
		JsonArray required=new JsonArray();
		for(Entry<String, String> ent:tool.params.entrySet()) {
			JsonObject prop=new JsonObject();
			prop.addProperty("type", "string");
			prop.addProperty("description", ent.getValue());
			properties.add(ent.getKey(), prop);
			if(!tool.isOptionalParam(ent.getKey()))
				required.add(ent.getKey());
		}
		parameters.add("properties", properties);
		parameters.add("required", required);
		function.add("parameters", parameters);
		outer.add("function", function);
		return outer;
	}
	Gson gs=new Gson();
	public RespScheme sendAIRequest(AIRequest request) throws IOException {
		VolcanoUsage realUsage=getModelUsage(request);
		JsonObject jo=createRequest(request);
		String requestedModel = jo.get("model").getAsString();
		String tosend = gs.toJson(jo);
		JsonObject retjs = createChatRequest().post().send(tosend).readJson();
		//System.out.println(ppgs.toJson(retjs));
		VolcanoRespScheme resp = gs.fromJson(retjs, VolcanoRespScheme.class);
		resp.requestedModel = requestedModel;
		if(resp.choices.get(0).message.reasoning_content!=null) {
			logger.info("=================Reasoner===============");
			logger.info(resp.choices.get(0).message.reasoning_content);
		}
		logger.info("=================Usage===============");
		logger.info(resp.usage);
		realUsage.set(resp.usage);
		realUsage.zoomEquivantly();
		resp.usage=realUsage;
		
		return resp;
	}
	public AIOutput sendAIStreamedRequest(ExecutorService exec,AIRequest request) throws IOException {
		JsonObject jo=createRequest(request);
		JsonArray ja=jo.getAsJsonArray("messages");
		jo.addProperty("stream", true);
		jo.add("stream_options", JsonBuilder.object().add("include_usage", true).add("chunk_include_usage", true).end());
		StreamedAIOutput readable=new StreamedAIOutput();
		readable.putResponseModel(jo.get("model").getAsString());
		// 有工具时推理流要一直开着：工具调用与结果由 ToolCallContext 实时写进推理流与请求历史
		boolean usesTool=!request.getTools().isEmpty();
		// 工具调用的收集、次数限制、权限、许可与执行统一交给 ToolCallManager
		ToolCallContext toolContext=ToolCallContext.create(request.getToolCallManager(), readable, ToolCallHistory.of(ja));
		VolcanoUsage usage=getModelUsage(request);
		// 任务体交给 runGuarded：断流、读超时、协议解析异常（包括 RuntimeException）都会写进输出流，
		// 并且结束时一定关闭流，等正文的调用方不会永久阻塞
		readable.runGuarded(exec, () -> {
			// 本轮工具调用是否以失败收尾；由 endRound 交给需要感知轮次的工具子系统
			boolean failed=false;
			try {
				AtomicBoolean shouldContinueRequest=new AtomicBoolean(true);
				while(shouldContinueRequest.get()) {
					// 用户已停止生成：不再发起新的请求。本轮流式输出照常读完，
					// 已经生成的内容与工具调用都保留进历史
					if(readable.isInterrupted()) {
						logger.info("interrupted generation");
						break;
					}
					shouldContinueRequest.set(false);
					// 每轮重新序列化请求体：上一轮的 assistant(tool_calls) 与 tool 结果已由
					// ToolCallHistory 写进 ja，沿用旧字符串模型就看不到工具结果，只会反复请求同一次调用
					String tosend=gs.toJson(jo);
					VolcanoUsage crnusage=getModelUsage(request);
					// 本轮累积的推理/正文文本：工具轮次需要随 assistant 消息一起回传给模型
					MutableMessageContents reasoner=new MutableMessageContents();
					AtomicBoolean sawDone=new AtomicBoolean(false);
					// 是否已经收到过用量：火山方舟随分块返回用量，收到过就说明计费数据是完整的，可以提前停
					AtomicBoolean usageReported=new AtomicBoolean(false);
					try {
						createChatRequest()
								.header("Accept", "text/event-stream")
								.readTimeout(SSE_READ_TIMEOUT_MS)
								// 用 post() 而不是 post(true)：让 send() 能在连接前写入 Content-Length，
								// 避免带图片时请求体较大、网关提前断开导致 “Error writing to server”
								.post().send(tosend).readSSE((ev,s)->{
									// 火山方舟随分块返回用量：已经收到过用量时中断可以提前结束；
									// 还没收到过用量就继续读下去，等用量到达（或整轮结束）再收尾，保证计费不错账
									if(readable.isInterrupted() && usageReported.get()) {
										// 用户主动停止：属于正常收尾，不再提示“没有收到 [DONE]”
										sawDone.set(true);
										return false;
									}
									if(s==null||"[DONE]".equals(s)) {
										sawDone.set(true);
										return false;
									}
									VolcanoRespScheme scheme=gs.fromJson(s, VolcanoRespScheme.class);
									readable.putResponseModel(scheme.model);
									if(scheme.choices!=null&&scheme.choices.size()>0) {
										Choice choice=scheme.choices.get(0);
										Message delta=choice.delta;
										if(delta!=null) {
											putReasoner(readable,delta.reasoning_content);
											if(delta.reasoning_content!=null&&!delta.reasoning_content.isEmpty())
												reasoner.append(delta.reasoning_content);
											if(delta.content!=null&&!delta.content.isEmpty()) {
												// 有工具时推理流要一直开着，等工具或最终回答结束再收尾
												if(!usesTool)
													readable.getReasoner().setEnded();
												readable.putContent(delta.content);
												reasoner.append(delta.content);
											}
											toolContext.collect(delta.tool_calls);
										}
										if("content_filter".equals(choice.finish_reason)) {
											readable.getReasoner().setEnded();
											readable.putContent("【该回答已被审核截断】");
										}
										if("tool_calls".equals(choice.finish_reason)) {
											ToolCallContext.ProcessResult result=toolContext.process(reasoner.toText());
											shouldContinueRequest.set(result!=null&&result.shouldContinue());
											if(result!=null&&result.isInterrupted())
												logger.info("interrupted generation");
										}
									}
									if(scheme.usage!=null) {
										crnusage.set(scheme.usage);
										usageReported.set(true);
									}
									return true;
								});
					} finally {
						if(!sawDone.get())
							logger.warning("火山方舟流式请求没有收到结束标记 [DONE]，按流结束处理");
					}
					if(readable.isInterrupted()) {
						// 中断时流可能没有走到 finish_reason=tool_calls：把已经收到的工具调用补写进历史，
						// 结果统一为“用户已停止生成。”，保证 tool_calls 与 tool 消息成对
						toolContext.flushInterrupted(reasoner.toText());
					}
					crnusage.zoomEquivantly();
					usage.add(crnusage);
				}
			} catch (Exception e) {
				failed=true;
				logger.severe("火山方舟流式请求失败：" + e);
				readable.exception(e);
			} finally {
				System.out.println();
				logger.info("=================Usage===============\n");
				logger.info(usage);
				logger.info("finish generation");
				// 记账监听器可能抛异常，必须保证 endRound 一定执行（文档库等依赖它解锁）
				try {
					readable.addUsage(usage);
				} finally {
					// 本轮工具调用结束：先回调轮次监听器（文档库在这里提交草稿并解锁），再关闭输出流
					toolContext.endRound(readable.isInterrupted()
							? ToolCallContext.RoundEndReason.INTERRUPTED
							: failed ? ToolCallContext.RoundEndReason.ERROR
									: ToolCallContext.RoundEndReason.NORMAL);
				}
			}
		});

		return readable;
	}

	/**
	 * 写入一段推理内容；推理流已经结束时直接丢弃。
	 * <p>
	 * 火山方舟在正文开始后会结束推理流（{@link #sendAIStreamedRequest} 里对 reasoner 调用
	 * {@code setEnded()}）。若后续分块仍带 {@code reasoning_content}，
	 * 直接写入会让 {@code MessageReader.putCh} 抛 IllegalStateException 并中断整条流，
	 * 这里按“迟到的推理段”丢弃处理。
	 * </p>
	 *
	 * @param output 输出流
	 * @param text   本次推理内容，可为 null
	 */
	private static void putReasoner(StreamedAIOutput output,String text) {
		if(text==null||text.isEmpty())
			return;
		if(!output.getReasoner().isEnded())
			output.putReasoner(new PlainText(text));
	}

	/**
	 * 把图片地址转换成火山方舟接口可接受的 image_url。
	 * <p>
	 * 方舟的 Base64 输入要求完整 data URL 前缀：
	 * {@code data:image/{格式};base64,{Base64}}；HTTP(S) 链接原样返回。
	 * 对象存储 ID/本地路径无法直接访问时，调用方会退回收取字节得到的裸 Base64，
	 * 这里补一个通用 JPEG 前缀。
	 * </p>
	 */
	private static String imagePayload(String imageUrl) {
		if (imageUrl == null || imageUrl.isEmpty()) {
			return imageUrl;
		}
		if (imageUrl.regionMatches(true, 0, "data:", 0, 5)
				|| isHttpUrl(imageUrl)) {
			return imageUrl;
		}
		// 裸 Base64：方舟要求带 data URL 前缀
		if (imageUrl.length() > 100 && imageUrl.matches("[A-Za-z0-9+/=\\s]+")) {
			return "data:image/jpeg;base64," + imageUrl.replaceAll("\\s+", "");
		}
		return imageUrl;
	}

	private static boolean isHttpUrl(String value) {
		return value != null
				&& (value.regionMatches(true, 0, "http://", 0, 7)
						|| value.regionMatches(true, 0, "https://", 0, 8));
	}

	@Override
	public boolean supportsHinted(AIRequest request) {
		return request.getModelName().startsWith(HINT_PREFIX);
	}

	@Override
	public double budget(AIRequest request) {
		// DeepSeek 系列：官方价基数乘配置里的折扣（输入 / 输出）
		if (request.hasModelProperty("ds4.1flash-economy")) {
			double discount = ModelDiscounts.factor(VolcanoUsageDsFlashEconomy.MODEL_HINT);
			return ModelBudget.ratio(request, 0.5d * discount, 2d * discount);
		}
		if (request.hasModelProperty("ds4.1flash")) {
			double discount = ModelDiscounts.factor(VolcanoUsageDsFlash.MODEL_HINT);
			return ModelBudget.ratio(request, 0.5d * discount, 2d * discount);
		}
		if (request.hasModelProperty("ds4pro")) {
			double discount = ModelDiscounts.factor(VolcanoUsageDsPro.MODEL_HINT);
			return ModelBudget.ratio(request, 2.25d * discount, 6.75d * discount);
		}
		// 与 getModelUsage 的模型选择保持一致
		if (request.hasModelProperty("mini")) {
			return ModelBudget.ratio(request, 0.1, 1);
		}
		if (request.hasModelProperty("lite")) {
			return ModelBudget.ratio(request, 0.3, 1.8);
		}
		if (request.hasModelProperty("pro") || request.hasModelProperty("code")) {
			return ModelBudget.ratio(request, 1.6, 8);
		}
		switch (request.taskType) {
		case CODE:
		case LOGIC:
		case ANALYSIS:
			return ModelBudget.ratio(request, 1.6, 8);
		case STORY:
		default:
			return ModelBudget.ratio(request, 0.3, 1.8);
		}
	}

	/**
	 * 读取模型 ID 的系统属性覆盖；空值或空白时用默认模型。
	 *
	 * @param property     系统属性名
	 * @param defaultValue 默认模型 ID
	 * @return 模型 ID
	 */
	private static String modelProperty(String property, String defaultValue) {
		String value = System.getProperty(property);
		if (value == null || value.trim().isEmpty()) {
			return defaultValue;
		}
		return value.trim();
	}
}
