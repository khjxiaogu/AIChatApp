package com.khjxiaogu.aiwuxia.apps;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.world.WorldEngine;
import com.khjxiaogu.aiwuxia.world.WorldModel;

/**
 * 一次会话/一个用户的世界运行态，以及本应用独立的存档。
 * <p>
 * 存档格式（{@code save/world/<app>/<user>/save.json}）：
 * </p>
 * <pre>
 * {
 *   "version": 1,
 *   "appName": "...", "userId": "...", "season": "...",
 *   "options": ["..."],
 *   "world": { ...WorldModel 存档 JSON：省略内置地点/连接，只保留该存档的额外地点/连接... },
 *   "director": { ...导演自己的 WorldActorContext... },
 *   "actors": { "characterId": { ...WorldActorContext... } }
 * }
 * </pre>
 * <p>
 * 内置地图（种子里的地点与连接）不写进存档：读档时先由当前种子重建内置地图，再叠加存档里的
 * 额外地点/连接与时钟、角色等运行状态；旧存档里残留的内置地点/连接在下次保存后自然消失。
 * </p>
 * <p>
 * 回合快照环放在同目录的 {@code snapshots/} 目录里，<b>每份快照一个文件</b>
 * （{@code snapshot-<id>.json}，最近 5 份，新的覆盖最旧的），用于撤回/重说时恢复世界与各 AI 上下文；
 * 它不依赖玩家会话的通用历史，也不写进 {@code save.json}。
 * </p>
 * <p>
 * 它不依赖玩家会话的通用历史存档；玩家历史仍由 AISession 保存，世界/演员状态在这里独立保存。
 * </p>
 */
public class WorldAppRuntime {

    public static final int VERSION = 1;
    /** 回合快照上限：只保留最近 5 轮，新的覆盖最旧的。 */
    public static final int SNAPSHOT_LIMIT = 5;
    /** 回合快照目录名，与 save.json 同目录；目录里每份快照一个文件。 */
    public static final String SNAPSHOT_DIR = "snapshots";
    /** 快照文件名前缀与后缀：{@code snapshot-<id>.json}。 */
    public static final String SNAPSHOT_PREFIX = "snapshot-";
    public static final String SNAPSHOT_SUFFIX = ".json";
    /** 旧版把所有快照放在一个文件里的名字；导入后在下一次保存时删除。 */
    private static final String LEGACY_SNAPSHOT_FILE = "snapshots.json";

    private final String appName;
    private final String userId;
    private final String season;
    private final File saveFile;
    /** 快照目录；saveFile 没有父目录时为 null（不持久化快照）。 */
    private final File snapshotDir;
    /** 旧版单文件快照；导入后在下一次保存时删除。 */
    private final File legacySnapshotFile;
    private final WorldEngine engine;
    /**
     * 内置地图基底（种子的深拷贝）：只取它的地点/连接判断哪些内容内置，不随运行期状态变化。
     * <p>保存/快照时据此过滤掉内置地图，读档/恢复快照时据此重建内置地图。</p>
     */
    private final WorldModel builtinBase;
    private final Map<String, WorldActorContext> actors = new LinkedHashMap<>();
    private WorldActorContext director = new WorldActorContext("director");
    /** 当前待选选项；随世界存档持久化。 */
    private final List<String> options = new ArrayList<>();
    /** 每轮开始前的世界快照（世界 + 导演/演员上下文 + 选项），按旧→新排列。 */
    private final List<Snapshot> snapshots = new ArrayList<>();
    /** 最近一次 {@link #restoreSnapshot()} 弹出的快照；重说没真正跑起来时用它放回环里。 */
    private Snapshot lastRestored;
    /** 快照 id 序列；新的快照取 {@code ++snapshotSeq}，文件名按它排序。 */
    private long snapshotSeq;
    /**
     * 是否从磁盘存档恢复（true）还是由种子新建（false）。
     * <p>世界存档只在开始演出后才会写盘，所以“能从磁盘读到存档”就说明这局已经开过，
     * 用于旧存档/迁移存档缺少会话阶段记录时直接恢复为 STARTED，而不是重新起名。</p>
     */
    private boolean restoredFromSave;
    /** 玩家给存档起的名字（显示在存档列表里）；空串表示用玩家名显示。 */
    /** 每次成功写盘后的回调（用于刷新存档列表缓存）。 */
    private java.util.function.Consumer<WorldAppRuntime> saveListener;

    /** 一份回合快照：id 决定文件顺序，data 是完整的快照 JSON。 */
    private static final class Snapshot {
        final long id;
        final JsonObject data;

        Snapshot(long id, JsonObject data) {
            this.id = id;
            this.data = data;
        }
    }

    private WorldAppRuntime(File saveFile, String appName, String userId, String season, WorldEngine engine,
            WorldModel builtinBase) {
        this.saveFile = saveFile;
        this.snapshotDir = snapshotDirFor(saveFile);
        this.legacySnapshotFile = legacySnapshotFileFor(saveFile);
        this.appName = appName;
        this.userId = userId;
        this.season = season == null ? "春" : season;
        this.engine = engine;
        this.builtinBase = builtinBase == null ? new WorldModel("world") : builtinBase;
    }

    /** 快照目录：与存档同目录；存档没有父目录时返回 null。 */
    private static File snapshotDirFor(File saveFile) {
        if (saveFile == null) {
            return null;
        }
        File parent = saveFile.getParentFile();
        return parent == null ? null : new File(parent, SNAPSHOT_DIR);
    }

    /** 旧版单文件快照路径；与存档同目录。 */
    private static File legacySnapshotFileFor(File saveFile) {
        if (saveFile == null) {
            return null;
        }
        File parent = saveFile.getParentFile();
        return parent == null ? null : new File(parent, LEGACY_SNAPSHOT_FILE);
    }

    /** 单份快照文件：{@code snapshot-<id>.json}。 */
    private static File snapshotFileOf(File dir, long id) {
        return new File(dir, SNAPSHOT_PREFIX + id + SNAPSHOT_SUFFIX);
    }

    /** 从 {@code snapshot-<id>.json} 解析 id；不匹配时返回 -1。 */
    private static long parseSnapshotId(String name) {
        if (name == null || !name.startsWith(SNAPSHOT_PREFIX) || !name.endsWith(SNAPSHOT_SUFFIX)) {
            return -1;
        }
        String id = name.substring(SNAPSHOT_PREFIX.length(), name.length() - SNAPSHOT_SUFFIX.length());
        try {
            long value = Long.parseLong(id);
            return value > 0 ? value : -1;
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    /**
     * 读取独立存档；没有或损坏时用 seed 创建一个新世界。
     */
    public static WorldAppRuntime loadOrCreate(File saveFile, WorldModel seed, String appName, String userId,
            String season) {
        WorldModel loaded = null;
        WorldActorContext loadedDirector = null;
        Map<String, WorldActorContext> loadedActors = new LinkedHashMap<>();
        List<String> loadedOptions = new ArrayList<>();
        List<Snapshot> loadedSnapshots = new ArrayList<>();
        long loadedSnapshotSeq = 0L;
        boolean hasSnapshotFiles = false;
        // 快照环：snapshots/snapshot-<id>.json，一份快照一个文件，按 id 排序
        File snapshotDir = snapshotDirFor(saveFile);
        if (snapshotDir != null && snapshotDir.isDirectory()) {
            File[] files = snapshotDir.listFiles((dir, name) -> parseSnapshotId(name) > 0);
            if (files != null) {
                hasSnapshotFiles = files.length > 0;
                Map<Long, File> fileById = new TreeMap<>();
                for (File file : files) {
                    long id = parseSnapshotId(file.getName());
                    if (id > 0) {
                        fileById.put(id, file);
                    }
                }
                for (Map.Entry<Long, File> entry : fileById.entrySet()) {
                    long id = entry.getKey();
                    try {
                        JsonObject data = JsonParser.parseString(new String(
                                Files.readAllBytes(entry.getValue().toPath()), StandardCharsets.UTF_8))
                                .getAsJsonObject();
                        loadedSnapshots.add(new Snapshot(id, data));
                        loadedSnapshotSeq = Math.max(loadedSnapshotSeq, id);
                    } catch (Throwable ex) {
                        ex.printStackTrace();
                    }
                }
                while (loadedSnapshots.size() > SNAPSHOT_LIMIT) {
                    loadedSnapshots.remove(0);
                }
            }
        }
        // 兼容旧版：snapshots.json 单文件（`snapshots` 数组），导入后在保存时删除旧文件
        File legacySnapshotFile = legacySnapshotFileFor(saveFile);
        if (!hasSnapshotFiles && legacySnapshotFile != null && legacySnapshotFile.isFile()) {
            try {
                JsonObject snapRoot = JsonParser.parseString(new String(
                        Files.readAllBytes(legacySnapshotFile.toPath()), StandardCharsets.UTF_8))
                        .getAsJsonObject();
                if (snapRoot.has("snapshots") && snapRoot.get("snapshots").isJsonArray()) {
                    for (JsonElement element : snapRoot.getAsJsonArray("snapshots")) {
                        if (element != null && element.isJsonObject()) {
                            loadedSnapshots.add(new Snapshot(++loadedSnapshotSeq, element.getAsJsonObject()));
                        }
                    }
                    while (loadedSnapshots.size() > SNAPSHOT_LIMIT) {
                        loadedSnapshots.remove(0);
                    }
                }
            } catch (Throwable ex) {
                ex.printStackTrace();
            }
        }
        if (saveFile != null && saveFile.isFile()) {
            try {
                JsonObject root = JsonParser
                        .parseString(new String(Files.readAllBytes(saveFile.toPath()), StandardCharsets.UTF_8))
                        .getAsJsonObject();
                JsonElement world = root.get("world");
                if (world != null && world.isJsonObject()) {
                    loaded = WorldModel.fromJson(world.toString());
                }
                if (root.has("director") && root.get("director").isJsonObject()) {
                    loadedDirector = WorldActorContext.fromJsonObject(root.getAsJsonObject("director"));
                    loadedDirector.characterId = "director";
                }
                JsonObject actorJson = root.has("actors") && root.get("actors").isJsonObject()
                        ? root.getAsJsonObject("actors")
                        : null;
                if (actorJson != null) {
                    for (Map.Entry<String, JsonElement> entry : actorJson.entrySet()) {
                        if (entry.getValue() != null && entry.getValue().isJsonObject()) {
                            WorldActorContext context = WorldActorContext
                                    .fromJsonObject(entry.getValue().getAsJsonObject());
                            context.characterId = entry.getKey();
                            loadedActors.put(entry.getKey(), context);
                        }
                    }
                }
                if (root.has("options") && root.get("options").isJsonArray()) {
                    for (JsonElement element : root.getAsJsonArray("options")) {
                        if (element != null && element.isJsonPrimitive()) {
                            String value = element.getAsString();
                            if (value != null && !value.trim().isEmpty()) {
                                loadedOptions.add(value.trim());
                            }
                        }
                    }
                }
                // 兼容旧格式：快照曾内嵌在 save.json 里；独立快照文件存在时以独立文件为准
                if (loadedSnapshots.isEmpty() && root.has("snapshots") && root.get("snapshots").isJsonArray()) {
                    for (JsonElement element : root.getAsJsonArray("snapshots")) {
                        if (element != null && element.isJsonObject()) {
                            loadedSnapshots.add(new Snapshot(++loadedSnapshotSeq, element.getAsJsonObject()));
                        }
                    }
                    while (loadedSnapshots.size() > SNAPSHOT_LIMIT) {
                        loadedSnapshots.remove(0);
                    }
                }
            } catch (Throwable ex) {
                ex.printStackTrace();
            }
        }
        // 内置地图来自种子（每次读档都由当前配置重建），存档只提供额外地点/连接与运行状态。
        // 基底单独深拷贝一份，运行期再怎么增删地图也不会影响“内置地图”的判断。
        WorldModel builtinBase = seed == null ? new WorldModel("world") : seed.copy();
        WorldModel model;
        if (loaded == null) {
            // 新存档：直接用种子（内置地图全量）；没有种子时退化为空世界
            model = seed == null ? builtinBase.copy() : seed;
        } else if (seed == null) {
            // 没有种子可对齐：把存档里的地图整体当作额外内容保留
            model = loaded;
        } else {
            // 旧/新存档：内置地图以种子为准，叠加存档里的额外地点/连接与运行状态
            model = WorldModel.mergeOver(builtinBase, loaded);
        }
        if (model == null) {
            model = new WorldModel("world");
        }
        WorldEngine engine = new WorldEngine(model);
        WorldAppRuntime runtime = new WorldAppRuntime(saveFile, appName, userId, season, engine, builtinBase);
        runtime.restoredFromSave = loaded != null;
        if (loadedDirector != null) {
            runtime.director = loadedDirector;
        }
        runtime.actors.putAll(loadedActors);
        runtime.options.addAll(loadedOptions);
        runtime.snapshots.addAll(loadedSnapshots);
        runtime.snapshotSeq = loadedSnapshotSeq;
        runtime.ensureActors();
        return runtime;
    }

    public WorldEngine engine() {
        return engine;
    }

    public WorldModel world() {
        return engine.model();
    }

    /** 是否从磁盘存档恢复（false 表示由种子新建、还没正式开局）。 */
    public boolean restoredFromSave() {
        return restoredFromSave;
    }

    /** 注册写盘后的回调（存档列表缓存使用）。 */
    public void setSaveListener(java.util.function.Consumer<WorldAppRuntime> listener) {
        this.saveListener = listener;
    }

    /** 生成存档列表需要的摘要（不落盘；存档名由 SQLite 缓存单独维护，不属于存档内容）。 */
    public JsonObject summary() {
        WorldModel model = world();
        WorldModel.CharacterState pc = model.character(model.pcId());
        JsonObject meta = new JsonObject();
        meta.addProperty("playerName", pc == null || pc.name == null ? "" : pc.name);
        meta.addProperty("day", model.day());
        meta.addProperty("clock", model.clockText());
        meta.addProperty("started", saveFile != null && saveFile.isFile());
        meta.addProperty("updatedAt", System.currentTimeMillis());
        return meta;
    }

    /** 世界存档里玩家角色的名字；没有玩家角色时返回空串。 */
    public String playerName() {
        WorldModel model = world();
        WorldModel.CharacterState pc = model.character(model.pcId());
        return pc == null || pc.name == null ? "" : pc.name.trim();
    }

    /** 导演自己的历史/摘要，独立于玩家会话和每个演员。 */
    public WorldActorContext director() {
        return director;
    }

    public String season() {
        return season;
    }

    /** 当前待选选项；由应用在每轮结束/补生成时整体替换。 */
    public synchronized List<String> options() {
        return new ArrayList<>(options);
    }

    /** 整体替换待选选项；空白项会被忽略。 */
    public synchronized void setOptions(List<String> values) {
        options.clear();
        if (values != null) {
            for (String value : values) {
                if (value != null && !value.trim().isEmpty()) {
                    options.add(value.trim());
                }
            }
        }
    }

    // ── 回合快照（撤回 / 重说） ─────────────────────────────

    /**
     * 在回合开始前保存一份完整快照：世界状态、导演与全部演员上下文、当前选项。
     * <p>最多保留 {@link #SNAPSHOT_LIMIT} 份，新的覆盖最旧的；落盘时每份写成
     * {@code snapshots/snapshot-<id>.json}（见 {@link #save()}）。</p>
     */
    public synchronized void pushSnapshot() {
        long id = ++snapshotSeq;
        JsonObject snapshot = new JsonObject();
        snapshot.addProperty("id", id);
        snapshot.add("world", world().toSaveObject(builtinBase));
        snapshot.add("director", director.toJsonObject());
        JsonObject actorJson = new JsonObject();
        for (Map.Entry<String, WorldActorContext> entry : actors.entrySet()) {
            actorJson.add(entry.getKey(), entry.getValue().toJsonObject());
        }
        snapshot.add("actors", actorJson);
        JsonArray optionJson = new JsonArray();
        for (String option : options) {
            optionJson.add(option);
        }
        snapshot.add("options", optionJson);
        snapshots.add(new Snapshot(id, snapshot));
        lastRestored = null;
        while (snapshots.size() > SNAPSHOT_LIMIT) {
            snapshots.remove(0);
        }
    }

    /** 当前可回退的回合数。 */
    public synchronized int snapshotCount() {
        return snapshots.size();
    }

    /**
     * 恢复最近一份快照并把它从环里移除；世界、导演/演员上下文与选项都回到该回合开始前。
     *
     * @return 没有可恢复的快照时返回 {@code false}
     */
    public synchronized boolean restoreSnapshot() {
        if (snapshots.isEmpty()) {
            return false;
        }
        Snapshot restored = snapshots.remove(snapshots.size() - 1);
        lastRestored = restored;
        JsonObject snapshot = restored.data;
        JsonElement worldJson = snapshot.get("world");
        if (worldJson != null && worldJson.isJsonObject()) {
            // 快照里的 world 同样只存额外地图；恢复时用内置地图基底重建再叠加，
            // 旧版快照里带的内置地点/连接会在合并时被丢弃
            WorldModel partial = WorldModel.fromJson(worldJson.toString());
            if (partial != null) {
                engine.replaceModel(WorldModel.mergeOver(builtinBase, partial));
            }
        }
        if (snapshot.has("director") && snapshot.get("director").isJsonObject()) {
            // 被替换掉的上下文里未提交的压缩事务直接放弃：历史零改动，不写到恢复后的上下文上
            director.discardPendingCompaction();
            director = WorldActorContext.fromJsonObject(snapshot.getAsJsonObject("director"));
            director.characterId = "director";
        }
        // 被替换掉的演员上下文里未提交的压缩事务直接放弃：历史零改动，不写到恢复后的上下文上
        for (WorldActorContext context : actors.values()) {
            context.discardPendingCompaction();
        }
        actors.clear();
        if (snapshot.has("actors") && snapshot.get("actors").isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : snapshot.getAsJsonObject("actors").entrySet()) {
                if (entry.getValue() != null && entry.getValue().isJsonObject()) {
                    WorldActorContext context = WorldActorContext
                            .fromJsonObject(entry.getValue().getAsJsonObject());
                    context.characterId = entry.getKey();
                    actors.put(entry.getKey(), context);
                }
            }
        }
        options.clear();
        if (snapshot.has("options") && snapshot.get("options").isJsonArray()) {
            for (JsonElement element : snapshot.getAsJsonArray("options")) {
                if (element != null && element.isJsonPrimitive()) {
                    String value = element.getAsString();
                    if (value != null && !value.trim().isEmpty()) {
                        options.add(value.trim());
                    }
                }
            }
        }
        ensureActors();
        return true;
    }

    /**
     * 把最近一次 {@link #restoreSnapshot()} 弹出的快照放回环里（按 id 插回，超出上限仍丢最旧的）。
     * <p>
     * 供「重说」在本轮没有真正开始（配额不足、服务不可用等）时补偿：否则每点一次重说
     * 都会净消耗一份备份，连点几次就把最近 5 轮吃光了。
     * </p>
     */
    public synchronized void requeueLastRestoredSnapshot() {
        if (lastRestored == null) {
            return;
        }
        int index = snapshots.size();
        while (index > 0 && snapshots.get(index - 1).id > lastRestored.id) {
            index--;
        }
        snapshots.add(index, lastRestored);
        lastRestored = null;
        while (snapshots.size() > SNAPSHOT_LIMIT) {
            snapshots.remove(0);
        }
    }

    public WorldActorContext actor(String characterId) {
        if (characterId == null || characterId.isEmpty()) {
            characterId = "";
        }
        WorldActorContext context = actors.get(characterId);
        if (context == null) {
            context = new WorldActorContext(characterId);
            actors.put(characterId, context);
        }
        return context;
    }

    /**
     * 把一句公开台词投递给说话人所在 POI 的其他在场角色；演员发言时也给导演留一份。
     * <p>只投给说话当时同地点在场的角色，不回溯给后来到场的人；后台角色因此也能与同 POI 的人对话。</p>
     */
    public void deliverPublicLine(WorldModel.CharacterState speaker, String text, String action,
            boolean toDirector) {
        if (speaker == null || text == null || text.trim().isEmpty()) {
            return;
        }
        WorldModel.Poi poi = world().poi(speaker.poiId);
        String poiName = poi == null ? speaker.poiId : poi.name;
        String at = world().clockText();
        for (WorldModel.CharacterState character : world().presentAt(speaker.poiId)) {
            if (character.id.equals(speaker.id) || character.kind == WorldModel.Kind.PC) {
                continue;
            }
            actor(character.id).queueLine(speaker.id, speaker.name, text, action,
                    speaker.poiId, poiName, at);
        }
        if (toDirector) {
            director.queueLine(speaker.id, speaker.name, text, action, speaker.poiId, poiName, at);
        }
    }

    /**
     * 把本轮玩家台词在已收到它的演员待投递里统一替换成新文本。
     * <p>只改演员侧看到的内容，不动玩家会话历史，也不改世界状态。</p>
     *
     * @return 实际被改写的演员数量
     */
    public int rewritePlayerLine(String fromId, String newText) {
        if (fromId == null || newText == null) {
            return 0;
        }
        int changed = 0;
        for (WorldActorContext context : actors.values()) {
            if (context.replacePendingLine(fromId, newText)) {
                changed++;
            }
        }
        return changed;
    }

    /** 把私信直接投递给接收者；发给 PC 的短信由调用方在本轮渲染。 */
    public void deliverPrivateMessage(WorldModel.CharacterState from, String toId, String text,
            String channel) {
        if (from == null || toId == null || text == null || text.trim().isEmpty()) {
            return;
        }
        if (toId.equals(world().pcId())) {
            return;
        }
        actor(toId).queueMessage(from.id, from.name, text, channel, world().clockText());
    }

    public synchronized void save() throws IOException {
        // 存盘前先提交各上下文的历史压缩事务：摘要在本轮已经算完，这里只做“移出旧条目 + 写入新摘要”，
        // 保证存档（以及下面的快照同步）里包含提交后的摘要状态；摘要失败则零改动
        director.commitPendingCompaction();
        for (WorldActorContext context : actors.values()) {
            context.commitPendingCompaction();
        }
        if (saveFile == null) {
            return;
        }
        JsonObject root = new JsonObject();
        root.addProperty("version", VERSION);
        root.addProperty("appName", appName);
        root.addProperty("userId", userId);
        root.addProperty("season", season);
        JsonArray optionsJson = new JsonArray();
        for (String option : options) {
            optionsJson.add(option);
        }
        root.add("options", optionsJson);
        root.add("world", world().toSaveObject(builtinBase));
        root.add("director", director.toJsonObject());
        JsonObject actorJson = new JsonObject();
        for (Map.Entry<String, WorldActorContext> entry : actors.entrySet()) {
            actorJson.add(entry.getKey(), entry.getValue().toJsonObject());
        }
        root.add("actors", actorJson);

        String text = new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(root);
        writeAtomic(saveFile, text);
        // worldmeta.json 已废弃：存档列表摘要统一走 SQLite 缓存，保存时顺手清掉旧文件
        File dir = saveFile.getParentFile();
        if (dir != null) {
            new File(dir, "worldmeta.json").delete();
        }
        syncSnapshotFiles();
        if (saveListener != null) {
            try {
                saveListener.accept(this);
            } catch (Throwable t) {
                // 缓存刷新失败不能影响存档本身
                t.printStackTrace();
            }
        }
    }

    /**
     * 把快照环同步到 {@code snapshots/} 目录：每份快照一个 {@code snapshot-<id>.json}。
     * <p>
     * 只写内存里还没有文件的快照；环里已经没有的（被弹出或超出上限）连同磁盘上的
     * 遗留文件一起删掉。与 {@link #save()} 同一次调用里执行，保证世界存档和快照环
     * 不会一个更新一个不更新；旧版单文件 {@code snapshots.json} 在同步成功后删除。
     * </p>
     */
    private void syncSnapshotFiles() throws IOException {
        if (snapshotDir == null) {
            return;
        }
        if (!snapshotDir.isDirectory() && !snapshotDir.mkdirs()) {
            throw new IOException("无法创建世界快照目录：" + snapshotDir);
        }
        com.google.gson.Gson gson = new com.google.gson.GsonBuilder().setPrettyPrinting().create();
        Set<String> expected = new HashSet<>();
        for (Snapshot snapshot : snapshots) {
            File file = snapshotFileOf(snapshotDir, snapshot.id);
            expected.add(file.getName());
            if (!file.isFile()) {
                writeAtomic(file, gson.toJson(snapshot.data));
            }
        }
        File[] files = snapshotDir.listFiles((dir, name) -> parseSnapshotId(name) > 0);
        if (files != null) {
            for (File file : files) {
                if (!expected.contains(file.getName())) {
                    Files.deleteIfExists(file.toPath());
                }
            }
        }
        if (legacySnapshotFile != null && legacySnapshotFile.isFile()) {
            Files.deleteIfExists(legacySnapshotFile.toPath());
        }
    }

    /** 先写 {@code <file>.tmp} 再替换；替换失败时直接覆盖写。 */
    private static void writeAtomic(File file, String text) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("无法创建世界存档目录：" + parent);
        }
        File temp = new File(file.getParentFile(), file.getName() + ".tmp");
        Files.write(temp.toPath(), text.getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ex) {
            Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
            Files.deleteIfExists(temp.toPath());
        }
    }

    private void ensureActors() {
        for (WorldModel.CharacterState character : world().characters().values()) {
            actor(character.id);
        }
    }
}
