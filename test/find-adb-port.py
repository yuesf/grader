#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""找手机上的 adb 无线调试端口。

mDNS 偶尔扫不到（Windows 防火墙拦组播），就全端口扫一遍，
用 adb 协议握手探测：连上后发 CNXN，对方回 CNXN/AUTH 就是 adbd。

用法：python3 test/find-adb-port.py [host]
输出：找到就打印端口号，找不到打印 0。
"""

import concurrent.futures
import socket
import sys

HOST = sys.argv[1] if len(sys.argv) > 1 else "192.168.137.153"


def probe(port):
    s = socket.socket()
    s.settimeout(0.5)
    try:
        s.connect((HOST, port))
        s.sendall(b"CNXN\x00\x00\x00\x01\x00\x04\x00host::\x00")
        s.settimeout(1.0)
        try:
            d = s.recv(32)
            if d[:4] in (b"CNXN", b"AUTH"):
                return port
        except Exception:
            pass
        return None
    except Exception:
        return None
    finally:
        try:
            s.close()
        except Exception:
            pass


def main():
    with concurrent.futures.ThreadPoolExecutor(max_workers=600) as ex:
        for r in ex.map(probe, range(1, 65536)):
            if r:
                print(r)
                return 0
    print(0)
    return 1


if __name__ == "__main__":
    sys.exit(main())
