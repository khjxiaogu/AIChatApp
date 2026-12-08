package com.khjxiaogu.aiwuxia.modelproxy;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import com.khjxiaogu.aiwuxia.modelproxy.ModelType;

import io.netty.channel.Channel;

/**
 * 本地模型连接负载均衡器。
 * <p>
 * 统一管理“哪些连接可用”和“每条连接上还有多少已下发但未完成的任务”：
 * </p>
 * <ul>
 *   <li>连接下发任务后不独占，仍然可以继续接收其它任务；</li>
 *   <li>每次下发在同一个用户池/共享池内选择待定任务数最少的连接，待定量相同时选最久未使用的，
 *       从而让每个客户端的待定任务数尽可能一致；</li>
 *   <li>任务完成时把对应连接的待定任务数减一；</li>
 *   <li>连接断开时从池中移除，并清理它的待定计数。</li>
 * </ul>
 * <p>
 * 真正的执行顺序公平性由客户端 {@link ServiceBackoff} 负责；本类只负责分发负载。
 * </p>
 */
final class LocalModelChannelBalancer {

    /** 按模型类型分组的共享连接池（未声明 uid 的连接）。 */
    private final Map<ModelType, ChannelPool> typedPools = new ConcurrentHashMap<>();
    /** 每个模型类型的共享在线连接数（不因连接被选中而减少）。 */
    private final Map<ModelType, Integer> typedCounts = new ConcurrentHashMap<>();
    /** 按用户分组的连接池：uid → 模型类型 → 连接池。 */
    private final Map<String, Map<ModelType, ChannelPool>> userPools = new ConcurrentHashMap<>();
    /** 按用户分组的在线连接数。 */
    private final Map<String, Map<ModelType, Integer>> userCounts = new ConcurrentHashMap<>();
    /** 每条连接当前已下发但尚未完成的任务数。 */
    private final Map<Channel, AtomicInteger> pending = new ConcurrentHashMap<>();

    /**
     * 登记一条连接的模型能力。
     *
     * @param channel 连接
     * @param uid     所属用户；共享连接传 null
     * @param types   支持的模型类型
     */
    void add(Channel channel, String uid, Set<ModelType> types) {
        if (channel == null || types == null || types.isEmpty()) {
            return;
        }
        if (uid == null) {
            for (ModelType type : types) {
                typedPools.computeIfAbsent(type, k -> new ChannelPool()).add(channel);
                typedCounts.merge(type, 1, Integer::sum);
            }
        } else {
            Map<ModelType, ChannelPool> pools = userPools.computeIfAbsent(uid,
                    k -> new ConcurrentHashMap<>());
            Map<ModelType, Integer> counts = userCounts.computeIfAbsent(uid, k -> new ConcurrentHashMap<>());
            for (ModelType type : types) {
                pools.computeIfAbsent(type, k -> new ChannelPool()).add(channel);
                counts.merge(type, 1, Integer::sum);
            }
        }
    }

    /**
     * 移除一条连接的模型能力（断开或能力集合变更）。
     *
     * @param channel 连接
     * @param uid     所属用户；共享连接传 null
     * @param types   要移除的模型类型
     */
    void remove(Channel channel, String uid, Set<ModelType> types) {
        if (channel == null || types == null || types.isEmpty()) {
            return;
        }
        if (uid == null) {
            for (ModelType type : types) {
                ChannelPool pool = typedPools.get(type);
                if (pool != null) {
                    pool.remove(channel);
                }
                typedCounts.merge(type, -1, Integer::sum);
            }
        } else {
            Map<ModelType, ChannelPool> pools = userPools.get(uid);
            Map<ModelType, Integer> counts = userCounts.get(uid);
            for (ModelType type : types) {
                if (pools != null) {
                    ChannelPool pool = pools.get(type);
                    if (pool != null) {
                        pool.remove(channel);
                    }
                }
                if (counts != null) {
                    counts.merge(type, -1, Integer::sum);
                }
            }
        }
    }

    /** 连接已关闭：从池中移除并清掉待定计数。 */
    void forget(Channel channel) {
        pending.remove(channel);
    }

    /** 共享池里是否有支持该类型的在线连接。 */
    boolean hasOnline(ModelType type) {
        Integer count = typedCounts.get(type);
        return count != null && count > 0;
    }

    /** 指定用户是否有支持该类型的专属在线连接。 */
    boolean hasUser(String uid, ModelType type) {
        if (uid == null || uid.isEmpty()) {
            return false;
        }
        Map<ModelType, Integer> counts = userCounts.get(uid);
        if (counts == null) {
            return false;
        }
        Integer count = counts.get(type);
        return count != null && count > 0;
    }

    /**
     * 选择一条连接下发任务：用户专属优先，没有专属连接时回退共享池。
     * <p>
     * 选中后该连接的待定任务数加一；任务结束时调用 {@link #done(Channel)} 归还。
     * </p>
     *
     * @param uid       用户标识，可为 null
     * @param type      模型类型
     * @param timeoutMs 等待在线连接的上限（毫秒），非正数按 1 毫秒处理
     * @return 选中的连接；等待超时或没有在线连接时返回 null
     * @throws InterruptedException 等待被中断
     */
    Channel pick(String uid, ModelType type, long timeoutMs) throws InterruptedException {
        ChannelPool pool;
        if (hasUser(uid, type)) {
            Map<ModelType, ChannelPool> pools = userPools.get(uid);
            pool = pools == null ? null : pools.get(type);
        } else {
            pool = typedPools.get(type);
        }
        return pool == null ? null : pool.select(timeoutMs);
    }

    /** 任务结束：该连接的待定任务数减一。 */
    void done(Channel channel) {
        if (channel == null) {
            return;
        }
        AtomicInteger count = pending.get(channel);
        if (count != null) {
            count.updateAndGet(value -> value > 0 ? value - 1 : 0);
        }
    }

    /** 该连接当前已下发但未完成的任务数。 */
    int pendingOf(Channel channel) {
        AtomicInteger count = channel == null ? null : pending.get(channel);
        return count == null ? 0 : count.get();
    }

    /**
     * 一个模型类型/用户下的连接池。
     * <p>
     * 连接不独占：选连接只按待定任务数做负载均衡，待定量相同按最久未使用轮转。
     * </p>
     */
    private final class ChannelPool {
        private final Object lock = new Object();
        private final Set<Channel> channels = new LinkedHashSet<>();
        /** 最近一次被选中的时间，用于待定量相同时轮转。 */
        private final Map<Channel, Long> lastSelected = new LinkedHashMap<>();

        void add(Channel channel) {
            synchronized (lock) {
                channels.add(channel);
                lock.notifyAll();
            }
        }

        void remove(Channel channel) {
            synchronized (lock) {
                channels.remove(channel);
                lastSelected.remove(channel);
                lock.notifyAll();
            }
        }

        Channel select(long timeoutMs) throws InterruptedException {
            long deadline = System.currentTimeMillis() + Math.max(1L, timeoutMs);
            synchronized (lock) {
                while (true) {
                    Iterator<Channel> it = channels.iterator();
                    while (it.hasNext()) {
                        Channel channel = it.next();
                        if (!channel.isOpen() || !channel.isActive()) {
                            it.remove();
                            lastSelected.remove(channel);
                        }
                    }
                    Channel best = null;
                    int bestPending = Integer.MAX_VALUE;
                    long bestLast = Long.MAX_VALUE;
                    for (Channel channel : channels) {
                        int count = pendingOf(channel);
                        long last = lastSelected.getOrDefault(channel, 0L);
                        if (count < bestPending || (count == bestPending && last < bestLast)) {
                            best = channel;
                            bestPending = count;
                            bestLast = last;
                        }
                    }
                    if (best != null) {
                        pending.computeIfAbsent(best, k -> new AtomicInteger()).incrementAndGet();
                        lastSelected.put(best, System.currentTimeMillis());
                        return best;
                    }
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0L) {
                        return null;
                    }
                    lock.wait(remaining);
                }
            }
        }
    }
}
