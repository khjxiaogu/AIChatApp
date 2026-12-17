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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.llm.ToolData;
import com.khjxiaogu.aiwuxia.utils.JsonConfig;

/**
 * 代码探索子agent的只读文件工具：{@code read}、{@code grep}、{@code glob}。
 * <p>
 * 路径是普通 Unix 路径：{@code /workspace/<项目名>/...}（mountRoot 可配置）。不同项目可以在
 * 会话里自由切换；第一次访问某个项目时由 {@link CodeExploreProjectAccess} 负责 clone/fetch
 * 和 worktree，路径严格限制在对应项目目录内。
 * 语义参考 DeepSeek Harness 的 {@code dsh-tool-fs} 与 {@code dsh-tool-fs-search}：
 * read 带行号、offset/limit 分页；grep 按文件分组返回 {@code Line N: 内容}；glob 按修改时间排序。
 * </p>
 */
public final class CodeExploreFs {

	/** 版本库元数据目录名；搜索时跳过。 */
	private static final Set<String> VCS_DIRS = new HashSet<>(java.util.Arrays.asList(
			".git", ".svn", ".hg", ".bzr", "CVS", "_darcs"));

	private CodeExploreFs() {
	}

	/**
	 * 创建三个只读工具。
	 *
	 * @param access 项目访问表
	 * @return 工具集合
	 */
	public static Collection<ToolData> create(CodeExploreProjectAccess access) {
		CodeExploreConfig config = access.getConfig();
		List<ToolData> tools = new ArrayList<>(3);
		tools.add(readTool(access, config));
		tools.add(grepTool(access, config));
		tools.add(globTool(access, config));
		return tools;
	}

	// ==================== 工具定义 ====================

	private static ToolData readTool(CodeExploreProjectAccess access, CodeExploreConfig config) {
		return new ToolData.Builder("read",
				"读取 UTF-8 文本文件，返回带行号的内容与分页提示。路径是普通绝对路径，"
						+ "例如 /workspace/goumo/src/main/java/Foo.java。"
						+ "offset 从 1 开始；limit 默认 " + config.getReadDefaultLimit() + " 行、最大 "
						+ config.getReadMaxLimit() + " 行。每行超过 " + config.getReadMaxLineChars()
						+ " 字符会截断，单次输出另有 " + config.getReadMaxBytes() + " 字节上限。")
				.putParam("file_path", "文件路径，例如 /workspace/goumo/src/main/java/Foo.java。", "文件路径")
				.putOptionalParam("offset", "起始行号，从 1 开始，默认 1。", "起始行")
				.putOptionalParam("limit", "本次最多返回多少行，默认 " + config.getReadDefaultLimit()
						+ "，最大 " + config.getReadMaxLimit() + "。", "行数")
				.toolText((params, output, context) -> read(access, config, params))
				.build();
	}

	private static ToolData grepTool(CodeExploreProjectAccess access, CodeExploreConfig config) {
		return new ToolData.Builder("grep",
				"用 Java 正则表达式搜索文件内容。path 可以是 /workspace 下的文件或目录；"
						+ "不传 path 时搜索整个 /workspace。结果按文件分组，每条形如 `Line N: 内容`；"
						+ "一次最多返回 " + config.getGrepMaxMatches() + " 条匹配。")
				.putParam("pattern", "要搜索的正则表达式；默认区分大小写。", "正则")
				.putOptionalParam("path", "要搜索的绝对路径或相对 /workspace 的路径；省略时搜索整个 /workspace。", "搜索路径")
				.putOptionalParam("include", "只搜索匹配该 glob 的文件（例如 *.java）；省略时搜索所有文本文件。", "包含模式")
				.toolText((params, output, context) -> grep(access, config, params))
				.build();
	}

	private static ToolData globTool(CodeExploreProjectAccess access, CodeExploreConfig config) {
		return new ToolData.Builder("glob",
				"按路径模式查找文件（只列文件）。path 可以是 /workspace 下的目录；"
						+ "不传 path 时查找整个 /workspace。模式里不含 `/` 时匹配任意深度的文件名；"
						+ "结果按修改时间从新到旧排序，最多返回 " + config.getGlobMaxResults() + " 条。")
				.putParam("pattern", "glob 模式，例如 *.java、**/*.xml、src/**/Foo*.java。", "模式")
				.putOptionalParam("path", "搜索起点（绝对路径或相对 /workspace 的路径）；省略时查找整个 /workspace。", "搜索起点")
				.toolText((params, output, context) -> glob(access, config, params))
				.build();
	}

	// ==================== read ====================

	private static String read(CodeExploreProjectAccess access, CodeExploreConfig config, String params) {
		JsonObject json = json(params);
		String raw = JsonConfig.getNonBlankString(json, "file_path");
		if (raw == null) {
			return "参数错误：缺少 file_path";
		}
		int offset = Math.max(1, JsonConfig.getInt(json, "offset", 1));
		int limit = JsonConfig.getInt(json, "limit", config.getReadDefaultLimit());
		if (limit < 1) {
			limit = 1;
		}
		if (limit > config.getReadMaxLimit()) {
			return "参数错误：limit 不能大于 " + config.getReadMaxLimit();
		}
		CodeExploreProjectAccess.Resolved resolved;
		try {
			resolved = resolveOne(access, raw);
		} catch (IllegalArgumentException ex) {
			return ex.getMessage();
		}
		Path path = resolved.path;
		String virtual = resolved.virtualPath;
		if (!Files.exists(path)) {
			return "cannot read \"" + virtual + "\": not found";
		}
		if (!Files.isRegularFile(path)) {
			return "cannot read \"" + virtual + "\": not a regular file";
		}
		if (isBinary(path)) {
			return "cannot read \"" + virtual + "\": the file content is not a UTF-8 text file";
		}
		StringBuilder out = new StringBuilder();
		out.append("<path>").append(virtual).append("</path>\n");
		out.append("<type>file</type>\n");
		out.append("<content>\n");
		int lineNo = 0;
		int shown = 0;
		long bytes = 0;
		boolean more = false;
		boolean capped = false;
		boolean truncatedLines = false;
		try (BufferedReader reader = new BufferedReader(new InputStreamReader(Files.newInputStream(path),
				StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE)
						.onUnmappableCharacter(CodingErrorAction.REPLACE)))) {
			String line;
			while ((line = reader.readLine()) != null) {
				lineNo++;
				if (lineNo < offset) {
					continue;
				}
				if (shown >= limit) {
					more = true;
					break;
				}
				boolean truncated = line.length() > config.getReadMaxLineChars();
				String display = truncated
						? line.substring(0, config.getReadMaxLineChars()) + " ... (line truncated to "
								+ config.getReadMaxLineChars() + " chars)"
						: line;
				if (truncated) {
					truncatedLines = true;
				}
				long lineBytes = (display + "\n").getBytes(StandardCharsets.UTF_8).length;
				if (shown > 0 && bytes + lineBytes > config.getReadMaxBytes()) {
					more = true;
					capped = true;
					break;
				}
				out.append(lineNo).append(": ").append(display).append('\n');
				shown++;
				bytes += lineBytes;
			}
		} catch (IOException ex) {
			return "读取失败：" + message(ex);
		}
		out.append("</content>\n");
		if (shown == 0) {
			if (lineNo > 0 && offset > lineNo) {
				return "offset " + offset + " is out of range for \"" + virtual + "\" (" + lineNo + " lines)";
			}
			out.append("（空文件）\n");
			out.append("（文件结束，共 0 行）");
		} else if (capped) {
			out.append("（输出达到 ").append(config.getReadMaxBytes()).append(" 字节上限，显示第 ")
					.append(offset).append('-').append(offset + shown - 1).append(" 行；用 offset=")
					.append(offset + shown).append(" 继续）");
		} else if (more) {
			out.append("（显示第 ").append(offset).append('-').append(offset + shown - 1)
					.append(" 行；用 offset=").append(offset + shown).append(" 继续）");
		} else {
			out.append("（文件结束，共 ").append(lineNo).append(" 行）");
		}
		if (truncatedLines) {
			out.append("\n（部分行超过 ").append(config.getReadMaxLineChars()).append(" 字符，已截断）");
		}
		return out.toString();
	}

	// ==================== grep ====================

	private static String grep(CodeExploreProjectAccess access, CodeExploreConfig config, String params) {
		JsonObject json = json(params);
		String patternText = JsonConfig.getNonBlankString(json, "pattern");
		if (patternText == null) {
			return "参数错误：缺少 pattern";
		}
		Pattern pattern;
		try {
			pattern = Pattern.compile(patternText);
		} catch (PatternSyntaxException ex) {
			return "正则表达式无效：" + ex.getDescription();
		}
		String includeText = JsonConfig.getNonBlankString(json, "include");
		GlobMatcher include = null;
		if (includeText != null) {
			String trimmed = includeText.trim();
			if (trimmed.contains(",") || trimmed.startsWith("!") || trimmed.startsWith("-")) {
				return "参数错误：include 只接受单个正向 glob（不能包含逗号或 !/- 否定前缀）";
			}
			try {
				include = new GlobMatcher(trimmed);
			} catch (RuntimeException ex) {
				return "参数错误：include 模式无效：" + message(ex);
			}
		}
		String pathText = JsonConfig.getNonBlankString(json, "path");
		SearchPlan plan;
		try {
			plan = plan(access, pathText);
		} catch (IllegalArgumentException ex) {
			return ex.getMessage();
		}
		List<Hit> hits = new ArrayList<>();
		int scanned = 0;
		boolean truncated = false;
		for (SearchRoot root : plan.roots) {
			if (!Files.exists(root.base)) {
				continue;
			}
			List<Path> files = new ArrayList<>();
			try {
				if (Files.isRegularFile(root.base)) {
					files.add(root.base);
				} else if (Files.isDirectory(root.base)) {
					walkFiles(root.base, files);
				} else {
					continue;
				}
			} catch (IOException ex) {
				continue;
			}
			Collections.sort(files, new Comparator<Path>() {
				@Override
				public int compare(Path a, Path b) {
					return a.toString().compareTo(b.toString());
				}
			});
			for (Path file : files) {
				String relative = relative(root.workspace.root, file);
				if (include != null && !include.matches(relative, file.getFileName().toString())) {
					continue;
				}
				try {
					if (Files.size(file) > config.getGrepMaxFileBytes()) {
						continue;
					}
				} catch (IOException ignored) {
					continue;
				}
				if (isBinary(file)) {
					continue;
				}
				scanned++;
				int lineNo = 0;
				try (BufferedReader reader = new BufferedReader(new InputStreamReader(Files.newInputStream(file),
						StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE)
								.onUnmappableCharacter(CodingErrorAction.REPLACE)))) {
					String line;
					while ((line = reader.readLine()) != null) {
						lineNo++;
						if (!pattern.matcher(line).find()) {
							continue;
						}
						String preview = line.length() > config.getGrepMaxLineChars()
								? line.substring(0, config.getGrepMaxLineChars()) + " ..."
								: line;
						hits.add(new Hit(root.workspace, file, lineNo, preview));
						if (hits.size() >= config.getGrepMaxMatches()) {
							truncated = true;
							break;
						}
					}
				} catch (IOException ignored) {
					// 单个文件读失败不影响其余文件
				}
				if (truncated) {
					break;
				}
			}
			if (truncated) {
				break;
			}
		}
		if (hits.isEmpty()) {
			StringBuilder text = new StringBuilder("没有匹配（已检查 ").append(scanned).append(" 个文本文件）");
			if (plan.warnings.length()!=0) {
				text.append("\n").append(plan.warnings);
			}
			return text.toString();
		}
		StringBuilder out = new StringBuilder();
		out.append("在 ").append(scanned).append(" 个文件里找到 ").append(hits.size()).append(" 条匹配");
		if (truncated) {
			out.append("（只显示前 ").append(config.getGrepMaxMatches()).append(" 条，还有更多未显示）");
		}
		out.append("：\n");
		String currentFile = null;
		for (Hit hit : hits) {
			String label = access.displayPath(hit.workspace, hit.path);
			if (!label.equals(currentFile)) {
				currentFile = label;
				out.append(currentFile).append('\n');
			}
			out.append("  Line ").append(hit.line).append(": ").append(hit.preview).append('\n');
		}
		if (plan.warnings.length()!=0) {
			out.append(plan.warnings);
		}
		return out.toString();
	}

	// ==================== glob ====================

	private static String glob(CodeExploreProjectAccess access, CodeExploreConfig config, String params) {
		JsonObject json = json(params);
		String patternText = JsonConfig.getNonBlankString(json, "pattern");
		if (patternText == null) {
			return "参数错误：缺少 pattern";
		}
		GlobMatcher matcher;
		try {
			matcher = new GlobMatcher(patternText);
		} catch (RuntimeException ex) {
			return "参数错误：glob 模式无效：" + message(ex);
		}
		String pathText = JsonConfig.getNonBlankString(json, "path");
		SearchPlan plan;
		try {
			plan = plan(access, pathText);
		} catch (IllegalArgumentException ex) {
			return ex.getMessage();
		}
		List<GlobHit> matches = new ArrayList<>();
		Set<String> seen = new HashSet<>();
		for (SearchRoot root : plan.roots) {
			if (!Files.isDirectory(root.base)) {
				continue;
			}
			List<Path> files = new ArrayList<>();
			try {
				walkFiles(root.base, files);
			} catch (IOException ex) {
				continue;
			}
			for (Path file : files) {
				String absolute = file.toAbsolutePath().normalize().toString();
				if (!seen.add(absolute)) {
					continue;
				}
				String relToBase = root.base.relativize(file).toString().replace('\\', '/');
				if (matcher.matches(relToBase, file.getFileName().toString())) {
					matches.add(new GlobHit(root.workspace, file));
				}
			}
		}
		Collections.sort(matches, new Comparator<GlobHit>() {
			@Override
			public int compare(GlobHit a, GlobHit b) {
				long ta = lastModified(a.path);
				long tb = lastModified(b.path);
				if (ta != tb) {
					return ta > tb ? -1 : 1;
				}
				return a.path.toString().compareTo(b.path.toString());
			}
		});
		if (matches.isEmpty()) {
			String text = "没有找到匹配的文件";
			return plan.warnings.length()==0 ? text : text + "\n" + plan.warnings;
		}
		boolean truncated = matches.size() > config.getGlobMaxResults();
		int shown = Math.min(matches.size(), config.getGlobMaxResults());
		StringBuilder out = new StringBuilder();
		out.append("找到 ").append(matches.size()).append(" 个文件（按修改时间从新到旧");
		if (truncated) {
			out.append("，只显示前 ").append(shown).append(" 条");
		}
		out.append("）：\n");
		for (int i = 0; i < shown; i++) {
			GlobHit hit = matches.get(i);
			out.append(access.displayPath(hit.workspace, hit.path)).append('\n');
		}
		if (plan.warnings.length()!=0) {
			out.append(plan.warnings);
		}
		return out.toString();
	}

	// ==================== 搜索计划 ====================

	/** 解析 path：给了就只搜该路径；没给就搜整个 /workspace。 */
	private static SearchPlan plan(CodeExploreProjectAccess access, String pathText) {
		SearchPlan plan = new SearchPlan();
		if (pathText != null && !pathText.trim().isEmpty()) {
			CodeExploreProjectAccess.Resolved resolved = access.resolve(pathText);
			if (resolved == null) {
				throw new IllegalArgumentException("路径要指向 " + access.getConfig().getMountRoot()
						+ "/<目录>/...：" + pathText);
			}
			plan.roots.add(new SearchRoot(resolved.workspace, resolved.path));
			return plan;
		}
		for (CodeExploreConfig.Project project : access.projects()) {
			try {
				CodeExploreProjectAccess.Workspace workspace = access.ensure(project.getName());
				plan.roots.add(new SearchRoot(workspace, workspace.root));
			} catch (RuntimeException ex) {
				plan.warnings.append("- ").append(project.getName()).append(" 不可用：")
						.append(ex.getMessage()).append('\n');
			}
		}
		return plan;
	}

	private static CodeExploreProjectAccess.Resolved resolveOne(CodeExploreProjectAccess access, String path) {
		CodeExploreProjectAccess.Resolved resolved = access.resolve(path);
		if (resolved == null) {
			throw new IllegalArgumentException("路径要指向 " + access.getConfig().getMountRoot()
					+ "/<目录>/...：" + path);
		}
		return resolved;
	}

	// ==================== 路径与文件遍历 ====================

	private static String relative(Path root, Path file) {
		Path normalized = file.toAbsolutePath().normalize();
		try {
			return root.relativize(normalized).toString().replace('\\', '/');
		} catch (IllegalArgumentException ex) {
			return normalized.toString().replace('\\', '/');
		}
	}

	/** 递归收集普通文件，跳过版本库目录。 */
	private static void walkFiles(Path base, final List<Path> out) throws IOException {
		Files.walkFileTree(base, new SimpleFileVisitor<Path>() {
			@Override
			public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
				if (!dir.equals(base) && isVcsDir(dir.getFileName().toString())) {
					return FileVisitResult.SKIP_SUBTREE;
				}
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
				if (Files.isRegularFile(file)) {
					out.add(file);
				}
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFileFailed(Path file, IOException exc) {
				return FileVisitResult.CONTINUE;
			}
		});
	}

	/** 名称是否版本库元数据目录。 */
	private static boolean isVcsDir(String name) {
		return name != null && VCS_DIRS.contains(name.toLowerCase(Locale.ROOT))
				|| name != null && VCS_DIRS.contains(name);
	}

	/** 快速判断二进制：前 8KB 出现 NUL 字节即视为非文本。 */
	private static boolean isBinary(Path file) {
		try (InputStream in = Files.newInputStream(file)) {
			byte[] buffer = new byte[8192];
			int read = in.read(buffer);
			for (int i = 0; i < read; i++) {
				if (buffer[i] == 0) {
					return true;
				}
			}
		} catch (IOException ignored) {
			return true;
		}
		return false;
	}

	private static long lastModified(Path file) {
		try {
			return Files.getLastModifiedTime(file).toMillis();
		} catch (IOException ignored) {
			return 0;
		}
	}

	// ==================== glob 匹配 ====================

	/**
	 * 一个 glob 模式。
	 * <p>模式里不含 `/` 时只匹配文件名（任意深度）；含 `/` 时匹配相对路径。</p>
	 */
	private static final class GlobMatcher {
		private final Pattern regex;
		private final boolean basenameOnly;

		GlobMatcher(String glob) {
			String normalized = glob == null ? "" : glob.trim().replace('\\', '/');
			while (normalized.startsWith("./")) {
				normalized = normalized.substring(2);
			}
			while (normalized.startsWith("/")) {
				normalized = normalized.substring(1);
			}
			if (normalized.isEmpty()) {
				throw new IllegalArgumentException("glob 模式不能为空");
			}
			this.basenameOnly = !normalized.contains("/");
			this.regex = Pattern.compile(toRegex(normalized));
		}

		boolean matches(String relativePath, String fileName) {
			if (fileName == null) {
				fileName = "";
			}
			String target = basenameOnly ? fileName : relativePath;
			return regex.matcher(target).matches();
		}

		private static String toRegex(String glob) {
			StringBuilder re = new StringBuilder("^");
			int i = 0;
			int n = glob.length();
			while (i < n) {
				char c = glob.charAt(i);
				if (c == '*') {
					boolean doubleStar = i + 1 < n && glob.charAt(i + 1) == '*';
					if (doubleStar) {
						i += 2;
						if (i < n && glob.charAt(i) == '/') {
							i++;
							re.append("(?:.*/)?");
						} else {
							re.append(".*");
						}
					} else {
						i++;
						re.append("[^/]*");
					}
				} else if (c == '?') {
					i++;
					re.append("[^/]");
				} else if (c == '[') {
					int close = glob.indexOf(']', i + 1);
					if (close < 0) {
						re.append("\\[");
						i++;
						continue;
					}
					String cls = glob.substring(i + 1, close);
					if (cls.startsWith("!")) {
						cls = "^" + cls.substring(1);
					}
					re.append('[').append(cls.replace("\\", "\\\\")).append(']');
					i = close + 1;
				} else if (c == '{') {
					int close = glob.indexOf('}', i + 1);
					if (close < 0) {
						re.append("\\{");
						i++;
						continue;
					}
					String[] parts = glob.substring(i + 1, close).split(",");
					re.append("(?:");
					for (int k = 0; k < parts.length; k++) {
						if (k > 0) {
							re.append('|');
						}
						re.append(Pattern.quote(parts[k]));
					}
					re.append(')');
					i = close + 1;
				} else {
					re.append(Pattern.quote(String.valueOf(c)));
					i++;
				}
			}
			re.append('$');
			return re.toString();
		}
	}

	/** 一条 grep 命中。 */
	private static final class Hit {
		final CodeExploreProjectAccess.Workspace workspace;
		final Path path;
		final int line;
		final String preview;

		Hit(CodeExploreProjectAccess.Workspace workspace, Path path, int line, String preview) {
			this.workspace = workspace;
			this.path = path;
			this.line = line;
			this.preview = preview;
		}
	}

	/** 一条 glob 命中。 */
	private static final class GlobHit {
		final CodeExploreProjectAccess.Workspace workspace;
		final Path path;

		GlobHit(CodeExploreProjectAccess.Workspace workspace, Path path) {
			this.workspace = workspace;
			this.path = path;
		}
	}

	/** 一次搜索的根目录。 */
	private static final class SearchRoot {
		final CodeExploreProjectAccess.Workspace workspace;
		final Path base;

		SearchRoot(CodeExploreProjectAccess.Workspace workspace, Path base) {
			this.workspace = workspace;
			this.base = base;
		}
	}

	/** 搜索计划。 */
	private static final class SearchPlan {
		final List<SearchRoot> roots = new ArrayList<>();
		final StringBuilder warnings = new StringBuilder();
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
