package com.khjxiaogu.aiwuxia.modelproxy.record;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient;
import com.khjxiaogu.aiwuxia.modelproxy.ModelType;

/**
 * 本地模型服务的 SQLite 记录库。
 * <p>
 * 保存两类数据：
 * </p>
 * <ul>
 *   <li>{@code local_model_call}：每次本地模型调用的明细，供管理页查看各服务调用情况；</li>
 *   <li>{@code local_model_service_state}：各服务在管理页上的启用/禁用开关，重启后保持。</li>
 * </ul>
 * <p>
 * 数据库文件默认是 {@code <数据目录>/localmodel.db}。写入在单独的后台线程上串行执行，
 * 不阻塞模型请求处理线程；读取（管理页状态/明细）与写入共用一条连接，全部加锁访问。
 * 记录条数默认上限 {@value #DEFAULT_MAX_RECORDS}，可用 {@code -DlocalModelRecordLimit=N}
 * 调整，设为 {@code 0} 或负数时关闭记录功能。
 * </p>
 * <p>
 * 每条调用分两段写：任务开始时同步插入一条 {@code running} 记录（保证进程中途崩溃也能查到），
 * 结束时用同一个行主键更新成最终状态。进程退出时仍未收尾的 {@code running} 记录，会在下次
 * 打开数据库时统一标记为 {@link LocalModelInvocation#STATUS_INTERRUPTED}。
 * </p>
 */
public final class LocalModelServiceStore implements AutoCloseable {

    /** 数据库文件名（位于运行数据目录下）。 */
    public static final String FILE_NAME = "localmodel.db";
    /** 记录条数上限的系统属性名。 */
    public static final String LIMIT_PROPERTY = "localModelRecordLimit";
    /** 默认记录条数上限。 */
    public static final int DEFAULT_MAX_RECORDS = 20000;
    /** 每写入多少条检查一次淘汰。 */
    private static final int PRUNE_INTERVAL = 200;
    /** 错误信息最大长度，避免异常堆栈把数据库撑大。 */
    private static final int MAX_ERROR_LENGTH = 2000;
    /** 进程中途退出、任务没有收尾时写入的说明。 */
    private static final String INTERRUPTED_MESSAGE = "本地模型服务在任务结束前退出（崩溃、被杀或断电），任务未正常收尾";

    /** 调用明细表建表语句。 */
    private static final String CREATE_CALL_TABLE = "CREATE TABLE IF NOT EXISTS local_model_call ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "req_id TEXT,"
            + "service TEXT NOT NULL,"
            + "client_id TEXT,"
            + "source TEXT,"
            + "status TEXT NOT NULL,"
            + "started_at INTEGER NOT NULL,"
            + "finished_at INTEGER NOT NULL,"
            + "duration_ms INTEGER NOT NULL,"
            + "request_chars INTEGER NOT NULL DEFAULT 0,"
            + "result_bytes INTEGER NOT NULL DEFAULT 0,"
            + "result_format TEXT,"
            + "error TEXT)";
    /** 开关状态表建表语句。 */
    private static final String CREATE_STATE_TABLE = "CREATE TABLE IF NOT EXISTS local_model_service_state ("
            + "service TEXT PRIMARY KEY,"
            + "enabled INTEGER NOT NULL,"
            + "updated_at INTEGER NOT NULL)";

    /**
     * 按系统属性读取记录条数上限；非法值回退默认值。
     *
     * @return 上限条数；非正数表示关闭记录
     */
    private static int readLimit() {
        String raw = System.getProperty(LIMIT_PROPERTY, "").trim();
        if (raw.isEmpty()) {
            return DEFAULT_MAX_RECORDS;
        }
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException ex) {
            return DEFAULT_MAX_RECORDS;
        }
    }

    /**
     * 打开记录库。
     *
     * @param dataFolder 运行数据目录（save/）
     * @return 记录库；记录被配置关闭或打开失败时返回 {@code null}
     */
    public static LocalModelServiceStore open(File dataFolder) {
        int limit = readLimit();
        if (limit <= 0) {
            return null;
        }
        File dbFile = new File(dataFolder, FILE_NAME);
        Connection conn = null;
        try {
            File parent = dbFile.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                System.err.println("[LocalModelRecord] 无法创建数据目录：" + parent.getAbsolutePath());
            }
            Class.forName("org.sqlite.JDBC");
            conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile.getAbsolutePath());
            LocalModelServiceStore store = new LocalModelServiceStore(conn, dbFile, limit);
            store.initSchema();
            return store;
        } catch (Throwable ex) {
            System.err.println("[LocalModelRecord] 打开 SQLite 记录失败，本次不记录调用：" + ex);
            if (conn != null) {
                try {
                    conn.close();
                } catch (SQLException ignored) {
                    // 打开失败时关闭异常无需处理
                }
            }
            return null;
        }
    }

    /** 数据库连接（读写共用，所有访问都在 {@code synchronized (conn)} 内）。 */
    private final Connection conn;
    /** 数据库文件。 */
    private final File file;
    /** 记录条数上限。 */
    private final int maxRecords;
    /** 异步写入线程。 */
    private final ExecutorService writer = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "local-model-record");
        thread.setDaemon(true);
        return thread;
    });
    /** 是否已关闭。 */
    private final AtomicBoolean closed = new AtomicBoolean(false);
    /** 已写入的记录数，用于定期淘汰。 */
    private final AtomicInteger inserted = new AtomicInteger();
    /** 写失败是否已经提示过（避免每条记录刷屏）。 */
    private volatile boolean writeFailureLogged;

    private LocalModelServiceStore(Connection conn, File file, int maxRecords) {
        this.conn = conn;
        this.file = file;
        this.maxRecords = maxRecords;
    }

    /** 建表、设置 SQLite 运行参数，并清理上次进程遗留的未完成记录。 */
    private void initSchema() throws SQLException {
        synchronized (conn) {
            try (Statement st = conn.createStatement()) {
                try {
                    st.execute("PRAGMA journal_mode=WAL");
                    st.execute("PRAGMA synchronous=NORMAL");
                    st.execute("PRAGMA busy_timeout=5000");
                } catch (SQLException ignored) {
                    // 部分文件系统不支持 WAL，退回默认日志模式即可
                }
                st.executeUpdate(CREATE_CALL_TABLE);
                st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_lmc_started ON local_model_call(started_at)");
                st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_lmc_service ON local_model_call(service, started_at)");
                st.executeUpdate(CREATE_STATE_TABLE);
            }
            markInterrupted();
        }
    }

    /**
     * 把上次进程遗留的 {@code running} 记录标记为 {@code interrupted}。
     * <p>
     * 任务开始时写 {@code running}、结束时更新为最终状态；如果进程在任务中途崩溃/被杀，
     * 这条记录就会停留在 {@code running}。本次启动后它不可能对应任何活着的任务，
     * 因此统一补上结束时间与说明，管理页可以看到“已中断”。
     * </p>
     */
    private void markInterrupted() {
        long now = System.currentTimeMillis();
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE local_model_call SET status = ?, finished_at = ?,"
                        + " duration_ms = CASE WHEN started_at > 0 THEN ? - started_at ELSE 0 END,"
                        + " error = COALESCE(error, ?) WHERE status = ?")) {
            ps.setString(1, LocalModelInvocation.STATUS_INTERRUPTED);
            ps.setLong(2, now);
            ps.setLong(3, now);
            ps.setString(4, INTERRUPTED_MESSAGE);
            ps.setString(5, LocalModelInvocation.STATUS_RUNNING);
            int updated = ps.executeUpdate();
            if (updated > 0) {
                System.err.println("[LocalModelRecord] 上次运行有 " + updated
                        + " 个任务在结束前退出（崩溃/被杀），已标记为 " + LocalModelInvocation.STATUS_INTERRUPTED);
            }
        } catch (SQLException ex) {
            System.err.println("[LocalModelRecord] 清理未完成记录失败：" + ex);
        }
    }

    /** 数据库文件。 */
    public File file() {
        return file;
    }

    /** 记录条数上限。 */
    public int maxRecords() {
        return maxRecords;
    }

    /**
     * 调用记录监听器：任务开始同步插入 {@code running} 记录，结束时异步更新为最终状态。
     * <p>
     * 由 {@link com.khjxiaogu.aiwuxia.LocalModelConnectionService} 注册到本地模型客户端。
     * </p>
     *
     * @return 监听器
     */
    public LocalModelClient.InvocationListener listener() {
        return new LocalModelClient.InvocationListener() {
            @Override
            public void onInvocation(LocalModelInvocation invocation) {
                record(invocation);
            }

            @Override
            public long onStart(LocalModelInvocation invocation) {
                return start(invocation);
            }

            @Override
            public void onFinish(long rowId, LocalModelInvocation invocation) {
                finish(rowId, invocation);
            }
        };
    }

    /**
     * 任务开始：同步插入一条 {@code running} 记录并返回行主键。
     * <p>
     * 这里故意不走后台写线程：任务真正开始执行前记录已经写入 SQLite，进程随后崩溃（kill -9、
     * OOM 等）时仍能在数据库里看到“这个任务开始了、但没有收尾”。单条小插入的开销远小于一次
     * 模型调用的耗时。
     * </p>
     *
     * @param invocation 任务开始时的记录
     * @return 记录行主键；0 表示记录已关闭或写入失败
     */
    public long start(LocalModelInvocation invocation) {
        if (invocation == null || closed.get()) {
            return 0L;
        }
        synchronized (conn) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO local_model_call (req_id, service, client_id, source, status, started_at,"
                            + " finished_at, duration_ms, request_chars, result_bytes, result_format, error)"
                            + " VALUES (?,?,?,?,?,?,0,0,?,0,NULL,NULL)",
                    Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, invocation.reqid);
                ps.setString(2, invocation.serviceName());
                ps.setString(3, invocation.clientId);
                ps.setString(4, invocation.source);
                ps.setString(5, invocation.status);
                ps.setLong(6, invocation.startedAt);
                ps.setLong(7, invocation.requestChars);
                int updated = ps.executeUpdate();
                if (updated <= 0) {
                    return 0L;
                }
                long rowId = 0L;
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (keys.next()) {
                        rowId = keys.getLong(1);
                    }
                }
                // 开始记录也是新增行，同样参与条数上限的淘汰计数
                if (inserted.incrementAndGet() % PRUNE_INTERVAL == 0) {
                    prune();
                }
                return rowId;
            } catch (SQLException ex) {
                if (!writeFailureLogged) {
                    writeFailureLogged = true;
                    System.err.println("[LocalModelRecord] 写入任务开始记录失败（后续同类错误不再提示）：" + ex);
                }
                return 0L;
            }
        }
    }

    /**
     * 任务结束：异步把开始记录更新为最终状态；没有开始记录时退回插入一条完整记录。
     *
     * @param rowId      开始记录的行主键，可为 0
     * @param invocation 任务结束时的完整记录
     */
    public void finish(long rowId, LocalModelInvocation invocation) {
        if (invocation == null) {
            return;
        }
        if (rowId <= 0L) {
            record(invocation);
            return;
        }
        if (closed.get()) {
            return;
        }
        try {
            writer.execute(() -> update(rowId, invocation));
        } catch (RejectedExecutionException ignored) {
            // 关闭过程中更新会被丢弃；这条记录会停留在 running，下次启动标记为 interrupted
        }
    }

    /** 把一条开始记录更新为最终状态，只在写入线程上执行。 */
    private void update(long rowId, LocalModelInvocation invocation) {
        synchronized (conn) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE local_model_call SET status = ?, finished_at = ?, duration_ms = ?, result_bytes = ?,"
                            + " result_format = ?, error = ? WHERE id = ?")) {
                ps.setString(1, invocation.status);
                ps.setLong(2, invocation.finishedAt);
                ps.setLong(3, invocation.durationMs);
                ps.setLong(4, invocation.resultBytes);
                ps.setString(5, invocation.format);
                ps.setString(6, truncate(invocation.error, MAX_ERROR_LENGTH));
                ps.setLong(7, rowId);
                ps.executeUpdate();
            } catch (SQLException ex) {
                if (!writeFailureLogged) {
                    writeFailureLogged = true;
                    System.err.println("[LocalModelRecord] 更新调用记录失败（后续同类错误不再提示）：" + ex);
                }
            }
        }
    }

    /**
     * 异步写入一条完整调用记录。加入队列失败（记录库已关闭）时静默丢弃。
     * <p>
     * 用于没有走开始/结束两段式的路径（请求级拒绝等）。
     * </p>
     *
     * @param invocation 调用记录
     */
    public void record(LocalModelInvocation invocation) {
        if (invocation == null || closed.get()) {
            return;
        }
        try {
            writer.execute(() -> write(invocation));
        } catch (RejectedExecutionException ignored) {
            // 关闭过程中丢弃即可
        }
    }

    /** 真正写库，只在写入线程上执行。 */
    private void write(LocalModelInvocation invocation) {
        // 这里不检查 closed：关闭流程会先 shutdown 写入线程并等待队列清空，再关连接；
        // 若在这里因 closed 提前返回，关闭前已入队的记录会被静默丢弃。
        synchronized (conn) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO local_model_call (req_id, service, client_id, source, status, started_at,"
                            + " finished_at, duration_ms, request_chars, result_bytes, result_format, error)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?)")) {
                ps.setString(1, invocation.reqid);
                ps.setString(2, invocation.serviceName());
                ps.setString(3, invocation.clientId);
                ps.setString(4, invocation.source);
                ps.setString(5, invocation.status);
                ps.setLong(6, invocation.startedAt);
                ps.setLong(7, invocation.finishedAt);
                ps.setLong(8, invocation.durationMs);
                ps.setLong(9, invocation.requestChars);
                ps.setLong(10, invocation.resultBytes);
                ps.setString(11, invocation.format);
                ps.setString(12, truncate(invocation.error, MAX_ERROR_LENGTH));
                ps.executeUpdate();
            } catch (SQLException ex) {
                if (!writeFailureLogged) {
                    writeFailureLogged = true;
                    System.err.println("[LocalModelRecord] 写入调用记录失败（后续同类错误不再提示）：" + ex);
                }
                return;
            }
            if (inserted.incrementAndGet() % PRUNE_INTERVAL == 0) {
                prune();
            }
        }
    }

    /** 超出上限时删除最旧的记录。 */
    private void prune() {
        try (PreparedStatement ps = conn.prepareStatement(
                "DELETE FROM local_model_call WHERE id < ("
                        + "SELECT id FROM local_model_call ORDER BY id DESC LIMIT 1 OFFSET ?)")) {
            ps.setInt(1, maxRecords - 1);
            ps.executeUpdate();
        } catch (SQLException ignored) {
            // 淘汰失败不影响后续写入
        }
    }

    /** 读取各服务的开关状态；没有记录的服务视为启用。 */
    public Map<ModelType, Boolean> loadEnabledStates() {
        Map<ModelType, Boolean> states = new EnumMap<>(ModelType.class);
        synchronized (conn) {
            try (Statement st = conn.createStatement();
                    ResultSet rs = st.executeQuery("SELECT service, enabled FROM local_model_service_state")) {
                while (rs.next()) {
                    ModelType type = ModelType.fromString(rs.getString("service"));
                    if (type != null) {
                        states.put(type, rs.getInt("enabled") != 0);
                    }
                }
            } catch (SQLException ex) {
                System.err.println("[LocalModelRecord] 读取服务开关失败：" + ex);
            }
        }
        return states;
    }

    /**
     * 保存一个服务的开关状态。
     *
     * @param type    服务类型
     * @param enabled 是否启用
     */
    public void saveEnabled(ModelType type, boolean enabled) {
        if (type == null || closed.get()) {
            return;
        }
        synchronized (conn) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR REPLACE INTO local_model_service_state (service, enabled, updated_at) VALUES (?,?,?)")) {
                ps.setString(1, type.name().toLowerCase(Locale.ROOT));
                ps.setInt(2, enabled ? 1 : 0);
                ps.setLong(3, System.currentTimeMillis());
                ps.executeUpdate();
            } catch (SQLException ex) {
                System.err.println("[LocalModelRecord] 保存服务开关失败：" + ex);
            }
        }
    }

    /** 记录总数。 */
    public long totalRecords() {
        synchronized (conn) {
            try (Statement st = conn.createStatement();
                    ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM local_model_call")) {
                return rs.next() ? rs.getLong(1) : 0L;
            } catch (SQLException ex) {
                return 0L;
            }
        }
    }

    /** 按服务统计调用情况。 */
    public List<ServiceStats> stats() {
        List<ServiceStats> result = new ArrayList<>();
        synchronized (conn) {
            String sql = "SELECT c.service AS service, COUNT(*) AS total,"
                    + " SUM(CASE WHEN c.status='ok' THEN 1 ELSE 0 END) AS ok_count,"
                    + " SUM(CASE WHEN c.status='error' THEN 1 ELSE 0 END) AS error_count,"
                    + " SUM(CASE WHEN c.status='rejected' THEN 1 ELSE 0 END) AS rejected_count,"
                    + " SUM(CASE WHEN c.status='external' THEN 1 ELSE 0 END) AS external_count,"
                    + " SUM(CASE WHEN c.status='running' THEN 1 ELSE 0 END) AS running_count,"
                    + " SUM(CASE WHEN c.status='interrupted' THEN 1 ELSE 0 END) AS interrupted_count,"
                    + " SUM(c.result_bytes) AS bytes,"
                    + " AVG(CASE WHEN c.status IN ('ok','external') THEN c.duration_ms END) AS avg_ms,"
                    + " MAX(c.started_at) AS last_at,"
                    + " (SELECT x.status FROM local_model_call x WHERE x.service = c.service"
                    + "  ORDER BY x.id DESC LIMIT 1) AS last_status"
                    + " FROM local_model_call c GROUP BY c.service";
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    result.add(new ServiceStats(rs.getString("service"), rs.getLong("total"),
                            rs.getLong("ok_count"), rs.getLong("error_count"), rs.getLong("rejected_count"),
                            rs.getLong("external_count"), rs.getLong("running_count"),
                            rs.getLong("interrupted_count"), rs.getLong("bytes"),
                            Math.round(rs.getDouble("avg_ms")), rs.getLong("last_at"),
                            rs.getString("last_status")));
                }
            } catch (SQLException ex) {
                System.err.println("[LocalModelRecord] 统计调用失败：" + ex);
            }
        }
        return result;
    }

    /**
     * 最近调用明细。
     *
     * @param type   服务类型；null 表示全部
     * @param limit  最多条数
     * @param offset 跳过条数
     * @return 按时间倒序的记录
     */
    public List<CallRow> recentCalls(ModelType type, int limit, int offset) {
        List<CallRow> result = new ArrayList<>();
        int safeLimit = Math.max(1, Math.min(limit, 500));
        int safeOffset = Math.max(0, offset);
        String where = type == null ? "" : " WHERE service = ?";
        synchronized (conn) {
            try (PreparedStatement ps = conn.prepareStatement("SELECT id, req_id, service, client_id, source,"
                    + " status, started_at, duration_ms, request_chars, result_bytes, result_format, error"
                    + " FROM local_model_call" + where + " ORDER BY id DESC LIMIT ? OFFSET ?")) {
                int index = 1;
                if (type != null) {
                    ps.setString(index++, type.name().toLowerCase(Locale.ROOT));
                }
                ps.setInt(index++, safeLimit);
                ps.setInt(index, safeOffset);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(new CallRow(rs.getLong("id"), rs.getString("req_id"),
                                rs.getString("service"), rs.getString("client_id"), rs.getString("source"),
                                rs.getString("status"), rs.getLong("started_at"), rs.getLong("duration_ms"),
                                rs.getLong("request_chars"), rs.getLong("result_bytes"),
                                rs.getString("result_format"), rs.getString("error")));
                    }
                }
            } catch (SQLException ex) {
                System.err.println("[LocalModelRecord] 读取调用明细失败：" + ex);
            }
        }
        return result;
    }

    /** 调用总数（可按服务过滤）。 */
    public long countCalls(ModelType type) {
        synchronized (conn) {
            String sql = type == null ? "SELECT COUNT(*) FROM local_model_call"
                    : "SELECT COUNT(*) FROM local_model_call WHERE service = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                if (type != null) {
                    ps.setString(1, type.name().toLowerCase(Locale.ROOT));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            } catch (SQLException ex) {
                return 0L;
            }
        }
    }

    /**
     * 清空全部调用记录。
     *
     * @return 删除条数
     */
    public int clearCalls() {
        synchronized (conn) {
            try (Statement st = conn.createStatement()) {
                return st.executeUpdate("DELETE FROM local_model_call");
            } catch (SQLException ex) {
                System.err.println("[LocalModelRecord] 清空调用记录失败：" + ex);
                return 0;
            }
        }
    }

    /** 截断过长的文本。 */
    private static String truncate(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    /** 关闭记录库：先让后台写入线程刷完，再关闭连接。 */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        writer.shutdown();
        try {
            writer.awaitTermination(3, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        synchronized (conn) {
            try {
                conn.close();
            } catch (SQLException ignored) {
                // 关闭异常无需处理
            }
        }
    }

    /** 一个服务的调用统计。 */
    public static final class ServiceStats {
        /** 服务名（小写）。 */
        public final String service;
        /** 总调用次数。 */
        public final long total;
        /** 成功次数。 */
        public final long ok;
        /** 失败次数。 */
        public final long error;
        /** 被禁用拒绝的次数。 */
        public final long rejected;
        /** 外部回传结果的次数。 */
        public final long external;
        /** 当前仍在执行（running 记录）的次数。 */
        public final long running;
        /** 进程中途退出、任务未收尾（interrupted）的次数。 */
        public final long interrupted;
        /** 结果总字节数。 */
        public final long resultBytes;
        /** 平均耗时（毫秒，只统计成功/外部回传）。 */
        public final long avgMs;
        /** 最近一次调用时间（毫秒时间戳）。 */
        public final long lastAt;
        /** 最近一次调用状态。 */
        public final String lastStatus;

        ServiceStats(String service, long total, long ok, long error, long rejected, long external, long running,
                long interrupted, long resultBytes, long avgMs, long lastAt, String lastStatus) {
            this.service = service;
            this.total = total;
            this.ok = ok;
            this.error = error;
            this.rejected = rejected;
            this.external = external;
            this.running = running;
            this.interrupted = interrupted;
            this.resultBytes = resultBytes;
            this.avgMs = avgMs;
            this.lastAt = lastAt;
            this.lastStatus = lastStatus;
        }
    }

    /** 一条调用明细。 */
    public static final class CallRow {
        /** 数据库行号。 */
        public final long id;
        /** 请求 ID。 */
        public final String reqid;
        /** 服务名。 */
        public final String service;
        /** 客户端标识。 */
        public final String clientId;
        /** 来源服务器地址。 */
        public final String source;
        /** 状态。 */
        public final String status;
        /** 开始时间（毫秒时间戳）。 */
        public final long startedAt;
        /** 耗时（毫秒）。 */
        public final long durationMs;
        /** 请求文本长度（字符）。 */
        public final long requestChars;
        /** 结果大小（字节）。 */
        public final long resultBytes;
        /** 结果格式。 */
        public final String format;
        /** 错误说明。 */
        public final String error;

        CallRow(long id, String reqid, String service, String clientId, String source, String status, long startedAt,
                long durationMs, long requestChars, long resultBytes, String format, String error) {
            this.id = id;
            this.reqid = reqid;
            this.service = service;
            this.clientId = clientId;
            this.source = source;
            this.status = status;
            this.startedAt = startedAt;
            this.durationMs = durationMs;
            this.requestChars = requestChars;
            this.resultBytes = resultBytes;
            this.format = format;
            this.error = error;
        }
    }
}
