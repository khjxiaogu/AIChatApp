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
package com.khjxiaogu.aiwuxia.mcp;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.llm.ToolData;
import com.khjxiaogu.aiwuxia.llm.ToolResult;
import com.khjxiaogu.aiwuxia.llm.AIOutput;
import com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf;import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallPresenter;
import com.khjxiaogu.aiwuxia.modelproxy.ModelGenerationResult;
import com.khjxiaogu.aiwuxia.objectstorage.ObjectStorageProvider;
import com.khjxiaogu.aiwuxia.state.history.message.AudioContent;
import com.khjxiaogu.aiwuxia.utils.JsonConfig;
import com.khjxiaogu.aiwuxia.voice.VoiceModelHandler;

/**
 * 「用语音说话」工具：把一段话合成 TTS 后当语音消息发出去。
 * <p>
 * 只给<b>人格会话</b>注册（{@code MultiAgentPersonaSession}）：人格是用户面前唯一的人，
 * 由它决定这一句是用打字还是用说的。
 * </p>
 * <p>
 * 设计要点：<b>TTS 只当增强，不当依赖</b>。没有可用语音模型（没配音色、本地语音模型离线、
 * 没配 MiMo/火山 token）或合成失败时，直接把原文当普通文字发出去，并在工具结果里告诉模型
 * "这次是文字"，避免人格因为语音不可用而沉默或报错。
 * </p>
 */
public final class VoiceOutputMcp {

	/** 工具名：发一条语音。 */
	public static final String TOOL_SEND_VOICE = "send_voice";
	/** 工具名：列出可用音色。 */
	public static final String TOOL_LIST_VOICES = "list_voice_speakers";

	private VoiceOutputMcp() {
	}

	/**
	 * 创建「发语音」工具。
	 *
	 * @param storage      音频存储（写入后返回音频 id 给连接器发语音），可为 null
	 * @param defaultRole  默认音色（通常是人格名），可为空
	 * @param fallbackText TTS 不可用时直接发送文字的出口（由连接器提供），可为 null
	 * @return 工具定义
	 */
	public static ToolData createSendVoice(ObjectStorageProvider storage, String defaultRole,
			Consumer<String> fallbackText) {
		final String preferred = defaultRole == null ? "" : defaultRole.trim();
		return new ToolData.Builder(TOOL_SEND_VOICE,
				"把要说的话用语音说出来（TTS 合成后发成语音消息）。短句、带情绪的话适合用语音；"
						+ "长内容、含代码/数字/链接时优先发文字。如果这台机器没有可用的语音模型或合成失败，"
						+ "会自动改为直接发送这段文字，并在结果里注明，不需要你重试。")
				.putParam("text", "要朗读的内容；不要写动作、神态、心理描写，也不要带括号注释。", "台词")
				.putOptionalParam("role", "音色/说话人名称；省略时用当前人格的音色。", "音色")
				.presenter(ToolCallPresenter.ofArgument("发语音", "text"))
				.tool((data, output, manager) -> {
					String text;
					String role;
					try {
						JsonObject json = JsonParser.parseString(data).getAsJsonObject();
						text = JsonConfig.getTrimmed(json, "text");
						role = JsonConfig.getTrimmed(json, "role");
					} catch (Throwable ex) {
						return CompletableFuture.completedFuture(ToolResult.text("参数格式错误：需要 JSON 对象。"));
					}
					if (text.isEmpty()) {
						return CompletableFuture.completedFuture(ToolResult.text("参数错误：缺少要朗读的 text。"));
					}
					return speak(storage, preferred, role, text, output, fallbackText);
				}).build();
	}

	/**
	 * 创建「列出可用音色」工具，方便模型知道这台机器能发出哪些声音。
	 *
	 * @return 工具定义
	 */
	public static ToolData createListVoices() {
		return new ToolData.Builder(TOOL_LIST_VOICES,
				"列出当前可用的语音音色（说话人）。想换声音时先看这里；列表为空说明这台机器还没有配置语音模型，"
						+ "此时发语音会自动退化成发文字。")
				.presenter(ToolCallPresenter.ofBrief(call -> "查看音色"))
				.tool((data, output, manager) -> {
					try {
						List<String> speakers = VoiceModelHandler.listSpeakers();
						if (speakers.isEmpty()) {
							return CompletableFuture.completedFuture(
									ToolResult.text("当前没有可用音色（未配置语音模型），发语音会自动改成发文字。"));
						}
						return CompletableFuture.completedFuture(
								ToolResult.text("可用音色：\n" + String.join("\n", speakers)));
					} catch (Throwable t) {
						return CompletableFuture.completedFuture(ToolResult.text("读取音色失败：" + message(t)));
					}
				}).build();
	}

	/** 选一个音色并合成；任何一步不可用都走文字兜底。 */
	private static CompletableFuture<ToolResult> speak(ObjectStorageProvider storage, String preferred,
			String requested, String text, AIOutput output, Consumer<String> fallbackText) {
		String role = requested == null || requested.isEmpty() ? preferred : requested;
		List<String> speakers;
		try {
			speakers = VoiceModelHandler.listSpeakers();
		} catch (Throwable t) {
			return fallback(fallbackText, text, "读取语音配置失败：" + message(t));
		}
		if (speakers.isEmpty()) {
			return fallback(fallbackText, text, "本机没有配置任何语音模型");
		}
		if (role.isEmpty() || !speakers.contains(role)) {
			// 没指定音色、或指定的音色不存在：用第一个可用音色（人格名对不上时也能发声）
			role = speakers.get(0);
		}
		boolean supported;
		try {
			supported = VoiceModelHandler.hasSupportedAudio(role);
		} catch (Throwable t) {
			return fallback(fallbackText, text, "语音后端状态异常：" + message(t));
		}
		if (!supported) {
			return fallback(fallbackText, text, "音色「" + role + "」当前没有可用的语音模型");
		}
		if (storage == null) {
			return fallback(fallbackText, text, "音频存储不可用");
		}
		Consumer<UsageIntf<?>> usage = output == null ? null : u -> output.addUsage(u);
		try {
			return VoiceModelHandler
					.getAudioData(null, role, "persona", text, UUID.randomUUID().toString(), null, null, usage)
					.thenApply(result -> saveAndSend(storage, result, usage, text, fallbackText))
					.exceptionally(ex -> fallbackResult(fallbackText, text, "语音合成失败：" + message(ex)));
		} catch (Throwable t) {
			return fallback(fallbackText, text, "语音合成失败：" + message(t));
		}
	}

	/** 保存音频并把音频作为附件交给连接器发送。 */
	private static ToolResult saveAndSend(ObjectStorageProvider storage, ModelGenerationResult result,
			Consumer<UsageIntf<?>> usage, String text, Consumer<String> fallbackText) {
		if (result == null || (!result.hasData() && (result.fileId == null || result.fileId.isEmpty()))) {
			return fallbackResult(fallbackText, text, "语音模型没有返回音频数据");
		}
		String audioId;
		if (result.isUrlBacked() && result.fileId != null && !result.fileId.isEmpty()) {
			audioId = result.fileId;
		} else {
			byte[] data = result.data();
			if (data == null || data.length == 0) {
				return fallbackResult(fallbackText, text, "语音模型没有返回音频数据");
			}
			try {
				audioId = storage.uploadIfNotExists(data, "." + normalizeFormat(result.format), usage);
			} catch (IOException ex) {
				return fallbackResult(fallbackText, text, "音频保存失败：" + message(ex));
			}
		}
		if (audioId == null || audioId.isEmpty()) {
			return fallbackResult(fallbackText, text, "音频存储没有返回音频 id");
		}
		return ToolResult.of("语音已提交发送。", new AudioContent(audioId));
	}

	/** 直接把文字发出去，并返回一条说明。 */
	private static CompletableFuture<ToolResult> fallback(Consumer<String> fallbackText, String text,
			String reason) {
		return CompletableFuture.completedFuture(fallbackResult(fallbackText, text, reason));
	}

	private static ToolResult fallbackResult(Consumer<String> fallbackText, String text, String reason) {
		boolean sent = false;
		if (fallbackText != null) {
			try {
				fallbackText.accept(text);
				sent = true;
			} catch (Throwable t) {
				System.err.println("[Voice] 文字兜底发送失败：" + message(t));
			}
		}
		String note = sent
				? "语音不可用（" + reason + "），已把这段话直接作为文字发出，用户能看到了，不用重试。"
				: "语音不可用（" + reason + "），文字兜底也没能发出，请改用发送工具把内容重新发一次。";
		return ToolResult.text(note);
	}

	/** 把模型返回的格式名归一化成常用音频扩展名。 */
	private static String normalizeFormat(String format) {
		String value = format == null ? "" : format.toLowerCase();
		if (value.contains("mpeg") || value.contains("mp3")) {
			return "mp3";
		}
		if (value.contains("wav")) {
			return "wav";
		}
		if (value.contains("ogg")) {
			return "ogg";
		}
		if (value.contains("m4a") || value.contains("mp4")) {
			return "m4a";
		}
		return "mp3";
	}

	/** 取异常链最内层的消息。 */
	private static String message(Throwable t) {
		Throwable current = t;
		while (current.getCause() != null && current.getCause() != current) {
			current = current.getCause();
		}
		String text = current.getMessage();
		return text == null || text.isEmpty() ? current.getClass().getSimpleName() : text;
	}
}
