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
package com.khjxiaogu.aiwuxia.multi;

import java.io.File;

import com.google.gson.JsonObject;
import com.khjxiaogu.aiwuxia.apps.AIApplication;
import com.khjxiaogu.aiwuxia.state.ISaveData;
import com.khjxiaogu.aiwuxia.state.Role;
import com.khjxiaogu.aiwuxia.state.session.AIGroupSession;

/**
 * 人格 agent 会话：插在“现有 agent”与“用户”之间的一层。
 * <p>
 * 与普通 {@link MultiAgentSession} 的区别：
 * </p>
 * <ul>
 *   <li>{@link #isPersonaSession()} 返回 true，多 agent 的 agent-only 逻辑会跳过它；</li>
 *   <li>持有它服务的原 agent（{@link #getOwner()}），人格的 {@code message_agent} 工具把内容交回该 agent；</li>
 *   <li>助手角色名使用人格名（来自 persona 配置或人格 app 的 {@code charaName}），而不是原 agent 的名字；</li>
 *   <li>存档、缓冲区独立：人格有自己的历史记录，和原 agent 互不覆盖。</li>
 * </ul>
 */
public class MultiAgentPersonaSession extends MultiAgentSession {

    /** 该人格服务的原 agent。 */
    private final AIGroupSession owner;
    /** 人格显示名（助手角色名）。 */
    private final String personaName;

    public MultiAgentPersonaSession(String user, ISaveData data, File saveData, AIApplication aiapp,
            JsonObject config, boolean publicAgent, String peer, String systemPrompt,
            String turnPrompt, File bufferFile, AIGroupSession owner, String personaName) {
        super(user, data, saveData, aiapp, config, publicAgent, peer, systemPrompt, turnPrompt, bufferFile);
        this.owner = owner;
        this.personaName = personaName == null ? "" : personaName.trim();
    }

    /** 该人格服务的原 agent。 */
    public AIGroupSession getOwner() {
        return owner;
    }

    /** 人格显示名。 */
    public String getPersonaName() {
        return personaName;
    }

    @Override
    public boolean isPersonaSession() {
        return true;
    }

    @Override
    public String getRoleName(Role role) {
        if (role == Role.ASSISTANT && !personaName.isEmpty()) {
            return personaName;
        }
        return super.getRoleName(role);
    }
}
