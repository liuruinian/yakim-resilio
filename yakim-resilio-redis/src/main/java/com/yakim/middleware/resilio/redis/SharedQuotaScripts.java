package com.yakim.middleware.resilio.redis;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** 脚本正文从 classpath 读取，避免 Java 字符串拼接与 Lua 换行互相干扰。 */
final class SharedQuotaScripts {
    static final String EVALUATE = load("shared-quota-evaluate.lua");
    static final String PROJECT = load("shared-quota-project.lua");

    private SharedQuotaScripts() { }

    private static String load(String name) {
        try (InputStream in = SharedQuotaScripts.class.getResourceAsStream("/resilio/" + name)) {
            if (in == null) throw new IllegalStateException("缺少脚本资源 /resilio/" + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("读取脚本资源失败 /resilio/" + name, ex);
        }
    }

    /** 微秒等待转纳秒；超出范围时饱和，不抛异常污染准入路径。 */
    static long microsToNanos(long micros) {
        if (micros <= 0) return 0;
        return micros > Long.MAX_VALUE / 1_000L ? Long.MAX_VALUE : micros * 1_000L;
    }

    /** 解析脚本的 "code:value" 返回；形状不符一律视为不可用，不做猜测性恢复。 */
    static long[] parsePair(String raw) {
        if (raw == null) throw new SharedQuotaUnavailableException("EMPTY_SCRIPT_RESULT");
        int separator = raw.indexOf(':');
        if (separator <= 0 || separator == raw.length() - 1) {
            throw new SharedQuotaUnavailableException("MALFORMED_SCRIPT_RESULT: " + raw);
        }
        try {
            return new long[] {Long.parseLong(raw.substring(0, separator)),
                    Long.parseLong(raw.substring(separator + 1))};
        } catch (NumberFormatException ex) {
            throw new SharedQuotaUnavailableException("MALFORMED_SCRIPT_RESULT: " + raw, ex);
        }
    }
}
