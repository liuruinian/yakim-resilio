package com.yakim.middleware.resilio.controlplane.domain;

import java.util.List;
import java.util.Map;

/**
 * 发布持久化端口；SQL 与驱动类型不进入领域包，事务由应用层协调。
 */
public interface ReleaseStore {
    void bootstrap(Map<String, Object> row);

    Map<String, Object> application(String appId);

    Map<String, Object> lockApplication(String appId);

    Map<String, Object> release(String appId, String id);

    Map<String, Object> revision(String appId, long revision);

    Map<String, Object> idempotent(String appId, String key);

    void insertRelease(Map<String, Object> row);

    void advance(String appId, long revision);

    void initialized(String appId);

    void delivery(String id, String status);

    void freezeTargets(String appId, String releaseId);

    void enqueue(Map<String, Object> row);

    void audit(Map<String, Object> row);

    List<Map<String, Object>> targets(String releaseId);

    List<Map<String, Object>> instances(String appId);

    List<Map<String, Object>> audits(String appId);

    void register(Map<String, Object> row);

    Map<String, Object> session(String hash);

    void heartbeat(Map<String, Object> row);

    int targetCount(String releaseId, String instanceId);

    void insertAck(Map<String, Object> row);

    void applyAck(Map<String, Object> row);

    Map<String, Object> claim(String owner);

    int renew(Map<String, Object> row);

    int finish(Map<String, Object> row);
}
