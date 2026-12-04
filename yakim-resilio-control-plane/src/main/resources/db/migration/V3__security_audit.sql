-- 管理面鉴权审计：通过与被拒都记。
-- 刻意不对 application 加外键：鉴权失败的请求往往连应用都定位不到，
-- 而「谁在什么时候试了什么、为什么被拒」恰恰是这类记录最需要保留的部分。
CREATE TABLE resilio.security_audit
(
    id         bigserial PRIMARY KEY,
    actor      varchar(128) NOT NULL,
    action     varchar(64)  NOT NULL,
    result     varchar(16)  NOT NULL CHECK (result IN ('GRANTED', 'DENIED')),
    reason     varchar(64)  NOT NULL DEFAULT '',
    created_at timestamptz  NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX security_audit_created ON resilio.security_audit (created_at DESC);
-- 排查「某主体连续被拒」是最常见的用法。
CREATE INDEX security_audit_actor ON resilio.security_audit (actor, created_at DESC);
