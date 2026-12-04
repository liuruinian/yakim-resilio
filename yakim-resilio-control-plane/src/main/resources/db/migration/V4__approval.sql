-- 审批请求。四条不可动摇的语义：
-- 1) 审批的是「内容」而不是「意图」：payload_hash 固定提交时的内容摘要，批准时必须回传并匹配。
-- 2) 终态不可变：APPROVED/REJECTED/EXPIRED 上再决策一律拒绝（靠 state='PENDING' 条件更新保证）。
-- 3) 过期惰性判定：不依赖定时任务，决策与查询时按 expires_at 判定，避免「没有调度器就永远不过期」。
-- 4) 自审是显式标记而不是隐式允许：self_approved 记下来，事后可筛。
CREATE TABLE resilio.approval
(
    id             uuid PRIMARY KEY,
    action         varchar(64)  NOT NULL,
    target_ref     varchar(256) NOT NULL DEFAULT '',
    payload_hash   char(64)     NOT NULL,
    reason         varchar(512) NOT NULL,
    requester      varchar(128) NOT NULL,
    approver       varchar(128),
    state          varchar(16)  NOT NULL DEFAULT 'PENDING'
        CHECK (state IN ('PENDING', 'APPROVED', 'REJECTED', 'EXPIRED')),
    decided_reason varchar(512) NOT NULL DEFAULT '',
    self_approved  boolean      NOT NULL DEFAULT false,
    created_at     timestamptz  NOT NULL DEFAULT clock_timestamp(),
    decided_at     timestamptz,
    expires_at     timestamptz  NOT NULL
);

-- 只索引真正待决策的行。
CREATE INDEX approval_pending ON resilio.approval (expires_at) WHERE state = 'PENDING';
-- 「这个目标之前批过什么」是最常见的追溯入口。
CREATE INDEX approval_target ON resilio.approval (action, target_ref, created_at DESC);
