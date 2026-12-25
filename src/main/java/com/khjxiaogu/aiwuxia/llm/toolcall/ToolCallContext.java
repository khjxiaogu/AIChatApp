package com.khjxiaogu.aiwuxia.llm.toolcall;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import com.khjxiaogu.aiwuxia.llm.AIOutput.StreamedAIOutput;
import com.khjxiaogu.aiwuxia.llm.HistoryRequestBuilder;
import com.khjxiaogu.aiwuxia.llm.ToolData;
import com.khjxiaogu.aiwuxia.llm.ToolJob;
import com.khjxiaogu.aiwuxia.llm.ToolResult;
import com.khjxiaogu.aiwuxia.llm.scheme.Choice.ToolCall;
import com.khjxiaogu.aiwuxia.llm.scheme.ToolCallCollector;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModel;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelCancelledException;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContent;
import com.khjxiaogu.aiwuxia.state.history.message.ToolCallContent;
import com.khjxiaogu.aiwuxia.state.history.message.ToolContent;
import com.khjxiaogu.aiwuxia.utils.ToolProgress;

/**
 * 单次模型调用（一次生成）的工具调用上下文。
 * <p>
 * 承载这次调用过程中的全部可变状态：工具调用增量收集器、轮次计数、总调用次数、
 * 各工具调用次数、共享次数组计数、超限提示标记。调用规则（次数、权限、许可）由可变的
 * {@link ToolCallManager} 直接提供，调用方为每次生成创建（并最终丢弃）一个本对象，
 * 从而把“管理规则”和“单次执行状态”分离。
 * </p>
 * <p>
 * 工具统一返回 {@link CompletableFuture}。同步工具等待完成后返回真实结果；注册为异步的工具
 * 先统一等待 1 秒，1 秒内完成直接返回结果，未完成才登记为任务并返回“任务已创建，任务ID：...”。
 * 同一批中的多个异步工具共享这一个 1 秒等待窗口。
 * </p>
 */
public class ToolCallContext {

	/**
	 * 生成被用户中断时，尚未执行（或还没处理完）的工具调用统一回写的工具结果文本。
	 * <p>
	 * 模型可能已经下发了工具调用，但用户在这一轮里主动停止了生成：调用照常记进历史，
	 * 结果统一写成这句话，保证历史里 {@code tool_calls} 与 {@code tool} 消息成对出现，
	 * 后续请求不会因为缺少工具结果而失败。
	 * </p>
	 */
	public static final String INTERRUPTED_MESSAGE = "用户已停止生成。";

	/**
	 * 一轮工具调用的处理结果。
	 */
	public static class ProcessResult {
		private final ToolCallContent toolCallContent;
		private final List<ToolContent> toolResults;
		private final int round;
		private final int callCount;
		private final boolean limitReached;
		private final boolean interrupted;
		private final boolean shouldContinue;

		ProcessResult(ToolCallContent toolCallContent, List<ToolContent> toolResults, int round, int callCount,
				boolean limitReached, boolean interrupted, boolean shouldContinue) {
			this.toolCallContent = toolCallContent;
			this.toolResults = toolResults;
			this.round = round;
			this.callCount = callCount;
			this.limitReached = limitReached;
			this.interrupted = interrupted;
			this.shouldContinue = shouldContinue;
		}

		/**
		 * 本次工具调用内容（包含所有工具调用请求）；本次没有工具调用时为 null。
		 * <p>
		 * 生成被中断时同样会带上模型已经下发的调用，此时
		 * {@link #getToolResults()} 里的结果统一为“用户已停止生成。”。
		 * </p>
		 */
		public ToolCallContent getToolCallContent() {
			return toolCallContent;
		}

		/** 本次模型请求的工具调用列表，未被处理时为 null。 */
		public List<ToolCall> getToolCalls() {
			return toolCallContent == null ? null : toolCallContent.getToolCalls();
		}

		/** 所有工具执行结果，顺序与工具调用一致。 */
		public List<ToolContent> getToolResults() {
			return toolResults;
		}

		/** 已处理的工具调用轮次（含本次）。 */
		public int getRound() {
			return round;
		}

		/**
		 * 至本次为止实际执行的、计入总次数上限的工具调用次数
		 * （声明为不限次的工具不占用该额度，不计入其中）。
		 */
		public int getCallCount() {
			return callCount;
		}

		/** 本次是否因超出调用次数限制而未执行任何工具。 */
		public boolean isLimitReached() {
			return limitReached;
		}

		/** 本次处理过程中生成是否已被中断。 */
		public boolean isInterrupted() {
			return interrupted;
		}

		/**
		 * 提供者是否应继续下一轮请求。
		 * <p>
		 * 中断、或超限后已经给过模型一次回复机会时为 false。
		 * </p>
		 */
		public boolean shouldContinue() {
			return shouldContinue;
		}
	}

	/**
	 * 本轮（一次生成的工具调用周期）的结束原因。
	 * <p>
	 * 只描述工具调用上下文这一层的收尾语义，不依赖会话层：由提供者在生成流收尾时给出，
	 * 需要感知轮次的工具子系统（例如共享文档库）自行决定每种原因怎么处理。
	 * </p>
	 */
	public enum RoundEndReason {
		/** 正常跑完；用户主动中断时也归入此类，已产生的写入同样有效。 */
		NORMAL,
		/** 请求或流处理出错。 */
		ERROR,
		/** 用户主动停止生成。 */
		INTERRUPTED,
		/** 上下文被直接关闭（会话关闭等）。 */
		CLOSED
	}

	/**
	 * 本轮数据对象：工具挂在上下文上的本轮状态，同时充当轮次状态监听者。
	 * <p>
	 * 工具不再向上下文登记“监听器”：它把本轮的 <b>数据对象</b> 放进上下文
	 * （{@link #computeRoundState(String, Supplier)}），上下文在轮次开始时创建它、结束时回调它。
	 * 数据对象按需覆盖 {@link #onRoundStart()} / {@link #onRoundEnd(RoundEndReason)} 就能感知并
	 * 记录轮次状态；不需要回调时只当普通数据对象用即可。
	 * </p>
	 */
	public interface RoundState {
		/** 数据对象首次被放进上下文时回调一次，在创建它的线程上同步执行。 */
		default void onRoundStart() {
		}

		/**
		 * 本轮结束，只会回调一次。
		 *
		 * @param reason 结束原因
		 */
		default void onRoundEnd(RoundEndReason reason) {
		}
	}

	private final ToolCallManager manager;
	private final StreamedAIOutput output;
	private final ToolCallHistory history;
	/**
	 * 本上下文正在执行的工具 job（工具返回 {@link ToolJob} 时登记）。
	 * <p>
	 * 模型请求被取消时逐个交给 {@link LocalModel#cancelTask} 尽力中止本地生成；
	 * 工具完成/转后台任务后自动移除。
	 * </p>
	 */
	private final Set<ToolJob<?>> runningJobs = ConcurrentHashMap.newKeySet();
	/** 注册到输出上的中断回调；本轮结束时移除。 */
	private final Runnable interruptCanceler;

	/**
	 * 本轮数据对象表：key → 工具自己放进去的本轮状态对象，与本次生成同生命周期。
	 * <p>创建与结束在同一把锁上串行化，保证“放进来的对象一定收到结束回调”。</p>
	 */
	private final Map<String, Object> roundStates = new ConcurrentHashMap<>();
	/** 本轮是否已经结束；CAS 保证数据对象只收到一次结束回调。 */
	private final AtomicBoolean roundEnded = new AtomicBoolean();
	/** 结束原因，结束后供晚到的调用方查询。 */
	private volatile RoundEndReason roundEndReason;

	/**
	 * 本轮的增量收集器。
	 * <p>不同轮次可能由不同的 SSE 回调线程进入，用 volatile 保证引用可见性。</p>
	 */
	private volatile ToolCallCollector collector = new ToolCallCollector();
	/** 已处理的工具调用轮次 */
	private final AtomicInteger rounds = new AtomicInteger();
	/** 已实际执行的工具调用总次数 */
	private final AtomicInteger calls = new AtomicInteger();
	/** 各工具已实际执行的次数 */
	private final Map<String, AtomicInteger> toolCalls = new ConcurrentHashMap<>();
	/** 各共享次数组已实际执行的次数 */
	private final Map<Integer, AtomicInteger> groupCalls = new ConcurrentHashMap<>();
	/** 是否已经因超限提示过模型一次 */
	private final AtomicBoolean limitNotified = new AtomicBoolean();
	/** 本轮是否已有调用因触及次数上限而未执行 */
	private final AtomicBoolean callLimitExhausted = new AtomicBoolean();
	/** 本批工具调用是否已经做过“未完成异步任务数”检查 */
	private boolean batchAsyncDecisionMade;
	/** 本批工具调用是否允许启动异步任务 */
	private boolean batchAsyncAllowed = true;
	/** 本批异步工具统一等待截止时间 */
	private long asyncWaitDeadline;
	/** 异步工具统一等待窗口：1 秒内完成则直接返回结果，否则转为后台任务。 */
	private static final long ASYNC_WAIT_MS = 1000L;
	/**
	 * 工具执行线程池。
	 * <p>
	 * 一批工具调用默认并发运行，工具本体不再占住模型流读取线程。线程为守护线程，
	 * 不阻止进程退出。
	 * </p>
	 */
	private static final ExecutorService TOOL_EXECUTOR = Executors.newCachedThreadPool(new ThreadFactory() {
		private final AtomicInteger sequence = new AtomicInteger();

		@Override
		public Thread newThread(Runnable runnable) {
			Thread thread = new Thread(runnable, "tool-call-" + sequence.incrementAndGet());
			thread.setDaemon(true);
			return thread;
		}
	});

	/**
	 * 一次工具调用的启动结果。
	 * <p>
	 * 要么已经直接得到结果（不存在/超限/无权限/无许可/出错，或异步任务已创建），
	 * 要么是正在运行的 future，由 {@link #awaitExecution(List, List, int)} 取回结果。
	 * </p>
	 */
	private static final class Execution {
		/** 已直接得到的结果；为 null 时表示工具正在运行 */
		private final ToolContent immediate;
		private final ToolCall call;
		private final ToolCallDisplay display;
		/** 同步工具的完成信号；异步工具在观察窗口内也可能使用 */
		private final CompletableFuture<ToolResult> future;
		/** 是否为等待 1 秒后再决定是否转异步的工具 */
		private final boolean asyncCandidate;
		/** 状态事件使用的调用标识；没有状态事件时为 null */
		private final String callId;
		private final int round;
		private final int index;
		private final int count;
		/** 是否已经发过终态（避免完成回调与异步任务重复发） */
		private final AtomicBoolean finished;
		/** 真正开始执行的时间（毫秒） */
		private final AtomicLong startedAt;
		/**
		 * 工具返回的 {@link ToolJob}（工具没返回 job 时为 null）。
		 * <p>job 在工具线程里创建，因此用原子引用传递；异步任务转后台时读取它来继续展示进度。</p>
		 */
		private final AtomicReference<ToolJob<?>> job;
		/** 是否已经取过结果 */
		private boolean awaited;

		private Execution(ToolContent immediate, ToolCall call, ToolCallDisplay display,
				CompletableFuture<ToolResult> future, boolean asyncCandidate, String callId, int round, int index,
				int count, AtomicBoolean finished, AtomicLong startedAt, AtomicReference<ToolJob<?>> job) {
			this.immediate = immediate;
			this.call = call;
			this.display = display;
			this.future = future;
			this.asyncCandidate = asyncCandidate;
			this.callId = callId;
			this.round = round;
			this.index = index;
			this.count = count;
			this.finished = finished;
			this.startedAt = startedAt;
			this.job = job;
		}

		static Execution finished(ToolContent result) {
			return new Execution(result, null, null, null, false, null, 0, 0, 0, null, null, null);
		}

		static Execution running(ToolCall call, ToolCallDisplay display, CompletableFuture<ToolResult> future,
				String callId, int round, int index, int count, AtomicBoolean finished, AtomicLong startedAt,
				AtomicReference<ToolJob<?>> job) {
			return new Execution(null, call, display, future, false, callId, round, index, count, finished,
					startedAt, job);
		}

		static Execution asyncCandidate(ToolCall call, ToolCallDisplay display,
				CompletableFuture<ToolResult> future, String callId, int round, int index, int count,
				AtomicBoolean finished, AtomicLong startedAt, AtomicReference<ToolJob<?>> job) {
			return new Execution(null, call, display, future, true, callId, round, index, count, finished,
					startedAt, job);
		}
	}

	ToolCallContext(ToolCallManager manager, StreamedAIOutput output, ToolCallHistory history) {
		this.manager = manager;
		this.output = output;
		this.history = history == null ? ToolCallHistory.NONE : history;
		this.interruptCanceler = this::cancelRunningWork;
		if (output != null) {
			// 模型请求被取消（用户停止生成等）时，立即尝试取消正在执行的工具/本地模型任务
			output.addInterruptListener(interruptCanceler);
		}
	}

	/**
	 * 模型请求被取消：尝试取消所有正在执行的任务。
	 * <p>
	 * 先逐个取消本上下文里正在执行的 {@link ToolJob}（本地模型请求），再让管理器取消全部
	 * 运行中的后台任务；两步都是尽力而为，失败只忽略，不影响取消本身。
	 * </p>
	 */
	private void cancelRunningWork() {
		String reason = INTERRUPTED_MESSAGE;
		for (ToolJob<?> job : runningJobs) {
			try {
				LocalModel.cancelTask(job, reason);
			} catch (Throwable ignored) {
				// 取消是尽力而为：任务可能已经结束或没有定位到本地模型请求
			}
		}
		if (manager != null) {
			manager.cancelAllRunning(reason);
		}
		// 同步工具不登记为 ToolTask，必须通知它的 job 才能取消子进程等耗时操作。
		// requestCancellation 只取消显式注册了取消回调的 job，不改变本地模型工具的取消与返还流程。
		for (ToolJob<?> job : runningJobs) {
			try {
				job.requestCancellation(true);
			} catch (Throwable ignored) {
				// 取消是尽力而为：任务可能刚好已经结束
			}
		}
	}

	/**
	 * 创建一次模型调用的上下文。
	 * <p>
	 * 未提供管理器（{@code manager == null}）时，返回一个等效于“没有任何工具”的上下文：
	 * 工具表为空、规则为默认值，任何工具调用都会被判定为工具不存在并原样回传给模型。
	 * </p>
	 *
	 * @param manager 工具调用管理器（工具注册表 + 调用规则），可为 null
	 * @param output  流式输出对象，工具调用与结果会实时推送给读取端，可为 null
	 * @param history 请求历史写入器，可为 null（等价于 {@link ToolCallHistory#NONE}）
	 * @return 新的调用上下文，用完即可丢弃
	 */
	public static ToolCallContext create(ToolCallManager manager, StreamedAIOutput output, ToolCallHistory history) {
		return new ToolCallContext(manager == null ? new ToolCallManager() : manager, output, history);
	}

	/**
	 * 创建一次模型调用的上下文（等效于不提供管理器，即没有任何工具）。
	 *
	 * @param output  流式输出对象，可为 null
	 * @param history 请求历史写入器，可为 null
	 */
	public static ToolCallContext create(StreamedAIOutput output, ToolCallHistory history) {
		return create(null, output, history);
	}

	/**
	 * 获取工具此前放进本轮上下文的数据对象。
	 *
	 * @param key  数据对象键，通常用“子系统:库id”
	 * @param <T>  数据类型
	 * @return 数据对象；没有时返回 null
	 */
	@SuppressWarnings("unchecked")
	public <T> T getRoundState(String key) {
		return key == null ? null : (T) roundStates.get(key);
	}

	/**
	 * 取得（必要时创建）工具自己的本轮数据对象。
	 * <p>
	 * 工厂只在首次创建时执行一次；对象实现 {@link RoundState} 时，创建后立即回调
	 * {@link RoundState#onRoundStart()}。同一 key 的后续调用直接返回同一个对象，因此工具可以
	 * 在轮次中间随时取回自己的数据。轮次已经结束时不创建、不回调，返回 null。
	 * </p>
	 *
	 * @param key     数据对象键，通常用“子系统:库id”
	 * @param factory 首次创建用的工厂
	 * @param <T>     数据类型
	 * @return 本轮数据对象；轮次已结束或参数无效时返回 null
	 */
	@SuppressWarnings("unchecked")
	public synchronized <T> T computeRoundState(String key, Supplier<T> factory) {
		if (key == null || factory == null || roundEnded.get()) {
			return null;
		}
		Object existing = roundStates.get(key);
		if (existing != null) {
			return (T) existing;
		}
		T created = factory.get();
		if (created == null) {
			return null;
		}
		roundStates.put(key, created);
		if (created instanceof RoundState) {
			try {
				((RoundState) created).onRoundStart();
			} catch (Throwable t) {
				t.printStackTrace();
			}
		}
		return created;
	}

	/** 本轮是否仍在进行（尚未结束）。 */
	public boolean isRoundActive() {
		return !roundEnded.get();
	}

	/** 本轮结束原因；尚未结束时为 null。 */
	public RoundEndReason getRoundEndReason() {
		return roundEndReason;
	}

	/**
	 * 结束本轮：只生效一次，随后依次回调所有 {@link RoundState} 数据对象的
	 * {@link RoundState#onRoundEnd(RoundEndReason)}。
	 * <p>
	 * 回调在调用线程上同步执行（通常是提供者的生成线程）；回调抛出的异常只打印，
	 * 不影响其它数据对象，也不影响生成流的收尾。
	 * </p>
	 *
	 * @param reason 结束原因，null 视为 {@link RoundEndReason#NORMAL}
	 */
	public void endRound(RoundEndReason reason) {
		RoundEndReason endReason = reason == null ? RoundEndReason.NORMAL : reason;
		List<Object> states;
		synchronized (this) {
			if (!roundEnded.compareAndSet(false, true)) {
				return;
			}
			roundEndReason = endReason;
			states = new ArrayList<>(roundStates.values());
			roundStates.clear();
		}
		if (output != null) {
			// 本轮结束：不再需要中断取消回调
			output.removeInterruptListener(interruptCanceler);
		}
		runningJobs.clear();
		for (Object state : states) {
			if (!(state instanceof RoundState)) {
				continue;
			}
			try {
				((RoundState) state).onRoundEnd(endReason);
			} catch (Throwable t) {
				t.printStackTrace();
			}
		}
	}

	/**
	 * 收集流式响应中的工具调用增量。
	 *
	 * @param delta 单个工具调用增量
	 */
	public void collect(ToolCall delta) {
		if (delta != null) {
			collector.collect(delta);
		}
	}

	/**
	 * 批量收集流式响应中的工具调用增量。
	 *
	 * @param deltas 工具调用增量列表，可为 null
	 */
	public void collect(List<ToolCall> deltas) {
		if (deltas == null) {
			return;
		}
		for (ToolCall delta : deltas) {
			collect(delta);
		}
	}

	/** 当前是否已收集到工具调用。 */
	public boolean hasCollectedCalls() {
		return collector.isValid();
	}

	/**
	 * 统一处理当前收集到的工具调用。
	 * <p>
	 * 依次完成：计数校验（轮次/总次数/单工具次数/共享组次数）→ 权限判定 → 许可 → 执行
	 * → 结果推送与历史写入。处理后收集器自动重置，可直接进入下一轮。
	 * </p>
	 * <p>
	 * 执行方式：一批调用默认<b>并发</b>运行（工具本体放到独立线程池，结果的推送与历史写入仍按
	 * 模型给出的顺序进行）。声明了“顺序重要”的工具是<b>屏障</b>：启动它之前先等此前所有
	 * <b>同步</b>调用结束，它（若为同步工具）真正执行完成之后才启动后续调用；声明为异步的
	 * 工具只返回任务回执，不被屏障等待。屏障前后的非顺序敏感调用仍然可以并发执行。
	 * 等待屏障时检查中断：中断后不再启动后面的调用，已开始的调用等它跑完并保留结果，
	 * 未执行的调用结果统一写成 {@link #INTERRUPTED_MESSAGE}。
	 * </p>
	 *
	 * @param reasonerText 本轮累积的思维链/正文文本，用于写入助手历史消息，可为 null
	 * @return 处理结果；本轮没有工具调用时返回 null
	 */
	public ProcessResult process(String reasonerText) {
		List<ToolCall> toolCalls = HistoryRequestBuilder.repairedToolCalls(collector.build());
		if (toolCalls.isEmpty()) {
			return null;
		}
		// 本轮的增量已消费，重置以便下一轮收集
		collector = new ToolCallCollector();
		// 同一批工具调用共享一次异步容量判定：本批中多个异步工具一起放行或一起拒绝
		batchAsyncDecisionMade = false;
		batchAsyncAllowed = true;
		// 同一批中的多个异步工具共享同一个 1 秒等待窗口
		asyncWaitDeadline = System.currentTimeMillis() + ASYNC_WAIT_MS;

		// 生成已被中断：工具不再执行，但调用本身照常写入历史，结果统一写成“用户已停止生成。”
		if (isInterrupted()) {
			return writeInterrupted(toolCalls, reasonerText);
		}

		int round = countsRoundLimit(toolCalls) ? rounds.incrementAndGet() : rounds.get();
		int callCount = toolCalls.size();
		// 给没有 id 的调用补一个稳定标识：状态事件、实时帧、历史都按同一个 call_id 对齐
		for (int i = 0; i < callCount; i++) {
			callIdOf(toolCalls.get(i), round, i);
		}
		// 原始调用信息 → 用户友好显示（简述替代工具名 + 具体内容），交给转换器处理
		List<ToolCallDisplay> displays = buildCallDisplays(toolCalls);
		ToolCallContent toolCallContent = new ToolCallContent(toolCalls, displays);
		emit(toolCallContent);
		history.appendAssistantToolCalls(reasonerText, toolCalls);

		// 轮次超限时只拒绝受轮次限制的调用；不限次工具和轮次豁免工具（doc_*/kb_*）仍照常执行
		boolean roundExceeded = manager.hasRoundLimit() && round > manager.getMaxRounds();
		callLimitExhausted.set(false);
		AtomicBoolean limitReached = new AtomicBoolean();
		List<ToolContent> results = new ArrayList<>(Collections.nCopies(toolCalls.size(), null));
		List<Execution> executions = new ArrayList<>(Collections.nCopies(toolCalls.size(), null));

		// 默认：同一批调用并发启动。顺序敏感工具是屏障：
		// 启动它之前先等本批此前所有调用（含异步任务）真正完成；它完成后才启动后续调用。
		for (int i = 0; i < toolCalls.size(); i++) {
			if (i > 0 && isInterrupted()) {
				fillInterrupted(toolCalls, results, displays, i);
				break;
			}
			ToolCall call = toolCalls.get(i);
			if (roundExceeded && !manager.isRoundExempt(nameOf(call))) {
				limitReached.set(true);
				ToolContent rejected = notExecuted(call, manager.getLimitMessage(), displays.get(i));
				emitRejected(call, displays.get(i), round, i, callCount, rejected.toText());
				Execution execution = Execution.finished(rejected);
				executions.set(i, execution);
				results.set(i, execution.immediate);
				continue;
			}

			boolean orderSensitive = manager.isOrderSensitive(nameOf(call));
			if (orderSensitive) {
				// 屏障前：只等本批此前的同步调用完成；声明为异步的调用不等待实际完成
				awaitAll(executions, results);
				if (isInterrupted()) {
					fillInterrupted(toolCalls, results, displays, i);
					break;
				}
			}

			Execution execution = start(call, displays.get(i), round, i, callCount);
			executions.set(i, execution);
			if (execution.immediate != null) {
				results.set(i, execution.immediate);
			}

			if (orderSensitive) {
				// 屏障后：同步工具完成后才启动后续工具；异步工具只等任务创建，不等实际完成
				awaitExecution(executions, results, i);
				if (isInterrupted()) {
					fillInterrupted(toolCalls, results, displays, i + 1);
					break;
				}
			}
		}
		// 末尾非顺序敏感的调用：同步工具取结果，异步工具保持后台执行
		awaitAll(executions, results);

		boolean limitHit = limitReached.get() || callLimitExhausted.get();
		boolean shouldContinue = limitHit ? !limitNotified.getAndSet(true) : true;

		for (ToolContent result : results) {
			emit(result);
			history.appendToolResult(result);
		}

		boolean interrupted = isInterrupted();
		if (interrupted) {
			shouldContinue = false;
		}

		return new ProcessResult(toolCallContent, Collections.unmodifiableList(results), rounds.get(), calls.get(),
				limitHit, interrupted, shouldContinue);
	}

	/**
	 * 等待一组已启动调用完成，并按原位置写入结果。
	 * <p>
	 * 同步工具等待完成；异步工具在共享的 1 秒窗口内完成则直接取结果，否则转成后台任务。
	 * </p>
	 *
	 * @param executions 与调用列表等长的启动记录，未启动处为 null
	 * @param results    结果列表
	 */
	private void awaitAll(List<Execution> executions, List<ToolContent> results) {
		for (int i = 0; i < executions.size(); i++) {
			if (executions.get(i) != null) {
				awaitExecution(executions, results, i);
			}
		}
	}

	/**
	 * 等待单个调用完成并写入结果。
	 * <p>
	 * 异步候选在共享 1 秒窗口内完成时直接返回真实结果，超时才登记为后台任务；同步工具会阻塞等待。
	 * </p>
	 *
	 * @param executions 启动记录列表
	 * @param results    结果列表
	 * @param index      调用下标
	 * @return 工具结果，可能为 null（未启动）
	 */
	private ToolContent awaitExecution(List<Execution> executions, List<ToolContent> results, int index) {
		Execution execution = executions.get(index);
		if (execution == null) {
			return null;
		}
		if (execution.awaited) {
			return results.get(index);
		}
		if (execution.immediate != null) {
			results.set(index, execution.immediate);
			execution.awaited = true;
			return execution.immediate;
		}
		if (execution.asyncCandidate) {
			try {
				long remaining = asyncWaitDeadline - System.currentTimeMillis();
				if (remaining > 0) {
					execution.future.get(remaining, TimeUnit.MILLISECONDS);
				} else if (!execution.future.isDone()) {
					return submitAsyncNow(execution, results, index);
				}
			} catch (TimeoutException ex) {
				return submitAsyncNow(execution, results, index);
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			} catch (ExecutionException ex) {
				// 1 秒内已失败，交给 awaitFuture 转成工具错误结果
			}
		}
		execution.awaited = true;
		ToolContent result = awaitFuture(execution.call, execution.display, execution.future);
		results.set(index, result);
		return result;
	}

	/** 1 秒内未完成的异步工具转为后台任务，并返回任务已创建的结果。 */
	private ToolContent submitAsyncNow(Execution execution, List<ToolContent> results, int index) {
		// call_id 与 toolCallId 用同一个值，前端可以据此把 task 与工具行关联起来；
		// 工具返回了 job 时一并交给任务，任务帧可以继续显示进度
		ToolJob<?> job = execution.job == null ? null : execution.job.get();
		ToolTask task = manager.submitTask(execution.call.function.name, execution.call.id, execution.future,
				execution.display, job);
		ToolContent result = task == null
				? notExecuted(execution.call, manager.getToolErrorMessage(), execution.display)
				: new ToolContent(execution.call.id, manager.asyncReply(task),
						ToolCallDisplay.of(execution.display.getBrief()));
		results.set(index, result);
		execution.awaited = true;
		if (execution.finished != null) {
			synchronized (execution.finished) {
				if (execution.finished.compareAndSet(false, true)) {
					// 转成后台任务后由 task 帧负责“生成中”；工具行不再显示状态
					emitState(execution.callId, execution.call, execution.display, execution.round,
							execution.index, execution.count,
							task == null ? ToolCallState.REJECTED : ToolCallState.SUCCEEDED,
							System.currentTimeMillis(), execution.startedAt.get(), null, null,
							task == null ? manager.getToolErrorMessage() : "已转后台任务");
				}
			}
		}
		// 工具行已经结束，进度改由任务帧展示：把 job 的订阅切到任务监听器上
		if (task != null && job != null) {
			job.listen(progress -> manager.notifyToolTaskProgress(task));
		}
		return result;
	}

	/** 把尚未执行的调用统一写成“用户已停止生成”。 */
	private static void fillInterrupted(List<ToolCall> toolCalls, List<ToolContent> results,
			List<ToolCallDisplay> displays, int from) {
		for (int i = Math.max(0, from); i < toolCalls.size(); i++) {
			if (results.get(i) == null) {
				results.set(i, notExecuted(toolCalls.get(i), INTERRUPTED_MESSAGE, displays.get(i)));
			}
		}
	}

	/**
	 * 生成被中断时，把还留在收集器里、没来得及走完正常处理流程的工具调用写进历史。
	 * <p>
	 * 正常中断不会截断模型的输出：模型会把手上的这一轮跑完，工具调用由
	 * {@link #process(String)} 处理。只有在流没有走到 {@code finish_reason=tool_calls}
	 * 就结束（例如连接中断、用户关闭页面）时才需要本方法兜底：把已经收集到的调用按
	 * “已下发但未执行”处理，调用照常推给读取端并写入历史，结果统一为
	 * {@link #INTERRUPTED_MESSAGE}。
	 * </p>
	 *
	 * @param reasonerText 本轮累积的思维链/正文文本，用于写入助手历史消息，可为 null
	 * @return 处理结果；没有已收集的工具调用时返回 null
	 */
	public ProcessResult flushInterrupted(String reasonerText) {
		List<ToolCall> toolCalls = HistoryRequestBuilder.repairedToolCalls(collector.build());
		if (toolCalls.isEmpty()) {
			return null;
		}
		collector = new ToolCallCollector();
		return writeInterrupted(toolCalls, reasonerText);
	}

	/**
	 * 按“调用已下发、工具未执行”的语义写入一批工具调用与结果。
	 * <p>
	 * 与正常流程共用同一套输出与历史写入路径，因此前端看到的内容结构完全一致；
	 * 区别只是工具不会真正执行，结果固定为 {@link #INTERRUPTED_MESSAGE}，
	 * 且不计入轮次与调用次数。
	 * </p>
	 *
	 * @param toolCalls    模型下发的工具调用
	 * @param reasonerText 本轮累积的思维链/正文文本
	 * @return 处理结果（{@code interrupted} 为 true、{@code shouldContinue} 为 false）
	 */
	private ProcessResult writeInterrupted(List<ToolCall> toolCalls, String reasonerText) {
		int round = rounds.get();
		for (int i = 0; i < toolCalls.size(); i++) {
			callIdOf(toolCalls.get(i), round, i);
		}
		List<ToolCallDisplay> displays = buildCallDisplays(toolCalls);
		ToolCallContent toolCallContent = new ToolCallContent(toolCalls, displays);
		emit(toolCallContent);
		history.appendAssistantToolCalls(reasonerText, toolCalls);

		List<ToolContent> results = new ArrayList<>(toolCalls.size());
		for (int i = 0; i < toolCalls.size(); i++) {
			ToolContent result = notExecuted(toolCalls.get(i), INTERRUPTED_MESSAGE, displays.get(i));
			results.add(result);
			emit(result);
			history.appendToolResult(result);
		}

		return new ProcessResult(toolCallContent, Collections.unmodifiableList(results), rounds.get(), calls.get(),
				false, true, false);
	}

	/**
	 * 启动单个工具调用：查找 → 次数校验 → 权限 → 许可 → 在工具线程池上开始执行。
	 * <p>
	 * 校验失败（不存在/超限/无权限/无许可/内部错误）直接返回带失败结果 {@link Execution#finished}；
	 * 可执行的调用返回 {@link Execution#running}，由 {@link #awaitExecution(List, List, int)} 等待完成。
	 * 声明为异步的工具先按 {@link Execution#asyncCandidate} 启动，统一等待 1 秒后再决定直接返回结果
	 * 还是登记为后台任务。
	 * </p>
	 */
	private Execution start(ToolCall call, ToolCallDisplay callDisplay, int round, int index, int count) {
		if (call.function == null) {
			ToolContent rejected = notExecuted(call, manager.getMissingToolMessage(), callDisplay);
			emitRejected(call, callDisplay, round, index, count, rejected.toText());
			return Execution.finished(rejected);
		}
		ToolRegistration registration = manager.getRegistration(call.function.name);
		if (registration == null) {
			ToolContent rejected = notExecuted(call, manager.getMissingToolMessage(), callDisplay);
			emitRejected(call, callDisplay, round, index, count, rejected.toText());
			return Execution.finished(rejected);
		}
		ToolData data = registration.getData();
		// 声明为不限次的工具不参与任何次数校验，也不占用总次数上限的额度
		boolean unlimited = manager.isUnlimited(call.function.name);
		if (!unlimited && manager.hasCallLimit() && calls.get() >= manager.getMaxCalls()) {
			callLimitExhausted.set(true);
			ToolContent rejected = notExecuted(call, manager.getLimitMessage(), callDisplay);
			emitRejected(call, callDisplay, round, index, count, rejected.toText());
			return Execution.finished(rejected);
		}
		int groupId = registration.getGroupId();
		if (!unlimited && groupId > 0 && manager.hasGroupLimit(groupId)) {
			int groupLimit = manager.getGroupMaxCalls(groupId);
			if (getGroupCallCount(groupId) >= groupLimit) {
				callLimitExhausted.set(true);
				ToolContent rejected = notExecuted(call, manager.getGroupLimitMessage(), callDisplay);
				emitRejected(call, callDisplay, round, index, count, rejected.toText());
				return Execution.finished(rejected);
			}
		}
		// 单个工具的执行次数上限（属于共享组时以组上限为准）
		if (!unlimited && groupId <= 0 && registration.getMaxCalls() >= 0
				&& getToolCallCount(call.function.name) >= registration.getMaxCalls()) {
			callLimitExhausted.set(true);
			ToolContent rejected = notExecuted(call, manager.getToolLimitMessage(), callDisplay);
			emitRejected(call, callDisplay, round, index, count, rejected.toText());
			return Execution.finished(rejected);
		}

		// 权限由管理器上的全部监听器合并判定（拒绝 > 询问 > 允许 > 忽略，遇拒绝短路）
		ToolCallDecision decision = manager.checkPermission(call.function.name, call.function.arguments);
		if (decision == null) {
			decision = ToolCallDecision.ALLOW;
		}
		if (decision.needsApproval()) {
			ToolCallApprover approver = manager.getApprover();
			// 参数名换成工具声明的人可读名称，审核界面不必直接展示 JSON
			// 许可方可在拒绝时附带原因；该原因会替换默认的“未获许可”文案回传给模型
			ToolApprovalResult approval = approver == null ? ToolApprovalResult.DENY
					: approver.decide(call.function.name, call.function.arguments,
							data.formatArguments(call.function.arguments), decision.getReason());
			decision = approval.isApproved() ? ToolCallDecision.ALLOW
					: ToolCallDecision.deny(approval.getReasonOr(manager.getUnapprovedMessage()));
		}
		if (!decision.isAllowed()) {
			ToolContent rejected = notExecuted(call, decision.getReasonOr(ToolCallManager.DEFAULT_DENY_MESSAGE),
					callDisplay);
			emitRejected(call, callDisplay, round, index, count, rejected.toText());
			return Execution.finished(rejected);
		}

		if (!unlimited) {
			// 只有受上限约束的调用才占用总次数额度
			calls.incrementAndGet();
		}
		toolCalls.computeIfAbsent(call.function.name, n -> new AtomicInteger()).incrementAndGet();
		if (groupId > 0) {
			groupCalls.computeIfAbsent(groupId, n -> new AtomicInteger()).incrementAndGet();
		}
		if (data.tool == null) {
			ToolContent failed = notExecuted(call, manager.getToolErrorMessage(), callDisplay);
			emitRejected(call, callDisplay, round, index, count, failed.toText());
			return Execution.finished(failed);
		}

		final String callId = callIdOf(call, round, index);
		final long startTime = System.currentTimeMillis();
		final AtomicLong startedAt = new AtomicLong(startTime);
		final AtomicBoolean finished = new AtomicBoolean();
		// 工具一开始执行就先亮“执行中”；本地模型随后上报 queued 时会切到“排队中”
		emitState(callId, call, callDisplay, round, index, count, ToolCallState.RUNNING, startTime, startTime, null,
				null, "");
		// 工具返回 ToolJob 时，job 里的排队/执行进度会转成工具调用状态事件；
		// job 由工具自己创建，所以必须在这里（工具线程上、run 返回后立刻）订阅
		final AtomicReference<ToolJob<?>> jobRef = new AtomicReference<>();
		// 工具本体放到工具线程池上运行：同批调用因此可以并发执行，不再一个个阻塞等待。
		// 上下文随调用显式传入，需要本轮状态的工具（例如文档库）直接取用即可。
		CompletableFuture<ToolResult> future;
		try {
			future = CompletableFuture.supplyAsync(() -> {
				try {
					String arguments = manager.resolveToolArguments(data, call.function.arguments);
					CompletableFuture<ToolResult> raw = data.tool.run(arguments, output, ToolCallContext.this);
					if (raw instanceof ToolJob) {
						ToolJob<?> job = (ToolJob<?>) raw;
						// 统一注入本轮输出：本地模型协议层把结果里的附加用量（对象存储费等）记到这里，
						// 各工具只负责把 job 当成进度接收方传给本地模型调用，不需要写任何计费代码
						job.setUsageSink(output == null ? null : output::addUsage);
						// 订阅前上报的事件由 job 缓存、这里回放；之后实时转发
						job.listen(progress -> emitProgress(callId, call, callDisplay, round, index, count,
								startedAt, finished, progress));
						jobRef.set(job);
						// 登记正在执行的本地模型任务：模型请求被取消时逐个尝试取消
						runningJobs.add(job);
					}
					return raw;
				} catch (Throwable ex) {
					throw new CompletionException(ex);
				}
			}, TOOL_EXECUTOR).thenCompose(next -> next == null ? CompletableFuture.<ToolResult>completedFuture(null)
					: next);
		} catch (Throwable ex) {
			ex.printStackTrace();
			synchronized (finished) {
				if (finished.compareAndSet(false, true)) {
					emitState(callId, call, callDisplay, round, index, count, ToolCallState.FAILED,
							System.currentTimeMillis(), startedAt.get(), null, null, manager.getToolErrorMessage());
				}
			}
			return Execution.finished(notExecuted(call, manager.getToolErrorMessage(), callDisplay));
		}
		future.whenComplete((result, error) -> {
			ToolJob<?> running = jobRef.get();
			if (running != null) {
				runningJobs.remove(running);
			}
			synchronized (finished) {
				if (!finished.compareAndSet(false, true)) {
					return;
				}
				ToolCallState state = error == null && result != null ? ToolCallState.SUCCEEDED
						: error instanceof CancellationException ? ToolCallState.CANCELLED : ToolCallState.FAILED;
				String message = error == null ? "" : (error.getMessage() == null ? error.toString() : error.getMessage());
				emitState(callId, call, callDisplay, round, index, count, state, System.currentTimeMillis(),
						startedAt.get(), null, null, message);
			}
		});
		if (registration.isAsync() && !manager.isDisableAsyncTasks()) {
			if (!batchAsyncDecisionMade) {
				batchAsyncDecisionMade = true;
				batchAsyncAllowed = manager.hasAsyncTaskCapacity();
			}
			if (!batchAsyncAllowed) {
				ToolContent rejected = notExecuted(call, manager.getAsyncTaskLimitMessage(), callDisplay);
				synchronized (finished) {
					if (finished.compareAndSet(false, true)) {
						emitState(callId, call, callDisplay, round, index, count, ToolCallState.REJECTED,
								System.currentTimeMillis(), startedAt.get(), null, null,
								manager.getAsyncTaskLimitMessage());
					}
				}
				return Execution.finished(rejected);
			}
			// 先启动工具，等待窗口结束后再决定直接返回结果还是转后台任务
			return Execution.asyncCandidate(call, callDisplay, future, callId, round, index, count, finished,
					startedAt, jobRef);
		}
		return Execution.running(call, callDisplay, future, callId, round, index, count, finished, startedAt,
				jobRef);
	}

	/**
	 * 给没有 id 的调用补一个稳定标识（同一批内唯一），并返回它。
	 * <p>
	 * 状态事件、实时 {@code tool_call} 帧和历史里的工具段都使用同一个 id，前端才能把
	 * “排队中/执行中”贴到正确的工具行上。
	 * </p>
	 */
	private static String callIdOf(ToolCall call, int round, int index) {
		if (call == null) {
			return "call-" + round + "-" + index;
		}
		if (call.id == null || call.id.isEmpty()) {
			call.id = "call-" + round + "-" + index;
		}
		return call.id;
	}

	/** 发一次工具调用状态事件。 */
	private void emitState(String callId, ToolCall call, ToolCallDisplay display, int round, int index, int count,
			ToolCallState state, long time, long startedAt, Long etaMs, Double progress, String message) {
		emitState(callId, call, display, round, index, count, state, time, startedAt, etaMs, progress, message,
				null);
	}

	/** 发一次工具调用状态事件，并附带排队序号（只表示本任务排第几，不携带队列长度）。 */
	private void emitState(String callId, ToolCall call, ToolCallDisplay display, int round, int index, int count,
			ToolCallState state, long time, long startedAt, Long etaMs, Double progress, String message,
			Integer queuePosition) {
		manager.notifyToolCallEvent(new ToolCallEvent(callId, nameOf(call),
				display == null ? "" : display.getBrief(), state, round, index, count, time, startedAt, etaMs,
				progress, message, queuePosition));
	}

	/** 发一次“未执行”的终态（超限/无权限/工具不存在等），只用于让前端清掉状态。 */
	private void emitRejected(ToolCall call, ToolCallDisplay display, int round, int index, int count,
			String message) {
		emitState(callIdOf(call, round, index), call, display, round, index, count, ToolCallState.REJECTED,
				System.currentTimeMillis(), 0, null, null, message);
	}

	/** 把本地模型上报的排队/执行/进度转成工具调用状态事件。 */
	private void emitProgress(String callId, ToolCall call, ToolCallDisplay display, int round, int index,
			int count, AtomicLong startedAt, AtomicBoolean finished, ToolProgress progress) {
		if (progress == null) {
			return;
		}
		synchronized (finished) {
			if (finished.get()) {
				return;
			}
			long now = System.currentTimeMillis();
			if (ToolProgress.STATUS_QUEUED.equals(progress.getStatus())) {
				// 排队期间不算执行时间；真正开始执行时再记 start
				startedAt.set(0);
				emitState(callId, call, display, round, index, count, ToolCallState.QUEUED, now, 0, null, null,
						progress.getMessage(), progress.getQueuePosition());
			} else {
				if (startedAt.get() == 0) {
					startedAt.set(now);
				}
				emitState(callId, call, display, round, index, count, ToolCallState.RUNNING, now, startedAt.get(),
						progress.getEtaMs(), progress.getProgress(), progress.getMessage());
			}
		}
	}

	/**
	 * 等待同步工具完成，并把结果转换成回传给模型/history 的工具结果。
	 * <p>
	 * 工具附件在这里交给会话写入当前上下文；等待期间线程被中断、工具执行抛异常
	 * 或返回 null 时统一转成工具错误结果。
	 * </p>
	 *
	 * @param call        原始调用
	 * @param callDisplay 调用显示
	 * @param future      完成信号
	 * @return 工具结果，永不为 null
	 */
	private ToolContent awaitFuture(ToolCall call, ToolCallDisplay callDisplay,
			CompletableFuture<ToolResult> future) {
		try {
			ToolResult result = future == null ? null : future.get();
			if (result == null) {
				return notExecuted(call, manager.getToolErrorMessage(), callDisplay);
			}
			// 工具附件给用户（由会话写入上下文并发送），结果内容只交给模型处理
			manager.publishAttachments(result.getAttachments());
			String resultText = result.getText();
			return new ToolContent(call.id, result.getContent(), buildResultDisplay(call, callDisplay, resultText));
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			return notExecuted(call, manager.getToolErrorMessage(), callDisplay);
		} catch (ExecutionException ex) {
			// 生成被用户停止：正在执行的本地模型任务已被取消，结果按“用户已停止生成”回写
			if (isInterrupted() && LocalModelCancelledException.find(ex.getCause()) != null) {
				return notExecuted(call, INTERRUPTED_MESSAGE, callDisplay);
			}
			ex.printStackTrace();
			return notExecuted(call, manager.getToolErrorMessage(), callDisplay);
		} catch (Throwable ex) {
			ex.printStackTrace();
			return notExecuted(call, manager.getToolErrorMessage(), callDisplay);
		}
	}

	/**
	 * 本批调用是否需要消耗一轮配额。
	 * <p>
	 * 只要本批中存在至少一个受轮次限制的调用就计一轮；全部由声明为不限次的工具组成时不计轮次。
	 * </p>
	 *
	 * @param toolCalls 本批工具调用
	 * @return 是否计入轮次
	 */
	private boolean countsRoundLimit(List<ToolCall> toolCalls) {
		for (ToolCall call : toolCalls) {
			if (!manager.isRoundExempt(nameOf(call))) {
				return true;
			}
		}
		return false;
	}

	/** 调用对应的工具名称，缺失时为 null。 */
	private static String nameOf(ToolCall call) {
		return call == null || call.function == null ? null : call.function.name;
	}

	/** 未真正执行的调用（不存在/超限/无权限/无许可/出错）：沿用调用的简述，不带结果内容。 */
	private static ToolContent notExecuted(ToolCall call, String message, ToolCallDisplay callDisplay) {
		return new ToolContent(call.id, message, ToolCallDisplay.of(callDisplay.getBrief()));
	}

	/**
	 * 把原始调用信息转换为用户友好显示，交给管理器的统一实现。
	 */
	private List<ToolCallDisplay> buildCallDisplays(List<ToolCall> calls) {
		List<ToolCallDisplay> displays = new ArrayList<>(calls.size());
		for (ToolCall call : calls) {
			displays.add(manager.displayFor(call));
		}
		return displays;
	}

	/**
	 * 生成结果的具体内容显示，交给管理器的统一实现。
	 */
	private ToolCallDisplay buildResultDisplay(ToolCall call, ToolCallDisplay callDisplay, String result) {
		return manager.resultDisplayFor(call, callDisplay, result);
	}

	/** 重置收集器与全部计数，用于复用同一个上下文。 */
	public void reset() {
		collector = new ToolCallCollector();
		rounds.set(0);
		calls.set(0);
		toolCalls.clear();
		groupCalls.clear();
		limitNotified.set(false);
		callLimitExhausted.set(false);
		batchAsyncDecisionMade = false;
		batchAsyncAllowed = true;
	}

	/** 已处理的、计入轮次上限的工具调用轮次。 */
	public int getRounds() {
		return rounds.get();
	}

	/** 已实际执行的、计入总次数上限的工具调用次数。 */
	public int getCallCount() {
		return calls.get();
	}

	/** 指定工具已实际执行的次数（含不限次工具，仅用于统计）。 */
	public int getToolCallCount(String toolName) {
		AtomicInteger count = toolCalls.get(toolName);
		return count == null ? 0 : count.get();
	}

	/** 指定共享组已实际执行的次数。 */
	public int getGroupCallCount(int groupId) {
		AtomicInteger count = groupCalls.get(groupId);
		return count == null ? 0 : count.get();
	}

	/** 剩余可用轮次，未限制时返回 -1。 */
	public int getRemainingRounds() {
		return manager.hasRoundLimit() ? Math.max(0, manager.getMaxRounds() - rounds.get()) : -1;
	}

	/** 剩余可用调用总次数，未限制时返回 -1。 */
	public int getRemainingCalls() {
		return manager.hasCallLimit() ? Math.max(0, manager.getMaxCalls() - calls.get()) : -1;
	}

	/** 指定工具剩余可用执行次数，未配置上限时返回 -1。 */
	public int getRemainingCallsOf(String toolName) {
		ToolRegistration registration = manager.getRegistration(toolName);
		if (registration == null) {
			return -1;
		}
		int groupId = registration.getGroupId();
		if (groupId > 0 && manager.hasGroupLimit(groupId)) {
			return Math.max(0, manager.getGroupMaxCalls(groupId) - getGroupCallCount(groupId));
		}
		if (registration.getMaxCalls() < 0) {
			return -1;
		}
		return Math.max(0, registration.getMaxCalls() - getToolCallCount(toolName));
	}

	/** 当前使用的工具调用管理器（提供工具表与调用规则）。 */
	public ToolCallManager getManager() {
		return manager;
	}

	private boolean isInterrupted() {
		return output != null && output.isInterrupted();
	}

	/** 推送内容到流式输出（输出对象可为 null，便于离线复用管理器）。 */
	private void emit(MessageContent content) {
		if (output != null) {
			output.putReasoner(content);
		}
	}
}
