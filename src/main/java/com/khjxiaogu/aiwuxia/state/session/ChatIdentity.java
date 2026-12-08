package com.khjxiaogu.aiwuxia.state.session;

import java.io.Closeable;

/**
 * 一个可被加载/卸载的会话标识。
 * <p>
 * 会话在连接断开后不会立刻卸载：{@link com.khjxiaogu.aiwuxia.AIChatService} 会等引用数归零
 * 并保持一段时间，期间重连（引用增加）会取消计时；计时到点仍然没有引用才真正关闭。
 * </p>
 */
public interface ChatIdentity extends Closeable {
	String getChatId();

	/**
	 * 是否还有活跃引用（连接、正在生成、后台任务）。
	 * <p>延迟卸载用：引用不为 0 时不能关闭会话。</p>
	 *
	 * @return 仍有引用时返回 true
	 */
	boolean hasActiveReferences();

	/**
	 * 尝试把会话标记为「已卸载」。
	 * <p>
	 * 由 {@link com.khjxiaogu.aiwuxia.AIChatService} 在延迟计时到点后调用：
	 * 仍有引用或已经标记过时返回 {@code false}；返回 {@code true} 表示本次由调用方认领卸载，
	 * 保证同一个会话只会被关闭一次。
	 * </p>
	 *
	 * @return 本次成功认领卸载时返回 true
	 */
	boolean claimRelease();
}
