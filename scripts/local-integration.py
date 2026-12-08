"""真实本地联调编排；仅允许 docker-desktop/yakim-resilio-local，不输出秘密。"""
import argparse
import base64
import contextlib
import hashlib
import json
import os
import shutil
import urllib.error
import urllib.parse
import urllib.request
import secrets
import socket
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CONTEXT = "docker-desktop"
NAMESPACE = "yakim-resilio-local"
LABELS = {"app.kubernetes.io/part-of": "yakim-resilio", "resilio.yakim.io/environment": "local-integration"}
REPORT = ROOT / "target" / "local-integration-report"
IMAGES = ("postgres:16-alpine", "nacos/nacos-server:v3.2.4.PG", "cnne/bellsoft/liberica-openjdk:17")
NODES = ("desktop-control-plane", "desktop-worker", "desktop-worker2")
# 共享配额验收用的一次性 Redis：关闭持久化，避免上一轮的 TAT 债务污染下一轮判定。
REDIS_MANIFEST = f"""
apiVersion: apps/v1
kind: Deployment
metadata:
  name: redis
  namespace: {NAMESPACE}
  labels:
    app.kubernetes.io/part-of: yakim-resilio
    resilio.yakim.io/environment: local-integration
spec:
  replicas: 1
  selector:
    matchLabels:
      app: redis
  template:
    metadata:
      labels:
        app: redis
        app.kubernetes.io/part-of: yakim-resilio
        resilio.yakim.io/environment: local-integration
    spec:
      containers:
        - name: redis
          image: redis:7.4-alpine
          imagePullPolicy: IfNotPresent
          args: ["--save", "", "--appendonly", "no"]
          ports:
            - containerPort: 6379
          readinessProbe:
            exec:
              command: ["redis-cli", "ping"]
            initialDelaySeconds: 2
            periodSeconds: 2
          resources:
            requests: {{cpu: 50m, memory: 64Mi}}
            limits: {{cpu: 500m, memory: 256Mi}}
---
apiVersion: v1
kind: Service
metadata:
  name: redis
  namespace: {NAMESPACE}
  labels:
    app.kubernetes.io/part-of: yakim-resilio
    resilio.yakim.io/environment: local-integration
spec:
  selector:
    app: redis
  ports:
    - port: 6379
      targetPort: 6379
"""

# 真实 Redis Cluster：6 个节点（3 主 3 从）。
# 用 hostname 通告：Pod IP 在 kind 里不稳定，hostname 由 headless Service 保证可解析；
# cluster-preferred-endpoint-type hostname 让 CLUSTER SLOTS/NODES 返回主机名而不是 IP。
REDIS_CLUSTER_MANIFEST = f"""
apiVersion: v1
kind: Service
metadata:
  name: redis-cluster
  namespace: {NAMESPACE}
  labels:
    app.kubernetes.io/part-of: yakim-resilio
    resilio.yakim.io/environment: local-integration
spec:
  clusterIP: None
  selector:
    app: redis-cluster
  ports:
    - name: client
      port: 6379
    - name: bus
      port: 16379
---
apiVersion: apps/v1
kind: StatefulSet
metadata:
  name: redis-cluster
  namespace: {NAMESPACE}
  labels:
    app.kubernetes.io/part-of: yakim-resilio
    resilio.yakim.io/environment: local-integration
spec:
  serviceName: redis-cluster
  replicas: 6
  selector:
    matchLabels:
      app: redis-cluster
  template:
    metadata:
      labels:
        app: redis-cluster
        app.kubernetes.io/part-of: yakim-resilio
        resilio.yakim.io/environment: local-integration
    spec:
      terminationGracePeriodSeconds: 10
      containers:
        - name: redis
          image: redis:7.4-alpine
          imagePullPolicy: IfNotPresent
          command: ["sh", "-c"]
          args:
            - >-
              exec redis-server
              --cluster-enabled yes
              --cluster-config-file /data/nodes.conf
              --cluster-node-timeout 5000
              --appendonly no --save ""
              --cluster-announce-hostname "$(POD_NAME).redis-cluster"
              --cluster-preferred-endpoint-type hostname
          env:
            - name: POD_NAME
              valueFrom:
                fieldRef:
                  fieldPath: metadata.name
          ports:
            - containerPort: 6379
            - containerPort: 16379
          readinessProbe:
            exec:
              command: ["redis-cli", "-p", "6379", "ping"]
            initialDelaySeconds: 2
            periodSeconds: 2
          resources:
            requests: {{cpu: 50m, memory: 64Mi}}
            limits: {{cpu: 500m, memory: 128Mi}}
"""


def run(args, data=None, timeout=120):
    result = subprocess.run(args, input=data, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout)
    if result.returncode:
        # 不回显命令输入、响应正文或完整命令，避免凭据进入异常/日志。
        raise RuntimeError(f"命令失败: {args[0]} {args[1] if len(args) > 1 else ''}，退出码 {result.returncode}")
    return result.stdout


def kube(*args, data=None, timeout=120):
    return run(["kubectl", "--context", CONTEXT, "--namespace", NAMESPACE, *args], data, timeout)


def owned(item):
    labels = item.get("metadata", {}).get("labels", {})
    if any(labels.get(key) != value for key, value in LABELS.items()):
        raise RuntimeError("检测到非本项目所属资源，拒绝修改")


def report(name, data):
    REPORT.mkdir(parents=True, exist_ok=True)
    (REPORT / f"{name}.json").write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")


def preflight():
    if run(["docker", "context", "show"]).decode().strip() != "desktop-linux":
        raise RuntimeError("Docker context 必须为 desktop-linux")
    cluster = json.loads(run(["kubectl", "--context", CONTEXT, "config", "view", "--minify", "-o", "json"]))
    if not cluster["clusters"][0]["cluster"]["server"].startswith("https://127.0.0.1:"):
        raise RuntimeError("拒绝连接非本机 K8s API")
    kube("get", "--raw=/readyz", "--request-timeout=15s")
    nodes = json.loads(kube("get", "nodes", "-o", "json"))["items"]
    if {node["metadata"]["name"] for node in nodes} != set(NODES):
        raise RuntimeError("节点身份与已确认本地集群不符")
    for node in nodes:
        if not any(c["type"] == "Ready" and c["status"] == "True" for c in node["status"]["conditions"]):
            raise RuntimeError("存在未就绪节点")
    existing = kube("get", "namespace", NAMESPACE, "--ignore-not-found", "-o", "json")
    if existing.strip():
        owned(json.loads(existing))
        resources = json.loads(kube("get", "statefulsets,deployments,services,pvc,secrets,jobs,configmaps", "-o", "json"))
        for item in resources["items"]:
            if item["metadata"]["name"] == "kube-root-ca.crt":
                continue
            owned(item)
    report("preflight", {"context": CONTEXT, "namespace": NAMESPACE, "nodes": [n["metadata"]["name"] for n in nodes]})


def load_images(images=IMAGES, report_name="images"):
    evidence = []
    for image in images:
        info = json.loads(run(["docker", "image", "inspect", image]))[0]
        if info["Architecture"] != "amd64":
            raise RuntimeError("镜像架构不匹配")
        hashes = []
        for node in NODES:
            digest = hashlib.sha256()
            producer = subprocess.Popen(["docker", "save", image], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
            consumer = subprocess.Popen(["docker", "exec", "-i", node, "ctr", "-n", "k8s.io", "images", "import", "-"],
                                        stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            try:
                while chunk := producer.stdout.read(1024 * 1024):
                    digest.update(chunk)
                    consumer.stdin.write(chunk)
                consumer.stdin.close()
                if producer.wait(timeout=180) or consumer.wait(timeout=180):
                    raise RuntimeError("镜像二进制导入失败")
                hashes.append({"node": node, "archiveSha256": digest.hexdigest()})
            finally:
                producer.stdout.close()
                if not consumer.stdin.closed:
                    consumer.stdin.close()
                for process in (producer, consumer):
                    if process.poll() is None:
                        process.kill()
                        process.wait()
        evidence.append({"image": image, "id": info["Id"], "imports": hashes})
        print(f"已导入镜像: {image}", flush=True)
    report(report_name, evidence)


def ensure_secret():
    existing = kube("get", "secret", "resilio-local-credentials", "--ignore-not-found", "-o", "json")
    if existing.strip():
        owned(json.loads(existing))
        return
    if json.loads(kube("get", "pvc", "-o", "json"))["items"]:
        raise RuntimeError("已有 PVC 却缺少凭据 Secret，禁止自动重建口令")
    values = {key: secrets.token_urlsafe(36) for key in (
        "db-password", "admin-token", "app-token", "nacos-admin-password",
        "nacos-publisher-password", "nacos-reader-password", "nacos-identity")}
    values["nacos-auth-token"] = base64.b64encode(secrets.token_bytes(48)).decode()
    obj = {"apiVersion": "v1", "kind": "Secret", "metadata": {
        "name": "resilio-local-credentials", "namespace": NAMESPACE, "labels": LABELS},
        "type": "Opaque", "stringData": values}
    kube("create", "-f", "-", data=json.dumps(obj).encode())


def secret_values():
    obj = json.loads(kube("get", "secret", "resilio-local-credentials", "-o", "json"))
    owned(obj)
    return {key: base64.b64decode(value).decode() for key, value in obj["data"].items()}


@contextlib.contextmanager
def forwarding(service, ports):
    process = subprocess.Popen(["kubectl", "--context", CONTEXT, "--namespace", NAMESPACE,
                                "port-forward", service if "/" in service else f"service/{service}", "--address=127.0.0.1", *ports],
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        deadline = time.monotonic() + 30
        while True:
            if process.poll() is not None:
                raise RuntimeError("端口转发失败，检查本机端口是否占用")
            try:
                for port in ports:
                    with socket.create_connection(("127.0.0.1", int(port.split(":")[0])), timeout=1):
                        pass
                break
            except OSError:
                if time.monotonic() >= deadline:
                    raise RuntimeError("等待端口转发超时")
                time.sleep(0.25)
        yield
    finally:
        process.terminate()
        try:
            process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


def middleware():
    preflight()
    load_images()
    kube("apply", "-f", str(ROOT / "deploy/local-integration/middleware/namespace.yaml"))
    ensure_secret()
    kube("apply", "-k", str(ROOT / "deploy/local-integration/middleware"))
    for service in ("postgres", "nacos"):
        kube("rollout", "status", f"statefulset/{service}", "--timeout=300s", timeout=330)
    print("中间件已启动；TCP 就绪不代表协议能力闸门已通过。", flush=True)


def nacos_http(path, method="GET", fields=None, token=None):
    headers = {}
    if token:
        headers["accessToken"] = token
    data = urllib.parse.urlencode(fields).encode() if fields is not None else None
    request = urllib.request.Request("http://127.0.0.1:18848/nacos" + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(request, timeout=15) as response:
            return response.status, json.loads(response.read())
    except urllib.error.HTTPError as error:
        # 只返回状态码，鉴权响应可能含用户名或 token，不能记录原文。
        return error.code, None


def response_data(response):
    status, body = response
    if status != 200 or body is None or (isinstance(body, dict) and body.get("code", 0) != 0):
        code = body.get("code") if isinstance(body, dict) else None
        raise RuntimeError(f"Nacos API 未成功: HTTP {status}, code={code}")
    return body.get("data", body) if isinstance(body, dict) else body


def nacos_accounts(values):
    login_fields = {"username": "nacos", "password": values["nacos-admin-password"]}
    login = nacos_http("/v3/auth/user/login", "POST", login_fields)
    if login[0] != 200 or not isinstance(login[1], dict) or "accessToken" not in login[1]:
        response_data(nacos_http("/v3/auth/user/admin", "POST", {"password": values["nacos-admin-password"]}))
        login = nacos_http("/v3/auth/user/login", "POST", login_fields)
    admin = response_data(login)["accessToken"]
    namespaces = response_data(nacos_http("/v3/admin/core/namespace/list", token=admin))
    if not any(n["namespace"] == "resilio-local-integration" for n in namespaces):
        response_data(nacos_http("/v3/admin/core/namespace", "POST", {
            "namespaceId": "resilio-local-integration", "namespaceName": "resilio-local-integration",
            "namespaceDesc": "yakim-resilio 专用联调"}, admin))
    for role, actions in (("publisher", ("r", "w")), ("reader", ("r",))):
        username = "resilio-" + role
        password = values[f"nacos-{role}-password"]
        login = nacos_http("/v3/auth/user/login", "POST", {"username": username, "password": password})
        if login[0] != 200 or not isinstance(login[1], dict) or "accessToken" not in login[1]:
            response_data(nacos_http("/v3/auth/user", "POST", {"username": username, "password": password}, admin))
            response_data(nacos_http("/v3/auth/role", "POST", {"username": username, "role": username}, admin))
            for action in actions:
                response_data(nacos_http("/v3/auth/permission", "POST", {
                    "role": username, "resource": "resilio-local-integration:RESILIO:*", "action": action}, admin))
    # 批量订阅按 namespace 鉴权；仍限定本项目 namespace，只补读权限，不授予写权限。
    permissions = response_data(nacos_http("/v3/auth/permission/list?role=resilio-reader&pageNo=1&pageSize=100", token=admin))
    namespace_read = "resilio-local-integration:*:*"
    if not any(p["resource"] == namespace_read and p["action"] == "r" for p in permissions["pageItems"]):
        response_data(nacos_http("/v3/auth/permission", "POST", {
            "role": "resilio-reader", "resource": namespace_read, "action": "r"}, admin))
    return admin


def middleware_gate():
    preflight()
    values = secret_values()
    with forwarding("nacos", ["18848:8848", "19848:9848"]):
        admin = nacos_accounts(values)
        environment = os.environ.copy()
        environment.update({"RESILIO_IT_NACOS_SERVER": "127.0.0.1:18848",
                            "RESILIO_IT_NACOS_ADMIN_TOKEN": admin,
                            "RESILIO_IT_NACOS_ADMIN_PASSWORD": values["nacos-admin-password"],
                            "RESILIO_IT_NACOS_PUBLISHER_PASSWORD": values["nacos-publisher-password"],
                            "RESILIO_IT_NACOS_READER_PASSWORD": values["nacos-reader-password"]})
        mvn = shutil.which("mvn.cmd") or shutil.which("mvn")
        if not mvn:
            raise RuntimeError("Maven 不可用")
        result = subprocess.run([mvn, "-B", "-ntp", "-Pcontrol-plane,local-integration",
                                 "-pl", "yakim-resilio-rule-nacos", "-am", "verify"],
                                cwd=ROOT, env=environment, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=180)
        # Maven 完整日志可能包含第三方鉴权日志，只报告退出码，测试报告留在模块 target。
        if result.returncode:
            raise RuntimeError("Nacos 真实鉴权/CAS/订阅测试失败，请检查 failsafe-reports（勿公开凭据）")
        marker = secrets.token_hex(16)
        response_data(nacos_http("/v3/admin/cs/config", "POST", {
            "namespaceId": "resilio-local-integration", "groupName": "RESILIO",
            "dataId": "middleware-persistence-gate", "content": marker, "type": "text"}, admin))
    sql = ("CREATE SCHEMA IF NOT EXISTS resilio_gate; "
           "CREATE TABLE IF NOT EXISTS resilio_gate.persistence (id int primary key, marker text not null); "
           f"INSERT INTO resilio_gate.persistence VALUES (1, '{marker}') ON CONFLICT (id) DO UPDATE SET marker=excluded.marker;")
    pg_command = ["exec", "postgres-0", "--", "sh", "-c",
                  'PGCONNECT_TIMEOUT=5 PGPASSWORD="$POSTGRES_PASSWORD" exec psql -h postgres-client -U resilio_owner -d resilio -v ON_ERROR_STOP=1 -At "$@"', "--", "-c"]
    kube(*pg_command, sql)
    for name in ("postgres", "nacos"):
        owned(json.loads(kube("get", "statefulset", name, "-o", "json")))
        kube("rollout", "restart", "statefulset/" + name)
        kube("rollout", "status", "statefulset/" + name, "--timeout=300s", timeout=330)
    deadline = time.monotonic() + 60
    while True:
        try:
            saved_marker = kube(*pg_command, "SELECT marker FROM resilio_gate.persistence WHERE id=1;").decode().strip()
            break
        except RuntimeError:
            if time.monotonic() >= deadline:
                raise
            time.sleep(1)
    if saved_marker != marker:
        raise RuntimeError("PostgreSQL 重启持久化验证失败")
    with forwarding("nacos", ["18848:8848", "19848:9848"]):
        # 重启后直接登录旧管理员，不能通过重新初始化掩盖数据丢失。
        admin = response_data(nacos_http("/v3/auth/user/login", "POST", {
            "username": "nacos", "password": values["nacos-admin-password"]}))["accessToken"]
        saved = response_data(nacos_http("/v3/admin/cs/config?namespaceId=resilio-local-integration"
                                        "&groupName=RESILIO&dataId=middleware-persistence-gate", token=admin))
        if saved["content"] != marker:
            raise RuntimeError("Nacos 重启持久化验证失败")
    report("middleware-gate", {"nacosAuthCasSubscription": "passed", "postgresTcp": "passed",
                               "restartPersistence": "passed", "nacosVersion": "3.2.4", "sdkVersion": "3.2.4"})
    print("真实 PG TCP、Nacos 鉴权/只读/CAS/gRPC 订阅以及双方重启持久化闸门全部通过。")


def redis_gate():
    """真实 Redis 上的共享配额闸门：Lua GCRA、epoch CAS、故障策略、并发原子性。"""
    preflight()
    kube("apply", "-f", "-", data=REDIS_MANIFEST.encode())
    # 本地镜像仓库镜像不可用（拉取返回 500），改用与其它中间件一致的方式：
    # 直接从本机 Docker 镜像库导入各节点 containerd，不依赖外网。
    load_images(("redis:7.4-alpine",), "images-redis")
    kube("rollout", "restart", "deployment/redis")
    kube("rollout", "status", "deployment/redis", "--timeout=180s", timeout=200)
    with forwarding("redis", ["16379:6379"]):
        environment = os.environ.copy()
        # 缺少该变量时测试会直接失败，不会静默跳过。
        environment["RESILIO_TEST_REDIS_URI"] = "redis://127.0.0.1:16379"
        mvn = shutil.which("mvn.cmd") or shutil.which("mvn")
        if not mvn:
            raise RuntimeError("Maven 不可用")
        result = subprocess.run([mvn, "-B", "-ntp", "-Pcontrol-plane,local-integration",
                                 "-pl", "yakim-resilio-redis", "-am", "verify"],
                                cwd=ROOT, env=environment, stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT, timeout=900)
        if result.returncode:
            raise RuntimeError("Redis 共享配额验收失败，检查 yakim-resilio-redis/target/failsafe-reports")
    report("redis-gate", {"luaGcra": "passed", "epochCas": "passed", "failurePolicies": "passed",
                          "concurrencyAtomicity": "passed", "reactivePath": "passed",
                          "redisVersion": "7.4"})
    print("真实 Redis 上的 Lua GCRA、epoch CAS、三种故障策略与并发原子性闸门全部通过。")


def cluster_gate():
    """真实 Redis Cluster：槽路由 + hash tag 单 slot + 主从切换演练。

    说明：集群通告的是集群内主机名，Windows 宿主机上的 JVM 无法直连各节点，
    所以演练用集群内 redis-cli 完成；Java 客户端对 Cluster 的连通性不在此处证明。
    """
    preflight()
    kube("apply", "-f", "-", data=REDIS_CLUSTER_MANIFEST.encode())
    load_images(("redis:7.4-alpine",), "images-redis")
    kube("rollout", "status", "statefulset/redis-cluster", "--timeout=300s", timeout=330)

    def cli(pod, *args):
        return kube("exec", pod, "--", "redis-cli", "-p", "6379", *args).decode().strip()

    def state_ok():
        return "cluster_state:ok" in cli("redis-cluster-0", "cluster", "info")

    if not state_ok():
        hosts = [f"redis-cluster-{i}.redis-cluster:6379" for i in range(6)]
        kube("exec", "redis-cluster-0", "--", "redis-cli", "--cluster", "create", *hosts,
             "--cluster-replicas", "1", "--cluster-yes", timeout=300)
        deadline = time.monotonic() + 180
        while time.monotonic() < deadline and not state_ok():
            time.sleep(3)
        if not state_ok():
            raise RuntimeError("Redis Cluster 未能进入 cluster_state:ok")

    # 1) 槽路由 + hash tag：同一个 tag 的键落在同一个 slot，可在任意节点读写
    key = "{resilio:q:clustergate}:cfg"
    kube("exec", "redis-cluster-2", "--", "redis-cli", "-c", "set", key, "v1")
    read = kube("exec", "redis-cluster-4", "--", "redis-cli", "-c", "get", key).decode().strip()
    if read != "v1":
        raise RuntimeError(f"Cluster 槽路由失败：跨节点读回 {read!r}")
    slot = kube("exec", "redis-cluster-0", "--", "redis-cli", "-c",
                "cluster", "keyslot", key).decode().strip()

    # 2) 主从切换：找一个是从节点的 Pod，触发协调式故障转移
    replica_pod = None
    for i in range(6):
        pod = f"redis-cluster-{i}"
        role = cli(pod, "info", "replication")
        if "role:slave" in role:
            replica_pod = pod
            break
    if replica_pod is None:
        raise RuntimeError("未找到从节点，无法演练主从切换")
    cli(replica_pod, "cluster", "failover")

    deadline = time.monotonic() + 120
    promoted = False
    while time.monotonic() < deadline:
        if "role:master" in cli(replica_pod, "info", "replication") and state_ok():
            promoted = True
            break
        time.sleep(2)
    if not promoted:
        raise RuntimeError(f"{replica_pod} 未被提升为 master，或集群未恢复 ok")

    # 3) 切换后读写仍然可用（-c 跟随 MOVED）
    kube("exec", "redis-cluster-1", "--", "redis-cli", "-c", "set", key, "v2")
    after = kube("exec", "redis-cluster-3", "--", "redis-cli", "-c", "get", key).decode().strip()
    if after != "v2":
        raise RuntimeError(f"切换后读写失败：读回 {after!r}")

    # 4) Java 客户端侧：集群内跑真实探针，证明 Lettuce + Lua 在槽路由下成立。
    #    宿主机 JVM 连不进 Cluster（通告的是集群内主机名），所以必须用 Job。
    jar = ROOT / "yakim-resilio-control-plane/target/yakim-resilio-control-plane-0.1.0-SNAPSHOT.jar"
    if not jar.exists():
        raise RuntimeError("请先运行 mvn -Pcontrol-plane package，集群探针需要控制面 jar")
    digest = hashlib.sha256(jar.read_bytes()).hexdigest()[:12]
    image = f"yakim-resilio-control-plane:local-{digest}"
    run(["docker", "build", "--pull=false",
         "-f", str(ROOT / "deploy/local-integration/Dockerfile"),
         "--build-arg", f"JAR_FILE=yakim-resilio-control-plane/target/{jar.name}",
         "-t", image, str(ROOT)], timeout=300)
    load_images((image,), "images-cluster-probe")
    probe_job = f"resilio-cluster-probe-{digest}"
    kube("delete", "job", probe_job, "--ignore-not-found")
    apply_job("cluster-probe-job.yaml", image, digest)
    logs = kube("logs", f"job/{probe_job}").decode("utf-8", "replace")
    if "CLUSTER_PROBE_OK" not in logs:
        raise RuntimeError("集群探针未输出 CLUSTER_PROBE_OK：" + logs[-1500:])

    report("cluster-gate", {"clusterState": "ok", "slotRouting": "passed",
                            "hashTagSlot": slot, "failover": "passed",
                            "promotedPod": replica_pod, "postFailoverWrites": "passed",
                            "javaClientProbe": "passed"})
    print(f"真实 Redis Cluster 通过：hash tag slot={slot}，{replica_pod} 主从切换后读写正常。")


def http_probe():
    """集群内 HTTP 探针：真实 SharedQuotaInterceptor + 权威不可用，断言降级响应头。

    这是「降级可观测」最后一块证据：事件与响应头的出口是适配器而不是探针自己的代码，
    所以探针只负责发起请求与断言，不插手头的写入。
    """
    preflight()
    jar = ROOT / "yakim-resilio-control-plane/target/yakim-resilio-control-plane-0.1.0-SNAPSHOT.jar"
    if not jar.exists():
        raise RuntimeError("请先运行 mvn -Pcontrol-plane package，HTTP 探针需要控制面 jar")
    digest = hashlib.sha256(jar.read_bytes()).hexdigest()[:12]
    image = f"yakim-resilio-control-plane:local-{digest}"
    run(["docker", "build", "--pull=false",
         "-f", str(ROOT / "deploy/local-integration/Dockerfile"),
         "--build-arg", f"JAR_FILE=yakim-resilio-control-plane/target/{jar.name}",
         "-t", image, str(ROOT)], timeout=300)
    load_images((image,), "images-http-probe")
    job = f"resilio-http-probe-{digest}"
    kube("delete", "job", job, "--ignore-not-found")
    apply_job("http-probe-job.yaml", image, digest)
    logs = kube("logs", f"job/{job}").decode("utf-8", "replace")
    if "HTTP_PROBE_OK" not in logs:
        raise RuntimeError("HTTP 探针未输出 HTTP_PROBE_OK：" + logs[-2000:])
    report("http-probe", {"servletDegradedHeader": "passed", "policy": "FAIL_OPEN",
                          "authority": "unreachable"})
    print("HTTP 探针通过：权威不可用时响应携带 X-Resilio-Quota-Degraded=FAIL_OPEN。")


def quota_clean():
    """清理共享配额状态键（改算法/改身份后的迁移工具）。

    默认只统计不删除：这类操作会丢掉 GCRA 债务与缓存配置，必须显式确认。
    删除时设 RESILIO_CLEAN_APPLY=true 重跑。只动 {resilio:q:* 前缀，
    不碰 satoken:* 会话或其它键。
    """
    preflight()
    apply = os.environ.get("RESILIO_CLEAN_APPLY", "false").strip().lower() == "true"
    keys = kube("exec", "deploy/quota-redis", "--", "sh", "-c",
                "redis-cli --scan --pattern '*resilio:q:*'").decode().split()
    if not apply:
        report("quota-clean", {"matched": len(keys), "deleted": 0, "apply": False})
        print(f"只统计：匹配 {len(keys)} 个配额键；确认删除请设 RESILIO_CLEAN_APPLY=true 重跑。")
        return
    for start in range(0, len(keys), 100):
        kube("exec", "deploy/quota-redis", "--", "redis-cli", "del", *keys[start:start + 100])
    report("quota-clean", {"matched": len(keys), "deleted": len(keys), "apply": True})
    print(f"已删除 {len(keys)} 个共享配额状态键。")


def quota_gate():
    """真实 PG + Redis 上的共享配额闸门：迁移 DDL、UPSERT 递增 epoch、投影与 Lua 判定。"""
    preflight()
    values = secret_values()
    kube("apply", "-f", "-", data=REDIS_MANIFEST.encode())
    load_images(("redis:7.4-alpine",), "images-redis")
    kube("rollout", "status", "deployment/redis", "--timeout=180s", timeout=200)
    environment = os.environ.copy()
    environment.update({
        "RESILIO_TEST_DB_URL": "jdbc:postgresql://127.0.0.1:15432/resilio",
        "RESILIO_TEST_DB_USERNAME": "resilio_owner",
        "RESILIO_TEST_DB_PASSWORD": values["db-password"],
        "RESILIO_TEST_REDIS_URI": "redis://127.0.0.1:16379",
        # 每次闸门用新密钥：主体桶与生产/上一轮完全隔离。
        "RESILIO_TEST_SUBJECT_SECRET": base64.b64encode(secrets.token_bytes(32)).decode(),
    })
    mvn = shutil.which("mvn.cmd") or shutil.which("mvn")
    if not mvn:
        raise RuntimeError("Maven 不可用")
    with forwarding("postgres-client", ["15432:5432"]), forwarding("redis", ["16379:6379"]):
        result = subprocess.run([mvn, "-B", "-ntp", "-Pcontrol-plane,local-integration",
                                 "-pl", "yakim-resilio-control-plane", "-am", "verify"],
                                cwd=ROOT, env=environment, stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT, timeout=1500)
        if result.returncode:
            raise RuntimeError("共享配额 PG/Redis 验收失败，检查 yakim-resilio-control-plane/target/failsafe-reports")
    report("quota-gate", {"migrationDdl": "passed", "epochMonotonic": "passed",
                          "concurrentPublish": "passed", "projectionCursor": "passed",
                          "luaEnforcement": "passed"})
    print("真实 PostgreSQL + Redis 上的迁移 DDL、epoch 递增、投影游标与 Lua 判定闸门全部通过。")


def put_resource(kind, name, content):
    existing = kube("get", kind.lower(), name, "--ignore-not-found", "-o", "json")
    metadata = {"name": name, "namespace": NAMESPACE, "labels": LABELS}
    if existing.strip():
        current = json.loads(existing)
        owned(current)
        metadata["resourceVersion"] = current["metadata"]["resourceVersion"]
    obj = {"apiVersion": "v1", "kind": kind, "metadata": metadata, **content}
    kube("replace" if existing.strip() else "create", "-f", "-", data=json.dumps(obj).encode())


def runtime_secrets():
    current = json.loads(kube("get", "secret", "resilio-local-credentials", "-o", "json"))
    owned(current)
    values = {key: base64.b64decode(value).decode() for key, value in current["data"].items()}
    if "db-app-password" not in values:
        values["db-app-password"] = secrets.token_urlsafe(36)
    # 审批人令牌：与服务主体不同的第二把钥匙，否则四眼原则永远无法走通正向路径。
    if "reviewer-token" not in values:
        values["reviewer-token"] = secrets.token_urlsafe(36)
    # 共享配额的主体桶密钥：开启 shared-quota 后必需，缺失时启动直接因占位符解析失败而拒绝。
    if "quota-subject-secret" not in values:
        values["quota-subject-secret"] = base64.b64encode(secrets.token_bytes(32)).decode()
    # 管理台引导用户口令：只在缺失时生成，不提供默认值，重置需显式 RESILIO_CONSOLE_ADMIN_RESET。
    if "console-admin-password" not in values:
        values["console-admin-password"] = secrets.token_urlsafe(24)
    if "signing-private-key" not in values and "signing-public-key" not in values:
        generated = run(["java", str(ROOT / "scripts/GenerateSigningKey.java")]).decode().splitlines()
        if len(generated) != 2:
            raise RuntimeError("Ed25519 密钥生成失败")
        values["signing-private-key"], values["signing-public-key"] = generated
    if not values.get("signing-private-key") or not values.get("signing-public-key"):
        raise RuntimeError("密钥不完整，禁止静默轮换")
    put_resource("Secret", "resilio-local-credentials", {"type": "Opaque", "stringData": values})
    put_resource("Secret", "resilio-migration-secrets", {"type": "Opaque", "stringData": {
        "RESILIO_DB_PASSWORD": values["db-password"], "RESILIO_DB_APP_PASSWORD": values["db-app-password"]}})
    put_resource("Secret", "resilio-control-secrets", {"type": "Opaque", "stringData": {
        "RESILIO_DB_PASSWORD": values["db-app-password"], "RESILIO_ADMIN_TOKEN": values["admin-token"],
        "RESILIO_APP_TOKEN": values["app-token"], "RESILIO_NACOS_PASSWORD": values["nacos-publisher-password"],
        "RESILIO_SIGNING_PRIVATE_KEY": values["signing-private-key"], "RESILIO_SIGNING_PUBLIC_KEY": values["signing-public-key"],
        "RESILIO_REVIEWER_TOKEN": values["reviewer-token"],
        "RESILIO_SHARED_QUOTA_SUBJECT_SECRET": values["quota-subject-secret"],
        "RESILIO_CONSOLE_ADMIN_PASSWORD": values["console-admin-password"]}})
    put_resource("Secret", "resilio-sdk-secrets", {"type": "Opaque", "stringData": {
        "RESILIO_APP_TOKEN": values["app-token"], "RESILIO_NACOS_PASSWORD": values["nacos-reader-password"],
        "RESILIO_SHARED_QUOTA_SUBJECT_SECRET": values["quota-subject-secret"],
        "RESILIO_SIGNING_PUBLIC_KEY": values["signing-public-key"]}})


def pg_sql(sql):
    return kube("exec", "postgres-0", "--", "sh", "-c",
                'PGCONNECT_TIMEOUT=5 PGPASSWORD="$POSTGRES_PASSWORD" exec psql -h postgres-client -U resilio_owner -d resilio -v ON_ERROR_STOP=1 -At "$@"',
                "--", "-c", sql).decode().strip()


def apply_job(file, image, build_id):
    manifest = (ROOT / "deploy/local-integration" / file).read_text(encoding="utf-8")
    manifest = manifest.replace("BUILD_ID", build_id).replace("yakim-resilio-control-plane:local", image)
    name = (("resilio-migrate-" if file.startswith("migration")
             else "resilio-cluster-probe-" if file.startswith("cluster-probe")
             else "resilio-http-probe-" if file.startswith("http-probe")
             else "resilio-bootstrap-") + build_id)
    existing = kube("get", "job", name, "--ignore-not-found", "-o", "json")
    if existing.strip():
        owned(json.loads(existing))
    kube("apply", "-f", "-", data=manifest.encode())
    deadline = time.monotonic() + 190
    while time.monotonic() < deadline:
        job = json.loads(kube("get", "job", name, "-o", "json"))
        if job.get("status", {}).get("succeeded", 0) > 0:
            return
        if job.get("status", {}).get("failed", 0) > 0:
            # 同名 Job 失败后 kubectl apply 是空操作，不会重跑；不删掉就会把一次瞬时失败
            # 永久固化成「每次 deploy 都失败」，而且错误只说“保留现场”。
            try:
                tail = kube("logs", "job/" + name, "--tail=40").decode("utf-8", "replace")
            except Exception:
                tail = "（日志不可读）"
            kube("delete", "job", name, "--ignore-not-found")
            raise RuntimeError(f"Job 失败: {name}；已删除以便重试。最后日志：\n" + tail[-2000:])
        time.sleep(2)
    raise RuntimeError(f"Job 等待超时: {name}")


def deploy():
    preflight()
    gate = REPORT / "middleware-gate.json"
    if not gate.exists() or json.loads(gate.read_text(encoding="utf-8")).get("restartPersistence") != "passed":
        raise RuntimeError("必须先通过真实中间件闸门")
    runtime_secrets()
    # 控制面投影用独立的 quota-redis：门禁的 redis 会被 redis-gate 重启且不留持久化，
    # 共用同一实例会让门禁测试数据与应用投影配置互相污染（已实测投影 CONFLICT）。
    quota_redis = (REDIS_MANIFEST.replace("name: redis", "name: quota-redis")
                   .replace("app: redis", "app: quota-redis"))
    kube("apply", "-f", "-", data=quota_redis.encode())
    load_images(("redis:7.4-alpine",), "images-redis")
    kube("rollout", "status", "deployment/quota-redis", "--timeout=180s", timeout=200)
    images = {}
    for module in ("yakim-resilio-control-plane", "yakim-resilio-example-local"):
        jar = ROOT / module / "target" / f"{module}-0.1.0-SNAPSHOT.jar"
        if not jar.exists():
            raise RuntimeError("请先运行 mvn -Pcontrol-plane verify")
        # 产物新鲜度：jar 比源码旧就拒绝部署。
        # 否则 deploy 会拿旧 jar 镜像照样报“双副本已就绪”，排查时会误以为是代码没生效。
        newest = max((p.stat().st_mtime for p in (ROOT / module / "src").rglob("*") if p.is_file()),
                     default=0)
        if jar.stat().st_mtime < newest:
            raise RuntimeError(f"{module} 的 jar 旧于源码，请先重新 mvn -Pcontrol-plane package")
        digest = hashlib.sha256(jar.read_bytes()).hexdigest()[:12]
        image = f"{module}:local-{digest}"
        run(["docker", "build", "--pull=false", "-f", str(ROOT / "deploy/local-integration/Dockerfile"),
             "--build-arg", f"JAR_FILE={module}/target/{jar.name}", "-t", image, str(ROOT)], timeout=300)
        images[module] = image
    load_images(tuple(images.values()), "application-images")
    kube("apply", "-f", str(ROOT / "deploy/local-integration/runtime-settings.yaml"))
    build_id = images["yakim-resilio-control-plane"].rsplit("-", 1)[1]
    apply_job("migration-job.yaml", images["yakim-resilio-control-plane"], build_id)
    apply_job("bootstrap-job.yaml", images["yakim-resilio-control-plane"], build_id)
    seed = pg_sql("SELECT envelope FROM resilio.policy_release WHERE revision=0 AND application_id='00000000-0000-0000-0000-000000000001';")
    if not seed:
        raise RuntimeError("PG 中缺少已签名 seed")
    put_resource("ConfigMap", "resilio-bootstrap-policy", {"data": {"bootstrap-policy.json": seed}})
    rendered = kube("kustomize", str(ROOT / "deploy/local-integration")).decode()
    for module, image in images.items():
        rendered = rendered.replace(module + ":local", image)
    kube("apply", "-f", "-", data=rendered.encode())
    # 只改运行时配置（ConfigMap）时 Pod 不会自动重建，env 仍是旧值。
    # 不显式重启就会出现「配置改了、服务没改」这种最难查的差异，所以 deploy 总是重启。
    kube("rollout", "restart", "deployment/control-plane")
    kube("rollout", "restart", "statefulset/sdk-example")
    kube("rollout", "status", "deployment/control-plane", "--timeout=300s", timeout=330)
    kube("rollout", "status", "statefulset/sdk-example", "--timeout=300s", timeout=330)
    assert_forwarded_for_contract()
    report("deployment", {"images": images, "namespace": NAMESPACE, "controlPlaneReplicas": 2, "sdkReplicas": 2})
    print("真实控制面和 SDK 双副本已就绪；发布闭环仍需执行验收。", flush=True)


DEMO_APPS = (
    ("yakim-resilio-example-spring-mvc", "yakim-resilio-example-spring-mvc:local-demo", "example-spring-mvc"),
    ("yakim-resilio-example-spring-webflux", "yakim-resilio-example-spring-webflux:local-demo", "example-spring-webflux"),
)


def demo_gate():
    """在真实 K8s 里跑两个 Spring 接入 demo，并验证配额降级头。

    与本地单测的分工：单测证明“装配正确”，这里证明“在真实网络与容器里也正确”——
    包括 429 的 Retry-After、出站 fallback、以及配额权威不可用时的响应头。
    """
    import urllib.error
    import urllib.request

    preflight()
    for module, tag, _ in DEMO_APPS:
        jar = ROOT / module / "target" / f"{module}-0.1.0-SNAPSHOT.jar"
        if not jar.exists():
            raise RuntimeError(f"缺少 {jar.name}，请先 mvn -Pcontrol-plane package")
        run(["docker", "build", "--pull=false", "-f", str(ROOT / "deploy/local-integration/Dockerfile"),
             "--build-arg", f"JAR_FILE={module}/target/{jar.name}", "-t", tag, str(ROOT)],
            timeout=900)
    load_images(images=[tag for _, tag, _ in DEMO_APPS], report_name="demo-images")

    kube("apply", "-f", str(ROOT / "deploy/local-integration/demo-apps.yaml"))
    kube("rollout", "restart", "deployment/example-spring-mvc",
         "deployment/example-spring-webflux", "deployment/example-spring-mvc-degraded")
    for name in ("example-spring-mvc", "example-spring-webflux", "example-spring-mvc-degraded"):
        kube("rollout", "status", f"deployment/{name}", "--timeout=240s", timeout=260)

    def fetch(url, headers=None):
        request = urllib.request.Request(url, headers=headers or {})
        try:
            with urllib.request.urlopen(request, timeout=10) as response:
                return response.status, dict(response.headers), response.read().decode()
        except urllib.error.HTTPError as failure:
            return failure.code, dict(failure.headers), failure.read().decode()

    evidence = {}
    with forwarding("example-spring-mvc", ["18081:8080"]):
        base = "http://127.0.0.1:18081/api/demo"
        first = fetch(f"{base}/a")[0]
        second = fetch(f"{base}/b")[0]
        limited_status, limited_headers, limited_body = fetch(f"{base}/c")
        mapped = fetch(f"{base}/mapped/7")[0]
        untouched = fetch(f"{base}/public/ping")[0]
        # 出站熔断：下游抛错应返回 fallback，而不是 500。
        outbound_status, _, outbound_body = fetch(f"{base}/outbound?fail=true")
        evidence["mvc"] = {"allowed": [first, second], "limited": limited_status,
                           "retryAfter": limited_headers.get("Retry-After"),
                           "limitedBody": limited_body.strip(),
                           "mapped": mapped, "untouched": untouched,
                           "outbound": outbound_status, "outboundBody": outbound_body.strip()}

    with forwarding("example-spring-webflux", ["18082:8081"]):
        base = "http://127.0.0.1:18082/api/demo"
        flux = [fetch(f"{base}/a")[0], fetch(f"{base}/b")[0]]
        flux_limited = fetch(f"{base}/c")[0]
        evidence["webflux"] = {"allowed": flux, "limited": flux_limited,
                              "untouched": fetch("http://127.0.0.1:18082/public/ping")[0]}

    with forwarding("example-spring-mvc-degraded", ["18083:8080"]):
        status, headers, _ = fetch("http://127.0.0.1:18083/api/demo/x",
                                   {"X-Resilio-Subject": "alice"})
        missing = fetch("http://127.0.0.1:18083/api/demo/x")[0]
        # 降级不仅要写响应头，还要能在指标里看到——否则告警无从建。
        metric = fetch("http://127.0.0.1:18083/actuator/metrics/resilio.shared.quota.degraded")
        evidence["degraded"] = {"status": status,
                                "header": headers.get("X-Resilio-Quota-Degraded"),
                                "missingSubject": missing,
                                "metricStatus": metric[0],
                                "metricBody": metric[2].strip()[:200]}

    checks = {
        "mvc_burst": evidence["mvc"]["allowed"] == [200, 200] and evidence["mvc"]["limited"] == 429
                     and evidence["mvc"]["retryAfter"] is not None
                     and "RATE_LIMITED" in evidence["mvc"]["limitedBody"],
        "mvc_mapping": evidence["mvc"]["mapped"] == 200 and evidence["mvc"]["untouched"] == 200,
        "mvc_outbound": evidence["mvc"]["outbound"] == 200
                         and "fallback" in evidence["mvc"]["outboundBody"],
        "flux_burst": evidence["webflux"]["allowed"] == [200, 200]
                      and evidence["webflux"]["limited"] == 429,
        "flux_untouched": evidence["webflux"]["untouched"] == 200,
        "degraded_header": evidence["degraded"]["status"] == 200
                           and evidence["degraded"]["header"] == "FAIL_OPEN",
        "degraded_subject": evidence["degraded"]["missingSubject"] == 400,
        "degraded_metric": evidence["degraded"]["metricStatus"] == 200
                           and '"value":1' in evidence["degraded"]["metricBody"].replace(" ", ""),
    }
    report("demo-gate", {"checks": checks, "evidence": evidence})
    failed = [name for name, ok in checks.items() if not ok]
    print(json.dumps(evidence, ensure_ascii=False, indent=2))
    if failed:
        raise SystemExit(f"demo 集群验收失败: {failed}")
    print("DEMO_GATE_OK 真实集群：MVC/WebFlux 准入与拒绝、出站 fallback、配额降级头均符合预期。", flush=True)


def signed_gate():
    """签名快照链路自动化：Nacos 订阅 → 验签 → 注册/心跳/ACK → 治理生效。

    断言三件事：
      1) 快照生效后，发布文档中的资源放行（200）；
      2) 发布文档中没有的资源返回 503 NO_POLICY（证明资源集合来自快照，不是本地配置）；
      3) 缺必需环境变量时启动失败并给出可读错误。
    前置：已完成 deploy（控制面与 Nacos 在跑），且控制面已发布 demo-local 策略。
    """
    import subprocess
    import urllib.error
    import urllib.request

    preflight()
    module = "yakim-resilio-example-spring-mvc"
    jar = ROOT / module / "target" / f"{module}-0.1.0-SNAPSHOT.jar"
    if not jar.exists():
        raise RuntimeError(f"缺少 {jar.name}，请先 mvn -Pcontrol-plane package")
    newest = max((p.stat().st_mtime for p in (ROOT / module / "src").rglob("*") if p.is_file()), default=0)
    if jar.stat().st_mtime < newest:
        raise RuntimeError("demo jar 比源码旧，请先重新 package")

    def fetch(url, headers=None):
        request = urllib.request.Request(url, headers=headers or {})
        try:
            with urllib.request.urlopen(request, timeout=5) as response:
                return response.status, response.read().decode()
        except urllib.error.HTTPError as failure:
            return failure.code, failure.read().decode()
        except Exception:
            return 0, ""

    def wait_for(url, expected, timeout=90):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            status, body = fetch(url)
            if status == expected:
                return status, body
            time.sleep(2)
        return fetch(url)

    values = secret_values()
    env = {**os.environ,
           "SPRING_PROFILES_ACTIVE": "signed",
           "SERVER_PORT": "18085",
           "RESILIO_NACOS_SERVER": "127.0.0.1:8848",
           "RESILIO_NACOS_PASSWORD": values["nacos-reader-password"],
           "RESILIO_SIGNING_PUBLIC_KEY": values["signing-public-key"],
           "RESILIO_APP_TOKEN": values["app-token"],
           "RESILIO_CONTROL_PLANE": "http://127.0.0.1:18080",
           "RESILIO_LAST_GOOD_CACHE": "/tmp/resilio-signed-gate-last-good.json"}

    # 反向断言：缺必需变量时不能静默回落。
    negative_env = {k: v for k, v in os.environ.items()
                    if not k.startswith("RESILIO_") and k != "SPRING_PROFILES_ACTIVE"}
    negative = subprocess.run(["java", "-jar", str(jar), "--spring.profiles.active=signed"],
                              capture_output=True, text=True, encoding="utf-8", errors="replace",
                              env=negative_env, timeout=120)
    negative_ok = negative.returncode != 0 and "缺少环境变量" in (negative.stdout + negative.stderr)

    process = None
    evidence = {"negative": {"exit": negative.returncode, "ok": negative_ok}}
    try:
        with forwarding("nacos", ["8848:8848"]), forwarding("nacos", ["9848:9848"]), \
                forwarding("control-plane", ["18080:8080"]):
            process = subprocess.Popen(["java", "-jar", str(jar)], env=env,
                                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            health = wait_for("http://127.0.0.1:18085/actuator/health", 200, 60)
            governed = wait_for("http://127.0.0.1:18085/api/demo/x", 200, 90)
            mapped = fetch("http://127.0.0.1:18085/api/demo/mapped/1")
            evidence["health"] = health[0]
            evidence["governed"] = {"status": governed[0], "body": governed[1].strip()}
            evidence["mapped"] = {"status": mapped[0], "body": mapped[1].strip()}
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=15)
            except subprocess.TimeoutExpired:
                process.kill()

    checks = {
        "missing_env_fails_fast": negative_ok,
        "health_up": evidence.get("health") == 200,
        "snapshot_applied": evidence["governed"]["status"] == 200
                            and "governed" in evidence["governed"]["body"],
        "snapshot_is_authoritative": evidence["mapped"]["status"] == 503
                                     and "NO_POLICY" in evidence["mapped"]["body"],
    }
    report("signed-gate", {"checks": checks, "evidence": evidence})
    print(json.dumps(evidence, ensure_ascii=False, indent=2))
    failed = [name for name, ok in checks.items() if not ok]
    if failed:
        raise SystemExit(f"signed 链路验收失败: {failed}（确认控制面已发布 demo-local 策略）")
    print("SIGNED_GATE_OK 真实 Nacos：快照已验签并生效，且资源集合以快照为准。", flush=True)


def assert_forwarded_for_contract():
    """X-Forwarded-For 信任的部署期校验。

    开启信任时，控制面必须只能经可信入口访问（ClusterIP + Ingress）；若 Service
    本身是 NodePort/LoadBalancer，客户端可绕过代理直连并伪造该头，IP 限速等于形同虚设。
    """
    trust = kube("get", "configmap", "resilio-local-settings", "-o",
                 "jsonpath={.data.RESILIO_SECURITY_TRUST_FORWARDED_FOR}").decode().strip()
    if trust.lower() != "true":
        print("X-Forwarded-For 信任关闭：跳过服务类型校验。", flush=True)
        return
    service_type = kube("get", "svc", "control-plane", "-o",
                        "jsonpath={.spec.type}").decode().strip() or "ClusterIP"
    if service_type != "ClusterIP":
        raise SystemExit(
            f"控制面 Service 类型为 {service_type} 且开启了 X-Forwarded-For 信任："
            "直连客户端可伪造真实 IP 绕过登录限速，必须先改为 ClusterIP 并只经可信 Ingress 暴露。")
    print("X-Forwarded-For 信任已开启，且控制面为 ClusterIP：部署契约满足。", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("preflight", "middleware", "middleware-gate", "redis-gate",
                                          "cluster-gate", "http-probe", "quota-clean", "demo-gate", "signed-gate",
                                          "quota-gate", "deploy", "verify"))
    args = parser.parse_args()
    if args.action == "verify":
        subprocess.run([sys.executable, str(ROOT / "scripts/verify-local-integration.py")], check=True)
    else:
        {"preflight": preflight, "middleware": middleware, "middleware-gate": middleware_gate,
         "redis-gate": redis_gate, "cluster-gate": cluster_gate, "http-probe": http_probe,
         "quota-clean": quota_clean,
         "demo-gate": demo_gate,
         "signed-gate": signed_gate,
         "quota-gate": quota_gate, "deploy": deploy}[args.action]()


if __name__ == "__main__":
    try:
        main()
    except Exception as failure:
        print(f"执行停止: {failure}", file=sys.stderr)
        sys.exit(1)
