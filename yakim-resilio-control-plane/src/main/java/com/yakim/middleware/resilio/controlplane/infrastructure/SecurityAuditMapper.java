package com.yakim.middleware.resilio.controlplane.infrastructure;

import com.yakim.middleware.resilio.controlplane.domain.AuditStore;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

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
}
