package com.khjxiaogu.aiwuxia.mcp;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.llm.ToolData;
import com.khjxiaogu.aiwuxia.llm.ToolProvider;
import com.khjxiaogu.aiwuxia.llm.ToolResult;
import com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallPresenter;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModel;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelServiceMessages;
import com.khjxiaogu.aiwuxia.modelproxy.ModelGenerationResult;
import com.khjxiaogu.aiwuxia.modelproxy.ModelType;
import com.khjxiaogu.aiwuxia.multimedia.LocalVoiceMultimediaApi;
import com.khjxiaogu.aiwuxia.multimedia.MultimediaApi;
import com.khjxiaogu.aiwuxia.objectstorage.ObjectStorageProvider;
import com.khjxiaogu.aiwuxia.state.history.message.AudioContent;
import com.khjxiaogu.aiwuxia.state.history.message.MutableMessageContents;
import com.khjxiaogu.aiwuxia.utils.JsonConfig;
import com.khjxiaogu.aiwuxia.voice.VoiceModelHandler;

/**
 * 本地语音合成的 MCP 工具。
 * <p>
 * 只依赖本地语音模型与本地存储，暴露两个工具：
 * </p>
 * <ul>
 *   <li>{@code list_voice_speakers}：列出本地语音配置中的全部可用说话人；</li>
 *   <li>{@code generate_voice}：输入角色名称与话语内容，先经过 {@code VoiceTagger}
 *       分句与情感标注，再调用本地语音模型合成，最后把音频写入 MCP 统一本地存储并返回音频 id。</li>
 * </ul>
 * <p>
 * 音频 id 由音频内容哈希 + 扩展名组成：结果文本给模型看的是短 id，{@link AudioContent} 里仍是
 * 完整 id，生成结果以
 * {@link AudioContent} 放进工具结果内容；
 * MCP 服务端会把其中的 id 统一转换成 {@code /aichat/mcp/media?file_id=...} 访问入口。
 * </p>
 */
public final class LocalVoiceMcp implements ToolProvider {

	/** 工具名：列出可用说话人。 */
	public static final String TOOL_LIST_SPEAKERS = "list_voice_speakers";
	/** 工具名：生成语音。 */
	public static final String TOOL_GENERATE_VOICE = "generate_voice";

	/** 音频存储。 */
	private final ObjectStorageProvider storage;

	/**
	 * 创建本地语音 MCP 模块。
	 *
	 * @param storage MCP 统一本地存储（通常是 {@code save/mcp_files}），可为 null
	 */
	public LocalVoiceMcp(ObjectStorageProvider storage) {
		this.storage = storage;
	}

	@Override
	public Collection<ToolData> getTools() {
		return create(storage);
	}

	/**
	 * 创建本地语音 MCP 工具列表。
	 *
	 * @param storage MCP 统一本地存储（通常是 {@code save/mcp_files}），可为 null
	 * @return 工具列表
	 */
	public static List<ToolData> create(ObjectStorageProvider storage) {
		List<ToolData> tools = new ArrayList<>();
		tools.add(listSpeakers());
		tools.add(generateVoice(storage));
		return tools;
	}

	/**
	 * 以通用多媒体 API 的形式提供本地语音合成。
	 * <p>
	 * 复用 {@link #generateVoice} 的现有工具实现，不改变原方法；提示词作为朗读文本，
	 * 可选参数 {@code role} 指定说话人，输出音频附件 + 提示词。
	 * </p>
	 *
	 * @param storage 音频存储
	 * @return 通用多媒体 API
	 */
	public static MultimediaApi createMultimediaApi(ObjectStorageProvider storage) {
		return new LocalVoiceMultimediaApi(storage);
	}

	/**
	 * 获取所有可用说话人的工具。
	 *
	 * @return 工具定义
	 */
	public static ToolData listSpeakers() {
		return new ToolData.Builder(TOOL_LIST_SPEAKERS,
				"获取当前可用的语音说话人（角色）列表。生成语音前可先调用本工具查看角色名称。")
				.presenter(ToolCallPresenter.ofBrief(call -> "获取语音说话人"))
				.tool((data, output, manager) -> {
					List<String> speakers = VoiceModelHandler.listLocalSpeakers();
					if (speakers.isEmpty()) {
						return CompletableFuture.completedFuture(ToolResult.text("本地语音当前没有可用的说话人。"));
					}
					return CompletableFuture.completedFuture(
							ToolResult.text("可用说话人：\n" + String.join("\n", speakers)));
				}).build();
	}

	/**
	 * 生成语音的工具：输入角色名称与话语内容，经过 VoiceTagger 后交给本地语音模型合成，
	 * 并把音频保存到传入的本地存储。
	 * <p>
	 * 可选的 {@code context}（上下文）与 {@code guidance}（朗读指导）会作为独立字段
	 * 传给语音 API，由后端按需采用：本地语音后端把它们拼进分句与情感标注的提示词，
	 * 只影响切分与语气，不会被朗读；不支持的后端直接忽略。
	 * </p>
	 *
	 * @param storage 音频存储，可为 null（此时只生成不保存，直接返回错误）
	 * @return 工具定义
	 */
	public static ToolData generateVoice(ObjectStorageProvider storage) {
		return new ToolData.Builder(TOOL_GENERATE_VOICE,
				"根据角色名称和话语内容生成角色语音。输入说话人名称与要朗读的文本，返回可直接播放的语音。在话语内容中可以使用（情绪和语速）进行导演，话语中所有括号的内容将不会被朗读。"
						+ "可选传入上下文 context 与朗读指导 guidance：它们只作为分句与情感标注的参考，不会被朗读。")
				.putParam("role", "说话人（角色）名称，可从 list_voice_speakers 获取。", "角色名称")
				.putParam("text", "要朗读的话语内容与指导。", "话语内容")
				.putOptionalParam("context",
						"角色话语的上下文（前情、场景、对话背景等），可选。作为独立字段交给语音 API，"
								+ "只影响分句与语气判断，不会朗读；缺省时忽略。",
						"上下文")
				.putOptionalParam("guidance",
						"朗读指导（语气、表演风格等），可选。尽可能通过在朗读内容中每句添加（）指导，本指导只影响全文基调，不能用于对其中的特定句子指导。"
								+ "只影响分句与语气判断，不会朗读；缺省时忽略。",
						"指导")
				.presenter(ToolCallPresenter.ofArgument("生成语音", "text"))
				.tool((data, output, manager) -> {
					String role;
					String text;
					String context;
					String guidance;
					try {
						JsonObject json = JsonParser.parseString(data).getAsJsonObject();
						role = JsonConfig.getTrimmed(json, "role");
						text = JsonConfig.getTrimmed(json, "text");
						context = JsonConfig.getTrimmed(json, "context");
						guidance = JsonConfig.getTrimmed(json, "guidance");
					} catch (Throwable ex) {
						return CompletableFuture.completedFuture(ToolResult.text("参数格式错误：需要 JSON 对象。"));
					}
					if (role.isEmpty()) {
						return CompletableFuture.completedFuture(ToolResult.text("参数错误：缺少角色名称 role。"));
					}
					if (text.isEmpty()) {
						return CompletableFuture.completedFuture(ToolResult.text("参数错误：缺少话语内容 text。"));
					}
					if (!LocalModel.hasOnlineService(ModelType.AUDIO)) {
						return CompletableFuture
								.completedFuture(ToolResult.failure(LocalModelServiceMessages.AUDIO_UNAVAILABLE));
					}
					if (storage == null) {
						return CompletableFuture.completedFuture(ToolResult.failure("本地语音存储不可用，无法保存生成的音频。"));
					}
					Consumer<UsageIntf<?>> usage = output == null ? null : u -> output.addUsage(u);
					try {
						return VoiceModelHandler
								.generateLocalAudio(role, text, context, guidance, UUID.randomUUID().toString(), usage)
								.thenApply(result -> saveAndBuildResult(storage, result, usage))
								.exceptionally(ex -> ToolResult.failure("语音生成失败：" + rootMessage(ex)));
					} catch (Throwable ex) {
						return CompletableFuture.completedFuture(ToolResult.failure("语音生成失败：" + rootMessage(ex)));
					}
				}).build();
	}

	/** 保存音频并构造工具结果。 */
	private static ToolResult saveAndBuildResult(ObjectStorageProvider storage, ModelGenerationResult result,
			Consumer<UsageIntf<?>> usage) {
		if (result == null || !result.hasData()) {
			return ToolResult.failure("语音生成失败：本地语音模型没有返回音频数据。");
		}
		String format = normalizeFormat(result.format);
		String audioId;
		if (result.isUrlBacked()) {
			// 本地模型把音频放进了对象存储：直接用它的 48 位 id，音频不再落到服务器存储
			audioId = result.fileId;
		} else {
			byte[] data = result.data();
			if (data == null || data.length == 0) {
				return ToolResult.failure("语音生成失败：本地语音模型没有返回音频数据。");
			}
			try {
				// 按内容寻址写入对象存储，返回完整 id（程序内部流转用）
				audioId = storage.uploadIfNotExists(data, "." + format, usage);
			} catch (IOException ex) {
				ex.printStackTrace();
				return ToolResult.text("语音保存失败：" + rootMessage(ex));
			}
		}
		if (audioId == null || audioId.isEmpty()) {
			return ToolResult.text("语音保存失败：对象存储没有返回音频 id。");
		}
		MutableMessageContents content = new MutableMessageContents();
		content.append("语音生成成功。");
		content.addRaw(new AudioContent(audioId));
		return ToolResult.content(content);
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
		if (value.contains("flac")) {
			return "flac";
		}
		return "mp3";
	}

	/** 取最内层异常的可读信息。 */
	private static String rootMessage(Throwable ex) {
		if (ex == null) {
			return "未知错误";
		}
		Throwable cause = ex;
		while (cause.getCause() != null && cause.getCause() != cause) {
			cause = cause.getCause();
		}
		String message = cause.getMessage();
		return message == null || message.trim().isEmpty() ? cause.getClass().getSimpleName() : message;
	}
}
