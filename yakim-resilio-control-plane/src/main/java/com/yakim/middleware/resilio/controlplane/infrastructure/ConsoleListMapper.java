package com.yakim.middleware.resilio.controlplane.infrastructure;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 管理台的审批 / 配额只读投影。
 * <p>
 * 状态过滤刻意拆成两个方法而不是 {@code WHERE (#{state} IS NULL OR state = #{state})}：
 * PostgreSQL 对未声明 JDBC 类型的 NULL 参数会报 "could not determine data type"，
 * 拆开后既不用猜类型，也不会把过滤条件下沉成运行期才发现的坑。
 */
@Mapper
public interface ConsoleListMapper {

    @Select("""
            SELECT id, action, target_ref, payload_hash, reason, requester, approver, state,
                   decided_reason, self_approved, created_at, expires_at
            FROM resilio.approval
            ORDER BY created_at DESC
            LIMIT #{limit}
            """)
    List<Map<String, Object>> listApprovals(@Param("limit") int limit);

    @Select("""
            SELECT id, action, target_ref, payload_hash, reason, requester, approver, state,
                   decided_reason, self_approved, created_at, expires_at
            FROM resilio.approval
            WHERE state = #{state}
            ORDER BY created_at DESC
            LIMIT #{limit}
            """)
    List<Map<String, Object>> listApprovalsByState(@Param("state") String state, @Param("limit") int limit);

    @Select("""
            SELECT environment, domain, quota_id, permits, period_micros, burst, tag,
                   epoch, projected_epoch, projection_reason, updated_at
            FROM resilio.shared_quota
            ORDER BY updated_at DESC
            LIMIT #{limit}
            """)
    List<Map<String, Object>> listQuotas(@Param("limit") int limit);
}
