package com.khjxiaogu.aiwuxia.utils;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.regex.Pattern;

/**
 * 内容寻址键工具。
 * <p>
 * 键 = SHA-256(内容) 的 64 位十六进制 + 内容长度（4 字节大端）的 8 位十六进制，共 72 位，
 * 例如 {@code fca846c4...0018044a}。服务端对象存储、语音 id 与本地模型部署侧的磁盘缓存
 * 都用同一套键，因此“服务端对象 id”可以直接当作“部署侧缓存键”使用。
 * </p>
 * <p>
 * 对象 id 对外还可能是短 id 或完整的 Base64 写法（见 {@link ObjectId}），本类只负责把各种
 * 写法都归一化成磁盘缓存使用的内容哈希键。
 * </p>
 */
public final class ContentHash {

	/** 键长度：64 位摘要 + 8 位长度。 */
	public static final int KEY_LENGTH = 72;

	/** 媒体扩展名（缓存键里允许、且归一化时会被去掉的后缀）。 */
	private static final Pattern MEDIA_SUFFIX = Pattern.compile(
			"\\.(?:png|jpe?g|gif|webp|svg|bmp|mp4|webm|mov|mkv|mp3|wav|ogg|m4a|flac)",
			Pattern.CASE_INSENSITIVE);

	private ContentHash() {
	}

	/**
	 * 计算内容键。
	 *
	 * @param data 内容，不能为 null
	 * @return 72 位十六进制键
	 */
	public static String keyOf(byte[] data) {
		if (data == null) {
			throw new IllegalArgumentException("data 不能为空");
		}
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			return hex(digest.digest(data)) + hex(ByteBuffer.allocate(4).putInt(data.length).array());
		} catch (NoSuchAlgorithmException ex) {
			// 所有 JVM 都必须支持 SHA-256
			throw new IllegalStateException("JVM 不支持 SHA-256", ex);
		}
	}

	/**
	 * 把“对象 id”归一化成缓存键：两种写法都接受，忽略大小写与末尾的媒体扩展名。
	 * <p>
	 * 对象存储 id 可能是内容哈希裸键（{@code <内容哈希>}），也可能是短 id 或完整的 Base64
	 * 写法，两种都可以带扩展名（{@code <id>.mp4}）。缓存文件统一用裸的十六进制键命名。
	 * </p>
	 *
	 * @param value 对象 id、附件里的内容键或任意字符串
	 * @return 72 位小写十六进制键；不是内容键时返回 {@code null}
	 */
	public static String normalize(String value) {
		String key = ObjectId.toHexResolved(value);
		if (key == null) {
			return null;
		}
		int dot = key.indexOf('.');
		if (dot < 0) {
			return key;
		}
		// 与旧行为一致：只有媒体扩展名会被去掉，.caption 这类附属文件后缀不算内容键
		if (!MEDIA_SUFFIX.matcher(key.substring(dot)).matches()) {
			return null;
		}
		return key.substring(0, dot);
	}

	/**
	 * 是否是内容键（允许带媒体扩展名）。
	 *
	 * @param value 待判断字符串
	 * @return 是内容键时返回 true
	 */
	public static boolean isKey(String value) {
		return normalize(value) != null;
	}

	/**
	 * 字节数组转小写十六进制。
	 *
	 * @param bytes 字节
	 * @return 十六进制字符串
	 */
	public static String hex(byte[] bytes) {
		return ObjectId.hex(bytes);
	}
}
