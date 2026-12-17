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
package com.khjxiaogu.aiwuxia.subagent;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.khjxiaogu.aiwuxia.llm.AIOutput;
import com.khjxiaogu.aiwuxia.llm.AIRequest;
import com.khjxiaogu.aiwuxia.llm.LLMConnector;
import com.khjxiaogu.aiwuxia.llm.ToolResult;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallEvent;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallManager;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallState;
import com.khjxiaogu.aiwuxia.state.Role;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContent;
import com.khjxiaogu.aiwuxia.utils.MessageReader;

/**
 * 一个代码探索子agent会话。
 * <p>
 * 会话拥有自己的对话记录（只保存每轮的“任务 + 最终回答”，工具往返不跨轮保留）、进度事件流
 * （{@code seq} 单调递增，供 {@code explore_latest} 增量读取）与一个串行轮次队列：同一时刻最多
 * 跑一轮，运行期间投递的消息排队，轮次结束后按 FIFO 依次执行。
 * </p>
 * <p>
 * <b>轮次结束通知</b>：每次投递返回一个 {@link CompletableFuture}，在对应轮次结束时完成。
 * 工具层把它声明成异步工具后，{@link ToolCallManager} 会登记为后台任务，并在完成时把结果作为
 * 新消息交给父会话；父会话（QQ 连接器）据此触发新一轮 AI，实现“一轮结束时通知 agent”。
 * </p>
 */
public final class CodeExploreSession {

	/** 会话状态。 */
	public enum Status {
		/** 空闲，可以继续投递任务。 */
		IDLE,
		/** 正在执行一轮。 */
		RUNNING,
		/** 最近一轮失败；仍可继续投递。 */
		ERROR,
		/** 已归档；不再接受新任务。 */
		ARCHIVED
	}

	private final String id;
	private final CodeExploreConfig config;
	private final Executor executor;
	/** 会话级的项目访问表（普通路径 /workspace/<name>/...）。 */
	private final CodeExploreProjectAccess projects;
	/** 保证项目访问表只关闭一次。 */
	private final java.util.concurrent.atomic.AtomicBoolean projectsClosed = new java.util.concurrent.atomic.AtomicBoolean();
	private final Object lock = new Object();

	/** 跨轮保留的对话（只含 user / assistant 文本）。 */
	private final List<Turn> transcript = new ArrayList<>();
	/** 当前保留的对话字符数（用于裁剪）。 */
	private int transcriptChars;

	/** 进度事件（环形裁剪到 config.eventMaxCount）。 */
	private final List<Event> events = new ArrayList<>();
	/** 已分配的最大事件序号。 */
	private long lastSeq;

	/** 等待执行的轮次。 */
	private final Deque<Submission> queue = new ArrayDeque<>();
	/** 正在执行的轮次（用于在等待超时后补开通知）。 */
	private Submission currentSubmission;
	/** 是否有 worker 正在跑。 */
	private boolean running;

	private Status status = Status.IDLE;
	private String label;
	private String lastUserTask = "";
	private String lastResult = "";
	private String lastReasoning = "";
	private String lastError = "";
	private int rounds;
	private final long createdAt = System.currentTimeMillis();
	private long lastActiveAt = createdAt;
	private long lastSeqChangeAt = createdAt;

	/** 正在生成的输出对象，归档时用它中断。 */
	private AIOutput currentOutput;
	/** 当前轮已生成的正文（实时更新，供 latest 的 partial 字段）。 */
	private final StringBuilder partial = new StringBuilder();
	/** 轮次结束回调；由连接器设置，用于直接通知父会话。 */
	private volatile java.util.function.BiConsumer<CodeExploreSession, String> roundEndListener;

	/**
	 * 创建会话。
	 *
	 * @param id       会话 id
	 * @param label    显示名，可为 null（自动生成）
	 * @param config   配置
	 * @param executor 执行轮次的线程池
	 * @param projects 项目访问表（普通路径 /workspace/&lt;name&gt;/...）
	 */
	CodeExploreSession(String id, String label, CodeExploreConfig config, Executor executor,
			CodeExploreProjectAccess projects) {
		this.id = id;
		this.label = label == null || label.trim().isEmpty() ? "探索会话 " + id : label.trim();
		this.config = config;
		this.executor = executor;
		this.projects = projects;
	}

	/** 设置轮次结束回调；由连接器设置，用于直接通知父会话。 */
	public void setRoundEndListener(java.util.function.BiConsumer<CodeExploreSession, String> listener) {
		this.roundEndListener = listener;
	}

	/** 会话 id。 */
	public String getId() {
		return id;
	}

	/** 显示名。 */
	public String getLabel() {
		synchronized (lock) {
			return label;
		}
	}

	/** 设置显示名；null 或空串忽略。 */
	public void setLabel(String label) {
		if (label == null || label.trim().isEmpty()) {
			return;
		}
		synchronized (lock) {
			this.label = label.trim();
		}
	}

	/** 当前状态。 */
	public Status getStatus() {
		synchronized (lock) {
			return status;
		}
	}

	/** 是否有一轮正在执行。 */
	public boolean isRunning() {
		synchronized (lock) {
			return running;
		}
	}

	/** 已完成的轮次数量。 */
	public int getRounds() {
		synchronized (lock) {
			return rounds;
		}
	}

	/** 最近一轮的最终回答。 */
	public String getLastResult() {
		synchronized (lock) {
			return lastResult;
		}
	}

	/** 最近一次错误。 */
	public String getLastError() {
		synchronized (lock) {
			return lastError;
		}
	}

	/** 创建时间（毫秒）。 */
	public long getCreatedAt() {
		synchronized (lock) {
			return createdAt;
		}
	}

	/** 最后活动时间（毫秒）。 */
	public long getLastActiveAt() {
		synchronized (lock) {
			return lastActiveAt;
		}
	}

	/** 最后一条用户任务。 */
	public String getLastUserTask() {
		synchronized (lock) {
			return lastUserTask;
		}
	}

	/**
	 * 投递一条任务。
	 * <p>会话已归档时返回一个立即失败的 future；运行中则排队，轮次结束按 FIFO 继续。</p>
	 *
	 * @param text 任务正文
	 * @return 在对应轮次结束时完成的 future
	 */
	public CompletableFuture<ToolResult> submit(String text) {
		return submit(text, false);
	}

	/**
	 * 投递一条任务。
	 *
	 * @param text   任务正文
	 * @param notify 本轮结束是否调用 {@link #setRoundEndListener} 通知父会话
	 * @return 在对应轮次结束时完成的 future
	 */
	public CompletableFuture<ToolResult> submit(String text, boolean notify) {
		CompletableFuture<ToolResult> future = new CompletableFuture<>();
		String task = text == null ? "" : text;
		synchronized (lock) {
			if (status == Status.ARCHIVED) {
				future.complete(ToolResult.text(errorJson("会话已归档，不能再投递任务")));
				return future;
			}
			queue.addLast(new Submission(task, future, notify));
			lastUserTask = task;
			lastActiveAt = System.currentTimeMillis();
			if (!running) {
				startNextLocked();
			}
		}
		return future;
	}

	/**
	 * 补开某一轮结束通知（用于 wait_seconds 超时后）。
	 *
	 * @param future 投递时返回的 future
	 * @return 找到对应轮次时返回 true
	 */
	public boolean enableNotify(CompletableFuture<ToolResult> future) {
		synchronized (lock) {
			if (currentSubmission != null && currentSubmission.future == future) {
				currentSubmission.notify = true;
				return true;
			}
			for (Submission submission : queue) {
				if (submission.future == future) {
					submission.notify = true;
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * 归档会话：停止接受新任务、清空排队、中断正在生成的轮次；已保存的对话与事件仍可读取。
	 *
	 * @return true 表示本次真正归档；原本已归档返回 false
	 */
	public boolean archive() {
		List<Submission> dropped;
		AIOutput output;
		boolean wasRunning;
		synchronized (lock) {
			if (status == Status.ARCHIVED) {
				return false;
			}
			status = Status.ARCHIVED;
			dropped = new ArrayList<>(queue);
			queue.clear();
			output = currentOutput;
			wasRunning = running;
			partial.setLength(0);
		}
		for (Submission submission : dropped) {
			submission.future.complete(ToolResult.text(errorJson("会话已归档，任务未执行")));
		}
		addEvent("archive", "会话已归档");
		long now = System.currentTimeMillis();
		synchronized (lock) {
			lastActiveAt = now;
			lock.notifyAll();
		}
		if (output != null) {
			try {
				output.interrupt();
			} catch (Throwable ignored) {
				// 中断失败不影响归档状态
			}
		}
		// 还有一轮在跑时不能删工作区：等 runRound 收尾后再释放，避免读到一半目录被删
		if (!wasRunning) {
			releaseWorkspace();
		}
		return true;
	}

	/**
	 * 释放会话持有的所有项目 worktree（幂等）。
	 * <p>管理器关闭时会统一调用一次。</p>
	 */
	public void releaseWorkspace() {
		if (projects != null && projectsClosed.compareAndSet(false, true)) {
			projects.close();
		}
	}

	/**
	 * 读取增量事件。
	 *
	 * @param since         上次返回的 cursor；null 表示读取最近的 maxItems 条
	 * @param maxItems      本次最多返回的条数
	 * @param onlyIfChanged since 不为 null 且没有新事件时是否只返回 unchanged
	 * @return 进度 JSON
	 */
	public JsonObject latest(Long since, int maxItems, boolean onlyIfChanged) {
		List<Event> selected = new ArrayList<>();
		long cursor;
		boolean unchanged = false;
		String partialText = "";
		Status currentStatus;
		boolean currentRunning;
		String currentResult;
		String currentError;
		String currentLabel;
		synchronized (lock) {
			selected = new ArrayList<>(events);
			cursor = lastSeq;
			currentStatus = status;
			currentRunning = running;
			currentResult = lastResult;
			currentError = lastError;
			currentLabel = label;
			// 读取进展也算“使用”，避免被 7 天自动归档误伤
			lastActiveAt = System.currentTimeMillis();
			if (running && partial.length() > 0) {
				partialText = partial.toString();
			}
		}
		if (since == null) {
			if (selected.size() > maxItems) {
				selected = selected.subList(selected.size() - maxItems, selected.size());
			}
		} else {
			List<Event> newer = new ArrayList<>();
			for (Event event : selected) {
				if (event.seq > since) {
					newer.add(event);
				}
			}
			if (newer.size() > maxItems) {
				newer = newer.subList(0, maxItems);
			}
			selected = newer;
		}
		if (since != null && selected.isEmpty()) {
			unchanged = true;
		}
		JsonObject out = new JsonObject();
		out.addProperty("ok", true);
		out.addProperty("session_id", id);
		out.addProperty("label", currentLabel);
		out.addProperty("status", statusName(currentStatus));
		out.addProperty("running", currentRunning);
		if (unchanged) {
			out.addProperty("unchanged", true);
			out.addProperty("cursor", Math.max(since, cursor));
			if (onlyIfChanged) {
				return out;
			}
		}
		long nextCursor = selected.isEmpty()
				? (since == null ? cursor : since)
				: selected.get(selected.size() - 1).seq;
		out.addProperty("cursor", nextCursor);
		JsonArray items = new JsonArray();
		for (Event event : selected) {
			items.add(event.toJson());
		}
		out.add("items", items);
		out.addProperty("rounds", getRounds());
		if (partialText != null && !partialText.isEmpty()) {
			out.addProperty("partial", truncate(partialText, config.getEventMaxChars()));
		}
		if (currentResult != null && !currentResult.isEmpty()) {
			out.addProperty("last_result", truncate(currentResult, config.getEventMaxChars()));
		}
		if (currentError != null && !currentError.isEmpty()) {
			out.addProperty("last_error", truncate(currentError, config.getEventMaxChars()));
		}
		if (currentRunning) {
			out.addProperty("notice", "子agent仍在执行。可以继续用 explore_latest 带上 cursor 读取进展，"
					+ "或直接用 explore_send 追加消息（会排队到本轮结束后执行）。");
		}
		return out;
	}

	/**
	 * 等待事件序号超过 {@code since}，最多 {@code timeoutMs} 毫秒（上限 25 秒）。
	 *
	 * @param since     上次的 cursor
	 * @param timeoutMs 等待时长
	 */
	public void awaitChange(Long since, long timeoutMs) {
		if (since == null || timeoutMs <= 0) {
			return;
		}
		long deadline = System.currentTimeMillis() + Math.min(timeoutMs, 25000L);
		synchronized (lock) {
			while (lastSeq <= since && System.currentTimeMillis() < deadline) {
				long remaining = deadline - System.currentTimeMillis();
				if (remaining <= 0) {
					break;
				}
				try {
					lock.wait(remaining);
				} catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
					return;
				}
			}
		}
	}

	/** 会话摘要 JSON。 */
	public JsonObject snapshot() {
		JsonObject out = new JsonObject();
		synchronized (lock) {
			out.addProperty("session_id", id);
			out.addProperty("label", label);
			out.addProperty("status", statusName(status));
			out.addProperty("running", running);
			out.addProperty("rounds", rounds);
			out.addProperty("messages", transcript.size());
			out.addProperty("queued", queue.size());
			out.addProperty("created_at", createdAt);
			out.addProperty("last_activity", lastActiveAt);
			out.addProperty("preview", truncate(lastUserTask, 120));
			if (projects != null) {
				JsonArray names = new JsonArray();
				for (CodeExploreConfig.Project project : projects.projects()) {
					names.add(project.getName());
				}
				out.add("projects", names);
			}
			if (lastSeq > 0) {
				out.addProperty("cursor", lastSeq);
			}
			if (lastError != null && !lastError.isEmpty() && status == Status.ERROR) {
				out.addProperty("last_error", truncate(lastError, 300));
			}
		}
		return out;
	}

	// ==================== 轮次执行 ====================

	/** 在持锁状态下启动队列里的下一轮。 */
	private void startNextLocked() {
		if (status == Status.ARCHIVED) {
			running = false;
			List<Submission> dropped = new ArrayList<>(queue);
			queue.clear();
			for (Submission submission : dropped) {
				submission.future.complete(ToolResult.text(errorJson("会话已归档，任务未执行")));
			}
			return;
			}
		Submission next = queue.pollFirst();
		if (next == null) {
			running = false;
			if (status == Status.RUNNING) {
				status = Status.IDLE;
			}
			return;
		}
		running = true;
		status = Status.RUNNING;
		lastActiveAt = System.currentTimeMillis();
		currentSubmission = next;
		final Submission submission = next;
		try {
			executor.execute(new Runnable() {
				@Override
				public void run() {
					runRound(submission);
				}
			});
		} catch (RejectedExecutionException ex) {
			// 管理器已关闭：本轮与后续排队任务都不能再执行，必须把 future 完成，避免父会话一直等
			running = false;
			status = Status.ERROR;
			lastError = "执行线程池已关闭";
			submission.future.complete(ToolResult.text(errorJson(lastError)));
			List<Submission> dropped = new ArrayList<>(queue);
			queue.clear();
			for (Submission queued : dropped) {
				queued.future.complete(ToolResult.text(errorJson(lastError)));
			}
		}
	}

	/** 执行一轮：构建请求、读取流、记录事件与对话、完成 future。 */
	private void runRound(Submission submission) {
		int round;
		synchronized (lock) {
			rounds++;
			round = rounds;
			partial.setLength(0);
		}
		addEvent("round_start", "开始第 " + round + " 轮");
		addEvent("user", submission.text);
		ToolCallManager manager = createToolManager();
		StringBuilder answer = new StringBuilder();
		String reasoning = "";
		Throwable failure = null;
		try {
			AIOutput output = LLMConnector.call(buildRequest(submission.text, manager));
			synchronized (lock) {
				currentOutput = output;
			}
			MessageReader content = output.getContent();
			if (content != null) {
				MessageContent chunk;
				while ((chunk = content.read()) != null) {
					String text = chunk == null ? null : chunk.toText();
					if (text == null || text.isEmpty()) {
						continue;
					}
					answer.append(text);
					synchronized (lock) {
						partial.append(text);
						lastActiveAt = System.currentTimeMillis();
					}
				}
			}
			if (output.getReasoner() != null) {
				reasoning = output.getReasoner().drainAvailableText();
			}
			if (reasoning == null) {
				reasoning = "";
			}
		} catch (Throwable ex) {
			failure = ex;
		}
		String finalText = answer.toString().trim();
		if (finalText.isEmpty()) {
			finalText = failure == null ? "（子agent没有输出文字）" : "";
		}
		long now = System.currentTimeMillis();
		boolean archived;
		synchronized (lock) {
			currentOutput = null;
			partial.setLength(0);
			lastActiveAt = now;
			archived = status == Status.ARCHIVED;
			if (!archived) {
				transcript.add(new Turn(Role.USER, submission.text));
				transcript.add(new Turn(Role.ASSISTANT, finalText));
				transcriptChars += submission.text.length() + finalText.length();
				trimTranscriptLocked();
				lastResult = finalText;
				lastReasoning = reasoning;
				status = failure == null ? Status.IDLE : Status.ERROR;
				if (failure != null) {
					lastError = message(failure);
				} else {
					lastError = "";
				}
			}
		}
		if (failure != null) {
			addEvent("error", message(failure));
		} else {
			addEvent("assistant", finalText);
		}
		addEvent("round_end", "第 " + round + " 轮结束");
		String resultText = roundResult(round, finalText, failure);
		submission.future.complete(ToolResult.text(resultText));
		if (submission.notify) {
			java.util.function.BiConsumer<CodeExploreSession, String> listener = roundEndListener;
			if (listener != null) {
				try {
					listener.accept(this, resultText);
				} catch (Throwable ignored) {
					// 通知失败不能影响会话状态
				}
			}
		}
		boolean archivedNow;
		synchronized (lock) {
			if (currentSubmission == submission) {
				currentSubmission = null;
			}
			running = false;
			startNextLocked();
			archivedNow = status == Status.ARCHIVED;
			lock.notifyAll();
		}
		// 归档发生在本轮执行期间：现在才真正可以安全释放隔离工作区
		if (archivedNow) {
			releaseWorkspace();
		}
	}

	/** 构建本轮请求：系统提示 + 历史对话 + 本轮任务。 */
	private AIRequest buildRequest(String task, ToolCallManager manager) {
		AIRequest.Builder builder = AIRequest.builder("codeExplore")
				.modelHint(config.getModelHint())
				.taskType(AIRequest.TaskType.ANALYSIS)
				.strength(AIRequest.ReasoningStrength.MEDIUM)
				.temperature(0.2f)
				.maxTokens(16384)
				.toolCallManager(manager);
		builder.addHistoryItem(Role.SYSTEM, config.getSystemPrompt());
		boolean firstRound;
		synchronized (lock) {
			firstRound = rounds <= 1;
		}
		if (projects != null) {
			if (firstRound) {
				// 首轮告诉子agent 有哪些项目、各自是做什么的
				builder.addHistoryItem(Role.SYSTEM, projects.describeProjects());
			} else {
				builder.addHistoryItem(Role.SYSTEM,
						"路径使用 " + config.getMountRoot()
								+ "/<目录>/... 访问对应项目；项目列表和介绍见首轮系统消息。");
			}
		}
		synchronized (lock) {
			for (Turn turn : transcript) {
				builder.addHistoryItem(turn.role, turn.text);
			}
		}
		builder.addHistoryItem(Role.USER, task);
		return builder.build();
	}

	/** 每轮独立的工具管理器：只读文件/搜索 + 只读 git，禁止异步，限制工具调用轮次。 */
	private ToolCallManager createToolManager() {
		ToolCallManager manager = new ToolCallManager();
		manager.registerTools(CodeExploreFs.create(projects));
		manager.registerTools(CodeExploreGit.create(projects));
		manager.setMaxRounds(config.getMaxToolRounds());
		manager.setDisableAsyncTasks(true);
		manager.setToolCallListener(this::onToolEvent);
		return manager;
	}

	/** 工具调用终态写入事件流，供父 agent 观察子agent做了什么。 */
	private void onToolEvent(ToolCallEvent event) {
		if (event == null || event.getState() == null || !event.getState().isTerminal()) {
			return;
		}
		String tool = event.getTool();
		if (tool == null || tool.isEmpty()) {
			tool = event.getName();
		}
		StringBuilder text = new StringBuilder();
		text.append(tool == null || tool.isEmpty() ? "工具" : tool).append(' ');
		text.append(stateName(event.getState()));
		String message = event.getMessage();
		if (message != null && !message.isEmpty()) {
			text.append("：").append(message);
		}
		addEvent("tool", text.toString());
	}

	private void trimTranscriptLocked() {
		while (transcriptChars > config.getTranscriptMaxChars() && transcript.size() > 2) {
			Turn removed = transcript.remove(0);
			transcriptChars -= removed.text.length();
		}
	}

	/** 追加一条事件并唤醒等待者。 */
	private long addEvent(String kind, String text) {
		synchronized (lock) {
			lastSeq++;
			events.add(new Event(lastSeq, kind, truncate(text == null ? "" : text, config.getEventMaxChars()),
					System.currentTimeMillis()));
			lastSeqChangeAt = System.currentTimeMillis();
			while (events.size() > config.getEventMaxCount()) {
				events.remove(0);
			}
			lock.notifyAll();
			return lastSeq;
		}
	}

	/** 本轮结束返回给父会话的结果。 */
	private String roundResult(int round, String text, Throwable failure) {
		JsonObject out = new JsonObject();
		out.addProperty("ok", failure == null);
		out.addProperty("session_id", id);
		out.addProperty("label", getLabel());
		out.addProperty("round", round);
		out.addProperty("status", statusName(getStatus()));
		out.addProperty("cursor", lastCursor());
		if (failure == null) {
			out.addProperty("text", truncate(text, config.getEventMaxChars()));
			out.addProperty("notice", "子agent第 " + round + " 轮已结束（系统通知）。不要重复提交同一任务；"
					+ "需要完整过程时用 explore_latest（session_id=" + id + "，since 用 cursor）读取一次。");
		} else {
			out.addProperty("error", truncate(message(failure), config.getEventMaxChars()));
			out.addProperty("notice", "子agent第 " + round + " 轮异常结束（系统通知）。本条不是子agent的回答；"
					+ "请把异常原因告诉用户，必要时用 explore_latest 读取一次过程。");
		}
		return out.toString();
	}

	private long lastCursor() {
		synchronized (lock) {
			return lastSeq;
		}
	}

	private String errorJson(String error) {
		JsonObject out = new JsonObject();
		out.addProperty("ok", false);
		out.addProperty("session_id", id);
		out.addProperty("error", error);
		return out.toString();
	}

	private static String statusName(Status status) {
		if (status == null) {
			return "idle";
		}
		switch (status) {
			case RUNNING:
				return "running";
			case ERROR:
				return "error";
			case ARCHIVED:
				return "archived";
			case IDLE:
			default:
				return "idle";
		}
	}

	private static String stateName(ToolCallState state) {
		if (state == null) {
			return "结束";
		}
		switch (state) {
			case SUCCEEDED:
				return "完成";
			case FAILED:
				return "失败";
			case REJECTED:
				return "被拒绝";
			case CANCELLED:
				return "已取消";
			default:
				return state.name();
		}
	}

	private static String message(Throwable t) {
		Throwable cause = t;
		while (cause.getCause() != null && cause.getCause() != cause) {
			cause = cause.getCause();
		}
		String text = cause.getMessage();
		return text == null || text.isEmpty() ? cause.getClass().getSimpleName() : text;
	}

	private static String truncate(String text, int max) {
		if (text == null) {
			return "";
		}
		if (text.length() <= max) {
			return text;
		}
		return text.substring(0, max) + "…（已截断）";
	}

	/** 一次投递。 */
	private static final class Submission {
		final String text;
		final CompletableFuture<ToolResult> future;
		volatile boolean notify;

		Submission(String text, CompletableFuture<ToolResult> future, boolean notify) {
			this.text = text;
			this.future = future;
			this.notify = notify;
		}
	}

	/** 一条跨轮对话。 */
	private static final class Turn {
		final Role role;
		final String text;

		Turn(Role role, String text) {
			this.role = role;
			this.text = text;
		}
	}

	/** 一条进度事件。 */
	private static final class Event {
		final long seq;
		final String kind;
		final String text;
		final long time;

		Event(long seq, String kind, String text, long time) {
			this.seq = seq;
			this.kind = kind;
			this.text = text;
			this.time = time;
		}

		JsonObject toJson() {
			JsonObject out = new JsonObject();
			out.addProperty("seq", seq);
			out.addProperty("kind", kind);
			out.addProperty("text", text);
			out.addProperty("time", time);
			return out;
		}
	}
}
