package com.khjxiaogu.aiwuxia.modelproxy;

import com.khjxiaogu.aiwuxia.utils.RemoteUrl;

/**
 * 一次本地模型调用的结果。
 * <p>
 * 两种形态：
 * </p>
 * <ul>
 *   <li><b>字节结果</b>：{@link #bodyData} 就是文件内容（老行为）；</li>
 *   <li><b>重定向结果</b>：本地模型客户端只回传“对象存储 url + 文件的 48 位 id”
 *       （{@link #fileId} 与 {@link #url}），文件本身留在对象存储，服务器按 id 访问时 302 跳转。
 *       需要字节的调用方用 {@link #data()} 惰性下载并缓存。</li>
 * </ul>
 */
public class ModelGenerationResult {
	/** 结果字节；重定向结果在真正读取前为 null。 */
	public final byte[] bodyData;
	/** 结果格式/扩展名（mp3、png、mp4 等）。 */
	public final String format;
	/** 对象存储地址；只有重定向结果非空。 */
	public final String url;
	/** 对象存储的完整 id（48 位 Base64，可带扩展名）；只有重定向结果非空。 */
	public final String fileId;
	/** 内容类型（来自 HEAD 校验），可为空。 */
	public final String contentType;
	/** 内容大小（来自 HEAD 校验），未知时为 -1。 */
	public final long size;
	/**
	 * 对象存储费（token）。
	 * <p>
	 * 只有“客户端自行上传对象存储并以 url/id 方式返回”的结果才带这笔费用；按字节回传的结果恒为 0。
	 * 服务端不区分模型类型，统一按 {@link com.khjxiaogu.aiwuxia.objectstorage.ObjectStorageFeeUsage}
	 * 记账。
	 * </p>
	 */
	public final long storageTokens;

	/** 重定向结果惰性下载后的缓存（避免同一个结果重复下载）。 */
	private volatile byte[] downloaded;

	public ModelGenerationResult(byte[] audioData, String format) {
		this(audioData, format, null, null, null, -1L, 0L);
	}

	private ModelGenerationResult(byte[] bodyData, String format, String fileId, String url, String contentType,
			long size, long storageTokens) {
		super();
		this.bodyData = bodyData;
		this.format = format;
		this.fileId = fileId;
		this.url = url;
		this.contentType = contentType;
		this.size = size;
		this.storageTokens = Math.max(0L, storageTokens);
	}

	/**
	 * 构造一个“对象存储重定向”结果：文件不在服务器本地，按 id 访问时跳转到对象存储。
	 *
	 * @param fileId        文件 id（48 位 Base64，可带扩展名）
	 * @param url           对象存储地址（已通过 HEAD 校验）
	 * @param format        格式/扩展名
	 * @param contentType   内容类型，可为空
	 * @param size          文件大小，未知时为 -1
	 * @param storageTokens 对象存储费（token），没有时为 0
	 * @return 结果对象
	 */
	public static ModelGenerationResult redirect(String fileId, String url, String format, String contentType,
			long size, long storageTokens) {
		return new ModelGenerationResult(null, format, fileId, url, contentType, size, storageTokens);
	}

	/**
	 * 构造一个不带费用的“对象存储重定向”结果。
	 *
	 * @param fileId      文件 id
	 * @param url         对象存储地址
	 * @param format      格式/扩展名
	 * @param contentType 内容类型，可为空
	 * @param size        文件大小，未知时为 -1
	 * @return 结果对象
	 */
	public static ModelGenerationResult redirect(String fileId, String url, String format, String contentType,
			long size) {
		return redirect(fileId, url, format, contentType, size, 0L);
	}

	/**
	 * 把本次结果的对象存储费计入用量（只有 url/id 方式且客户端上传了对象存储时才有费用）。
	 *
	 * @param usage 用量接收方，可为 null
	 */
	public void addStorageFee(java.util.function.Consumer<com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf<?>> usage) {
		if (usage != null && storageTokens > 0L) {
			usage.accept(new com.khjxiaogu.aiwuxia.objectstorage.ObjectStorageFeeUsage(storageTokens));
		}
	}

	/**
	 * 是否是“对象存储重定向”结果。
	 *
	 * @return url 与 fileId 都非空时返回 true
	 */
	public boolean isUrlBacked() {
		return url != null && !url.isEmpty() && fileId != null && !fileId.isEmpty();
	}

	/**
	 * 取结果字节：字节结果直接返回；重定向结果按 url 惰性下载一次并缓存。
	 * <p>
	 * 下载上限默认 2 GiB，可用 {@code -DlocalModelUrlResultMaxMb} 调整（负数表示不限制）。
	 * 下载失败返回 null，调用方按“结果不可用”处理。
	 * </p>
	 *
	 * @return 结果字节；无法取得时返回 null
	 */
	public byte[] data() {
		if (bodyData != null) {
			return bodyData;
		}
		if (!isUrlBacked()) {
			return null;
		}
		byte[] cached = downloaded;
		if (cached != null) {
			return cached;
		}
		synchronized (this) {
			if (downloaded != null) {
				return downloaded;
			}
			try {
				System.out.println("[LocalModel] 结果是对象存储重定向，按需下载：id=" + shortId(fileId) + " url="
						+ RemoteUrl.shortUrl(url));
				downloaded = RemoteUrl.download(url, maxDownloadBytes());
				return downloaded;
			} catch (Exception ex) {
				System.err.println("[LocalModel] 重定向结果下载失败：id=" + shortId(fileId) + " 错误=" + ex);
				return null;
			}
		}
	}

	/** 结果是否带有可取用的内容（字节结果或可下载的重定向结果）。 */
	public boolean hasData() {
		return bodyData != null || isUrlBacked();
	}

	/** 重定向结果允许下载的最大字节数：{@code -DlocalModelUrlResultMaxMb}，默认 2 GiB。 */
	private static long maxDownloadBytes() {
		String raw = System.getProperty("localModelUrlResultMaxMb", "").trim();
		long mb = 2048L;
		if (!raw.isEmpty()) {
			try {
				mb = Long.parseLong(raw);
			} catch (NumberFormatException ignored) {
				mb = 2048L;
			}
		}
		return mb <= 0L ? -1L : mb * 1024L * 1024L;
	}

	/** 日志里只显示 id 前 12 位。 */
	private static String shortId(String id) {
		return id == null || id.length() <= 12 ? id : id.substring(0, 12) + "…";
	}
}
