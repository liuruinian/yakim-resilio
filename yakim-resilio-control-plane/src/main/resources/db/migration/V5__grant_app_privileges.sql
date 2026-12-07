-- 应用账号授权。
-- 背景：Flyway 以 resilio_owner 执行建表，而应用以 resilio_app 连接。
-- V1 之后的 V2/V3/V4 是在应用账号完成初始授权之后才创建的，因此 resilio_app
-- 对这些表没有权限，表现为 BadSqlGrammarException: permission denied for table security_audit，
-- 再被 LocalErrorHandler 映射成笼统的 503 STORE_UNAVAILABLE，排查时看不出是权限问题。
--
-- ALTER DEFAULT PRIVILEGES 覆盖「此后由当前角色新建的对象」，避免每加一张表都要补授权。
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA resilio TO resilio_app;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA resilio TO resilio_app;

ALTER DEFAULT PRIVILEGES IN SCHEMA resilio
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO resilio_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA resilio
    GRANT USAGE, SELECT ON SEQUENCES TO resilio_app;
