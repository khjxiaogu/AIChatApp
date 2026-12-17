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

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 项目仓库的只读辅助：fetch 最新代码并解析目标 commit。
 * <p>
 * 只做 {@code git fetch}，不会 {@code pull}、不会切换主工作区分支；拉取后的 commit 交给
 * {@link CodeExploreWorkspacePool} 创建 detached worktree。fetch 失败时退回本地已有的
 * {@code origin/<branch>} 或 {@code HEAD}，并在结果里带 warning，让子agent 仍能工作。
 * </p>
 */
public final class CodeExploreRepo {

	/** fetch 结果。 */
	public static final class Latest {
		/** 目标 commit；null 表示无法解析（例如不是 git 仓库）。 */
		public final String commit;
		/** 展示用 ref，例如 origin/main 或 HEAD。 */
		public final String ref;
		/** fetch 失败等非致命问题；null 表示正常。 */
		public final String warning;

		Latest(String commit, String ref, String warning) {
			this.commit = commit;
			this.ref = ref;
			this.warning = warning;
		}
	}

	/** 同一目录的首次 clone 串行化，避免并发创建时重复克隆。 */
	private static final Map<String, Object> CLONE_LOCKS = new ConcurrentHashMap<>();

	private CodeExploreRepo() {
	}

	/**
	 * fetch 项目并返回最新 commit。
	 *
	 * @param config  配置（fetch 开关与超时）
	 * @param project 项目
	 * @return 最新 commit；不是 git 仓库时返回 null（调用方退回主工作区）
	 */
	public static Latest fetchLatest(CodeExploreConfig config, CodeExploreConfig.Project project) {
		Path repo = project.getPath();
		if (!isGitRepository(repo)) {
			// 本地没有克隆时按 url 初始化；没有 url 的普通目录退回主工作区
			if (project.getUrl() == null) {
				return null;
			}
			if (!ensureRepository(config, project)) {
				return new Latest(null, null, "项目仓库初始化失败：" + repo);
			}
		}
		int timeout = config.getFetchTimeoutMs();
		StringBuilder warning = new StringBuilder();
		if (project.isFetch() && config.isFetchLatest()) {
			try {
				exec(repo, timeout, "fetch", project.getRemote(), "--prune");
			} catch (IOException ex) {
				warning.append("fetch 失败（").append(message(ex)).append("），使用本地已有提交");
			}
		}
		String remote = project.getRemote();
		String branch = project.getBranch();
		if (branch == null || branch.trim().isEmpty()) {
			branch = detectBranch(repo, remote, timeout);
		}
		String ref = remote + "/" + branch;
		try {
			return new Latest(resolve(repo, timeout, ref), ref, warnings(warning));
		} catch (IOException ex) {
			try {
				return new Latest(resolve(repo, timeout, "HEAD"), "HEAD", warnings(warning));
			} catch (IOException ignored) {
				return new Latest(null, ref, append(warnings(warning), "无法解析提交：" + message(ex)));
			}
		}
	}

	/** 本地没有仓库时按 url 克隆；目标目录必须不存在或为空。 */
	static boolean ensureRepository(CodeExploreConfig config, CodeExploreConfig.Project project) {
		Path repo = project.getPath();
		if (isGitRepository(repo)) {
			return true;
		}
		String url = project.getUrl();
		if (url == null) {
			return false;
		}
		Object lock = CLONE_LOCKS.computeIfAbsent(repo.toString(), key -> new Object());
		synchronized (lock) {
			if (isGitRepository(repo)) {
				return true;
			}
			try {
				Path parent = repo.getParent();
				if (parent == null) {
					parent = repo;
				}
				Files.createDirectories(parent);
				if (Files.exists(repo)) {
					if (!Files.isDirectory(repo)) {
						return false;
					}
					try (java.util.stream.Stream<Path> entries = Files.list(repo)) {
						if (entries.findAny().isPresent()) {
							// 非空目录不覆盖，避免误删用户文件
							return false;
						}
					}
				}
				exec(parent, config.getCloneTimeoutMs(), "clone", url, repo.toString());
				return isGitRepository(repo);
			} catch (IOException ex) {
				return false;
			}
		}
	}

	/** 目录是否是 git 工作区（.git 为目录或文件）。 */
	private static boolean isGitRepository(Path repo) {
		return Files.isDirectory(repo.resolve(".git")) || Files.isRegularFile(repo.resolve(".git"));
	}

	/** 探测远程默认分支；失败时退回当前分支或 main。 */
	private static String detectBranch(Path repo, String remote, int timeout) {
		try {
			String out = exec(repo, timeout, "symbolic-ref", "--short", "refs/remotes/" + remote + "/HEAD");
			if (out.startsWith(remote + "/")) {
				return out.substring(remote.length() + 1);
			}
			if (!out.isEmpty()) {
				return out;
			}
		} catch (IOException ignored) {
			// 没有 origin/HEAD 时继续尝试当前分支
		}
		try {
			String out = exec(repo, timeout, "rev-parse", "--abbrev-ref", "HEAD");
			if (!out.isEmpty() && !"HEAD".equals(out)) {
				return out;
			}
		} catch (IOException ignored) {
			// 空仓库/游离 HEAD
		}
		return "main";
	}

	/** 解析 ref 为完整 commit。 */
	private static String resolve(Path repo, int timeout, String ref) throws IOException {
		String out = exec(repo, timeout, "rev-parse", "--verify", "--quiet", ref + "^{commit}");
		String first = firstLine(out);
		if (first == null || !first.matches("[0-9a-fA-F]{7,64}")) {
			throw new IOException("不是可解析的提交：" + ref);
		}
		return first;
	}

	/** 执行 git 命令并返回 stdout（stderr 合并）；非 0 或超时抛 IOException。 */
	private static String exec(Path repo, int timeoutMs, String... args) throws IOException {
		List<String> command = new ArrayList<>(args.length + 4);
		command.add("git");
		command.add("--no-pager");
		command.add("-C");
		command.add(repo.toString());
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
					if (output.length() < 8192) {
						output.append(buffer, 0, Math.min(read, 8192 - output.length()));
					}
				}
			} catch (IOException ignored) {
				// 进程结束时流关闭属正常现象
			}
		}, "code-explore-repo-git");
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
		for (String line : text.split("\\r?\\n")) {
			if (line != null && !line.trim().isEmpty()) {
				return line.trim();
			}
		}
		return null;
	}

	private static String warnings(StringBuilder warning) {
		return warning.length() == 0 ? null : warning.toString();
	}

	private static String append(String warning, String extra) {
		if (warning == null || warning.isEmpty()) {
			return extra;
		}
		return warning + "；" + extra;
	}

	private static String message(Throwable t) {
		Throwable cause = t;
		while (cause.getCause() != null && cause.getCause() != cause) {
			cause = cause.getCause();
		}
		String text = cause.getMessage();
		return text == null || text.isEmpty() ? cause.getClass().getSimpleName() : text;
	}
}
