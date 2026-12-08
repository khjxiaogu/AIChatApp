package com.khjxiaogu.aiwuxia.objectstorage;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.khjxiaogu.aiwuxia.utils.ObjectId;

/**
 * 短 id 索引：短 id ↔ 72 位十六进制存储键的 SQLite 映射。
 * <p>
 * 短 id 由存储键再哈希得到（见 {@link ObjectId#shortBodyOf(String, int, int)}），因为要控制长度
 * 就不可能无损可逆，所以必须靠索引解析。撞键策略：
 * </p>
 * <ol>
 *   <li>先换哈希次数（{@value ObjectId#SHORT_REHASH_ATTEMPTS} 次）重新算 16 字符的 id；</li>
 *   <li>仍然撞键就加长（20、24……{@value ObjectId#SHORT_GROW_LIMIT}），每级同样最多
 *       {@value ObjectId#SHORT_REHASH_ATTEMPTS} 次；</li>
 *   <li>全部撞键就退化到原始 id（72 位十六进制存储键本身）——它天然唯一，而且不需要索引就能解析。</li>
 * </ol>
 * <p>
 * <b>只有 LLM 与 URL 边界用短 id</b>，程序内部（历史、状态、工具结果与参数、缓存键）一律是 48 位完整 id
 * 或 72 位存储键——它们自包含、可逆，不需要索引。因此索引不需要按文件库拆分：全局一份就够，
 * 默认 {@code save/object_ids.db}，可用 {@code -DobjectIdIndexDb=路径} 覆盖。
 * </p>
 * <p>
 * 索引只影响短 id：完整 id 与存储键不依赖索引，永远可读；而<b>短 id 与索引同生命周期</b>
 * ——索引丢失/被删后，已经发出的短 id 会直接解析失败，需要重新从对象存储拿到完整 id（或让客户端重新上传）。
 * 本类不做任何扫描或重建：写入时登记、读取时查表，行为可预测。
 * </p>
 */
public final class ShortIdIndex implements ObjectId.ShortIdCodec {

	/** 内存缓存上限：超过就直接清空，避免无限增长。 */
	private static final int CACHE_LIMIT = 8192;

	private static final Object LOCK = new Object();
	/** 全局索引实例（未初始化或打开失败时为 null）。 */
	private static volatile ShortIdIndex instance;
	/** 当前实例的数据库路径，用于识别重复 init。 */
	private static String instancePath;

	/** 索引数据库文件。 */
	private final File file;
	/** SQLite 连接（单连接 + 方法同步）。 */
	private final Connection connection;
	/** 短 id → 存储键缓存。 */
	private final Map<String, String> shortToFull = new ConcurrentHashMap<>();
	/** 存储键 → 短 id 缓存。 */
	private final Map<String, String> fullToShort = new ConcurrentHashMap<>();
	/** 是否已关闭。 */
	private boolean closed;

	private ShortIdIndex(File file, Connection connection) {
		this.file = file;
		this.connection = connection;
	}

	/**
	 * 初始化（或切换）全局短 id 索引，并把它安装为 {@link ObjectId} 的短 id 编解码器。
	 *
	 * @param dbFile 数据库文件
	 * @return 索引实例；打开失败时返回 null（此时 {@link ObjectId#shortId(String)} 退回完整 id）
	 */
	public static ShortIdIndex init(File dbFile) {
		if (dbFile == null) {
			return null;
		}
		File absolute = dbFile.getAbsoluteFile();
		synchronized (LOCK) {
			String path = absolute.getPath();
			if (instance != null && path.equals(instancePath) && !instance.closed) {
				ObjectId.setShortIdCodec(instance);
				return instance;
			}
			if (instance != null) {
				instance.close();
				instance = null;
				instancePath = null;
			}
			ShortIdIndex opened = open(absolute);
			if (opened != null) {
				instance = opened;
				instancePath = path;
				ObjectId.setShortIdCodec(opened);
				System.out.println("[ObjectId] 短 id 索引：" + path);
			}
			return opened;
		}
	}

	/**
	 * 取全局索引；尚未初始化时按默认路径打开。
	 *
	 * @return 索引实例；打开失败时返回 null
	 */
	public static ShortIdIndex get() {
		ShortIdIndex current = instance;
		if (current != null && !current.closed) {
			return current;
		}
		synchronized (LOCK) {
			if (instance != null && !instance.closed) {
				return instance;
			}
			return init(defaultFile());
		}
	}

	/** 默认数据库路径：{@code -DobjectIdIndexDb} 优先，否则 {@code save/object_ids.db}。 */
	private static File defaultFile() {
		String property = System.getProperty("objectIdIndexDb", "").trim();
		if (!property.isEmpty()) {
			return new File(property);
		}
		return new File(new File("save"), "object_ids.db");
	}

	/** 打开数据库并建表；失败时打印原因并返回 null。 */
	private static ShortIdIndex open(File file) {
		try {
			File parent = file.getParentFile();
			if (parent != null) {
				parent.mkdirs();
			}
			Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file.getAbsolutePath());
			try (Statement stmt = connection.createStatement()) {
				// 多进程读、单进程写：WAL + 忙等待比默认的立即失败更稳
				stmt.execute("PRAGMA busy_timeout=5000");
				stmt.execute("PRAGMA journal_mode=WAL");
				stmt.execute("CREATE TABLE IF NOT EXISTS object_short_id ("
						+ "short TEXT PRIMARY KEY, "
						+ "full TEXT NOT NULL UNIQUE"
						+ ")");
			}
			return new ShortIdIndex(file, connection);
		} catch (Throwable ex) {
			System.err.println("[ObjectId] 短 id 索引打开失败，对外退回完整 Base64：" + ex + "（" + file.getPath() + "）");
			return null;
		}
	}

	/** 索引数据库文件（日志用）。 */
	public File file() {
		return file;
	}

	/**
	 * 查询短 id 对应的存储键。
	 *
	 * @param shortBody 短 id 主体（不含扩展名）
	 * @return 72 位十六进制存储键主体；未登记时返回 null
	 */
	@Override
	public synchronized String resolve(String shortBody) {
		if (closed || shortBody == null || shortBody.isEmpty()) {
			return null;
		}
		String body = shortBody.trim();
		String cached = shortToFull.get(body);
		if (cached != null) {
			return cached;
		}
		String full = queryFull(body);
		if (full != null) {
			remember(body, full);
		}
		return full;
	}

	/**
	 * 为存储键签发短 id；同一内容稳定返回同一个值。
	 *
	 * @param hexBody 72 位十六进制存储键主体
	 * @return 短 id 主体（16～40 个字符）；全部撞键时返回原始 72 位 hex；无法签发时返回 null
	 */
	@Override
	public synchronized String issue(String hexBody) {
		if (closed || hexBody == null) {
			return null;
		}
		String body = hexBody.trim().toLowerCase(Locale.ROOT);
		if (body.length() != ObjectId.HEX_LENGTH || ObjectId.toHex(body) == null) {
			return null;
		}
		String cached = fullToShort.get(body);
		if (cached != null) {
			return cached;
		}
		String existing = queryShortByFull(body);
		if (existing != null) {
			remember(existing, body);
			return existing;
		}
		// 1) 16 字符：首次哈希 + 撞键后最多 SHORT_REHASH_ATTEMPTS 次 rehash
		for (int attempt = 0; attempt <= ObjectId.SHORT_REHASH_ATTEMPTS; attempt++) {
			String candidate = take(body, ObjectId.SHORT_LENGTH, attempt);
			if (candidate != null) {
				return candidate;
			}
		}
		// 2) 仍然撞键：加长（20、24……40），每级同样先哈希再 rehash
		for (int chars = ObjectId.SHORT_LENGTH + ObjectId.SHORT_STEP; chars <= ObjectId.SHORT_GROW_LIMIT; chars += ObjectId.SHORT_STEP) {
			for (int attempt = 0; attempt <= ObjectId.SHORT_REHASH_ATTEMPTS; attempt++) {
				String candidate = take(body, chars, attempt);
				if (candidate != null) {
					return candidate;
				}
			}
		}
		// 3) 全部撞键：退化到原始 id（72 位 hex 本身，天然唯一且无需索引）
		System.err.println("[ObjectId] 短 id 全部撞键，退化到原始 id：" + body);
		return body;
	}

	/** 关闭索引（进程退出或测试时调用）；关闭后 {@link #init(File)} 会重新打开同名数据库。 */
	public synchronized void close() {
		closed = true;
		try {
			connection.close();
		} catch (SQLException ex) {
			// 关闭失败不影响使用
		}
		shortToFull.clear();
		fullToShort.clear();
	}

	/** 是否已关闭。 */
	public boolean isClosed() {
		return closed;
	}

	/** 尝试把某个候选短 id 登记给存储键；成功返回候选，撞键返回 null。 */
	private String take(String full, int chars, int attempt) {
		String candidate = ObjectId.shortBodyOf(full, chars, attempt);
		if (candidate == null) {
			return null;
		}
		String holder = queryFull(candidate);
		if (holder == null) {
			if (insert(candidate, full)) {
				remember(candidate, full);
				return candidate;
			}
			// 并发下可能刚好被别人写入：重新确认一次
			holder = queryFull(candidate);
		}
		if (holder != null && holder.equals(full)) {
			remember(candidate, full);
			return candidate;
		}
		return null;
	}

	/** 记录双向缓存；超过上限直接清空（id 不会变化，清空代价只是重新查表）。 */
	private void remember(String shortBody, String full) {
		if (shortToFull.size() >= CACHE_LIMIT || fullToShort.size() >= CACHE_LIMIT) {
			shortToFull.clear();
			fullToShort.clear();
		}
		shortToFull.put(shortBody, full);
		fullToShort.put(full, shortBody);
	}

	/** 按短 id 精确查存储键。 */
	private String queryFull(String shortBody) {
		try (PreparedStatement ps = connection
				.prepareStatement("SELECT full FROM object_short_id WHERE short = ?")) {
			ps.setString(1, shortBody);
			ps.setQueryTimeout(5);
			try (ResultSet rs = ps.executeQuery()) {
				return rs.next() ? rs.getString(1) : null;
			}
		} catch (SQLException ex) {
			System.err.println("[ObjectId] 查询短 id 失败：" + ex.getMessage());
			return null;
		}
	}

	/** 按存储键查已经签发的短 id。 */
	private String queryShortByFull(String full) {
		try (PreparedStatement ps = connection
				.prepareStatement("SELECT short FROM object_short_id WHERE full = ?")) {
			ps.setString(1, full);
			ps.setQueryTimeout(5);
			try (ResultSet rs = ps.executeQuery()) {
				return rs.next() ? rs.getString(1) : null;
			}
		} catch (SQLException ex) {
			System.err.println("[ObjectId] 查询存储键失败：" + ex.getMessage());
			return null;
		}
	}

	/** 插入映射；主键/唯一键冲突时返回 false。 */
	private boolean insert(String shortBody, String full) {
		try (PreparedStatement ps = connection
				.prepareStatement("INSERT OR IGNORE INTO object_short_id(short, full) VALUES(?, ?)")) {
			ps.setString(1, shortBody);
			ps.setString(2, full);
			ps.setQueryTimeout(5);
			return ps.executeUpdate() > 0;
		} catch (SQLException ex) {
			System.err.println("[ObjectId] 写入短 id 失败：" + ex.getMessage());
			return false;
		}
	}
}
