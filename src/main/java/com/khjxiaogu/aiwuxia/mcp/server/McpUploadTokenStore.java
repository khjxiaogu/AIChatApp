package com.khjxiaogu.aiwuxia.mcp.server;

import java.security.SecureRandom;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 临时上传令牌表（只保存在内存里）。
 * <p>
 * 通过 MCP 工具 {@code mcp_upload_token} 签发：绑定签发的访问令牌与用户，仅用于
 * {@code /upload} 文件上传，有效期固定 6 小时；服务重启或进程退出即全部失效。
 * 同一用户可以并存多个令牌，互不影响。
 * </p>
 */
public final class McpUploadTokenStore {

    /** 临时令牌有效期：6 小时。 */
    public static final long TTL_MS = 6L * 60L * 60L * 1000L;
    /** 临时令牌前缀，便于识别。 */
    public static final String TOKEN_PREFIX = "mcp_up_";
    /** 每个用户同时保留的临时令牌上限：超出时淘汰最早过期的一个，避免内存被刷爆。 */
    private static final int MAX_TOKENS_PER_USER = 20;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private final Map<String, Entry> tokens = new ConcurrentHashMap<>();

    /** 一条临时令牌。 */
    public static final class Entry {
        /** 归属用户。 */
        public final String uid;
        /** 签发时使用的访问令牌（上传计费沿用它的身份与额度）。 */
        public final McpAccessTokenStore.Token token;
        /** 过期时间（毫秒时间戳）。 */
        public final long expiresAt;

        Entry(String uid, McpAccessTokenStore.Token token, long expiresAt) {
            this.uid = uid;
            this.token = token;
            this.expiresAt = expiresAt;
        }
    }

    /** 签发结果。 */
    public static final class Issued {
        /** 明文临时令牌（只返回一次）。 */
        public final String token;
        /** 过期时间（毫秒时间戳）。 */
        public final long expiresAt;

        Issued(String token, long expiresAt) {
            this.token = token;
            this.expiresAt = expiresAt;
        }
    }

    /**
     * 为一次 MCP 调用签发临时上传令牌。
     *
     * @param token 调用方的访问令牌
     * @return 签发明文与过期时间
     */
    public Issued issue(McpAccessTokenStore.Token token) {
        purgeExpired();
        String uid = token.getUid();
        trimUserTokens(uid);
        long expiresAt = System.currentTimeMillis() + TTL_MS;
        String plaintext = TOKEN_PREFIX + randomHex(32);
        tokens.put(plaintext, new Entry(uid, token, expiresAt));
        return new Issued(plaintext, expiresAt);
    }

    /** 同一用户的临时令牌超过上限时，淘汰最早过期的一个。 */
    private void trimUserTokens(String uid) {
        int count = 0;
        String oldestKey = null;
        long oldestExpires = Long.MAX_VALUE;
        for (Map.Entry<String, Entry> item : tokens.entrySet()) {
            if (!uid.equals(item.getValue().uid)) {
                continue;
            }
            count++;
            if (item.getValue().expiresAt < oldestExpires) {
                oldestExpires = item.getValue().expiresAt;
                oldestKey = item.getKey();
            }
        }
        if (count >= MAX_TOKENS_PER_USER && oldestKey != null) {
            tokens.remove(oldestKey);
        }
    }

    /**
     * 按明文查找仍然有效的临时令牌；过期条目会被顺手删除。
     *
     * @param plaintext 明文临时令牌
     * @return 令牌条目；不存在或已过期时返回 null
     */
    public Entry find(String plaintext) {
        if (plaintext == null || plaintext.isEmpty()) {
            return null;
        }
        Entry entry = tokens.get(plaintext);
        if (entry == null) {
            return null;
        }
        if (entry.expiresAt <= System.currentTimeMillis()) {
            tokens.remove(plaintext, entry);
            return null;
        }
        return entry;
    }

    /** 清掉已过期的临时令牌，返回清理条数。 */
    public int purgeExpired() {
        long now = System.currentTimeMillis();
        int removed = 0;
        for (Iterator<Map.Entry<String, Entry>> iterator = tokens.entrySet().iterator(); iterator.hasNext();) {
            Map.Entry<String, Entry> item = iterator.next();
            if (item.getValue().expiresAt <= now) {
                iterator.remove();
                removed++;
            }
        }
        return removed;
    }

    /** 当前保存的临时令牌数量（诊断用）。 */
    public int size() {
        return tokens.size();
    }

    private static String randomHex(int bytes) {
        byte[] data = new byte[bytes];
        RANDOM.nextBytes(data);
        char[] chars = new char[bytes * 2];
        for (int i = 0; i < bytes; i++) {
            int value = data[i] & 0xFF;
            chars[i * 2] = HEX[value >>> 4];
            chars[i * 2 + 1] = HEX[value & 0x0F];
        }
        return new String(chars);
    }
}
