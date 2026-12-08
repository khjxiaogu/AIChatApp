package com.khjxiaogu.aiwuxia.state.history.message;

/**
 * 「本轮触发了历史压缩」的显示标记。
 * <p>
 * 它只出现在历史记录的<b>显示内容</b>里，<b>不进入模型上下文</b>：应用在压缩触发时把它追加到本轮回复
 * 的开头（{@code addToContext == false}，见 {@code AIApplication#triggerHistoryCompaction}），用来告诉界面
 * “这轮把较早的对话挤出了上下文”，模型本身看不到它。
 * </p>
 * <p>
 * 是否展示由前端决定：
 * </p>
 * <ul>
 *   <li>标记是独立的内容类型 {@code compact}，{@link #toText()} 为空、{@link #isPlainText()} 为 {@code false}，
 *       因此只做“内容数组 → 纯文本”的前端（QQ 群、只渲染文本的页面）不会显示任何东西；</li>
 *   <li>想展示的前端按 {@code type == "compact"} 取 {@link #text} 自行渲染（目前是绘画页与自定义页）。</li>
 * </ul>
 */
public class CompactContent implements MessageContent {

	/** 内容类型标识。 */
	public static final String TYPE = "compact";

	/** 默认标记文字。 */
	public static final String DEFAULT_TEXT = "已压缩历史记录";

	/**
	 * 标记文字：前端直接展示或按自己的样式渲染，不会发给模型。
	 * <p>反序列化时可能为 null（旧数据或字段缺失），读取方回退到 {@link #DEFAULT_TEXT}。</p>
	 */
	public String text;

	public CompactContent() {
		super();
	}

	/**
	 * 使用指定标记文字构造。
	 *
	 * @param text 标记文字；null/空串表示用 {@link #DEFAULT_TEXT}
	 */
	public CompactContent(String text) {
		super();
		this.text = text == null || text.trim().isEmpty() ? DEFAULT_TEXT : text.trim();
	}

	/**
	 * 标记文字，永不为 null。
	 *
	 * @return 标记文字
	 */
	public String getText() {
		return text == null || text.trim().isEmpty() ? DEFAULT_TEXT : text;
	}

	/**
	 * 判断一组内容是否<b>只有压缩标记</b>、没有任何实际内容。
	 * <p>
	 * 用于把“只写了标记就中断”的记录当作空白记录处理（见
	 * {@code SessionWriteContext#close()}）：否则模型调用失败时会留下一条只有提示的空回复，
	 * 前端还会显示成一条空消息。空纯文本段（例如流式实现先推的空行）同样不算实际内容，
	 * 图片/音频/工具调用等其它内容一律算有内容。
	 * </p>
	 *
	 * @param contents 内容集合，可为 null
	 * @return 存在标记且没有其它实际内容时返回 {@code true}；其余情况（包括 {@code null}）返回 {@code false}
	 */
	public static boolean isOnlyMarkers(MessageContents contents) {
		if (contents == null) {
			return false;
		}
		boolean sawMarker = false;
		for (MessageContent content : contents) {
			if (content == null) {
				continue;
			}
			if (content instanceof CompactContent) {
				sawMarker = true;
				continue;
			}
			// 空纯文本段不算内容；其它任何类型都算有实际内容
			if (content.isPlainText() && content.toText().isEmpty()) {
				continue;
			}
			return false;
		}
		return sawMarker;
	}

	@Override
	public boolean isPlainText() {
		return false;
	}

	@Override
	public boolean isTextRepresentable() {
		return false;
	}

	/**
	 * 文本表示为空：纯文本前端因此不会显示这个标记。
	 *
	 * @return 空串
	 */
	@Override
	public String toText() {
		return "";
	}

	@Override
	public String getType() {
		return TYPE;
	}

	@Override
	public MessageContent copy() {
		return new CompactContent(getText());
	}

	@Override
	public String toString() {
		return "[" + getText() + "]";
	}
}
