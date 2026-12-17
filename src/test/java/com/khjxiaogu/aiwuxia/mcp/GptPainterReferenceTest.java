package com.khjxiaogu.aiwuxia.mcp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import com.google.gson.JsonObject;
import com.khjxiaogu.aiwuxia.llm.ToolData;
import com.khjxiaogu.aiwuxia.llm.ToolJob;
import com.khjxiaogu.aiwuxia.llm.ToolResult;
import com.khjxiaogu.aiwuxia.llm.scheme.Choice.ToolCall;
import com.khjxiaogu.aiwuxia.llm.scheme.Choice.ToolFunction;
import com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallDisplay;
import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallManager;
import com.khjxiaogu.aiwuxia.llm.toolcall.UrlFileResolver;
import com.khjxiaogu.aiwuxia.objectstorage.LocalStorage;
import com.khjxiaogu.aiwuxia.utils.ToolProgress;
import com.khjxiaogu.aiwuxia.vision.GptImageGenerator;

/** 离线验证绘画助手自行选图，使用单字节标记区分图片，不访问真实模型。 */
public class GptPainterReferenceTest {
	private static final String PROMPT = "水彩插画，阿澄在读信。";
	private static final byte[] UPLOAD = { 2 };

	public static void main(String[] args) throws Exception {
		Path dir = Files.createTempDirectory("gpt-painter-");
		LocalStorage storage = new LocalStorage(dir.toFile());
		String id = storage.uploadIfNotExists(UPLOAD, null);
		try {
			Map<String, String> refs = new LinkedHashMap<>();
			refs.put("阿澄-常服", "data:image/png;base64,AQ==");
			refs.put("阿澄-校服", "data:image/png;base64,Aw==");
			RecordingGenerator generator = new RecordingGenerator();
			ToolCallManager manager = new ToolCallManager().setFileResolver(new UrlFileResolver(storage, false));
			manager.registerTools(GptImageMcp.createPainter(generator, storage, refs), 5);
			ToolData tool = manager.getTools().get(GptImageMcp.TOOL_NAME);
			String help = tool.description + tool.params;
			check(!help.contains("阿澄") && !help.contains("data:"), help);

			check(call(manager, tool, null).isSuccess() && generator.order.equals(""), "未选图时应直接文生图");
			check(call(manager, tool, "阿澄-校服").isSuccess() && generator.order.equals("3"), "仅使用指定内置图");
			check(call(manager, tool, "阿澄-校服," + id + ",阿澄-常服").isSuccess()
					&& generator.order.equals("321"), "混合参考图须保持传入顺序");
			check(!call(manager, tool, "未配置的图片").isSuccess(), "未知名称应提示错误");
			check(generator.calls == 3, "参考图无效时不应发起生成");
			checkTiming(manager, tool, generator, null, null, 90_000L);
			checkTiming(manager, tool, generator, "quality", id + ",阿澄-常服", 90_000L);
			checkTiming(manager, tool, generator, "fast", id + ",阿澄-常服", 30_000L);
			System.out.println("GptPainterReferenceTest: 全部用例通过");
		} finally {
			storage.delete(id);
			Files.delete(dir);
		}
	}

	private static ToolResult call(ToolCallManager manager, ToolData tool, String reference) throws Exception {
		JsonObject params = new JsonObject();
		params.addProperty("prompt", PROMPT);
		if (reference != null)
			params.addProperty("reference", reference);
		String args = manager.resolveToolArguments(tool, params.toString());
		return tool.tool.run(args, null, null).get(5, TimeUnit.SECONDS);
	}

	private static void checkTiming(ToolCallManager manager, ToolData tool, RecordingGenerator generator,
			String speed, String refs, long expected) throws Exception {
		JsonObject params = new JsonObject();
		params.addProperty("prompt", PROMPT);
		if (speed != null)
			params.addProperty("speed", speed);
		if (refs != null)
			params.addProperty("reference", refs);
		ToolCallDisplay display = manager.displayFor(new ToolCall(0, "image", new ToolFunction(tool.name, params.toString())));
		String detail = display.getContent().toText();
		check(display.getBrief().contains(refs == null ? "文生图" : "图生图")
				&& display.getBrief().contains(expected == 30_000L ? "速度优先" : "质量优先"), display.getBrief());
		check(detail.contains("画质 low") && detail.contains(PROMPT) && !detail.contains("data:"), detail);
		if (refs != null)
			check(detail.contains("图1  用户参考图\n图2  阿澄-常服") && !detail.contains("阿澄-校服"), detail);

		generator.started = new CountDownLatch(1);
		generator.resume = new CountDownLatch(1);
		String args = manager.resolveToolArguments(tool, params.toString());
		ToolJob<ToolResult> job = ToolJob.of(tool.tool.run(args, null, null));
		try {
			check(generator.started.await(5, TimeUnit.SECONDS), "模拟生图未开始");
			ToolProgress progress = job.getLastProgress();
			check(progress.getEtaMs() == expected && progress.getProgress() == null, "生图阶段只上报 ETA");
		} finally {
			generator.resume.countDown();
		}
		check(job.get(5, TimeUnit.SECONDS).isSuccess() && job.getLastProgress().getEtaMs() == expected,
				"保存阶段应保留 ETA");
	}

	private static final class RecordingGenerator extends GptImageGenerator {
		CountDownLatch started, resume;
		int calls;
		String order;

		RecordingGenerator() {
			super(new Properties());
		}

		@Override
		public Result generate(String prompt, Options options, Consumer<UsageIntf<?>> usage) {
			return edit(Collections.emptyList(), null, prompt, options, usage);
		}

		@Override
		public Result edit(List<InputImage> images, byte[] mask, String prompt, Options options,
				Consumer<UsageIntf<?>> usage) {
			calls++;
			if (started != null) {
				started.countDown();
				try {
					check(resume.await(10, TimeUnit.SECONDS), "等待进度检查超时");
				} catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
					throw new AssertionError(ex);
				}
			}
			check(PROMPT.equals(prompt) && "low".equals(options.quality), "应保留主助手提示词和默认画质");
			order = "";
			for (InputImage image : images)
				order += image.data[0];
			return new Result(Collections.singletonList(new ImageResult(UPLOAD, null)), null);
		}
	}

	private static void check(boolean condition, String message) {
		if (!condition)
			throw new AssertionError(message);
	}
}
