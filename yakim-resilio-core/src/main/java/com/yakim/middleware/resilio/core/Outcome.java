package com.yakim.middleware.resilio.core;

/**
 * 原始调用结果；fallback 成功不能覆盖 FAILURE，未分类退出不默认为成功。
 */
public enum Outcome {
    SUCCESS, FAILURE, CANCELLED, UNKNOWN
}
