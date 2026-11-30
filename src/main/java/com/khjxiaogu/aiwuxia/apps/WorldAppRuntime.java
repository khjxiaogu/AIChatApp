package com.khjxiaogu.aiwuxia.apps;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
 *   "world": { ...WorldModel 原生 JSON... },
 *   "actors": { "characterId": { ...WorldActorContext... } },
 *   "narratives": ["最近几轮演出文本"]
 * }
 * </pre>
 * <p>
 * 它不依赖玩家会话的通用历史存档；玩家历史仍由 AISession 保存，世界/演员状态在这里独立保存。
 * </p>
 */
public class WorldAppRuntime {

    public static final int VERSION = 1;
    private static final int MAX_NARRATIVES = 20;

    private final String appName;
    private final String userId;
    private final String season;
    private final File saveFile;
    private final WorldEngine engine;
    private final Map<String, WorldActorContext> actors = new LinkedHashMap<>();
    private final List<String> narratives = new ArrayList<>();

    private WorldAppRuntime(File saveFile, String appName, String userId, String season, WorldEngine engine) {
        this.saveFile = saveFile;
        this.appName = appName;
        this.userId = userId;
        this.season = season == null ? "春" : season;
        this.engine = engine;
    }

    /**
     * 读取独立存档；没有或损坏时用 seed 创建一个新世界。
     */
    public static WorldAppRuntime loadOrCreate(File saveFile, WorldModel seed, String appName, String userId,
            String season) {
        WorldModel loaded = null;
        Map<String, WorldActorContext> loadedActors = new LinkedHashMap<>();
        List<String> loadedNarratives = new ArrayList<>();
        if (saveFile != null && saveFile.isFile()) {
            try {
                JsonObject root = JsonParser
                        .parseString(new String(Files.readAllBytes(saveFile.toPath()), StandardCharsets.UTF_8))
                        .getAsJsonObject();
                JsonElement world = root.get("world");
                if (world != null && world.isJsonObject()) {
                    loaded = WorldModel.fromJson(world.toString());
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
                if (root.has("narratives") && root.get("narratives").isJsonArray()) {
                    for (JsonElement element : root.getAsJsonArray("narratives")) {
                        if (element != null && !element.isJsonNull()) {
                            loadedNarratives.add(element.getAsString());
                        }
                    }
                }
            } catch (Throwable ex) {
                ex.printStackTrace();
            }
        }
        WorldModel model = loaded != null ? loaded : seed;
        if (model == null) {
            model = new WorldModel("world");
        }
        WorldEngine engine = new WorldEngine(model);
        WorldAppRuntime runtime = new WorldAppRuntime(saveFile, appName, userId, season, engine);
        runtime.actors.putAll(loadedActors);
        runtime.narratives.addAll(loadedNarratives);
        runtime.ensureActors();
        return runtime;
    }

    public WorldEngine engine() {
        return engine;
    }

    public WorldModel world() {
        return engine.model();
    }

    public String season() {
        return season;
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

    public void addNarrative(String text) {
        if (text == null || text.trim().isEmpty()) {
            return;
        }
        narratives.add(text.trim());
        while (narratives.size() > MAX_NARRATIVES) {
            narratives.remove(0);
        }
    }

    /** 最近若干轮演出，供导演续接。 */
    public List<String> recentNarratives(int count) {
        List<String> result = new ArrayList<>();
        int from = Math.max(0, narratives.size() - Math.max(0, count));
        for (int i = from; i < narratives.size(); i++) {
            result.add(narratives.get(i));
        }
        return result;
    }

    public void save() throws IOException {
        if (saveFile == null) {
            return;
        }
        JsonObject root = new JsonObject();
        root.addProperty("version", VERSION);
        root.addProperty("appName", appName);
        root.addProperty("userId", userId);
        root.addProperty("season", season);
        root.add("world", JsonParser.parseString(world().toJson()));
        JsonObject actorJson = new JsonObject();
        for (Map.Entry<String, WorldActorContext> entry : actors.entrySet()) {
            actorJson.add(entry.getKey(), entry.getValue().toJsonObject());
        }
        root.add("actors", actorJson);
        JsonArray narrativeJson = new JsonArray();
        for (String narrative : narratives) {
            narrativeJson.add(narrative);
        }
        root.add("narratives", narrativeJson);

        File parent = saveFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("无法创建世界存档目录：" + parent);
        }
        String text = new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(root);
        File temp = new File(saveFile.getParentFile(), saveFile.getName() + ".tmp");
        Files.write(temp.toPath(), text.getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(temp.toPath(), saveFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ex) {
            Files.write(saveFile.toPath(), text.getBytes(StandardCharsets.UTF_8));
            Files.deleteIfExists(temp.toPath());
        }
    }

    private void ensureActors() {
        for (WorldModel.CharacterState character : world().characters().values()) {
            actor(character.id);
        }
    }
}
