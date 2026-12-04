# -*- coding: utf-8 -*-
"""API 密钥存储: 文件持久化(apikeys.json), 支持生成/吊销/删除/校验, 运行时即时生效。"""
import json, os, secrets, threading, time

HERE = os.path.dirname(os.path.abspath(__file__))
STORE_PATH = os.environ.get("APIKEYS_PATH", os.path.join(HERE, "apikeys.json"))


class KeyStore:
    def __init__(self, path=STORE_PATH):
        self.path = path
        self.lock = threading.Lock()
        session_key = os.environ.get("HONGGUO_SESSION_API_KEY")
        self.ephemeral = session_key is not None
        if self.ephemeral:
            if len(session_key) != 64 or any(c not in "0123456789abcdef" for c in session_key):
                raise ValueError("Invalid desktop session credential")
            self.data = {"keys": [self._mk(session_key, "desktop session")]}
            return
        self._load()
        # 迁移: 若空且 env API_KEYS 有值, 导入(兼容旧静态密钥)
        env = [k.strip() for k in (os.environ.get("API_KEYS") or "").split(",") if k.strip()]
        if not self.data["keys"] and env:
            for k in env:
                self.data["keys"].append(self._mk(k, "迁移自API_KEYS"))
            self._save()

    def _load(self):
        try:
            self.data = json.load(open(self.path, encoding="utf-8"))
            if "keys" not in self.data:
                self.data = {"keys": []}
            return
        except FileNotFoundError:
            self.data = {"keys": []}
            return
        except Exception:
            # 文件损坏时不要静默清空(会把已发的密钥全弄丢): 把坏文件挪到一边, 再从空库启动
            try:
                os.replace(self.path, self.path + ".corrupt-" + time.strftime("%Y%m%d%H%M%S"))
            except OSError:
                pass
            self.data = {"keys": []}

    def _save(self):
        if self.ephemeral:
            return
        tmp = self.path + ".tmp"
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)   # 创建时就 0600: 不留"写完再 chmod"的可读窗口
        try:
            os.fchmod(fd, 0o600)   # 旧版本崩溃留下的 .tmp 可能是 0644: O_CREAT 的 mode 只在新建时生效, 这里统一压回 0600
        except (AttributeError, OSError):
            pass
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(self.data, f, ensure_ascii=False, indent=2)
        os.replace(tmp, self.path)

    @staticmethod
    def _mk(key, note):
        return {"key": key, "note": note, "created": time.strftime("%Y-%m-%d %H:%M:%S"),
                "enabled": True, "last_used": ""}

    def generate(self, note=""):
        with self.lock:
            key = "hg_" + secrets.token_hex(16)
            self.data["keys"].append(self._mk(key, note or ""))
            self._save()
            return key

    def revoke(self, key, enabled=False):
        with self.lock:
            found = False
            for k in self.data["keys"]:
                if k["key"] == key:
                    k["enabled"] = bool(enabled)
                    found = True
            if found:
                self._save()
            return found

    def delete(self, key):
        with self.lock:
            n = len(self.data["keys"])
            self.data["keys"] = [k for k in self.data["keys"] if k["key"] != key]
            if len(self.data["keys"]) != n:
                self._save()
                return True
            return False

    def is_valid(self, key):
        if not key:
            return False
        with self.lock:
            for k in self.data["keys"]:
                if k["key"] == key and k.get("enabled"):
                    k["last_used"] = time.strftime("%Y-%m-%d %H:%M:%S")
                    return True
            return False

    def list(self):
        with self.lock:
            # 列表里密钥打码显示(前6后4), 但返回完整供管理页复制
            return [dict(k) for k in self.data["keys"]]

    def count_enabled(self):
        with self.lock:
            return sum(1 for k in self.data["keys"] if k.get("enabled"))
