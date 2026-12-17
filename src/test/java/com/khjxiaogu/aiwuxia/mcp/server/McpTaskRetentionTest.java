package com.khjxiaogu.aiwuxia.mcp.server;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gson.JsonObject;
import com.khjxiaogu.aiwuxia.llm.ToolData;
import com.khjxiaogu.aiwuxia.llm.ToolResult;
import com.khjxiaogu.aiwuxia.state.history.message.ImageContent;

/** 通过 MCP 工具调用验证任务结果重启恢复、用户隔离和过期行为。 */
public class McpTaskRetentionTest {
    private static final long DAY_MS = TimeUnit.HOURS.toMillis(24);
    private static final Pattern TASK_ID = Pattern.compile("task_id=([A-Za-z0-9]{4})");

    public static void main(String[] args) throws Exception {
        Path database = Files.createTempFile("mcp-task-retention", ".db");
        McpAccessTokenStore.Token owner = token("owner");
        String successfulId;
        String failedId;
        long completedAfter;
        long completedBefore;
        long oldCreatedAt = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1);
        try {
            try (McpFileRegistry files = McpFileRegistry.open(database.toFile())) {
                CompletableFuture<ToolResult> success = new CompletableFuture<>();
                CompletableFuture<ToolResult> failure = new CompletableFuture<>();
                McpToolRegistry tools = new McpToolRegistry();
                tools.register(asyncTool("test_success", success));
                tools.register(asyncTool("test_failure", failure));
                McpServer server = server(tools, files);
                successfulId = submit(server, owner, "test_success");
                failedId = submit(server, owner, "test_failure");
                completedAfter = System.currentTimeMillis();
                success.complete(ToolResult.of("生成成功", new ImageContent("https://example.test/result.png", "生成图")));
                failure.complete(ToolResult.failure("生成失败"));
                completedBefore = System.currentTimeMillis();
                check("生成成功".equals(resultText(call(server, owner, McpServer.TASK_RESULT_TOOL, successfulId))),
                        "完成后应能立即领取结果");
                files.registerUpload("owner", "legacy", "legacy", 1L, "image/png", "legacy.png", oldCreatedAt,
                        oldCreatedAt + TimeUnit.HOURS.toMillis(6));
            }

            try (McpFileRegistry files = McpFileRegistry.open(database.toFile())) {
                McpServer restarted = server(new McpToolRegistry(), files);
                check("生成成功".equals(resultText(call(restarted, owner, McpServer.TASK_RESULT_TOOL, successfulId))),
                        "已领取的成功结果应可在重启后重复领取");
                JsonObject failed = call(restarted, owner, McpServer.TASK_RESULT_TOOL, failedId);
                check(failed.get("isError").getAsBoolean() && "生成失败".equals(resultText(failed)),
                        "未领取的失败结果应在重启后保留错误状态和说明");
                check(resultText(call(restarted, token("other"), McpServer.TASK_RESULT_TOOL, successfulId))
                        .startsWith("任务不存在或已过期"), "其他用户不能读取结果");
                check(resultText(call(restarted, owner, McpServer.TASK_CANCEL_TOOL, successfulId))
                        .startsWith("任务已经结束"), "重启后仍应识别不可取消的已完成任务");

                String key = "1|owner|" + successfulId;
                ToolResult stored = files.findTaskResult(key, completedAfter + DAY_MS - 1);
                check(stored != null && stored.getAttachments().size() == 1, "满 24 小时前应能恢复结果和附件");
                ImageContent image = (ImageContent) stored.getAttachments().get(0);
                check("https://example.test/result.png".equals(image.getImageUrl()), "附件地址应可恢复");
                check(files.findTaskResult(key, completedBefore + DAY_MS) == null, "领取不应延长任务保留期");
                files.cleanupTaskResults(completedBefore + DAY_MS);
                check(!files.hasTaskResult(key, completedAfter), "过期结果应物理清除");

                check(files.getRetentionMs() == DAY_MS, "本地文件默认应保留 24 小时");
                check(files.list("owner", 1, completedAfter).get(0).expiresAt == oldCreatedAt + DAY_MS,
                        "升级后仍有效的旧默认文件应按 24 小时保留");
                long regeneratedAt = completedAfter + TimeUnit.HOURS.toMillis(1);
                files.registerGenerated("owner", "legacy", "legacy", 0L, null, null, regeneratedAt,
                        regeneratedAt + DAY_MS);
                check(files.list("owner", 1, regeneratedAt).get(0).expiresAt == regeneratedAt + DAY_MS,
                        "相同文件再次生成应获得完整保留期");
            }
        } finally {
            Files.deleteIfExists(database);
        }
        System.out.println("McpTaskRetentionTest: 全部用例通过");
    }

    private static McpServer server(McpToolRegistry tools, McpFileRegistry files) {
        return new McpServer(tools, null, null, null, null, null, files, null, null, null, "");
    }

    private static McpAccessTokenStore.Token token(String uid) {
        return new McpAccessTokenStore.Token(1L, uid, "", "", 0, 0, 0, true, 0L, null, null);
    }

    private static ToolData asyncTool(String name, CompletableFuture<ToolResult> result) {
        return new ToolData.Builder(name, "测试异步任务").async().tool((args, output, context) -> result).build();
    }

    private static String submit(McpServer server, McpAccessTokenStore.Token token, String tool) throws Exception {
        Matcher matcher = TASK_ID.matcher(resultText(call(server, token, tool, null)));
        check(matcher.find(), "提交任务应返回 task_id");
        return matcher.group(1);
    }

    private static JsonObject call(McpServer server, McpAccessTokenStore.Token token, String tool, String taskId)
            throws Exception {
        JsonObject params = new JsonObject();
        params.addProperty("name", tool);
        if (taskId != null) {
            JsonObject args = new JsonObject();
            args.addProperty("task_id", taskId);
            args.addProperty("immediate", true);
            params.add("arguments", args);
        }
        JsonObject request = new JsonObject();
        request.addProperty("jsonrpc", "2.0");
        request.addProperty("id", 1);
        request.addProperty("method", "tools/call");
        request.add("params", params);
        return server.handle(token, request, null);
    }

    private static String resultText(JsonObject result) {
        return result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
