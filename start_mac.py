# -*- coding: utf-8 -*-
"""macOS 启动器: 拉起引擎 + FastAPI 后端, 浏览器访问 http://127.0.0.1:8787/ui

与 Windows 版 desktop_bootstrap.py 的区别:
  - 不再走 Tauri 壳的 stdin/stdout 握手, 直接前台可用
  - java 可执行文件用 JAVA_HOME 或系统 java
  - /desktop/update/* 已无关(没有 exe), 忽略其失败

引擎(--engine / HONGGUO_ENGINE):
  go (默认)   —— 本地维护: 拉起 bin/hongguotv-core(来自 aston314/hongguo-tv 的 Go 核心,
                由 scripts/build-core.sh 构建或从 Releases 下载), 监听 127.0.0.1:8797。
                签名/解密/Range/账号/弹幕都在核心里, 不需要 Java。端口上已有健康核心时直接复用。
  unidbg      —— 旧路径: unidbg 签名 jar(需 JDK17+) + hongguo.py 直连实现。上游已删库, 仅作回退。
用法: python3 start_mac.py [--port 8787] [--engine go|unidbg] [--core-port 8797] [--core-path PATH] [--java PATH]
"""
import argparse
import json
import os
import secrets
import socket
import subprocess
import signal
import sys
import time
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
BACKEND = HERE / "backend"
DATA = HERE / "data"

DEFAULT_CORE_PORT = 8797


def find_java():
    """优先级: HONGGUO_JAVA env > repo 内置 JDK > ~/tools/jdk* > 系统 java(须真能跑)。"""
    import shutil
    cands = []
    env = os.environ.get("HONGGUO_JAVA")
    if env:
        cands.append(env)
    here = Path(__file__).resolve().parent
    for pat in ("runtime/jdk*/Contents/Home/bin/java",
                "../runtime/jdk*/Contents/Home/bin/java",
                "jdk*/Contents/Home/bin/java",
                "jre/Contents/Home/bin/java"):
        cands.extend(str(p) for p in sorted(here.glob(pat)))
    cands.extend(sorted(Path.home().glob("tools/jdk*/Contents/Home/bin/java")))
    cands.extend(sorted(Path.home().glob("tools/jdk*/bin/java")))
    sys_java = shutil.which("java")
    if sys_java:
        cands.append(sys_java)
    for cand in cands:
        if not cand:
            continue
        if "/" in cand and not Path(cand).exists():
            continue
        # 必须真能执行(排除 macOS /usr/bin/java stub)
        try:
            r = subprocess.run([cand, "-version"], capture_output=True, text=True, timeout=30)
            if r.returncode == 0 and "Unable to locate" not in (r.stderr or "") + (r.stdout or ""):
                return cand
        except Exception:
            continue
    return None


def wait_port_by_pid(pid, timeout=60):
    """等 pid 进程出现监听端口(lsof)。返回端口或 None。"""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            r = subprocess.run(["lsof", "-nP", "-iTCP", "-sTCP:LISTEN", "-a", "-p", str(pid)],
                               capture_output=True, text=True, timeout=5)
            for line in r.stdout.splitlines()[1:]:
                parts = line.split()
                if len(parts) >= 9:
                    addr = parts[8]
                    if addr.endswith(":*"):
                        continue
                    if ":" in addr:
                        try:
                            return int(addr.rsplit(":", 1)[1])
                        except ValueError:
                            pass
        except Exception:
            pass
        process_alive = subprocess.run(["kill", "-0", str(pid)], capture_output=True).returncode == 0
        if not process_alive:
            return None
        time.sleep(0.3)
    return None


# ---------------------------------------------------------------- Go 核心

def core_status(port, timeout=3):
    """向核心要 /api/v1/status; 不可达/不是核心返回 None。"""
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{port}/api/v1/status", timeout=timeout) as r:
            data = json.loads(r.read().decode("utf-8"))
            if data.get("ok") and data.get("service") == "hongguo-tv-core":
                return data
    except Exception:
        pass
    return None


def port_in_use(port):
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.settimeout(0.5)
        return s.connect_ex(("127.0.0.1", port)) == 0


def find_core(explicit=None):
    """定位 hongguotv-core: --core-path > HONGGUO_CORE_PATH > bin/ > ../bin/ > ~/Documents/hongguo-fusion/bin/"""
    cands = []
    if explicit:
        cands.append(Path(explicit))
    if os.environ.get("HONGGUO_CORE_PATH"):
        cands.append(Path(os.environ["HONGGUO_CORE_PATH"]))
    name = "hongguotv-core"
    cands += [HERE / "bin" / name, HERE.parent / "bin" / name,
              Path.home() / "Documents" / "hongguo-fusion" / "bin" / name]
    for c in cands:
        if c.is_file() and os.access(c, os.X_OK):
            return c
    return None


def build_core():
    """没有现成二进制时, 用 scripts/build-core.sh 现场构建(需要 Go 工具链, 见脚本头注释)。"""
    script = HERE / "scripts" / "build-core.sh"
    if not script.is_file():
        return False
    print("[start] 未找到 hongguotv-core, 尝试本地构建 …")
    r = subprocess.run(["bash", str(script)], cwd=str(HERE))
    return r.returncode == 0 and (HERE / "bin" / "hongguotv-core").is_file()


def start_core(port, explicit_path=None):
    """返回 (Popen|None, 是否复用)。端口上已有健康核心时直接复用, 不重复起。"""
    existing = core_status(port)
    if existing:
        print(f"[start] 复用已在运行的核心 {existing.get('version')} @ 127.0.0.1:{port}")
        return None, True
    if port_in_use(port):
        print(f"[start] 端口 {port} 被占用但不是 hongguo-tv-core, 请换 --core-port")
        sys.exit(1)
    core = find_core(explicit_path)
    if not core:
        if not build_core():
            print("[start] 找不到 hongguotv-core。请先运行 scripts/build-core.sh(需 Go 1.25+), "
                  "或从 GitHub Releases 下载后放到 bin/, 或用 --core-path 指定。")
            sys.exit(1)
        core = find_core(explicit_path)
        if not core:
            print("[start] 构建后仍未找到 hongguotv-core")
            sys.exit(1)
    data_dir = DATA / "core"
    data_dir.mkdir(parents=True, exist_ok=True)
    log = open(DATA / "core.log", "ab")
    proc = subprocess.Popen([str(core), "--port", str(port), "--data-dir", str(data_dir)],
                            cwd=str(core.parent), stdin=subprocess.DEVNULL,
                            stdout=log, stderr=subprocess.STDOUT)
    print(f"[start] 核心 pid={proc.pid}, 等待就绪 …")
    deadline = time.monotonic() + 40
    try:
        while time.monotonic() < deadline:
            st = core_status(port)
            if st:
                print(f"[start] 核心就绪 {st.get('version')} @ http://127.0.0.1:{port}")
                return proc, False
            if proc.poll() is not None:
                break
            time.sleep(0.4)
    except BaseException:
        # 等待就绪期间收到 SIGTERM/键盘中断(此时 main 里的 core 变量还是 None, 外面收不了它): 这里自己收
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
        raise
    proc.kill()
    tail = ""
    try:
        tail = (DATA / "core.log").read_text(encoding="utf-8", errors="ignore")[-1500:]
    except Exception:
        pass
    print("[start] 核心未能就绪; core.log 末尾:\n" + tail)
    sys.exit(1)


def _log_fh(path):
    """子进程日志落盘(不存在就创建); 返回可写文件句柄, 失败返回 DEVNULL。"""
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        return open(path, "ab")
    except OSError:
        return subprocess.DEVNULL


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8787)
    ap.add_argument("--engine", choices=["go", "unidbg"], default=os.environ.get("HONGGUO_ENGINE", "go"))
    ap.add_argument("--core-port", type=int, default=int(os.environ.get("HONGGUO_CORE_PORT", DEFAULT_CORE_PORT)))
    ap.add_argument("--core-path", default=None)
    ap.add_argument("--java", default=None)
    ap.add_argument("--no-browser", action="store_true")
    args = ap.parse_args()

    DATA.mkdir(exist_ok=True)
    signer = core = None
    # 端口被占(上一次没退干净/开了两份)就别往下走: 否则先拉起核心、开浏览器, 最后才在 bind 时报错
    if port_in_use(args.port):
        print(f"[start] 端口 {args.port} 已被占用(是否已经开了一份? 或上一份没退干净); 本进程退出。")
        sys.exit(2)
    # 子进程一旦拉起, 任何时刻收到 SIGTERM/SIGINT 都不能留孤儿: 现在就接管(不等到 uvicorn 装它的处理器)
    def _cleanup_children():
        for p in (signer, core):
            if p is not None and p.poll() is None:
                p.terminate()
                try:
                    p.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    p.kill()
    def _on_term(signum, frame):
        _cleanup_children()
        sys.exit(143)
    try:
        signal.signal(signal.SIGTERM, _on_term)
        signal.signal(signal.SIGINT, _on_term)
    except (ValueError, OSError):
        pass
    import atexit
    atexit.register(_cleanup_children)   # 拉起子进程之后、uvicorn 跑起来之前若抛异常/sys.exit, 也不留孤儿

    if args.engine == "go":
        core, reused = start_core(args.core_port, args.core_path)
        os.environ["HONGGUO_ENGINE"] = "go"
        os.environ["HONGGUO_CORE_URL"] = f"http://127.0.0.1:{args.core_port}"
        # /play 里"复制直链"的基地址: 本机默认 127.0.0.1:端口; 服务器部署由 systemd 环境变量覆盖(前端也会按页面 origin 纠正)
        os.environ.setdefault("HONGGUO_PUBLIC_BASE", f"http://127.0.0.1:{args.port}")
        print(f"[start] 引擎 = Go 核心({'复用已有进程' if reused else '本次拉起'})")
    else:
        os.environ["HONGGUO_ENGINE"] = "unidbg"
        print("[start] 引擎 = unidbg(旧签名链, 需 Java)")

    # 1) 内容配置(设备身份) — hongguo.py 导入时要读它; unidbg 引擎还用 bundled 设备身份
    cfg_path = DATA / "content-config.json"
    cfg = json.loads((BACKEND / "guest-config.json").read_text(encoding="utf-8"))
    try:
        dev = json.loads((BACKEND / "device-bundled.json").read_text(encoding="utf-8"))
        for k in ("device_id", "iid", "cdid", "channel", "openudid", "udid"):
            if dev.get(k):
                cfg["base_query"][k] = dev[k]
        (DATA / "device-bundled.json").write_text(json.dumps(dev, ensure_ascii=False, indent=1), encoding="utf-8")
    except FileNotFoundError:
        print("[start] 警告: 缺 device-bundled.json, 使用 guest-config 原样")
    cfg_path.write_text(json.dumps(cfg, ensure_ascii=False, indent=1), encoding="utf-8")
    os.environ["HONGGUO_CONTENT_CONFIG"] = str(cfg_path)

    # 2) 环境变量(两种引擎共用: api_key 鉴权/限流、数据目录、下载目录)
    key_file = DATA / "session-key.txt"
    session_key = key_file.read_text(encoding="utf-8").strip() if key_file.is_file() else ""
    if len(session_key) != 64 or any(c not in "0123456789abcdef" for c in session_key):
        session_key = secrets.token_hex(32)
    key_file.write_text(session_key, encoding="utf-8")
    key_file.chmod(0o600)
    os.environ["HONGGUO_SESSION_API_KEY"] = session_key
    os.environ["HONGGUO_BACKEND_DATA_DIR"] = str(DATA)
    os.environ["BIND_HOST"] = "127.0.0.1"
    os.environ["HONGGUO_STREAM_CACHE"] = str(DATA / "stream-cache")
    os.environ["HONGGUO_DOWNLOAD_DIR"] = str(DATA / "downloads")
    os.environ["IMPERSONATE"] = ""
    os.environ["DEVICE_POOL_SIZE"] = "0"
    for name in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy"):
        os.environ.pop(name, None)
    os.environ.pop("SIGN_SERVER", None)
    os.makedirs(str(DATA / "stream-cache"), exist_ok=True)
    os.makedirs(str(DATA / "downloads"), exist_ok=True)

    if args.engine == "unidbg":
        # 3) 起 JVM 签名服务
        java = args.java or find_java()
        if not java:
            print("[start] 找不到 java, 请装 JDK17+(brew install --cask temurin) 或 --java 指定")
            sys.exit(1)
        # 签名服务的 cwd 必须是 backend/sign: unidbg 以相对路径加载 ../capture 或 ./capture 的 so
        sign_dir = BACKEND / "sign"
        jar = sign_dir / "unidbg-sign.jar"
        if not jar.is_file():
            jar = BACKEND / "unidbg-sign.jar"
            sign_dir = BACKEND
        print(f"[start] java={java}")
        signer = subprocess.Popen(
            [java, "-Djava.net.preferIPv4Stack=true", "--add-opens", "java.base/java.lang=ALL-UNNAMED",
             "-Xmx512m", "-cp", str(jar), "com.hongguo.sign.FqTrace", "serve", "0"],
            cwd=str(sign_dir), stdin=subprocess.DEVNULL,
            stdout=_log_fh(DATA / "signer.log"), stderr=subprocess.STDOUT)   # 不要 PIPE: 没人读, JVM 写满 64KB 就会卡死
        print(f"[start] signer pid={signer.pid}, 等端口…")
        signer_port = wait_port_by_pid(signer.pid, timeout=90)
        if not signer_port:
            signer.kill()
            print("[start] 签名服务起不来; 见上")
            sys.exit(1)
        os.environ["SIGN_SERVER"] = f"http://127.0.0.1:{signer_port}"
        print(f"[start] signer ok @ http://127.0.0.1:{signer_port}")

    # 4) 起后端(uvicorn)
    sys.path.insert(0, str(BACKEND))
    os.chdir(BACKEND)
    import uvicorn
    import server  # noqa: E402
    print(f"[start] API  @  http://127.0.0.1:{args.port}/ui   (engine={args.engine})")

    # 5) 浏览器(上游 web UI 会自己处理 api_key 输入)
    if not args.no_browser:
        subprocess.Popen(["open", f"http://127.0.0.1:{args.port}/ui"])

    config = uvicorn.Config(server.app, host="127.0.0.1", port=args.port, log_config=None)
    uvi = uvicorn.Server(config)
    try:
        uvi.run()
    finally:
        _cleanup_children()   # uvicorn 正常退出(含它自己处理的 SIGTERM/SIGINT)后也要收掉子进程


if __name__ == "__main__":
    main()
