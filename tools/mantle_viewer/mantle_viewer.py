# -*- coding: utf-8 -*-
"""
象棋军师 · MantleDB 云端数据 PC 查看器（只读）。

从 MantleDB 拉取安卓端上报的命名空间（默认 xq-assist）数据：
  devices/<uuid>  设备档案与累计次数/时长
  logs/<uuid>     最近象棋分析日志摘要（云端有界覆盖）
  stats           装机计数等聚合计数
在本地 SQLite（用户目录，累积保留云端会覆盖丢失的旧日志）建缓存，
用 tkinter 表格浏览。只发 GET/list 请求，不做任何云端写入或删除。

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

MODE_CN = {"manual": "手动", "auto": "自动", "opponent": "对方"}
GAME_CN = {"tiantian": "天天象棋", "jj": "JJ象棋"}
ENGINE_CN = {"pikafish": "皮卡鱼", "eleeye": "象眼"}
SIDE_CN = {0: "红", 1: "黑", -1: "-"}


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
            "User-Agent": "xq-mantle-viewer/1.0",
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
    """GET /v2/list/<ns> -> [{path, updated_at, public_read}]。需要 key 才能看私有 entry。"""
    url = f"{BASE_URL}/v2/list/{_q(namespace)}"
    data = _http_get(url, key)
    if isinstance(data, dict):
        entries = data.get("entries", [])
    elif isinstance(data, list):
        entries = data
    else:
        entries = []
    out = []
    for e in entries:
        if isinstance(e, dict) and e.get("path"):
            out.append({
                "path": str(e["path"]),
                "updated_at": e.get("updated_at"),
                "public_read": e.get("public_read"),
            })
    return out


def get_entry(namespace: str, path: str, key: str):
    safe_path = urllib.parse.quote(path, safe="/")
    url = f"{BASE_URL}/v2/{_q(namespace)}/{safe_path}"
    return _http_get(url, key)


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
CREATE TABLE IF NOT EXISTS logs (
  log_uid TEXT PRIMARY KEY,
  device_id TEXT, ts INTEGER, mode TEXT, game TEXT, engine TEXT,
  fen TEXT, move TEXT, notation TEXT, score INTEGER, mate INTEGER,
  depth INTEGER, nodes INTEGER, ms INTEGER, side INTEGER, pov INTEGER,
  flip INTEGER, pieces INTEGER, issues INTEGER, conf REAL, json TEXT
);
CREATE INDEX IF NOT EXISTS idx_logs_dev_ts ON logs(device_id, ts);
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


def _as_float(v, default=0.0):
    try:
        return float(v)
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


def insert_logs(conn, device_id, recent):
    if not isinstance(recent, list):
        return 0
    n = 0
    for r in recent:
        if not isinstance(r, dict):
            continue
        ts = _as_int(r.get("ts"))
        move = r.get("move") or ""
        notation = r.get("notation") or ""
        uid = f"{device_id}|{ts}|{move or notation}"
        cur = conn.execute(
            """INSERT OR IGNORE INTO logs(log_uid, device_id, ts, mode, game, engine, fen, move,
                   notation, score, mate, depth, nodes, ms, side, pov, flip, pieces, issues,
                   conf, json)
               VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
            (
                uid, device_id, ts, r.get("mode"), r.get("game"), r.get("engine"),
                r.get("fen"), r.get("move"), r.get("notation"),
                r.get("score"), r.get("mate"), _as_int(r.get("depth")),
                _as_int(r.get("nodes")), _as_int(r.get("ms")),
                _as_int(r.get("side"), -1), _as_int(r.get("pov"), -1),
                1 if r.get("flip") else 0, _as_int(r.get("pieces")),
                _as_int(r.get("issues")), _as_float(r.get("conf")),
                json.dumps(r, ensure_ascii=False),
            ),
        )
        n += cur.rowcount if cur.rowcount and cur.rowcount > 0 else 0
    return n


def sync_namespace(namespace, key, progress=None):
    """list + 逐个 GET，写本地库。返回汇总 dict。progress(done,total,path) 可选回调。"""
    entries = list_entries(namespace, key)
    total = len(entries)
    n_dev = n_log = n_logrow = n_fail = 0
    installs = None
    fetched_at = int(time.time() * 1000)

    with db_connect() as conn:
        for i, e in enumerate(entries, 1):
            path = e["path"]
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
                    (path, "error", None, updated, json.dumps({"error": str(ex)}, ensure_ascii=False), fetched_at),
                )
                continue

            conn.execute(
                """INSERT INTO raw_entries(path,kind,device_id,updated_at,json,fetched_at)
                   VALUES(?,?,?,?,?,?) ON CONFLICT(path) DO UPDATE SET
                     kind=excluded.kind, device_id=excluded.device_id,
                     updated_at=excluded.updated_at, json=excluded.json, fetched_at=excluded.fetched_at""",
                (path, _kind(path), _device_of(path), updated,
                 json.dumps(body, ensure_ascii=False), fetched_at),
            )

            if path == "stats" or path.startswith("stats/"):
                if isinstance(body, dict) and "installs" in body:
                    installs = body.get("installs")
            elif path.startswith("devices/"):
                did = path.split("/", 1)[1]
                upsert_device(conn, did, body, updated or fetched_at)
                n_dev += 1
            elif path.startswith("logs/"):
                did = path.split("/", 1)[1]
                recent = body.get("recent", []) if isinstance(body, dict) else body
                n_logrow += insert_logs(conn, did, recent)
                n_log += 1

        _meta_set(conn, "last_sync", fetched_at)
        _meta_set(conn, "namespace", namespace)
        if installs is not None:
            _meta_set(conn, "installs", installs)
        conn.commit()

        dev_count = conn.execute("SELECT COUNT(*) c FROM devices").fetchone()["c"]
        log_count = conn.execute("SELECT COUNT(*) c FROM logs").fetchone()["c"]

    return {
        "entries": total, "devices": n_dev, "log_entries": n_log,
        "new_log_rows": n_logrow, "failed": n_fail, "installs": installs,
        "dev_total": dev_count, "log_total": log_count, "fetched_at": fetched_at,
    }


def _kind(path):
    if path == "stats" or path.startswith("stats/"):
        return "stats"
    if path.startswith("devices/"):
        return "device"
    if path.startswith("logs/"):
        return "logs"
    return "other"


def _device_of(path):
    for prefix in ("devices/", "logs/"):
        if path.startswith(prefix):
            return path.split("/", 1)[1]
    return None


# ---------------------------------------------------------------- 展示辅助

def fmt_ts(ms):
    try:
        ms = int(ms)
    except (TypeError, ValueError):
        return "-"
    if ms <= 0:
        return "-"
    return time.strftime("%m-%d %H:%M", time.localtime(ms / 1000))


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


def mode_cn(m):
    return MODE_CN.get(m, m or "-")


def game_cn(g):
    return GAME_CN.get(g, g or "-")


def engine_cn(e):
    return ENGINE_CN.get(e, e or "-")


def side_cn(s):
    try:
        return SIDE_CN.get(int(s), "-")
    except (TypeError, ValueError):
        return "-"


def score_text(row):
    mate = row["mate"]
    if mate is not None:
        try:
            return f"杀{int(mate)}"
        except (TypeError, ValueError):
            pass
    score = row["score"]
    if score is not None:
        try:
            return f"{int(score) / 100:+.2f}"
        except (TypeError, ValueError):
            return str(score)
    return ""


# ---------------------------------------------------------------- GUI

class Viewer(tk.Tk):
    def __init__(self):
        super().__init__()
        self.title("象棋军师 · 云端数据查看器（MantleDB 只读）")
        self.geometry("1180x760")
        self.minsize(960, 600)
        self.q = queue.Queue()
        self.log_iid = {}
        self.device_iid = {}

        init_db()
        cfg = load_config()

        self._build_top(cfg)
        self._build_summary()
        self._build_body()
        self._refresh_summary()
        self.reload_devices()

        self.after(150, self._poll_queue)
        if cfg.get("namespace") and cfg.get("key"):
            self.after(400, self.start_sync)

    # ---- 布局 ----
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
            self, text="设备 - · 日志 - · 装机 - · 上次同步 -",
            padding=(10, 4), font=("Microsoft YaHei UI", 10, "bold"),
        )
        self.summary.pack(fill="x")

    def _build_body(self):
        paned = ttk.PanedWindow(self, orient="vertical")
        paned.pack(fill="both", expand=True, padx=8, pady=(0, 8))

        top = ttk.PanedWindow(paned, orient="horizontal")
        paned.add(top, weight=3)

        # 左：设备
        left = ttk.LabelFrame(top, text="设备（装机实例）", padding=4)
        top.add(left, weight=1)
        cols = ("model", "app", "analyzes", "active", "last", "id")
        self.dev_tree = ttk.Treeview(left, columns=cols, show="headings", height=10)
        heads = [("model", "机型", 150), ("app", "版本", 70), ("analyzes", "分析", 60),
                 ("active", "时长", 80), ("last", "最近", 90), ("id", "设备ID", 110)]
        for c, t, w in heads:
            self.dev_tree.heading(c, text=t)
            self.dev_tree.column(c, width=w, anchor="w")
        self.dev_tree.pack(side="left", fill="both", expand=True)
        sb = ttk.Scrollbar(left, orient="vertical", command=self.dev_tree.yview)
        sb.pack(side="right", fill="y")
        self.dev_tree.configure(yscrollcommand=sb.set)
        self.dev_tree.bind("<<TreeviewSelect>>", self.on_device_select)

        # 右：日志
        right = ttk.LabelFrame(top, text="该设备的分析日志（本地累积）", padding=4)
        top.add(right, weight=3)
        lcols = ("ts", "mode", "game", "engine", "move", "score", "depth", "ms", "pieces")
        self.log_tree = ttk.Treeview(right, columns=lcols, show="headings", height=12)
        lheads = [("ts", "时间", 88), ("mode", "模式", 56), ("game", "游戏", 70),
                  ("engine", "引擎", 60), ("move", "着法", 150), ("score", "评分", 70),
                  ("depth", "深度", 50), ("ms", "耗时", 60), ("pieces", "子", 40)]
        for c, t, w in lheads:
            self.log_tree.heading(c, text=t)
            self.log_tree.column(c, width=w, anchor="w")
        self.log_tree.pack(side="left", fill="both", expand=True)
        lsb = ttk.Scrollbar(right, orient="vertical", command=self.log_tree.yview)
        lsb.pack(side="right", fill="y")
        self.log_tree.configure(yscrollcommand=lsb.set)
        self.log_tree.bind("<<TreeviewSelect>>", self.on_log_select)

        # 下：详情
        bottom = ttk.LabelFrame(paned, text="日志详情（FEN / 原始 JSON）", padding=4)
        paned.add(bottom, weight=2)
        self.detail = tk.Text(bottom, height=10, wrap="word", font=("Consolas", 9))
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
        self._set_status("同步中… 正在从 MantleDB 拉取")
        threading.Thread(target=self._worker, args=(ns, key), daemon=True).start()

    def _worker(self, ns, key):
        def prog(done, total, path):
            self.q.put(("progress", (done, total, path)))
        try:
            summary = sync_namespace(ns, key, prog)
            self.q.put(("done", summary))
        except Exception as e:  # noqa: BLE001 - 回传 UI 显示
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
                        f"同步完成：{payload['devices']} 设备 / {payload['log_entries']} 日志库，"
                        f"新增 {payload['new_log_rows']} 条，失败 {payload['failed']}")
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
        self.log_tree.delete(*self.log_tree.get_children())
        self.log_iid.clear()
        self._set_detail("")

    # ---- 数据展示 ----
    def _set_status(self, text):
        self.status.configure(text=text)

    def _set_detail(self, text):
        self.detail.configure(state="normal")
        self.detail.delete("1.0", "end")
        self.detail.insert("1.0", text)
        self.detail.configure(state="disabled")

    def _refresh_summary(self):
        with db_connect() as conn:
            dev = conn.execute("SELECT COUNT(*) c FROM devices").fetchone()["c"]
            logs = conn.execute("SELECT COUNT(*) c FROM logs").fetchone()["c"]
            installs = _meta_get(conn, "installs", "-")
            last = _meta_get(conn, "last_sync")
            ns = _meta_get(conn, "namespace", self.ns_var.get())
        self.summary.configure(
            text=f"命名空间 {ns}    设备 {dev} · 日志 {logs} · 装机计数 {installs}    "
                 f"上次同步 {fmt_ts(last)}")

    def reload_devices(self):
        self.dev_tree.delete(*self.dev_tree.get_children())
        self.device_iid.clear()
        with db_connect() as conn:
            rows = conn.execute(
                "SELECT * FROM devices ORDER BY COALESCE(last_seen,0) DESC").fetchall()
        for r in rows:
            did = r["device_id"]
            iid = self.dev_tree.insert(
                "", "end", iid=did,
                values=(
                    f"{r['manufacturer'] or ''} {r['model'] or ''}".strip() or "-",
                    r["app_version"] or "-",
                    r["analyzes"] if r["analyzes"] is not None else "-",
                    fmt_dur(r["active_ms"]),
                    fmt_ts(r["last_seen"]),
                    (did[:8] + "…") if did else "-",
                ))
            self.device_iid[iid] = did

    def on_device_select(self, _evt=None):
        sel = self.dev_tree.selection()
        if not sel:
            return
        did = sel[0]
        self.log_tree.delete(*self.log_tree.get_children())
        self.log_iid.clear()
        with db_connect() as conn:
            rows = conn.execute(
                "SELECT * FROM logs WHERE device_id=? ORDER BY COALESCE(ts,0) DESC LIMIT 500",
                (did,)).fetchall()
        for idx, r in enumerate(rows):
            iid = f"L{idx}"
            self.log_iid[iid] = r
            self.log_tree.insert(
                "", "end", iid=iid,
                values=(
                    fmt_ts(r["ts"]), mode_cn(r["mode"]), game_cn(r["game"]),
                    engine_cn(r["engine"]), r["notation"] or r["move"] or "-",
                    score_text(r), r["depth"] if r["depth"] is not None else "-",
                    f"{r['ms']}ms" if r["ms"] else "-",
                    r["pieces"] if r["pieces"] is not None else "-",
                ))

    def on_log_select(self, _evt=None):
        sel = self.log_tree.selection()
        if not sel:
            return
        r = self.log_iid.get(sel[0])
        if r is None:
            return
        parts = [
            f"时间: {fmt_ts(r['ts'])}    模式: {mode_cn(r['mode'])}    "
            f"游戏: {game_cn(r['game'])}    引擎: {engine_cn(r['engine'])}",
            f"着法: {r['notation'] or '-'}  ({r['move'] or '-'})    "
            f"评分: {score_text(r)}    深度: {r['depth']}    节点: {r['nodes']}    "
            f"耗时: {r['ms']}ms",
            f"轮走: {side_cn(r['side'])}    视角: {side_cn(r['pov'])}    "
            f"翻转: {'是' if r['flip'] else '否'}    棋子: {r['pieces']}    "
            f"置信: {r['conf'] if r['conf'] is not None else '-'}",
            "", "FEN:", r["fen"] or "-", "", "原始 JSON:",
        ]
        try:
            parts.append(json.dumps(json.loads(r["json"]), ensure_ascii=False, indent=2))
        except (TypeError, ValueError):
            parts.append(r["json"] or "-")
        self._set_detail("\n".join(parts))


def main():
    app = Viewer()
    app.mainloop()


if __name__ == "__main__":
    main()
