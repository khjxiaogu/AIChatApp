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
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 代码探索子agent的隔离工作区池。
 * <p>
 * 使用 {@code git worktree --detach} 为每个版本创建独立工作区：工作树、索引、HEAD 各自独立，
 * 但共享同一个 {@code .git/objects}，因此不需要为每个子agent完整 clone。主工作区（当前分支、
 * 未提交修改）完全不受影响。
 * </p>
 * <p>
 * <b>复用</b>：池以「仓库路径 + worktree 根目录」为键在进程内共享；同一 commit 的多个会话共享
 * 一个只读 worktree，用引用计数管理；释放后先进入空闲 LRU，缓存数量由
 * {@link CodeExploreConfig#getWorktreeCacheSize()} 控制，超过上限或工作区总数达到
 * {@link CodeExploreConfig#getMaxWorktrees()} 时删除最久未用的空闲工作区。
 * </p>
 * <p>
 * worktree 的创建/删除属于父侧管理操作；子agent 仍然只有只读文件/git 工具。
 * </p>
 */
public final class CodeExploreWorkspacePool {

	/** 进程内池：仓库路径 + worktree 根目录 → 池。 */
	private static final Map<String, CodeExploreWorkspacePool> POOLS = new ConcurrentHashMap<>();
	/** 解析引用/创建 worktree 时保留的 git 输出字符数。 */
	private static final int GIT_OUTPUT_LIMIT = 16384;

	private final Path repository;
	private final File worktreeRoot;
	private final Object lock = new Object();
	/** commit → 工作区条目（包含使用中与空闲）。 */
	private final Map<String, Entry> entries = new LinkedHashMap<>();
	/** 空闲条目（按释放顺序，队首最旧）。 */
	private final Deque<String> idle = new ArrayDeque<>();
	private volatile boolean pruned;
	private volatile int maxWorktrees = 8;
	private volatile int cacheSize = 4;
	private volatile int timeoutMs = 60000;

	private CodeExploreWorkspacePool(Path repository, File worktreeRoot) {
		this.repository = repository;
		this.worktreeRoot = worktreeRoot;
	}

	/**
	 * 取（或创建）某个配置对应的进程级工作区池。
	 * <p>同一仓库 + 同一 worktree 根目录的多个 manager 会拿到同一个池，从而跨 agent 复用工作区。</p>
	 *
	 * @param config 配置
	 * @return 工作区池
	 */
	public static CodeExploreWorkspacePool forConfig(CodeExploreConfig config) {
		Path repository = config.getWorkspacePath();
		File root = config.getWorktreeRoot();
		String key = repository.toString().toLowerCase(Locale.ROOT) + "|"
				+ root.getAbsolutePath().toLowerCase(Locale.ROOT);
		CodeExploreWorkspacePool existing = POOLS.get(key);
		if (existing != null) {
			return existing;
		}
		CodeExploreWorkspacePool created = new CodeExploreWorkspacePool(repository, root);
		CodeExploreWorkspacePool raced = POOLS.putIfAbsent(key, created);
		return raced == null ? created : raced;
	}

	/**
	 * 租用一个工作区。
	 * <p>
	 * ref 为空时返回主工作区租约（不创建 worktree，也不参与引用计数）；否则解析成 commit，
	 * 复用同 commit 的已有工作区，或新建一个 detached worktree。
	 * </p>
	 *
	 * @param config  配置（上限、超时、worktree 根目录）
	 * @param refText 分支/标签/提交；空表示主工作区
	 * @return 工作区租约
	 * @throws IllegalArgumentException ref 非法、隔离工作区达到上限或创建失败
	 */
	public Lease lease(CodeExploreConfig config, String refText) {
		maxWorktrees = config.getMaxWorktrees();
		cacheSize = config.getWorktreeCacheSize();
		timeoutMs = config.getWorktreeTimeoutMs();
		if (refText == null || refText.trim().isEmpty()) {
			return new Lease(this, repository, null, null, false);
		}
		if (!Files.isDirectory(repository)) {
			throw new IllegalArgumentException("工作区不存在或不是目录：" + repository);
		}
		String ref = CodeExploreGit.safeRef(refText);
		if (ref == null) {
			throw new IllegalArgumentException("ref 不是合法的 git 引用（不能为空或以 - 开头）");
		}
		if (!pruned) {
			pruneQuiet();
			pruned = true;
		}
		String commit;
		try {
			commit = resolveCommit(ref);
		} catch (IOException ex) {
			throw new IllegalArgumentException("无法解析引用 " + ref + "：" + ex.getMessage(), ex);
		}
		List<Entry> evicted = new ArrayList<>();
		synchronized (lock) {
			Entry existing = entries.get(commit);
			if (existing != null) {
				existing.refs++;
				idle.remove(commit);
				return new Lease(this, existing.directory, ref, commit, true);
			}
			// 先腾出空闲缓存，避免超过总上限
			while (entries.size() >= maxWorktrees && !idle.isEmpty()) {
				String victim = idle.pollFirst();
				Entry entry = entries.remove(victim);
				if (entry != null) {
					evicted.add(entry);
				}
			}
			if (entries.size() >= maxWorktrees) {
				removeEntries(evicted);
				throw new IllegalStateException("隔离工作区已达上限（" + maxWorktrees
						+ "），请先归档不用的代码探索会话，或调大 explore.maxWorktrees");
			}
			try {
				Path directory = createWorktree(commit);
				Entry entry = new Entry(commit, directory);
				entry.refs = 1;
				entries.put(commit, entry);
				return new Lease(this, directory, ref, commit, true);
			} catch (IOException ex) {
				throw new IllegalStateException("创建隔离工作区失败：" + ex.getMessage(), ex);
			} finally {
				removeEntries(evicted);
			}
		}
	}

	/** 释放租约：引用计数归零后进入空闲缓存，超过缓存上限时删除。 */
	private void release(Lease lease) {
		if (lease == null || lease.commit == null) {
			return;
		}
		List<Entry> removed = new ArrayList<>();
		synchronized (lock) {
			Entry entry = entries.get(lease.commit);
			if (entry == null) {
				return;
			}
			entry.refs = Math.max(0, entry.refs - 1);
			if (entry.refs > 0) {
				return;
			}
			idle.addLast(lease.commit);
			// 空闲缓存超额，或总数超过上限：删除最久未用的空闲工作区。
			// 删除放在锁内，避免与同 commit 的新租约并发重建同名目录。
			while (idle.size() > cacheSize || entries.size() > maxWorktrees) {
				String victim = idle.pollFirst();
				if (victim == null) {
					break;
				}
				Entry old = entries.remove(victim);
				if (old != null) {
					removed.add(old);
				}
			}
			removeEntries(removed);
		}
	}

	/** 解析 ref 为完整 commit。 */
	private String resolveCommit(String ref) throws IOException {
		String output = runGit("rev-parse", "--verify", "--quiet", ref + "^{commit}");
		String first = firstLine(output);
		if (first == null || !first.matches("[0-9a-fA-F]{7,64}")) {
			throw new IOException("不是可解析的提交：" + ref);
		}
		return first;
	}

	/** 创建 detached worktree；同名目录已存在时先清理再重试。 */
	private Path createWorktree(String commit) throws IOException {
		Path base = worktreeRoot.toPath().resolve(repoId()).toAbsolutePath().normalize();
		Files.createDirectories(base);
		Path directory = base.resolve(commit.substring(0, Math.min(12, commit.length())));
		if (Files.exists(directory)) {
			// 上次进程退出遗留：先尝试让 git 注销，再直接删除目录
			removeWorktreeQuiet(directory);
			deleteTreeQuiet(directory);
		}
		try {
			runGit("worktree", "add", "--detach", directory.toString(), commit);
		} catch (IOException first) {
			// 可能是陈旧的 worktree 元数据：prune 后重试一次
			pruneQuiet();
			deleteTreeQuiet(directory);
			runGit("worktree", "add", "--detach", directory.toString(), commit);
		}
		if (!Files.isDirectory(directory)) {
			throw new IOException("worktree 创建后目录不存在：" + directory);
		}
		return directory;
	}

	/** 删除一组工作区（git 注销 + 目录兜底）。 */
	private void removeEntries(List<Entry> removed) {
		if (removed == null || removed.isEmpty()) {
			return;
		}
		for (Entry entry : removed) {
			removeWorktreeQuiet(entry.directory);
			deleteTreeQuiet(entry.directory);
		}
		pruneQuiet();
	}

	private void removeWorktreeQuiet(Path directory) {
		try {
			runGit("worktree", "remove", "--force", directory.toString());
		} catch (IOException ignored) {
			// 目录可能已删、或元数据已失效；下面还会 prune
		}
	}

	private void pruneQuiet() {
		try {
			runGit("worktree", "prune");
		} catch (IOException ignored) {
			// prune 只是清理陈旧元数据，失败不影响主流程
		}
	}

	/** 只删除 worktree 根目录内的目录，避免误删外部路径。 */
	private void deleteTreeQuiet(Path directory) {
		if (directory == null) {
			return;
		}
		Path root = worktreeRoot.toPath().toAbsolutePath().normalize();
		Path target = directory.toAbsolutePath().normalize();
		if (!target.startsWith(root) || target.equals(root) || !Files.exists(target)) {
			return;
		}
		try {
			Files.walkFileTree(target, new SimpleFileVisitor<Path>() {
				@Override
				public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
					Files.deleteIfExists(file);
					return FileVisitResult.CONTINUE;
				}

				@Override
				public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
					Files.deleteIfExists(dir);
					return FileVisitResult.CONTINUE;
				}
			});
		} catch (IOException ignored) {
			// 文件被占用时保留目录，下次 lease 会再尝试清理
		}
	}

	/** 仓库在 worktree 根目录下的唯一子目录名。 */
	private String repoId() {
		String name = repository.getFileName() == null ? "repo" : repository.getFileName().toString();
		name = name.replaceAll("[^A-Za-z0-9._-]", "_");
		if (name.length() > 40) {
			name = name.substring(0, 40);
		}
		return name + "-" + Integer.toHexString(repository.toString().toLowerCase(Locale.ROOT).hashCode());
	}

	/** 执行一条 git 命令；非 0 退出或超时抛 IOException。 */
	private String runGit(String... args) throws IOException {
		List<String> command = new ArrayList<>(args.length + 6);
		command.add("git");
		command.add("--no-pager");
		command.add("-c");
		// 不让仓库里的 post-checkout 等钩子在创建 worktree 时执行
		command.add("core.hooksPath=" + new File(worktreeRoot, ".no-hooks").getAbsolutePath());
		command.add("-C");
		command.add(repository.toString());
		Collections.addAll(command, args);
		ProcessBuilder builder = new ProcessBuilder(command);
		builder.redirectErrorStream(true);
		builder.environment().put("GIT_TERMINAL_PROMPT", "0");
		builder.environment().put("GIT_PAGER", "cat");
		Process process;
		try {
			process = builder.start();
		} catch (IOException ex) {
			throw new IOException("无法启动 git：" + ex.getMessage(), ex);
		}
		try {
			process.getOutputStream().close();
		} catch (IOException ignored) {
			// 不向 git 写输入
		}
		final StringBuilder output = new StringBuilder();
		Thread reader = new Thread(() -> {
			try (Reader in = new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)) {
				char[] buffer = new char[2048];
				int read;
				while ((read = in.read(buffer)) >= 0) {
					if (output.length() < GIT_OUTPUT_LIMIT) {
						output.append(buffer, 0, Math.min(read, GIT_OUTPUT_LIMIT - output.length()));
					}
				}
			} catch (IOException ignored) {
				// 进程结束时流关闭属正常现象
			}
		}, "code-explore-worktree-git");
		reader.setDaemon(true);
		reader.start();
		boolean finished;
		try {
			finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
		} catch (InterruptedException ex) {
			process.destroyForcibly();
			Thread.currentThread().interrupt();
			throw new IOException("git 操作被中断", ex);
		}
		if (!finished) {
			process.destroyForcibly();
			throw new IOException("git " + args[0] + " 超时（" + timeoutMs + "ms）");
		}
		try {
			reader.join(2000);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
		int exit;
		try {
			exit = process.exitValue();
		} catch (IllegalThreadStateException ex) {
			exit = -1;
		}
		String text = output.toString().trim();
		if (exit != 0) {
			throw new IOException(text.isEmpty() ? "exit " + exit : text);
		}
		return text;
	}

	private static String firstLine(String text) {
		if (text == null) {
			return null;
		}
		String[] lines = text.split("\\r?\\n");
		for (String line : lines) {
			if (line != null && !line.trim().isEmpty()) {
				return line.trim();
			}
		}
		return null;
	}

	/**
	 * 一次工作区租用。
	 * <p>
	 * 主工作区租约（{@code isolated=false}）释放时什么也不做；隔离租约在引用计数归零后
	 * 进入空闲缓存或删除。
	 * </p>
	 */
	public static final class Lease implements Closeable {
		private final CodeExploreWorkspacePool pool;
		private final Path directory;
		private final String ref;
		private final String commit;
		private final boolean isolated;
		private final AtomicBoolean released = new AtomicBoolean();

		Lease(CodeExploreWorkspacePool pool, Path directory, String ref, String commit, boolean isolated) {
			this.pool = pool;
			this.directory = directory;
			this.ref = ref;
			this.commit = commit;
			this.isolated = isolated;
		}

		/** 工作区目录。 */
		public Path getDirectory() {
			return directory;
		}

		/** 请求时的 ref；主工作区为 null。 */
		public String getRef() {
			return ref;
		}

		/** 解析后的完整 commit；主工作区为 null。 */
		public String getCommit() {
			return commit;
		}

		/** 是否隔离工作区。 */
		public boolean isIsolated() {
			return isolated;
		}

		/** 释放租约（幂等）。 */
		public void release() {
			if (isolated && released.compareAndSet(false, true)) {
				pool.release(this);
			}
		}

		@Override
		public void close() {
			release();
		}
	}

	/** 一个 commit 对应的工作区。 */
	private static final class Entry {
		final String commit;
		final Path directory;
		int refs;

		Entry(String commit, Path directory) {
			this.commit = commit;
			this.directory = directory;
		}
	}
}
