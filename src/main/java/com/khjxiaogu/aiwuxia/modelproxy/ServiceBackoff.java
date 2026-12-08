package com.khjxiaogu.aiwuxia.modelproxy;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * 本地模型服务（处理器）的执行队列。
 * <p>
 * 每个服务（{@link ModelType}）一条串行队列：同一时刻只执行一个任务，并且同一个处理器的两次执行
 * 之间至少间隔 {@value #DEFAULT_DELAY_MS} 毫秒（{@code -D}{@link #DELAY_PROPERTY} 可调）。此外，
 * 还可以给服务配置退避系数：上一次调用结束后要再等 {@code 上次运行耗时 × 系数}，与固定间隔相加
 * 之后再开始下一次调用。
 * </p>
 * <p>
 * 排队同时考虑<b>到达时间</b>与<b>调用者公平</b>：每个调用者本轮最多执行一个任务，谁先轮到由
 * 各自队首任务的到达时间决定（先到达的先执行）；同一调用者内部严格按到达顺序。一个调用者本轮
 * 执行过后，它剩下的任务“退避”到下一轮，其它还没轮到过的调用者先执行。这样既保留“先到达先执行”，
 * 又不会让一个人连续提交多个任务把别人的任务堵在后面。调用者标识由服务器下发（随机值，与真实用户无关）。
 * </p>
 * <p>
 * 退避只是队列内部顺序：对外仍然只上报“排队中”（以及本任务排第几），不单独暴露退避状态。
 * </p>
 * <p>
 * 排队期间上报 {@code queued(queue_eta, eta)}：
 * </p>
 * <ul>
 *   <li>{@code queue_eta}：还要等多久才开始——正执行任务的剩余时间 + 该服务固定间隔与退避冷却 +
 *       按轮转顺序排在前面所有任务的预计耗时（各自由处理器 {@code estimateEtaMs} 估算）及其间隔之和；</li>
 *   <li>{@code eta}：本任务预计耗时。</li>
 * </ul>
 * <p>
 * 退避系数通过系统属性配置，按服务覆盖，缺省为 0（不启用）：
 * </p>
 * <ul>
 *   <li>{@code -DlocalModelBackoff=比例}：所有服务的默认系数；</li>
 *   <li>{@code -DlocalModelBackoffSdxl=比例}、{@code -DlocalModelBackoffQwen=比例}、
 *       {@code -DlocalModelBackoffH3=比例}、{@code -DlocalModelBackoffSvs=比例}、
 *       {@code -DlocalModelBackoffAudio=比例}：单个服务的系数，优先于默认值。</li>
 * </ul>
 */
public final class ServiceBackoff {

	/** 系统属性前缀：{@code localModelBackoff}。 */
	public static final String PROPERTY_PREFIX = "localModelBackoff";
	/** 所有服务的默认系数属性名（未写后缀）。 */
	public static final String DEFAULT_PROPERTY = PROPERTY_PREFIX;
	/** 同一处理器两次执行之间的固定间隔属性名。 */
	public static final String DELAY_PROPERTY = "localModelServiceDelayMs";
	/** 默认固定间隔：500 毫秒。 */
	public static final long DEFAULT_DELAY_MS = 500L;
	/** 排队等待的轮询间隔（毫秒）：用于及时响应取消与冷却结束。 */
	private static final long WAIT_POLL_MS = 250L;
	/** 排队信息的最小上报间隔（毫秒）。 */
	private static final long REPORT_INTERVAL_MS = 1000L;

	/** 服务显示名（用于日志，例如“SDXL 生图”）。 */
	private final String displayName;
	/** 退避系数：冷却时长 = 上一次运行耗时 × 该系数；0 表示不启用。 */
	private final double factor;
	/** 同一处理器两次执行之间的固定间隔（毫秒）。 */
	private final long delayMs;
	/** 保护队列、冷却与运行状态。 */
	private final Object lock = new Object();
	/** 等待执行的队列：调用者 → 该调用者的任务（按到达顺序）。 */
	private final Map<String, Deque<Ticket>> queues = new LinkedHashMap<>();
	/**
	 * 本轮已经执行过的调用者。
	 * <p>
	 * 本轮它们不再参与竞争；等所有有任务的调用者都执行过一次后清空，开始新一轮。
	 * 对外仍然只表现为“排队中”，不单独暴露退避状态。
	 * </p>
	 */
	private final Set<String> servedThisRound = new LinkedHashSet<>();
	/** 全局入队序号：到达时间相同时按入队先后稳定排序。 */
	private static final AtomicLong SEQUENCE = new AtomicLong();
	/** 下一次允许进入执行的退避冷却结束时间（毫秒时间戳）；0 表示没有冷却。 */
	private long readyAt;
	/** 上一次任务结束的时间（毫秒时间戳）；0 表示还没执行过任务。 */
	private long lastEndAt;
	/** 当前是否有任务正在执行。 */
	private boolean busy;
	/** 正在执行的任务。 */
	private Ticket runningTicket;
	/** 正在执行任务的开始时间（毫秒时间戳）。 */
	private long runningStartedAt;
	/** 正在执行任务上报的预计总耗时（毫秒）；0 表示还没上报。 */
	private volatile long runningEtaMs;
	/** 最近一次执行耗时（毫秒），供诊断。 */
	private volatile long lastDurationMs;

	/**
	 * @param displayName 服务显示名，用于日志
	 * @param factor      退避系数（非正数表示不启用）
	 */
	public ServiceBackoff(String displayName, double factor) {
		this(displayName, factor, resolveDelayMs());
	}

	/**
	 * @param displayName 服务显示名，用于日志
	 * @param factor      退避系数（非正数表示不启用）
	 * @param delayMs     同一处理器两次执行之间的固定间隔（毫秒），负数按 0 处理
	 */
	public ServiceBackoff(String displayName, double factor, long delayMs) {
		this.displayName = displayName == null || displayName.trim().isEmpty() ? "本地模型"
				: displayName.trim();
		this.factor = Double.isNaN(factor) || factor <= 0d ? 0d : factor;
		this.delayMs = Math.max(0L, delayMs);
	}

	/**
	 * 按系统属性创建某个服务的执行队列。
	 *
	 * @param type        服务类型
	 * @param displayName 服务显示名
	 * @return 执行队列
	 */
	public static ServiceBackoff forService(ModelType type, String displayName) {
		return new ServiceBackoff(displayName, resolveFactor(type));
	}

	/**
	 * 读取某个服务的退避系数。
	 *
	 * @param type 服务类型
	 * @return 系数；未配置或非法时返回 0（不启用）
	 */
	public static double resolveFactor(ModelType type) {
		double fallback = parse(System.getProperty(DEFAULT_PROPERTY, ""), 0d);
		if (type == null) {
			return fallback;
		}
		String raw = System.getProperty(propertyName(type), "").trim();
		if (raw.isEmpty()) {
			return fallback;
		}
		return parse(raw, fallback);
	}

	/** 读取同一处理器两次执行之间的固定间隔，非法值回退默认值。 */
	public static long resolveDelayMs() {
		String raw = System.getProperty(DELAY_PROPERTY, "").trim();
		if (raw.isEmpty()) {
			return DEFAULT_DELAY_MS;
		}
		try {
			long value = Long.parseLong(raw);
			return value >= 0L ? value : DEFAULT_DELAY_MS;
		} catch (NumberFormatException ex) {
			return DEFAULT_DELAY_MS;
		}
	}

	/**
	 * 某个服务系数对应的系统属性名，例如 {@code localModelBackoffSdxl}。
	 *
	 * @param type 服务类型
	 * @return 属性名
	 */
	public static String propertyName(ModelType type) {
		String name = type == null ? "" : type.name();
		if (name.isEmpty()) {
			return DEFAULT_PROPERTY;
		}
		String camel = name.substring(0, 1).toUpperCase(Locale.ROOT) + name.substring(1).toLowerCase(Locale.ROOT);
		return PROPERTY_PREFIX + camel;
	}

	/** 解析比例；空值/非法/负数按默认值处理。 */
	private static double parse(String raw, double fallback) {
		if (raw == null || raw.trim().isEmpty()) {
			return fallback;
		}
		try {
			double value = Double.parseDouble(raw.trim());
			if (Double.isNaN(value) || Double.isInfinite(value) || value < 0d) {
				return fallback;
			}
			return value;
		} catch (NumberFormatException ex) {
			return fallback;
		}
	}

	/** 是否启用了退避系数（固定间隔不受此开关影响，始终生效）。 */
	public boolean enabled() {
		return factor > 0d;
	}

	/** 退避系数。 */
	public double getFactor() {
		return factor;
	}

	/** 同一处理器两次执行之间的固定间隔（毫秒）。 */
	public long getDelayMs() {
		return delayMs;
	}

	/** 最近一次执行耗时（毫秒）；还没执行过时为 0。 */
	public long getLastDurationMs() {
		return lastDurationMs;
	}

	/** 当前是否处于冷却/间隔中（仅供诊断）。 */
	public boolean cooling() {
		synchronized (lock) {
			return System.currentTimeMillis() < nextStartLocked();
		}
	}

	/**
	 * 排入本服务的执行队列并等待轮到自己执行（不区分调用者，全部视为同一个调用者）。
	 *
	 * @param progress  进度上报入口，可为 null
	 * @param taskEtaMs 本任务预计总耗时（毫秒，由处理器估算；未知时传 0）
	 * @return 本次执行开始的时间戳（毫秒）
	 * @throws IllegalStateException 等待期间线程被中断（通常是任务被取消）
	 */
	public long awaitTurn(LocalModelClient.ProgressReporter progress, long taskEtaMs) {
		return awaitTurn(progress, taskEtaMs, "", "", 0L);
	}

	/**
	 * 排入本服务的执行队列并等待轮到自己执行（没有到达时间，按当前时间处理）。
	 *
	 * @param progress  进度上报入口，可为 null
	 * @param taskEtaMs 本任务预计总耗时（毫秒，由处理器估算；未知时传 0）
	 * @param reqid     请求 ID（用于排队状态上报；可为 null）
	 * @param caller    调用者标识（服务器下发的随机值；可为 null）
	 * @return 本次执行开始的时间戳（毫秒）
	 * @throws IllegalStateException 等待期间线程被中断（通常是任务被取消）
	 */
	public long awaitTurn(LocalModelClient.ProgressReporter progress, long taskEtaMs, String reqid,
			String caller) {
		return awaitTurn(progress, taskEtaMs, reqid, caller, 0L);
	}

	/**
	 * 排入本服务的执行队列并等待轮到自己执行。
	 * <p>
	 * 每个调用者本轮最多执行一个任务：还没轮到过的调用者里，队首任务到达最早的先执行；
	 * 同一调用者内部严格按到达顺序。调用者标识为空时视为同一个调用者。
	 * </p>
	 *
	 * @param progress      进度上报入口，可为 null
	 * @param taskEtaMs     本任务预计总耗时（毫秒，由处理器估算；未知时传 0）
	 * @param reqid         请求 ID（用于排队状态上报；可为 null）
	 * @param caller        调用者标识（服务器下发的随机值；可为 null）
	 * @param arrivalTimeMs 任务到达本节点的时间（毫秒时间戳），非正数表示未知、按当前时间处理
	 * @return 本次执行开始的时间戳（毫秒）
	 * @throws IllegalStateException 等待期间线程被中断（通常是任务被取消）
	 */
	public long awaitTurn(LocalModelClient.ProgressReporter progress, long taskEtaMs, String reqid,
			String caller, long arrivalTimeMs) {
		return awaitTurn(progress, taskEtaMs, reqid, caller, arrivalTimeMs, null);
	}

	/**
	 * 排入本服务的执行队列并等待轮到自己执行，可带“附件是否就绪”检查。
	 * <p>
	 * 未就绪的任务照常入队（仍出现在排队快照里），但不会获得执行权，视为排在队尾；
	 * 其它已就绪任务可以越过它执行。任务附件全部取完后由调用方唤醒队列即可。
	 * </p>
	 *
	 * @param progress      进度上报入口，可为 null
	 * @param taskEtaMs     本任务预计总耗时（毫秒，由处理器估算；未知时传 0）
	 * @param reqid         请求 ID（用于排队状态上报；可为 null）
	 * @param caller        调用者标识（服务器下发的随机值；可为 null）
	 * @param arrivalTimeMs 任务到达本节点的时间（毫秒时间戳），非正数表示未知、按当前时间处理
	 * @param attachmentsReady 附件就绪检查，null 表示始终就绪
	 * @return 本次执行开始的时间戳（毫秒）
	 * @throws IllegalStateException 等待期间线程被中断（通常是任务被取消）
	 */
	public long awaitTurn(LocalModelClient.ProgressReporter progress, long taskEtaMs, String reqid,
			String caller, long arrivalTimeMs, BooleanSupplier attachmentsReady) {
		Ticket ticket = new Ticket(taskEtaMs, reqid, callerKey(caller), arrivalTimeMs, attachmentsReady);
		synchronized (lock) {
			enqueueLocked(ticket);
			// 新任务入队：唤醒正在等待的其它任务重新评估（空闲服务会马上看到轮到自己）
			lock.notifyAll();
		}
		long lastReportAt = 0L;
		try {
			while (true) {
				long now = System.currentTimeMillis();
				long queueEta;
				boolean report;
				synchronized (lock) {
					if (isNextLocked(ticket) && !busy && now >= nextStartLocked()) {
						grantLocked(ticket);
						return now;
					}
					queueEta = queueEtaLocked(ticket, now);
					report = now - lastReportAt >= REPORT_INTERVAL_MS;
					if (report) {
						lastReportAt = now;
					}
				}
				if (report) {
					reportQueued(progress, queueEta, ticket.estDurationMs);
				}
				synchronized (lock) {
					// 分段等待：既及时响应 release 的通知，也能在间隔/冷却结束时自己醒来
					lock.wait(WAIT_POLL_MS);
				}
			}
		} catch (InterruptedException ex) {
			synchronized (lock) {
				removeLocked(ticket);
				lock.notifyAll();
			}
			Thread.currentThread().interrupt();
			throw new IllegalStateException("等待" + displayName + "执行队列被中断", ex);
		}
	}

	/** 调用者键：空值统一按“未知调用者”处理。 */
	private static String callerKey(String caller) {
		return caller == null ? "" : caller.trim();
	}

	/** 入队：同一调用者内部保持到达顺序。 */
	private void enqueueLocked(Ticket ticket) {
		queues.computeIfAbsent(ticket.caller, k -> new ArrayDeque<>()).addLast(ticket);
	}

	/** 该任务是否是下一个可执行任务（本轮未执行过的调用者里，队首已就绪任务到达最早的那个）。 */
	private boolean isNextLocked(Ticket ticket) {
		return nextTicketLocked() == ticket;
	}

	/**
	 * 选出下一个可执行任务：本轮还没执行过的调用者里，任务已就绪且到达最早的先执行
	 * （到达时间相同按入队先后）；未就绪的任务被跳过、视为队尾。本轮所有有可执行任务的
	 * 调用者都执行过一次后开始新一轮。必须在持锁状态下调用。
	 */
	private Ticket nextTicketLocked() {
		while (true) {
			Ticket best = null;
			for (Map.Entry<String, Deque<Ticket>> entry : queues.entrySet()) {
				if (servedThisRound.contains(entry.getKey())) {
					continue;
				}
				Ticket head = firstReadyLocked(entry.getValue());
				if (head == null) {
					continue;
				}
				if (best == null || head.arrivedBefore(best)) {
					best = head;
				}
			}
			if (best != null) {
				return best;
			}
			if (servedThisRound.isEmpty()) {
				return null;
			}
			servedThisRound.clear();
		}
	}

	/** 调用者队列里第一个已就绪的任务；都未就绪时返回 null。 */
	private static Ticket firstReadyLocked(Deque<Ticket> callerQueue) {
		for (Ticket ticket : callerQueue) {
			if (ticket.isReady()) {
				return ticket;
			}
		}
		return null;
	}

	/** 授予队首任务：该调用者本轮执行过，剩下的任务等下一轮。 */
	private void grantLocked(Ticket ticket) {
		Deque<Ticket> callerQueue = queues.get(ticket.caller);
		if (callerQueue != null) {
			callerQueue.removeFirstOccurrence(ticket);
			if (callerQueue.isEmpty()) {
				queues.remove(ticket.caller);
			}
		}
		servedThisRound.add(ticket.caller);
		busy = true;
		runningTicket = ticket;
		runningStartedAt = System.currentTimeMillis();
		runningEtaMs = 0L;
	}

	/** 把任务从等待队列移除（中断/取消时使用）。 */
	private void removeLocked(Ticket ticket) {
		Deque<Ticket> callerQueue = queues.get(ticket.caller);
		if (callerQueue == null) {
			return;
		}
		if (callerQueue.removeFirstOccurrence(ticket) && callerQueue.isEmpty()) {
			queues.remove(ticket.caller);
		}
	}

	/**
	 * 记录正在执行的任务上报的预计总耗时，供排队任务计算“前面任务还要多久”。
	 *
	 * @param etaMs 预计总耗时（毫秒），非正数忽略
	 */
	public void updateRunningEta(long etaMs) {
		if (etaMs <= 0L) {
			return;
		}
		synchronized (lock) {
			if (busy) {
				runningEtaMs = etaMs;
			}
		}
	}

	/**
	 * 任务结束：记录本次耗时、设置退避冷却，并释放执行队列。
	 *
	 * @param startedAt 本次执行开始时间（毫秒时间戳），非正数时只用当前时间结束
	 */
	public void release(long startedAt) {
		synchronized (lock) {
			long now = System.currentTimeMillis();
			long duration = startedAt > 0L ? Math.max(0L, now - startedAt) : 0L;
			lastDurationMs = duration;
			long cooldown = factor > 0d ? (long) Math.floor(duration * factor) : 0L;
			if (cooldown > 0L) {
				readyAt = Math.max(readyAt, now + cooldown);
			}
			lastEndAt = now;
			busy = false;
			runningTicket = null;
			runningEtaMs = 0L;
			lock.notifyAll();
		}
	}

	/** 唤醒排队中的线程重新评估（例如某个任务的附件已经取完）。 */
	public void wake() {
		synchronized (lock) {
			lock.notifyAll();
		}
	}

	/** 服务空闲时下一次任务最早可以开始的时间；还没执行过任务时为 0。 */
	private long nextStartLocked() {
		if (lastEndAt <= 0L) {
			return 0L;
		}
		// 固定间隔与退避冷却相加：两次执行之间至少间隔 delayMs，冷却另算
		long base = Math.max(lastEndAt, readyAt);
		return base + delayMs;
	}

	/**
	 * 计算某个排队任务还要等多久才开始：正执行任务的剩余时间 + 固定间隔/退避冷却 +
	 * 按调用者轮转顺序排在它前面的所有任务的预计耗时及间隔之和；服务空闲时只等上一次任务结束后的间隔。
	 */
	private long queueEtaLocked(Ticket self, long now) {
		long sum;
		if (busy) {
			// 运行中任务的剩余时间 + 它结束后要等的固定间隔与退避冷却
			long totalEst = runningEtaMs;
			if (totalEst <= 0L && runningTicket != null) {
				totalEst = runningTicket.estDurationMs;
			}
			long remaining;
			if (totalEst > 0L) {
				remaining = Math.max(0L, runningStartedAt + totalEst - now);
			} else {
				remaining = 0L;
			}
			sum = remaining + gapAfter(totalEst);
		} else {
			sum = Math.max(0L, nextStartLocked() - now);
		}
		for (Ticket ahead : plannedOrderLocked()) {
			if (ahead == self) {
				break;
			}
			long est = Math.max(0L, ahead.estDurationMs);
			sum += est + gapAfter(est);
		}
		return sum;
	}

	/**
	 * 当前排队任务的计划执行顺序：每个调用者本轮最多取一个任务，轮到谁由队首已就绪任务的
	 * 到达时间决定；同一调用者内部保持到达顺序。未就绪（附件未取完）的任务统一排在队尾。
	 * 必须在持锁状态下调用。
	 */
	private List<Ticket> plannedOrderLocked() {
		Map<String, List<Ticket>> lists = new LinkedHashMap<>();
		List<Ticket> notReady = new ArrayList<>();
		for (Map.Entry<String, Deque<Ticket>> entry : queues.entrySet()) {
			List<Ticket> ready = new ArrayList<>();
			for (Ticket ticket : entry.getValue()) {
				if (ticket.isReady()) {
					ready.add(ticket);
				} else {
					notReady.add(ticket);
				}
			}
			if (!ready.isEmpty()) {
				lists.put(entry.getKey(), ready);
			}
		}
		Map<String, Integer> indexes = new LinkedHashMap<>();
		Set<String> served = new LinkedHashSet<>(servedThisRound);
		List<Ticket> order = new ArrayList<>();
		while (true) {
			String best = null;
			Ticket bestHead = null;
			for (Map.Entry<String, List<Ticket>> entry : lists.entrySet()) {
				String caller = entry.getKey();
				if (served.contains(caller)) {
					continue;
				}
				Integer rawIndex = indexes.get(caller);
				int index = rawIndex == null ? 0 : rawIndex.intValue();
				if (index >= entry.getValue().size()) {
					continue;
				}
				Ticket head = entry.getValue().get(index);
				if (bestHead == null || head.arrivedBefore(bestHead)) {
					best = caller;
					bestHead = head;
				}
			}
			if (best == null) {
				// 本轮全部执行完：所有调用者重新参与竞争
				if (served.isEmpty()) {
					break;
				}
				served.clear();
				continue;
			}
			Integer rawIndex = indexes.get(best);
			int index = rawIndex == null ? 0 : rawIndex.intValue();
			order.add(lists.get(best).get(index));
			indexes.put(best, Integer.valueOf(index + 1));
			served.add(best);
		}
		// 未就绪任务视为排在队尾，按到达时间稳定排序
		notReady.sort((first, second) -> {
			if (first.arrivedBefore(second)) {
				return -1;
			}
			return second.arrivedBefore(first) ? 1 : 0;
		});
		order.addAll(notReady);
		return order;
	}

	/**
	 * 当前排队顺序快照：按计划执行顺序返回仍在排队（尚未开始执行）的请求 ID。
	 *
	 * @return 请求 ID 列表，永不为 null
	 */
	public List<String> snapshot() {
		List<String> reqids = new ArrayList<>();
		synchronized (lock) {
			for (Ticket ticket : plannedOrderLocked()) {
				if (!ticket.reqid.isEmpty()) {
					reqids.add(ticket.reqid);
				}
			}
		}
		return reqids;
	}

	/**
	 * 带到达时间的排队快照：按计划执行顺序返回仍在排队的任务，供连接器合并成节点级队列
	 * （多个处理器同时有任务时按到达时间决定先后）。
	 *
	 * @return 排队任务列表，永不为 null
	 */
	public List<QueuedTask> queuedSnapshot() {
		List<QueuedTask> queued = new ArrayList<>();
		synchronized (lock) {
			for (Ticket ticket : plannedOrderLocked()) {
				if (!ticket.reqid.isEmpty()) {
					queued.add(new QueuedTask(ticket.reqid, ticket.arrivalTimeMs, ticket.sequence));
				}
			}
		}
		return queued;
	}

	/** 一个排队快照项：请求 ID、到达时间与入队序号（到达时间相同时按序号稳定排序）。 */
	public static final class QueuedTask {
		/** 请求 ID。 */
		public final String reqid;
		/** 任务到达本节点的时间（毫秒时间戳）。 */
		public final long arrivalTimeMs;
		/** 全局入队序号。 */
		private final long sequence;

		private QueuedTask(String reqid, long arrivalTimeMs, long sequence) {
			this.reqid = reqid;
			this.arrivalTimeMs = arrivalTimeMs;
			this.sequence = sequence;
		}

		/** 本任务是否应排在另一个任务之前：先比到达时间，再比入队序号。 */
		public boolean arrivedBefore(QueuedTask other) {
			return other != null && (arrivalTimeMs < other.arrivalTimeMs
					|| (arrivalTimeMs == other.arrivalTimeMs && sequence < other.sequence));
		}
	}

	/** 一个任务结束后的间隔：固定间隔 + 按系数折算的退避冷却。 */
	private long gapAfter(long durationMs) {
		long cooldown = factor > 0d ? (long) Math.floor(Math.max(0L, durationMs) * factor) : 0L;
		return cooldown + delayMs;
	}

	/** 上报排队中与两个预计时间；相同内容会被 {@link LocalModelClient} 自动去重。 */
	private void reportQueued(LocalModelClient.ProgressReporter progress, long queueEtaMs, long taskEtaMs) {
		if (progress == null) {
			return;
		}
		try {
			progress.queued("排队中", queueEtaMs, taskEtaMs);
		} catch (Throwable ignored) {
			// 进度只是展示，失败不影响执行
		}
	}

	/** 一个排队中的任务。 */
	private static final class Ticket {
		/** 本任务的预计耗时（毫秒，由 API 估算；0 表示未知）。 */
		final long estDurationMs;
		/** 请求 ID（排队状态上报用；可为空串）。 */
		final String reqid;
		/** 调用者标识：同一调用者内部保持到达顺序，不同调用者之间按到达时间轮转。 */
		final String caller;
		/** 任务到达本节点的时间（毫秒时间戳）。 */
		final long arrivalTimeMs;
		/** 全局入队序号：到达时间相同时按入队先后稳定排序。 */
		final long sequence;
		/** 附件是否已全部取完；null 表示始终就绪。 */
		final BooleanSupplier attachmentsReady;

		Ticket(long estDurationMs, String reqid, String caller, long arrivalTimeMs) {
			this(estDurationMs, reqid, caller, arrivalTimeMs, null);
		}

		Ticket(long estDurationMs, String reqid, String caller, long arrivalTimeMs,
				BooleanSupplier attachmentsReady) {
			this.estDurationMs = Math.max(0L, estDurationMs);
			this.reqid = reqid == null ? "" : reqid.trim();
			this.caller = caller;
			this.arrivalTimeMs = arrivalTimeMs > 0L ? arrivalTimeMs : System.currentTimeMillis();
			this.sequence = SEQUENCE.incrementAndGet();
			this.attachmentsReady = attachmentsReady;
		}

		/** 附件是否已经全部取完（检查失败按就绪处理，避免任务卡死）。 */
		boolean isReady() {
			if (attachmentsReady == null) {
				return true;
			}
			try {
				return attachmentsReady.getAsBoolean();
			} catch (Throwable ex) {
				return true;
			}
		}

		/** 本任务是否应排在另一个任务之前：先比到达时间，再比入队序号。 */
		boolean arrivedBefore(Ticket other) {
			return other != null && (arrivalTimeMs < other.arrivalTimeMs
					|| (arrivalTimeMs == other.arrivalTimeMs && sequence < other.sequence));
		}
	}

	@Override
	public String toString() {
		return displayName + "(固定间隔 " + delayMs + "ms，退避系数 " + factor
				+ (cooling() ? "，冷却中" : "") + ")";
	}
}
