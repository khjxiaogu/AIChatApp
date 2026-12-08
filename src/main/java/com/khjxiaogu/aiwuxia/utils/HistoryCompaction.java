package com.khjxiaogu.aiwuxia.utils;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import com.khjxiaogu.aiwuxia.state.history.HistoryHolder;
import com.khjxiaogu.aiwuxia.state.history.HistoryItem;

/**
 * 历史压缩事务：把「调用摘要模型」与「移出旧条目 + 写入新摘要」拆开，让主请求不必等摘要。
 * <p>
 * 一次压缩分三个阶段：
 * </p>
 * <ol>
 *   <li><b>准备</b>（会话命令线程，见 {@link HistoryCompactor#prepare}）：统计 token、选出要移出上下文的
 *       块、拼出待摘要文本。这一步只遍历与字符串拼接，毫秒级，而且是确定性的：它决定本轮之后、
 *       下一轮之前历史的样子，必须在同一线程上完成。</li>
 *   <li><b>后台</b>（本类持有的 {@link SummaryTask}，跑在独立守护线程池里）：只读触发时拍下的历史副本 /
 *       会话状态工作副本并调用摘要模型，产出一个「提交动作」。它<b>不会</b>修改历史容器、不会写会话状态、
 *       不落盘，因此与主请求、历史提交、存档序列化之间没有共享写。</li>
 *   <li><b>提交</b>（会话命令线程 / 回合收尾线程，{@link #commit()}）：
 *       <ul>
 *         <li>摘要成功：先执行提交动作（写新摘要等），再把这些条目移出上下文，一次性生效；</li>
 *         <li>摘要失败 / 超时：整份事务作废，历史与会话状态保持原样，只记日志。</li>
 *       </ul>
 *   </li>
 * </ol>
 * <p>
 * 语义要点：
 * </p>
 * <ul>
 *   <li><b>原子性</b>：提交前不改任何状态；提交时先确认摘要成功，再执行迁移。不存在“条目已移出但摘要还没写”
 *       的中间状态。</li>
 *   <li><b>生效时间</b>：压缩结果从<b>下一轮</b>请求开始生效——本轮请求携带的是完整历史 + 上一版摘要。</li>
 *   <li><b>隔离性</b>：提交前，本轮请求、UI 读取、存档序列化看到的都是旧历史 + 旧摘要。</li>
 *   <li><b>失败语义</b>：摘要失败不再打断本轮回复（旧实现会把异常抛给调用方），只记录日志，下一轮重新尝试压缩。</li>
 * </ul>
 *
 * @see HistoryCompactor
 */
public final class HistoryCompaction {

	/**
	 * 后台摘要任务：在后台线程生成摘要并返回提交动作。
	 * <p>
	 * 实现只能读取触发时拍下的历史副本与会话状态工作副本，并调用模型；返回的 {@link Runnable}
	 * 会稍后在会话命令线程（提交时刻）执行，用来把摘要结果写进真正的历史状态。
	 * </p>
	 */
	public interface SummaryTask {
		/**
		 * 生成摘要。
		 *
		 * @param dialog 准备阶段拼好的待摘要对话文本
		 * @return 提交动作（在提交线程执行，可为 null 表示不需要额外写入）；返回 null 时只做条目移出
		 * @throws Exception 摘要失败
		 */
		Runnable summarize(String dialog) throws Exception;
	}

	/**
	 * 摘要任务线程池：摘要调用是长时间的模型 I/O，因此用独立的缓存线程池，既不复用会话命令线程
	 * （那会让压缩重新阻塞主请求），也不占用公共 {@code ForkJoinPool}；线程全部是守护线程，
	 * 不影响进程退出。
	 */
	private static final ExecutorService SUMMARY_EXEC = Executors.newCachedThreadPool(new ThreadFactory() {
		private final AtomicInteger id = new AtomicInteger();

		@Override
		public Thread newThread(Runnable r) {
			Thread t = new Thread(r, "history-compact-" + id.incrementAndGet());
			t.setDaemon(true);
			return t;
		}
	});

	/** 轮末等待摘要完成的默认上限（毫秒）。 */
	public static final long DEFAULT_TIMEOUT_MILLIS = 180000L;

	/**
	 * 轮末等待摘要的超时上限（毫秒）。
	 * <p>
	 * 摘要还没完成时轮末会等待，这是“结束后等待”的既定行为；上限只是兜底，避免模型异常时把会话
	 * 永久卡住。可用系统属性 {@code -DhistoryCompactTimeoutMs=毫秒} 覆盖（非正数忽略）。
	 * </p>
	 *
	 * @return 超时毫秒数
	 */
	public static long timeoutMillis() {
		String value = System.getProperty("historyCompactTimeoutMs");
		if (value != null) {
			try {
				long parsed = Long.parseLong(value.trim());
				if (parsed > 0) {
					return parsed;
				}
			} catch (NumberFormatException ex) {
				log("忽略非法的 historyCompactTimeoutMs：" + value);
			}
		}
		return DEFAULT_TIMEOUT_MILLIS;
	}

	private static void log(String message) {
		System.out.println("[历史压缩] " + message);
	}

	/** 事务标签（用于日志，通常是应用名或上下文名）。 */
	private final String label;
	/** 本事务要移出上下文的历史容器。 */
	private final HistoryHolder history;
	/** 准备阶段选出的待移出条目（不可变）。 */
	private final List<HistoryItem> items;
	/** 后台摘要任务：完成值是提交动作。 */
	private final CompletableFuture<Runnable> summary;
	/** 已经提交或作废。 */
	private volatile boolean finished;

	private HistoryCompaction(String label, HistoryHolder history, List<HistoryItem> items,
			CompletableFuture<Runnable> summary) {
		this.label = label == null ? "" : label;
		this.history = history;
		this.items = items == null ? Collections.<HistoryItem>emptyList() : items;
		this.summary = summary;
	}

	/**
	 * 启动一份压缩事务：摘要任务立刻在后台线程开跑。
	 *
	 * @param label      事务标签（日志用）
	 * @param history    要移出条目的历史容器
	 * @param items      准备阶段选出的待移出条目
	 * @param task       后台摘要任务
	 * @param dialog     待摘要对话文本
	 * @return 压缩事务
	 */
	public static HistoryCompaction start(String label, HistoryHolder history, List<HistoryItem> items,
			SummaryTask task, String dialog) {
		final String text = dialog == null ? "" : dialog;
		final CompletableFuture<Runnable> result = CompletableFuture.supplyAsync(() -> {
			try {
				return task.summarize(text);
			} catch (RuntimeException ex) {
				throw ex;
			} catch (Exception ex) {
				throw new CompletionException(ex);
			}
		}, SUMMARY_EXEC);
		return new HistoryCompaction(label, history, items, result);
	}

	/**
	 * 事务所属的历史容器。
	 *
	 * @return 历史容器
	 */
	public HistoryHolder getHistory() {
		return history;
	}

	/**
	 * 事务标签（日志用）。
	 *
	 * @return 标签
	 */
	public String getLabel() {
		return label;
	}

	/**
	 * 待移出上下文的条目数。
	 *
	 * @return 条目数
	 */
	public int getItemCount() {
		return items.size();
	}

	/**
	 * 事务是否已经提交或作废。
	 *
	 * @return 已结束时返回 true
	 */
	public boolean isFinished() {
		return finished;
	}

	/**
	 * 按默认上限等待摘要并提交（会话轮末使用）。
	 *
	 * @return 提交成功返回 true；摘要失败 / 超时返回 false（历史零改动）
	 */
	public boolean commit() {
		return commit(timeoutMillis());
	}

	/**
	 * 等待摘要并在当前线程提交事务。
	 * <p>
	 * 必须在会话命令线程或回合收尾线程调用，与请求处理、历史提交、存档序列化天然串行。
	 * 摘要成功时先执行提交动作（写新摘要），再把这些条目移出上下文；任何一步失败都不移出条目。
	 * </p>
	 *
	 * @param timeoutMillis 等待上限（毫秒）；非正数表示一直等待直到摘要结束
	 * @return 提交成功返回 true；摘要失败 / 超时 / 提交动作异常返回 false（历史零改动）
	 */
	public synchronized boolean commit(long timeoutMillis) {
		if (finished) {
			// 重复提交/作废：保持第一次的结论，避免同一批条目被移出两次或摘要被写两次
			return false;
		}
		finished = true;
		Runnable apply;
		try {
			if (timeoutMillis > 0) {
				apply = summary.get(timeoutMillis, TimeUnit.MILLISECONDS);
			} else {
				apply = summary.get();
			}
		} catch (TimeoutException ex) {
			log(label + "：等待摘要超时（" + timeoutMillis + "ms），本轮不提交，历史保持原样");
			return false;
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			log(label + "：等待摘要被中断，本轮不提交，历史保持原样");
			return false;
		} catch (ExecutionException ex) {
			log(label + "：摘要失败，本轮不提交，历史保持原样：" + causeOf(ex));
			return false;
		} catch (Throwable ex) {
			log(label + "：等待摘要异常，本轮不提交，历史保持原样：" + ex);
			return false;
		}
		// 先写新摘要，再移出旧条目：提交动作失败时一条都不移出，保持“要么整体生效、要么完全不动”
		try {
			if (apply != null) {
				apply.run();
			}
		} catch (Throwable ex) {
			log(label + "：写入新摘要失败，本轮不提交，历史保持原样：" + ex);
			return false;
		}
		int removed = 0;
		for (HistoryItem item : items) {
			if (item == null) {
				continue;
			}
			// 期间被撤回/重新生成删除的条目只是软删除，再标记一次无效上下文不会出错
			history.setValidContext(item, false);
			removed++;
		}
		log(label + "：摘要成功，移出 " + removed + " 条 + 写入新摘要（下一轮请求生效）");
		return true;
	}

	/**
	 * 放弃事务：不提交、不改历史。会话关闭或压缩被替换时使用。
	 */
	public synchronized void abort() {
		if (finished) {
			return;
		}
		finished = true;
		// 后台任务已经不需要了；取消不了正在等待模型响应的线程，就让它自己在后台结束
		summary.cancel(false);
	}

	/** 取出异常根因的文字描述，用于日志。 */
	private static String causeOf(ExecutionException ex) {
		Throwable cause = ex.getCause();
		if (cause == null) {
			return ex.toString();
		}
		if (cause instanceof CompletionException && cause.getCause() != null) {
			cause = cause.getCause();
		}
		return cause.toString();
	}
}
