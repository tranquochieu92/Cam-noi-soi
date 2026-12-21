package com.probe.cam;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class MainActivity extends Activity {
    private TextView out;
    private ScrollView sv;
    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback cb;
    private final StringBuilder report = new StringBuilder();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile Network wifi;
    private volatile boolean running = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24, 64, 24, 24);

        Button start = new Button(this);
        start.setText("BẮT ĐẦU DÒ CAMERA");
        Button copy = new Button(this);
        copy.setText("SAO CHÉP KẾT QUẢ");

        out = new TextView(this);
        out.setTextSize(12);
        out.setTextIsSelectable(true);
        sv = new ScrollView(this);
        sv.addView(out);

        root.addView(start);
        root.addView(copy);
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        log("1) Bật camera\n2) Kết nối WiFi của camera (ML-...)\n3) Bấm BẮT ĐẦU DÒ CAMERA (mất khoảng 1-3 phút)\n4) Bấm SAO CHÉP KẾT QUẢ rồi dán gửi Claude\n");

        start.setOnClickListener(v -> begin());
        copy.setOnClickListener(v -> {
            ClipboardManager c = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            c.setPrimaryClip(ClipData.newPlainText("ketqua", report.toString()));
            Toast.makeText(this, "Đã sao chép", Toast.LENGTH_SHORT).show();
        });
    }

    private void log(String s) {
        report.append(s).append('\n');
        ui.post(() -> {
            out.setText(report.toString());
            sv.fullScroll(View.FOCUS_DOWN);
        });
    }

    private void begin() {
        if (running) return;
        running = true;
        wifi = null;
        report.setLength(0);
        log("Đang tìm mạng WiFi của camera...");
        NetworkRequest req = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build();
        cb = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network n) {
                if (wifi != null) return;
                wifi = n;
                new Thread(() -> {
                    try {
                        Thread.sleep(700);
                        run(n);
                    } catch (Exception e) {
                        log("Lỗi: " + e);
                    } finally {
                        running = false;
                        try { cm.unregisterNetworkCallback(cb); } catch (Exception ignored) {}
                    }
                }).start();
            }

            @Override
            public void onUnavailable() {
                log("Không tìm thấy WiFi. Hãy kết nối WiFi của camera trước.");
                running = false;
            }
        };
        cm.requestNetwork(req, cb, 15000);
    }

    private void run(Network n) throws Exception {
        LinkProperties lp = cm.getLinkProperties(n);
        Set<String> hosts = new LinkedHashSet<>();
        String prefix = null;
        if (lp != null) {
            for (LinkAddress la : lp.getLinkAddresses()) {
                if (la.getAddress() instanceof Inet4Address) {
                    String ip = la.getAddress().getHostAddress();
                    log("IP điện thoại: " + ip);
                    prefix = ip.substring(0, ip.lastIndexOf('.'));
                }
            }
            for (RouteInfo r : lp.getRoutes()) {
                if (r.hasGateway() && r.getGateway() instanceof Inet4Address) {
                    String g = r.getGateway().getHostAddress();
                    log("Gateway: " + g);
                    hosts.add(g);
                }
            }
        }
        if (prefix == null) prefix = "192.168.10";
        hosts.add(prefix + ".1");
        hosts.add(prefix + ".123");
        for (String h : hosts) scanHost(n, h);
        log("\n=== XONG. Bấm SAO CHÉP KẾT QUẢ rồi gửi cho Claude ===");
    }

    private void scanHost(Network n, String host) throws Exception {
        log("\n===== " + host + " =====");
        log("Đang quét cổng TCP (có thể mất ~30 giây)...");
        final List<Integer> open = Collections.synchronizedList(new ArrayList<Integer>());
        ExecutorService ex = Executors.newFixedThreadPool(150);
        List<Integer> ports = new ArrayList<>();
        for (int p = 1; p <= 10000; p++) ports.add(p);
        int[] extra = {12345, 20000, 20001, 25000, 30000, 34567, 40000, 50000, 55555, 60000};
        for (int p : extra) ports.add(p);
        for (final int port : ports) {
            ex.submit(() -> {
                try (Socket s = n.getSocketFactory().createSocket()) {
                    s.connect(new InetSocketAddress(host, port), 500);
                    open.add(port);
                } catch (Exception ignored) {
                }
            });
        }
        ex.shutdown();
        ex.awaitTermination(120, TimeUnit.SECONDS);
        List<Integer> sorted = new ArrayList<>(open);
        Collections.sort(sorted);
        log("Cổng TCP mở: " + sorted);
        if (sorted.isEmpty()) {
            log("(Không có cổng TCP nào mở - camera có thể dùng UDP hoặc địa chỉ khác)");
            return;
        }
        for (int p : sorted) banner(n, host, p);
    }

    private void banner(Network n, String host, int port) {
        try (Socket s = n.getSocketFactory().createSocket()) {
            s.connect(new InetSocketAddress(host, port), 1500);
            s.setSoTimeout(1500);
            OutputStream o = s.getOutputStream();
            InputStream in = s.getInputStream();
            String req;
            if (port == 554 || port == 8554) {
                req = "OPTIONS rtsp://" + host + ":" + port + "/ RTSP/1.0\r\nCSeq: 1\r\n\r\n";
            } else {
                req = "GET / HTTP/1.0\r\nHost: " + host + "\r\n\r\n";
            }
            o.write(req.getBytes());
            o.flush();
            byte[] buf = new byte[400];
            int k = 0;
            try {
                k = in.read(buf);
            } catch (SocketTimeoutException ignored) {
            }
            log("\n[cổng " + port + "] " + (k > 0 ? show(buf, k) : "(không trả lời)"));
            if (k > 4 && new String(buf, 0, 4).equals("HTTP")) {
                String[] paths = {"/", "/?action=stream", "/video", "/mjpeg", "/stream", "/live", "/videostream.cgi", "/snapshot.jpg"};
                for (String pth : paths) {
                    log("   GET " + pth + " -> " + httpHead(n, host, port, pth));
                }
            }
        } catch (Exception e) {
            log("\n[cổng " + port + "] lỗi " + e.getClass().getSimpleName());
        }
    }

    private String httpHead(Network n, String host, int port, String path) {
        try (Socket s = n.getSocketFactory().createSocket()) {
            s.connect(new InetSocketAddress(host, port), 1500);
            s.setSoTimeout(1500);
            s.getOutputStream().write(("GET " + path + " HTTP/1.0\r\nHost: " + host + "\r\n\r\n").getBytes());
            byte[] buf = new byte[600];
            int k = s.getInputStream().read(buf);
            if (k <= 0) return "(trống)";
            String t = new String(buf, 0, k, "ISO-8859-1");
            String[] lines = t.split("\r?\n");
            String ct = "";
            for (String line : lines) {
                if (line.toLowerCase().startsWith("content-type")) ct = line;
            }
            return lines[0] + " | " + ct;
        } catch (Exception e) {
            return "lỗi " + e.getClass().getSimpleName();
        }
    }

    private String show(byte[] b, int n) {
        StringBuilder t = new StringBuilder();
        int printable = 0;
        int m = Math.min(n, 200);
        for (int i = 0; i < m; i++) {
            int c = b[i] & 0xff;
            if (c >= 32 && c < 127) {
                t.append((char) c);
                printable++;
            } else if (c == '\n' || c == '\r') {
                t.append(' ');
                printable++;
            } else {
                t.append('.');
            }
        }
        if (printable < m / 2) {
            StringBuilder h = new StringBuilder("\n  HEX:");
            for (int i = 0; i < Math.min(n, 32); i++) h.append(String.format(" %02x", b[i] & 0xff));
            t.append(h);
        }
        return t.toString();
    }
}
