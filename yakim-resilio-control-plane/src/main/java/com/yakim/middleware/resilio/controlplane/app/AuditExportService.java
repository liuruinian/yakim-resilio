package com.yakim.middleware.resilio.controlplane.app;

import com.yakim.middleware.resilio.controlplane.infrastructure.SecurityAuditMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

/**
 * 审计导出。刻意只导 CSV 文本，不做压缩包或异步任务：
 * 导出的东西会被拿去人工比对，格式越简单越不容易出错。
 */
public final class AuditExportService {
    /** 单次导出上限；再大就应该按时间段分批拉，而不是一次吐死内存。 */
    public static final int MAX_ROWS = 10_000;
    private static final int DEFAULT_WINDOW_DAYS = 7;

    private final SecurityAuditMapper mapper;

    public AuditExportService(SecurityAuditMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * @param since 起始时间；为空时取 {@code until} 前 7 天
     * @param until 结束时间；为空时取当前时间
     */
    public String export(Instant since, Instant until, int limit) {
        Instant end = until == null ? Instant.now() : until;
        Instant start = since == null ? end.minus(DEFAULT_WINDOW_DAYS, ChronoUnit.DAYS) : since;
        if (start.isAfter(end)) {
            throw new IllegalArgumentException("起始时间不能晚于结束时间");
        }
        int rows = Math.max(1, Math.min(limit, MAX_ROWS));

        StringBuilder csv = new StringBuilder(256 * 16).append(AuditCsv.header()).append('\n');
        for (Map<String, Object> row : mapper.exportSince(start, end, rows)) {
            csv.append(AuditCsv.line(instant(row.get("created_at")),
                    text(row, "actor"), text(row, "action"), text(row, "result"), text(row, "reason")))
                    .append('\n');
        }
        return csv.toString();
    }

    private static Instant instant(Object value) {
        if (value instanceof Timestamp timestamp) return timestamp.toInstant();
        if (value instanceof java.time.OffsetDateTime offset) return offset.toInstant();
        if (value instanceof Instant instant) return instant;
        return null;
    }

    private static String text(Map<String, Object> row, String column) {
        Object value = row.get(column);
        return value == null ? "" : value.toString();
    }
}
