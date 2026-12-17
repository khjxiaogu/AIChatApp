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

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.llm.ToolData;
import com.khjxiaogu.aiwuxia.llm.ToolProvider;
import com.khjxiaogu.aiwuxia.llm.ToolResult;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallContext;
import com.khjxiaogu.aiwuxia.utils.JsonConfig;

/**
 * 代码探索子agent的工具集：把子agent会话的创建、投递、进度读取与归档暴露给主 agent。
 * <p>
 * 工具与 {@link CodeExploreManager} 一一对应，推荐流程：
 * </p>
 * <ol>
 *   <li>{@code explore_sessions} 看有没有现成会话；</li>
 *   <li>{@code explore_create} 建一个会话，可选直接投递首条任务；</li>
 *   <li>{@code explore_send} 向已有会话追加任务；</li>
 *   <li>{@code explore_latest} 用返回的 {@code cursor} 增量读取进展；</li>
 *   <li>不用了 {@code explore_archive} 归档。</li>
 * </ol>
 * <p>
 * <b>轮次结束通知</b>：{@code explore_create} / {@code explore_send} 声明为 async 工具，返回的
 * future 在子agent 本轮结束时完成；{@code ToolCallContext} 自动把它登记成 {@code ToolTask}，
 * 父会话会收到异步任务通知（QQ 连接器据此触发新一轮 AI），没有关闭开关。
 * </p>
 */
public class CodeExploreMcp implements ToolProvider {

	/** 列举会话。 */
	public static final String TOOL_SESSIONS = "explore_sessions";
	/** 创建会话。 */
	public static final String TOOL_CREATE = "explore_create";
	/** 投递消息。 */
	public static final String TOOL_SEND = "explore_send";
	/** 读取进展。 */
	public static final String TOOL_LATEST = "explore_latest";
	/** 归档会话。 */
	public static final String TOOL_ARCHIVE = "explore_archive";

	/** 工具参数里等待秒数的上限，与项目里其它工具保持一致。 */
	private static final int MAX_WAIT_SECONDS = 25;

	private final CodeExploreManager manager;

	/**
	 * 创建工具集。
	 *
	 * @param manager 会话管理器
	 */
	public CodeExploreMcp(CodeExploreManager manager) {
		if (manager == null) {
			throw new IllegalArgumentException("manager 不能为 null");
		}
		this.manager = manager;
	}

	/** 底层管理器。 */
	public CodeExploreManager getManager() {
		return manager;
	}

	@Override
	public String getName() {
		return "代码探索子agent";
	}

	@Override
	public Collection<ToolData> getTools() {
		List<ToolData> tools = new ArrayList<>(5);
		tools.add(sessionsTool());
		tools.add(createTool());
		tools.add(sendTool());
		tools.add(latestTool());
		tools.add(archiveTool());
		return tools;
	}

	// ==================== 工具定义 ====================

	private ToolData sessionsTool() {
		return new ToolData.Builder(TOOL_SESSIONS,
				"列举代码探索子agent会话：返回 session_id、显示名、状态（idle/running/error/archived）、"
						+ "isolated/ref/commit（隔离工作区的版本）、已完成轮次、最后活动时间与首条任务预览。"
						+ "先看这里，避免重复创建会话。")
				.putOptionalParam("status", "筛选：all（默认）、active（未归档）、running、idle、error、archived。", "状态")
				.putOptionalParam("limit", "最多返回多少条，默认 50，最大 200。", "数量")
				.toolText((params, output, context) -> listSessions(params))
				.build();
	}

	private ToolData createTool() {
		return new ToolData.Builder(TOOL_CREATE,
				"创建一个代码探索子agent会话；可以同时投递首条任务。子agent 只有 read / grep / glob "
						+ "与一组只读 git 工具，会自己探索工作区并返回带文件路径与行号的结论。"
						+ "不需要在创建时指定项目：子agent 用普通路径 /workspace/<目录>/... 访问所有已配置项目；"
						+ "第一次访问某个目录时才 clone/fetch 并分配最新 commit 的 worktree。"
						+ "首轮会把可用项目及介绍发给子agent。7 天未使用的会话会被自动归档。"
						+ "传 ref 可让所有项目按指定版本建 worktree（此时不 fetch）。"
						+ "这是异步工具：省略 task 时同步返回 session_id；带 task 时任务在后台执行，"
						+ "工具立即返回“任务已创建”，本轮结束系统会把结果和 session_id 作为通知发给父会话。")
				.putOptionalParam("label", "会话显示名，例如“查登录流程”；省略时自动生成。", "显示名")
				.putOptionalParam("task", "创建后立即投递的首条任务；省略时只建一个空闲会话。", "首条任务")
				.putOptionalParam("ref", "显式指定分支/标签/提交（如 main、v1.0、HEAD~2）；"
						+ "省略表示每个项目各自 fetch 最新。隔离工作区只包含已提交内容，按 commit 复用。", "版本")
				.async()
				.orderSensitive()
				.tool((params, output, context) -> createSession(params, context))
				.build();
	}

	private ToolData sendTool() {
		return new ToolData.Builder(TOOL_SEND,
				"向已有的代码探索子agent会话追加一条消息（新任务或追问）。会话正在跑时消息会排队，"
						+ "本轮结束后按投递顺序继续；被归档的会话不接受新消息。"
						+ "这是异步工具：投递后立即返回“任务已创建”，本轮结束系统会把结果和 session_id "
						+ "作为通知发给父会话。"
						+ "子agent 的回答尽量简短并带文件路径/行号，适合追问“为什么”“再看另一处”。")
				.putParam("session_id", "目标会话 id，来自 explore_sessions 或 explore_create。", "会话")
				.putParam("message", "要投递的任务或追问正文。", "消息")
				.async()
				.orderSensitive()
				.tool((params, output, context) -> sendMessage(params, context))
				.build();
	}

	private ToolData latestTool() {
		return new ToolData.Builder(TOOL_LATEST,
				"增量读取子agent会话的最新进展。把上次返回的 cursor 作为 since；没有新事件且 "
						+ "only_if_changed 不为 false 时只返回 unchanged，不会重复灌入旧内容。"
						+ "items 里 kind=user 是任务、round_start 是轮次开始、tool 是子agent的工具调用、"
						+ "assistant 是最终回答、round_end 是轮次结束、error 是错误。"
						+ "running=true 时还会返回 partial（当前正在生成的正文）。"
						+ "子agent 仍在跑时可以传 wait_seconds 做长轮询（最多 25 秒）。")
				.putParam("session_id", "目标会话 id。", "会话")
				.putOptionalParam("since", "上次返回的 cursor（事件序号）；省略时返回最近的 max_items 条。", "游标")
				.putOptionalParam("max_items", "本次最多返回多少条事件，默认 20，最大 100。", "条数")
				.putOptionalParam("only_if_changed", "没有新事件时是否只返回 unchanged，默认 true。", "仅变更时返回")
				.putOptionalParam("wait_seconds", "可选：长轮询等待新事件的秒数（0-25），默认 0。", "等待秒数")
				.toolText((params, output, context) -> latest(params))
				.build();
	}

	private ToolData archiveTool() {
		return new ToolData.Builder(TOOL_ARCHIVE,
				"归档一个代码探索子agent会话：停止接受新任务、清空排队、中断正在生成的轮次，"
						+ "并释放它的隔离工作区（引用计数归零后进入空闲缓存或删除）；"
						+ "已保存的对话与进度事件仍可用 explore_sessions / explore_latest 读取。归档是幂等的。")
				.putParam("session_id", "要归档的会话 id。", "会话")
				.toolText((params, output, context) -> archive(params))
				.build();
	}

	// ==================== 实现 ====================

	/** 列举会话。 */
	private String listSessions(String params) {
		JsonObject json = json(params);
		String filter = JsonConfig.getNonBlankString(json, "status");
		if (filter == null) {
			filter = "all";
		}
		final String normalized = filter.trim().toLowerCase();
		if (!"all".equals(normalized) && !"active".equals(normalized) && !"running".equals(normalized)
				&& !"idle".equals(normalized) && !"error".equals(normalized) && !"archived".equals(normalized)) {
			return error("无法识别的 status：" + filter + "（可用 all / active / running / idle / error / archived）");
		}
		int limit = clamp(JsonConfig.getInt(json, "limit", 50), 1, 200);
		JsonArray array = new JsonArray();
		int matched = 0;
		boolean truncated = false;
		for (CodeExploreSession session : manager.list()) {
			if (!matchesFilter(session, normalized)) {
				continue;
			}
			if (matched >= limit) {
				truncated = true;
				break;
			}
			array.add(session.snapshot());
			matched++;
		}
		JsonObject out = new JsonObject();
		out.addProperty("ok", true);
		out.addProperty("count", matched);
		out.addProperty("active", manager.activeCount());
		// 让父 agent 知道 explore_create 可以用哪些 project 名
		JsonArray projects = new JsonArray();
		for (CodeExploreConfig.Project project : manager.getConfig().getProjects()) {
			JsonObject item = new JsonObject();
			item.addProperty("name", project.getName());
			// 只暴露映射后的普通路径，不把宿主机真实目录告诉模型
			item.addProperty("cwd", manager.getConfig().getMountRoot() + "/" + project.getName());
			projects.add(item);
		}
		out.add("projects", projects);
		if (truncated) {
			out.addProperty("truncated", true);
			out.addProperty("notice", "还有会话未显示；用 limit 或 status 缩小范围。");
		}
		out.add("sessions", array);
		return out.toString();
	}

	private static boolean matchesFilter(CodeExploreSession session, String filter) {
		if ("all".equals(filter)) {
			return true;
		}
		if ("active".equals(filter)) {
			return session.getStatus() != CodeExploreSession.Status.ARCHIVED;
		}
		if ("running".equals(filter)) {
			return session.isRunning();
		}
		if ("idle".equals(filter)) {
			return session.getStatus() == CodeExploreSession.Status.IDLE;
		}
		if ("error".equals(filter)) {
			return session.getStatus() == CodeExploreSession.Status.ERROR;
		}
		return session.getStatus() == CodeExploreSession.Status.ARCHIVED;
	}

	/** 创建会话，可选投递首条任务；带任务时返回轮次结束 future，由异步工具机制通知。 */
	private CompletableFuture<ToolResult> createSession(String params, ToolCallContext context) {
		JsonObject json = json(params);
		String task = JsonConfig.getNonBlankString(json, "task");
		CodeExploreSession session;
		try {
			session = manager.create(JsonConfig.getNonBlankString(json, "label"),
					JsonConfig.getNonBlankString(json, "ref"));
		} catch (IllegalArgumentException ex) {
			return CompletableFuture.completedFuture(ToolResult.text(error(ex.getMessage())));
		} catch (IllegalStateException ex) {
			return CompletableFuture.completedFuture(ToolResult.text(error(ex.getMessage())));
		}
		if (session == null) {
			return CompletableFuture.completedFuture(ToolResult.text(
					error(manager.isClosed() ? "代码探索管理器已关闭" : "活跃会话已达上限，请先归档不用的会话")));
		}
		if (task == null) {
			JsonObject created = session.snapshot();
			created.addProperty("ok", true);
			created.addProperty("created", true);
			created.addProperty("notice", "会话已创建；用 explore_send 投递任务，或直接用 explore_create 时带 task。");
			return CompletableFuture.completedFuture(ToolResult.text(created.toString()));
		}
		// 异步工具：future 在本轮结束时完成，ToolCallContext 自动登记 ToolTask 并通知父会话
		return session.submit(task, false);
	}

	/** 向已有会话投递消息。 */
	private CompletableFuture<ToolResult> sendMessage(String params, ToolCallContext context) {
		JsonObject json = json(params);
		String sessionId = JsonConfig.getNonBlankString(json, "session_id");
		String message = JsonConfig.getNonBlankString(json, "message");
		if (sessionId == null) {
			return CompletableFuture.completedFuture(ToolResult.text(error("缺少 session_id")));
		}
		if (message == null) {
			return CompletableFuture.completedFuture(ToolResult.text(error("缺少 message")));
		}
		CodeExploreSession session = manager.get(sessionId);
		if (session == null) {
			return CompletableFuture.completedFuture(ToolResult.text(error("没有找到会话：" + sessionId)));
		}
		if (session.getStatus() == CodeExploreSession.Status.ARCHIVED) {
			return CompletableFuture.completedFuture(ToolResult.text(error("会话已归档，不能再投递消息：" + sessionId)));
		}
		// 异步工具：future 在本轮结束时完成，ToolCallContext 自动登记 ToolTask 并通知父会话
		return session.submit(message, false);
	}

	/** 读取进展。 */
	private String latest(String params) {
		JsonObject json = json(params);
		String sessionId = JsonConfig.getNonBlankString(json, "session_id");
		if (sessionId == null) {
			return error("缺少 session_id");
		}
		CodeExploreSession session = manager.get(sessionId);
		if (session == null) {
			return error("没有找到会话：" + sessionId);
		}
		Long since = JsonConfig.getLongOrNull(json, "since");
		int maxItems = clamp(JsonConfig.getInt(json, "max_items", 20), 1, 100);
		boolean onlyIfChanged = JsonConfig.getBool(json, "only_if_changed", true);
		int wait = clamp(JsonConfig.getInt(json, "wait_seconds", 0), 0, MAX_WAIT_SECONDS);
		if (wait > 0 && since != null) {
			session.awaitChange(since, wait * 1000L);
		}
		return session.latest(since, maxItems, onlyIfChanged).toString();
	}

	/** 归档会话。 */
	private String archive(String params) {
		JsonObject json = json(params);
		String sessionId = JsonConfig.getNonBlankString(json, "session_id");
		if (sessionId == null) {
			return error("缺少 session_id");
		}
		CodeExploreSession session = manager.get(sessionId);
		if (session == null) {
			return error("没有找到会话：" + sessionId);
		}
		boolean changed = session.archive();
		JsonObject out = session.snapshot();
		out.addProperty("ok", true);
		out.addProperty("archived", true);
		out.addProperty("changed", changed);
		out.addProperty("notice", changed ? "会话已归档，不再接受新任务；历史仍可读取。"
				: "会话原本就已归档。");
		return out.toString();
	}

	// ==================== 参数与 JSON ====================

	private static JsonObject json(String params) {
		if (params == null || params.trim().isEmpty()) {
			return new JsonObject();
		}
		try {
			JsonElement element = JsonParser.parseString(params);
			return element != null && element.isJsonObject() ? element.getAsJsonObject() : new JsonObject();
		} catch (RuntimeException ex) {
			return new JsonObject();
		}
	}

	private static String error(String message) {
		JsonObject out = new JsonObject();
		out.addProperty("ok", false);
		out.addProperty("error", message);
		return out.toString();
	}

	private static int clamp(int value, int min, int max) {
		return Math.max(min, Math.min(max, value));
	}

	private static String describe(Throwable t) {
		Throwable cause = t;
		while (cause.getCause() != null && cause.getCause() != cause) {
			cause = cause.getCause();
		}
		String text = cause.getMessage();
		return text == null || text.isEmpty() ? cause.getClass().getSimpleName() : text;
	}
}
