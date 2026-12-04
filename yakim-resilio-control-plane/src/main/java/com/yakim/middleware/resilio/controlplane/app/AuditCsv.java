package com.yakim.middleware.resilio.controlplane.app;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * 审计导出的 CSV 编码。
 * <p>
 * 两件事必须做，否则导出的文件是攻击面：
 * <ol>
 *   <li><b>CSV 注入</b>：以 {@code = + - @} 或制表/回车开头的单元格会被 Excel 当公式执行。
 *       审计里的 actor、reason 都来自外部输入，必须加前缀单引号中和。</li>
 *   <li><b>RFC 4180 引号</b>：含逗号、双引号或换行的值要用双引号包裹，内部双引号翻倍。</li>
 * </ol>
 * 顺序不能反：先去引号包裹再判断注入前缀，会让 {@code "=1+1"} 绕过检测。
 */
public final class AuditCsv {
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX").withZone(ZoneOffset.UTC);

    private AuditCsv() { }

    public static String header() {
        return "createdAt,actor,action,result,reason";
    }

    public static String line(Instant createdAt, String actor, String action, String result, String reason) {
        return String.join(",",
                escape(createdAt == null ? "" : TIME.format(createdAt)),
                escape(actor),
                escape(action),
                escape(result),
                escape(reason));
    }

    /** 先中和注入前缀，再按需加引号——顺序反了就是绕过。公开以便直接测这个安全临界点。 */
    public static String escape(String value) {
        String text = value == null ? "" : value;
        if (!text.isEmpty() && isFormulaTrigger(text.charAt(0))) {
            text = "'" + text;
        }
        if (text.indexOf(',') >= 0 || text.indexOf('"') >= 0 || text.indexOf('\n') >= 0
                || text.indexOf('\r') >= 0) {
            text = '"' + text.replace("\"", "\"\"") + '"';
        }
        return text;
    }

    private static boolean isFormulaTrigger(char first) {
        return first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r';
    }
}
