package com.khjxiaogu.aiwuxia.llm;

/**
 * 工具额度预估器。
 * <p>
 * MCP 服务器在真正调用工具之前，会用工具收到的完整入参调用本接口，得到本次调用预计消耗的
 * 配额（等效 token）。如果用户可用额度小于该预估值，服务器直接拒绝调用，避免用户额度不足时
 * 仍然执行昂贵的生成任务。
 * </p>
 * <p>
 * 预估器应尽量按与 {@link com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf#getEquivantTokens()}
 * 相同的口径返回；无法预估或参数非法时返回负数，服务器会跳过前置检查，让工具自己返回参数错误。
 * </p>
 */
@FunctionalInterface
public interface QuotaEstimator {

	/**
	 * 估算一次调用需要的配额。
	 *
	 * @param arguments 工具完整入参 JSON 字符串（URL 已解析成对象存储 ID）
	 * @return 预计配额（等效 token）；负数表示无法预估
	 */
	double estimate(String arguments);
}
