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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.khjxiaogu.aiwuxia.llm.AIOutput;
import com.khjxiaogu.aiwuxia.llm.AIOutput.StreamedAIOutput;
import com.khjxiaogu.aiwuxia.llm.AIRequest;
import com.khjxiaogu.aiwuxia.llm.AIRequest.ModelCategory;
import com.khjxiaogu.aiwuxia.llm.AIRequest.ReasoningStrength;
import com.khjxiaogu.aiwuxia.llm.AIRequest.ResponseFormat;
import com.khjxiaogu.aiwuxia.llm.AttachmentResolver;
import com.khjxiaogu.aiwuxia.llm.ModelProvider;
import com.khjxiaogu.aiwuxia.llm.ModelBudget;
import com.khjxiaogu.aiwuxia.llm.scheme.Choice.Message;
import com.khjxiaogu.aiwuxia.llm.scheme.RespScheme;
import com.khjxiaogu.aiwuxia.state.history.HistoryItem;
import com.khjxiaogu.aiwuxia.state.history.message.ImageContent;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContent;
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
		if(request.stream) {
			return sendAIStreamedRequest(exec,request);
		}
		return sendAIRequest(request).toOutput();
	}


	public String getModelType(AIRequest request) {
		if(request.hasModelProperty("lite"))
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
		if(request.hasModelProperty("mini"))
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
	private JsonObject createRequest(AIRequest request) {
		JsonArray messages=new JsonArray();
		// 消息里只保存对象存储 ID，真正可访问的图片/视频地址在模型调用层解析
		AttachmentResolver resolver=AttachmentResolver.of(request);
		for(HistoryItem hi:request.history) {
			JsonObject msg=new JsonObject();
			msg.addProperty("role", hi.getRole().getRoleName());
			JsonArray contents=new JsonArray();
			for(MessageContent msgc:hi.getContextContent()) {
				JsonObject msgjo=new JsonObject();
				if(msgc instanceof VideoContent) {
					msgjo.addProperty("type", "video_url");
					// 方舟 Chat Completions 的 video_url 是对象（{"url": ...}，可选 fps），
					// 与 Responses API 直接给字符串不同；对象存储 id 在这里解析成可访问地址
					JsonObject video = new JsonObject();
					video.addProperty("url", resolver.resolveUrl(((VideoContent)msgc).getVideoUrl()));
					msgjo.add("video_url", video);
				}else if(msgc instanceof ImageContent) {
					
					msgjo.addProperty("type", "image_url");
					String imageUrl = ((ImageContent) msgc).getImageUrl();
					String resolved = resolver.resolveUrl(imageUrl);
					String payload = imagePayload(resolved);
					// 有些存储拿不到 http 地址，或返回的是存储 id/本地路径；
					// 火山只接受 http(s)/base64，这里退回收取原始字节转 base64。
					if (!isHttpUrl(resolved) && !resolved.regionMatches(true, 0, "data:", 0, 5)) {
						String base64 = resolver.resolveBase64(imageUrl);
						if (base64 != null && !base64.isEmpty() && !base64.equals(imageUrl)) {
							payload = imagePayload(base64);
						}
					}
					msgjo.addProperty("image_url", payload);
				}else{

					msgjo.addProperty("type", "text");
					msgjo.addProperty("text", msgc.toText());
				}
				contents.add(msgjo);
			}
			msg.add("content",contents);
			messages.add(msg);
		}
		if(request.prefix!=null&&request.category!=ModelCategory.REASONING) {
			JsonObject msg=new JsonObject();
			msg.addProperty("role", "assistant");
			msg.addProperty("content", request.prefix);
			messages.add(msg);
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
		if(request.format==ResponseFormat.JSON)
			jo.add("response_format", JsonBuilder.object("type", "json_object"));
		jo.addProperty("temperature", request.temperature);
		jo.addProperty("max_tokens", request.maxToken);
		return jo;
	}
	Gson gs=new Gson();
	public RespScheme sendAIRequest(AIRequest request) throws IOException {
		VolcanoUsage realUsage=getModelUsage(request);
		JsonObject jo=createRequest(request);
		String tosend = gs.toJson(jo);
		JsonObject retjs = createChatRequest().post().send(tosend).readJson();
		//System.out.println(ppgs.toJson(retjs));
		VolcanoRespScheme resp = gs.fromJson(retjs, VolcanoRespScheme.class);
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
		VolcanoUsage usage=getModelUsage(request);
		JsonObject jo=createRequest(request);
		jo.addProperty("stream", true);
		jo.add("stream_options", JsonBuilder.object().add("include_usage", true).add("chunk_include_usage", true).end());
		String tosend = gs.toJson(jo);
		StreamedAIOutput readable=new StreamedAIOutput();
		AtomicBoolean sawDone=new AtomicBoolean(false);
		// 是否已经收到过用量：火山方舟随分块返回用量，收到过就说明计费数据是完整的，可以提前停
		AtomicBoolean usageReported=new AtomicBoolean(false);
		// 任务体交给 runGuarded：断流、读超时、协议解析异常（包括 RuntimeException）都会写进输出流，
		// 并且结束时一定关闭流，等正文的调用方不会永久阻塞
		readable.runGuarded(exec, () -> {
			createChatRequest()
					.header("Accept", "text/event-stream")
					.readTimeout(SSE_READ_TIMEOUT_MS)
					// 用 post() 而不是 post(true)：让 send() 能在连接前写入 Content-Length，
					// 避免带图片时请求体较大、网关提前断开导致 “Error writing to server”
					.post().send(tosend).readSSE((ev,s)->{
						// 火山方舟随分块返回用量：已经收到过用量时中断可以提前结束，立即把当前消耗记进输出再停读。
						// 还没收到过用量就继续读下去，等用量到达（或整轮结束）再收尾，保证计费不错账
						if(readable.isInterrupted() && usageReported.get()) {
							logger.info("=================Usage===============\n");
							logger.info(usage);
							logger.info("interrupted generation");
							// 用户主动停止：属于正常收尾，不再提示“没有收到 [DONE]”
							sawDone.set(true);
							usage.zoomEquivantly();
							readable.addUsage(usage);
							return false;
						}
						if(s==null||"[DONE]".equals(s)) {
							sawDone.set(true);
							System.out.println();
							logger.info("=================Usage===============\n");
							logger.info(usage);
							logger.info("finish generation");
							usage.zoomEquivantly();
							readable.addUsage(usage);
							return false;
						}
						VolcanoRespScheme scheme=gs.fromJson(s, VolcanoRespScheme.class);
						if(scheme.choices!=null&&scheme.choices.size()>0) {
							Message delta=scheme.choices.get(0).delta;
							if(delta!=null) {
								putReasoner(readable,delta.reasoning_content);
								if(delta.content!=null&&!delta.content.isEmpty()) {
									readable.getReasoner().setEnded();
									readable.putContent(delta.content);
								}
							}
							if("content_filter".equals(scheme.choices.get(0).finish_reason)) {
								readable.getReasoner().setEnded();
								readable.putContent("【该回答已被审核截断】");
							}
						}
						if(scheme.usage!=null) {
							usage.set(scheme.usage);
							usageReported.set(true);
						}
						return true;
					});
		}).whenComplete((value,error) -> {
			if(error!=null)
				logger.severe("火山方舟流式请求失败：" + error);
			else if(!sawDone.get())
				logger.warning("火山方舟流式请求没有收到结束标记 [DONE]，按流结束处理");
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
}
