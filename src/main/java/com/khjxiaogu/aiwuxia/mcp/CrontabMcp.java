package com.khjxiaogu.aiwuxia.mcp;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import com.khjxiaogu.aiwuxia.llm.ToolData;
import com.khjxiaogu.aiwuxia.llm.ToolProvider;
import com.khjxiaogu.aiwuxia.llm.ToolResult;
import com.khjxiaogu.aiwuxia.state.session.AISession;

/**
 * 定时 / 定期任务工具集。
 * <p>
 * 每个任务都有独立的任务 id：创建时返回，取消时按 id 操作，触发时也会把 id 写进上下文。
 * 任务支持两种模式：
 * </p>
 * <ul>
 *   <li>一次性：到 {@code alert_time} 触发一次后删除；</li>
 *   <li>定期：设置 {@code repeat_interval} 秒后每隔该间隔触发一次，任务保留直到被取消。</li>
 * </ul>
 */
public class CrontabMcp implements ToolProvider {
	/** 时间格式，同时也是 crontab.json 里 Date 的序列化格式。 */
	private static final String DATE_PATTERN = "yyyy-MM-dd HH:mm:ss";

	/** 定时任务触发回调：机器人 id、任务 id、任务内容。 */
	@FunctionalInterface
	public interface TriggerConsumer {
		void accept(String botId, String taskId, String description);
	}

	public static class TimedTodoManager {
	    private final List<TodoItem> items;
	    private final Gson gson;
	    private final File dataFile;
	    private final TriggerConsumer triggerConsumer;
	    private final ScheduledExecutorService scheduler;

	    private static class TodoItem {
	    	/** 任务 id，用于取消任务，创建时生成。 */
	    	String id;
	    	String botId;
	    	String description;
	        Date triggerTime;
	        /** 重复间隔秒数，<=0 表示只触发一次。 */
	        long intervalSeconds;

	        TodoItem(String id, String botId, String description, Date triggerTime, long intervalSeconds) {
				super();
				this.id = id;
				this.botId = botId;
				this.description = description;
				this.triggerTime = triggerTime;
				this.intervalSeconds = intervalSeconds;
			}

	        @Override
	        public String toString() {
	            return String.format("%s的待办[%s]: %s | 触发时间: %s%s", botId, id, description,
	                    new SimpleDateFormat(DATE_PATTERN).format(triggerTime),
	                    intervalSeconds > 0 ? " | 间隔: " + intervalSeconds + "秒" : "");
	        }
	    }

	    public TimedTodoManager(File storageFilePath, TriggerConsumer triggerConsumer) throws IOException {
	        this.triggerConsumer = triggerConsumer;
		this.dataFile = storageFilePath;
		File parentDir = dataFile.getParentFile();
		if (parentDir != null && !parentDir.exists()) {
		    parentDir.mkdirs();
		}
		this.gson = new GsonBuilder()
		        .setDateFormat(DATE_PATTERN)
		        .setPrettyPrinting()
		        .create();
		this.items = loadFromFile();
		normalizeLoadedItems();
		this.scheduler = Executors.newSingleThreadScheduledExecutor();
		startMonitor();
	    }

	    /**
	     * 从JSON文件加载待办列表
	     */
	    private List<TodoItem> loadFromFile() {
	        if (!dataFile.exists()) {
	            return new ArrayList<>();
	        }
	        try (Reader reader = new FileReader(dataFile)) {
	            Type type = new TypeToken<List<TodoItem>>() {}.getType();
	            List<TodoItem> list = gson.fromJson(reader, type);
	            return list != null ? list : new ArrayList<>();
	        } catch (Exception e) {
	            System.err.println("加载数据文件失败，将使用空列表: " + e.getMessage());
	            return new ArrayList<>();
	        }
	    }

	    /**
	     * 兼容旧版数据文件：旧任务没有 id / intervalSeconds 字段，这里补默认值并落盘。
	     */
	    private void normalizeLoadedItems() {
	        boolean changed = false;
	        Iterator<TodoItem> iterator = items.iterator();
	        while (iterator.hasNext()) {
	            TodoItem item = iterator.next();
	            if (item == null || item.triggerTime == null) {
	                // 损坏的条目直接丢弃，避免调度线程空指针
	                iterator.remove();
	                changed = true;
	                continue;
	            }
	            if (item.id == null || item.id.trim().isEmpty()) {
	                item.id = newTaskId();
	                changed = true;
	            }
	            if (item.intervalSeconds < 0) {
	                item.intervalSeconds = 0;
	                changed = true;
	            }
	        }
	        if (changed) {
	            saveToFile();
	        }
	    }

	    /** 生成一个不会与现有任务重复的任务 id。 */
	    private String newTaskId() {
	        while (true) {
	            String candidate = "cron-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
	            boolean exists = false;
	            for (TodoItem item : items) {
	                if (item != null && candidate.equals(item.id)) {
	                    exists = true;
	                    break;
	                }
	            }
	            if (!exists) {
	                return candidate;
	            }
	        }
	    }

	    /**
	     * 保存当前待办列表到JSON文件（线程安全，调用处需持有对象锁）
	     */
	    private void saveToFile() {
	        try (Writer writer = new FileWriter(dataFile)) {
	            gson.toJson(items, writer);
	        } catch (IOException e) {
	            System.err.println("保存待办数据失败: " + e.getMessage());
	        }
	    }

	    /**
	     * 添加一次性待办
	     * @param description 描述文本
	     * @param triggerTime 触发时间
	     * @return 任务 id；参数非法时返回 null
	     */
	    public synchronized String addTodo(String botId, String description, Date triggerTime) {
	        return addTodo(botId, description, triggerTime, 0);
	    }

	    /**
	     * 添加待办，intervalSeconds 大于 0 时为定期任务。
	     *
	     * @param botId           机器人 id
	     * @param description     描述文本
	     * @param triggerTime     首次触发时间
	     * @param intervalSeconds 重复间隔秒数，<=0 表示只触发一次
	     * @return 任务 id；参数非法时返回 null
	     */
	    public synchronized String addTodo(String botId, String description, Date triggerTime, long intervalSeconds) {
	        if (description == null || description.trim().isEmpty()) {
	            System.err.println("待办描述不能为空");
	            return null;
	        }
	        if (triggerTime == null) {
	            System.err.println("触发时间不能为空");
	            return null;
	        }
	        if (intervalSeconds < 0) {
	            intervalSeconds = 0;
	        }
	        String taskId = newTaskId();
	        TodoItem newItem = new TodoItem(taskId, botId, description, triggerTime, intervalSeconds);
	        items.add(newItem);
	        saveToFile();
	        System.out.println("已添加待办: " + newItem);
	        return taskId;
	    }

	    /**
	     * 取消当前机器人的一个任务。
	     *
	     * @param botId  机器人 id，只能取消自己的任务
	     * @param taskId 任务 id
	     * @return 找到并取消时为 true
	     */
	    public synchronized boolean cancelTodo(String botId, String taskId) {
	        if (taskId == null || taskId.trim().isEmpty()) {
	            return false;
	        }
	        String target = taskId.trim();
	        Iterator<TodoItem> iterator = items.iterator();
	        while (iterator.hasNext()) {
	            TodoItem item = iterator.next();
	            if (target.equals(item.id) && Objects.equals(item.botId, botId)) {
	                iterator.remove();
	                saveToFile();
	                System.out.println("已取消待办: " + item);
	                return true;
	            }
	        }
	        return false;
	    }

	    public synchronized List<TodoItem> getAllTodos() {
	        return new ArrayList<>(items);
	    }

	    private void checkAndTrigger() {
	        List<TodoItem> toTrigger = new ArrayList<>();
	        synchronized (this) {
	            // 找出所有已到期的待办（触发时间 <= 当前时间）
	            Date now = new Date();
	            Iterator<TodoItem> iterator = items.iterator();
	            while (iterator.hasNext()) {
	                TodoItem item = iterator.next();
	                if (!item.triggerTime.after(now)) { // 已到期
	                    toTrigger.add(item);
	                    if (item.intervalSeconds > 0) {
	                        // 定期任务：保留并按原有节奏计算下一次触发。
	                        // 若已经错过整轮（例如程序暂停过），只顺延到“现在 + 间隔”，不补触发历史轮次。
	                        long next = item.triggerTime.getTime() + item.intervalSeconds * 1000L;
	                        if (next <= now.getTime()) {
	                            next = now.getTime() + item.intervalSeconds * 1000L;
	                        }
	                        item.triggerTime = new Date(next);
	                    } else {
	                        iterator.remove();
	                    }
	                }
	            }
	            if (!toTrigger.isEmpty()) {
	                // 有触发项，保存更新后的列表
	                saveToFile();
	            }
	        }

	        // 在锁外触发回调，避免回调中可能的长时间操作影响其他待办检查
	        for (TodoItem item : toTrigger) {
	            try {
	                triggerConsumer.accept(item.botId, item.id, item.description);
	                System.out.println("待办已触发: " + item);
	            } catch (Exception e) {
	                System.err.println("触发待办回调时发生异常: " + e.getMessage());
	            }
	        }
	    }

	    private void startMonitor() {
		scheduler.scheduleAtFixedRate(this::checkAndTrigger, 0, 1, TimeUnit.SECONDS);
	    }

	    public void shutdown() {
		scheduler.shutdown();
		try {
		    if (!scheduler.awaitTermination(1, TimeUnit.SECONDS)) {
		        scheduler.shutdownNow();
		    }
		} catch (InterruptedException e) {
		    scheduler.shutdownNow();
		    Thread.currentThread().interrupt();
		}
		System.out.println("定时待办管理器已关闭");
	    }
	}
	static TimedTodoManager manager;
	/** 机器人 id → 会话，定时触发时通过该会话的工具管理器登记异步任务。 */
	static final Map<String, AISession> SESSIONS = new HashMap<>();
	static File savepath;
	private final String id;
	private final AISession session;

	public static void setPath(File path) {
		savepath = path;
	}

	public static void init() throws IOException {
		if (manager == null) {
			manager = new TimedTodoManager(savepath, (botId, taskId, str) -> {
				AISession target;
				synchronized (SESSIONS) {
					target = SESSIONS.get(botId);
				}
				if (target != null) {
					target.getToolCallManager().submitTask("timed_trigger", null,
							CompletableFuture.<ToolResult>completedFuture(
									ToolResult.text("定时任务[" + taskId + "]触发：" + str)));
				}
			});
		}
	}

	/**
	 * 创建定时触发工具集。
	 *
	 * @param id      机器人 id
	 * @param session 当前会话
	 * @throws IOException 初始化定时器失败
	 */
	public CrontabMcp(String id, AISession session) throws IOException {
		init();
		this.id = id;
		this.session = session;
		synchronized (SESSIONS) {
			SESSIONS.put(id, session);
		}
	}

	/** 注销一个会话的定时触发绑定。 */
	public static void unregister(String id, AISession session) {
		synchronized (SESSIONS) {
			// 这里是有意的引用比较：只有当前绑定的仍是同一个会话对象时才移除
			if (SESSIONS.get(id) == session) {
				SESSIONS.remove(id);
			}
		}
	}

	@Override
	public Collection<ToolData> getTools() {
		List<ToolData> tools = new ArrayList<>(2);
		tools.add(new ToolData.Builder("timed_trigger",
				"创建一个定时或定期触发器。默认到设定时间触发一次；设置 repeat_interval 后成为定期任务，"
						+ "每隔该秒数触发一次，直到被取消。")
				.putOptionalParam("alert_time",
						"首次触发时间，格式是 " + DATE_PATTERN + "，系统本地时间。设置重复间隔时可省略，"
								+ "省略时从现在起一个间隔后首次触发。",
						"触发时间")
				.putOptionalParam("repeat_interval",
						"重复间隔秒数，可选。设置大于0的整数后成为定期任务，每隔该秒数触发一次；省略或为0表示只触发一次。",
						"重复间隔(秒)")
				.putParam("note", "触发器事项，在触发时会写入到上下文，需要详细描述任务内容。", "事项").sessionOnly()
				.tool((data) -> {
					JsonObject jo;
					try {
						jo = JsonParser.parseString(data).getAsJsonObject();
					} catch (RuntimeException e) {
						return "参数格式错误";
					}
					String note = jo.has("note") && !jo.get("note").isJsonNull()
							? jo.get("note").getAsString() : null;
					if (note == null || note.trim().isEmpty()) {
						return "事项不能为空";
					}
					long interval = 0;
					if (jo.has("repeat_interval") && !jo.get("repeat_interval").isJsonNull()) {
						try {
							interval = Long.parseLong(jo.get("repeat_interval").getAsString().trim());
						} catch (RuntimeException e) {
							return "重复间隔格式错误，应为整数秒数";
						}
						if (interval < 0) {
							return "重复间隔不能为负数";
						}
					}
					Date firstTime = null;
					String alertTime = jo.has("alert_time") && !jo.get("alert_time").isJsonNull()
							? jo.get("alert_time").getAsString().trim() : "";
					if (!alertTime.isEmpty()) {
						try {
							firstTime = new SimpleDateFormat(DATE_PATTERN).parse(alertTime);
						} catch (ParseException e) {
							return "日期格式错误，应为 " + DATE_PATTERN;
						}
					}
					if (firstTime == null) {
						if (interval <= 0) {
							return "请至少提供触发时间(alert_time)或重复间隔(repeat_interval)";
						}
						firstTime = new Date(System.currentTimeMillis() + interval * 1000L);
					}
					String taskId = manager.addTodo(id, note, firstTime, interval);
					if (taskId == null) {
						return "任务创建失败";
					}
					String when = new SimpleDateFormat(DATE_PATTERN).format(firstTime);
					if (interval > 0) {
						return "定期任务已创建，任务id：" + taskId + "，重复间隔：" + interval + "秒，首次触发："
								+ when + "。可用 cancel_timed_task 取消。";
					}
					return "定时任务已创建，任务id：" + taskId + "，触发时间：" + when
							+ "。可用 cancel_timed_task 取消。";
				}).build());
		tools.add(new ToolData.Builder("cancel_timed_task",
				"取消一个尚未触发的定时或定期任务。需要提供创建任务时返回的任务id。")
				.putParam("task_id", "任务id，即创建定时/定期任务时返回的 id。", "任务id")
				.sessionOnly()
				.tool((data) -> {
					JsonObject jo;
					try {
						jo = JsonParser.parseString(data).getAsJsonObject();
					} catch (RuntimeException e) {
						return "参数格式错误";
					}
					String taskId = jo.has("task_id") && !jo.get("task_id").isJsonNull()
							? jo.get("task_id").getAsString().trim() : "";
					if (taskId.isEmpty()) {
						return "请提供任务id";
					}
					if (!manager.cancelTodo(id, taskId)) {
						return "任务不存在或不属于当前会话，任务id：" + taskId;
					}
					return "任务已取消，任务id：" + taskId;
				}).build());
		return tools;
	}

	/** 当前机器人 id。 */
	public String getId() {
		return id;
	}

	/** 当前会话。 */
	public AISession getSession() {
		return session;
	}
}
