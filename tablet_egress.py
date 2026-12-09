#!/usr/bin/env python3
# 平板侧：查询本机出口 IP 与归属地
# 本机 DNS(53) 被网络侧拦截，这里先用阿里 DoH(223.5.5.5, SNI dns.alidns.com) 解析域名，
# 再按解析到的 IP + SNI 访问 ipip，输出一行 JSON：{"ip": "...", "area": "中国 浙江 温州 移动"}
import json
import re
import socket
import ssl
import struct

DOH_IP = "223.5.5.5"
DOH_SNI = "dns.alidns.com"
TARGET_HOST = "myip.ipip.net"

_CTX = ssl.create_default_context()
_CTX.check_hostname = False
_CTX.verify_mode = ssl.CERT_NONE


def _dns_query(name):
    q = b"".join(bytes([len(p)]) + p.encode() for p in name.split(".")) + b"\x00"
    return struct.pack("!HHHHHH", 0x2A2A, 0x0100, 1, 0, 0, 0) + q + struct.pack("!HH", 1, 1)


def _parse_ipv4(resp):
    out = []
    try:
        n = struct.unpack("!H", resp[6:8])[0]
        i = 12
        while resp[i] != 0:
            i += resp[i] + 1
        i += 5
        for _ in range(n):
            if resp[i] & 0xC0 == 0xC0:
                i += 2
            else:
                while resp[i] != 0:
                    i += resp[i] + 1
                i += 1
            typ, _cls, _ttl, ln = struct.unpack("!HHIH", resp[i:i + 10])
            i += 10
            if typ == 1 and ln == 4:
                out.append(".".join(str(b) for b in resp[i:i + 4]))
            i += ln
    except Exception:
        pass
    return out


def doh_resolve(name, timeout=6):
    s = socket.create_connection((DOH_IP, 443), timeout=timeout)
    ss = _CTX.wrap_socket(s, server_hostname=DOH_SNI)
    try:
        d = _dns_query(name)
        head = ("POST /dns-query HTTP/1.1\r\nHost: %s\r\n"
                "Content-Type: application/dns-message\r\nAccept: application/dns-message\r\n"
                "Content-Length: %d\r\nConnection: close\r\n\r\n" % (DOH_SNI, len(d)))
        ss.sendall(head.encode() + d)
        buf = b""
        while True:
            b = ss.recv(8192)
            if not b:
                break
            buf += b
    finally:
        ss.close()
    _, _, body = buf.partition(b"\r\n\r\n")
    return _parse_ipv4(body)


def https_get(host, ip, timeout=8):
    s = socket.create_connection((ip, 443), timeout=timeout)
    ss = _CTX.wrap_socket(s, server_hostname=host)
    try:
        req = ("GET / HTTP/1.1\r\nHost: %s\r\nUser-Agent: Mozilla/5.0\r\n"
               "Accept: */*\r\nConnection: close\r\n\r\n" % host)
        ss.sendall(req.encode())
        buf = b""
        while True:
            b = ss.recv(8192)
            if not b:
                break
            buf += b
    finally:
        ss.close()
    head, _, body = buf.partition(b"\r\n\r\n")
    if b"chunked" in head.lower():
        out = b""
        rest = body
        while True:
            line, _, rest = rest.partition(b"\r\n")
            try:
                n = int(line.split(b";")[0].strip() or b"0", 16)
            except ValueError:
                break
            if n == 0:
                break
            out += rest[:n]
            rest = rest[n + 2:]
        body = out
    return body.decode("utf-8", "ignore")


def main():
    result = {"ip": "", "area": ""}
    try:
        txt = https_get(TARGET_HOST, doh_resolve(TARGET_HOST)[0])
        m = re.search(r"\d{1,3}(?:\.\d{1,3}){3}", txt)
        if m:
            result["ip"] = m.group(0)
        if "来自于" in txt:
            result["area"] = re.split(r"来自于", txt)[-1].strip().strip("：:")
    except Exception:
        pass
    print(json.dumps(result, ensure_ascii=False))


if __name__ == "__main__":
    main()
