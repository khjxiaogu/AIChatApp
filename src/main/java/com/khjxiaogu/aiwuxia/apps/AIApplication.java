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
package com.khjxiaogu.aiwuxia.apps;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import com.khjxiaogu.aiwuxia.llm.AIOutput;
import com.khjxiaogu.aiwuxia.llm.AIRequest;
import com.khjxiaogu.aiwuxia.llm.AIRequest.Builder;
import com.khjxiaogu.aiwuxia.llm.AIRequest.ModelCategory;
import com.khjxiaogu.aiwuxia.llm.AIRequest.ReasoningStrength;
import com.khjxiaogu.aiwuxia.llm.AIRequest.ThinkingSettings;
import com.khjxiaogu.aiwuxia.state.ApplicationStage;
import com.khjxiaogu.aiwuxia.state.GsonHelper;
import com.khjxiaogu.aiwuxia.state.ISaveData;
import com.khjxiaogu.aiwuxia.state.Role;
import com.khjxiaogu.aiwuxia.state.SavedData;
import com.khjxiaogu.aiwuxia.state.history.HistoryHolder;
import com.khjxiaogu.aiwuxia.state.history.HistoryItem;
import com.khjxiaogu.aiwuxia.state.history.HistoryWriteContext;
import com.khjxiaogu.aiwuxia.state.history.MemoryHistory;
import com.khjxiaogu.aiwuxia.state.history.message.CompactContent;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContent;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContents;
import com.khjxiaogu.aiwuxia.state.history.message.PlainText;
import com.khjxiaogu.aiwuxia.state.history.message.ToolCallContent;
import com.khjxiaogu.aiwuxia.state.session.AISession;
import com.khjxiaogu.aiwuxia.state.session.AISession.ExtraData;
import com.khjxiaogu.aiwuxia.state.status.ApplicationState;
import com.khjxiaogu.aiwuxia.subagent.HistoryCompacter;
import com.khjxiaogu.aiwuxia.utils.FileUtil;
import com.khjxiaogu.aiwuxia.utils.HistoryCompaction;
import com.khjxiaogu.aiwuxia.utils.HistoryCompactor;
import com.khjxiaogu.aiwuxia.utils.MessageReader;
import com.khjxiaogu.webserver.loging.SimpleLogger;

/**
 * AI应用程序的抽象基类，定义了AI应用的核心功能和行为。
 * 该类负责管理消息处理链、会话状态、日志记录、系统提示构造等通用逻辑，
 * 并提供了一些工具方法（如JSON读写、历史记录处理）。
 * 子类需要实现特定的方法（如{@link #getName()}、{@link #constructSystem(ApplicationState)}等）
 * 以定义具体AI应用的行为。
 */
public abstract class AIApplication {

    /** 简单的日志记录器，用于输出日志信息（标签为"AI智能"） */
    protected SimpleLogger logger = new SimpleLogger("AI智能");

    /**
     * 消息处理器的函数式接口，用于处理用户消息并返回处理后的结果。
     * 多个处理器可以形成链式调用，每个处理器可以决定是否继续处理链。
     */
    public static interface MessageHandler {
        /**
         * 应用该处理器处理消息。
         *
         * @param state   当前AI会话状态
         * @param message 输入的消息内容
         * @return 处理后的消息内容；如果返回null，则终止处理链
         * @throws Throwable 处理过程中可能抛出的异常
         */
        public MessageContents apply(AISession state, MessageContents message) throws Throwable;
    }

    /** 消息处理器列表，按添加顺序构成处理链 */
    protected List<MessageHandler> handlers = new ArrayList<>();

    /**
     * 读取文件内容并返回字符串，同时将文件中的回车符（\r）替换为空。
     *
     * @param f 要读取的文件
     * @return 文件内容字符串
     * @throws IOException 如果读取文件失败
     */
	public static String readFile(File f) throws IOException {
		return FileUtil.readString(f).replace("\r", "");
	}
	protected MessageHandler checkTokenUse=(state,ret) ->{
		if(state.canGenerate()) {
			if(!state.isAvailable()) {

				state.sendNotice("该服务暂不可用，请联系网站管理员。");
				state.refillChatBox(ret);
				return null;
			}
			return ret;
		}
		state.sendNotice("token限额已达到！查看配额页面获取更多信息。");
		state.refillChatBox(ret);
		return null;
	};
    /**
     * 默认的“撤回与重新生成”消息处理器。
     * 该处理器会在会话处于{@link ApplicationStage#STARTED}阶段时，
     * 检查消息内容是否为“重新生成”或“撤回”，并执行相应的会话操作（如移除最后一条或两条历史条目）。
     * 对于“重新生成”，返回被移除的用户消息内容以触发重新生成；对于“撤回”，返回null。
     *
     * @see MessageHandler
     */

	public void doRegen(AISession state) {
		HistoryItem last=state.getLast();
		if(last.getRole()==Role.ASSISTANT||last.getRole()==Role.USER) {
			HistoryItem hi = state.deleteLast();
			if(hi.getRole()==Role.ASSISTANT) {
				HistoryItem userhi = state.deleteLast();
				state.minDialogRow();
				if (hi.getLastState() != null) {
					state.getState().set(hi.getLastState());
				}
				this.handleSpeech(state, userhi.getContextContent());
				return;
			}
			this.handleSpeech(state, hi.getContextContent());
			
		}
	}
	public void doRevert(AISession state) {
		if(state.getDialogRow()>state.getMinDialogRow()) {
			HistoryItem last=state.getLast();
			if(last.getRole()==Role.ASSISTANT||last.getRole()==Role.USER) {
				
				HistoryItem hi = state.deleteLast();
				if(last.getRole()==Role.ASSISTANT) {
					HistoryItem uhi=state.deleteLast();
					if(uhi.getRole()==Role.USER)
						state.refillChatBox(uhi.getContextContent());
					state.minDialogRow();
					if (hi.getLastState() != null) {
						state.getState().set(hi.getLastState());
					}
				}else if(last.getRole()==Role.USER){
					state.refillChatBox(last.getContextContent());
				}
			}
		}
	}

	   /**
     * 从JSON文件读取并构造{@link AISession.ExtraData}对象。
     *
     * @param jsonFile JSON文件
     * @return 解析得到的ExtraData对象
     * @throws JsonSyntaxException 如果JSON格式错误
     * @throws IOException         如果读取文件失败
     */
	public static AISession.ExtraData dataFromJson(File jsonFile) throws JsonSyntaxException, IOException {
		return GsonHelper.getStorageGson().fromJson(FileUtil.readString(jsonFile), AISession.ExtraData.class);
	}
    /**
     * 从JSON文件读取并构造{@link MemoryHistory}对象。
     * 注意：JSON中应包含一个名为"history"的顶级对象。
     *
     * @param jsonFile JSON文件
     * @return 解析得到的MemoryHistory对象
     * @throws JsonSyntaxException 如果JSON格式错误
     * @throws IOException         如果读取文件失败
     */
	public static MemoryHistory historyFromJson(File jsonFile) throws JsonSyntaxException, IOException {
		return GsonHelper.getStorageGson().fromJson(JsonParser.parseString(FileUtil.readString(jsonFile)).getAsJsonObject().get("history").getAsJsonObject(), MemoryHistory.class);
	}
    /**
     * 从JSON文件读取并构造{@link MemoryHistory}对象。
     * 注意：JSON中应包含一个名为"history"的顶级对象。
     *
     * @param jsonFile JSON文件
     * @return 解析得到的MemoryHistory对象
     * @throws JsonSyntaxException 如果JSON格式错误
     * @throws IOException         如果读取文件失败
     */
	public static ISaveData saveDataFromJson(File jsonFile) throws IOException {
		ExtraData data;
		MemoryHistory history;
		if(jsonFile.exists()) {
			String fstr=FileUtil.readString(jsonFile);
			JsonElement je=JsonParser.parseString(fstr);
			JsonObject jo=je.getAsJsonObject();
			data=GsonHelper.getStorageGson().fromJson(jo, AISession.ExtraData.class);
			history=GsonHelper.getStorageGson().fromJson(jo.get("history"),MemoryHistory.class);
		}else {
			jsonFile.getParentFile().mkdirs();
			data=new ExtraData();
			history=new MemoryHistory();
		}
		return new SavedData(data,history,o->{
			try {
				AIApplication.saveToJson(o, jsonFile);
			} catch (IOException e) {
				e.printStackTrace();
			}
		});
	}
    /**
     * 将AI会话状态保存到JSON文件。
     * 保存的内容包括会话的ExtraData（通过{@link AISession#getData()}）和
     * 历史记录（通过{@link AISession#getHistory()}），其中历史记录会被嵌入到ExtraData的JSON对象中。
     *
     * @param aistate  AI会话对象
     * @param jsonFile 目标JSON文件
     * @throws IOException 如果写入文件失败
     */
	private static void saveToJson(ISaveData aistate, File jsonFile) throws IOException {
		JsonElement je=GsonHelper.getPrettyPrintGson().toJsonTree(aistate.getExtraData());
		je.getAsJsonObject().add("history", GsonHelper.getPrettyPrintGson().toJsonTree(aistate.getHistory()));
		FileUtil.transfer(GsonHelper.getPrettyPrintGson().toJson(je), jsonFile);
	}
    /**
     * 构建会话的历史对话摘要，格式为“角色名：显示内容”的逐行拼接。
     * 此方法通常用于生成对话的日志或传递给AI的上下文。
     *
     * @param state AI会话对象
     * @return 历史对话摘要字符串
     */
	public String constructBackLog(AISession state) {
		StringBuilder sb = new StringBuilder("");
		for (HistoryItem hs : state.getHistory()) {
			sb.append(getRoleName(state,hs.getRole())).append("：").append(hs.getDisplayContent())
				.append("\n");
		}

		return sb.toString();

	}



	public AIApplication() {
		super();
		handlers.add(checkTokenUse);
	}
    /**
     * 处理用户的输入消息。
     * 该方法会检查会话是否正在生成输出，如果是则发送提示消息并返回；
     * 否则，它会设置生成开始标记，生成一个随机消息ID用于日志，
     * 然后依次调用注册的消息处理器处理输入消息，
     * 最后设置生成完成标记。
     *
     * @param state        当前AI会话状态
     * @param messageInput 用户输入的原始消息字符串
     */
	public void handleSpeech(AISession state,final MessageContents messageInput) {
		if(state.isGenerating()) {
			state.sendNotice("内容生成中，请稍后再试。");
			state.refillChatBox(messageInput);
			return;
		}
		state.onGenerateStart();	
		MessageContents ret=messageInput;
		int mid=(int) UUID.randomUUID().getMostSignificantBits();
		String sid=Integer.toString(mid,16);
		logger.info("message received "+sid);
		try {
			for (MessageHandler i : handlers) {
				try {
					if ((ret=i.apply(state,ret))==null)
						break;
				} catch (Throwable t) {
					t.printStackTrace();
				}
			}
		} finally {
			// 本轮收尾：先把本轮触发的后台历史压缩事务一次性提交（摘要成功才移出旧条目 + 写新摘要，
			// 失败则零改动）。提交必须在配额结算与落盘之前，压缩用量才会计入本轮，新摘要才会随本轮持久化。
			try {
				state.commitCompactions();
			} catch (Throwable t) {
				t.printStackTrace();
			}
			// 本轮的可写入上下文由应用自己用 try-with-resources 结束（写过任何内容就提交进历史，
			// 完全空白的记录才撤回），这里只负责收尾生成状态
			logger.info("message handled "+sid);
			state.onGenComplete();
		}
	}
	/**
	 * 请求已构建、尚未发出时触发一次后台历史压缩。
	 * <p>
	 * 压缩的“选块”在这里同步完成，摘要模型在后台线程与主请求并行；真正的“移出旧条目 + 写入新摘要”
	 * 由会话在本轮收尾处统一提交（见 {@link AISession#commitCompactions()}），因此压缩结果从下一轮
	 * 请求开始生效，本轮请求携带的是完整历史 + 上一版摘要。
	 * </p>
	 * <p>
	 * 未达到阈值、历史为空或无法启动后台任务时什么都不做，静默返回。
	 * </p>
	 *
	 * @param state       会话
	 * @param history     历史容器
	 * @param limit       触发压缩的 token 阈值
	 * @param min         压缩后保留到 min 以下的 token 数
	 * @param roleNameTag 摘要里的角色名标签
	 * @param summaryTask 后台摘要任务
	 */
	protected void triggerHistoryCompaction(AISession state, HistoryHolder history, int limit, int min,
			Function<Role, String> roleNameTag, HistoryCompaction.SummaryTask summaryTask) {
		if (state == null || history == null || history.isEmpty()) {
			return;
		}
		// 同一上下文上一份压缩事务先提交掉：本次选块才基于提交后的历史，不会重复摘要同一段对话
		state.commitCompaction(history);
		HistoryCompaction transaction = HistoryCompactor.prepare(getName(), history, limit, min, roleNameTag,
				summaryTask);
		if (transaction == null) {
			// 没有达到阈值，本轮不压缩，也就不需要任何标记
			return;
		}
		state.registerCompaction(transaction);
		// 压缩已触发：在本轮回复的显示内容开头放一个标记，只给前端看、不进入模型上下文
		markHistoryCompacted(state);
	}

	/**
	 * 在本轮回复的显示内容开头插入「已压缩历史记录」标记。
	 * <p>
	 * 标记只写显示内容（{@code addToContext} 为 {@code false}），不进入模型上下文；它使用独立的内容类型
	 * {@code compact}，纯文本前端拿到的文本为空，因此是否展示完全由前端决定（目前只有绘画页与自定义页渲染）。
	 * 调用时机是请求已构建、正文尚未开始写入，所以标记天然落在显示内容的最前面。
	 * </p>
	 * <p>
	 * 当前写入的不是助手回复（例如发给别的角色的记录）时不加；标记写入失败也只是少一个提示，
	 * 不能影响本轮生成。
	 * </p>
	 *
	 * @param state 会话
	 */
	private void markHistoryCompacted(AISession state) {
		HistoryWriteContext write = state.getCurrentWrite();
		if (write == null || write.getRole() != Role.ASSISTANT) {
			return;
		}
		try {
			write.append(new CompactContent(), false);
		} catch (Throwable t) {
			logger.warning("写入历史压缩标记失败：" + t);
		}
	}

	/**
	 * 构造「用 {@link HistoryCompacter} 生成六段摘要」的后台压缩任务。
	 * <p>
	 * 后台线程只在 {@code workState}（触发时拍下的会话状态工作副本）上生成摘要，绝不直接改会话；
	 * 返回的提交动作才把摘要字段合并回会话状态，并重算上一版摘要与历史分页轮次。
	 * </p>
	 *
	 * @param compacter 摘要生成器
	 * @param state     会话
	 * @param workState 会话历史状态的工作副本（触发时拍下的快照）
	 * @param charaset  角色设定，用于摘要提示词
	 * @param history   历史容器（提交时用于重算分页轮次）
	 * @param modelHint 摘要请求使用的模型，空串表示会话默认
	 * @return 后台压缩任务
	 */
	protected HistoryCompaction.SummaryTask compacterSummaryTask(HistoryCompacter compacter, AISession state,
			Map<String, String> workState, String charaset, HistoryHolder history, String modelHint) {
		return dialog -> {
			compacter.compactHistory(state, workState, dialog, charaset, state::addUsage, modelHint);
			return () -> {
				compacter.applySummaryState(state.getHistoryState(), workState);
				state.setLastSummary(compacter.constructHistory(state.getHistoryState()));
				state.setDialogRows((int) (history.getContextLimit() - 5));
			};
		};
	}

    /**
     * 提供初始提示或启动信息给会话。
     * 这是一个抽象方法，由子类实现具体的初始逻辑（例如发送欢迎消息、初始化场景等）。
     *
     * @param state 会话状态
     */
	public abstract void provideInitial(AISession state);
    /**
     * 异步处理AI输出的推理内容，把它写进应用当前持有的可写入上下文。
     * <p>
     * 上下文由应用通过 {@link AISession#beginWrite(Role)} 取得（{@link HistoryWriteContext}），
     * 在 try-with-resources 块内传入本方法：思维链写在同一条记录上，
     * 该记录在写入期间不进入历史、不参与上下文与总结清理，也不会落盘。
     * </p>
     * <p>
     * 读流与写历史都在后台线程上进行，本方法立即返回完成信号：推理流往往要等到整轮生成
     * （含工具调用）结束才会关闭，同步读取会把命令线程一直阻塞住，正文只能等推理流结束后
     * 才被处理。改为异步后，思考内容边产生边写入本轮记录（前端仍逐段收到通知），
     * 应用线程同时继续处理正文。
     * </p>
     * <p>
     * 需要读取推理内容的调用方先 {@code join()} 返回的 Future；不需要读取的调用方把它交给
     * {@link #observeReasonerWrite(CompletableFuture)} 即可，只在失败时记一条日志。
     * 写入上下文提交、撤回或关闭时也会自动等待它收尾，因此记录定型后不会再有后台写入。
     * 推理流已经读完（例如非流式输出）时直接同步写入并返回已完成的 Future。
     * </p>
     *
     * @param output AI输出对象（包含推理内容和最终内容）
     * @param state  AI会话状态（用于工具调用通知）
     * @param write  本条记录的可写入上下文
     * @return 后台写入任务的完成信号（读流失败时异常完成），可用于等待写入完成并感知读流失败
     * @throws IOException 如果读取推理内容时发生I/O错误（同步读取路径）
     */
	public CompletableFuture<Void> handleReasonerContent(AIOutput output,AISession state,HistoryWriteContext write) throws IOException {
		final MessageReader br=output.getReasoner();
		if(br==null)
			return null;
		// 推理流已经结束：没有可等待的内容，直接同步写入，调用方拿到的完成信号即刻可用
		if(br.isEnded()) {
			drainReasoner(br,state,write);
			return CompletableFuture.completedFuture(null);
		}
		// 后台线程按段消费推理流：内容段原样写进本轮记录，工具调用额外通知会话
		return state.beginAsyncReasonerWrite(() -> {
			try {
				return br.read();
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		},write);
	}

	/**
	 * 异步观察后台思维链写入的结果，不阻塞调用方。
	 * <p>
	 * 与 {@link #handleReasonerContent} 配套：不需要读取推理内容的调用方把返回的 Future 交给本方法，
	 * 思维链在自己的后台线程上读完、写完，正文照常处理；读流失败只记一条日志，
	 * 不再把异常抛回命令线程。写入上下文结束（提交、撤回或关闭）时本来就会等待后台写入收尾，
	 * 因此不用 Future 也不会留下写到一半的记录。
	 * </p>
	 *
	 * @param reasoner 后台思维链写入任务，为 null 时不做任何事
	 */
	protected void observeReasonerWrite(CompletableFuture<Void> reasoner) {
		if (reasoner == null)
			return;
		reasoner.whenComplete((value, error) -> {
			if (error != null)
				logger.warning("思维链异步读取失败：" + error);
		});
	}

	/**
	 * 同步读完整条推理流并写入指定上下文。
	 *
	 * @param br    推理流读取器
	 * @param state AI会话状态（用于工具调用通知）
	 * @param write 本条记录的可写入上下文
	 * @throws IOException 读取推理内容失败
	 */
	private void drainReasoner(MessageReader br,AISession state,HistoryWriteContext write) throws IOException {
		MessageContent current;
		while((current=br.read())!=null) {
			if(current instanceof ToolCallContent)
				state.onToolcall((ToolCallContent) current);
			write.appendReasoner(current);
		}
	}

	/**
	 * 去掉正文内容段开头的空行。
	 * <p>
	 * 流式输出的首个内容段常常以空行开始（模型先输出一个换行），旧版逐行读取的实现会在
	 * 第一行非空之前跳过这些空行。正文改为直接写入历史之后，写入前用本方法做同样的处理，
	 * 避免每条回复都比以前多出几个空行。
	 * </p>
	 *
	 * @param content 模型给出的内容段
	 * @return 去掉开头空白后的内容段；整段都是空白、应当整段丢弃时返回 {@code null}
	 */
	protected static MessageContent skipLeadingBlank(MessageContent content) {
		if (content == null || !content.isPlainText())
			return content;
		String text = content.toText();
		int index = 0;
		while (index < text.length() && Character.isWhitespace(text.charAt(index)))
			index++;
		if (index == 0)
			return content;
		if (index == text.length())
			return null;
		return new PlainText(text.substring(index));
	}
    /**
     * 打印AI输出的推理内容到控制台（标准输出），并同时记录日志。
     * 该方法通常用于调试目的。
     *
     * @param output AI输出对象
     * @throws IOException 如果读取推理内容时发生I/O错误
     */
	public void printReasonerContent(AIOutput output) throws IOException {
		
		logger.info("==============Reasoner===============");
		FileUtil.printAndCollectContent(output.getReasoner());
		logger.info("==============Reasoner End===========");
	}
    /**
     * 获取指定角色在会话中的显示名称。
     * 默认实现是调用{@link Role#getName()}，子类可以覆盖以提供自定义名称。
     *
     * @param state 当前会话状态（可能用于上下文相关角色名称）
     * @param role  角色枚举
     * @return 角色的显示名称字符串
     */
	public String getRoleName(AISession state,Role role) {
		return role.getName();
	}

    /**
     * 获取AI应用的名称。
     *
     * @return 应用名称字符串
     */
    public abstract String getName();

    /**
     * 根据当前应用状态构造系统提示字符串。
     * 系统提示通常用于初始化AI模型的对话上下文。
     *
     * @param state 当前应用状态
     * @return 系统提示字符串
     */
    public abstract String constructSystem(ApplicationState state);

    /**
     * 获取该会话的对话显示标题（存档列表、导出文件名等处展示的标题）。
     * <p>
     * 返回 {@code null} 或空串表示“还没有标题”：调用方应保留已有标题、或等标题生成后补上，
     * 不要把应用名、玩家名当作标题返回。玩家/角色显示名请用
     * {@link AISession#getUserName()} 或各自的 {@link #getRoleName(AISession, Role)}。
     * </p>
     *
     * @param state 当前AI会话状态
     * @return 对话显示标题；还没有标题时返回 null
     */
    public abstract String getBrief(AISession state);
    
    public abstract String getMemory(AISession state);

    /**
     * 准备场景数据，例如根据当前会话状态加载或构建场景信息。
     * 该方法应设计为只读操作，并支持多线程调用（即线程安全）。
     * 默认实现为空，子类可覆盖以实现具体逻辑。
     *
     * @param state 当前AI会话状态
     */
    public void prepareScene(AISession state) {
        // 默认无操作
    }
	public void onload(AISession state) {
		this.provideInitial(state);
	}

	/**
	 * 处理应用自定义的上行帧。
	 * <p>公共协议不认识的帧会转到这里；默认忽略，子类可按需处理。</p>
	 *
	 * @param state 当前会话
	 * @param frame 已解析的上行帧（一定带 type）
	 */
	public void onAppFrame(AISession state, JsonObject frame) {
	}

	/** 生成主回复时的默认思考档位，null 表示默认关闭。 */
	protected ReasoningStrength defaultReplyStrength() {
		return null;
	}

	/** 构建主回复请求，应用默认值与会话自定义设置均参与推理参数解析。 */
	protected Builder replyRequest(AISession state) {
		return applyDefaultReplyStrength(AIRequest.builder(state));
	}

	private Builder applyDefaultReplyStrength(Builder builder) {
		ReasoningStrength strength = defaultReplyStrength();
		return strength == null ? builder : builder.strength(strength);
	}

	/** 取得关闭自定义时主回复实际采用的思考设置，包含旧模型标识中的思考参数。 */
	public ThinkingSettings getDefaultThinking(AISession state, String modelHint) {
		AIRequest request = applyDefaultReplyStrength(AIRequest.builder(state.user)).modelHint(modelHint).build();
		return new ThinkingSettings(false, request.category == ModelCategory.REASONING, request.strength);
	}

	/**
	 * 本应用是否包含朗读（语音合成）服务。
	 * <p>
	 * 用于前端决定是否展示朗读入口：与语音服务当前是否在线无关，只看应用是否实现了
	 * {@link #generateVoice(AISession, String, String)}。默认没有语音能力，需要朗读的
	 * 应用应同时覆写本方法和 {@link #generateVoice(AISession, String, String)}。
	 * </p>
	 *
	 * @return 包含朗读服务时返回 true
	 */
	public boolean supportsVoice() {
		return false;
	}
	/**
	 * 是否按说话人分别配置音色（例如世界演出：每个角色一份音色，旁白没有音色）。
	 * <p>为 {@code true} 时，前端朗读入口不再要求助手角色本身配置音色。</p>
	 *
	 * @return 按说话人分音色时返回 true
	 */
	public boolean usesPerSpeakerVoice() {
		return false;
	}

	/**
	 * 按说话人分音色的应用提供的“可切换语音模型的人名”列表。
	 * <p>
	 * 世界演出等应用的角色随世界/存档变化，而语音后端配置（{@code local-voice.json}、
	 * {@code save/mimovoice/}、{@code volcano-voice.json}）里可能有其它世界或其它存档的角色；
	 * 覆写本方法按当前会话返回真实存在的角色名，前端就只展示这些人的模型选择。
	 * </p>
	 * <p>
	 * 默认返回 {@code null}，表示不做限定，沿用语音后端已配置的全部人名。
	 * </p>
	 *
	 * @param state 当前会话
	 * @return 人名列表；{@code null} 表示不限定
	 */
	public List<String> listVoiceSpeakers(AISession state) {
		return null;
	}
	public CompletableFuture<Boolean> generateVoice(AISession state,String orgText,String audioId){
		return CompletableFuture.completedFuture(false);
	}
}
