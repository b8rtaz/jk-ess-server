package com.jkess.server;

import android.content.Context;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.text.format.Formatter;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;

public class LocalHttpServer extends Thread {
    private static LocalHttpServer instance;
    private final Context ctx;
    private final int port;
    private boolean running = true;

    public LocalHttpServer(Context context, int port) {
        this.ctx = context;
        this.port = port;
    }

    public static synchronized void startServer(Context ctx, int port) {
        if (instance == null || !instance.isAlive()) {
            instance = new LocalHttpServer(ctx, port);
            instance.start();
        }
    }

    @Override
    public void run() {
        try (ServerSocket ss = new ServerSocket(port)) {
            while (running) {
                Socket cl = ss.accept();
                new Thread(() -> handleClient(cl)).start();
            }
        } catch (Exception ignored) {}
    }

    private void handleClient(Socket s) {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
             OutputStream out = s.getOutputStream()) {
            String l = in.readLine();
            if (l == null) return;
            String[] p = l.split(" ");
            if (p.length < 2) return;
            String path = p[1];

            if (path.equals("/") || path.equals("/index.html")) {
                byte[] html = loadAsset("index.html");
                send(out, "200 OK", "text/html; charset=UTF-8", html);
            } else if (path.startsWith("/api/status")) {
                send(out, "200 OK", "application/json", BleBankManager.getInstance(ctx).getStatusJson().getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/api/scan_results")) {
                send(out, "200 OK", "application/json", BleBankManager.getInstance(ctx).getScanResultsJson().getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/api/scan")) {
                BleBankManager.getInstance(ctx).startScan();
                send(out, "200 OK", "application/json", "{\"status\":\"ok\"}".getBytes());
            } else if (path.startsWith("/api/connect")) {
                Uri u = Uri.parse("http://x" + path);
                int b = Integer.parseInt(u.getQueryParameter("bank"));
                BleBankManager.getInstance(ctx).connectBank(b, u.getQueryParameter("mac"), u.getQueryParameter("name"));
                send(out, "200 OK", "application/json", "{\"status\":\"ok\"}".getBytes());
            } else if (path.startsWith("/api/disconnect")) {
                Uri u = Uri.parse("http://x" + path);
                BleBankManager.getInstance(ctx).disconnectBank(Integer.parseInt(u.getQueryParameter("bank")));
                send(out, "200 OK", "application/json", "{\"status\":\"ok\"}".getBytes());
            } else if (path.startsWith("/api/server")) {
                String ip = getIp();
                send(out, "200 OK", "application/json", ("{\"ip\":\"" + ip + "\",\"port\":" + port + "}").getBytes());
            } else {
                send(out, "404 Not Found", "text/plain", "Not Found".getBytes());
            }
        } catch (Exception ignored) {}
    }

    private void send(OutputStream out, String st, String tp, byte[] b) throws IOException {
        String h = "HTTP/1.1 " + st + "\r\nContent-Type: " + tp + "\r\nContent-Length: " + b.length + "\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n";
        out.write(h.getBytes(StandardCharsets.UTF_8));
        out.write(b);
        out.flush();
    }

    private byte[] loadAsset(String name) throws IOException {
        try (InputStream is = ctx.getAssets().open(name); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096]; int r;
            while ((r = is.read(buf)) != -1) bos.write(buf, 0, r);
            return bos.toByteArray();
        }
    }

    private String getIp() {
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null && wm.getConnectionInfo() != null) {
                int ip = wm.getConnectionInfo().getIpAddress();
                if (ip != 0) return Formatter.formatIpAddress(ip);
            }
            for (NetworkInterface ni : java.util.Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress ia : java.util.Collections.list(ni.getInetAddresses())) {
                    if (!ia.isLoopbackAddress() && ia instanceof Inet4Address) return ia.getHostAddress();
                }
            }
        } catch (Exception ignored) {}
        return "127.0.0.1";
    }
}