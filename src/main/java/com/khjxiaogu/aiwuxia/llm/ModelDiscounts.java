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
package com.khjxiaogu.aiwuxia.llm;

import java.io.File;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Map.Entry;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.utils.ConfigPaths;
import com.khjxiaogu.aiwuxia.utils.FileUtil;
import com.khjxiaogu.webserver.loging.SimpleLogger;

/**
 * 模型折扣配置（{@code save/config/model-discounts.json}）。
 * <p>
 * 折扣是本站对用户的计价口径，需要单独配置，不再写死在代码里：文件内容为
 * “模型提示 → 折扣系数”的映射，系数取 {@code (0, 1]}，{@code 1}（或未配置）表示按原价计费。
 * 例如：
 * </p>
 * <pre>
 * {
 *   "volces/ds4.1flash": 0.7,
 *   "volces/ds4pro": 0.7,
 *   "volces/ds4.1flash-economy": 0.6
 * }
 * </pre>
 * <ul>
 *   <li>键是站点里的<b>模型提示</b>（{@code models} 列表里的完整标识），不是方舟模型 ID；</li>
 *   <li>值可以是小数（{@code 0.7}），也可以写成 {@code "7折"}、{@code "70%"}；</li>
 *   <li>计费时用量记录按当时的系数折算等效 token，并随记录一起保存——之后改配置不会改写历史账单；</li>
 *   <li>改完文件后执行一次应用 reload（或重启服务）即生效，见 {@link #load(File)}。</li>
 * </ul>
 */
public final class ModelDiscounts {

	private static final String DEFAULT_FOLDER = "save";
	private static final SimpleLogger logger = new SimpleLogger("模型折扣");

	/** 模型提示 → 折扣系数（0~1，1 表示原价）。 */
	private static volatile Map<String, Double> factors = Collections.emptyMap();
	/** 是否已经读取过配置；首次使用（例如没有经过 AIChatService 的进程）时按默认目录懒加载。 */
	private static volatile boolean loaded = false;

	private ModelDiscounts() {
	}

	/**
	 * 读取或重载折扣配置。
	 * <p>
	 * 文件不存在、内容为空或整体解析失败时按“没有折扣”（空表）处理；单条取值不合法时只跳过该条。
	 * </p>
	 *
	 * @param dataFolder 数据目录（{@code save}）
	 */
	public static synchronized void load(File dataFolder) {
		File file = ConfigPaths.modelDiscounts(dataFolder == null ? new File(DEFAULT_FOLDER) : dataFolder);
		Map<String, Double> map = new LinkedHashMap<>();
		if (file.isFile()) {
			try {
				JsonObject jo = JsonParser.parseString(FileUtil.readString(file)).getAsJsonObject();
				for (Entry<String, JsonElement> entry : jo.entrySet()) {
					String hint = entry.getKey() == null ? "" : entry.getKey().trim();
					// 允许用 "//" / "#" 开头的键写注释（与站点其它 JSON 配置的习惯一致）
					if (hint.isEmpty() || hint.startsWith("//") || hint.startsWith("#")) {
						continue;
					}
					try {
						double factor = parseFactor(entry.getValue());
						// 写成“大于 0 且不大于 1”而不是“小于等于 0 或大于 1”，
						// 这样 NaN 这类非法数字也会被挡掉（否则会算出 NaN 配额）
						if (!(factor > 0 && factor <= 1)) {
							logger.warning("模型折扣「" + hint + "」的系数应取 (0,1]，当前为「"
									+ entry.getValue() + "」，已忽略");
							continue;
						}
						map.put(hint, factor);
					} catch (RuntimeException ex) {
						logger.warning("模型折扣「" + hint + "」无法解析为数字（" + entry.getValue()
								+ "），已忽略");
					}
				}
			} catch (RuntimeException | java.io.IOException ex) {
				logger.warning("模型折扣配置解析失败，按原价计费：" + ex.getMessage());
				map = new LinkedHashMap<>();
			}
		}
		factors = Collections.unmodifiableMap(map);
		loaded = true;
	}

	/**
	 * 取模型提示对应的折扣系数。
	 *
	 * @param modelHint 模型提示（{@code models} 列表里的完整标识）
	 * @return 折扣系数；未配置时返回 {@code 1}（原价）
	 */
	public static double factor(String modelHint) {
		ensureLoaded();
		if (modelHint == null) {
			return 1d;
		}
		Double factor = factors.get(modelHint.trim());
		return factor == null ? 1d : factor;
	}

	/**
	 * 取模型提示对应的折扣标签（用于前端小标签），未配置折扣时为空串。
	 *
	 * @param modelHint 模型提示
	 * @return 例如 {@code "7折"}、{@code "6.5折"}；无折扣时返回 {@code ""}
	 */
	public static String label(String modelHint) {
		return labelOf(factor(modelHint));
	}

	/**
	 * 把折扣系数格式化成“N折”。
	 *
	 * @param factor 折扣系数
	 * @return 例如 {@code 0.7 → "7折"}；系数为 1（或不在 (0,1) 内）时返回空串
	 */
	public static String labelOf(double factor) {
		if (!(factor > 0d && factor < 1d)) {
			return "";
		}
		BigDecimal zhe = BigDecimal.valueOf(factor * 10d).stripTrailingZeros();
		return zhe.toPlainString() + "折";
	}

	private static double parseFactor(JsonElement value) {
		if (value == null || value.isJsonNull()) {
			return -1d;
		}
		if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
			return value.getAsDouble();
		}
		String text = value.getAsString().trim();
		if (text.endsWith("折")) {
			return Double.parseDouble(text.substring(0, text.length() - 1).trim()) / 10d;
		}
		if (text.endsWith("%")) {
			return Double.parseDouble(text.substring(0, text.length() - 1).trim()) / 100d;
		}
		return Double.parseDouble(text);
	}

	private static void ensureLoaded() {
		if (!loaded) {
			load(new File(DEFAULT_FOLDER));
		}
	}
}
