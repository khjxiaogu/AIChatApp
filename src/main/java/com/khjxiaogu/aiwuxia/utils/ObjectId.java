package com.khjxiaogu.aiwuxia.utils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 对象存储 id 的表示转换。
 * <p>
 * 对象 id 本质上是 {@link ContentHash} 生成的 36 字节内容键（SHA-256 32 字节 + 内容长度 4 字节），
 * 有三种等价写法：
 * </p>
 * <ul>
 *   <li><b>存储键</b>：72 位小写十六进制，例如 {@code fca846c4...0018044a}。这是磁盘/TOS 里真正使用的
 *       键，{@link ContentHash}、本地存储与远端存储都只认这种写法；</li>
 *   <li><b>完整对外 id</b>：48 位 URL 安全的 Base64（base64url，无填充），完整表达 36 字节内容，
 *       不需要任何索引即可还原；</li>
 *   <li><b>短 id</b>：16 个字符（96 bit），由存储键再哈希一次得到，更省 token/字符。
 *       短 id 是<b>不可逆</b>的，必须通过 {@link ShortIdCodec}（生产环境是
 *       {@code objectstorage.ShortIdIndex} 的全局映射表 {@code save/object_ids.db}）解析回存储键；
 *       撞键时先换哈希次数（最多 {@value #SHORT_REHASH_ATTEMPTS} 次），仍然撞才把长度加长到 20、24……40。</li>
 * </ul>
 * <p>
 * 三种写法都可以带扩展名（例如 {@code .mp4}）；base64url 字母表不含点号，因此点号之后的部分永远
 * 是扩展名，不会和主体混淆。
 * </p>
 * <p>
 * 分层约定：
 * </p>
 * <ul>
 *   <li><b>程序内部</b>（历史记录、会话状态、工具结果与参数、缓存键、DB）一律用<b>完整 id</b>：
 *       存储键或 {@link #toBase64(String)} 的 48 位 Base64。完整 id 自包含、可逆，不依赖任何索引；</li>
 *   <li><b>只给 LLM 与 URL 用短 id</b>（{@link #shortId(String)}）：工具结果的媒体链接、模型看到的
 *       参数说明、以及 {@code file_id}/{@code image_id} 等 URL 查询参数。短 id 不可逆，靠全局索引
 *       索引解析回存储键；解析失败的短 id 一律按“不存在”处理。</li>
 * </ul>
 * <p>
 * 输入三种写法都接受（短 id 只在 LLM/URL 进入程序时出现，入口解析一次后内部就是完整 id）。
 * </p>
 */
public final class ObjectId {

	/** 十六进制写法的长度。 */
	public static final int HEX_LENGTH = 72;
	/** 完整 Base64 写法的长度（36 字节 = 48 个 base64url 字符）。 */
	public static final int BASE64_LENGTH = 48;
	/** 短 id 的默认长度（96 bit）。 */
	public static final int SHORT_LENGTH = 16;
	/** 短 id 撞键时重新哈希的最大次数（3 次都不行才加长）。 */
	public static final int SHORT_REHASH_ATTEMPTS = 3;
	/** 短 id 撞键加长的步长（4 个字符 = 3 字节）：16、20、24……40。 */
	public static final int SHORT_STEP = 4;
	/** 重新哈希得到的 Base64 主体最长长度：32 字节摘要 = 43 个字符。 */
	public static final int SHORT_HASH_MAX_LENGTH = 43;
	/** 加长的上限：超过该长度直接使用完整 48 位 Base64（内容键本身，必然唯一）。 */
	public static final int SHORT_GROW_LIMIT = 40;

	/** 十六进制主体（用于拼进其它正则）。 */
	public static final String HEX_BODY_REGEX = "[0-9a-fA-F]{72}";
	/** Base64url 主体：16、20、24 …… 48 个字符（短 id 到完整 id，用于拼进其它正则）。 */
	public static final String BASE64_BODY_REGEX = "[A-Za-z0-9_-]{16}(?:[A-Za-z0-9_-]{4}){0,8}";
	/** 任一种写法的主体，不含分组；调用方需要分组时自行加括号。 */
	public static final String BODY_REGEX = HEX_BODY_REGEX + "|" + BASE64_BODY_REGEX;
	/** 可选扩展名（可拼进其它正则）。 */
	public static final String SUFFIX_REGEX = "\\.(?:[0-9A-Za-z]{1,16})";
	/** 完整的对象 id（任一种写法 + 可选扩展名，不含捕获分组），可直接拼进其它正则。 */
	public static final String FULL_ID_REGEX = "(?:" + BODY_REGEX + ")(?:" + SUFFIX_REGEX + ")?";

	/** 完整 Base64 主体（48 个字符），可以无损解码。 */
	private static final Pattern BASE64_FULL_BODY = Pattern.compile("[A-Za-z0-9_-]{48}");
	/** 短 id 主体：16～44 个字符、按 4 逐级加长，不可无损解码。 */
	private static final Pattern SHORT_BODY = Pattern.compile("[A-Za-z0-9_-]{16}(?:[A-Za-z0-9_-]{4}){0,7}");
	private static final Pattern HEX_BODY = Pattern.compile(HEX_BODY_REGEX);
	private static final Pattern SUFFIX = Pattern.compile(SUFFIX_REGEX);
	/** 36 字节内容键的字节长度。 */
	private static final int KEY_BYTES = HEX_LENGTH / 2;
	private static final Base64.Decoder BASE64_DECODER = Base64.getUrlDecoder();
	private static final Base64.Encoder BASE64_ENCODER = Base64.getUrlEncoder().withoutPadding();

	/**
	 * 短 id 编解码器：负责「短 id → 存储键」的解析与「存储键 → 对外短 id」的签发。
	 * <p>
	 * 生产实现是 {@code objectstorage.ShortIdIndex}（全局映射表，默认 {@code save/object_ids.db}）；
	 * 没有安装实现时，{@link #shortId(String)} 退化为完整 48 位 Base64（短 id 无法解析）。
	 * </p>
	 */
	public interface ShortIdCodec {
		/**
		 * 解析短 id 主体。
		 *
		 * @param shortBody 不含扩展名的短 id 主体
		 * @return 72 位十六进制存储键主体；无法解析时返回 null
		 */
		String resolve(String shortBody);

		/**
		 * 为存储键签发对外短 id。
		 *
		 * @param hexBody 72 位十六进制存储键主体
		 * @return 短 id 主体（同一内容稳定返回同一个值）；无法签发时返回 null
		 */
		String issue(String hexBody);
	}

	/** 当前安装的短 id 编解码器，可为 null。 */
	private static volatile ShortIdCodec shortIdCodec;

	private ObjectId() {
	}

	/**
	 * 安装（或清除）短 id 编解码器；由对象存储初始化流程调用，幂等。
	 *
	 * @param codec 编解码器，null 表示清除
	 */
	public static void setShortIdCodec(ShortIdCodec codec) {
		shortIdCodec = codec;
	}

	/** 是否已安装短 id 编解码器。 */
	public static boolean hasShortIdCodec() {
		return shortIdCodec != null;
	}

	/**
	 * 把任意完整对象 id 写法归一化成存储键（72 位小写十六进制，可带扩展名）。
	 * <p>
	 * 只处理可无损解码的写法（72 位 hex 与 48 位 Base64）；短 id 请用 {@link #toHexResolved(String)}。
	 * </p>
	 *
	 * @param value 对象 id：72 位 hex 或 48 位 base64url，可带扩展名；可为 null
	 * @return 存储键；不是完整对象 id 时返回 {@code null}
	 */
	public static String toHex(String value) {
		String[] parts = parts(value);
		if (parts == null) {
			return null;
		}
		String body = parts[0];
		if (body.length() == HEX_LENGTH) {
			if (!HEX_BODY.matcher(body).matches()) {
				return null;
			}
			return body.toLowerCase(Locale.ROOT) + parts[1];
		}
		if (body.length() == BASE64_LENGTH) {
			if (!BASE64_FULL_BODY.matcher(body).matches()) {
				return null;
			}
			byte[] bytes;
			try {
				bytes = BASE64_DECODER.decode(body);
			} catch (IllegalArgumentException ex) {
				return null;
			}
			if (bytes.length != KEY_BYTES) {
				return null;
			}
			return hex(bytes) + parts[1];
		}
		return null;
	}

	/**
	 * 把任意对象 id 写法归一化成存储键，短 id 通过 {@link ShortIdCodec} 解析。
	 *
	 * @param value 对象 id：72 位 hex、48 位 Base64 或短 id，可带扩展名；可为 null
	 * @return 存储键；无法识别或短 id 解析不了时返回 {@code null}
	 */
	public static String toHexResolved(String value) {
		String key = toHex(value);
		if (key != null) {
			return key;
		}
		String[] parts = parts(value);
		if (parts == null || !isShort(parts[0])) {
			return null;
		}
		ShortIdCodec codec = shortIdCodec;
		if (codec == null) {
			return null;
		}
		String full = codec.resolve(parts[0]);
		if (full == null || !HEX_BODY.matcher(full).matches()) {
			return null;
		}
		return full.toLowerCase(Locale.ROOT) + parts[1];
	}

	/**
	 * 把任意对象 id 写法转成短 id（只用于 LLM 与 URL）；解析不了时返回 {@code null}。
	 * <p>
	 * 没有安装 {@link ShortIdCodec} 时退回完整 48 位 Base64 写法（仍然可用，只是更长）。
	 * 程序内部请用 {@link #toBase64(String)} 或存储键，不要用短 id。
	 * </p>
	 *
	 * @param value 对象 id，可为 null
	 * @return 短 id（默认 16 个字符，可带扩展名）；不是可解析的对象 id 时返回 null
	 */
	public static String shortIdOrNull(String value) {
		String key = toHexResolved(value);
		if (key == null) {
			return null;
		}
		int dot = key.indexOf('.');
		String body = dot >= 0 ? key.substring(0, dot) : key;
		String suffix = dot >= 0 ? key.substring(dot) : "";
		ShortIdCodec codec = shortIdCodec;
		String shortBody = codec == null ? null : codec.issue(body);
		if (shortBody == null) {
			shortBody = base64BodyOfKey(body);
		}
		return shortBody == null ? value : shortBody + suffix;
	}

	/**
	 * 把任意对象 id 写法转成短 id（只用于 LLM 与 URL）；不是对象 id 时原样返回。
	 *
	 * @param value 对象 id，可为 null
	 * @return 短 id；不是对象 id 时原样返回
	 */
	public static String shortId(String value) {
		String resolved = shortIdOrNull(value);
		return resolved == null ? value : resolved;
	}

	/**
	 * 把任意对象 id 写法转成完整 Base64 id（48 个字符，可带扩展名），供程序内部流转使用。
	 * <p>
	 * 与 {@link #toBase64(String)} 的区别：这个会先把短 id 解析回存储键，再输出完整写法；
	 * 不是可解析的对象 id 时返回 {@code null}。
	 * </p>
	 *
	 * @param value 对象 id，可为 null
	 * @return 完整 Base64 id；不是可解析的对象 id 时返回 null
	 */
	public static String fullIdOrNull(String value) {
		String key = toHexResolved(value);
		if (key == null) {
			return null;
		}
		int dot = key.indexOf('.');
		String body = dot >= 0 ? key.substring(0, dot) : key;
		String suffix = dot >= 0 ? key.substring(dot) : "";
		String fullBody = base64BodyOfKey(body);
		return fullBody == null ? value : fullBody + suffix;
	}

	/**
	 * 计算短 id 主体：对存储键再哈希一次（长度与冲突次数都参与哈希），截取指定长度。
	 * <p>
	 * 同一个（存储键，长度，次数）永远得到同一个结果：同一份内容重复签发时总是同一个短 id，
	 * 索引丢失后重新登记也能得到同一个值。
	 * </p>
	 * <ul>
	 *   <li><b>换次数</b>：得到完全不同的哈希，用来避开撞键（最多 {@value #SHORT_REHASH_ATTEMPTS} 次）；</li>
	 *   <li><b>加长</b>：长度参与哈希，因此加长后的 id 与短 id 没有前缀关系，
	 *       被模型误截断的 id 只会解析失败，不会指向另一份内容。</li>
	 * </ul>
	 *
	 * @param hexBody 72 位十六进制存储键主体
	 * @param chars  期望长度（16、20……40）
	 * @param attempt 冲突次数，0 为首次哈希；负数按 0 处理
	 * @return 短 id 主体；参数非法或环境不支持 SHA-256 时返回 null
	 */
	public static String shortBodyOf(String hexBody, int chars, int attempt) {
		if (hexBody == null || hexBody.length() != HEX_LENGTH || !HEX_BODY.matcher(hexBody).matches()) {
			return null;
		}
		int length = Math.max(SHORT_LENGTH, Math.min(chars, SHORT_GROW_LIMIT));
		int tries = Math.max(0, attempt);
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			String input = hexBody.toLowerCase(Locale.ROOT) + '#' + tries + '#' + length;
			digest.update(input.getBytes(StandardCharsets.UTF_8));
			String encoded = BASE64_ENCODER.encodeToString(digest.digest());
			return encoded.length() <= length ? encoded : encoded.substring(0, length);
		} catch (NoSuchAlgorithmException ex) {
			// 所有 JVM 都必须支持 SHA-256
			return null;
		}
	}

	/**
	 * 把 72 位十六进制存储键主体编码成完整 48 位 Base64 主体。
	 *
	 * @param hexBody 十六进制主体，可为 null
	 * @return Base64 主体；非法时返回 null
	 */
	public static String base64BodyOfKey(String hexBody) {
		if (hexBody == null || hexBody.length() != HEX_LENGTH || !HEX_BODY.matcher(hexBody).matches()) {
			return null;
		}
		byte[] bytes = new byte[KEY_BYTES];
		for (int i = 0; i < bytes.length; i++) {
			bytes[i] = (byte) Integer.parseInt(hexBody.substring(i * 2, i * 2 + 2), 16);
		}
		return BASE64_ENCODER.encodeToString(bytes);
	}

	/**
	 * 把任意对象 id 写法转成完整 Base64 写法（48 位 base64url，可带扩展名）。
	 * <p>
	 * 传入的不是完整对象 id（链接、data URL、短 id、普通字符串）时原样返回。
	 * </p>
	 *
	 * @param value 对象 id，可为 null
	 * @return 完整 Base64 写法；不是完整对象 id 时原样返回
	 */
	public static String toBase64(String value) {
		String key = toHex(value);
		if (key == null) {
			return value;
		}
		int dot = key.indexOf('.');
		String body = dot >= 0 ? key.substring(0, dot) : key;
		String suffix = dot >= 0 ? key.substring(dot) : "";
		byte[] bytes = new byte[body.length() / 2];
		for (int i = 0; i < bytes.length; i++) {
			bytes[i] = (byte) Integer.parseInt(body.substring(i * 2, i * 2 + 2), 16);
		}
		return BASE64_ENCODER.encodeToString(bytes) + suffix;
	}

	/**
	 * 是否是对象 id（任一种写法，可带扩展名）。
	 * <p>
	 * 只做形状判断（不查索引），因此短 id 即使尚未登记也会返回 true；真正取用时由存储层解析，
	 * 解析不了就按“不存在”处理。
	 * </p>
	 *
	 * @param value 待判断字符串
	 * @return 是对象 id 时返回 true
	 */
	public static boolean isId(String value) {
		String[] parts = parts(value);
		if (parts == null) {
			return false;
		}
		String body = parts[0];
		if (body.length() == HEX_LENGTH) {
			return HEX_BODY.matcher(body).matches();
		}
		return BASE64_FULL_BODY.matcher(body).matches() || SHORT_BODY.matcher(body).matches();
	}

	/**
	 * 是否是短 id（16～44 个 base64url 字符，按 4 逐级加长）。只做形状判断。
	 *
	 * @param value 待判断字符串（可带扩展名）
	 * @return 是短 id 时返回 true
	 */
	public static boolean isShortId(String value) {
		String[] parts = parts(value);
		return parts != null && isShort(parts[0]);
	}

	/**
	 * 去掉对象 id 末尾的扩展名，只保留主体。
	 * <p>
	 * 对外链接（{@code ?file_id=...}、{@code ?image_id=...}）只放 id 主体：入口按 id 查文件，
	 * 扩展名只会污染链接（例如旧 SVS 实现回 {@code type=response} 时链接里会出现 {@code .response}）。
	 * 不是可识别 id 时原样返回，避免误伤普通字符串。
	 * </p>
	 *
	 * @param value 对象 id（任意写法，可带扩展名）
	 * @return 不带扩展名的 id；不是 id 时返回原值
	 */
	public static String bodyOf(String value) {
		if (value == null) {
			return null;
		}
		String text = value.trim();
		if (text.isEmpty()) {
			return text;
		}
		int dot = text.indexOf('.');
		if (dot <= 0) {
			return text;
		}
		String body = text.substring(0, dot);
		return isId(body) ? body : text;
	}

	/**
	 * 字节数组转小写十六进制。
	 *
	 * @param bytes 字节
	 * @return 十六进制字符串
	 */
	public static String hex(byte[] bytes) {
		StringBuilder builder = new StringBuilder(bytes.length * 2);
		for (byte value : bytes) {
			builder.append(Character.forDigit((value >> 4) & 0xF, 16));
			builder.append(Character.forDigit(value & 0xF, 16));
		}
		return builder.toString();
	}

	/** 主体是否是短 id 形状。 */
	private static boolean isShort(String body) {
		return body != null && body.length() >= SHORT_LENGTH && body.length() < BASE64_LENGTH
				&& SHORT_BODY.matcher(body).matches();
	}

	/** 拆出主体与扩展名；格式非法时返回 null。 */
	private static String[] parts(String value) {
		if (value == null) {
			return null;
		}
		String text = value.trim();
		if (text.isEmpty()) {
			return null;
		}
		int dot = text.indexOf('.');
		String body = dot >= 0 ? text.substring(0, dot) : text;
		String suffix = dot >= 0 ? text.substring(dot) : "";
		if (!suffix.isEmpty() && !SUFFIX.matcher(suffix).matches()) {
			return null;
		}
		return new String[] { body, suffix };
	}
}
