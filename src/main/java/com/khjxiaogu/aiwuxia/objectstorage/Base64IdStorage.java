package com.khjxiaogu.aiwuxia.objectstorage;

import java.io.File;
import java.io.IOException;
import java.util.function.Consumer;

import com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf;
import com.khjxiaogu.aiwuxia.utils.ObjectId;

/**
 * 对象存储 id 的表示层。
 * <p>
 * 在真正的存储实现（{@link LocalStorage} / {@link TOStorage} / {@link DelegatingStorage}）外面包一层：
 * </p>
 * <ul>
 *   <li><b>输出</b>：存储返回的键统一转成 <b>完整 Base64 id</b>。完整 id 自包含、
 *       可逆，不需要任何索引，因此程序内部（历史、会话状态、工具结果与参数、缓存键）流转的都是它；</li>
 *   <li><b>输入</b>：任意写法都接受——短 id 走索引解析回十六进制，完整 id 直接解码，
 *       之后才交给存储。</li>
 * </ul>
 * <p>
 * 短 id（16 个字符）只由 LLM/URL 边界产生（见 {@link com.khjxiaogu.aiwuxia.utils.ObjectId#shortId(String)}），
 * 本类不输出短 id。磁盘文件与 TOS 对象键仍然是内容哈希，
 * {@link com.khjxiaogu.aiwuxia.utils.ContentHash} 与本地模型缓存键也仍然是它。
 * </p>
 */
public class Base64IdStorage implements ObjectStorageProvider {

	/** 真正读写数据的存储实现，它只接受十六进制键。 */
	private final ObjectStorageProvider delegate;

	/**
	 * @param delegate 被包装的对象存储，不能为 null
	 */
	private Base64IdStorage(ObjectStorageProvider delegate) {
		this.delegate = delegate instanceof Base64IdStorage ? ((Base64IdStorage) delegate).delegate : delegate;
	}

	/**
	 * 包装对象存储：顺带确保全局短 id 索引可用（LLM/URL 边界签发与解析短 id 时用）。
	 *
	 * @param storage 对象存储，可为 null
	 * @return 对外使用完整 id 的对象存储
	 */
	public static ObjectStorageProvider wrap(ObjectStorageProvider storage) {
		if (storage == null || storage instanceof Base64IdStorage) {
			return storage;
		}
		try {
			// 索引不可用只影响短 id，读写与完整 id 不受影响
			ShortIdIndex.get();
		} catch (Throwable ex) {
			System.err.println("[ObjectId] 短 id 索引初始化失败：" + ex);
		}
		return new Base64IdStorage(storage);
	}

	/** 被包装的真实存储（十六进制键）。 */
	public ObjectStorageProvider getDelegate() {
		return delegate;
	}

	/** 入参归一化：能识别成对象 id（含短 id）就转成十六进制，识别不了原样交给存储。 */
	private static String keyOf(String fn) {
		String key = ObjectId.toHexResolved(fn);
		return key == null ? fn : key;
	}

	/**
	 * 出参转码：存储键转成程序内部统一使用的完整 Base64 id。
	 * <p>
	 * 完整 id 可逆、不依赖索引，因此历史记录、会话状态、工具结果与参数都能直接拿它互相流转。
	 * 需要给 LLM/URL 的短 id 由边界自己调用
	 * {@link com.khjxiaogu.aiwuxia.utils.ObjectId#shortId(String)} 生成。
	 * </p>
	 */
	private String idOf(String key) {
		if (key == null || key.isEmpty()) {
			return key;
		}
		int dot = key.indexOf('.');
		String body = dot >= 0 ? key.substring(0, dot) : key;
		String suffix = dot >= 0 ? key.substring(dot) : "";
		String fullBody = ObjectId.base64BodyOfKey(body);
		return fullBody == null ? key : fullBody + suffix;
	}

	@Override
	public boolean exists(String fn, Consumer<UsageIntf<?>> addUsage) {
		return delegate.exists(keyOf(fn), addUsage);
	}

	@Override
	public String upload(String fn, byte[] data, Consumer<UsageIntf<?>> addUsage) throws IOException {
		return idOf(delegate.upload(keyOf(fn), data, addUsage));
	}

	@Override
	public String uploadIfNotExists(byte[] data, String extension, Consumer<UsageIntf<?>> addUsage)
			throws IOException {
		return idOf(delegate.uploadIfNotExists(data, extension, addUsage));
	}

	@Override
	public String getDataUrl(String fn, Consumer<UsageIntf<?>> addUsage) throws IOException {
		return delegate.getDataUrl(keyOf(fn), addUsage);
	}

	@Override
	public String getHttpUrl(String fn, Consumer<UsageIntf<?>> addUsage) throws IOException {
		return delegate.getHttpUrl(keyOf(fn), addUsage);
	}

	@Override
	public String getPreferredUrl(String fn, Consumer<UsageIntf<?>> addUsage) throws IOException {
		return delegate.getPreferredUrl(keyOf(fn), addUsage);
	}

	@Override
	public byte[] download(String fn, Consumer<UsageIntf<?>> addUsage) throws IOException {
		return delegate.download(keyOf(fn), addUsage);
	}

	@Override
	public String contentType(String fn, Consumer<UsageIntf<?>> addUsage) throws IOException {
		return delegate.contentType(keyOf(fn), addUsage);
	}

	@Override
	public boolean delete(String fn) throws IOException {
		return delegate.delete(keyOf(fn));
	}
}
