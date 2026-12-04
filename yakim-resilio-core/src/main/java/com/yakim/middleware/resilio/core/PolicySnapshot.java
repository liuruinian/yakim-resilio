package com.yakim.middleware.resilio.core;

import java.util.Objects;

/**
 * 单资源本地策略快照；revision 从零递增，不代表平台签名发布版本。
 */
public record PolicySnapshot(long revision, LocalPolicy policy) {
    public PolicySnapshot {
        if (revision < 0) throw new IllegalArgumentException("revision 不得为负");
        Objects.requireNonNull(policy, "policy");
    }
}
