CREATE SCHEMA IF NOT EXISTS resilio;

CREATE TABLE resilio.application
(
    id          uuid PRIMARY KEY,
    workspace   varchar(64) NOT NULL,
    environment varchar(64) NOT NULL,
    app_key     varchar(64) NOT NULL,
    revision    bigint      NOT NULL DEFAULT 0 CHECK (revision >= 0),
    initialized boolean     NOT NULL DEFAULT false,
    UNIQUE (workspace, environment, app_key)
);

CREATE TABLE resilio.policy_release
(
    id              uuid PRIMARY KEY,
    application_id  uuid         NOT NULL REFERENCES resilio.application (id),
    revision        bigint       NOT NULL CHECK (revision >= 0),
    payload         jsonb        NOT NULL,
    envelope        text         NOT NULL CHECK (octet_length(envelope) <= 1048576),
    checksum        char(64)     NOT NULL,
    idempotency_key varchar(128) NOT NULL,
    command_hash    char(64)     NOT NULL,
    delivery        varchar(16)  NOT NULL DEFAULT 'PENDING' CHECK (delivery IN ('PENDING', 'DELIVERED', 'FAILED', 'OBSOLETE')),
    created_at      timestamptz  NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (application_id, revision),
    UNIQUE (application_id, idempotency_key)
);

CREATE FUNCTION resilio.immutable_release() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF ROW (NEW.id, NEW.application_id, NEW.revision, NEW.payload, NEW.envelope, NEW.checksum,
        NEW.idempotency_key, NEW.command_hash, NEW.created_at) IS DISTINCT FROM ROW (OLD.id, OLD.application_id, OLD.revision, OLD.payload, OLD.envelope, OLD.checksum,
        OLD.idempotency_key, OLD.command_hash, OLD.created_at) THEN
        RAISE EXCEPTION 'published content is immutable';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER immutable_release
    BEFORE UPDATE
    ON resilio.policy_release
    FOR EACH ROW
EXECUTE FUNCTION resilio.immutable_release();

CREATE TABLE resilio.instance
(
    id              uuid PRIMARY KEY,
    application_id  uuid        NOT NULL REFERENCES resilio.application (id),
    pod_uid         uuid        NOT NULL,
    boot_id         uuid        NOT NULL,
    session_hash    char(64)    NOT NULL,
    heartbeat_at    timestamptz NOT NULL DEFAULT clock_timestamp(),
    actual_revision bigint      NOT NULL DEFAULT -1,
    actual_checksum varchar(64) NOT NULL DEFAULT '',
    ready           boolean     NOT NULL DEFAULT false,
    UNIQUE (application_id, pod_uid, boot_id)
);
CREATE INDEX instance_heartbeat ON resilio.instance (application_id, heartbeat_at);

CREATE TABLE resilio.release_target
(
    id          uuid PRIMARY KEY,
    release_id  uuid        NOT NULL REFERENCES resilio.policy_release (id),
    instance_id uuid        NOT NULL REFERENCES resilio.instance (id),
    state       varchar(16) NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING', 'REJECTED', 'APPLIED')),
    reason      varchar(64) NOT NULL DEFAULT 'WAITING_ACK',
    updated_at  timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (release_id, instance_id)
);

CREATE TABLE resilio.ack
(
    id             uuid PRIMARY KEY,
    release_id     uuid        NOT NULL REFERENCES resilio.policy_release (id),
    instance_id    uuid        NOT NULL REFERENCES resilio.instance (id),
    checksum       char(64)    NOT NULL,
    result         varchar(16) NOT NULL CHECK (result IN ('APPLIED', 'REJECTED')),
    reason         varchar(64) NOT NULL,
    local_revision bigint      NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (release_id, instance_id, result, reason)
);

CREATE TABLE resilio.outbox
(
    id              uuid PRIMARY KEY,
    release_id      uuid        NOT NULL UNIQUE REFERENCES resilio.policy_release (id),
    application_id  uuid        NOT NULL REFERENCES resilio.application (id),
    revision        bigint      NOT NULL,
    state           varchar(16) NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING', 'RUNNING', 'DONE', 'FAILED', 'OBSOLETE')),
    owner           uuid,
    fence           bigint      NOT NULL DEFAULT 0 CHECK (fence >= 0),
    lease_until     timestamptz,
    attempts        int         NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    last_reason     varchar(64) NOT NULL DEFAULT 'WAITING',
    UNIQUE (application_id, revision)
);
CREATE INDEX outbox_pending ON resilio.outbox (application_id, revision, next_attempt_at)
    WHERE state IN ('PENDING', 'RUNNING');

CREATE TABLE resilio.audit
(
    id             uuid PRIMARY KEY,
    application_id uuid         NOT NULL REFERENCES resilio.application (id),
    actor          varchar(64)  NOT NULL,
    action         varchar(64)  NOT NULL,
    release_id     uuid REFERENCES resilio.policy_release (id),
    detail         varchar(256) NOT NULL,
    created_at     timestamptz  NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX audit_application ON resilio.audit (application_id, created_at DESC);
