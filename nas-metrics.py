#!/usr/bin/env python3
# NAS 负载采集：内网只读 HTTP 接口，供桌面看板轮询
import glob
import json
import os
import shutil
import socket
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

CPU_MODEL = ""
try:
    with open("/proc/cpuinfo") as f:
        for line in f:
            if line.startswith("model name"):
                CPU_MODEL = line.split(":", 1)[1].strip()
                break
except Exception:
    pass


def _read_stat():
    with open("/proc/stat") as f:
        p = f.readline().split()
    v = [int(x) for x in p[1:8]]
    return sum(v), v[3] + v[4]


_CPU_LOCK = threading.Lock()
_CPU_VALUE = 0.0        # 平滑后的展示值
_cpu_primed = False


def _cpu_sampler():
    """每 1 秒按 /proc/stat 增量算一次真实占用，再指数平滑。

    原来的 0.2s 瞬时采样在低负载机器上抖动极大（1% 与 30% 交替）。
    1s 窗口与看板轮询一致，值本身准确；再用 0.6/0.4 的指数平滑压掉
    单核瞬时抢占造成的跳动，响应仍在 2~3 秒以内。
    """
    global _CPU_VALUE, _cpu_primed
    last = _read_stat()
    while True:
        time.sleep(1)
        cur = _read_stat()
        dt, di = cur[0] - last[0], cur[1] - last[1]
        last = cur
        if dt <= 0:
            continue
        raw = max(0.0, 1 - di / dt) * 100
        with _CPU_LOCK:
            _CPU_VALUE = round(raw, 1) if not _cpu_primed else round(_CPU_VALUE * 0.6 + raw * 0.4, 1)
            _cpu_primed = True


def cpu_percent():
    with _CPU_LOCK:
        return _CPU_VALUE


threading.Thread(target=_cpu_sampler, daemon=True).start()


def meminfo():
    d = {}
    try:
        with open("/proc/meminfo") as f:
            for line in f:
                k, v = line.split(":", 1)
                d[k] = int(v.split()[0])
    except Exception:
        pass
    total = d.get("MemTotal", 0)
    avail = d.get("MemAvailable", 0)
    used = max(0, total - avail)
    gb = lambda kb: round(kb / 1048576, 1)
    return (round(used / total * 100, 1) if total else 0.0), gb(used), gb(total)


def disk():
    try:
        u = shutil.disk_usage("/vol1")
        return (round(u.used / u.total * 100, 1),
                round(u.used / 1073741824, 1), round(u.total / 1073741824, 1))
    except Exception:
        return 0.0, 0.0, 0.0


def uptime_str():
    try:
        with open("/proc/uptime") as f:
            s = int(float(f.read().split()[0]))
        d, r = divmod(s, 86400)
        h = r // 3600
        return "%d天%d小时" % (d, h) if d else "%d小时" % h
    except Exception:
        return ""


def temp():
    vals = []
    for p in glob.glob("/sys/class/thermal/thermal_zone*/temp"):
        try:
            vals.append(int(open(p).read().strip()) / 1000.0)
        except Exception:
            pass
    return round(max(vals), 1) if vals else None


def snapshot():
    mem, mu, mt = meminfo()
    dk, du, dt = disk()
    try:
        l1, l5, l15 = os.getloadavg()
    except Exception:
        l1 = l5 = l15 = 0.0
    return {
        "online": True,
        "name": socket.gethostname(),
        "cpuModel": CPU_MODEL,
        "cores": os.cpu_count(),
        "cpu": cpu_percent(),
        "mem": mem, "memUsed": mu, "memTotal": mt,
        "disk": dk, "diskUsed": du, "diskTotal": dt,
        "load1": round(l1, 2), "load5": round(l5, 2), "load15": round(l15, 2),
        "uptime": uptime_str(),
        "temp": temp(),
        "ts": time.time(),
    }


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path.split("?")[0] not in ("/", "/metrics"):
            self.send_error(404)
            return
        body = json.dumps(snapshot(), ensure_ascii=False).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


if __name__ == "__main__":
    ThreadingHTTPServer(("0.0.0.0", 8898), Handler).serve_forever()
