package com.xp.nicoics;

import com.xp.nicoics.bc.tls.CertificateRequest;
import com.xp.nicoics.bc.tls.DefaultTlsClient;
import com.xp.nicoics.bc.tls.ProtocolVersion;
import com.xp.nicoics.bc.tls.ServerName;
import com.xp.nicoics.bc.tls.TlsAuthentication;
import com.xp.nicoics.bc.tls.TlsClientProtocol;
import com.xp.nicoics.bc.tls.TlsCredentials;
import com.xp.nicoics.bc.tls.TlsServerCertificate;
import com.xp.nicoics.bc.tls.TlsSession;
import com.xp.nicoics.bc.tls.crypto.impl.bc.BcTlsCrypto;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Vector;
import java.util.zip.GZIPInputStream;

/**
 * Minimal HTTPS client for the nicovideo guest/login APIs on Android 4.0.4.
 * The platform TLS stack tops out at TLS 1.0 and nicovideo rejects that, so
 * this runs a pure-Java BouncyCastle TLS stack over a plain socket:
 * TLS 1.2 (and 1.3 where the server allows) with SNI, ECDHE + AES-GCM /
 * ChaCha20 suites, full certificate verification (platform CA store first,
 * bundled modern roots as fallback), a cookie jar, POST and redirects.
 */
public class GuestHttps {

    public static class Response {
        public int status;
        public byte[] body = new byte[0];
        public Map<String, List<String>> headers = new LinkedHashMap<String, List<String>>();
        public String text() throws IOException {
            return new String(body, "UTF-8");
        }
        public String header(String name) {
            List<String> v = headers.get(name.toLowerCase(Locale.US));
            return (v == null || v.isEmpty()) ? null : v.get(0);
        }
    }

    /** Which TLS profile the last successful request used (for the UI). */
    public static String lastAttemptInfo = "";

    /** Certificate verification hook, implemented by AndroidTrust. */
    public interface TrustCheck {
        void check(X509Certificate[] chain, String host) throws Exception;
    }

    public static TrustCheck trustCheck;

    // One SecureRandom for every connection: constructing one per connection
    // re-seeds from the OS each time, which is slow on old devices.
    private static final SecureRandom SHARED_RANDOM = new SecureRandom();

    // TLS session cache for resumption. A full handshake on a 2.x-era CPU
    // costs seconds (ECDHE + certificate verification in pure Java), and
    // playback opens 100+ connections to the same two CDN hosts. A resumed
    // handshake skips the key exchange and the certificate entirely.
    private static final Map<String, TlsSession> SESSION_CACHE = new HashMap<String, TlsSession>();

    private static String sessionKey(String host, boolean tls12Only) {
        return host + (tls12Only ? "|12" : "|13");
    }

    private static synchronized TlsSession cachedSession(String key) {
        return SESSION_CACHE.get(key);
    }

    private static synchronized void cacheSession(String key, TlsSession session) {
        if (session != null && session.isResumable()) SESSION_CACHE.put(key, session);
    }

    private static synchronized void dropSession(String key) {
        SESSION_CACHE.remove(key);
    }

    /** Hostname matching for certificate names: exact, or a single-label
     *  wildcard (*.example.jp matches a.example.jp but not a.b.example.jp
     *  and not example.jp). Pure function, unit-tested in PipeTest. */
    public static boolean hostnameMatches(String pattern, String host) {
        if (pattern == null || host == null) return false;
        String p = pattern.toLowerCase(Locale.US);
        String h = host.toLowerCase(Locale.US);
        if (p.equals(h)) return true;
        if (p.startsWith("*.")) {
            String suffix = p.substring(1); // ".example.jp"
            if (!h.endsWith(suffix)) return false;
            String prefix = h.substring(0, h.length() - suffix.length());
            return prefix.length() > 0 && prefix.indexOf('.') < 0;
        }
        return false;
    }

    // ---- cookie jar (single store, sent to *.nicovideo.jp hosts) ----
    private static final Map<String, String> COOKIES = new LinkedHashMap<String, String>();

    public static synchronized boolean hasCookie(String name) {
        return COOKIES.containsKey(name);
    }

    public static synchronized void setCookie(String name, String value) {
        if (value == null || value.length() == 0) COOKIES.remove(name);
        else COOKIES.put(name, value);
    }

    public static synchronized void removeCookie(String name) {
        COOKIES.remove(name);
    }

    public static synchronized void clearCookies() {
        COOKIES.clear();
    }

    public static synchronized String exportCookies() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : COOKIES.entrySet()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(e.getKey()).append('\t').append(e.getValue());
        }
        return sb.toString();
    }

    public static synchronized void importCookies(String data) {
        COOKIES.clear();
        if (data == null) return;
        for (String line : data.split("\n")) {
            int t = line.indexOf('\t');
            if (t > 0) COOKIES.put(line.substring(0, t), line.substring(t + 1));
        }
    }

    private static synchronized void storeCookies(Response r) {
        List<String> setCookies = r.headers.get("set-cookie");
        if (setCookies == null) return;
        for (String sc : setCookies) {
            String first = sc.split(";", 2)[0];
            int eq = first.indexOf('=');
            if (eq > 0) {
                String name = first.substring(0, eq).trim();
                String value = first.substring(eq + 1).trim();
                if (value.length() == 0 || "deleted".equals(value)) COOKIES.remove(name);
                else COOKIES.put(name, value);
            }
        }
    }

    private static synchronized String cookieHeader() {
        if (COOKIES.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : COOKIES.entrySet()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    // ---- public API ----

    public static Response get(String url, Map<String, String> headers) throws IOException {
        return request("GET", url, headers, null);
    }

    /** Legacy overload used by Net for the guest APIs (custom User-Agent). */
    public static Response get(String url, String userAgent) throws IOException {
        Map<String, String> h = new HashMap<String, String>();
        h.put("User-Agent", userAgent);
        return request("GET", url, h, null);
    }

    public static Response post(String url, Map<String, String> headers, byte[] body) throws IOException {
        return request("POST", url, headers, body);
    }

    public static byte[] getBytes(String url) throws IOException {
        Response r = request("GET", url, null, null);
        if (r.status < 200 || r.status >= 300) throw new IOException("HTTP " + r.status + " for " + url);
        return r.body;
    }

    /** A response body that ended before its framing said it should.
     *  Carries the entity bytes received so far so the caller can continue
     *  with a Range request instead of starting over. */
    static class PartialBodyException extends IOException {
        final byte[] partial;
        final int status;
        PartialBodyException(byte[] partial, int status) {
            super("body truncated at " + partial.length + " bytes (HTTP " + status + ")");
            this.partial = partial;
            this.status = status;
        }
    }

    /**
     * GET a (typically large) body with download resumption. On a slow
     * device the TLS read of a multi-MB segment takes long enough that the
     * connection regularly dies mid-body (EOF from the record layer); a
     * plain retry then restarts from zero and dies again at the same
     * place, so playback never starts. Here the bytes already received
     * are kept and the next attempt asks for the remainder with Range.
     * If the server ignores Range (answers 200), that body is complete
     * by itself and is used as-is.
     */
    public static byte[] getBytesResumable(String url) throws IOException {
        ByteArrayOutputStream acc = new ByteArrayOutputStream();
        IOException last = null;
        for (int tries = 0; tries < 12; tries++) {
            Map<String, String> h = new HashMap<String, String>();
            h.put("Accept-Encoding", "identity");
            if (acc.size() > 0) h.put("Range", "bytes=" + acc.size() + "-");
            Response r;
            try {
                r = request("GET", url, h, null);
            } catch (PartialBodyException p) {
                if (p.status == 206) {
                    acc.write(p.partial, 0, p.partial.length);
                } else {
                    // A 200 partial is counted from byte zero.
                    acc.reset();
                    acc.write(p.partial, 0, p.partial.length);
                }
                last = p;
                continue;
            } catch (IOException e) {
                last = e;
                continue;
            }
            if (r.status == 200) return r.body;
            if (r.status == 206) {
                acc.write(r.body, 0, r.body.length);
                return acc.toByteArray();
            }
            throw new IOException("HTTP " + r.status + " for " + url);
        }
        throw last != null ? last : new IOException("download failed: " + url);
    }

    public static String getString(String url) throws IOException {
        return new String(getBytes(url), "UTF-8");
    }

    public static Response request(String method, String url, Map<String, String> headers, byte[] body) throws IOException {
        try {
            Response r = attempt(method, url, headers, body, false);
            lastAttemptInfo = "[TLS1.3/1.2]";
            return r;
        } catch (PartialBodyException p) {
            // The handshake worked; only the body stopped. A TLS 1.2 retry
            // would throw away the caller's chance to resume the download.
            throw p;
        } catch (IOException first) {
            // Retry once with a TLS 1.2-only ClientHello on a fresh socket.
            try {
                Response r = attempt(method, url, headers, body, true);
                lastAttemptInfo = "[TLS1.2のみ(再試行)]";
                return r;
            } catch (IOException second) {
                // toString(), not getMessage(): several failure types in this
                // stack (EOF, TLS alerts) carry a null message, and a bare
                // "null" error gives the user nothing to report.
                first.printStackTrace();
                second.printStackTrace();
                throw new IOException(first.toString() + " [: " + second.toString() + "]");
            }
        }
    }

    // ---- one full HTTP exchange (with redirects), one TLS profile ----

    private static Response attempt(String method, String url, Map<String, String> headers, byte[] body,
                                    boolean tls12Only) throws IOException {
        String curMethod = method;
        byte[] curBody = body;
        String curUrl = url;
        for (int hop = 0; hop < 6; hop++) {
            Response r = exchange(curMethod, curUrl, headers, curBody, tls12Only);
            storeCookies(r);
            int s = r.status;
            if (s == 301 || s == 302 || s == 303 || s == 307 || s == 308) {
                String loc = r.header("location");
                if (loc == null) return r;
                try {
                    curUrl = new URI(curUrl).resolve(loc).toString();
                } catch (Exception e) {
                    throw new IOException("bad redirect: " + e.getMessage());
                }
                if (s == 303 || ((s == 301 || s == 302) && "POST".equals(curMethod))) {
                    curMethod = "GET";
                    curBody = null;
                }
                continue;
            }
            return r;
        }
        throw new IOException("too many redirects");
    }

    private static Response exchange(String method, String url, Map<String, String> headers, byte[] body,
                                     boolean tls12Only) throws IOException {
        URI uri = URI.create(url);
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IOException("not https: " + url);
        }
        String host = uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : 443;
        String path = uri.getRawPath() == null || uri.getRawPath().length() == 0 ? "/" : uri.getRawPath();
        if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();

        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), 15000);
        socket.setSoTimeout(60000);
        try {
            TlsClientProtocol protocol = new TlsClientProtocol(socket.getInputStream(), socket.getOutputStream());
            String skey = sessionKey(host, tls12Only);
            try {
                protocol.connect(new NicoTlsClient(host, tls12Only, skey, cachedSession(skey)));
            } catch (IOException e) {
                // A cached session the server rejects must not poison retries.
                dropSession(skey);
                throw e;
            }
            InputStream in = protocol.getInputStream();
            OutputStream out = protocol.getOutputStream();

            StringBuilder sb = new StringBuilder();
            sb.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
            sb.append("Host: ").append(host).append("\r\n");
            if (headers == null || !headers.containsKey("User-Agent")) {
                sb.append("User-Agent: ").append(Net.UA_BROWSER).append("\r\n");
            }
            sb.append("Accept: */*\r\n");
            sb.append("Accept-Encoding: gzip\r\n");
            if (host.endsWith("nicovideo.jp")) {
                String ck = cookieHeader();
                if (ck != null) sb.append("Cookie: ").append(ck).append("\r\n");
            }
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
                }
            }
            if (body != null) {
                sb.append("Content-Length: ").append(body.length).append("\r\n");
            }
            sb.append("Connection: close\r\n\r\n");
            out.write(sb.toString().getBytes("ISO-8859-1"));
            if (body != null) out.write(body);
            out.flush();

            Response r = readResponse(in);
            return r;
        } finally {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    /** Test hook (PipeTest): run one GET over an already-connected pipe. */
    public static Response exchange(InputStream rawIn, OutputStream rawOut, String host, String path,
                             String ua) throws IOException {
        return exchange(rawIn, rawOut, host, path, ua, false);
    }

    public static Response exchange(InputStream rawIn, OutputStream rawOut, String host, String path,
                             String ua, boolean tls12Only) throws IOException {
        TlsClientProtocol protocol = new TlsClientProtocol(rawIn, rawOut);
        protocol.connect(new NicoTlsClient(host, tls12Only, null, null));
        OutputStream out = protocol.getOutputStream();
        String req = "GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\nUser-Agent: " + ua
                + "\r\nAccept: */*\r\nConnection: close\r\n\r\n";
        out.write(req.getBytes("ISO-8859-1"));
        out.flush();
        return readResponse(protocol.getInputStream());
    }

    private static Response readResponse(InputStream in) throws IOException {
        // Status line
        String statusLine = readLine(in);
        if (statusLine == null) throw new IOException("empty response");
        String[] parts = statusLine.split(" ", 3);
        if (parts.length < 2) throw new IOException("bad status line: " + statusLine);
        Response r = new Response();
        r.status = Integer.parseInt(parts[1]);

        String line;
        while ((line = readLine(in)) != null && line.length() > 0) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                String name = line.substring(0, colon).trim().toLowerCase(Locale.US);
                String value = line.substring(colon + 1).trim();
                List<String> list = r.headers.get(name);
                if (list == null) { list = new ArrayList<String>(); r.headers.put(name, list); }
                list.add(value);
            }
        }

        // Read the framed body first (dechunk), then decode content-encoding.
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        String te = r.header("transfer-encoding");
        String cl = r.header("content-length");
        try {
            if (te != null && te.contains("chunked")) {
                while (true) {
                    String sizeLine = readLine(in);
                    if (sizeLine == null) break;
                    int semi = sizeLine.indexOf(';');
                    if (semi >= 0) sizeLine = sizeLine.substring(0, semi);
                    int size;
                    try { size = Integer.parseInt(sizeLine.trim(), 16); }
                    catch (NumberFormatException e) { break; }
                    if (size == 0) {
                        String t;
                        while ((t = readLine(in)) != null && t.length() > 0) { /* trailer */ }
                        break;
                    }
                    copyExactly(in, buf, size);
                    readLine(in); // trailing CRLF
                }
            } else if (cl != null) {
                copyExactly(in, buf, Integer.parseInt(cl.trim()));
            } else {
                byte[] tmp = new byte[8192];
                int n;
                while ((n = in.read(tmp)) != -1) buf.write(tmp, 0, n);
            }
        } catch (IOException e) {
            // Keep whatever arrived so a Range request can continue it.
            // (Not for gzip bodies: the partial bytes are the compressed
            // stream, whose continuation the caller cannot splice.)
            String enc = r.header("content-encoding");
            if (buf.size() > 0 && (enc == null || !enc.contains("gzip"))) {
                throw new PartialBodyException(buf.toByteArray(), r.status);
            }
            throw e;
        }
        byte[] raw = buf.toByteArray();
        String encoding = r.header("content-encoding");
        if (encoding != null && encoding.contains("gzip") && raw.length > 0) {
            ByteArrayOutputStream plain = new ByteArrayOutputStream();
            GZIPInputStream gz = new GZIPInputStream(new java.io.ByteArrayInputStream(raw));
            byte[] tmp = new byte[8192];
            int n;
            while ((n = gz.read(tmp)) != -1) plain.write(tmp, 0, n);
            raw = plain.toByteArray();
        }
        r.body = raw;
        return r;
    }

    private static void copyExactly(InputStream in, OutputStream out, int count) throws IOException {
        byte[] tmp = new byte[8192];
        int remaining = count;
        while (remaining > 0) {
            int n = in.read(tmp, 0, Math.min(tmp.length, remaining));
            if (n == -1) throw new IOException("unexpected EOF");
            out.write(tmp, 0, n);
            remaining -= n;
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int c;
        boolean any = false;
        while ((c = in.read()) != -1) {
            any = true;
            if (c == '\n') break;
            if (c != '\r') buf.write(c);
        }
        if (!any && buf.size() == 0) return null;
        return new String(buf.toByteArray(), "ISO-8859-1");
    }

    // ---- TLS client ----

    private static class NicoTlsClient extends DefaultTlsClient {
        private final String host;
        private final boolean tls12Only;
        private final String sessionKey;
        private final TlsSession resumeSession;

        NicoTlsClient(String host, boolean tls12Only, String sessionKey, TlsSession resumeSession) {
            super(new BcTlsCrypto(SHARED_RANDOM));
            this.host = host;
            this.tls12Only = tls12Only;
            this.sessionKey = sessionKey;
            this.resumeSession = resumeSession;
            if (tls12Only) {
                this.protocolVersions = new ProtocolVersion[]{ProtocolVersion.TLSv12};
            }
        }

        @Override
        public TlsSession getSessionToResume() {
            return resumeSession;
        }

        @Override
        public void notifySessionToResume(TlsSession session) {
            // The protocol hands us the established session; cache it so the
            // next connection to this host can resume instead of redoing the
            // full handshake. For TLS 1.3 the same session object is updated
            // in place when the session ticket arrives during the first read.
            if (sessionKey != null) cacheSession(sessionKey, session);
        }

        @Override
        @SuppressWarnings({"rawtypes", "unchecked"})
        public Vector getSNIServerNames() {
            Vector names = new Vector();
            try {
                names.addElement(new ServerName((short) 0, host.getBytes("ASCII")));
            } catch (IOException ignored) {}
            return names;
        }

        @Override
        public int[] getSupportedCipherSuites() {
            // ECDHE + AES-GCM first, ChaCha20 next, CBC-SHA256 as fallback.
            return new int[]{
                    0xC02B, 0xC02F, // ECDHE-ECDSA/RSA-AES128-GCM
                    0xC02C, 0xC030, // ECDHE-ECDSA/RSA-AES256-GCM
                    0xCCA9, 0xCCA8, // ECDHE-ECDSA/RSA-CHACHA20-POLY1305
                    0xC009, 0xC00A, // ECDHE-ECDSA/RSA-AES128/256-CBC-SHA (TLS1.2- servers sometimes)
                    0xC013, 0xC014, // ECDHE-RSA-AES128/256-CBC-SHA
                    0x009C, 0x009D, // RSA-AES128/256-GCM
                    0x002F, 0x0035, // RSA-AES128/256-CBC-SHA
            };
        }

        @Override
        public TlsAuthentication getAuthentication() throws IOException {
            return new TlsAuthentication() {
                @Override
                public void notifyServerCertificate(TlsServerCertificate serverCertificate) throws IOException {
                    if (trustCheck == null) throw new IOException("trust not initialized");
                    try {
                        com.xp.nicoics.bc.tls.crypto.TlsCertificate[] bcChain =
                                serverCertificate.getCertificate().getCertificateList();
                        CertificateFactory cf = CertificateFactory.getInstance("X.509");
                        X509Certificate[] chain = new X509Certificate[bcChain.length];
                        for (int i = 0; i < bcChain.length; i++) {
                            chain[i] = (X509Certificate) cf.generateCertificate(
                                    new ByteArrayInputStream(bcChain[i].getEncoded()));
                        }
                        trustCheck.check(chain, host);
                    } catch (IOException e) {
                        throw e;
                    } catch (Exception e) {
                        // No (String, Throwable) constructor: it only exists on
                        // API 9+ and its absence kills the process with a
                        // NoSuchMethodError on Android 2.1/2.2.
                        throw new IOException("certificate verification failed: " + e);
                    }
                }

                @Override
                public TlsCredentials getClientCredentials(CertificateRequest certificateRequest) {
                    return null;
                }
            };
        }
    }
}
