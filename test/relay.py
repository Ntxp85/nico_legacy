#!/usr/bin/env python3
"""Local test relay: accepts 'HOST host:port\n' on 127.0.0.1:18080, opens a
CONNECT tunnel through the sandbox egress proxy, then pipes raw bytes.
Lets the JVM test use TLS end-to-end despite raw-socket restrictions."""
import os, socket, threading, urllib.parse

proxy = urllib.parse.urlparse(os.environ["https_proxy"])
pauth = None
if proxy.username:
    import base64
    cred = "%s:%s" % (urllib.parse.unquote(proxy.username), urllib.parse.unquote(proxy.password or ""))
    pauth = base64.b64encode(cred.encode()).decode()

def pipe(a, b):
    read = getattr(a, "recv", None) or (lambda n: a.read1(n))
    try:
        while True:
            data = read(65536)
            if not data:
                break
            b.sendall(data)
    except OSError:
        pass
    finally:
        try: b.shutdown(socket.SHUT_WR)
        except OSError: pass

def handle(client):
    try:
        f = client.makefile("rb")
        line = f.readline().decode().strip()
        assert line.startswith("HOST "), line
        target = line[5:]
        up = socket.create_connection((proxy.hostname, proxy.port), timeout=15)
        req = "CONNECT %s HTTP/1.1\r\nHost: %s\r\n" % (target, target)
        if pauth:
            req += "Proxy-Authorization: Basic %s\r\n" % pauth
        req += "\r\n"
        up.sendall(req.encode())
        uf = up.makefile("rb")
        status = uf.readline().decode(errors="replace").strip()
        print("CONNECT", target, "->", status, flush=True)
        if " 200" not in status:
            client.close(); return
        while True:
            h = uf.readline()
            if h in (b"\r\n", b"\n", b""):
                break
        # any buffered bytes beyond headers belong to the tunnel; uf may have
        # read ahead - use the socket from the buffered reader's raw stream
        t1 = threading.Thread(target=pipe, args=(client, up), daemon=True)
        t2 = threading.Thread(target=pipe, args=(uf, client), daemon=True)
        t1.start(); t2.start(); t1.join(); t2.join()
    except Exception as e:
        print("relay error:", e, flush=True)
    finally:
        try: client.close()
        except OSError: pass

srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind(("127.0.0.1", 18080))
srv.listen(5)
print("relay listening on 127.0.0.1:18080", flush=True)
while True:
    c, _ = srv.accept()
    threading.Thread(target=handle, args=(c,), daemon=True).start()
