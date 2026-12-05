package com.xp.nicoics;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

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
                    } catch (IOException ignored) {
                        if (running) { }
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
            try {
                server.close();
            } catch (IOException ignored) {;
            }
        }
    }

    private static long parseRangeStart(String request) {
        int at = request.toLowerCase().indexOf("range:");
        if (at < 0) return 0;
        int eq = request.indexOf('=', at);
        if (eq < 0) return 0;
        int end = request.indexOf('\n', eq);
        String value = (end < 0) ? request.substring(eq + 1) : request.substring(eq + 1, end);
        value = value.trim();
        if (value.startsWith("bytes=")) value = value.substring(6);
        int dash = value.indexOf('-');
        if (dash > 0) value = value.substring(0, dash);
        try {
            return Long.parseLong(value.trim());
        } catch (Exception ignored) {
            return 0;
        }
    }

    private void handle(Socket s) {
        try {
            s.setSoTimeout(30000);
            InputStream in = s.getInputStream();
            int c;
            StringBuilder sb = new StringBuilder();
            while ((c = in.read()) != -1) {
                sb.append((char) c);
                if (sb.length() > 8192) break;
                if (sb.toString().endsWith("\r\n\r\n")) break;
            }
            long start = parseRangeStart(sb.toString());
            long size = file.length();

            OutputStream out = s.getOutputStream();
            if (start > 0) {
                out.write(("HTTP/1.0 206 Partial Content\r\n"
                        + "Content-Type: video/MP2T\r\n"
                        + "Accept-Ranges: bytes\r\n"
                        + "Content-Range: bytes " + start + "-" + (size - 1)
                        + "/" + size + "\r\n"
                        + "Connection: close\r\n\r\n").getBytes("ISO-8859-1"));
            } else {
                out.write(("HTTP/1.0 200 OK\r\n"
                        + "Content-Type: video/MP2T\r\n"
                        + "Accept-Ranges: bytes\r\n"
                        + "Connection: close\r\n\r\n").getBytes("ISO-8859-1"));
            }
            out.flush();

            FileInputStream fis = new FileInputStream(file);
            try {
                if (start > 0) fis.getChannel().position(start);
                byte[] buf = new byte[16384];
                while (true) {
                    int n = fis.read(buf);
                    if (n > 0) {
                        out.write(buf, 0, n);
                        out.flush();
                    } else {
                        if (engine.isFinished()) break;
                        try {
                            Thread.sleep(250);
                        } catch (InterruptedException ignored) { break;
                        }
                    }
                }
            } finally {
                fis.close();
            }
            out.close();
        } catch (IOException ignored) {
        } finally {
            try {
                s.close();
            } catch (IOException ignored) {;
            }
        }
    }
}
