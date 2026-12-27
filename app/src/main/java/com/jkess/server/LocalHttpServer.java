package com.jkess.server;

import android.content.Context;
import android.net.Uri;
import android.util.Log;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;

public class LocalHttpServer extends Thread {
    private static final String TAG = "LocalHttpServer";
    private static LocalHttpServer instance;
    private final Context ctx;
    private final int port;
    private boolean running = true;
    private ServerSocket serverSocket;

    public LocalHttpServer(Context context, int port) {
        this.ctx = context.getApplicationContext();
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
        try {
            serverSocket = new ServerSocket();
            serverSocket.setReuseAddress(true);
            serverSocket.bind(new InetSocketAddress(port));
            Log.d(TAG, "Serwer HTTP wystartowal na porcie: " + port);

            while (running && !serverSocket.isClosed()) {
                try {
                    Socket cl = serverSocket.accept();
                    cl.setSoTimeout(4000); // Chroni przed wiszącymi wątkami
                    new Thread(() -> handleClient(cl)).start();
                } catch (Exception e) {
                    if (!running) break;
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Blad uruchomienia serwera HTTP", e);
        }
    }

    private void handleClient(Socket s) {
        // Objęcie Socket w try-with-resources gwarantuje zwolnienie pamięci telefonu
        try (Socket socket = s;
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
             OutputStream out = socket.getOutputStream()) {

            String l = in.readLine();
            if (l == null) return;
            String[] p = l.split(" ");
            if (p.length < 2) return;

            String method = p[0];
            String path = p[1];

            // Obsługa preflight CORS z innych urządzeń
            if ("OPTIONS".equalsIgnoreCase(method)) {
                send(out, "204 No Content", "text/plain", new byte[0], false);
                return;
            }

            if (path.equals("/") || path.equals("/index.html")) {
                byte[] html = loadAsset("index.html");
                send(out, "200 OK", "text/html; charset=UTF-8", html, false);
            } else if (path.equals("/favicon.ico")) {
                send(out, "204 No Content", "image/x-icon", new byte[0], false);
            } else if (path.startsWith("/api/status")) {
                String json = BleBankManager.getInstance(ctx).getStatusJson();
                send(out, "200 OK", "application/json; charset=UTF-8", json.getBytes(StandardCharsets.UTF_8), true);
            } else if (path.startsWith("/api/scan_results")) {
                String json = BleBankManager.getInstance(ctx).getScanResultsJson();
                send(out, "200 OK", "application/json; charset=UTF-8", json.getBytes(StandardCharsets.UTF_8), true);
            } else if (path.startsWith("/api/scan")) {
                BleBankManager.getInstance(ctx).startScan();
                send(out, "200 OK", "application/json; charset=UTF-8", "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8), true);
            } else if (path.startsWith("/api/connect")) {
                try {
                    Uri u = Uri.parse("http://localhost" + path);
                    String bankParam = u.getQueryParameter("bank");
                    String mac = u.getQueryParameter("mac");
                    String name = u.getQueryParameter("name");

                    int b = (bankParam != null) ? Integer.parseInt(bankParam) : 0;
                    if (name == null || name.isEmpty()) name = "Bank " + (b + 1);
                    if (mac != null && !mac.isEmpty()) {
                        BleBankManager.getInstance(ctx).connectBank(b, mac, name);
                    }
                    send(out, "200 OK", "application/json; charset=UTF-8", "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8), true);
                } catch (Exception e) {
                    send(out, "400 Bad Request", "application/json; charset=UTF-8", "{\"error\":\"invalid params\"}".getBytes(StandardCharsets.UTF_8), true);
                }
            } else if (path.startsWith("/api/disconnect")) {
                try {
                    Uri u = Uri.parse("http://localhost" + path);
                    String bankParam = u.getQueryParameter("bank");
                    int b = (bankParam != null) ? Integer.parseInt(bankParam) : 0;
                    BleBankManager.getInstance(ctx).disconnectBank(b);
                    send(out, "200 OK", "application/json; charset=UTF-8", "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8), true);
                } catch (Exception e) {
                    send(out, "400 Bad Request", "application/json; charset=UTF-8", "{\"error\":\"invalid params\"}".getBytes(StandardCharsets.UTF_8), true);
                }
            } else if (path.startsWith("/api/server")) {
                String ip = getIp();
                String res = "{\"ip\":\"" + ip + "\",\"port\":" + port + "}";
                send(out, "200 OK", "application/json; charset=UTF-8", res.getBytes(StandardCharsets.UTF_8), true);
            } else if (path.startsWith("/api/debug")) {
                String dbg = BleBankManager.getInstance(ctx).getDebugText();
                send(out, "200 OK", "text/plain; charset=UTF-8", dbg.getBytes(StandardCharsets.UTF_8), true);
            } else {
                send(out, "404 Not Found", "text/plain; charset=UTF-8", "Not Found".getBytes(StandardCharsets.UTF_8), false);
            }
        } catch (Exception ignored) {}
    }

    private void send(OutputStream out, String st, String tp, byte[] b, boolean noCache) throws IOException {
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(st).append("\r\n");
        h.append("Content-Type: ").append(tp).append("\r\n");
        h.append("Content-Length: ").append(b.length).append("\r\n");
        h.append("Access-Control-Allow-Origin: *\r\n");
        h.append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n");
        h.append("Access-Control-Allow-Headers: *\r\n");
        if (noCache) {
            // Zakaz cache'owania danych z BMS przez przeglądarkę
            h.append("Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n");
            h.append("Pragma: no-cache\r\n");
        }
        h.append("Connection: close\r\n\r\n");

        out.write(h.toString().getBytes(StandardCharsets.UTF_8));
        if (b.length > 0) {
            out.write(b);
        }
        out.flush();
    }

    private byte[] loadAsset(String name) throws IOException {
        try (InputStream is = ctx.getAssets().open(name); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int r;
            while ((r = is.read(buf)) != -1) bos.write(buf, 0, r);
            return bos.toByteArray();
        }
    }

    private String getIp() {
        try {
            List<NetworkInterface> interfaces = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface intf : interfaces) {
                if (intf.getName().toLowerCase().contains("wlan") || intf.getName().toLowerCase().contains("eth") || intf.getName().toLowerCase().contains("ap")) {
                    for (InetAddress addr : Collections.list(intf.getInetAddresses())) {
                        if (!addr.isLoopbackAddress() && addr instanceof Inet4Address) {
                            return addr.getHostAddress();
                        }
                    }
                }
            }
            for (NetworkInterface intf : interfaces) {
                for (InetAddress addr : Collections.list(intf.getInetAddresses())) {
                    if (!addr.isLoopbackAddress() && addr instanceof Inet4Address) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return "127.0.0.1";
    }
}
