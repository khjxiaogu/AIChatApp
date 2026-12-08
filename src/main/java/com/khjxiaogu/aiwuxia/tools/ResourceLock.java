package com.khjxiaogu.aiwuxia.tools;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 资源阻塞锁：支持按任意数量申请/释放资源，资源不足时阻塞调用线程。
 * <p>
 * 调度按<b>任务到达时间</b>先来先得：等待队列里到达最早的任务优先，到达时间相同时按申请
 * 先后排序。队头任务资源够用时直接授予。
 * </p>
 * <p>
 * <b>插空执行</b>：队头任务资源不够、正在等其它任务释放时，后面的任务可以使用队头就位那一刻的
 * 空闲份数“插空”执行；队头等待释放的那部分资源（预定部分）不允许插空，它释放后也只留给队头。
 * 预定部分<b>全部释放</b>后禁止新的插空，已经在跑的插空任务继续跑完，队头需要的份数凑齐后执行
 * （需要全部资源的任务即“所有资源释放后才执行”）。插空按剩余任务的到达时间先后选择，
 * 独占型申请（{@link #acquireAtLeast(int)}）不参与插空。
 * </p>
 * <p>
 * 资源锁只负责“同一批等待者谁先拿”，跨处理器的到达时间由调用方通过
 * {@link #acquire(int, long)} / {@link #acquireAtLeast(int, long)} 传入。
 * </p>
 * <p>
 * 释放带冷却：任务结束后，它占用的资源还要<b>额外占用</b> {@value #DEFAULT_COOLDOWN_MS} 毫秒
 * （默认 1 秒，可由 {@code -D}{@link #COOLDOWN_PROPERTY} 调整）才真正归还给等待者。这样同一个
 * 资源上前后两个任务之间天然隔开至少 1 秒，不用再把所有任务全局串行；不同资源上的任务仍可并行。
 * 冷却结束才算“释放”，预定部分的释放同样按这个时点计算。
 * </p>
 * <p>
 * 除了固定份数的 {@link #acquire(int)}，还提供 {@link #acquireAtLeast(int)}：先等到最低份数可用，
 * 再一次性占满当前全部剩余资源，供 H3 这类“必须独占显存”的重模型使用。
 * </p>
 * <p>
 * 慢任务的服务间隔由本地模型侧的“服务退避”控制（见
 * {@code com.khjxiaogu.aiwuxia.modelproxy.ServiceBackoff}），本锁负责资源份数与释放冷却。
 * </p>
 */
public class ResourceLock {

    /** 释放后额外占用时长的系统属性名：{@code localModelResourceCooldownMs}。 */
    public static final String COOLDOWN_PROPERTY = "localModelResourceCooldownMs";
    /** 默认释放冷却：1000 毫秒。 */
    public static final long DEFAULT_COOLDOWN_MS = 1000L;
    /** 延迟归还资源的定时器：守护线程，任务结束后不阻塞调用线程。 */
    private static final ScheduledExecutorService COOLDOWN_TIMER = Executors
            .newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "resource-lock-cooldown");
                t.setDaemon(true);
                return t;
            });

    private final int total;
    /** 释放后资源额外占用的时长（毫秒）；0 表示立即归还。 */
    private final long cooldownMs;
    private int available;
    private final Lock lock = new ReentrantLock();
    private final Condition sufficient = lock.newCondition();
    /** 正在等待的申请（按申请顺序保存，调度时按到达时间选取）。 */
    private final List<Waiter> waiters = new ArrayList<>();
    /** 全局申请序号：到达时间相同时按申请先后稳定排序。 */
    private static final AtomicLong SEQUENCE = new AtomicLong();
    /** 正在被“插空”任务占用的资源份数（所有代次合计）。 */
    private int fillInHeld;
    /**
     * 当前插空窗口对应的队头任务。
     * <p>
     * 队头变化时重新拍快照：记录队头就位那一刻的空闲份数、正被其它任务占用的份数；
     * 后者全部释放后禁止新的插空。
     * </p>
     */
    private Waiter fillInHead;
    /** 插空窗口代次：每次队头变化加一，用于区分不同队头下授予的插空任务。 */
    private int fillInGeneration;
    /** 队头就位时的空闲份数（F）；本代次的插空任务累计占用不能超过它。 */
    private int fillInCap;
    /** 队头就位时正被其它（非插空）任务占用的份数（B，即“预定给队头”的部分）。 */
    private int blockingInitial;
    /** B 中尚未真正归还的份数；归零后禁止新的插空，等队头所需份数全部可用再执行。 */
    private int blockingRemaining;
    /** 本代次插空任务当前占用的份数。 */
    private int fillInHeldThisHead;

    /**
     * 使用默认冷却（{@value #DEFAULT_COOLDOWN_MS} 毫秒，可用系统属性覆盖）。
     *
     * @param total 资源总量，必须 > 0
     */
    public ResourceLock(int total) {
        this(total, readCooldownMs());
    }

    /**
     * @param total      资源总量，必须 > 0
     * @param cooldownMs 释放后额外占用时长（毫秒），负数按 0 处理
     */
    public ResourceLock(int total, long cooldownMs) {
        if (total <= 0) {
            throw new IllegalArgumentException("total must be positive");
        }
        this.total = total;
        this.available = total;
        this.cooldownMs = Math.max(0L, cooldownMs);
    }

    /** 读取 {@value #COOLDOWN_PROPERTY}，非法值回退默认值。 */
    private static long readCooldownMs() {
        String raw = System.getProperty(COOLDOWN_PROPERTY, "").trim();
        if (raw.isEmpty()) {
            return DEFAULT_COOLDOWN_MS;
        }
        try {
            long value = Long.parseLong(raw);
            return value >= 0L ? value : DEFAULT_COOLDOWN_MS;
        } catch (NumberFormatException ex) {
            return DEFAULT_COOLDOWN_MS;
        }
    }

    /** 释放后资源额外占用的时长（毫秒）。 */
    public long cooldownMs() {
        return cooldownMs;
    }

    /**
     * 申请固定份数的资源（可中断）。
     *
     * @param amount 需要的资源量，必须 > 0 且 <= total
     * @return 资源占用锁，使用完毕后必须调用 {@link ResourcePermit#release()} 或
     *         使用 try-with-resources 释放
     * @throws IllegalArgumentException 参数非法或等待被中断
     */
    public ResourcePermit acquire(int amount) {
        return acquire(amount, 0L);
    }

    /**
     * 申请固定份数的资源，并声明任务到达时间（用于多个处理器之间按先到达先执行调度）。
     *
     * @param amount        需要的资源量，必须 > 0 且 <= total
     * @param arrivalTimeMs 任务到达时间（毫秒时间戳），非正数表示未知、按当前时间处理
     * @return 资源占用锁，使用完毕后必须调用 {@link ResourcePermit#release()} 或
     *         使用 try-with-resources 释放
     * @throws IllegalArgumentException 参数非法或等待被中断
     */
    public ResourcePermit acquire(int amount, long arrivalTimeMs) {
        validateAmount(amount);
        return awaitGrant(amount, false, arrivalTimeMs);
    }

    /**
     * 申请资源：先等到至少 {@code minimum} 份可用，然后一次性占满当前全部剩余资源。
     * <p>
     * 面向 H3 这类“必须独占显存”的重模型：资源不足 {@code minimum} 份时一直等待，满足后
     * 不再给其它任务留余量（本次占用数 = 等待结束时 {@link #available()} 的值）。释放时按实际
     * 占用数归还，因此等待期间别人释放的资源也会一并归还。
     * </p>
     *
     * @param minimum 最低资源要求，必须 > 0 且 <= {@link #total()}
     * @return 资源占用锁，使用完毕后必须调用 {@link ResourcePermit#release()} 或
     *         使用 try-with-resources 释放
     * @throws IllegalArgumentException {@code minimum} 非法，或锁容量本身小于 {@code minimum}
     */
    public ResourcePermit acquireAtLeast(int minimum) {
        return acquireAtLeast(minimum, 0L);
    }

    /**
     * 申请“至少 minimum 份后占满剩余”的资源，并声明任务到达时间。
     *
     * @param minimum       最低资源要求，必须 > 0 且 <= {@link #total()}
     * @param arrivalTimeMs 任务到达时间（毫秒时间戳），非正数表示未知、按当前时间处理
     * @return 资源占用锁，使用完毕后必须调用 {@link ResourcePermit#release()} 或
     *         使用 try-with-resources 释放
     * @throws IllegalArgumentException {@code minimum} 非法，或锁容量本身小于 {@code minimum}
     */
    public ResourcePermit acquireAtLeast(int minimum, long arrivalTimeMs) {
        if (minimum <= 0) {
            throw new IllegalArgumentException("minimum must be positive");
        }
        if (minimum > total) {
            throw new IllegalArgumentException("资源锁容量为 " + total + "，不足最低要求 " + minimum + " 份");
        }
        return awaitGrant(minimum, true, arrivalTimeMs);
    }

    private void validateAmount(int amount) {
        if (amount <= 0) {
            throw new IllegalArgumentException("amount must be positive");
        }
        if (amount > total) {
            throw new IllegalArgumentException("amount exceeds total capacity");
        }
    }

    /** 把申请加入等待队列，直到被授予资源。 */
    private ResourcePermit awaitGrant(int amount, boolean atLeast, long arrivalTimeMs) {
        lock.lock();
        try {
            Waiter waiter = new Waiter(amount, atLeast, arrivalTimeMs);
            waiters.add(waiter);
            while (true) {
                dispatchLocked();
                if (waiter.granted > 0) {
                    waiters.remove(waiter);
                    return new ResourcePermit(waiter.granted, waiter.fillIn, waiter.fillInGeneration);
                }
                try {
                    sufficient.await();
                } catch (InterruptedException e) {
                    waiters.remove(waiter);
                    if (waiter.granted > 0) {
                        // 已经授予但还没返回：把资源还回去，避免泄漏
                        available += waiter.granted;
                        if (waiter.fillIn) {
                            fillInHeld = Math.max(0, fillInHeld - waiter.granted);
                            if (waiter.fillInGeneration == fillInGeneration) {
                                fillInHeldThisHead = Math.max(0, fillInHeldThisHead - waiter.granted);
                            }
                        }
                    }
                    // 等待队列变了：唤醒其它等待者重新评估，避免它们一直睡下去
                    sufficient.signalAll();
                    e.printStackTrace();
                    Thread.currentThread().interrupt();
                    throw new IllegalArgumentException("interrupted");
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * 按到达时间与队头预留调度；必须在持锁状态下调用。
     * <p>
     * 规则：
     * </p>
     * <ol>
     *   <li>到达最早的申请（队头）优先：资源够用它就执行；</li>
     *   <li>队头资源不够时，后面的任务可以<b>插空</b>执行，但只能使用队头就位那一刻的空闲部分
     *       （{@code F}），不能占用队头等待释放的“预定”部分（{@code B}）：</li>
     *   <li>{@code B} 全部释放后禁止新的插空；已经在跑的插空任务跑完，队头需要的份数凑齐后执行。</li>
     * </ol>
     */
    private void dispatchLocked() {
        while (!waiters.isEmpty()) {
            Waiter head = earliestWaiterLocked();
            refreshFillInWindowLocked(head);
            if (canGrantLocked(head)) {
                grantLocked(head);
                continue;
            }
            if (!grantFillInLocked(head)) {
                return;
            }
        }
    }

    /**
     * 队头变化时重新拍插空窗口快照。
     * <p>
     * {@code F} = 就位那一刻的空闲份数；{@code B} = 正被其它任务（不含此前代次的插空任务）
     * 占用的份数。此后新插空任务只能使用 {@code F} 这份空闲，{@code B} 释放出的资源会被算作
     * 已预定，不能用于新的插空。
     * </p>
     */
    private void refreshFillInWindowLocked(Waiter head) {
        if (head == fillInHead) {
            return;
        }
        fillInHead = head;
        fillInGeneration++;
        fillInCap = available;
        blockingInitial = Math.max(0, total - available - fillInHeld);
        blockingRemaining = blockingInitial;
        fillInHeldThisHead = 0;
    }

    /** 授予一个申请（队头或插空）。 */
    private void grantLocked(Waiter waiter) {
        if (waiter.atLeast) {
            waiter.granted = available;
            available = 0;
        } else {
            waiter.granted = waiter.amount;
            available -= waiter.amount;
        }
        if (waiter.fillIn) {
            fillInHeld += waiter.granted;
            if (waiter.fillInGeneration == fillInGeneration) {
                fillInHeldThisHead += waiter.granted;
            }
        }
        // 已授予的申请立刻移出等待队列，避免被重复授予
        waiters.remove(waiter);
        // 让被授予者立刻醒来返回；也唤醒其它等待者重新评估（情况已变化）
        sufficient.signalAll();
    }

    /**
     * 给队头之后的任务插空执行：只能使用队头就位那一刻的空闲部分，返回是否授予了一个任务。
     * <p>
     * 一旦“预定给队头”的占用（{@code blockingRemaining}）全部释放，就不再授予新的插空任务；
     * 已授予的插空任务继续跑完，队头需要的份数凑齐后由 {@link #dispatchLocked()} 优先授予。
     * </p>
     */
    private boolean grantFillInLocked(Waiter head) {
        if (blockingRemaining <= 0) {
            // 队头等待的那部分已经全部释放：禁止新的插空，等资源凑齐后执行
            return false;
        }
        // 预定部分已经释放的份数：这部分只能留给队头，不能再给新的插空任务
        int reservedReleased = blockingInitial - blockingRemaining;
        int unreservedFree = available - reservedReleased;
        if (unreservedFree <= 0) {
            return false;
        }
        Waiter best = null;
        for (Waiter waiter : waiters) {
            if (waiter == head || waiter.atLeast) {
                continue;
            }
            if (waiter.amount > unreservedFree) {
                continue;
            }
            if (fillInHeldThisHead + waiter.amount > fillInCap) {
                continue;
            }
            if (best == null || waiter.arrivedBefore(best)) {
                best = waiter;
            }
        }
        if (best == null) {
            return false;
        }
        best.fillIn = true;
        best.fillInGeneration = fillInGeneration;
        grantLocked(best);
        return true;
    }

    /** 到达时间最早（同时间按申请序号）的等待申请。 */
    private Waiter earliestWaiterLocked() {
        Waiter best = null;
        for (Waiter waiter : waiters) {
            if (best == null || waiter.arrivedBefore(best)) {
                best = waiter;
            }
        }
        return best;
    }

    /** 当前资源是否满足该申请（独占型只要求最低份数够）。 */
    private boolean canGrantLocked(Waiter waiter) {
        return available >= waiter.amount;
    }

    /**
     * 资源总量（构造时指定）。
     *
     * @return 资源锁的总容量
     */
    public int total() {
        lock.lock();
        try {
            return total;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 当前可用资源量（快照值，调用后可能立即变化）。
     */
    public int available() {
        lock.lock();
        try {
            return available;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 当前等待调度的申请数（快照值）。
     *
     * @return 等待中的任务数
     */
    public int waiting() {
        lock.lock();
        try {
            return waiters.size();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 尝试申请资源，最多等待指定时间（不进入先来先得队列，只在够用时占用）。
     *
     * @return 资源占用锁，如果超时则返回 {@code null}
     */
    public ResourcePermit tryAcquire(int amount, long timeout, TimeUnit unit)
            throws InterruptedException {
        validateAmount(amount);

        long nanos = unit.toNanos(timeout);
        lock.lock();
        try {
            while (available < amount) {
                if (nanos <= 0L) {
                    return null;
                }
                nanos = sufficient.awaitNanos(nanos);
            }
            available -= amount;
            return new ResourcePermit(amount, false, 0);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 释放资源（由 ResourcePermit 内部调用）。
     * <p>
     * 资源不会立刻归还，而是再额外占用 {@link #cooldownMs()} 毫秒后才加回可用量：这样同一个
     * 资源上前后两个任务之间天然隔开至少这个时间，给本地软件留出收尾/显存回收的间隙；归还动作
     * 在后台定时器上执行，不阻塞调用线程。
     * </p>
     */
    private void release(ResourcePermit permit) {
        final int amount;
        final boolean fillIn;
        final boolean currentHeadFillIn;
        lock.lock();
        try {
            if (permit.released) {
                throw new IllegalStateException("permit has already been released");
            }
            permit.released = true;
            amount = permit.amount;
            fillIn = permit.fillIn;
            // 释放瞬间判断是否属于当前队头的插空：之后即使队头变了，归还时也按当时的代次记账
            currentHeadFillIn = fillIn && permit.fillInGeneration == fillInGeneration;
        } finally {
            lock.unlock();
        }
        if (cooldownMs <= 0L) {
            returnResources(amount, fillIn, currentHeadFillIn);
            return;
        }
        COOLDOWN_TIMER.schedule(() -> returnResources(amount, fillIn, currentHeadFillIn), cooldownMs,
                TimeUnit.MILLISECONDS);
    }

    /**
     * 把冷却结束的资源加回可用量，并按规则重新分配。
     * <p>
     * 非插空任务归还的资源会计入“预定部分已释放”，因此不能用它们给新的插空任务；
     * 插空任务归还的资源恢复插空额度。
     * </p>
     */
    private void returnResources(int amount, boolean fillIn, boolean currentHeadFillIn) {
        lock.lock();
        try {
            available += amount;
            if (fillIn) {
                fillInHeld = Math.max(0, fillInHeld - amount);
                if (currentHeadFillIn) {
                    fillInHeldThisHead = Math.max(0, fillInHeldThisHead - amount);
                }
            } else if (blockingRemaining > 0) {
                // 队头就位时被占用的那部分开始真正归还：这部分只能留给队头
                blockingRemaining = Math.max(0, blockingRemaining - amount);
            }
            dispatchLocked();
            // 没有可授予对象时也唤醒等待者，让它们重新检查条件
            sufficient.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** 一个等待中的资源申请。 */
    private static final class Waiter {
        /** 需要的资源量；独占型是最低份数。 */
        final int amount;
        /** true 表示“至少 amount 份后独占剩余全部”。 */
        final boolean atLeast;
        /** 任务到达时间（毫秒时间戳），用于先到达先执行。 */
        final long arrivalTimeMs;
        /** 申请序号：到达时间相同时按申请先后稳定排序。 */
        final long sequence;
        /** 被授予的资源量，0 表示还没被授予。 */
        int granted;
        /** 是否是插空授予（只使用队头就位时的空闲部分）。 */
        boolean fillIn;
        /** 插空授予时的队头代次；用于归还时判断是否属于当前队头的插空额度。 */
        int fillInGeneration;

        Waiter(int amount, boolean atLeast, long arrivalTimeMs) {
            this.amount = amount;
            this.atLeast = atLeast;
            this.arrivalTimeMs = arrivalTimeMs > 0L ? arrivalTimeMs : System.currentTimeMillis();
            this.sequence = SEQUENCE.incrementAndGet();
        }

        /** 是否应排在另一个申请之前：先比到达时间，再比申请序号。 */
        boolean arrivedBefore(Waiter other) {
            return other != null && (arrivalTimeMs < other.arrivalTimeMs
                    || (arrivalTimeMs == other.arrivalTimeMs && sequence < other.sequence));
        }
    }

    /**
     * 资源占用锁，持有它表示已占用指定数量的资源。
     * 支持显式调用 {@link #release()} 或使用 try-with-resources 自动释放。
     */
    public class ResourcePermit implements AutoCloseable {
        private final int amount;
        /** 是否是插空授予（归还时恢复插空额度）。 */
        private final boolean fillIn;
        /** 插空授予时的队头代次。 */
        private final int fillInGeneration;
        private volatile boolean released = false;

        private ResourcePermit(int amount, boolean fillIn, int fillInGeneration) {
            this.amount = amount;
            this.fillIn = fillIn;
            this.fillInGeneration = fillInGeneration;
        }

        /**
         * 释放占用的资源。
         */
        public void release() {
            ResourceLock.this.release(this);
        }

        /**
         * 同 {@link #release()}，方便 try-with-resources 使用。
         */
        @Override
        public void close() {
            release();
        }

        public int amount() {
            return amount;
        }
    }
}
