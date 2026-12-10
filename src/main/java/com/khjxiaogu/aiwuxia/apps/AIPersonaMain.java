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
package com.khjxiaogu.aiwuxia.apps;

import java.io.File;
import java.io.IOException;

import com.google.gson.JsonObject;

/**
 * 人格 agent 应用（{@code meta.json} 的 {@code type} 为 {@code persona}）。
 * <p>
 * 与 {@link AIGroupApplication} 完全一致地读取 app 目录下的
 * {@code role.txt} / {@code charaset.txt} / {@code rules.txt} / {@code summary.txt}
 * 作为角色设定，并使用同一个 AI 请求构造与历史压缩逻辑；区别只在多 agent 架构里：
 * 人格会话被标记为显式发送，正文由人格自己的 {@code send_private}/{@code send_group}
 * 工具发出，不会自动发到聊天里。
 * </p>
 * <p>人格 app 目录示例（优先放 {@code save/personas}，不会出现在网页应用列表；也兼容 {@code save/apps}）：</p>
 * <pre>{@code
 * save/personas/multi-persona-yfy/
 * ├─ meta.json      # {"name":"人格-姚枫怡","type":"persona","charaName":"姚枫怡","enabled":"true"}
 * ├─ role.txt      # 角色身份/背景
 * ├─ charaset.txt  # 角色设定与说话方式
 * ├─ rules.txt     # 规则
 * └─ summary.txt   # 历史压缩用的摘要提示词
 * }</pre>
 */
public class AIPersonaMain extends AIGroupApplication {

	public AIPersonaMain(File base, File path, String name, JsonObject meta) throws IOException {
		super(base, path, name, meta);
	}
}
