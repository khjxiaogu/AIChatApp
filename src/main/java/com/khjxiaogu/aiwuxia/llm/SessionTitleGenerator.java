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
package com.khjxiaogu.aiwuxia.llm;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf;
import com.khjxiaogu.aiwuxia.state.Role;
import com.khjxiaogu.aiwuxia.state.history.HistoryItem;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContents;

/**
 * 会话标题兜底生成。
 * <p>
 * DeepSeek 官方 API 自带 {@code title} 能力（见 {@link AIRequest#title}），但其它提供商没有：
 * 它们的模型管理类在自己的 {@code execute} 里调用 {@link #attach(AIOutput, AIRequest, ModelProvider, String)}，
 * 当请求打开了标题时，用该系列<b>最便宜的模型</b>、<b>关闭思维链</b>、<b>JSON 输出</b> 再发一次
 * 轻量请求，把结果写回同一个 {@link AIOutput#getTitle()}：
 * </p>
 * <ul>
 *   <li><b>主轮次生成完之后才生成标题</b>：流式输出在整轮结束时（{@link AIOutput.StreamedAIOutput#addEndListener(Runnable)}）
 *       才发出标题请求，不与主回答并发；非流式输出在主响应已经返回之后生成；</li>
 *   <li>输入取最近 {@value #ROUNDS} 轮的用户输入与 AI 正文，<b>外加本轮刚产出的正文</b>，
 *       拼成一段文本放进单条 USER 消息；SYSTEM 只放“输出 JSON 标题”的指令；</li>
 *   <li>标题请求的用量会补记到主输出上，计费与统计不会漏掉这次调用。</li>
 * </ul>
 * <p>
 * 生成失败、超时一律按没有标题处理，不影响主回答。
 * </p>
 */
public final class SessionTitleGenerator {

	/** 标题输入包含的轮数（用户输入 + AI 回复为一轮）。 */
	private static final int ROUNDS = 2;
	/** 历史部分的最大字符数。 */
	private static final int MAX_HISTORY_CHARS = 1000;
	/** 本轮正文的最大字符数。 */
	private static final int MAX_ANSWER_CHARS = 400;
	/** 标题输入文本的最大字符数。 */
	private static final int MAX_INPUT_CHARS = 1500;
	/** 标题输出的最大字符数，超出直接截断。 */
	private static final int MAX_TITLE_CHARS = 40;
	/** 标题请求的输出上限（token）。 */
	private static final int MAX_TITLE_TOKENS = 64;
	/** 等待标题结果的秒数上限：拿不到就按没有标题处理。 */
	private static final long TITLE_TIMEOUT_SECONDS = 20;
	/** 标题请求的系统提示：要求只输出 JSON，格式固定。 */
	private static final String SYSTEM_PROMPT = "你是会话标题生成器。根据用户给出的对话内容，生成一个简短、具体的中文标题。"
			+ "只输出 JSON，格式为 {\"title\":\"标题\"}，不要输出任何其它内容。"
			+ "标题不超过 20 个字，不要加引号、句号和换行。";
	/**
	 * 执行标题请求的线程池。
	 * <p>
	 * 与等待池分开：标题请求的调用方会阻塞等待它自己的流式任务，
	 * 两者共用一个池时，池被占满就会“等自己的子任务”而死锁。
	 * </p>
	 */
	private static final ExecutorService REQUEST_EXEC = Executors.newFixedThreadPool(2, r -> {
		Thread t = new Thread(r, "session-title");
		t.setDaemon(true);
		return t;
	});
	/** 等待标题结果的线程池（只负责阻塞等结果，不跑请求）。 */
	private static final ExecutorService WAIT_EXEC = Executors.newFixedThreadPool(2, r -> {
		Thread t = new Thread(r, "session-title-wait");
		t.setDaemon(true);
		return t;
	});

	private SessionTitleGenerator() {
	}

	/**
	 * 给一个输出挂上标题兜底。
	 * <p>
	 * 只在请求打开了 {@link AIRequest#title} 且给了模型提示时生效。标题生成安排在
	 * <b>当前轮次生成完之后</b>：流式输出在流结束回调里生成，非流式输出在主响应返回后生成。
	 * 已经有标题（例如官方原生标题）的输出不会覆盖。
	 * </p>
	 *
	 * @param output    本次请求的输出
	 * @param request   原始请求
	 * @param provider  当前模型提供商：标题请求直接由它执行，不再经过路由器
	 * @param modelHint 该提供商系列里最便宜的模型提示（由各提供商自己决定）
	 */
	public static void attach(AIOutput output, AIRequest request, ModelProvider provider, String modelHint) {
		if (output == null || request == null || provider == null || modelHint == null)
			return;
		if (!request.title)
			return;
		if (output instanceof AIOutput.StreamedAIOutput) {
			AIOutput.StreamedAIOutput streamed = (AIOutput.StreamedAIOutput) output;
			// 轮末才发标题请求：主回答已经生成完，不会和主轮次并发
			streamed.addEndListener(() -> streamed.putTitle(
					generateAndWait(request, provider, modelHint, streamed, streamed.getCapturedText())));
		} else if (output instanceof AIOutput.FilledAIOutput) {
			AIOutput.FilledAIOutput filled = (AIOutput.FilledAIOutput) output;
			if (filled.getTitle() == null)
				filled.setTitle(generateAndWait(request, provider, modelHint, filled, filled.getCapturedText()));
		}
	}

	/** 在等待池上跑一次生成，并给调用方一个有上限的等待。 */
	private static String generateAndWait(AIRequest source, ModelProvider provider, String modelHint,
			AIOutput usageSink, String currentAnswer) {
		Callable<String> job = () -> generate(source, provider, modelHint, usageSink, currentAnswer);
		Future<String> task = WAIT_EXEC.submit(job);
		try {
			return task.get(TITLE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
		} catch (TimeoutException e) {
			task.cancel(true);
			System.out.println("[会话标题] 等待超时，按没有标题处理");
			return null;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return null;
		} catch (ExecutionException e) {
			System.out.println("[会话标题] 生成失败：" + e.getCause());
			return null;
		}
	}

	/**
	 * 生成一个会话标题（在主轮次结束之后调用）。
	 *
	 * @param source        原始请求：从这里取最近两轮的用户输入与 AI 正文
	 * @param provider      执行标题请求的提供商
	 * @param modelHint     该提供商最便宜的模型提示
	 * @param usageSink     标题请求的用量补记到这个输出上，可为 null
	 * @param currentAnswer 本轮刚产出的 AI 正文，可为空
	 * @return 标题；生成失败或没有可用输入时返回 null
	 */
	public static String generate(AIRequest source, ModelProvider provider, String modelHint, AIOutput usageSink,
			String currentAnswer) {
		try {
			String transcript = transcript(source, currentAnswer);
			if (transcript.isEmpty())
				return null;
			AIRequest titleRequest = AIRequest.builder(source.user)
					// 该系列里最便宜的模型（各提供商自己给出提示）
					.modelHint(modelHint)
					// 关闭思维链：标题不需要推理
					.category(AIRequest.ModelCategory.NON_REASONING)
					// JSON 输出：固定 {"title": "..."} 格式
					.format(AIRequest.ResponseFormat.JSON)
					.maxTokens(MAX_TITLE_TOKENS)
					.temperature(0.2f)
					.addHistoryItem(Role.SYSTEM, SYSTEM_PROMPT)
					.addHistoryItem(Role.USER, transcript)
					.build();
			AIOutput output = provider.execute(REQUEST_EXEC, titleRequest);
			String text = output.getContentText();
			// 标题请求本身就是一次真实的模型调用：用量补记到主输出，计费/统计不漏
			if (usageSink != null) {
				for (UsageIntf<?> usage : output.getUsages())
					usageSink.addUsage(usage);
			}
			return parse(text);
		} catch (Throwable t) {
			System.out.println("[会话标题] 生成失败：" + t);
			return null;
		}
	}

	/**
	 * 取最近 {@value #ROUNDS} 轮的用户输入与 AI 正文，拼上本轮刚产出的正文。
	 * <p>
	 * 只保留纯文本（工具调用、附件等跳过）；不足两轮时从第一条用户消息开始。
	 * 行首带 {@code 用户：}/{@code AI：} 标签，便于模型分辨说话人。
	 * </p>
	 *
	 * @param request       原始请求
	 * @param currentAnswer 本轮刚产出的 AI 正文，可为空
	 * @return 拼接后的文本，没有可用内容时返回空字符串
	 */
	private static String transcript(AIRequest request, String currentAnswer) {
		StringBuilder sb = new StringBuilder();
		String historyText = historyTranscript(request);
		if (!historyText.isEmpty())
			sb.append(truncate(historyText, MAX_HISTORY_CHARS));
		String answer = currentAnswer == null ? "" : currentAnswer.trim();
		if (!answer.isEmpty()) {
			if (sb.length() > 0)
				sb.append('\n');
			sb.append("AI：").append(truncate(answer, MAX_ANSWER_CHARS));
		}
		return truncate(sb.toString(), MAX_INPUT_CHARS);
	}

	/** 从历史里取最近两轮的用户输入与 AI 正文。 */
	private static String historyTranscript(AIRequest request) {
		List<HistoryItem> history = request.history;
		if (history == null || history.isEmpty())
			return "";
		int start = -1;
		int users = 0;
		for (int i = history.size() - 1; i >= 0; i--) {
			HistoryItem item = history.get(i);
			if (item == null || item.getRole() != Role.USER)
				continue;
			users++;
			if (users == ROUNDS) {
				start = i;
				break;
			}
		}
		if (start < 0) {
			// 不足两轮：从第一条用户消息开始
			start = history.size();
			for (int i = 0; i < history.size(); i++) {
				HistoryItem item = history.get(i);
				if (item != null && item.getRole() == Role.USER) {
					start = i;
					break;
				}
			}
			if (start >= history.size())
				return "";
		}
		StringBuilder sb = new StringBuilder();
		for (int i = start; i < history.size(); i++) {
			HistoryItem item = history.get(i);
			if (item == null)
				continue;
			Role role = item.getRole();
			if (role != Role.USER && role != Role.ASSISTANT)
				continue;
			MessageContents contents = item.getContextContent();
			if (contents == null)
				continue;
			String text = contents.getPlainText().trim();
			if (text.isEmpty())
				continue;
			if (sb.length() > 0)
				sb.append('\n');
			sb.append(role == Role.USER ? "用户：" : "AI：").append(text);
			if (sb.length() >= MAX_HISTORY_CHARS)
				break;
		}
		return sb.toString();
	}

	/**
	 * 解析模型返回的标题：优先取 JSON 里的 {@code title}，解析不了就按纯文本清洗。
	 *
	 * @param text 模型返回的正文
	 * @return 清洗后的标题；为空时返回 null
	 */
	private static String parse(String text) {
		if (text == null)
			return null;
		String raw = text.trim();
		if (raw.isEmpty())
			return null;
		try {
			JsonElement parsed = JsonParser.parseString(raw);
			if (parsed.isJsonObject()) {
				JsonObject object = parsed.getAsJsonObject();
				if (object.has("title") && object.get("title").isJsonPrimitive()) {
					String title = object.get("title").getAsString();
					if (title != null && !title.trim().isEmpty())
						return clean(title);
				}
			}
		} catch (RuntimeException e) {
			// 不是合法 JSON：按纯文本兜底
		}
		return clean(raw);
	}

	/** 去掉代码围栏、花括号、引号、“标题：”前缀等，并截断到标题长度上限。 */
	private static String clean(String raw) {
		String text = raw == null ? "" : raw.trim();
		if (text.startsWith("```")) {
			int nl = text.indexOf('\n');
			if (nl >= 0)
				text = text.substring(nl + 1);
			int end = text.lastIndexOf("```");
			if (end >= 0)
				text = text.substring(0, end);
			text = text.trim();
		}
		if (text.startsWith("{") && text.endsWith("}"))
			text = text.substring(1, text.length() - 1).trim();
		if (text.startsWith("标题："))
			text = text.substring(3).trim();
		else if (text.startsWith("标题:"))
			text = text.substring(3).trim();
		if (text.length() >= 2 && text.startsWith("\"") && text.endsWith("\""))
			text = text.substring(1, text.length() - 1).trim();
		int nl = text.indexOf('\n');
		if (nl > 0)
			text = text.substring(0, nl).trim();
		if (text.isEmpty())
			return null;
		return truncate(text, MAX_TITLE_CHARS);
	}

	private static String truncate(String text, int max) {
		return text.length() <= max ? text : text.substring(0, max);
	}
}
