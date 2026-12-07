package org.telegram.messenger;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

/** Tiny local HTTP server that backs the Gift Studio mini app (offline build only). */
public class ButterGramStudio {

    private static ServerSocket server;
    private static int port;

    public static synchronized int start() {
        if (server != null && !server.isClosed()) {
            return port;
        }
        try {
            try {
                server = new ServerSocket(17771, 16, InetAddress.getByName("127.0.0.1"));
            } catch (Exception e) {
                server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            }
            port = server.getLocalPort();
            final ServerSocket ss = server;
            final Thread t = new Thread(() -> {
                while (!ss.isClosed()) {
                    try {
                        final Socket c = ss.accept();
                        new Thread(() -> handle(c), "studio-conn").start();
                    } catch (Exception e) {
                        break;
                    }
                }
            }, "studio-accept");
            t.setDaemon(true);
            t.start();
        } catch (Exception e) {
            FileLog.e(e);
            ButterGramOffline.log("studio server failed: " + e);
        }
        return port;
    }

    private static void handle(Socket c) {
        try {
            c.setSoTimeout(15000);
            final InputStream in = c.getInputStream();
            final ByteArrayOutputStream head = new ByteArrayOutputStream();
            int state = 0;
            while (state < 4 && head.size() < 65536) {
                final int b = in.read();
                if (b < 0) break;
                head.write(b);
                if (b == '\r' && (state == 0 || state == 2)) state++;
                else if (b == '\n' && (state == 1 || state == 3)) state++;
                else state = 0;
            }
            final String[] lines = head.toString("UTF-8").split("\r\n");
            final String[] rl = lines[0].split(" ");
            if (rl.length < 2) {
                c.close();
                return;
            }
            final String method = rl[0];
            String target = rl[1];
            int len = 0;
            String key = "";
            for (int i = 1; i < lines.length; i++) {
                final String l = lines[i].toLowerCase();
                if (l.startsWith("content-length:")) len = Integer.parseInt(lines[i].substring(15).trim());
                if (l.startsWith("x-k:")) key = lines[i].substring(4).trim();
            }
            byte[] body = new byte[0];
            if (len > 0) {
                body = new byte[len];
                int off = 0;
                while (off < len) {
                    final int n = in.read(body, off, len - off);
                    if (n < 0) break;
                    off += n;
                }
            }
            String path = target;
            String query = "";
            final int qi = target.indexOf('?');
            if (qi >= 0) {
                path = target.substring(0, qi);
                query = target.substring(qi + 1);
            }
            final OutputStream out = c.getOutputStream();
            if (path.startsWith("/api/")) {
                if (!ButterGramOffline.checkToken(key)) {
                    send(out, 403, "application/json", "{\"ok\":false,\"error\":\"forbidden\"}".getBytes("UTF-8"));
                } else {
                    send(out, 200, "application/json; charset=utf-8", ButterGramOffline.api(method, path, query, body).getBytes("UTF-8"));
                }
            } else {
                try (InputStream a = ApplicationLoader.applicationContext.getAssets().open("studio/index.html")) {
                    final ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    final byte[] buf = new byte[8192];
                    int n;
                    while ((n = a.read(buf)) > 0) bo.write(buf, 0, n);
                    send(out, 200, "text/html; charset=utf-8", bo.toByteArray());
                } catch (Exception e) {
                    send(out, 404, "text/plain", "not found".getBytes("UTF-8"));
                }
            }
            out.flush();
            c.close();
        } catch (Exception e) {
            try {
                c.close();
            } catch (Exception ignore) {
            }
        }
    }

    private static void send(OutputStream out, int code, String type, byte[] data) throws Exception {
        final String h = "HTTP/1.1 " + code + (code == 200 ? " OK" : " ERR") + "\r\nContent-Type: " + type
                + "\r\nContent-Length: " + data.length + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
        out.write(h.getBytes("UTF-8"));
        out.write(data);
    }
}
