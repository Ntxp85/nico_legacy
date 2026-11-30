package com.xp.nicoics.test;

import com.xp.nicoics.GuestHttps;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.zip.GZIPOutputStream;

import org.bouncycastle.crypto.params.AsymmetricKeyParameter;
import org.bouncycastle.crypto.util.PrivateKeyFactory;
import org.bouncycastle.tls.Certificate;
import org.bouncycastle.tls.DefaultTlsServer;
import org.bouncycastle.tls.HashAlgorithm;
import org.bouncycastle.tls.SignatureAlgorithm;
import org.bouncycastle.tls.SignatureAndHashAlgorithm;
import org.bouncycastle.tls.TlsCredentialedSigner;
import org.bouncycastle.tls.TlsServer;
import org.bouncycastle.tls.TlsServerProtocol;
import org.bouncycastle.tls.crypto.TlsCertificate;
import org.bouncycastle.tls.crypto.TlsCryptoParameters;
import org.bouncycastle.tls.crypto.impl.bc.BcDefaultTlsCredentialedSigner;
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCertificate;
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto;

/** Offline protocol test: GuestHttps's real client code handshakes with a
 *  BouncyCastle TLS server over in-memory pipes (this sandbox blocks JVM
 *  sockets), then exchanges HTTP - once plain Content-Length, once
 *  chunked+gzip - through the encrypted record layer. */
public class PipeTest {
    static BcTlsCrypto crypto = new BcTlsCrypto(new SecureRandom());
    static Certificate serverCertChain;
    static AsymmetricKeyParameter serverKey;

    public static void main(String[] args) throws Exception {
        testHostnameMatches();
        makeServerCert();
        GuestHttps.trustCheck = new GuestHttps.TrustCheck() {
            public void check(X509Certificate[] chain, String host) {
                System.out.println(
                    "[client] trust callback: host=" + host +
                    " chain=" + chain.length +
                    " leaf=" + chain[0].getSubjectX500Principal().getName());
                if (chain.length < 1) throw new RuntimeException("empty chain");
            }
        };
        runRound("plain", false);
        runRound("chunked+gzip", true);
        runRoundTls12Only();
        System.out.println("PIPE TEST ALL OK");
    }

    static void testHostnameMatches() {
        Object[][] cases = {
            {"snapshot.search.nicovideo.jp", "snapshot.search.nicovideo.jp", Boolean.TRUE},
            {"*.search.nicovideo.jp", "snapshot.search.nicovideo.jp", Boolean.TRUE},
            {"*.nicovideo.jp", "snapshot.search.nicovideo.jp", Boolean.FALSE},
            {"*.search.nicovideo.jp", "search.nicovideo.jp", Boolean.FALSE},
            {"search.nicovideo.jp", "snapshot.search.nicovideo.jp", Boolean.FALSE},
            {"*.search.nicovideo.jp", "a.b.search.nicovideo.jp", Boolean.FALSE},
            {"*.SEARCH.nicovideo.jp", "Snapshot.Search.Nicovideo.JP", Boolean.TRUE},
            {"ext.nicovideo.jp", "ext.nicovideo.jp", Boolean.TRUE},
        };
        for (Object[] c : cases) {
            boolean got = GuestHttps.hostnameMatches((String) c[0], (String) c[1]);
            if (got != (Boolean) c[2]) throw new RuntimeException(
                    "hostnameMatches(" + c[0] + ", " + c[1] + ") = " +
                    got + ", expected " + c[2]);
        }
        System.out.println("[test] hostnameMatches: 8 cases OK");
    }

    static void runRound(final String label, final boolean chunkedGzip) throws Exception {
        final PipedInputStream clientIn = new PipedInputStream(65536);
        final PipedOutputStream serverOut = new PipedOutputStream(clientIn);
        final PipedInputStream serverIn = new PipedInputStream(65536);
        final PipedOutputStream clientOut = new PipedOutputStream(serverIn);
        final Throwable[] serverError = new Throwable[1];
        Thread server = new Thread(new Runnable() {
            public void run() {
                try {
                    TlsServerProtocol sp = new TlsServerProtocol(serverIn, serverOut);
                    sp.accept((TlsServer) new TestServer());
                    // read request headers
                    InputStream in = sp.getInputStream();
                    StringBuilder req = new StringBuilder();
                    int matched = 0;
                    while (matched < 4) {
                        int c = in.read();
                        if (c < 0) break;
                        req.append((char) c);
                        if (c == "\r\n\r\n".charAt(matched)) matched++; else matched = (c == '\r') ? 1 : 0;
                    }
                    System.out.println("[server] request: " + req.toString().split("\r\n")[0]);
                    byte[] payload = "{\"meta\":{\"status\":200},\"data\":[{\"contentId\":\"sm9\",\"title\":\"pipe-test\"}]}".getBytes("UTF-8");
                    OutputStream out = sp.getOutputStream();
                    if (chunkedGzip) {
                        ByteArrayOutputStream gzBuf = new ByteArrayOutputStream();
                        GZIPOutputStream gz = new GZIPOutputStream(gzBuf);
                        gz.write(payload); gz.close();
                        byte[] gzipped = gzBuf.toByteArray();
                        String head = 
                            "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Encoding: gzip\r\n" +
                            "Transfer-Encoding: chunked\r\n" +
                            "Connection: close\r\n\r\n";
                        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
                        out.write((Integer.toHexString(gzipped.length) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                        out.write(gzipped);
                        out.write("\r\n0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    } else {
                        String head = 
                            "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: " + payload.length + "\r\n" +
                            "Connection: close\r\n\r\n";
                        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
                        out.write(payload);
                    }
                    out.flush();
                    sp.close();
                } catch (Throwable t) {
                    serverError[0] = t;
                }
            }
        });
        server.setDaemon(true);
        server.start();
        GuestHttps.Response r = GuestHttps.exchange(clientIn, clientOut, "pipe.test", "/api/test?q=1", "PipeTest/1.0");
        server.join(15000);
        if (serverError[0] != null) throw new Exception("server failed", serverError[0]);
        String body = new String(r.body, StandardCharsets.UTF_8);
        System.out.println(
            "[client] " + label + " -> status=" + r.status +
            " body=" + body);
        if (r.status != 200 || !body.contains("pipe-test")) throw new Exception("bad response in round " + label);
        System.out.println("[client] round '" + label + "' OK");
    }

    static void runRoundTls12Only() throws Exception {
        final PipedInputStream clientIn = new PipedInputStream(65536);
        final PipedOutputStream serverOut = new PipedOutputStream(clientIn);
        final PipedInputStream serverIn = new PipedInputStream(65536);
        final PipedOutputStream clientOut = new PipedOutputStream(serverIn);
        final Throwable[] serverError = new Throwable[1];
        Thread server = new Thread(new Runnable() {
            public void run() {
                try {
                    TlsServerProtocol sp = new TlsServerProtocol(serverIn, serverOut);
                    sp.accept((TlsServer) new TestServer());
                    InputStream in = sp.getInputStream();
                    int matched = 0;
                    while (matched < 4) {
                        int c = in.read();
                        if (c < 0) break;
                        if (c == "\r\n\r\n".charAt(matched)) matched++; else matched = (c == '\r') ? 1 : 0;
                    }
                    byte[] payload = "{\"ok\":true,\"mode\":\"tls12only\"}".getBytes(StandardCharsets.UTF_8);
                    OutputStream out = sp.getOutputStream();
                    out.write((
                        "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/json\r\n" +
                        "Content-Length: " + payload.length + "\r\n" +
                        "Connection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    out.write(payload);
                    out.flush();
                    sp.close();
                } catch (Throwable t) { serverError[0] = t; }
            }
        });
        server.setDaemon(true);
        server.start();
        GuestHttps.Response r = GuestHttps.exchange(clientIn, clientOut, "pipe.test", "/api/t12", "PipeTest/1.0", true);
        server.join(15000);
        if (serverError[0] != null) throw new Exception("server failed (tls12only)", serverError[0]);
        String body = new String(r.body, StandardCharsets.UTF_8);
        System.out.println(
            "[client] tls12only -> status=" + r.status +
            " body=" + body);
        if (r.status != 200 || !body.contains("tls12only")) throw new Exception("bad tls12only response");
        System.out.println("[client] round 'tls12only' OK");
    }

    static class TestServer extends DefaultTlsServer {
        TestServer() { super(crypto); }
        @Override protected TlsCredentialedSigner getRSASignerCredentials() {
            SignatureAndHashAlgorithm sig = SignatureAndHashAlgorithm.getInstance(HashAlgorithm.sha256, SignatureAlgorithm.rsa);
            return new BcDefaultTlsCredentialedSigner(new TlsCryptoParameters(context), crypto, serverKey, serverCertChain, sig);
        }
        @Override public void notifyHandshakeComplete() throws IOException {
            super.notifyHandshakeComplete();
            System.out.println("[server] negotiated: " + context.getServerVersion() + " suite=" + context.getSecurityParameters().getCipherSuite());
        }
    }

    static void makeServerCert() throws Exception {
        // Cert/key pre-generated by GenCert (full BC classpath) so this test
        // never registers the JCE provider - the shrunk jar's unsigned BC
        // classes must not mix with the signed bcprov jar in JCE land.
        byte[] certDer = readFile("/tmp/server-cert.der");
        byte[] keyDer = readFile("/tmp/server-key.der");
        serverCertChain = new Certificate(
                new TlsCertificate[]{ new BcTlsCertificate(crypto, certDer) });
        serverKey = PrivateKeyFactory.createKey(keyDer);
        System.out.println("[setup] pre-generated RSA cert loaded");
    }

    static byte[] readFile(String path) throws Exception {
        FileInputStream f = new FileInputStream(path);
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = f.read(buf)) > 0) b.write(buf, 0, n);
        f.close();
        return b.toByteArray();
    }
}
