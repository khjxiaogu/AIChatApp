package com.khjxiaogu.aiwuxia.tools;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.khjxiaogu.aiwuxia.tools.ResourceLock.ResourcePermit;

/**
 * {@link ResourceLock} 的自检，重点是 H3 使用的 {@link ResourceLock#acquireAtLeast(int)}：
 * 先满足最低份数，然后一次性占满当前全部剩余资源；以及“纯先来先得”的调度规则
 * （没有优先级/插队：队首资源不够时，后到的任务也不能越过它先开始）。
 * <p>
 * 不依赖 JUnit，直接用 {@code java} 运行本类的 {@link #main(String[])}。
 * </p>
 */
public class ResourceLockTest {

	/**
	 * 运行全部用例。
	 *
	 * @param args 忽略
	 * @throws Exception 线程等待失败
	 */
	public static void main(String[] args) throws Exception {
		testTakesAll();
		testWaitsForMinimum();
		testTakesRemainingAboveMinimum();
		testCapacityBelowMinimum();
		testFirstComeFirstServed();
		testHeadOfLineBlocksLaterTasks();
		testReleaseCooldown();
		System.out.println("ResourceLockTest: 全部用例通过");
	}

	/** 释放冷却：任务结束后资源还会额外占用一段时间，冷却结束才归还给等待者。 */
	private static void testReleaseCooldown() throws Exception {
		ResourceLock lock = new ResourceLock(12, 200L);
		ResourcePermit permit = lock.acquire(12);
		check(lock.available() == 0, "占满后可用资源应为 0");
		permit.release();
		check(lock.available() == 0, "释放后冷却期间资源应仍被占用，实际：" + lock.available());
		long deadline = System.currentTimeMillis() + 2000L;
		while (lock.available() < 12) {
			check(System.currentTimeMillis() < deadline, "冷却结束后资源应归还，实际：" + lock.available());
			Thread.sleep(10L);
		}
		check(lock.available() == 12, "冷却结束后应归还 12 份");
	}

	/** 空闲时直接占满整把锁，释放后完全归还。 */
	private static void testTakesAll() {
		ResourceLock lock = new ResourceLock(12, 0);
		check(lock.total() == 12, "total() 应为 12，实际：" + lock.total());
		ResourcePermit permit = lock.acquireAtLeast(8);
		check(permit.amount() == 12, "空闲时应占满 12 份，实际：" + permit.amount());
		check(lock.available() == 0, "占用后可用资源应为 0，实际：" + lock.available());
		permit.release();
		check(lock.available() == 12, "释放后应归还 12 份，实际：" + lock.available());
	}

	/** 剩余不足 8 份时等待；等到后把别人释放的份数也一起占满。 */
	private static void testWaitsForMinimum() throws Exception {
		ResourceLock lock = new ResourceLock(12, 0);
		ResourcePermit holder = lock.acquire(6);
		check(lock.available() == 6, "先持有 6 份后应剩 6 份");

		AtomicReference<ResourcePermit> result = new AtomicReference<>();
		CountDownLatch done = new CountDownLatch(1);
		Thread waiter = new Thread(() -> {
			result.set(lock.acquireAtLeast(8));
			done.countDown();
		}, "resource-lock-test-waiter");
		waiter.setDaemon(true);
		waiter.start();
		check(!done.await(150, TimeUnit.MILLISECONDS), "剩余 6 份不足 8 份时不应立即获得资源");

		holder.release();
		check(done.await(2, TimeUnit.SECONDS), "资源释放后应很快获得资源");
		ResourcePermit permit = result.get();
		check(permit != null && permit.amount() == 12, "应占满释放后的 12 份，实际："
				+ (permit == null ? "null" : permit.amount()));
		check(lock.available() == 0, "占用后可用资源应为 0");
		permit.release();
		check(lock.available() == 12, "全部释放后可用资源应恢复为 12");
	}

	/** 剩余已经多于最低要求时不再等待，直接把剩余全部拿走。 */
	private static void testTakesRemainingAboveMinimum() {
		ResourceLock lock = new ResourceLock(12, 0);
		ResourcePermit holder = lock.acquire(2);
		check(lock.available() == 10, "先持有 2 份后应剩 10 份");
		ResourcePermit permit = lock.acquireAtLeast(8);
		check(permit.amount() == 10, "应拿走剩余 10 份，实际：" + permit.amount());
		check(lock.available() == 0, "占用后可用资源应为 0");
		permit.release();
		holder.release();
		check(lock.available() == 12, "全部释放后可用资源应恢复为 12");
	}

	/** 锁容量本身小于最低要求时直接报错，而不是永远等待。 */
	private static void testCapacityBelowMinimum() {
		ResourceLock lock = new ResourceLock(6, 0);
		try {
			lock.acquireAtLeast(8);
			check(false, "容量 6 的锁不应满足最低 8 份的要求");
		} catch (IllegalArgumentException ex) {
			check(ex.getMessage() != null && ex.getMessage().contains("不足最低要求"),
					"错误信息应说明容量不足，实际：" + ex.getMessage());
		}
	}

	/**
	 * 先来先得：三个任务同时等整把锁，资源释放后按到达顺序依次执行，
	 * 后来的任务不会因为“优先级”提前。
	 */
	private static void testFirstComeFirstServed() throws Exception {
		ResourceLock lock = new ResourceLock(12, 0);
		ResourcePermit holder = lock.acquire(12);
		List<String> order = Collections.synchronizedList(new ArrayList<>());
		CountDownLatch done = new CountDownLatch(3);
		startWaiter(lock, "first", order, done);
		awaitWaiting(lock, 1);
		startWaiter(lock, "second", order, done);
		awaitWaiting(lock, 2);
		startWaiter(lock, "third", order, done);
		awaitWaiting(lock, 3);

		holder.release();
		check(done.await(5, TimeUnit.SECONDS), "三个等待任务应全部完成");
		check(order.equals(List.of("first", "second", "third")), "应按到达顺序执行，实际：" + order);
	}

	/**
	 * 纯先来先得：队首的大任务还差资源时，后到的小任务也不能越过它先开始；
	 * 等资源归还后按到达顺序执行。
	 */
	private static void testHeadOfLineBlocksLaterTasks() throws Exception {
		ResourceLock lock = new ResourceLock(12, 0);
		ResourcePermit holder = lock.acquire(11);
		List<String> order = Collections.synchronizedList(new ArrayList<>());
		CountDownLatch done = new CountDownLatch(2);
		startWaiter(lock, 12, "big", order, done);
		awaitWaiting(lock, 1);
		startWaiter(lock, 1, "small", order, done);
		awaitWaiting(lock, 2);

		// 当前只有 1 份空闲：队首需要 12 份，后到的小任务也不许先跑
		check(!done.await(200, TimeUnit.MILLISECONDS), "队首任务资源不够时后到任务不应开始，实际：" + order);
		holder.release();
		check(done.await(5, TimeUnit.SECONDS), "资源归还后两个任务都应完成");
		check(order.equals(List.of("big", "small")), "应按到达顺序执行，实际：" + order);
	}

	/** 启动一个等待整把锁的任务；拿到资源后记录名字并立即释放。 */
	private static void startWaiter(ResourceLock lock, String name, List<String> order, CountDownLatch done) {
		startWaiter(lock, 12, name, order, done);
	}

	/** 启动一个等待指定份数的任务；拿到资源后记录名字并立即释放。 */
	private static void startWaiter(ResourceLock lock, int amount, String name, List<String> order,
			CountDownLatch done) {
		Thread thread = new Thread(() -> {
			try (ResourcePermit permit = lock.acquire(amount)) {
				order.add(name);
			}
			done.countDown();
		}, "resource-lock-fifo-" + name);
		thread.setDaemon(true);
		thread.start();
	}

	/** 等待队列里的申请数达到预期（确保线程已经进入排队）。 */
	private static void awaitWaiting(ResourceLock lock, int expected) throws InterruptedException {
		long deadline = System.currentTimeMillis() + 2000;
		while (lock.waiting() < expected) {
			check(System.currentTimeMillis() < deadline, "等待队列未达到 " + expected + " 个");
			Thread.sleep(5);
		}
	}

	private static void check(boolean condition, String message) {
		if (!condition) {
			throw new AssertionError(message);
		}
	}
}
