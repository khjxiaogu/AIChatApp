package com.khjxiaogu.aiwuxia.voice;

import java.io.File;
import java.io.IOException;

import com.google.gson.JsonSyntaxException;
import com.khjxiaogu.aiwuxia.utils.ConfigPaths;

/**
 * 本地语音的第二个入口：音频仍由同一个本地语音服务合成，
 * 但分句/情感标注换成另一套提示词和模型（DeepSeek Flash）。
 * <p>
 * 与 {@link LocalVoiceApi} 共用 {@code config/local-voice.json} 的音色映射与本地合成链路，
 * 因此可用音色、在线判定完全一致，只有标注阶段不同——前端切换语音模型时表现为两个可选后端。
 * </p>
 * <p>
 * 标注提示词默认读取 {@code config/voice-tags-flash.txt}；文件不存在时回退到标准
 * {@code config/voice-tags.txt}，因此不配置也能使用，只是标注提示词与标准后端相同。
 * </p>
 */
public class LocalVoiceFlashApi extends LocalVoiceApi {

	/** 模型标识：前端下拉与 OpenAI 兼容 TTS 的 {@code model} 字段使用该值。 */
	public static final String MODEL_ID = "gptsovits-flash";
	/** 标注模型标识：DeepSeek Flash。 */
	public static final String TAGGER_MODEL = "deepseek-flash";
	/** 标注模型预算倍率：DeepSeek Flash 是预算基准（倍率 1）。 */
	private static final double TAGGER_BUDGET = 1.0;
	/** 后端显示名：界面下拉里与「本地」并列展示。 */
	private static final String DISPLAY_NAME = "本地 高";

	/**
	 * @param dataFolder 数据目录（读取 {@code local-voice.json} 与标注提示词）
	 * @throws JsonSyntaxException 音色配置格式错误
	 * @throws IOException         配置文件读取失败
	 */
	public LocalVoiceFlashApi(File dataFolder) throws JsonSyntaxException, IOException {
		super(dataFolder, ConfigPaths.voiceTagsFlash(dataFolder), TAGGER_MODEL, TAGGER_BUDGET,
				MODEL_ID, DISPLAY_NAME);
	}
}
