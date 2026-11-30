package com.khjxiaogu.aiwuxia.world;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * 世界模型：纯状态 + 只读查询，不依赖 MCP。
 * <p>
 * 负责保存世界时钟、地图、角色位置/显隐、舞台派生视图、台词与短信/私信记录，
 * 并提供 Dijkstra 寻路、旅行成本、舞台视图、未读消息、JSON 序列化等只读能力。
 * 所有会改变世界状态的操作都在 {@link WorldEngine} 中，MCP 层只消费这里的数据。
 * </p>
 * <p>
 * 舞台不是独立对象：舞台 = 主角当前所在 POI，cast = 该 POI 中
 * {@link Presence#PRESENT} 的角色。导演移动主角即可切舞台。
 * </p>
 * <p>
 * 时间映射：1 AP = 15 分钟游戏时间。默认一天 96 AP：
 * 上午 06:00-12:00（24 AP）、中午 12:00-17:00（20 AP）、
 * 傍晚 17:00-24:00（28 AP）、凌晨 00:00-06:00（24 AP）。
 * 进入凌晨（00:00）时 day++。
 * </p>
 */
public class WorldModel {

    /** 1 AP 对应的游戏分钟数。 */
    public static final int MINUTES_PER_AP = 15;

    /** 时段顺序：上午 → 中午 → 傍晚 → 凌晨 → 次日上午。 */
    public enum Period {
        MORNING("上午", 6 * 60), NOON("中午", 12 * 60), EVENING("傍晚", 17 * 60), DAWN("凌晨", 0);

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
                return NOON;
            case NOON:
                return EVENING;
            case EVENING:
                return DAWN;
            case DAWN:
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
    List<Line> lines = new ArrayList<>();
    List<Message> messages = new ArrayList<>();
    long lineSeq = 0;
    long messageSeq = 0;
    long revision = 0;
    /** 连续玩家发言且未推进时间的次数；达到 3 时由 WorldEngine 自动推进 1 AP。 */
    int playerSpeechWithoutTime = 0;

    /** 邻接表由 edges 派生，不参与序列化。 */
    transient Map<String, List<Adj>> adjacency = new HashMap<>();

    public WorldModel() {
        this("world");
    }

    public WorldModel(String worldId) {
        this.worldId = worldId == null || worldId.isEmpty() ? "world" : worldId;
        budgets.put(Period.MORNING, 24);
        budgets.put(Period.NOON, 20);
        budgets.put(Period.EVENING, 28);
        budgets.put(Period.DAWN, 24);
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

    public long lineSeq() {
        return lineSeq;
    }

    public long messageSeq() {
        return messageSeq;
    }

    public int playerSpeechWithoutTime() {
        return playerSpeechWithoutTime;
    }

    public int budget() {
        Integer b = budgets.get(period);
        return b == null ? 100 : b;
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

    public List<Line> lines() {
        return Collections.unmodifiableList(lines);
    }

    public List<Message> messages() {
        return Collections.unmodifiableList(messages);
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
     * 世界时钟文本，例如 {@code 第1天 上午 08:15（5/24 AP）}。
     * 1 AP = 15 分钟游戏时间，由时段起始分钟 + 已用 AP 换算。
     */
    public String clockText() {
        int minuteOfDay = period.startMinute() + spent * MINUTES_PER_AP;
        int hour = (minuteOfDay / 60) % 24;
        int minute = minuteOfDay % 60;
        return "第" + day + "天 " + period.cn() + " "
                + String.format(Locale.ROOT, "%02d:%02d", hour, minute)
                + "（" + spent + "/" + budget() + " AP）";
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

    /** 导演/演员每轮开头使用的舞台视图；只给当前舞台 POI 的 cast 与台词。 */
    public StageView stageView(int lineLimit) {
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
        List<Line> recent = new ArrayList<>();
        if (stage != null && lineLimit > 0) {
            for (int i = lines.size() - 1; i >= 0 && recent.size() < lineLimit; i--) {
                Line l = lines.get(i);
                if (stage.equals(l.poiId)) {
                    recent.add(0, l);
                }
            }
        }
        StageView view = new StageView();
        view.poiId = stage;
        view.poiName = p == null ? "" : p.name;
        view.poiDescription = p == null ? "" : p.description;
        view.clockText = clockText();
        view.revision = revision;
        view.cast = castView;
        view.lines = recent;
        return view;
    }

    /** 未读消息：发给 PC 的是 SMS，发给其他角色的是 PRIVATE。 */
    public List<Message> unreadMessagesFor(String characterId) {
        List<Message> result = new ArrayList<>();
        if (characterId == null) {
            return result;
        }
        for (Message m : messages) {
            if (!m.read && characterId.equals(m.toId)) {
                result.add(m);
            }
        }
        return result;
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
        if (period == Period.DAWN) {
            // 凌晨从 00:00 开始，是一天的分界
            day++;
        }
        spent = 0;
    }

    Line addLine(CharacterState speaker, String text, String action) {
        lineSeq++;
        Line line = new Line();
        line.seq = lineSeq;
        line.speakerId = speaker.id;
        line.speakerName = speaker.name;
        line.text = text;
        line.action = action == null ? "" : action;
        line.poiId = speaker.poiId;
        line.day = day;
        line.period = period;
        line.absoluteAP = absoluteAP;
        lines.add(line);
        while (lines.size() > 300) {
            lines.remove(0);
        }
        return line;
    }

    Message addMessage(CharacterState from, CharacterState to, String text) {
        messageSeq++;
        Message message = new Message();
        message.seq = messageSeq;
        message.fromId = from.id;
        message.fromName = from.name;
        message.toId = to.id;
        message.toName = to.name;
        message.channel = to.id.equals(pcId) ? "SMS" : "PRIVATE";
        message.text = text;
        message.day = day;
        message.period = period;
        message.absoluteAP = absoluteAP;
        message.read = false;
        messages.add(message);
        while (messages.size() > 500) {
            messages.remove(0);
        }
        return message;
    }

    int markMessagesRead(String characterId) {
        int count = 0;
        for (Message message : messages) {
            if (!message.read && characterId.equals(message.toId)) {
                message.read = true;
                count++;
            }
        }
        return count;
    }

    // ==================== 序列化 ====================

    public String toJson() {
        return new GsonBuilder().setPrettyPrinting().create().toJson(this);
    }

    public static WorldModel fromJson(String json) {
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        WorldModel model = new Gson().fromJson(json, WorldModel.class);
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
        if (model.lines == null) {
            model.lines = new ArrayList<>();
        }
        if (model.messages == null) {
            model.messages = new ArrayList<>();
        }
        if (model.budgets == null || model.budgets.isEmpty()) {
            model.budgets = new EnumMap<>(Period.class);
            model.budgets.put(Period.MORNING, 24);
            model.budgets.put(Period.NOON, 20);
            model.budgets.put(Period.EVENING, 28);
            model.budgets.put(Period.DAWN, 24);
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
        for (Line line : model.lines) {
            if (line.seq > model.lineSeq) {
                model.lineSeq = line.seq;
            }
        }
        for (Message message : model.messages) {
            if (message.seq > model.messageSeq) {
                model.messageSeq = message.seq;
            }
            if (message.channel == null) {
                message.channel = message.toId != null && message.toId.equals(model.pcId) ? "SMS" : "PRIVATE";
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
        /** 上次消耗 AP 的绝对时间；idle = absoluteAP - lastActionAP。 */
        public int lastActionAP;
        public int stageOrder;
        public String brief = "";
        public String sheet = "";

        public CharacterState() {
        }
    }

    public static class Line {
        public long seq;
        public String speakerId;
        public String speakerName;
        public String text;
        public String action = "";
        public String poiId;
        public int day;
        public Period period;
        public int absoluteAP;

        public Line() {
        }
    }

    public static class Message {
        public long seq;
        public String fromId;
        public String fromName;
        public String toId;
        public String toName;
        /** 发给 PC 时为 SMS，发给其他角色时为 PRIVATE。 */
        public String channel;
        public String text;
        public int day;
        public Period period;
        public int absoluteAP;
        public boolean read;

        public Message() {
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
        public List<Line> lines = new ArrayList<>();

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
