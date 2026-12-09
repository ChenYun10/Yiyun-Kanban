#!/usr/bin/env python3
# 平板本地 DNS 转发：UDP/TCP 127.0.0.1:5353 -> 阿里 DoH（固定 IP，无需系统 DNS）
import socket
import ssl
import threading
import time
from concurrent.futures import ThreadPoolExecutor

DOH_IP = "223.5.5.5"
SNI = "dns.alidns.com"
PATH = "/dns-query"

ctx = ssl.create_default_context()
ctx.check_hostname = False
ctx.verify_mode = ssl.CERT_NONE

cache = {}
lock = threading.Lock()
pool = ThreadPoolExecutor(16)


def doh(data):
    s = socket.create_connection((DOH_IP, 443), timeout=8)
    ss = ctx.wrap_socket(s, server_hostname=SNI)
    try:
        head = ("POST %s HTTP/1.1\r\nHost: %s\r\n"
                "Content-Type: application/dns-message\r\n"
                "Accept: application/dns-message\r\n"
                "Content-Length: %d\r\nConnection: close\r\n\r\n"
                % (PATH, SNI, len(data))).encode()
        ss.sendall(head + data)
        buf = b""
        while True:
            b = ss.recv(8192)
            if not b:
                break
            buf += b
    finally:
        ss.close()
    h, _, body = buf.partition(b"\r\n\r\n")
    try:
        status = int(h.split(b" ")[1])
    except Exception:
        return None
    if status != 200:
        return None
    if b"chunked" in h.lower():
        out = b""
        rest = body
        while True:
            line, _, rest = rest.partition(b"\r\n")
            try:
                n = int(line.split(b";")[0].strip() or b"0", 16)
            except Exception:
                return None
            if n == 0:
                break
            out += rest[:n]
            rest = rest[n + 2:]
        return out
    return body


def resolve(data):
    key = data[12:]
    now = time.time()
    with lock:
        item = cache.get(key)
        if item and item[1] > now:
            return data[:2] + item[0][2:]
    resp = doh(data)
    if resp and len(resp) >= 12:
        with lock:
            if len(cache) > 2000:
                cache.clear()
            cache[key] = (resp, now + 60)
    return resp


def udp_one(sock, data, addr):
    try:
        r = resolve(data)
        if r:
            sock.sendto(r, addr)
    except Exception:
        pass


def udp_loop(sock):
    while True:
        try:
            data, addr = sock.recvfrom(4096)
        except Exception:
            continue
        pool.submit(udp_one, sock, data, addr)


def tcp_conn(c):
    try:
        ln = c.recv(2)
        if len(ln) < 2:
            return
        n = int.from_bytes(ln, "big")
        data = b""
        while len(data) < n:
            b = c.recv(n - len(data))
            if not b:
                return
            data += b
        r = resolve(data)
        if r:
            c.sendall(len(r).to_bytes(2, "big") + r)
    except Exception:
        pass
    finally:
        c.close()


def tcp_loop(srv):
    while True:
        try:
            c, _ = srv.accept()
            threading.Thread(target=tcp_conn, args=(c,), daemon=True).start()
        except Exception:
            pass


if __name__ == "__main__":
    u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    u.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    u.bind(("127.0.0.1", 5353))
    t = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    t.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    t.bind(("127.0.0.1", 5353))
    t.listen(64)
    threading.Thread(target=tcp_loop, args=(t,), daemon=True).start()
    udp_loop(u)
