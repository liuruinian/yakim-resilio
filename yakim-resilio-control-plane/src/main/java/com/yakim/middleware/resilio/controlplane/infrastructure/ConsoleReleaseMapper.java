package com.yakim.middleware.resilio.controlplane.infrastructure;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 管理台的发布列表只读投影。
 * <p>
 * 刻意独立于 {@code LocalReleaseMapper}：后台的发布流有多条写路径与不可变触发器约束，
 * 给它加一个"顺带查列表"的方法会把这层耦合带进核心发布链路。这里只读、只投影。
 */
@Mapper
public interface ConsoleReleaseMapper {

    /**
     * 按版本倒序列出发布，附带目标总数与已 APPLIED 数，供页面直接显示 PARTIAL。
     * 子查询而不是 JOIN：一条发布可能有多个 target，JOIN 会把行数放大再需要去重。
     */
    @Select("""
            SELECT r.id, r.revision, r.delivery, r.checksum, r.created_at,
                   (SELECT count(*) FROM resilio.release_target t WHERE t.release_id = r.id) AS target_count,
                   (SELECT count(*) FROM resilio.release_target t
                     WHERE t.release_id = r.id AND t.state = 'APPLIED') AS applied_count
            FROM resilio.policy_release r
            WHERE r.application_id = #{appId}::uuid
            ORDER BY r.revision DESC
            LIMIT #{limit}
            """)
    List<Map<String, Object>> listReleases(@Param("appId") String appId, @Param("limit") int limit);

    /**
     * 最新一版发布，供「新建发布」页面预填草稿：
     * 没有它，用户只能手输整份策略文档，而手输必然写错 scope 或版本号。
     */
    @Select("""
            SELECT id, revision, envelope
            FROM resilio.policy_release
            WHERE application_id = #{appId}::uuid
            ORDER BY revision DESC
            LIMIT 1
            """)
    Map<String, Object> latest(@Param("appId") String appId);
}
