package com.yakim.middleware.resilio.controlplane.domain;

/**
 * 发布前的审批闸门。
 * <p>
 * 单独成端口而不是让应用层直接查审批表：发布链路不该知道审批是怎么存的；
 * 且未开启审批时（默认）这条闸门根本不存在，既有发布流程与验收不受影响。
 */
public interface ReleaseApprovalGate {
    /**
     * @param action      与审批提交时的 action 一致
     * @param targetRef   审批对象（这里是应用 ID）
     * @param payloadHash 待执行内容的摘要；必须与批准时携带的一致
     * @throws CommandRejected 找不到匹配的已批准审批单时
     */
    void requireApproved(String action, String targetRef, String payloadHash);
}
