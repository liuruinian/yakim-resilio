package com.yakim.middleware.resilio.controlplane.infrastructure;

import com.yakim.middleware.resilio.controlplane.domain.AuditStore;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 审计落库。Mapper 本身即端口实现，避免再包一层无行为的适配类。 */
@Mapper
public interface SecurityAuditMapper extends AuditStore {

    @Override
    @Insert("""
            INSERT INTO resilio.security_audit (actor, action, result, reason)
            VALUES (#{actor}, #{action}, #{result}, #{reason})
            """)
    void record(@Param("actor") String actor,
                @Param("action") String action,
                @Param("result") String result,
                @Param("reason") String reason);

    @Override
    default void record(String actor, String action, String result, String reason, String target) {
        recordTarget(actor, action, result, reason, target);
    }

    @Insert("""
            INSERT INTO resilio.security_audit (actor, action, result, reason, target)
            VALUES (#{actor}, #{action}, #{result}, #{reason}, #{target})
            """)
    void recordTarget(@Param("actor") String actor,
                      @Param("action") String action,
                      @Param("result") String result,
                      @Param("reason") String reason,
                      @Param("target") String target);

    /** 导出用：按时间区间倒序，上限由调用方夹紧。 */
    @Select("""
            SELECT actor, action, result, reason, created_at
            FROM resilio.security_audit
            WHERE created_at >= #{since} AND created_at <= #{until}
            ORDER BY created_at DESC
            LIMIT #{limit}
            """)
    java.util.List<java.util.Map<String, Object>> exportSince(@Param("since") java.time.Instant since,
                                                              @Param("until") java.time.Instant until,
                                                              @Param("limit") int limit);
}
