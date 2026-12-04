package com.yakim.middleware.resilio.controlplane.domain;

/**
 * 真实发布端口；read 必须读取服务端，不能用 SDK 离线缓存伪装远端状态。
 */
public interface ReleaseTransport {
    String read() throws Exception;

    boolean compareAndSet(String content, String md5) throws Exception;

    boolean createSeed(String content) throws Exception;
}
