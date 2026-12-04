package com.yakim.middleware.resilio.controlplane.infrastructure;

import com.yakim.middleware.resilio.controlplane.domain.ApprovalState;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 审批表访问。状态迁移的并发正确性完全依赖 {@link #decide} 的条件更新。 */
@Mapper
public interface ApprovalMapper {

    @Insert("""
            INSERT INTO resilio.approval
                (id, action, target_ref, payload_hash, reason, requester, state, expires_at)
            VALUES (#{id}, #{action}, #{targetRef}, #{payloadHash}, #{reason}, #{requester},
                    'PENDING', #{expiresAt})
            """)
    int insert(@Param("id") UUID id,
               @Param("action") String action,
               @Param("targetRef") String targetRef,
               @Param("payloadHash") String payloadHash,
               @Param("reason") String reason,
               @Param("requester") String requester,
               @Param("expiresAt") Instant expiresAt);

    /** 返回 null 表示不存在：MyBatis 不能把 {@code Optional} 作为查询返回类型。 */
    @Select("""
            SELECT id, action, target_ref, payload_hash, reason, requester, approver, state,
                   decided_reason, self_approved, created_at, decided_at, expires_at
            FROM resilio.approval
            WHERE id = #{id}
            """)
    Map<String, Object> find(@Param("id") UUID id);

    /**
     * 只有仍然 PENDING 才生效：两个审批人并发时恰好一个拿到 1。
     * 把判定放在 WHERE 里而不是先查再写——「先查再写」的间隙正是并发挤进来的地方。
     */
    @Update("""
            UPDATE resilio.approval
            SET state = #{state}, approver = #{approver}, decided_reason = #{note},
                self_approved = #{selfApproved}, decided_at = #{at}
            WHERE id = #{id} AND state = 'PENDING'
            """)
    int decide(@Param("id") UUID id,
               @Param("state") ApprovalState state,
               @Param("approver") String approver,
               @Param("note") String note,
               @Param("selfApproved") boolean selfApproved,
               @Param("at") Instant at);

    /** 追溯某个目标上已批准的内容摘要；发版前的强制前置就靠它。 */
    @Select("""
            SELECT payload_hash
            FROM resilio.approval
            WHERE action = #{action} AND target_ref = #{targetRef}
              AND state = 'APPROVED' AND payload_hash = #{payloadHash}
            ORDER BY decided_at DESC
            LIMIT 1
            """)
    List<String> approvedHashes(@Param("action") String action,
                                @Param("targetRef") String targetRef,
                                @Param("payloadHash") String payloadHash);
}
