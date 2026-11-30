package com.khjxiaogu.aiwuxia.llm.toolcall;

/**
 * 异步工具任务监听器。
 * <p>
 * 由会话实现并注册到 {@link ToolCallManager}。任务完成回调可能发生在任意线程，
 * 实现方应只做轻量状态更新，把耗时的消息发送、续跑等操作调度到会话自己的命令线程。
 * </p>
 */
public interface ToolTaskListener {

	/** 任务已创建。默认空实现。 */
	default void onToolTaskCreated(ToolTask task) {
	}

	/**
	 * 任务执行中上报了新的进度（queued/running/百分比）。
	 * <p>
	 * 只在工具返回了 {@link com.khjxiaogu.aiwuxia.llm.ToolJob} 时触发；可能发生在任意线程，
	 * 实现方应只做轻量状态更新。默认空实现。
	 * </p>
	 *
	 * @param task 有进度更新的任务
	 */
	default void onToolTaskProgress(ToolTask task) {
	}

	/** 任务成功完成。 */
	default void onToolTaskCompleted(ToolTask task) {
	}

	/** 任务失败。默认转调 {@link #onToolTaskCompleted(ToolTask)}，需要区分的实现可覆盖。 */
	default void onToolTaskFailed(ToolTask task) {
		onToolTaskCompleted(task);
	}
}
