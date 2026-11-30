#!/usr/bin/env python3
"""NicoICS bridge: fetches niconico over modern TLS (1.2/1.3) on the PC and
serves plain HTTP to the Android 4.0.4 client on the LAN.
Stdlib only. LAN use only - do not expose to the internet.

Endpoints:
  GET /api/ping
  GET /api/search?q=<word>&sort=-startTime|-viewCounter|...
  GET /api/ranking                (last 7 days, sorted by viewCounter)
  GET /api/thumb/<contentId>      (getthumbinfo XML -> JSON)
  GET /img?u=<encoded https url>  (thumbnail proxy, *.nimg.jp only)
  GET /watch/<contentId>          (watch page proxied over http; playback is
                                   best-effort - login-gated streams will not play)
  GET /https/<host>/<path...>     (generic https->http proxy used by /watch)
"""
import datetime, json, os, re, sys, urllib.parse, urllib.request
import xml.etree.ElementTree as ET
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = int(os.environ.get("NICOICS_PORT", "8930"))
UA = "NicoICS-Bridge/0.1"
SNAPSHOT = "https://snapshot.search.nicovideo.jp/api/v2/snapshot/video/contents/search"
FIELDS = "contentId,title,viewCounter,startTime,thumbnailUrl,lengthSeconds"

def fetch(url, ua=UA):
    req = urllib.request.Request(url, headers={"User-Agent": ua,
        "Accept": "text/html,application/xhtml+xml,application/json,*/*",
        "Accept-Language": "ja"})
    with urllib.request.urlopen(req, timeout=30) as r:
        return r.read(), r.headers.get_content_type()

def snapshot(params):
    params.setdefault("fields", FIELDS)
    params.setdefault("_offset", "0")
    params.setdefault("_limit", "30")
    params.setdefault("_context", "nicoics")
    body, _ = fetch(SNAPSHOT + "?" + urllib.parse.urlencode(params))
    return body

class H(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        sys.stderr.write("%s %s\n" % (self.address_string(), fmt % args))

    def send_bytes(self, data, ctype, code=200):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def send_json(self, obj, code=200):
        self.send_bytes(json.dumps(obj, ensure_ascii=False).encode("utf-8"),
                        "application/json; charset=utf-8", code)

    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        qs = urllib.parse.parse_qs(u.query)
        try:
            if u.path == "/api/ping":
                return self.send_json({"ok": True, "bridge": "nicoics-bridge/0.1"})
            if u.path == "/api/search":
                q = qs.get("q", [""])[0]
                sort = qs.get("sort", ["-startTime"])[0]
                body = snapshot({"q": q, "targets": "title", "_sort": sort})
                return self.send_bytes(body, "application/json; charset=utf-8")
            if u.path == "/api/ranking":
                jst = datetime.timezone(datetime.timedelta(hours=9))
                gte = (datetime.datetime.now(jst) - datetime.timedelta(days=7)).strftime("%Y-%m-%dT%H:%M:%S+09:00")
                body = snapshot({"q": "", "targets": "title", "_sort": "-viewCounter",
                                 "filters[startTime][gte]": gte})
                return self.send_bytes(body, "application/json; charset=utf-8")
            m = re.match(r"^/api/thumb/([A-Za-z0-9_-]+)$", u.path)
            if m:
                body, _ = fetch("https://ext.nicovideo.jp/api/getthumbinfo/" + m.group(1))
                root = ET.fromstring(body)
                if root.get("status") != "ok":
                    return self.send_json({"error": "thumb api status=" + str(root.get("status"))}, 502)
                t = root.find("thumb")
                def txt(name):
                    e = t.find(name)
                    return e.text if e is not None and e.text else ""
                def num(name):
                    try: return int(txt(name))
                    except ValueError: return 0
                tags = " / ".join(e.text or "" for e in t.findall("tags/tag"))
                return self.send_json({
                    "contentId": m.group(1), "title": txt("title"),
                    "description": txt("description"), "thumbnailUrl": txt("thumbnail_url"),
                    "viewCounter": num("view_counter"), "commentNum": num("comment_num"),
                    "mylistCounter": num("mylist_counter"), "length": txt("length"),
                    "startTime": txt("first_retrieve"), "tags": tags})
            if u.path == "/img":
                target = qs.get("u", [""])[0]
                host = urllib.parse.urlparse(target).hostname or ""
                if not (host.endswith(".nimg.jp") or host == "nimg.jp"):
                    return self.send_json({"error": "host not allowed"}, 403)
                body, ctype = fetch(target)
                return self.send_bytes(body, ctype or "image/jpeg")
            m = re.match(r"^/watch/([A-Za-z0-9_-]+)$", u.path)
            if m:
                return self.proxy("https://www.nicovideo.jp/watch/" + m.group(1))
            m = re.match(r"^/https/([^/]+)(/.*)?$", u.path)
            if m:
                url = "https://" + m.group(1) + (m.group(2) or "/")
                if u.query: url += "?" + u.query
                return self.proxy(url)
            return self.send_json({"error": "not found"}, 404)
        except Exception as e:
            return self.send_json({"error": str(e)}, 502)

    def proxy(self, url):
        body, ctype = fetch(url, ua="Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36")
        if "html" in (ctype or ""):
            html = body.decode("utf-8", errors="replace")
            html = re.sub(r"https://([A-Za-z0-9._-]+)/", r"/https/\1/", html)
            body = html.encode("utf-8")
            ctype = "text/html; charset=utf-8"
        self.send_bytes(body, ctype or "application/octet-stream")

if __name__ == "__main__":
    srv = ThreadingHTTPServer(("0.0.0.0", PORT), H)
    print("nicoics-bridge listening on :%d (LAN only)" % PORT)
    srv.serve_forever()
