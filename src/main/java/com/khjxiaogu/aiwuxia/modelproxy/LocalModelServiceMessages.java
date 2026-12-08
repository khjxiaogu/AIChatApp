package com.khjxiaogu.aiwuxia.modelproxy;

/**
 * 本地模型服务不可用时返回给调用方的统一提示。
 * <p>
 * 各服务的 MCP 工具、聊天工具在发现对应模型没有可用节点时，统一用这里的文案；
 * 文案格式为「&lt;服务名&gt;服务无可用节点，请联系系统管理员。」
 * </p>
 */
public final class LocalModelServiceMessages {

    /** SDXL 生图不可用。 */
    public static final String SDXL_UNAVAILABLE = "SDXL 生图服务无可用节点，请联系系统管理员。";
    /** Qwen 生图不可用。 */
    public static final String QWEN_UNAVAILABLE = "Qwen 生图服务无可用节点，请联系系统管理员。";
    /** H3 视频（生成/配音/截帧）不可用。 */
    public static final String H3_UNAVAILABLE = "H3 视频服务无可用节点，请联系系统管理员。";
    /** 歌声合成不可用。 */
    public static final String SVS_UNAVAILABLE = "歌声合成服务无可用节点，请联系系统管理员。";
    /** 语音合成不可用。 */
    public static final String AUDIO_UNAVAILABLE = "语音合成服务无可用节点，请联系系统管理员。";

    private LocalModelServiceMessages() {
        // 常量类
    }
}
