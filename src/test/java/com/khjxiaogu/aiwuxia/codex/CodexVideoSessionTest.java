package com.khjxiaogu.aiwuxia.codex;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeoutException;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.chat.IncomingContent;
import com.khjxiaogu.aiwuxia.chat.IncomingMessage;
import com.khjxiaogu.aiwuxia.chat.NapcatAdapter;
import com.khjxiaogu.aiwuxia.chat.QqOfficialAdapter;
import com.khjxiaogu.aiwuxia.llm.ToolData;
import com.khjxiaogu.aiwuxia.llm.ToolResult;
import com.khjxiaogu.aiwuxia.mcp.CodexVideoMcp;
import com.khjxiaogu.aiwuxia.objectstorage.LocalStorage;

/** 离线自检，不访问 QQ、不调用真实模型。 */
public final class CodexVideoSessionTest {
    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            // 模拟 CLI 最终文本和长时间运行，验证输入不会被 shell 解释。
            String prompt = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
            if ("wait".equals(prompt)) {
                Thread.sleep(30000);
            }
            Files.write(Paths.get(args[0]), prompt.getBytes(StandardCharsets.UTF_8));
            return;
        }
        Path root = Files.createTempDirectory("video test 空格 ");
        try {
            Path work = Files.createDirectory(root.resolve("work"));
            Path answer = root.resolve("answer.txt");
            JsonObject settings = JsonParser.parseString("{\"model\":\"gpt-6-luna\",\"models\":[\"gpt-6-luna\"],"
                    + "\"launcher\":\"codex\",\"sandbox\":\"danger-full-access\",\"approval\":\"allow\","
                    + "\"networkAccess\":true,\"instructions\":\"ignored-extra\",\"shareAppServer\":true}").getAsJsonObject();
            CodexConfig config = CodexConfig.from(root.toFile(), settings);
            ProcessBuilder builder = CodexVideoSession.command(config, work, answer);
            List<String> command = builder.command();
            check("gpt-6.3-astra".equals(command.get(command.indexOf("--model") + 1)), "模型未固定为 Astra");
            check(!config.models.contains("gpt-6.3-astra") && "gpt-6-luna".equals(config.model), "不应修改原会话");
            check(work.toFile().equals(builder.directory()), "工作目录不一致");
            check(command.containsAll(Arrays.asList("--ephemeral", "--ignore-user-config", "--ignore-rules",
                    "--strict-config", "approval_policy='never'", "web_search='disabled'",
                    "permissions.video.network.enabled=false", "default_permissions='video'", "plugins", "hooks", "apps")),
                    "隔离配置缺失");
            String options = command.toString();
            check(options.contains("':minimal'='read',':workspace_roots'='write'")
                    && !options.contains("danger-full-access") && !options.contains("ignored-extra"), "继承了编程会话权限");
            testInput(root, config);
            testAdapters();
            String java = new File(System.getProperty("java.home"), "bin/java" + (File.separatorChar == '\\' ? ".exe" : "")).getPath();
            ProcessBuilder fake = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                    CodexVideoSessionTest.class.getName(), answer.toString());
            String prompt = "检查第 3 秒 & $PATH --model other";
            check(prompt.equals(CodexVideoSession.run(fake, answer, prompt, 10000)), "中文或特殊字符丢失");
            try {
                CodexVideoSession.run(fake, answer, "wait", 500);
                throw new AssertionError("应超时");
            } catch (TimeoutException expected) {
                // 正常
            }
            if (File.separatorChar == '/') {
                Files.createSymbolicLink(work.resolve("link"), answer);
            }
            CodexVideoSession.cleanup(work);
            check(!Files.exists(work) && Files.exists(answer), "临时目录清理越界");
        } finally {
            CodexVideoSession.cleanup(root);
        }
        check(!Files.exists(root), "临时文件残留");
        System.out.println("CodexVideoSessionTest OK");
    }

    private static void testInput(Path root, CodexConfig config) throws Exception {
        LocalStorage storage = new LocalStorage(root.resolve("storage").toFile());
        ToolData tool = new CodexVideoMcp().createTool(storage, config);
        check(tool.sessionOnly && !tool.hasUrlParams() && tool.isOptionalParam("prompt"), "工具输入面错误");
        String textId = storage.uploadIfNotExists("not video".getBytes(StandardCharsets.UTF_8), null);
        for (String id : Arrays.asList("", "../input.mp4", "file:///tmp/test", "https://example.org/test.mp4",
                "video-unknown", textId + ".mp4", textId + ".caption")) {
            ToolResult result = tool.tool.run("{\"video_id\":\"" + id + "\"}", null, null).get();
            check(!result.isSuccess(), "不应接受：" + id);
        }
    }

    private static void testAdapters() throws Exception {
        NapcatAdapter adapter = new NapcatAdapter("localhost:12345", null, null);
        QqOfficialAdapter official = new QqOfficialAdapter("test", "test");
        try {
            String url = "https://example.org/test.mp4";
            JsonObject event = JsonParser.parseString("{\"group_id\":\"42\",\"user_id\":\"1\",\"message\":["
                    + "{\"type\":\"video\",\"data\":{\"url\":\"" + url + "\"}}]}").getAsJsonObject();
            for (String method : Arrays.asList("parsePrivateMessage", "parseGroupMessage", "parseGroupMessage")) {
                Method parse = NapcatAdapter.class.getDeclaredMethod(method, JsonObject.class);
                parse.setAccessible(true);
                IncomingMessage msg = (IncomingMessage) parse.invoke(adapter, event);
                check(msg.getContents().size() == 1 && url.equals(((IncomingContent.VideoBlock)
                        msg.getContents().get(0)).getUrl()), "NapCat 应保留视频且不重复");
                if ("parseGroupMessage".equals(method)) {
                    event.add("raw", JsonParser.parseString("{\"elements\":[{\"videoElement\":{}}]}"));
                }
            }
            Method parse = QqOfficialAdapter.class.getDeclaredMethod("parseC2CEvent", JsonObject.class);
            parse.setAccessible(true);
            JsonObject qq = JsonParser.parseString("{\"author\":{\"user_openid\":\"123\"},\"attachments\":["
                    + "{\"content_type\":\"video/mp4\",\"url\":\"" + url + "\"}]}").getAsJsonObject();
            IncomingMessage msg = (IncomingMessage) parse.invoke(official, qq);
            check(url.equals(((IncomingContent.VideoBlock) msg.getContents().get(0)).getUrl()), "QQ 视频丢失");
        } finally {
            adapter.close();
            official.close();
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }
}
