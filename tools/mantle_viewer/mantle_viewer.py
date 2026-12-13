# -*- coding: utf-8 -*-
"""
象棋军师 · MantleDB 云端设备/活跃查看器（只读）。

从 MantleDB 拉取安卓端上报的命名空间（默认 xq-assist）数据：
  devices/<uuid>  设备档案与使用计数（不含任何棋谱明细）
  stats           装机计数

棋谱日志（FEN/着法/评分/局面）已在 v0.12.1 按隐私精简移除：本查看器不再拉取或
展示 logs/<id>，只做设备、新增、活跃与使用量看板。本地 SQLite 仅缓存设备/统计快照。

零第三方依赖：urllib + sqlite3 + tkinter 均为 Python 标准库。
运行：python mantle_viewer.py
凭据默认读 ../../local.properties 的 mantle.namespace / mantle.key；
也可在界面填写并保存到用户目录配置（不写回项目，避免密钥进 git）。
"""

import json
import queue
import sqlite3
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

import tkinter as tk
from tkinter import ttk, messagebox

BASE_URL = "https://mantledb.sh"
APP_DIR = Path.home() / ".xq_mantle_viewer"
DB_PATH = APP_DIR / "cache.db"
CFG_PATH = APP_DIR / "config.json"
# tools/mantle_viewer/mantle_viewer.py -> 上两级是安卓端根目录
PROJECT_PROPS = Path(__file__).resolve().parents[2] / "local.properties"

DAY_MS = 86_400_000


# ---------------------------------------------------------------- 配置与凭据

def read_properties(path: Path) -> dict:
    out = {}
    try:
        for raw in path.read_text(encoding="utf-8").splitlines():
            line = raw.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            out[k.strip()] = v.strip()
    except OSError:
        pass
    return out


def load_config() -> dict:
    props = read_properties(PROJECT_PROPS)
    ns = props.get("mantle.namespace", "")
    key = props.get("mantle.key", "")
    try:
        cfg = json.loads(CFG_PATH.read_text(encoding="utf-8"))
        ns = (cfg.get("namespace") or ns).strip()
        key = (cfg.get("key") or key).strip()
    except (OSError, ValueError):
        pass
    return {"namespace": ns, "key": key}


def save_config(namespace: str, key: str) -> None:
    APP_DIR.mkdir(parents=True, exist_ok=True)
    CFG_PATH.write_text(
        json.dumps({"namespace": namespace.strip(), "key": key.strip()},
                   ensure_ascii=False, indent=2),
        encoding="utf-8",
    )


# ---------------------------------------------------------------- MantleDB 只读客户端

class MantleError(Exception):
    pass


def _http_get(url: str, key: str, timeout: int = 30):
    req = urllib.request.Request(
        url,
        headers={
            "Accept": "application/json",
            "User-Agent": "xq-mantle-viewer/1.1",
            "X-Mantle-Key": key,
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            data = resp.read()
    except urllib.error.HTTPError as e:
        detail = ""
        try:
            detail = e.read().decode("utf-8", "replace")[:200]
        except Exception:
            pass
        if e.code in (401, 403):
            raise MantleError(f"密钥无效或无权限（HTTP {e.code}）。请核对命名空间与 X-Mantle-Key。{detail}")
        if e.code == 429:
            raise MantleError("MantleDB 限流（429），请稍后再试。")
        if e.code == 404:
            raise MantleError(f"命名空间或路径不存在（404）：{url}")
        raise MantleError(f"HTTP {e.code}：{detail or e.reason}")
    except urllib.error.URLError as e:
        raise MantleError(f"网络请求失败：{e.reason}")
    try:
        return json.loads(data.decode("utf-8"))
    except (ValueError, UnicodeDecodeError):
        raise MantleError("返回内容不是有效 JSON")


def _q(s: str) -> str:
    return urllib.parse.quote(str(s), safe="")


def list_entries(namespace: str, key: str):
    """GET /v2/list/<ns> -> [{path, updated_at}]。带 key 才能看私有 entry。"""
    data = _http_get(f"{BASE_URL}/v2/list/{_q(namespace)}", key)
    if isinstance(data, dict):
        entries = data.get("entries", [])
    elif isinstance(data, list):
        entries = data
    else:
        entries = []
    out = []
    for e in entries:
        if isinstance(e, dict) and e.get("path"):
            out.append({"path": str(e["path"]), "updated_at": e.get("updated_at")})
    return out


def get_entry(namespace: str, path: str, key: str):
    safe_path = urllib.parse.quote(path, safe="/")
    return _http_get(f"{BASE_URL}/v2/{_q(namespace)}/{safe_path}", key)


# ---------------------------------------------------------------- 本地 SQLite 缓存

SCHEMA = """
CREATE TABLE IF NOT EXISTS devices (
  device_id TEXT PRIMARY KEY,
  manufacturer TEXT, model TEXT, android_release TEXT, sdk_int INTEGER,
  abi TEXT, screen TEXT, app_version TEXT,
  first_seen INTEGER, last_seen INTEGER, launches INTEGER,
  analyzes INTEGER, manual INTEGER, auto INTEGER, opponent INTEGER,
  active_ms INTEGER, last_log_ts INTEGER, json TEXT, updated_at INTEGER
);
CREATE TABLE IF NOT EXISTS raw_entries (
  path TEXT PRIMARY KEY, kind TEXT, device_id TEXT,
  updated_at INTEGER, json TEXT, fetched_at INTEGER
);
CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT);
"""


def db_connect():
    APP_DIR.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(DB_PATH), timeout=30)
    conn.row_factory = sqlite3.Row
    return conn


def init_db():
    with db_connect() as conn:
        conn.executescript(SCHEMA)
        conn.commit()


def _meta_get(conn, key, default=None):
    row = conn.execute("SELECT value FROM meta WHERE key=?", (key,)).fetchone()
    return row["value"] if row else default


def _meta_set(conn, key, value):
    conn.execute(
        "INSERT INTO meta(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
        (key, str(value)),
    )


def _as_int(v, default=0):
    try:
        return int(v)
    except (TypeError, ValueError):
        return default


def upsert_device(conn, device_id, body, updated_at):
    if not isinstance(body, dict):
        return
    did = body.get("deviceId") or device_id
    conn.execute(
        """INSERT INTO devices(device_id, manufacturer, model, android_release, sdk_int, abi,
               screen, app_version, first_seen, last_seen, launches, analyzes, manual, auto,
               opponent, active_ms, last_log_ts, json, updated_at)
           VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
           ON CONFLICT(device_id) DO UPDATE SET
             manufacturer=excluded.manufacturer, model=excluded.model,
             android_release=excluded.android_release, sdk_int=excluded.sdk_int, abi=excluded.abi,
             screen=excluded.screen, app_version=excluded.app_version,
             first_seen=excluded.first_seen, last_seen=excluded.last_seen,
             launches=excluded.launches, analyzes=excluded.analyzes, manual=excluded.manual,
             auto=excluded.auto, opponent=excluded.opponent, active_ms=excluded.active_ms,
             last_log_ts=excluded.last_log_ts, json=excluded.json, updated_at=excluded.updated_at""",
        (
            did, body.get("manufacturer"), body.get("model"), body.get("androidRelease"),
            _as_int(body.get("sdkInt")), body.get("abi"), body.get("screen"),
            body.get("appVersion"), _as_int(body.get("firstSeen")), _as_int(body.get("lastSeen")),
            _as_int(body.get("launchCount")), _as_int(body.get("analyzeCount")),
            _as_int(body.get("manualCount")), _as_int(body.get("autoCount")),
            _as_int(body.get("opponentCount")), _as_int(body.get("activeMs")),
            _as_int(body.get("lastLogTs")), json.dumps(body, ensure_ascii=False), updated_at,
        ),
    )


def sync_namespace(namespace, key, progress=None):
    """list + 逐个 GET 设备/统计 entry，写本地库。棋谱 logs/ 一律跳过（已停止上报）。"""
    entries = list_entries(namespace, key)
    total = len(entries)
    n_dev = n_fail = 0
    installs = None
    fetched_at = int(time.time() * 1000)

    with db_connect() as conn:
        for i, e in enumerate(entries, 1):
            path = e["path"]
            if path.startswith("logs/"):
                continue  # 棋谱日志已按隐私精简移除，不拉取
            updated = e.get("updated_at")
            if progress:
                progress(i, total, path)
            try:
                body = get_entry(namespace, path, key)
            except MantleError as ex:
                n_fail += 1
                conn.execute(
                    """INSERT INTO raw_entries(path,kind,device_id,updated_at,json,fetched_at)
                       VALUES(?,?,?,?,?,?) ON CONFLICT(path) DO UPDATE SET
                         updated_at=excluded.updated_at, fetched_at=excluded.fetched_at""",
                    (path, "error", None, updated,
                     json.dumps({"error": str(ex)}, ensure_ascii=False), fetched_at),
                )
                continue

            kind = "stats" if (path == "stats" or path.startswith("stats/")) else \
                "device" if path.startswith("devices/") else "other"
            device_id = path.split("/", 1)[1] if "/" in path else None
            conn.execute(
                """INSERT INTO raw_entries(path,kind,device_id,updated_at,json,fetched_at)
                   VALUES(?,?,?,?,?,?) ON CONFLICT(path) DO UPDATE SET
                     kind=excluded.kind, device_id=excluded.device_id,
                     updated_at=excluded.updated_at, json=excluded.json, fetched_at=excluded.fetched_at""",
                (path, kind, device_id, updated,
                 json.dumps(body, ensure_ascii=False), fetched_at),
            )

            if kind == "stats":
                if isinstance(body, dict) and "installs" in body:
                    installs = body.get("installs")
            elif kind == "device":
                upsert_device(conn, device_id, body, updated or fetched_at)
                n_dev += 1

        _meta_set(conn, "last_sync", fetched_at)
        _meta_set(conn, "namespace", namespace)
        if installs is not None:
            _meta_set(conn, "installs", installs)
        conn.commit()
        dev_total = conn.execute("SELECT COUNT(*) c FROM devices").fetchone()["c"]

    return {"entries": total, "devices": n_dev, "failed": n_fail,
            "installs": installs, "dev_total": dev_total, "fetched_at": fetched_at}


# ---------------------------------------------------------------- 展示辅助

def fmt_ts(ms):
    try:
        ms = int(ms)
    except (TypeError, ValueError):
        return "-"
    if ms <= 0:
        return "-"
    return time.strftime("%Y-%m-%d %H:%M", time.localtime(ms / 1000))


def fmt_dur(ms):
    try:
        ms = int(ms)
    except (TypeError, ValueError):
        return "-"
    if ms <= 0:
        return "0m"
    mins = ms // 60000
    if mins < 60:
        return f"{mins}m"
    return f"{mins // 60}h{mins % 60:02d}m"


# ---------------------------------------------------------------- GUI

class Viewer(tk.Tk):
    def __init__(self):
        super().__init__()
        self.title("象棋军师 · 设备与活跃看板（MantleDB 只读）")
        self.geometry("1060x720")
        self.minsize(860, 560)
        self.q = queue.Queue()
        self.device_iid = {}

        init_db()
        cfg = load_config()

        self._build_top(cfg)
        self._build_summary()
        self._build_body()
        self.reload_devices()
        self._refresh_summary()

        self.after(150, self._poll_queue)
        if cfg.get("namespace") and cfg.get("key"):
            self.after(400, self.start_sync)

    def _build_top(self, cfg):
        bar = ttk.Frame(self, padding=(10, 8))
        bar.pack(fill="x")
        ttk.Label(bar, text="命名空间").pack(side="left")
        self.ns_var = tk.StringVar(value=cfg.get("namespace", ""))
        ttk.Entry(bar, textvariable=self.ns_var, width=16).pack(side="left", padx=(4, 12))
        ttk.Label(bar, text="密钥").pack(side="left")
        self.key_var = tk.StringVar(value=cfg.get("key", ""))
        ttk.Entry(bar, textvariable=self.key_var, width=44, show="*").pack(side="left", padx=4)
        ttk.Button(bar, text="保存配置", command=self.save_cfg).pack(side="left", padx=6)
        self.sync_btn = ttk.Button(bar, text="刷新同步", command=self.start_sync)
        self.sync_btn.pack(side="left", padx=6)
        self.status = ttk.Label(self, text="就绪", anchor="w", padding=(10, 2), foreground="#555")
        self.status.pack(fill="x")

    def _build_summary(self):
        self.summary = ttk.Label(
            self, text="加载中…", padding=(10, 4),
            font=("Microsoft YaHei UI", 10, "bold"),
        )
        self.summary.pack(fill="x")

    def _build_body(self):
        paned = ttk.PanedWindow(self, orient="vertical")
        paned.pack(fill="both", expand=True, padx=8, pady=(0, 8))

        top = ttk.PanedWindow(paned, orient="horizontal")
        paned.add(top, weight=3)

        left = ttk.LabelFrame(top, text="设备（装机实例）", padding=4)
        top.add(left, weight=1)
        cols = ("model", "os", "app", "analyzes", "active", "launches", "last", "first", "id")
        self.dev_tree = ttk.Treeview(left, columns=cols, show="headings", height=14)
        heads = [("model", "机型", 150), ("os", "系统", 70), ("app", "版本", 90),
                 ("analyzes", "分析", 55), ("active", "时长", 75), ("launches", "启动", 50),
                 ("last", "最近活跃", 120), ("first", "首次", 120), ("id", "设备ID", 90)]
        for c, t, w in heads:
            self.dev_tree.heading(c, text=t)
            self.dev_tree.column(c, width=w, anchor="w")
        self.dev_tree.pack(side="left", fill="both", expand=True)
        sb = ttk.Scrollbar(left, orient="vertical", command=self.dev_tree.yview)
        sb.pack(side="right", fill="y")
        self.dev_tree.configure(yscrollcommand=sb.set)
        self.dev_tree.bind("<<TreeviewSelect>>", self.on_device_select)

        bottom = ttk.LabelFrame(paned, text="设备详情（使用计数，无棋谱明细）", padding=4)
        paned.add(bottom, weight=2)
        self.detail = tk.Text(bottom, height=9, wrap="word", font=("Consolas", 9))
        self.detail.pack(side="left", fill="both", expand=True)
        dsb = ttk.Scrollbar(bottom, orient="vertical", command=self.detail.yview)
        dsb.pack(side="right", fill="y")
        self.detail.configure(yscrollcommand=dsb.set, state="disabled")

    # ---- 配置 ----
    def save_cfg(self):
        ns, key = self.ns_var.get().strip(), self.key_var.get().strip()
        if not ns or not key:
            messagebox.showwarning("配置", "命名空间和密钥都不能为空")
            return
        save_config(ns, key)
        self._set_status("配置已保存到用户目录（密钥不写回项目）")

    # ---- 同步 ----
    def start_sync(self):
        ns, key = self.ns_var.get().strip(), self.key_var.get().strip()
        if not ns or not key:
            messagebox.showwarning("同步", "请先填写命名空间和密钥（或保存配置）")
            return
        self.sync_btn.configure(state="disabled")
        self._set_status("同步中… 正在从 MantleDB 拉取设备数据")
        threading.Thread(target=self._worker, args=(ns, key), daemon=True).start()

    def _worker(self, ns, key):
        def prog(done, total, path):
            self.q.put(("progress", (done, total, path)))
        try:
            self.q.put(("done", sync_namespace(ns, key, prog)))
        except Exception as e:  # noqa: BLE001 - 回传 UI
            self.q.put(("error", str(e)))

    def _poll_queue(self):
        try:
            while True:
                kind, payload = self.q.get_nowait()
                if kind == "progress":
                    done, total, path = payload
                    self._set_status(f"同步中… {done}/{total}  {path}")
                elif kind == "done":
                    self.sync_btn.configure(state="normal")
                    self._set_status(
                        f"同步完成：{payload['devices']} 台设备，失败 {payload['failed']} 项")
                    self._after_data_changed()
                elif kind == "error":
                    self.sync_btn.configure(state="normal")
                    self._set_status("同步失败：" + payload)
                    messagebox.showerror("同步失败", payload)
        except queue.Empty:
            pass
        self.after(150, self._poll_queue)

    def _after_data_changed(self):
        self._refresh_summary()
        self.reload_devices()
        self._set_detail("")

    # ---- 展示 ----
    def _set_status(self, text):
        self.status.configure(text=text)

    def _set_detail(self, text):
        self.detail.configure(state="normal")
        self.detail.delete("1.0", "end")
        self.detail.insert("1.0", text)
        self.detail.configure(state="disabled")

    def _refresh_summary(self):
        now = int(time.time() * 1000)
        with db_connect() as conn:
            total = conn.execute("SELECT COUNT(*) c FROM devices").fetchone()["c"]
            installs = _meta_get(conn, "installs", "-")
            last = _meta_get(conn, "last_sync")
            ns = _meta_get(conn, "namespace", self.ns_var.get())
            a24 = conn.execute("SELECT COUNT(*) c FROM devices WHERE COALESCE(last_seen,0)>=?",
                               (now - DAY_MS,)).fetchone()["c"]
            a7 = conn.execute("SELECT COUNT(*) c FROM devices WHERE COALESCE(last_seen,0)>=?",
                              (now - 7 * DAY_MS,)).fetchone()["c"]
            a30 = conn.execute("SELECT COUNT(*) c FROM devices WHERE COALESCE(last_seen,0)>=?",
                              (now - 30 * DAY_MS,)).fetchone()["c"]
            new7 = conn.execute("SELECT COUNT(*) c FROM devices WHERE COALESCE(first_seen,0)>=?",
                                (now - 7 * DAY_MS,)).fetchone()["c"]
        self.summary.configure(
            text=f"命名空间 {ns}    累计设备 {total}（装机计数 {installs}）    "
                 f"活跃 24h {a24} / 7d {a7} / 30d {a30}    近 7 天新增 {new7}    "
                 f"上次同步 {fmt_ts(last)}")

    def reload_devices(self):
        self.dev_tree.delete(*self.dev_tree.get_children())
        self.device_iid.clear()
        with db_connect() as conn:
            rows = conn.execute(
                "SELECT * FROM devices ORDER BY COALESCE(last_seen,0) DESC").fetchall()
        for r in rows:
            did = r["device_id"]
            iid = did
            self.device_iid[iid] = did
            self.dev_tree.insert(
                "", "end", iid=iid,
                values=(
                    f"{r['manufacturer'] or ''} {r['model'] or ''}".strip() or "-",
                    r["android_release"] or "-",
                    r["app_version"] or "-",
                    r["analyzes"] if r["analyzes"] is not None else "-",
                    fmt_dur(r["active_ms"]),
                    r["launches"] if r["launches"] is not None else "-",
                    fmt_ts(r["last_seen"]),
                    fmt_ts(r["first_seen"]),
                    (did[:8] + "…") if did else "-",
                ))

    def on_device_select(self, _evt=None):
        sel = self.dev_tree.selection()
        if not sel:
            return
        did = sel[0]
        with db_connect() as conn:
            r = conn.execute("SELECT * FROM devices WHERE device_id=?", (did,)).fetchone()
        if r is None:
            self._set_detail("")
            return
        now = int(time.time() * 1000)
        ls = r["last_seen"] or 0
        active = ("24h 内活跃" if ls >= now - DAY_MS else
                  "7 天内活跃" if ls >= now - 7 * DAY_MS else
                  "30 天内活跃" if ls >= now - 30 * DAY_MS else "超过 30 天未活跃")
        lines = [
            f"设备 ID: {did}",
            f"机型: {r['manufacturer'] or ''} {r['model'] or ''}    "
            f"系统: Android {r['android_release'] or '-'} (SDK {r['sdk_int']})    "
            f"ABI: {r['abi'] or '-'}    屏幕: {r['screen'] or '-'}",
            f"App 版本: {r['app_version'] or '-'}",
            f"首次出现: {fmt_ts(r['first_seen'])}    最近活跃: {fmt_ts(ls)}    状态: {active}",
            f"启动/会话: {r['launches'] or 0}    使用时长: {fmt_dur(r['active_ms'])}    "
            f"分析次数: {r['analyzes'] or 0}（手动 {r['manual'] or 0} / 自动 {r['auto'] or 0} / "
            f"对方 {r['opponent'] or 0}）",
            "",
            "说明: 棋谱明细（FEN/着法/评分/局面）已停止采集与上报；本看板仅含设备、活跃与使用计数。",
        ]
        try:
            lines += ["", "原始档案 JSON:", json.dumps(json.loads(r["json"]), ensure_ascii=False, indent=2)]
        except (TypeError, ValueError):
            if r["json"]:
                lines += ["", r["json"]]
        self._set_detail("\n".join(lines))


def main():
    Viewer().mainloop()


if __name__ == "__main__":
    main()
