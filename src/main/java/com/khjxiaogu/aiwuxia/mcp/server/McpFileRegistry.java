package com.khjxiaogu.aiwuxia.mcp.server;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.llm.ToolResult;
import com.khjxiaogu.aiwuxia.state.GsonHelper;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContent;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContents;
import com.khjxiaogu.aiwuxia.state.history.message.MutableMessageContents;
import com.khjxiaogu.aiwuxia.state.history.message.PlainText;

/**
 * MCP 文件登记与已完成任务结果存储。
 * <p>
 * 记录通过上传接口写入、以及 MCP 工具生成并回传的文件：归属用户、来源（upload/generated）、
 * 大小、内容类型、文件名与保留期。上传接口与 {@code mcp_files} 工具用它按用户列出文件，
 * {@code /media} 入口用它拒绝过期文件，后台清扫用它判断哪些对象已经没有任何登记。
 * </p>
 * <p>
 * 使用 SQLite 持久化（重启后归属与过期时间仍然有效）。同一份内容（内容哈希相同）可以同时
 * 归属于多个用户：每个用户一行，清理时只有所有行都过期后才会请求物理删除。
 * </p>
 */
public final class McpFileRegistry implements AutoCloseable {

    /** 默认保留时间：24 小时。 */
    public static final long DEFAULT_RETENTION_MS = 24L * 60L * 60L * 1000L;
    /** 旧版默认保留时间，用于升级时延长仍有效的文件登记。 */
    private static final long LEGACY_RETENTION_MS = 6L * 60L * 60L * 1000L;
    /** 保留时间最短可配置值：1 分钟。 */
    private static final long MIN_RETENTION_MS = 60_000L;
    /** 保留时间系统属性名。 */
    public static final String RETENTION_PROPERTY = "mcpFileRetentionMs";
    /** 列表默认条数。 */
    public static final int DEFAULT_LIST_LIMIT = 50;
    /** 列表最大条数。 */
    public static final int MAX_LIST_LIMIT = 200;

    private static final Gson GSON = GsonHelper.getStorageGson();

    private final Connection database;
    private final File file;
    private final long retentionMs;

    private McpFileRegistry(Connection database, File file, long retentionMs) {
        this.database = database;
        this.file = file;
        this.retentionMs = retentionMs;
    }

    /**
     * 打开（或创建）文件登记表。
     *
     * @param file SQLite 文件路径
     * @return 登记表；数据库不可用时返回 null（文件功能降级为不可用）
     */
    public static McpFileRegistry open(File file) {
        if (file == null) {
            return null;
        }
        Connection connection = null;
        try {
            File parent = file.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            Class.forName("org.sqlite.JDBC");
            connection = DriverManager.getConnection("jdbc:sqlite:" + file.getAbsolutePath());
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA busy_timeout=5000");
                statement.execute("CREATE TABLE IF NOT EXISTS mcp_file ("
                        + "file_id TEXT NOT NULL,"
                        + "storage_key TEXT NOT NULL,"
                        + "uid TEXT NOT NULL,"
                        + "source TEXT NOT NULL,"
                        + "size INTEGER NOT NULL DEFAULT 0,"
                        + "content_type TEXT,"
                        + "filename TEXT,"
                        + "created_at INTEGER NOT NULL,"
                        + "expires_at INTEGER NOT NULL,"
                        + "PRIMARY KEY (file_id, uid))");
                statement.execute("CREATE INDEX IF NOT EXISTS idx_mcp_file_uid ON mcp_file(uid, expires_at)");
                statement.execute("CREATE INDEX IF NOT EXISTS idx_mcp_file_key ON mcp_file(storage_key)");
                statement.execute("CREATE INDEX IF NOT EXISTS idx_mcp_file_expires ON mcp_file(expires_at)");
                statement.execute("CREATE TABLE IF NOT EXISTS mcp_task_result ("
                        + "task_key TEXT PRIMARY KEY,"
                        + "success INTEGER NOT NULL,"
                        + "result_text TEXT NOT NULL,"
                        + "attachments TEXT NOT NULL,"
                        + "expires_at INTEGER NOT NULL)");
                statement.execute("CREATE INDEX IF NOT EXISTS idx_mcp_task_result_expires"
                        + " ON mcp_task_result(expires_at)");
            }
            long retentionMs = resolveRetentionMs();
            if (retentionMs == DEFAULT_RETENTION_MS) {
                try (PreparedStatement ps = connection.prepareStatement(
                        "UPDATE mcp_file SET expires_at = created_at + ?"
                                + " WHERE expires_at > ? AND expires_at - created_at = ?")) {
                    ps.setLong(1, retentionMs);
                    ps.setLong(2, System.currentTimeMillis());
                    ps.setLong(3, LEGACY_RETENTION_MS);
                    ps.executeUpdate();
                }
            }
            return new McpFileRegistry(connection, file, retentionMs);
        } catch (Throwable ex) {
            if (connection != null) {
                try {
                    connection.close();
                } catch (SQLException closeError) {
                    ex.addSuppressed(closeError);
                }
            }
            System.err.println("[MCP] 文件登记表打开失败：" + file + " " + ex);
            return null;
        }
    }

    /** 读取保留时间：{@code -DmcpFileRetentionMs}，默认 24 小时，最小 1 分钟。 */
    public static long resolveRetentionMs() {
        String raw = System.getProperty(RETENTION_PROPERTY, "").trim();
        if (raw.isEmpty()) {
            return DEFAULT_RETENTION_MS;
        }
        try {
            long value = Long.parseLong(raw);
            return value >= MIN_RETENTION_MS ? value : DEFAULT_RETENTION_MS;
        } catch (NumberFormatException ex) {
            return DEFAULT_RETENTION_MS;
        }
    }

    /** 当前生效的保留时间（毫秒）。 */
    public long getRetentionMs() {
        return retentionMs;
    }

    /** 登记表文件路径。 */
    public File getFile() {
        return file;
    }

    /**
     * 登记一次上传：同一用户重复上传相同内容时刷新保留期与元数据。
     *
     * @param uid         归属用户
     * @param fileId      对外展示的完整文件 id
     * @param storageKey  存储层十六进制键（用于访问校验与删除）
     * @param size        字节数
     * @param contentType 内容类型，可为 null
     * @param filename    原始文件名，可为 null
     * @param createdAt   创建时间（毫秒时间戳）
     * @param expiresAt   过期时间（毫秒时间戳）
     */
    public synchronized void registerUpload(String uid, String fileId, String storageKey, long size,
            String contentType, String filename, long createdAt, long expiresAt) {
        register(uid, fileId, storageKey, "upload", size, contentType, filename, createdAt, expiresAt, true);
    }

    /**
     * 登记一个 MCP 工具生成的文件：相同内容再次生成时延长保留期，并保留原登记的元数据。
     *
     * @param uid         归属用户
     * @param fileId      对外展示的完整文件 id
     * @param storageKey  存储层十六进制键
     * @param size        字节数；未知时传 0
     * @param contentType 内容类型，可为 null
     * @param filename    原始文件名，可为 null
     * @param createdAt   创建时间（毫秒时间戳）
     * @param expiresAt   过期时间（毫秒时间戳）
     */
    public synchronized void registerGenerated(String uid, String fileId, String storageKey, long size,
            String contentType, String filename, long createdAt, long expiresAt) {
        register(uid, fileId, storageKey, "generated", size, contentType, filename, createdAt, expiresAt, false);
    }

    private void register(String uid, String fileId, String storageKey, String source, long size,
            String contentType, String filename, long createdAt, long expiresAt, boolean replace) {
        if (uid == null || uid.isEmpty() || fileId == null || fileId.isEmpty() || storageKey == null
                || storageKey.isEmpty()) {
            return;
        }
        String sql = (replace ? "INSERT OR REPLACE INTO mcp_file" : "INSERT INTO mcp_file")
                + "(file_id, storage_key, uid, source, size, content_type, filename, created_at, expires_at)"
                + " VALUES(?,?,?,?,?,?,?,?,?)";
        if (!replace) {
            sql += " ON CONFLICT(file_id, uid) DO UPDATE SET expires_at = MAX(mcp_file.expires_at, excluded.expires_at)";
        }
        try (PreparedStatement ps = database.prepareStatement(sql)) {
            ps.setString(1, fileId);
            ps.setString(2, storageKey);
            ps.setString(3, uid);
            ps.setString(4, source);
            ps.setLong(5, Math.max(0L, size));
            ps.setString(6, contentType == null ? "" : contentType);
            ps.setString(7, filename == null ? "" : filename);
            ps.setLong(8, createdAt);
            ps.setLong(9, expiresAt);
            ps.executeUpdate();
        } catch (SQLException ex) {
            System.err.println("[MCP] 登记文件失败：" + fileId + " " + ex);
        }
    }

    /** 查询任务编号是否已被当前用户的一条有效结果占用。 */
    synchronized boolean hasTaskResult(String key, long now) throws SQLException {
        try (PreparedStatement ps = database.prepareStatement(
                "SELECT 1 FROM mcp_task_result WHERE task_key = ? AND expires_at > ?")) {
            ps.setString(1, key);
            ps.setLong(2, now);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** 写入已完成的任务，允许复用过期结果的编号。 */
    synchronized boolean saveTaskResult(String key, ToolResult result, long expiresAt) throws SQLException {
        MessageContents attachments = new MutableMessageContents(result.getAttachments());
        try (PreparedStatement ps = database.prepareStatement(
                "INSERT INTO mcp_task_result(task_key, success, result_text, attachments, expires_at) VALUES(?,?,?,?,?)"
                        + " ON CONFLICT(task_key) DO UPDATE SET success = excluded.success,"
                        + " result_text = excluded.result_text, attachments = excluded.attachments,"
                        + " expires_at = excluded.expires_at WHERE mcp_task_result.expires_at <= ?")) {
            ps.setString(1, key);
            ps.setInt(2, result.isSuccess() ? 1 : 0);
            ps.setString(3, result.getText());
            ps.setString(4, GSON.toJson(attachments, MessageContents.class));
            ps.setLong(5, expiresAt);
            ps.setLong(6, System.currentTimeMillis());
            return ps.executeUpdate() > 0;
        }
    }

    /** 读取未过期的结果，查询不更新保留期。 */
    synchronized ToolResult findTaskResult(String key, long now) throws SQLException {
        try (PreparedStatement ps = database.prepareStatement(
                "SELECT success, result_text, attachments FROM mcp_task_result WHERE task_key = ? AND expires_at > ?")) {
            ps.setString(1, key);
            ps.setLong(2, now);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                String text = rs.getString(2);
                if (rs.getInt(1) == 0) {
                    return ToolResult.failure(text);
                }
                List<MessageContent> attachments = new ArrayList<>();
                for (JsonElement segment : JsonParser.parseString(rs.getString(3)).getAsJsonArray()) {
                    if (segment.isJsonPrimitive()) {
                        attachments.add(new PlainText(segment.getAsString()));
                    } else {
                        String type = segment.getAsJsonObject().get("type").getAsString();
                        Class<? extends MessageContent> contentType = MessageContents.types.get(type);
                        if (contentType != null) {
                            attachments.add(GSON.fromJson(segment, contentType));
                        }
                    }
                }
                return ToolResult.of(text, attachments);
            }
        }
    }

    synchronized void cleanupTaskResults(long now) throws SQLException {
        try (PreparedStatement ps = database.prepareStatement("DELETE FROM mcp_task_result WHERE expires_at <= ?")) {
            ps.setLong(1, now);
            ps.executeUpdate();
        }
    }

    /**
     * 列出用户名下仍在保留期内的文件（含上传与生成产出）。
     *
     * @param uid   用户标识
     * @param limit 最多返回条数，非正数使用默认值，超过上限按上限处理
     * @param now   当前时间（毫秒时间戳）
     * @return 文件条目，按创建时间倒序
     */
    public synchronized List<Entry> list(String uid, int limit, long now) {
        List<Entry> result = new ArrayList<>();
        if (uid == null || uid.isEmpty()) {
            return result;
        }
        int size = limit <= 0 ? DEFAULT_LIST_LIMIT : Math.min(limit, MAX_LIST_LIMIT);
        try (PreparedStatement ps = database.prepareStatement(
                "SELECT file_id, storage_key, source, size, content_type, filename, created_at, expires_at"
                        + " FROM mcp_file WHERE uid = ? AND expires_at > ? ORDER BY created_at DESC LIMIT ?")) {
            ps.setString(1, uid);
            ps.setLong(2, now);
            ps.setInt(3, size);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(new Entry(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                            nullToEmpty(rs.getString(5)), nullToEmpty(rs.getString(6)), rs.getLong(7),
                            rs.getLong(8)));
                }
            }
        } catch (SQLException ex) {
            System.err.println("[MCP] 列出文件失败：" + uid + " " + ex);
        }
        return result;
    }

    /**
     * 某个存储键当前是否还能访问。
     * <p>
     * 没有登记（例如历史文件）时按可访问处理；有登记但全部过期时拒绝。
     * </p>
     *
     * @param storageKey 存储层十六进制键
     * @param now        当前时间（毫秒时间戳）
     * @return 可访问时返回 true
     */
    public synchronized boolean isAccessible(String storageKey, long now) {
        if (storageKey == null || storageKey.isEmpty()) {
            return true;
        }
        try (PreparedStatement ps = database.prepareStatement(
                "SELECT MAX(expires_at) FROM mcp_file WHERE storage_key = ?")) {
            ps.setString(1, storageKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return true;
                }
                long expiresAt = rs.getLong(1);
                return rs.wasNull() || expiresAt > now;
            }
        } catch (SQLException ex) {
            System.err.println("[MCP] 校验文件保留期失败：" + storageKey + " " + ex);
            return true;
        }
    }

    /**
     * 清理过期登记，并返回已经没有其它登记引用的存储键。
     * <p>
     * 调用方拿到这些存储键后尝试物理删除；删除失败只影响磁盘占用，不影响登记表。
     * </p>
     *
     * @param now 当前时间（毫秒时间戳）
     * @return 可以尝试物理删除的存储键
     */
    public synchronized List<String> cleanupExpired(long now) {
        Set<String> candidates = new LinkedHashSet<>();
        try (PreparedStatement ps = database.prepareStatement(
                "SELECT DISTINCT storage_key FROM mcp_file WHERE expires_at <= ?")) {
            ps.setLong(1, now);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    candidates.add(rs.getString(1));
                }
            }
        } catch (SQLException ex) {
            System.err.println("[MCP] 读取过期文件失败：" + ex);
            return new ArrayList<>();
        }
        if (candidates.isEmpty()) {
            return new ArrayList<>();
        }
        try (PreparedStatement ps = database.prepareStatement("DELETE FROM mcp_file WHERE expires_at <= ?")) {
            ps.setLong(1, now);
            ps.executeUpdate();
        } catch (SQLException ex) {
            System.err.println("[MCP] 删除过期登记失败：" + ex);
            return new ArrayList<>();
        }
        List<String> deletable = new ArrayList<>();
        for (String key : candidates) {
            if (!hasRowForKey(key)) {
                deletable.add(key);
            }
        }
        return deletable;
    }

    /** 是否还有任意用户登记着该存储键。 */
    private boolean hasRowForKey(String key) {
        try (PreparedStatement ps = database.prepareStatement(
                "SELECT 1 FROM mcp_file WHERE storage_key = ? LIMIT 1")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException ex) {
            return true;
        }
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    @Override
    public synchronized void close() {
        try {
            database.close();
        } catch (SQLException ignored) {
            // 关闭失败无需处理
        }
    }

    /** 一条文件登记。 */
    public static final class Entry {
        /** 对外展示的完整文件 id（可带扩展名）。 */
        public final String fileId;
        /** 存储层十六进制键。 */
        public final String storageKey;
        /** 来源：{@code upload} 或 {@code generated}。 */
        public final String source;
        /** 字节数；生成产出未知时为 0。 */
        public final long size;
        /** 内容类型。 */
        public final String contentType;
        /** 原始文件名。 */
        public final String filename;
        /** 创建时间（毫秒时间戳）。 */
        public final long createdAt;
        /** 过期时间（毫秒时间戳）。 */
        public final long expiresAt;

        Entry(String fileId, String storageKey, String source, long size, String contentType, String filename,
                long createdAt, long expiresAt) {
            this.fileId = fileId;
            this.storageKey = storageKey;
            this.source = source;
            this.size = size;
            this.contentType = contentType;
            this.filename = filename;
            this.createdAt = createdAt;
            this.expiresAt = expiresAt;
        }
    }
}
