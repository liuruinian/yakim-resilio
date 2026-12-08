package com.yakim.middleware.resilio.controlplane.domain;

/**
 * 鉴权审计端口。通过与被拒都记：只记失败的审计看不出「谁曾经有权限」，
 * 出事时无法回答「这个人当时到底做了什么」。
 */
public interface AuditStore {
    /**
     * @param actor  已认证主体；未认证时为 {@code anonymous}
     * @param action 本应执行的操作
     * @param result {@code GRANTED} 或 {@code DENIED}
     * @param reason 稳定原因码；通过时为空
     */
    void record(String actor, String action, String result, String reason);

    /**
     * 带操作对象的审计：账号管理要回答「谁改了谁」，只记 actor + action 不够。
     * 默认实现忽略 target，保持旧存储不需改动。
     */
    default void record(String actor, String action, String result, String reason, String target) {
        record(actor, action, result, reason);
    }

    AuditStore NOOP = (actor, action, result, reason) -> { };
}
