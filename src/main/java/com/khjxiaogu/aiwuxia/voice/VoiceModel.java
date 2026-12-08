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

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf;
import com.khjxiaogu.aiwuxia.modelproxy.ModelGenerationResult;
/**
 * 调用音频大模型接口。
 * <p>
 * 除了合成能力，接口还暴露后端的“身份”信息（模型标识、显示名、已配置音色），
 * 供 {@link VoiceModelHandler} 按人名列出支持的模型、以及前端切换语音模型时使用。
 * </p>
 */
public interface VoiceModel {
	/**
	 * 调用音频大模型生成音频数据。
	 * <p>
	 * 根据指定的音色标识、调用用户标识、输入文本和请求消息全局唯一ID，
	 * 调用音频大模型进行语音合成，将文本转换为音频，并返回生成的音频字节数组。
	 * </p>
	 * 
	 * @param botid 音色标识，用于指定语音合成使用的音色
	 * @param uid 调用用户的唯一标识，用于标识发起请求的用户
	 * @param text 待合成的文本内容，即需要转换为音频的文字
	 * @param messageId 请求消息的全局唯一ID，用于追踪和唯一标识本次音频合成请求
	 * @return 生成的音频数据，以字节数组(byte[])形式返回，格式一般为mp3
	 */
	CompletableFuture<ModelGenerationResult> getAudioData(String roleName, String uid, String text, String messageId,Consumer<UsageIntf<?>> usageListener);

	/**
	 * 带上下文与朗读指导的语音合成。
	 * <p>
	 * {@code context}（上下文：前情、场景、对话背景）与 {@code guidance}（指导：语气、表演风格）
	 * 都是可选的辅助信息，只影响分句与情感/语气选择，不改变要朗读的文本。各后端可按需采用：
	 * 默认实现直接忽略两者，转调 {@link #getAudioData(String, String, String, String, Consumer)}；
	 * 支持的后端（例如 {@link LocalVoiceApi}）覆盖本方法即可。
	 * </p>
	 *
	 * @param roleName      音色标识，用于指定语音合成使用的音色
	 * @param uid           调用用户的唯一标识
	 * @param text          待合成的文本内容
	 * @param messageId     请求消息的全局唯一ID
	 * @param context       上下文，可为 null 或空白（后端可忽略）
	 * @param guidance      朗读指导，可为 null 或空白（后端可忽略）
	 * @param usageListener 用量接收方，可为 null
	 * @return 生成的音频数据
	 */
	default CompletableFuture<ModelGenerationResult> getAudioData(String roleName, String uid, String text,
			String messageId, String context, String guidance, Consumer<UsageIntf<?>> usageListener) {
		return getAudioData(roleName, uid, text, messageId, usageListener);
	}

	boolean canProcessVoice(String roleName);
	boolean isHinted(String modelName);

	/**
	 * 后端的模型标识：既用于“按人名返回支持的模型”的接口，也用于朗读请求里的模型切换。
	 * <p>
	 * 默认用实现类名兜底；有稳定对外标识的后端（本地 / MiMo / 火山）应当覆盖本方法，
	 * 并让 {@link #isHinted(String)} 与之保持一致。
	 * </p>
	 *
	 * @return 模型标识，永不为 null
	 */
	default String getModelId() {
		return getClass().getSimpleName();
	}

	/**
	 * 模型显示名，用于前端下拉框与接口返回；默认与 {@link #getModelId()} 相同。
	 *
	 * @return 显示名，永不为 null
	 */
	default String getDisplayName() {
		return getModelId();
	}

	/**
	 * 该后端已经配置的音色（说话人/角色名）列表。
	 * <p>
	 * 用于按人名反查支持的模型，以及“按说话人分音色”的应用（世界演出）判断某个后端
	 * 是否至少有可用的音色。默认没有音色信息。
	 * </p>
	 *
	 * @return 已配置的音色名称，永不为 null
	 */
	default List<String> getVoiceNames() {
		return Collections.emptyList();
	}

	/**
	 * 该后端是否配置了至少一个音色（不检查服务在线状态）。
	 *
	 * @return 有已配置音色时返回 true
	 */
	default boolean hasAnyVoice() {
		return !getVoiceNames().isEmpty();
	}

	/**
	 * 后端服务当前是否可达（例如本地语音服务是否在线）。
	 * <p>
	 * 默认视为可达：远端 HTTP 服务没有额外的在线状态可查。
	 * </p>
	 *
	 * @return 服务当前可用时返回 true
	 */
	default boolean isAvailable() {
		return true;
	}

	/**
	 * 是否配置了指定音色（不检查服务是否在线）。
	 * <p>
	 * {@link #canProcessVoice(String)} 表示"现在能否真正合成"，可能包含在线检查；
	 * 本方法只表示"配置里有没有这个音色"，用于前端判断是否展示朗读入口。
	 * 远端接口没有额外的在线状态，默认与 {@link #canProcessVoice(String)} 一致。
	 * </p>
	 *
	 * @param roleName 音色标识
	 * @return 配置中存在该音色时返回 true
	 */
	default boolean supportsVoice(String roleName) {
		return canProcessVoice(roleName);
	}

}