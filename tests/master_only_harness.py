"""Memory v2 单 MASTER 过渡契约的黑盒测试夹具。

仅通过官方 CLI（`--config`）启动 Memory v2 进程，并通过公开 HTTP 接口发送请求与核对响应，
不读取或依赖任何内部存储表结构与生产源码。
"""

import json
import os
import shutil
import socket
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_JAR = ROOT / "target" / "neuralcloud-memory-2.0.0-SNAPSHOT.jar"
LEGACY_COMMIT = "a32faca8"

CHARACTER_ID = "misty-dev"
SOURCE_INSTANCE = "attention-alpha"
BOT_ACCOUNT = "12345"
AUTHOR_PEER = "67890"
OTHER_PEER = "78901"
GROUP_CONV = f"group:onebot:{BOT_ACCOUNT}:23456"
OTHER_CONV = f"group:onebot:{BOT_ACCOUNT}:99999"
AUTHOR_DM = f"c2c:onebot:{BOT_ACCOUNT}:{AUTHOR_PEER}"
OTHER_DM = f"c2c:onebot:{BOT_ACCOUNT}:{OTHER_PEER}"

NORMAL_TOKEN = "normal-service-token-0123456789abcdef0123456789"
GRANT_TOKEN = "author-channel-token-fedcba9876543210fedcba9876"


def jdk_tool(name: str) -> str:
    """优先使用 JAVA_HOME 下的 JDK 工具，回落到 PATH。"""
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        candidate = Path(java_home) / "bin" / name
        if candidate.exists():
            return str(candidate)
    return name


def free_port() -> int:
    """在回环地址申请一个临时可用 TCP 端口。"""
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def ensure_legacy_classes(fat_jar: Path) -> Path:
    """通过 `git archive a32faca8 src/main` 与 `javac` 构建并缓存升级前基线类目录。"""
    base = ROOT / "target" / "legacy-baseline" / LEGACY_COMMIT
    src_dir = base / "src"
    classes_dir = base / "classes"
    marker = base / ".compiled"
    if marker.exists():
        return classes_dir

    if base.exists():
        shutil.rmtree(base)
    src_dir.mkdir(parents=True, exist_ok=True)
    classes_dir.mkdir(parents=True, exist_ok=True)

    # 从 git 历史导出基线源码并用当前 JDK + fat JAR 依赖编译，避免修改工作树。
    archive = subprocess.Popen(
        ["git", "-C", str(ROOT), "archive", LEGACY_COMMIT, "src/main"],
        stdout=subprocess.PIPE,
    )
    untar = subprocess.Popen(["tar", "-x", "-C", str(src_dir)], stdin=archive.stdout)
    assert archive.stdout is not None
    archive.stdout.close()
    if untar.wait() != 0 or archive.wait() != 0:
        raise RuntimeError(f"导出历史基线 {LEGACY_COMMIT} 失败")

    java_files = [str(p) for p in (src_dir / "src" / "main" / "java").rglob("*.java")]
    if not java_files:
        raise RuntimeError("未在历史基线中找到 Java 源文件")

    cmd = [jdk_tool("javac"), "-encoding", "UTF-8", "-cp", str(fat_jar), "-d", str(classes_dir), *java_files]
    res = subprocess.run(cmd, check=False)
    if res.returncode != 0:
        raise RuntimeError(f"编译历史基线 {LEGACY_COMMIT} 失败")
    marker.write_text(LEGACY_COMMIT, encoding="utf-8")
    return classes_dir


class MemoryServer:
    """管理单个 Memory v2 JVM 进程及其 HTTP 调用入口的黑盒夹具。"""

    def __init__(self, data_dir: Path, jar: Path = DEFAULT_JAR, legacy_classes: Path | None = None):
        self.data_dir = data_dir
        self.jar = jar
        self.legacy_classes = legacy_classes
        self.port = free_port()
        self.base_url = f"http://127.0.0.1:{self.port}"
        self.proc: subprocess.Popen | None = None

    def start(self) -> "MemoryServer":
        """写出配置文件并启动 Memory v2 进程，等待 `/v2/health` 返回 200 就绪。"""
        self.data_dir.mkdir(parents=True, exist_ok=True)
        cfg = self.data_dir.parent / f"memory-{self.port}.properties"
        cfg.write_text(
            "\n".join([
                f"port={self.port}",
                f"dataDirectory={self.data_dir.resolve()}",
                f"characterId={CHARACTER_ID}",
                f"sourceInstance={SOURCE_INSTANCE}",
                "accessTokenEnv=NC_MEMORY_TOKEN",
                f"grantAccountId={BOT_ACCOUNT}",
                "grantAccessTokenEnv=NC_AUTHOR_BRIDGE",
            ]) + "\n",
            encoding="utf-8",
        )
        env = dict(os.environ)
        env["NC_MEMORY_TOKEN"] = NORMAL_TOKEN
        env["NC_AUTHOR_BRIDGE"] = GRANT_TOKEN

        java_bin = jdk_tool("java")
        if self.legacy_classes is not None:
            # 将历史基线类目录放在 fat JAR 之前，确保加载 a32faca8 的业务类并复用依赖库。
            cp = f"{self.legacy_classes.resolve()}{os.pathsep}{self.jar.resolve()}"
            cmd = [java_bin, "-cp", cp, "neuralcloud.memory.MemoryMain", "--config", str(cfg.resolve())]
        else:
            cmd = [java_bin, "-jar", str(self.jar.resolve()), "--config", str(cfg.resolve())]

        self.proc = subprocess.Popen(
            cmd,
            env=env,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        deadline = time.monotonic() + 20.0
        while time.monotonic() < deadline:
            if self.proc.poll() is not None:
                out, err = self.proc.communicate(timeout=2)
                raise RuntimeError(f"Memory 进程提前退出({self.proc.returncode}):\nSTDOUT:\n{out}\nSTDERR:\n{err}")
            try:
                status, _ = self.get("/v2/health", token=NORMAL_TOKEN)
                if status == 200:
                    return self
            except Exception:
                pass
            time.sleep(0.15)
        self.stop()
        raise RuntimeError("等待 Memory /v2/health 就绪超时")

    def stop(self) -> None:
        """优雅终止 Memory v2 进程并释放文件锁。"""
        if self.proc is None:
            return
        if self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=8)
            except subprocess.TimeoutExpired:
                self.proc.kill()
                self.proc.wait(timeout=5)
        self.proc = None

    def __enter__(self) -> "MemoryServer":
        return self.start()

    def __exit__(self, exc_type, exc, tb) -> None:
        self.stop()

    def request_raw(self, method: str, path: str, body: bytes | None = None, token: str | None = NORMAL_TOKEN):
        """发送原始 HTTP 请求并返回 `(status_code, parsed_json_or_none)`。"""
        headers = {}
        if token is not None:
            headers["Authorization"] = f"Bearer {token}"
        if body is not None:
            headers["Content-Type"] = "application/json; charset=utf-8"
        req = urllib.request.Request(self.base_url + path, data=body, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=10) as resp:
                raw = resp.read().decode("utf-8")
                return resp.status, (json.loads(raw) if raw.strip() else None)
        except urllib.error.HTTPError as e:
            raw = e.read().decode("utf-8")
            try:
                parsed = json.loads(raw) if raw.strip() else None
            except json.JSONDecodeError:
                parsed = {"raw": raw}
            return e.code, parsed

    def get(self, path: str, params: dict | None = None, token: str | None = NORMAL_TOKEN):
        """发送 GET 请求。"""
        if params:
            path = f"{path}?{urllib.parse.urlencode(params)}"
        return self.request_raw("GET", path, body=None, token=token)

    def post(self, path: str, payload: dict, token: str | None = NORMAL_TOKEN, raw_json: str | None = None):
        """发送 POST JSON 请求；支持通过 `raw_json` 精确控制字段顺序以验证语义等价比较。"""
        data = (raw_json if raw_json is not None else json.dumps(payload, ensure_ascii=False)).encode("utf-8")
        return self.request_raw("POST", path, body=data, token=token)


def make_context(
    conv_id: str,
    actor_id: str,
    role="MASTER",
    include_role: bool = True,
    qq: dict | None = None,
) -> dict:
    """构造符合 Memory v2 契约的 `context` 对象。"""
    ctx = {
        "character_id": CHARACTER_ID,
        "session_id": conv_id,
        "conversation_id": conv_id,
        "actor_id": actor_id,
    }
    if include_role:
        ctx["role"] = role
    if qq is not None:
        ctx["qq"] = qq
    return ctx


def make_dm_ingest(event_id: str, content: str, msg_id: str, peer_id: str = AUTHOR_PEER, role="MASTER") -> dict:
    """构造 QQ 私聊 observation 入账请求载荷。"""
    conv = f"c2c:onebot:{BOT_ACCOUNT}:{peer_id}"
    return {
        "context": make_context(conv, peer_id, role=role, qq={"account_id": BOT_ACCOUNT, "peer_id": peer_id}),
        "source_instance": SOURCE_INSTANCE,
        "event_id": event_id,
        "occurred_at": "2026-12-07T08:00:00Z",
        "content": content,
        "kind": "observation",
        "speaker": peer_id,
        "source_venue": conv,
        "privacy": "private",
        "channel": {
            "platform": "qq",
            "type": "qq_private",
            "account_id": BOT_ACCOUNT,
            "sender_id": peer_id,
            "message_id": msg_id,
            "conversation_id": conv,
        },
    }
