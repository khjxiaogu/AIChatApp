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

import com.khjxiaogu.aiwuxia.utils.JsonConfig;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.function.Supplier;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.apps.AIApplication;
import com.khjxiaogu.aiwuxia.mcp.CodexVideoMcp;
import com.khjxiaogu.aiwuxia.state.ISaveData;
import com.khjxiaogu.aiwuxia.state.Role;
import com.khjxiaogu.aiwuxia.state.history.HistoryHolder;
import com.khjxiaogu.aiwuxia.state.history.HistoryItem;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContent;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContents;
import com.khjxiaogu.aiwuxia.state.history.message.MutableMessageContents;
import com.khjxiaogu.aiwuxia.state.history.message.PlainText;
import com.khjxiaogu.aiwuxia.state.session.AIGroupSession;

/**
 * 多 agent 架构里的会话：公屏 agent 或某个用户的私人 agent。
 * <p>
 * 与普通 {@link AIGroupSession} 的区别：
 * </p>
 * <ul>
 *   <li>缓冲区**不设上限**（积压消息不会被丢弃）；</li>
 *   <li>每条进入缓冲区的消息立即追加到 {@code save/multi/buffers/*.jsonl}，重启后回放，
 *       方便序列化/恢复；</li>
 *   <li>可以带一段每个用户不同的系统提示词，在 {@link #getPrompt()} 里前置；</li>
 *   <li>可以按配置每轮注入一段提示词（{@code injectPromptFile}），拼进本轮用户提示词开头的注入头；</li>
 *   <li>私聊会话使用 {@code private:<user>} 作为 groupId，只注册私聊发送工具。</li>
 * </ul>
 */
public class MultiAgentSession extends AIGroupSession {

    /** 历史系统消息标记，用于重启时替换而不是重复。 */
    private static final String SYSTEM_MARKER = "<!-- multi-agent-system-prompt -->";
    /** 公屏会话（true）还是私人会话（false）。 */
    private final boolean publicAgent;
    /** 公屏群 id，或私聊用户 id。 */
    private final String peer;
    /** 该会话专属的系统提示词，可为空。 */
    private final String systemPrompt;
    /** 每轮注入的简短提示词（来自配置的 injectPromptFile），可为空。 */
    private final String turnPrompt;
    /** 除自身群外还要接收的群。 */
    private final java.util.Set<String> contextGroups;
    /** 可移交/传递信息的 agent 名称集合（`*` 表示任意）。 */
    private final java.util.Set<String> handoverTargets;
    /** 是否只有被 @ 才触发。 */
    private final boolean mentionOnly;
    /** 缓冲区落盘文件，可为 null（不持久化）。 */
    private final File bufferFile;
    /** 回放缓冲区时避免再次追加落盘。 */
    private volatile boolean loading;
    /** 人格层存在时每轮给原 agent 的提示；为空表示没有人格层。 */
    private volatile String personaNote = "";
    private final CodexVideoMcp videoRecognition = new CodexVideoMcp();

    public CodexVideoMcp getVideoRecognition() {
        return videoRecognition;
    }

    public MultiAgentSession(String user, ISaveData data, File saveData, AIApplication aiapp,
            JsonObject config, boolean publicAgent, String peer, String systemPrompt,
            String turnPrompt, File bufferFile) {
        super(user, data, saveData, aiapp, config);
        this.publicAgent = publicAgent;
        this.peer = peer == null ? "" : peer;
        this.systemPrompt = systemPrompt == null ? "" : systemPrompt.trim();
        this.turnPrompt = turnPrompt == null ? "" : turnPrompt.trim();
        this.contextGroups = strings(config, "contextGroups");
        this.handoverTargets = strings(config, "handoverTargets");
        this.mentionOnly = config != null && config.has("mentionOnly")
                && !config.get("mentionOnly").isJsonNull() && config.get("mentionOnly").isJsonPrimitive()
                && config.get("mentionOnly").getAsBoolean();
        this.bufferFile = bufferFile;
        hideLegacySystemHistory();
    }

    /** 是否只有被 @ 才触发。 */
    public boolean isMentionOnly() {
        return mentionOnly;
    }

    /** 该会话是否应接收某个群的消息（自己的公屏群始终算）。 */
    public boolean canSeeGroup(String groupId) {
        if (groupId == null || groupId.isEmpty()) {
            return false;
        }
        if (publicAgent && peer.equals(groupId)) {
            return true;
        }
        return contextGroups.contains(groupId);
    }

    /** 该会话是否可以把信息交给指定 agent。 */
    public boolean canHandoverTo(String agentName) {
        return handoverTargets.contains("*")
                || (agentName != null && handoverTargets.contains(agentName));
    }

    private static java.util.Set<String> strings(JsonObject config, String key) {
        return new java.util.LinkedHashSet<>(JsonConfig.getStringList(config, key));
    }

    public boolean isPublicAgent() {
        return publicAgent;
    }

    public String getPeer() {
        return peer;
    }

    /**
     * 设置人格层提示：告诉原 agent 用户消息会经人格转达、自己的发言也会经人格转达。
     *
     * @param note 提示文本；空串表示没有人格层
     */
    public void setPersonaNote(String note) {
        this.personaNote = note == null ? "" : note.trim();
    }

    /** 人格层提示；没有人格层时为空串。 */
    public String getPersonaNote() {
        return personaNote;
    }

    @Override
    public void addMessage(String messageId, List<Supplier<MessageContent>> msg, boolean important) {
        super.addMessage(messageId, msg, important);
        if (loading || bufferFile == null || msg == null || msg.isEmpty()) {
            return;
        }
        StringBuilder text = new StringBuilder();
        for (Supplier<MessageContent> supplier : msg) {
            try {
                MessageContent content = supplier.get();
                if (content != null) {
                    text.append(content.toText());
                }
            } catch (Throwable t) {
                // 内容加载失败时保留占位，不阻塞入队
                text.append("（内容加载失败）");
            }
        }
        appendBufferLine(messageId, text.toString());
    }

    @Override
    public MessageContents getPrompt() {
        MessageContents base = super.getPrompt();
        // 消息已经被 AI 取走：清掉落盘缓冲，避免重启后重复回放
        clearBuffer();
        // 每轮都用文本提醒 agent 所在的群号：历史可能被截断，模型不能只靠开局时的系统记录回忆群号。
        StringBuilder where = new StringBuilder();
        if (publicAgent) {
            where.append("你当前所在的群号是 ").append(peer).append("；公屏发言可省略 group_id。");
            if (!contextGroups.isEmpty()) {
                where.append("你还可以查看和发言的群号是 ")
                        .append(String.join("、", contextGroups))
                        .append("，发到这些群时用对应群号作为 group_id。");
            }
        } else {
            where.append("你正在和用户 ").append(peer).append(" 私聊；");
            if (contextGroups.isEmpty()) {
                where.append("当前没有可发言的群。");
            } else {
                where.append("你可以查看和发言的群号是 ")
                        .append(String.join("、", contextGroups))
                        .append("，发公屏消息时必须用对应群号作为 group_id。");
            }
        }
        // 本轮用户提示词开头的注入头：身份提醒 + 配置的每轮注入内容，合成同一个 <system> 块
        StringBuilder head = new StringBuilder(
                "<system>先分清这条消息来自公屏还是私聊、是哪个用户，再按对应渠道和身份回复。")
                .append(where);
        if (!turnPrompt.isEmpty()) {
            head.append('\n').append(turnPrompt);
        }
        if (!personaNote.isEmpty()) {
            head.append('\n').append(personaNote);
        }
        head.append("</system>\n");
        MutableMessageContents result = new MutableMessageContents(head.toString());
        for (MessageContent content : base) {
            result.add(content);
        }
        return result;
    }

    /**
     * 会话设定不写进历史：每次构造 AI 请求时由 {@code AIRequest} 放在请求历史最开头。
     */
    @Override
    public String getLeadingSystemPrompt() {
        return systemPrompt;
    }

    /**
     * 隐藏旧版本写进历史的系统提示词。
     * <p>旧实现把完整设定写成历史里的一条 SYSTEM 消息；现在改为每次请求时拼接，历史里遗留的旧条目
     * 只做软删除（{@link HistoryHolder#setDeleted}），避免重复注入，也避开
     * {@code MemoryHistory.removeOf} 会抛 {@link UnsupportedOperationException} 的问题。</p>
     */
    private void hideLegacySystemHistory() {
        try {
            HistoryHolder history = getHistory();
            List<HistoryItem> old = new java.util.ArrayList<>();
            for (HistoryItem item : history) {
                if (item.getRole() == Role.SYSTEM && item.getDisplayContent() != null
                        && item.getDisplayContent().getPlainText().contains(SYSTEM_MARKER)) {
                    old.add(item);
                }
            }
            for (HistoryItem item : old) {
                history.setDeleted(item, true);
            }
        } catch (Throwable t) {
            System.out.println("[Multi] 清理旧系统提示词记录失败：" + t);
        }
    }

    /** 启动时把落盘缓冲区回放到会话队列。 */
    public void loadBuffer() {
        if (bufferFile == null || !bufferFile.isFile()) {
            return;
        }
        try {
            for (String line : Files.readAllLines(bufferFile.toPath(), StandardCharsets.UTF_8)) {
                if (line == null || line.trim().isEmpty()) {
                    continue;
                }
                String text = line;
                try {
                    JsonObject json = JsonParser.parseString(line).getAsJsonObject();
                    if (json.has("text") && !json.get("text").isJsonNull()) {
                        text = json.get("text").getAsString();
                    }
                } catch (RuntimeException ignored) {
                    // 旧格式/坏行按原始文本回放
                }
                if (text == null || text.trim().isEmpty()) {
                    continue;
                }
                final String content = text;
                loading = true;
                try {
                    addMessage(null, java.util.Collections.singletonList(
                            () -> new PlainText(content)), false);
                } finally {
                    loading = false;
                }
            }
            System.out.println("[Multi] 已回放缓冲区 " + bufferFile.getName());
            trimQueue(10);
        } catch (Throwable t) {
            System.out.println("[Multi] 回放缓冲区失败：" + t);
        }
    }

    private void appendBufferLine(String messageId, String text) {
        if (bufferFile == null) {
            return;
        }
        try {
            bufferFile.getParentFile().mkdirs();
            JsonObject line = new JsonObject();
            if (messageId != null) {
                line.addProperty("id", messageId);
            }
            line.addProperty("text", text);
            line.addProperty("time", System.currentTimeMillis());
            Files.write(bufferFile.toPath(),
                    (line.toString() + System.lineSeparator()).getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE);
        } catch (IOException e) {
            System.out.println("[Multi] 写缓冲区失败：" + e);
        }
    }

    private void clearBuffer() {
        if (bufferFile == null) {
            return;
        }
        try {
            Files.deleteIfExists(bufferFile.toPath());
        } catch (IOException e) {
            System.out.println("[Multi] 清理缓冲区失败：" + e);
        }
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
