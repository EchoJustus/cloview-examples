#!/usr/bin/env python3
"""Mode B Python 3 stdlib quantitative fund worker speaking protocol "cloview-bridge/1".

Requires zero external pip packages:
  - "fund/analyze"    exact 8-step zero-lookahead signal pipeline + [zoom_start..zoom_end] KPIs
  - "fund/fetch"      live CN (Eastmoney pingzhongdata/lsjz, DayFund, 1234567 fundgz) &
                      Global (Yahoo Finance v8 query1/query2, Stooq) HTTP crawlers
  - "fund/import-csv" flexible CSV import (date,nav / FSRQ,DWJZ / Date,Close; YYYY-MM-DD & YYYY/MM/DD)
  - "fund/export-csv" 2-col NAV and 12-col signal table UTF-8 CSV export
  - "plot/render"     "fund_nav", "fund_pct", "fund_vol" 2x PNGs + aligned [left=68, right=width-20]
                      epoch-day date coordmaps sliced strictly to [zoom_start..zoom_end]
  - "widget/render"   "fund_3panel" 3-row shared-X interactive HTML widget with unified vertical
                      crosshair spike line & bidirectional zoom sync via window.cloview
"""

import csv
import datetime
import html
import io
import json
import math
import os
from pathlib import Path
import re
import shutil
import statistics
import struct
import sys
import tempfile
import time
import urllib.parse
import urllib.request
import zlib

PROTOCOL = "cloview-bridge/1"
VERSION = "0.1.0"
PLOTS = ["fund_nav", "fund_pct", "fund_vol"]
WIDGETS = ["fund_3panel"]

SIG_LOW = "\u4f4e\u4f4d"    # 低位
SIG_HIGH = "\u9ad8\u4f4d"   # 高位
SIG_WAIT = "\u7b49\u5f85"   # 等待

DEFAULT_WATCHLIST = [
    {"code": "110011", "name": "110011 \u00b7 CN Quality Growth Hybrid"},
    {"code": "510300", "name": "510300 \u00b7 CSI 300 Index ETF"},
    {"code": "VFIAX", "name": "VFIAX \u00b7 Vanguard 500 Index Admiral (USD)"},
]

OUT_DIR = Path(
    os.environ.get("CLOVIEW_FUND_OUT_DIR")
    or os.path.join(tempfile.gettempdir(), "cloview-fund-python")
)
OUT_DIR.mkdir(parents=True, exist_ok=True)

COUNTER = 0
RECENT_FILES = {}
SIGNAL_CACHE = {}

BROWSER_UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
)


# ---------------------------------------------------------------------------
# Workspace seeding, watchlist & file helpers

def resolve_app_dir():
    env_d = os.environ.get("CLOVIEW_FUND_APP_DIR")
    here = Path(__file__).resolve().parent
    cands = []
    if env_d:
        cands.append(Path(env_d))
    cands.extend([here.parent.parent, Path.cwd(), Path.cwd() / "apps" / "fund"])
    for c in cands:
        if (c / "data").is_dir():
            return c.resolve()
    return here.parent.parent.resolve()


def default_workspace_dir():
    raw = os.environ.get("CLOVIEW_FUND_WORKSPACE_DIR") or os.path.join(
        Path.home(), ".cloview-fund", "funds"
    )
    p = Path(raw)
    p.mkdir(parents=True, exist_ok=True)
    return p.resolve()


def ensure_workspace_seeded(ws_override=None):
    if isinstance(ws_override, str) and ws_override.strip():
        ws = Path(ws_override.strip())
        ws.mkdir(parents=True, exist_ok=True)
        ws = ws.resolve()
    else:
        ws = default_workspace_dir()
    data_dir = resolve_app_dir() / "data"
    for entry in DEFAULT_WATCHLIST:
        code = entry["code"]
        src = data_dir / f"{code}.csv"
        dst = ws / f"{code}.csv"
        if src.is_file() and not dst.is_file():
            shutil.copyfile(src, dst)
    wl_file = ws / "watchlist.json"
    if not wl_file.is_file():
        wl_file.write_text(json.dumps(DEFAULT_WATCHLIST, ensure_ascii=False), encoding="utf-8")
    return ws


def read_watchlist(ws):
    wl_file = ws / "watchlist.json"
    stored = None
    if wl_file.is_file():
        try:
            stored = json.loads(wl_file.read_text(encoding="utf-8"))
        except Exception:
            stored = None
    base = list(stored) if isinstance(stored, list) and stored else list(DEFAULT_WATCHLIST)
    known = {str(x.get("code", "")) for x in base if isinstance(x, dict)}
    for f in sorted(ws.glob("*.csv")):
        code = f.stem
        if code and code not in known:
            base.append({"code": code, "name": code})
            known.add(code)
    return base


def upsert_watchlist(ws, code, fund_name=None):
    cur = read_watchlist(ws)
    c = str(code).strip()
    raw_nm = str(fund_name or "").strip()
    if raw_nm:
        nm = raw_nm if raw_nm.startswith(c) else f"{c} \u00b7 {raw_nm}"
    else:
        nm = c
    found = False
    out = []
    for item in cur:
        if item.get("code") == c:
            found = True
            keep_nm = nm if (raw_nm and raw_nm != c) else item.get("name", c)
            out.append({"code": c, "name": keep_nm})
        else:
            out.append(item)
    if not found:
        out.append({"code": c, "name": nm})
    (ws / "watchlist.json").write_text(json.dumps(out, ensure_ascii=False), encoding="utf-8")
    return out


def resolve_fund_name(ws, code, explicit_name=None):
    s = str(explicit_name or "").strip()
    if s:
        return s
    for item in read_watchlist(ws):
        if item.get("code") == str(code):
            return item.get("name") or str(code)
    return str(code)


def resolve_csv_file(params):
    explicit = (params or {}).get("csv_path")
    if isinstance(explicit, str) and explicit.strip() and Path(explicit.strip()).is_file():
        return Path(explicit.strip()).resolve()
    ws = ensure_workspace_seeded((params or {}).get("workspace_dir"))
    code = str((params or {}).get("fund_code") or (params or {}).get("code") or "110011").strip() or "110011"
    return (ws / f"{code}.csv").resolve()


def sanitize_stem(tag, fallback):
    raw = str(tag or fallback)
    raw = re.sub(r"-[0-9]+$", "", raw)
    return re.sub(r"[^A-Za-z0-9_-]", "_", raw)


def forget_old_files(stem, path_str):
    files = RECENT_FILES.get(stem, []) + [path_str]
    if len(files) > 2:
        for old in files[:-2]:
            try:
                os.remove(old)
            except OSError:
                pass
        files = files[-2:]
    RECENT_FILES[stem] = files


# ---------------------------------------------------------------------------
# Date helpers, CSV codecs & Crawler wire parsers

EPOCH_DATE = datetime.date(1970, 1, 1)


def iso_to_days(iso_str):
    return (datetime.date.fromisoformat(iso_str) - EPOCH_DATE).days


def days_to_iso(days_int):
    return (EPOCH_DATE + datetime.timedelta(days=int(days_int))).isoformat()


def detect_date_token(raw):
    if not isinstance(raw, str):
        return None
    m = re.match(r"^\s*(\d{4})([-/.])(\d{1,2})\2(\d{1,2})(?:\b|\s|T|$)", raw)
    if not m:
        return None
    y, sep, mo, dy = int(m.group(1)), m.group(2), int(m.group(3)), int(m.group(4))
    try:
        dt = datetime.date(y, mo, dy)
        return dt.isoformat(), ("/" if sep == "/" else "-")
    except ValueError:
        return None


def normalize_date_str(raw):
    tok = detect_date_token(str(raw or ""))
    return tok[0] if tok else None


def parse_float_safe(v):
    if v is None or isinstance(v, bool):
        return None
    if isinstance(v, (int, float)):
        return float(v) if math.isfinite(float(v)) else None
    s = str(v).strip()
    if not s:
        return None
    try:
        d = float(s)
        return d if math.isfinite(d) else None
    except ValueError:
        return None


def merge_nav_rows(*seqs):
    by_date = {}
    for seq in seqs:
        for r in seq or []:
            iso = normalize_date_str(r.get("date"))
            nv = parse_float_safe(r.get("nav"))
            if iso and nv is not None and nv > 0.0:
                by_date[iso] = nv
    return [{"date": d, "nav": by_date[d]} for d in sorted(by_date.keys())]


def extract_csv_dated_entries(csv_text):
    text = (csv_text or "").lstrip("\ufeff")
    reader = list(csv.reader(io.StringIO(text)))
    rows = [r for r in reader if r and any(cell.strip() for cell in r)]
    if not rows:
        return []
    first = rows[0]
    header = detect_date_token(first[0]) is None
    if header:
        low_hdr = [c.strip().lower() for c in first]
        date_cands = {"date", "fsrq", "jzrq", "nav_date", "trading_date"}
        nav_cands = {"nav", "dwjz", "close", "adj close", "adj_close", "unit_nav", "value"}
        d_idx = next((i for i, h in enumerate(low_hdr) if h in date_cands), 0)
        n_idx = next((i for i, h in enumerate(low_hdr) if h in nav_cands), 1)
        data_rows = rows[1:]
    else:
        d_idx, n_idx = 0, 1
        data_rows = rows
    out = []
    for r in data_rows:
        if d_idx < len(r) and n_idx < len(r):
            tok = detect_date_token(r[d_idx])
            nv = parse_float_safe(r[n_idx])
            if tok and nv is not None and nv > 0.0:
                out.append((tok[0], tok[1], nv))
    return out


def parse_flexible_nav_csv(csv_text):
    entries = extract_csv_dated_entries(csv_text)
    return merge_nav_rows([{"date": iso, "nav": nv} for iso, _, nv in entries])


def next_date_from_csv(csv_text):
    entries = extract_csv_dated_entries(csv_text)
    if not entries:
        return None
    best_iso, best_sep, _ = max(entries, key=lambda x: x[0])
    nxt = days_to_iso(iso_to_days(best_iso) + 1)
    return nxt.replace("-", "/") if best_sep == "/" else nxt


def format_nav_csv(rows, decimals=4):
    clean = merge_nav_rows(rows)
    lines = ["date,nav"]
    for r in clean:
        lines.append(f"{r['date']},{r['nav']:.{decimals}f}")
    return "\n".join(lines) + "\n"


def format_signals_csv(sig_rows):
    hdr = "date,nav,ret,cumW,p,ema_s,ema_l,vol,raw_sig,low_run,high_run,signal_final"
    lines = [hdr]

    def fnum(v, dec):
        return "" if (v is None or not math.isfinite(float(v))) else f"{float(v):.{dec}f}"

    for r in sig_rows:
        lines.append(
            ",".join(
                [
                    str(r["date"]),
                    fnum(r["nav"], 4),
                    fnum(r["ret"], 6),
                    fnum(r["cumW"], 6),
                    fnum(r["p"], 6),
                    fnum(r["ema_s"], 6),
                    fnum(r["ema_l"], 6),
                    fnum(r["vol"], 6),
                    str(r["raw_sig"]),
                    str(int(r["low_run"])),
                    str(int(r["high_run"])),
                    str(r["signal_final"]),
                ]
            )
        )
    return "\n".join(lines) + "\n"


# ---------------------------------------------------------------------------
# Live HTTP Crawlers (CN & Global)

def http_get_text(url, headers=None, timeout=8):
    req_headers = {"User-Agent": BROWSER_UA}
    if headers:
        req_headers.update(headers)
    req = urllib.request.Request(url, headers=req_headers, method="GET")
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        raw = resp.read()
        return raw.decode("utf-8", errors="replace")


def is_cn_code(code):
    return bool(re.match(r"^\d{6}$", str(code or "").strip()))


def stooq_symbol(sym):
    s = str(sym or "").strip().lower()
    if s.endswith(".l"):
        return s[:-2] + ".uk"
    if "." in s:
        return s
    return s + ".us"


def filter_date_range(rows, start_iso, end_iso):
    out = []
    for r in rows:
        d = r["date"]
        if start_iso and d < start_iso:
            continue
        if end_iso and d > end_iso:
            continue
        out.append(r)
    return out


def parse_eastmoney_lsjz(raw_text):
    s = str(raw_text or "").strip()
    m = re.match(r"^[A-Za-z0-9_$.]+\s*\(\s*([\s\S]*)\s*\)\s*;?\s*$", s)
    body = m.group(1).strip() if m else s
    if not body:
        return [], 0
    doc = json.loads(body)
    lsjz = ((doc.get("Data") or {}).get("LSJZList")) or []
    tot = int(doc.get("TotalCount") or len(lsjz) or 0)
    rows = merge_nav_rows(
        [{"date": it.get("FSRQ"), "nav": it.get("DWJZ")} for it in lsjz if isinstance(it, dict)]
    )
    return rows, tot


def parse_eastmoney_pingzhong(js_text):
    s = str(js_text or "")
    nm_m = re.search(r'fS_name\s*=\s*"([^"]*)"', s)
    name = nm_m.group(1).strip() if nm_m else None
    arr_m = re.search(r"Data_netWorthTrend\s*=\s*(\[[\s\S]*?\])\s*;", s)
    if not arr_m:
        return name, []
    items = json.loads(arr_m.group(1))
    raw = []
    for it in items:
        if isinstance(it, dict) and isinstance(it.get("x"), (int, float)):
            nv = parse_float_safe(it.get("y"))
            if nv is not None and nv > 0.0:
                days = (int(it["x"]) + 28800000) // 86400000
                raw.append({"date": days_to_iso(days), "nav": nv})
    return name, merge_nav_rows(raw)


def parse_dayfund_pipe(raw_text):
    raw = []
    for line in str(raw_text or "").splitlines():
        t = line.strip()
        if "|" in t:
            parts = t.split("|")
            if len(parts) >= 2:
                raw.append({"date": parts[0], "nav": parts[1]})
    return merge_nav_rows(raw)


def parse_tiantian_fundgz(raw_text):
    s = str(raw_text or "").strip()
    m = re.match(r"^jsonpgz\(\s*(\{[\s\S]*\})\s*\);?$", s)
    if not m:
        return None
    try:
        obj = json.loads(m.group(1))
        gsz = parse_float_safe(obj.get("gsz"))
        gzdate = normalize_date_str(obj.get("gztime") or obj.get("jzrq") or "")
        if gsz is not None and gsz > 0.0 and gzdate:
            return {"name": (obj.get("name") or "").strip() or None, "gsz": gsz, "gzdate": gzdate}
    except Exception:
        return None
    return None


def parse_yahoo_chart(json_text):
    doc = json.loads(json_text)
    results = ((doc.get("chart") or {}).get("result")) or []
    if not results or not isinstance(results[0], dict):
        return None, []
    res = results[0]
    meta = res.get("meta") or {}
    name = (meta.get("longName") or meta.get("shortName") or meta.get("symbol") or "").strip() or None
    gmt = int(meta.get("gmtoffset") or 0)
    ts_list = res.get("timestamp") or []
    quotes = ((res.get("indicators") or {}).get("quote")) or [{}]
    closes = (quotes[0] or {}).get("close") or []
    raw = []
    for ts, cl in zip(ts_list, closes):
        nv = parse_float_safe(cl)
        if isinstance(ts, (int, float)) and nv is not None and nv > 0.0:
            days = (int(ts) + gmt) // 86400
            raw.append({"date": days_to_iso(days), "nav": nv})
    return name, merge_nav_rows(raw)


def fetch_eastmoney_pingzhong(code, start_iso, end_iso):
    ms = int(time.time() * 1000)
    url = f"https://fund.eastmoney.com/pingzhongdata/{urllib.parse.quote(code)}.js?v={ms}"
    body = http_get_text(url, {"Referer": "https://fund.eastmoney.com/"})
    name, rows = parse_eastmoney_pingzhong(body)
    filtered = filter_date_range(rows, start_iso, end_iso)
    if filtered:
        return {"name": name, "rows": filtered, "source": "cn-eastmoney-pingzhongdata"}
    return None


def fetch_eastmoney_lsjz(code, start_iso, end_iso):
    s_arg = start_iso or ""
    e_arg = end_iso or ""
    all_rows = []
    page = 1
    while page <= 40:
        ms = int(time.time() * 1000)
        url = (
            "https://api.fund.eastmoney.com/f10/lsjz?callback=undefined"
            f"&fundCode={urllib.parse.quote(code)}&pageIndex={page}&pageSize=200"
            f"&startDate={urllib.parse.quote(s_arg)}&endDate={urllib.parse.quote(e_arg)}&_={ms}"
        )
        headers = {
            "Referer": "https://fundf10.eastmoney.com/",
            "Cookie": f"st_asi=delete; nid_create_time={ms}; gvi_create_time={ms}",
        }
        rows, tot = parse_eastmoney_lsjz(http_get_text(url, headers))
        if not rows:
            break
        all_rows = merge_nav_rows(all_rows, rows)
        if tot <= page * 200:
            break
        page += 1
    filtered = filter_date_range(all_rows, start_iso, end_iso)
    if filtered:
        return {"name": None, "rows": filtered, "source": "cn-eastmoney-lsjz"}
    return None


def fetch_dayfund(code, start_iso, end_iso):
    url = f"https://m.dayfund.cn/ajs/ajaxdata.shtml?showtype=getfundvalue&fundcode={urllib.parse.quote(code)}"
    rows = filter_date_range(parse_dayfund_pipe(http_get_text(url, {"Referer": "https://m.dayfund.cn/"})), start_iso, end_iso)
    if rows:
        return {"name": None, "rows": rows, "source": "cn-dayfund"}
    return None


def fetch_tiantian_intraday(code):
    try:
        ms = int(time.time() * 1000)
        url = f"https://fundgz.1234567.com.cn/js/{urllib.parse.quote(code)}.js?rt={ms}"
        return parse_tiantian_fundgz(http_get_text(url, {"Referer": "https://fund.eastmoney.com/"}))
    except Exception:
        return None


def fetch_yahoo_v8(code, start_iso, end_iso):
    now_sec = int(time.time())
    p1 = (iso_to_days(start_iso) * 86400 - 86400) if start_iso else (now_sec - 1100 * 86400)
    p2 = (iso_to_days(end_iso) * 86400 + 86400) if end_iso else (now_sec + 86400)
    last_err = None
    for host in ("query1.finance.yahoo.com", "query2.finance.yahoo.com"):
        try:
            url = f"https://{host}/v8/finance/chart/{urllib.parse.quote(code)}?period1={p1}&period2={p2}&interval=1d"
            name, rows = parse_yahoo_chart(http_get_text(url, {"Accept": "application/json"}))
            filtered = filter_date_range(rows, start_iso, end_iso)
            if filtered:
                return {"name": name, "rows": filtered, "source": f"global-yahoo ({host})"}
        except Exception as exc:
            last_err = exc
    if last_err:
        raise last_err
    return None


def fetch_stooq(code, start_iso, end_iso):
    sym = stooq_symbol(code)
    d1 = (start_iso or "2023-01-01").replace("-", "")
    d2 = (end_iso or datetime.datetime.now(datetime.timezone.utc).date().isoformat()).replace("-", "")
    url = f"https://stooq.com/q/d/l/?s={urllib.parse.quote(sym)}&d1={d1}&d2={d2}&i=d"
    body = http_get_text(url)
    if body.strip().lower().startswith("no data"):
        return None
    rows = filter_date_range(parse_flexible_nav_csv(body), start_iso, end_iso)
    if rows:
        return {"name": code, "rows": rows, "source": "global-stooq"}
    return None


def crawl_fund(code, source, start_iso, end_iso, incremental):
    src = str(source or "auto").strip().lower()
    cn = is_cn_code(code)
    if src == "cn-eastmoney":
        fns = [fetch_eastmoney_lsjz, fetch_eastmoney_pingzhong] if incremental else [fetch_eastmoney_pingzhong, fetch_eastmoney_lsjz]
    elif src == "cn-dayfund":
        fns = [fetch_dayfund, fetch_eastmoney_lsjz, fetch_eastmoney_pingzhong]
    elif src == "global-yahoo":
        fns = [fetch_yahoo_v8]
    elif src == "global-stooq":
        fns = [fetch_stooq, fetch_yahoo_v8]
    else:
        if cn:
            fns = [fetch_eastmoney_lsjz, fetch_eastmoney_pingzhong, fetch_dayfund] if incremental else [fetch_eastmoney_pingzhong, fetch_eastmoney_lsjz, fetch_dayfund]
        else:
            fns = [fetch_yahoo_v8, fetch_stooq]
    errs = []
    for fn in fns:
        try:
            res = fn(code, start_iso, end_iso)
            if res and res.get("rows"):
                return res
        except Exception as exc:
            errs.append(str(exc))
    raise RuntimeError(f"All live data sources failed for '{code}': {'; '.join(errs)}")


# ---------------------------------------------------------------------------
# Exact 8-Step Quantitative Signal Pipeline

def clamp_int(v, lo, hi, fallback):
    d = parse_float_safe(v)
    n = int(round(d)) if d is not None else int(fallback)
    return max(int(lo), min(int(hi), n))


def clamp_float(v, lo, hi, fallback):
    d = parse_float_safe(v)
    val = d if d is not None else float(fallback)
    return max(float(lo), min(float(hi), val))


def normalize_params(raw):
    m = raw or {}
    return {
        "w": clamp_int(m.get("w"), 5, 60, 20),
        "ema_s": clamp_int(m.get("ema_s"), 5, 60, 20),
        "ema_l": clamp_int(m.get("ema_l"), 20, 180, 60),
        "q_low": clamp_float(m.get("q_low"), 0.05, 0.45, 0.20),
        "q_high": clamp_float(m.get("q_high"), 0.55, 0.95, 0.80),
        "vol_mult": clamp_float(m.get("vol_mult"), 0.5, 3.0, 1.2),
        "m_confirm": clamp_int(m.get("m_confirm"), 1, 10, 4),
        "hold_min": clamp_int(m.get("hold_min"), 1, 30, 9),
    }


def prepare_nav_rows(raw_rows, opts):
    base = merge_nav_rows(raw_rows)
    est_on = bool((opts or {}).get("append_estimate"))
    est_v = parse_float_safe((opts or {}).get("estimate_nav"))
    t_iso = str((opts or {}).get("today_iso") or "").strip() or datetime.datetime.now(datetime.timezone.utc).date().isoformat()
    if est_on and est_v is not None and est_v > 0.0 and len(t_iso) == 10:
        if not base or base[-1]["date"] < t_iso:
            base = list(base) + [{"date": t_iso, "nav": est_v}]
    return base


def compute_signals(raw_rows, raw_opts=None):
    params = normalize_params(raw_opts)
    W = params["w"]
    EMA_S = params["ema_s"]
    EMA_L = params["ema_l"]
    Q_LOW = params["q_low"]
    Q_HIGH = params["q_high"]
    VOL_MULT = params["vol_mult"]
    M_CONFIRM = params["m_confirm"]
    HOLD_MIN = params["hold_min"]

    clean = prepare_nav_rows(raw_rows, raw_opts)
    n = len(clean)
    if n == 0:
        return {"rows": [], "vol_med": 0.0, "vol_thresh": 0.0, "params": params}

    dates = [r["date"] for r in clean]
    navs = [float(r["nav"]) for r in clean]

    # Step 1: ret
    rets = [None] * n
    for i in range(1, n):
        rets[i] = navs[i] / navs[i - 1] - 1.0

    # Step 2: cumW
    cum_w = [None] * n
    for i in range(W, n):
        prod = 1.0
        for k in range(i - W + 1, i + 1):
            prod *= 1.0 + rets[k]
        cum_w[i] = prod - 1.0

    # Step 3: expanding percentile p (zero lookahead)
    p_vec = [None] * n
    seen = []
    for i in range(n):
        cw = cum_w[i]
        if cw is not None:
            cnt = sum(1 for x in seen if x <= cw) + 1
            tot = len(seen) + 1
            p_vec[i] = cnt / tot
            seen.append(cw)

    # Step 4: EMAs (adjust = False)
    a_s = 2.0 / (EMA_S + 1.0)
    a_l = 2.0 / (EMA_L + 1.0)
    ema_s = [0.0] * n
    ema_l = [0.0] * n
    ema_s[0] = navs[0]
    ema_l[0] = navs[0]
    for i in range(1, n):
        ema_s[i] = a_s * navs[i] + (1.0 - a_s) * ema_s[i - 1]
        ema_l[i] = a_l * navs[i] + (1.0 - a_l) * ema_l[i - 1]

    # Step 5: rolling W-day annualized sample volatility (ddof = 1)
    ann = math.sqrt(252.0)
    vol_vec = [None] * n
    for i in range(W, n):
        win = rets[i - W + 1 : i + 1]
        vol_vec[i] = (statistics.stdev(win) * ann) if len(win) > 1 else 0.0
    valid_vols = [v for v in vol_vec if v is not None]
    vol_med = float(statistics.median(valid_vols)) if valid_vols else 0.0
    vol_thresh = VOL_MULT * vol_med

    # Step 6: raw_sig
    raw_sig = [SIG_WAIT] * n
    for i in range(n):
        if p_vec[i] is not None and vol_vec[i] is not None:
            if p_vec[i] <= Q_LOW and ema_s[i] > ema_l[i] and vol_vec[i] <= vol_thresh:
                raw_sig[i] = SIG_LOW
            elif p_vec[i] >= Q_HIGH and ema_s[i] < ema_l[i] and vol_vec[i] <= vol_thresh:
                raw_sig[i] = SIG_HIGH

    # Step 7: M_CONFIRM consecutive days
    low_run = [0] * n
    high_run = [0] * n
    signal = [SIG_WAIT] * n
    for i in range(n):
        low_run[i] = ((low_run[i - 1] if i > 0 else 0) + 1) if raw_sig[i] == SIG_LOW else 0
        high_run[i] = ((high_run[i - 1] if i > 0 else 0) + 1) if raw_sig[i] == SIG_HIGH else 0
        if low_run[i] >= M_CONFIRM:
            signal[i] = SIG_LOW
        elif high_run[i] >= M_CONFIRM:
            signal[i] = SIG_HIGH

    # Step 8: HOLD_MIN minimum holding lock
    last = signal[0]
    hold = 1
    final = [SIG_WAIT] * n
    final[0] = last
    for i in range(1, n):
        if signal[i] != last:
            last = signal[i]
            hold = 1
            final[i] = last
        else:
            hold += 1
            final[i] = last
        if hold < HOLD_MIN:
            final[i] = final[i - 1]

    out_rows = []
    for i in range(n):
        out_rows.append(
            {
                "date": dates[i],
                "nav": navs[i],
                "ret": rets[i],
                "cumW": cum_w[i],
                "p": p_vec[i],
                "ema_s": ema_s[i],
                "ema_l": ema_l[i],
                "vol": vol_vec[i],
                "raw_sig": raw_sig[i],
                "low_run": low_run[i],
                "high_run": high_run[i],
                "signal_final": final[i],
            }
        )
    return {"rows": out_rows, "vol_med": vol_med, "vol_thresh": vol_thresh, "params": params}


def signal_code(sig):
    if sig in (SIG_LOW, "LOW"):
        return "LOW"
    if sig in (SIG_HIGH, "HIGH"):
        return "HIGH"
    return "WAIT"


def slice_window(rows, zoom_start, zoom_end):
    if not rows:
        return [], "", ""
    full_start, full_end = rows[0]["date"], rows[-1]["date"]
    zs0 = str(zoom_start or "").strip() or full_start
    ze0 = str(zoom_end or "").strip() or full_end
    zs, ze = (zs0, ze0) if zs0 <= ze0 else (ze0, zs0)
    matched = [r for r in rows if zs <= r["date"] <= ze]
    final_rows = matched if matched else rows
    return final_rows, final_rows[0]["date"], final_rows[-1]["date"]


def load_and_compute_signals(params):
    csv_f = resolve_csv_file(params)
    if not csv_f.is_file():
        raise FileNotFoundError(f"Fund CSV not found: {csv_f.as_posix()}")
    mtime = csv_f.stat().st_mtime_ns
    norm_p = normalize_params(params)
    est_on = bool((params or {}).get("append_estimate"))
    est_v = parse_float_safe((params or {}).get("estimate_nav"))
    t_iso = str((params or {}).get("today_iso") or "").strip() or datetime.datetime.now(datetime.timezone.utc).date().isoformat()
    key = (csv_f.as_posix(), mtime, tuple(sorted(norm_p.items())), est_on, est_v, t_iso)
    if key in SIGNAL_CACHE:
        return SIGNAL_CACHE[key]
    raw_rows = parse_flexible_nav_csv(csv_f.read_text(encoding="utf-8"))
    opts = dict(params or {})
    opts["today_iso"] = t_iso
    computed = compute_signals(raw_rows, opts)
    computed["raw_rows"] = raw_rows
    computed["csv_file"] = csv_f
    computed["today_iso"] = t_iso
    if len(SIGNAL_CACHE) > 16:
        SIGNAL_CACHE.clear()
    SIGNAL_CACHE[key] = computed
    return computed


# ---------------------------------------------------------------------------
# Pure-Python 2x Rasterizer & 5x7 ASCII Font (Zero-pip Tier 1 PNG + Coordmap)

FONT_5X7 = {
    " ": (0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00),
    "!": (0x04, 0x04, 0x04, 0x04, 0x04, 0x00, 0x04),
    "%": (0x19, 0x19, 0x02, 0x04, 0x08, 0x13, 0x13),
    "(": (0x02, 0x04, 0x08, 0x08, 0x08, 0x04, 0x02),
    ")": (0x08, 0x04, 0x02, 0x02, 0x02, 0x04, 0x08),
    "+": (0x00, 0x04, 0x04, 0x1F, 0x04, 0x04, 0x00),
    ",": (0x00, 0x00, 0x00, 0x00, 0x06, 0x04, 0x08),
    "-": (0x00, 0x00, 0x00, 0x1F, 0x00, 0x00, 0x00),
    ".": (0x00, 0x00, 0x00, 0x00, 0x00, 0x06, 0x06),
    "/": (0x01, 0x02, 0x02, 0x04, 0x08, 0x08, 0x10),
    "0": (0x0E, 0x11, 0x13, 0x15, 0x19, 0x11, 0x0E),
    "1": (0x04, 0x0C, 0x04, 0x04, 0x04, 0x04, 0x0E),
    "2": (0x0E, 0x11, 0x01, 0x06, 0x08, 0x10, 0x1F),
    "3": (0x1F, 0x02, 0x04, 0x06, 0x01, 0x11, 0x0E),
    "4": (0x02, 0x06, 0x0A, 0x12, 0x1F, 0x02, 0x02),
    "5": (0x1F, 0x10, 0x1E, 0x01, 0x01, 0x11, 0x0E),
    "6": (0x06, 0x08, 0x10, 0x1E, 0x11, 0x11, 0x0E),
    "7": (0x1F, 0x01, 0x02, 0x04, 0x08, 0x08, 0x08),
    "8": (0x0E, 0x11, 0x11, 0x0E, 0x11, 0x11, 0x0E),
    "9": (0x0E, 0x11, 0x11, 0x0F, 0x01, 0x02, 0x0C),
    ":": (0x00, 0x06, 0x06, 0x00, 0x06, 0x06, 0x00),
    "=": (0x00, 0x00, 0x1F, 0x00, 0x1F, 0x00, 0x00),
    "[": (0x0E, 0x08, 0x08, 0x08, 0x08, 0x08, 0x0E),
    "]": (0x0E, 0x02, 0x02, 0x02, 0x02, 0x02, 0x0E),
    "A": (0x0E, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11),
    "B": (0x1E, 0x11, 0x11, 0x1E, 0x11, 0x11, 0x1E),
    "C": (0x0E, 0x11, 0x10, 0x10, 0x10, 0x11, 0x0E),
    "D": (0x1C, 0x12, 0x11, 0x11, 0x11, 0x12, 0x1C),
    "E": (0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x1F),
    "F": (0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x10),
    "G": (0x0E, 0x11, 0x10, 0x17, 0x11, 0x11, 0x0F),
    "H": (0x11, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11),
    "I": (0x0E, 0x04, 0x04, 0x04, 0x04, 0x04, 0x0E),
    "J": (0x07, 0x02, 0x02, 0x02, 0x02, 0x12, 0x0C),
    "K": (0x11, 0x12, 0x14, 0x18, 0x14, 0x12, 0x11),
    "L": (0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x1F),
    "M": (0x11, 0x1B, 0x15, 0x15, 0x11, 0x11, 0x11),
    "N": (0x11, 0x19, 0x15, 0x13, 0x11, 0x11, 0x11),
    "O": (0x0E, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E),
    "P": (0x1E, 0x11, 0x11, 0x1E, 0x10, 0x10, 0x10),
    "Q": (0x0E, 0x11, 0x11, 0x11, 0x15, 0x12, 0x0D),
    "R": (0x1E, 0x11, 0x11, 0x1E, 0x14, 0x12, 0x11),
    "S": (0x0F, 0x10, 0x10, 0x0E, 0x01, 0x01, 0x1E),
    "T": (0x1F, 0x04, 0x04, 0x04, 0x04, 0x04, 0x04),
    "U": (0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E),
    "V": (0x11, 0x11, 0x11, 0x11, 0x11, 0x0A, 0x04),
    "W": (0x11, 0x11, 0x11, 0x15, 0x15, 0x15, 0x0A),
    "X": (0x11, 0x11, 0x0A, 0x04, 0x0A, 0x11, 0x11),
    "Y": (0x11, 0x11, 0x0A, 0x04, 0x04, 0x04, 0x04),
    "Z": (0x1F, 0x01, 0x02, 0x04, 0x08, 0x10, 0x1F),
    "_": (0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x1F),
    "a": (0x00, 0x00, 0x0E, 0x01, 0x0F, 0x11, 0x0F),
    "b": (0x10, 0x10, 0x1E, 0x11, 0x11, 0x11, 0x1E),
    "c": (0x00, 0x00, 0x0E, 0x11, 0x10, 0x11, 0x0E),
    "d": (0x01, 0x01, 0x0F, 0x11, 0x11, 0x11, 0x0F),
    "e": (0x00, 0x00, 0x0E, 0x11, 0x1F, 0x10, 0x0E),
    "f": (0x06, 0x08, 0x08, 0x1C, 0x08, 0x08, 0x08),
    "g": (0x00, 0x00, 0x0F, 0x11, 0x0F, 0x01, 0x0E),
    "h": (0x10, 0x10, 0x1E, 0x11, 0x11, 0x11, 0x11),
    "i": (0x04, 0x00, 0x0C, 0x04, 0x04, 0x04, 0x0E),
    "j": (0x02, 0x00, 0x06, 0x02, 0x02, 0x12, 0x0C),
    "k": (0x10, 0x10, 0x12, 0x14, 0x18, 0x14, 0x12),
    "l": (0x0C, 0x04, 0x04, 0x04, 0x04, 0x04, 0x0E),
    "m": (0x00, 0x00, 0x1A, 0x15, 0x15, 0x15, 0x15),
    "n": (0x00, 0x00, 0x1E, 0x11, 0x11, 0x11, 0x11),
    "o": (0x00, 0x00, 0x0E, 0x11, 0x11, 0x11, 0x0E),
    "p": (0x00, 0x00, 0x1E, 0x11, 0x1E, 0x10, 0x10),
    "q": (0x00, 0x00, 0x0F, 0x11, 0x0F, 0x01, 0x01),
    "r": (0x00, 0x00, 0x16, 0x19, 0x10, 0x10, 0x10),
    "s": (0x00, 0x00, 0x0F, 0x10, 0x0E, 0x01, 0x1E),
    "t": (0x08, 0x08, 0x1C, 0x08, 0x08, 0x09, 0x06),
    "u": (0x00, 0x00, 0x11, 0x11, 0x11, 0x13, 0x0D),
    "v": (0x00, 0x00, 0x11, 0x11, 0x11, 0x0A, 0x04),
    "w": (0x00, 0x00, 0x11, 0x11, 0x15, 0x15, 0x0A),
    "x": (0x00, 0x00, 0x11, 0x0A, 0x04, 0x0A, 0x11),
    "y": (0x00, 0x00, 0x11, 0x11, 0x0F, 0x01, 0x0E),
    "z": (0x00, 0x00, 0x1F, 0x02, 0x04, 0x08, 0x1F),
}


def parse_hex(hex_str, default=(9, 105, 218)):
    s = str(hex_str or "").strip().lstrip("#")
    if len(s) == 3:
        s = "".join(ch * 2 for ch in s)
    if len(s) != 6:
        return default
    try:
        return (int(s[0:2], 16), int(s[2:4], 16), int(s[4:6], 16))
    except ValueError:
        return default


def _opt_str(options, key, fallback):
    v = (options or {}).get(key)
    if isinstance(v, str) and v.strip():
        return v.strip()
    return fallback


def theme_tokens(options):
    dark = str((options or {}).get("theme", "light")) == "dark"
    bg_hex = _opt_str(options, "bg", "#0D1117" if dark else "#FFFFFF")
    fg_hex = _opt_str(options, "fg", "#E6EDF3" if dark else "#1F2328")
    muted_hex = _opt_str(options, "muted", "#8B949E" if dark else "#57606A")
    grid_hex = _opt_str(options, "grid", "#21262D" if dark else "#EAEEF2")
    border_hex = _opt_str(options, "border", "#30363D" if dark else "#D0D7DE")
    accent_hex = _opt_str(options, "accent", "#58A6FF" if dark else "#0969DA")
    nav_hex = "#E6EDF3" if dark else "#0F172A"
    ema_s_hex = "#58A6FF" if dark else "#2563EB"
    ema_l_hex = "#F59E0B" if dark else "#D97706"
    low_hex = "#3FB950" if dark else "#16A34A"
    high_hex = "#F85149" if dark else "#DC2626"
    pct_hex = "#A371F7" if dark else "#7C3AED"
    vol_hex = "#F59E0B" if dark else "#B45309"
    return {
        "dark": dark,
        "bg_hex": bg_hex,
        "fg_hex": fg_hex,
        "muted_hex": muted_hex,
        "grid_hex": grid_hex,
        "border_hex": border_hex,
        "accent_hex": accent_hex,
        "nav_hex": nav_hex,
        "ema_s_hex": ema_s_hex,
        "ema_l_hex": ema_l_hex,
        "low_hex": low_hex,
        "high_hex": high_hex,
        "pct_hex": pct_hex,
        "vol_hex": vol_hex,
        "bg": parse_hex(bg_hex),
        "fg": parse_hex(fg_hex),
        "muted": parse_hex(muted_hex),
        "grid": parse_hex(grid_hex),
        "axis": parse_hex(border_hex),
        "nav": parse_hex(nav_hex),
        "ema_s": parse_hex(ema_s_hex),
        "ema_l": parse_hex(ema_l_hex),
        "low": parse_hex(low_hex),
        "high": parse_hex(high_hex),
        "pct": parse_hex(pct_hex),
        "vol": parse_hex(vol_hex),
    }


class PixelCanvas:
    def __init__(self, width_px, height_px, bg=(255, 255, 255)):
        self.w = int(width_px)
        self.h = int(height_px)
        self.stride = 1 + self.w * 3
        row = bytearray(self.stride)
        row[0] = 0
        row[1:] = bytes(bg) * self.w
        self.buf = bytearray(row) * self.h

    def fill_rect(self, x0, y0, x1, y1, rgb):
        ix0 = max(0, min(self.w, int(round(min(x0, x1)))))
        ix1 = max(0, min(self.w, int(round(max(x0, x1)))))
        iy0 = max(0, min(self.h, int(round(min(y0, y1)))))
        iy1 = max(0, min(self.h, int(round(max(y0, y1)))))
        span = ix1 - ix0
        if span <= 0 or iy1 <= iy0:
            return
        pat = bytes(rgb) * span
        s = self.stride
        off0 = 1 + ix0 * 3
        off1 = off0 + span * 3
        buf = self.buf
        for y in range(iy0, iy1):
            base = y * s
            buf[base + off0 : base + off1] = pat

    def draw_line(self, x0, y0, x1, y1, rgb, thickness=2, dashed=False):
        dx = float(x1) - float(x0)
        dy = float(y1) - float(y0)
        dist = math.hypot(dx, dy)
        steps = max(1, int(math.ceil(dist * 1.4)))
        half = max(0.5, float(thickness) * 0.5)
        for i in range(steps + 1):
            if dashed and ((i // 7) % 2 == 1):
                continue
            t = i / steps
            px = float(x0) + dx * t
            py = float(y0) + dy * t
            self.fill_rect(px - half, py - half, px + half, py + half, rgb)

    def fill_triangle(self, cx, cy, r, up, rgb):
        h = int(max(2, round(1.8 * r)))
        for row in range(h + 1):
            frac = row / max(1, h)
            hw = r * 0.9 * (frac if up else (1.0 - frac))
            yy = (cy - r + row) if up else (cy - 0.8 * r + row)
            self.fill_rect(cx - hw, yy, cx + hw, yy + 1, rgb)

    def text_width(self, text, px_scale=2):
        s = str(text or "")
        return max(0, len(s) * 6 * px_scale - px_scale)

    def draw_text(self, text, x, y, rgb, px_scale=2, align="left"):
        s = str(text or "")
        if not s:
            return
        tw = self.text_width(s, px_scale)
        if align == "center":
            cx = int(round(x - tw * 0.5))
        elif align == "right":
            cx = int(round(x - tw))
        else:
            cx = int(round(x))
        cy = int(round(y))
        for ch in s:
            glyph = FONT_5X7.get(ch) or FONT_5X7.get(ch.upper()) or FONT_5X7[" "]
            for r_idx, mask in enumerate(glyph):
                if mask:
                    for c_idx in range(5):
                        if mask & (1 << (4 - c_idx)):
                            px0 = cx + c_idx * px_scale
                            py0 = cy + r_idx * px_scale
                            self.fill_rect(px0, py0, px0 + px_scale, py0 + px_scale, rgb)
            cx += 6 * px_scale

    def write_png(self, path):
        def chunk(tag, payload):
            crc = zlib.crc32(tag + payload) & 0xFFFFFFFF
            return struct.pack(">I", len(payload)) + tag + payload + struct.pack(">I", crc)

        ihdr = struct.pack(">IIBBBBB", self.w, self.h, 8, 2, 0, 0, 0)
        idat = zlib.compress(bytes(self.buf), level=1)
        png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", idat) + chunk(b"IEND", b"")
        with open(path, "wb") as f:
            f.write(png)


def nice_step(span, target_ticks=4):
    s = span if span > 0.0 else 1.0
    raw = s / max(2, target_ticks)
    mag = 10.0 ** math.floor(math.log10(raw))
    norm = raw / mag
    if norm <= 1.5:
        mult = 1.0
    elif norm <= 3.0:
        mult = 2.0
    elif norm <= 7.0:
        mult = 5.0
    else:
        mult = 10.0
    return mult * mag


def continuous_y_axis(raw_min, raw_max, zero_floor=False):
    lo0 = min(0.0, raw_min) if zero_floor else raw_min
    hi0 = lo0 + 1.0 if (raw_max - lo0) <= 1e-9 else raw_max
    span = hi0 - lo0
    step = nice_step(span, 4)
    d0 = 0.0 if (zero_floor and lo0 >= 0.0) else step * math.floor((lo0 - 0.05 * span) / step)
    d1 = step * math.ceil((hi0 + 0.07 * span) / step)
    if d1 <= d0:
        d1 = d0 + step
    full_span = d1 - d0
    dec = 0 if full_span >= 100.0 else (1 if full_span >= 10.0 else (2 if full_span >= 1.0 else 3))
    ticks = []
    v = d0
    while v <= d1 + 1e-9 * step:
        clean = 0.0 if abs(v) < 1e-9 * step else v
        ticks.append({"pos": round(clean, 6), "label": f"{clean:.{dec}f}"})
        v += step
    return (d0, d1), ticks


def sample_item_indices(rows, max_pts=300):
    m = len(rows)
    if m <= max_pts:
        return list(range(m))
    step = (m - 1) / (max_pts - 1)
    idxs = {int(round(i * step)) for i in range(max_pts)}
    for i, r in enumerate(rows):
        if r["signal_final"] != SIG_WAIT:
            idxs.add(i)
    idxs.add(0)
    idxs.add(m - 1)
    return sorted(idxs)


def render_fund_plot(path, plot_name, options, width, height, scale):
    computed = load_and_compute_signals(options)
    rows = computed["rows"]
    vol_thresh = computed["vol_thresh"]
    params = computed["params"]
    sliced, _, _ = slice_window(rows, (options or {}).get("zoom_start"), (options or {}).get("zoom_end"))
    if not sliced:
        raise ValueError("No fund rows available to plot")

    tok = theme_tokens(options)
    left, right = 68.0, float(width) - 20.0
    top, bottom = 26.0, float(height) - 26.0
    bbox = {"left": left, "right": right, "top": top, "bottom": bottom}

    days = [iso_to_days(r["date"]) for r in sliced]
    d_min, d_max = days[0], days[-1]
    x0, x1 = (float(d_min) - 0.5, float(d_max) + 0.5) if d_min == d_max else (float(d_min), float(d_max))

    m = len(sliced)
    tick_cnt = min(6, m)
    t_idxs = [0] if m <= 1 else sorted({int(round(k * (m - 1) / (tick_cnt - 1))) for k in range(tick_cnt)})
    x_ticks = [{"pos": days[idx], "label": sliced[idx]["date"]} for idx in t_idxs]

    if plot_name == "fund_nav":
        all_y = [r["nav"] for r in sliced] + [r["ema_s"] for r in sliced] + [r["ema_l"] for r in sliced]
        (y0, y1), y_ticks = continuous_y_axis(min(all_y), max(all_y), zero_floor=False)
        default_title = f"NAV + EMA{params['ema_s']}/EMA{params['ema_l']} + Confirmed LOW/HIGH Signals"
    elif plot_name == "fund_pct":
        y0, y1 = 0.0, 1.0
        y_ticks = [
            {"pos": 0.0, "label": "0.00"},
            {"pos": 0.2, "label": "0.20"},
            {"pos": 0.5, "label": "0.50"},
            {"pos": 0.8, "label": "0.80"},
            {"pos": 1.0, "label": "1.00"},
        ]
        default_title = f"cum{params['w']} Expanding Percentile (p) [Q_LOW={params['q_low']:.2f}, Q_HIGH={params['q_high']:.2f}]"
    else:
        vs = [r["vol"] for r in sliced if r["vol"] is not None] + [vol_thresh, 0.02]
        (y0, y1), y_ticks = continuous_y_axis(0.0, max(vs), zero_floor=True)
        default_title = f"Rolling {params['w']}d Annualized Volatility [vol_thresh={vol_thresh:.3f}]"

    def map_x(xv):
        return left if abs(x1 - x0) <= 1e-9 else left + ((xv - x0) / (x1 - x0)) * (right - left)

    def map_y(yv):
        return bottom if abs(y1 - y0) <= 1e-9 else bottom - ((yv - y0) / (y1 - y0)) * (bottom - top)

    px_w = int(round(width * scale))
    px_h = int(round(height * scale))
    s = float(scale)
    font_sm = max(1, int(round(1.5 * s)))
    font_ttl = max(2, int(round(1.8 * s)))
    canvas = PixelCanvas(px_w, px_h, bg=tok["bg"])

    title = str((options or {}).get("title") or default_title)
    canvas.draw_text(title, left * s, 7 * s, tok["fg"], px_scale=font_ttl, align="left")

    for tk in y_ticks:
        py = map_y(float(tk["pos"]))
        if top - 0.5 <= py <= bottom + 0.5:
            canvas.fill_rect(left * s, py * s, right * s, py * s + max(1, int(round(s))), tok["grid"])
            canvas.draw_text(tk["label"], (left - 6) * s, (py - 4) * s, tok["muted"], px_scale=font_sm, align="right")

    for tk in x_ticks:
        px = map_x(float(tk["pos"]))
        canvas.fill_rect(px * s, top * s, px * s + max(1, int(round(s))), bottom * s, tok["grid"])
        tw = canvas.text_width(tk["label"], font_sm)
        clamped_cx = max(left * s + tw * 0.5, min(right * s - tw * 0.5, px * s))
        canvas.draw_text(tk["label"], clamped_cx, (bottom + 7) * s, tok["muted"], px_scale=font_sm, align="center")

    canvas.fill_rect(left * s, bottom * s, right * s, bottom * s + max(1, int(round(s))), tok["axis"])
    canvas.fill_rect(left * s, top * s, left * s + max(1, int(round(s))), bottom * s, tok["axis"])

    def draw_series(vals, col, lw):
        prev = None
        th = max(2, int(round(lw * s)))
        for idx, v in enumerate(vals):
            if v is not None and math.isfinite(float(v)):
                pt = (map_x(days[idx]) * s, map_y(float(v)) * s)
                if prev is not None:
                    canvas.draw_line(prev[0], prev[1], pt[0], pt[1], col, thickness=th)
                prev = pt
            else:
                prev = None

    if plot_name == "fund_nav":
        draw_series([r["ema_l"] for r in sliced], tok["ema_l"], 1.4)
        draw_series([r["ema_s"] for r in sliced], tok["ema_s"], 1.5)
        draw_series([r["nav"] for r in sliced], tok["nav"], 1.9)
        for idx, r in enumerate(sliced):
            sf = r["signal_final"]
            if sf == SIG_LOW:
                canvas.fill_triangle(map_x(days[idx]) * s, (map_y(r["nav"]) + 5.0) * s, 4.4 * s, True, tok["low"])
            elif sf == SIG_HIGH:
                canvas.fill_triangle(map_x(days[idx]) * s, (map_y(r["nav"]) - 5.0) * s, 4.4 * s, False, tok["high"])
        y_key = "nav"
    elif plot_name == "fund_pct":
        py_low = map_y(params["q_low"]) * s
        py_high = map_y(params["q_high"]) * s
        canvas.draw_line(left * s, py_low, right * s, py_low, tok["low"], thickness=max(2, int(round(1.2 * s))), dashed=True)
        canvas.draw_line(left * s, py_high, right * s, py_high, tok["high"], thickness=max(2, int(round(1.2 * s))), dashed=True)
        draw_series([r["p"] for r in sliced], tok["pct"], 1.7)
        y_key = "p"
    else:
        py_vt = map_y(vol_thresh) * s
        if top * s <= py_vt <= bottom * s:
            canvas.draw_line(left * s, py_vt, right * s, py_vt, tok["high"], thickness=max(2, int(round(1.2 * s))), dashed=True)
        draw_series([r["vol"] for r in sliced], tok["vol"], 1.7)
        y_key = "vol"

    items = []
    for idx in sample_item_indices(sliced, 300):
        yv = sliced[idx][y_key]
        if yv is not None and math.isfinite(float(yv)):
            xd = days[idx]
            items.append(
                {
                    "index": len(items) + 1,
                    "kind": "point",
                    "x": xd,
                    "y": float(yv),
                    "px": map_x(xd),
                    "py": map_y(float(yv)),
                    "label": sliced[idx]["date"],
                }
            )

    canvas.write_png(path)
    coordmap = {
        "width": int(round(width)),
        "height": int(round(height)),
        "panels": [
            {
                "panel": 1,
                "bbox": bbox,
                "domain": {"x": [x0, x1], "y": [y0, y1]},
                "axes": {
                    "x": {"kind": "date", "ticks": x_ticks},
                    "y": {"kind": "continuous", "ticks": y_ticks},
                },
                "items": items,
            }
        ],
    }
    return px_w, px_h, coordmap


# ---------------------------------------------------------------------------
# Tier 2: 3-Row Shared-X Interactive HTML Widget (`fund_3panel`)

def render_3panel_widget_html(options, width, height):
    computed = load_and_compute_signals(options)
    rows = computed["rows"]
    if not rows:
        raise ValueError("No fund rows available for fund_3panel widget")
    vol_thresh = computed["vol_thresh"]
    params = computed["params"]
    _, z_start, z_end = slice_window(rows, (options or {}).get("zoom_start"), (options or {}).get("zoom_end"))
    tok = theme_tokens(options)
    fund_label = str((options or {}).get("fund_name") or (options or {}).get("fund_code") or "Fund")
    title = f"{fund_label} - 3-Panel Shared-X Synced Signal Explorer"
    cfg_json = json.dumps(
        {
            "source": "python",
            "title": title,
            "heights": [0.55, 0.22, 0.23],
            "zoom_start": z_start,
            "zoom_end": z_end,
            "q_low": params["q_low"],
            "q_high": params["q_high"],
            "vol_thresh": vol_thresh,
            "ema_s_span": params["ema_s"],
            "ema_l_span": params["ema_l"],
            "w_span": params["w"],
            "dates": [r["date"] for r in rows],
            "nav": [r["nav"] for r in rows],
            "ema_s": [r["ema_s"] for r in rows],
            "ema_l": [r["ema_l"] for r in rows],
            "p": [r["p"] for r in rows],
            "vol": [r["vol"] for r in rows],
            "sig": [signal_code(r["signal_final"]) for r in rows],
            "theme": {
                "bg": tok["bg_hex"],
                "fg": tok["fg_hex"],
                "muted": tok["muted_hex"],
                "grid": tok["grid_hex"],
                "border": tok["border_hex"],
                "accent": tok["accent_hex"],
                "nav": tok["nav_hex"],
                "ema_s": tok["ema_s_hex"],
                "ema_l": tok["ema_l_hex"],
                "low": tok["low_hex"],
                "high": tok["high_hex"],
                "pct": tok["pct_hex"],
                "vol": tok["vol_hex"],
            },
        }
    )
    return f"""<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<title>{html.escape(title)}</title>
<style>
html, body {{
  margin: 0; padding: 0; width: 100%; height: 100%; overflow: hidden;
  font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif;
  background: {tok["bg_hex"]}; color: {tok["fg_hex"]}; user-select: none;
}}
#wrap {{ display: flex; flex-direction: column; width: 100%; height: 100%; box-sizing: border-box; padding: 6px 10px; }}
#bar {{ display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 4px; font-size: 11.5px; flex-wrap: wrap; }}
.ttl {{ font-weight: 700; font-size: 12.5px; }}
#readout {{ font-family: ui-monospace, Consolas, monospace; font-size: 11px; color: {tok["muted_hex"]}; }}
.ctrls {{ display: flex; align-items: center; gap: 6px; }}
.pill {{ padding: 2px 8px; border-radius: 999px; font-size: 10.5px; font-weight: 600; border: 1px solid {tok["border_hex"]}; color: {tok["muted_hex"]}; }}
button.rst {{ cursor: pointer; padding: 2px 9px; border-radius: 5px; font-size: 11px; font-weight: 600; border: 1px solid {tok["border_hex"]}; background: transparent; color: {tok["fg_hex"]}; }}
#stage {{ position: relative; flex: 1; min-height: 260px; }}
svg {{ width: 100%; height: 100%; display: block; cursor: crosshair; }}
</style>
<script id="cloview-widget-bridge">
(function(){{
  var w=window,q=w.__cloviewQueue=w.__cloviewQueue||[],c=w.cloview=w.cloview||{{}};
  c._listeners=Array.isArray(c._listeners)?c._listeners:[];
  if(typeof c.postMessage!=='function'){{
    c.postMessage=function(p){{
      var j=JSON.stringify(p===undefined?null:p);
      if(w.__cloviewHost&&typeof w.__cloviewHost.postMessage==='function'){{w.__cloviewHost.postMessage(j);}}
      else if(w.chrome&&w.chrome.webview&&typeof w.chrome.webview.postMessage==='function'){{w.chrome.webview.postMessage(j);}}
      else{{q.push(j);}}
    }};
  }}
  if(typeof c.onHostData!=='function'){{
    c.onHostData=function(fn){{
      if(typeof fn==='function'){{c._listeners.push(fn);if(c.hostData!==undefined){{try{{fn(c.hostData);}}catch(e){{}}}}}}
    }};
  }}
  if(typeof c._deliverHostData!=='function'){{
    c._deliverHostData=function(d){{
      c.hostData=d;var ls=c._listeners?c._listeners.slice():[];
      for(var i=0;i<ls.length;i++){{try{{ls[i](d);}}catch(e){{}}}}
    }};
  }}
}})();
</script>
</head>
<body>
<div id="wrap">
  <div id="bar">
    <span class="ttl" id="w-title"></span>
    <span id="readout">Hover any panel for unified 3-row crosshair readout; drag X-range to zoom all 3 panels</span>
    <div class="ctrls">
      <span class="pill" id="range-pill"></span>
      <span class="pill">Python 3 Stdlib 3-Panel</span>
      <button class="rst" id="reset-btn" type="button">Reset All</button>
    </div>
  </div>
  <div id="stage"><svg id="svg" xmlns="http://www.w3.org/2000/svg"></svg></div>
</div>
<script>
(function(){{
  var CFG = {cfg_json};
  var dates = CFG.dates || [], n = dates.length, T = CFG.theme || {{}};
  var zStart = CFG.zoom_start || dates[0], zEnd = CFG.zoom_end || dates[n - 1];
  var hoverIdx = null, dragX0 = null, dragX1 = null, geom = null;
  var svg = document.getElementById('svg'), vlineEl = null;
  var readout = document.getElementById('readout'), rangePill = document.getElementById('range-pill');
  document.getElementById('w-title').textContent = CFG.title;
  window.__hostZoomSeq = 0;
  function mk(tag, a){{ var e = document.createElementNS('http://www.w3.org/2000/svg', tag); for(var k in a) e.setAttribute(k, String(a[k])); return e; }}
  function sliceIndices(){{
    var i0 = 0, i1 = n - 1;
    while (i0 < n - 1 && dates[i0] < zStart) i0++;
    while (i1 > i0 && dates[i1] > zEnd) i1--;
    if (i1 <= i0) {{ i0 = 0; i1 = n - 1; }}
    return [i0, i1];
  }}
  function setVLine(px, idx){{
    if (!vlineEl || !geom) return;
    if (px === null || idx === null) {{ vlineEl.setAttribute('display', 'none'); return; }}
    vlineEl.setAttribute('x1', String(px)); vlineEl.setAttribute('x2', String(px));
    vlineEl.setAttribute('y1', String(geom.top)); vlineEl.setAttribute('y2', String(geom.bottom));
    vlineEl.setAttribute('display', 'inline');
    var pv = CFG.p[idx], vv = CFG.vol[idx];
    readout.textContent = dates[idx] + ' | NAV ' + Number(CFG.nav[idx]).toFixed(4)
      + ' | EMA' + CFG.ema_s_span + ' ' + Number(CFG.ema_s[idx]).toFixed(4)
      + ' | EMA' + CFG.ema_l_span + ' ' + Number(CFG.ema_l[idx]).toFixed(4)
      + ' | p ' + (pv == null ? '--' : Number(pv).toFixed(3))
      + ' | Vol ' + (vv == null ? '--' : Number(vv).toFixed(3))
      + ' | ' + CFG.sig[idx];
  }}
  function draw(){{
    var r = svg.getBoundingClientRect();
    var W = Math.max(380, r.width || {int(width)}), H = Math.max(260, r.height || {max(260, int(height) - 36)});
    while (svg.firstChild) svg.removeChild(svg.firstChild);
    if (!n) return;
    var ij = sliceIndices(), i0 = ij[0], i1 = ij[1], cnt = Math.max(1, i1 - i0);
    window.__zoomRange = [dates[i0], dates[i1]];
    rangePill.textContent = dates[i0] + ' .. ' + dates[i1] + ' (' + (i1 - i0 + 1) + 'd)';
    var left = 68, right = W - 20, topPad = 10, botPad = 24, gap = 14;
    var availH = H - topPad - botPad - 2 * gap;
    var h1 = availH * 0.55, h2 = availH * 0.22, h3 = availH * 0.23;
    var p1 = {{t: topPad, b: topPad + h1}};
    var p2 = {{t: p1.b + gap, b: p1.b + gap + h2}};
    var p3 = {{t: p2.b + gap, b: p2.b + gap + h3}};
    geom = {{left: left, right: right, top: p1.t, bottom: p3.b, i0: i0, i1: i1, panels: [p1, p2, p3]}};
    function mx(i){{ return left + ((i - i0) / cnt) * (right - left); }}
    function drawPanelFrame(pn, yMin, yMax, ticks, title){{
      svg.appendChild(mk('rect', {{x: left, y: pn.t, width: right - left, height: pn.b - pn.t, fill: 'none', stroke: T.border}}));
      var tl = mk('text', {{x: left + 6, y: pn.t + 13, fill: T.muted, 'font-size': 10.5, 'font-weight': '600'}});
      tl.textContent = title; svg.appendChild(tl);
      for (var k = 0; k < ticks.length; k++) {{
        var tv = ticks[k], py = pn.b - ((tv - yMin) / Math.max(1e-9, yMax - yMin)) * (pn.b - pn.t);
        svg.appendChild(mk('line', {{x1: left, y1: py, x2: right, y2: py, stroke: T.grid, 'stroke-width': 1}}));
        var lb = mk('text', {{x: left - 6, y: py + 3.5, 'text-anchor': 'end', fill: T.muted, 'font-size': 9.5}});
        lb.textContent = Number(tv).toFixed(yMax >= 50 ? 1 : (yMax > 2 ? 3 : 2)); svg.appendChild(lb);
      }}
    }}
    function drawPath(arr, pn, yMin, yMax, col, sw){{
      var d = '';
      for (var i = i0; i <= i1; i++) {{
        var v = arr[i]; if (v == null || isNaN(v)) continue;
        var px = mx(i), py = pn.b - ((v - yMin) / Math.max(1e-9, yMax - yMin)) * (pn.b - pn.t);
        d += (d ? ' L ' : 'M ') + px.toFixed(1) + ' ' + py.toFixed(1);
      }}
      if (d) svg.appendChild(mk('path', {{d: d, fill: 'none', stroke: col, 'stroke-width': sw}}));
    }}
    var nMin = Infinity, nMax = -Infinity, vMax = CFG.vol_thresh || 0.05;
    for (var i = i0; i <= i1; i++) {{
      var a = CFG.nav[i], b = CFG.ema_s[i], c = CFG.ema_l[i], vl = CFG.vol[i];
      if (a != null) {{ if (a < nMin) nMin = a; if (a > nMax) nMax = a; }}
      if (b != null) {{ if (b < nMin) nMin = b; if (b > nMax) nMax = b; }}
      if (c != null) {{ if (c < nMin) nMin = c; if (c > nMax) nMax = c; }}
      if (vl != null && vl > vMax) vMax = vl;
    }}
    var pad = Math.max(0.001, (nMax - nMin) * 0.07); nMin -= pad; nMax += pad; vMax *= 1.10;
    drawPanelFrame(p1, nMin, nMax, [nMin + (nMax-nMin)*0.15, (nMin+nMax)*0.5, nMin + (nMax-nMin)*0.85], 'Row 1 (55%): NAV + EMA' + CFG.ema_s_span + ' + EMA' + CFG.ema_l_span + ' + LOW/HIGH Signals');
    drawPath(CFG.ema_l, p1, nMin, nMax, T.ema_l, 1.4);
    drawPath(CFG.ema_s, p1, nMin, nMax, T.ema_s, 1.5);
    drawPath(CFG.nav, p1, nMin, nMax, T.nav, 1.9);
    for (var j = i0; j <= i1; j++) {{
      if (CFG.sig[j] === 'LOW' || CFG.sig[j] === 'HIGH') {{
        var sx = mx(j), sy = p1.b - ((CFG.nav[j] - nMin) / Math.max(1e-9, nMax - nMin)) * (p1.b - p1.t);
        var pts = CFG.sig[j] === 'LOW' ? (sx+','+(sy+1)+' '+(sx-4)+','+(sy+9)+' '+(sx+4)+','+(sy+9)) : (sx+','+(sy-1)+' '+(sx-4)+','+(sy-9)+' '+(sx+4)+','+(sy-9));
        svg.appendChild(mk('polygon', {{points: pts, fill: CFG.sig[j] === 'LOW' ? T.low : T.high}}));
      }}
    }}
    drawPanelFrame(p2, 0, 1, [0.2, 0.5, 0.8], 'Row 2 (22%): cum' + CFG.w_span + ' Expanding Percentile (p)');
    var qly = p2.b - CFG.q_low * (p2.b - p2.t), qhy = p2.b - CFG.q_high * (p2.b - p2.t);
    svg.appendChild(mk('line', {{x1: left, y1: qly, x2: right, y2: qly, stroke: T.low, 'stroke-dasharray': '5,4', 'stroke-width': 1.2}}));
    svg.appendChild(mk('line', {{x1: left, y1: qhy, x2: right, y2: qhy, stroke: T.high, 'stroke-dasharray': '5,4', 'stroke-width': 1.2}}));
    drawPath(CFG.p, p2, 0, 1, T.pct, 1.65);
    drawPanelFrame(p3, 0, vMax, [0, CFG.vol_thresh, vMax * 0.85], 'Row 3 (23%): Annualized Volatility & Threshold');
    var vty = p3.b - (CFG.vol_thresh / Math.max(1e-9, vMax)) * (p3.b - p3.t);
    svg.appendChild(mk('line', {{x1: left, y1: vty, x2: right, y2: vty, stroke: T.high, 'stroke-dasharray': '5,4', 'stroke-width': 1.2}}));
    drawPath(CFG.vol, p3, 0, vMax, T.vol, 1.65);
    var ticksN = Math.min(6, i1 - i0 + 1);
    for (var ti = 0; ti < ticksN; ti++) {{
      var di = Math.round(i0 + (ti / Math.max(1, ticksN - 1)) * (i1 - i0));
      var tx = mx(di);
      var xl = mk('text', {{x: tx, y: p3.b + 15, 'text-anchor': ti === 0 ? 'start' : (ti === ticksN - 1 ? 'end' : 'middle'), fill: T.muted, 'font-size': 10}});
      xl.textContent = dates[di]; svg.appendChild(xl);
    }}
    if (dragX0 !== null && dragX1 !== null && Math.abs(dragX1 - dragX0) >= 5) {{
      var rx = Math.max(left, Math.min(dragX0, dragX1)), rw = Math.min(right, Math.max(dragX0, dragX1)) - rx;
      for (var pi = 0; pi < geom.panels.length; pi++) {{
        var gp = geom.panels[pi];
        svg.appendChild(mk('rect', {{x: rx, y: gp.t, width: rw, height: gp.b - gp.t, fill: T.accent, 'fill-opacity': 0.15, stroke: T.accent, 'stroke-width': 1.1}}));
      }}
    }}
    vlineEl = mk('line', {{x1: left, y1: p1.t, x2: left, y2: p3.b, stroke: T.fg, 'stroke-opacity': 0.55, 'stroke-dasharray': '3,3', 'stroke-width': 1.2, display: 'none'}});
    svg.appendChild(vlineEl);
    if (hoverIdx !== null && hoverIdx >= i0 && hoverIdx <= i1) setVLine(mx(hoverIdx), hoverIdx);
  }}
  function pxToIdx(px){{
    if (!geom) return 0;
    var t = Math.max(0, Math.min(1, (px - geom.left) / Math.max(1, geom.right - geom.left)));
    return Math.round(geom.i0 + t * (geom.i1 - geom.i0));
  }}
  function localX(ev){{ return ev.clientX - svg.getBoundingClientRect().left; }}
  svg.addEventListener('mousedown', function(ev){{ if (ev.button === 0) {{ dragX0 = localX(ev); dragX1 = dragX0; }} }});
  window.addEventListener('mousemove', function(ev){{
    if (!geom) return;
    var x = localX(ev);
    if (dragX0 !== null) {{ dragX1 = x; draw(); return; }}
    if (x >= geom.left && x <= geom.right) {{
      hoverIdx = pxToIdx(x);
      var px = geom.left + ((hoverIdx - geom.i0) / Math.max(1, geom.i1 - geom.i0)) * (geom.right - geom.left);
      setVLine(px, hoverIdx);
    }}
  }});
  window.addEventListener('mouseup', function(ev){{
    if (dragX0 === null || !geom) return;
    var x1 = localX(ev), a = Math.min(dragX0, x1), b = Math.max(dragX0, x1);
    dragX0 = null; dragX1 = null;
    if (b - a >= 6) {{
      var ia = pxToIdx(a), ib = pxToIdx(b);
      if (ib > ia) {{
        zStart = dates[ia]; zEnd = dates[ib]; draw();
        window.cloview.postMessage({{source: 'python', kind: 'zoom', start: zStart, end: zEnd}});
        return;
      }}
    }}
    draw();
  }});
  function resetAll(){{
    zStart = dates[0]; zEnd = dates[n - 1]; draw();
    window.cloview.postMessage({{source: 'python', kind: 'zoom-all', start: zStart, end: zEnd}});
  }}
  svg.addEventListener('dblclick', resetAll);
  document.getElementById('reset-btn').addEventListener('click', resetAll);
  window.addEventListener('resize', draw);
  window.cloview.onHostData(function(d){{
    if (d && d.zoom_start && d.zoom_end) {{
      window.__hostZoomSeq = d.seq || (window.__hostZoomSeq + 1);
      zStart = String(d.zoom_start); zEnd = String(d.zoom_end); draw();
    }}
  }});
  window.__fundZoomTo = function(s, e){{
    zStart = String(s); zEnd = String(e); draw();
    window.cloview.postMessage({{source: 'python', kind: 'zoom', start: zStart, end: zEnd}});
  }};
  draw();
}})();
</script>
</body>
</html>
"""


# ---------------------------------------------------------------------------
# JSON-RPC 2.0 protocol loop (`cloview-bridge/1`)

def send(msg):
    sys.stdout.write(json.dumps(msg, ensure_ascii=False, separators=(",", ":")) + "\n")
    sys.stdout.flush()


def result_msg(req_id, res):
    return {"jsonrpc": "2.0", "id": req_id, "result": res}


def error_msg(req_id, code, message, data=None):
    err = {"code": code, "message": str(message)}
    if data is not None:
        err["data"] = data
    return {"jsonrpc": "2.0", "id": req_id, "error": err}


def handle_fund_analyze(req_id, params):
    try:
        ws = ensure_workspace_seeded((params or {}).get("workspace_dir"))
        code = str((params or {}).get("fund_code") or "110011").strip() or "110011"
        fname = resolve_fund_name(ws, code, (params or {}).get("fund_name"))
        p = dict(params or {})
        p["fund_code"] = code
        computed = load_and_compute_signals(p)
        rows = computed["rows"]
        vol_thresh = computed["vol_thresh"]
        if not rows:
            return result_msg(
                req_id,
                {
                    "fund_code": code,
                    "fund_name": fname,
                    "row_count": 0,
                    "full_start": "",
                    "full_end": "",
                    "zoom_start": "",
                    "zoom_end": "",
                    "window_day_count": 0,
                    "latest_date": "",
                    "latest_nav": 0.0,
                    "latest_signal": SIG_WAIT,
                    "vol_thresh": 0.0,
                    "window_return_pct": 0.0,
                    "max_drawdown_pct": 0.0,
                    "low_signal_count": 0,
                    "high_signal_count": 0,
                    "recent_signals": [],
                    "tail_rows": [],
                    "watchlist": read_watchlist(ws),
                },
            )
        sliced, z_start, z_end = slice_window(rows, p.get("zoom_start"), p.get("zoom_end"))
        m = len(sliced)
        win_ret = ((sliced[-1]["nav"] / sliced[0]["nav"]) - 1.0) * 100.0 if (m >= 2 and sliced[0]["nav"] > 0) else 0.0
        peak = sliced[0]["nav"]
        max_dd = 0.0
        for r in sliced:
            if r["nav"] > peak:
                peak = r["nav"]
            if peak > 0:
                dd = (r["nav"] / peak - 1.0) * 100.0
                if dd < max_dd:
                    max_dd = dd
        low_cnt = sum(1 for r in sliced if r["signal_final"] == SIG_LOW)
        high_cnt = sum(1 for r in sliced if r["signal_final"] == SIG_HIGH)
        events = []
        prev_s = SIG_WAIT
        for r in rows:
            cur_s = r["signal_final"]
            if cur_s != prev_s and cur_s in (SIG_LOW, SIG_HIGH):
                events.append(
                    {
                        "date": r["date"],
                        "nav": r["nav"],
                        "signal": cur_s,
                        "signal_code": signal_code(cur_s),
                        "p": r["p"],
                        "vol": r["vol"],
                    }
                )
            prev_s = cur_s
        recent_signals = list(reversed(events))[:14]
        latest = rows[-1]
        return result_msg(
            req_id,
            {
                "fund_code": code,
                "fund_name": fname,
                "row_count": len(rows),
                "full_start": rows[0]["date"],
                "full_end": rows[-1]["date"],
                "zoom_start": z_start,
                "zoom_end": z_end,
                "window_day_count": m,
                "latest_date": latest["date"],
                "latest_nav": latest["nav"],
                "latest_signal": latest["signal_final"],
                "vol_thresh": vol_thresh,
                "window_return_pct": win_ret,
                "max_drawdown_pct": max_dd,
                "low_signal_count": low_cnt,
                "high_signal_count": high_cnt,
                "recent_signals": recent_signals,
                "tail_rows": sliced[-25:],
                "watchlist": read_watchlist(ws),
                "params": computed["params"],
            },
        )
    except Exception as exc:
        return error_msg(req_id, -32020, str(exc))


def handle_fund_fetch(req_id, params):
    try:
        code = str((params or {}).get("code") or (params or {}).get("fund_code") or "").strip()
        if not code:
            return error_msg(req_id, -32602, "fund/fetch requires a non-empty code or ticker")
        ws = ensure_workspace_seeded((params or {}).get("workspace_dir"))
        csv_f = ws / f"{code}.csv"
        existing_text = csv_f.read_text(encoding="utf-8") if csv_f.is_file() else None
        existing_rows = parse_flexible_nav_csv(existing_text) if existing_text else []
        incremental = str((params or {}).get("mode") or "full").strip().lower() == "incremental"
        auto_next = normalize_date_str(next_date_from_csv(existing_text)) if (incremental and existing_text) else None
        start_iso = normalize_date_str((params or {}).get("start_date")) or auto_next
        today_iso = datetime.datetime.now(datetime.timezone.utc).date().isoformat()
        end_iso = normalize_date_str((params or {}).get("end_date")) or (today_iso if incremental else None)
        if incremental and start_iso and end_iso and start_iso > end_iso:
            crawled = {"name": None, "rows": [], "source": "up-to-date"}
        else:
            crawled = crawl_fund(code, (params or {}).get("source"), start_iso, end_iso, incremental)
        merged = merge_nav_rows(existing_rows, crawled["rows"])
        last_d = merged[-1]["date"] if merged else ""
        intraday = fetch_tiantian_intraday(code) if (bool((params or {}).get("fetch_intraday")) and is_cn_code(code)) else None
        intraday_added = bool(intraday and intraday["gzdate"] > last_d)
        if intraday_added:
            merged = merge_nav_rows(merged, [{"date": intraday["gzdate"], "nav": intraday["gsz"]}])
        dec = 2 if (merged and merged[-1]["nav"] > 25.0) else 4
        csv_f.write_text(format_nav_csv(merged, dec), encoding="utf-8")
        SIGNAL_CACHE.clear()
        resolved_nm = crawled.get("name") or (intraday or {}).get("name") or resolve_fund_name(ws, code)
        wl = upsert_watchlist(ws, code, resolved_nm)
        return result_msg(
            req_id,
            {
                "code": code,
                "name": resolve_fund_name(ws, code, resolved_nm),
                "source_used": crawled["source"],
                "added_rows": max(0, len(merged) - len(existing_rows)),
                "total_rows": len(merged),
                "start_date": merged[0]["date"] if merged else "",
                "end_date": merged[-1]["date"] if merged else "",
                "intraday_appended": intraday_added,
                "csv_path": csv_f.resolve().as_posix(),
                "watchlist": wl,
            },
        )
    except Exception as exc:
        return error_msg(req_id, -32010, str(exc))


def handle_fund_import_csv(req_id, params):
    try:
        src_path = str((params or {}).get("source_path") or (params or {}).get("path") or "").strip()
        if not src_path or not Path(src_path).is_file():
            return error_msg(req_id, -32602, f"CSV file does not exist: {src_path}")
        src_f = Path(src_path)
        raw_code = str((params or {}).get("code") or "").strip() or src_f.stem
        code = re.sub(r"[^A-Za-z0-9._-]", "_", raw_code)
        rows = parse_flexible_nav_csv(src_f.read_text(encoding="utf-8"))
        if not rows:
            return error_msg(req_id, -32015, "Imported CSV contains no valid (date, nav) rows")
        ws = ensure_workspace_seeded((params or {}).get("workspace_dir"))
        dst_f = ws / f"{code}.csv"
        dec = 2 if rows[-1]["nav"] > 25.0 else 4
        dst_f.write_text(format_nav_csv(rows, dec), encoding="utf-8")
        SIGNAL_CACHE.clear()
        wl = upsert_watchlist(ws, code, (params or {}).get("name") or code)
        return result_msg(
            req_id,
            {
                "code": code,
                "name": resolve_fund_name(ws, code, (params or {}).get("name")),
                "total_rows": len(rows),
                "start_date": rows[0]["date"],
                "end_date": rows[-1]["date"],
                "csv_path": dst_f.resolve().as_posix(),
                "watchlist": wl,
            },
        )
    except Exception as exc:
        return error_msg(req_id, -32015, str(exc))


def handle_fund_export_csv(req_id, params):
    try:
        mode = "nav" if str((params or {}).get("mode") or "signals").strip().lower() == "nav" else "signals"
        code = str((params or {}).get("fund_code") or "110011").strip() or "110011"
        ws = ensure_workspace_seeded((params or {}).get("workspace_dir"))
        tp = str((params or {}).get("target_path") or (params or {}).get("path") or "").strip()
        target = Path(tp) if tp else (ws / "exports" / f"{code}-{mode}.csv")
        target.parent.mkdir(parents=True, exist_ok=True)
        p = dict(params or {})
        p["fund_code"] = code
        computed = load_and_compute_signals(p)
        if mode == "nav":
            clean = prepare_nav_rows(computed["raw_rows"], p)
            dec = 2 if (clean and clean[-1]["nav"] > 25.0) else 4
            target.write_text(format_nav_csv(clean, dec), encoding="utf-8")
            return result_msg(req_id, {"path": target.resolve().as_posix(), "rows": len(clean), "mode": "nav"})
        target.write_text(format_signals_csv(computed["rows"]), encoding="utf-8")
        return result_msg(req_id, {"path": target.resolve().as_posix(), "rows": len(computed["rows"]), "mode": "signals"})
    except Exception as exc:
        return error_msg(req_id, -32016, str(exc))


def handle_plot_render(req_id, params):
    global COUNTER
    if not isinstance(params, dict):
        return error_msg(req_id, -32602, "params must be an object")
    plot_name = params.get("plot")
    if plot_name not in PLOTS:
        return error_msg(req_id, -32602, f"unknown plot '{plot_name}'", {"plots": PLOTS})
    width = float(params.get("width", 760))
    height = float(params.get("height", 220))
    scale = float(params.get("scale", 2))
    stem = sanitize_stem(params.get("tag"), plot_name)
    COUNTER += 1
    out_file = OUT_DIR / f"{stem}-{os.getpid()}-{COUNTER}.png"
    t0 = time.perf_counter()
    try:
        px_w, px_h, coordmap = render_fund_plot(out_file, plot_name, params.get("options") or {}, width, height, scale)
        ms = int(round((time.perf_counter() - t0) * 1000.0))
        path_str = out_file.resolve().as_posix()
        forget_old_files(stem, path_str)
        return result_msg(
            req_id,
            {
                "path": path_str,
                "width_px": px_w,
                "height_px": px_h,
                "format": "png",
                "ms": ms,
                "coordmap": coordmap,
            },
        )
    except Exception as exc:
        try:
            out_file.unlink(missing_ok=True)
        except OSError:
            pass
        return error_msg(req_id, -32050, str(exc), {"plot": plot_name})


def handle_widget_render(req_id, params):
    global COUNTER
    if not isinstance(params, dict):
        return error_msg(req_id, -32602, "params must be an object")
    wname = params.get("widget")
    if wname not in WIDGETS:
        return error_msg(req_id, -32602, f"unknown widget '{wname}'", {"widgets": WIDGETS})
    width = int(round(float(params.get("width", 780))))
    height = int(round(float(params.get("height", 540))))
    stem = sanitize_stem(params.get("tag"), wname)
    COUNTER += 1
    out_file = OUT_DIR / f"widget-{stem}-{os.getpid()}-{COUNTER}.html"
    t0 = time.perf_counter()
    try:
        html_doc = render_3panel_widget_html(params.get("options") or {}, width, height)
        out_file.write_text(html_doc, encoding="utf-8")
        ms = int(round((time.perf_counter() - t0) * 1000.0))
        path_str = out_file.resolve().as_posix()
        forget_old_files(f"widget-{stem}", path_str)
        return result_msg(
            req_id,
            {
                "path": path_str,
                "widget": wname,
                "format": "html",
                "width": width,
                "height": height,
                "ms": ms,
            },
        )
    except Exception as exc:
        try:
            out_file.unlink(missing_ok=True)
        except OSError:
            pass
        return error_msg(req_id, -32050, str(exc), {"widget": wname})


def main():
    for raw_line in sys.stdin:
        line = raw_line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except ValueError:
            send(error_msg(None, -32700, "parse error"))
            continue
        if not isinstance(msg, dict):
            send(error_msg(None, -32600, "invalid request"))
            continue
        method = msg.get("method")
        req_id = msg.get("id")
        if method is None or req_id is None:
            continue
        params = msg.get("params") or {}
        if method == "$/initialize":
            send(
                result_msg(
                    req_id,
                    {
                        "protocol": PROTOCOL,
                        "name": "cloview-fund-python",
                        "version": VERSION,
                        "methods": [
                            "fund/analyze",
                            "fund/fetch",
                            "fund/import-csv",
                            "fund/export-csv",
                            "plot/render",
                            "plot/list",
                            "widget/render",
                            "widget/list",
                        ],
                        "python": sys.version.split()[0],
                        "engine": "Python 3 Stdlib Quant + Raster + SVG",
                    },
                )
            )
        elif method == "$/ping":
            send(result_msg(req_id, "pong"))
        elif method == "$/shutdown":
            send(result_msg(req_id, None))
            break
        elif method == "plot/list":
            send(result_msg(req_id, PLOTS))
        elif method == "widget/list":
            send(result_msg(req_id, WIDGETS))
        elif method == "fund/analyze":
            send(handle_fund_analyze(req_id, params))
        elif method == "fund/fetch":
            send(handle_fund_fetch(req_id, params))
        elif method == "fund/import-csv":
            send(handle_fund_import_csv(req_id, params))
        elif method == "fund/export-csv":
            send(handle_fund_export_csv(req_id, params))
        elif method == "plot/render":
            send(handle_plot_render(req_id, params))
        elif method == "widget/render":
            send(handle_widget_render(req_id, params))
        else:
            send(error_msg(req_id, -32601, f"unknown method {method}"))


if __name__ == "__main__":
    main()
