package com.yakim.middleware.resilio.controlplane.infrastructure;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 共享配额表访问。epoch 的递增放在单条 UPSERT 里完成，
 * 避免「先读再写」的竞态让两个并发发布拿到同一个版本号。
 */
@Mapper
public interface SharedQuotaMapper {
    @Select("""
            INSERT INTO resilio.shared_quota AS q
                (id, environment, domain, quota_id, permits, period_micros, burst, tag, epoch)
            VALUES (#{id}, #{environment}, #{domain}, #{quotaId}, #{permits}, #{periodMicros}, #{burst}, #{tag}, 1)
            ON CONFLICT (environment, domain, quota_id) DO UPDATE
               SET permits           = EXCLUDED.permits,
                   period_micros     = EXCLUDED.period_micros,
                   burst             = EXCLUDED.burst,
                   tag               = EXCLUDED.tag,
                   epoch             = q.epoch + 1,
                   projection_reason = 'WAITING',
                   updated_at        = clock_timestamp()
            RETURNING epoch
            """)
    long upsert(@Param("id") UUID id,
                @Param("environment") String environment,
                @Param("domain") String domain,
                @Param("quotaId") String quotaId,
                @Param("permits") long permits,
                @Param("periodMicros") long periodMicros,
                @Param("burst") int burst,
                @Param("tag") String tag);

    @Select("""
            SELECT id, environment, domain, quota_id, permits, period_micros, burst, tag, epoch, projected_epoch
            FROM resilio.shared_quota
            WHERE projected_epoch < epoch
            ORDER BY epoch ASC, updated_at ASC
            LIMIT #{limit}
            """)
    List<Map<String, Object>> pending(@Param("limit") int limit);

    /** 返回 null 表示不存在：MyBatis 不能把 {@code Optional} 作为查询返回类型（会尝试反射构造 Optional）。 */
    @Select("""
            SELECT id, environment, domain, quota_id, permits, period_micros, burst, tag, epoch, projected_epoch
            FROM resilio.shared_quota
            WHERE environment = #{environment} AND domain = #{domain} AND quota_id = #{quotaId}
            """)
    Map<String, Object> find(@Param("environment") String environment,
                             @Param("domain") String domain,
                             @Param("quotaId") String quotaId);

    /** 只有仍然落后才推进，保证并发投影不会把进度写回退。 */
    @Update("""
            UPDATE resilio.shared_quota
            SET projected_epoch = #{epoch}, projection_reason = 'DONE', updated_at = clock_timestamp()
            WHERE id = #{id} AND projected_epoch < #{epoch}
            """)
    int advance(@Param("id") UUID id, @Param("epoch") long epoch);

    @Update("""
            UPDATE resilio.shared_quota
            SET projection_reason = #{reason}, updated_at = clock_timestamp()
            WHERE id = #{id}
            """)
    int reason(@Param("id") UUID id, @Param("reason") String reason);
}
