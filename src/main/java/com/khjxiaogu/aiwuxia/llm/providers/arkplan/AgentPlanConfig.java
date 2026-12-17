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
package com.khjxiaogu.aiwuxia.llm.providers.arkplan;

import java.io.File;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.utils.ConfigPaths;
import com.khjxiaogu.aiwuxia.utils.FileUtil;
import com.khjxiaogu.webserver.loging.SimpleLogger;

/**
 * Agent Plan 套餐配置（{@code save/config/agent-plan.json}）。
 * <p>
 * 控制套餐提供商是否提供 <b>Seed 系列以外</b>的模型（目前是套餐里的 DeepSeek V4 系列：
 * {@code volces/ds4.1flash}、{@code volces/ds4.1flash-economy}、{@code volces/ds4pro}）：
 * </p>
 * <pre>
 * {
 *   "allowNonSeedModels": false
 * }
 * </pre>
 * <p>
 * 置为 {@code false}（或写 {@code "seedOnly": true}）后，Agent Plan 不再处理这些模型提示，
 * 请求会按路由器顺序落到其它已配置的提供商（例如火山按量调用）；没有其它提供商时按
 * 「找不到可用模型」失败，而不会被套餐悄悄换成 Seed 模型。
 * </p>
 * <p>
 * 文件不存在或解析失败时保持原行为（允许非 Seed 模型）；改完执行一次应用 reload 即生效。
 * </p>
 */
public final class AgentPlanConfig {

	private static final String DEFAULT_FOLDER = "save";
	private static final SimpleLogger logger = new SimpleLogger("Agent Plan配置");

	/** 是否允许套餐提供非 Seed 模型（默认允许，保持原行为）。 */
	private static volatile boolean allowNonSeedModels = true;
	/** 是否已经读取过配置；未经过 AIChatService 的进程在首次使用时按默认目录懒加载。 */
	private static volatile boolean loaded = false;

	private AgentPlanConfig() {
	}

	/**
	 * 读取或重载套餐配置。
	 *
	 * @param dataFolder 数据目录（{@code save}）
	 */
	public static synchronized void load(File dataFolder) {
		File file = ConfigPaths.agentPlan(dataFolder == null ? new File(DEFAULT_FOLDER) : dataFolder);
		boolean allow = true;
		if (file.isFile()) {
			try {
				JsonObject jo = JsonParser.parseString(FileUtil.readString(file)).getAsJsonObject();
				if (jo.has("allowNonSeedModels")) {
					allow = readBoolean(jo.get("allowNonSeedModels"), true);
				} else if (jo.has("seedOnly")) {
					allow = !readBoolean(jo.get("seedOnly"), false);
				}
			} catch (RuntimeException | java.io.IOException ex) {
				logger.warning("Agent Plan 配置解析失败，保持默认（允许非 Seed 模型）：" + ex.getMessage());
				allow = true;
			}
		}
		allowNonSeedModels = allow;
		loaded = true;
		if (!allow) {
			logger.info("已禁用 Agent Plan 的非 Seed 模型（DeepSeek V4 系列）；"
					+ "这些模型提示将交给其它已配置的提供商");
		}
	}

	/**
	 * 套餐是否允许提供 Seed 系列以外的模型。
	 *
	 * @return 允许时返回 true；未配置时返回 true
	 */
	public static boolean allowsNonSeedModels() {
		ensureLoaded();
		return allowNonSeedModels;
	}

	private static boolean readBoolean(JsonElement value, boolean fallback) {
		if (value == null || value.isJsonNull()) {
			return fallback;
		}
		if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()) {
			return value.getAsBoolean();
		}
		String text = value.getAsString().trim();
		if ("true".equalsIgnoreCase(text) || "1".equals(text) || "yes".equalsIgnoreCase(text)
				|| "on".equalsIgnoreCase(text)) {
			return true;
		}
		if ("false".equalsIgnoreCase(text) || "0".equals(text) || "no".equalsIgnoreCase(text)
				|| "off".equalsIgnoreCase(text)) {
			return false;
		}
		logger.warning("Agent Plan 配置项取值不是布尔值（" + value + "），使用默认值 " + fallback);
		return fallback;
	}

	private static void ensureLoaded() {
		if (!loaded) {
			load(new File(DEFAULT_FOLDER));
		}
	}
}
