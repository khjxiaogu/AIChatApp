package com.khjxiaogu.aiwuxia.state.session;

import java.io.File;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.khjxiaogu.aiwuxia.AIChatService;
import com.khjxiaogu.aiwuxia.apps.AIApplication;
import com.khjxiaogu.aiwuxia.apps.AIWorldMain;
import com.khjxiaogu.aiwuxia.apps.ApplicationAttributes;
import com.khjxiaogu.aiwuxia.state.ISaveData;

/**
 * 世界模型应用的专用会话：通过 {@code /worldsocket} 建立，不再依赖聊天文件与 {@code chats} 表。
 * <p>
 * 与通用会话共用 WebSocket 协议、历史、语音、工具等能力，区别只在身份与持久化：
 * </p>
 * <ul>
 *   <li>会话 id 是 {@code world:<appId>:<uid>}，不是 chatid，不创建 {@code chats}/{@code chatdata} 记录；</li>
 *   <li>会话存档写在 {@code save/world/<应用显示名>/<uid>/session.json}（由
 *       {@link com.khjxiaogu.aiwuxia.apps.AIWorldMain#sessionFile(String)} 提供路径）；</li>
 *   <li>生成结束时不回写 {@code chats} 表的 brief/price。</li>
 * </ul>
 * <p>
 * 世界数据本身（{@code save.json}、{@code snapshots/}）仍由世界应用管理，与会话无关。
 * </p>
 */
public class WorldSession extends WebSocketAISession {

    /**
     * @param parent     所属服务
     * @param uid        用户 ID
     * @param sessionId  世界专用会话 id（{@code world:<appId>:<uid>}）
     * @param app        世界应用实例
     * @param attributes 应用属性
     * @param dataFile   会话存档文件（位于世界数据目录）
     * @param data       会话存档数据
     */
    public WorldSession(AIChatService parent, String uid, String sessionId, AIApplication app,
            ApplicationAttributes attributes, File dataFile, ISaveData data) {
        super(parent, uid, sessionId, app, attributes, dataFile, data);
    }

    @Override
    protected void persistChatMeta(String price) {
        // 世界专用会话没有聊天记录，不写聊天库
    }

    @Override
    protected JsonObject defaultThinkingState(String modelHint) {
        JsonObject thinking = super.defaultThinkingState(modelHint);
        thinking.addProperty("scope", "导演");
        return thinking;
    }

    /** 在 status 帧里附带世界模型设置（导演/选项/演员的当前模型）。 */
    @Override
    protected JsonObject statusExtras() {
        JsonObject extra = super.statusExtras();
        if (!(getAiapp() instanceof AIWorldMain)) {
            return extra;
        }
        if (extra == null) {
            extra = new JsonObject();
        }
        JsonObject worldModels = worldModelsState((AIWorldMain) getAiapp());
        if (worldModels != null) {
            extra.add("worldModels", worldModels);
        }
        return extra;
    }

    /** 主动下发一次世界模型设置（切换模型后调用）。 */
    public void sendWorldModelsFrame() {
        if (!(getAiapp() instanceof AIWorldMain)) {
            return;
        }
        JsonObject worldModels = worldModelsState((AIWorldMain) getAiapp());
        if (worldModels == null) {
            return;
        }
        JsonObject frame = new JsonObject();
        frame.addProperty("type", "worldModels");
        frame.add("worldModels", worldModels);
        frame.add("defaultThinking", defaultThinkingState(getModelHint()));
        sendFrame(frame.toString());
    }

    private JsonObject worldModelsState(AIWorldMain app) {
        JsonObject worldModels = app.worldModelsState(this, modelNameMap());
        if (worldModels == null) {
            return null;
        }
        for (String role : new String[] {"director", "option", "actor"}) {
            JsonObject roleState = worldModels.getAsJsonObject(role);
            Set<String> modelIds = new LinkedHashSet<>();
            for (JsonElement option : roleState.getAsJsonArray("options")) {
                modelIds.add(option.getAsJsonObject().get("id").getAsString());
            }
            roleState.add("modelTree", buildModelTree(modelIds));
        }
        return worldModels;
    }

    /** 模型标识 → 显示名（来自应用可用模型列表；缺失时由页面回退为 id）。 */
    private Map<String, String> modelNameMap() {
        Map<String, String> names = new HashMap<>();
        JsonArray models = buildModelList();
        if (models == null) {
            return names;
        }
        for (JsonElement element : models) {
            if (element == null || !element.isJsonObject()) {
                continue;
            }
            JsonObject item = element.getAsJsonObject();
            JsonElement key = item.get("key");
            JsonElement name = item.get("name");
            if (key != null && key.isJsonPrimitive()) {
                names.put(key.getAsString(), name != null && name.isJsonPrimitive()
                        ? name.getAsString()
                        : key.getAsString());
            }
        }
        return names;
    }
}
