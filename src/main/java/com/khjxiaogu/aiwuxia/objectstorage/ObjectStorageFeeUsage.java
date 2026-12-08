package com.khjxiaogu.aiwuxia.objectstorage;

import com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf;

/**
 * 对象存储费：本地模型客户端自行把结果上传到它自己的对象存储时，随 url/id 结果回传的费用。
 * <p>
 * 服务端不区分模型类型，统一记作“对象存储费”；费用由客户端按文件大小计算
 * （默认 {@value #DEFAULT_TOKENS_PER_MIB} token/MiB，见
 * {@code -DlocalModelStorageTokensPerMib}）。只有 url/id 方式返回的结果才会带这笔费用，
 * 按字节回传的结果不收费。
 * </p>
 */
public class ObjectStorageFeeUsage implements UsageIntf<ObjectStorageFeeUsage> {

	/** 默认费率：500 token/MiB。 */
	public static final long DEFAULT_TOKENS_PER_MIB = 500L;

	/** 费用（token）。 */
	private long tokens;

	/**
	 * @param tokens 费用（token）；负数按 0 处理
	 */
	public ObjectStorageFeeUsage(long tokens) {
		super();
		this.tokens = Math.max(0L, tokens);
	}

	/** 费用（token）。 */
	public long getTokens() {
		return tokens;
	}

	@Override
	public void add(ObjectStorageFeeUsage another) {
		if (another != null) {
			tokens += another.tokens;
		}
	}

	@Override
	public void set(ObjectStorageFeeUsage another) {
		tokens = another == null ? 0L : another.tokens;
	}

	@Override
	public double getEquivantTokens() {
		return tokens;
	}

	@Override
	public String getUsageName() {
		return "对象存储费";
	}

	@Override
	public String toString() {
		return "对象存储费 " + tokens + " token";
	}
}
