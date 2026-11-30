package com.khjxiaogu.aiwuxia.apps;

import java.util.ArrayList;
import java.util.List;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.khjxiaogu.aiwuxia.llm.AIOutput;
import com.khjxiaogu.aiwuxia.llm.AIRequest;
import com.khjxiaogu.aiwuxia.llm.LLMConnector;
import com.khjxiaogu.aiwuxia.state.Role;
import com.khjxiaogu.aiwuxia.state.session.AISession;

/**
 * 单个演员的独立上下文。
 * <p>
 * 每个角色一份：保存自己的经历（舞台提示、自己说过的话、收到/发出的消息），
 * 并在超过字符上限时用一个 LLM 把旧经历压缩进 {@link #summary}，只保留最近部分原文。
 * 这份状态由 {@link WorldAppRuntime} 随独立存档一起保存，不进入玩家会话的通用历史。
 * </p>
 */
public class WorldActorContext {

    private static final int DEFAULT_LIMIT = 6000;

    public String characterId = "";
    public String summary = "";
    public List<Entry> entries = new ArrayList<>();

    public WorldActorContext() {
    }

    public WorldActorContext(String characterId) {
        this.characterId = characterId;
    }

    public void add(Role role, String text) {
        String content = text == null ? "" : text.trim();
        if (content.isEmpty()) {
            return;
        }
        Entry entry = new Entry();
        entry.role = role.name();
        entry.text = content;
        entries.add(entry);
    }

    public int charCount() {
        int count = summary == null ? 0 : summary.length();
        for (Entry entry : entries) {
            count += entry.text == null ? 0 : entry.text.length();
        }
        return count;
    }

    /** 把摘要和经历写进一次演员请求。 */
    public void applyTo(AIRequest.Builder builder, String systemPrompt) {
        builder.addHistoryItem(Role.SYSTEM, systemPrompt);
        if (summary != null && !summary.trim().isEmpty()) {
            builder.addHistoryItem(Role.SYSTEM, "【前情摘要】\n" + summary.trim());
        }
        for (Entry entry : entries) {
            Role role;
            try {
                role = Role.valueOf(entry.role);
            } catch (Throwable ex) {
                role = Role.USER;
            }
            builder.addHistoryItem(role, entry.text);
        }
    }

    /**
     * 超过上限时压缩旧经历。压缩失败时保留原文，不影响本轮演出。
     *
     * @param session      用来取模型/计费的会话
     * @param systemPrompt 演员设定，帮助摘要器保留角色口吻与关系
     * @param limit        字符上限，小于等于 0 时使用默认值
     */
    public void compress(AISession session, String systemPrompt, int limit) {
        int max = limit <= 0 ? DEFAULT_LIMIT : limit;
        if (charCount() <= max || entries.size() <= 1) {
            return;
        }
        int target = Math.max(1, max / 2);
        int keep = entries.size();
        int kept = 0;
        while (keep > 0) {
            int length = entries.get(keep - 1).text == null ? 0 : entries.get(keep - 1).text.length();
            if (kept + length > target && keep < entries.size()) {
                break;
            }
            kept += length;
            keep--;
        }
        if (keep <= 0) {
            return;
        }
        StringBuilder old = new StringBuilder();
        for (int i = 0; i < keep; i++) {
            old.append(entries.get(i).text).append('\n');
        }
        try {
            AIRequest.Builder builder = AIRequest.builder(session).toolCallManager(null)
                    .taskType(AIRequest.TaskType.STORY)
                    .strength(AIRequest.ReasoningStrength.WEAK)
                    .temperature(0.7f)
                    .maxTokens(4096);
            builder.addHistoryItem(Role.SYSTEM, systemPrompt
                    + "\n\n你是演员记忆压缩器。把下面的旧经历压缩成一段前情摘要，"
                    + "保留：与主角/其他角色的关系、承诺、秘密、情绪变化、已知信息；"
                    + "不要编造未发生的事，不要写成小说，只写摘要。");
            builder.addHistoryItem(Role.USER,
                    (summary == null || summary.trim().isEmpty() ? "" : "已有摘要：\n" + summary.trim() + "\n\n")
                            + "需要压缩的旧经历：\n" + old);
            AIOutput output = LLMConnector.call(builder.build());
            output.addUsageListener(session::addUsage);
            String text = output.getContentText();
            if (text != null && !text.trim().isEmpty()) {
                summary = (summary == null || summary.trim().isEmpty() ? "" : summary.trim() + "\n") + text.trim();
                entries.subList(0, keep).clear();
            }
        } catch (Throwable ex) {
            // 压缩失败时保留原经历，下一轮可以再试
            ex.printStackTrace();
        }
    }

    public JsonObject toJsonObject() {
        return new Gson().toJsonTree(this).getAsJsonObject();
    }

    public static WorldActorContext fromJsonObject(JsonObject json) {
        WorldActorContext context = new Gson().fromJson(json, WorldActorContext.class);
        if (context == null) {
            context = new WorldActorContext();
        }
        if (context.summary == null) {
            context.summary = "";
        }
        if (context.entries == null) {
            context.entries = new ArrayList<>();
        }
        return context;
    }

    /** 一条经历。role 为 Role 枚举名。 */
    public static class Entry {
        public String role = Role.USER.name();
        public String text = "";

        public Entry() {
        }
    }
}
