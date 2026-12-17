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

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 代码探索子agent的配置。
 * <p>
 * 所有相对路径都以 {@link #getWorkspace()} 为根解析，并且不允许越出根目录；各项上限沿用
 * DSH 的默认值（read 一次 2000 行、每行 2000 字符、51200 字节；glob 100 条；grep 250 条），
 * 有需要的部署可以按项调整。
 * </p>
 */
public class CodeExploreConfig {

	/** 默认模型：与项目中其它子 agent（SDXL、H3、音乐）保持一致。 */
	public static final String DEFAULT_MODEL = "deepseek/pro";

	/** 工作区根目录。 */
	private File workspace;
	/** 子 agent 使用的模型提示（例如 {@code deepseek/pro}）。 */
	private String modelHint = DEFAULT_MODEL;
	/** 子 agent 的系统提示词；构造时按工作区生成默认值。 */
	private String systemPrompt;
	/** 主项目介绍，首轮发给子agent。 */
	private String description = "";
	/** 对子agent 呈现的根路径（普通 Unix 路径）；默认 /workspace，与真实项目目录不同。 */
	private String mountRoot = "/workspace";
	/** 一轮内允许的工具调用轮次上限。 */
	private int maxToolRounds = 12;
	/** read 默认返回行数。 */
	private int readDefaultLimit = 2000;
	/** read 允许的最大返回行数。 */
	private int readMaxLimit = 2000;
	/** read 每行截断前保留的字符数。 */
	private int readMaxLineChars = 2000;
	/** read 一次调用所选行的字节上限。 */
	private int readMaxBytes = 51200;
	/** glob 一次调用的最大返回条数。 */
	private int globMaxResults = 100;
	/** grep 一次调用最多返回的匹配条数。 */
	private int grepMaxMatches = 250;
	/** grep 每条匹配行的预览字符上限。 */
	private int grepMaxLineChars = 2000;
	/** grep 单文件最大字节数；超过的文件跳过，避免卡死大二进制。 */
	private int grepMaxFileBytes = 8 * 1024 * 1024;
	/** 同时保留的活跃会话上限。 */
	private int maxSessions = 64;
	/** 每个会话保留的对话文本字符上限；超出时丢弃最旧的轮次。 */
	private int transcriptMaxChars = 120000;
	/** 每个会话保留的事件条数上限。 */
	private int eventMaxCount = 200;
	/** 单条事件/通知文本的字符上限。 */
	private int eventMaxChars = 4000;
	/** 单条 git 命令的超时时间（毫秒）。 */
	private int gitTimeoutMs = 15000;
	/** 单条 git 命令最多保留的输出字符数。 */
	private int gitMaxOutputChars = 20000;
	/** 隔离工作区根目录；null 表示用「仓库父目录/.aiwuxia-worktrees」。 */
	private File worktreeRoot;
	/** 每个仓库最多同时保留多少个隔离工作区（含空闲缓存）。 */
	private int maxWorktrees = 8;
	/** 空闲隔离工作区缓存数量，0 表示释放后立即删除。 */
	private int worktreeCacheSize = 4;
	/** 创建/删除隔离工作区的超时时间（毫秒）。 */
	private int worktreeTimeoutMs = 60000;
	/** 创建子agent 时是否 fetch 项目最新代码。 */
	private boolean fetchLatest = true;
	/** fetch 的超时时间（毫秒）。 */
	private int fetchTimeoutMs = 30000;
	/** 首次 clone 的超时时间（毫秒）。 */
	private int cloneTimeoutMs = 300000;
	/** 自动 clone 的根目录；null 表示工作区父目录。 */
	private File cloneRoot;
	/** 子agent 多少天没有活动后自动归档；0 表示不自动归档。 */
	private int autoArchiveDays = 7;
	/** 额外项目根目录（主工作区之外的只读搜索目录）。 */
	private final List<Project> extraProjects = new ArrayList<>();

	/** 一个项目：对应一个 git 仓库目录。 */
	public static final class Project {
		private final String name;
		private final File directory;
		/** 远程仓库地址；本地没有克隆时用它初始化。 */
		private final String url;
		/** 远程分支名；null 表示自动探测。 */
		private final String branch;
		/** 远程名，默认 origin。 */
		private final String remote;
		/** 创建子agent 时是否 fetch 该项目。 */
		private final boolean fetch;
		/** 项目介绍，首轮发给子agent。 */
		private final String description;

		Project(String name, File directory, String url, String branch, String remote, boolean fetch,
				String description) {
			this.name = name;
			this.directory = directory;
			this.url = url;
			this.branch = branch;
			this.remote = remote;
			this.fetch = fetch;
			this.description = description == null ? "" : description.trim();
		}

		/** 项目名（工具里的 project 参数）。 */
		public String getName() {
			return name;
		}

		/** 项目根目录。 */
		public File getDirectory() {
			return directory;
		}

		/** 规范化绝对路径。 */
		public Path getPath() {
			return directory.toPath().toAbsolutePath().normalize();
		}

		/** 远程仓库地址；null 表示只使用本地目录。 */
		public String getUrl() {
			return url == null || url.trim().isEmpty() ? null : url.trim();
		}

		/** 项目介绍文本；没有时为空串。 */
		public String getDescription() {
			return description;
		}

		/** 远程分支名；null 表示自动探测。 */
		public String getBranch() {
			return branch;
		}

		/** 远程名。 */
		public String getRemote() {
			return remote == null || remote.trim().isEmpty() ? "origin" : remote.trim();
		}

		/** 是否在创建子agent 时 fetch。 */
		public boolean isFetch() {
			return fetch;
		}
	}

	/**
	 * 创建配置。
	 *
	 * @param workspace 工作区根目录，null 表示当前目录
	 */
	public CodeExploreConfig(File workspace) {
		this.workspace = (workspace == null ? new File(".") : workspace).getAbsoluteFile();
		this.systemPrompt = defaultSystemPrompt(this.workspace);
	}

	/**
	 * 默认系统提示词。
	 * <p>
	 * 提示词要求子 agent 只读、先定位再读取、结论必须带文件路径和行号；这样主 agent 拿到
	 * 的报告可以直接引用，而不是把整段源码灌进上下文。
	 * </p>
	 *
	 * @param workspace 工作区根目录
	 * @return 系统提示词
	 */
	public static String defaultSystemPrompt(File workspace) {
		return "你是「代码探索」子agent，只负责阅读和搜索代码，然后向主 agent 报告发现。\n"
				+ "可访问目录以首轮系统消息列出的路径为准（默认根目录 /workspace）。\n"
				+ "\n"
				+ "规则：\n"
				+ "1. 只看代码，不改文件：你只有 read / grep / glob 与一组只读 git 工具，没有写文件、"
				+ "提交、切换分支或执行任意命令的能力。\n"
				+ "2. 先定位再阅读：先用 glob/git_ls_files 找文件、用 grep 找内容，再用 read 读取相关片段；"
				+ "不要一上来整文件通读。路径写成 /workspace/<项目名>/...；"
				+ "grep/glob 不传 path 时会搜索整个 /workspace。\n"
				+ "3. 读大文件要分段：read 的 offset/limit 从 1 开始，按返回的提示继续读。\n"
				+ "4. grep 返回 `Line N: 内容`，可以直接用行号配合 read 的 offset 看上下文。\n"
				+ "5. 需要版本历史时用 git_status / git_log / git_diff / git_show / git_blame / "
				+ "git_branches / git_ls_files，把 path 指向项目内文件或目录，工具会自动定位仓库；"
				+ "它们只读，不能提交、切换分支、fetch/pull/push。\n"
				+ "6. 不要猜测代码内容；结论必须来自实际读到的内容。\n"
				+ "7. 最终回答用中文，给出：结论、关键文件路径与行号、必要的证据片段。回答尽量简短，不粘贴大段源码。";
	}

	/** 工作区根目录。 */
	public File getWorkspace() {
		return workspace;
	}

	/**
	 * 设置工作区根目录；默认系统提示词会随之重新生成。
	 *
	 * @param workspace 新的根目录，null 表示当前目录
	 */
	public void setWorkspace(File workspace) {
		this.workspace = (workspace == null ? new File(".") : workspace).getAbsoluteFile();
		this.systemPrompt = defaultSystemPrompt(this.workspace);
	}

	/** 工作区根目录的规范化绝对路径。 */
	public Path getWorkspacePath() {
		return workspace.toPath().toAbsolutePath().normalize();
	}

	/**
	 * 添加一个额外项目根目录。
	 * <p>同一个目录只保留一次；name 为空时用目录名。</p>
	 *
	 * @param name      项目名（工具里的 {@code project} 参数）
	 * @param directory 项目根目录
	 */
	public void addProject(String name, File directory) {
		addProject(name, directory, null, null, "origin", true);
	}

	/**
	 * 添加一个项目。
	 *
	 * @param name      项目名
	 * @param directory git 仓库目录；null 时按 url 克隆到 cloneRoot/name
	 * @param branch    远程分支名，null 表示自动探测
	 * @param remote    远程名，默认 origin
	 * @param fetch     创建子agent 时是否 fetch
	 */
	public void addProject(String name, File directory, String branch, String remote, boolean fetch) {
		addProject(name, directory, null, branch, remote, fetch);
	}

	/**
	 * 添加一个项目。
	 *
	 * @param name      项目名
	 * @param directory 本地仓库目录；null 且 url 非空时自动用 {@link #getCloneRoot()}/name
	 * @param url       远程仓库地址，可为 null
	 * @param branch    远程分支名，null 表示自动探测
	 * @param remote    远程名，默认 origin
	 * @param fetch     创建子agent 时是否 fetch
	 */
	public void addProject(String name, File directory, String url, String branch, String remote, boolean fetch) {
		addProject(name, directory, url, branch, remote, fetch, null);
	}

	/**
	 * 添加一个项目。
	 *
	 * @param name        项目名
	 * @param directory   本地仓库目录；null 且 url 非空时自动用 {@link #getCloneRoot()}/name
	 * @param url         远程仓库地址，可为 null
	 * @param branch      远程分支名，null 表示自动探测
	 * @param remote      远程名，默认 origin
	 * @param fetch       创建子agent 时是否 fetch
	 * @param description 项目介绍，首轮发给子agent
	 */
	public void addProject(String name, File directory, String url, String branch, String remote, boolean fetch,
			String description) {
		String label = name == null || name.trim().isEmpty() ? "project" : name.trim();
		File target = directory;
		if (target == null) {
			if (url == null || url.trim().isEmpty()) {
				return;
			}
			target = new File(getCloneRoot(), label);
		}
		File absolute = target.getAbsoluteFile();
		for (Project project : extraProjects) {
			if (project.getDirectory().equals(absolute)) {
				return;
			}
		}
		extraProjects.add(new Project(label, absolute, url, branch, remote, fetch, description));
	}

	/** 主项目（工作区根目录）。 */
	public Project getPrimaryProject() {
		String name = workspace.getName();
		if (name == null || name.trim().isEmpty()) {
			name = "workspace";
		}
		return new Project(name, workspace, null, null, "origin", true, description);
	}

	/** 主项目介绍。 */
	public String getDescription() {
		return description;
	}

	/** 设置主项目介绍。 */
	public void setDescription(String description) {
		this.description = description == null ? "" : description.trim();
	}

	/**
	 * 对子agent 呈现的根路径。
	 * <p>默认 {@code /workspace}；必须是不含 {@code ..} 的绝对 Unix 路径。</p>
	 */
	public String getMountRoot() {
		if (mountRoot == null || mountRoot.trim().isEmpty()) {
			return "/workspace";
		}
		String root = mountRoot.trim().replace('\\', '/');
		if (!root.startsWith("/")) {
			root = "/" + root;
		}
		while (root.endsWith("/") && root.length() > 1) {
			root = root.substring(0, root.length() - 1);
		}
		return root;
	}

	/** 设置对子agent 呈现的根路径；空值恢复 /workspace。 */
	public void setMountRoot(String mountRoot) {
		this.mountRoot = mountRoot;
	}

	/** 全部可搜索项目：主项目在前，额外项目随后。 */
	public List<Project> getProjects() {
		List<Project> all = new ArrayList<>(extraProjects.size() + 1);
		all.add(getPrimaryProject());
		all.addAll(extraProjects);
		return all;
	}

	/**
	 * 按名字找项目（忽略大小写）。
	 *
	 * @param name 项目名
	 * @return 项目；不存在时返回 null
	 */
	public Project findProject(String name) {
		if (name == null) {
			return null;
		}
		for (Project project : getProjects()) {
			if (project.getName().equalsIgnoreCase(name.trim())) {
				return project;
			}
		}
		return null;
	}

	/**
	 * 找包含某个绝对路径的项目（取路径最深的根，避免嵌套项目选错）。
	 *
	 * @param path 绝对路径
	 * @return 项目；没有匹配时返回 null
	 */
	public Project findProject(Path path) {
		if (path == null) {
			return null;
		}
		Path absolute = path.toAbsolutePath().normalize();
		Project best = null;
		int bestDepth = -1;
		for (Project project : getProjects()) {
			Path root = project.getPath();
			if (absolute.startsWith(root) && root.getNameCount() > bestDepth) {
				best = project;
				bestDepth = root.getNameCount();
			}
		}
		return best;
	}

	/** 子 agent 模型提示。 */
	public String getModelHint() {
		return modelHint;
	}

	/** 设置子 agent 模型提示；空串表示沿用默认模型。 */
	public void setModelHint(String modelHint) {
		if (modelHint != null && !modelHint.trim().isEmpty()) {
			this.modelHint = modelHint.trim();
		}
	}

	/** 系统提示词。 */
	public String getSystemPrompt() {
		return systemPrompt;
	}

	/** 设置系统提示词；null 或空串恢复默认值。 */
	public void setSystemPrompt(String systemPrompt) {
		this.systemPrompt = systemPrompt == null || systemPrompt.trim().isEmpty()
				? defaultSystemPrompt(workspace) : systemPrompt;
	}


	/** 一轮的工具调用轮次上限。 */
	public int getMaxToolRounds() {
		return maxToolRounds;
	}

	/** 设置一轮的工具调用轮次上限；小于 1 时按 1。 */
	public void setMaxToolRounds(int maxToolRounds) {
		this.maxToolRounds = Math.max(1, maxToolRounds);
	}

	/** read 默认返回行数（已夹到 1..readMaxLimit）。 */
	public int getReadDefaultLimit() {
		return clamp(readDefaultLimit, 1, readMaxLimit);
	}

	/** 设置 read 默认返回行数；小于 1 时按 1。 */
	public void setReadDefaultLimit(int readDefaultLimit) {
		this.readDefaultLimit = Math.max(1, readDefaultLimit);
	}

	/** read 允许的最大返回行数。 */
	public int getReadMaxLimit() {
		return Math.max(1, readMaxLimit);
	}

	/** 设置 read 允许的最大返回行数；小于 1 时按 1。 */
	public void setReadMaxLimit(int readMaxLimit) {
		this.readMaxLimit = Math.max(1, readMaxLimit);
	}

	/** read 每行保留的字符数。 */
	public int getReadMaxLineChars() {
		return Math.max(1, readMaxLineChars);
	}

	/** 设置 read 每行保留的字符数；小于 1 时按 1。 */
	public void setReadMaxLineChars(int readMaxLineChars) {
		this.readMaxLineChars = Math.max(1, readMaxLineChars);
	}

	/** read 一次调用的字节上限。 */
	public int getReadMaxBytes() {
		return Math.max(1024, readMaxBytes);
	}

	/** 设置 read 一次调用的字节上限；小于 1024 时按 1024。 */
	public void setReadMaxBytes(int readMaxBytes) {
		this.readMaxBytes = Math.max(1024, readMaxBytes);
	}

	/** glob 最大返回条数。 */
	public int getGlobMaxResults() {
		return Math.max(1, globMaxResults);
	}

	/** 设置 glob 最大返回条数；小于 1 时按 1。 */
	public void setGlobMaxResults(int globMaxResults) {
		this.globMaxResults = Math.max(1, globMaxResults);
	}

	/** grep 最大匹配条数。 */
	public int getGrepMaxMatches() {
		return Math.max(1, grepMaxMatches);
	}

	/** 设置 grep 最大匹配条数；小于 1 时按 1。 */
	public void setGrepMaxMatches(int grepMaxMatches) {
		this.grepMaxMatches = Math.max(1, grepMaxMatches);
	}

	/** grep 每条匹配行的预览字符上限。 */
	public int getGrepMaxLineChars() {
		return Math.max(16, grepMaxLineChars);
	}

	/** 设置 grep 每条匹配行的预览字符上限；小于 16 时按 16。 */
	public void setGrepMaxLineChars(int grepMaxLineChars) {
		this.grepMaxLineChars = Math.max(16, grepMaxLineChars);
	}

	/** grep 单文件字节上限。 */
	public int getGrepMaxFileBytes() {
		return Math.max(64 * 1024, grepMaxFileBytes);
	}

	/** 设置 grep 单文件字节上限；小于 64KB 时按 64KB。 */
	public void setGrepMaxFileBytes(int grepMaxFileBytes) {
		this.grepMaxFileBytes = Math.max(64 * 1024, grepMaxFileBytes);
	}

	/** 活跃会话上限。 */
	public int getMaxSessions() {
		return Math.max(1, maxSessions);
	}

	/** 设置活跃会话上限；小于 1 时按 1。 */
	public void setMaxSessions(int maxSessions) {
		this.maxSessions = Math.max(1, maxSessions);
	}

	/** 每个会话保留的对话字符上限。 */
	public int getTranscriptMaxChars() {
		return Math.max(8000, transcriptMaxChars);
	}

	/** 设置每个会话保留的对话字符上限；小于 8000 时按 8000。 */
	public void setTranscriptMaxChars(int transcriptMaxChars) {
		this.transcriptMaxChars = Math.max(8000, transcriptMaxChars);
	}

	/** 每个会话保留的事件条数上限。 */
	public int getEventMaxCount() {
		return Math.max(20, eventMaxCount);
	}

	/** 设置每个会话保留的事件条数上限；小于 20 时按 20。 */
	public void setEventMaxCount(int eventMaxCount) {
		this.eventMaxCount = Math.max(20, eventMaxCount);
	}

	/** 单条事件文本的字符上限。 */
	public int getEventMaxChars() {
		return Math.max(200, eventMaxChars);
	}

	/** 设置单条事件文本的字符上限；小于 200 时按 200。 */
	public void setEventMaxChars(int eventMaxChars) {
		this.eventMaxChars = Math.max(200, eventMaxChars);
	}

	/** 单条 git 命令的超时时间（毫秒）。 */
	public int getGitTimeoutMs() {
		return Math.max(1000, Math.min(120000, gitTimeoutMs));
	}

	/** 设置 git 命令超时；夹到 1 秒到 2 分钟之间。 */
	public void setGitTimeoutMs(int gitTimeoutMs) {
		this.gitTimeoutMs = Math.max(1000, Math.min(120000, gitTimeoutMs));
	}

	/** 单条 git 命令最多保留的输出字符数。 */
	public int getGitMaxOutputChars() {
		return Math.max(2000, Math.min(200000, gitMaxOutputChars));
	}

	/** 设置 git 输出字符上限；夹到 2000 到 200000 之间。 */
	public void setGitMaxOutputChars(int gitMaxOutputChars) {
		this.gitMaxOutputChars = Math.max(2000, Math.min(200000, gitMaxOutputChars));
	}

	/**
	 * 隔离工作区根目录。
	 * <p>
	 * 未显式配置时用「仓库父目录/.aiwuxia-worktrees」；放在仓库外是为了不被子agent 的
	 * glob/grep 扫到，也避免污染主工作区的 git status。
	 * </p>
	 */
	public File getWorktreeRoot() {
		if (worktreeRoot != null) {
			return worktreeRoot.getAbsoluteFile();
		}
		File parent = workspace.getAbsoluteFile().getParentFile();
		return new File(parent == null ? new File(".") : parent, ".aiwuxia-worktrees").getAbsoluteFile();
	}

	/** 设置隔离工作区根目录；null 恢复默认。 */
	public void setWorktreeRoot(File worktreeRoot) {
		this.worktreeRoot = worktreeRoot == null ? null : worktreeRoot.getAbsoluteFile();
	}

	/** 每个仓库最多保留的隔离工作区数量（含空闲缓存）。 */
	public int getMaxWorktrees() {
		return Math.max(1, Math.min(64, maxWorktrees));
	}

	/** 设置隔离工作区数量上限；夹到 1 到 64 之间。 */
	public void setMaxWorktrees(int maxWorktrees) {
		this.maxWorktrees = Math.max(1, Math.min(64, maxWorktrees));
	}

	/** 空闲隔离工作区缓存数量；0 表示释放后立即删除。 */
	public int getWorktreeCacheSize() {
		return Math.max(0, Math.min(getMaxWorktrees(), worktreeCacheSize));
	}

	/** 设置空闲缓存数量；夹到 0 到 maxWorktrees 之间。 */
	public void setWorktreeCacheSize(int worktreeCacheSize) {
		this.worktreeCacheSize = Math.max(0, worktreeCacheSize);
	}

	/** 创建/删除隔离工作区的超时时间（毫秒）。 */
	public int getWorktreeTimeoutMs() {
		return Math.max(5000, Math.min(300000, worktreeTimeoutMs));
	}

	/** 设置隔离工作区操作超时；夹到 5 秒到 5 分钟之间。 */
	public void setWorktreeTimeoutMs(int worktreeTimeoutMs) {
		this.worktreeTimeoutMs = Math.max(5000, Math.min(300000, worktreeTimeoutMs));
	}

	/** 创建子agent 时是否 fetch 项目最新代码。 */
	public boolean isFetchLatest() {
		return fetchLatest;
	}

	/** 设置创建子agent 时是否 fetch 最新代码。 */
	public void setFetchLatest(boolean fetchLatest) {
		this.fetchLatest = fetchLatest;
	}

	/** fetch 超时时间（毫秒）。 */
	public int getFetchTimeoutMs() {
		return Math.max(5000, Math.min(300000, fetchTimeoutMs));
	}

	/** 设置 fetch 超时；夹到 5 秒到 5 分钟之间。 */
	public void setFetchTimeoutMs(int fetchTimeoutMs) {
		this.fetchTimeoutMs = Math.max(5000, Math.min(300000, fetchTimeoutMs));
	}

	/** 自动 clone 的根目录；未配置时用工作区父目录。 */
	public File getCloneRoot() {
		if (cloneRoot != null) {
			return cloneRoot.getAbsoluteFile();
		}
		File parent = workspace.getAbsoluteFile().getParentFile();
		return (parent == null ? new File(".") : parent).getAbsoluteFile();
	}

	/** 设置自动 clone 的根目录；null 恢复默认。 */
	public void setCloneRoot(File cloneRoot) {
		this.cloneRoot = cloneRoot == null ? null : cloneRoot.getAbsoluteFile();
	}

	/** 首次 clone 的超时时间（毫秒）。 */
	public int getCloneTimeoutMs() {
		return Math.max(5000, Math.min(900000, cloneTimeoutMs));
	}

	/** 设置 clone 超时；夹到 5 秒到 15 分钟之间。 */
	public void setCloneTimeoutMs(int cloneTimeoutMs) {
		this.cloneTimeoutMs = Math.max(5000, Math.min(900000, cloneTimeoutMs));
	}

	/** 子agent 多少天没有活动后自动归档；0 表示不自动归档。 */
	public int getAutoArchiveDays() {
		return Math.max(0, Math.min(365, autoArchiveDays));
	}

	/** 设置自动归档天数；0 表示关闭。 */
	public void setAutoArchiveDays(int autoArchiveDays) {
		this.autoArchiveDays = Math.max(0, Math.min(365, autoArchiveDays));
	}

	/**
	 * 复制配置，只替换工作区。
	 * <p>
	 * 用于隔离子会话：模型、上限、提示词全部沿用，系统提示词里的旧工作区路径替换成新路径；
	 * 工作区根目录固定在原配置的值，避免在 worktree 里再套一层缓存目录。
	 * </p>
	 *
	 * @param newWorkspace 新工作区
	 * @return 新配置
	 */
	public CodeExploreConfig copyForWorkspace(File newWorkspace) {
		CodeExploreConfig copy = new CodeExploreConfig(newWorkspace);
		copy.modelHint = modelHint;
		copy.description = description;
		copy.mountRoot = mountRoot;
		copy.maxToolRounds = maxToolRounds;
		copy.readDefaultLimit = readDefaultLimit;
		copy.readMaxLimit = readMaxLimit;
		copy.readMaxLineChars = readMaxLineChars;
		copy.readMaxBytes = readMaxBytes;
		copy.globMaxResults = globMaxResults;
		copy.grepMaxMatches = grepMaxMatches;
		copy.grepMaxLineChars = grepMaxLineChars;
		copy.grepMaxFileBytes = grepMaxFileBytes;
		copy.maxSessions = maxSessions;
		copy.transcriptMaxChars = transcriptMaxChars;
		copy.eventMaxCount = eventMaxCount;
		copy.eventMaxChars = eventMaxChars;
		copy.gitTimeoutMs = gitTimeoutMs;
		copy.gitMaxOutputChars = gitMaxOutputChars;
		copy.worktreeRoot = getWorktreeRoot();
		copy.maxWorktrees = maxWorktrees;
		copy.worktreeCacheSize = worktreeCacheSize;
		copy.worktreeTimeoutMs = worktreeTimeoutMs;
		copy.fetchLatest = fetchLatest;
		copy.fetchTimeoutMs = fetchTimeoutMs;
		copy.cloneTimeoutMs = cloneTimeoutMs;
		copy.cloneRoot = cloneRoot;
		copy.autoArchiveDays = autoArchiveDays;
		copy.extraProjects.addAll(extraProjects);
		// 默认提示词由构造器按新路径生成；自定义提示词只替换其中的旧路径
		if (!systemPrompt.equals(defaultSystemPrompt(workspace))) {
			copy.systemPrompt = systemPrompt.replace(workspace.getAbsolutePath(),
					newWorkspace == null ? workspace.getAbsolutePath() : newWorkspace.getAbsolutePath());
		}
		return copy;
	}

	private static int clamp(int value, int min, int max) {
		return Math.max(min, Math.min(max, value));
	}
}
