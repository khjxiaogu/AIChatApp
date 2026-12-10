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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import com.google.gson.JsonObject;
import com.google.gson.JsonSyntaxException;
import com.khjxiaogu.aiwuxia.llm.ModelRouteException;
import com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModel;
import com.khjxiaogu.aiwuxia.modelproxy.ModelGenerationResult;
import com.khjxiaogu.aiwuxia.modelproxy.ModelType;

public class VoiceModelHandler {
	private VoiceModelHandler() {
	}
	private static List<VoiceModel> models;
	/**
	 * 调用音频大模型生成音频数据。
	 * <p>
	 * 根据指定的音色标识、调用用户标识、输入文本和请求消息全局唯一ID，
	 * 调用音频大模型进行语音合成，将文本转换为音频，并返回生成的音频字节数组。
	 * </p>
	 * 
	 * @param roleName 音色标识，用于指定语音合成使用的音色
	 * @param uid 调用用户的唯一标识，用于标识发起请求的用户
	 * @param text 待合成的文本内容，即需要转换为音频的文字
	 * @param messageId 请求消息的全局唯一ID，用于追踪和唯一标识本次音频合成请求
	 * @return 生成的音频数据，以字节数组(byte[])形式返回，格式一般为mp3。
	 * @throws IOException 当调用音频大模型服务过程中发生输入输出异常时抛出，如网络连接失败、服务响应异常等
	 */
	public static CompletableFuture<ModelGenerationResult> getAudioData(String modelHint,String roleName, String uid, String text, String messageId, Consumer<UsageIntf<?>> usageListener){
		return getAudioData(modelHint, roleName, uid, text, messageId, null, null, usageListener);
	}

	/**
	 * 调用音频大模型生成音频数据，可携带上下文与朗读指导。
	 * <p>
	 * {@code context} 与 {@code guidance} 是可选辅助信息，只影响分句与情感/语气选择；
	 * 所选后端是否采用由它自己的实现决定（见 {@link VoiceModel#getAudioData(String, String, String, String, String, String, Consumer)}）。
	 * </p>
	 *
	 * @param modelHint     模型提示（可为空，按音色自动选择后端）
	 * @param roleName      音色标识
	 * @param uid           调用用户标识
	 * @param text          待合成的文本
	 * @param messageId     请求消息唯一ID
	 * @param context       上下文，可为 null 或空白
	 * @param guidance      朗读指导，可为 null 或空白
	 * @param usageListener 用量接收方，可为 null
	 * @return 生成的音频数据
	 */
	public static CompletableFuture<ModelGenerationResult> getAudioData(String modelHint,String roleName, String uid, String text, String messageId, String context, String guidance, Consumer<UsageIntf<?>> usageListener){
		VoiceModel selected = resolve(roleName, modelHint);
		if (selected == null) {
			warnNoVoiceModel(roleName, modelHint);
			throw new ModelRouteException("No voice model found for request: " + roleName);
		}
		return selected.getAudioData(roleName, uid, text, messageId, context, guidance, usageListener);
	};
	/** 上一次“没有可用语音模型”告警的时间，避免每条回复都刷日志。 */
	private static volatile long lastNoVoiceWarnAt;

	/** 记录一次“没有可用语音模型”，并说明各后端的状态；最多每分钟一条。 */
	private static void warnNoVoiceModel(String roleName, String modelHint) {
		long now = System.currentTimeMillis();
		if (now - lastNoVoiceWarnAt < 60_000L) {
			return;
		}
		lastNoVoiceWarnAt = now;
		StringBuilder message = new StringBuilder("[Voice] 没有可用语音模型：角色「").append(roleName).append('」');
		if (modelHint != null && !modelHint.isEmpty()) {
			message.append("，指定模型「").append(modelHint).append('」');
		}
		if (models == null || models.isEmpty()) {
			message.append("；未注册任何后端（检查 -DlocalVoiceToken / -Dmimotoken / -Dvolcsecret）");
		} else {
			message.append("；后端状态：");
			for (VoiceModel model : models) {
				message.append(model.getClass().getSimpleName()).append('=');
				if (model instanceof LocalVoiceApi) {
					message.append(LocalModel.hasOnlineService(ModelType.AUDIO) ? "在线" : "无 audio 客户端");
				} else {
					try {
						message.append(model.canProcessVoice(roleName) ? "可用" : "角色未配置");
					} catch (RuntimeException ex) {
						message.append("配置异常");
					}
				}
				message.append(' ');
			}
		}
		System.err.println(message);
	}
	public static boolean hasSupportedAudio(String roleName){
		if (models == null) {
			return false;
		}
		return models.stream()
    	                .filter(p -> p.canProcessVoice(roleName))
    	                .findAny().isPresent();
	};
	/**
	 * 判断配置中是否存在可朗读指定音色的语音服务（不检查服务是否在线）。
	 * <p>
	 * 供前端决定是否展示朗读入口：只要应用声明了朗读能力、且配置里有该角色的音色，
	 * 即使本地语音服务暂时离线也应当展示入口。
	 * </p>
	 *
	 * @param roleName 音色标识
	 * @return 配置中存在可处理该音色的服务时返回 true
	 */
	public static boolean hasConfiguredAudio(String roleName){
		if (models == null) {
			return false;
		}
		return models.stream()
				.filter(p -> p.supportsVoice(roleName))
				.findAny().isPresent();
	};

	/**
	 * 一个语音后端的可展示描述，供“按人名返回支持的模型”的接口与前端切换下拉使用。
	 */
	public static final class ModelInfo {
		/** 模型标识，即朗读请求里 {@code modelHint} 可用的值。 */
		public final String id;
		/** 模型显示名。 */
		public final String name;
		/** 配置里是否支持该音色（不检查服务在线状态）。 */
		public final boolean configured;
		/** 现在能否真正合成（对本地后端即服务是否在线）。 */
		public final boolean available;
		/** 不指定模型时实际会被优先选中的后端。 */
		public final boolean preferred;

		private ModelInfo(String id, String name, boolean configured, boolean available, boolean preferred) {
			this.id = id;
			this.name = name;
			this.configured = configured;
			this.available = available;
			this.preferred = preferred;
		}

		/** 转成对外 JSON：{@code {id,name,configured,available,default}}。 */
		public JsonObject toJson() {
			JsonObject json = new JsonObject();
			json.addProperty("id", id);
			json.addProperty("name", name);
			json.addProperty("configured", configured);
			json.addProperty("available", available);
			json.addProperty("default", preferred);
			return json;
		}
	}

	/**
	 * 列出全部已注册后端（不做音色过滤），供模型清单类接口使用。
	 *
	 * @return 模型描述列表，永不为 null
	 */
	public static List<ModelInfo> describeAll() {
		List<ModelInfo> result = new ArrayList<>();
		if (models == null) {
			return result;
		}
		for (VoiceModel model : models) {
			result.add(new ModelInfo(model.getModelId(), model.getDisplayName(), model.hasAnyVoice(),
					model.isAvailable(), false));
		}
		return result;
	}

	/**
	 * 按人名（说话人）列出支持的语音模型。
	 * <p>
	 * {@code roleName} 为 {@code null} 时表示“按说话人分音色”的应用（世界演出）：
	 * 只要后端配置了任意音色就算支持。返回的 {@code preferred} 标记不指定模型时会被优先
	 * 选中的后端，前端可据此显示“自动”的落点。
	 * </p>
	 *
	 * @param roleName 说话人（角色）名称，可为 null
	 * @return 支持该人名的模型描述列表，永不为 null
	 */
	public static List<ModelInfo> listModels(String roleName) {
		List<ModelInfo> result = new ArrayList<>();
		if (models == null) {
			return result;
		}
		VoiceModel preferred = resolve(roleName, "");
		for (VoiceModel model : models) {
			boolean configured = roleName == null ? model.hasAnyVoice() : model.supportsVoice(roleName);
			if (!configured) {
				continue;
			}
			boolean available = roleName == null ? model.isAvailable() && model.hasAnyVoice()
					: model.canProcessVoice(roleName);
			result.add(new ModelInfo(model.getModelId(), model.getDisplayName(), true, available,
					model == preferred));
		}
		return result;
	}

	/**
	 * 按模型标识查找已注册的后端（大小写不敏感，也接受后端自己的 {@link VoiceModel#isHinted(String)} 别名）。
	 *
	 * @param modelId 模型标识，可为 null
	 * @return 对应的后端；未注册时返回 null
	 */
	public static VoiceModel findModel(String modelId) {
		if (models == null || modelId == null) {
			return null;
		}
		String trimmed = modelId.trim();
		if (trimmed.isEmpty()) {
			return null;
		}
		for (VoiceModel model : models) {
			if (trimmed.equalsIgnoreCase(model.getModelId()) || model.isHinted(trimmed)) {
				return model;
			}
		}
		return null;
	}

	/**
	 * 按人名与模型提示选择实际使用的后端。
	 * <p>
	 * 先找提示的模型：只有在它能处理该人名时才采用；否则（未指定、模型未注册、模型不支持该音色）
	 * 回退到任意能处理该人名的后端。这就是“分说话人切换模型”的核心：选择只作为提示，
	 * 不会因为选了不支持该角色的模型而彻底无法朗读。
	 * </p>
	 *
	 * @param roleName  说话人（角色）名称，可为 null（按说话人分音色的应用）
	 * @param modelHint 模型标识，可为 null 或空
	 * @return 实际使用的后端；没有可用后端时返回 null
	 */
	public static VoiceModel resolve(String roleName, String modelHint) {
		if (models == null || models.isEmpty()) {
			return null;
		}
		VoiceModel hinted = findModel(modelHint);
		if (hinted != null && supportsNow(hinted, roleName)) {
			return hinted;
		}
		for (VoiceModel model : models) {
			if (supportsNow(model, roleName)) {
				return model;
			}
		}
		return null;
	}

	/** 后端现在能否处理该人名（角色名非空时看在线状态，null 时看是否配置了任意音色）。 */
	private static boolean supportsNow(VoiceModel model, String roleName) {
		if (roleName == null) {
			return model.isAvailable() && model.hasAnyVoice();
		}
		return model.canProcessVoice(roleName);
	}

	/**
	 * 全部语音后端已配置的说话人（去重、排序），用于世界演出按人切换模型时列出人名。
	 *
	 * @return 说话人名称列表，永不为 null
	 */
	public static List<String> listSpeakers() {
		Set<String> names = new TreeSet<>();
		if (models != null) {
			for (VoiceModel model : models) {
				List<String> voiceNames = model.getVoiceNames();
				if (voiceNames != null) {
					names.addAll(voiceNames);
				}
			}
		}
		return new ArrayList<>(names);
	}

	/**
	 * 取当前启用的本地语音模型（未配置本地语音、或本地语音未启用时返回 null）。
	 *
	 * @return 本地语音模型
	 */
	public static LocalVoiceApi getLocalVoice() {
		if (models == null) {
			return null;
		}
		for (VoiceModel model : models) {
			if (model instanceof LocalVoiceApi) {
				return (LocalVoiceApi) model;
			}
		}
		return null;
	}

	/**
	 * 列出本地语音模型配置的全部说话人（角色名称）。
	 * <p>
	 * 只表示配置中存在该说话人，不检查本地语音服务当前是否在线；生成语音时会再检查。
	 * </p>
	 *
	 * @return 说话人名称列表，永不为 null
	 */
	public static List<String> listLocalSpeakers() {
		LocalVoiceApi local = getLocalVoice();
		if (local == null) {
			return Collections.emptyList();
		}
		return local.getSpeakerNames();
	}

	/**
	 * 用本地语音模型生成语音，中间会先经过 {@link VoiceTagger} 分句与情感标注。
	 *
	 * @param roleName      说话人（角色）名称，必须是 {@link #listLocalSpeakers()} 中的一项
	 * @param text          要朗读的话语内容
	 * @param messageId     请求唯一 ID
	 * @param usageListener 用量接收方，可为 null
	 * @return 生成的音频；本地语音未启用或说话人不存在时异常完成
	 */
	public static CompletableFuture<ModelGenerationResult> generateLocalAudio(String roleName, String text,
			String messageId, Consumer<UsageIntf<?>> usageListener) {
		return generateLocalAudio(roleName, text, null, null, messageId, usageListener);
	}

	/**
	 * 用本地语音模型生成语音，可携带上下文与朗读指导。
	 *
	 * @param roleName      说话人（角色）名称
	 * @param text          要朗读的话语内容
	 * @param context       上下文（前情、场景等），可为 null 或空白；只影响分句与情感标注
	 * @param guidance      朗读指导（语气、表演风格等），可为 null 或空白；只影响分句与情感标注
	 * @param messageId     请求唯一 ID
	 * @param usageListener 用量接收方，可为 null
	 * @return 生成的音频
	 */
	public static CompletableFuture<ModelGenerationResult> generateLocalAudio(String roleName, String text,
			String context, String guidance, String messageId, Consumer<UsageIntf<?>> usageListener) {
		LocalVoiceApi local = getLocalVoice();
		if (local == null) {
			return CompletableFuture.failedFuture(new ModelRouteException("本地语音模型未配置或未启用"));
		}
		return local.generate(roleName, text, context, guidance, messageId, usageListener);
	}

	public static void init(File dataFolder) throws JsonSyntaxException, IOException {
		models=new ArrayList<>();
		if(System.getProperty("localVoiceToken")!=null) {
			models.add(new LocalVoiceApi(dataFolder));
			// 同一套本地音频、第二个标注后端（提示词与标注模型不同，默认 DeepSeek Flash）
			models.add(new LocalVoiceFlashApi(dataFolder));
		}
		if(System.getProperty("mimotoken")!=null)
			models.add(new MimoVoiceApi(dataFolder));
		if(System.getProperty("volcsecret")!=null)
			models.add(new VolcanoVoiceApi(dataFolder));
		StringBuilder names = new StringBuilder();
		for (VoiceModel model : models) {
			if (names.length() > 0) {
				names.append(", ");
			}
			names.append(model.getModelId()).append('（').append(model.getDisplayName()).append('）');
		}
		System.out.println("[Voice] 已注册语音后端：" + (names.length() == 0 ? "无（检查 -DlocalVoiceToken / -Dmimotoken / -Dvolcsecret）" : names)
				+ "；本地 audio 客户端在线=" + LocalModel.hasOnlineService(ModelType.AUDIO));
	}
}
