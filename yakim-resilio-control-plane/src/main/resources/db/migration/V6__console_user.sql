-- 管理台用户。之前登录是「机器 admin 令牌换会话」，没有用户概念；
-- 这里补最小用户表：只存用户名、密码散列、角色。
-- 密码散列算法见 PasswordHasher（PBKDF2-HMAC-SHA256），不引入 Spring Security。
CREATE TABLE IF NOT EXISTS resilio.console_user (
    username      TEXT PRIMARY KEY,
    password_hash TEXT        NOT NULL,
    roles         TEXT        NOT NULL,
    enabled       BOOLEAN     NOT NULL DEFAULT TRUE,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

COMMENT ON TABLE resilio.console_user IS '管理台登录用户；密码只存 PBKDF2 散列';
