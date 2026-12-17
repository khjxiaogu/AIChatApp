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
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.llm.ToolData;
import com.khjxiaogu.aiwuxia.utils.JsonConfig;

/**
 * 代码探索子agent的只读 git 工具。
 * <p>
 * 只提供固定子命令：{@code status}、{@code log}、{@code diff}、{@code show}、{@code blame}、
 * {@code branch}、{@code ls-files}。每条命令都用 {@code path}（普通 Unix 路径，例如
 * {@code /workspace/goumo/src}）定位仓库，并在对应项目的 worktree/目录内执行；路径越界直接拒绝。
 * 所有参数以 argv 数组传入（不经过 shell），引用与路径都先做
 * 白名单校验；命令行固定带 {@code --no-pager}，diff/show 额外关闭外部 diff 与 textconv，
 * 环境里设置 {@code GIT_OPTIONAL_LOCKS=0} 与 {@code GIT_TERMINAL_PROMPT=0}，因此不会刷新索引、
 * 不会弹认证、不会执行仓库配置里的外部程序。
 * </p>
 * <p>
 * 每次调用都有超时和输出字符上限；超时或输出超限会强制结束 git 进程并返回可读的提示。
 * 任何提交、切换分支、fetch/pull/push 之类的写操作都不在这些工具的能力范围内。
 * </p>
 */
public final class CodeExploreGit {

	/** 引用白名单：允许常见的 commit/branch/tag/range 写法，但禁止以 - 开头的选项注入。 */
	private static final Pattern SAFE_REF = Pattern.compile("[0-9A-Za-z_./~^@{}:-]+");

	private CodeExploreGit() {
	}

	/**
	 * 创建只读 git 工具。
	 *
	 * @param access 项目访问表
	 * @return 工具集合
	 */
	public static Collection<ToolData> create(CodeExploreProjectAccess access) {
		CodeExploreConfig config = access.getConfig();
		List<ToolData> tools = new ArrayList<>(7);
		tools.add(statusTool(access, config));
		tools.add(logTool(access, config));
		tools.add(diffTool(access, config));
		tools.add(showTool(access, config));
		tools.add(blameTool(access, config));
		tools.add(branchesTool(access, config));
		tools.add(lsFilesTool(access, config));
		return tools;
	}

	// ==================== 工具定义 ====================

	private static ToolData statusTool(CodeExploreProjectAccess access, CodeExploreConfig config) {
		return new ToolData.Builder("git_status",
				"查看当前工作区/暂存区状态（git status --short --branch --untracked-files=all）。"
						+ "只读，不会修改索引或工作区。path 指向项目内文件或目录，例如 /workspace/goumo。")
				.putParam("path", "项目内文件或目录路径，例如 /workspace/goumo；不能越出 /workspace。", "路径")
				.toolText((params, output, context) -> status(access, config, params))
				.build();
	}

	private static ToolData logTool(CodeExploreProjectAccess access, CodeExploreConfig config) {
		return new ToolData.Builder("git_log",
				"查看提交历史（git log），默认最近 20 条，按时间从新到旧。"
						+ "返回 `短id 日期 作者 标题`；可只看某个文件/目录，可选 stat 附带改动统计。只读。")
				.putOptionalParam("max_count", "最多返回多少条，默认 20，最大 200。", "条数")
				.putOptionalParam("ref", "从哪个提交/分支开始看，默认 HEAD；支持 HEAD~3、main、v1.0 等。", "引用")
				.putParam("path", "项目内文件或目录路径，例如 /workspace/goumo；用于定位仓库。", "路径")
				.putOptionalParam("stat", "是否附带每个提交的改动统计，默认 false。", "改动统计")
				.toolText((params, output, context) -> log(access, config, params))
				.build();
	}

	private static ToolData diffTool(CodeExploreProjectAccess access, CodeExploreConfig config) {
		return new ToolData.Builder("git_diff",
				"查看差异（git diff）：默认工作区未暂存的改动；staged=true 看已暂存改动；"
						+ "传 ref 看该引用与工作区之间的差异，ref 也可以写 A..B 范围。"
						+ "path 指向项目内文件/目录（例如 /workspace/goumo），stat=true 只看统计，"
						+ "context 控制上下文行数。只读。")
				.putOptionalParam("ref", "要比较的引用，例如 HEAD、HEAD~1、main、v1.0..HEAD；省略表示工作区。", "引用")
				.putOptionalParam("staged", "是否看已暂存的改动，默认 false。", "已暂存")
				.putParam("path", "项目内文件或目录路径，例如 /workspace/goumo；用于定位仓库。", "路径")
				.putOptionalParam("stat", "是否只显示改动统计，默认 false。", "统计")
				.putOptionalParam("context", "上下文行数 0-20；省略用 git 默认值。", "上下文行数")
				.toolText((params, output, context) -> diff(access, config, params))
				.build();
	}

	private static ToolData showTool(CodeExploreProjectAccess access, CodeExploreConfig config) {
		return new ToolData.Builder("git_show",
				"查看某个提交/标签/分支的详情与 diff（git show）；也可以传 path 查看该引用下"
						+ "某个文件的内容。stat=true 时附带改动统计。只读。")
				.putParam("ref", "要查看的引用，例如 HEAD、HEAD~2、main、v1.0；必填。", "引用")
				.putParam("path", "项目内文件或目录路径，例如 /workspace/goumo；用于定位仓库。", "路径")
				.putOptionalParam("stat", "是否附带改动统计，默认 false。", "改动统计")
				.toolText((params, output, context) -> show(access, config, params))
				.build();
	}

	private static ToolData blameTool(CodeExploreProjectAccess access, CodeExploreConfig config) {
		return new ToolData.Builder("git_blame",
				"逐行查看某个文件的最后修改提交、作者与时间（git blame）。"
						+ "可选 start/end 限定行范围；不传时看整个文件（输出仍受字符上限约束）。只读。")
				.putParam("file_path", "要 blame 的文件路径，例如 /workspace/goumo/src/Foo.java。", "文件路径")
				.putOptionalParam("start", "起始行号，从 1 开始。", "起始行")
				.putOptionalParam("end", "结束行号；省略时按 start 往后 200 行。", "结束行")
				.toolText((params, output, context) -> blame(access, config, params))
				.build();
	}

	private static ToolData branchesTool(CodeExploreProjectAccess access, CodeExploreConfig config) {
		return new ToolData.Builder("git_branches",
				"列出本地与远程分支及各自最新提交（git branch --all --verbose --no-abbrev）。只读。")
				.putParam("path", "项目内文件或目录路径，例如 /workspace/goumo；用于定位仓库。", "路径")
				.toolText((params, output, context) -> branches(access, config, params))
				.build();
	}

	private static ToolData lsFilesTool(CodeExploreProjectAccess access, CodeExploreConfig config) {
		return new ToolData.Builder("git_ls_files",
				"列出 git 跟踪的文件（git ls-files）；untracked=true 时同时列出未跟踪文件。"
						+ "path 指向项目内文件或目录（例如 /workspace/goumo）。只读，适合快速了解仓库结构。")
				.putParam("path", "项目内文件或目录路径，例如 /workspace/goumo；用于定位仓库。", "路径")
				.putOptionalParam("untracked", "是否同时列出未跟踪文件，默认 false。", "含未跟踪")
				.toolText((params, output, context) -> lsFiles(access, config, params))
				.build();
	}

	// ==================== 实现 ====================

	private static String status(CodeExploreProjectAccess access, CodeExploreConfig config, String params) {
		JsonObject json = json(params);
		GitTarget target;
		try {
			target = target(access, JsonConfig.getNonBlankString(json, "path"));
		} catch (IllegalArgumentException ex) {
			return ex.getMessage();
		}
		String path = safePath(target.workspace.root, target.path);
		if (target.path != null && path == null) {
			return "参数错误：path 越出项目或不是合法路径";
		}
		List<String> args = new ArrayList<>();
		args.add("status");
		args.add("--short");
		args.add("--branch");
		args.add("--untracked-files=all");
		if (path != null) {
			args.add("--");
			args.add(path);
		}
		return run(config, access, target.workspace, args);
	}

	private static String log(CodeExploreProjectAccess access, CodeExploreConfig config, String params) {
		JsonObject json = json(params);
		GitTarget target;
		try {
			target = target(access, JsonConfig.getNonBlankString(json, "path"));
		} catch (IllegalArgumentException ex) {
			return ex.getMessage();
		}
		int maxCount = JsonConfig.getInt(json, "max_count", 20);
		maxCount = Math.max(1, Math.min(200, maxCount));
		String refText = JsonConfig.getNonBlankString(json, "ref");
		String ref = null;
		if (refText != null) {
			ref = safeRef(refText);
			if (ref == null) {
				return "参数错误：ref 不是合法的 git 引用（不能为空或以 - 开头）";
			}
		}
		String path = safePath(target.workspace.root, target.path);
		if (target.path != null && path == null) {
			return "参数错误：path 越出项目或不是合法路径";
		}
		List<String> args = new ArrayList<>();
		args.add("log");
		args.add("--date=short");
		args.add("--pretty=format:%h %ad %an %s");
		args.add("-n");
		args.add(String.valueOf(maxCount));
		if (JsonConfig.getBool(json, "stat", false)) {
			args.add("--stat");
		}
		if (ref != null) {
			args.add(ref);
		}
		if (path != null) {
			args.add("--");
			args.add(path);
		}
		return run(config, access, target.workspace, args);
	}

	private static String diff(CodeExploreProjectAccess access, CodeExploreConfig config, String params) {
		JsonObject json = json(params);
		GitTarget target;
		try {
			target = target(access, JsonConfig.getNonBlankString(json, "path"));
		} catch (IllegalArgumentException ex) {
			return ex.getMessage();
		}
		String refText = JsonConfig.getNonBlankString(json, "ref");
		String ref = null;
		if (refText != null) {
			ref = safeRef(refText);
			if (ref == null) {
				return "参数错误：ref 不是合法的 git 引用（不能为空或以 - 开头）";
			}
		}
		String path = safePath(target.workspace.root, target.path);
		if (target.path != null && path == null) {
			return "参数错误：path 越出项目或不是合法路径";
		}
		List<String> args = new ArrayList<>();
		args.add("diff");
		args.add("--no-ext-diff");
		args.add("--no-textconv");
		if (JsonConfig.getBool(json, "staged", false)) {
			args.add("--staged");
		}
		if (JsonConfig.getBool(json, "stat", false)) {
			args.add("--stat");
		}
		if (JsonConfig.has(json, "context")) {
			int context = Math.max(0, Math.min(20, JsonConfig.getInt(json, "context", 3)));
			args.add("-U" + context);
		}
		if (ref != null) {
			args.add(ref);
		}
		if (path != null) {
			args.add("--");
			args.add(path);
		}
		return run(config, access, target.workspace, args);
	}

	private static String show(CodeExploreProjectAccess access, CodeExploreConfig config, String params) {
		JsonObject json = json(params);
		GitTarget target;
		try {
			target = target(access, JsonConfig.getNonBlankString(json, "path"));
		} catch (IllegalArgumentException ex) {
			return ex.getMessage();
		}
		String refText = JsonConfig.getNonBlankString(json, "ref");
		if (refText == null) {
			return "参数错误：缺少 ref";
		}
		String ref = safeRef(refText);
		if (ref == null) {
			return "参数错误：ref 不是合法的 git 引用（不能为空或以 - 开头）";
		}
		String path = safePath(target.workspace.root, target.path);
		if (target.path != null && path == null) {
			return "参数错误：path 越出项目或不是合法路径";
		}
		List<String> args = new ArrayList<>();
		args.add("show");
		args.add("--no-ext-diff");
		args.add("--no-textconv");
		if (JsonConfig.getBool(json, "stat", false)) {
			args.add("--stat");
		}
		args.add(ref);
		if (path != null) {
			args.add("--");
			args.add(path);
		}
		return run(config, access, target.workspace, args);
	}

	private static String blame(CodeExploreProjectAccess access, CodeExploreConfig config, String params) {
		JsonObject json = json(params);
		GitTarget target;
		try {
			target = target(access, JsonConfig.getNonBlankString(json, "file_path"));
		} catch (IllegalArgumentException ex) {
			return ex.getMessage();
		}
		String fileText = JsonConfig.getNonBlankString(json, "file_path");
		if (fileText == null) {
			return "参数错误：缺少 file_path";
		}
		String file = safePath(target.workspace.root, target.path);
		if (file == null) {
			return "参数错误：file_path 越出项目或不是合法路径";
		}
		int start = Math.max(0, JsonConfig.getInt(json, "start", 0));
		int end = Math.max(0, JsonConfig.getInt(json, "end", 0));
		List<String> args = new ArrayList<>();
		args.add("blame");
		args.add("--date=short");
		if (start > 0 || end > 0) {
			int from = start > 0 ? start : 1;
			int to = end >= from ? end : from + 199;
			to = Math.min(to, from + 2000);
			args.add("-L");
			args.add(from + "," + to);
		}
		args.add("--");
		args.add(file);
		return run(config, access, target.workspace, args);
	}

	private static String branches(CodeExploreProjectAccess access, CodeExploreConfig config, String params) {
		JsonObject json = json(params);
		GitTarget target;
		try {
			target = target(access, JsonConfig.getNonBlankString(json, "path"));
		} catch (IllegalArgumentException ex) {
			return ex.getMessage();
		}
		List<String> args = new ArrayList<>();
		args.add("branch");
		args.add("--all");
		args.add("--verbose");
		args.add("--no-abbrev");
		return run(config, access, target.workspace, args);
	}

	private static String lsFiles(CodeExploreProjectAccess access, CodeExploreConfig config, String params) {
		JsonObject json = json(params);
		GitTarget target;
		try {
			target = target(access, JsonConfig.getNonBlankString(json, "path"));
		} catch (IllegalArgumentException ex) {
			return ex.getMessage();
		}
		String path = safePath(target.workspace.root, target.path);
		if (target.path != null && path == null) {
			return "参数错误：path 越出项目或不是合法路径";
		}
		List<String> args = new ArrayList<>();
		args.add("ls-files");
		if (JsonConfig.getBool(json, "untracked", false)) {
			args.add("--cached");
			args.add("--others");
			args.add("--exclude-standard");
		}
		if (path != null) {
			args.add("--");
			args.add(path);
		}
		return run(config, access, target.workspace, args);
	}

	// ==================== 进程执行 ====================

	/**
	 * 在工作区根目录执行一条只读 git 命令。
	 * <p>
	 * 读取线程只保留上限内的字符；超限后立即结束进程，避免大 diff 把内存撑爆。主线程负责超时，
	 * 超时后强制结束并返回提示。
	 * </p>
	 *
	 * @param config 配置
	 * @param args   git 子命令与参数（不含 git 本身）
	 * @return 面向模型的输出
	 */
	private static String run(CodeExploreConfig config, CodeExploreProjectAccess access,
			CodeExploreProjectAccess.Workspace workspace, List<String> args) {
		Path root = workspace.root;
		String displayRoot = access.prefix(workspace.project);
		if (!Files.isDirectory(root)) {
			return "git 失败：项目目录不存在：" + displayRoot;
		}
		List<String> command = new ArrayList<>(args.size() + 5);
		command.add("git");
		command.add("--no-pager");
		command.add("-c");
		command.add("core.quotepath=false");
		command.addAll(args);
		ProcessBuilder builder = new ProcessBuilder(command);
		builder.directory(root.toFile());
		builder.redirectErrorStream(true);
		Map<String, String> environment = builder.environment();
		// 只读：不刷新索引、不弹认证、不分页
		environment.put("GIT_OPTIONAL_LOCKS", "0");
		environment.put("GIT_TERMINAL_PROMPT", "0");
		environment.put("GIT_PAGER", "cat");
		Process process;
		try {
			process = builder.start();
		} catch (IOException ex) {
			return "git 失败：无法启动 git（" + message(ex) + "）；请确认本机已安装 git 并在 PATH 中";
		}
		try {
			process.getOutputStream().close();
		} catch (IOException ignored) {
			// 不向 git 写任何输入
		}
		final int limit = config.getGitMaxOutputChars();
		final StringBuilder output = new StringBuilder();
		final boolean[] truncated = new boolean[] { false };
		Thread reader = new Thread(new Runnable() {
			@Override
			public void run() {
				try (Reader in = new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)) {
					char[] buffer = new char[4096];
					int read;
					while ((read = in.read(buffer)) >= 0) {
						if (truncated[0]) {
							continue;
						}
						if (output.length() + read > limit) {
							int keep = Math.max(0, limit - output.length());
							if (keep > 0) {
								output.append(buffer, 0, keep);
							}
							truncated[0] = true;
							try {
								process.destroy();
							} catch (Throwable ignored) {
								// 进程可能已经结束
							}
							continue;
						}
						output.append(buffer, 0, read);
					}
				} catch (IOException ignored) {
					// 进程结束时流关闭属正常现象
				}
			}
		}, "code-explore-git");
		reader.setDaemon(true);
		reader.start();
		boolean finished;
		try {
			finished = process.waitFor(config.getGitTimeoutMs(), TimeUnit.MILLISECONDS);
		} catch (InterruptedException ex) {
			process.destroyForcibly();
			Thread.currentThread().interrupt();
			return "git 被中断";
		}
		if (!finished) {
			process.destroyForcibly();
			try {
				process.waitFor(2, TimeUnit.SECONDS);
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
			return "git 超时（" + config.getGitTimeoutMs() + "ms）：" + head(output.toString(), 2000);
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
		if (text.isEmpty()) {
			text = "(无输出)";
		}
		StringBuilder result = new StringBuilder(text);
		if (truncated[0]) {
			result.append("\n…（输出达到 ").append(limit).append(" 字符上限，已截断；缩小 path/ref/范围后重试）");
		} else if (exit != 0) {
			result.insert(0, "git 失败（exit " + exit + "）：\n");
		}
		return sanitizePaths(result.toString(), root, displayRoot, workspace.project.getPath());
	}

	/**
	 * 把 git 输出里的真实工作树路径替换成对 agent 呈现的路径，避免泄露宿主机目录。
	 */
	private static String sanitizePaths(String text, Path root, String displayRoot, Path realProject) {
		if (text == null || text.isEmpty()) {
			return text == null ? "" : text;
		}
		String absolute = root.toAbsolutePath().normalize().toString();
		String sanitized = text.replace(absolute, displayRoot);
		sanitized = sanitized.replace(absolute.replace('\\', '/'), displayRoot);
		sanitized = sanitized.replace(absolute.replace('/', '\\'), displayRoot);
		// git 错误/警告里也可能出现原始项目目录（例如 worktree 的 .git 指回主仓库）
		if (realProject != null) {
			String projectPath = realProject.toAbsolutePath().normalize().toString();
			sanitized = sanitized.replace(projectPath, displayRoot);
			sanitized = sanitized.replace(projectPath.replace('\\', '/'), displayRoot);
			sanitized = sanitized.replace(projectPath.replace('/', '\\'), displayRoot);
		}
		return sanitized;
	}

	// ==================== 参数校验 ====================

	/**
	 * 用文件/目录路径定位仓库。
	 * <p>路径必须落在 /workspace/&lt;目录&gt; 内；越界、指向根目录或不存在都拒绝。</p>
	 */
	private static GitTarget target(CodeExploreProjectAccess access, String pathText) {
		if (pathText == null || pathText.trim().isEmpty()) {
			throw new IllegalArgumentException("请提供项目内路径，例如 " + access.getConfig().getMountRoot()
					+ "/<目录>/...");
		}
		CodeExploreProjectAccess.Resolved resolved = access.resolve(pathText);
		if (resolved == null) {
			throw new IllegalArgumentException("路径要指向 " + access.getConfig().getMountRoot()
					+ "/<目录>/...：" + pathText);
		}
		String path = relative(resolved.workspace.root, resolved.path);
		return new GitTarget(resolved.workspace, path.isEmpty() ? null : path);
	}

	private static String relative(Path root, Path file) {
		Path normalized = file.toAbsolutePath().normalize();
		try {
			return root.relativize(normalized).toString().replace('\\', '/');
		} catch (IllegalArgumentException ex) {
			return normalized.toString().replace('\\', '/');
		}
	}

	/** git 命令目标。 */
	private static final class GitTarget {
		final CodeExploreProjectAccess.Workspace workspace;
		final String path;

		GitTarget(CodeExploreProjectAccess.Workspace workspace, String path) {
			this.workspace = workspace;
			this.path = path;
		}
	}

	/**
	 * 校验 git 引用，拒绝选项注入。
	 *
	 * @param raw 原始引用
	 * @return 去掉首尾空白后的引用；非法时返回 null
	 */
	static String safeRef(String raw) {
		if (raw == null) {
			return null;
		}
		String ref = raw.trim();
		if (ref.isEmpty() || ref.startsWith("-") || ref.length() > 200) {
			return null;
		}
		return SAFE_REF.matcher(ref).matches() ? ref : null;
	}

	/**
	 * 把路径规范成工作区内的相对路径；越界或非法时返回 null。
	 *
	 * @param config 配置
	 * @param raw    原始路径
	 * @return 相对工作区的路径（统一用 /）；非法时返回 null
	 */
	private static String safePath(Path root, String raw) {
		if (raw == null) {
			return null;
		}
		String text = raw.trim().replace('\\', '/');
		if (text.isEmpty() || text.startsWith("-")) {
			return null;
		}
		Path resolved;
		try {
			resolved = root.resolve(text).normalize();
		} catch (RuntimeException ex) {
			return null;
		}
		if (!resolved.startsWith(root)) {
			return null;
		}
		String relative = root.relativize(resolved).toString().replace('\\', '/');
		return relative.isEmpty() ? null : relative;
	}

	private static String head(String text, int max) {
		if (text == null) {
			return "";
		}
		return text.length() <= max ? text : text.substring(0, max) + "…";
	}

	private static JsonObject json(String params) {
		if (params == null || params.trim().isEmpty()) {
			return new JsonObject();
		}
		try {
			JsonElement element = JsonParser.parseString(params);
			return element != null && element.isJsonObject() ? element.getAsJsonObject() : new JsonObject();
		} catch (RuntimeException ex) {
			return new JsonObject();
		}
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
