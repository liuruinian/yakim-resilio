package com.yakim.middleware.resilio.controlplane.infrastructure;

import com.yakim.middleware.resilio.controlplane.domain.ReleaseStore;
import org.apache.ibatis.annotations.*;
import org.springframework.context.annotation.Profile;

import java.util.List;
import java.util.Map;

/**
 * 参数全部绑定，禁止动态 SQL 标识符来自请求。时间与租约以 PostgreSQL 为准。
 */
@Mapper
@Profile("local-integration")
public interface LocalReleaseMapper extends ReleaseStore {
    String RELEASE = "SELECT id::text AS id, application_id::text AS \"appId\", revision, payload::text AS payload, envelope, "
            + "checksum, command_hash AS \"commandHash\", delivery, created_at::text AS \"createdAt\", "
            + "created_at < clock_timestamp()-interval '60 seconds' AS expired FROM resilio.policy_release ";

    @Insert("INSERT INTO resilio.application(id,workspace,environment,app_key) VALUES(#{id}::uuid,#{workspace},#{environment},#{application}) ON CONFLICT DO NOTHING")
    void bootstrap(Map<String, Object> row);

    @Select("SELECT revision, initialized FROM resilio.application WHERE id=#{appId}::uuid")
    Map<String, Object> application(@Param("appId") String appId);

    @Select("SELECT revision, initialized FROM resilio.application WHERE id=#{appId}::uuid FOR UPDATE")
    Map<String, Object> lockApplication(@Param("appId") String appId);

    @Select(RELEASE + "WHERE application_id=#{appId}::uuid AND id=#{id}::uuid")
    Map<String, Object> release(@Param("appId") String appId, @Param("id") String id);

    @Select(RELEASE + "WHERE application_id=#{appId}::uuid AND revision=#{revision}")
    Map<String, Object> revision(@Param("appId") String appId, @Param("revision") long revision);

    @Select(RELEASE + "WHERE application_id=#{appId}::uuid AND idempotency_key=#{key}")
    Map<String, Object> idempotent(@Param("appId") String appId, @Param("key") String key);

    @Insert("""
            INSERT INTO resilio.policy_release(id,application_id,revision,payload,envelope,checksum,idempotency_key,command_hash)
            VALUES(#{id}::uuid,#{appId}::uuid,#{revision},#{payload}::jsonb,#{envelope},#{checksum},#{key},#{commandHash})
            """)
    void insertRelease(Map<String, Object> row);

    @Update("UPDATE resilio.application SET revision=#{revision} WHERE id=#{appId}::uuid")
    void advance(@Param("appId") String appId, @Param("revision") long revision);

    @Update("UPDATE resilio.application SET initialized=true WHERE id=#{appId}::uuid")
    void initialized(@Param("appId") String appId);

    @Update("UPDATE resilio.policy_release SET delivery=#{status} WHERE id=#{id}::uuid")
    void delivery(@Param("id") String id, @Param("status") String status);

    @Insert("""
            INSERT INTO resilio.release_target(id,release_id,instance_id)
            SELECT gen_random_uuid(),#{releaseId}::uuid,i.id FROM resilio.instance i
            WHERE i.application_id=#{appId}::uuid AND i.heartbeat_at>clock_timestamp()-interval '60 seconds'
              AND NOT EXISTS (SELECT 1 FROM resilio.instance n WHERE n.application_id=i.application_id
                 AND n.pod_uid=i.pod_uid AND n.heartbeat_at>i.heartbeat_at)
            """)
    void freezeTargets(@Param("appId") String appId, @Param("releaseId") String releaseId);

    @Insert("INSERT INTO resilio.outbox(id,release_id,application_id,revision) VALUES(#{outboxId}::uuid,#{id}::uuid,#{appId}::uuid,#{revision})")
    void enqueue(Map<String, Object> row);

    @Insert("INSERT INTO resilio.audit(id,application_id,actor,action,release_id,detail) VALUES(gen_random_uuid(),#{appId}::uuid,#{actor},#{action},#{releaseId}::uuid,#{detail})")
    void audit(Map<String, Object> row);

    @Select("""
            SELECT i.pod_uid::text AS "podUid",i.boot_id::text AS "bootId",t.state,t.reason,t.updated_at::text AS "updatedAt",
                   i.heartbeat_at>clock_timestamp()-interval '60 seconds' AS online
            FROM resilio.release_target t JOIN resilio.instance i ON i.id=t.instance_id
            WHERE t.release_id=#{releaseId}::uuid ORDER BY i.pod_uid,i.boot_id
            """)
    List<Map<String, Object>> targets(@Param("releaseId") String releaseId);

    @Select("""
            SELECT pod_uid::text AS "podUid",boot_id::text AS "bootId",actual_revision AS revision,
                   actual_checksum AS checksum,ready,heartbeat_at::text AS "heartbeatAt",
                   heartbeat_at>clock_timestamp()-interval '60 seconds' AS online
            FROM resilio.instance WHERE application_id=#{appId}::uuid ORDER BY heartbeat_at DESC LIMIT 100
            """)
    List<Map<String, Object>> instances(@Param("appId") String appId);

    @Select("SELECT actor,action,release_id::text AS \"releaseId\",detail,created_at::text AS \"createdAt\" FROM resilio.audit WHERE application_id=#{appId}::uuid ORDER BY created_at DESC LIMIT 100")
    List<Map<String, Object>> audits(@Param("appId") String appId);

    @Insert("""
            INSERT INTO resilio.instance(id,application_id,pod_uid,boot_id,session_hash)
            VALUES(gen_random_uuid(),#{appId}::uuid,#{podUid}::uuid,#{bootId}::uuid,#{sessionHash})
            ON CONFLICT(application_id,pod_uid,boot_id) DO UPDATE SET session_hash=excluded.session_hash,heartbeat_at=clock_timestamp()
            """)
    void register(Map<String, Object> row);

    @Select("SELECT id::text AS id, application_id::text AS \"appId\",pod_uid::text AS \"podUid\",boot_id::text AS \"bootId\" FROM resilio.instance WHERE session_hash=#{hash}")
    Map<String, Object> session(@Param("hash") String hash);

    @Update("""
            UPDATE resilio.instance SET heartbeat_at=clock_timestamp(),
                actual_checksum=CASE WHEN #{revision}>=actual_revision THEN #{checksum} ELSE actual_checksum END,
                ready=CASE WHEN #{revision}>=actual_revision THEN #{ready} ELSE ready END,
                actual_revision=greatest(actual_revision,#{revision}) WHERE id=#{instanceId}::uuid
            """)
    void heartbeat(Map<String, Object> row);

    @Select("SELECT count(*) FROM resilio.release_target WHERE release_id=#{releaseId}::uuid AND instance_id=#{instanceId}::uuid")
    int targetCount(@Param("releaseId") String releaseId, @Param("instanceId") String instanceId);

    @Insert("""
            INSERT INTO resilio.ack(id,release_id,instance_id,checksum,result,reason,local_revision)
            VALUES(gen_random_uuid(),#{releaseId}::uuid,#{instanceId}::uuid,#{checksum},#{result},#{reason},#{localRevision})
            ON CONFLICT DO NOTHING
            """)
    void insertAck(Map<String, Object> row);

    @Update("""
            UPDATE resilio.release_target SET state=#{result},reason=#{reason},updated_at=clock_timestamp()
            WHERE release_id=#{releaseId}::uuid AND instance_id=#{instanceId}::uuid AND state<>'APPLIED'
            """)
    void applyAck(Map<String, Object> row);

    @Select(value = """
            UPDATE resilio.outbox SET state='RUNNING',owner=#{owner}::uuid,fence=fence+1,
                attempts=attempts+1,lease_until=clock_timestamp()+interval '30 seconds'
            WHERE id=(SELECT o.id FROM resilio.outbox o JOIN resilio.application a ON a.id=o.application_id
                WHERE a.initialized AND ((o.state='PENDING' AND o.next_attempt_at<=clock_timestamp())
                       OR (o.state='RUNNING' AND o.lease_until<clock_timestamp()))
                  AND NOT EXISTS(SELECT 1 FROM resilio.outbox older WHERE older.application_id=o.application_id
                      AND older.revision<o.revision AND older.state IN ('PENDING','RUNNING'))
                ORDER BY o.revision LIMIT 1 FOR UPDATE OF o SKIP LOCKED)
            RETURNING id::text AS id,release_id::text AS "releaseId",application_id::text AS "appId",revision,fence,attempts
            """, affectData = true)
    Map<String, Object> claim(@Param("owner") String owner);

    @Update("""
            UPDATE resilio.outbox SET lease_until=clock_timestamp()+interval '30 seconds'
            WHERE id=#{id}::uuid AND owner=#{owner}::uuid AND fence=#{fence} AND state='RUNNING' AND lease_until>clock_timestamp()
            """)
    int renew(Map<String, Object> row);

    @Update("""
            UPDATE resilio.outbox SET state=#{state},last_reason=#{reason},lease_until=null,
                next_attempt_at=clock_timestamp()+(#{backoff}*interval '1 second')
            WHERE id=#{id}::uuid AND owner=#{owner}::uuid AND fence=#{fence} AND state='RUNNING' AND lease_until>clock_timestamp()
            """)
    int finish(Map<String, Object> row);
}
