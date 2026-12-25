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
package com.khjxiaogu.aiwuxia.state.session;

import com.khjxiaogu.aiwuxia.utils.JsonConfig;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.AIChatService;
import com.khjxiaogu.aiwuxia.apps.AIApplication;
import com.khjxiaogu.aiwuxia.apps.ApplicationAttributes;
import com.khjxiaogu.aiwuxia.llm.AIOutput;
import com.khjxiaogu.aiwuxia.llm.AIRequest;
import com.khjxiaogu.aiwuxia.llm.AIRequest.ReasoningStrength;
import com.khjxiaogu.aiwuxia.llm.AIRequest.ThinkingSettings;
import com.khjxiaogu.aiwuxia.llm.ModelDiscounts;
import com.khjxiaogu.aiwuxia.llm.scheme.Choice.ToolCall;
import com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolApprovalManager;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolApprovalRequest;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallApprover;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallDisplay;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallEvent;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallManager;
import com.khjxiaogu.aiwuxia.state.ApplicationStage;
import com.khjxiaogu.aiwuxia.state.ISaveData;
import com.khjxiaogu.aiwuxia.state.Role;
import com.khjxiaogu.aiwuxia.state.history.HistoryItem;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContent;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContents;
import com.khjxiaogu.aiwuxia.state.history.message.MutableMessageContents;
import com.khjxiaogu.aiwuxia.state.history.message.PlainText;
import com.khjxiaogu.aiwuxia.state.history.message.ServerToolUseContent;
import com.khjxiaogu.aiwuxia.state.history.message.ToolCallContent;
import com.khjxiaogu.aiwuxia.state.history.message.ToolContent;
import com.khjxiaogu.aiwuxia.tools.NameTranslator;
import com.khjxiaogu.aiwuxia.utils.JsonBuilder;
import com.khjxiaogu.aiwuxia.utils.JsonBuilder.JsonArrayBuilder;
import com.khjxiaogu.aiwuxia.utils.JsonBuilder.JsonObjectBuilder;
import com.khjxiaogu.aiwuxia.voice.VoiceModel;
import com.khjxiaogu.aiwuxia.voice.VoiceModelHandler;
import com.khjxiaogu.webserver.web.lowlayer.WebsocketEvents;

import io.netty.channel.Channel;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.util.concurrent.UnorderedThreadPoolEventExecutor;

public class WebSocketAISession extends AISession implements WebsocketEvents,ChatIdentity {

	/**
	 * 消息内容的 JSON 序列化器，供带结构化内容（文本/图片等）的帧使用。
	 */
	protected static final Gson GSON = new GsonBuilder()
			.registerTypeAdapter(MessageContents.class, new MessageContents.Serilizer<>())
			.create();

	/** 单页历史记录条数 */
	private static final int HISTORY_PAGE_SIZE = 20;
	/** 单页历史记录条数上限，防止客户端一次请求过多 */
	private static final int HISTORY_PAGE_MAX = 100;
	/**
	 * 工具/任务运行期间重发状态快照的间隔（毫秒）。
	 * <p>
	 * 帧里只带“剩余秒数”或“已执行秒数”，前端在两次推送之间按本地时钟逐秒计数；
	 * 定时重发用来校正本地计数与真实进度之间的偏差。
	 * </p>
	 */
	private static final long TOOL_STATUS_REFRESH_MS = 5000L;
	/** 状态快照重发定时器：所有会话共用一条守护线程。 */
	private static final ScheduledExecutorService TOOL_STATUS_TICKER = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread thread = new Thread(r, "tool-status-ticker");
		thread.setDaemon(true);
		return thread;
	});

	/**
	 * 正文增量发送后的冷却时间（毫秒）。
	 * <p>
	 * 一次 {@code content} 帧发出后，这段时间内新到达的增量不再逐帧下发，而是积攒到冷却结束
	 * 再合并成一帧发出，避免逐 token 刷帧把前端渲染和网络顶满。
	 * </p>
	 */
	private static final long CONTENT_COOLDOWN_MS = 100L;

	/**
	 * 安静一段时间后第一次发送正文前的积攒时间（毫秒）。
	 * <p>
	 * 只等到 50ms 就把这批增量发出去，避免“只推了一个字、然后长时间不动”的观感；
	 * 与 {@link #CONTENT_COOLDOWN_MS} 配合形成“首次 50ms、之后每 100ms 一批”的节奏。
	 * </p>
	 */
	private static final long CONTENT_FIRST_FLUSH_MS = 50L;

	/** 正文增量合并定时器：所有会话共用一条守护线程。 */
	private static final ScheduledExecutorService CONTENT_FLUSH_TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread thread = new Thread(r, "ws-content-flush");
		thread.setDaemon(true);
		return thread;
	});

	ChannelGroup conn=new DefaultChannelGroup(new UnorderedThreadPoolEventExecutor(3));
	protected final AIChatService parent;
	private final String chatId;
	File fn;
	boolean isLocalAudioEnabled=false;

	AtomicBoolean lock=new AtomicBoolean();
	/**
	 * 是否已有排队等待执行的初始化提示请求。
	 * <p>
	 * 初始化提示排在会话命令队列上，前面的整轮生成/工具循环/语音合成可能要跑几分钟；
	 * 期间前端可能反复重连（心跳超时后自动重连），每次连接都会请求一次初始化。
	 * 用一个标志把同时到达的请求合并成一次执行：初始化帧是向整个连接组广播的，
	 * 后连接的标签页同样能收到，重复执行只会重复改写历史。
	 * </p>
	 */
	private final AtomicBoolean initialHintPending=new AtomicBoolean();
	/** 是否已有排队等待执行的场景刷新请求（合并规则同 {@link #initialHintPending}）。 */
	private final AtomicBoolean sceneRefreshPending=new AtomicBoolean();
	ApplicationAttributes attributes;
	/** 当前会话的状态快照重发任务；没有活动的工具/任务时为 null。 */
	private ScheduledFuture<?> toolStatusTicker;
	/**
	 * 在途的朗读合成任务数。
	 * <p>
	 * 本地 TTS 合成可能持续几十秒到几分钟。合成期间会话不能释放：完成时还要写回 audioId 并落盘，
	 * 而且期间刷新/断线重连会复用同一个会话对象，{@code audio} 帧才能补发到新连接。
	 * 计数归零且没有连接时，由 {@link #tryReleaseIfIdle()} 补一次释放，避免会话常驻。
	 * </p>
	 */
	private final AtomicInteger voiceTasks=new AtomicInteger();
	/**
	 * 保护 {@link #released} 与连接注册：延迟卸载判定与 {@link #onOpen} 增加连接必须互斥，
	 * 否则会出现「刚判定没有引用 → 新连接建立 → 会话已被关闭」的竞态。
	 */
	private final Object releaseLock=new Object();
	/** 是否已经被 {@link #claimRelease()} 认领卸载；标记后不再接受新连接。 */
	private boolean released;

	/**
	 * 已接受、尚未被回滚的用户消息 id（有界 LRU）。
	 * <p>
	 * 浏览器重连或超时后会带同一个 {@code msgId} 重放同一条消息，这里据此做幂等去重：
	 * 命中时只补发一次确认帧，不再重复生成。回填（生成失败/配额不足/撤回）时会把对应 id
	 * 移除，允许用户重试。该状态只存在于会话内存中，不参与历史记录。
	 * </p>
	 */
	private final Map<String,Boolean> acceptedMessageIds = Collections.synchronizedMap(
			new LinkedHashMap<String,Boolean>(16,0.75f,true) {
				private static final long serialVersionUID = 1L;
				@Override
				protected boolean removeEldestEntry(Map.Entry<String,Boolean> eldest) {
					return size()>256;
				}
			});
	/** 当前 WebSocket 帧所属连接：帧处理器（如 revert）据此把回填定向回发起方 */
	private final ThreadLocal<Channel> frameChannel = new ThreadLocal<>();
	/** 当前命令任务正在处理的发送上下文，供 {@link #refillChatBox(MessageContents)} 取用 */
	private final ThreadLocal<SendContext> currentSend = new ThreadLocal<>();
	/**
	 * 连接全部断开期间产生的回填请求，等下一次建立连接后补发。
	 * <p>
	 * 同一会话可能同时有多个标签页；目标标签页断开后，先重连的可能是另一个标签页。
	 * 因此这里不“取一次就删”，而是最多发给接下来的几个新连接（前端按 msgId/requestId 去重），
	 * 保证真正的发起方只要回来就能收到，同时用有效期兜底避免无限保留。
	 * </p>
	 */
	private String pendingRefillFrame;
	private long pendingRefillExpireAt;
	private int pendingRefillRemaining;

	/**
	 * 下行写出锁。
	 * <p>
	 * 正文增量会被短暂积攒后由定时任务合并写出；所有下行帧都在这把锁内写出，
	 * 保证积攒的 {@code content} 帧一定排在它之后产生的 {@code done}/{@code status} 等帧之前。
	 * </p>
	 */
	private final Object frameWriteLock = new Object();
	/** 尚未发出的正文增量：按消息 id 合并，并保留各 id 首次出现的顺序。 */
	private final Map<Integer,StringBuilder> pendingContent = new LinkedHashMap<>();
	/** 已排定的正文增量合并任务；同一时刻只有一个。 */
	private ScheduledFuture<?> contentFlushTask;
	/** 上一次真正写出正文增量的时间；0 表示还没有发过。 */
	private long lastContentFlushAt;

	/**
	 * 一次用户发送的上下文：消息标识、发起连接、客户端请求标识。
	 */
	private static final class SendContext {
		final String msgId;
		final Channel channel;
		final String requestId;
		SendContext(String msgId,Channel channel,String requestId){
			this.msgId=msgId;
			this.channel=channel;
			this.requestId=requestId;
		}
	}

	/**
	 * 工具调用许可管理器：同一会话的许可请求串行询问，等待方阻塞至用户答复或超时。
	 * <p>
	 * 许可请求必须经前端确认，因此只存在于有下行通道的 WebSocket 会话里：
	 * 通过 {@link #requestToolCallApproval(ToolApprovalRequest)} 下发确认帧，
	 * 通过 {@link #completeToolApproval(String, boolean)} 回填用户答复，
	 * 连接断开时由 {@link #cancelToolApprovals()} 一律按拒绝收敛。
	 * </p>
	 */
	protected final ToolApprovalManager toolApprovalManager = new ToolApprovalManager(this::requestToolCallApproval);

	public WebSocketAISession(AIChatService par,String uid,String chatid,AIApplication aiapp,ApplicationAttributes attr,File fn, ISaveData data) {
		super(uid, data,aiapp);
		this.fn = fn;
		this.parent=par;
		this.chatId=chatid;
		this.attributes=attr;
		// 父类构造期本类字段尚未初始化，因此在这里（字段就绪后）再把许可方写入工具调用管理器：
		// 权限监听器判为“询问”的工具调用会下发 toolApproval 帧，等待前端答复
		getToolCallManager().setApprover(getUserApprovalApprover());
	}


	/**
	 * 连接建立（含断开重连、多标签页）后的开场下发。
	 * <p>
	 * 本方法由 Netty 的 I/O 线程（EventLoop）调用：这里的代码必须快速返回，
	 * 只能做内存操作与异步写出，<b>不允许</b> {@code get()}/{@code join()} 等待业务任务。
	 * 原因是会话命令队列是串行的，队首可能正跑着整轮生成、工具循环或语音合成，
	 * 在这里等待会把整条 I/O 线程挂住——该线程负责的所有连接都无法读写、
	 * 心跳也回不出 pong；前端判定连接失效后立即重连，每次重连又会挂住一条新的 I/O 线程，
	 * 最终耗尽 worker 组，表现为服务器无法连接。
	 * </p>
	 * <p>
	 * 因此初始化提示与场景刷新都改为提交到会话命令队列（见 {@link #prepareInitialHint()}
	 * 与 {@link #requestSceneRefresh()}），其余开场帧立即下发，重连后界面不会空等。
	 * </p>
	 */
	@Override
	public void onOpen(Channel conn, FullHttpRequest handshake) {
		synchronized(releaseLock) {
			if(released) {
				// 会话已经被延迟卸载认领，不能再接受新连接：关闭它，让前端重连到一个新建的会话
				parent.getLogger().warning("AI " + chatId + " 已卸载，拒绝迟到的连接");
				conn.close();
				return;
			}
			this.conn.add(conn);
		}
		// 引用增加（重连）：清空待卸载计时器
		parent.cancelRelease(chatId);
		// 只提交、不等待：队列可能被本轮生成占着，等它结束会把 I/O 线程一起拖住
		prepareInitialHint();
		// 初始化提示改为异步后，这里读到的是会话落盘的阶段；只要历史里已有内容就一定要下发，
		// 避免存档里阶段尚未落成（例如初始化写完历史但还没落盘阶段）时把历史吞掉
		if(shouldSendBacklog()||!getHistory().isEmpty()) {
			requireMoreMessages();
		}
		// 生成中的思维链只存在于会话内存缓冲区，不随历史下发，连接（重连）时需要单独补发
		sendGeneratingReasoning();
		
		// prepareScene 会读取并改写应用状态（场景/立绘/选项），必须与会话命令任务串行执行；
		// 原来靠上面那次 get() 排空队列才天然串行，去掉等待后要显式排进队列
		requestSceneRefresh();
		// 朗读入口的展示只看应用本身是否包含朗读服务、配置里是否有该音色，不受语音服务在线状态影响；
		// isVoiceUsable 仍表示"现在能否真正合成"，供需要区分在线状态的逻辑使用。
		boolean voiceSupported=isVoiceSupported();
		boolean hasAudioService=isVoiceUsable();
		JsonObject openingStatus = JsonBuilder.object()
				.add("type", "status")
				.add("generating", isGenerating())
				.add("conversation_id", chatId)
				.add("price", this.getPrice())
				.add("tokens", this.getLastTurnTokens())
				.add("isVoiceEnabled",super.getExtraData().isAudioSession)
				.add("isVoiceSupported",voiceSupported)
				.add("isVoiceUsable",hasAudioService)
				.add("voiceModel",getVoiceModelHint(null))
				.add("models", buildModelList())
				.add("modelTree", buildModelTree())
				// model 只表示会话的显式选择（空串 = 跟随应用默认模型）；应用默认模型本身与
				// 它的显示名单独下发，前端据此把首行显示成“默认模型（xxx）”并正确回显选中项
				.add("model", AIRequest.modelIdentifier(super.getModelHint()))
				.add("defaultModel", AIRequest.modelIdentifier(getDefaultModelHint()))
				.add("defaultModelName", modelDisplayName(AIRequest.modelIdentifier(getDefaultModelHint())))
				.add("defaultModelDiscount", ModelDiscounts.label(getDefaultModelHint()))
				// 上行帧回执能力：前端看到 seqAck=true 才启用“停等 + 同 seq 重发”，
				// 看不到就退回旧行为（不等回执、靠 msgId/历史对账），避免新旧版本互锁。
				.add("seqAck", true)
				.add("seqAckTtl", FrameAckCache.TTL_MS).end();
		// 语音模型列表：普通应用按助手角色解析，世界演出（按说话人分音色）列出全部已配置音色
		openingStatus.add("voiceModels", buildVoiceModelList(voiceRoleName()));
		openingStatus.add("voiceSpeakers", buildVoiceSpeakerList());
		openingStatus.add("thinkingSettings", thinkingSettingsState());
		openingStatus.add("defaultThinking", defaultThinkingState(getModelHint()));
		openingStatus.add("toolCalls", buildToolCallSnapshot());
		appendStatusExtras(openingStatus);
		conn.writeAndFlush(new TextWebSocketFrame(openingStatus.toString()));
		// 重连后若还有排队/执行中的工具或任务，恢复 5 秒一次的状态刷新
		refreshToolStatusTicker();
		// 上次回填时连接已经断开：等这条新连接建立后再补发，避免失败的用户输入永久丢失
		flushPendingRefill(conn);
	}

	/**
	 * 把断线期间暂存的回填请求补发给刚建立的连接。
	 * <p>
	 * 不一次用掉：先重连的可能是另一个标签页，因此最多发给接下来的几个新连接，
	 * 由前端按 msgId/requestId 去重；超过有效期或次数后自动丢弃。
	 * </p>
	 *
	 * @param conn 新建立的连接
	 */
	protected void flushPendingRefill(Channel conn) {
		String frame;
		synchronized(this) {
			if(pendingRefillFrame==null)
				return;
			if(System.currentTimeMillis()>pendingRefillExpireAt||pendingRefillRemaining<=0) {
				pendingRefillFrame=null;
				return;
			}
			frame=pendingRefillFrame;
			// 多标签页场景：先重连的可能是别的标签页，留给接下来几个连接，前端会按 id 去重
			pendingRefillRemaining--;
			if(pendingRefillRemaining<=0)
				pendingRefillFrame=null;
		}
		if(frame!=null&&conn!=null)
			conn.writeAndFlush(new TextWebSocketFrame(frame));
	}

	/**
	 * 当前应用是否包含朗读服务，且配置中存在对应音色。
	 * <p>
	 * 只看应用能力与音色配置，不检查语音服务是否在线；前端据此决定是否展示朗读入口。
	 * </p>
	 *
	 * @return 应当展示朗读入口时返回 true
	 */
	protected boolean isVoiceSupported() {
		return getAiapp().supportsVoice()
				&&(getAiapp().usesPerSpeakerVoice()
						||VoiceModelHandler.hasConfiguredAudio(getRoleName(Role.ASSISTANT)));
	}

	/**
	 * 语音服务当前是否可以真正合成（应用支持、音色已配置且服务在线）。
	 *
	 * @return 可以立即合成语音时返回 true
	 */
	protected boolean isVoiceUsable() {
		return isVoiceSupported()
				&&VoiceModelHandler.hasSupportedAudio(getRoleName(Role.ASSISTANT));
	}

	/**
	 * 构造“语音模型”相关的公共帧字段。
	 * <p>
	 * 普通对话应用返回一个全局可选的模型列表；世界演出（{@link AIApplication#usesPerSpeakerVoice()}）
	 * 另外返回 {@code voiceSpeakers}，每项是该人名的模型列表与当前选择，供前端逐行切换。
	 * 这些字段同时出现在打开会话的 {@code status} 帧与切换模型后的 {@code voice} 帧里。
	 * </p>
	 *
	 * @param frame 目标帧；为 null 时不做任何事
	 */
	protected void appendVoiceModelFields(JsonObject frame) {
		if (frame == null) {
			return;
		}
		frame.addProperty("voiceModel", getVoiceModelHint(null));
		frame.add("voiceModels", buildVoiceModelList(voiceRoleName()));
		frame.add("voiceSpeakers", buildVoiceSpeakerList());
	}

	/**
	 * 解析“按人名查模型”时使用的人名。
	 * <p>
	 * 普通应用用助手角色名；按说话人分音色的应用返回 null，表示“任意已配置音色的后端”都可以用。
	 * </p>
	 *
	 * @return 助手角色名，或 null
	 */
	protected String voiceRoleName() {
		return getAiapp().usesPerSpeakerVoice() ? null : getRoleName(Role.ASSISTANT);
	}

	/**
	 * 构造某个（或全部）说话人支持的语音模型列表。
	 *
	 * @param roleName 说话人名称，null 表示按说话人分音色
	 * @return JSON 数组，每项 {@code {id,name,configured,available,default}}
	 */
	protected JsonArray buildVoiceModelList(String roleName) {
		JsonArray array = new JsonArray();
		for (VoiceModelHandler.ModelInfo info : VoiceModelHandler.listModels(roleName)) {
			array.add(info.toJson());
		}
		return array;
	}

	/**
	 * 构造世界演出等按说话人分音色的应用的“人名 → 语音模型”列表。
	 *
	 * @return JSON 数组，每项 {@code {name,model,models[]}}；非分音色应用返回空数组
	 */
	protected JsonArray buildVoiceSpeakerList() {
		JsonArray speakers = new JsonArray();
		if (!getAiapp().usesPerSpeakerVoice()) {
			return speakers;
		}
		// 优先使用应用按当前会话给出的真实人名（世界演出只列当前世界角色）；
		// 应用没有提供时（null）才沿用语音后端配置里的全部人名。
		List<String> names = getAiapp().listVoiceSpeakers(this);
		if (names == null) {
			names = VoiceModelHandler.listSpeakers();
		}
		Set<String> seen = new LinkedHashSet<>();
		for (String rawName : names) {
			String name = rawName == null ? "" : rawName.trim();
			if (name.isEmpty() || !seen.add(name)) {
				continue;
			}
			JsonArray models = buildVoiceModelList(name);
			// 该角色在所有语音后端都没有音色：没有可选项，不展示空下拉
			if (models.size() == 0) {
				continue;
			}
			JsonObject item = new JsonObject();
			item.addProperty("name", name);
			// 只回发该人单独的选择（空串=自动沿用默认模型），避免把回退结果当成显式选择
			item.addProperty("model", getSpeakerVoiceModelHint(name));
			item.add("models", models);
			speakers.add(item);
		}
		return speakers;
	}

	/**
	 * 把当前语音模型状态（默认模型 + 可选列表 + 分说话人选择）回发前端。
	 */
	protected void sendVoiceState() {
		JsonObject frame = new JsonObject();
		frame.addProperty("type", "voice");
		frame.addProperty("isVoiceEnabled", getExtraData().isAudioSession);
		appendVoiceModelFields(frame);
		sendFrame(frame.toString());
	}

	/**
	 * 切换语音模型（上行帧 {@code setVoiceModel{voiceModel,speaker?}} 的落地方法）。
	 * <p>
	 * {@code speaker} 为空时设置会话默认模型；否则只作用于该说话人（世界演出按人切换）。
	 * 空模型标识表示“自动”。未知模型、或模型不支持该音色时不生效，回发当前状态并提示原因。
	 * </p>
	 *
	 * @param speaker 说话人（角色）名称，可为 null
	 * @param model   模型标识，null/空表示自动
	 */
	public void setVoiceModel(String speaker, String model) {
		final String role = speaker == null || speaker.trim().isEmpty() ? null : speaker.trim();
		final String requested = model == null ? "" : model.trim();
		// 按人切换时，该人名必须是当前会话真实存在的角色（世界演出会把其它世界的名字过滤掉）
		if (role != null) {
			List<String> speakers = getAiapp().listVoiceSpeakers(this);
			if (speakers != null && !speakers.contains(role)) {
				sendNotice("当前世界没有这个角色：" + role);
				sendVoiceState();
				return;
			}
		}
		if (!requested.isEmpty()) {
			VoiceModel candidate = VoiceModelHandler.findModel(requested);
			if (candidate == null) {
				sendNotice("未知的语音模型：" + requested);
				sendVoiceState();
				return;
			}
			String lookup = role == null ? voiceRoleName() : role;
			boolean supported = false;
			for (VoiceModelHandler.ModelInfo info : VoiceModelHandler.listModels(lookup)) {
				if (info.id.equalsIgnoreCase(requested)) {
					supported = true;
					break;
				}
			}
			if (!supported) {
				sendNotice("模型「" + candidate.getDisplayName() + "」不支持该音色"
						+ (role == null ? "" : "：" + role));
				sendVoiceState();
				return;
			}
		}
		// 与语音开关一致：先落状态并回发，再保存，保证前端立即看到最终选择
		setVoiceModelHint(role, requested);
		sendVoiceState();
		flush();
	}

	/**
	 * 构建当前应用可用模型的平铺列表，供不支持目录树的旧前端使用。
	 *
	 * @return 每项包含模型标识 key 与翻译后显示名 name 的 JSON 数组
	 */
	protected JsonArray buildModelList() {
		JsonArray models=new JsonArray();
		for(String s:selectableModelIds()) {
			JsonObject item=new JsonObject();
			item.addProperty("key", s);
			item.addProperty("name", modelDisplayName(s));
			// 配置了折扣的模型带上小标签文案（例如“7折”），前端在模型选择器里直接展示
			String discountLabel=ModelDiscounts.label(s);
			if(!discountLabel.isEmpty())
				item.addProperty("discountLabel", discountLabel);
			models.add(item);
		}
		return models;
	}

	private Set<String> selectableModelIds() {
		Set<String> models = new LinkedHashSet<>();
		for (String hint : attributes.models) {
			String id = AIRequest.modelIdentifier(hint);
			if (!id.isEmpty()) {
				models.add(id);
			}
		}
		return models;
	}

	/**
	 * 应用级默认模型标识：会话没有显式选择模型时实际使用的模型。
	 *
	 * @return 模型标识；应用没有配置模型时返回空串
	 */
	protected String getDefaultModelHint() {
		return attributes==null?"":attributes.getDefaultModelHint();
	}

	/**
	 * 把模型标识翻译成前端显示名。
	 * <p>与模型目录使用同一套 {@code modelTranslations} 规则；没有翻译时回退原始标识，
	 * 保证“默认模型（xxx）”不会出现空名字。</p>
	 *
	 * @param hint 模型标识，可为 null 或空
	 * @return 显示名；空标识返回空串
	 */
	protected String modelDisplayName(String hint) {
		if(hint==null||hint.isEmpty())
			return "";
		if(parent==null)
			return hint;
		NameTranslator helper=parent.modelTranslations.get(hint.split("/")[0]);
		return helper==null?hint:helper.translate(hint);
	}

	/**
	 * 构建当前应用可用模型的目录树。
	 * <p>
	 * 模型标识按 "/" 切分成分层节点，公共前缀合并为同一个目录节点。
	 * 未列入应用模型列表的中间层仅用于展开和折叠。
	 * 节点默认全部展开，折叠状态由前端各自维护，这里只输出结构与翻译后的显示名。
	 * </p>
	 *
	 * @return 树形结构的 JSON 数组，每项包含 key（完整路径）、name（显示名）与 children（子节点）
	 */
	protected JsonArray buildModelTree() {
		return buildModelTree(selectableModelIds());
	}

	/** 根据调用方提供的可选模型标识构建目录树。 */
	protected JsonArray buildModelTree(Set<String> models) {
		JsonArray tree=new JsonArray();
		// 以完整路径为键，保证不同模型共用的前缀只生成一个节点
		Map<String,JsonObject> known=new LinkedHashMap<>();
		for(String model:models) {
			NameTranslator helper=parent.modelTranslations.get(model.split("/")[0]);
			JsonArray siblings=tree;
			StringBuilder path=new StringBuilder();
			for(String segment:model.split("/")) {
				if(segment.isEmpty())
					continue;
				if(path.length()>0)
					path.append('/');
				path.append(segment);
				String current=path.toString();
				JsonObject node=known.get(current);
				if(node==null) {
					String translate=helper==null?segment:helper.translate(segment);
					node=new JsonObject();
					node.addProperty("key", current);
					node.addProperty("selectable", models.contains(current));
					// 无翻译（例如服务商本身的译名为空）时回退为原始片段，避免出现无名节点
					node.addProperty("name", translate==null||translate.isEmpty()?segment:translate);
					// 该路径本身是配置了折扣的模型时带上折扣标签（例如“7折”）
					String discountLabel=ModelDiscounts.label(current);
					if(!discountLabel.isEmpty())
						node.addProperty("discountLabel", discountLabel);
					node.add("children", new JsonArray());
					known.put(current, node);
					siblings.add(node);
				}
				siblings=node.getAsJsonArray("children");
			}
		}
		return tree;
	}

	/**
	 * 获取当前会话实际使用的模型标识（供构造 AI 请求使用）。
	 * <p>
	 * 会话未显式指定模型（{@code modelHint} 为空）时回退到应用配置的默认模型，
	 * 因此调用方无需再判断空值；前端要展示“跟随默认”时请用 status 帧里的
	 * {@code defaultModel}/{@code model}（前者是应用默认模型，后者是会话显式选择）。
	 * </p>
	 *
	 * @return 模型标识，应用也没有默认模型时返回空字符串
	 */
	@Override
	public String getModelHint() {
		String hint=super.getModelHint();
		if(!hint.isEmpty())
			return hint;
		return getDefaultModelHint();
	}

	/**
	 * 切换当前会话使用的模型，并把最终生效的模型回发给前端。
	 * <p>
	 * 空字符串表示使用默认模型；其余只接受本应用声明过的模型标识（即目录树中任意节点的路径）。
	 * 非法标识不会生效，此时回发当前生效的模型，避免前后端状态不一致。
	 * </p>
	 *
	 * @param model 模型标识（按 "/" 分层的完整路径）
	 */
	public void setModel(String model) {
		String requested = ApplicationAttributes.modelHintForChoice(attributes.models, model == null ? "" : model,
				getDefaultModelHint());
		if (requested == null) {
			sendModelHint(super.getModelHint());
			return;
		}
		getCommandExec().submit(()->{
			getExtraData().modelHint=requested;
			flush();
		});
		sendModelHint(requested);
	}

	protected JsonObject defaultThinkingState(String modelHint) {
		ThinkingSettings thinking = getAiapp().getDefaultThinking(this, modelHint);
		return JsonBuilder.object().add("enabled", thinking.enabled).add("strength", thinking.strength.name()).end();
	}

	private JsonElement thinkingSettingsState() {
		ThinkingSettings thinking = getExtraData().thinkingSettings;
		if (thinking == null || thinking.strength == null) {
			return JsonNull.INSTANCE;
		}
		return JsonBuilder.object().add("override", thinking.override).add("enabled", thinking.enabled)
				.add("strength", thinking.strength.name()).end();
	}

	private void sendThinkingSettings() {
		JsonObject frame = JsonBuilder.object().add("type", "thinkingSettings").end();
		frame.add("thinkingSettings", thinkingSettingsState());
		sendFrame(frame.toString());
	}

	private void setThinkingSettings(JsonElement value) {
		final ThinkingSettings settings;
		try {
			if (value != null && value.isJsonObject()) {
				JsonObject object = value.getAsJsonObject();
				JsonElement override = object.get("override");
				JsonElement enabled = object.get("enabled");
				JsonElement strength = object.get("strength");
				if (override == null || !override.isJsonPrimitive() || !override.getAsJsonPrimitive().isBoolean()
						|| enabled == null || !enabled.isJsonPrimitive() || !enabled.getAsJsonPrimitive().isBoolean()
						|| strength == null || !strength.isJsonPrimitive() || !strength.getAsJsonPrimitive().isString()) {
					throw new IllegalArgumentException();
				}
				settings = new ThinkingSettings(override.getAsBoolean(), enabled.getAsBoolean(),
						ReasoningStrength.valueOf(strength.getAsString()));
			} else {
				throw new IllegalArgumentException();
			}
		} catch (IllegalArgumentException ex) {
			sendNotice("无效的思考设置");
			sendThinkingSettings();
			return;
		}
		getCommandExec().submit(() -> {
			getExtraData().thinkingSettings = settings;
			flush();
			sendThinkingSettings();
		});
	}

	/**
	 * 把会话当前的模型选择回发给前端。
	 * <p>
	 * {@code model} 为会话的显式模型选择，{@code defaultThinking} 为该模型跟随应用时的思考设置。
	 * </p>
	 *
	 * @param model 会话保存的模型标识，空串表示跟随应用默认
	 */
	protected void sendModelHint(String model) {
		JsonObject frame = JsonBuilder.object().add("type", "model").add("model", AIRequest.modelIdentifier(model)).end();
		frame.add("defaultThinking", defaultThinkingState(model.isEmpty() ? getDefaultModelHint() : model));
		sendFrame(frame.toString());
	}
	
	/**
	 * 请求执行初始化提示，<b>不等待</b>其完成。
	 * <p>
	 * 本方法由连接建立回调（Netty I/O 线程）调用。初始化提示要排在会话命令队列上，
	 * 而队列是串行的：队首可能是整轮生成、工具循环或语音合成（最长可达数十分钟）。
	 * 早期实现用 {@code provideInitialHint().get()} 在这里同步等待，会把整条 I/O 线程挂起，
	 * 线程转储中大量 {@code nioEventLoopGroup-*} 卡在 {@code FutureTask.get()} 即由此产生；
	 * I/O 线程挂住后该线程上的所有连接都收不到数据（包括心跳 pong），前端超时重连又挂住新的
	 * I/O 线程，很快耗尽 worker 组，服务器就完全无法连接了。
	 * </p>
	 * <p>
	 * 现在只提交任务：初始化帧由会话向整个连接组广播，等待期间新连上的标签页同样能收到；
	 * 同时只保留一个待执行请求，重连风暴不会把同一个初始化反复排进队列。
	 * </p>
	 */
	protected void prepareInitialHint() {
		if(!initialHintPending.compareAndSet(false, true))
			return;
		try {
			getCommandExec().submit(()->{
				initialHintPending.set(false);
				try {
					// 已经处在会话命令任务上，与 AISession#provideInitialHint 的提交内容等价，
					// 这里多一层捕获：初始化失败只记录，不能让排队中的后续任务一起失败
					getAiapp().provideInitial(this);
				} catch (Throwable t) {
					parent.getLogger().printStackTrace(t);
				}
			});
		} catch (Throwable t) {
			// 会话已释放（命令队列拒绝提交）：记录后放弃，不能让连接建立流程抛异常
			initialHintPending.set(false);
			parent.getLogger().printStackTrace(t);
		}
	}

	/**
	 * 请求刷新场景展示，<b>不等待</b>其完成。
	 * <p>
	 * {@code prepareScene} 会读取并改写应用状态（场景/立绘/选项），必须与会话命令任务串行执行：
	 * 连接建立时队列里可能还排着 {@code onload} 与初始化提示，直接在 I/O 线程上调用会与它们
	 * 并发修改同一份状态。同一会话同时只保留一个待执行请求。
	 * </p>
	 */
	protected void requestSceneRefresh() {
		if(!sceneRefreshPending.compareAndSet(false, true))
			return;
		try {
			getCommandExec().submit(()->{
				try {
					getAiapp().prepareScene(this);
				} catch (Throwable t) {
					parent.getLogger().printStackTrace(t);
				} finally {
					sceneRefreshPending.set(false);
				}
			});
		} catch (Throwable t) {
			// 会话已释放：记录后放弃
			sceneRefreshPending.set(false);
			parent.getLogger().printStackTrace(t);
		}
	}
	
	/**
	 * 把一次历史写入排到会话命令任务上执行，并在写入完成后落盘。
	 * <p>
	 * 历史条目只能在会话命令任务里修改：生成同样跑在命令任务里，若在 WebSocket/HTTP 线程里
	 * 直接写历史（例如生成过程中上传图片、发送消息），新条目会插到正在流式输出的助手条目之后，
	 * 随后的思考内容、助手消息、状态快照都会挂到错误的条目上；请求构建遍历历史时也可能与写入并发，
	 * 落盘时的序列化更会读到写了一半的状态。
	 * </p>
	 * <p>
	 * 命令任务在线程池上执行，但同一会话的任务串行、按提交顺序执行（{@link AISession} 的会话级串行闸门），
	 * 因此与正在进行的生成天然串行：生成期间提交的写入会排到这一轮之后执行。
	 * </p>
	 *
	 * @param write         历史写入动作
	 * @param failureNotice 写入失败时给用户的提示，可为 null（不提示）
	 */
	protected void submitHistoryWrite(Runnable write, String failureNotice) {
		getCommandExec().submit(() -> {
			try {
				write.run();
				flush();
			} catch (Throwable t) {
				// 任务在命令线程上异步执行，异常不会传回调用方，这里显式记录并提示
				parent.getLogger().printStackTrace(t);
				if (failureNotice != null)
					sendNotice(failureNotice);
			}
		});
	}

	/**
	 * 连接建立（含断开重连）后补发正在生成、尚未提交进历史的思维链。
	 * <p>
	 * 本轮回复在提交之前只保存在 {@link AISession#getCurrentWrite()} 返回的可写入上下文里
	 * （它已经分配标识符，但不进入历史、不落盘），不会随历史分页下发；
	 * 需要展示思考过程的前端可重写本方法，按自己的帧格式补发一次，
	 * 否则重连后只能看到重连之后新产生的思考内容。
	 * </p>
	 * <p>
	 * 本方法由 WebSocket 线程在连接建立时调用，可能与生成线程并发，实现时按只读方式取用条目。
	 * </p>
	 */
	protected void sendGeneratingReasoning() {
		// 默认前端不展示思考过程，无需补发
	}

	/**
	 * 连接建立时是否需要下发历史记录，子类可重写。
	 *
	 * @return 需要下发返回 true
	 */
	protected boolean shouldSendBacklog() {
		return super.getStage()!=ApplicationStage.INITIALIZE;
	}
	
	public void requireMoreMessages() {
		requireMoreMessages(-1, HISTORY_PAGE_SIZE);
	}
	/**
	 * 分页下发历史记录，连接建立时的初始加载与客户端向上滚动加载共用。
	 * <p>
	 * 历史条目按标识符升序排列，本方法从最新往最旧遍历，取 {@code beforeId} 之前的
	 * {@code limit} 条记录发送给客户端，并告知是否还有更早的记录。
	 * 客户端向上滚动时携带当前最旧记录的标识符作为 {@code beforeId} 即可继续加载。
	 * </p>
	 *
	 * @param beforeId 只返回标识符严格小于该值的历史条目；小于等于0表示从最新记录开始（初始加载）
	 * @param limit    本页最多返回的条目数
	 */
	public synchronized void requireMoreMessages(int beforeId, int limit) {
		if (limit <= 0) {
			limit = HISTORY_PAGE_SIZE;
		} else if (limit > HISTORY_PAGE_MAX) {
			limit = HISTORY_PAGE_MAX;
		}
		List<HistoryItem> his = new ArrayList<>();
		boolean hasMore = false;
		for (Iterator<HistoryItem> it = getHistory().reverseIterator(); it.hasNext();) {
			HistoryItem hisitem=it.next();
			if (beforeId > 0 && hisitem.getIdentifier() >= beforeId) continue;
			if (his.size() >= limit) {
				// 已经取满一页且还有更旧的记录
				hasMore = true;
				break;
			}
			his.add(0, hisitem);
		}
		// beforeId > 0 说明这是向上滚动加载的历史页，客户端需要插入到列表最前面
		postMessages(his, beforeId > 0, hasMore);
	}
	/**
	 * 从客户端请求中解析分页参数（{@code before_id}/{@code limit}）并下发历史记录，
	 * 未携带参数时下发最新一页。
	 *
	 * @param jo 客户端请求
	 */
	public void requireMoreMessages(JsonObject jo) {
		int beforeId = -1;
		if (jo.has("before_id") && !jo.get("before_id").isJsonNull()) {
			beforeId = jo.get("before_id").getAsInt();
		}
		int limit = HISTORY_PAGE_SIZE;
		if (jo.has("limit") && !jo.get("limit").isJsonNull()) {
			limit = jo.get("limit").getAsInt();
		}
		requireMoreMessages(beforeId, limit);
	}
	@Override
	public void onClose(Channel conn) {
		this.conn.remove(conn);
		if(this.conn.isEmpty()) {
			// 已无连接可答复许可请求，立即按拒绝收敛，避免生成线程等到超时
			cancelToolApprovals();
			if(!isGenerating()&&canReleaseWhenIdle()) {
				parent.markRelease(this);
			}
		}
		// 没有连接时无处推送，停掉定时状态刷新
		refreshToolStatusTicker();
	}
	/**
	 * 上行帧处理器表，键为帧的 {@code type}。
	 * <p>
	 * 上行协议与下行一致：客户端发来的每一帧都带 {@code type}，
	 * 通用指令（语音开关、撤回、重说、模型切换等）在这里按 type 分发；
	 * {@code message} 与 {@code requestBackLog} 因为需要先做会话级处理，
	 * 由 {@link #onMessage(Channel, String)} 直接处理，不放进本表。
	 * </p>
	 */
	public static Map<String,BiConsumer<JsonObject,WebSocketAISession>> frameHandlers=new HashMap<>();
	static{
		frameHandlers.put("setVoiceEnabled", (jo,state)->{
			state.getExtraData().isAudioSession=jo.get("voiceEnabled").getAsBoolean();
			state.sendFrame(JsonBuilder.object().add("type", "voice").add("isVoiceEnabled",state.getExtraData().isAudioSession).end().toString());
			state.flush();
		});
		frameHandlers.put("setVoiceModel", (jo,state)->{
			// 上行帧：setVoiceModel{voiceModel,speaker?}
			//   voiceModel 模型标识（"mimo" / "volcano" / "gptsovits"，空串表示自动）
			//   speaker    说话人（人名）；省略表示设置会话默认模型，世界演出按人切换时必填
			state.setVoiceModel(JsonConfig.getNonBlankString(jo, "speaker"),
					JsonConfig.getNonBlankString(jo, "voiceModel"));
		});
		frameHandlers.put("revert", (jo,state)->state.requestRevert(JsonConfig.getNonBlankString(jo,"requestId")));
		frameHandlers.put("regen", (jo,state)->state.requestRegen(JsonConfig.getNonBlankString(jo,"requestId")));
		frameHandlers.put("stop", (jo,state)->{
			// 用户主动停止生成：中断当前输出。正文流会立即结束，已经生成的内容照常写入历史；
			// 模型已下发的工具调用会以“用户已停止生成。”的结果补进历史。
			AIOutput output=state.getCurrentOutput();
			if(output!=null) {
				output.interrupt();
			}else {
				// 本轮其实已经结束（停止请求来晚了）：回发真实生成状态，让前端退出“停止中”的等待态
				state.sendGenerationStatus();
				state.sendNotice("操作太快啦，请稍后再试");
			}
		});
		frameHandlers.put("prompt", (jo,state)->{
			state.getCommandExec().submit(()->{
				state.handleUserInput(jo.get("input").getAsString(), jo.get("content").getAsString());
				state.flush();
			});
		});
		frameHandlers.put("toolApproval", (jo,state)->{
			// 直接在 WebSocket 线程回填答复：生成线程正阻塞等待，绝不能提交到 commandExec
			if(!jo.has("id"))
				return;
			String id=jo.get("id").getAsString();
			boolean approved=jo.has("approved")&&jo.get("approved").getAsBoolean();
			// 前端拒绝时可附带原因，该原因会作为工具结果回传给模型
			String denyReason=JsonConfig.getNonBlankString(jo,"reason");
			boolean accepted=state.completeToolApproval(id, approved, denyReason);
			state.sendFrame(JsonBuilder.object()
					.add("type", "toolApprovalResult")
					.add("id", id)
					.add("approved", approved)
					.add("reason", denyReason)
					.add("accepted", accepted)
					.end().toString());
		});
		frameHandlers.put("model", (jo,state)->{
			state.setModel(jo.has("model")&&!jo.get("model").isJsonNull()?jo.get("model").getAsString():"");
		});
		frameHandlers.put("thinkingSettings", (jo, state) -> state.setThinkingSettings(jo.get("thinkingSettings")));
		frameHandlers.put("genVoice", (jo,state)->{
			// 上行帧：genVoice{id?,regenerate?}
			//   id        目标历史条目标识符；省略或 <=0 表示最新一条（兼容旧前端）
			//   regenerate 该条已有音频时是否重新合成
			final int messageId=JsonConfig.getInt(jo, "id", -1);
			final boolean regenerate=JsonConfig.getBool(jo, "regenerate", false);
			state.getCommandExec().submit(()->state.requestVoice(messageId, regenerate));
		});
	}
	/**
	 * 请求撤回最后一轮对话。
	 * <p>
	 * 实际动作在会话命令线程中执行，避免与正在进行的生成并发；
	 * 对话前端（{@code operation:"revert"}）与绘画前端（{@code type:"revert"}）共用本方法。
	 * </p>
	 * <p>
	 * 最后一条是尚未生成的用户输入时（绘画前端已发出、但还没有点“生成”的消息），
	 * 直接把它撤回并回填到输入框：这类输入不属于任何一轮对话，
	 * 也不受对话轮次计数限制（{@code AIApplication#doRevert} 在还没有完成任何一轮时会拒绝撤回）。
	 * </p>
	 */
	public void requestRevert() {
		requestRevert(null);
	}

	/**
	 * 请求撤回，并把回填定向回发起请求的标签页。
	 *
	 * @param requestId 客户端请求标识，会原样回显在回填帧里
	 */
	public void requestRevert(String requestId) {
		requestRevert(requestId,frameChannel.get());
	}

	/**
	 * 请求撤回，回调填只发给指定的连接。
	 *
	 * @param requestId 客户端请求标识
	 * @param target    发起请求的连接
	 */
	public void requestRevert(String requestId,Channel target) {
		getCommandExec().submit(()->{
			SendContext previous=currentSend.get();
			currentSend.set(new SendContext(null,target,requestId));
			try {
				if(!revertPendingUserInput()) {
					getAiapp().doRevert(this);
				}
			}finally {
				currentSend.set(previous);
			}
		});
	}

	/**
	 * 判断历史中最后一条是否为“待生成”的用户输入。
	 * <p>
	 * 绘画前端的用户消息在 {@code message} 帧到达时即写入历史并等待生成，
	 * 此时最后一条是用户消息而不是助手回复；已经完成的每一轮对话都以助手回复收尾。
	 * </p>
	 *
	 * @return 存在待生成的用户输入时返回 true
	 */
	protected boolean hasPendingUserInput() {
		HistoryItem last=getLast();
		return last!=null&&last.getRole()==Role.USER;
	}

	/**
	 * 撤回尚未生成的用户输入：把它从历史中移除，并回填到前端输入框。
	 * <p>
	 * 该类输入在录入时就已持久化，因此撤回后必须落盘，避免服务重启后又被读回来。
	 * </p>
	 *
	 * @return 是否撤回了一条待生成的用户输入
	 */
	protected boolean revertPendingUserInput() {
		if(!hasPendingUserInput())
			return false;
		HistoryItem removed=deleteLast();
		refillChatBox(removed.getContextContent());
		flush();
		return true;
	}

	/**
	 * 请求重新生成最后一条回复。
	 * <p>
	 * 与 {@link #requestRevert()} 相同，实际动作提交到会话命令线程串行执行。
	 * </p>
	 */
	public void requestRegen() {
		requestRegen(null);
	}

	/**
	 * 请求重新生成，并把失败回填定向回发起请求的标签页。
	 *
	 * @param requestId 客户端请求标识，会原样回显在回填帧里
	 */
	public void requestRegen(String requestId) {
		requestRegen(requestId,frameChannel.get());
	}

	/**
	 * 请求重新生成最后一条回复。
	 *
	 * @param requestId 客户端请求标识
	 * @param target    发起请求的连接
	 */
	public void requestRegen(String requestId,Channel target) {
		getCommandExec().submit(()->{
			SendContext previous=currentSend.get();
			currentSend.set(new SendContext(null,target,requestId));
			try {
				getAiapp().doRegen(this);
			}finally {
				currentSend.set(previous);
			}
		});
	}

	public boolean onModifyAttempt() {
		if(isGenerating)return false;
		return lock.compareAndSet(false, true);
	}
	public void onModifyComplete() {
		lock.set(false);
	}
	@Override
	public void onMessage(Channel conn, String message) {
		JsonObject jo=JsonParser.parseString(message).getAsJsonObject();
		// 心跳：ping -> pong，不参与其他消息处理（也不进入回执缓存）
		if(Heartbeat.replyPongIfPing(conn, jo))
			return;
		// 上行协议与下行一致：所有帧都带 type
		if(!jo.has("type")||jo.get("type").isJsonNull())
			return;
		String frameType=jo.get("type").getAsString();
		// 应用层可靠重传：带 seq 的帧先做会话级去重。
		// 命中说明是重发，只补一次回执、绝不重复执行；未命中则先回执（“已接收”）
		// 再分发，这样客户端停等队列能立刻推进，长任务（生成/合成）不会卡住后续帧。
		String seq=JsonConfig.getNonBlankString(jo, "seq");
		if(seq!=null) {
			boolean first=parent.getFrameAcks().begin(chatId, seq, frameType);
			acknowledgeFrame(conn, seq, !first);
			if(!first)
				return;
		}
		// 记录本帧所属连接：帧处理器里的回填（如 revert）据此只发回发起标签页
		frameChannel.set(conn);
		try {
			dispatchFrame(conn, jo, frameType);
		} finally {
			frameChannel.remove();
		}
	}

	/**
	 * 分发一条已通过心跳/去重检查的上行帧。
	 * <p>
	 * 子类（例如 {@link PainterSession}）应覆盖本方法而不是 {@link #onMessage(Channel, String)}：
	 * 心跳、{@code seq} 回执、回执缓存都在父类入口处理，覆盖入口会让子类帧绕过回执。
	 * </p>
	 *
	 * @param conn      发起连接
	 * @param jo        已解析的帧
	 * @param frameType 帧类型
	 */
	protected void dispatchFrame(Channel conn, JsonObject jo, String frameType) {
		if("message".equals(frameType)) {
			handleUserSpeech(conn, jo);
			return;
		}
		if("requestBackLog".equals(frameType)) {
			requireMoreMessages(jo);
			return;
		}
		BiConsumer<JsonObject, WebSocketAISession> handler=frameHandlers.get(frameType);
		if(handler!=null)
			handler.accept(jo, this);
		else if(getAiapp()!=null)
			getAiapp().onAppFrame(this, jo);
	}

	/**
	 * 判断一条用户消息是否已经被本会话接受且尚未回滚。
	 *
	 * @param msgId 客户端消息标识
	 * @return 已接受时返回 true
	 */
	protected boolean isAcceptedMessage(String msgId) {
		return msgId!=null&&acceptedMessageIds.containsKey(msgId);
	}

	/**
	 * 记住一条已接受的用户消息，用于重连/重试时幂等去重。
	 *
	 * @param msgId 客户端消息标识
	 */
	protected void markAcceptedMessage(String msgId) {
		if(msgId!=null)
			acceptedMessageIds.put(msgId,Boolean.TRUE);
	}

	/**
	 * 回滚一条消息的“已接受”标记：回填之后允许客户端用同一个 msgId 重试。
	 *
	 * @param msgId 客户端消息标识
	 */
	protected void unmarkAcceptedMessage(String msgId) {
		if(msgId!=null)
			acceptedMessageIds.remove(msgId);
	}

	/**
	 * 向指定的发起连接回送发送结果帧。
	 * <p>
	 * 只回给发起连接，不回广播：每条连接（每个标签页）各自维护自己的草稿和发送事务。
	 * </p>
	 *
	 * @param channel 发起连接
	 * @param msgId   客户端消息标识
	 * @param ok      是否已接受
	 * @param reason  拒收原因，可为 null
	 */
	protected void acknowledgeMessage(Channel channel,String msgId,boolean ok,String reason) {
		if(channel==null||msgId==null||msgId.isEmpty()||!channel.isActive())
			return;
		channel.writeAndFlush(new TextWebSocketFrame(JsonBuilder.object()
				.add("type", "sendResult")
				.add("msgId", msgId)
				.add("ok", ok)
				.add("reason", reason==null?"":reason)
				.end().toString()));
	}

	/**
	 * 回送上行帧回执（应用层可靠重传的确认帧）。
	 * <p>
	 * 语义是“服务端已接收并接管”，不代表业务执行成功：业务失败仍由原有帧
	 * （{@code sendResult} / {@code sendbox} / {@code notice} / {@code voicePending}）表达。
	 * 正因为它只表示接收，生成长任务不会推迟回执，客户端的停等队列也不会卡死后续的
	 * {@code stop} 等控制帧。
	 * </p>
	 * <p>
	 * 与 {@link #acknowledgeMessage(Channel, String, boolean, String)} 一样只回给发起连接
	 * （多标签页各自维护自己的队列），不走 {@link #sendFrame(String)} 的广播路径。
	 * </p>
	 *
	 * @param channel 发起连接
	 * @param seq     客户端帧标识
	 * @param cached  是否是重发命中去重缓存后补发的回执
	 */
	protected void acknowledgeFrame(Channel channel,String seq,boolean cached) {
		if(channel==null||seq==null||seq.isEmpty()||!channel.isActive())
			return;
		JsonBuilder.JsonObjectBuilder<JsonObject> ack=JsonBuilder.object()
				.add("type", "frameAck")
				.add("seq", seq)
				.add("ok", true);
		if(cached)
			ack.add("cached", true);
		channel.writeAndFlush(new TextWebSocketFrame(ack.end().toString()));
	}	

	/**
	 * 处理用户发言（{@code {type:"message",content:"...",msgId:"..."}}）。
	 * <p>
	 * 协议语义：
	 * </p>
	 * <ul>
	 *   <li>带 {@code msgId} 的新前端：先回 {@code sendResult{ok:true}} 作为“已接受”确认，
	 *       不再下发清空帧；清空由前端发送动作自己完成，失败时再通过 {@code sendbox action=refill}
	 *       有条件回填。</li>
	 *   <li>不带 {@code msgId} 的旧页面：保留旧的 {@code sendbox{content:""}} 清空行为，避免旧标签页
	 *       发送后输入框不消失。</li>
	 *   <li>会话锁被占用：带 msgId 时回 {@code ok:false, reason:"busy"}，让前端保留自己的草稿。</li>
	 * </ul>
	 * <p>
	 * 同一时刻只允许一轮生成：会话锁被占用时提示用户稍后再试。
	 * </p>
	 *
	 * @param conn 发起请求的连接
	 * @param jo   上行帧
	 */
	protected void handleUserSpeech(Channel conn, JsonObject jo) {
		String speech=jo.has("content")&&!jo.get("content").isJsonNull()?jo.get("content").getAsString():null;
		String msgId=JsonConfig.getNonBlankString(jo,"msgId");
		if(speech==null) {
			acknowledgeMessage(conn,msgId,false,"invalid");
			return;
		}
		// 重连/超时重放：同一条消息只接受一次
		if(isAcceptedMessage(msgId)) {
			acknowledgeMessage(conn,msgId,true,null);
			return;
		}
		if(lock.compareAndSet(false, true)) {
			if(msgId!=null) {
				markAcceptedMessage(msgId);
				acknowledgeMessage(conn,msgId,true,null);
			}else {
				// 兼容未升级的旧页面：它们仍依赖这帧清空输入框（新前端会忽略空内容）。
				// 直接回给发起连接，不经过 refillChatBox，避免把这条临时清空帧存成待补发回填。
				conn.writeAndFlush(new TextWebSocketFrame(JsonBuilder.object()
						.add("type", "sendbox")
						.add("content", "")
						.end().toString()));
			}
			try {
				SendContext context=new SendContext(msgId,conn,null);
				getCommandExec().submit(()->{
					SendContext previous=currentSend.get();
					currentSend.set(context);
					try {
						getAiapp().handleSpeech(this,new MutableMessageContents(speech));
						boolean hasAudioService=isVoiceUsable();
						if(hasAudioService&&!super.isAudioSession()) {
							if(isLocalAudioEnabled!=hasAudioService) {
								isLocalAudioEnabled=hasAudioService;
								conn.writeAndFlush(new TextWebSocketFrame(JsonBuilder.object().add("type", "voice").add("isVoiceUsable",isLocalAudioEnabled).end().toString()));
							}
						}
					}finally{
						lock.set(false);
						currentSend.set(previous);
					}
				});
			}catch(Throwable t) {
				// 命令队列拒绝：撤销“已接受”，让前端保留/恢复草稿
				lock.set(false);
				unmarkAcceptedMessage(msgId);
				acknowledgeMessage(conn,msgId,false,"rejected");
				parent.getLogger().printStackTrace(t);
			}
		}else {
			acknowledgeMessage(conn,msgId,false,"busy");
			// 新前端会按 reason=busy 自己提示；旧页面没有 sendResult，仍用 notice
			if(msgId==null)
				sendNotice("操作太快啦，请稍后再试");
		}
	}

	@Override
	public void requestUserInput(String input, String prompt, Consumer<String> consumer) {
		sendFrame(JsonBuilder.object().add("type", "input").add("input", input).add("prompt", prompt).end().toString());
		super.requestUserInput(input, prompt, consumer);
	}

	/**
	 * 把工具调用许可请求下发给前端，等待用户答复（由 {@link #toolApprovalManager} 回调）。
	 * <p>
	 * 与 {@link #requestUserInput} 不同，答复不经 {@code commandExec} 处理：
	 * 发起请求的生成线程正阻塞等待答复，若答复也排队到同一个单线程执行器上就会死锁。
	 * </p>
	 */
	protected void requestToolCallApproval(ToolApprovalRequest request) {
		// displayArguments 是参数名已换成可读名称的文本；前端可直接展示它，
		// arguments 保留原始 JSON 以兼容旧前端
		String displayArguments = request.getDisplayArguments();
		if (displayArguments == null || displayArguments.trim().isEmpty()) {
			displayArguments = request.getArguments();
		}
		sendFrame(JsonBuilder.object()
				.add("type", "toolApproval")
				.add("id", request.getId())
				.add("tool", request.getToolName())
				.add("arguments", request.getArguments())
				.add("displayArguments", displayArguments == null ? "" : displayArguments)
				.add("reason", request.getReason())
				.add("timeout", getToolApprovalManager().getTimeoutMillis())
				.end().toString());
	}

	/**
	 * 获取本会话的工具调用许可管理器（同一会话串行询问、超时按拒绝处理）。
	 *
	 * @return 许可管理器
	 */
	public ToolApprovalManager getToolApprovalManager() {
		return toolApprovalManager;
	}

	/**
	 * 阻塞等待用户许可的许可方，可在 {@link #applyToolCallRules(ToolCallManager)} 中写入管理器。
	 *
	 * @return 许可方
	 */
	public ToolCallApprover getUserApprovalApprover() {
		return toolApprovalManager.approverFor(user);
	}

	/**
	 * 回填一次工具调用许可答复（收到前端 {@code toolApproval} 帧时调用）。
	 * <p>
	 * 该方法必须在发起工具调用的线程之外的线程上调用，否则等待方无法被唤醒。
	 * </p>
	 *
	 * @param requestId 请求 id
	 * @param approved  是否许可
	 * @return 答复是否被接受（请求不存在、已超时或重复答复时返回 false）
	 */
	public boolean completeToolApproval(String requestId, boolean approved) {
		return toolApprovalManager.complete(requestId, approved);
	}

	/**
	 * 回填一次工具调用许可答复，并可在拒绝时附带原因。
	 * <p>
	 * 该方法必须在发起工具调用的线程之外的线程上调用，否则等待方无法被唤醒。
	 * 拒绝原因会作为工具结果回传给模型。
	 * </p>
	 *
	 * @param requestId  请求 id
	 * @param approved   是否许可
	 * @param denyReason 拒绝原因，许可或留空时忽略
	 * @return 答复是否被接受（请求不存在、已超时或重复答复时返回 false）
	 */
	public boolean completeToolApproval(String requestId, boolean approved, String denyReason) {
		return toolApprovalManager.complete(requestId, approved, denyReason);
	}

	/**
	 * 放弃本会话全部待答复的许可请求（例如连接全部断开），一律按拒绝处理。
	 */
	public void cancelToolApprovals() {
		toolApprovalManager.cancelAll(user);
	}

	@Override
	public void close() {
		// 释放可能正在等待用户许可的生成线程
		cancelToolApprovals();
		// 会话释放后不再需要定时刷新工具/任务状态
		stopToolStatusTicker();
		// 取消未触发的正文合并任务：它持有本会话引用，释放后不应再开跑；积攒的增量先尽量发出
		synchronized (frameWriteLock) {
			if (contentFlushTask != null) {
				contentFlushTask.cancel(false);
				contentFlushTask = null;
			}
			writePendingContentLocked();
		}
		super.close();
	}


	@Override
	public void sendNotice(String msg) {
		super.sendNotice(msg);
		sendFrame(JsonBuilder.object().add("type", "notice").add("content", msg).end().toString());
	}


	@Override
	public void delMessage(int num) {
		// 该消息即将被移除，积攒的增量不再下发，避免前端收到后又删掉
		discardPendingContent(num);
		sendFrame(JsonBuilder.object().add("type", "remove").add("id", num).end().toString());
	}

	/**
	 * 追加正文增量。
	 * <p>
	 * 不逐 token 直接下发，而是先积攒：安静一段时间后的第一批攒 {@link #CONTENT_FIRST_FLUSH_MS}，
	 * 之后每次发完进入 {@link #CONTENT_COOLDOWN_MS} 冷却，冷却期间到达的增量合并成一批发出。
	 * 前端协议不变（仍是增量 {@code content} 帧），只是帧更少、每帧内容更多。
	 * </p>
	 */
	@Override
	public void appendMessage(int id, String message) {
		super.appendMessage(id, message);
		if (message == null || message.isEmpty()) {
			return;
		}
		synchronized (frameWriteLock) {
			pendingContent.computeIfAbsent(id, key -> new StringBuilder()).append(message);
			scheduleContentFlushLocked();
		}
	}

	@Override
	public void postMessage(int id, Role role, MessageContents message) {
		super.postMessage(id, role, message);
		// 整条消息替换了该 id 的内容，之前积攒的增量已经包含在其中，直接丢弃
		discardPendingContent(id);
		sendFrame(JsonBuilder.object()
				.add("type", "message")
				.add("id", id)
				.add("title", getRoleName(role))
				// role 为内部小写标识（user/assistant/...），前端据此判断消息归属，不必依赖显示名
				.add("role", role.getRoleName())
				.add("content", contentsToJson(message))
				.end().toString());
	}

	/**
	 * 写出一个下行帧。
	 * <p>
	 * 写出前先把积攒的正文增量冲出，保证 {@code content} 帧不会被插到后续的
	 * {@code done}/{@code status}/{@code remove} 等帧之后。
	 * </p>
	 *
	 * @param content 已序列化的帧文本
	 */
	public void sendFrame(String content) {
		synchronized (frameWriteLock) {
			writePendingContentLocked();
			conn.writeAndFlush(new TextWebSocketFrame(content));
		}
	}

	// ── 正文增量合并 ──────────────────────────────────────

	/**
	 * 排定一次正文增量合并（调用方必须持有 {@link #frameWriteLock}）。
	 * <p>
	 * 已有未执行的任务时不重复排定：新到达的增量会并入同一批，在已定的时间点一起发出。
	 * </p>
	 */
	private void scheduleContentFlushLocked() {
		if (contentFlushTask != null && !contentFlushTask.isDone() && !contentFlushTask.isCancelled()) {
			return;
		}
		long now = System.currentTimeMillis();
		long delay = CONTENT_FIRST_FLUSH_MS;
		if (lastContentFlushAt > 0 && now - lastContentFlushAt < CONTENT_COOLDOWN_MS) {
			// 还在上次发送后的冷却期：等冷却结束再发，把这期间积攒的增量并成一批
			delay = CONTENT_COOLDOWN_MS - (now - lastContentFlushAt);
		}
		if (delay < 1L) {
			delay = 1L;
		}
		contentFlushTask = CONTENT_FLUSH_TIMER.schedule(this::flushPendingContent, delay, TimeUnit.MILLISECONDS);
	}

	/** 定时任务触发的正文增量写出。 */
	private void flushPendingContent() {
		synchronized (frameWriteLock) {
			contentFlushTask = null;
			writePendingContentLocked();
		}
	}

	/**
	 * 把积攒的正文增量按消息 id 各写成一帧（调用方必须持有 {@link #frameWriteLock}）。
	 * <p>
	 * 写出前先取消已排定的合并任务：这批内容已经出来了，之后到达的增量要按新的发送时间
	 * 重新计算冷却，不能沿用旧任务的触发时刻，否则连续帧的间隔会短于冷却时间。
	 * </p>
	 */
	private void writePendingContentLocked() {
		if (contentFlushTask != null) {
			contentFlushTask.cancel(false);
			contentFlushTask = null;
		}
		if (pendingContent.isEmpty()) {
			return;
		}
		lastContentFlushAt = System.currentTimeMillis();
		// 先复制并清空再写出：写出过程中即使有重入（例如连接关闭回调）也不会重复下发同一批内容
		Map<Integer,String> batch = new LinkedHashMap<>();
		for (Map.Entry<Integer,StringBuilder> entry : pendingContent.entrySet()) {
			StringBuilder buffer = entry.getValue();
			if (buffer.length() > 0) {
				batch.put(entry.getKey(), buffer.toString());
			}
		}
		pendingContent.clear();
		for (Map.Entry<Integer,String> entry : batch.entrySet()) {
			conn.writeAndFlush(new TextWebSocketFrame(JsonBuilder.object()
					.add("type", "content")
					.add("id", entry.getKey().intValue())
					.add("content", contentsToJson(new MutableMessageContents(entry.getValue())))
					.end().toString()));
		}
	}

	/**
	 * 丢弃指定消息积攒的正文增量（该消息已被删除或整条替换）。
	 *
	 * @param id 消息标识符
	 */
	private void discardPendingContent(int id) {
		synchronized (frameWriteLock) {
			pendingContent.remove(id);
			if (pendingContent.isEmpty() && contentFlushTask != null) {
				contentFlushTask.cancel(false);
				contentFlushTask = null;
			}
		}
	}

	/**
	 * 工具调用状态变化：下发 {@code tool_status} 帧。
	 * <p>
	 * 前端只展示 {@code queued}（排队中）与 {@code running}（执行中/进度）；
	 * 终态帧用于让前端结束展示，不显示“完成”之类的文字。
	 * </p>
	 */
	@Override
	protected void onToolCallStatusChanged(ToolCallEvent event) {
		if (event == null) {
			return;
		}
		JsonObject frame = new JsonObject();
		frame.addProperty("type", "tool_status");
		fillToolCallJson(frame, event);
		sendFrame(frame.toString());
		// 出现了新的排队/执行状态或全部结束：按需启停 5 秒一次的状态刷新
		refreshToolStatusTicker();
	}

	/**
	 * 当前工具调用状态快照，供连接建立/重连时恢复排队与进度提示。
	 *
	 * @return JSON 数组，永不为 null
	 */
	protected JsonArray buildToolCallSnapshot() {
		JsonArray array = new JsonArray();
		for (ToolCallEvent event : getToolActivities()) {
			JsonObject item = new JsonObject();
			fillToolCallJson(item, event);
			array.add(item);
		}
		return array;
	}

	/** 把一条工具调用状态写进 JSON（帧与快照共用）。 */
	private static void fillToolCallJson(JsonObject target, ToolCallEvent event) {
		target.addProperty("call_id", event.getCallId());
		target.addProperty("tool", event.getTool());
		target.addProperty("name", event.getName());
		target.addProperty("state", event.getState().wireName());
		target.addProperty("round", event.getRound());
		target.addProperty("index", event.getIndex());
		target.addProperty("count", event.getCount());
		// 不再下发服务端时间戳：直接换算成“已执行秒数”，有预计总耗时时改发“剩余秒数”。
		// 前端以收到帧的时刻为锚点逐秒计数，服务端每 5 秒重发一次快照校准。
		long startedAt = event.getStartedAt();
		if (startedAt > 0) {
			long elapsedMs = Math.max(0L, System.currentTimeMillis() - startedAt);
			Long etaMs = event.getEtaMs();
			if (etaMs != null && etaMs > 0) {
				target.addProperty("eta", etaMs);
				target.addProperty("remaining", ceilSeconds(Math.max(0L, etaMs.longValue() - elapsedMs)));
			} else {
				target.addProperty("elapsed", ceilSeconds(elapsedMs));
			}
		}
		if (event.getProgress() != null) {
			target.addProperty("progress", event.getProgress());
		}
		if (event.getMessage() != null && !event.getMessage().isEmpty()) {
			target.addProperty("message", event.getMessage());
		}
		// 排队序号：只给当前任务排第几，不下发队列长度
		if (event.getQueuePosition() != null) {
			target.addProperty("queue", event.getQueuePosition());
		}
	}

	/** 毫秒向上取整为秒：前端按整秒显示，向上取整避免仍有时间时显示成 0。 */
	private static long ceilSeconds(long millis) {
		return (Math.max(0L, millis) + 999L) / 1000L;
	}

	/**
	 * 是否有需要向前端刷新计时的活动状态（默认只看排队/执行中的工具调用）。
	 * <p>
	 * 有后台异步任务的会话（例如绘画页的视频生成）可以覆盖本方法，把任务也算进来。
	 * </p>
	 *
	 * @return 是否仍需定时刷新状态
	 */
	protected boolean hasActiveToolStatus() {
		return !getToolActivities().isEmpty();
	}

	/**
	 * 按当前活动状态启停 5 秒一次的状态快照重发。
	 * <p>
	 * 只在“仍有排队/执行中的工具或任务、且至少有一个连接”时运行；
	 * 没有活动状态或连接全部断开时停止，避免空转。
	 * </p>
	 */
	protected synchronized void refreshToolStatusTicker() {
		boolean active = hasActiveToolStatus() && !conn.isEmpty();
		if (active) {
			if (toolStatusTicker == null || toolStatusTicker.isCancelled() || toolStatusTicker.isDone()) {
				toolStatusTicker = TOOL_STATUS_TICKER.scheduleWithFixedDelay(this::tickToolStatus,
						TOOL_STATUS_REFRESH_MS, TOOL_STATUS_REFRESH_MS, TimeUnit.MILLISECONDS);
			}
		} else if (toolStatusTicker != null) {
			toolStatusTicker.cancel(false);
			toolStatusTicker = null;
		}
	}

	/** 停掉状态快照重发（会话释放时调用）。 */
	private synchronized void stopToolStatusTicker() {
		if (toolStatusTicker != null) {
			toolStatusTicker.cancel(false);
			toolStatusTicker = null;
		}
	}

	/**
	 * 定时重发状态快照：帧里带最新的剩余/已执行秒数，前端在两次推送之间逐秒计数。
	 * <p>
	 * 这里只刷新展示用的计时，不改变工具或任务本身的执行状态。
	 * </p>
	 */
	private void tickToolStatus() {
		try {
			if (conn.isEmpty() || !hasActiveToolStatus()) {
				refreshToolStatusTicker();
				return;
			}
			sendGenerationStatus();
		} catch (Throwable ex) {
			parent.getLogger().printStackTrace(ex);
		}
	}
	@Override
	public void postAudioComplete(int id,String audioId) {
		super.postAudioComplete(id, audioId);
		sendFrame(JsonBuilder.object().add("type", "audio").add("id", id).add("audioId", audioId).end().toString());
	}

	/**
	 * 为指定历史条目生成朗读音频（上行帧 {@code genVoice{id?,regenerate?}} 的落地方法）。
	 * <p>
	 * 与只能朗读最新一条回复的旧实现相比，本方法可以按标识符定位历史记录里的任意一条助手消息，
	 * 从而为历史记录重新生成音频：
	 * </p>
	 * <ul>
	 *   <li>{@code id} 缺失或小于等于 0：朗读最新一条助手回复（与旧前端行为一致）；</li>
	 *   <li>{@code id} 为历史条目标识符：朗读该条消息，历史记录里的旧消息同样适用；</li>
	 *   <li>{@code regenerate} 为 {@code true}：该条已经有音频时也重新合成并覆盖；
	 *       为 {@code false}（默认）时直接回发已有音频的 {@code audio} 帧，不重复合成、不重复计费。</li>
	 * </ul>
	 * <p>
	 * 合成期间先下发 {@code voicePending{id,pending:true}}，结束时（无论成败）下发
	 * {@code voicePending{id,pending:false}}；成功时再按自动朗读相同的 {@code audio{id,audioId}}
	 * 帧回发，前端据此更新播放按钮，失败只回发 {@code notice}。
	 * </p>
	 * <p>
	 * 本地 TTS 合成可能较慢，因此与其它会话命令一样提交到命令线程串行执行，避免与生成并发写历史。
	 * 合成期间会话不会被释放（见 {@link #canReleaseWhenIdle()}）：期间刷新/断线重连会复用同一个
	 * 会话对象，合成完成后 {@code audio} 帧直接推到新连接，播放按钮随后端历史一起恢复。
	 * </p>
	 *
	 * @param messageId  历史条目标识符；小于等于 0 表示最新一条
	 * @param regenerate 是否在已有音频时重新合成
	 */
	public void requestVoice(int messageId, boolean regenerate) {
		// 在途计数必须在合成前加、finally 减：合成期间刷新页面不能释放会话，否则结果无处回发
		beginVoiceTask();
		try {
			doRequestVoice(messageId, regenerate);
		} finally {
			endVoiceTask();
		}
	}

	@Override
	public void beginVoiceTask() {
		voiceTasks.incrementAndGet();
	}

	@Override
	public void endVoiceTask() {
		voiceTasks.decrementAndGet();
		// 合成期间可能已经断线、被 canReleaseWhenIdle 拦下释放：任务结束且仍无连接时补一次释放
		tryReleaseIfIdle();
	}

	/**
	 * 朗读请求的实际逻辑，由 {@link #requestVoice(int, boolean)} 负责在途计数后调用。
	 *
	 * @param messageId  历史条目标识符；小于等于 0 表示最新一条
	 * @param regenerate 是否在已有音频时重新合成
	 */
	private void doRequestVoice(int messageId, boolean regenerate) {
		// 撤回会软删除条目，全部撤回后这里可能取不到目标
		HistoryItem target=messageId>0?getHistory().getById(messageId):getLast();
		if(target==null||target.isDeleted()) {
			failVoice(messageId, "这条消息已经不存在，请刷新后再试");
			return;
		}
		if(target.getRole()!=Role.ASSISTANT) {
			failVoice(target.getIdentifier(), "只能朗读助手回复");
			return;
		}
		final int id=target.getIdentifier();
		String existing=target.getAudioId();
		if(existing!=null&&!regenerate) {
			// 已有音频：直接回发同一帧，前端按播放处理，避免重复合成与重复计费
			sendVoicePending(id, false);
			postAudioComplete(id, existing);
			return;
		}
		if(!getAiapp().supportsVoice()) {
			failVoice(id, "当前应用不支持朗读");
			return;
		}
		MessageContents display=target.getDisplayContent();
		String text=display==null?"":display.toString().trim();
		if(text.isEmpty()) {
			failVoice(id, "这条消息没有可以朗读的内容");
			return;
		}
		String audioId=UUID.randomUUID().toString();
		sendVoicePending(id, true);
		try {
			CompletableFuture<Boolean> cf=getAiapp().generateVoice(this, text, audioId);
			if(cf!=null&&Boolean.TRUE.equals(cf.get())) {
				setAudioId(target, audioId);
				setUpdated();
				// 先落盘再通知：音频 id 必须写进会话存档，刷新/重启/会话释放后才能恢复播放按钮
				flush();
				postAudioComplete(id, audioId);
			} else {
				sendNotice("语音生成失败，请稍后重试");
			}
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			sendNotice("语音生成被中断");
		} catch (Exception ex) {
			parent.getLogger().printStackTrace(ex);
			sendNotice("语音生成失败：" + ex.getMessage());
		} finally {
			sendVoicePending(id, false);
		}
	}

	/**
	 * 朗读请求在真正合成前就被拒绝：下发提示，并把前端本地置位的“生成中”状态收回
	 * （{@link #requestVoice(int, boolean)} 提前返回的分支不会走到 finally）。
	 *
	 * @param id  目标条目标识符；不大于 0 表示无法定位（前端没有置位，无需下发状态帧）
	 * @param msg 提示文案
	 */
	private void failVoice(int id, String msg) {
		if(id>0)
			sendVoicePending(id, false);
		sendNotice(msg);
	}

	/**
	 * 下发某条消息的朗读合成状态，前端据此在对应消息上显示/收起“朗读生成中”。
	 *
	 * @param id      历史条目标识符
	 * @param pending 是否正在合成
	 */
	protected void sendVoicePending(int id, boolean pending) {
		sendFrame(JsonBuilder.object().add("type", "voicePending").add("id", id).add("pending", pending)
				.end().toString());
	}

	/**
	 * 是否有在途的朗读合成任务。
	 *
	 * @return 合成中返回 true
	 */
	public boolean hasVoiceTask() {
		return voiceTasks.get()>0;
	}

	/**
	 * 没有连接且没有在途任务时释放会话。
	 * <p>
	 * 断开瞬间的释放会被 {@link #canReleaseWhenIdle()} 拦住，朗读任务结束时调用本方法补一次，
	 * 避免会话常驻内存。
	 * </p>
	 */
	protected void tryReleaseIfIdle() {
		// 生成过程中即使语音计数归零也不能释放：本轮还要继续写历史、回发帧
		if(conn.isEmpty()&&!isGenerating()&&canReleaseWhenIdle()) {
			parent.markRelease(this);
		}
	}

	@Override
	public void postMessages(List<HistoryItem> items) {
		postMessages(items, false, false);
	}
	/**
	 * 批量下发历史记录，并附带分页信息。
	 *
	 * @param items   按时间从旧到新排列的历史条目
	 * @param prepend {@code true} 表示这批记录比客户端已有的记录更早，客户端应插入到列表最前面
	 * @param hasMore 是否还有更早的历史记录可以继续加载
	 */
	public void postMessages(List<HistoryItem> items, boolean prepend, boolean hasMore) {
		super.postMessages(items);
		JsonArrayBuilder<JsonObjectBuilder<JsonObject>> ja=JsonBuilder.object().array("messages");
		for(HistoryItem i:items) {
			JsonArray thinking=new JsonArray();
			if(i.getReasoningContent()!=null&&i.getRole()==Role.ASSISTANT) {
				// 历史重新加载后显示信息不存在（不随存储保留），按工具 id 把结果与调用配对后按当前工具重算
				Map<String,ToolCall> callsById=new HashMap<>();
				for(MessageContent current:i.getReasoningContent()) {
					if (current instanceof PlainText) {
						thinking.add(((PlainText) current).toText());
					} else if (current instanceof ToolCallContent) {
						ToolCallContent content=(ToolCallContent) current;
						List<ToolCall> calls=content.getToolCalls();
						for (int idx=0;idx<calls.size();idx++) {
							ToolCall call=calls.get(idx);
							if(call!=null&&call.id!=null)
								callsById.put(call.id, call);
							// 用户友好简述替代原始工具名称，具体内容按需附带
							ToolCallDisplay display=getToolCallDisplay(content, idx);
							JsonObjectBuilder<JsonObject> seg=JsonBuilder.object()
								.add("type", "tool_call")
								.add("call_id", call==null||call.id==null?"":call.id)
								.add("tool_name", display.getBrief())
								.add("tool", call==null||call.function==null?"":call.function.name);
							if(display.hasContent())
								seg.add("content", contentsToJson(display.getContent()));
							thinking.add(seg.end());
						}
					} else if (current instanceof ToolContent) {
						// 工具结果的具体内容由工具自行提供，未提供时不展示原始结果
						ToolContent resultContent=(ToolContent) current;
						ToolCallDisplay display=getToolResultDisplay(callsById.get(resultContent.getToolId()), resultContent);
						if(display.hasContent()) {
							thinking.add(JsonBuilder.object()
								.add("type", "tool_result")
								.add("tool_name", display.getBrief())
								.add("content", contentsToJson(display.getContent()))
								.end());
						}
					} else if (current instanceof ServerToolUseContent) {
						// DeepSeek 服务端联网工具：按工具调用段展示，参数用带截断的占位文本
						ServerToolUseContent serverToolUse=(ServerToolUseContent) current;
						JsonObjectBuilder<JsonObject> seg=JsonBuilder.object()
							.add("type", "tool_call")
							.add("tool_name", serverToolUse.getBrief())
							.add("tool", serverToolUse.getToolName());
						String detail=serverToolUse.toText();
						if(!detail.isEmpty())
							seg.add("content", contentsToJson(new MutableMessageContents(detail)));
						thinking.add(seg.end());
					}
				}
			}
			// 统一协议：每条历史记录只带结构化 content、思考过程与本轮配额用量
			JsonObjectBuilder<JsonArrayBuilder<JsonObjectBuilder<JsonObject>>> ix=ja.object()
				.add("id", i.getIdentifier())
				.add("title", getRoleName(i.getRole()))
				// role 为内部小写标识，前端据此判断消息归属
				.add("role", i.getRole().getRoleName())
				.add("thinking", thinking)
				// 本轮配额用量（该条记录所属轮次的累计 getEquivantTokens 增加值），只有数值、不带明细
				.add("token_cost", i.getTokenCost())
				.add("content", contentsToJson(i.getDisplayContent()));
			if(i.getAudioId()!=null)
				ix.add("audioId", i.getAudioId());
		}
		JsonObjectBuilder<JsonObject> outer=ja.end();
		outer.add("type", "batch_messages");
		outer.add("prepend", prepend);
		outer.add("hasMore", hasMore);
		JsonObject frame=outer.end();
		if(!items.isEmpty()) {
			// 客户端可用 oldestId 作为下一次向上滚动的游标
			frame.addProperty("oldestId", items.get(0).getIdentifier());
			frame.addProperty("newestId", items.get(items.size()-1).getIdentifier());
		}
		sendFrame(frame.toString());
	}
	/**
	 * 下发当前生成状态帧。
	 * <p>
	 * 前端用它纠正本地状态（正在生成 / 停止中）。例如停止请求到达时本轮其实已经结束，
	 * 只回一句提示会让"停止中"的按钮一直等下去，因此要把真实状态回发给前端。
	 * 重连时 {@link #onOpen(Channel, FullHttpRequest)} 的状态帧同样用于此目的。
	 * </p>
	 */
	protected void sendGenerationStatus() {
		JsonObject status = JsonBuilder.object().add("type", "status").add("generating", isGenerating())
				.add("tokens", getLastTurnTokens())
				// 能力位与 onOpen 的状态帧保持一致：前端只看这个开关决定是否启用停等，
				// 少了它会让客户端误以为服务端不支持回执而退回旧行为
				.add("seqAck", true)
				.add("seqAckTtl", FrameAckCache.TTL_MS).end();
		status.add("toolCalls", buildToolCallSnapshot());
		appendStatusExtras(status);
		sendFrame(status.toString());
	}

	/**
	 * 子类可往 {@code status} 帧里追加额外字段。
	 * <p>
	 * 绘画页用它附带仍在运行的异步任务（视频生成等），重连后前端据此恢复“生成中”的提示。
	 * 默认没有额外字段。
	 * </p>
	 *
	 * @return 要合并进 status 帧的字段；没有时返回 {@code null}
	 */
	protected JsonObject statusExtras() {
		return null;
	}

	/**
	 * 把子类附加的状态字段合并进 status 帧。
	 *
	 * @param frame 已构造好的 status 帧
	 */
	private void appendStatusExtras(JsonObject frame) {
		JsonObject extras = statusExtras();
		if (extras == null || frame == null) {
			return;
		}
		for (Map.Entry<String, JsonElement> entry : extras.entrySet()) {
			frame.add(entry.getKey(), entry.getValue());
		}
	}

	@Override
	public void onGenerateStart() {
		super.onGenerateStart();
		sendGenerationStatus();
	}
	public void sendSceneContent(String type,String value) {

		sendFrame(JsonBuilder.object().add("type", "scene").add("scene", type).add("scene_data", value).end().toString());
	}

	@Override
	public void sendWorldOptions(List<String> options, boolean enabled) {
		JsonArray array = new JsonArray();
		if (options != null) {
			for (String option : options) {
				if (option != null && !option.trim().isEmpty()) {
					array.add(option.trim());
				}
			}
		}
		sendFrame(JsonBuilder.object().add("type", "worldOptions").add("enabled", enabled)
				.add("options", array).end().toString());
	}
	@Override
	public void onGenComplete() {
		String price=getPrice();
		persistChatMeta(price);
		super.onGenComplete();
		// tokens 为本轮新增的配额用量（累计 getEquivantTokens 的增加值），只有数值、不带明细
		sendFrame(JsonBuilder.object()
				.add("type", "done")
				.add("price",price)
				.add("tokens",getLastTurnTokens()).end().toString());
		// 无连接时释放会话；还有后台任务（视频生成）时需要等它完成再释放，
		// 否则会话关闭会取消任务，用户刷新回来就看不到结果
		if(this.conn.isEmpty()&&canReleaseWhenIdle()) {
			parent.markRelease(this);
		}
	}

	/**
	 * 生成结束时把摘要与费用回写到聊天存档（{@code chats} 表）。
	 * <p>
	 * 世界专用会话（{@link WorldSession}，由 {@code /worldsocket} 建立）没有聊天记录，
	 * 覆写本方法为空，避免写聊天库。
	 * </p>
	 *
	 * @param price 本轮费用
	 */
	protected void persistChatMeta(String price) {
		parent.updateBrief(chatId, getAiapp().getBrief(this));
		parent.setPrice(chatId, price);
	}

	/**
	 * 无连接且本轮结束时是否可以释放会话。
	 * <p>
	 * 默认可以；有后台异步任务（例如绘画页的视频生成）的会话应返回 {@code false}，
	 * 由任务完成后自行调用 {@link AIChatService#markRelease(ChatIdentity)}。
	 * 朗读合成也算后台任务：合成结束后还要把 audioId 写回历史并落盘，期间刷新/断线重连也要
	 * 复用同一个会话对象，才能把 {@code audio} 帧补发给新连接；合成结束且仍无连接时由
	 * {@link #tryReleaseIfIdle()} 补一次释放。
	 * </p>
	 *
	 * @return 没有在途任务时返回 true
	 */
	protected boolean canReleaseWhenIdle() {
		return !hasVoiceTask();
	}

	/**
	 * 是否还有活跃引用：连接、正在生成、后台任务都算引用。
	 * <p>延迟卸载期间引用恢复（例如重连）时，计时器会被取消；本方法用于计时到点后的复核。</p>
	 */
	@Override
	public boolean hasActiveReferences() {
		return !conn.isEmpty() || isGenerating() || !canReleaseWhenIdle();
	}

	/**
	 * 认领卸载：仍然没有引用且之前没有被认领时返回 true。
	 * <p>与 {@link #onOpen} 增加连接共用同一把锁，避免「判定空闲」和「新连接」互相插队。</p>
	 */
	@Override
	public boolean claimRelease() {
		synchronized(releaseLock) {
			if(released)
				return false;
			if(!conn.isEmpty() || isGenerating() || !canReleaseWhenIdle())
				return false;
			released=true;
			return true;
		}
	}
	@Override
	public String getChatId() {
		return chatId;
	}

	/**
	 * 主动关闭本会话的全部 WebSocket 连接。
	 * <p>
	 * 用于会话被强制结束的场景（例如世界存档被删除）：{@link AIChatService#markRelease(ChatIdentity)}
	 * 只在没有连接时卸载，而强制卸载时连接还在，不关掉它们客户端会一直连着一个已关闭的会话。
	 * 客户端会因此触发重连，按新的会话状态重新开始。
	 * </p>
	 */
	public void closeConnections() {
		conn.close();
	}
	@Override
	public void addUsage(UsageIntf<?> usage) {
		// 使用量类型由用量对象自身提供，用于补充配额消费明细记录
		String usageType = usage == null ? UsageIntf.DEFAULT_USAGE_NAME : usage.getUsageName();
		if(attributes.paidOnly) {
			int actualCost=(int) Math.ceil(usage.getEquivantTokens());
		
			if(actualCost>0) {
				parent.getLogger().info("已消费："+actualCost);
				parent.consumePaidTokens(user, actualCost, chatId, usageType);
			}
			
		}else
		if(!attributes.freeNow) {
			int actualCost=(int) Math.floor(usage.getEquivantTokens());
			if(actualCost>0) {
				parent.getLogger().info("已消费："+actualCost);
				parent.consumeTokens(user, actualCost, chatId, usageType);
			}
		}else {
			// freeNow：完全不扣额度，但用量仍需计入管理统计的总用量/总成本（单独记账，不影响额度）
			double equivant=usage.getEquivantTokens();
			if(equivant>0) {
				long actualCost=(long) Math.ceil(equivant);
				if(actualCost>0) {
					parent.recordFreeNowUsage(user, chatId, usageType, actualCost);
				}
			}
		}
		
		super.addStatUsage(usage);
	}
	@Override
	public boolean canGenerate() {
		if(attributes.paidOnly)
			return parent.hasAnyPaidTokenRemaining(user);
		if(!attributes.freeNow)
			return parent.hasAnyTokenRemaining(user);
		return true;
	}
	/**
	 * 请求把文本放回前端输入框。
	 * <p>
	 * 与旧实现的区别：
	 * </p>
	 * <ul>
	 *   <li>不再表示“清空”，而是 {@code action:"refill"}；清空只由前端发送动作负责；</li>
	 *   <li>带上当前发送的 {@code msgId}（或 revert/regen 的 {@code requestId}），
	 *       前端据此只让发起标签页处理，并做“草稿为空才覆盖”的条件回填；</li>
	 *   <li>生成失败/配额不足等回填会把 {@code msgId} 从“已接受”集合移除，允许用户重试；</li>
	 *   <li>有明确发起连接时只发给该连接，避免多标签页互相污染；发起连接已断开时广播给
	 *       当前活跃连接，并暂存一份等下一次建连补发（前端按 id 去重）。</li>
	 * </ul>
	 *
	 * @param text 要回填的文本
	 */
	@Override
	public void refillChatBox(MessageContents text) {
		SendContext context=currentSend.get();
		String msgId=context==null?null:context.msgId;
		String requestId=context==null?null:context.requestId;
		Channel target=context==null?null:context.channel;
		if(msgId!=null)
			unmarkAcceptedMessage(msgId);
		String frame=JsonBuilder.object()
				.add("type", "sendbox")
				.add("action", "refill")
				.add("content", text==null?"":text.toText())
				.add("msgId", msgId==null?"":msgId)
				.add("requestId", requestId==null?"":requestId)
				.end().toString();
		// 发起连接还在：只回给发起标签页，避免多标签页互相覆盖
		if(target!=null&&target.isActive()) {
			target.writeAndFlush(new TextWebSocketFrame(frame));
			return;
		}
		// 发起连接已经断开（或无法确定）：广播给当前仍活跃的连接，让重连后的同一标签页
		// 按 msgId/requestId 认领；同时留一份到下一次建连，避免先重连的是别的标签页时把它“吃掉”。
		// 不能只写到旧的 conn 组里，否则重连后这条回填永远到不了。
		rememberPendingRefill(frame);
		for(Channel channel:conn) {
			if(channel.isActive())
				channel.writeAndFlush(new TextWebSocketFrame(frame));
		}
	}

	/**
	 * 以指定的发送上下文回填输入框（用于在命令任务之外知道 msgId/连接的场景，例如绘画页写入失败）。
	 *
	 * @param text    要回填的文本
	 * @param msgId   客户端消息标识
	 * @param channel 发起连接
	 */
	protected void refillChatBoxFor(MessageContents text,String msgId,Channel channel) {
		SendContext previous=currentSend.get();
		currentSend.set(new SendContext(msgId,channel,null));
		try {
			refillChatBox(text);
		}finally {
			currentSend.set(previous);
		}
	}

	/**
	 * 暂存断线期间的回填帧，等下一次建立连接后补发。
	 *
	 * @param frame 已序列化的回填帧
	 */
	protected void rememberPendingRefill(String frame) {
		synchronized(this) {
			pendingRefillFrame=frame;
			pendingRefillExpireAt=System.currentTimeMillis()+10*60*1000L;
			pendingRefillRemaining=3;
		}
	}

	/**
	 * 将消息内容序列化为结构化 JSON 数组，供带结构化内容的前端使用。
	 *
	 * @param contents 消息内容，可为 null
	 * @return 内容数组，contents 为 null 时返回空数组
	 */
	protected static JsonElement contentsToJson(MessageContents contents) {
		if (contents == null) {
			return new JsonArray();
		}
		return GSON.toJsonTree(contents, MessageContents.class);
	}








}
