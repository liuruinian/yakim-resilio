-- 审计补 target：账号管理要回答「谁改了谁」，只有 actor 与 action 不够。
-- 用默认空串而不是可空：既有查询与导出按非空处理，避免引入三值逻辑。
ALTER TABLE resilio.security_audit
    ADD COLUMN IF NOT EXISTS target varchar(128) NOT NULL DEFAULT '';
