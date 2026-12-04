-- 共享配额的权威参数与投影进度。
-- 刻意不复用 resilio.outbox：那张表用 release_id 唯一外键强绑 policy_release，
-- 复用它必须给发布链路加判别列，风险远大于收益。
-- epoch 是唯一权威的单调版本号：Redis 侧只接受严格更大的 epoch。
CREATE TABLE resilio.shared_quota
(
    id                uuid PRIMARY KEY,
    environment       varchar(64) NOT NULL,
    domain            varchar(64) NOT NULL,
    quota_id          varchar(64) NOT NULL,
    permits           bigint      NOT NULL CHECK (permits > 0),
    period_micros     bigint      NOT NULL CHECK (period_micros > 0),
    burst             int         NOT NULL CHECK (burst > 0),
    tag               varchar(32) NOT NULL,
    epoch             bigint      NOT NULL CHECK (epoch > 0),
    projected_epoch   bigint      NOT NULL DEFAULT 0 CHECK (projected_epoch >= 0 AND projected_epoch <= epoch),
    projection_reason varchar(64) NOT NULL DEFAULT 'WAITING',
    updated_at        timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (environment, domain, quota_id)
);

-- 只索引真正待投影的行，避免全表扫描随配置量增长。
CREATE INDEX shared_quota_pending ON resilio.shared_quota (updated_at)
    WHERE projected_epoch < epoch;
