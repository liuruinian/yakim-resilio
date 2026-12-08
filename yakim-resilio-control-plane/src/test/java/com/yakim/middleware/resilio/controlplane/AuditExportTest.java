package com.yakim.middleware.resilio.controlplane;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yakim.middleware.resilio.controlplane.app.AuditCsv;
import com.yakim.middleware.resilio.controlplane.app.AuditExportService;
import com.yakim.middleware.resilio.controlplane.infrastructure.SecurityAuditMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 导出这件事的安全边界：CSV 注入、引号转义、区间与上限夹紧。 */
class AuditExportTest {

    @Test
    void formulaPrefixesAreNeutralised() {
        // 这些值在 Excel 里会被当公式执行——审计的 actor/reason 都来自外部输入。
        assertEquals("'=cmd|'/c calc'!A1", AuditCsv.escape("=cmd|'/c calc'!A1"));
        assertEquals("'+A1", AuditCsv.escape("+A1"));
        assertEquals("'-A1", AuditCsv.escape("-A1"));
        assertEquals("'@SUM(A1)", AuditCsv.escape("@SUM(A1)"));
        assertEquals("'\t=1+1", AuditCsv.escape("\t=1+1"));
    }

    @Test
    void ordinaryValuesAreUntouched() {
        assertEquals("user-42", AuditCsv.escape("user-42"));
        assertEquals("", AuditCsv.escape(null));
        assertEquals("ROLE_REQUIRED", AuditCsv.escape("ROLE_REQUIRED"));
    }

    @Test
    void separatorsAndQuotesFollowRfc4180() {
        assertEquals("\"a,b\"", AuditCsv.escape("a,b"));
        assertEquals("\"he said \"\"ok\"\"\"", AuditCsv.escape("he said \"ok\""));
        assertEquals("\"line1\nline2\"", AuditCsv.escape("line1\nline2"));
    }

    @Test
    void injectionPrefixIsAppliedBeforeQuoting() {
        // 顺序反了会漏：先加引号再判断首字符，'=1+1' 就检测不到了。
        assertEquals("\"a,=b\"", AuditCsv.escape("a,=b"));
        assertEquals("'=1+1", AuditCsv.escape("=1+1"));
    }

    @Test
    void exportClampsTheRowLimitAndClosesTheCsvLine() {
        Capture mapper = new Capture();
        String csv = new AuditExportService(mapper).export(null, Instant.parse("2026-06-02T00:00:00Z"), 999_999);

        assertTrue(csv.startsWith("createdAt,actor,action,result,reason\n"));
        assertEquals(AuditExportService.MAX_ROWS, mapper.limit, "上限必须夹紧，不能让一次导出吐死内存");
        assertEquals(Instant.parse("2026-05-26T00:00:00Z"), mapper.since, "未给起点时默认回看 7 天");
        assertEquals(Instant.parse("2026-06-02T00:00:00Z"), mapper.until);
        assertTrue(csv.endsWith("\n"));
    }

    @Test
    void invertedWindowIsRejectedInsteadOfReturningNothing() {
        // 区间写反时静默返回空表会让人误以为「没有记录」，必须报错。
        assertThrows(IllegalArgumentException.class, () -> new AuditExportService(new Capture())
                .export(Instant.parse("2026-06-02T00:00:00Z"), Instant.parse("2026-06-01T00:00:00Z"), 10));
    }

    @Test
    void rowsAreRenderedWithEscapedCells() {
        Capture mapper = new Capture();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("actor", "=evil");
        row.put("action", "release:create");
        row.put("result", "DENIED");
        row.put("reason", "a,b");
        row.put("created_at", Timestamp.from(Instant.parse("2026-06-01T10:00:00Z")));
        mapper.rows.add(row);

        String csv = new AuditExportService(mapper).export(null, Instant.parse("2026-06-02T00:00:00Z"), 10);

        assertTrue(csv.contains("'=evil,release:create,DENIED,\"a,b\""), "实际输出: " + csv);
    }

    /** 记录调用参数并返回固定行。 */
    private static final class Capture implements SecurityAuditMapper {
        private final List<Map<String, Object>> rows = new ArrayList<>();
        private Instant since;
        private Instant until;
        private int limit;

        @Override
        public void record(String actor, String action, String result, String reason) {
            throw new UnsupportedOperationException("导出不应该写审计");
        }

        @Override
        public void recordTarget(String actor, String action, String result, String reason, String target) {
            throw new UnsupportedOperationException("导出不应该写审计");
        }

        @Override
        public List<Map<String, Object>> exportSince(Instant since, Instant until, int limit) {
            this.since = since;
            this.until = until;
            this.limit = limit;
            return rows;
        }
    }
}
