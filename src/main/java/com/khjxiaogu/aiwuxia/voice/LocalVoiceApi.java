package com.khjxiaogu.aiwuxia.voice;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonSyntaxException;
import com.khjxiaogu.aiwuxia.llm.ModelBudget;
import com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModel;
import com.khjxiaogu.aiwuxia.modelproxy.ModelGenerationResult;
import com.khjxiaogu.aiwuxia.modelproxy.ModelType;
import com.khjxiaogu.aiwuxia.utils.ConfigPaths;
import com.khjxiaogu.aiwuxia.utils.FileUtil;

public class LocalVoiceApi implements VoiceModel {
	/** 本地语音后端的模型标识。 */
	public static final String MODEL_ID = "gptsovits";
	/** 本地语音后端的显示名。 */
	public static final String DISPLAY_NAME = "本地";

	VoiceTagger vt;
	Map<String,String> botids;
	Gson gs=new Gson();
	private final String modelId;
	private final String displayName;
	public LocalVoiceApi(File file) throws JsonSyntaxException, IOException {
		this(file, ConfigPaths.voiceTags(file), "mimo", ModelBudget.MIMO, MODEL_ID, DISPLAY_NAME);
	}

	/**
	 * 用指定的标注提示词与标注模型构造本地语音后端。
	 * <p>音频合成链路（{@code local-voice.json} 音色映射 + 本地语音服务）与默认构造器完全一致，
	 * 只有分句/情感标注的提示词与模型不同，供“同一音频、不同标注”的第二个后端复用。</p>
	 *
	 * @param file         数据目录
	 * @param taggerPrompt 标注提示词文件
	 * @param taggerModel  标注模型标识
	 * @param taggerBudget 标注模型预算倍率
	 * @param modelId      后端模型标识
	 * @param displayName  后端显示名
	 * @throws JsonSyntaxException 音色配置格式错误
	 * @throws IOException         配置文件读取失败
	 */
	@SuppressWarnings("unchecked")
	protected LocalVoiceApi(File file, File taggerPrompt, String taggerModel, double taggerBudget,
			String modelId, String displayName) throws JsonSyntaxException, IOException {
		super();
		Map<String, String> loaded = gs.fromJson(FileUtil.readString(ConfigPaths.localVoice(file)), Map.class);
		this.botids = loaded == null ? new HashMap<>() : loaded;
		this.modelId = modelId == null || modelId.trim().isEmpty() ? MODEL_ID : modelId.trim();
		this.displayName = displayName == null || displayName.trim().isEmpty() ? DISPLAY_NAME : displayName.trim();
		vt=new VoiceTagger(file, taggerPrompt, taggerModel, taggerBudget);
	}
	@Override
	public CompletableFuture<ModelGenerationResult> getAudioData(String roleName, String uid, String text,
			String messageId,Consumer<UsageIntf<?>> usageListener) {
		return generate(roleName, text, messageId, usageListener);
	}

	@Override
	public CompletableFuture<ModelGenerationResult> getAudioData(String roleName, String uid, String text,
			String messageId, String context, String guidance, Consumer<UsageIntf<?>> usageListener) {
		return generate(roleName, text, context, guidance, messageId, usageListener);
	}

	/**
	 * 用本地语音模型生成语音。
	 * <p>
	 * 先经过 {@link VoiceTagger} 把话语拆成带情感标注的片段，再交给本地语音模型合成。
	 * </p>
	 *
	 * @param roleName      说话人（角色）名称
	 * @param text          要朗读的话语内容
	 * @param messageId     请求唯一 ID
	 * @param usageListener 用量接收方，可为 null
	 * @return 生成的音频；说话人不存在时异常完成
	 */
	public CompletableFuture<ModelGenerationResult> generate(String roleName, String text, String messageId,
			Consumer<UsageIntf<?>> usageListener) {
		return generate(roleName, text, null, null, messageId, usageListener);
	}

	/**
	 * 用本地语音模型生成语音，可携带上下文与朗读指导。
	 *
	 * @param roleName      说话人（角色）名称
	 * @param text          要朗读的话语内容
	 * @param context       上下文（前情、场景等），可为 null 或空白
	 * @param guidance      朗读指导（语气、表演风格等），可为 null 或空白
	 * @param messageId     请求唯一 ID
	 * @param usageListener 用量接收方，可为 null
	 * @return 生成的音频；说话人不存在时异常完成
	 */
	public CompletableFuture<ModelGenerationResult> generate(String roleName, String text, String context,
			String guidance, String messageId, Consumer<UsageIntf<?>> usageListener) {
		// 中间必须经过 VoiceTagger：分句 + 情感标注后再合成
		return extractTalk(roleName, text, context, guidance, usageListener)
				.thenCompose(content -> synthesizeSegments(roleName, content, messageId, usageListener));
	}

	/**
	 * 只执行朗读链路的第一阶段：分句 + 情感标注。
	 * <p>
	 * 供 OpenAI 兼容 TTS 接口使用：这一阶段失败属于“请求级”错误，调用方可以同步等待并返回
	 * 正确的 HTTP 状态码；随后的本地合成长则交给异步阶段。
	 * </p>
	 *
	 * @param roleName      说话人（角色）名称
	 * @param text          要朗读的话语内容
	 * @param usageListener 用量接收方，可为 null
	 * @return 带情感标注的分段数组；说话人不存在时异常完成
	 */
	public CompletableFuture<JsonArray> extractTalk(String roleName, String text,
			Consumer<UsageIntf<?>> usageListener) {
		return extractTalk(roleName, text, null, null, usageListener);
	}

	/**
	 * 只执行朗读链路的第一阶段，可携带朗读风格提示（OpenAI 兼容接口的 {@code instructions}）。
	 *
	 * @param roleName      说话人（角色）名称
	 * @param text          要朗读的话语内容
	 * @param styleHint     朗读指导，可为 null；只影响情感标注
	 * @param usageListener 用量接收方，可为 null
	 * @return 带情感标注的分段数组；说话人不存在时异常完成
	 */
	public CompletableFuture<JsonArray> extractTalk(String roleName, String text, String styleHint,
			Consumer<UsageIntf<?>> usageListener) {
		return extractTalk(roleName, text, null, styleHint, usageListener);
	}

	/**
	 * 只执行朗读链路的第一阶段，可携带上下文与朗读指导。
	 *
	 * @param roleName      说话人（角色）名称
	 * @param text          要朗读的话语内容
	 * @param context       上下文（前情、场景等），可为 null 或空白；只影响情感标注
	 * @param guidance      朗读指导（语气、表演风格等），可为 null 或空白；只影响情感标注
	 * @param usageListener 用量接收方，可为 null
	 * @return 带情感标注的分段数组；说话人不存在时异常完成
	 */
	public CompletableFuture<JsonArray> extractTalk(String roleName, String text, String context, String guidance,
			Consumer<UsageIntf<?>> usageListener) {
		if (botids.get(roleName) == null) {
			return CompletableFuture.failedFuture(new IllegalArgumentException("未知的本地语音说话人：" + roleName));
		}
		Consumer<UsageIntf<?>> listener = usageListener == null ? usage -> {
		} : usageListener;
		return vt.extractTalkContent(roleName, text, context, guidance, listener);
	}

	/**
	 * 只执行朗读链路的第二阶段：把已标注的分段交给本地语音模型合成。
	 *
	 * @param roleName      说话人（角色）名称
	 * @param content       带情感标注的分段数组
	 * @param messageId     请求唯一 ID
	 * @param usageListener 用量接收方，可为 null
	 * @return 生成的音频；说话人不存在时异常完成
	 */
	public CompletableFuture<ModelGenerationResult> synthesizeSegments(String roleName, JsonArray content,
			String messageId, Consumer<UsageIntf<?>> usageListener) {
		String botid = botids.get(roleName);
		if (botid == null) {
			return CompletableFuture.failedFuture(new IllegalArgumentException("未知的本地语音说话人：" + roleName));
		}
		Consumer<UsageIntf<?>> listener = usageListener == null ? usage -> {
		} : usageListener;
		return LocalModel.requireAudio(botid, messageId, content, listener);
	}

	/**
	 * 本地语音配置的全部说话人（角色名称），按名称排序。
	 *
	 * @return 说话人名称列表，永不为 null
	 */
	public List<String> getSpeakerNames() {
		List<String> names = new ArrayList<>(botids.keySet());
		Collections.sort(names);
		return names;
	}

	/**
	 * 某个说话人对应的本地语音模型音色 ID。
	 *
	 * @param roleName 说话人（角色）名称
	 * @return 音色 ID，不存在时返回 null
	 */
	public String getBotId(String roleName) {
		return botids.get(roleName);
	}
	@Override
	public boolean canProcessVoice(String roleName) {
		return botids.containsKey(roleName)&&LocalModel.hasOnlineService(ModelType.AUDIO);
	}
	@Override
	public boolean supportsVoice(String roleName) {
		// 只判断音色映射是否存在：本地服务是否在线由 canProcessVoice 另行判断
		return botids.containsKey(roleName);
	}
	@Override
	public String getModelId() {
		return modelId;
	}
	@Override
	public String getDisplayName() {
		return displayName;
	}
	@Override
	public List<String> getVoiceNames() {
		return getSpeakerNames();
	}
	@Override
	public boolean isAvailable() {
		return LocalModel.hasOnlineService(ModelType.AUDIO);
	}
	@Override
	public boolean isHinted(String modelName) {
		return modelId.equals(modelName);
	}

}
