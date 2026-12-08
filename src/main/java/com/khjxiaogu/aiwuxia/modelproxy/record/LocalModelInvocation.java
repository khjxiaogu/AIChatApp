package com.khjxiaogu.aiwuxia.modelproxy.record;

import com.khjxiaogu.aiwuxia.modelproxy.ModelType;

/**
 * 一次本地模型调用记录。
 * <p>
 * 由 {@link com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient} 在请求处理结束时构造，
 * 交给 {@link LocalModelServiceStore} 异步写入 SQLite。对象本身不可变，可以安全地跨线程传递。
 * </p>
 * <p>
 * 状态语义：
 * </p>
 * <ul>
 *   <li>{@link #STATUS_RUNNING}：任务已经下发、正在处理中（开始时就写入，结束时更新为最终状态；
 *       如果进程中途崩溃，这条记录会停留在 running，下次启动时被标记为
 *       {@link #STATUS_INTERRUPTED}）；</li>
 *   <li>{@link #STATUS_OK}：本地模型正常产出了结果（字节已回传或已落盘缓存）；</li>
 *   <li>{@link #STATUS_EXTERNAL}：处理器声明结果由其它通道回传（例如 localemp 的 HTTP 回调），
 *       本连接不再发送响应；</li>
 *   <li>{@link #STATUS_ERROR}：参数解析失败、处理器返回 null 或抛出异常；</li>
 *   <li>{@link #STATUS_REJECTED}：该服务已被管理页禁用，请求被直接拒绝（不会下发到本地软件）；</li>
 *   <li>{@link #STATUS_CANCELLED}：服务器请求取消且执行方确认取消，任务在完成前被中止
 *       （已经产生的消费由取消回执里的返还比例描述）；</li>
 *   <li>{@link #STATUS_INTERRUPTED}：任务开始后进程退出（崩溃、被杀或断电），没有正常收尾；
 *       由下一次启动时的清理逻辑补上结束时间与说明。</li>
 * </ul>
 */
public final class LocalModelInvocation {

    /** 正在处理（开始记录，结束时更新为最终状态）。 */
    public static final String STATUS_RUNNING = "running";
    /** 正常完成。 */
    public static final String STATUS_OK = "ok";
    /** 由外部通道回传结果。 */
    public static final String STATUS_EXTERNAL = "external";
    /** 处理失败。 */
    public static final String STATUS_ERROR = "error";
    /** 服务被管理页禁用，请求被拒绝。 */
    public static final String STATUS_REJECTED = "rejected";
    /** 任务被取消（执行方已确认中止）。 */
    public static final String STATUS_CANCELLED = "cancelled";
    /** 任务开始后进程退出，没有正常收尾。 */
    public static final String STATUS_INTERRUPTED = "interrupted";

    /** 请求 ID。 */
    public final String reqid;
    /** 服务类型（模型类型）；未知类型时为 null。 */
    public final ModelType type;
    /** 客户端标识，用于区分同一服务进程内的多条部署通道。 */
    public final String clientId;
    /** 收到请求的服务器地址。 */
    public final String source;
    /** 处理状态，见 {@link #STATUS_OK} 等常量。 */
    public final String status;
    /** 请求开始处理的时间（毫秒时间戳）。 */
    public final long startedAt;
    /** 处理结束的时间（毫秒时间戳）。 */
    public final long finishedAt;
    /** 处理耗时（毫秒）。 */
    public final long durationMs;
    /** 请求文本长度（字符数）。 */
    public final long requestChars;
    /** 结果大小（字节）。 */
    public final long resultBytes;
    /** 结果格式（例如 png / mp4 / json）；没有结果时为 null。 */
    public final String format;
    /** 失败原因；成功时为 null。 */
    public final String error;

    /**
     * 创建一条调用记录。
     *
     * @param reqid        请求 ID
     * @param type         服务类型
     * @param clientId     客户端标识
     * @param source       来源服务器地址
     * @param status       处理状态
     * @param startedAt    开始时间（毫秒时间戳）
     * @param finishedAt   结束时间（毫秒时间戳）
     * @param requestChars 请求文本长度（字符数）
     * @param resultBytes  结果大小（字节）
     * @param format       结果格式
     * @param error        失败原因
     */
    public LocalModelInvocation(String reqid, ModelType type, String clientId, String source, String status,
            long startedAt, long finishedAt, long requestChars, long resultBytes, String format, String error) {
        this.reqid = reqid == null ? "" : reqid;
        this.type = type;
        this.clientId = clientId == null ? "" : clientId;
        this.source = source == null ? "" : source;
        this.status = status == null ? STATUS_ERROR : status;
        this.startedAt = startedAt;
        this.finishedAt = finishedAt;
        this.durationMs = Math.max(0L, finishedAt - startedAt);
        this.requestChars = Math.max(0L, requestChars);
        this.resultBytes = Math.max(0L, resultBytes);
        this.format = format;
        this.error = error;
    }

    /**
     * 服务名（服务类型的小写名），用于数据库分组与页面展示。
     *
     * @return 服务名；类型未知时返回 {@code unknown}
     */
    public String serviceName() {
        return type == null ? "unknown" : type.name().toLowerCase(java.util.Locale.ROOT);
    }
}
