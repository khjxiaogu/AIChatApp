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

import java.io.Closeable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 代码探索子agent的会话注册表与线程池。
 * <p>
 * 一个管理器对应一个工作区与一份配置：它负责创建会话、按 id 检索、列举，以及在一个后台线程池上
 * 串行执行各会话的轮次。归档的会话仍保留在注册表里（可以继续列出与读取历史），但不计入
 * {@link CodeExploreConfig#getMaxSessions()} 的活跃上限，也不会再接受新任务。
 * </p>
 */
public final class CodeExploreManager implements Closeable {

	private final CodeExploreConfig config;
	private final ExecutorService executor;
	private final ScheduledExecutorService housekeeping;
	private final Object lock = new Object();
	private final Map<String, CodeExploreSession> sessions = new LinkedHashMap<>();
	private final AtomicInteger ids = new AtomicInteger();
	private volatile java.util.function.BiConsumer<CodeExploreSession, String> roundEndListener;
	private volatile boolean closed;

	/**
	 * 创建管理器。
	 *
	 * @param config 配置；工作区与上限都在这里
	 */
	public CodeExploreManager(CodeExploreConfig config) {
		this.config = config == null ? new CodeExploreConfig(null) : config;
		this.executor = Executors.newCachedThreadPool(r -> {
			Thread thread = new Thread(r, "code-explore-round");
			thread.setDaemon(true);
			return thread;
		});
		this.housekeeping = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread thread = new Thread(r, "code-explore-housekeeping");
			thread.setDaemon(true);
			return thread;
		});
		if (this.config.getAutoArchiveDays() > 0) {
			// 每 30 分钟检查一次；首次延迟 1 分钟，避免启动时抢 IO
			this.housekeeping.scheduleWithFixedDelay(this::autoArchiveIdle, 1, 30, TimeUnit.MINUTES);
		}
	}

	/** 归档超过 autoArchiveDays 没有活动的子agent。 */
	private void autoArchiveIdle() {
		int days = config.getAutoArchiveDays();
		if (days <= 0 || closed) {
			return;
		}
		long threshold = days * 86400000L;
		long now = System.currentTimeMillis();
		for (CodeExploreSession session : list()) {
			if (session.getStatus() == CodeExploreSession.Status.ARCHIVED || session.isRunning()) {
				continue;
			}
			if (now - session.getLastActiveAt() > threshold) {
				try {
					if (session.archive()) {
						System.out.println("[代码探索] 已自动归档 " + days + " 天未使用的会话："
								+ session.getId() + "（" + session.getLabel() + "）");
					}
				} catch (Throwable ex) {
					System.out.println("[代码探索] 自动归档失败：" + session.getId() + "，" + ex);
				}
			}
		}
	}

	/** 配置。 */
	public CodeExploreConfig getConfig() {
		return config;
	}

	/**
	 * 设置轮次结束回调。
	 * <p>连接器可以用它绕过 ToolTask，直接把“子agent 本轮结束”交给父会话；
	 * {@code null} 表示使用默认的 ToolTask 通知。</p>
	 *
	 * @param listener 回调（会话, 本轮结果 JSON）
	 */
	public void setRoundEndListener(java.util.function.BiConsumer<CodeExploreSession, String> listener) {
		this.roundEndListener = listener;
	}

	/**
	 * 创建一个空闲会话。
	 *
	 * @param label 显示名，可为 null（自动生成）
	 * @return 新会话；活跃会话已达上限时返回 null
	 */
	public CodeExploreSession create(String label) {
		return create(label, null);
	}

	/**
	 * 创建一个空闲会话。
	 * <p>
	 * 不再在创建时指定项目：会话拿到一个 {@link CodeExploreProjectAccess}，子agent 用
	 * {@code /workspace/<目录>/...} 普通路径自由访问所有已配置项目；第一次访问某个项目时才
	 * clone/fetch 并分配 worktree。传 {@code ref} 时所有项目都按该引用建 worktree（不 fetch）。
	 * </p>
	 *
	 * @param label 显示名，可为 null（自动生成）
	 * @param ref   显式版本；null 表示每个项目各自取最新
	 * @return 新会话；活跃会话已达上限时返回 null
	 */
	public CodeExploreSession create(String label, String ref) {
		synchronized (lock) {
			if (closed) {
				return null;
			}
			if (activeCountLocked() >= config.getMaxSessions()) {
				return null;
			}
		}
		CodeExploreProjectAccess access = new CodeExploreProjectAccess(config, ref);
		synchronized (lock) {
			if (closed) {
				access.close();
				return null;
			}
			if (activeCountLocked() >= config.getMaxSessions()) {
				access.close();
				return null;
			}
			String id = "ex_" + ids.incrementAndGet();
			CodeExploreSession session = new CodeExploreSession(id, label, config, executor, access);
			session.setRoundEndListener(roundEndListener);
			sessions.put(id, session);
			return session;
		}
	}

	/** 活跃（未归档）会话数；调用方必须持有 {@link #lock}。 */
	private int activeCountLocked() {
		int active = 0;
		for (CodeExploreSession session : sessions.values()) {
			if (session.getStatus() != CodeExploreSession.Status.ARCHIVED) {
				active++;
			}
		}
		return active;
	}

	/**
	 * 按 id 查找会话。
	 *
	 * @param id 会话 id
	 * @return 会话，不存在或已关闭时返回 null
	 */
	public CodeExploreSession get(String id) {
		if (id == null) {
			return null;
		}
		synchronized (lock) {
			return sessions.get(id.trim());
		}
	}

	/** 全部会话的快照（按创建顺序）。 */
	public List<CodeExploreSession> list() {
		synchronized (lock) {
			return new ArrayList<>(sessions.values());
		}
	}

	/** 当前活跃（未归档）会话数。 */
	public int activeCount() {
		int active = 0;
		for (CodeExploreSession session : list()) {
			if (session.getStatus() != CodeExploreSession.Status.ARCHIVED) {
				active++;
			}
		}
		return active;
	}

	/** 已关闭时返回 true。 */
	public boolean isClosed() {
		return closed;
	}

	/**
	 * 关闭管理器：停止线程池，所有会话不再接受任务。
	 * <p>已生成的对话与事件对象仍可读取，用于进程退出前的展示或日志。</p>
	 */
	@Override
	public void close() {
		closed = true;
		housekeeping.shutdownNow();
		executor.shutdownNow();
		// 归档所有会话：运行中的轮次会中断，并在收尾时释放隔离工作区；空闲会话立即释放
		for (CodeExploreSession session : list()) {
			try {
				session.archive();
			} catch (Throwable ignored) {
				session.releaseWorkspace();
			}
		}
	}

	/** 只读的空列表，便于调用方在关闭后仍能安全遍历。 */
	public static List<CodeExploreSession> emptyList() {
		return Collections.emptyList();
	}
}
