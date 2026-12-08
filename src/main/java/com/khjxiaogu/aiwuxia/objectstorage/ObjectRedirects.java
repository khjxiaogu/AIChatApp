package com.khjxiaogu.aiwuxia.objectstorage;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import com.khjxiaogu.aiwuxia.utils.ContentHash;
import com.khjxiaogu.aiwuxia.utils.ObjectId;
import com.khjxiaogu.aiwuxia.utils.RemoteUrl;

/**
 * 对象存储重定向登记表：对象 id → 外部对象存储地址。
 * <p>
 * 本地模型客户端可以<b>不把文件本身</b>发回服务器，而是回传“对象存储 url + 文件的 48 位 id”。
 * 服务器收到后先对 url 做一次 {@code HEAD} 形式校验（{@link RemoteUrl#head(String, long)}），
 * 通过才登记到这里；之后按这个 id 访问文件时（例如 {@code /aichat/mcp/media?file_id=...}），
 * 服务端再校验一次并直接 302 跳到对象存储，文件本身不落到服务器磁盘。
 * </p>
 * <p>
 * id 统一按 {@link ObjectId#toHexResolved(String)} 归一化成 72 位十六进制存储键（可带扩展名），
 * 因此短 id、48 位 Base64、历史 hex 写法都能命中同一条记录。登记表默认持久化在
 * {@code save/object_redirects.db}（{@code -DobjectRedirectDb} 可改）；数据库打不开时退回纯内存，
 * 功能仍然可用，只是重启后需要重新登记。
 * </p>
 */
public final class ObjectRedirects {

	/** 数据库路径系统属性名。 */
	public static final String DB_PROPERTY = "objectRedirectDb";
	/** HEAD 校验允许的最大文件大小（MB）系统属性名。 */
	public static final String MAX_MB_PROPERTY = "objectRedirectMaxMb";
	/** 默认允许的最大文件大小：4 GiB。 */
	public static final long DEFAULT_MAX_MB = 4096L;

	private static final Object LOCK = new Object();
	/** 全局实例（未初始化时为 null）。 */
	private static volatile ObjectRedirects instance;
	/** 当前实例的数据库路径，用于识别重复初始化。 */
	private static String instancePath;

	/** 归一化 id → 重定向记录。 */
	private final Map<String, Redirect> cache = new ConcurrentHashMap<>();
	/** 登记/命中次数（诊断用）。 */
	private final AtomicLong recorded = new AtomicLong();
	private final AtomicLong validated = new AtomicLong();
	/** SQLite 连接；打开失败时为 null（只保留内存表）。 */
	private final Connection connection;
	/** 数据库文件；纯内存模式下为 null。 */
	private final File file;
	private volatile boolean closed;

	private ObjectRedirects(File file, Connection connection) {
		this.file = file;
		this.connection = connection;
	}

	/**
	 * 打开（或切换）全局登记表。
	 *
	 * @param dbFile 数据库文件；null 时退回默认路径
	 * @return 登记表实例，永不为 null
	 */
	public static ObjectRedirects init(File dbFile) {
		File target = dbFile == null ? defaultFile() : dbFile.getAbsoluteFile();
		synchronized (LOCK) {
			if (instance != null && !instance.closed && target.getPath().equals(instancePath)) {
				return instance;
			}
			if (instance != null) {
				instance.close();
			}
			Connection connection = null;
			try {
				File parent = target.getParentFile();
				if (parent != null) {
					parent.mkdirs();
				}
				connection = DriverManager.getConnection("jdbc:sqlite:" + target.getAbsolutePath());
				try (Statement stmt = connection.createStatement()) {
					stmt.execute("PRAGMA busy_timeout=5000");
					stmt.execute("PRAGMA journal_mode=WAL");
					stmt.execute("CREATE TABLE IF NOT EXISTS object_redirect ("
							+ "key TEXT PRIMARY KEY, "
							+ "url TEXT NOT NULL, "
							+ "content_type TEXT, "
							+ "size INTEGER, "
							+ "created_at INTEGER"
							+ ")");
				}
				instance = new ObjectRedirects(target, connection);
				instancePath = target.getPath();
				System.out.println("[ObjectRedirect] 重定向登记表：" + target.getPath());
			} catch (Throwable ex) {
				if (connection != null) {
					try {
						connection.close();
					} catch (SQLException ignored) {
					}
				}
				System.err.println("[ObjectRedirect] 登记表打开失败，改用内存模式：" + ex);
				instance = new ObjectRedirects(null, null);
				instancePath = null;
			}
			return instance;
		}
	}

	/**
	 * 取全局登记表；尚未初始化时按默认路径打开。
	 *
	 * @return 登记表实例，永不为 null
	 */
	public static ObjectRedirects get() {
		ObjectRedirects current = instance;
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

	/** 默认数据库路径：{@code -DobjectRedirectDb} 优先，否则 {@code save/object_redirects.db}。 */
	private static File defaultFile() {
		String property = System.getProperty(DB_PROPERTY, "").trim();
		if (!property.isEmpty()) {
			return new File(property);
		}
		return new File(new File("save"), "object_redirects.db");
	}

	/** HEAD 校验允许的最大字节数。 */
	public static long maxBytes() {
		String raw = System.getProperty(MAX_MB_PROPERTY, "").trim();
		long mb = DEFAULT_MAX_MB;
		if (!raw.isEmpty()) {
			try {
				mb = Long.parseLong(raw);
			} catch (NumberFormatException ignored) {
				mb = DEFAULT_MAX_MB;
			}
		}
		return mb <= 0L ? -1L : mb * 1024L * 1024L;
	}

	/**
	 * 用一个 id 和一个 url 登记重定向（调用方应先做过 HEAD 校验）。
	 *
	 * @param id         对象 id（任意写法）
	 * @param url        对象存储地址（http(s)）
	 * @param contentType 内容类型，可为空
	 * @param size       内容大小，未知时为 -1
	 * @return 登记成功返回 true；id 无法识别时返回 false
	 */
	public boolean record(String id, String url, String contentType, long size) {
		String key = keyOf(id);
		if (key == null || url == null || url.trim().isEmpty()) {
			return false;
		}
		Redirect redirect = new Redirect(url.trim(), contentType == null ? "" : contentType, size,
				System.currentTimeMillis());
		cache.put(key, redirect);
		persist(key, redirect);
		recorded.incrementAndGet();
		return true;
	}

	/**
	 * 查询 id 对应的重定向（不校验）。
	 *
	 * @param id 对象 id（任意写法）
	 * @return 重定向记录；没有时返回 null
	 */
	public Redirect find(String id) {
		String key = keyOf(id);
		if (key == null) {
			return null;
		}
		Redirect cached = cache.get(key);
		if (cached != null) {
			return cached;
		}
		Redirect loaded = load(key);
		if (loaded != null) {
			cache.put(key, loaded);
		}
		return loaded;
	}

	/**
	 * 查询并做 HEAD 形式校验；校验失败会顺手删除这条登记。
	 * <p>
	 * 访问文件、以及把 id 当作附件复用时都走这里：对象存储里的文件可能已经过期/被删，
	 * 只有当前仍然可达的 url 才值得继续使用。
	 * </p>
	 *
	 * @param id 对象 id（任意写法）
	 * @return 校验通过的重定向；没有登记或校验失败时返回 null
	 */
	public Redirect redirectOf(String id) {
		Redirect redirect = find(id);
		if (redirect == null) {
			return null;
		}
		RemoteUrl.HeadInfo head = RemoteUrl.head(redirect.url, maxBytes());
		if (head == null) {
			forget(id);
			System.err.println("[ObjectRedirect] HEAD 校验失败，已删除重定向：id=" + shortKey(id) + " url="
					+ RemoteUrl.shortUrl(redirect.url));
			return null;
		}
		validated.incrementAndGet();
		if (!head.url.equals(redirect.url) || !head.contentType.equals(redirect.contentType)
				|| head.size != redirect.size) {
			record(id, head.url, head.contentType, head.size);
		}
		return new Redirect(head.url, head.contentType, head.size, redirect.createdAt);
	}

	/**
	 * 删除某个 id 的重定向登记。
	 *
	 * @param id 对象 id（任意写法）
	 */
	public void forget(String id) {
		String key = keyOf(id);
		if (key == null) {
			return;
		}
		cache.remove(key);
		delete(key);
	}

	/** 当前登记条数（内存视图，测试/诊断用）。 */
	public int size() {
		return cache.size();
	}

	/** 登记与校验计数，供日志诊断。 */
	public String summary() {
		return "登记=" + recorded.get() + " 校验通过=" + validated.get() + " 内存条目=" + cache.size();
	}

	/** 关闭登记表（进程退出/测试）。 */
	public synchronized void close() {
		closed = true;
		cache.clear();
		if (connection != null) {
			try {
				connection.close();
			} catch (SQLException ignored) {
			}
		}
	}

	/** 把 id 归一化成登记键；无法识别时返回 null。 */
	private static String keyOf(String id) {
		if (id == null || id.trim().isEmpty()) {
			return null;
		}
		String text = id.trim();
		// 优先按内容键归一化（去掉媒体扩展名）：同一个文件无论带不带后缀都能命中同一条重定向
		String normalized = ContentHash.normalize(text);
		if (normalized != null) {
			return normalized;
		}
		return ObjectId.toHexResolved(text);
	}

	/** 写库（内存模式下空操作）。 */
	private void persist(String key, Redirect redirect) {
		if (connection == null) {
			return;
		}
		synchronized (this) {
			try (PreparedStatement ps = connection.prepareStatement(
					"INSERT OR REPLACE INTO object_redirect(key, url, content_type, size, created_at) VALUES(?,?,?,?,?)")) {
				ps.setString(1, key);
				ps.setString(2, redirect.url);
				ps.setString(3, redirect.contentType);
				ps.setLong(4, redirect.size);
				ps.setLong(5, redirect.createdAt);
				ps.setQueryTimeout(5);
				ps.executeUpdate();
			} catch (SQLException ex) {
				System.err.println("[ObjectRedirect] 写入登记失败：" + ex.getMessage());
			}
		}
	}

	/** 读库。 */
	private Redirect load(String key) {
		if (connection == null) {
			return null;
		}
		synchronized (this) {
			try (PreparedStatement ps = connection
					.prepareStatement("SELECT url, content_type, size, created_at FROM object_redirect WHERE key = ?")) {
				ps.setString(1, key);
				ps.setQueryTimeout(5);
				try (ResultSet rs = ps.executeQuery()) {
					if (!rs.next()) {
						return null;
					}
					return new Redirect(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4));
				}
			} catch (SQLException ex) {
				System.err.println("[ObjectRedirect] 查询登记失败：" + ex.getMessage());
				return null;
			}
		}
	}

	/** 删库。 */
	private void delete(String key) {
		if (connection == null) {
			return;
		}
		synchronized (this) {
			try (PreparedStatement ps = connection.prepareStatement("DELETE FROM object_redirect WHERE key = ?")) {
				ps.setString(1, key);
				ps.setQueryTimeout(5);
				ps.executeUpdate();
			} catch (SQLException ex) {
				System.err.println("[ObjectRedirect] 删除登记失败：" + ex.getMessage());
			}
		}
	}

	/** 日志里只显示 id 前 12 位。 */
	private static String shortKey(String key) {
		return key == null || key.length() <= 12 ? key : key.substring(0, 12) + "…";
	}

	/** 一条重定向记录。 */
	public static final class Redirect {
		/** 对象存储地址（HEAD 校验后可能是最终地址）。 */
		public final String url;
		/** 小写 MIME，可为空串。 */
		public final String contentType;
		/** 内容大小，未知时为 -1。 */
		public final long size;
		/** 登记时间（毫秒时间戳）。 */
		public final long createdAt;

		Redirect(String url, String contentType, long size, long createdAt) {
			this.url = url == null ? "" : url;
			this.contentType = contentType == null ? "" : contentType;
			this.size = size;
			this.createdAt = createdAt;
		}

		@Override
		public String toString() {
			return "Redirect[url=" + RemoteUrl.shortUrl(url) + ", type=" + contentType + ", size=" + size + "]";
		}
	}
}
