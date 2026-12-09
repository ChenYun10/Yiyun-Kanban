# -*- coding: utf-8 -*-
"""平板横屏桌面 Dashboard 后端

采集：主机负载 / VMware 虚拟机 / 网络出口 / 天气 / QQ音乐(SMTC)歌词
接口：
  GET  /              -> 前端页面
  GET  /api/all       -> 音乐 + 主机 + 虚拟机 + 网络 + 平板（前端 1s 轮询）
  GET  /api/weather   -> 天气（前端 5 分钟轮询）
  POST /api/tablet    -> 平板上报负载
"""
import asyncio
import json
import os
import platform
import re
import socket
import struct
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.request

import psutil
from flask import Flask, Response, jsonify, request

BASE = os.path.dirname(os.path.abspath(__file__))
STATIC = os.path.join(BASE, "static")
PORT = 8899
ADB = r"C:\Program Files (x86)\搞机助手\adb.exe"
ADB_TARGET = "192.168.2.223:5555"
NO_WINDOW = 0x08000000

# pythonw 启动时没有控制台，把输出接到日志文件，便于排查
if sys.stdout is None or sys.stderr is None:
    sys.stdout = sys.stdout or open(os.path.join(BASE, "server.log"), "a", encoding="utf-8", buffering=1)
    sys.stderr = sys.stderr or open(os.path.join(BASE, "server.err.log"), "a", encoding="utf-8", buffering=1)

app = Flask(__name__, static_folder=None)
_lock = threading.Lock()

STATE = {
    "music": {"title": "", "artist": "", "album": "", "status": "idle",
              "cover": "", "pos": 0.0, "lines": [], "cur": -1},
    "metrics": {"host": {}, "vms": [], "net": {}},
    "nas": {"online": False},
    "weather": {},
    "tablet": {"online": False},
}

# ----------------------------------------------------------------- 工具
def http_json(url, headers=None, timeout=8):
    req = urllib.request.Request(url, headers=headers or {"User-Agent": "Mozilla/5.0"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        txt = r.read().decode("utf-8", "ignore").strip()
    if txt.startswith("callback("):
        txt = txt[len("callback("):].rstrip(");")
    return json.loads(txt)


# ----------------------------------------------------------------- 音乐
_lyric_cache = {}
_song_key = None
_song_pos = 0.0
_last_tick = time.time()
_last_status = "idle"
_QQ_HEADERS = {"Referer": "https://y.qq.com/", "User-Agent": "Mozilla/5.0"}
# 歌词偏移（秒）：负数=高亮延后，正数=提前。播放器上报进度略偏快时用负值。
LYRIC_OFFSET = -0.15


def parse_lrc(text):
    out = []
    for line in text.splitlines():
        m = re.match(r"\[(\d+):(\d+)(?:[.:](\d+))?\](.*)", line)
        if not m:
            continue
        t = int(m.group(1)) * 60 + int(m.group(2)) + (int(m.group(3) or 0) / 100.0)
        txt = m.group(4).strip()
        if txt:
            out.append([round(t, 2), txt])
    return out


_ARTIST_SPLIT = re.compile(r"[/;,&、]+")

# 版本标记：当前播放的不是这些版本时，候选里出现就要大幅降权
_VERSION_MARKS = (
    "伴奏", "纯音乐", "翻唱", "cover", "remix", "dj", "片段", "现场", "live",
    "演唱会", "铃声", "钢琴", "吉他", "八音盒", "8bit", "加速", "降速", "慢速",
    "女声", "男声", "童声", "ktv", "伴唱", "和声", "器乐", "instrumental",
    "inst", "合唱", "混音", "前奏", "副歌", "试听", "抖音", "完整版", "修复版",
    "翻自", "致敬", "改编", "demo", "清唱", "acoustic", "unplugged",
    "musicbox", "piano", "guitar", "orchestra",
)


def _norm_text(s):
    """归一化：小写、去空白与常见标点，便于比较标题/歌手。"""
    s = (s or "").lower()
    s = re.sub(r"[\s\u3000]+", "", s)
    return re.sub(r"[·・,，.。!！?？'\"“”‘’()（）\[\]【】\-_—/\\|&+~]+", "", s)


def _base_title(s):
    """去掉括号里的版本说明，如「七里香 (Live)」→「七里香」。"""
    s = re.sub(r"[\(（\[【].*?[\)）\]】]", "", s or "")
    return _norm_text(s)


def _split_artists(s):
    return [a.strip() for a in _ARTIST_SPLIT.split(s or "") if a.strip()]


def _has_mark(text, mark):
    if not text:
        return False
    if mark.isascii():
        return re.search(r"(?<![a-z])%s(?![a-z])" % re.escape(mark), text) is not None
    return mark in text


def _song_score(song, title, artist, album, duration):
    """给搜索结果打分：标题 > 歌手 > 专辑 > 时长，并惩罚翻唱/伴奏/现场等版本。"""
    name = song.get("songname") or song.get("title") or ""
    singers = [x.get("name") or "" for x in (song.get("singer") or [])]
    singer_txt = "/".join(singers)
    alb = song.get("albumname") or ""

    nt, nn, nb = _norm_text(title), _norm_text(name), _base_title(name)
    score = 0.0

    if nt and nt == nn:
        score += 120
    elif nt and nt == nb:
        score += 100
    elif nt and nn and (nt in nn or nn in nt):
        score += 60
    elif nt and nb and (nt in nb or nb in nt):
        score += 45
    else:
        score -= 30

    target_artists = [_norm_text(a) for a in _split_artists(artist)]
    cand_artists = [_norm_text(a) for a in singers]
    if target_artists:
        exact = any(a and a in cand_artists for a in target_artists)
        loose = any(a and any(a in c or c in a for c in cand_artists if c)
                    for a in target_artists)
        if exact:
            score += 70
        elif loose:
            score += 35
        else:
            score -= 35

    na = _norm_text(album)
    if na and alb:
        nb_alb = _norm_text(alb)
        if na == nb_alb:
            score += 20
        elif na in nb_alb or nb_alb in na:
            score += 8

    try:
        iv = float(song.get("interval") or 0)
    except (TypeError, ValueError):
        iv = 0.0
    if duration and iv:
        diff = abs(iv - float(duration))
        if diff <= 3:
            score += 20
        elif diff <= 8:
            score += 8
        elif diff > 15:
            score -= 12

    low_query = (title or "").lower()
    low_cand = (name + " " + singer_txt).lower()
    for mark in _VERSION_MARKS:
        if _has_mark(low_cand, mark) and not _has_mark(low_query, mark):
            score -= 45
    if any(_has_mark(low_cand, m) for m in ("伴奏", "纯音乐", "instrumental")):
        score -= 20
    return score


# 搜索接口互为备份：QQ 经常单独挂掉其中一个（client_search_cp 偶发持续 500）
_SEARCH_ENDPOINTS = (
    "https://c.y.qq.com/soso/fcgi-bin/search_for_qq_cp",
    "https://c.y.qq.com/soso/fcgi-bin/client_search_cp",
)


def _search_songs(q):
    for base in _SEARCH_ENDPOINTS:
        try:
            s = http_json(f"{base}?w={q}&format=json&n=20&utf8=1", _QQ_HEADERS)
            songs = (((s.get("data") or {}).get("song") or {}).get("list") or [])
            if songs:
                return songs
        except Exception:
            continue
    return []


def lookup_song(title, artist, album="", duration=0.0):
    """搜索歌曲 -> songmid / albummid / 歌词（纯网络请求，结果由调用方缓存）

    对搜索结果按标题/歌手/专辑/时长打分，避免把翻唱、伴奏、Live 等版本当成原曲。
    """
    result = {"lines": [], "cover": "", "_ok": False}
    try:
        artists = _split_artists(artist)
        first_singer = artists[0] if artists else ""
        q = urllib.parse.quote(f"{title} {first_singer}".strip())
        songs = _search_songs(q)
        if not songs:
            return result
        result["_ok"] = True
        ranked = sorted(songs, key=lambda x: _song_score(x, title, artist, album, duration),
                        reverse=True)
        best_score = _song_score(ranked[0], title, artist, album, duration)
        # 分数过低说明没有搜到同一首歌，宁可暂时没有歌词，也不要显示错版本
        if best_score < 45:
            return result

        picked = None
        for cand in ranked[:4]:
            if _song_score(cand, title, artist, album, duration) < max(45, best_score - 30):
                break
            mid = cand.get("songmid")
            if not mid:
                continue
            try:
                r = http_json(
                    f"https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid={mid}&format=json&nobase64=1",
                    _QQ_HEADERS)
            except Exception:
                continue
            lines = parse_lrc(r.get("lyric") or "") if r.get("retcode") == 0 else []
            if lines:
                picked = cand
                result["lines"] = lines
                break
            if picked is None:
                picked = cand  # 先记下最高分版本，封面/信息至少对应正确的歌
        if picked is None:
            picked = ranked[0]
        albummid = picked.get("albummid")
        if albummid:
            result["cover"] = f"https://y.qq.com/music/photo_new/T002R300x300M000{albummid}.jpg"
    except Exception:
        pass
    return result


_lyric_pending = {}


def _kick_lookup(key, title, artist, album="", duration=0.0):
    """把歌词/封面查询丢到后台线程，避免阻塞切歌后的状态更新。"""
    now = time.time()
    if key in _lyric_pending and now - _lyric_pending[key] < 30:
        return
    _lyric_pending[key] = now
    threading.Thread(target=_lookup_worker, args=(key, title, artist, album, duration),
                     name="lyric", daemon=True).start()


def _lookup_worker(key, title, artist, album="", duration=0.0):
    # QQ 接口偶发 500，重试几次；搜索成功但无歌词（纯音乐）则不再重试
    result = {"lines": [], "cover": "", "_ok": False}
    for _ in range(3):
        result = lookup_song(title, artist, album, duration)
        if result.get("_ok"):
            break
        time.sleep(0.6)
    result["_ts"] = time.time()
    with _lock:
        if len(_lyric_cache) >= 200:
            _lyric_cache.clear()
        _lyric_cache[key] = result
        _lyric_pending.pop(key, None)
    # 预热封面缓存，平板首次取图时直接命中
    cover = result.get("cover")
    if cover:
        try:
            if cover not in _cover_cache:
                req = urllib.request.Request(cover, headers=_QQ_HEADERS)
                with urllib.request.urlopen(req, timeout=8) as r:
                    data = r.read()
                if len(_cover_cache) >= 60:
                    _cover_cache.clear()
                _cover_cache[cover] = data
        except Exception:
            pass


def _get_lyric(key, title, artist, album="", duration=0.0):
    """取缓存歌词；未查到则触发后台查询。

    搜索成功（含纯音乐）缓存 10 分钟；网络失败只缓存 20 秒，
    避免个别 500 导致长时间无歌词，也不会每 0.5 秒重复请求。
    """
    ent = _lyric_cache.get(key)
    if ent is not None:
        age = time.time() - ent.get("_ts", 0)
        if ent.get("lines") or (ent.get("_ok") and age < 600) or age < 20:
            return ent
    if title:
        _kick_lookup(key, title, artist, album, duration)
    return ent or {"lines": [], "cover": ""}


def music_worker():
    try:
        asyncio.run(_music_main())
    except Exception as e:
        print("music worker stopped:", e)


async def _music_main():
    from winsdk.windows.media.control import (
        GlobalSystemMediaTransportControlsSessionManager as SessionManager,
    )
    mgr = await SessionManager.request_async()
    global _song_key, _song_pos, _last_tick, _last_status
    _last_tick = time.time()
    while True:
        try:
            s = mgr.get_current_session()
            title = artist = album = ""
            status = "idle"
            pos = 0.0
            duration = 0.0
            synced = False
            if s:
                p = await s.try_get_media_properties_async()
                title = p.title or ""
                artist = p.artist or ""
                album = p.album_title or ""
                raw = int(s.get_playback_info().playback_status)
                status = {4: "playing", 5: "paused", 3: "stopped"}.get(raw, "open")
                # SMTC 时间轴：真实播放进度，拖动进度条也能实时反映
                try:
                    tl = s.get_timeline_properties()
                    end = tl.end_time.total_seconds()
                    if end > 0:
                        synced = True
                        duration = end
                        pos = tl.position.total_seconds()
                        if status == "playing":
                            pos += max(0.0, time.time() - tl.last_updated_time.timestamp())
                        pos = max(0.0, min(pos, end))
                except Exception:
                    pass
            now = time.time()
            key = f"{title}|{artist}"
            with _lock:
                if key != _song_key:
                    _song_key = key
                    _song_pos = 0.0
                if synced:
                    _song_pos = pos
                elif status == "playing":
                    _song_pos += now - _last_tick
                _last_tick = now
                _last_status = status

                lyric = _get_lyric(key, title, artist, album, duration) if title else {"lines": [], "cover": ""}
                lines = [x[1] for x in lyric["lines"]]
                times = [round(x[0], 2) for x in lyric["lines"]]
                cur = -1
                for i, t in enumerate(times):
                    if t <= _song_pos + LYRIC_OFFSET:
                        cur = i
                    else:
                        break
                STATE["music"] = {
                    "title": title, "artist": artist, "album": album,
                    "status": status,
                    "cover": ("/api/cover?u=" + urllib.parse.quote(lyric["cover"], safe=""))
                             if lyric["cover"] else "",
                    "pos": round(_song_pos, 2), "duration": round(duration, 1),
                    "synced": synced, "lines": lines, "times": times, "cur": cur,
                    "ts": now,
                }
        except Exception:
            pass
        await asyncio.sleep(0.5)


# ----------------------------------------------------------------- 主机 / VM
_vm_procs = {}
_cpu_model = None


def host_cpu_model():
    """本机 CPU 型号（注册表，只读一次）"""
    global _cpu_model
    if _cpu_model:
        return _cpu_model
    try:
        import winreg
        key = winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE,
                             r"HARDWARE\DESCRIPTION\System\CentralProcessor\0")
        _cpu_model = winreg.QueryValueEx(key, "ProcessorNameString")[0].strip()
    except Exception:
        _cpu_model = platform.processor() or ""
    return _cpu_model


def collect_host(prev_net):
    vm = psutil.virtual_memory()
    du = psutil.disk_usage("C:\\")
    net = psutil.net_io_counters()
    up = down = 0
    if prev_net:
        up = max(0, net.bytes_sent - prev_net.bytes_sent)
        down = max(0, net.bytes_recv - prev_net.bytes_recv)
    boot = time.time() - psutil.boot_time()
    days, rem = divmod(int(boot), 86400)
    hours = rem // 3600
    return {
        "name": os.environ.get("COMPUTERNAME", "SERVER"),
        "cpu": psutil.cpu_percent(interval=None),
        "mem": vm.percent,
        "memUsed": round(vm.used / 1073741824, 1),
        "memTotal": round(vm.total / 1073741824, 1),
        "disk": du.percent,
        "diskUsed": round(du.used / 1073741824, 1),
        "diskTotal": round(du.total / 1073741824, 1),
        "uptime": f"{days}天{hours}小时" if days else f"{hours}小时",
        "netUp": up,
        "netDown": down,
        "cores": psutil.cpu_count(),
        "cpuModel": host_cpu_model(),
    }


def read_vmx(path):
    """直接读取 .vmx 配置，不启动任何外部进程"""
    info = {"name": os.path.splitext(os.path.basename(path))[0], "memMB": 0, "vcpu": 0}
    try:
        with open(path, "r", encoding="utf-8", errors="ignore") as f:
            for line in f:
                if line.startswith("memsize"):
                    info["memMB"] = int(re.findall(r"\d+", line)[0])
                elif line.startswith("numvcpus"):
                    info["vcpu"] = int(re.findall(r"\d+", line)[0])
                elif line.startswith("displayName"):
                    info["name"] = line.split("=", 1)[1].strip().strip('"')
    except Exception:
        pass
    return info


def collect_vms():
    """枚举 vmware-vmx.exe 进程识别运行中的虚拟机（不调用 vmrun）"""
    vms = []
    for p in psutil.process_iter(["pid", "name"]):
        if (p.info["name"] or "").lower() != "vmware-vmx.exe":
            continue
        try:
            args = p.cmdline()
        except Exception:
            continue
        vmx = ""
        for a in args:
            a = a.strip('"')
            if a.lower().endswith(".vmx") and os.path.exists(a):
                vmx = a
                break
        if not vmx:
            continue
        info = read_vmx(vmx)
        cpu = rss = 0
        proc = _vm_procs.get(p.info["pid"])
        try:
            if proc is None:
                proc = psutil.Process(p.info["pid"])
                proc.cpu_percent(None)
                _vm_procs[p.info["pid"]] = proc
            cpu = proc.cpu_percent(None)
            rss = proc.memory_info().rss
        except Exception:
            pass
        vms.append({
            "name": info["name"], "memMB": info["memMB"], "vcpu": info["vcpu"],
            "cpu": round(cpu / max(1, psutil.cpu_count()), 1),
            "rssMB": round(rss / 1048576),
        })
    return vms


# ----------------------------------------------------------------- NAS（远程负载）
NAS_METRICS_URL = os.environ.get("NAS_METRICS_URL", "http://192.168.2.7:8898/")


def collect_nas():
    try:
        d = http_json(NAS_METRICS_URL, timeout=4)
        d["online"] = True
        return d
    except Exception:
        return {"online": False}


def nas_worker():
    while True:
        d = collect_nas()
        with _lock:
            STATE["nas"] = d
        time.sleep(1)


# ----------------------------------------------------------------- 网络出口
_net_cache = {"ts": 0, "ip": "", "isp": "", "region": "", "city": "", "lat": None, "lon": None}
_latency_cache = {"ts": 0, "items": [], "loss": 0}


def dns_ms(host, timeout=1.5):
    """UDP DNS 查询往返耗时（纯 socket，不启动进程）"""
    qname = b"\x03www\x05baidu\x03com\x00"
    pkt = struct.pack("!HHHHHH", 0x2FA1, 0x0100, 1, 0, 0, 0) + qname + struct.pack("!HH", 1, 1)
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.settimeout(timeout)
    try:
        t0 = time.perf_counter()
        s.sendto(pkt, (host, 53))
        s.recvfrom(512)
        return round((time.perf_counter() - t0) * 1000)
    except Exception:
        return None
    finally:
        s.close()


def collect_net_info():
    now = time.time()
    if now - _net_cache["ts"] > 900:
        try:
            d = http_json("http://ip-api.com/json/?lang=zh-CN&fields=status,country,regionName,city,isp,query,lat,lon")
            if d.get("status") == "success":
                _net_cache.update(ts=now, ip=d.get("query", ""), isp=d.get("isp", ""),
                                  region=d.get("regionName", ""), city=d.get("city", ""),
                                  lat=d.get("lat"), lon=d.get("lon"))
        except Exception:
            _net_cache["ts"] = now - 800
    return _net_cache


def collect_latency():
    now = time.time()
    if now - _latency_cache["ts"] > 10:
        targets = [("网关", "192.168.2.1"), ("阿里 DNS", "223.5.5.5"),
                   ("腾讯 DNS", "119.29.29.29"), ("114 DNS", "114.114.114.114")]
        items = [{"name": name, "ms": dns_ms(host)} for name, host in targets]
        ok = sum(1 for i in items if i["ms"] is not None)
        _latency_cache.update(ts=now, items=items,
                              loss=round((len(items) - ok) / len(items) * 100))
    return _latency_cache


# ----------------------------------------------------------------- 天气
_weather = {"ts": 0}
WMO = {0: "晴", 1: "晴间多云", 2: "多云", 3: "阴", 45: "雾", 48: "冻雾",
       51: "小毛雨", 53: "毛雨", 55: "强毛雨", 61: "小雨", 63: "中雨", 65: "大雨",
       66: "冻雨", 67: "强冻雨", 71: "小雪", 73: "中雪", 75: "大雪", 77: "雪粒",
       80: "阵雨", 81: "强阵雨", 82: "暴雨", 85: "阵雪", 86: "强阵雪",
       95: "雷阵雨", 96: "雷阵雨伴冰雹", 99: "强雷暴"}


def build_weather(lat, lon, city=""):
    """按经纬度拉取 open-meteo 天气"""
    url = ("https://api.open-meteo.com/v1/forecast"
           f"?latitude={lat}&longitude={lon}"
           "&current=temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m,apparent_temperature"
           "&daily=temperature_2m_max,temperature_2m_min&timezone=Asia%2FShanghai&forecast_days=1")
    d = http_json(url, timeout=12)
    cur = d.get("current", {})
    daily = d.get("daily", {})
    code = int(cur.get("weather_code", 0) or 0)
    return {
        "ts": time.time(),
        "temp": round(cur.get("temperature_2m", 0)),
        "feels": round(cur.get("apparent_temperature", 0)),
        "humidity": cur.get("relative_humidity_2m"),
        "wind": cur.get("wind_speed_10m"),
        "code": code,
        "desc": WMO.get(code, "未知"),
        "high": round((daily.get("temperature_2m_max") or [0])[0]),
        "low": round((daily.get("temperature_2m_min") or [0])[0]),
        "city": city,
    }


def resolve_weather_location():
    """天气地区优先取平板本机出口 IP，取不到再退回服务器出口"""
    ip = collect_tablet_egress().get("ip")
    if ip:
        try:
            d = http_json("http://ip-api.com/json/%s?lang=zh-CN"
                          "&fields=status,regionName,city,lat,lon" % ip)
            if d.get("status") == "success" and d.get("lat") is not None:
                return d.get("lat"), d.get("lon"), d.get("city") or d.get("regionName") or ""
        except Exception:
            pass
    info = collect_net_info()
    return info.get("lat"), info.get("lon"), info.get("city") or info.get("region", "")


def weather_worker():
    while True:
        try:
            lat, lon, city = resolve_weather_location()
            if lat is not None and lon is not None:
                w = build_weather(lat, lon, city)
                _weather.clear()
                _weather.update(w)
                with _lock:
                    STATE["weather"] = dict(_weather)
        except Exception:
            pass
        time.sleep(600)


# ----------------------------------------------------------------- 平板（局域网 adb）
_adb_prev = {"total": 0, "idle": 0}
_TABLET_CMD = ("head -1 /proc/stat; grep -E 'MemTotal|MemAvailable' /proc/meminfo; "
               "dumpsys battery | grep -E 'level:|temperature:|status:'")


def adb_shell(cmd, timeout=8):
    """通过局域网 adb 在平板上执行命令（无窗口）"""
    try:
        p = subprocess.run([ADB, "-s", ADB_TARGET, "shell", cmd],
                           capture_output=True, timeout=timeout,
                           creationflags=NO_WINDOW)
        return p.stdout.decode("utf-8", "ignore")
    except Exception:
        return ""


TABLET_EGRESS_PY = os.path.join(BASE, "tablet_egress.py")
_TABLET_PY = "/data/local/tmp/tablet_egress.py"
_egress_cache = {"ts": 0.0, "ip": "", "area": ""}
_egress_pushed = False


def collect_tablet_egress():
    """平板本机出口 IP：平板上 DNS(53) 被拦截，由 tablet_egress.py 走 DoH 查询，10 分钟缓存"""
    global _egress_pushed
    now = time.time()
    if now - _egress_cache["ts"] < 600 and _egress_cache["ip"]:
        return _egress_cache
    if not _egress_pushed:
        try:
            subprocess.run([ADB, "-s", ADB_TARGET, "push", TABLET_EGRESS_PY, _TABLET_PY],
                           capture_output=True, timeout=15, creationflags=NO_WINDOW)
            _egress_pushed = True
        except Exception:
            pass
    for py in ("/data/data/com.termux/files/usr/bin/python3", "python3"):
        out = adb_shell('su -c "%s %s"' % (py, _TABLET_PY), timeout=25).strip()
        try:
            d = json.loads(out.splitlines()[-1]) if out else {}
        except Exception:
            continue
        if d.get("ip"):
            _egress_cache.update(ts=now, ip=d["ip"], area=d.get("area", ""))
            break
    return _egress_cache


def collect_tablet():
    out = adb_shell(_TABLET_CMD)
    if "cpu " not in out:
        try:
            subprocess.run([ADB, "connect", ADB_TARGET], capture_output=True,
                           timeout=8, creationflags=NO_WINDOW)
        except Exception:
            pass
        out = adb_shell(_TABLET_CMD)
    if "cpu " not in out:
        return None
    nums = None
    mem_total = mem_avail = 0
    level = temp = status = None
    for line in out.splitlines():
        line = line.strip()
        if line.startswith("cpu "):
            nums = [int(x) for x in line.split()[1:8]]
        elif line.startswith("MemTotal:"):
            mem_total = int(re.findall(r"\d+", line)[0])
        elif line.startswith("MemAvailable:"):
            mem_avail = int(re.findall(r"\d+", line)[0])
        elif line.startswith("level:"):
            level = int(re.findall(r"\d+", line)[0])
        elif line.startswith("temperature:"):
            temp = round(int(re.findall(r"\d+", line)[0]) / 10, 1)
        elif line.startswith("status:"):
            status = int(re.findall(r"\d+", line)[0])
    if not nums:
        return None
    total = sum(nums)
    idle = nums[3] + nums[4]          # idle + iowait
    cpu = 0.0
    if _adb_prev["total"] and total > _adb_prev["total"]:
        dt = total - _adb_prev["total"]
        di = idle - _adb_prev["idle"]
        cpu = round(max(0.0, 1 - di / dt) * 100, 1)
    _adb_prev.update(total=total, idle=idle)
    mem = round((1 - mem_avail / mem_total) * 100, 1) if mem_total else None
    return {"cpu": cpu, "mem": mem, "battery": level,
            "charging": status in (2, 5), "temp": temp}


def tablet_worker():
    while True:
        try:
            d = collect_tablet()
            if d:
                d["ts"] = time.time()
                with _lock:
                    STATE["tablet"] = d
        except Exception:
            pass
        time.sleep(10)


# ----------------------------------------------------------------- 采集主循环
def metrics_worker():
    prev_net = None
    tick = 0
    psutil.cpu_percent(interval=None)
    while True:
        try:
            now = time.time()
            host = collect_host(prev_net)
            prev_net = psutil.net_io_counters()
            data = {"host": host}
            if tick % 3 == 0:
                data["vms"] = collect_vms()
                collect_net_info()
                data["net"] = {
                    "ip": _net_cache.get("ip", ""),
                    "isp": _net_cache.get("isp", ""),
                    "region": " ".join(x for x in [_net_cache.get("region"), _net_cache.get("city")] if x),
                }
            else:
                with _lock:
                    old = STATE.get("metrics", {})
                data["vms"] = old.get("vms", [])
                data["net"] = old.get("net", {})
            lat = collect_latency()
            data["net"]["latency"] = lat["items"]
            data["net"]["loss"] = lat["loss"]
            data["ts"] = now
            with _lock:
                STATE["metrics"] = data
        except Exception:
            pass
        tick += 1
        time.sleep(2)


# ----------------------------------------------------------------- 路由
@app.route("/")
def index():
    from flask import send_from_directory
    return send_from_directory(STATIC, "index.html")


@app.route("/static/<path:p>")
def static_files(p):
    from flask import send_from_directory
    return send_from_directory(STATIC, p)


@app.route("/api/all")
def api_all():
    now = time.time()
    with _lock:
        music = dict(STATE["music"])
        # 用请求时刻修正到最新进度，避免返回 0.5s 采样点的旧位置
        if music.get("status") == "playing" and music.get("ts"):
            pos = music.get("pos", 0.0) + max(0.0, now - music["ts"])
            dur = music.get("duration") or 0
            if dur:
                pos = min(pos, dur)
            music["pos"] = round(pos, 2)
        # 用最新进度重算当前行，旧版前端也能少一拍延迟
        cur = -1
        for i, t in enumerate(music.get("times") or []):
            if t <= music.get("pos", 0.0) + LYRIC_OFFSET:
                cur = i
            else:
                break
        music["cur"] = cur
        music["ts"] = now
        metrics = dict(STATE["metrics"])
        metrics["nas"] = dict(STATE.get("nas", {"online": False}))
        tablet = dict(STATE["tablet"])
    tablet["online"] = bool(tablet.get("ts")) and (now - tablet["ts"] < 20)
    return jsonify({"music": music, "metrics": metrics, "tablet": tablet,
                    "serverTime": now})


_weather_gps = {"key": "", "ts": 0, "data": {}}
_cover_cache = {}


@app.route("/api/cover")
def api_cover():
    """QQ 音乐封面代理（平板直连腾讯图床不稳定）"""
    u = request.args.get("u", "")
    if not u.startswith("https://y.qq.com/"):
        return "", 400
    if u in _cover_cache:
        return Response(_cover_cache[u], mimetype="image/jpeg")
    try:
        req = urllib.request.Request(u, headers=_QQ_HEADERS)
        with urllib.request.urlopen(req, timeout=8) as r:
            data = r.read()
    except Exception:
        return "", 502
    if len(_cover_cache) > 60:
        _cover_cache.clear()
    _cover_cache[u] = data
    return Response(data, mimetype="image/jpeg",
                    headers={"Cache-Control": "public, max-age=86400"})


@app.route("/api/weather")
def api_weather():
    lat, lon = request.args.get("lat"), request.args.get("lon")
    if lat and lon:
        try:
            key = f"{round(float(lat), 2)},{round(float(lon), 2)}"
        except ValueError:
            key = ""
        if key:
            if key != _weather_gps["key"] or time.time() - _weather_gps["ts"] > 600:
                try:
                    w = build_weather(key.split(",")[0], key.split(",")[1],
                                      request.args.get("city", ""))
                    _weather_gps.update(key=key, ts=w["ts"], data=w)
                except Exception:
                    pass
            if _weather_gps["data"]:
                return jsonify(_weather_gps["data"])
    with _lock:
        return jsonify(STATE["weather"])


@app.route("/api/tablet", methods=["POST"])
def api_tablet():
    d = request.get_json(force=True, silent=True) or {}
    d["ts"] = time.time()
    with _lock:
        STATE["tablet"] = d
    return jsonify(ok=True)


def main():
    threading.Thread(target=music_worker, daemon=True).start()
    threading.Thread(target=metrics_worker, daemon=True).start()
    threading.Thread(target=nas_worker, daemon=True).start()
    threading.Thread(target=weather_worker, daemon=True).start()
    threading.Thread(target=tablet_worker, daemon=True).start()
    print(f"Dashboard: http://0.0.0.0:{PORT}/")
    app.run(host="0.0.0.0", port=PORT, threaded=True)


if __name__ == "__main__":
    main()
