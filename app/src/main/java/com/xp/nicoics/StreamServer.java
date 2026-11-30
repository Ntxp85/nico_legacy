package com.xp.nicoics;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * Tiny localhost HTTP server that serves the growing .ts file produced by
 * PlayerEngine to the local VideoView (tail-follow streaming). Bound to
 * 127.0.0.1 only.
 */
public class StreamServer {

    private final File file;
    private final PlayerEngine engine;
    private ServerSocket server;
    private Thread acceptThread;
    private volatile boolean running = false;

    public StreamServer(File file, PlayerEngine engine) {
        this.file = file;
        this.engine = engine;
    }

    public int start() throws IOException {
        server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
        running = true;
        acceptThread = new Thread(new Runnable() {
            @Override public void run() {
                while (running) {
                    try {
                        final Socket s = server.accept();
                        new Thread(new Runnable() {
                            @Override public void run() { handle(s); }
                        }).start();
                    } catch (IOException e) {
                        if (running) { /* keep accepting */ }
                    }
                }
            }
        }, "nicoics-server");
        acceptThread.start();
        return server.getLocalPort();
    }

    public void stop() {
        running = false;
        if (server != null) {
            try { server.close(); } catch (IOException ignored) {}
        }
    }

    private void handle(Socket s) {
        try {
            s.setSoTimeout(30000);
            InputStream in = s.getInputStream();
            // consume request line + headers
            int c, state = 0;
            StringBuilder sb = new StringBuilder();
            while ((c = in.read()) != -1) {
                sb.append((char) c);
                if (sb.length() > 8192) break;
                if (sb.toString().endsWith("\r\n\r\n")) break;
            }
            OutputStream out = s.getOutputStream();
            out.write(("HTTP/1.0 200 OK\r\n"
                    + "Content-Type: video/MP2T\r\n"
                    + "Connection: close\r\n\r\n").getBytes("ISO-8859-1"));
            out.flush();
            FileInputStream fis = new FileInputStream(file);
            try {
                byte[] buf = new byte[16384];
                while (true) {
                    int n = fis.read(buf);
                    if (n > 0) {
                        out.write(buf, 0, n);
                        out.flush();
                    } else {
                        if (engine.isFinished()) break;
                        try { Thread.sleep(250); } catch (InterruptedException ignored) { break; }
                    }
                }
            } finally {
                fis.close();
            }
            out.close();
        } catch (IOException ignored) {
        } finally {
            try { s.close(); } catch (IOException ignored) {}
        }
    }
}
