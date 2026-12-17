package com.khjxiaogu.aiwuxia.codex;

import java.io.StringWriter;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

/** 直接模拟 app-server 的通知与请求，不启动 Codex、不发送 QQ 消息。 */
public final class CodexApprovalRoutingTest {
    private static final String PRIVATE = "qq:botA:private:openid-a";
    private static final String OTHER = "qq:botB:private:openid-b";
    private static final String GROUP = "qq:botA:group";
    private static final String COMMAND = "item/commandExecution/requestApproval";

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("codex-approval-test");
        try {
            JsonObject options = new JsonObject();
            options.addProperty("data", root.toString());
            options.addProperty("approval", "ask");
            options.addProperty("aiReview", true);
            options.addProperty("exposeUserSessions", true);
            String threads = "{'owners':{'" + PRIVATE + "':'other','" + OTHER + "':'other'},"
                    + "'threads':{'main':{'owner':'" + PRIVATE + "'},'other':{'owner':'" + OTHER
                    + "'},'group':{'owner':'" + GROUP + "'}}}";
            Files.write(root.resolve("threads.json"), threads.getBytes(StandardCharsets.UTF_8));
            try (CodexService service = new CodexService(CodexConfig.from(root.toFile(), options))) {
                run(service);
            }
        } finally {
            Files.deleteIfExists(root.resolve("threads.json"));
            Files.delete(root);
        }
        System.out.println("CodexApprovalRoutingTest OK");
    }

    private static void run(CodexService service) throws Exception {
        CodexProcess process = (CodexProcess) field(CodexService.class, "process").get(service);
        CodexProcess.Listener events = (CodexProcess.Listener) field(CodexProcess.class, "listener").get(process);
        StringWriter replies = new StringWriter();
        field(CodexProcess.class, "stdin").set(process, replies);
        BlockingQueue<CodexApprovalBridge.Notice> a = new LinkedBlockingQueue<>();
        BlockingQueue<CodexApprovalBridge.Notice> b = new LinkedBlockingQueue<>();
        BlockingQueue<CodexReviewHandler.Notice> reviews = new LinkedBlockingQueue<>();
        service.setOwnerApprovalBridge(PRIVATE, a::add);
        service.setOwnerReviewHandler(PRIVATE, reviews::add);
        service.setOwnerApprovalBridge(OTHER, b::add);
        service.setOwnerAdmins(OTHER, Arrays.asList("admin-b", "backup-b"));
        service.setOwnerApprovalBridge(GROUP, a::add);
        check(service.ownerModelInfo(PRIVATE).get("thread_id").getAsString().isEmpty(), "载入了归属错误的默认线程");
        check("other".equals(service.ownerModelInfo(OTHER).get("thread_id").getAsString()), "正常默认线程丢失");

        events.onNotification("thread/started", json("{'thread':{'id':'child','parentThreadId':'main'}}"));
        events.onNotification("thread/started", json("{'thread':{'id':'nested','source':"
                + "{'subAgent':{'thread_spawn':{'parent_thread_id':'child'}}}}}"));
        events.onServerRequest(new JsonPrimitive(1), COMMAND, json("{'threadId':'nested','command':'test'}"));
        CodexReviewHandler.Notice review = take(reviews);
        check(PRIVATE.equals(review.owner) && "main".equals(review.threadId), "未交给原私聊预审");
        check(!service.reviewApproval(OTHER, review.taskId, "approve", "").get("ok").getAsBoolean(), "跨会话预审");
        check(service.reviewApproval(PRIVATE, review.taskId, "ask_user", "").get("ok").getAsBoolean(), "转人工失败");
        CodexApprovalBridge.Notice approval = take(a);
        check("openid-a".equals(approval.adminId) && approval.detail.contains("nested"), "未默认交给私聊本人");
        check(b.isEmpty() && replies.toString().isEmpty(), "串发或提前回包");
        check(!service.answerApproval("botB", "openid-a", "1", approval.taskId), "错误机器人可审批");
        check(!service.answerApproval("botA", "openid-b", "1", approval.taskId), "错误用户可审批");
        check(service.answerApproval("botA", "openid-a", "1", approval.taskId), "本人审批未生效");
        check(!service.answerApproval("botA", "openid-a", "1", approval.taskId), "审批被重复消费");
        checkReply(replies, 1, "accept");

        events.onNotification("item/completed", json("{'threadId':'other','item':{'type':'collabAgentToolCall',"
                + "'tool':'spawnAgent','status':'completed','senderThreadId':'other','receiverThreadIds':['worker']}}"));
        events.onServerRequest(new JsonPrimitive(2), "item/fileChange/requestApproval", json("{'threadId':'worker'}"));
        check(take(b).adminIds.equals(Arrays.asList("admin-b", "backup-b")), "指定管理员被私聊本人覆盖");
        check(service.answerApproval("botB", "backup-b", "3"), "私聊数字答复未命中");
        checkReply(replies, 2, "decline");

        events.onNotification("thread/started", json("{'thread':{'id':'fork','forkedFromId':'main'}}"));
        events.onServerRequest(new JsonPrimitive(3), COMMAND, json("{'threadId':'fork'}"));
        checkReply(replies, 3, "decline");
        events.onServerRequest(new JsonPrimitive(4), COMMAND, json("{'threadId':'group'}"));
        checkReply(replies, 4, "decline");
        check(reviews.isEmpty() && a.isEmpty() && b.isEmpty(), "无归属或无管理员的审批被错误推送");

        events.onServerRequest(new JsonPrimitive(5), COMMAND, json("{'threadId':'main'}"));
        service.escalateReview(take(reviews).taskId, "test");
        take(a);
        events.onNotification("serverRequest/resolved", json("{'threadId':'main','requestId':5}"));
        check(!service.answerApproval("botA", "openid-a", "1"), "已处理的任务仍可审批");
        check(replies.toString().isEmpty(), "已处理的任务重复回包");

        // 多代理 v2 可只在父线程发 subAgentActivity，无 thread/started 或 spawnAgent。
        service.setOwnerModel(PRIVATE, "gpt-6.3-astra");
        events.onNotification("item/started", json("{'threadId':'main','item':{'type':'subAgentActivity',"
                + "'kind':'started','agentThreadId':'agent-v2','model':'gpt-6.3-astra'}}"));
        events.onNotification("item/completed", json("{'threadId':'agent-v2','item':{'type':'subAgentActivity',"
                + "'kind':'started','agentThreadId':'agent-v2-nested'}}"));
        events.onNotification("item/completed", json("{'threadId':'other','item':{'type':'subAgentActivity',"
                + "'kind':'interacted','agentThreadId':'agent-v2-nested'}}"));
        events.onServerRequest(new JsonPrimitive(7), COMMAND,
                json("{'threadId':'agent-v2-nested','turnId':'child-turn','command':'test-astra'}"));
        check(replies.toString().isEmpty(), "Astra 子代理审批在预审前已被拒绝");
        CodexReviewHandler.Notice astra = take(reviews);
        check(PRIVATE.equals(astra.owner) && "main".equals(astra.threadId), "Astra 预审归属错误");
        service.reviewApproval(PRIVATE, astra.taskId, "ask_user", "test");
        CodexApprovalBridge.Notice asked = take(a);
        check(b.isEmpty() && "openid-a".equals(asked.adminId), "Astra 转人工串发");
        check(service.answerApproval("botA", "openid-a", "1", asked.taskId), "Astra 审批未送达");
        checkReply(replies, 7, "accept");
        events.onNotification("item/completed", json("{'threadId':'main','item':{'type':'subAgentActivity',"
                + "'kind':'interacted','agentThreadId':'unrelated'}}"));
        events.onServerRequest(new JsonPrimitive(8), COMMAND, json("{'threadId':'unrelated'}"));
        checkReply(replies, 8, "decline");

        // 模拟重启后没有收到子线程 started 通知。读线程需仍可接收 thread/read 的回复。
        field(CodexProcess.class, "process").set(process, new Process() {
            public boolean isAlive() { return true; }
            public OutputStream getOutputStream() { return null; }
            public InputStream getInputStream() { return null; }
            public InputStream getErrorStream() { return null; }
            public int waitFor() { return 0; }
            public int exitValue() { return 0; }
            public void destroy() {}
        });
        field(CodexProcess.class, "ready").set(process, true);
        check(!service.attach(PRIVATE, "other").get("ok").getAsBoolean(), "不应接管另一个会话的线程");
        BlockingQueue<String> requests = new LinkedBlockingQueue<>();
        field(CodexProcess.class, "stdin").set(process, new StringWriter() {
            @Override public void flush() {
                requests.add(toString());
                getBuffer().setLength(0);
            }
        });
        events.onServerRequest(new JsonPrimitive(6), COMMAND, json("{'threadId':'resumed'}"));
        JsonObject query = json(take(requests));
        check("thread/read".equals(query.get("method").getAsString())
                && !query.getAsJsonObject("params").get("includeTurns").getAsBoolean(), "只应读取线程元信息");
        java.lang.reflect.Method dispatch = CodexProcess.class.getDeclaredMethod("dispatch", JsonObject.class);
        dispatch.setAccessible(true);
        dispatch.invoke(process, json("{'id':" + query.get("id")
                + ",'result':{'thread':{'id':'resumed','parentThreadId':'main'}}}"));
        check("main".equals(take(reviews).threadId), "恢复子线程后审批未路由给主会话");
        events.onNotification("serverRequest/resolved", json("{'threadId':'resumed','requestId':6}"));
        check(requests.isEmpty(), "恢复线程重复回包");

        events.onServerRequest(new JsonPrimitive(9), COMMAND, json("{'threadId':'cancelled'}"));
        events.onNotification("serverRequest/resolved", json("{'threadId':'cancelled','requestId':9}"));
        events.onServerRequest(new JsonPrimitive(10), COMMAND, json("{'threadId':'early'}"));
        events.onNotification("serverRequest/resolved", json("{'threadId':'early','requestId':'10'}"));
        events.onNotification("item/completed", json("{'threadId':'main','item':{'type':'subAgentActivity',"
                + "'kind':'started','agentThreadId':'early'}}"));
        CodexReviewHandler.Notice early = take(reviews);
        check(early.detail.contains("early") && requests.isEmpty(), "乱序通知未正确关联，或已撤销请求仍触发查询");
        service.reviewApproval(PRIVATE, early.taskId, "reject", "test");
        JsonObject reply = json(take(requests));
        check(reply.get("id").getAsInt() == 10 && "decline".equals(reply.getAsJsonObject("result")
                .get("decision").getAsString()), "乱序审批回包错误");
    }

    private static <T> T take(BlockingQueue<T> queue) throws Exception {
        T value = queue.poll(2, TimeUnit.SECONDS);
        check(value != null, "未收到审批通知");
        return value;
    }

    private static Field field(Class<?> type, String name) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static JsonObject json(String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }

    private static void checkReply(StringWriter output, int id, String decision) {
        JsonObject reply = json(output.toString());
        check(reply.get("id").getAsInt() == id && decision.equals(reply.getAsJsonObject("result")
                .get("decision").getAsString()), "回包错误 " + reply);
        output.getBuffer().setLength(0);
    }

    private static void check(boolean value, String message) {
        if (!value) {
            throw new AssertionError(message);
        }
    }
}
