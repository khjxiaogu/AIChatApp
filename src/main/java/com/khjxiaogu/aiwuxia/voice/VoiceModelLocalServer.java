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
package com.khjxiaogu.aiwuxia.voice;

import java.io.File;
import java.io.IOException;

import com.khjxiaogu.aiwuxia.modelproxy.LocalModel;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelHandshaker;
import com.khjxiaogu.aiwuxia.modelproxy.record.LocalModelAdmin;
import com.khjxiaogu.webserver.annotations.Adapter;
import com.khjxiaogu.webserver.annotations.GetBy;
import com.khjxiaogu.webserver.annotations.HttpMethod;
import com.khjxiaogu.webserver.annotations.HttpPath;
import com.khjxiaogu.webserver.annotations.Query;
import com.khjxiaogu.webserver.builder.BasicWebServerBuilder;
import com.khjxiaogu.webserver.web.AbstractServiceClass;
import com.khjxiaogu.webserver.web.lowlayer.Request;
import com.khjxiaogu.webserver.web.lowlayer.Response;
import com.khjxiaogu.webserver.wrappers.ResultDTO;
import com.khjxiaogu.webserver.wrappers.inadapters.DataIn;
/**
 * 本地部署模型服务器
 * 私有部署通过 websocket client 提供模型调用服务，服务器通过 websocket 发布任务，
 * 并通过 HTTP POST 接收模型产出，该服务对于调用者完全无感。
 * 该网络模型可以方便于穿透 NAT、动态 IP 等网络而不需要公网映射，能极大方便部署，
 * 也方便与 Python 的调用。
 *
 * 该类继承自 {@link AbstractServiceClass}，提供了两个 HTTP 端点：
 * <ul>
 *   <li>{@code /kh$localModelDeploy} - WebSocket 端点，用于建立长连接。</li>
 *   <li>{@code /kh$localModelDeployData} - HTTP POST 端点，用于接收模型产出的数据。</li>
 * </ul>
 */
public class VoiceModelLocalServer extends AbstractServiceClass {

    /** 本地模型服务的默认 HTTP 端口；聊天入口不再占用，单独运行的模型服务可直接使用。 */
    public static final int DEFAULT_PORT = 8998;

    /**
     * 本地模型产出回调的完整路径（本服务挂载在 {@code /aichat} 下）。
     * <p>
     * 与 {@code LocalModelConnectionService#DEPLOY_PATH}（WebSocket 接入）配对使用：
     * localemp 等本地服务把生成结果 POST 到这个地址。
     * </p>
     */
    public static final String DEPLOY_DATA_PATH = "/aichat/kh$localModelDeployData";

    /**
     * 在后台线程启动本地模型部署服务（默认端口 {@value #DEFAULT_PORT}）。
     * <p>
     * 提供 {@code /kh$localModelDeploy}（WebSocket 接入）与
     * {@code /kh$localModelDeployData}（模型产出回调）。本地模型服务单独运行
     * （{@code LocalModelConnectionService}）时由它启动：localemp 等本地服务把结果 POST
     * 回来，就能唤醒本进程里 {@link LocalModel#lhs} 等待中的任务。聊天入口不再启动这套服务。
     * </p>
     *
     * @param dataFolder 运行数据目录（save/），用于 404 页面
     * @param port       HTTP 端口
     */
    public static void startInBackground(File dataFolder, int port) {
        Thread thread = new Thread(() -> {
            try {
                BasicWebServerBuilder.build().createURIRoot().createWrapper(new VoiceModelLocalServer())
                        .rule("/aichat").complete().complete()
                        .setNotFound(new File(dataFolder, "404.html"))
                        .compile().serverHttp(port).info("http服务端已开启");
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
        }, "local-model-http");
        thread.start();
    }

    /**
     * 以默认端口 {@value #DEFAULT_PORT} 在后台线程启动本地模型部署服务。
     *
     * @param dataFolder 运行数据目录（save/）
     */
    public static void startInBackground(File dataFolder) {
        startInBackground(dataFolder, DEFAULT_PORT);
    }

    /**
     * WebSocket 端点，用于与本地模型服务建立长连接。
     * 此方法将传入的请求和响应对象与 {@link LocalModel#lhs} 握手器绑定，
     * 从而将 WebSocket 连接交由 {@link LocalModelHandshaker} 处理。
     *
     * @param req HTTP 请求对象（包含握手信息）
     * @param res HTTP 响应对象，用于升级为 WebSocket 连接
     */
    @HttpPath("/kh$localModelDeploy")
    public void voiceWebSocket(Request req, Response res) {
        res.suscribeWebsocketEvents(LocalModel.lhs);
    }

    /**
     * 本地模型终端页面：在浏览器里把本机模型服务接入服务器。
     * <p>
     * 该服务通常与 {@code /kh$localModelDeploy} 一起挂载在 {@code /aichat} 下，
     * 因此页面地址是 {@code /aichat/localmodel}。
     * </p>
     *
     * @return 页面文件
     * @throws IOException 读取页面失败
     */
    @HttpMethod("GET")
    @HttpPath("/localmodel")
    @Adapter
    public ResultDTO localModelTerminal() throws IOException {
        return new ResultDTO(200, new File(new File("save"), "localmodel.html"));
    }

    /**
     * 本地模型服务管理页：查看各服务调用情况，并启用/禁用指定服务。
     * <p>
     * 页面地址 {@code /aichat/localmodel/admin}，数据来自本地模型服务进程的 SQLite 记录库
     * （{@code save/localmodel.db}）。本机回环地址直接访问；其它来源需要携带
     * {@code ?token=<localVoiceToken>}。本地模型服务未单独启动时返回 503。
     * </p>
     *
     * @param req HTTP 请求
     * @param res HTTP 响应
     */
    @HttpPath("/localmodel/admin")
    public void localModelAdminPage(Request req, Response res) {
        LocalModelAdmin admin = LocalModelAdmin.current();
        if (admin == null) {
            LocalModelAdmin.writeUnavailable(res);
            return;
        }
        admin.page(req, res);
    }

    /**
     * 管理接口：各服务开关、在线能力与调用统计。
     *
     * @param req HTTP 请求
     * @param res HTTP 响应
     */
    @HttpPath("/localmodel/admin/status")
    public void localModelAdminStatus(Request req, Response res) {
        LocalModelAdmin admin = LocalModelAdmin.current();
        if (admin == null) {
            LocalModelAdmin.writeUnavailable(res);
            return;
        }
        admin.status(req, res);
    }

    /**
     * 管理接口：最近调用明细，支持 {@code service}、{@code limit}、{@code offset} 参数。
     *
     * @param req HTTP 请求
     * @param res HTTP 响应
     */
    @HttpPath("/localmodel/admin/calls")
    public void localModelAdminCalls(Request req, Response res) {
        LocalModelAdmin admin = LocalModelAdmin.current();
        if (admin == null) {
            LocalModelAdmin.writeUnavailable(res);
            return;
        }
        admin.calls(req, res);
    }

    /**
     * 管理接口：启用/禁用服务（POST，参数 {@code service}、{@code enabled}）。
     *
     * @param req HTTP 请求
     * @param res HTTP 响应
     */
    @HttpPath("/localmodel/admin/toggle")
    public void localModelAdminToggle(Request req, Response res) {
        LocalModelAdmin admin = LocalModelAdmin.current();
        if (admin == null) {
            LocalModelAdmin.writeUnavailable(res);
            return;
        }
        admin.toggle(req, res);
    }

    /**
     * 管理接口：清空调用记录（POST）。
     *
     * @param req HTTP 请求
     * @param res HTTP 响应
     */
    @HttpPath("/localmodel/admin/clear")
    public void localModelAdminClear(Request req, Response res) {
        LocalModelAdmin admin = LocalModelAdmin.current();
        if (admin == null) {
            LocalModelAdmin.writeUnavailable(res);
            return;
        }
        admin.clear(req, res);
    }

    /**
     * 公开 TTS 串联链路的中间音频，供 localemp 合成器下载。
     * <p>
     * ming-TTS 按句合成、拼接后的整段 WAV 写在这里，localemp 通过
     * {@code url=http://<本机>:8998/aichat/tts/cache?file=...} 下载后做变声；
     * 请求结束（无论成败）文件会立即删除，这里只负责下载期间可访问。
     * </p>
     *
     * @param file 文件名（不含路径）
     * @return 文件内容
     */
    @HttpMethod("GET")
    @HttpPath(MingSvsTtsHandler.CACHE_PATH)
    @Adapter
    public ResultDTO ttsCache(@Query("file") String file) {
        return safeFile(MingSvsTtsHandler.CACHE_DIR, file, "tts-cache");
    }

    /**
     * 公开原曲目录中的文件，供 SVS 合成器下载。
     *
     * @param file 文件名（不含路径）
     * @return 文件内容
     */
    @HttpMethod("GET")
    @HttpPath("/music/original")
    @Adapter
    public ResultDTO musicOriginal(@Query("file") String file) {
        return musicFile("original", file);
    }

    /**
     * 公开合成目录中的文件，供 SVS 合成器下载。
     *
     * @param file 文件名（不含路径）
     * @return 文件内容
     */
    @HttpMethod("GET")
    @HttpPath("/music/output")
    @Adapter
    public ResultDTO musicOutput(@Query("file") String file) {
        return musicFile("output", file);
    }

    /** 安全地返回 {@code save/music} 下的单个文件，拒绝路径穿越。 */
    private ResultDTO musicFile(String folder, String file) {
        File base = new File("save/music");
        if ("output".equals(folder)) {
            base = new File(base, folder);
        }
        return safeFile(base.getPath(), file, "music/" + folder);
    }

    /**
     * 安全地返回指定目录下的单个文件，拒绝路径穿越与非文件名参数。
     *
     * @param folder 相对工作目录的目录（例如 {@code save/tts-cache}）
     * @param file   文件名（不含路径）
     * @param tag    日志标签
     * @return 文件内容
     */
    private ResultDTO safeFile(String folder, String file, String tag) {
        if (file == null || file.trim().isEmpty() || file.contains("/") || file.contains("\\")
                || file.contains("..")) {
            return new ResultDTO(400, "非法文件名");
        }
        File base = new File(folder);
        File target = new File(base, file);
        if (!target.isFile() && file.indexOf('+') >= 0) {
            // 兼容少数未把查询串里的 '+' 还原成空格的框架
            target = new File(base, file.replace('+', ' '));
        }
        if (!target.isFile()) {
            System.out.println("[LocalAudio] 404 folder=" + tag + " file=" + file + " base=" + base.getAbsolutePath());
            return new ResultDTO(404, "文件不存在");
        }
        return new ResultDTO(200, target);
    }

    /**
     * HTTP POST 端点，用于接收本地模型产出的数据（如音频字节数组）。
     * 该端点通常由模型服务在生成结果后调用，将数据通过 HTTP 推送给服务器。
     * 接收到的数据会通过 {@link LocalModel#lhs} 的 {@code onMessage} 方法传递给等待的请求。
     *
     * @param reqid 请求唯一标识符，用于关联到原始请求
     * @param type  数据类型（目前可能固定为某种类型，如音频）
     * @param data  接收到的字节数组，通过 {@link DataIn} 解码器获取
     * @return 包含 HTTP 状态码 200 的 {@link ResultDTO} 对象，表示成功接收
     */
    @HttpPath("/kh$localModelDeployData")
    @Adapter
    @HttpMethod("POST")
    public ResultDTO dataPost(@Query("reqid") String reqid,
                              @Query("type") String type,
                              @GetBy(DataIn.class) byte[] data) {
        if (!LocalModel.lhs.onMessage(reqid, data, type)) {
            // 任务已失败/已完成（例如连接中断后已判失败），这里只留痕，HTTP 仍回 200 让客户端不必重试
            System.out.println("[LocalAudio] 收到回调但没有等待中的任务：reqid=" + reqid + " type=" + type);
        }
        return new ResultDTO(200);
    }

    /**
     * 返回该服务的名称，用于标识或日志记录。
     *
     * @return 服务名称字符串 "LocalAudio"
     */
    @Override
    public String getName() {
        return "LocalAudio";
    }
}
