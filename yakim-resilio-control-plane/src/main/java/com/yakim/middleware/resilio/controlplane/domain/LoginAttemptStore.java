package com.yakim.middleware.resilio.controlplane.domain;

/**
 * 登录失败计数端口。
 * <p>
 * 放在 Redis 而不是进程内存：控制面是多副本，内存计数会被负载均衡稀释成「每个副本各 5 次」，
 * 等于把阈值放大成 5×副本数。窗口过期自动清空，不需要额外清理任务。
 */
public interface LoginAttemptStore {

    int current(String username);

    /** 记录一次失败并返回窗口内的累计次数。 */
    int recordFailure(String username, int windowSeconds);

    void clear(String username);
}
