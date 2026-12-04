package com.yakim.middleware.resilio.controlplane.infrastructure;

import org.flywaydb.core.Flyway;

import java.sql.DriverManager;

/**
 * 独立迁移入口；业务副本不执行迁移，也不持有数据库 owner 凭据。
 */
public final class MigrationJob {
    private MigrationJob() {
    }

    public static void run() throws Exception {
        String url = LocalIntegrationConfiguration.required("RESILIO_DB_URL");
        String user = LocalIntegrationConfiguration.required("RESILIO_DB_USERNAME");
        String password = LocalIntegrationConfiguration.required("RESILIO_DB_PASSWORD");
        String appPassword = LocalIntegrationConfiguration.required("RESILIO_DB_APP_PASSWORD");
        if (!appPassword.matches("[A-Za-z0-9_-]{40,128}")) throw new IllegalArgumentException("数据库应用口令格式非法");
        Flyway.configure().dataSource(url, user, password).schemas("resilio").defaultSchema("resilio")
                .locations("classpath:db/migration").load().migrate();
        try (var connection = DriverManager.getConnection(url, user, password); var statement = connection.createStatement()) {
            statement.execute("DO $$ BEGIN IF NOT EXISTS(SELECT 1 FROM pg_roles WHERE rolname='resilio_app') THEN CREATE ROLE resilio_app LOGIN; END IF; END $$");
            // PostgreSQL 的角色口令不支持占位符；仅允许上面校验的随机 Base64URL 字符集合。
            statement.execute("ALTER ROLE resilio_app PASSWORD '" + appPassword + "'");
            statement.execute("GRANT CONNECT ON DATABASE resilio TO resilio_app");
            statement.execute("GRANT USAGE ON SCHEMA resilio TO resilio_app");
            statement.execute("GRANT SELECT,INSERT,UPDATE ON resilio.application,resilio.policy_release,resilio.instance,resilio.release_target,resilio.ack,resilio.outbox,resilio.audit TO resilio_app");
        }
    }
}
