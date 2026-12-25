package com.khjxiaogu.aiwuxia.llm;

import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

import com.khjxiaogu.aiwuxia.utils.ToolProgress;

/**
 * 一次工具调用的任务对象：既是结果 future，也是这次调用的状态指示器。
 * <p>
 * 工具想上报排队/执行进度时，创建并返回本类实例，而不是普通 {@link CompletableFuture}：
 * </p>
 * <pre>
 * return ToolJob.supply(job -&gt; {
 *     job.running(0.2, null, "开始生成");
 *     byte[] data = LocalModel.lhs.send(uid, call, timeoutMs, job).get();
 *     return ToolResult.of(...);
 * });
 * </pre>
 * <p>
 * 管理器（{@link com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallContext}）拿到返回值后，若发现是
 * {@code ToolJob}，会用 {@link #listen(Consumer)} 订阅；订阅前上报的事件会缓存在 job 里，
 * 订阅时按顺序回放，因此工具可以放心地"先返回 job、再开始干活"（这也是拿到实时进度的前提：
 * 阻塞到结束才返回 job 的工具，事件只能事后补看，对界面没有意义）。
 * </p>
 * <p>
 * 多线程安全：状态上报可以来自任意线程；{@link #complete(Object)} /
 * {@link #completeExceptionally(Throwable)} 之后上报会被静默丢弃。
 * </p>
 * <p>
 * 另外，本类覆盖了 {@link CompletableFuture#newIncompleteFuture()}：由 job 派生的阶段
 * （{@code thenApply/thenCompose/whenComplete/exceptionally/handle}）仍然是 job 并共享同一份状态。
 * 这样包装工具（例如"生成后再补一段说明"的包装器）用 {@code thenApply} 改结果时不会把 job 弄丢。
 * </p>
 *
 * @param <T> 结果类型；工具场景固定为 {@link ToolResult}
 */
public class ToolJob<T> extends CompletableFuture<T> implements Consumer<ToolProgress> {

	/** job 的任务体：在 job 专用线程池上执行，返回值用于完成 job。 */
	@FunctionalInterface
	public interface Body {
		/**
		 * @param job 本次调用的 job，用它可以上报排队/执行进度
		 * @return 工具结果
		 * @throws Exception 执行失败
		 */
		ToolResult run(ToolJob<ToolResult> job) throws Exception;
	}

	/** 订阅前最多缓存多少条状态事件；超出时丢弃最旧的（只影响界面，不影响任务）。 */
	private static final int MAX_BUFFERED_EVENTS = 64;

	/**
	 * job 的专用线程池。
	 * <p>
	 * 不能用 {@code ForkJoinPool.commonPool()}：本地视频生成可能阻塞几十分钟，会把公共池占满。
	 * 线程为守护线程，不阻止进程退出。
	 * </p>
	 */
	private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool(new ThreadFactory() {
		private final AtomicInteger sequence = new AtomicInteger();

		@Override
		public Thread newThread(Runnable runnable) {
			Thread thread = new Thread(runnable, "tool-job-" + sequence.incrementAndGet());
			thread.setDaemon(true);
			return thread;
		}
	});

	/** 状态：由 job 与所有派生 job 共享。 */
	private final Status status;
	/** 保护取消回调的注册与触发，确保取消早于注册时也能执行。 */
	private final Object cancelLock = new Object();
	/** 取消时要执行一次的回调；在 cancelLock 之外调用，避免与状态锁互相等待。 */
	private Runnable cancelAction;
	private boolean cancelFired;
	private boolean cancelRequested;

	/**
	 * 本轮工具调用的用量接收方。
	 * <p>
	 * 由 {@link com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallContext} 统一注入；本地模型协议层
	 * 把结果里附带的用量（例如对象存储费）直接记到它上面，工具本身不需要关心。
	 * </p>
	 */
	private volatile Consumer<com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf<?>> usageSink;

	protected ToolJob(Status status) {
		this.status = status;
	}

	/**
	 * 设置本轮调用的用量接收方（由工具调用上下文统一注入）。
	 *
	 * @param usageSink 用量接收方，可为 null
	 */
	public void setUsageSink(Consumer<com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf<?>> usageSink) {
		this.usageSink = usageSink;
	}

	/**
	 * 上报一笔附加用量（例如对象存储费）；没有注入接收方时静默忽略。
	 *
	 * @param usage 用量，可为 null
	 */
	public void acceptUsage(com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf<?> usage) {
		Consumer<com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf<?>> sink = usageSink;
		if (sink == null || usage == null) {
			return;
		}
		try {
			sink.accept(usage);
		} catch (Throwable ex) {
			ex.printStackTrace();
		}
	}

	/**
	 * 创建一个空的 job（尚未完成）。
	 * <p>
	 * 适用于工具自己拿到 future 之后再回填结果的场景（例如把外部 future 转发给 job）。
	 * 一般工具直接用 {@link #supply(Body)} 即可。
	 * </p>
	 *
	 * @return 新的 job
	 */
	public static ToolJob<ToolResult> create() {
		return new ToolJob<>(new Status());
	}

	/**
	 * 在 job 专用线程池上执行任务体，并立即返回 job。
	 * <p>
	 * 这是"先返回、后干活"的标准写法：管理器在 {@code run()} 返回后立刻订阅，
	 * 任务体随后上报的 queued/running/进度都能实时转给前端。
	 * </p>
	 *
	 * @param body 任务体
	 * @return 已启动的 job
	 */
	public static ToolJob<ToolResult> supply(Body body) {
		ToolJob<ToolResult> job = create();
		EXECUTOR.execute(() -> {
			try {
				job.complete(body.run(job));
			} catch (Throwable ex) {
				job.completeExceptionally(ex instanceof CompletionException ? ex : new CompletionException(ex));
			}
		});
		return job;
	}

	/**
	 * 已经完成的 job（没有进度事件）。
	 *
	 * @param result 工具结果，可为 null
	 * @return 已完成的 job
	 */
	public static ToolJob<ToolResult> completed(ToolResult result) {
		ToolJob<ToolResult> job = create();
		job.complete(result);
		return job;
	}

	/**
	 * 已经有 future 的写法：任务体返回 {@link CompletableFuture}，job 随该 future 一起完成。
	 * <p>
	 * 适用于"把原本返回 future 的工具改成可上报进度"的最小改动：任务体里照旧返回
	 * {@code CompletableFuture}，只需要把 {@code LocalModel.send(..., job)} 的 sink 传下去。
	 * 任务体同样在 job 专用线程池上执行，因此 {@code run()} 会立即返回。
	 * </p>
	 *
	 * @param body 接收 job、返回结果 future 的任务体
	 * @return 已启动的 job
	 */
	public static ToolJob<ToolResult> supplyFuture(
			Function<ToolJob<ToolResult>, CompletableFuture<ToolResult>> body) {
		ToolJob<ToolResult> job = create();
		EXECUTOR.execute(() -> {
			CompletableFuture<ToolResult> future;
			try {
				future = body.apply(job);
			} catch (Throwable ex) {
				job.completeExceptionally(ex instanceof CompletionException ? ex : new CompletionException(ex));
				return;
			}
			if (future == null) {
				job.complete(null);
				return;
			}
			future.whenComplete((result, error) -> {
				if (error != null) {
					job.completeExceptionally(error);
				} else {
					job.complete(result);
				}
			});
		});
		return job;
	}

	/**
	 * 把普通 future 包装成 job（不产生进度事件）。
	 * <p>已经是 job 时直接返回原对象，避免多包一层。</p>
	 *
	 * @param future 结果 future，可为 null（视为空结果）
	 * @return job
	 */
	public static ToolJob<ToolResult> of(CompletableFuture<ToolResult> future) {
		if (future instanceof ToolJob) {
			@SuppressWarnings("unchecked")
			ToolJob<ToolResult> existing = (ToolJob<ToolResult>) future;
			return existing;
		}
		ToolJob<ToolResult> job = create();
		if (future == null) {
			job.complete(null);
			return job;
		}
		future.whenComplete((result, error) -> {
			if (error != null) {
				job.completeExceptionally(error);
			} else {
				job.complete(result);
			}
		});
		return job;
	}

	/** 上报"排队中"（例如等待本地模型资源锁）。 */
	public void queued(String message) {
		emit(new ToolProgress(ToolProgress.STATUS_QUEUED, null, null, message));
	}

	/**
	 * 上报"执行中"。
	 *
	 * @param progress 进度 0~1，可为 null
	 * @param etaMs    预计总耗时（毫秒），可为 null
	 * @param message  说明，可为 null
	 */
	public void running(Double progress, Long etaMs, String message) {
		emit(new ToolProgress(ToolProgress.STATUS_RUNNING, progress, etaMs, message));
	}

	/** 转发一条原始进度（{@link com.khjxiaogu.aiwuxia.modelproxy.LocalModel} 的 sink 就传 job 本身）。 */
	@Override
	public void accept(ToolProgress progress) {
		emit(progress);
	}

	/**
	 * 订阅状态事件。
	 * <p>
	 * 会先按顺序回放订阅前缓存的事件，之后实时转发；重复调用会替换旧的订阅方。
	 * 订阅在 job 完成后调用时只回放已缓存的事件（通常为空）。
	 * </p>
	 *
	 * @param sink 事件接收方，可为 null（等于取消订阅）
	 */
	public void listen(Consumer<ToolProgress> sink) {
		synchronized (status) {
			if (status.closed) {
				// 已经结束：不再保存订阅方（终态由管理器按 future 完成情况发）
				return;
			}
			status.listener = sink;
			if (sink != null) {
				for (ToolProgress progress : status.buffered) {
					try {
						sink.accept(progress);
					} catch (Throwable ex) {
						ex.printStackTrace();
					}
				}
			}
			status.buffered.clear();
		}
	}

	/**
	 * 最近一次上报的状态；没有上报过时为 null。
	 * <p>任务帧等只需要快照的地方用它，不必订阅事件。</p>
	 *
	 * @return 最近一条进度，可为 null
	 */
	public ToolProgress getLastProgress() {
		synchronized (status) {
			return status.last;
		}
	}

	/**
	 * 注册取消回调，job 被 {@link #cancel(boolean)} 时执行一次。
	 * <p>
	 * 如果 job 已经取消，回调会立即执行；回调在锁外运行，可以安全地终止子进程等资源。
	 * 重复注册会覆盖之前的回调。
	 * </p>
	 *
	 * @param action 取消回调，可为 null
	 */
	public void onCancel(Runnable action) {
		if (action == null) {
			return;
		}
		boolean fire = false;
		boolean cancelNow = false;
		synchronized (cancelLock) {
			if (cancelFired || isCancelled()) {
				cancelFired = true;
				fire = true;
			} else if (!isDone()) {
				cancelAction = action;
				if (cancelRequested) {
					cancelFired = true;
					cancelAction = null;
					fire = true;
					cancelNow = true;
				}
			}
		}
		if (cancelNow) {
			if (cancel(true)) {
				runCancelAction(action);
			}
		} else if (fire) {
			runCancelAction(action);
		}
	}

	/**
	 * 请求取消任务，但只有注册过取消回调的 job 才真正取消。
	 * <p>
	 * 回调尚未注册时先记下请求，等 {@link #onCancel(Runnable)} 注册时立即取消并执行回调；
	 * 没有取消回调的工具保持原有取消路径（例如先向本地模型下发取消请求）。
	 * </p>
	 *
	 * @param mayInterruptIfRunning 是否允许中断任务线程
	 * @return 是否已经取消
	 */
	public boolean requestCancellation(boolean mayInterruptIfRunning) {
		synchronized (cancelLock) {
			if (cancelFired || isCancelled()) {
				return true;
			}
			if (cancelAction == null) {
				if (isDone()) {
					return false;
				}
				cancelRequested = true;
				return false;
			}
		}
		return cancel(mayInterruptIfRunning);
	}

	@Override
	public boolean complete(T value) {
		boolean done = super.complete(value);
		if (done) {
			close();
		}
		return done;
	}

	@Override
	public boolean completeExceptionally(Throwable ex) {
		boolean done = super.completeExceptionally(ex);
		if (done) {
			close();
		}
		return done;
	}

	@Override
	public boolean cancel(boolean mayInterruptIfRunning) {
		boolean cancelled = super.cancel(mayInterruptIfRunning);
		if (cancelled) {
			close();
			fireCancel();
		}
		return cancelled;
	}

	/** 执行并清除取消回调；与 {@link #onCancel(Runnable)} 竞争时保证只执行一次。 */
	private void fireCancel() {
		Runnable action;
		synchronized (cancelLock) {
			if (cancelFired) {
				return;
			}
			cancelFired = true;
			action = cancelAction;
			cancelAction = null;
		}
		runCancelAction(action);
	}

	private static void runCancelAction(Runnable action) {
		if (action == null) {
			return;
		}
		try {
			action.run();
		} catch (Throwable ex) {
			ex.printStackTrace();
		}
	}

	/**
	 * 派生阶段也创建 job，并与当前 job 共享状态。
	 * <p>这样 {@code job.thenApply(...)} 的结果仍是 job，包装器不会把状态弄丢。</p>
	 */
	@Override
	public <U> CompletableFuture<U> newIncompleteFuture() {
		return new ToolJob<>(status);
	}

	/** 上报一条事件：有订阅方时直接转发，否则缓存；完成后丢弃。 */
	private void emit(ToolProgress progress) {
		if (progress == null) {
			return;
		}
		synchronized (status) {
			if (status.closed || isDone()) {
				return;
			}
			status.last = progress;
			if (status.listener != null) {
				try {
					status.listener.accept(progress);
				} catch (Throwable ex) {
					ex.printStackTrace();
				}
			} else {
				if (status.buffered.size() >= MAX_BUFFERED_EVENTS) {
					status.buffered.pollFirst();
				}
				status.buffered.addLast(progress);
			}
		}
	}

	/** 完成后停止接收事件并释放缓存。 */
	private void close() {
		synchronized (status) {
			status.closed = true;
			status.listener = null;
			status.buffered.clear();
		}
	}

	/** job 的共享状态。 */
	private static final class Status {
		private final ArrayDeque<ToolProgress> buffered = new ArrayDeque<>();
		private Consumer<ToolProgress> listener;
		private ToolProgress last;
		private boolean closed;
	}
}
