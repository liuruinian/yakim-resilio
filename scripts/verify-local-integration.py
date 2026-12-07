"""仅在已授权的本地 namespace 执行真实发布/故障验收，finally 恢复副本和受控测试配置。"""
import base64
import concurrent.futures
import copy
import hashlib
import json
import runpy
import secrets
import struct
import sys
import time
import types
import urllib.error
import urllib.request
import uuid
from pathlib import Path

ops = types.SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("local-integration.py"))))
APP = "00000000-0000-0000-0000-000000000001"
SCOPE = {"workspace": "local", "environment": "integration", "application": "demo-local"}
DATA_ID = "resilio-demo-local-policy.json"
RESULTS = []
VALUES = {}
TAMPERED = False
WORKERS_PAUSED = False


def record(name, detail=None):
    RESULTS.append({"case": name, "status": "passed", "detail": detail})
    ops.report("acceptance", {"status": "running", "cases": RESULTS})
    print("通过: " + name, flush=True)


def request(path, method="GET", body=None, token=None, key=None, port=18080, expected=(200, 202)):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if key:
        headers["Idempotency-Key"] = key
    data = json.dumps(body, ensure_ascii=False).encode() if body is not None else None
    req = urllib.request.Request(f"http://127.0.0.1:{port}" + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=10) as response:
            status, raw = response.status, response.read()
    except urllib.error.HTTPError as error:
        status, raw = error.code, error.read()
    parsed = json.loads(raw) if raw else {}
    if status not in expected:
        raise AssertionError(f"API 状态不符合预期: {method} {path}, HTTP {status}")
    return status, parsed


def admin(path, method="GET", body=None, key=None, expected=(200, 202)):
    return request(path, method, body, VALUES["admin-token"], key, expected=expected)[1]


def reviewer(path, method="GET", body=None, key=None, expected=(200, 202)):
    return request(path, method, body, VALUES["reviewer-token"], key, expected=expected)[1]


def approve_command(body, action="release:create", source_id=None):
    """发布强制前置后的验收前提：先算发布端口径的内容哈希，再由服务主体提交、
    审批人主体批准。验收不绕过四眼，而是把它也纳入被验证的流程。"""
    path = "/api/v1/releases/command-hash"
    if source_id:
        path += "?sourceId=" + source_id
    hashed = admin(path, "POST", body, expected=(200,))["commandHash"]
    approval = admin("/api/v1/approvals", "POST", {
        "action": action, "targetRef": APP,
        "reason": body.get("reason") or "验收审批", "payloadHash": hashed})
    reviewer("/api/v1/approvals/" + approval["id"] + "/decide", "POST",
             {"approve": True, "note": "验收第二主体批准", "payloadHash": hashed})


def approve_rollback(source_id, body):
    approve_command(body, action="release:rollback", source_id=source_id)


def until(check, label, timeout=100):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        result = check()
        if result:
            return result
        time.sleep(1)
    raise AssertionError("等待超时: " + label)


def current_revision():
    return int(ops.pg_sql(f"SELECT revision FROM resilio.application WHERE id='{APP}';"))


def document():
    revision = current_revision()
    return json.loads(ops.pg_sql(f"SELECT payload::text FROM resilio.policy_release WHERE application_id='{APP}' AND revision={revision};"))


def command(expected, policy=None, reason="真实联调发布"):
    return {"scope": SCOPE, "expectedRevision": expected, "policy": policy or document(), "reason": reason}


def publish(body, key=None):
    approve_command(body)
    return admin("/api/v1/releases/create", "POST", body, key or "it-" + uuid.uuid4().hex)


def applied(release):
    detail = admin("/api/v1/releases/" + release["id"])
    return detail if detail["status"] == "APPLIED" and detail["targetCount"] == 2 else None


def online_pair():
    rows = admin("/api/v1/instances")
    active = [r for r in rows if r["online"] and r["ready"]]
    pods = json.loads(ops.kube("get", "pods", "-l", "app=resilio-sdk-example", "-o", "json"))["items"]
    expected = {p["metadata"]["uid"] for p in pods if not p["metadata"].get("deletionTimestamp")}
    return len(active) == 2 and len(expected) == 2 and {r["podUid"] for r in active} == expected


def set_workers(enabled):
    global WORKERS_PAUSED
    ops.owned(json.loads(ops.kube("get", "deployment", "control-plane", "-o", "json")))
    WORKERS_PAUSED = not enabled
    ops.kube("set", "env", "deployment/control-plane", "RESILIO_LOCAL_OUTBOX_ENABLED=" + str(enabled).lower())
    ops.kube("rollout", "status", "deployment/control-plane", "--timeout=300s", timeout=330)


def scale(kind, name, replicas):
    ops.owned(json.loads(ops.kube("get", kind, name, "-o", "json")))
    ops.kube("scale", f"{kind}/{name}", f"--replicas={replicas}")


def signing_bytes(envelope):
    def text(value):
        raw = value.encode()
        return struct.pack(">i", len(raw)) + raw
    result = text("yakim-resilio/release/v1") + struct.pack(">i", envelope["schemaVersion"])
    for field in ("workspace", "environment", "application"):
        result += text(envelope["scope"][field])
    result += struct.pack(">q", envelope["revision"])
    caps = sorted(envelope["minCapabilities"])
    result += struct.pack(">i", len(caps))
    for cap in caps:
        result += text(cap)
    return result + text(envelope["keyId"]) + text(envelope["checksum"])


def signed_fixture(revision, policy):
    payload = json.dumps(policy, separators=(",", ":"), ensure_ascii=False).encode()
    envelope = {"schemaVersion": 1, "scope": SCOPE, "revision": revision, "minCapabilities": ["local.single.v1"],
                "keyId": "local-key-1", "payloadBase64": base64.b64encode(payload).decode(),
                "checksum": hashlib.sha256(payload).hexdigest(), "signatureBase64": ""}
    data = VALUES["signing-private-key"] + "\n" + base64.b64encode(signing_bytes(envelope)).decode() + "\n"
    envelope["signatureBase64"] = ops.run(["java", str(ops.ROOT / "scripts/GenerateSigningKey.java"), "sign"], data.encode()).decode().strip()
    return envelope


def verified_current_wire():
    revision = current_revision()
    wire = ops.pg_sql(f"SELECT envelope FROM resilio.policy_release WHERE application_id='{APP}' AND revision={revision};")
    envelope = json.loads(wire)
    assert envelope["scope"] == SCOPE and envelope["revision"] == revision and envelope["keyId"] == "local-key-1"
    assert hashlib.sha256(base64.b64decode(envelope["payloadBase64"])).hexdigest() == envelope["checksum"]
    data = VALUES["signing-public-key"] + "\n" + base64.b64encode(signing_bytes(envelope)).decode() + "\n" + envelope["signatureBase64"] + "\n"
    assert ops.run(["java", str(ops.ROOT / "scripts/GenerateSigningKey.java"), "verify"], data.encode()).decode().strip() == "true"
    return wire


def nacos_token():
    return ops.response_data(ops.nacos_http("/v3/auth/user/login", "POST", {
        "username": "nacos", "password": VALUES["nacos-admin-password"]}))["accessToken"]


def project(wire, token):
    ops.response_data(ops.nacos_http("/v3/admin/cs/config", "POST", {
        "namespaceId": "resilio-local-integration", "groupName": "RESILIO", "dataId": DATA_ID,
        "content": wire, "type": "json"}, token))


def restore_projection():
    global TAMPERED
    if not TAMPERED:
        return
    assert WORKERS_PAUSED, "测试恢复必须先暂停 worker"
    wire = verified_current_wire()
    with ops.forwarding("nacos", ["18848:8848"]):
        project(wire, nacos_token())
    checksum = json.loads(wire)["checksum"]
    ops.pg_sql(f"INSERT INTO resilio.audit(id,application_id,actor,action,release_id,detail) "
               f"SELECT gen_random_uuid(),'{APP}','local-acceptance','TEST_PROJECTION_RESTORED',id,'{checksum}' "
               f"FROM resilio.policy_release WHERE application_id='{APP}' AND revision={current_revision()};")
    TAMPERED = False


def happy_path():
    with ops.forwarding("control-plane", ["18080:8080"]):
        until(online_pair, "两个真实 SDK 实例上线且旧代际过期", 110)
        request("/api/v1/instances", expected=(401,))
        request("/api/v1/instances", token=VALUES["app-token"], expected=(403,))
        before = current_revision()
        policy = document()
        policy["policies"][0]["maxConcurrentCalls"] = 6
        body = command(before, policy)
        key = "it-" + uuid.uuid4().hex
        created = publish(body, key)
        duplicate = publish(body, key)
        assert duplicate["id"] == created["id"]
        conflict = copy.deepcopy(body)
        conflict["reason"] = "同键不同内容"
        # 同键不同内容要在幂等检查处判 409；而审批闸门在更前面，所以也得先为它批一笔。
        approve_command(conflict)
        admin("/api/v1/releases/create", "POST", conflict, key, expected=(409,))
        confirmed = until(lambda: applied(created), "真实发布和双 ACK")
        record("真实 PG→Nacos→双 SDK→ACK、幂等及管理鉴权", confirmed)
        revision = created["revision"]
        bodies = [command(revision, reason="竞争发布 A"), command(revision, reason="竞争发布 B")]
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            # 两笔竞争发布都必须先有各自的审批，否则闸门 403 会抢占并发用例本身。
            list(pool.map(approve_command, bodies))
            results = list(pool.map(lambda b: request("/api/v1/releases/create", "POST", b,
                                VALUES["admin-token"], "it-" + uuid.uuid4().hex, expected=(202, 409)), bodies))
        assert sorted(status for status, _ in results) == [202, 409]
        winner = next(body for status, body in results if status == 202)
        until(lambda: applied(winner), "竞争发布的唯一胜者应用")
        rollback_body = {"scope": SCOPE, "expectedRevision": winner["revision"], "reason": "真实高版本回滚"}
        approve_rollback(created["id"], rollback_body)
        rolled = admin(f"/api/v1/releases/{created['id']}/rollback", "POST",
                       rollback_body, "it-" + uuid.uuid4().hex)
        assert rolled["revision"] > winner["revision"]
        until(lambda: applied(rolled), "高版本回滚")
        record("并发 expectedRevision 唯一胜者与更高 revision 回滚", rolled)


def transaction_and_lease():
    set_workers(False)
    try:
        with ops.forwarding("control-plane", ["18080:8080"]):
            revision = current_revision()
            expected_next = revision + 1
            ops.pg_sql(f"ALTER TABLE resilio.outbox ADD CONSTRAINT resilio_acceptance_failure CHECK(revision<>{expected_next}) NOT VALID;")
            count = ops.pg_sql("SELECT count(*) FROM resilio.policy_release;")
            try:
                approve_command(command(revision))
                admin("/api/v1/releases/create", "POST", command(revision), "it-" + uuid.uuid4().hex, expected=(503,))
                assert current_revision() == revision
                assert ops.pg_sql("SELECT count(*) FROM resilio.policy_release;") == count
            finally:
                ops.pg_sql("ALTER TABLE resilio.outbox DROP CONSTRAINT IF EXISTS resilio_acceptance_failure;")
            record("真实 PG 后置 Outbox 失败使整个发布事务回滚")
            created = publish(command(revision))
            release_id = str(uuid.UUID(created["id"]))
            ghost = str(uuid.uuid4())
            ops.pg_sql(f"UPDATE resilio.outbox SET state='RUNNING',owner='{ghost}',fence=7,attempts=1,"
                       f"lease_until=clock_timestamp()+interval '90 seconds' WHERE release_id='{release_id}';")
            wire = verified_current_wire()
            with ops.forwarding("nacos", ["18848:8848"]):
                project(wire, nacos_token())
            until(lambda: admin("/api/v1/releases/" + release_id)["appliedCount"] == 2, "投递后两个真实 SDK ACK")
            assert admin("/api/v1/releases/" + release_id)["status"] != "APPLIED"
            ops.pg_sql(f"UPDATE resilio.outbox SET lease_until=clock_timestamp()-interval '1 second' WHERE release_id='{release_id}';")
        set_workers(True)
        with ops.forwarding("control-plane", ["18080:8080"]):
            until(lambda: applied(created), "租约接管后 read-back 确认")
            fence = int(ops.pg_sql(f"SELECT fence FROM resilio.outbox WHERE release_id='{release_id}';"))
            assert fence > 7
            result = ops.pg_sql(f"WITH stale AS (UPDATE resilio.outbox SET last_reason='STALE_WRITER' WHERE release_id='{release_id}' "
                                f"AND owner='{ghost}' AND fence=7 AND state='RUNNING' AND lease_until>clock_timestamp() RETURNING id) SELECT count(*) FROM stale;")
            assert result == "0"
            assert ops.pg_sql(f"SELECT last_reason FROM resilio.outbox WHERE release_id='{release_id}';") == "READ_BACK_CONFIRMED"
            record("真实双 worker 租约接管、已投递未回写恢复及旧 fence 拒写", {"releaseId": release_id, "fence": fence})
    finally:
        if WORKERS_PAUSED:
            set_workers(True)


def tamper_and_ordering():
    global TAMPERED
    set_workers(False)
    try:
        wire = verified_current_wire()
        current = json.loads(wire)
        with ops.forwarding("nacos", ["18848:8848"]), ops.forwarding("pod/sdk-example-0", ["18090:8080"]), ops.forwarding("pod/sdk-example-1", ["18091:8080"]):
            token = nacos_token()
            before = [request("/demo/status", port=p)[1]["policy"] for p in (18090, 18091)]
            variants = []
            signature = copy.deepcopy(current)
            signature["signatureBase64"] = ("A" if signature["signatureBase64"][0] != "A" else "B") + signature["signatureBase64"][1:]
            variants.append((signature, "INVALID_SIGNATURE"))
            wrong_scope = copy.deepcopy(current); wrong_scope["scope"]["application"] = "another-app"
            variants.append((wrong_scope, "SCOPE_MISMATCH"))
            # 不能写 2：多资源批次落地后 CURRENT_SCHEMA 已升为 2，verify 接受 1 和 2，
            # 写 2 等于不篡改，用例会永远等不到 UNSUPPORTED_SCHEMA。写一个明确不支持的版本号，
            # 且 schemaVersion 检查发生在签名校验之前，所以无需重签。
            schema = copy.deepcopy(current); schema["schemaVersion"] = 99
            variants.append((schema, "UNSUPPORTED_SCHEMA"))
            capabilities = copy.deepcopy(current); capabilities["minCapabilities"] = ["redis.shared.v1"]
            variants.append((capabilities, "UNSUPPORTED_CAPABILITY"))
            different = document(); different["policies"][0]["maxConcurrentCalls"] += 1
            variants.append((signed_fixture(current["revision"], different), "REVISION_CONFLICT"))
            variants.append((signed_fixture(current["revision"] + 1, {"policies": []}), "INVALID_POLICY"))
            old = json.loads(ops.pg_sql(f"SELECT envelope FROM resilio.policy_release WHERE application_id='{APP}' AND revision=0;"))
            variants.append((old, "STALE_REVISION"))
            for envelope, reason in variants:
                TAMPERED = True
                project(json.dumps(envelope), token)
                for i, port in enumerate((18090, 18091)):
                    state = until(lambda: (lambda s: s if s["policy"]["lastReason"] == reason else None)(request("/demo/status", port=port)[1]), reason, 40)
                    assert state["policy"]["revision"] == before[i]["revision"]
                    assert state["policy"]["localRevision"] == before[i]["localRevision"]
                    assert state["ready"]
                record("真实 Nacos 拒绝并保留 Last Good: " + reason)
            wire = verified_current_wire()
            project(wire, token)
            checksum = json.loads(wire)["checksum"]
            ops.pg_sql(f"INSERT INTO resilio.audit(id,application_id,actor,action,release_id,detail) "
                       f"SELECT gen_random_uuid(),'{APP}','local-acceptance','TEST_PROJECTION_RESTORED',id,'{checksum}' "
                       f"FROM resilio.policy_release WHERE application_id='{APP}' AND revision={current_revision()};")
            TAMPERED = False
            for i, port in enumerate((18090, 18091)):
                state = until(lambda: (lambda s: s if s["policy"]["lastReason"] == "APPLIED" else None)(request("/demo/status", port=port)[1]), "重复发布恢复")
                assert state["policy"]["localRevision"] == before[i]["localRevision"]
            record("真实重复投递不重复重配，成功 ACK 不倒退")
    finally:
        restore_projection()
        if WORKERS_PAUSED:
            set_workers(True)


def missing_target():
    scale("statefulset", "sdk-example", 1)
    try:
        with ops.forwarding("control-plane", ["18080:8080"]):
            created = publish(command(current_revision(), reason="验证失联目标不算成功"))
            detail = admin("/api/v1/releases/" + created["id"])
            assert detail["targetCount"] == 2
            until(lambda: admin("/api/v1/releases/" + created["id"])["status"] == "PARTIAL", "失联目标 PARTIAL", 90)
            assert admin("/api/v1/releases/" + created["id"])["appliedCount"] == 1
            record("真实 Pod 缺席不会使发布 APPLIED")
    finally:
        scale("statefulset", "sdk-example", 2)
        ops.kube("rollout", "status", "statefulset/sdk-example", "--timeout=300s", timeout=330)
    with ops.forwarding("control-plane", ["18080:8080"]):
        until(online_pair, "新实例代际注册")
        assert admin("/api/v1/releases/" + created["id"])["status"] == "PARTIAL"
        fresh = publish(command(current_revision(), reason="新代际重新冻结目标"))
        until(lambda: applied(fresh), "新目标集发布")
        record("新 Pod 不顶替旧发布目标；新发布覆盖当前代际")


def invalid_startup_and_ack_identity():
    template = json.loads(ops.kube("get", "statefulset", "sdk-example", "-o", "json"))["spec"]["template"]
    pod = {"apiVersion": "v1", "kind": "Pod", "metadata": {"name": "resilio-invalid-policy-gate",
           "namespace": ops.NAMESPACE, "labels": ops.LABELS}, "spec": copy.deepcopy(template["spec"])}
    pod["spec"]["restartPolicy"] = "Never"
    pod["spec"]["containers"][0]["env"] = [e for e in pod["spec"]["containers"][0]["env"] if e["name"] != "RESILIO_MIN_REVISION"]
    pod["spec"]["containers"][0]["env"].append({"name": "RESILIO_MIN_REVISION", "value": str(current_revision() + 1000)})
    pod["spec"]["volumes"] = [{"name": "cache", "emptyDir": {}},
                               {"name": "seed", "configMap": {"name": "resilio-invalid-seed"}}]
    ops.put_resource("ConfigMap", "resilio-invalid-seed", {"data": {"bootstrap-policy.json": "{}"}})
    existing = ops.kube("get", "pod", pod["metadata"]["name"], "--ignore-not-found", "-o", "json")
    if existing.strip():
        raise RuntimeError("已有同名验收 Pod，拒绝覆盖")
    ops.kube("create", "-f", "-", data=json.dumps(pod).encode())
    test_uid = None
    try:
        ops.kube("wait", "--for=jsonpath={.status.phase}=Running", "pod/resilio-invalid-policy-gate", "--timeout=90s")
        test_uid = json.loads(ops.kube("get", "pod", pod["metadata"]["name"], "-o", "json"))["metadata"]["uid"]
        # 运行不代表 Java 已监听；startupProbe 成功后再创建转发和做 HTTP 断言。
        until(lambda: any(c.get("started") for c in json.loads(ops.kube("get", "pod", pod["metadata"]["name"], "-o", "json"))["status"].get("containerStatuses", [])), "无合法规则样例启动", 90)
        with ops.forwarding("pod/resilio-invalid-policy-gate", ["18092:8080"]):
            request("/health/live", port=18092)
            request("/health/ready", port=18092, expected=(503,))
            request("/demo/work", port=18092, expected=(503,))
            assert request("/demo/status", port=18092)[1]["policy"]["revision"] == -1
        with ops.forwarding("control-plane", ["18080:8080"]):
            boot = str(uuid.uuid4())
            _, registration = request("/sdk/v1/register", "POST", {"scope": SCOPE, "podUid": test_uid,
                                     "bootId": boot, "capabilities": ["local.single.v1"]}, VALUES["app-token"])
            session = registration["sessionToken"]
            envelope = json.loads(verified_current_wire())
            ack = {"scope": SCOPE, "podUid": test_uid, "bootId": boot, "revision": envelope["revision"],
                   "checksum": envelope["checksum"], "result": "APPLIED", "reason": "APPLIED", "localRevision": 0}
            request("/sdk/v1/ack", "POST", ack, session, expected=(409,))
            wrong = copy.deepcopy(ack); wrong["bootId"] = str(uuid.uuid4())
            request("/sdk/v1/ack", "POST", wrong, session, expected=(403,))
            wrong = copy.deepcopy(ack); wrong["checksum"] = "0" * 64
            request("/sdk/v1/ack", "POST", wrong, session, expected=(409,))
            wrong = copy.deepcopy(ack); wrong["scope"]["application"] = "other-app"
            request("/sdk/v1/ack", "POST", wrong, session, expected=(403,))
        record("真实首次启动无合法最低版本不 Ready；错代际、越域、错 checksum 和非目标 ACK 被拒绝")
    finally:
        ops.owned(json.loads(ops.kube("get", "pod", pod["metadata"]["name"], "-o", "json")))
        ops.kube("delete", "pod", pod["metadata"]["name"], "--wait=true", "--timeout=60s")
    if test_uid:
        until(lambda: ops.pg_sql(f"SELECT count(*) FROM resilio.instance WHERE pod_uid='{test_uid}' "
                                "AND heartbeat_at>clock_timestamp()-interval '60 seconds';") == "0", "验收实例正常心跳过期", 80)


def database_restart():
    before = current_revision()
    count = int(ops.pg_sql("SELECT count(*) FROM resilio.policy_release;"))
    ops.kube("rollout", "restart", "statefulset/postgres")
    ops.kube("rollout", "status", "statefulset/postgres", "--timeout=180s", timeout=200)
    until(lambda: ops.kube("exec", "postgres-0", "--", "pg_isready", "-h", "postgres-client", "-U", "resilio_owner", "-d", "resilio", "-t", "3"), "PG TCP 恢复")
    assert current_revision() == before
    assert int(ops.pg_sql("SELECT count(*) FROM resilio.policy_release;")) == count
    record("真实治理数据库重启后不可变发布和版本水位保留")


def offline_restart():
    expected = current_revision()
    scale("deployment", "control-plane", 0)
    scale("statefulset", "nacos", 0)
    try:
        with ops.forwarding("pod/sdk-example-0", ["18090:8080"]):
            state = request("/demo/status", port=18090)[1]
            assert state["ready"] and state["policy"]["revision"] == expected
            request("/demo/work", port=18090)
        ops.kube("rollout", "restart", "statefulset/sdk-example")
        ops.kube("rollout", "status", "statefulset/sdk-example", "--timeout=300s", timeout=330)
        with ops.forwarding("pod/sdk-example-0", ["18090:8080"]), ops.forwarding("pod/sdk-example-1", ["18091:8080"]):
            for port in (18090, 18091):
                state = request("/demo/status", port=port)[1]
                assert state["ready"] and state["policy"]["revision"] == expected
                request("/demo/work", port=port)
        record("控制面与 Nacos 离线期间继续保护；SDK 重建从 PVC Last Good 恢复")
    finally:
        scale("statefulset", "nacos", 1)
        ops.kube("rollout", "status", "statefulset/nacos", "--timeout=300s", timeout=330)
        scale("deployment", "control-plane", 2)
        ops.kube("rollout", "status", "deployment/control-plane", "--timeout=300s", timeout=330)
    with ops.forwarding("control-plane", ["18080:8080"]):
        until(online_pair, "离线恢复后注册和心跳", 110)
        fresh = publish(command(current_revision(), reason="离线恢复后发布"))
        until(lambda: applied(fresh), "恢复后完整闭环")
        record("依赖恢复后新发布及 ACK 闭环恢复", fresh)


def main():
    global VALUES
    ops.preflight()
    VALUES = ops.secret_values()
    try:
        happy_path()
        transaction_and_lease()
        tamper_and_ordering()
        missing_target()
        invalid_startup_and_ack_identity()
        database_restart()
        offline_restart()
        ops.report("acceptance", {"status": "passed", "cases": RESULTS})
        print("本地真实发布闭环验收通过。", flush=True)
    except Exception as failure:
        ops.report("acceptance", {"status": "failed", "cases": RESULTS, "failureType": type(failure).__name__, "reason": str(failure)})
        raise
    finally:
        restore_projection()
        if WORKERS_PAUSED:
            set_workers(True)


if __name__ == "__main__":
    try:
        main()
    except Exception as failure:
        print("验收停止: " + str(failure), file=sys.stderr)
        sys.exit(1)
