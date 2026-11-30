package com.khjxiaogu.aiwuxia.apps;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.llm.AIOutput;
import com.khjxiaogu.aiwuxia.llm.AIRequest;
import com.khjxiaogu.aiwuxia.llm.LLMConnector;
import com.khjxiaogu.aiwuxia.llm.ToolData;
import com.khjxiaogu.aiwuxia.llm.ToolResult;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallManager;
import com.khjxiaogu.aiwuxia.scene.SceneSelector;
import com.khjxiaogu.aiwuxia.state.ApplicationStage;
import com.khjxiaogu.aiwuxia.state.Role;
import com.khjxiaogu.aiwuxia.state.history.HistoryWriteContext;
import com.khjxiaogu.aiwuxia.state.session.AISession;
import com.khjxiaogu.aiwuxia.state.status.ApplicationState;
import com.khjxiaogu.aiwuxia.state.status.AttributeValidator;
import com.khjxiaogu.aiwuxia.utils.JsonConfig;
import com.khjxiaogu.aiwuxia.world.WorldEngine;
import com.khjxiaogu.aiwuxia.world.WorldModel;

/**
 * 世界演出应用：导演 AI + 多个演员 AI，前台演出，独立世界存档。
 * <p>
 * 与 AICharaTalk 复用同一套演出协议：{@code ==对话==} / {@code ==场景==}，
 * 场景键为 地点/时间/季节/表情/服装/位置/星期；角色与背景仍由 {@link SceneSelector} 选择。
 * 世界观文件全部从本应用目录读取（由 fengxitalk 复制而来），不再跨目录依赖原应用。
 * </p>
 */
public class AIWorldMain extends AIApplication {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final int ACTOR_CONTEXT_LIMIT = 6000;
    private static final int DIRECTOR_MAX_TOKENS = 4096;
    private static final int ACTOR_MAX_TOKENS = 2048;

    private static final String DIRECTOR_BASE = "你是这场互动演出的导演兼舞台监督。\n"
            + "职责：根据世界观和当前世界状态推进剧情；安排角色走位、显隐；决定时间推进；需要角色发言时调用 cue。\n"
            + "规则：\n"
            + "1. 只有你能移动角色（move_character）和设置显隐（set_presence）。\n"
            + "2. 演员不能移动自己；cue 场外角色时，他们只能私信/发短信，不能公开发言。\n"
            + "3. 1 AP = 15 分钟；移动消耗世界时间；角色 idle 不足时移动会被拒绝，可先 advance_time。\n"
            + "4. cue 会等待演员发言，并把所有 say/私信/短信结果作为工具结果返回给你；你可以继续操作。\n"
            + "5. 不要输出 ==场景== / ==对话== / ==操作== 标记；只写旁白、舞台指示、心理描写。演出渲染由应用完成。";

    private static final String ACTOR_BASE = "你是一名演员，只负责扮演当前角色说话/发消息。\n"
            + "导演控制移动、显隐和时间；你不能移动自己。\n"
            + "在舞台上可以用 say 说台词；任何时候可以用 send_message 私信或发短信。\n"
            + "场外/隐藏时禁止公开发言，只能发消息。\n"
            + "只依据当前舞台/所在地和你的记忆说话，不要编造未发生的事。";

    private final File basePath;
    private final File appFolder;
    private final String appName;
    private final String charaset;
    private final String rules;
    private final String prelogue;
    private final String season;
    private final String directorPrompt;
    private final String actorPrompt;
    private final String seedJson;
    private final JsonObject parameters;
    private final SceneSelector charaSelector;
    private final SceneSelector backSelector;
    private final AttributeValidator validator;
    private final Map<String, WorldAppRuntime> runtimes = new ConcurrentHashMap<>();

    public AIWorldMain(File basePath, File appFolder, String name, JsonObject meta) {
        super();
        this.basePath = basePath == null ? appFolder : basePath;
        this.appFolder = appFolder;
        this.appName = name == null || name.isEmpty() ? "world" : name;
        this.charaset = readOptional("charaset.txt");
        this.rules = readOptional("rules.txt");
        this.prelogue = readOptional("prelogue.txt");
        this.charaSelector = loadSelector("chara.json");
        this.backSelector = loadSelector("back.json");
        this.seedJson = loadSeedJson();
        JsonObject seedObject = parseObject(seedJson);
        this.parameters = JsonConfig.getObjectOrEmpty(seedObject, "parameters");
        String seedSeason = JsonConfig.getString(seedObject, "season", "春");
        this.season = meta != null && JsonConfig.has(meta, "season") ? JsonConfig.getString(meta, "season", seedSeason)
                : seedSeason;
        this.validator = loadValidator();
        String directorCustom = readOptional("director.txt");
        this.directorPrompt = directorCustom == null || directorCustom.trim().isEmpty()
                ? DIRECTOR_BASE
                : DIRECTOR_BASE + "\n\n" + directorCustom.trim();
        String actorCustom = readOptional("actor.txt");
        this.actorPrompt = actorCustom == null || actorCustom.trim().isEmpty()
                ? ACTOR_BASE
                : ACTOR_BASE + "\n\n" + actorCustom.trim();

        // 命名
        handlers.add((state, ret) -> {
            if (state.getStage() == ApplicationStage.INITIALIZE) {
                state.setStage(ApplicationStage.NAMING);
                sendNamingPrompt(state);
                state.refillChatBox(ret);
                return null;
            }
            if (state.getStage() == ApplicationStage.NAMING) {
                String input = ret.toText() == null ? "" : ret.toText().trim();
                if (input.isEmpty() || input.length() > 6) {
                    sendNamingPrompt(state);
                    state.refillChatBox(ret);
                    return null;
                }
                finishNaming(state, input);
                return null;
            }
            return ret;
        });
        // 正片
        handlers.add((state, ret) -> {
            if (state.getStage() != ApplicationStage.STARTED) {
                provideInitial(state);
                return null;
            }
            try {
                runRound(state, ret.toText() == null ? "" : ret.toText().trim());
            } catch (Throwable ex) {
                ex.printStackTrace();
                try (HistoryWriteContext write = state.beginWrite(Role.ASSISTANT)) {
                    write.appendDisplayOnly("演出暂时中断：" + ex.getMessage());
                }
            }
            return null;
        });
    }

    // ==================== AIApplication ====================

    @Override
    public String getName() {
        return appName;
    }

    @Override
    public String constructSystem(ApplicationState state) {
        if (state == null || state.perks.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("==场景==\n");
        sb.append(sceneBlock(state.perks));
        return sb.toString();
    }

    @Override
    public String getBrief(AISession state) {
        return state.getUserName();
    }

    @Override
    public String getMemory(AISession state) {
        String summary = state.getLastSummary();
        return summary == null ? "" : summary;
    }

    @Override
    public String getRoleName(AISession state, Role role) {
        switch (role) {
        case USER:
            String brief = getBrief(state);
            return brief == null || brief.isEmpty() ? "我" : brief;
        case ASSISTANT:
            return "旁白";
        default:
            return role.getName();
        }
    }

    @Override
    public void provideInitial(AISession state) {
        runtime(state);
        if (state.getStage() != ApplicationStage.STARTED) {
            state.setStage(ApplicationStage.NAMING);
            sendNamingPrompt(state);
        } else {
            fillPerks(state, runtime(state));
            prepareScene(state);
        }
    }

    @Override
    public void onload(AISession state) {
        runtime(state);
        if (state.getStage() != ApplicationStage.STARTED) {
            provideInitial(state);
        } else {
            fillPerks(state, runtime(state));
            prepareScene(state);
        }
    }

    @Override
    public void prepareScene(AISession state) {
        WorldAppRuntime runtime = runtime(state);
        fillPerks(state, runtime);
        Map<String, String> perks = state.getState().perks;
        String background = backSelector == null ? null : backSelector.getSceneData(perks);
        boolean fengxi = isFengxiOnStage(runtime.world());
        String chara = fengxi && charaSelector != null ? charaSelector.getSceneData(perks) : null;
        state.setBackground(background == null ? "" : background);
        state.setCharacter(chara == null ? "" : chara);
        state.sendSceneContent("back", background == null ? "" : background);
        String position = perks.get("位置");
        if (chara != null && "前".equals(position)) {
            state.sendSceneContent("front", chara);
            state.sendSceneContent("side", "");
        } else if (chara != null && "侧".equals(position)) {
            state.sendSceneContent("front", "");
            state.sendSceneContent("side", chara);
        } else {
            state.sendSceneContent("front", "");
            state.sendSceneContent("side", "");
        }
    }

    // ==================== 命名与运行时 ====================

    private void sendNamingPrompt(AISession state) {
        try (HistoryWriteContext write = state.beginWrite(Role.ASSISTANT)) {
            write.appendDisplayOnly("请输入你的姓名（最多6字）。");
        }
    }

    private void finishNaming(AISession state, String name) {
        state.setUserName(name);
        state.setStage(ApplicationStage.STARTED);
        WorldAppRuntime runtime = runtime(state);
        WorldModel.CharacterState pc = runtime.world().character(runtime.world().pcId());
        if (pc != null) {
            pc.name = name;
        }
        StringBuilder intro = new StringBuilder();
        if (prelogue != null && !prelogue.trim().isEmpty()) {
            intro.append(prelogue.trim()).append("\n\n");
        }
        intro.append("你可以直接说话或描述行动，导演会推动周围的角色。");
        try (HistoryWriteContext write = state.beginWrite(Role.ASSISTANT)) {
            write.appendDisplayOnly(intro.toString());
        }
        fillPerks(state, runtime);
        prepareScene(state);
        try {
            runtime.save();
        } catch (IOException ex) {
            ex.printStackTrace();
        }
    }

    private WorldAppRuntime runtime(AISession state) {
        String uid = state.user == null || state.user.isEmpty() ? "appuser" : state.user;
        return runtimes.computeIfAbsent(uid, key -> {
            File root = basePath == null ? appFolder : basePath;
            File dir = new File(root, "world/" + safe(appName) + "/" + safe(key));
            File save = new File(dir, "save.json");
            WorldModel seed = buildWorldModel(seedJson);
            return WorldAppRuntime.loadOrCreate(save, seed, appName, key, season);
        });
    }

    // ==================== 一轮 ====================

    private void runRound(AISession state, String playerText) {
        if (playerText == null || playerText.isEmpty()) {
            return;
        }
        WorldAppRuntime runtime = runtime(state);
        try (HistoryWriteContext write = state.beginWrite(Role.USER)) {
            write.append(playerText, true);
        }
        WorldEngine.Result speech = runtime.engine().playerSpeak(playerText, null);
        if (!speech.ok) {
            try (HistoryWriteContext write = state.beginWrite(Role.ASSISTANT)) {
                write.appendDisplayOnly("无法记录你的发言：" + speech.message);
            }
            return;
        }
        RoundCollector collector = new RoundCollector();
        ToolCallManager directorManager = buildDirectorManager(state, runtime, collector);
        String directorText;
        try {
            directorText = callDirector(state, runtime, playerText, directorManager);
        } catch (Throwable ex) {
            ex.printStackTrace();
            directorText = "（导演暂时失声：" + ex.getMessage() + "）";
        }
        renderAndWrite(state, runtime, playerText, directorText, collector, speech);
    }

    private String callDirector(AISession state, WorldAppRuntime runtime, String playerText,
            ToolCallManager directorManager) throws IOException {
        AIRequest.Builder builder = AIRequest.builder(state)
                .taskType(AIRequest.TaskType.STORY)
                .strength(AIRequest.ReasoningStrength.WEAK)
                .temperature(1.2f)
                .maxTokens(DIRECTOR_MAX_TOKENS)
                .toolCallManager(directorManager);
        builder.addHistoryItem(Role.SYSTEM, directorSystem(runtime));
        for (String narrative : runtime.recentNarratives(3)) {
            builder.addHistoryItem(Role.SYSTEM, "【上一轮演出】\n" + narrative);
        }
        builder.addHistoryItem(Role.USER, "玩家：" + playerText + "\n请作为导演推进本轮；需要演员说话时调用 cue。");
        AIOutput output = LLMConnector.call(builder.build());
        output.addUsageListener(state::addUsage);
        return output.getContentText();
    }

    private String directorSystem(WorldAppRuntime runtime) {
        StringBuilder sb = new StringBuilder(directorPrompt);
        if (charaset != null && !charaset.trim().isEmpty()) {
            sb.append("\n\n=== 世界观与角色 ===\n").append(charaset);
        }
        sb.append("\n\n=== 当前世界 ===\n").append(worldStateText(runtime));
        String params = parametersText();
        if (!params.isEmpty()) {
            sb.append("\n\n=== 演出参数 ===\n").append(params);
        }
        sb.append("\n\n=== 工具 ===\n")
                .append("advance_time(ap, pause_at_boundary?)；move_character(character_id, to, via?, force?)；")
                .append("set_presence(character_id, state)；cue(actor_ids?, guidance?)。\n")
                .append("cue 可以点名场外角色，但场外角色只能发消息，不能公开发言。");
        return sb.toString();
    }

    private String worldStateText(WorldAppRuntime runtime) {
        WorldModel world = runtime.world();
        StringBuilder sb = new StringBuilder();
        sb.append("【时钟】").append(world.clockText()).append('\n');
        WorldModel.CharacterState pc = world.character(world.pcId());
        sb.append("【玩家】").append(pc == null ? "？" : pc.name).append("（id=").append(world.pcId())
                .append("，位置=").append(pc == null ? "？" : pc.poiId).append("）\n");
        sb.append("【舞台】").append(world.stagePoiId()).append('\n');
        sb.append("【舞台角色】");
        for (WorldModel.CharacterState character : world.cast()) {
            sb.append(character.name).append("(id=").append(character.id).append(") ");
        }
        sb.append("\n【全角色】\n");
        for (WorldModel.CharacterState character : world.characters().values()) {
            sb.append("- ").append(character.id).append(" ").append(character.name)
                    .append("（").append(character.kind.cn()).append("，位置=").append(character.poiId)
                    .append("，").append(character.presence.cn()).append("，idle ").append(world.idleAP(character.id))
                    .append(" AP）\n");
        }
        sb.append("【地点图】\n");
        for (WorldModel.Poi poi : world.pois().values()) {
            sb.append("- ").append(poi.id).append("：").append(poi.name).append('\n');
        }
        for (WorldModel.Edge edge : world.edges()) {
            sb.append("- ").append(edge.from).append(" ↔ ").append(edge.to).append(" ").append(edge.cost)
                    .append(" AP").append(edge.directed ? "（单向）" : "").append('\n');
        }
        sb.append("【最近台词】\n");
        for (WorldModel.Line line : world.stageView(10).lines) {
            sb.append(line.speakerName).append("：").append(line.text).append('\n');
        }
        return sb.toString();
    }

    private String parametersText() {
        StringBuilder sb = new StringBuilder();
        String[] keys = { "时间", "季节", "表情", "服装", "位置", "星期" };
        for (String key : keys) {
            JsonArray values = JsonConfig.getArray(parameters, key);
            if (values == null) {
                continue;
            }
            sb.append(key).append("=");
            int i = 0;
            for (JsonElement value : values) {
                if (i++ > 0) {
                    sb.append('/');
                }
                sb.append(JsonConfig.getString(value));
            }
            sb.append("；");
        }
        return sb.toString();
    }

    // ==================== 导演工具 ====================

    private ToolCallManager buildDirectorManager(AISession state, WorldAppRuntime runtime,
            RoundCollector collector) {
        ToolCallManager manager = new ToolCallManager();
        manager.registerTool(new ToolData.Builder("advance_time", "推进世界时间。1 AP=15 分钟；会按时段预算自动切换上午/中午/傍晚/凌晨。")
                .putParam("ap", "要推进的 AP，正整数。", "AP")
                .putOptionalParam("pause_at_boundary", "是否在时段边界暂停，默认 false。", "边界暂停")
                .orderSensitive()
                .tool((params, output, context) -> CompletableFuture.completedFuture(toolAdvance(runtime, params)))
                .build());
        manager.registerTool(new ToolData.Builder("move_character", "移动角色。普通移动要求 idle >= 路径 cost；force 用于剪辑/传送。")
                .putParam("character_id", "角色 id 或姓名。", "角色")
                .putParam("to", "目标 POI id（中文地点名）。", "目标")
                .putOptionalParam("via", "途经点，逗号分隔或数组。", "途经")
                .putOptionalParam("force", "是否跳过 idle 且不推进时钟，默认 false。", "强制")
                .orderSensitive()
                .tool((params, output, context) -> CompletableFuture.completedFuture(toolMove(runtime, params)))
                .build());
        manager.registerTool(new ToolData.Builder("set_presence", "设置角色显隐。只能对当前舞台 POI 的角色生效；主角必须出现。")
                .putParam("character_id", "角色 id 或姓名。", "角色")
                .putParam("state", "present/出现 或 hidden/隐藏。", "状态")
                .orderSensitive()
                .tool((params, output, context) -> CompletableFuture.completedFuture(toolPresence(runtime, params)))
                .build());
        manager.registerTool(new ToolData.Builder("cue", "唤醒演员发言。等待演员调用 say/send_message，把所有结果作为工具结果返回。")
                .putOptionalParam("actor_ids", "要点名的角色 id/姓名，逗号分隔或数组；省略则 cue 当前舞台所有角色。", "演员")
                .putOptionalParam("guidance", "本轮给演员的指导，会拼进演员上下文。", "指导")
                .orderSensitive()
                .tool((params, output, context) -> CompletableFuture.completedFuture(toolCue(state, runtime, collector, params)))
                .build());
        return manager;
    }

    private com.khjxiaogu.aiwuxia.llm.ToolResult toolAdvance(WorldAppRuntime runtime, String params) {
        JsonObject json = parseJson(params);
        int ap = JsonConfig.getInt(json, "ap", 0);
        boolean pause = JsonConfig.getBool(json, "pause_at_boundary", false);
        return ToolResult.text(runtime.engine().advanceTime(ap, pause).toJson());
    }

    private com.khjxiaogu.aiwuxia.llm.ToolResult toolMove(WorldAppRuntime runtime, String params) {
        JsonObject json = parseJson(params);
        String characterId = resolveCharacterId(runtime.world(), JsonConfig.getNonBlankString(json, "character_id"));
        if (characterId == null) {
            return ToolResult.text("角色不存在：" + JsonConfig.getString(json, "character_id", ""));
        }
        String to = JsonConfig.getNonBlankString(json, "to");
        if (to == null) {
            return ToolResult.text("目标 POI 不能为空");
        }
        List<String> via = parseIds(json, "via");
        boolean force = JsonConfig.getBool(json, "force", false);
        return ToolResult.text(runtime.engine().moveCharacter(characterId, to, via, force).toJson());
    }

    private com.khjxiaogu.aiwuxia.llm.ToolResult toolPresence(WorldAppRuntime runtime, String params) {
        JsonObject json = parseJson(params);
        String characterId = resolveCharacterId(runtime.world(), JsonConfig.getNonBlankString(json, "character_id"));
        if (characterId == null) {
            return ToolResult.text("角色不存在：" + JsonConfig.getString(json, "character_id", ""));
        }
        String state = JsonConfig.getNonBlankString(json, "state");
        if (state == null) {
            return ToolResult.text("state 不能为空");
        }
        return ToolResult.text(runtime.engine().setPresence(characterId, state).toJson());
    }

    private com.khjxiaogu.aiwuxia.llm.ToolResult toolCue(AISession state, WorldAppRuntime runtime,
            RoundCollector collector, String params) {
        JsonObject json = parseJson(params);
        List<String> ids = parseIds(json, "actor_ids");
        if (ids.isEmpty()) {
            for (WorldModel.CharacterState character : runtime.world().cast()) {
                ids.add(character.id);
            }
        }
        String guidance = JsonConfig.getString(json, "guidance", "");
        JsonObject root = new JsonObject();
        root.addProperty("ok", true);
        JsonArray actors = new JsonArray();
        for (String raw : ids) {
            WorldModel.CharacterState character = findCharacter(runtime.world(), raw);
            if (character == null) {
                JsonObject error = new JsonObject();
                error.addProperty("id", raw);
                error.addProperty("ok", false);
                error.addProperty("error", "角色不存在");
                actors.add(error);
                continue;
            }
            actors.add(runActor(state, runtime, character, guidance, collector));
        }
        root.add("actors", actors);
        if (actors.size() == 0) {
            root.addProperty("message", "没有可 cue 的演员");
        }
        return ToolResult.text(root.toString());
    }

    // ==================== 演员 ====================

    private JsonObject runActor(AISession state, WorldAppRuntime runtime, WorldModel.CharacterState character,
            String guidance, RoundCollector collector) {
        JsonObject result = new JsonObject();
        result.addProperty("id", character.id);
        result.addProperty("name", character.name);
        WorldModel world = runtime.world();
        boolean onStage = world.isOnStage(character.id);
        boolean offScene = world.isOffScene(character.id);
        result.addProperty("onStage", onStage);
        result.addProperty("offScene", offScene);
        List<WorldModel.Message> unread = world.unreadMessagesFor(character.id);
        String cueText = actorCueText(runtime, character, onStage, offScene, guidance, unread);
        String actorSystem = actorSystem(character, onStage, offScene);
        ActorTurn turn = new ActorTurn(character);
        ToolCallManager actorManager = buildActorManager(runtime, character, turn, collector, onStage);
        try {
            AIRequest.Builder builder = AIRequest.builder(state)
                    .taskType(AIRequest.TaskType.STORY)
                    .strength(AIRequest.ReasoningStrength.WEAK)
                    .temperature(1.4f)
                    .maxTokens(ACTOR_MAX_TOKENS)
                    .toolCallManager(actorManager);
            WorldActorContext context = runtime.actor(character.id);
            context.applyTo(builder, actorSystem);
            builder.addHistoryItem(Role.USER, cueText);
            AIOutput output = LLMConnector.call(builder.build());
            output.addUsageListener(state::addUsage);
            String finalText = output.getContentText();
            if (turn.lines.isEmpty() && onStage && finalText != null && !finalText.trim().isEmpty()) {
                WorldEngine.Result say = runtime.engine().say(character.id, finalText, null);
                if (say.ok) {
                    turn.addLine(finalText, "");
                    collector.addLine(character, finalText, "");
                }
            }
            context.add(Role.USER, cueText);
            if (!turn.lines.isEmpty()) {
                StringBuilder lines = new StringBuilder("我说：");
                for (CueLine line : turn.lines) {
                    lines.append(line.text).append(' ');
                }
                context.add(Role.ASSISTANT, lines.toString().trim());
            }
            if (!turn.messages.isEmpty()) {
                StringBuilder messages = new StringBuilder("我发了消息：");
                for (CueMessage message : turn.messages) {
                    messages.append(message.toName).append('：').append(message.text).append(' ');
                }
                context.add(Role.ASSISTANT, messages.toString().trim());
            }
            if (turn.lines.isEmpty() && finalText != null && !finalText.trim().isEmpty()) {
                context.add(Role.ASSISTANT, finalText.trim());
            }
            context.compress(state, actorSystem, ACTOR_CONTEXT_LIMIT);
            if (!unread.isEmpty()) {
                runtime.engine().markMessagesRead(character.id);
            }
            result.addProperty("ok", true);
            result.add("lines", turn.linesJson());
            result.add("messages", turn.messagesJson());
        } catch (Throwable ex) {
            ex.printStackTrace();
            result.addProperty("ok", false);
            result.addProperty("error", ex.getMessage() == null ? ex.toString() : ex.getMessage());
            collector.errors.add(character.name + "：" + (ex.getMessage() == null ? ex.toString() : ex.getMessage()));
        }
        return result;
    }

    private String actorSystem(WorldModel.CharacterState character, boolean onStage, boolean offScene) {
        StringBuilder sb = new StringBuilder(actorPrompt);
        if (charaset != null && !charaset.trim().isEmpty()) {
            sb.append("\n\n=== 世界观与角色 ===\n").append(charaset);
        }
        sb.append("\n\n=== 你 ===\n").append(character.name).append("（id=").append(character.id).append("）\n");
        if (character.sheet != null && !character.sheet.trim().isEmpty()) {
            sb.append(character.sheet).append('\n');
        } else if (character.brief != null && !character.brief.trim().isEmpty()) {
            sb.append(character.brief).append('\n');
        }
        if (!onStage) {
            sb.append("\n你当前不在舞台上（").append(offScene ? "场外" : "隐藏")
                    .append("）；禁止公开发言，只能 send_message 私信或发短信。\n");
        }
        return sb.toString();
    }

    private String actorCueText(WorldAppRuntime runtime, WorldModel.CharacterState character, boolean onStage,
            boolean offScene, String guidance, List<WorldModel.Message> unread) {
        WorldModel world = runtime.world();
        StringBuilder sb = new StringBuilder();
        sb.append("【时间】").append(world.clockText()).append('\n');
        sb.append("【你】").append(character.name).append("，").append(character.presence.cn())
                .append("，idle ").append(world.idleAP(character.id)).append(" AP\n");
        if (onStage) {
            WorldModel.StageView view = world.stageView(15);
            sb.append("【舞台】").append(view.poiName).append("：").append(view.poiDescription).append('\n');
            sb.append("【在场】");
            for (WorldModel.CharacterView cast : view.cast) {
                sb.append(cast.name).append("(").append(cast.id).append(") ");
            }
            sb.append("\n【最近台词】\n");
            for (WorldModel.Line line : view.lines) {
                sb.append(line.speakerName).append("：").append(line.text).append('\n');
            }
        } else {
            WorldModel.Poi poi = world.poi(character.poiId);
            sb.append("【你所在】").append(poi == null ? character.poiId : poi.name).append('\n');
            sb.append("【附近】");
            for (WorldModel.CharacterState other : world.presentAt(character.poiId)) {
                sb.append(other.name).append("(").append(other.id).append(") ");
            }
            sb.append('\n');
        }
        sb.append("【玩家】主角 id=").append(world.pcId()).append("；发给玩家用 send_message 的 to=player。\n");
        if (guidance != null && !guidance.trim().isEmpty()) {
            sb.append("【导演提示】").append(guidance.trim()).append('\n');
        } else {
            sb.append("【导演提示】根据当前情境自然地说话或发消息。\n");
        }
        if (unread != null && !unread.isEmpty()) {
            sb.append("【未读消息】\n");
            for (WorldModel.Message message : unread) {
                sb.append("- ").append(message.fromName).append("（").append(message.channel).append("）：")
                        .append(message.text).append('\n');
            }
        }
        if (onStage) {
            sb.append("【行动要求】用 say 说一句台词；需要联系不在场的人时用 send_message。不要移动自己。\n");
        } else {
            sb.append("【行动要求】你不能公开发言；只能用 send_message 私信或发短信。不要移动自己。\n");
        }
        return sb.toString();
    }

    private ToolCallManager buildActorManager(WorldAppRuntime runtime, WorldModel.CharacterState character,
            ActorTurn turn, RoundCollector collector, boolean onStage) {
        ToolCallManager manager = new ToolCallManager();
        if (onStage) {
            manager.registerTool(new ToolData.Builder("say", "在舞台上说一句台词。")
                    .putParam("text", "台词内容。", "台词")
                    .putOptionalParam("action", "舞台指示/动作，可省略。", "动作")
                    .orderSensitive()
                    .tool((params, output, context) -> CompletableFuture.completedFuture(toolSay(runtime, character, turn,
                            collector, params)))
                    .build());
        }
        manager.registerTool(new ToolData.Builder("send_message", "发私信或短信，无视距离与位置。to=player 时是给玩家的短信。")
                .putParam("to", "接收者 id/姓名，或 player（玩家）。", "接收者")
                .putParam("text", "消息内容。", "内容")
                .orderSensitive()
                .tool((params, output, context) -> CompletableFuture.completedFuture(toolSend(runtime, character, turn,
                        collector, params)))
                .build());
        return manager;
    }

    private com.khjxiaogu.aiwuxia.llm.ToolResult toolSay(WorldAppRuntime runtime, WorldModel.CharacterState character,
            ActorTurn turn, RoundCollector collector, String params) {
        JsonObject json = parseJson(params);
        String text = JsonConfig.getNonBlankString(json, "text");
        if (text == null) {
            return ToolResult.text("台词不能为空");
        }
        String action = JsonConfig.getString(json, "action", "");
        WorldEngine.Result result = runtime.engine().say(character.id, text, action);
        if (result.ok) {
            turn.addLine(text, action);
            collector.addLine(character, text, action);
        }
        return ToolResult.text(result.toJson());
    }

    private com.khjxiaogu.aiwuxia.llm.ToolResult toolSend(WorldAppRuntime runtime, WorldModel.CharacterState character,
            ActorTurn turn, RoundCollector collector, String params) {
        JsonObject json = parseJson(params);
        String rawTo = JsonConfig.getNonBlankString(json, "to");
        if (rawTo == null) {
            return ToolResult.text("接收者不能为空");
        }
        String toId = resolveMessageTarget(runtime.world(), rawTo);
        if (toId == null) {
            return ToolResult.text("接收者不存在：" + rawTo);
        }
        String text = JsonConfig.getNonBlankString(json, "text");
        if (text == null) {
            return ToolResult.text("消息内容不能为空");
        }
        WorldEngine.Result result = runtime.engine().sendMessage(character.id, toId, text);
        if (result.ok) {
            String channel = JsonConfig.getString(result.data, "channel", "PRIVATE");
            String toName = JsonConfig.getString(result.data, "toName", toId);
            turn.addMessage(toId, toName, channel, text);
            collector.addMessage(character, toId, toName, channel, text);
        }
        return ToolResult.text(result.toJson());
    }

    // ==================== 渲染 ====================

    private void renderAndWrite(AISession state, WorldAppRuntime runtime, String playerText, String directorText,
            RoundCollector collector, WorldEngine.Result speech) {
        WorldModel world = runtime.world();
        WorldModel.CharacterState pc = world.character(world.pcId());
        String pcName = pc == null ? state.getUserName() : pc.name;
        String narration = stripProtocol(directorText);
        if (narration.isEmpty() && world.stagePoiId() != null) {
            WorldModel.Poi poi = world.poi(world.stagePoiId());
            narration = poi == null ? "" : poi.name + "。" + poi.description;
        }
        StringBuilder display = new StringBuilder();
        if (!narration.isEmpty()) {
            display.append(narration).append("\n\n");
        }
        display.append(pcName).append("：").append(playerText).append('\n');
        if (JsonConfig.getBool(speech.data, "autoAdvanced", false)) {
            display.append("（世界时间自动推进 1 AP）\n");
        }
        for (CueLine line : collector.lines) {
            display.append(line.actorName).append("：");
            if (line.action != null && !line.action.isEmpty()) {
                display.append("（").append(line.action).append("）");
            }
            display.append(line.text).append('\n');
        }
        List<WorldModel.Message> sms = pc == null ? new ArrayList<>() : world.unreadMessagesFor(pc.id);
        for (WorldModel.Message message : sms) {
            display.append("【短信】").append(message.fromName).append("：").append(message.text).append('\n');
        }
        fillPerks(state, runtime);
        Map<String, String> perks = state.getState().perks;
        boolean fengxi = isFengxiOnStage(world);
        String chara = fengxi && charaSelector != null ? charaSelector.getSceneData(perks) : null;
        String background = backSelector == null ? null : backSelector.getSceneData(perks);
        state.setBackground(background == null ? "" : background);
        state.setCharacter(chara == null ? "" : chara);
        state.sendSceneContent("back", background == null ? "" : background);
        String position = perks.get("位置");
        if (chara != null && "前".equals(position)) {
            state.sendSceneContent("front", chara);
            state.sendSceneContent("side", "");
        } else if (chara != null && "侧".equals(position)) {
            state.sendSceneContent("front", "");
            state.sendSceneContent("side", chara);
        } else {
            state.sendSceneContent("front", "");
            state.sendSceneContent("side", "");
        }

        StringBuilder context = new StringBuilder("==对话==\n").append(display).append("\n==场景==\n")
                .append(sceneBlock(perks));
        try (HistoryWriteContext write = state.beginWrite(Role.ASSISTANT)) {
            write.setContextContent(context.toString());
            write.append(display.toString(), false);
        }
        state.addDialogRow();
        if (pc != null && !sms.isEmpty()) {
            runtime.engine().markMessagesRead(pc.id);
        }
        runtime.addNarrative(display.toString());
        try {
            runtime.save();
        } catch (IOException ex) {
            ex.printStackTrace();
        }
    }

    private void fillPerks(AISession state, WorldAppRuntime runtime) {
        WorldModel world = runtime.world();
        Map<String, String> perks = state.getState().perks;
        WorldModel.Poi stage = world.poi(world.stagePoiId());
        String leadName = "";
        for (WorldModel.CharacterState character : world.cast()) {
            if (character.kind != WorldModel.Kind.PC) {
                leadName = character.name;
                break;
            }
        }
        boolean fengxi = isFengxiOnStage(world);
        putPerk(perks, "地点", stage == null ? "" : stage.name);
        putPerk(perks, "时间", mapPeriod(world.period()));
        putPerk(perks, "季节", season);
        putPerk(perks, "表情", "微笑");
        putPerk(perks, "服装", "校服");
        putPerk(perks, "位置", fengxi ? "前" : "不在身边");
        putPerk(perks, "星期", weekday(world.day()));
        perks.put("角色", leadName);
    }

    private void putPerk(Map<String, String> perks, String key, String value) {
        if (value == null) {
            return;
        }
        if (validator != null && !validator.validate(key, value)) {
            return;
        }
        perks.put(key, value);
    }

    private boolean isFengxiOnStage(WorldModel world) {
        for (WorldModel.CharacterState character : world.characters().values()) {
            if ("姚枫茜".equals(character.name) || "fengxi".equals(character.id)) {
                return world.isOnStage(character.id);
            }
        }
        return false;
    }

    private String sceneBlock(Map<String, String> perks) {
        StringBuilder sb = new StringBuilder();
        appendPerk(sb, perks, "地点");
        appendPerk(sb, perks, "时间");
        appendPerk(sb, perks, "季节");
        appendPerk(sb, perks, "表情");
        appendPerk(sb, perks, "服装");
        appendPerk(sb, perks, "位置");
        appendPerk(sb, perks, "星期");
        appendPerk(sb, perks, "角色");
        return sb.toString();
    }

    private void appendPerk(StringBuilder sb, Map<String, String> perks, String key) {
        String value = perks.get(key);
        if (value != null && !value.isEmpty()) {
            sb.append(key).append('=').append(value).append('\n');
        }
    }

    private String stripProtocol(String text) {
        if (text == null) {
            return "";
        }
        int cut = -1;
        for (String marker : new String[] { "==场景==", "==对话==", "==操作==" }) {
            int index = text.indexOf(marker);
            if (index >= 0 && (cut < 0 || index < cut)) {
                cut = index;
            }
        }
        return (cut >= 0 ? text.substring(0, cut) : text).trim();
    }

    private String mapPeriod(WorldModel.Period period) {
        switch (period) {
        case MORNING:
            return "上午";
        case NOON:
            return "下午";
        case EVENING:
            return "黄昏";
        case DAWN:
        default:
            return "夜晚";
        }
    }

    private String weekday(int day) {
        String values = "一二三四五六日";
        int index = (Math.max(1, day) - 1) % values.length();
        return String.valueOf(values.charAt(index));
    }

    // ==================== 构建世界 / 种子 ====================

    private WorldModel buildWorldModel(String json) {
        try {
            JsonObject seed = parseObject(json);
            if (seed == null) {
                return defaultWorld();
            }
            if (seed.has("pois") && seed.get("pois").isJsonObject()) {
                WorldModel nativeModel = WorldModel.fromJson(seed.toString());
                if (nativeModel != null) {
                    return nativeModel;
                }
            }
            return buildWorldModel(seed);
        } catch (Throwable ex) {
            ex.printStackTrace();
            return defaultWorld();
        }
    }

    private WorldModel buildWorldModel(JsonObject seed) {
        WorldModel model = new WorldModel(JsonConfig.getString(seed, "worldId", appName));
        JsonArray pois = JsonConfig.getArray(seed, "pois");
        if (pois == null || pois.size() == 0) {
            return defaultWorld();
        }
        for (JsonElement element : pois) {
            if (element == null || !element.isJsonObject()) {
                continue;
            }
            JsonObject poi = element.getAsJsonObject();
            String id = JsonConfig.getString(poi, "id", JsonConfig.getString(poi, "name", ""));
            if (id == null || id.isEmpty() || model.pois().containsKey(id)) {
                continue;
            }
            try {
                model.addPoi(id, JsonConfig.getString(poi, "name", id), JsonConfig.getString(poi, "description", ""));
            } catch (Throwable ignored) {
            }
        }
        JsonArray edges = JsonConfig.getArray(seed, "edges");
        if (edges != null) {
            for (JsonElement element : edges) {
                if (element == null || !element.isJsonObject()) {
                    continue;
                }
                JsonObject edge = element.getAsJsonObject();
                String from = JsonConfig.getNonBlankString(edge, "from");
                String to = JsonConfig.getNonBlankString(edge, "to");
                if (from == null || to == null || !model.pois().containsKey(from) || !model.pois().containsKey(to)) {
                    continue;
                }
                int cost = JsonConfig.getInt(edge, "cost", 4);
                boolean directed = JsonConfig.getBool(edge, "directed", false);
                try {
                    model.addEdge(from, to, cost, directed);
                } catch (Throwable ignored) {
                }
            }
        }
        JsonArray characters = JsonConfig.getArray(seed, "characters");
        if (characters != null) {
            for (JsonElement element : characters) {
                if (element == null || !element.isJsonObject()) {
                    continue;
                }
                JsonObject character = element.getAsJsonObject();
                String id = JsonConfig.getNonBlankString(character, "id");
                if (id == null) {
                    continue;
                }
                String poi = JsonConfig.getNonBlankString(character, "poi");
                if (poi == null || !model.pois().containsKey(poi)) {
                    poi = model.pois().keySet().iterator().next();
                }
                String kind = JsonConfig.getString(character, "kind", "NPC");
                WorldModel.Kind kindValue = "PC".equalsIgnoreCase(kind) ? WorldModel.Kind.PC : WorldModel.Kind.NPC;
                String presence = JsonConfig.getString(character, "presence", "PRESENT");
                WorldModel.Presence presenceValue = "HIDDEN".equalsIgnoreCase(presence)
                        ? WorldModel.Presence.HIDDEN
                        : WorldModel.Presence.PRESENT;
                try {
                    model.addCharacter(id, JsonConfig.getString(character, "name", id), kindValue, poi, presenceValue,
                            JsonConfig.getString(character, "brief", ""), JsonConfig.getString(character, "sheet", ""));
                } catch (Throwable ignored) {
                }
            }
        }
        String pcId = JsonConfig.getString(seed, "pcId", null);
        if (pcId == null || pcId.isEmpty() || model.character(pcId) == null) {
            for (WorldModel.CharacterState character : model.characters().values()) {
                if (character.kind == WorldModel.Kind.PC) {
                    pcId = character.id;
                    break;
                }
            }
        }
        if (pcId == null || pcId.isEmpty()) {
            pcId = "player";
            String first = model.pois().keySet().iterator().next();
            model.addCharacter(pcId, "主角", WorldModel.Kind.PC, first, WorldModel.Presence.PRESENT, "本作男主角", "");
        }
        model.setPc(pcId);
        String startPoi = JsonConfig.getString(seed, "startPoi", null);
        WorldModel.CharacterState pc = model.character(pcId);
        if (pc != null) {
            if (pc.poiId == null || pc.poiId.isEmpty() || !model.pois().containsKey(pc.poiId)) {
                String first = model.pois().keySet().iterator().next();
                pc.poiId = startPoi != null && model.pois().containsKey(startPoi) ? startPoi : first;
            }
        }
        JsonObject budgets = JsonConfig.getObject(seed, "budgets");
        if (budgets != null) {
            model.setBudget(WorldModel.Period.MORNING, JsonConfig.getInt(budgets, "MORNING", 24));
            model.setBudget(WorldModel.Period.NOON, JsonConfig.getInt(budgets, "NOON", 20));
            model.setBudget(WorldModel.Period.EVENING, JsonConfig.getInt(budgets, "EVENING", 28));
            model.setBudget(WorldModel.Period.DAWN, JsonConfig.getInt(budgets, "DAWN", 24));
        }
        return model;
    }

    private WorldModel defaultWorld() {
        return buildWorldModel(defaultSeedObject());
    }

    private JsonObject defaultSeedObject() {
        JsonObject seed = new JsonObject();
        seed.addProperty("worldId", appName);
        seed.addProperty("season", "春");
        seed.addProperty("pcId", "player");
        seed.addProperty("startPoi", "街道");
        JsonArray pois = new JsonArray();
        JsonArray edges = new JsonArray();
        JsonArray characters = new JsonArray();
        String[] locations = { "街道", "主角卧室", "学校大门", "学校庭院", "学校食堂", "姚枫怡家门" };
        for (String location : locations) {
            addPoi(pois, location, location, "枫音乡·" + location);
        }
        addEdge(edges, "街道", "主角卧室", 4);
        addEdge(edges, "街道", "学校大门", 4);
        addEdge(edges, "学校大门", "学校庭院", 3);
        addEdge(edges, "学校庭院", "学校食堂", 2);
        addEdge(edges, "学校庭院", "姚枫怡家门", 5);
        addCharacter(characters, "player", "主角", "PC", "街道", "本作男主角");
        addCharacter(characters, "fengxi", "姚枫茜", "NPC", "街道", "姚枫怡的双胞胎妹妹，双马尾，外表活泼开朗、内心敏感");
        addCharacter(characters, "fengyi", "姚枫怡", "NPC", "姚枫怡家门", "主角的青梅竹马兼女友，温婉端庄");
        seed.add("pois", pois);
        seed.add("edges", edges);
        seed.add("characters", characters);
        return seed;
    }

    private String buildSeedFromRules() {
        List<String> locations = parseLocations();
        if (locations.isEmpty()) {
            return defaultSeedObject().toString();
        }
        List<String[]> links = parseLinks();
        JsonObject seed = new JsonObject();
        seed.addProperty("worldId", appName);
        seed.addProperty("season", "春");
        seed.addProperty("pcId", "player");
        seed.addProperty("startPoi", "街道");
        JsonArray pois = new JsonArray();
        JsonArray edges = new JsonArray();
        JsonArray characters = new JsonArray();
        for (String location : locations) {
            addPoi(pois, location, location, "枫音乡·" + location);
        }
        for (String[] link : links) {
            if (locations.contains(link[0]) && locations.contains(link[1])) {
                addEdge(edges, link[0], link[1], 4);
            }
        }
        String pcPoi = locations.contains("街道") ? "街道" : locations.get(0);
        addCharacter(characters, "player", "主角", "PC", pcPoi, "本作男主角");
        addCharacter(characters, "fengxi", "姚枫茜", "NPC", pcPoi, "姚枫怡的双胞胎妹妹，双马尾，外表活泼开朗、内心敏感");
        addCharacter(characters, "fengyi", "姚枫怡", "NPC", locOr(locations, "姚枫怡家门"), "主角的青梅竹马兼女友，温婉端庄");
        addCharacter(characters, "tanghaiyin", "唐海音", "NPC", locOr(locations, "学校庭院"), "冷艳孤傲的优等生");
        addCharacter(characters, "zhuliya", "朱莉雅", "NPC", locOr(locations, "商业街"), "中英混血女孩，高傲直接");
        addCharacter(characters, "shentingtao", "沈听涛", "NPC", locOr(locations, "学校食堂"), "主角最好的朋友");
        seed.add("pois", pois);
        seed.add("edges", edges);
        seed.add("characters", characters);
        return seed.toString();
    }

    private String loadSeedJson() {
        File file = new File(appFolder, "world.json");
        if (file.isFile()) {
            try {
                return readFile(file);
            } catch (IOException ex) {
                ex.printStackTrace();
            }
        }
        return buildSeedFromRules();
    }

    private List<String> parseLocations() {
        List<String> result = new ArrayList<>();
        if (rules == null || rules.isEmpty()) {
            return result;
        }
        boolean mode = false;
        for (String raw : rules.split("\\R")) {
            String line = raw.trim();
            if (line.contains("地点列表")) {
                mode = true;
                continue;
            }
            if (mode) {
                if (line.startsWith("2.") || line.contains("连通关系")) {
                    break;
                }
                if (!line.isEmpty()) {
                    for (String value : line.split("[，,、]")) {
                        value = value.trim().replaceAll("[。；;]$", "").trim();
                        if (!value.isEmpty() && !result.contains(value)) {
                            result.add(value);
                        }
                    }
                }
            }
        }
        return result;
    }

    private List<String[]> parseLinks() {
        List<String[]> result = new ArrayList<>();
        if (rules == null || rules.isEmpty()) {
            return result;
        }
        boolean mode = false;
        for (String raw : rules.split("\\R")) {
            String line = raw.trim();
            if (line.contains("连通关系")) {
                mode = true;
                continue;
            }
            if (mode) {
                if (line.startsWith("3.")) {
                    break;
                }
                if (!line.contains("↔")) {
                    continue;
                }
                String[] parts = line.split("↔");
                if (parts.length < 2) {
                    continue;
                }
                String from = parts[0].trim();
                String toText = parts[1];
                for (String value : toText.split("[，,、]")) {
                    String to = value.trim().replaceAll("[。；;]$", "").trim();
                    if (!from.isEmpty() && !to.isEmpty()) {
                        result.add(new String[] { from, to });
                    }
                }
            }
        }
        return result;
    }

    private String locOr(List<String> locations, String preferred) {
        if (locations.isEmpty()) {
            return "";
        }
        return locations.contains(preferred) ? preferred : locations.get(0);
    }

    private void addPoi(JsonArray array, String id, String name, String description) {
        JsonObject poi = new JsonObject();
        poi.addProperty("id", id);
        poi.addProperty("name", name);
        poi.addProperty("description", description);
        array.add(poi);
    }

    private void addEdge(JsonArray array, String from, String to, int cost) {
        JsonObject edge = new JsonObject();
        edge.addProperty("from", from);
        edge.addProperty("to", to);
        edge.addProperty("cost", cost);
        edge.addProperty("directed", false);
        array.add(edge);
    }

    private void addCharacter(JsonArray array, String id, String name, String kind, String poi, String brief) {
        JsonObject character = new JsonObject();
        character.addProperty("id", id);
        character.addProperty("name", name);
        character.addProperty("kind", kind);
        character.addProperty("poi", poi);
        character.addProperty("presence", "PRESENT");
        character.addProperty("brief", brief);
        character.addProperty("sheet", "");
        array.add(character);
    }

    // ==================== 基础工具 ====================

    private String readOptional(String name) {
        File file = new File(appFolder, name);
        if (!file.isFile()) {
            return "";
        }
        try {
            return readFile(file);
        } catch (IOException ex) {
            ex.printStackTrace();
            return "";
        }
    }

    private SceneSelector loadSelector(String name) {
        String json = readOptional(name);
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        try {
            return GSON.fromJson(json, SceneSelector.class);
        } catch (Throwable ex) {
            ex.printStackTrace();
            return null;
        }
    }

    private AttributeValidator loadValidator() {
        String json = readOptional("validator.json");
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        try {
            return AttributeValidator.fromJson(json);
        } catch (Throwable ex) {
            ex.printStackTrace();
            return null;
        }
    }

    private JsonObject parseObject(String json) {
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        try {
            JsonElement element = JsonParser.parseString(json);
            return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
        } catch (Throwable ex) {
            return null;
        }
    }

    private JsonObject parseJson(String params) {
        if (params == null || params.trim().isEmpty()) {
            return new JsonObject();
        }
        try {
            JsonElement element = JsonParser.parseString(params);
            return element != null && element.isJsonObject() ? element.getAsJsonObject() : new JsonObject();
        } catch (Throwable ex) {
            return new JsonObject();
        }
    }

    private List<String> parseIds(JsonObject json, String key) {
        List<String> result = new ArrayList<>();
        JsonArray array = JsonConfig.getArray(json, key);
        if (array != null && array.size() > 0) {
            for (JsonElement element : array) {
                String value = JsonConfig.getString(element);
                if (value != null && !value.trim().isEmpty()) {
                    result.add(value.trim());
                }
            }
            return result;
        }
        String csv = JsonConfig.getString(json, key, null);
        if (csv == null || csv.trim().isEmpty()) {
            return result;
        }
        for (String value : csv.split("[,，、;；\\s]+")) {
            if (!value.trim().isEmpty()) {
                result.add(value.trim());
            }
        }
        return result;
    }

    private WorldModel.CharacterState findCharacter(WorldModel world, String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        WorldModel.CharacterState character = world.character(raw);
        if (character != null) {
            return character;
        }
        for (WorldModel.CharacterState value : world.characters().values()) {
            if (raw.equals(value.name)) {
                return value;
            }
        }
        return null;
    }

    private String resolveCharacterId(WorldModel world, String raw) {
        WorldModel.CharacterState character = findCharacter(world, raw);
        return character == null ? null : character.id;
    }

    private String resolveMessageTarget(WorldModel world, String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        if ("player".equalsIgnoreCase(raw) || "玩家".equals(raw) || "主角".equals(raw) || "pc".equalsIgnoreCase(raw)) {
            return world.pcId();
        }
        return resolveCharacterId(world, raw);
    }

    private static String safe(String value) {
        if (value == null || value.trim().isEmpty()) {
            return "world";
        }
        return value.trim().replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
    }

    // ==================== 内部数据 ====================

    private static class RoundCollector {
        final List<CueLine> lines = new ArrayList<>();
        final List<CueMessage> messages = new ArrayList<>();
        final List<String> errors = new ArrayList<>();

        void addLine(WorldModel.CharacterState character, String text, String action) {
            CueLine line = new CueLine();
            line.actorId = character.id;
            line.actorName = character.name;
            line.text = text;
            line.action = action;
            lines.add(line);
        }

        void addMessage(WorldModel.CharacterState from, String toId, String toName, String channel, String text) {
            CueMessage message = new CueMessage();
            message.fromId = from.id;
            message.fromName = from.name;
            message.toId = toId;
            message.toName = toName;
            message.channel = channel;
            message.text = text;
            messages.add(message);
        }
    }

    private static class ActorTurn {
        final WorldModel.CharacterState character;
        final List<CueLine> lines = new ArrayList<>();
        final List<CueMessage> messages = new ArrayList<>();

        ActorTurn(WorldModel.CharacterState character) {
            this.character = character;
        }

        void addLine(String text, String action) {
            CueLine line = new CueLine();
            line.actorId = character.id;
            line.actorName = character.name;
            line.text = text;
            line.action = action;
            lines.add(line);
        }

        void addMessage(String toId, String toName, String channel, String text) {
            CueMessage message = new CueMessage();
            message.fromId = character.id;
            message.fromName = character.name;
            message.toId = toId;
            message.toName = toName;
            message.channel = channel;
            message.text = text;
            messages.add(message);
        }

        JsonArray linesJson() {
            JsonArray array = new JsonArray();
            for (CueLine line : lines) {
                JsonObject json = new JsonObject();
                json.addProperty("text", line.text);
                json.addProperty("action", line.action);
                array.add(json);
            }
            return array;
        }

        JsonArray messagesJson() {
            JsonArray array = new JsonArray();
            for (CueMessage message : messages) {
                JsonObject json = new JsonObject();
                json.addProperty("to", message.toId);
                json.addProperty("toName", message.toName);
                json.addProperty("channel", message.channel);
                json.addProperty("text", message.text);
                array.add(json);
            }
            return array;
        }
    }

    private static class CueLine {
        String actorId;
        String actorName;
        String text;
        String action;
    }

    private static class CueMessage {
        String fromId;
        String fromName;
        String toId;
        String toName;
        String channel;
        String text;
    }
}
