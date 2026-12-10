package com.khjxiaogu.aiwuxia.world;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * 世界引擎：所有会改变世界状态的操作，单写者。
 * <p>
 * 本类不依赖 MCP。MCP 层只负责把 {@link Result} 转成工具结果，并发起演员调用。
 * </p>
 * <p>
 * 关于 cue：cue 不在本类中。cue 属于 MCP/编排层——它调用演员 LLM，演员通过
 * {@link #say(String, String, String)} 落台词、通过
 * {@link #sendMessage(String, String, String)} 发短信/私信，cue 再把所有结果聚合为
 * 导演的工具结果；cue 的指导文本也由 MCP 层拼进演员上下文。这样世界模型与 MCP 保持各自独立。
 * </p>
 */
public class WorldEngine {

    /** 单次推进上限，避免一次推进把进程卡死。 */
    private static final int MAX_ADVANCE = 100000;

    private WorldModel model;
    private final Object mutex = new Object();

    public WorldEngine(WorldModel model) {
        if (model == null) {
            throw new IllegalArgumentException("model 不能为空");
        }
        this.model = model;
    }

    public WorldModel model() {
        return model;
    }

    /**
     * 用另一份模型整体替换当前世界状态，用于撤回/重说时恢复回合快照。
     *
     * @param next 要替换成的世界模型，不能为空
     */
    public void replaceModel(WorldModel next) {
        if (next == null) {
            throw new IllegalArgumentException("model 不能为空");
        }
        synchronized (mutex) {
            this.model = next;
        }
    }

    // ==================== 时间 ====================

    /**
     * 推进世界时间。
     *
     * @param ap              要推进的 AP，必须大于 0
     * @param pauseAtBoundary 是否在时段边界暂停；true 时跨过边界后若还有剩余 AP 就停止
     */
    public Result advanceTime(int ap, boolean pauseAtBoundary) {
        synchronized (mutex) {
            if (ap <= 0) {
                return Result.fail("INVALID_ARGUMENT", "ap 必须大于 0", null);
            }
            if (ap > MAX_ADVANCE) {
                return Result.fail("INVALID_ARGUMENT", "单次推进不能超过 " + MAX_ADVANCE + " AP", null);
            }
            JsonObject before = clockJson();
            JsonArray crossed = new JsonArray();
            int remaining = advanceInternal(ap, pauseAtBoundary, crossed);
            model.revision++;
            JsonObject data = new JsonObject();
            data.add("before", before);
            data.add("after", clockJson());
            data.add("crossed", crossed);
            data.addProperty("requested", ap);
            data.addProperty("remaining", remaining);
            data.addProperty("revision", model.revision());
            return Result.ok("时间推进 " + (ap - remaining) + " AP", data);
        }
    }

    // ==================== 玩家发言 ====================

    /**
     * 处理玩家（主角）的一句发言，并执行“连续 3 次玩家发言未推进时间就自动推进 1 AP”规则。
     * <p>
     * 计数由任何真实的时间推进清零（普通移动、{@link #advanceTime}、本方法的自动推进）。
     * 第 3 次连续发言成功后推进 1 AP，并在结果里返回自动推进前后的时钟。
     * </p>
     */
    public Result playerSpeak(String text, String action) {
        synchronized (mutex) {
            if (model.pcId() == null) {
                return Result.fail("NO_PC", "世界没有设置主角，无法记录玩家发言", null);
            }
            Result speech = say(model.pcId(), text, action);
            if (!speech.ok) {
                return speech;
            }
            model.playerSpeechWithoutTime++;
            JsonObject data = speech.data;
            if (model.playerSpeechWithoutTime >= 3) {
                JsonObject autoBefore = clockJson();
                JsonArray autoCrossed = new JsonArray();
                advanceInternal(1, false, autoCrossed);
                model.playerSpeechWithoutTime = 0;
                model.revision++;
                data.addProperty("autoAdvanced", true);
                data.addProperty("autoAdvanceAP", 1);
                data.add("autoAdvanceBefore", autoBefore);
                data.add("autoAdvanceAfter", clockJson());
                data.add("autoAdvanceCrossed", autoCrossed);
                data.addProperty("revision", model.revision());
                speech.message = speech.message + "；连续3次玩家发言未推进时间，自动推进1AP";
            } else {
                data.addProperty("autoAdvanced", false);
            }
            data.addProperty("playerSpeechWithoutTime", model.playerSpeechWithoutTime);
            return speech;
        }
    }

    // ==================== 移动 ====================

    /**
     * 移动角色。
     * <p>
     * 校验 idle &gt;= 路径 cost，成功后只从该角色自己的 idle 里扣掉 cost
     * （{@code lastActionAP += cost}），<b>不推进世界时钟</b>。
     * 不支持强制/传送移动：idle 不足时只能先推进世界时间，再移动。
     * </p>
     * <p>
     * 例外：非主角角色移动后若出现在主角所在舞台（与主角同 POI 且 PRESENT，即“前台”），
     * 其 idle 直接归零（{@code lastActionAP = absoluteAP}）；
     * 主角自己不受这条规则影响，仍按路径 cost 扣减。
     * </p>
     */
    public Result moveCharacter(String characterId, String to, List<String> via) {
        synchronized (mutex) {
            WorldModel.CharacterState c = model.character(characterId);
            if (c == null) {
                return Result.fail("CHARACTER_NOT_FOUND", "角色不存在：" + characterId, null);
            }
            if (to == null || model.poi(to) == null) {
                return Result.fail("POI_NOT_FOUND", "目标 POI 不存在：" + to, null);
            }
            if (c.poiId.equals(to)) {
                return Result.fail("ALREADY_THERE", "角色已经在目标 POI：" + to, null);
            }
            WorldModel.PathResult path = model.findPath(c.poiId, to, via);
            if (path == null || !path.found) {
                JsonObject details = new JsonObject();
                details.addProperty("characterId", characterId);
                details.addProperty("from", c.poiId);
                details.addProperty("to", to);
                JsonArray viaArray = new JsonArray();
                if (via != null) {
                    for (String v : via) {
                        viaArray.add(v);
                    }
                }
                details.add("via", viaArray);
                JsonArray reachable = new JsonArray();
                for (String poiId : model.travelCosts(c.poiId).keySet()) {
                    reachable.add(poiId);
                }
                details.add("reachable", reachable);
                return Result.fail("NO_PATH", "从 " + c.poiId + " 到 " + to + " 没有可用路径", details);
            }
            int cost = path.totalCost;
            int idleBefore = model.idleAP(characterId);
            if (idleBefore < cost) {
                JsonObject details = new JsonObject();
                details.addProperty("characterId", characterId);
                details.addProperty("from", c.poiId);
                details.addProperty("to", to);
                details.add("path", pathJson(path));
                details.addProperty("cost", cost);
                details.addProperty("idleAP", idleBefore);
                details.addProperty("shortfall", cost - idleBefore);
                details.addProperty("eligibleAtAbsoluteAP", c.lastActionAP + cost);
                details.add("currentClock", clockJson());
                return Result.fail("INSUFFICIENT_IDLE",
                        "角色 idle 不足：还差 " + (cost - idleBefore) + " AP（需要 " + cost + "，当前 idle " + idleBefore
                                + "）。移动不推进世界时间，可先调用 advance_time 让世界时间前进，idle 会随之回涨",
                        details);
            }

            String from = c.poiId;
            c.poiId = to;
            int idleAfter = idleBefore;
            // 非主角角色落到主角所在舞台（前台）时 idle 直接归零
            boolean enteredFrontStage = !characterId.equals(model.pcId()) && model.isOnStage(characterId);
            if (enteredFrontStage) {
                c.lastActionAP = model.absoluteAP();
                idleAfter = 0;
            } else {
                // 移动不推进世界时间：只从该角色自己的 idle 里扣掉路径 cost
                c.lastActionAP += cost;
                idleAfter = idleBefore - cost;
            }
            model.revision++;

            // 时钟不随移动变化：before/after 恒相等，crossed 恒为空
            JsonObject clock = clockJson();
            JsonObject data = new JsonObject();
            data.addProperty("characterId", characterId);
            data.addProperty("from", from);
            data.addProperty("to", to);
            data.addProperty("cost", cost);
            data.addProperty("idleBefore", idleBefore);
            data.addProperty("idleAfter", idleAfter);
            data.addProperty("idleReset", enteredFrontStage);
            data.add("path", pathJson(path));
            data.add("before", clock);
            data.add("after", clockJson());
            data.add("crossed", new JsonArray());
            data.addProperty("timeAdvanced", false);
            data.addProperty("stagePoi", model.stagePoiId());
            data.add("cast", castJson());
            data.addProperty("revision", model.revision());
            return Result.ok("已移动：" + from + " → " + to
                    + (enteredFrontStage ? "；已进入主角所在舞台，idle 归零" : ""), data);
        }
    }

    // ==================== 显隐 ====================

    /**
     * 设置角色在舞台上的显隐。只能对当前舞台 POI 的角色生效；主角必须保持出现。
     *
     * @param state present/show/出现 或 hidden/hide/隐藏
     */
    public Result setPresence(String characterId, String state) {
        synchronized (mutex) {
            WorldModel.CharacterState c = model.character(characterId);
            if (c == null) {
                return Result.fail("CHARACTER_NOT_FOUND", "角色不存在：" + characterId, null);
            }
            WorldModel.Presence target = parsePresence(state);
            if (target == null) {
                return Result.fail("INVALID_ARGUMENT", "state 只能是 present 或 hidden：" + state, null);
            }
            if (c.kind == WorldModel.Kind.PC) {
                if (target == WorldModel.Presence.HIDDEN) {
                    return Result.fail("PC_MUST_BE_PRESENT", "主角必须保持出现状态", null);
                }
                JsonObject data = presenceData(c, c.presence, WorldModel.Presence.PRESENT);
                data.addProperty("unchanged", true);
                return Result.ok("主角始终出现", data);
            }
            String stage = model.stagePoiId();
            if (stage == null || !stage.equals(c.poiId)) {
                JsonObject details = new JsonObject();
                details.addProperty("characterId", characterId);
                details.addProperty("poiId", c.poiId);
                details.addProperty("stagePoi", stage);
                return Result.fail("NOT_AT_STAGE_POI", "只能对当前舞台 POI 的角色设置显隐", details);
            }
            WorldModel.Presence old = c.presence;
            if (old == target) {
                JsonObject data = presenceData(c, old, target);
                data.addProperty("unchanged", true);
                return Result.ok("显隐状态未变化", data);
            }
            c.presence = target;
            model.revision++;
            JsonObject data = presenceData(c, old, target);
            data.addProperty("unchanged", false);
            return Result.ok((target == WorldModel.Presence.PRESENT ? "角色出现：" : "角色隐藏：") + c.name, data);
        }
    }

    // ==================== 角色场景 ====================

    /**
     * 设置单个角色的舞台表情/服装/站位。不改变世界时间、POI 或显隐。
     * 空参数表示不修改该项；三个参数全空时返回错误。
     */
    public Result setCharacterScene(String characterId, String expression, String outfit, String position) {
        synchronized (mutex) {
            WorldModel.CharacterState c = model.character(characterId);
            if (c == null) {
                return Result.fail("CHARACTER_NOT_FOUND", "角色不存在：" + characterId, null);
            }
            String exp = trim(expression);
            String out = trim(outfit);
            String rawPosition = trim(position);
            String pos = rawPosition.isEmpty() ? "" : normalizeStagePosition(rawPosition);
            if (!rawPosition.isEmpty() && pos == null) {
                return Result.fail("INVALID_ARGUMENT", "position 只能是 前/侧/后：" + position, null);
            }
            if (exp.isEmpty() && out.isEmpty() && pos.isEmpty()) {
                return Result.fail("INVALID_ARGUMENT", "expression/outfit/position 至少提供一个", null);
            }
            if (!exp.isEmpty()) {
                c.expression = exp;
            }
            if (!out.isEmpty()) {
                c.outfit = out;
            }
            if (!pos.isEmpty()) {
                c.stagePosition = pos;
            }
            model.revision++;
            JsonObject data = new JsonObject();
            data.addProperty("characterId", c.id);
            data.addProperty("name", c.name);
            data.addProperty("expression", c.expression);
            data.addProperty("outfit", c.outfit);
            data.addProperty("position", c.stagePosition);
            return Result.ok("场景已更新：" + c.name, data);
        }
    }

    private static String normalizeStagePosition(String value) {
        if (value == null) {
            return null;
        }
        switch (value.trim()) {
        case "前":
        case "front":
            return "前";
        case "侧":
        case "side":
            return "侧";
        case "后":
        case "back":
            return "后";
        default:
            return null;
        }
    }

    // ==================== 台词 ====================

    /**
     * 校验并返回一句公开台词，不再写入世界记录。
     * <p>
     * 实际投递由应用层完成：同 POI 的在场角色都会收到（后台角色之间也能互相说话）；
     * 只有玩家所在舞台上的台词会显示给玩家。
     * 玩家发言请走 {@link #playerSpeak(String, String)}，以便触发自动推进规则。
     * </p>
     */
    public Result say(String characterId, String text, String action) {
        synchronized (mutex) {
            WorldModel.CharacterState c = model.character(characterId);
            if (c == null) {
                return Result.fail("CHARACTER_NOT_FOUND", "角色不存在：" + characterId, null);
            }
            if (c.presence != WorldModel.Presence.PRESENT) {
                return Result.fail("NOT_PRESENT", "角色当前是隐藏状态，不能发言：" + characterId, null);
            }
            String body = trim(text);
            if (body.isEmpty()) {
                return Result.fail("INVALID_ARGUMENT", "台词不能为空", null);
            }
            String act = trim(action);
            model.revision++;

            JsonObject data = new JsonObject();
            data.addProperty("characterId", c.id);
            data.addProperty("speakerName", c.name);
            data.addProperty("text", body);
            data.addProperty("action", act);
            data.addProperty("poiId", c.poiId);
            data.add("clock", clockJson());
            data.addProperty("stagePoi", model.stagePoiId());
            data.addProperty("revision", model.revision());
            return Result.ok(c.name + "：" + body, data);
        }
    }

    // ==================== 短信 / 私信 ====================

    /**
     * 发送短信/私信。无视距离与位置：发送者可以在任何 POI、任何显隐状态。
     * <ul>
     *   <li>发给 PC/玩家：channel = SMS；</li>
     *   <li>发给其他角色：channel = PRIVATE，由应用层直接投递到接收者上下文。</li>
     * </ul>
     * 发送本身不推进时间、不重置玩家发言计数。
     */
    public Result sendMessage(String fromId, String toId, String text) {
        synchronized (mutex) {
            WorldModel.CharacterState from = model.character(fromId);
            if (from == null) {
                return Result.fail("CHARACTER_NOT_FOUND", "发送者不存在：" + fromId, null);
            }
            WorldModel.CharacterState to = model.character(toId);
            if (to == null) {
                return Result.fail("CHARACTER_NOT_FOUND", "接收者不存在：" + toId, null);
            }
            if (from.id.equals(to.id)) {
                return Result.fail("SELF_MESSAGE", "不能给自己发消息", null);
            }
            String body = trim(text);
            if (body.isEmpty()) {
                return Result.fail("INVALID_ARGUMENT", "消息内容不能为空", null);
            }
            String channel = to.id.equals(model.pcId()) ? "SMS" : "PRIVATE";
            model.revision++;

            JsonObject data = new JsonObject();
            data.addProperty("fromId", from.id);
            data.addProperty("fromName", from.name);
            data.addProperty("toId", to.id);
            data.addProperty("toName", to.name);
            data.addProperty("channel", channel);
            data.addProperty("text", body);
            data.add("clock", clockJson());
            data.addProperty("revision", model.revision());
            return Result.ok((channel.equals("SMS") ? "短信已发送给玩家：" : "私信已发送：") + to.name, data);
        }
    }

    // ==================== 存档 ====================

    public void save(File file) throws IOException {
        synchronized (mutex) {
            if (file == null) {
                throw new IOException("存档文件为空");
            }
            File parent = file.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw new IOException("无法创建存档目录：" + parent);
            }
            Files.write(file.toPath(), model.toJson().getBytes(StandardCharsets.UTF_8));
        }
    }

    public static WorldEngine load(File file) throws IOException {
        if (file == null || !file.isFile()) {
            throw new IOException("世界存档不存在：" + file);
        }
        String json = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        WorldModel model = WorldModel.fromJson(json);
        if (model == null) {
            throw new IOException("无法解析世界存档：" + file);
        }
        return new WorldEngine(model);
    }

    // ==================== 内部 ====================

    private int advanceInternal(int ap, boolean pauseAtBoundary, JsonArray crossed) {
        int remaining = ap;
        while (remaining > 0) {
            int budget = model.budget();
            if (model.spent >= budget) {
                model.switchPeriod();
                crossed.add(clockJson());
                continue;
            }
            int room = budget - model.spent;
            int take = remaining < room ? remaining : room;
            model.spent += take;
            model.absoluteAP += take;
            if (take > 0) {
                // 任何真实的时间推进都清空“连续玩家发言未推进时间”计数
                model.playerSpeechWithoutTime = 0;
            }
            remaining -= take;
            if (model.spent >= budget) {
                model.switchPeriod();
                crossed.add(clockJson());
                if (pauseAtBoundary && remaining > 0) {
                    break;
                }
            }
        }
        return remaining;
    }

    private JsonObject clockJson() {
        JsonObject o = new JsonObject();
        o.addProperty("day", model.day());
        o.addProperty("period", model.period().name());
        o.addProperty("periodName", model.period().cn());
        o.addProperty("startMinute", model.period().startMinute());
        o.addProperty("minutesPerAP", WorldModel.MINUTES_PER_AP);
        o.addProperty("spent", model.spent());
        o.addProperty("budget", model.budget());
        o.addProperty("absoluteAP", model.absoluteAP());
        o.addProperty("text", model.clockText());
        return o;
    }

    private JsonObject pathJson(WorldModel.PathResult path) {
        JsonObject o = new JsonObject();
        if (path == null) {
            o.addProperty("found", false);
            return o;
        }
        o.addProperty("found", path.found);
        o.addProperty("totalCost", path.totalCost);
        JsonArray pois = new JsonArray();
        for (String poiId : path.pois) {
            pois.add(poiId);
        }
        o.add("pois", pois);
        JsonArray legs = new JsonArray();
        for (WorldModel.Leg leg : path.legs) {
            JsonObject l = new JsonObject();
            l.addProperty("from", leg.from);
            l.addProperty("to", leg.to);
            l.addProperty("cost", leg.cost);
            legs.add(l);
        }
        o.add("legs", legs);
        return o;
    }

    private JsonArray castJson() {
        JsonArray arr = new JsonArray();
        for (WorldModel.CharacterState c : model.cast()) {
            JsonObject o = new JsonObject();
            o.addProperty("id", c.id);
            o.addProperty("name", c.name);
            o.addProperty("kind", c.kind.name());
            o.addProperty("presence", c.presence.name());
            o.addProperty("brief", c.brief);
            o.addProperty("idleAP", model.idleAP(c.id));
            arr.add(o);
        }
        return arr;
    }

    private JsonObject presenceData(WorldModel.CharacterState c, WorldModel.Presence old,
            WorldModel.Presence now) {
        JsonObject data = new JsonObject();
        data.addProperty("characterId", c.id);
        data.addProperty("from", old.name());
        data.addProperty("to", now.name());
        data.addProperty("stagePoi", model.stagePoiId());
        data.add("cast", castJson());
        data.addProperty("revision", model.revision());
        return data;
    }

    private static WorldModel.Presence parsePresence(String state) {
        if (state == null) {
            return null;
        }
        String s = state.trim().toLowerCase(Locale.ROOT);
        if (s.equals("present") || s.equals("show") || s.equals("出现")) {
            return WorldModel.Presence.PRESENT;
        }
        if (s.equals("hidden") || s.equals("hide") || s.equals("隐藏")) {
            return WorldModel.Presence.HIDDEN;
        }
        return null;
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    // ==================== 结果 ====================

    /** 结构化结果，MCP 层可直接序列化或转成工具文本。 */
    public static class Result {
        public boolean ok;
        public String code;
        public String message;
        public JsonObject data;

        public Result() {
        }

        public static Result ok(String message, JsonObject data) {
            Result r = new Result();
            r.ok = true;
            r.code = "OK";
            r.message = message;
            r.data = data == null ? new JsonObject() : data;
            return r;
        }

        public static Result fail(String code, String message, JsonObject data) {
            Result r = new Result();
            r.ok = false;
            r.code = code;
            r.message = message;
            r.data = data == null ? new JsonObject() : data;
            return r;
        }

        public String toJson() {
            return new Gson().toJson(this);
        }
    }
}
