package com.yakim.middleware.resilio.controlplane.domain;

/**
 * 稳定命令拒绝；适配层负责 HTTP 映射，不将数据库异常或内部正文暴露给调用方。
 */
public final class CommandRejected extends RuntimeException {
    private final Kind kind;

    public CommandRejected(Kind kind, String reason) {
        super(reason);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }

    public enum Kind {CONFLICT, INVALID, UNAUTHORIZED, FORBIDDEN, NOT_FOUND, NOT_READY, RATE_LIMITED}
}
