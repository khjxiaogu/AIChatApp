package com.khjxiaogu.aiwuxia.apps;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonObject;
import com.khjxiaogu.aiwuxia.llm.AIRequest;
import com.khjxiaogu.aiwuxia.state.GsonHelper;
import com.khjxiaogu.aiwuxia.state.Role;
import com.khjxiaogu.aiwuxia.state.history.HistoryItem;
import com.khjxiaogu.aiwuxia.state.history.MemoryHistory;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContents;
import com.khjxiaogu.aiwuxia.state.history.message.MutableMessageContents;
import com.khjxiaogu.aiwuxia.state.session.AISession;
import com.khjxiaogu.aiwuxia.subagent.HistoryCompacter;
import com.khjxiaogu.aiwuxia.utils.HistoryCompaction;
import com.khjxiaogu.aiwuxia.utils.HistoryCompactor;

/**
 * 单个演员的独立历史，以及尚未进入该历史的待投递输入。
 * <p>
 * 公开台词/私信先进入 {@link #pending}；下一次请求时写进本轮 USER 输入的
 * {@code <incoming>}（{@link #pendingXml()}），不再作为单独的 SYSTEM 消息注入，
 * 请求成功后随本轮 USER 消息并入历史并清空。导演仍使用 {@link #pendingText()} 作为 SYSTEM。
 * 直接复用项目现有的历史/压缩机制：
 * </p>
 * <ul>
 *   <li>历史容器使用 {@link MemoryHistory}；</li>
 *   <li>超限时由 {@link HistoryCompactor#compact} 触发摘要；</li>
 *   <li>摘要由 {@link HistoryCompacter} 生成并维护 {@link #historyState}；</li>
 *   <li>请求时先注入 {@link HistoryCompacter#constructHistory(Map)}，再发送有效上下文。</li>
 * </ul>
 * <p>
 * 存档使用 {@link GsonHelper#getStorageGson()}，与玩家会话历史使用同一套序列化器。
 * 每个角色一份，互不共享。
 * </p>
 */
public class WorldActorContext {

    /** 单次待投递输入上限，避免角色长期未被 cue 时无限增长。 */
    private static final int MAX_PENDING = 40;

    public String characterId = "";
    public MemoryHistory history = new MemoryHistory();
    public Map<String, String> historyState = new LinkedHashMap<>();
    /** 已发生但尚未进入该角色上下文的公开台词/私信。请求成功后并入历史并清空。 */
    public List<PendingItem> pending = new ArrayList<>();
    /**
     * 尚未提交的历史压缩事务（<b>不随存档序列化</b>）。
     * <p>
     * 压缩的后台线程只生成摘要；真正的“移出旧条目 + 写入新摘要”由回合存盘前的
     * {@link #commitPendingCompaction()} 一次性提交，因此存档里永远是提交后的状态。
     * </p>
     */
    private transient HistoryCompaction pendingCompaction;

    public WorldActorContext() {
    }

    public WorldActorContext(String characterId) {
        this.characterId = characterId;
    }

    /** 一条待投递的公开台词或私信。 */
    public static class PendingItem {
        /** LINE 或 MESSAGE。 */
        public String kind = "";
        public String fromId = "";
        public String fromName = "";
        public String text = "";
        public String action = "";
        public String poiId = "";
        public String poiName = "";
        public String channel = "";
        public String at = "";

        public PendingItem() {
        }
    }

    /** 投递一句公开台词。 */
    public void queueLine(String fromId, String fromName, String text, String action,
            String poiId, String poiName, String at) {
        PendingItem item = new PendingItem();
        item.kind = "LINE";
        item.fromId = nullToEmpty(fromId);
        item.fromName = nullToEmpty(fromName);
        item.text = nullToEmpty(text).trim();
        item.action = nullToEmpty(action).trim();
        item.poiId = nullToEmpty(poiId);
        item.poiName = nullToEmpty(poiName);
        item.at = nullToEmpty(at);
        if (item.text.isEmpty()) {
            return;
        }
        enqueue(item);
    }

    /** 把待投递里来自 fromId 的公开台词替换成新文本（导演改写玩家台词的演员侧版本）。 */
    public boolean replacePendingLine(String fromId, String newText) {
        if (fromId == null || newText == null) {
            return false;
        }
        String body = newText.trim();
        boolean replaced = false;
        for (PendingItem item : pending) {
            if ("LINE".equals(item.kind) && fromId.equals(item.fromId)) {
                item.text = body;
                replaced = true;
            }
        }
        return replaced;
    }

    /** 投递一条系统提示（例如被导演移动、被设置显隐），渲染成 {@code <note>} 元素。 */
    public void queueNote(String text) {
        PendingItem item = new PendingItem();
        item.kind = "NOTE";
        item.text = nullToEmpty(text).trim();
        if (item.text.isEmpty()) {
            return;
        }
        enqueue(item);
    }

    /** 投递一条短信/私信。 */
    public void queueMessage(String fromId, String fromName, String text, String channel, String at) {
        PendingItem item = new PendingItem();
        item.kind = "MESSAGE";
        item.fromId = nullToEmpty(fromId);
        item.fromName = nullToEmpty(fromName);
        item.text = nullToEmpty(text).trim();
        item.channel = nullToEmpty(channel);
        item.at = nullToEmpty(at);
        if (item.text.isEmpty()) {
            return;
        }
        enqueue(item);
    }

    private void enqueue(PendingItem item) {
        pending.add(item);
        while (pending.size() > MAX_PENDING) {
            pending.remove(0);
        }
    }

    public boolean hasPending() {
        return !pending.isEmpty();
    }

    /** 当前待投递条数，用于请求成功后只清掉本轮已注入的部分。 */
    public int pendingCount() {
        return pending.size();
    }

    /**
     * 生成本轮演员 USER 输入里的 {@code <incoming>} 段（XML）。
     * <p>没有待投递内容时返回空串，调用方直接省略该段；导演的待投递文本仍用 {@link #pendingText()}。</p>
     *
     * @return {@code <incoming>...</incoming>}；无内容时为空串
     */
    public String pendingXml() {
        if (pending.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("<incoming>\n");
        for (PendingItem item : pending) {
            if ("LINE".equals(item.kind)) {
                sb.append("  <line from=\"").append(xmlEscape(item.fromName)).append('"');
                if (!item.poiName.isEmpty()) {
                    sb.append(" poi=\"").append(xmlEscape(item.poiName)).append('"');
                }
                if (!item.action.isEmpty()) {
                    sb.append(" action=\"").append(xmlEscape(item.action)).append('"');
                }
                if (!item.at.isEmpty()) {
                    sb.append(" at=\"").append(xmlEscape(item.at)).append('"');
                }
                sb.append('>').append(xmlEscape(item.text)).append("</line>\n");
            } else if ("NOTE".equals(item.kind)) {
                sb.append("  <note>").append(xmlEscape(item.text)).append("</note>\n");
            } else {
                sb.append("  <message channel=\"")
                        .append("SMS".equals(item.channel) ? "短信" : "私信")
                        .append("\" from=\"").append(xmlEscape(item.fromName)).append('"');
                if (!item.at.isEmpty()) {
                    sb.append(" at=\"").append(xmlEscape(item.at)).append('"');
                }
                sb.append('>').append(xmlEscape(item.text)).append("</message>\n");
            }
        }
        sb.append("</incoming>");
        return sb.toString();
    }

    /**
     * 转义 XML 文本/属性里的保留字符，避免台词或名字里的 {@code & < > " '} 破坏结构。
     *
     * @param value 原始文本，可为 null
     * @return 转义后的文本；null 按空串处理
     */
    public static String xmlEscape(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
            case '&':
                sb.append("&amp;");
                break;
            case '<':
                sb.append("&lt;");
                break;
            case '>':
                sb.append("&gt;");
                break;
            case '"':
                sb.append("&quot;");
                break;
            case '\'':
                sb.append("&apos;");
                break;
            default:
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 生成本轮要注入的系统消息文本；投递成功后由调用方 clearPending。 */
    public String pendingText() {
        if (pending.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("【新接收】\n");
        for (PendingItem item : pending) {
            if ("LINE".equals(item.kind)) {
                sb.append("- [公开] ").append(item.fromName);
                if (!item.poiName.isEmpty()) {
                    sb.append("（").append(item.poiName).append("）");
                }
                sb.append("：").append(item.text);
                if (!item.action.isEmpty()) {
                    sb.append("（").append(item.action).append("）");
                }
                if (!item.at.isEmpty()) {
                    sb.append(" [").append(item.at).append("]");
                }
                sb.append('\n');
            } else if ("NOTE".equals(item.kind)) {
                sb.append("- [提示] ").append(item.text).append('\n');
            } else {
                sb.append("- [")
                        .append("SMS".equals(item.channel) ? "短信" : "私信")
                        .append("] ").append(item.fromName).append("：").append(item.text);
                if (!item.at.isEmpty()) {
                    sb.append(" [").append(item.at).append("]");
                }
                sb.append('\n');
            }
        }
        return sb.toString().trim();
    }

    public void clearPending() {
        pending.clear();
    }

    /** 只清掉最前面的 count 条；请求期间新投递的输入保留到下一轮。 */
    public void clearPending(int count) {
        for (int i = 0; i < count && !pending.isEmpty(); i++) {
            pending.remove(0);
        }
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /** 追加一条演员经历。显示内容与上下文内容使用同一份文本。 */
    public void add(Role role, String text) {
        String content = text == null ? "" : text.trim();
        if (content.isEmpty()) {
            return;
        }
        MessageContents contents = new MutableMessageContents(content);
        history.add(role, contents, contents, MessageContents.EMPTY, true);
    }

    /** 原样追加模型输出，不 trim、不改写，用于忠实记录 AI 回复。 */
    public void addRaw(Role role, String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        MessageContents contents = new MutableMessageContents(text);
        history.add(role, contents, contents, MessageContents.EMPTY, true);
    }

    /**
     * 追加一条带结构化 reasoner 的历史。
     * <p>
     * 工具调用/结果由模型层以 {@code ToolCallContent}/{@code ToolContent} 写进
     * {@code AIOutput.getReasoner()}，这里原样放进该条历史的 reasoner，交给
     * {@code HistoryRequestBuilder} 重建 tool_calls，而不是转成文本日志。
     * </p>
     */
    public void addTurn(Role role, String text, MessageContents reasoner) {
        String content = text == null ? "" : text.trim();
        MessageContents contents = new MutableMessageContents(content);
        history.add(role, contents, contents, reasoner == null ? MessageContents.EMPTY : reasoner, true);
    }

    /**
     * 原样追加一条带结构化 reasoner 的历史（不 trim 正文），用于演员：正文保持模型原始输出，
     * 思维链/工具调用原样放进该条历史的 reasoner。
     */
    public void addTurnRaw(Role role, String text, MessageContents reasoner) {
        if (text == null || text.isEmpty()) {
            return;
        }
        MessageContents contents = new MutableMessageContents(text);
        history.add(role, contents, contents, reasoner == null ? MessageContents.EMPTY : reasoner, true);
    }

    /**
     * 把摘要与历史写进一次演员请求。
     *
     * @param builder       请求构造器
     * @param systemPrompt  演员设定
     * @param summary       {@link HistoryCompacter#constructHistory(Map)} 的结果
     */
    public void applyTo(AIRequest.Builder builder, String systemPrompt, String summary) {
        builder.addHistoryItem(Role.SYSTEM, systemPrompt);
        if (summary != null && !summary.trim().isEmpty()) {
            builder.addHistoryItem(Role.SYSTEM, "【前情摘要】\n" + summary.trim());
        }
        Iterator<HistoryItem> iterator = history.validContextIterator();
        while (iterator.hasNext()) {
            builder.addHistoryItem(iterator.next());
        }
    }

    /**
     * 使用现有的压缩机制压缩本演员历史。
     * <p>
     * 超过上限时 {@link HistoryCompactor} 选出要移出的旧条目并拼出待摘要文本，摘要模型交给后台线程
     * （与后续演出请求并行）；真正的“移出旧条目 + 写入新摘要”由
     * {@link #commitPendingCompaction()} 在回合存盘前一次性提交。摘要失败时保留原文，不影响本轮演出。
     * </p>
     *
     * @param session   会话（用量计入本轮）
     * @param compacter 摘要生成器
     * @param charaset  角色设定
     */
    public void compact(AISession session, HistoryCompacter compacter, String charaset) {
        compact(session, compacter, charaset, 60000, 30000);
    }

    /** 指定历史压缩阈值（token），用于导演/演员不同的上下文预算。 */
    public void compact(AISession session, HistoryCompacter compacter, String charaset, int limit, int min) {
        compact(session, compacter, charaset, limit, min, "");
    }

    /** 指定历史压缩阈值与压缩请求使用的模型（空串表示会话默认模型）。 */
    public void compact(AISession session, HistoryCompacter compacter, String charaset, int limit, int min,
            String modelHint) {
        try {
            // 同一上下文的多份压缩串行：先把上一份交掉，后一份摘要才基于“已经提交过前一份”的历史
            commitPendingCompaction();
            // 后台线程只在工作副本上生成摘要，绝不直接改本上下文的历史状态
            Map<String, String> workState = new LinkedHashMap<>(historyState);
            String label = characterId == null || characterId.isEmpty() ? "世界演出" : "世界演出-" + characterId;
            pendingCompaction = HistoryCompactor.prepare(label, history, limit, min,
                    role -> role == Role.ASSISTANT ? "我：" : "经历：",
                    dialog -> {
                        compacter.compactHistory(session, workState, dialog, charaset, session::addUsage,
                                modelHint);
                        return () -> compacter.applySummaryState(historyState, workState);
                    });
        } catch (Throwable ex) {
            ex.printStackTrace();
        }
    }

    /**
     * 提交本上下文可能存在的压缩事务。
     * <p>
     * 摘要成功才移出旧条目并写入新摘要；摘要失败 / 超时则整份作废、历史保持原样。
     * 由回合存盘前调用（见 {@code WorldAppRuntime#save()}），保证存档里是提交后的摘要状态。
     * </p>
     */
    public void commitPendingCompaction() {
        HistoryCompaction transaction = pendingCompaction;
        pendingCompaction = null;
        if (transaction == null) {
            return;
        }
        try {
            transaction.commit();
        } catch (Throwable ex) {
            ex.printStackTrace();
        }
    }

    /** 放弃未提交的压缩事务（读档/撤回恢复上下文时使用）：不提交、不改历史。 */
    public void discardPendingCompaction() {
        HistoryCompaction transaction = pendingCompaction;
        pendingCompaction = null;
        if (transaction != null) {
            transaction.abort();
        }
    }

    public JsonObject toJsonObject() {
        return GsonHelper.getStorageGson().toJsonTree(this).getAsJsonObject();
    }

    public static WorldActorContext fromJsonObject(JsonObject json) {
        WorldActorContext context = GsonHelper.getStorageGson().fromJson(json, WorldActorContext.class);
        if (context == null) {
            context = new WorldActorContext();
        }
        if (context.history == null) {
            context.history = new MemoryHistory();
        }
        if (context.historyState == null) {
            context.historyState = new LinkedHashMap<>();
        }
        if (context.pending == null) {
            context.pending = new ArrayList<>();
        }
        return context;
    }
}
