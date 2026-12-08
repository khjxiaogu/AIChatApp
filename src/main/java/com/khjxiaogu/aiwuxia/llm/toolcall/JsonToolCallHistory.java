package com.khjxiaogu.aiwuxia.llm.toolcall;

import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.khjxiaogu.aiwuxia.llm.HistoryRequestBuilder;
import com.khjxiaogu.aiwuxia.llm.scheme.Choice.ToolCall;
import com.khjxiaogu.aiwuxia.state.history.message.ToolContent;

/**
 * OpenAI 兼容协议的历史写入实现：直接向请求体的 {@code messages} 数组追加消息。
 * <p>
 * DeepSeek、MiMo、SiliconFlow 等提供者共用该实现，避免各自重复拼装
 * {@code assistant(tool_calls)} 与 {@code tool} 消息。
 * </p>
 */
public class JsonToolCallHistory implements ToolCallHistory {

	private final JsonArray messages;

	/**
	 * @param messages 请求体中的 messages 数组
	 */
	public JsonToolCallHistory(JsonArray messages) {
		this.messages = messages;
	}

	@Override
	public void appendAssistantToolCalls(String reasonerText, List<ToolCall> toolCalls) {
		// 缺函数名的调用补占位名（MiMo 等接口要求 name 必填），保留调用与 tool 消息的配对
		List<ToolCall> repaired = HistoryRequestBuilder.repairedToolCalls(toolCalls);
		if ((reasonerText == null || reasonerText.isEmpty()) && repaired.isEmpty()) {
			return;
		}
		messages.add(HistoryRequestBuilder.createReasonerMessage(reasonerText == null ? "" : reasonerText,
				repaired.isEmpty() ? null : repaired));
	}

	@Override
	public void appendToolResult(ToolContent result) {
		// 调用被丢弃时结果也不能单独写进历史，否则会出现没有对应 tool_calls 的 tool 消息
		if (result == null || !hasToolCall(result.getToolId())) {
			return;
		}
		messages.add(HistoryRequestBuilder.createToolMessage(result));
	}

	private boolean hasToolCall(String toolCallId) {
		if (toolCallId == null) {
			return false;
		}
		for (JsonElement element : messages) {
			if (element == null || !element.isJsonObject()) {
				continue;
			}
			JsonElement calls = element.getAsJsonObject().get("tool_calls");
			if (calls == null || !calls.isJsonArray()) {
				continue;
			}
			for (JsonElement call : calls.getAsJsonArray()) {
				if (call == null || !call.isJsonObject()) {
					continue;
				}
				JsonElement id = call.getAsJsonObject().get("id");
				if (id != null && id.isJsonPrimitive() && toolCallId.equals(id.getAsString())) {
					return true;
				}
			}
		}
		return false;
	}
}
