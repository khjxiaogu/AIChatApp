package com.khjxiaogu.aiwuxia.modelproxy;

import java.io.IOException;

import com.khjxiaogu.aiwuxia.modelproxy.protocol.LocalModelProtocol;

/**
 * 本地模型任务被取消时抛出的异常。
 * <p>
 * 服务器向连接器发出 {@link LocalModelProtocol#TYPE_CANCEL} 后，连接器按任务的实际实现决定
 * 能否取消，并回一条 {@link LocalModelProtocol#TYPE_CANCEL_RESULT}：
 * </p>
 * <ul>
 *   <li>{@code success=false}：任务会继续执行，服务器不会取消等待，也不会退还任何配额；</li>
 *   <li>{@code success=true}：任务已经停止，等待该任务的一方立即结束等待（本异常），
 *       {@link #getRefundRatio()} 是执行方给出的“未消费部分”比例，调用方按该比例退还预扣配额，
 *       剩余部分视为已经消费、照常扣除。</li>
 * </ul>
 * <p>
 * 目前只有 MCP 工具调用有预扣配额（{@link com.khjxiaogu.aiwuxia.mcp.server.McpServer} 的固定调用费），
 * 因此退款由 MCP 结算链路按 {@link #getRefundRatio()} 完成。非 MCP 调用（语音合成等）只把异常
 * 当作普通失败向上抛，不影响取消本身。
 * </p>
 */
public class LocalModelCancelledException extends IOException {

	/** 序列化版本。 */
	private static final long serialVersionUID = 1L;

	/** 被取消的请求 ID。 */
	private final String reqid;
	/** 是否真的取消成功；失败时不会抛出本异常，保留字段便于包装场景判断。 */
	private final boolean cancelled;
	/** 未消费部分的返还比例（0~1）。 */
	private final double refundRatio;
	/** 取消说明（执行方给的描述）。 */
	private final String detail;

	/**
	 * @param reqid       请求 ID
	 * @param cancelled   是否取消成功
	 * @param refundRatio 未消费部分的返还比例，会被限制在 0~1
	 * @param detail      说明，可为 null
	 */
	public LocalModelCancelledException(String reqid, boolean cancelled, double refundRatio, String detail) {
		super(messageOf(reqid, cancelled, refundRatio, detail));
		this.reqid = reqid == null ? "" : reqid;
		this.cancelled = cancelled;
		this.refundRatio = Double.isNaN(refundRatio) ? 0d : Math.max(0d, Math.min(1d, refundRatio));
		this.detail = detail == null ? "" : detail;
	}

	/** 被取消的请求 ID。 */
	public String getReqid() {
		return reqid;
	}

	/** 是否取消成功。 */
	public boolean isCancelled() {
		return cancelled;
	}

	/** 未消费部分的返还比例（0~1）。 */
	public double getRefundRatio() {
		return refundRatio;
	}

	/** 执行方给出的取消说明，没有时为空串。 */
	public String getDetail() {
		return detail;
	}

	/**
	 * 在异常链里查找取消异常。
	 * <p>
	 * 取消异常会穿过工具、future、线程池等多层包装（{@code ExecutionException}、
	 * {@code CompletionException}、工具自己包出来的 {@link IOException}），结算时用本方法定位
	 * 真正的取消异常，才能拿到返还比例。
	 * </p>
	 *
	 * @param error 任意异常，可为 null
	 * @return 找到的取消异常；没有时返回 null
	 */
	public static LocalModelCancelledException find(Throwable error) {
		Throwable current = error;
		int guard = 0;
		while (current != null && guard++ < 32) {
			if (current instanceof LocalModelCancelledException) {
				return (LocalModelCancelledException) current;
			}
			Throwable next = current.getCause();
			if (next == current) {
				break;
			}
			current = next;
		}
		return null;
	}

	/** 拼出便于日志与工具结果展示的说明。 */
	private static String messageOf(String reqid, boolean cancelled, double refundRatio, String detail) {
		double ratio = Double.isNaN(refundRatio) ? 0d : Math.max(0d, Math.min(1d, refundRatio));
		StringBuilder text = new StringBuilder(cancelled ? "本地模型任务已取消" : "本地模型任务无法取消");
		text.append("（返还比例 ").append(Math.round(ratio * 100d)).append("%）");
		if (reqid != null && !reqid.trim().isEmpty()) {
			text.append("：reqid=").append(reqid.trim());
		}
		if (detail != null && !detail.trim().isEmpty()) {
			text.append("，").append(detail.trim());
		}
		return text.toString();
	}
}
