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
package com.khjxiaogu.aiwuxia.codex;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 代码里认识的 Codex 模型 id 枚举（不做别名，只认官方 id）。
 * <p>
 * id 与官方模型页（developers.openai.com/codex/models）一致：
 * </p>
 * <ul>
 *   <li>GPT-6 Luna → {@code gpt-6-luna}</li>
 *   <li>GPT-6.2 Sol → {@code gpt-6.2-sol}</li>
 *   <li>GPT-6.3 Astra → {@code gpt-6.3-astra}</li>
 * </ul>
 * <p>
 * 本类只是「支持的 id 集合 + 显示名」；某个会话实际能用哪些由
 * {@code agents.json} / {@code multi.json} 的 {@code codex.models} 决定，
 * 并通过 {@code codex_models} 工具对外枚举。
 * </p>
 */
public final class CodexModels {

    /** 支持的模型：{官方 id, 显示名}。 */
    private static final String[][] KNOWN = {
            {"gpt-6-luna", "GPT-6 Luna"},
            {"gpt-6.2-sol", "GPT-6.2 Sol"},
            {"gpt-6.3-astra", "GPT-6.3 Astra"}
    };

    private CodexModels() {
    }

    /**
     * 是否受支持的模型 id（大小写不敏感，且必须是完整官方 id，不接受别名）。
     *
     * @param value 模型 id
     * @return 是返回官方 id，否则 null
     */
    public static String resolve(String value) {
        if (value == null) {
            return null;
        }
        String key = value.trim();
        if (key.isEmpty()) {
            return null;
        }
        for (String[] model : KNOWN) {
            if (model[0].equalsIgnoreCase(key)) {
                return model[0];
            }
        }
        return null;
    }

    /**
     * 官方 id → 显示名；不是受支持的 id 时原样返回。
     *
     * @param value 官方 id
     * @return 显示名
     */
    public static String display(String value) {
        String id = resolve(value);
        if (id == null) {
            return value == null ? "" : value;
        }
        for (String[] model : KNOWN) {
            if (model[0].equals(id)) {
                return model[1];
            }
        }
        return value;
    }

    /**
     * 受支持的模型 id 列表（只读，按官方顺序）。
     *
     * @return id 列表
     */
    public static List<String> ids() {
        List<String> ids = new ArrayList<>(KNOWN.length);
        for (String[] model : KNOWN) {
            ids.add(model[0]);
        }
        return Collections.unmodifiableList(ids);
    }
}
