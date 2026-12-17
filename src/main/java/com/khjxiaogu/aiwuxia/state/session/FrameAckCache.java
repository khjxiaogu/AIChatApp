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
package com.khjxiaogu.aiwuxia.state.session;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 上行帧回执缓存（应用层可靠重传的去重表）。
 * <p>
 * 前端给每个上行帧分配一个唯一 {@code seq}，发出后等待服务端回
 * {@code {type:"frameAck",seq}}；没收到就按同一个 {@code seq} 重发。服务端在本表里
 * 记录已经接收过的 {@code seq}，重发的帧命中后只补一次回执、不再执行，从而保证
 * “同一帧被服务端处理有且仅有一次”。
 * </p>
 * <p>
 * 缓存挂在 {@link com.khjxiaogu.aiwuxia.AIChatService} 上而不是会话对象上：
 * 会话在全部连接断开后默认 10 秒就会释放（{@code -DsessionReleaseDelayMs}），
 * 放到会话里会让长断线的重发失去去重依据，重连到新会话后同一帧会被执行第二次。
 * </p>
 * <p>
 * 条数不设上限，靠 30 分钟有效期回收；另有一个仅用于防御异常客户端（死循环重发）的
 * 硬上限（{@link #HARD_LIMIT}），正常使用不会触发。
 * </p>
 */
public final class FrameAckCache {
	/** 回执有效期：与前端约定的重发窗口，超过之后不再保证去重。 */
	public static final long TTL_MS = 30L * 60L * 1000L;
	/** 清理过期的检查间隔（惰性清理，只在有新帧写入时顺带触发）。 */
	private static final long SWEEP_INTERVAL_MS = 60_000L;
	/**
	 * 防御性硬上限：只有异常客户端（例如无限重发）才可能触发，
	 * 触发时按最旧条目淘汰，保证内存不会无限增长。
	 */
	private static final int HARD_LIMIT = 200_000;

	/** {@code chatId + seq} → 已接收记录。 */
	private final Map<String, Entry> entries = new ConcurrentHashMap<>();
	/** 最近一次清扫时刻。 */
	private volatile long lastSweep = System.currentTimeMillis();

	/**
	 * 一条已接收帧的记录：只保留回执需要的字段与接收时刻。
	 */
	public static final class Entry {
		/** 帧的 {@code type}，用于发现“同一 seq 被用于不同帧”。 */
		public final String type;
		/** 接收时刻。 */
		public final long time;

		Entry(String type, long time) {
			this.type = type;
			this.time = time;
		}
	}

	/**
	 * 尝试占用一个 {@code seq}：首次出现返回 {@code true}（调用方应回执并继续分发），
	 * 重复出现返回 {@code false}（调用方只补回执、不要执行）。
	 * <p>
	 * 多标签页可能并发进入同一个会话，本方法用 {@link ConcurrentHashMap#putIfAbsent}
	 * 保证“判断 + 记录”是原子的，不会出现两条连接同时判定为首次。
	 * </p>
	 *
	 * @param chatId    对话标识
	 * @param seq       客户端帧标识
	 * @param frameType 帧类型
	 * @return 是否首次接收
	 */
	public boolean begin(String chatId, String seq, String frameType) {
		if (seq == null || seq.isEmpty())
			return true;
		long now = System.currentTimeMillis();
		String key = key(chatId, seq);
		Entry previous = entries.putIfAbsent(key, new Entry(frameType == null ? "" : frameType, now));
		if (previous == null) {
			sweepIfDue(now);
			if (entries.size() > HARD_LIMIT)
				evictOldest(now);
			return true;
		}
		// 同一 seq 被复用于不同帧：说明客户端违约，按重复处理（宁可吞掉也不能重复执行）
		if (!previous.type.equals(frameType == null ? "" : frameType)) {
			System.out.println("[AI] seq 被复用于不同类型的帧，按重复处理: " + chatId + " " + seq + " "
					+ previous.type + " -> " + frameType);
		}
		return false;
	}

	/** 缓存里是否已有该 seq（不占用）。 */
	public boolean contains(String chatId, String seq) {
		return seq != null && entries.containsKey(key(chatId, seq));
	}

	/** 当前条目数（诊断用）。 */
	public int size() {
		return entries.size();
	}

	/** 清空缓存（服务关闭/诊断用）。 */
	public void clear() {
		entries.clear();
	}

	private static String key(String chatId, String seq) {
		return (chatId == null ? "" : chatId) + '\u0000' + seq;
	}

	/** 到点就清一遍过期条目；只在写入路径上顺带触发，不额外起线程。 */
	private void sweepIfDue(long now) {
		if (now - lastSweep < SWEEP_INTERVAL_MS)
			return;
		synchronized (this) {
			if (now - lastSweep < SWEEP_INTERVAL_MS)
				return;
			lastSweep = now;
			entries.entrySet().removeIf(e -> now - e.getValue().time > TTL_MS);
		}
	}

	/** 超过硬上限时按接收时刻淘汰最旧的一批（防御性，正常不会走到）。 */
	private void evictOldest(long now) {
		entries.entrySet().stream()
				.sorted((a, b) -> Long.compare(a.getValue().time, b.getValue().time))
				.limit(Math.max(1, entries.size() - HARD_LIMIT / 2))
				.forEach(e -> entries.remove(e.getKey(), e.getValue()));
	}
}
