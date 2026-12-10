/*
 * MIT License
 *
 * Copyright (c) 2026 khjxiaogu
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 * 
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 * 
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package com.khjxiaogu.aiwuxia.modelproxy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.llm.ToolJob;
import com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf;
import com.khjxiaogu.aiwuxia.modelproxy.api.AudioParams;
import com.khjxiaogu.aiwuxia.modelproxy.api.LocalModelApiException;
import com.khjxiaogu.aiwuxia.modelproxy.api.LocalModelCall;
import com.khjxiaogu.aiwuxia.modelproxy.api.LocalModelCodec;
import com.khjxiaogu.aiwuxia.modelproxy.api.SvsOptions;
import com.khjxiaogu.aiwuxia.modelproxy.api.SvsParams;
import com.khjxiaogu.aiwuxia.modelproxy.protocol.FileChunkAssembler;
import com.khjxiaogu.aiwuxia.modelproxy.protocol.LocalModelProtocol;
import com.khjxiaogu.aiwuxia.modelproxy.protocol.LocalModelProtocol.FileChunk;
import com.khjxiaogu.aiwuxia.objectstorage.ObjectRedirects;
import com.khjxiaogu.aiwuxia.objectstorage.ObjectStorageFeeUsage;
import com.khjxiaogu.aiwuxia.utils.ObjectId;
import com.khjxiaogu.aiwuxia.utils.RemoteUrl;
import com.khjxiaogu.aiwuxia.utils.TextCounter;
import com.khjxiaogu.aiwuxia.utils.ToolProgress;
import com.khjxiaogu.aiwuxia.voice.LocalVoiceUsage;
import com.khjxiaogu.webserver.web.lowlayer.WebsocketEvents;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.util.AttributeKey;
/**
 * 本地部署模型服务对象，用于管理与本地模型服务的 WebSocket 连接。
 * 该类实现了 {@link WebsocketEvents} 接口，处理 WebSocket 连接的生命周期事件，
 * 并提供向服务端发送请求并等待响应的能力。支持多种模型类型的调用。
 * 客户端连接时通过 URL 参数 {@code model_type} 声明支持的模型类型（逗号分隔），
 * 调用者指定模型类型后，系统自动选择合适的连接发送请求。
 * 内置类型包括 {@link ModelType#AUDIO}（语音合成）、{@link ModelType#SDXL}（图像生成）、
 * {@link ModelType#SVS}（歌声合成，参数见 {@link SvsOptions}）、{@link ModelType#QWEN}（Qwen 生图）
 * 与 {@link ModelType#H3}（MiniMax H3 视频生成）。
 * 内部维护按模型类型分组的连接池，支持多路复用；每个请求通过唯一的请求 ID 关联，并支持超时等待。
 * <p>
 * 连接还可以通过 URL 参数 {@code uid} 声明归属用户：带 {@code uid} 的连接只服务该用户，
 * 不进入共享连接池；调用时传入用户标识，会优先使用该用户自己的连接，用户没有可用连接时
 * 才回退到共享连接池。这样用户把自己的本地模型接入服务器后，其所有会话都会改用该模型，
 * 连接断开或模型离线时又能自动回退到服务器原有的共享模型。
 * </p>
 * <p>
 * 任务取消走同一套连接：{@link #cancel(String, String)} 向声明了
 * {@link LocalModelProtocol#FLAG_CANCEL} 的连接下发 {@code cancel}，连接器回
 * {@code cancel.result}（是否成功 + 未消费部分的返还比例）。取消成功后等待方以
 * {@link LocalModelCancelledException} 结束，调用方（例如 MCP 计费）按比例退还预扣配额。
 * </p>
 */
public class LocalModelHandshaker implements WebsocketEvents {

    /**
     * 通用模型请求的默认等待上限：5 分钟。
     * <p>
     * 图片、语音这类任务足够；视频生成等长任务需要通过带 {@code timeoutMs} 的重载放大上限。
     * </p>
     */
    public static final long DEFAULT_REQUEST_TIMEOUT_MS = 5 * 60 * 1000L;

    /** 进度协商：收到一次进度上报后默认把任务超时延长到 3 分钟之后。 */
    public static final long DEFAULT_PROGRESS_TIMEOUT_MS = 3 * 60 * 1000L;

    /** 二进制文件分块默认空闲超时：60 秒没有新分块就判定失败。 */
    public static final long DEFAULT_FILE_TIMEOUT_MS = 60 * 1000L;

    /**
     * 等待连接器返回取消回执的上限：15 秒。
     * <p>
     * 取消只是“请求中止”，连接器需要按任务实现判断能否停；超过该时间没有回执就按取消失败处理，
     * 任务继续执行，避免把服务器线程一直占住。
     * </p>
     */
    public static final long CANCEL_TIMEOUT_MS = 15_000L;

    /**
     * 一次取消请求的结果。
     * <p>
     * {@link #isCancelled()} 为 {@code false} 表示任务会继续执行（执行方拒绝、连接不支持取消、
     * 回执超时或任务已结束），此时 {@link #getRefundRatio()} 一定为 0；为 {@code true} 时
     * {@link #getRefundRatio()} 是执行方给出的“未消费部分”比例，调用方按该比例退还预扣配额，
     * 剩余部分视为已经消费。
     * </p>
     */
    public static final class CancelOutcome {
        /** 是否取消成功。 */
        private final boolean cancelled;
        /** 未消费部分的返还比例（0~1）。 */
        private final double refundRatio;
        /** 说明，没有时为空串。 */
        private final String detail;

        private CancelOutcome(boolean cancelled, double refundRatio, String detail) {
            this.cancelled = cancelled;
            this.refundRatio = cancelled && !Double.isNaN(refundRatio)
                    ? Math.max(0d, Math.min(1d, refundRatio)) : 0d;
            this.detail = detail == null ? "" : detail;
        }

        /**
         * 取消成功。
         *
         * @param refundRatio 未消费部分的返还比例（0~1）
         * @param detail      说明，可为 null
         * @return 结果
         */
        public static CancelOutcome cancelled(double refundRatio, String detail) {
            return new CancelOutcome(true, refundRatio, detail);
        }

        /**
         * 取消失败：任务继续执行，不退款。
         *
         * @param detail 失败原因，可为 null
         * @return 结果
         */
        public static CancelOutcome rejected(String detail) {
            return new CancelOutcome(false, 0d, detail);
        }

        /** 是否取消成功。 */
        public boolean isCancelled() {
            return cancelled;
        }

        /** 未消费部分的返还比例（0~1）；取消失败时为 0。 */
        public double getRefundRatio() {
            return refundRatio;
        }

        /** 说明，没有时为空串。 */
        public String getDetail() {
            return detail;
        }

        @Override
        public String toString() {
            return (cancelled ? "cancelled(" + Math.round(refundRatio * 100d) + "%)" : "rejected")
                    + (detail.isEmpty() ? "" : "：" + detail);
        }
    }

    /** 读取进度上报对应的时间延长，可用 {@code -DlocalModelProgressTimeoutMs} 覆盖。 */
    private static long readProgressTimeout() {
        String raw = System.getProperty("localModelProgressTimeoutMs", "").trim();
        if (raw.isEmpty()) {
            return DEFAULT_PROGRESS_TIMEOUT_MS;
        }
        try {
            long value = Long.parseLong(raw);
            return value > 0 ? value : DEFAULT_PROGRESS_TIMEOUT_MS;
        } catch (NumberFormatException ex) {
            return DEFAULT_PROGRESS_TIMEOUT_MS;
        }
    }

    /** 读取文件分块空闲超时，可用 {@code -DlocalModelFileTimeoutMs} 覆盖。 */
    private static long readFileTimeout() {
        String raw = System.getProperty("localModelFileTimeoutMs", "").trim();
        if (raw.isEmpty()) {
            return DEFAULT_FILE_TIMEOUT_MS;
        }
        try {
            long value = Long.parseLong(raw);
            return value >= 5000L ? value : DEFAULT_FILE_TIMEOUT_MS;
        } catch (NumberFormatException ex) {
            return DEFAULT_FILE_TIMEOUT_MS;
        }
    }

    /**
     * 读取请求分块大小，可用 {@code -DlocalModelRequestChunkSize} 覆盖。
     * <p>
     * 请求超过这个大小、且客户端声明了 {@code flags=chunked} 时按分块下发；否则仍然一个文本帧发完。
     * 取值范围 4 KiB ~ 5 MiB。
     * </p>
     */
    private static int readRequestChunkSize() {
        String raw = System.getProperty("localModelRequestChunkSize", "").trim();
        if (raw.isEmpty()) {
            return LocalModelProtocol.DEFAULT_REQUEST_CHUNK_SIZE;
        }
        try {
            int value = Integer.parseInt(raw);
            if (value < 4096) {
                return LocalModelProtocol.DEFAULT_REQUEST_CHUNK_SIZE;
            }
            return Math.min(value, LocalModelProtocol.DEFAULT_FILE_CHUNK_SIZE);
        } catch (NumberFormatException ex) {
            return LocalModelProtocol.DEFAULT_REQUEST_CHUNK_SIZE;
        }
    }

    /** Channel 属性键，用于在连接上存储当前所有活跃请求的 Future */
    private static final AttributeKey<ConcurrentLinkedQueue<CompletableFuture<ModelGenerationResult>>> RESULTS_KEY = AttributeKey.valueOf("localModelResults");

    /** 请求超时调度线程池 */
    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "local-model-handshaker-timer");
        t.setDaemon(true);
        return t;
    });

    /** 连接负载均衡：管理在线连接、待定任务数并选择下发连接。 */
    private final LocalModelChannelBalancer channelBalancer = new LocalModelChannelBalancer();
    /** 每个连接支持的模型类型集合 */
    private final Map<Channel, Set<ModelType>> channelModelTypes = new ConcurrentHashMap<>();
    /** 每个连接归属的用户，共享连接不在该表中 */
    private final Map<Channel, String> channelUsers = new ConcurrentHashMap<>();
    /** 请求 ID 到 Future 的映射，用于在收到响应时完成 Future */
    private final Map<String, CompletableFuture<ModelGenerationResult>> ars = new ConcurrentHashMap<>();
    /**
     * 请求 ID → 下发该请求的连接。
     * <p>
     * 结果必须回到发来请求的那条连接：同一个连接器可以同时接入多个服务器，服务器也可能有
     * 多条连接；只按 reqid 匹配会让其它连接投来的结果完成本连接的任务。这里记录来源，
     * 收到文本响应或二进制分块时校验，不一致就丢弃并记日志。
     * </p>
     */
    private final Map<String, Channel> requestChannels = new ConcurrentHashMap<>();
    /** 连接 → 客户端标识（{@code client_id}）；重连后仍是同一个值，用于接续断线前的任务。 */
    private final Map<Channel, String> channelClients = new ConcurrentHashMap<>();
    /** 连接声明支持的协议能力标记；{@link LocalModelProtocol#FLAG_CHUNKED} 表示可以收发分块大报文。 */
    private final Map<Channel, Set<String>> channelFlags = new ConcurrentHashMap<>();
    /** 请求 ID → 下发该请求的客户端标识；为重连后补发的结果提供来源校验。 */
    private final Map<String, String> requestClients = new ConcurrentHashMap<>();
    /** 每个进行中请求的可延长截止时间；收到进度上报时由 {@link #handleProgress(JsonObject)} 推后。 */
    private final Map<String, AtomicLong> requestDeadlines = new ConcurrentHashMap<>();
    /** 通过 {@link #registerTask(String)} 注册的外部任务截止时间，同样可被进度上报延长。 */
    private final Map<String, AtomicLong> registrationDeadlines = new ConcurrentHashMap<>();
    /** 最近一次上报的任务状态（queued / running），用于诊断与日志。 */
    private final Map<String, String> taskStatus = new ConcurrentHashMap<>();
    /**
     * 真实用户标识 → 发给连接器的随机调用者标识。
     * <p>
     * 连接器只按这个随机标识做“同类任务按调用者公平轮转”，真实 uid 与请求来源不会离开服务器。
     * 同一个用户在服务器进程内保持同一个标识，跨客户端也能正确分组。
     * </p>
     */
    private final Map<String, String> callerTokens = new ConcurrentHashMap<>();
    /**
     * 排队上报缺失计数：reqid → 连续报告“客户端排队队列中没有它”的次数。
     * <p>
     * 连续 {@value #QUEUE_MISS_LIMIT} 次缺失即判定任务失败；任务结束时清除。
     * </p>
     */
    private final Map<String, Integer> queueMisses = new ConcurrentHashMap<>();
    /**
     * 任务在所属服务队列里的序号：reqid → 序号（1 起）。
     * <p>
     * 由连接器定期上报的排队顺序得出，只用于展示本任务排第几；不记录、不下发队列总长度。
     * </p>
     */
    private final Map<String, Integer> queuePositions = new ConcurrentHashMap<>();
    /** 最近一次转给进度接收方的任务进度快照；排队序号变化时据此补发一条更新。 */
    private final Map<String, ToolProgress> lastProgress = new ConcurrentHashMap<>();
    /** 排队上报连续缺失多少次判定任务失败。 */
    private static final int QUEUE_MISS_LIMIT = 2;
    /**
     * 请求 ID → 进度接收方（工具调用状态）。
     * <p>
     * 工具调用把自己的 job 作为 {@code sink} 参数传给 {@code require/send}；连接器上报的
     * queued/running/进度/预计时间会转给它。没有传 sink 的调用（语音合成等非工具路径）
     * 只是不展示进度，不影响任务本身。
     * </p>
     */
    private final Map<String, Consumer<ToolProgress>> progressListeners = new ConcurrentHashMap<>();
    /**
     * 请求 ID → 附加用量接收方。
     * <p>
     * 工具把 job 传给 {@code require/send} 时，{@link com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallContext}
     * 已经把本轮输出的用量出口注入到 job 上；本地模型协议层在结果完成时把结果里附带的用量
     * （例如对象存储费）直接记到它上面，各工具与业务 API 不需要写任何计费代码。
     * </p>
     */
    private final Map<String, Consumer<UsageIntf<?>>> usageListeners = new ConcurrentHashMap<>();
    /** 正在接收的二进制文件分块：reqid → 组装器 + 来源连接。 */
    private final Map<String, PendingFile> pendingFiles = new ConcurrentHashMap<>();
    /**
     * 等待连接器回执的取消请求：reqid → 结果 future。
     * <p>
     * 取消是“一问一答”：服务器发 {@code cancel}，连接器回 {@code cancel.result}。同一任务
     * 同时只保留一个取消请求，重复调用直接复用同一个 future。
     * </p>
     */
    private final Map<String, CompletableFuture<CancelOutcome>> pendingCancels = new ConcurrentHashMap<>();
    /**
     * 每个工具 job 最近一次成功的取消结果：key 是工具传给 {@code send/require} 的进度接收方。
     * <p>
     * 工具通常会把取消异常包进自己的“生成失败”结果里（例如 SDXL 捕获 {@link IOException} 后返回
     * 失败文本），结算时拿不到比例；这里按 job 记一份，MCP 结算时取回（{@link #takeCancelOutcome}）
     * 就能按比例退还预扣配额。弱引用键：工具 job 释放后条目自动消失，不会长期占用内存。
     * </p>
     */
    private final Map<Consumer<ToolProgress>, CancelOutcome> sinkCancelOutcomes = Collections
            .synchronizedMap(new java.util.WeakHashMap<>());
    /**
     * 服务器侧排队（已经进入 {@code require}、但还没取到连接下发）就被取消的请求。
     * <p>
     * 这种任务还没有 reqid↔连接 的登记，无法向连接器下发取消；直接标记取消，由取连接循环看到后
     * 以返还比例 1 结束（此时没有产生任何本地模型消费）。
     * </p>
     */
    private final Set<String> dispatchCancels = ConcurrentHashMap.newKeySet();
    /** 收到一次进度上报后，把任务超时延长到这个时间之后（毫秒）。 */
    private final long progressTimeoutMs = readProgressTimeout();
    /**
     * 接管转发的串行门（按模型类型分组）：同一类型一次只下发一个转发任务。
     * <p>
     * 转发目标是外部合成服务（例如 GPT-SoVITS 的 {@code localemp.py}），它们通常只有单并发、
     * 多请求并发下发会互相堵塞甚至把服务卡死；这里用公平信号量按到达顺序排队，一次只放一个。
     * 排队期间调用方线程阻塞，它自己负责向服务器发心跳，所以不会因此被判超时。
     * </p>
     */
    private final Map<ModelType, Semaphore> forwardGates = new ConcurrentHashMap<>();
    /** 文件分块接收的空闲超时：超过这个时间没有新分块就失败并丢弃已收到的块（毫秒）。 */
    private final long fileTimeoutMs = readFileTimeout();
    /** 请求超过该大小且客户端支持二进制时，按分块下发（字节）。 */
    private final int requestChunkSize = readRequestChunkSize();
    /** 全局在线连接计数 */
    private volatile int totalConnections = 0;

    public LocalModelHandshaker() {
        super();
    }

    /**
     * 从 WebSocket URL 中解析客户端支持的模型类型。
     * URL 参数格式: {@code ?model_type=audio,tts} 或 {@code ?model_type=audio}
     * 未指定时默认为 {@link ModelType#AUDIO}。
     */
    private static Set<ModelType> parseModelTypes(String uri) {
        try {
            QueryStringDecoder decoder = new QueryStringDecoder(uri);
            Map<String, List<String>> params = decoder.parameters();
            List<String> modelTypeValues = params.get("model_type");
            if (modelTypeValues != null && !modelTypeValues.isEmpty()) {
                String value = modelTypeValues.get(0);
                Set<ModelType> types = new HashSet<>();
                for (String t : value.split(",")) {
                    ModelType mt = ModelType.fromString(t.trim());
                    if (mt != null) {
                        types.add(mt);
                    }
                }
                if (!types.isEmpty()) {
                    return types;
                }
            }
        } catch (Exception e) {
            // 解析失败时使用默认类型
        }
        return Collections.singleton(ModelType.AUDIO);
    }

    /**
     * 未绑定用户的占位标识。
     * <p>
     * 用户的接入页在服务器注入真实 uid 之前固定发送 {@code uid=undefined}。它不代表任何真实用户，
     * 因此这类连接按共享连接处理：任何会话没有自己的本地模型时都能回退使用它。
     * 服务器注入真实 uid 后，连接才会进入该用户的专属连接池。
     * </p>
     */
    public static final String UNBOUND_UID = "undefined";

    /**
     * 读取 WebSocket URL 中客户端发送的原始 uid 参数（不做过虑，占位符原样返回）。
     * <p>
     * 参数名兼容 {@code uid} 与 {@code userId} 两种写法；未提供时返回 {@code null}。
     * </p>
     */
    private static String parseRawUid(String uri) {
        try {
            QueryStringDecoder decoder = new QueryStringDecoder(uri);
            Map<String, List<String>> params = decoder.parameters();
            List<String> values = params.get("uid");
            if (values == null || values.isEmpty()) {
                values = params.get("userId");
            }
            if (values != null && !values.isEmpty()) {
                String uid = values.get(0);
                if (uid != null) {
                    uid = uid.trim();
                    if (!uid.isEmpty()) {
                        return uid;
                    }
                }
            }
        } catch (Exception e) {
            // 解析失败时视为没有提供 uid
        }
        return null;
    }

    /**
     * 把原始 uid 归一化为连接归属用户：占位符 {@link #UNBOUND_UID}、{@code null} 或空值
     * 都视为未绑定用户（共享连接），其它值原样返回。
     */
    private static String normalizeUid(String rawUid) {
        if (rawUid == null || rawUid.isEmpty()) {
            return null;
        }
        if (UNBOUND_UID.equalsIgnoreCase(rawUid) || "null".equalsIgnoreCase(rawUid)) {
            return null;
        }
        return rawUid;
    }

    /**
     * 创建一个把连接绑定到指定 uid 的 WebSocket 事件处理器。
     * <p>
     * 服务端注入的 uid 只存在于 {@code AIChatService} 入口拿到的 {@code Request} 上，
     * WebSocket 握手请求里可能仍是占位值。入口从 {@code Request} 取出 uid 后通过本方法传入，
     * 连接就会按入口的 uid 登记，而不是重新解析握手 URL。
     * </p>
     *
     * @param uid 入口取到的 uid，可为 null 或占位值（仍按共享连接处理）
     * @return 绑定该 uid 的 WebSocket 事件处理器
     */
    public WebsocketEvents boundTo(String uid) {
        final String boundUid = uid;
        return new WebsocketEvents() {
            @Override
            public void onOpen(Channel conn, FullHttpRequest handshake) {
                LocalModelHandshaker.this.onOpen(conn, handshake, boundUid);
            }

            @Override
            public void onClose(Channel conn) {
                LocalModelHandshaker.this.onClose(conn);
            }

            @Override
            public void onMessage(Channel conn, String message) {
                LocalModelHandshaker.this.onMessage(conn, message);
            }

            @Override
            public void onMessage(Channel conn, ByteBuf content) {
                // 结果文件的二进制分块必须继续转发：默认实现是空方法，漏掉会让结果被静默丢弃
                LocalModelHandshaker.this.onMessage(conn, content);
            }
        };
    }

    @Override
    public void onOpen(Channel conn, FullHttpRequest handshake) {
        onOpen(conn, handshake, null);
    }

    /**
     * 建立连接。
     *
     * @param conn        连接
     * @param handshake   握手请求
     * @param injectedUid {@code AIChatService} 入口从 {@code Request} 取到的 uid；非空时优先使用，
     *                    为空时回退到解析握手 URL 里的 uid
     */
    public void onOpen(Channel conn, FullHttpRequest handshake, String injectedUid) {
        Set<ModelType> modelTypes = parseModelTypes(handshake.uri());
        String rawUid = injectedUid == null ? null : injectedUid.trim();
        if (rawUid == null || rawUid.isEmpty()) {
            rawUid = parseRawUid(handshake.uri());
        }
        String uid = normalizeUid(rawUid);
        // client_id 是连接器自己生成的稳定标识：重连后仍是同一个值，用于接续断线前的任务
        String clientId = parseClientId(handshake.uri());
        // flags 声明连接支持协议的哪些可选部分（例如 chunked = 支持分块/大报文）：
        // 有该标记时服务器才把过大的请求按分块下发，也才把多媒体文件直接放进报文
        Set<String> flags = parseFlags(handshake.uri());
        // 打印实际接入的 uid 与 client，便于核对接入用户、以及重连后是否认回同一个客户端
        System.err.println("[LocalModel] connected from " + conn.remoteAddress().toString()
                + " uid=" + (rawUid == null ? "(none)" : rawUid)
                + (uid == null ? " (shared)" : " (user-bound)")
                + " client=" + (clientId == null ? "(none)" : clientId)
                + " flags=" + flags
                + " provider: " + Arrays.toString(modelTypes.toArray()));
        channelModelTypes.put(conn, modelTypes);
        if (!flags.isEmpty()) {
            channelFlags.put(conn, flags);
        }
        if (clientId != null) {
            channelClients.put(conn, clientId);
        }
        if (uid != null) {
            channelUsers.put(conn, uid);
        }
        registerTypes(conn, uid, modelTypes);
        totalConnections++;
        // 同一客户端重连：把断线时保留的任务续上，等待连接器补发暂存的结果
        revivePendingTasks(conn, clientId);
    }

    /**
     * 从握手 URL 解析客户端的稳定标识；没有时返回 {@code null}。
     *
     * @param uri 握手地址
     * @return 客户端标识或 null
     */
    private static String parseClientId(String uri) {
        try {
            QueryStringDecoder decoder = new QueryStringDecoder(uri);
            List<String> values = decoder.parameters().get("client_id");
            if (values != null && !values.isEmpty()) {
                String value = values.get(0);
                if (value != null) {
                    value = value.trim();
                    if (!value.isEmpty() && value.length() <= 256) {
                        return value;
                    }
                }
            }
        } catch (Exception e) {
            // 解析失败时视为没有 client_id
        }
        return null;
    }

    /**
     * 解析客户端声明的协议能力标记（握手 URL 的 {@code flags} 参数）。
     * <p>
     * 支持两种写法：一次给多个（{@code flags=chunked,stream}）或重复参数
     * （{@code flags=chunked&flags=stream}）。标记会原样保存（转小写），便于将来扩展新能力；
     * 目前已知的是 {@link LocalModelProtocol#FLAG_CHUNKED}，表示支持分块收发大报文。
     * </p>
     *
     * @param uri 握手地址
     * @return 能力标记集合（不为 null）
     */
    private static Set<String> parseFlags(String uri) {
        Set<String> flags = new LinkedHashSet<>();
        try {
            QueryStringDecoder decoder = new QueryStringDecoder(uri);
            List<String> values = decoder.parameters().get("flags");
            if (values == null) {
                values = decoder.parameters().get("flag");
            }
            if (values != null) {
                for (String value : values) {
                    if (value == null) {
                        continue;
                    }
                    for (String part : value.split(",")) {
                        String flag = part.trim().toLowerCase(java.util.Locale.ROOT);
                        if (!flag.isEmpty() && flag.length() <= 64) {
                            flags.add(flag);
                        }
                    }
                }
            }
        } catch (Exception e) {
            // 解析失败时按“没有声明”处理（退回文本帧，保证兼容）
        }
        return flags;
    }

    /**
     * 同一客户端重连后，为它断线前仍在等待的任务延长超时。
     * <p>
     * 连接器在断线期间把结果放在缓冲区，重连后会立即补发；这里延长截止时间，避免补发前
     * 任务先被判定超时。只有声明了 {@code client_id} 的连接才有这个待遇，浏览器页面等
     * 一次性连接仍然在断开时立即失败。
     * </p>
     *
     * @param conn     新连接
     * @param clientId 客户端标识，可为 null
     */
    private void revivePendingTasks(Channel conn, String clientId) {
        if (clientId == null) {
            return;
        }
        int revived = 0;
        long target = System.currentTimeMillis() + progressTimeoutMs;
        for (Map.Entry<String, String> entry : requestClients.entrySet()) {
            if (clientId.equals(entry.getValue())) {
                extendDeadline(requestDeadlines.get(entry.getKey()), target);
                // 断线重连后排队核对从零开始：断线前累计的“缺失次数”不应带到新连接上，
                // 否则排队中的任务可能在重连后的第一次上报就被判失败。
                queueMisses.remove(entry.getKey());
                revived++;
            }
        }
        if (revived > 0) {
            System.out.println("[LocalModelDeploy] 客户端重连，为 " + revived + " 个等待中的任务延长超时：client="
                    + clientId);
        }
    }

    @Override
    public void onClose(Channel conn) {
        String clientId = channelClients.remove(conn);
        ConcurrentLinkedQueue<CompletableFuture<ModelGenerationResult>> futures = conn.attr(RESULTS_KEY).getAndSet(null);
        if (futures != null) {
            if (!futures.isEmpty()) {
                if (clientId != null) {
                    // 连接器声明了 client_id：它会在重连后补发暂存结果，任务先保留，等超时自然失败
                    System.err.println("[LocalModelDeploy] 连接断开：" + conn.remoteAddress() + " client=" + clientId
                            + "，保留 " + futures.size() + " 个任务等待重连补发");
                } else {
                    System.err.println("[LocalModelDeploy] 连接断开：" + conn.remoteAddress() + "，正在等待的 "
                            + futures.size() + " 个任务将失败");
                    for (CompletableFuture<ModelGenerationResult> f : futures) {
                        f.completeExceptionally(new IOException("connection closed"));
                    }
                }
            }
        }
        String uid = channelUsers.remove(conn);
        channelFlags.remove(conn);
        Set<ModelType> types = channelModelTypes.remove(conn);
        if (types != null && types.contains(ModelType.AUDIO)) {
            System.err.println("[LocalModelDeploy] audio 客户端断开（语音模型会显示离线，直到重新接入）："
                    + conn.remoteAddress() + " uid=" + (uid == null ? "(shared)" : uid));
        }
        unregisterTypes(conn, uid, types);
        channelBalancer.forget(conn);
        // 连接断了：该连接上还没收到回执的取消请求按失败结束，任务本身保留（声明了 client_id
        // 的连接器重连后会补发结果）
        for (Map.Entry<String, CompletableFuture<CancelOutcome>> entry : pendingCancels.entrySet()) {
            if (requestChannels.get(entry.getKey()) == conn
                    && pendingCancels.remove(entry.getKey(), entry.getValue())) {
                entry.getValue().complete(CancelOutcome.rejected("连接已断开，取消未完成"));
            }
        }
        // 连接断了：该连接上未收全的文件分块全部丢弃
        pendingFiles.entrySet().removeIf(entry -> entry.getValue().channel == conn);
        totalConnections--;
    }

    @Override
    public void onMessage(Channel conn, String message) {
        JsonObject jo = LocalModelProtocol.parse(message);
        if (jo == null) {
            return;
        }
        if (LocalModelProtocol.isQueueState(jo)) {
            // 连接器定期上报的排队状态：核对已下发任务是否还在客户端，连续缺失直接判失败
            handleQueueState(conn, jo);
            return;
        }
        if (LocalModelProtocol.isProgress(jo)) {
            // 进度协商报文不结束任务，只延长对应任务的超时
            handleProgress(jo);
            return;
        }
        if (LocalModelProtocol.isAttachmentGet(jo)) {
            // 客户端按需拉取请求附件：按 LMA1 二进制分块回传到同一条连接
            handleAttachmentGet(conn, jo);
            return;
        }
        if (LocalModelProtocol.isCapabilities(jo)) {
            // 运行期能力集合变更报文：更新该连接在各模型类型连接池中的登记
            handleCapabilities(conn, jo);
            return;
        }
        if (LocalModelProtocol.isCancelResult(jo)) {
            // 连接器对取消请求的回执：成功时让等待中的任务带返还比例结束
            handleCancelResult(jo);
            return;
        }
        if (LocalModelProtocol.isCancel(jo)) {
            // 取消只由服务器下发给连接器；连接器发来的取消请求没有意义，忽略
            return;
        }
        String reqid = LocalModelProtocol.reqid(jo);
        if (reqid.isEmpty()) {
            return;
        }
        CompletableFuture<ModelGenerationResult> future = ars.get(reqid);
        if (future != null && !isExpectedSource(reqid, conn)) {
            // 结果来自另一条连接：丢弃，避免把 A 服务器/连接的结果交给 B 的任务
            System.err.println("[LocalModelDeploy] 忽略来自其它连接的文本响应：reqid=" + reqid + " 来源="
                    + conn.remoteAddress() + " 期望=" + describeChannel(requestChannels.get(reqid)));
            return;
        }
        if (future != null) {
            ars.remove(reqid);
            clearProgressState(reqid);
            if (jo.has(LocalModelProtocol.FIELD_ERROR)) {
                // 错误字段既可能是字符串，也可能是 {"code":...,"message":...} 对象（合成服务的统一错误格式）
                String error = errorText(jo.get(LocalModelProtocol.FIELD_ERROR));
                System.err.println("[LocalModelDeploy] 收到错误响应：reqid=" + reqid + " 错误=" + error);
                future.completeExceptionally(new IOException(error));
            } else if (LocalModelProtocol.isUrlResult(jo)) {
                // 只回传“对象存储 url + 文件 48 位 id”：校验后登记重定向，文件本身不进服务器
                completeUrlResult(reqid, jo, future);
            } else {
                System.out.println("[LocalModelDeploy] 收到文本响应：reqid=" + reqid + " 大小=" + message.length() + "B");
                byte[] data = Base64.getDecoder().decode(jo.get(LocalModelProtocol.FIELD_DATA).getAsString());
                String format = jo.has(LocalModelProtocol.FIELD_FORMAT)
                        ? jo.get(LocalModelProtocol.FIELD_FORMAT).getAsString() : "mp3";
                future.complete(new ModelGenerationResult(data, format));
            }
        } else {
            // 任务已超时/已完成，或响应发到了别的连接上；以前这里完全静默，排查时看不出结果已经回来
            System.err.println("[LocalModelDeploy] 收到文本响应但没有等待中的任务（可能已超时或已完成）：reqid="
                    + reqid + " 大小=" + message.length() + "B");
        }
    }

    /**
     * 处理客户端的附件拉取请求：把附件按 {@code LMA1} 分块回传到请求来源连接。
     * <p>
     * 只允许拉取“下发给这条连接的那次调用”登记过的附件：附件按 reqid 作用域登记，
     * 请求结束即释放，因此客户端拿不到别的用户或别的调用的附件。
     * </p>
     *
     * @param conn 请求来源连接
     * @param jo   拉取报文
     */
    private void handleAttachmentGet(Channel conn, JsonObject jo) {
        String reqid = LocalModelProtocol.reqid(jo);
        String id = LocalModelProtocol.attachmentId(jo);
        if (reqid.isEmpty() || id.isEmpty()) {
            return;
        }
        if (!isExpectedSource(reqid, conn)) {
            System.err.println("[LocalModelDeploy] 拒绝跨连接的附件拉取：reqid=" + reqid + " id=" + id
                    + " 来源=" + describeChannel(conn));
            conn.writeAndFlush(new TextWebSocketFrame(LocalModelProtocol
                    .attachmentError(reqid, id, LocalModelProtocol.attachmentErrorMessage("附件不可在当前连接拉取"))
                    .toString()));
            return;
        }
        byte[] data = LocalModelAttachments.shared().read(reqid, id);
        if (data == null || data.length == 0) {
            conn.writeAndFlush(new TextWebSocketFrame(LocalModelProtocol
                    .attachmentError(reqid, id, LocalModelProtocol.attachmentErrorMessage("附件不存在或已过期"))
                    .toString()));
            return;
        }
        int total = LocalModelProtocol.fileChunkCount(data.length, LocalModelProtocol.DEFAULT_FILE_CHUNK_SIZE);
        System.out.println("[LocalModelDeploy] 回传附件：reqid=" + reqid + " id=" + id + " 大小=" + data.length
                + "B 分块=" + total);
        for (int index = 1; index <= total; index++) {
            int offset = (index - 1) * LocalModelProtocol.DEFAULT_FILE_CHUNK_SIZE;
            int length = Math.min(LocalModelProtocol.DEFAULT_FILE_CHUNK_SIZE, data.length - offset);
            byte[] frame = LocalModelProtocol.encodeAttachmentChunk(reqid, id, data, offset, length, index, total);
            conn.writeAndFlush(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(frame)));
        }
    }

    /**
     * 响应是否来自下发请求的接收端。
     * <p>
     * 先按连接精确匹配；连接断开重连后 Channel 会变，此时只要新连接声明的 {@code client_id}
     * 与请求下发给的客户端一致，也认为来源正确（这正对应连接器缓冲后补发的结果）。
     * 没有登记来源的任务（HTTP 回调、{@link #registerTask(String)}）只按 reqid 匹配。
     * </p>
     */
    private boolean isExpectedSource(String reqid, Channel conn) {
        Channel expected = requestChannels.get(reqid);
        if (expected == conn) {
            return true;
        }
        String expectedClient = requestClients.get(reqid);
        if (expectedClient != null) {
            return expectedClient.equals(channelClients.get(conn));
        }
        return expected == null;
    }

    /**
     * 按客户端标识找一条当前打开的连接。
     * <p>
     * 连接器重连后 Channel 会变，但 {@code client_id} 不变；取消报文必须发到新连接上才能被处理。
     * </p>
     *
     * @param clientId 客户端标识，可为 null
     * @return 打开的连接；找不到时返回 null
     */
    private Channel findChannelByClient(String clientId) {
        if (clientId == null || clientId.isEmpty()) {
            return null;
        }
        for (Map.Entry<Channel, String> entry : channelClients.entrySet()) {
            Channel candidate = entry.getKey();
            if (clientId.equals(entry.getValue()) && candidate.isOpen() && candidate.isActive()) {
                return candidate;
            }
        }
        return null;
    }

    /** 日志用的连接描述。 */
    private static String describeChannel(Channel conn) {
        if (conn == null) {
            return "(unknown)";
        }
        try {
            return conn.remoteAddress() == null ? String.valueOf(conn.id()) : conn.remoteAddress().toString();
        } catch (Throwable t) {
            return String.valueOf(conn.id());
        }
    }

    /**
     * 处理二进制报文：只用于结果文件的分块传输。
     * <p>
     * 帧格式见 {@link LocalModelProtocol}（{@code [magic][reqidLen][reqid][formatLen][format]
     * [current][total][content]}）。收齐全部分块后才完成任务；任一块非法/超时则整个任务失败，
     * 已收到的分块被丢弃。
     * </p>
     *
     * @param conn    连接
     * @param content 二进制内容
     */
    @Override
    public void onMessage(Channel conn, ByteBuf content) {
        if (content == null) {
            return;
        }
        byte[] frame = new byte[content.readableBytes()];
        content.getBytes(content.readerIndex(), frame);
        FileChunk chunk = LocalModelProtocol.parseFileChunk(frame);
        if (chunk == null) {
            System.err.println("[LocalModelDeploy] 丢弃非法二进制报文（" + frame.length + " 字节）");
            return;
        }
        handleFileChunk(conn, chunk);
    }

    /**
     * 接收一个文件分块。
     *
     * @param conn  来源连接
     * @param chunk 分块
     */
    private void handleFileChunk(Channel conn, FileChunk chunk) {
        String reqid = chunk.reqid;
        if (!ars.containsKey(reqid)) {
            // 请求已经完成或超时：迟到的分块直接丢弃
            System.err.println("[LocalModelDeploy] 收到分块但没有等待中的任务（可能已超时或已完成）：reqid="
                    + reqid + " " + chunk.current + "/" + chunk.total + " " + chunk.content.length + "B");
            return;
        }
        if (!isExpectedSource(reqid, conn)) {
            // 分块来自另一条连接：丢弃，避免跨服务器/跨连接投递结果
            System.err.println("[LocalModelDeploy] 忽略来自其它连接的结果分块：reqid=" + reqid + " 来源="
                    + describeChannel(conn) + " 期望=" + describeChannel(requestChannels.get(reqid))
                    + " " + chunk.current + "/" + chunk.total + " " + chunk.content.length + "B");
            return;
        }
        PendingFile pending = pendingFiles.get(reqid);
        if (pending == null) {
            try {
                long deadline = System.currentTimeMillis() + fileTimeoutMs;
                FileChunkAssembler assembler = FileChunkAssembler.start(chunk, deadline);
                pending = new PendingFile(assembler, conn);
                pendingFiles.put(reqid, pending);
                scheduleFileTimeout(reqid, pending);
                System.out.println("[LocalModelDeploy] 开始接收结果：reqid=" + reqid + " format=" + chunk.format
                        + " 分块=" + chunk.total + " 首块=" + chunk.content.length + "B");
            } catch (IllegalArgumentException ex) {
                failFileTransfer(reqid, "文件分块非法：" + ex.getMessage());
                return;
            }
        } else {
            try {
                pending.assembler.accept(chunk);
                pending.assembler.touch(System.currentTimeMillis() + fileTimeoutMs);
            } catch (IllegalArgumentException ex) {
                failFileTransfer(reqid, "文件分块不匹配：" + ex.getMessage());
                return;
            }
        }
        // 收到分块说明任务仍在推进，延长整个请求的截止时间
        extendRequestDeadline(reqid);
        if (pending.assembler.isComplete()) {
            pendingFiles.remove(reqid);
            try {
                byte[] data = pending.assembler.assemble();
                completeFileTransfer(reqid, data, pending.assembler.format());
            } catch (IllegalStateException ex) {
                failFileTransfer(reqid, "文件拼接失败：" + ex.getMessage());
            }
        }
    }

    /** 收齐全部分块后完成任务。 */
    private void completeFileTransfer(String reqid, byte[] data, String format) {
        CompletableFuture<ModelGenerationResult> future = ars.remove(reqid);
        clearProgressState(reqid);
        if (future != null) {
            System.out.println("[LocalModelDeploy] 结果接收完成：reqid=" + reqid + " format=" + format + " 大小="
                    + (data == null ? 0 : data.length) + "B");
            future.complete(new ModelGenerationResult(data, format));
        } else {
            System.err.println("[LocalModelDeploy] 结果接收完成但没有等待中的任务（可能已超时）：reqid=" + reqid
                    + " 大小=" + (data == null ? 0 : data.length) + "B");
        }
    }

    /** 分块接收失败：完成任务异常并丢弃已收到的分块。 */
    private void failFileTransfer(String reqid, String reason) {
        PendingFile pending = pendingFiles.remove(reqid);
        CompletableFuture<ModelGenerationResult> future = ars.remove(reqid);
        clearProgressState(reqid);
        if (pending != null) {
            System.err.println("[LocalModelDeploy] 文件接收失败：" + reason + "（已收到 "
                    + pending.assembler.received() + "/" + pending.assembler.total() + " 块）");
        }
        if (future != null) {
            future.completeExceptionally(new IOException(reason));
        }
    }

    /** 安排一次分块接收超时检查；每收到新分块都会推后截止时间并重新排期。 */
    private void scheduleFileTimeout(String reqid, PendingFile pending) {
        long delay = Math.max(1000L, pending.assembler.deadline() - System.currentTimeMillis());
        TIMER.schedule(() -> {
            if (pendingFiles.get(reqid) != pending) {
                return;
            }
            long remaining = pending.assembler.deadline() - System.currentTimeMillis();
            if (remaining > 0) {
                scheduleFileTimeout(reqid, pending);
                return;
            }
            failFileTransfer(reqid, "文件分块接收超时（已收到 " + pending.assembler.received() + "/"
                    + pending.assembler.total() + " 块），丢弃已接收分块");
        }, delay, TimeUnit.MILLISECONDS);
    }

    /** 收到分块/进度时延长请求截止时间。 */
    private void extendRequestDeadline(String reqid) {
        long target = System.currentTimeMillis() + progressTimeoutMs;
        extendDeadline(requestDeadlines.get(reqid), target);
        extendDeadline(registrationDeadlines.get(reqid), target);
    }

    /** 正在接收的文件分块。 */
    private static final class PendingFile {
        final FileChunkAssembler assembler;
        final Channel channel;

        PendingFile(FileChunkAssembler assembler, Channel channel) {
            this.assembler = assembler;
            this.channel = channel;
        }
    }

    /**
     * 处理能力集合变更报文。
     * <p>
     * 报文形如 {@code {"type":"capabilities","model_types":["qwen","h3"]}}。服务端先把该连接
     * 从旧的类型连接池里摘除（正在执行的任务不受影响），再按新集合登记，最后回一条同样的报文作为确认。
     * </p>
     *
     * @param conn    连接
     * @param message 能力集合报文
     */
    private void handleCapabilities(Channel conn, JsonObject message) {
        Set<ModelType> requested = new LinkedHashSet<>();
        for (String name : LocalModelProtocol.modelTypes(message)) {
            ModelType type = ModelType.fromString(name);
            if (type != null) {
                requested.add(type);
            }
        }
        Set<ModelType> old = channelModelTypes.get(conn);
        if (old == null) {
            // 未知连接（例如握手尚未完成）：直接按新集合登记
            old = Collections.emptySet();
        }
        String uid = channelUsers.get(conn);
        if (old.contains(ModelType.AUDIO) && !requested.contains(ModelType.AUDIO)) {
            System.err.println("[LocalModelDeploy] 连接主动撤销 audio 能力（语音模型会显示离线，直到重新声明）："
                    + conn.remoteAddress() + " uid=" + (uid == null ? "(shared)" : uid));
        }
        unregisterTypes(conn, uid, old);
        channelModelTypes.put(conn, requested);
        registerTypes(conn, uid, requested);
        // 能力集合报文可以只更新模型类型；带了 flags 才更新协议能力标记
        Set<String> flags;
        if (message.has(LocalModelProtocol.FIELD_FLAGS)) {
            flags = new LinkedHashSet<>();
            for (String flag : LocalModelProtocol.flags(message)) {
                flags.add(flag.toLowerCase(java.util.Locale.ROOT));
            }
            if (flags.isEmpty()) {
                channelFlags.remove(conn);
            } else {
                channelFlags.put(conn, flags);
            }
        } else {
            Set<String> current = channelFlags.get(conn);
            flags = current == null ? Collections.<String>emptySet() : current;
        }
        List<String> names = new ArrayList<>(requested.size());
        for (ModelType type : requested) {
            names.add(type.name().toLowerCase());
        }
        System.out.println("[LocalModelDeploy] 能力集合变更：" + names + " flags=" + flags
                + " uid=" + (uid == null ? "(shared)" : uid));
        conn.writeAndFlush(new TextWebSocketFrame(LocalModelProtocol.capabilities(names, flags).toString()));
    }

    // ==================== 任务取消 ====================

    /**
     * 请求取消一个正在执行的任务（使用默认原因）。
     *
     * @param reqid 请求 ID
     * @return 取消结果
     */
    public CompletableFuture<CancelOutcome> cancel(String reqid) {
        return cancel(reqid, "服务端请求取消任务");
    }

    /**
     * 请求取消一个正在执行的任务。
     * <p>
     * 流程：确认任务仍在等待 → 找到下发该任务的连接 → 该连接声明了
     * {@link LocalModelProtocol#FLAG_CANCEL} 时下发 {@code cancel} 报文 → 等连接器回
     * {@code cancel.result}（最多 {@link #CANCEL_TIMEOUT_MS}）。
     * </p>
     * <p>
     * 取消成功后立即让等待该任务的调用方以 {@link LocalModelCancelledException} 结束（携带返还比例），
     * 不会再等任务本身的结果。失败时任务照常继续，调用方不受影响。
     * </p>
     *
     * @param reqid  请求 ID
     * @param reason 取消原因，可为 null
     * @return 取消结果 future；永远以正常值完成，不会异常完成
     */
    public CompletableFuture<CancelOutcome> cancel(String reqid, String reason) {
        final String id = reqid == null ? "" : reqid.trim();
        if (id.isEmpty()) {
            return CompletableFuture.completedFuture(CancelOutcome.rejected("缺少请求 ID"));
        }
        if (!ars.containsKey(id)) {
            // 还没下发（在服务器侧排队等连接）：没有产生任何本地模型消费，直接标记取消并全额返还
            if (progressListeners.containsKey(id)) {
                dispatchCancels.add(id);
                // 兜底清理：请求线程若刚好在登记与检查之间结束，标记不会有人消费
                TIMER.schedule(() -> dispatchCancels.remove(id), CANCEL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                System.out.println("[LocalModelDeploy] 任务仍在排队，直接取消并全额返还：reqid=" + id);
                return CompletableFuture
                        .completedFuture(CancelOutcome.cancelled(1d, "排队中取消，未开始调用本地模型"));
            }
            return CompletableFuture.completedFuture(CancelOutcome.rejected("任务不存在或已经结束"));
        }
        Channel ch = requestChannels.get(id);
        if (ch == null) {
            // HTTP 回调、registerTask 这类外部任务没有连接，无法下发取消
            return CompletableFuture.completedFuture(CancelOutcome.rejected("任务不是在连接器上执行的，无法取消"));
        }
        if (!ch.isOpen() || !ch.isActive()) {
            // 断线重连后 Channel 会变：按 client_id 找到同一客户端的新连接，任务仍在那边执行
            Channel revived = findChannelByClient(requestClients.get(id));
            if (revived == null) {
                return CompletableFuture.completedFuture(CancelOutcome.rejected("连接已断开，无法下发取消"));
            }
            ch = revived;
        }
        if (!hasFlag(ch, LocalModelProtocol.FLAG_CANCEL)) {
            return CompletableFuture.completedFuture(CancelOutcome.rejected("客户端未声明取消能力"));
        }
        CompletableFuture<CancelOutcome> existing = pendingCancels.get(id);
        if (existing != null) {
            // 同一个任务已经在等回执：复用同一个结果，避免重复报文
            return existing;
        }        CompletableFuture<CancelOutcome> future = new CompletableFuture<>();
        if (pendingCancels.putIfAbsent(id, future) != null) {
            CompletableFuture<CancelOutcome> running = pendingCancels.get(id);
            return running == null ? future : running;
        }
        System.out.println("[LocalModelDeploy] 请求取消任务：reqid=" + id + " 来源=" + describeChannel(ch)
                + (reason == null || reason.trim().isEmpty() ? "" : "（" + reason.trim() + "）"));
        try {
            ch.writeAndFlush(new TextWebSocketFrame(LocalModelProtocol.cancel(id, reason).toString()));
        } catch (Throwable t) {
            pendingCancels.remove(id, future);
            future.complete(CancelOutcome.rejected("取消报文发送失败：" + t));
            return future;
        }
        TIMER.schedule(() -> {
            if (pendingCancels.remove(id, future)) {
                System.err.println("[LocalModelDeploy] 取消回执超时，任务继续执行：reqid=" + id);
                future.complete(CancelOutcome.rejected("等待取消回执超时"));
            }
        }, CANCEL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        return future;
    }

    /**
     * 按工具调用的进度接收方取消它发起的本地模型任务。
     * <p>
     * 工具把自己的 {@link com.khjxiaogu.aiwuxia.llm.ToolJob} 作为 sink 传给
     * {@code LocalModel.send/require}，服务器据此把该 sink 与 reqid 绑定；取消时按 sink 找到
     * 正在执行的全部本地模型任务。一个工具调用可能先后发起多次本地模型请求，这里逐个取消：
     * 只要有一个成功即视为取消成功，返还比例取成功项中的<b>最小值</b>（保守退还，避免多退）。
     * </p>
     *
     * @param sink   进度接收方（工具 job），可为 null
     * @param reason 取消原因，可为 null
     * @return 取消结果 future；永远以正常值完成
     */
    public CompletableFuture<CancelOutcome> cancelBySink(Consumer<ToolProgress> sink, String reason) {
        if (sink == null) {
            return CompletableFuture.completedFuture(CancelOutcome.rejected("任务没有绑定进度接收方，无法定位本地模型任务"));
        }
        List<CompletableFuture<CancelOutcome>> futures = new ArrayList<>();
        for (Map.Entry<String, Consumer<ToolProgress>> entry : progressListeners.entrySet()) {
            if (entry.getValue() != sink) {
                continue;
            }
            // 可能仍在服务器侧排队（还没下发）：cancel() 会按“排队中取消、全额返还”处理
            futures.add(cancel(entry.getKey(), reason));
        }
        if (futures.isEmpty()) {
            return CompletableFuture.completedFuture(CancelOutcome.rejected("没有正在执行的本地模型任务"));
        }
        CompletableFuture<?>[] array = futures.toArray(new CompletableFuture<?>[0]);
        return CompletableFuture.allOf(array).thenApply(ignored -> {
            boolean any = false;
            double ratio = 1d;
            StringBuilder detail = new StringBuilder();
            for (CompletableFuture<CancelOutcome> future : futures) {
                CancelOutcome outcome = future.getNow(null);
                if (outcome == null) {
                    continue;
                }
                if (outcome.isCancelled()) {
                    any = true;
                    ratio = Math.min(ratio, outcome.getRefundRatio());
                }
                if (!outcome.getDetail().isEmpty()) {
                    if (detail.length() > 0) {
                        detail.append("；");
                    }
                    detail.append(outcome.getDetail());
                }
            }
            if (!any) {
                return CancelOutcome.rejected(detail.length() == 0 ? "任务不支持取消" : detail.toString());
            }
            CancelOutcome outcome = CancelOutcome.cancelled(ratio, detail.toString());
            // 工具可能把取消异常吞成“生成失败”结果，这里留一份给结算方按比例退款
            sinkCancelOutcomes.put(sink, outcome);
            return outcome;
        });
    }

    /**
     * 取走某个工具 job 最近一次成功的取消结果（取走后清除，避免重复退款）。
     *
     * @param sink 工具传给 {@code send/require} 的进度接收方
     * @return 取消结果；没有成功取消过时返回 null
     */
    public CancelOutcome takeCancelOutcome(Consumer<ToolProgress> sink) {
        if (sink == null) {
            return null;
        }
        return sinkCancelOutcomes.remove(sink);
    }

    /**
     * 处理连接器的取消回执。
     * <p>
     * 成功时做两件事：把取消结果交给等待中的调用方；让等待该任务的调用方立即以
     * {@link LocalModelCancelledException} 结束（携带返还比例）。失败时只记录日志，
     * 任务与等待方都不受影响。
     * </p>
     *
     * @param message 取消回执
     */
    private void handleCancelResult(JsonObject message) {
        String reqid = LocalModelProtocol.reqid(message);
        if (reqid.isEmpty()) {
            return;
        }
        boolean success = LocalModelProtocol.cancelSuccess(message);
        double refund = LocalModelProtocol.cancelRefund(message);
        String detail = LocalModelProtocol.cancelReason(message);
        CompletableFuture<CancelOutcome> pending = pendingCancels.remove(reqid);
        if (!success) {
            System.out.println("[LocalModelDeploy] 任务未取消（执行方拒绝或无法取消）：reqid=" + reqid
                    + (detail.isEmpty() ? "" : "（" + detail + "）"));
            if (pending != null) {
                pending.complete(CancelOutcome.rejected(detail));
            }
            return;
        }
        System.out.println("[LocalModelDeploy] 任务已取消：reqid=" + reqid + " 返还比例="
                + Math.round(refund * 100d) + "%" + (detail.isEmpty() ? "" : "（" + detail + "）"));
        if (pending != null) {
            pending.complete(CancelOutcome.cancelled(refund, detail));
        }
        CompletableFuture<ModelGenerationResult> future = ars.remove(reqid);
        if (future != null) {
            // 等待方以取消异常结束，携带执行方给出的未消费比例（调用方据此退还预扣配额）
            future.completeExceptionally(new LocalModelCancelledException(reqid, true, refund, detail));
        } else if (pending == null) {
            // 有等待中的取消请求（pending != null）时说明是服务端主动取消、任务由本端先判定结束，
            // 连接器晚到的回执属于正常情况，不必报错。
            System.err.println("[LocalModelDeploy] 收到取消回执但没有等待中的任务（可能已超时或已完成）：reqid=" + reqid);
        }
        pendingFiles.remove(reqid);
        clearProgressState(reqid);
    }

    /** 把连接登记到各模型类型的连接池。 */
    private void registerTypes(Channel conn, String uid, Set<ModelType> types) {
        channelBalancer.add(conn, uid, types);
    }

    /** 把连接从各模型类型的连接池里摘除。 */
    private void unregisterTypes(Channel conn, String uid, Set<ModelType> types) {
        channelBalancer.remove(conn, uid, types);
    }

    /** 是否是进度上报报文（{@code {"type":"progress","reqid":...}}）。 */
    private static boolean isProgress(JsonObject message) {
        if (message == null || !message.has("type") || message.get("type").isJsonNull()) {
            return false;
        }
        return "progress".equalsIgnoreCase(message.get("type").getAsString());
    }

    /**
     * 处理本地模型连接器的进度上报。
     * <p>
     * 报文形如 {@code {"type":"progress","reqid":"...","status":"queued|running",
     * "progress":0.35,"message":"..."}}。服务端只做两件事：
     * </p>
     * <ol>
     *   <li>记录任务状态，便于诊断；</li>
     *   <li>把该任务的超时推后到 {@code now + progressTimeoutMs}（只会延后，不会提前）。</li>
     * </ol>
     *
     * @param message 进度报文
     */
    private void handleProgress(JsonObject message) {
        if (!message.has("reqid") || message.get("reqid").isJsonNull()) {
            return;
        }
        String reqid = message.get("reqid").getAsString();
        if (reqid == null || reqid.isEmpty()) {
            return;
        }
        long deadline = System.currentTimeMillis() + progressTimeoutMs;
        extendDeadline(requestDeadlines.get(reqid), deadline);
        extendDeadline(registrationDeadlines.get(reqid), deadline);
        String status = message.has("status") && !message.get("status").isJsonNull()
                ? message.get("status").getAsString().trim() : LocalModelProtocol.STATUS_RUNNING;
        if (status.isEmpty()) {
            status = LocalModelProtocol.STATUS_RUNNING;
        }
        String detail = message.has("message") && !message.get("message").isJsonNull()
                ? message.get("message").getAsString().trim() : "";
        Double progress = null;
        if (message.has("progress") && !message.get("progress").isJsonNull()) {
            try {
                progress = Double.valueOf(Math.max(0d, Math.min(1d, message.get("progress").getAsDouble())));
            } catch (RuntimeException ignored) {
                // progress 不是数字时忽略进度，不影响状态与超时
            }
        }
        Long etaMs = null;
        if (message.has("eta") && !message.get("eta").isJsonNull()) {
            try {
                long eta = message.get("eta").getAsLong();
                if (eta > 0) {
                    etaMs = Long.valueOf(eta);
                }
            } catch (RuntimeException ignored) {
                // eta 不是数字时忽略估计时间，不影响状态与超时
            }
        }
        Long queueEtaMs = null;
        if (message.has(LocalModelProtocol.FIELD_QUEUE_ETA)
                && !message.get(LocalModelProtocol.FIELD_QUEUE_ETA).isJsonNull()) {
            try {
                long queueEta = message.get(LocalModelProtocol.FIELD_QUEUE_ETA).getAsLong();
                if (queueEta > 0) {
                    queueEtaMs = Long.valueOf(queueEta);
                }
            } catch (RuntimeException ignored) {
                // queue_eta 不是数字时忽略，不影响状态与超时
            }
        }
        String logDetail = detail;
        if (progress != null) {
            logDetail = (logDetail + " " + Math.round(progress.doubleValue() * 100) + "%").trim();
        }
        if (etaMs != null) {
            logDetail = (logDetail + " 预计 " + Math.round(etaMs.longValue() / 1000d) + "s").trim();
        }
        if (queueEtaMs != null) {
            logDetail = (logDetail + " 排队预计 " + Math.round(queueEtaMs.longValue() / 1000d) + "s").trim();
        }
        String previous = taskStatus.put(reqid, status);
        if (!status.equals(previous)) {
            System.out.println("[LocalModelDeploy] 任务进度：" + reqid + " → " + status
                    + (logDetail.isEmpty() ? "" : "（" + logDetail + "）"));
        }
        // 排队中才带序号；开始执行后序号不再有意义
        Integer queuePosition = LocalModelProtocol.STATUS_QUEUED.equals(status) ? queuePositions.get(reqid) : null;
        if (!LocalModelProtocol.STATUS_QUEUED.equals(status)) {
            queuePositions.remove(reqid);
        }
        ToolProgress event = new ToolProgress(status, progress, etaMs, queueEtaMs, detail, queuePosition);
        lastProgress.put(reqid, event);
        // 转给正在执行该请求的工具调用；没有绑定（语音合成等非工具路径）时忽略
        Consumer<ToolProgress> listener = progressListeners.get(reqid);
        if (listener != null) {
            try {
                listener.accept(event);
            } catch (Throwable t) {
                // 展示失败不能影响任务
                t.printStackTrace();
            }
        }
    }

    /** 把截止时间向后推，只增不减；{@code deadline} 为 null 时忽略。 */
    private static void extendDeadline(AtomicLong deadline, long target) {
        if (deadline == null) {
            return;
        }
        deadline.accumulateAndGet(target, Math::max);
    }

    /**
     * 处理连接器的排队状态上报，核对已下发的任务是否还在这台客户端上。
     * <p>
     * 只核对“仍处于排队中”（最近一次进度上报为 {@code queued}）且确实下发给本客户端连接的任务：
     * 任务在本次上报的排队列表与执行中列表里都找不到时计数加一，连续
     * {@value #QUEUE_MISS_LIMIT} 次缺失即判定任务失败并结束等待，不必等到超时；再次出现则清零。
     * </p>
     *
     * @param conn    上报排队状态的连接
     * @param message 排队状态报文
     */
    private void handleQueueState(Channel conn, JsonObject message) {
        Set<String> present = LocalModelProtocol.pendingRequestIds(message);
        // 整个节点一条队列：按上报顺序编号（1 起），只用于展示本任务排第几，不记录队列总长度
        Map<String, Integer> reportedPositions = new HashMap<>();
        List<String> queued = LocalModelProtocol.queuedRequests(message);
        for (int i = 0; i < queued.size(); i++) {
            reportedPositions.put(queued.get(i), Integer.valueOf(i + 1));
        }
        for (Map.Entry<String, CompletableFuture<ModelGenerationResult>> entry : ars.entrySet()) {
            String reqid = entry.getKey();
            if (!LocalModelProtocol.STATUS_QUEUED.equals(taskStatus.get(reqid))) {
                // 只有排队中的任务参与核对：执行中/已结束的任务不在排队列表里是正常的
                continue;
            }
            if (requestChannels.get(reqid) == null || !isExpectedSource(reqid, conn)) {
                // 不是下发给本连接（或同一客户端）的任务，不参与核对
                continue;
            }
            if (present.contains(reqid)) {
                queueMisses.remove(reqid);
                // 客户端明确表示任务还在：一并续期，避免断线重连后进度心跳中断导致排队任务被误判超时
                long deadline = System.currentTimeMillis() + progressTimeoutMs;
                extendDeadline(requestDeadlines.get(reqid), deadline);
                extendDeadline(registrationDeadlines.get(reqid), deadline);
                Integer position = reportedPositions.get(reqid);
                if (position != null) {
                    applyQueuePosition(reqid, position.intValue());
                }
                continue;
            }
            // 队列里已经没有它：先清掉可能过期的序号，连续缺失时下面会判失败
            queuePositions.remove(reqid);
            int misses = queueMisses.merge(reqid, 1, Integer::sum);
            if (misses < QUEUE_MISS_LIMIT) {
                System.out.println("[LocalModelDeploy] 排队上报中缺少该任务（第 " + misses + " 次）：reqid=" + reqid
                        + " 来源=" + describeChannel(conn));
                continue;
            }
            CompletableFuture<ModelGenerationResult> future = entry.getValue();
            if (!ars.remove(reqid, future)) {
                continue;
            }
            String clientId = requestClients.get(reqid);
            System.err.println("[LocalModelDeploy] 任务连续 " + QUEUE_MISS_LIMIT
                    + " 次不在客户端的排队上报中，判定失败：reqid=" + reqid + " 来源=" + describeChannel(conn));
            clearProgressState(reqid);
            // 尽力让连接器丢弃可能残留的排队任务（不等待回执）
            cancelMissingTask(conn, clientId, reqid);
            future.completeExceptionally(new IOException(
                    "本地模型连接器连续 " + QUEUE_MISS_LIMIT + " 次上报的排队队列中没有该任务，已判定为失败"));
        }
    }

    /**
     * 记录任务在服务队列中的序号，并在序号变化时补发一条进度更新。
     * <p>
     * 只记录、只下发“本任务排第几”，队列总长度不进入进度对象，也不会展示给前端或 MCP。
     * </p>
     *
     * @param reqid    请求 ID
     * @param position 序号（1 起）
     */
    private void applyQueuePosition(String reqid, int position) {
        Integer previous = queuePositions.put(reqid, Integer.valueOf(position));
        if (previous != null && previous.intValue() == position) {
            return;
        }
        ToolProgress last = lastProgress.get(reqid);
        if (last == null || !ToolProgress.STATUS_QUEUED.equals(last.getStatus())) {
            // 还没收到过排队上报：等客户端下一次 progress 时自然带上序号
            return;
        }
        ToolProgress updated = new ToolProgress(last.getStatus(), last.getProgress(), last.getEtaMs(),
                last.getQueueEtaMs(), last.getMessage(), Integer.valueOf(position));
        lastProgress.put(reqid, updated);
        Consumer<ToolProgress> listener = progressListeners.get(reqid);
        if (listener == null) {
            return;
        }
        try {
            listener.accept(updated);
        } catch (Throwable t) {
            // 展示失败不能影响任务
            t.printStackTrace();
        }
    }

    /** 排队核对判定任务丢失后，尽力向连接器下发一次取消，避免它之后仍然执行这个任务。 */
    private void cancelMissingTask(Channel conn, String clientId, String reqid) {
        Channel target = conn;
        if (target == null || !target.isOpen() || !target.isActive()) {
            target = findChannelByClient(clientId);
        }
        if (target == null || !target.isOpen() || !target.isActive()
                || !hasFlag(target, LocalModelProtocol.FLAG_CANCEL)) {
            return;
        }
        CompletableFuture<CancelOutcome> pending = new CompletableFuture<>();
        if (pendingCancels.putIfAbsent(reqid, pending) != null) {
            return;
        }
        try {
            target.writeAndFlush(new TextWebSocketFrame(
                    LocalModelProtocol.cancel(reqid, "排队上报连续缺失，服务端判定任务失败").toString()));
        } catch (Throwable t) {
            pendingCancels.remove(reqid, pending);
            return;
        }
        TIMER.schedule(() -> pendingCancels.remove(reqid, pending), CANCEL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    /**
     * 把结果里附带的用量统一记给调用方。
     * <p>
     * 目前只有“客户端自行上传对象存储、按 url/id 返回”的结果会带对象存储费；这里不区分模型类型，
     * 一律按 {@link ObjectStorageFeeUsage} 记入调用方（工具 job 注入的用量出口）。
     * 没有登记用量接收方的调用（语音合成等自带用量监听器的业务）在各自的协议入口处理。
     * </p>
     *
     * @param reqid  请求 ID
     * @param result 已完成的结 果
     */
    private void applyExtras(String reqid, ModelGenerationResult result) {
        if (result == null || result.storageTokens <= 0L) {
            return;
        }
        Consumer<UsageIntf<?>> usage = usageListeners.get(reqid);
        if (usage == null) {
            return;
        }
        try {
            usage.accept(new ObjectStorageFeeUsage(result.storageTokens));
        } catch (Throwable ex) {
            System.err.println("[LocalModelDeploy] 记录附加用量失败：reqid=" + reqid + " 错误=" + ex);
        }
    }

    /** 清理任务相关的进度、截止时间与未完成的分块接收状态。 */
    private void clearProgressState(String reqid) {
        requestDeadlines.remove(reqid);
        registrationDeadlines.remove(reqid);
        requestChannels.remove(reqid);
        requestClients.remove(reqid);
        taskStatus.remove(reqid);
        queueMisses.remove(reqid);
        queuePositions.remove(reqid);
        lastProgress.remove(reqid);
        progressListeners.remove(reqid);
        usageListeners.remove(reqid);
        pendingFiles.remove(reqid);
        // 任务已经结束：还在等回执的取消请求按“无需取消”收敛，避免等到超时
        CompletableFuture<CancelOutcome> pendingCancel = pendingCancels.remove(reqid);
        if (pendingCancel != null) {
            pendingCancel.complete(CancelOutcome.rejected("任务已经结束，无需取消"));
        }
    }

    /**
     * 任务最近一次上报的状态（{@code queued} / {@code running} 等），没有上报时返回 null。
     *
     * @param reqid 请求 ID
     * @return 状态字符串或 null
     */
    public String getTaskStatus(String reqid) {
        return reqid == null ? null : taskStatus.get(reqid);
    }

    /**
     * 任务距离超时还剩多少毫秒；任务不存在时返回 -1。
     *
     * @param reqid 请求 ID
     * @return 剩余毫秒数，或 -1
     */
    public long getTaskRemainingMillis(String reqid) {
        if (reqid == null) {
            return -1;
        }
        AtomicLong deadline = requestDeadlines.get(reqid);
        if (deadline == null) {
            deadline = registrationDeadlines.get(reqid);
        }
        return deadline == null ? -1 : deadline.get() - System.currentTimeMillis();
    }

    /**
     * 处理直接传入的字节数据（可能来自本地或其他来源）。
     * <p>
     * 本地合成服务（例如 {@code localemp.py}）失败时会用<b>统一错误包</b>回传：
     * 与音频走同一个数据接口，只是 {@code type=json}、消息体为
     * {@code {"type":"error","reqid":"...","error":{"code":"...","message":"..."}}}。
     * 这里识别这种包并把任务判为失败，避免把错误 JSON 当成音频交下去。
     * </p>
     *
     * @param reqid  请求 ID
     * @param data   响应的字节数据
     * @param format 数据格式（如 "mp3"、"wav"，错误包为 "json"）
     */
    public boolean onMessage(String reqid, byte[] data, String format) {
        CompletableFuture<ModelGenerationResult> future = ars.remove(reqid);
        if (future == null) {
            return false;
        }
        clearProgressState(reqid);
        JsonObject json = parseJsonBody(data, format);
        if (json != null) {
            ErrorPackage error = errorPackageOf(json);
            if (error != null) {
                System.err.println("[LocalModelDeploy] 收到合成错误包：reqid=" + reqid + " code=" + error.code
                        + " message=" + error.message);
                future.completeExceptionally(new IOException(error.describe()));
                return true;
            }
            // 对象存储重定向结果：只回传 file_id + url，文件本身留在对象存储
            if (LocalModelProtocol.isUrlResult(json)) {
                completeUrlResult(reqid, json, future);
                return true;
            }
        }
        future.complete(new ModelGenerationResult(data, format != null ? format : "mp3"));
        return true;
    }

    /**
     * 完成一次“对象存储重定向”结果：验证文件 id、对 url 做 HEAD 形式校验，通过后登记重定向。
     * <p>
     * 之后按这个 id 访问文件时会 302 跳到对象存储；文件本身不写入服务器存储。
     * 校验不通过时任务以异常结束，由上层把它当作生成失败处理。
     * </p>
     *
     * @param reqid   请求 ID
     * @param message 结果报文（{@code file_id}/{@code url} 等字段）
     * @param future  等待中的结果
     */
    private static void completeUrlResult(String reqid, JsonObject message,
            CompletableFuture<ModelGenerationResult> future) {
        String fileId = stringField(message, LocalModelProtocol.FIELD_FILE_ID);
        String url = stringField(message, LocalModelProtocol.FIELD_URL);
        String format = stringField(message, LocalModelProtocol.FIELD_FORMAT);
        String contentType = stringField(message, LocalModelProtocol.FIELD_CONTENT_TYPE);
        long size = -1L;
        if (message.has(LocalModelProtocol.FIELD_SIZE) && !message.get(LocalModelProtocol.FIELD_SIZE).isJsonNull()) {
            try {
                size = message.get(LocalModelProtocol.FIELD_SIZE).getAsLong();
            } catch (RuntimeException ex) {
                size = -1L;
            }
        }
        long storageTokens = 0L;
        if (message.has(LocalModelProtocol.FIELD_STORAGE_TOKENS)
                && !message.get(LocalModelProtocol.FIELD_STORAGE_TOKENS).isJsonNull()) {
            try {
                storageTokens = Math.max(0L, message.get(LocalModelProtocol.FIELD_STORAGE_TOKENS).getAsLong());
            } catch (RuntimeException ex) {
                storageTokens = 0L;
            }
        }
        if (ObjectId.toHexResolved(fileId) == null) {
            System.err.println("[LocalModelDeploy] 对象存储结果的文件 id 不合法：reqid=" + reqid + " id=" + fileId);
            future.completeExceptionally(new IOException("对象存储结果的文件 id 不合法：" + fileId));
            return;
        }
        RemoteUrl.HeadInfo head = RemoteUrl.head(url, ObjectRedirects.maxBytes());
        if (head == null) {
            System.err.println("[LocalModelDeploy] 对象存储结果 HEAD 校验失败：reqid=" + reqid + " id=" + fileId
                    + " url=" + RemoteUrl.shortUrl(url));
            future.completeExceptionally(new IOException("对象存储文件校验失败（HEAD 未通过）"));
            return;
        }
        ObjectRedirects.get().record(fileId, head.url, head.contentType, head.size);
        String resolvedFormat = format;
        if (resolvedFormat.isEmpty()) {
            resolvedFormat = RemoteUrl.extensionOf(fileId);
        }
        if (resolvedFormat.isEmpty()) {
            resolvedFormat = RemoteUrl.extensionOf(url);
        }
        System.out.println("[LocalModelDeploy] 收到对象存储结果并登记重定向：reqid=" + reqid + " id=" + fileId
                + " 大小=" + head.size + "B 类型=" + head.contentType
                + (storageTokens > 0L ? " 对象存储费=" + storageTokens + "token" : "")
                + " url=" + RemoteUrl.shortUrl(head.url));
        future.complete(ModelGenerationResult.redirect(fileId, head.url, resolvedFormat, head.contentType, head.size,
                storageTokens));
    }

    /**
     * 把回调字节按 JSON 解析。
     * <p>
     * 只有显式声明为 JSON（{@code type=json}）或未声明格式、且消息体以 {@code {} 开头时才解析；
     * 音频格式的消息一律不解析，避免把正常音频字节误当 JSON。
     * </p>
     *
     * @param data   回调字节
     * @param format 回调声明的格式
     * @return JSON 对象；不是 JSON 时返回 null
     */
    private static JsonObject parseJsonBody(byte[] data, String format) {
        if (data == null || data.length == 0) {
            return null;
        }
        String declared = format == null ? "" : format.trim();
        if (!declared.isEmpty() && !"json".equalsIgnoreCase(declared)) {
            return null;
        }
        // 先看首个非空白字节是不是 '{'：音频字节不必解码成字符串
        int start = 0;
        while (start < data.length && (data[start] == ' ' || data[start] == '\r' || data[start] == '\n'
                || data[start] == '\t')) {
            start++;
        }
        if (start >= data.length || data[start] != '{') {
            return null;
        }
        try {
            JsonElement parsed = JsonParser.parseString(
                    new String(data, start, data.length - start, StandardCharsets.UTF_8));
            return parsed != null && parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 解析统一错误包（{@code {"type":"error","error":{"code":...,"message":...}}}）。
     *
     * @param root JSON 对象
     * @return 错误包；不是错误包时返回 null
     */
    private static ErrorPackage errorPackageOf(JsonObject root) {
        if (root == null || !root.has(LocalModelProtocol.FIELD_TYPE)
                || root.get(LocalModelProtocol.FIELD_TYPE).isJsonNull()
                || !"error".equalsIgnoreCase(root.get(LocalModelProtocol.FIELD_TYPE).getAsString())) {
            return null;
        }
        String code = "";
        String message = "";
        JsonElement error = root.get(LocalModelProtocol.FIELD_ERROR);
        if (error != null && error.isJsonObject()) {
            JsonObject detail = error.getAsJsonObject();
            code = stringField(detail, "code");
            message = stringField(detail, "message");
        } else if (error != null && !error.isJsonNull()) {
            message = error.getAsString();
        }
        return new ErrorPackage(code, message);
    }

    /** 取 JSON 对象里的字符串字段，缺失或为 null 时返回空串。 */
    private static String stringField(JsonObject object, String name) {
        if (object == null || !object.has(name) || object.get(name).isJsonNull()) {
            return "";
        }
        try {
            return object.get(name).getAsString().trim();
        } catch (RuntimeException ex) {
            return "";
        }
    }

    /**
     * 取错误报文里的可读文本：字符串原样使用，对象优先 {@code message}（附 {@code code}）。
     *
     * @param element 错误字段
     * @return 可读错误文本，永不为 null
     */
    private static String errorText(JsonElement element) {
        if (element == null || element.isJsonNull()) {
            return "unknown error";
        }
        if (element.isJsonObject()) {
            JsonObject detail = element.getAsJsonObject();
            String code = stringField(detail, "code");
            String message = stringField(detail, "message");
            if (message.isEmpty()) {
                return code.isEmpty() ? "unknown error" : code;
            }
            return code.isEmpty() ? message : message + "（" + code + "）";
        }
        try {
            return element.getAsString();
        } catch (RuntimeException ex) {
            return String.valueOf(element);
        }
    }

    /** 本地合成服务回传的错误包（{@code {"type":"error","error":{"code":...,"message":...}}}）。 */
    private static final class ErrorPackage {
        /** 稳定的对外错误码，可为空串。 */
        private final String code;
        /** 稳定的对外提示，可为空串。 */
        private final String message;

        private ErrorPackage(String code, String message) {
            this.code = code == null ? "" : code.trim();
            this.message = message == null ? "" : message.trim();
        }

        /** 拼成一句可读的错误描述：优先提示语，附错误码。 */
        private String describe() {
            if (message.isEmpty()) {
                return code.isEmpty() ? "本机合成失败" : "本机合成失败（" + code + "）";
            }
            return code.isEmpty() ? message : message + "（" + code + "）";
        }
    }

    /**
     * 注册一个外部任务，返回 Future 等待后续通过 {@link #onMessage(String, byte[], String)}
     * 或进度上报完成。默认 5 分钟无响应自动超时；本地模型连接器只要持续上报进度，超时就会被延后。
     */
    public CompletableFuture<ModelGenerationResult> registerTask(String reqid) {
        CompletableFuture<ModelGenerationResult> future = new CompletableFuture<>();
        ars.put(reqid, future);
        AtomicLong deadline = new AtomicLong(System.currentTimeMillis() + DEFAULT_REQUEST_TIMEOUT_MS);
        registrationDeadlines.put(reqid, deadline);
        scheduleRegistrationTimeout(reqid, future, deadline);
        return future;
    }

    /**
     * 安排一次外部任务超时检查；截止时间被进度上报推后时自动重新排期。
     *
     * @param reqid    请求 ID
     * @param future   等待中的 Future
     * @param deadline 可延长的截止时间
     */
    private void scheduleRegistrationTimeout(String reqid, CompletableFuture<ModelGenerationResult> future,
            AtomicLong deadline) {
        long delay = Math.max(1000L, deadline.get() - System.currentTimeMillis());
        TIMER.schedule(() -> {
            if (future.isDone()) {
                return;
            }
            long remaining = deadline.get() - System.currentTimeMillis();
            if (remaining > 0) {
                scheduleRegistrationTimeout(reqid, future, deadline);
                return;
            }
            if (future.completeExceptionally(new IOException("Task registration timeout"))) {
                ars.remove(reqid);
                clearProgressState(reqid);
            }
        }, delay, TimeUnit.MILLISECONDS);
    }

    /**
     * 判断共享连接池里是否有支持指定模型类型的在线服务。
     * <p>
     * 用户专属连接不计入共享连接池，因此这里只反映“服务器自己提供的共享模型”。
     * </p>
     *
     * @param modelType 模型类型
     * @return 共享连接池中存在该类型的在线连接时返回 true
     */
    public boolean hasOnlineService(ModelType modelType) {
        return channelBalancer.hasOnline(modelType);
    }

    /**
     * 判断指定用户是否能用上支持该模型类型的本地服务。
     * <p>
     * 用户自己的连接优先：用户接入了本地模型就用用户的；用户没有可用连接时回退到共享连接池。
     * 这与 {@link #require(String, ModelType, String, JsonObject)} 的取用顺序一致。
     * </p>
     *
     * @param uid       用户标识，可为 null 或空（此时只检查共享连接池）
     * @param modelType 模型类型
     * @return 用户专属连接或共享连接任一在线时返回 true
     */
    public boolean hasOnlineService(String uid, ModelType modelType) {
        return hasUserService(uid, modelType) || hasOnlineService(modelType);
    }

    /**
     * 判断指定用户是否有自己接入的、支持指定模型类型的在线连接。
     *
     * @param uid       用户标识
     * @param modelType 模型类型
     * @return 用户专属连接在线时返回 true
     */
    public boolean hasUserService(String uid, ModelType modelType) {
        return channelBalancer.hasUser(uid, modelType);
    }

    /**
     * 判断指定用户接下来会取用的连接器是否声明了某个协议能力标记。
     * <p>
     * 取用顺序与 {@link #require(String, ModelType, String, JsonObject)} 一致：用户专属连接优先，
     * 用户没有该类型的连接时检查共享连接池。标记在握手 URL（{@code flags=...}）或运行期的
     * {@code capabilities} 报文里声明；声明了 {@link LocalModelProtocol#FLAG_CHUNKED} 的连接
     * 可以接收按分块下发的大请求，因此调用方可以直接把图片等多媒体内容放进报文，
     * 而不是只给一个链接。没有声明该标记的连接（例如浏览器接入页）仍然只适合收链接。
     * </p>
     *
     * @param uid       用户标识，可为 null 或空（只检查共享连接池）
     * @param modelType 模型类型
     * @param flag      协议能力标记，例如 {@link LocalModelProtocol#FLAG_CHUNKED}
     * @return 取用顺序上的连接中有声明该标记者时返回 true；没有连接时返回 false
     */
    public boolean supportsFlag(String uid, ModelType modelType, String flag) {
        if (flag == null) {
            return false;
        }
        String target = flag.trim().toLowerCase(java.util.Locale.ROOT);
        if (target.isEmpty()) {
            return false;
        }
        String targetUser = uid == null || uid.isEmpty() ? null : uid;
        if (targetUser != null && hasUserService(targetUser, modelType)) {
            return anyFlag(targetUser, modelType, target);
        }
        return anyFlag(null, modelType, target);
    }

    /**
     * 判断指定用户接下来会取用的连接器是否支持分块/大报文
     * （{@link LocalModelProtocol#FLAG_CHUNKED}）。
     *
     * @param uid       用户标识，可为 null 或空（只检查共享连接池）
     * @param modelType 模型类型
     * @return 支持时返回 true
     */
    public boolean supportsChunked(String uid, ModelType modelType) {
        return supportsFlag(uid, modelType, LocalModelProtocol.FLAG_CHUNKED);
    }

    /**
     * 检查指定归属的连接里是否有声明了该标记、且支持该模型类型的连接。
     *
     * @param owner     连接归属用户；null 表示共享连接池
     * @param modelType 模型类型
     * @param flag      协议能力标记
     * @return 存在这样的连接时返回 true
     */
    private boolean anyFlag(String owner, ModelType modelType, String flag) {
        for (Map.Entry<Channel, Set<ModelType>> entry : channelModelTypes.entrySet()) {
            String channelUid = channelUsers.get(entry.getKey());
            if (owner == null ? channelUid != null : !owner.equals(channelUid)) {
                continue;
            }
            if (!entry.getValue().contains(modelType)) {
                continue;
            }
            Set<String> flags = channelFlags.get(entry.getKey());
            if (flags != null && flags.contains(flag)) {
                return true;
            }
        }
        return false;
    }

    public boolean hasOnlineService() {
        return totalConnections > 0;
    }

    private static void addFuture(Channel ch, CompletableFuture<ModelGenerationResult> future) {
        ConcurrentLinkedQueue<CompletableFuture<ModelGenerationResult>> q = ch.attr(RESULTS_KEY).get();
        if (q == null) {
            q = new ConcurrentLinkedQueue<>();
            ch.attr(RESULTS_KEY).set(q);
        }
        q.add(future);
    }

    private static void removeFuture(Channel ch, CompletableFuture<ModelGenerationResult> future) {
        ConcurrentLinkedQueue<CompletableFuture<ModelGenerationResult>> q = ch.attr(RESULTS_KEY).get();
        if (q != null) q.remove(future);
    }

    /**
     * 把一条请求下发给连接器。
     * <p>
     * 默认仍然是一个文本帧（兼容所有老客户端）。如果请求超过 {@link #requestChunkSize} 且该连接
     * 声明了 {@link LocalModelProtocol#FLAG_CHUNKED}（支持分块/大报文），则改成一串
     * {@code LMR1} 二进制分块；连接器按 reqid 组装后走与文本请求完全相同的处理流程。
     * 这样过大的请求（例如带参考图的图生图）不会因为单个 WebSocket 帧过大而失败。
     * </p>
     *
     * @param ch      目标连接
     * @param reqid   请求 ID
     * @param payload 已序列化的请求 JSON
     */
    private void sendRequest(Channel ch, String reqid, String payload) {
        byte[] data = payload.getBytes(StandardCharsets.UTF_8);
        boolean chunked = hasFlag(ch, LocalModelProtocol.FLAG_CHUNKED);
        if (!chunked || data.length <= requestChunkSize) {
            ch.writeAndFlush(new TextWebSocketFrame(payload));
            return;
        }
        int total = LocalModelProtocol.fileChunkCount(data.length, requestChunkSize);
        System.out.println("[LocalModelDeploy] 请求较大，按二进制分块下发：reqid=" + reqid + " 大小=" + data.length
                + "B 分块=" + total + " 每块=" + requestChunkSize + "B");
        for (int index = 1; index <= total; index++) {
            int offset = (index - 1) * requestChunkSize;
            int length = Math.min(requestChunkSize, data.length - offset);
            byte[] frame = LocalModelProtocol.encodeRequestChunk(reqid, "json", data, offset, length, index, total);
            ch.writeAndFlush(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(frame)));
        }
    }

    /** 连接是否声明了该协议能力标记。 */
    private boolean hasFlag(Channel ch, String flag) {
        Set<String> flags = channelFlags.get(ch);
        return flags != null && flags.contains(flag);
    }

    /**
     * 接管转发一个请求给外部合成服务（例如 GPT-SoVITS 的 {@code localemp.py}）。
     * <p>
     * 与 {@link #require(ModelType, String, JsonObject)} 的区别是<b>不做报文层面的检测</b>：
     * </p>
     * <ul>
     *   <li>不登记 {@code requestDeadlines}：没有请求超时，合成慢也不会被判失败；</li>
     *   <li>不写 {@code taskStatus}：不参与排队状态核对（{@code handleQueueState} 只核对
     *       被上报为 {@code queued} 的任务）；</li>
     *   <li>不加入连接的待完成列表：不会被“重连补发”那套逻辑延后处理。</li>
     * </ul>
     * <p>
     * 但<b>链接断开仍然算失败</b>：转发会监听目标连接的 {@code closeFuture}，合成服务的连接一断，
     * 等待中的任务立即以异常结束（{@code 本机合成服务连接已断开}），不会永久挂着等回调。
     * 这样任务的生命周期由本地模型连接器接管：连接器继续向服务器发心跳和排队信息，服务器侧的
     * 截止时间随之续期；合成服务本身不需要回任何心跳/排队报文。结果通过同一条连接上的文本响应、
     * {@link #onMessage(String, byte[], String)} 的 HTTP 回调，或本地合成服务的统一错误包（{@code type=json}）
     * 完成。
     * </p>
     *
     * @param modelType 模型类型
     * @param reqid     请求唯一 ID
     * @param request   请求 JSON（会被补上 reqid/type/caller）
     * @return 等待合成服务回传的 Future；下发失败时异常完成
     */
    public CompletableFuture<ModelGenerationResult> forward(ModelType modelType, String reqid, JsonObject request) {
        if (modelType == null) {
            return CompletableFuture.failedFuture(new IOException("本地模型调用缺少类型"));
        }
        if (reqid == null || reqid.isEmpty()) {
            return CompletableFuture.failedFuture(new IOException("本地模型调用缺少 reqid"));
        }
        if (request == null) {
            return CompletableFuture.failedFuture(new IOException("本地模型调用缺少请求体"));
        }
        if (!hasOnlineService(null, modelType)) {
            System.err.println("[LocalModelDeploy] 没有可转发的本地模型连接：type=" + modelType + " reqid=" + reqid);
            return CompletableFuture.failedFuture(new IOException("no local model found for type: " + modelType));
        }
        if (!request.has("reqid")) {
            request.addProperty("reqid", reqid);
        }
        if (!request.has("type")) {
            request.addProperty("type", modelType.toString());
        }
        if (!request.has(LocalModelProtocol.FIELD_CALLER)) {
            request.addProperty(LocalModelProtocol.FIELD_CALLER, callerToken(null));
        }
        // 一次只下发一个转发任务：合成服务通常单并发，并发下发会互相堵塞
        Semaphore gate = forwardGates.computeIfAbsent(modelType, k -> new Semaphore(1, true));
        long queuedAt = System.currentTimeMillis();
        try {
            if (!gate.tryAcquire()) {
                System.out.println("[LocalModelDeploy] 转发排队：前一个 " + modelType + " 任务还没结束，reqid="
                        + reqid + " 等待下发");
                gate.acquire();
                System.out.println("[LocalModelDeploy] 转发排队结束：reqid=" + reqid + " 等待="
                        + (System.currentTimeMillis() - queuedAt) + "ms");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return CompletableFuture.failedFuture(new IOException("等待转发串行队列被中断"));
        }
        Channel ch;
        try {
            ch = channelBalancer.pick(null, modelType, 5000L);
        } catch (InterruptedException ex) {
            gate.release();
            Thread.currentThread().interrupt();
            return CompletableFuture.failedFuture(new IOException("等待可转发的本地模型连接被中断"));
        }
        if (ch == null) {
            gate.release();
            System.err.println("[LocalModelDeploy] 等待可转发的连接超时：reqid=" + reqid + " type=" + modelType);
            return CompletableFuture.failedFuture(
                    new IOException("no available local model channel for type: " + modelType));
        }
        if (!ch.isOpen() || !ch.isActive()) {
            channelBalancer.done(ch);
            gate.release();
            return CompletableFuture.failedFuture(new IOException("取到的本地模型连接已关闭"));
        }
        CompletableFuture<ModelGenerationResult> future = new CompletableFuture<>();
        CompletableFuture<ModelGenerationResult> previous = ars.put(reqid, future);
        if (previous != null && !previous.isDone()) {
            System.err.println("[LocalModelDeploy] 同一个 reqid 已有等待中的任务，按最新任务接管：reqid=" + reqid);
        }
        requestChannels.put(reqid, ch);
        // 合成服务的连接断开即视为任务失败：转发没有请求超时，只靠这条链接断开检测收尾，
        // 避免任务永久挂住。closeFuture 已完成时监听器会立刻触发，顺带覆盖“登记前连接就断了”的竞态。
        ChannelFuture closeFuture = ch.closeFuture();
        ChannelFutureListener closeListener = closed -> {
            if (future.completeExceptionally(new IOException("本机合成服务连接已断开"))) {
                System.err.println("[LocalModelDeploy] 合成本连接断开，转发任务判为失败：reqid=" + reqid
                        + " channel=" + ch.remoteAddress());
            }
        };
        closeFuture.addListener(closeListener);
        String payload = request.toString();
        long sentAt = System.currentTimeMillis();
        System.out.println("[LocalModelDeploy] 接管转发：reqid=" + reqid + " type=" + modelType + " channel="
                + ch.remoteAddress() + " 报文=" + payload.length() + "B（串行下发、不设超时、不参与排队核对）");
        try {
            sendRequest(ch, reqid, payload);
        } catch (RuntimeException ex) {
            closeFuture.removeListener(closeListener);
            ars.remove(reqid, future);
            clearProgressState(reqid);
            channelBalancer.done(ch);
            gate.release();
            return CompletableFuture.failedFuture(new IOException("下发到本地合成服务失败：" + ex, ex));
        }
        future.whenComplete((result, error) -> {
            closeFuture.removeListener(closeListener);
            channelBalancer.done(ch);
            ars.remove(reqid, future);
            clearProgressState(reqid);
            gate.release();
            if (error instanceof java.util.concurrent.CancellationException) {
                System.out.println("[LocalModelDeploy] 接管转发已放弃：reqid=" + reqid + " 用时="
                        + (System.currentTimeMillis() - sentAt) + "ms");
                return;
            }
            if (error != null) {
                System.err.println("[LocalModelDeploy] 接管转发失败：reqid=" + reqid + " 错误=" + error);
                return;
            }
            System.out.println("[LocalModelDeploy] 接管转发完成：reqid=" + reqid + " "
                    + (result != null && result.isUrlBacked() ? "重定向 id=" + result.fileId + " " + result.size + "B"
                            : "大小=" + (result == null || result.bodyData == null ? 0 : result.bodyData.length) + "B")
                    + " 用时=" + (System.currentTimeMillis() - sentAt) + "ms");
        });
        return future;
    }

    /**
     * 通用模型请求方法。调用者指定模型类型，由系统选择支持该类型的共享连接发送请求。
     * <p>
     * 这是不带用户的旧入口，只使用共享连接池；需要优先使用某个用户自己的本地模型时，
     * 使用 {@link #require(String, ModelType, String, JsonObject)}。
     * </p>
     *
     * @param modelType 请求的模型类型
     * @param reqid     请求唯一 ID
     * @param request   完整的请求 JSON 对象
     * @return 包含响应数据的 {@link CompletableFuture}
     */
    public CompletableFuture<ModelGenerationResult> require(ModelType modelType, String reqid, JsonObject request) {
        return require(null, modelType, reqid, request, DEFAULT_REQUEST_TIMEOUT_MS);
    }

    /**
     * 通用模型请求方法（不带用户，可指定等待上限）。
     *
     * @param modelType 请求的模型类型
     * @param reqid     请求唯一 ID
     * @param request   完整的请求 JSON 对象
     * @param timeoutMs 等待本地模型回传的上限（毫秒），非正数时使用默认值
     * @return 包含响应数据的 {@link CompletableFuture}
     */
    public CompletableFuture<ModelGenerationResult> require(ModelType modelType, String reqid, JsonObject request,
            long timeoutMs) {
        return require(null, modelType, reqid, request, timeoutMs);
    }

    /**
     * 取某个用户对连接器的匿名调用者标识。
     * <p>
     * 标识是随机的 12 位十六进制串，与真实 uid 没有任何可推导关系；同一个用户在进程内复用同一个
     * 标识，连接器据此把同一用户的同类任务排在一起公平轮转。真实 uid 不会写入下发给连接器的报文。
     * </p>
     *
     * @param uid 真实用户标识，可为 null/空（所有未登录调用共用一个匿名标识）
     * @return 随机调用者标识
     */
    private String callerToken(String uid) {
        String key = uid == null || uid.isEmpty() ? "" : uid;
        return callerTokens.computeIfAbsent(key,
                k -> UUID.randomUUID().toString().replace("-", "").substring(0, 12));
    }

    /**
     * 通用模型请求方法，支持按用户取用本地模型。
     * <p>
     * 取用顺序：该用户自己的在线连接优先；用户没有在线连接（例如没接入、已关闭页面或本地服务离线）
     * 时回退到共享连接池。用户在请求过程中接入或断开本地模型时，下一次取用就会按最新状态选择，
     * 因此已打开的会话也会立即改用用户的模型，无需重连。
     * </p>
     *
     * @param uid       用户标识，可为 null 或空（只使用共享连接池）
     * @param modelType 请求的模型类型
     * @param reqid     请求唯一 ID
     * @param request   完整的请求 JSON 对象
     * @return 包含响应数据的 {@link CompletableFuture}
     */
    public CompletableFuture<ModelGenerationResult> require(String uid, ModelType modelType, String reqid,
            JsonObject request) {
        return require(uid, modelType, reqid, request, DEFAULT_REQUEST_TIMEOUT_MS);
    }

    /**
     * 通用模型请求方法，支持按用户取用本地模型，并自定义等待上限。
     * <p>
     * 取用顺序与 {@link #require(String, ModelType, String, JsonObject)} 相同。视频生成等长任务
     * 需要显式放大 {@code timeoutMs}，否则会在默认上限到达时把仍在生成的请求判为超时。
     * 本重载不展示进度，工具调用请使用
     * {@link #require(String, ModelType, String, JsonObject, long, Consumer)}。
     * </p>
     *
     * @param uid       用户标识，可为 null 或空（只使用共享连接池）
     * @param modelType 请求的模型类型
     * @param reqid     请求唯一 ID
     * @param request   完整的请求 JSON 对象
     * @param timeoutMs 等待本地模型回传的上限（毫秒），非正数时使用默认值
     * @return 包含响应数据的 {@link CompletableFuture}
     */
    public CompletableFuture<ModelGenerationResult> require(String uid, ModelType modelType, String reqid,
            JsonObject request, long timeoutMs) {
        return require(uid, modelType, reqid, request, timeoutMs, null);
    }

    /**
     * 通用模型请求方法，并把排队/执行进度转给指定的接收方。
     * <p>
     * 工具调用传入自己的 {@link com.khjxiaogu.aiwuxia.llm.ToolJob}（实现了 {@link Consumer}），
     * 服务器与连接器两侧的状态就会实时反映到工具调用的状态事件上。
     * </p>
     *
     * @param uid       用户标识，可为 null 或空（只使用共享连接池）
     * @param modelType 请求的模型类型
     * @param reqid     请求唯一 ID
     * @param request   完整的请求 JSON 对象
     * @param timeoutMs 等待本地模型回传的上限（毫秒），非正数时使用默认值
     * @param sink      进度接收方，可为 null（不展示进度）
     * @return 包含响应数据的 {@link CompletableFuture}
     */
    public CompletableFuture<ModelGenerationResult> require(String uid, ModelType modelType, String reqid,
            JsonObject request, long timeoutMs, Consumer<ToolProgress> sink) {
        final String targetUser = uid == null || uid.isEmpty() ? null : uid;
        final long waitMillis = timeoutMs > 0 ? timeoutMs : DEFAULT_REQUEST_TIMEOUT_MS;
        if (!hasOnlineService(targetUser, modelType)) {
            System.err.println("[LocalModelDeploy] 没有可用的本地模型连接：type=" + modelType + " uid="
                    + (targetUser == null ? "(shared)" : targetUser) + " reqid=" + reqid);
            return CompletableFuture.failedFuture(new IOException("no local model found for type: " + modelType));
        }
        request.addProperty("reqid", reqid);
        if (!request.has("type")) {
            request.addProperty("type", modelType.toString());
        }
        // 调用者标识：连接器按它做同类任务的公平轮转。它是随机值，与真实 uid 无关，
        // 真实用户 ID 与来源不会下发到连接器。
        if (!request.has(LocalModelProtocol.FIELD_CALLER)) {
            request.addProperty(LocalModelProtocol.FIELD_CALLER, callerToken(targetUser));
        }
        // 工具调用把自己的 job 传了进来；先登记，之后排队期间被取消也能按 job 找到这个 reqid
        final Consumer<ToolProgress> toolSink = sink;
        if (toolSink != null) {
            progressListeners.put(reqid, toolSink);
            // job 上已经由工具调用上下文注入了本轮输出的用量出口，这里只登记“把附加用量交给谁”
            if (toolSink instanceof ToolJob) {
                usageListeners.put(reqid, ((ToolJob<?>) toolSink)::acceptUsage);
            }
            // 连接池/资源锁的等待发生在服务器和连接器两侧：先亮“排队中”，
            // 连接器随后会用 queued/running 覆盖成更准确的状态
            try {
                toolSink.accept(new ToolProgress(ToolProgress.STATUS_QUEUED, null, null, "等待本地模型连接"));
            } catch (Throwable ignored) {
                // 展示失败不影响请求
            }
        }

        return CompletableFuture.supplyAsync(() -> {
            try {
                while (true) {
                    // 每轮等待连接期间刷新附件，避免排在长任务后面时附件过期
                    LocalModelAttachments.shared().touch(reqid);
                    Channel ch = null;
                    CompletableFuture<ModelGenerationResult> future = null;
                    boolean retry = false;
                    try {
                        if (dispatchCancels.remove(reqid)) {
                            // 排队期间被取消：还没下发到连接器，没有产生消费，返还比例固定为 1
                            System.out.println("[LocalModelDeploy] 任务在排队期间被取消，全额返还：reqid=" + reqid);
                            throw new LocalModelCancelledException(reqid, true, 1d, "排队中取消，未开始调用本地模型");
                        }
                        if (toolSink != null) {
                            // 每轮重新登记：上一轮 finally 的清理会清掉这份排队登记
                            progressListeners.put(reqid, toolSink);
                            if (toolSink instanceof ToolJob) {
                                usageListeners.put(reqid, ((ToolJob<?>) toolSink)::acceptUsage);
                            }
                        }
                        if (!hasOnlineService(targetUser, modelType))
                            throw new IOException("no local model found for type: " + modelType);

                        ch = channelBalancer.pick(targetUser, modelType, 5000L);
                        if (ch == null) {
                            System.err.println("[LocalModelDeploy] 等待可用连接超时，继续重试：reqid=" + reqid + " type="
                                    + modelType + " uid=" + (targetUser == null ? "(shared)" : targetUser));
                            retry = true;
                            continue;
                        }
                        // 取到的连接可能已经关闭而尚未从池中移除，跳过它重新取
                        if (!ch.isOpen() || !ch.isActive()) {
                            System.err.println("[LocalModelDeploy] 取到已关闭的连接，跳过：reqid=" + reqid + " channel="
                                    + ch.remoteAddress());
                            retry = true;
                            continue;
                        }
                        if (dispatchCancels.remove(reqid)) {
                            // 取连接的瞬间被取消：连接刚取出但请求还没发出去
                            System.out.println("[LocalModelDeploy] 任务在下发前被取消，全额返还：reqid=" + reqid);
                            throw new LocalModelCancelledException(reqid, true, 1d, "排队中取消，未开始调用本地模型");
                        }

                        future = new CompletableFuture<>();
                        ars.put(reqid, future);
                        // 结果完成时把附带的附加用量（对象存储费等）统一记给调用方的用量出口：
                        // 工具与业务 API 不用区分类型、也不用自己加计费代码
                        future.thenAccept(result -> applyExtras(reqid, result));
                        // 记录请求来源：连接 + 客户端标识。断线重连后客户端标识不变，可用于接续任务
                        requestChannels.put(reqid, ch);
                        String clientId = channelClients.get(ch);
                        if (clientId != null) {
                            requestClients.put(reqid, clientId);
                        }
                        // 截止时间可变：连接器在生成期间持续上报进度，服务端据此延长超时
                        AtomicLong deadline = new AtomicLong(System.currentTimeMillis() + waitMillis);
                        requestDeadlines.put(reqid, deadline);
                        addFuture(ch, future);
                        // 请求体可能很大（例如图生图的参考图），只序列化一次
                        String payload = request.toString();
                        // 连接可能被前面的长任务占用了很久，真正下发前刷新附件有效期
                        LocalModelAttachments.shared().touch(reqid);
                        System.out.println("[LocalModelDeploy] 下发请求：reqid=" + reqid + " type=" + modelType + " uid="
                                + (targetUser == null ? "(shared)" : targetUser) + " channel=" + ch.remoteAddress()
                                + " 超时=" + waitMillis + "ms 报文=" + payload.length() + "B");
                        long sentAt = System.currentTimeMillis();
                        sendRequest(ch, reqid, payload);

                        while (true) {
                            long remaining = deadline.get() - System.currentTimeMillis();
                            if (remaining <= 0) {
                                System.err.println("[LocalModelDeploy] 请求超时：reqid=" + reqid + " type=" + modelType
                                        + " 已等待=" + (System.currentTimeMillis() - sentAt) + "ms（进度上报会延长超时）");
                                throw new IOException("Connection timeout");
                            }
                            try {
                                ModelGenerationResult result = future.get(remaining, TimeUnit.MILLISECONDS);
                                System.out.println("[LocalModelDeploy] 任务完成：reqid=" + reqid + " type=" + modelType
                                        + (result.isUrlBacked()
                                                ? " 重定向 id=" + result.fileId + " " + result.size + "B 用时="
                                                : " 大小="
                                                        + (result.bodyData == null ? 0 : result.bodyData.length) + "B 用时=")
                                        + (System.currentTimeMillis() - sentAt) + "ms");
                                return result;
                            } catch (java.util.concurrent.TimeoutException e) {
                                // 等待期间可能刚收到进度上报，重新按最新截止时间判断
                                if (!ch.isOpen() || !ch.isActive()
                                        || System.currentTimeMillis() >= deadline.get()) {
                                    System.err.println("[LocalModelDeploy] 连接已关闭或超时：reqid=" + reqid + " type="
                                            + modelType + " 已等待=" + (System.currentTimeMillis() - sentAt) + "ms");
                                    throw new IOException("Connection timeout");
                                }
                            }
                        }
                    } catch (Exception e) {
                        System.err.println("[LocalModelDeploy] 任务失败：reqid=" + reqid + " type=" + modelType + " 错误="
                                + e);
                        throw new RuntimeException(e);
                    } finally {
                        ars.remove(reqid);
                        clearProgressState(reqid);
                        if (retry && toolSink != null) {
                            // 还在排队重试：保留排队登记，期间仍可以按 job 取消（返还比例固定为 1）
                            progressListeners.put(reqid, toolSink);
                        }
                        if (ch != null) {
                            if (future != null) removeFuture(ch, future);
                            channelBalancer.done(ch);
                        }
                    }
                }
            } finally {
                dispatchCancels.remove(reqid);
            }
        });
    }

    /**
     * 发送一次统一信封调用（新协议）。
     * <p>
     * 报文由 {@link LocalModelCodec} 生成：类型 + 请求 ID + 参数对象 + 附件引用。
     * 附件字节不进报文，接收端按需通过 {@link LocalModelAttachments} 拉取；
     * 请求结束（成功或失败）时释放该请求登记的附件。
     * </p>
     *
     * @param call 调用
     * @return 结果
     */
    public CompletableFuture<ModelGenerationResult> send(LocalModelCall<?> call) {
        return send(null, call, DEFAULT_REQUEST_TIMEOUT_MS);
    }

    /**
     * 发送一次统一信封调用，并优先使用指定用户的本地模型。
     *
     * @param uid  用户标识，可为 null
     * @param call 调用
     * @return 结果
     */
    public CompletableFuture<ModelGenerationResult> send(String uid, LocalModelCall<?> call) {
        return send(uid, call, DEFAULT_REQUEST_TIMEOUT_MS, null);
    }

    /**
     * 发送一次统一信封调用，并把进度转给指定接收方。
     *
     * @param uid  用户标识，可为 null
     * @param call 调用
     * @param sink 进度接收方（通常是工具调用的 {@code ToolJob}），可为 null
     * @return 结果
     */
    public CompletableFuture<ModelGenerationResult> send(String uid, LocalModelCall<?> call,
            Consumer<ToolProgress> sink) {
        return send(uid, call, DEFAULT_REQUEST_TIMEOUT_MS, sink);
    }

    /**
     * 发送一次统一信封调用，并指定等待上限。
     *
     * @param uid       用户标识，可为 null
     * @param call      调用
     * @param timeoutMs 等待上限（毫秒），非正数使用默认值
     * @return 结果
     */
    public CompletableFuture<ModelGenerationResult> send(String uid, LocalModelCall<?> call, long timeoutMs) {
        return send(uid, call, timeoutMs, null);
    }

    /**
     * 发送一次统一信封调用，指定等待上限，并把进度转给指定接收方。
     *
     * @param uid       用户标识，可为 null
     * @param call      调用
     * @param timeoutMs 等待上限（毫秒），非正数使用默认值
     * @param sink      进度接收方（通常是工具调用的 {@code ToolJob}），可为 null
     * @return 结果
     */
    public CompletableFuture<ModelGenerationResult> send(String uid, LocalModelCall<?> call, long timeoutMs,
            Consumer<ToolProgress> sink) {
        if (call == null || call.type == null) {
            return CompletableFuture.failedFuture(new IOException("本地模型调用缺少类型"));
        }
        JsonObject request;
        try {
            request = LocalModelCodec.encodeJson(call);
        } catch (RuntimeException ex) {
            return CompletableFuture.failedFuture(ex);
        }
        // 任务从排队到结束前都保留附件：不因等待连接或执行时间过长而过期
        LocalModelAttachments.shared().pin(call.reqid);
        return require(uid, call.type, call.reqid, request, timeoutMs, sink)
                .whenComplete((result, error) -> LocalModelAttachments.shared().release(call.reqid));
    }

    /**
     * 请求音频数据（便捷方法，内部委托给 {@link #send}）。
     * <p>
     * 朗读参数已经是独立的值对象 {@link AudioParams}，报文由编解码器统一生成。
     * </p>
     */
    public CompletableFuture<ModelGenerationResult> requireAudio(String chara, String reqid, JsonArray content, Consumer<UsageIntf<?>> usageListener) {
        if (content == null || content.size() == 0)
            return CompletableFuture.failedFuture(new IOException("Empty input"));
        int len = TextCounter.countWordsInTexts(content);
        AudioParams params = new AudioParams(chara, audioSegments(content));
        return send(null, LocalModelCall.audio(reqid, params), DEFAULT_REQUEST_TIMEOUT_MS).thenApply(result -> {
            usageListener.accept(new LocalVoiceUsage(len));
            // 对象存储费只随 url/id 方式的结果返回；按字节回传时 storageTokens 恒为 0
            result.addStorageFee(usageListener);
            return result;
        });
    }

    /** 把旧的内容数组转成 {@link AudioParams} 的分段列表。 */
    private static List<Map<String, String>> audioSegments(JsonArray content) {
        List<Map<String, String>> segments = new ArrayList<>();
        for (JsonElement element : content) {
            Map<String, String> segment = new LinkedHashMap<>();
            if (element != null && element.isJsonObject()) {
                for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) {
                    JsonElement value = entry.getValue();
                    if (value != null && value.isJsonPrimitive()) {
                        segment.put(entry.getKey(), value.getAsString());
                    }
                }
            }
            segments.add(segment);
        }
        return segments;
    }

    /**
     * 请求 SVS（歌声合成）音频数据，不带输出名。
     *
     * @param reqid   请求唯一 ID
     * @param url     音源地址（待转换/演唱的歌曲）
     * @param options SVS 参数，见 {@link SvsOptions}
     * @return 包含合成音频数据的 {@link CompletableFuture}
     */
    public CompletableFuture<ModelGenerationResult> requireSvs(String reqid, String url, SvsOptions options) {
        return requireSvs(reqid, url, options, null);
    }

    /**
     * 请求 SVS（歌声合成）音频数据，不带输出名，并接收进度。
     *
     * @param reqid   请求唯一 ID
     * @param url     音源地址（待转换/演唱的歌曲）
     * @param options SVS 参数，见 {@link SvsOptions}
     * @param sink    进度接收方，可为 null
     * @return 包含合成音频数据的 {@link CompletableFuture}
     */
    public CompletableFuture<ModelGenerationResult> requireSvs(String reqid, String url, SvsOptions options,
            Consumer<ToolProgress> sink) {
        return requireSvs(reqid, url, null, options, sink);
    }

    /**
     * 请求 SVS（歌声合成）音频数据（便捷方法，内部委托给 {@link #send}）。
     *
     * @param reqid   请求唯一 ID
     * @param url     音源地址（待转换/演唱的歌曲），不可为空
     * @param name    音源名称，可为 null（为空时不写入请求）
     * @param options SVS 参数，见 {@link SvsOptions}
     * @return 包含合成音频数据的 {@link CompletableFuture}
     */
    public CompletableFuture<ModelGenerationResult> requireSvs(String reqid, String url, String name, SvsOptions options) {
        return requireSvs(reqid, url, name, options, null);
    }

    /**
     * 请求 SVS（歌声合成）音频数据，并把排队/执行进度转给指定接收方。
     *
     * @param reqid   请求唯一 ID
     * @param url     音源地址（待转换/演唱的歌曲），不可为空
     * @param name    音源名称，可为 null（为空时不写入请求）
     * @param options SVS 参数，见 {@link SvsOptions}
     * @param sink    进度接收方（通常是工具调用的 {@code ToolJob}），可为 null
     * @return 包含合成音频数据的 {@link CompletableFuture}
     */
    public CompletableFuture<ModelGenerationResult> requireSvs(String reqid, String url, String name, SvsOptions options,
            Consumer<ToolProgress> sink) {
        try {
            SvsParams params = new SvsParams(url, name, options);
            params.validate();
            return send(null, LocalModelCall.svs(reqid, params), DEFAULT_REQUEST_TIMEOUT_MS, sink);
        } catch (LocalModelApiException ex) {
            return CompletableFuture.failedFuture(ex);
        }
    }
}
