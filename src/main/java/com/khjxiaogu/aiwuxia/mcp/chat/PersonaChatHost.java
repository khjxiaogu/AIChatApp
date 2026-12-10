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

import com.khjxiaogu.aiwuxia.state.session.AIGroupSession;

/**
 * 人格层聊天工具需要的能力。
 * <p>
 * 人格层夹在用户与现有 agent 之间：它用 {@code send_private}/{@code send_group}
 * 直接和用户说话，又可以用 {@link #messageAgent} 把内容交回原 agent 并触发对方一轮处理。
 * 只有多 agent 连接器实现这一层。
 * </p>
 */
public interface PersonaChatHost extends PrivateChatHost {

	/**
	 * 人格把用户的话（或自己的需求）交给幕后的现有 agent，并触发它一轮处理。
	 *
	 * @param persona 人格会话
	 * @param text    要转达的内容
	 * @return 给模型看的结果
	 */
	String messageAgent(AIGroupSession persona, String text);
}
