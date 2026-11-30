package com.khjxiaogu.aiwuxia.vision;

import java.io.IOException;
import java.util.concurrent.TimeoutException;

import com.google.gson.JsonObject;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModel;
import com.khjxiaogu.aiwuxia.modelproxy.ModelGenerationResult;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient.ProgressReporter;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient.RequestHandler;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient.Response;
import com.khjxiaogu.aiwuxia.tools.ResourceLock;
import com.khjxiaogu.aiwuxia.tools.ResourceLock.ResourcePermit;
import com.khjxiaogu.aiwuxia.tools.TaskPriority;
import com.khjxiaogu.aiwuxia.utils.JsonConfig;

/**
 * SVS（歌声转换）的请求处理器。
 * <p>
 * 收到 SVS 请求后转给 localemp.py（HTTP）处理：先通过 {@link LocalModel#registerTask(String)}
 * 注册本地任务，等 localemp 把音频回调到服务器的 {@code /kh$localModelDeployData} 后，
 * 再把结果回传。因此本处理器所在进程必须能收到服务器的回调。
 * </p>
 * <p>
 * 真正拼装 localemp 请求、注册回调并等待结果的逻辑在 {@link SvsApi} 中；本处理器只负责
 * 资源锁、进度上报与错误包装。地址取构造参数或 {@code -DsvsHost=host:port}，默认
 * {@value SvsApi#DEFAULT_HOST}。
 * </p>
 * <p>
 * 支持 {@code localemp_api.md} 的参数：{@code url}、{@code voice}（兼容旧 {@code timbre}）、
 * {@code reqid}、{@code name}、{@code pitch}、{@code filter_radius}（兼容旧 {@code filter}）、
 * {@code protect}（兼容旧 {@code strength}）、{@code do_split}（默认 true）。
 * </p>
 * <p>
 * 请求按 {@code stream=true} 下发：localemp 新版会按阶段推送带预计总耗时的 {@code stage} 帧，
 * 本处理器把 {@code eta_total_seconds} 报成进度协议的 {@code eta}，因此计划耗时可以在任务中途
 * 被修正（前端按 {@code startedAt + eta} 重新推算进度与剩余时间）；旧版一次性响应仍然兼容。
 * </p>
 */
public final class SvsLocalModelHandler {

	/** localemp.py 默认地址。 */
	public static final String DEFAULT_SVS_HOST = SvsApi.DEFAULT_HOST;
	/** localemp 处理长音频可能较慢，客户端占用 4 份资源。 */
	private static final int SVS_RESOURCE_AMOUNT = 4;

	private SvsLocalModelHandler() {
	}

	/**
	 * 创建处理器。
	 *
	 * @param lock    与其它本地模型共享的资源锁，null 时新建一个容量 4 的锁
	 * @param svsHost localemp.py 地址，空串表示按 {@code -DsvsHost} / 默认地址
	 * @return 请求处理器
	 */
	public static RequestHandler create(ResourceLock lock, String svsHost) {
		final ResourceLock effectiveLock = lock == null ? new ResourceLock(SVS_RESOURCE_AMOUNT) : lock;
		final SvsApi api = new SvsApi(svsHost);
		return new RequestHandler() {
			@Override
			public Response handle(JsonObject request) {
				return SvsLocalModelHandler.handle(request, effectiveLock, api, ProgressReporter.NOOP);
			}

			@Override
			public Response handle(JsonObject request, ProgressReporter progress) {
				return SvsLocalModelHandler.handle(request, effectiveLock, api, progress);
			}
		};
	}

	/** 把服务器的 SVS 请求转给 localemp.py；结果由 localemp 回调完成本地任务后再回复。 */
	private static Response handle(JsonObject request, ResourceLock lock, SvsApi api,
			ProgressReporter progress) {
		String reqid = JsonConfig.getTrimmed(request, "reqid");
		progress.queued("等待本地模型资源");
		long queuedAt = System.currentTimeMillis();
		try (ResourcePermit permit = lock.acquire(SVS_RESOURCE_AMOUNT, TaskPriority.NORMAL)) {
			System.out.println("[SVS-LocalModel] 已获取资源锁（排队 " + (System.currentTimeMillis() - queuedAt)
					+ "ms） reqid=" + reqid + " localemp=" + api.getHost());
			// 排队结束、正式把请求下发给 localemp 的那一刻才切到“执行中”
			progress.running("已下发 localemp", Long.getLong("svsEtaMs", 60000L));
			ModelGenerationResult result = api.convert(request, frame -> reportStage(progress, frame));
			System.out.println("[SVS-LocalModel] 转换完成：reqid=" + reqid + " 结果="
					+ (result.bodyData == null ? 0 : result.bodyData.length) + "B/" + result.format);
			return new Response(result.bodyData, result.format);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new RuntimeException(ex);
		} catch (Exception ex) {
			throw failure(ex);
		}
	}

	/**
	 * 把 localemp 的流式阶段帧转成本地模型进度。
	 * <p>
	 * localemp 每条 {@code stage} 帧都带从请求开始算的预计总耗时 {@code eta_total_seconds}，
	 * 直接作为进度协议的 {@code eta} 上报即可在中途修正计划耗时：前端按
	 * {@code startedAt + eta} 重新推算进度与剩余时间，服务端也会按最新值显示预计剩余。
	 * 没有 eta 的帧只更新说明文本；下行帧省略 eta 时前端沿用上一次的估计，不会清空。
	 * </p>
	 *
	 * @param progress 进度接收方
	 * @param frame    stage 帧
	 */
	private static void reportStage(ProgressReporter progress, SvsApi.StageFrame frame) {
		if (frame == null) {
			return;
		}
		String detail = describeStage(frame);
		if (frame.etaTotalMs > 0) {
			progress.running(detail, frame.etaTotalMs);
		} else {
			progress.running(detail);
		}
	}

	/** stage 帧的展示文案。 */
	private static String describeStage(SvsApi.StageFrame frame) {
		switch (frame.stage) {
		case "download":
			return frame.downloadPercent > 0
					? "下载音频 " + Math.round(frame.downloadPercent * 100) + "%"
					: "下载音频";
		case "separation":
			return audioDetail("伴奏分离", frame.audioSeconds);
		case "synthesis":
			return audioDetail("人声合成", frame.audioSeconds);
		default:
			return frame.stage;
		}
	}

	/** “阶段（音频 x 秒）”；没有音频时长时只给阶段名。 */
	private static String audioDetail(String stage, double audioSeconds) {
		return audioSeconds > 0 ? stage + "（音频 " + Math.round(audioSeconds) + " 秒）" : stage;
	}

	/**
	 * 把转换失败整理成回传给服务器的错误文本。
	 * <p>
	 * localemp 自己返回的错误文本可以保留（例如“音频链接下载失败”），再补一句最可能的原因；
	 * 其它信息（本地服务名、地址、HTTP/Java 异常原文、堆栈）一律不带出去。原始异常挂在
	 * suppressed 上，仅用于本地日志排查。
	 * </p>
	 *
	 * @param ex 原始失败
	 * @return 用于回传的异常
	 */
	private static RuntimeException failure(Exception ex) {
		String remote = remoteText(ex);
		String hint = "可能是音频链接无法访问，请确认链接可被访问后重试。";
		String message;
		if (remote.isEmpty()) {
			// 没有 localemp 的错误文本：传输失败提示链接，其它失败只给通用说明
			message = looksLikeLinkFailure(ex) ? hint : "转换失败，请稍后重试。";
		} else {
			// localemp 自己的错误文本可以保留，再接上链接提示
			message = endsWithSentence(remote) ? remote + hint : remote + "。" + hint;
		}
		RuntimeException failure = new RuntimeException(message);
		failure.addSuppressed(ex);
		return failure;
	}

	/** 取 localemp 返回的错误文本（不含其它实现细节），没有时返回空串。 */
	private static String remoteText(Throwable ex) {
		Throwable cause = ex;
		while (cause != null) {
			if (cause instanceof SvsApi.RemoteErrorException) {
				String message = cause.getMessage();
				return message == null ? "" : message.trim();
			}
			Throwable next = cause.getCause();
			cause = next == cause ? null : next;
		}
		return "";
	}

	/** 文本是否已经以句末标点结尾。 */
	private static boolean endsWithSentence(String text) {
		return text.endsWith("。") || text.endsWith("！") || text.endsWith("？");
	}

	/** 判断失败是否更可能来自链接不可达或本地服务连接问题。 */
	private static boolean looksLikeLinkFailure(Throwable ex) {
		Throwable cause = ex;
		while (cause != null) {
			// 传输失败会包成 IOException（含 SocketException / UnknownHostException），等回调还会抛 TimeoutException
			if (cause instanceof IOException || cause instanceof TimeoutException) {
				return true;
			}
			Throwable next = cause.getCause();
			cause = next == cause ? null : next;
		}
		return false;
	}
}
