package com.khjxiaogu.aiwuxia.apps;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * 世界存档列表的 SQLite 缓存。
 * <p>
 * 每个玩家每个应用的存档摘要（存档名、玩家名、游戏内时间、更新时间、是否开局）存在
 * {@code world_saves} 表里，读档列表直接查表，不必扫描存档目录。
 * 写存档时由 {@link WorldAppRuntime} 的保存回调刷新；重命名/删除/迁移时同步更新。
 * 旧数据或缓存为空时由服务层扫描磁盘回填（{@link #replaceAll}）。
 * </p>
 */
public class WorldSaveCache {

    private final Connection db;

    public WorldSaveCache(Connection db) {
        this.db = db;
        ensureTable();
    }

    private void ensureTable() {
        if (db == null) {
            return;
        }
        try (Statement st = db.createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS world_saves ("
                    + "app TEXT NOT NULL, uid TEXT NOT NULL, slot TEXT NOT NULL,"
                    + "title TEXT, player_name TEXT, clock TEXT,"
                    + "day INTEGER NOT NULL DEFAULT 0, started INTEGER NOT NULL DEFAULT 0,"
                    + "updated_at INTEGER NOT NULL DEFAULT 0,"
                    + "PRIMARY KEY (app, uid, slot))");
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }

    /** 写入/覆盖一个存档摘要（已有行保留用户改过的存档名 title）。 */
    public synchronized void put(String app, String uid, String slot, JsonObject meta) {
        if (db == null || meta == null) {
            return;
        }
        try (PreparedStatement ps = db.prepareStatement(
                "INSERT INTO world_saves"
                        + "(app,uid,slot,title,player_name,clock,day,started,updated_at)"
                        + " VALUES(?,?,?,?,?,?,?,?,?)"
                        + " ON CONFLICT(app,uid,slot) DO UPDATE SET"
                        + " player_name=excluded.player_name, clock=excluded.clock,"
                        + " day=excluded.day, started=excluded.started,"
                        + " updated_at=excluded.updated_at")) {
            ps.setString(1, app);
            ps.setString(2, uid);
            ps.setString(3, slot);
            ps.setString(4, str(meta, "title"));
            ps.setString(5, str(meta, "playerName"));
            ps.setString(6, str(meta, "clock"));
            ps.setInt(7, intVal(meta, "day"));
            ps.setInt(8, boolVal(meta, "started") ? 1 : 0);
            ps.setLong(9, longVal(meta, "updatedAt"));
            ps.executeUpdate();
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }

    /** 只改存档名（重命名用），不改变“最近更新”的排序。 */
    public synchronized void setTitle(String app, String uid, String slot, String title) {
        if (db == null) {
            return;
        }
        try (PreparedStatement ps = db.prepareStatement(
                "UPDATE world_saves SET title = ? WHERE app = ? AND uid = ? AND slot = ?")) {
            ps.setString(1, title == null ? "" : title);
            ps.setString(2, app);
            ps.setString(3, uid);
            ps.setString(4, slot);
            ps.executeUpdate();
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }

    /** 删除一个存档行。 */
    public synchronized void delete(String app, String uid, String slot) {
        if (db == null) {
            return;
        }
        try (PreparedStatement ps = db.prepareStatement(
                "DELETE FROM world_saves WHERE app = ? AND uid = ? AND slot = ?")) {
            ps.setString(1, app);
            ps.setString(2, uid);
            ps.setString(3, slot);
            ps.executeUpdate();
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }

    /** 用一次磁盘扫描的结果整体替换该用户的缓存（旧数据回填用）。 */
    public synchronized void replaceAll(String app, String uid, List<JsonObject> rows) {
        if (db == null) {
            return;
        }
        try (PreparedStatement del = db.prepareStatement(
                "DELETE FROM world_saves WHERE app = ? AND uid = ?")) {
            del.setString(1, app);
            del.setString(2, uid);
            del.executeUpdate();
        } catch (SQLException e) {
            e.printStackTrace();
        }
        if (rows != null) {
            for (JsonObject row : rows) {
                if (row != null) {
                    put(app, uid, str(row, "slot"), row);
                }
            }
        }
    }

    /** 该用户已有多少条缓存。 */
    public synchronized int count(String app, String uid) {
        if (db == null) {
            return 0;
        }
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT COUNT(1) FROM world_saves WHERE app = ? AND uid = ?")) {
            ps.setString(1, app);
            ps.setString(2, uid);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (SQLException e) {
            e.printStackTrace();
            return 0;
        }
    }

    /** 该应用下某个槽是否已经有缓存行（槽 id 在应用内唯一，用于跳过不必要的磁盘扫描）。 */
    public synchronized boolean hasSlot(String app, String slot) {
        if (db == null) {
            return false;
        }
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT COUNT(1) FROM world_saves WHERE app = ? AND slot = ?")) {
            ps.setString(1, app);
            ps.setString(2, slot);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        } catch (SQLException e) {
            e.printStackTrace();
            return false;
        }
    }

    /** 该应用（所有玩家）已有多少条缓存；用于判断是否需要从磁盘回填。 */
    public synchronized int countByApp(String app) {
        if (db == null) {
            return 0;
        }
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT COUNT(1) FROM world_saves WHERE app = ?")) {
            ps.setString(1, app);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (SQLException e) {
            e.printStackTrace();
            return 0;
        }
    }

    /** 按更新时间倒序读取该用户的全部存档摘要。 */
    public synchronized List<JsonObject> list(String app, String uid) {
        List<JsonObject> rows = new ArrayList<>();
        if (db == null) {
            return rows;
        }
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT slot,title,player_name,clock,day,started,updated_at"
                        + " FROM world_saves WHERE app = ? AND uid = ? ORDER BY updated_at DESC")) {
            ps.setString(1, app);
            ps.setString(2, uid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    JsonObject row = new JsonObject();
                    row.addProperty("slot", rs.getString("slot"));
                    row.addProperty("title", rs.getString("title"));
                    row.addProperty("playerName", rs.getString("player_name"));
                    row.addProperty("clock", rs.getString("clock"));
                    row.addProperty("day", rs.getInt("day"));
                    row.addProperty("started", rs.getInt("started") != 0);
                    row.addProperty("updatedAt", rs.getLong("updated_at"));
                    rows.add(row);
                }
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return rows;
    }

    private static String str(JsonObject object, String key) {
        JsonElement element = object.get(key);
        return element == null || !element.isJsonPrimitive() ? "" : element.getAsString();
    }

    private static int intVal(JsonObject object, String key) {
        JsonElement element = object.get(key);
        try {
            return element == null || !element.isJsonPrimitive() ? 0 : element.getAsInt();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static long longVal(JsonObject object, String key) {
        JsonElement element = object.get(key);
        try {
            return element == null || !element.isJsonPrimitive() ? 0L : element.getAsLong();
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    private static boolean boolVal(JsonObject object, String key) {
        JsonElement element = object.get(key);
        try {
            return element != null && element.isJsonPrimitive() && element.getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
    }
}
