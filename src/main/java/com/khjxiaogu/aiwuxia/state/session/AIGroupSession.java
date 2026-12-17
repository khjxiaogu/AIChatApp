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

import java.io.File;
import java.text.DateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.google.gson.JsonObject;
import com.khjxiaogu.aiwuxia.apps.AICodexAgentMain;
import com.khjxiaogu.aiwuxia.apps.AIApplication;
import com.khjxiaogu.aiwuxia.llm.AIOutput;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolTask;
import com.khjxiaogu.aiwuxia.mcp.AgentPingMcp;
import com.khjxiaogu.aiwuxia.mcp.CrontabMcp;
import com.khjxiaogu.aiwuxia.state.ISaveData;
import com.khjxiaogu.aiwuxia.state.Role;
import com.khjxiaogu.aiwuxia.state.history.HistoryWriteContext;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContent;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContents;
import com.khjxiaogu.aiwuxia.state.history.message.MutableMessageContents;
import com.khjxiaogu.aiwuxia.state.history.message.PlainText;
import com.khjxiaogu.aiwuxia.state.history.message.ToolCallContent;

public class AIGroupSession extends AISession {
	/** 会话标题在会话 extra 里的键。 */
	private static final String TITLE_KEY = "chatTitle";
	/** 待写入对话历史的一条群消息批次。 */
	private static class QueuedMessage {
		final boolean important;
		final List<Supplier<MessageContent>> getter;
		/** 协议消息 id，用于撤回时从缓冲区移除，可为 null。 */
		final String messageId;

		QueuedMessage(boolean important, List<Supplier<MessageContent>> getter) {
			this(null, important, getter);
		}

		QueuedMessage(String messageId, boolean important, List<Supplier<MessageContent>> getter) {
			this.messageId = messageId;
			this.important = important;
			this.getter = getter;
		}
	}
	public JsonObject config;
	/** 会话所属的聊天/群标识；平台适配器与配置里统一用字符串表示。 */
	public String groupId;
	/** 机器人自身的账号标识。 */
	public String botId;
	List<QueuedMessage> important=new ArrayList<>();
	ArrayDeque<QueuedMessage> messageQueue=new ArrayDeque<>();
	public StringBuilder lastReasoner;
	public Consumer<StringBuilder> reasonerConsumer;
	private StringBuilder lastState=new StringBuilder();
	public File saveData;
	public boolean outputReaonser;
	public boolean outputPrice;
	/** 最近一条有效群消息的发送者账号 id，用于工具审核时告诉管理员是谁触发的。 */
	public volatile String lastSpeakerId;
	/** 最近一条有效群消息的发送者昵称/群名片，可能为空。 */
	public volatile String lastSpeakerName = "";
	/** 会话处理工具附件的入口，由聊天连接器注入；工具本身不直接发送消息。 */
	private volatile Consumer<MessageContent> toolAttachmentHandler;
	/** 异步工具任务完成后的会话入口，由聊天连接器注入，用于写入通知并触发下一轮。 */
	private volatile Consumer<ToolTask> toolTaskCompletionHandler;
	public AIGroupSession(String user, ISaveData data,File saveData, AIApplication aiapp,JsonObject config) {
		super(user, data, aiapp);
		this.groupId=config.get("groupId").getAsString();
		this.botId=config.get("botId").getAsString();
		if(config.has("hasReaonser"))
		this.outputReaonser=config.get("hasReaonser").getAsBoolean();
		if(config.has("hasPrice"))
		this.outputPrice=config.get("hasPrice").getAsBoolean();
		this.config=config;
		this.saveData=saveData;
	}
	Object queueLock=new Object();
	Object statusLock=new Object();
	public void addStatus(String msg) {
		synchronized(statusLock) {
			lastState.append(msg);
		}
	}
	public String getAndClearStatus() {
		synchronized(statusLock) {
			String ret=lastState.toString();
			lastState=new StringBuilder();
			return ret;
		}
	}

	/**
	 * 异步任务开始时的会话钩子。
	 * <p>
	 * 个人 agent 模式下把「任务已开始」也记进上下文：这样所有会话（包括自动创建的私聊会话）
	 * 都能感知到自己名下的任务状态变化，而不只是结束那一刻（失败由 {@link #notifyToolStatus} 记录）。
	 * </p>
	 *
	 * @param task 新任务
	 */
	@Override
	protected void handleToolTaskCreated(com.khjxiaogu.aiwuxia.llm.toolcall.ToolTask task) {
		if (!isPersonalMode() || task == null) {
			return;
		}
		addStatus("<tool name=\"" + task.getToolName() + "\" task_id=\"" + task.getId()
				+ "\" status=\"running\">任务已开始</tool>");
	}

	/** 会话是否处于个人 agent 模式（配置项 {@code personal}）。 */
	public boolean isPersonalMode() {
		return config != null && config.has("personal") && !config.get("personal").isJsonNull()
				&& config.get("personal").isJsonPrimitive() && config.get("personal").getAsBoolean();
	}

	/**
	 * 是否人格 agent 会话。
	 * <p>
	 * 多 agent 架构可以在用户与现有 agent 之间插入人格层；人格会话共享群/私聊标识，
	 * 但不能被当成普通 agent 参与列举、移交或审批路由。基类返回 {@code false}，
	 * 由人格会话覆盖。
	 * </p>
	 *
	 * @return true 表示人格会话
	 */
	public boolean isPersonaSession() {
		return false;
	}

	/**
	 * 设置工具附件处理器（由聊天连接器注入）。
	 *
	 * @param handler 附件处理器，null 表示不发送附件
	 */
	public void setToolAttachmentHandler(Consumer<MessageContent> handler) {
		this.toolAttachmentHandler = handler;
	}

	/**
	 * 设置异步工具任务完成处理器（由聊天连接器注入）。
	 *
	 * @param handler 任务完成处理器，null 表示使用默认状态通知
	 */
	public void setToolTaskCompletionHandler(Consumer<ToolTask> handler) {
		this.toolTaskCompletionHandler = handler;
	}

	@Override
	protected void handleToolAttachment(MessageContent content) {
		Consumer<MessageContent> handler = toolAttachmentHandler;
		if (handler != null) {
			handler.accept(content);
		}
	}

	@Override
	protected void notifyToolStatus(String tool, String message, boolean success) {
		addStatus("<tool name=\"" + tool + "\" status=\"" + (success ? "success" : "failed") + "\">" + message
				+ "</tool>");
	}

	@Override
	protected void handleToolTaskCompleted(ToolTask task) {
		Consumer<ToolTask> handler = toolTaskCompletionHandler;
		if (handler != null) {
			handler.accept(task);
			return;
		}
		super.handleToolTaskCompleted(task);
	}
    /**
     * 思维链写入钩子。
     * <p>
     * 内容由 {@link HistoryWriteContext} 写进本轮记录；需要向群聊输出思维链时在这里
     * 累积到 {@link #lastReasoner}，供 {@link #printReasoning()} 下发。
     * </p>
     */
    @Override
    protected void onReasonerAppend(MessageContent current) {
        if(outputReaonser) {
        	if(lastReasoner==null)
	        	lastReasoner = new StringBuilder();
        	if(current instanceof PlainText)
        		lastReasoner.append(current.toText());
        }
    }
	public void addMessage(List<Supplier<MessageContent>> msg,boolean important) {
		addMessage(null, msg, important);
	}

	/**
	 * 追加一条待处理消息批次，并记录协议消息 id。
	 *
	 * @param messageId 协议消息 id，可为 null；撤回时用它从缓冲区移除
	 * @param msg       消息内容
	 * @param important 是否重要（超过队列上限时保留）
	 */
	public void addMessage(String messageId, List<Supplier<MessageContent>> msg, boolean important) {
		synchronized(queueLock) {
			messageQueue.add(new QueuedMessage(messageId, important, msg));
			if(messageQueue.size()>10) {
				QueuedMessage ctx=messageQueue.pollFirst();
				if(ctx.important)
					this.important.add(ctx);
			}
		}
	}

	/**
	 * 是否显式发送模式：正文不自动发出，必须调用 send_group / send_private 等工具。
	 * <p>
	 * 配置了 {@code explicitSend} 时以配置为准；否则 codex agent 默认开启，其它 agent 默认关闭。
	 * </p>
	 *
	 * @return true 表示显式发送
	 */
	public boolean isExplicitSend() {
		if (config != null && config.has("explicitSend") && !config.get("explicitSend").isJsonNull()) {
			try {
				return config.get("explicitSend").getAsBoolean();
			} catch (RuntimeException ignored) {
				// 配置写错时按应用类型判断
			}
		}
		return getAiapp() instanceof AICodexAgentMain;
	}

	/**
	 * 只保留最近 N 条待处理消息（公屏上下文默认只保留最近 10 条）。
	 *
	 * @param max 最大条数
	 */
	public void trimQueue(int max) {
		if (max <= 0) {
			return;
		}
		synchronized (queueLock) {
			while (important.size() + messageQueue.size() > max) {
				if (!important.isEmpty()) {
					important.remove(0);
				} else {
					messageQueue.pollFirst();
				}
			}
		}
	}

	/**
	 * 撤回时从待处理缓冲区移除一条消息（已经交给 AI 的不处理）。
	 *
	 * @param messageId 协议消息 id
	 * @return true 表示确实移除了
	 */
	public boolean removeQueuedMessage(String messageId) {
		if (messageId == null || messageId.isEmpty()) {
			return false;
		}
		synchronized (queueLock) {
			boolean removed = false;
			java.util.Iterator<QueuedMessage> iterator = messageQueue.iterator();
			while (iterator.hasNext()) {
				if (messageId.equals(iterator.next().messageId)) {
					iterator.remove();
					removed = true;
				}
			}
			iterator = important.iterator();
			while (iterator.hasNext()) {
				if (messageId.equals(iterator.next().messageId)) {
					iterator.remove();
					removed = true;
				}
			}
			return removed;
		}
	}
	public MessageContents getPrompt() {
		// 先把监听器（例如 doclib 的待注入通知）放进消息队列，再开始组装 prompt。
		fireBeforePrompt();
		MutableMessageContents content;
		synchronized(queueLock) {
	        DateFormat formatter = DateFormat.getDateTimeInstance();
			content=new MutableMessageContents("<system>当前时间："+formatter.format(new Date())+"，注意遵守系统提示词和系统规则，不要声称自己关机了或者累了，全程使用中文对话。</system>\n");
			for(QueuedMessage cctx:important) {
				for(Supplier<MessageContent> cmsg:cctx.getter)
					content.add(cmsg.get());
			}
			important.clear();
			while(true) {
				QueuedMessage msg=messageQueue.pollFirst();
				if(msg==null)break;
				for(Supplier<MessageContent> cmsg:msg.getter)
					content.add(cmsg.get());
			}
		}
		return content;
	}
	public void printReasoning() {
		if(lastReasoner!=null&&outputReaonser&&reasonerConsumer!=null)
			reasonerConsumer.accept(lastReasoner);

		lastReasoner=null;
	}
	@Override
	public void onToolcall(ToolCallContent content) {
		printReasoning();
	}

	/**
	 * 会话是否还没有标题（群聊会话没有 {@code chats.brief}，标题存在会话 extra 里）。
	 * <p>
	 * 人格会话是内部中间层，不单独生成标题：它们与所属 agent 共享群/私聊标识，
	 * 多一次廉价调用没有展示价值。
	 * </p>
	 */
	@Override
	public boolean needsChatTitle() {
		if (isPersonaSession()) {
			return false;
		}
		String title = getChatTitle();
		return title == null || title.trim().isEmpty();
	}

	/**
	 * 会话标题。
	 * <p>
	 * 与 {@code chats.brief} 无关：群聊会话不在聊天库里，标题只随会话存档持久化，
	 * 不会进入模型上下文、历史或摘要。
	 * </p>
	 *
	 * @return 已生成的标题；没有时返回 null
	 */
	public String getChatTitle() {
		return getExtra().get(TITLE_KEY);
	}

	/**
	 * 写入会话标题（随会话存档一起保存）。
	 *
	 * @param title 标题文本；null 或空白忽略
	 */
	public void setChatTitle(String title) {
		if (title == null || title.trim().isEmpty()) {
			return;
		}
		getExtra().put(TITLE_KEY, title.trim());
	}

	/**
	 * 轮末收尾：本轮顺带生成的标题写进会话存档。
	 * <p>
	 * 必须在父类把 {@code currentOutput} 清空之前读：标题在流结束时（{@code endContent}）
	 * 才写好，所以这里是最早能拿到完整标题的时机。
	 * </p>
	 */
	@Override
	public void onGenComplete() {
		if (needsChatTitle()) {
			AIOutput output = getCurrentOutput();
			String title = output == null ? null : output.getTitle();
			if (title != null && !title.trim().isEmpty()) {
				setChatTitle(title);
				System.out.println("[聊天] 会话标题已生成：" + title.trim());
			}
		}
		super.onGenComplete();
	}

	@Override
	public void close() {
		// 注销角色呼叫与定时触发绑定，避免静态表继续持有已关闭的会话
		AgentPingMcp.unregister(getRoleName(Role.ASSISTANT), this);
		CrontabMcp.unregister(botId, this);
		super.close();
	}
}
