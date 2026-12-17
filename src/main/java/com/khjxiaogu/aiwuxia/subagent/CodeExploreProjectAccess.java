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
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 一个子agent 的项目访问表：把多个 git 项目映射成普通 Unix 路径
 * {@code /workspace/<项目名>/...}（mountRoot 可配置，与真实项目目录不同）。
 * <p>
 * 会话创建时不指定项目，也不提前 clone/fetch；第一次访问某个项目时（read/grep/glob/git 传入
 * 该项目的路径），才：
 * </p>
 * <ol>
 *   <li>没有本地仓库则按 {@code url} clone；</li>
 *   <li>fetch 最新代码并解析 commit；</li>
 *   <li>从 worktree 池租用该 commit 的 detached worktree；</li>
 * </ol>
 * <p>
 * 同一个项目在一次会话内只初始化一次；归档时统一释放 worktree 租约。不同项目可以在同一次会话里
 * 自由切换，路径前缀决定读哪个项目。
 * </p>
 */
public final class CodeExploreProjectAccess implements Closeable {

	private final CodeExploreConfig config;
	/** 对子agent 呈现的根路径（普通 Unix 路径，与真实项目目录不同）。 */
	private final String mountRoot;
	/** 显式指定的版本；非空时所有项目都按这个引用建 worktree。 */
	private final String forcedRef;
	private final Map<String, Workspace> workspaces = new ConcurrentHashMap<>();
	private final Map<String, Object> locks = new ConcurrentHashMap<>();
	private volatile boolean closed;

	/**
	 * @param config    配置
	 * @param forcedRef 显式版本；null/空表示每个项目取最新
	 */
	public CodeExploreProjectAccess(CodeExploreConfig config, String forcedRef) {
		this.config = config;
		this.mountRoot = config.getMountRoot();
		this.forcedRef = forcedRef == null || forcedRef.trim().isEmpty() ? null : forcedRef.trim();
	}

	/** 配置。 */
	public CodeExploreConfig getConfig() {
		return config;
	}

	/** 全部项目（主项目在前）。 */
	public List<CodeExploreConfig.Project> projects() {
		return config.getProjects();
	}

	/**
	 * 确保某个项目已初始化。
	 *
	 * @param name 项目名（忽略大小写）
	 * @return 该项目的工作区
	 * @throws IllegalArgumentException 项目不存在、clone/fetch 失败或 worktree 创建失败
	 */
	public Workspace ensure(String name) {
		CodeExploreConfig.Project project = config.findProject(name);
		if (project == null) {
			throw new IllegalArgumentException("未知项目 " + name + "（可用："
					+ projectNames() + "）");
		}
		Workspace existing = workspaces.get(project.getName());
		if (existing != null) {
			return existing;
		}
		Object lock = locks.computeIfAbsent(project.getName(), key -> new Object());
		synchronized (lock) {
			existing = workspaces.get(project.getName());
			if (existing != null) {
				return existing;
			}
			if (closed) {
				throw new IllegalStateException("项目访问表已关闭");
			}
			Workspace created = initialize(project);
			workspaces.put(project.getName(), created);
			return created;
		}
	}

	private Workspace initialize(CodeExploreConfig.Project project) {
		boolean primary = project.getPath().equals(config.getWorkspacePath());
		CodeExploreConfig projectConfig = primary ? config : config.copyForWorkspace(project.getDirectory());
		if (project.getUrl() != null && !CodeExploreRepo.ensureRepository(projectConfig, project)) {
			throw new IllegalArgumentException("目录 " + prefix(project) + " 仓库初始化失败（检查 url、SSH 凭据、目标目录）");
		}
		CodeExploreRepo.Latest latest = null;
		String ref = forcedRef;
		if (ref == null) {
			latest = CodeExploreRepo.fetchLatest(projectConfig, project);
			if (latest != null) {
				if (latest.commit == null) {
					throw new IllegalArgumentException("目录 " + prefix(project) + " 不可用："
							+ (latest.warning == null ? "无法解析提交" : sanitize(latest.warning, project)));
				}
				ref = latest.commit;
			}
		}
		if (ref == null) {
			// 不是 git 仓库：直接用本地目录做只读搜索
			if (!Files.isDirectory(project.getPath())) {
				throw new IllegalArgumentException("目录不存在：" + prefix(project));
			}
			return new Workspace(project, project.getPath(), null, null,
					latest == null ? null : sanitize(latest.warning, project), null);
		}
		CodeExploreWorkspacePool.Lease lease;
		try {
			lease = CodeExploreWorkspacePool.forConfig(projectConfig).lease(projectConfig, ref);
		} catch (RuntimeException ex) {
			throw new IllegalArgumentException("目录 " + prefix(project) + " 工作区创建失败："
					+ sanitize(ex.getMessage(), project));
		}
		String displayRef = latest == null ? forcedRef : latest.ref;
		String warning = latest == null ? null : sanitize(latest.warning, project);
		return new Workspace(project, lease.getDirectory(), displayRef, lease.getCommit(), warning, lease);
	}

	/** 把异常/警告里的真实项目路径替换成对 agent 呈现的路径。 */
	private String sanitize(String text, CodeExploreConfig.Project project) {
		if (text == null || text.isEmpty()) {
			return text;
		}
		String display = prefix(project);
		String real = project.getPath().toString();
		String result = text.replace(real, display);
		result = result.replace(real.replace('\\', '/'), display);
		result = result.replace(real.replace('/', '\\'), display);
		return result;
	}

	/**
	 * 把对 agent 呈现的路径解析成真实文件路径。
	 * <p>
	 * 只接受 {@code /workspace/<项目名>/...}（mountRoot 可配置）或相对路径；
	 * 路径为空、或正好是 mountRoot 时返回 null（调用方按“整个目录”处理）。
	 * </p>
	 *
	 * @param path 普通 Unix 路径
	 * @return 解析结果；路径为空或只是根目录时返回 null
	 * @throws IllegalArgumentException 路径不在可访问目录内、项目不存在或路径越界
	 */
	public Resolved resolve(String path) {
		String raw = normalize(path);
		if (raw.isEmpty()) {
			return null;
		}
		if (!raw.startsWith("/")) {
			raw = mountRoot + "/" + raw;
		}
		if (raw.equals(mountRoot)) {
			return null;
		}
		if (!raw.startsWith(mountRoot + "/")) {
			throw new IllegalArgumentException("路径不在可访问目录内：" + path);
		}
		String rest = raw.substring(mountRoot.length() + 1);
		int slash = rest.indexOf('/');
		String name = slash < 0 ? rest : rest.substring(0, slash);
		String relative = slash < 0 ? "" : rest.substring(slash + 1);
		if (name.isEmpty()) {
			return null;
		}
		Workspace workspace = ensure(name);
		Path root = workspace.root;
		Path resolved = relative.isEmpty() ? root : root.resolve(relative).normalize();
		if (!resolved.startsWith(root)) {
			throw new IllegalArgumentException("路径越出项目 " + workspace.project.getName() + "：" + path);
		}
		if (Files.exists(resolved)) {
			try {
				Path real = resolved.toRealPath();
				Path realRoot = root.toRealPath();
				if (!real.startsWith(realRoot)) {
					throw new IllegalArgumentException("路径越出项目 " + workspace.project.getName() + "：" + path);
				}
				resolved = real;
			} catch (IOException ignored) {
				// 不存在时保留规范化路径，后续由具体工具报 not found
			}
		}
		String canonical = mountRoot + "/" + workspace.project.getName()
				+ (relative.isEmpty() ? "" : "/" + root.relativize(resolved).toString().replace('\\', '/'));
		return new Resolved(workspace, resolved, canonical);
	}

	/** 项目对 agent 呈现的根路径。 */
	public String prefix(CodeExploreConfig.Project project) {
		return mountRoot + "/" + project.getName();
	}

	/** 把真实路径转换成对 agent 呈现的路径。 */
	public String displayPath(Workspace workspace, Path path) {
		String relative = workspace.root.relativize(path.toAbsolutePath().normalize()).toString().replace('\\', '/');
		return mountRoot + "/" + workspace.project.getName() + (relative.isEmpty() ? "" : "/" + relative);
	}

	/** 全部项目名，用于错误提示。 */
	public String projectNames() {
		StringBuilder text = new StringBuilder();
		for (CodeExploreConfig.Project project : config.getProjects()) {
			if (text.length() > 0) {
				text.append(" / ");
			}
			text.append(project.getName());
		}
		return text.toString();
	}

	/** 首轮发给子agent的目录清单与介绍。 */
	public String describeProjects() {
		StringBuilder text = new StringBuilder();
		text.append("可用目录：\n");
		for (CodeExploreConfig.Project project : config.getProjects()) {
			text.append("- ").append(mountRoot).append('/').append(project.getName()).append("：");
			String description = project.getDescription();
			if (description == null || description.isEmpty()) {
				text.append("（无介绍）");
			} else {
				text.append(description);
			}
			text.append('\n');
		}
		text.append("read/grep/glob 直接使用这些路径；grep/glob 不传 path 时会搜索整个 ")
				.append(mountRoot).append("。")
				.append("git_status / git_log / git_diff / git_show / git_blame / git_branches / git_ls_files ")
				.append("把 path 指向项目内文件或目录即可自动定位仓库；所有路径都限制在这些目录内。");
		return text.toString();
	}

	@Override
	public void close() {
		if (closed) {
			return;
		}
		closed = true;
		for (Workspace workspace : workspaces.values()) {
			workspace.release();
		}
		workspaces.clear();
	}

	private static String normalize(String path) {
		if (path == null) {
			return "";
		}
		String raw = path.trim().replace('\\', '/');
		while (raw.contains("//")) {
			raw = raw.replace("//", "/");
		}
		while (raw.startsWith("./")) {
			raw = raw.substring(2);
		}
		while (raw.endsWith("/") && raw.length() > 1) {
			raw = raw.substring(0, raw.length() - 1);
		}
		return raw;
	}

	/** 一个项目在当前会话里的工作区。 */
	public static final class Workspace {
		public final CodeExploreConfig.Project project;
		/** 真实根目录（worktree 或本地项目目录）。 */
		public final Path root;
		/** 展示版本（origin/main、v1.0 等）。 */
		public final String ref;
		/** 解析出的 commit。 */
		public final String commit;
		/** fetch 失败等提示。 */
		public final String warning;
		private final CodeExploreWorkspacePool.Lease lease;

		Workspace(CodeExploreConfig.Project project, Path root, String ref, String commit, String warning,
				CodeExploreWorkspacePool.Lease lease) {
			this.project = project;
			this.root = root;
			this.ref = ref;
			this.commit = commit;
			this.warning = warning;
			this.lease = lease;
		}

		/** 是否使用 worktree。 */
		public boolean isIsolated() {
			return lease != null;
		}

		void release() {
			if (lease != null) {
				lease.release();
			}
		}
	}

	/** 路径解析结果。 */
	public static final class Resolved {
		public final Workspace workspace;
		public final Path path;
		/** 规范化后的普通路径，用于返回给模型。 */
		public final String virtualPath;

		Resolved(Workspace workspace, Path path, String virtualPath) {
			this.workspace = workspace;
			this.path = path;
			this.virtualPath = virtualPath;
		}
	}
}
