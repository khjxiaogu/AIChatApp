package com.khjxiaogu.aiwuxia.world;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonDeserializationContext;
import com.google.gson.JsonDeserializer;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * 世界模型：纯状态 + 只读查询，不依赖 MCP。
 * <p>
 * 负责保存世界时钟、地图、角色位置/显隐、舞台派生视图，
 * 并提供 Dijkstra 寻路、旅行成本、舞台视图、JSON 序列化等只读能力。
 * 台词/短信/私信不再在这里长期保存，而是由应用层投递到各角色的
 * pending 输入并进入各自的 {@code WorldActorContext} 历史。
 * </p>
 * <p>
 * 舞台不是独立对象：舞台 = 主角当前所在 POI，cast = 该 POI 中
 * {@link Presence#PRESENT} 的角色。导演移动主角即可切舞台。
 * </p>
 * <p>
 * 时间映射：1 AP = 15 分钟游戏时间。默认一天 96 AP：
 * 早上 06:00-12:00（24 AP）、下午 12:00-17:00（20 AP）、
 * 傍晚 17:00-20:00（12 AP）、夜晚 20:00-06:00（40 AP）。
 * 进入早上（06:00）时 day++。
 * </p>
 */
public class WorldModel {

    /** 1 AP 对应的游戏分钟数。 */
    public static final int MINUTES_PER_AP = 15;

    /**
     * 读档用 Gson：兼容旧时段名。
     * <p>
     * 旧存档里 budgets 的键/条目里的 period 可能是 NOON、DAWN；它们已经不在
     * {@link Period} 枚举里，默认 enum 适配器会把多个键都读成 null，触发
     * {@code duplicate key: null}。这里在反序列化时映射为 AFTERNOON/NIGHT。
     * </p>
     */
    private static final Gson STORAGE_GSON = new GsonBuilder()
            .registerTypeAdapter(Period.class, new JsonDeserializer<Period>() {
                @Override
                public Period deserialize(JsonElement json, java.lang.reflect.Type type,
                        JsonDeserializationContext context) {
                    if (json == null || json.isJsonNull()) {
                        return Period.MORNING;
                    }
                    String value = json.getAsString();
                    if (value == null) {
                        return Period.MORNING;
                    }
                    switch (value) {
                    case "NOON":
                        return Period.AFTERNOON;
                    case "DAWN":
                        return Period.NIGHT;
                    case "AFTERNOON":
                        return Period.AFTERNOON;
                    case "EVENING":
                        return Period.EVENING;
                    case "NIGHT":
                        return Period.NIGHT;
                    case "MORNING":
                    default:
                        return Period.MORNING;
                    }
                }
            }).create();

    /** 时段顺序：早上 → 下午 → 傍晚 → 夜晚 → 次日早上。夜晚覆盖 20:00 到次日 06:00。 */
    public enum Period {
        MORNING("早上", 6 * 60), AFTERNOON("下午", 12 * 60), EVENING("傍晚", 17 * 60), NIGHT("夜晚", 20 * 60);

        private final String cn;
        private final int startMinute;

        Period(String cn, int startMinute) {
            this.cn = cn;
            this.startMinute = startMinute;
        }

        public String cn() {
            return cn;
        }

        /** 该时段在一天中的起始分钟（0-1439）。 */
        public int startMinute() {
            return startMinute;
        }

        public Period next() {
            switch (this) {
            case MORNING:
                return AFTERNOON;
            case AFTERNOON:
                return EVENING;
            case EVENING:
                return NIGHT;
            case NIGHT:
            default:
                return MORNING;
            }
        }
    }

    /** 角色在舞台上的可见状态。 */
    public enum Presence {
        PRESENT("出现"), HIDDEN("隐藏");

        private final String cn;

        Presence(String cn) {
            this.cn = cn;
        }

        public String cn() {
            return cn;
        }
    }

    /** 角色类型。 */
    public enum Kind {
        PC("主要角色"), NPC("配角");

        private final String cn;

        Kind(String cn) {
            this.cn = cn;
        }

        public String cn() {
            return cn;
        }
    }

    // ==================== 世界状态（包内可见，供 WorldEngine 与 Gson 使用） ====================

    String worldId = "world";
    int day = 1;
    Period period = Period.MORNING;
    Map<Period, Integer> budgets = new EnumMap<>(Period.class);
    int spent = 0;
    int absoluteAP = 0;
    String pcId;
    Map<String, Poi> pois = new LinkedHashMap<>();
    List<Edge> edges = new ArrayList<>();
    Map<String, CharacterState> characters = new LinkedHashMap<>();
    long revision = 0;
    /** 连续玩家发言且未推进时间的次数；达到 3 时由 WorldEngine 自动推进 1 AP。 */
    int playerSpeechWithoutTime = 0;

    /** 邻接表由 edges 派生，不参与序列化。 */
    transient Map<String, List<Adj>> adjacency = new HashMap<>();

    /** 故事第一天的日期；由应用按配置注入，不参与序列化（存档仍然只存 day）。 */
    public transient LocalDate startDate;

    public WorldModel() {
        this("world");
    }

    public WorldModel(String worldId) {
        this.worldId = worldId == null || worldId.isEmpty() ? "world" : worldId;
        budgets.put(Period.MORNING, 24);
        budgets.put(Period.AFTERNOON, 20);
        budgets.put(Period.EVENING, 12);
        budgets.put(Period.NIGHT, 40);
        rebuildAdjacency();
    }

    // ==================== 构建 ====================

    public WorldModel addPoi(String id, String name, String description) {
        if (id == null || id.isEmpty()) {
            throw new IllegalArgumentException("POI id 不能为空");
        }
        Poi poi = new Poi();
        poi.id = id;
        poi.name = name == null || name.isEmpty() ? id : name;
        poi.description = description == null ? "" : description;
        pois.put(id, poi);
        return this;
    }

    public WorldModel addEdge(String from, String to, int cost, boolean directed) {
        if (from == null || to == null || from.equals(to)) {
            throw new IllegalArgumentException("边端点非法");
        }
        if (!pois.containsKey(from) || !pois.containsKey(to)) {
            throw new IllegalArgumentException("边端点不存在：" + from + " -> " + to);
        }
        if (cost <= 0) {
            throw new IllegalArgumentException("边 cost 必须大于 0");
        }
        Edge edge = new Edge();
        edge.from = from;
        edge.to = to;
        edge.cost = cost;
        edge.directed = directed;
        edge.enabled = true;
        edges.add(edge);
        rebuildAdjacency();
        return this;
    }

    public WorldModel addCharacter(String id, String name, Kind kind, String poiId, Presence presence,
            String brief, String sheet) {
        if (id == null || id.isEmpty()) {
            throw new IllegalArgumentException("角色 id 不能为空");
        }
        if (poiId == null || !pois.containsKey(poiId)) {
            throw new IllegalArgumentException("角色初始 POI 不存在：" + poiId);
        }
        CharacterState c = new CharacterState();
        c.id = id;
        c.name = name == null || name.isEmpty() ? id : name;
        c.kind = kind == null ? Kind.NPC : kind;
        c.poiId = poiId;
        c.presence = presence == null ? Presence.PRESENT : presence;
        c.brief = brief == null ? "" : brief;
        c.sheet = sheet == null ? "" : sheet;
        c.lastActionAP = 0;
        c.stageOrder = 0;
        characters.put(id, c);
        return this;
    }

    public WorldModel setPc(String characterId) {
        if (characterId != null && !characters.containsKey(characterId)) {
            throw new IllegalArgumentException("PC 角色不存在：" + characterId);
        }
        this.pcId = characterId;
        return this;
    }

    public WorldModel setBudget(Period p, int ap) {
        if (p == null || ap <= 0) {
            throw new IllegalArgumentException("时段预算非法");
        }
        budgets.put(p, ap);
        return this;
    }

    /**
     * 设置世界初始时钟（用于种子里的初始时段/初始位置）。
     * <p>initialPeriod 可取 MORNING/AFTERNOON/EVENING/NIGHT，
     * 也兼容旧名 NOON→AFTERNOON、DAWN→NIGHT。</p>
     */
    public WorldModel setInitialClock(int day, Period period, int spent) {
        if (day > 0) {
            this.day = day;
        }
        if (period != null) {
            this.period = period;
        }
        int value = Math.max(0, spent);
        int max = budget();
        this.spent = value > max ? max : value;
        this.absoluteAP = this.spent;
        return this;
    }

    // ==================== 只读查询 ====================

    public String worldId() {
        return worldId;
    }

    public int day() {
        return day;
    }

    public Period period() {
        return period;
    }

    public int spent() {
        return spent;
    }

    public int absoluteAP() {
        return absoluteAP;
    }

    public String pcId() {
        return pcId;
    }

    public long revision() {
        return revision;
    }

    public int playerSpeechWithoutTime() {
        return playerSpeechWithoutTime;
    }

    public int budget() {
        Integer b = budgets.get(period);
        if (b != null) {
            return b;
        }
        switch (period) {
        case MORNING:
            return 24;
        case AFTERNOON:
            return 20;
        case EVENING:
            return 12;
        case NIGHT:
        default:
            return 40;
        }
    }

    public Map<String, Poi> pois() {
        return Collections.unmodifiableMap(pois);
    }

    public List<Edge> edges() {
        return Collections.unmodifiableList(edges);
    }

    public Map<String, CharacterState> characters() {
        return Collections.unmodifiableMap(characters);
    }

    public Poi poi(String id) {
        return id == null ? null : pois.get(id);
    }

    public CharacterState character(String id) {
        return id == null ? null : characters.get(id);
    }

    /** 舞台 POI = 主角当前所在 POI。 */
    public String stagePoiId() {
        CharacterState pc = characters.get(pcId);
        return pc == null ? null : pc.poiId;
    }

    /**
     * 世界时钟文本。
     * <p>设置过故事开始日期时返回“2012年5月9日（周三） 早上 06:00（0/24 AP）”；
     * 否则退化为“第1天 早上 06:00（0/24 AP）”。1 AP = 15 分钟游戏时间。</p>
     */
    public String clockText() {
        int minuteOfDay = period.startMinute() + spent * MINUTES_PER_AP;
        int hour = (minuteOfDay / 60) % 24;
        int minute = minuteOfDay % 60;
        String time = String.format(Locale.ROOT, "%02d:%02d", hour, minute);
        LocalDate date = currentDate();
        if (date != null) {
            return date.getYear() + "年" + date.getMonthValue() + "月" + date.getDayOfMonth() + "日（星期"
                    + weekdayCn(date.getDayOfWeek()) + "） " + period.cn() + " " + time
                    + "（" + spent + "/" + budget() + " AP）";
        }
        return "第" + day + "天 " + period.cn() + " " + time + "（" + spent + "/" + budget() + " AP）";
    }

    /** 设置故事开始日期；由应用配置注入，不写进存档（存档仍只存 day）。 */
    public void setStartDate(LocalDate startDate) {
        this.startDate = startDate;
    }

    /** 当前游戏日期 = 故事开始日期 + (day - 1)；未配置开始日期时返回 null。 */
    public LocalDate currentDate() {
        LocalDate start = startDate;
        if (start == null) {
            return null;
        }
        return start.plusDays(Math.max(0, day - 1));
    }

    /** 中文星期（一/二/三/四/五/六/日）。 */
    public static String weekdayCn(DayOfWeek dayOfWeek) {
        if (dayOfWeek == null) {
            return "";
        }
        switch (dayOfWeek) {
        case MONDAY:
            return "一";
        case TUESDAY:
            return "二";
        case WEDNESDAY:
            return "三";
        case THURSDAY:
            return "四";
        case FRIDAY:
            return "五";
        case SATURDAY:
            return "六";
        case SUNDAY:
        default:
            return "日";
        }
    }

    public int idleAP(String characterId) {
        CharacterState c = characters.get(characterId);
        if (c == null) {
            return -1;
        }
        int idle = absoluteAP - c.lastActionAP;
        return idle < 0 ? 0 : idle;
    }

    /** 当前舞台 cast：舞台 POI 中所有 PRESENT 角色，按 stageOrder、id 排序。 */
    public List<CharacterState> cast() {
        List<CharacterState> result = new ArrayList<>();
        String stage = stagePoiId();
        if (stage == null) {
            return result;
        }
        for (CharacterState c : characters.values()) {
            if (stage.equals(c.poiId) && c.presence == Presence.PRESENT) {
                result.add(c);
            }
        }
        result.sort(new Comparator<CharacterState>() {
            @Override
            public int compare(CharacterState left, CharacterState right) {
                int byOrder = Integer.compare(left.stageOrder, right.stageOrder);
                return byOrder != 0 ? byOrder : left.id.compareTo(right.id);
            }
        });
        return result;
    }

    /**
     * 角色是否在舞台上：在舞台 POI 且 PRESENT。
     * <p>
     * cue 场外/隐藏角色时，MCP 层应据此判断是否允许公开发言：
     * 不在舞台的角色只能私信或发短信。
     * </p>
     */
    public boolean isOnStage(String characterId) {
        CharacterState c = character(characterId);
        String stage = stagePoiId();
        return c != null && stage != null && c.presence == Presence.PRESENT && stage.equals(c.poiId);
    }

    /** 只有舞台上的角色可以公开发言；场外/隐藏只能私信或发短信。 */
    public boolean canSpeakPublicly(String characterId) {
        return isOnStage(characterId);
    }

    /** 角色是否在舞台之外（不在舞台 POI，无论显隐）。 */
    public boolean isOffScene(String characterId) {
        CharacterState c = character(characterId);
        String stage = stagePoiId();
        return c != null && stage != null && !stage.equals(c.poiId);
    }

    /** 场外角色（不在舞台 POI）。cue 他们时不能给公开发言能力。 */
    public List<CharacterState> offSceneCharacters() {
        List<CharacterState> result = new ArrayList<>();
        String stage = stagePoiId();
        if (stage == null) {
            return result;
        }
        for (CharacterState c : characters.values()) {
            if (!stage.equals(c.poiId)) {
                result.add(c);
            }
        }
        return result;
    }

    /** 某个 POI 上的全部角色（含隐藏）。 */
    public List<CharacterState> charactersAt(String poiId) {
        List<CharacterState> result = new ArrayList<>();
        if (poiId == null) {
            return result;
        }
        for (CharacterState c : characters.values()) {
            if (poiId.equals(c.poiId)) {
                result.add(c);
            }
        }
        return result;
    }

    /** 某个 POI 上 PRESENT 的角色。 */
    public List<CharacterState> presentAt(String poiId) {
        List<CharacterState> result = new ArrayList<>();
        if (poiId == null) {
            return result;
        }
        for (CharacterState c : characters.values()) {
            if (poiId.equals(c.poiId) && c.presence == Presence.PRESENT) {
                result.add(c);
            }
        }
        return result;
    }

    /** 导演/演员每轮开头使用的舞台视图；只给当前舞台 POI 的 cast。 */
    public StageView stageView() {
        String stage = stagePoiId();
        Poi p = stage == null ? null : pois.get(stage);
        List<CharacterView> castView = new ArrayList<>();
        for (CharacterState c : cast()) {
            CharacterView v = new CharacterView();
            v.id = c.id;
            v.name = c.name;
            v.kind = c.kind;
            v.presence = c.presence;
            v.brief = c.brief;
            v.idleAP = idleAP(c.id);
            castView.add(v);
        }
        StageView view = new StageView();
        view.poiId = stage;
        view.poiName = p == null ? "" : p.name;
        view.poiDescription = p == null ? "" : p.description;
        view.clockText = clockText();
        view.revision = revision;
        view.cast = castView;
        return view;
    }

    /** 从 from 到所有可达 POI 的最短 cost；不可达的不出现在结果里。 */
    public Map<String, Integer> travelCosts(String from) {
        Map<String, Integer> result = new LinkedHashMap<>();
        if (from == null || !pois.containsKey(from)) {
            return result;
        }
        DijkstraResult d = dijkstra(from);
        for (Map.Entry<String, Integer> e : d.dist.entrySet()) {
            result.put(e.getKey(), e.getValue());
        }
        return result;
    }

    /**
     * 最短路径，支持 via 途经点。返回 found=false 表示不可达。
     */
    public PathResult findPath(String from, String to, List<String> via) {
        PathResult empty = new PathResult();
        if (from == null || to == null || !pois.containsKey(from) || !pois.containsKey(to)) {
            return empty;
        }
        List<String> stops = new ArrayList<>();
        stops.add(from);
        if (via != null) {
            for (String v : via) {
                if (v == null || v.isEmpty() || !pois.containsKey(v)) {
                    return empty;
                }
                if (!stops.get(stops.size() - 1).equals(v)) {
                    stops.add(v);
                }
            }
        }
        if (!stops.get(stops.size() - 1).equals(to)) {
            stops.add(to);
        }
        if (stops.size() == 1) {
            PathResult same = new PathResult();
            same.found = true;
            same.pois.add(from);
            return same;
        }
        PathResult result = new PathResult();
        for (int i = 0; i + 1 < stops.size(); i++) {
            PathResult leg = findPathInternal(stops.get(i), stops.get(i + 1));
            if (leg == null) {
                return empty;
            }
            for (String p : leg.pois) {
                if (!result.pois.isEmpty() && result.pois.get(result.pois.size() - 1).equals(p)) {
                    continue;
                }
                result.pois.add(p);
            }
            result.legs.addAll(leg.legs);
            result.totalCost += leg.totalCost;
        }
        result.found = true;
        return result;
    }

    private PathResult findPathInternal(String from, String to) {
        if (from.equals(to)) {
            PathResult same = new PathResult();
            same.found = true;
            same.pois.add(from);
            return same;
        }
        DijkstraResult d = dijkstra(from);
        if (!d.dist.containsKey(to)) {
            return null;
        }
        List<String> route = new ArrayList<>();
        String cur = to;
        while (cur != null) {
            route.add(0, cur);
            if (cur.equals(from)) {
                break;
            }
            cur = d.prev.get(cur);
        }
        if (route.isEmpty() || !route.get(0).equals(from)) {
            return null;
        }
        PathResult result = new PathResult();
        result.found = true;
        result.pois = route;
        result.totalCost = d.dist.get(to);
        for (int i = 0; i + 1 < route.size(); i++) {
            Leg leg = new Leg();
            leg.from = route.get(i);
            leg.to = route.get(i + 1);
            leg.cost = d.dist.get(leg.to) - d.dist.get(leg.from);
            result.legs.add(leg);
        }
        return result;
    }

    private static class DijkstraResult {
        final Map<String, Integer> dist = new HashMap<>();
        final Map<String, String> prev = new HashMap<>();
    }

    private DijkstraResult dijkstra(String from) {
        DijkstraResult result = new DijkstraResult();
        PriorityQueue<Node> queue = new PriorityQueue<>(new Comparator<Node>() {
            @Override
            public int compare(Node left, Node right) {
                return Integer.compare(left.cost, right.cost);
            }
        });
        result.dist.put(from, 0);
        queue.add(new Node(from, 0));
        while (!queue.isEmpty()) {
            Node node = queue.poll();
            Integer best = result.dist.get(node.poi);
            if (best == null || best.intValue() != node.cost) {
                continue;
            }
            List<Adj> nexts = adjacency.get(node.poi);
            if (nexts == null) {
                continue;
            }
            for (Adj adj : nexts) {
                int nd = node.cost + adj.cost;
                Integer old = result.dist.get(adj.to);
                if (old == null || nd < old.intValue()) {
                    result.dist.put(adj.to, nd);
                    result.prev.put(adj.to, node.poi);
                    queue.add(new Node(adj.to, nd));
                }
            }
        }
        return result;
    }

    private static class Node {
        final String poi;
        final int cost;

        Node(String poi, int cost) {
            this.poi = poi;
            this.cost = cost;
        }
    }

    void rebuildAdjacency() {
        adjacency = new HashMap<>();
        for (Edge edge : edges) {
            if (edge == null || edge.from == null || edge.to == null || edge.cost <= 0 || !edge.enabled) {
                continue;
            }
            addAdj(edge.from, edge.to, edge.cost);
            if (!edge.directed) {
                addAdj(edge.to, edge.from, edge.cost);
            }
        }
    }

    private void addAdj(String from, String to, int cost) {
        List<Adj> list = adjacency.get(from);
        if (list == null) {
            list = new ArrayList<>();
            adjacency.put(from, list);
        }
        Adj adj = new Adj();
        adj.to = to;
        adj.cost = cost;
        list.add(adj);
    }

    void switchPeriod() {
        period = period.next();
        if (period == Period.MORNING) {
            // 早上 06:00 是一天的分界；夜晚 20:00-06:00 属于同一天
            day++;
        }
        spent = 0;
    }

    // ==================== 内置地图 / 额外地图 ====================

    /**
     * 连接签名：端点、花费与方向相同的连接视为同一条连接。
     * <p>用于区分「种子里的内置连接」与「存档里的额外连接」；内置连接每次读档由种子重建，
     * 不写进存档。无向连接的端点不区分先后（A↔B 与 B↔A 视为同一条），有向连接保留方向。</p>
     */
    private static String edgeKey(Edge edge) {
        if (edge == null) {
            return "";
        }
        String from = edge.from == null ? "" : edge.from;
        String to = edge.to == null ? "" : edge.to;
        if (!edge.directed && from.compareTo(to) > 0) {
            String swap = from;
            from = to;
            to = swap;
        }
        return from + '\u0000' + to + '\u0000' + edge.cost + '\u0000' + (edge.directed ? '1' : '0');
    }

    /** 深拷贝当前模型（时钟、地图、角色等全部状态）；邻接表由边重建，开始日期一并复制。 */
    public WorldModel copy() {
        WorldModel copy = fromJson(toJson());
        if (copy == null) {
            copy = new WorldModel(worldId);
        }
        copy.startDate = startDate;
        return copy;
    }

    /**
     * 存档用 JSON 树：完整状态，但省略内置地图。
     * <p>
     * 内置地点/连接由应用种子在每次读档时重建，所以不写进存档；额外地点与额外连接
     * （包括连接内置地点与额外地点的边）会保留。旧存档里残留的内置地点/连接不需要主动清理，
     * 下一次保存时就不会再写回。
     * </p>
     *
     * @param builtinBase 由种子构建的内置地图；为 null 时所有地图内容都按额外内容保留
     * @return 可直接放进 {@code save.json} 的 world 对象
     */
    public JsonObject toSaveObject(WorldModel builtinBase) {
        JsonObject root = new Gson().toJsonTree(this).getAsJsonObject();
        Set<String> builtinPoiIds = builtinBase == null ? Collections.<String>emptySet()
                : builtinBase.pois.keySet();
        Set<String> builtinEdgeKeys = new HashSet<>();
        if (builtinBase != null) {
            for (Edge edge : builtinBase.edges) {
                builtinEdgeKeys.add(edgeKey(edge));
            }
        }
        JsonObject poisJson = root.getAsJsonObject("pois");
        if (poisJson != null) {
            for (String id : new ArrayList<>(poisJson.keySet())) {
                if (builtinPoiIds.contains(id)) {
                    poisJson.remove(id);
                }
            }
        }
        JsonElement edgesElement = root.get("edges");
        if (edgesElement != null && edgesElement.isJsonArray()) {
            JsonArray all = edgesElement.getAsJsonArray();
            JsonArray kept = new JsonArray();
            // toJsonTree 按 edges 列表顺序逐项输出，按下标对应即可判断每条边是否内置
            for (int i = 0; i < edges.size() && i < all.size(); i++) {
                if (!builtinEdgeKeys.contains(edgeKey(edges.get(i)))) {
                    kept.add(all.get(i));
                }
            }
            root.add("edges", kept);
        }
        return root;
    }

    /**
     * 读档合并：以内置地图为基底，套用存档里的额外地点、额外连接与全部运行状态。
     * <p>
     * 存档里与内置地点同 id 的地点、以及与内置连接同签名的连接都视为旧存档里的内置地图残留，
     * 直接丢弃（以内置定义为准）；其它地点/连接作为该存档的额外地图保留。旧存档不需要主动迁移，
     * 读档时被丢弃的内置内容会在下次保存后自然消失。
     * </p>
     *
     * @param builtinBase 由种子构建的内置地图，可为 null
     * @param saved       从存档读出的世界，可为 null
     * @return 合并后的世界；两者都为空时返回空世界
     */
    public static WorldModel mergeOver(WorldModel builtinBase, WorldModel saved) {
        if (builtinBase == null && saved == null) {
            return new WorldModel("world");
        }
        if (builtinBase == null) {
            return saved;
        }
        if (saved == null) {
            return builtinBase.copy();
        }
        WorldModel model = new WorldModel(saved.worldId == null || saved.worldId.isEmpty()
                ? builtinBase.worldId
                : saved.worldId);
        // 地图：内置地点/连接优先，存档里的额外地点/连接追加在后面
        model.pois.putAll(builtinBase.pois);
        model.edges.addAll(builtinBase.edges);
        Set<String> usedEdges = new HashSet<>();
        for (Edge edge : builtinBase.edges) {
            usedEdges.add(edgeKey(edge));
        }
        for (Poi poi : saved.pois.values()) {
            if (poi == null || poi.id == null || poi.id.isEmpty() || model.pois.containsKey(poi.id)) {
                continue;
            }
            model.pois.put(poi.id, poi);
        }
        for (Edge edge : saved.edges) {
            if (edge == null || edge.from == null || edge.to == null || edge.from.equals(edge.to)
                    || edge.cost <= 0) {
                continue;
            }
            if (!model.pois.containsKey(edge.from) || !model.pois.containsKey(edge.to)) {
                continue;
            }
            if (!usedEdges.add(edgeKey(edge))) {
                continue;
            }
            model.edges.add(edge);
        }
        // 运行状态以存档为准（存档里的时钟、位置、显隐、场景参数等）
        model.day = Math.max(1, saved.day);
        model.period = saved.period == null ? Period.MORNING : saved.period;
        if (saved.budgets != null && !saved.budgets.isEmpty()) {
            model.budgets = new EnumMap<>(saved.budgets);
        }
        model.spent = Math.max(0, saved.spent);
        model.absoluteAP = Math.max(0, saved.absoluteAP);
        model.revision = saved.revision;
        model.playerSpeechWithoutTime = Math.max(0, saved.playerSpeechWithoutTime);
        model.pcId = saved.pcId;
        if (saved.characters != null) {
            model.characters = new LinkedHashMap<>(saved.characters);
        }
        // 角色停在已经不存在的地点（种子删掉了该地点）时回落到第一个地点，避免卡死
        if (!model.pois.isEmpty()) {
            String fallback = model.pois.keySet().iterator().next();
            for (CharacterState c : model.characters.values()) {
                if (c.poiId == null || !model.pois.containsKey(c.poiId)) {
                    c.poiId = fallback;
                }
            }
        }
        model.rebuildAdjacency();
        return model;
    }

    // ==================== 序列化 ====================

    public String toJson() {
        return new GsonBuilder().setPrettyPrinting().create().toJson(this);
    }

    public static WorldModel fromJson(String json) {
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        WorldModel model = STORAGE_GSON.fromJson(json, WorldModel.class);
        if (model == null) {
            return null;
        }
        if (model.pois == null) {
            model.pois = new LinkedHashMap<>();
        }
        if (model.edges == null) {
            model.edges = new ArrayList<>();
        }
        if (model.characters == null) {
            model.characters = new LinkedHashMap<>();
        }
        if (model.budgets == null || model.budgets.isEmpty()) {
            model.budgets = new EnumMap<>(Period.class);
            model.budgets.put(Period.MORNING, 24);
            model.budgets.put(Period.AFTERNOON, 20);
            model.budgets.put(Period.EVENING, 12);
            model.budgets.put(Period.NIGHT, 40);
        }
        if (model.period == null) {
            model.period = Period.MORNING;
        }
        if (model.day <= 0) {
            model.day = 1;
        }
        if (model.playerSpeechWithoutTime < 0) {
            model.playerSpeechWithoutTime = 0;
        }
        for (CharacterState c : model.characters.values()) {
            if (c.kind == null) {
                c.kind = Kind.NPC;
            }
            if (c.presence == null) {
                c.presence = Presence.PRESENT;
            }
            if (c.brief == null) {
                c.brief = "";
            }
            if (c.sheet == null) {
                c.sheet = "";
            }
        }
        model.rebuildAdjacency();
        return model;
    }

    // ==================== DTO ====================

    public static class Poi {
        public String id;
        public String name;
        public String description;

        public Poi() {
        }
    }

    public static class Edge {
        public String from;
        public String to;
        public int cost;
        public boolean directed = true;
        public boolean enabled = true;

        public Edge() {
        }
    }

    public static class CharacterState {
        public String id;
        public String name;
        public Kind kind = Kind.NPC;
        public String poiId;
        public Presence presence = Presence.PRESENT;
        /** 累计消耗的可行动额度（AP）；idle = absoluteAP - lastActionAP。移动从这里扣，不推进世界时间。 */
        public int lastActionAP;
        public int stageOrder;
        public String brief = "";
        public String sheet = "";
        /** 导演设置的舞台表情/服装/站位；每个角色独立。 */
        public String expression = "微笑";
        public String outfit = "校服";
        public String stagePosition = "前";

        public CharacterState() {
        }
    }

    public static class Adj {
        public String to;
        public int cost;

        public Adj() {
        }
    }

    public static class CharacterView {
        public String id;
        public String name;
        public Kind kind;
        public Presence presence;
        public String brief;
        public int idleAP;

        public CharacterView() {
        }
    }

    public static class StageView {
        public String poiId;
        public String poiName;
        public String poiDescription;
        public String clockText;
        public long revision;
        public List<CharacterView> cast = new ArrayList<>();

        public StageView() {
        }
    }

    public static class Leg {
        public String from;
        public String to;
        public int cost;

        public Leg() {
        }
    }

    public static class PathResult {
        public boolean found;
        public List<String> pois = new ArrayList<>();
        public List<Leg> legs = new ArrayList<>();
        public int totalCost;

        public PathResult() {
        }
    }
}
