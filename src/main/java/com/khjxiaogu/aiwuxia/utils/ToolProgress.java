package com.khjxiaogu.aiwuxia.utils;

/**
 * 一次本地模型任务的进度。
 * <p>
 * 由本地模型连接器上报、经 {@link com.khjxiaogu.aiwuxia.modelproxy.LocalModelHandshaker} 转交给
 * 正在执行该工具调用的线程。只用于展示，不写入历史。
 * </p>
 * <p>
 * 排队序号 {@link #getQueuePosition()} 只表示“本任务在当前服务队列里排第几个”，
 * 不携带队列总长度等其它信息。
 * </p>
 */
public final class ToolProgress {

	/** 排队中：正在等待本地模型资源锁，或等待同一服务的上一任务结束/调用冷却。 */
	public static final String STATUS_QUEUED = "queued";
	/** 执行中：请求已经下发给本地软件。 */
	public static final String STATUS_RUNNING = "running";

	private final String status;
	private final Double progress;
	private final Long etaMs;
	private final Long queueEtaMs;
	private final String message;
	/** 本任务在其服务队列中的序号（1 起，仅排队状态有意义）；未知时为 null。 */
	private final Integer queuePosition;

	/**
	 * @param status   状态（{@link #STATUS_QUEUED} / {@link #STATUS_RUNNING}）
	 * @param progress 进度比例，0~1，可为 null
	 * @param etaMs    预计总耗时（毫秒），可为 null
	 * @param message  说明，可为 null
	 */
	public ToolProgress(String status, Double progress, Long etaMs, String message) {
		this(status, progress, etaMs, null, message);
	}

	/**
	 * @param status     状态（{@link #STATUS_QUEUED} / {@link #STATUS_RUNNING}）
	 * @param progress   进度比例，0~1，可为 null
	 * @param etaMs      本任务预计总耗时（毫秒），可为 null
	 * @param queueEtaMs 排队预计时长（毫秒，仅排队状态有意义），可为 null
	 * @param message    说明，可为 null
	 */
	public ToolProgress(String status, Double progress, Long etaMs, Long queueEtaMs, String message) {
		this(status, progress, etaMs, queueEtaMs, message, null);
	}

	/**
	 * @param status        状态（{@link #STATUS_QUEUED} / {@link #STATUS_RUNNING}）
	 * @param progress      进度比例，0~1，可为 null
	 * @param etaMs         本任务预计总耗时（毫秒），可为 null
	 * @param queueEtaMs    排队预计时长（毫秒，仅排队状态有意义），可为 null
	 * @param message       说明，可为 null
	 * @param queuePosition 本任务在服务队列中的序号（1 起），未知时为 null
	 */
	public ToolProgress(String status, Double progress, Long etaMs, Long queueEtaMs, String message,
			Integer queuePosition) {
		this.status = status == null || status.isEmpty() ? STATUS_RUNNING : status;
		this.progress = progress == null ? null : Double.valueOf(Math.max(0d, Math.min(1d, progress)));
		this.etaMs = etaMs == null || etaMs <= 0 ? null : etaMs;
		this.queueEtaMs = queueEtaMs == null || queueEtaMs <= 0 ? null : queueEtaMs;
		this.message = message == null ? "" : message;
		this.queuePosition = queuePosition == null || queuePosition.intValue() <= 0 ? null : queuePosition;
	}

	/** 状态字符串。 */
	public String getStatus() {
		return status;
	}

	/** 进度比例，可为 null。 */
	public Double getProgress() {
		return progress;
	}

	/** 本任务预计总耗时（毫秒），可为 null。 */
	public Long getEtaMs() {
		return etaMs;
	}

	/** 排队预计时长（毫秒，仅排队状态有意义），可为 null。 */
	public Long getQueueEtaMs() {
		return queueEtaMs;
	}

	/** 说明文本，没有时为空串。 */
	public String getMessage() {
		return message;
	}

	/** 本任务在服务队列中的序号（1 起）；未知或非排队状态时为 null。 */
	public Integer getQueuePosition() {
		return queuePosition;
	}

	@Override
	public String toString() {
		return "ToolProgress [status=" + status + ", progress=" + progress + ", etaMs=" + etaMs + ", queueEtaMs="
				+ queueEtaMs + ", queuePosition=" + queuePosition + ", message=" + message + "]";
	}
}
