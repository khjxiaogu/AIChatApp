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

/**
 * MCP 文件登记表。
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

    /** 默认保留时间：6 小时。 */
    public static final long DEFAULT_RETENTION_MS = 6L * 60L * 60L * 1000L;
    /** 保留时间最短可配置值：1 分钟。 */
    private static final long MIN_RETENTION_MS = 60_000L;
    /** 保留时间系统属性名。 */
    public static final String RETENTION_PROPERTY = "mcpFileRetentionMs";
    /** 列表默认条数。 */
    public static final int DEFAULT_LIST_LIMIT = 50;
    /** 列表最大条数。 */
    public static final int MAX_LIST_LIMIT = 200;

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
        try {
            File parent = file.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            Class.forName("org.sqlite.JDBC");
            Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file.getAbsolutePath());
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
            }
            return new McpFileRegistry(connection, file, resolveRetentionMs());
        } catch (Throwable ex) {
            System.err.println("[MCP] 文件登记表打开失败：" + file + " " + ex);
            return null;
        }
    }

    /** 读取保留时间：{@code -DmcpFileRetentionMs}，默认 6 小时，最小 1 分钟。 */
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
     * 登记一个 MCP 工具生成的文件：已经登记过时保留首次的过期时间，不因再次出现在结果里而续期。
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
        String sql = (replace ? "INSERT OR REPLACE INTO mcp_file" : "INSERT OR IGNORE INTO mcp_file")
                + "(file_id, storage_key, uid, source, size, content_type, filename, created_at, expires_at)"
                + " VALUES(?,?,?,?,?,?,?,?,?)";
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
