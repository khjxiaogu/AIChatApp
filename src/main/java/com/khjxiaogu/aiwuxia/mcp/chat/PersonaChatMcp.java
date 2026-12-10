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
package com.khjxiaogu.aiwuxia.mcp.chat;

import java.util.ArrayList;
import java.util.List;

import com.google.gson.JsonObject;
import com.khjxiaogu.aiwuxia.llm.ToolData;
import com.khjxiaogu.aiwuxia.llm.ToolProvider;
import com.khjxiaogu.aiwuxia.state.session.AIGroupSession;
import com.khjxiaogu.aiwuxia.utils.JsonConfig;

/**
 * 人格层的聊天工具：人格负责和用户说话，需要幕后 agent 时用 {@code message_agent} 转交。
 * <p>
 * 与普通 agent 的工具集区别：
 * </p>
 * <ul>
 *   <li>只有发送与转交，没有 {@code ask_user}/{@code handover_private}/{@code list_agents}；</li>
 *   <li>{@code send_private} 仅在人格服务的是私聊 agent 时注册；</li>
 *   <li>{@code message_agent} 把内容回投给原 agent，并触发对方一轮处理。</li>
 * </ul>
 */
public final class PersonaChatMcp {

	private PersonaChatMcp() {
	}

	/**
	 * 创建人格工具集。
	 *
	 * @param connector    提供发送与转交能力的连接器
	 * @param state        人格会话
	 * @param allowPrivate 是否注册 {@code send_private}（人格服务私聊 agent 时）
	 * @param allowGroup   是否注册 {@code send_group}
	 * @return 工具集
	 */
	public static ToolProvider create(final PersonaChatHost connector, final AIGroupSession state,
			boolean allowPrivate, boolean allowGroup) {
		List<ToolData> tools = new ArrayList<>();
		if (allowPrivate) {
			tools.add(PrivateChatMcp.sendPrivate(connector, state));
		}
		if (allowGroup) {
			tools.add(GroupChatMcp.sendGroup(connector, state));
		}
		tools.add(messageAgent(connector, state));
		return ToolProvider.of(tools);
	}

	/** 把内容交给幕后的现有 agent，并触发它一轮处理。 */
	private static ToolData messageAgent(final PersonaChatHost connector, final AIGroupSession state) {
		return new ToolData.Builder("message_agent",
				"把用户的话（或你的需求）交给幕后的现有 agent，并触发它处理。"
						+ "它处理完后的发言会在它一轮结束时以 <persona-forward> 交给你，由你转达给用户。"
						+ "用户提出任务、问题、需要查资料/执行操作/核实事实时调用；普通闲聊不必调用。")
				.putParam("text", "要转达给 agent 的内容：尽量保留用户原话，并写清背景、目标和期望结果。", "内容")
				.orderSensitive().sessionOnly()
				.tool((params, output, manager) -> {
					JsonObject json = GroupChatMcp.json(params);
					String text = JsonConfig.getNonBlankString(json, "text");
					if (text == null || text.trim().isEmpty()) {
						return GroupChatMcp.completed("缺少要转达的内容 text");
					}
					return GroupChatMcp.completed(connector.messageAgent(state, text));
				})
				.build();
	}
}
