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
package com.khjxiaogu.aiwuxia.utils;

import java.io.File;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * 管理页访问名单（管理员 uid 白名单）。
 * <p>
 * 统计页等管理入口只对名单内的用户开放。名单有两个来源，同时生效、取并集：
 * </p>
 * <ol>
 * <li>系统属性 {@code -DadminUid=uid1,uid2}（也兼容 {@code -Dadmin_uid=...}），逗号、分号或空白分隔；</li>
 * <li>数据目录下的 {@code save/config/admin.json}。</li>
 * </ol>
 * <p>
 * 配置文件支持以下任一写法（多个键同时存在时会全部并入名单，列表元素会再次按分隔符拆分）：
 * </p>
 *
 * <pre>
 * { "uids": ["123", "456"] }
 * { "adminUid": "123,456" }
 * { "adminUids": ["123", "456"] }
 * [ "123", "456" ]
 * </pre>
 * <p>
 * 两个来源都为空时按“未配置管理员”处理：所有管理页一律拒绝访问，避免误把管理入口暴露给所有人。
 * </p>
 */
public final class AdminConfig {

	/** 管理员名单的系统属性名。 */
	public static final String PROPERTY = "adminUid";
	/** 兼容属性名（下划线写法）。 */
	public static final String LEGACY_PROPERTY = "admin_uid";
	/** 配置文件相对 {@code config} 目录的文件名。 */
	public static final String FILE_NAME = "admin.json";
	/** 配置文件里可用的键名（全部存在的键都会并入名单）。 */
	private static final String[] FILE_KEYS = { "uids", "admins", "adminUids", "adminUid", "admin_uid", "uid" };
	/** 名单分隔符：英文/中文逗号、分号与空白。 */
	private static final String SPLIT_REGEX = "[,，;；\\s]+";

	/** 已解析的配置文件；文件变化（路径、修改时间或大小）后重新解析。 */
	private static volatile File cachedFile;
	private static volatile long cachedModified = Long.MIN_VALUE;
	private static volatile long cachedSize = Long.MIN_VALUE;
	/** 已解析的名单（只读）。 */
	private static volatile Set<String> cachedUids = Collections.emptySet();

	private AdminConfig() {
	}

	/**
	 * 判断是否为管理员。
	 *
	 * @param dataFolder 数据目录（通常是 {@code save}），可为 null
	 * @param uid        待校验的 uid
	 * @return 在管理员名单内返回 true；名单为空或 uid 为空返回 false
	 */
	public static boolean isAdmin(File dataFolder, String uid) {
		if (uid == null) {
			return false;
		}
		String value = uid.trim();
		if (value.isEmpty()) {
			return false;
		}
		return admins(dataFolder).contains(value);
	}

	/**
	 * 读取生效的管理员 uid 名单（系统属性与配置文件取并集）。
	 *
	 * @param dataFolder 数据目录（通常是 {@code save}），可为 null
	 * @return 只读名单；没有配置时为空集合
	 */
	public static Set<String> admins(File dataFolder) {
		Set<String> result = new LinkedHashSet<>(fileAdmins(dataFolder));
		collect(System.getProperty(PROPERTY), result);
		collect(System.getProperty(LEGACY_PROPERTY), result);
		return Collections.unmodifiableSet(result);
	}

	/**
	 * 读取配置文件里的管理员名单；文件未变化时直接复用缓存。
	 *
	 * @param dataFolder 数据目录，可为 null
	 * @return 只读名单
	 */
	private static Set<String> fileAdmins(File dataFolder) {
		if (dataFolder == null) {
			return Collections.emptySet();
		}
		File file = ConfigPaths.admin(dataFolder);
		synchronized (AdminConfig.class) {
			if (cachedFile != null && cachedFile.equals(file)
					&& cachedModified == file.lastModified() && cachedSize == file.length()) {
				return cachedUids;
			}
			Set<String> parsed = parseFile(file);
			cachedFile = file;
			cachedModified = file.lastModified();
			cachedSize = file.length();
			cachedUids = parsed;
			return parsed;
		}
	}

	/** 解析配置文件；文件不存在或读取失败时返回空集合。 */
	private static Set<String> parseFile(File file) {
		Set<String> result = new LinkedHashSet<>();
		if (file == null || !file.isFile()) {
			return Collections.unmodifiableSet(result);
		}
		try {
			JsonElement root = JsonParser.parseString(FileUtil.readString(file));
			if (root.isJsonObject()) {
				JsonObject object = root.getAsJsonObject();
				for (String key : FILE_KEYS) {
					if (object.has(key)) {
						collect(object.get(key), result);
					}
				}
			} else {
				collect(root, result);
			}
		} catch (Throwable t) {
			System.err.println("[AdminConfig] 管理员名单读取失败：" + file.getPath() + "，" + t);
			result.clear();
		}
		return Collections.unmodifiableSet(result);
	}

	/** 收集任意 JSON 形态里的 uid：字符串按分隔符再拆，数组递归。 */
	private static void collect(JsonElement element, Set<String> result) {
		if (element == null || element.isJsonNull()) {
			return;
		}
		if (element.isJsonPrimitive()) {
			collect(element.getAsString(), result);
			return;
		}
		if (element.isJsonArray()) {
			for (JsonElement item : element.getAsJsonArray()) {
				collect(item, result);
			}
		}
	}

	/** 按分隔符收集字符串里的 uid。 */
	private static void collect(String raw, Set<String> result) {
		if (raw == null) {
			return;
		}
		for (String part : raw.split(SPLIT_REGEX)) {
			String uid = part.trim();
			if (!uid.isEmpty()) {
				result.add(uid);
			}
		}
	}
}
