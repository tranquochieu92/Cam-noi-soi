package com.probe.cam2;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;

public class MainActivity extends Activity {
    static final String HOST = "192.168.10.123";
    static final int PORT = 8060;

    private TextView out;
    private ScrollView sv;
    private ImageView iv;
    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback cb;
    private final StringBuilder report = new StringBuilder();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean running = false;
    private volatile Network net;
    private volatile Socket cur;
    private int workingStrategy = -1;

    private final String[] pnames = {"không gửi gì", "gửi xuống dòng", "GET / HTTP/1.1", "GET /?action=stream"};
    private final byte[][] payloads = {
            null,
            "\r\n".getBytes(),
            ("GET / HTTP/1.1\r\nHost: " + HOST + "\r\nConnection: keep-alive\r\n\r\n").getBytes(),
            ("GET /?action=stream HTTP/1.1\r\nHost: " + HOST + "\r\n\r\n").getBytes()
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(16, 48, 16, 16);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button start = new Button(this);
        start.setText("KẾT NỐI");
        Button stop = new Button(this);
        stop.setText("DỪNG");
        Button copy = new Button(this);
        copy.setText("COPY LOG");
        row.addView(start, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(stop, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(copy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setBackgroundColor(0xFF111111);

        out = new TextView(this);
        out.setTextSize(11);
        out.setTextIsSelectable(true);
        sv = new ScrollView(this);
        sv.addView(out);

        root.addView(row);
        root.addView(iv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 3f));
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 2f));
        setContentView(root);

        log("Bật camera, kết nối WiFi ML-..., (bật Bluetooth nếu cần) rồi bấm KẾT NỐI.");

        start.setOnClickListener(v -> begin());
        stop.setOnClickListener(v -> stopAll());
        copy.setOnClickListener(v -> {
            ClipboardManager c = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            c.setPrimaryClip(ClipData.newPlainText("log", report.toString()));
            Toast.makeText(this, "Đã sao chép log", Toast.LENGTH_SHORT).show();
        });
    }

    private void log(String s) {
        report.append(s).append('\n');
        ui.post(() -> {
            out.setText(report.toString());
            sv.fullScroll(View.FOCUS_DOWN);
        });
    }

    private void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private void stopAll() {
        running = false;
        try {
            if (cur != null) cur.close();
        } catch (Exception ignored) {
        }
    }

    private void begin() {
        if (running) return;
        running = true;
        net = null;
        log("\nĐang tìm mạng WiFi của camera...");
        NetworkRequest req = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build();
        cb = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network n) {
                if (net != null) return;
                net = n;
                new Thread(() -> mainLoop(n)).start();
            }

            @Override
            public void onUnavailable() {
                log("Không tìm thấy WiFi. Hãy kết nối WiFi của camera trước.");
                running = false;
            }
        };
        cm.requestNetwork(req, cb, 15000);
    }

    private void mainLoop(Network n) {
        try {
            while (running) {
                boolean viewed = connectOnce(n);
                if (!running) break;
                if (!viewed && workingStrategy < 0) {
                    udpProbe(n);
                    log("\nChưa thấy hình. Bấm COPY LOG rồi gửi cho Claude.");
                    break;
                }
                log("Mất kết nối, thử lại sau 1 giây...");
                pause(1000);
            }
        } catch (Exception e) {
            log("Lỗi: " + e);
        } finally {
            running = false;
            net = null;
            try {
                cm.unregisterNetworkCallback(cb);
            } catch (Exception ignored) {
            }
        }
    }

    private boolean connectOnce(Network n) {
        int from = workingStrategy >= 0 ? workingStrategy : 0;
        int to = workingStrategy >= 0 ? workingStrategy + 1 : payloads.length;
        for (int i = from; i < to && running; i++) {
            Socket s = null;
            try {
                s = n.getSocketFactory().createSocket();
                cur = s;
                s.connect(new InetSocketAddress(HOST, PORT), 5000);
                s.setSoTimeout(5000);
                log("Cách " + (i + 1) + " (" + pnames[i] + "): đã kết nối cổng " + PORT);
                if (payloads[i] != null) {
                    s.getOutputStream().write(payloads[i]);
                    s.getOutputStream().flush();
                }
                InputStream in = s.getInputStream();
                byte[] first = new byte[4096];
                int k = in.read(first);
                if (k <= 0) {
                    log("  -> kết nối bị đóng");
                    continue;
                }
                s.setSoTimeout(1000);
                try {
                    while (k < first.length) {
                        int r = in.read(first, k, first.length - k);
                        if (r < 0) break;
                        k += r;
                    }
                } catch (SocketTimeoutException ignored) {
                }
                s.setSoTimeout(5000);
                log("  -> nhận " + k + " byte: " + show(first, k));
                if (find(first, k, 0xFF, 0xD8, 0) >= 0) {
                    workingStrategy = i;
                    log("  -> có dữ liệu JPEG, đang hiển thị...");
                    streamFrames(s, in, first, k);
                    return true;
                }
                long end = System.currentTimeMillis() + 3000;
                int total = k;
                s.setSoTimeout(1000);
                byte[] tmp = new byte[8192];
                try {
                    while (System.currentTimeMillis() < end) {
                        int r = in.read(tmp);
                        if (r < 0) break;
                        total += r;
                    }
                } catch (SocketTimeoutException ignored) {
                }
                log("  -> tổng ~" + total + " byte trong 3 giây (không phải JPEG)");
            } catch (SocketTimeoutException e) {
                log("  -> hết thời gian chờ (không có dữ liệu)");
            } catch (Exception e) {
                if (running) log("  -> lỗi " + e.getClass().getSimpleName() + ": " + e.getMessage());
            } finally {
                if (s != null) {
                    try {
                        s.close();
                    } catch (Exception ignored) {
                    }
                }
            }
            pause(800);
        }
        return false;
    }

    private void streamFrames(Socket s, InputStream in, byte[] first, int k) throws Exception {
        byte[] acc = new byte[3000000];
        System.arraycopy(first, 0, acc, 0, k);
        int len = k;
        long t0 = System.currentTimeMillis();
        int frames = 0;
        s.setSoTimeout(5000);
        while (running) {
            while (true) {
                int a = find(acc, len, 0xFF, 0xD8, 0);
                if (a < 0) {
                    if (len > 0 && (acc[len - 1] & 0xff) == 0xFF) {
                        acc[0] = acc[len - 1];
                        len = 1;
                    } else {
                        len = 0;
                    }
                    break;
                }
                int e = find(acc, len, 0xFF, 0xD9, a + 2);
                if (e < 0) {
                    if (a > 0) {
                        System.arraycopy(acc, a, acc, 0, len - a);
                        len -= a;
                    }
                    break;
                }
                final Bitmap bm = BitmapFactory.decodeByteArray(acc, a, e + 2 - a);
                int rest = len - (e + 2);
                System.arraycopy(acc, e + 2, acc, 0, rest);
                len = rest;
                if (bm != null) {
                    frames++;
                    ui.post(() -> iv.setImageBitmap(bm));
                    if (frames == 1) log("  -> ĐÃ NHẬN KHUNG HÌNH ĐẦU TIÊN (" + bm.getWidth() + "x" + bm.getHeight() + ")");
                    if (frames % 150 == 0) {
                        long dt = System.currentTimeMillis() - t0;
                        log("  ~" + (frames * 1000L / Math.max(1, dt)) + " khung/giây");
                    }
                }
            }
            if (len > acc.length - 70000) len = 0;
            int r = in.read(acc, len, Math.min(32768, acc.length - len));
            if (r < 0) return;
            len += r;
        }
    }

    private void udpProbe(Network n) {
        log("\nThử UDP (nếu camera dùng UDP)...");
        int[] ports = {8060, 8061, 8030, 8080, 7060, 20000, 20001, 10000, 6666, 3333};
        byte[][] pls = {new byte[]{0}, "\r\n".getBytes(), "hello".getBytes()};
        for (int p : ports) {
            try (DatagramSocket ds = new DatagramSocket()) {
                n.bindSocket(ds);
                ds.setSoTimeout(400);
                for (byte[] pl : pls) {
                    ds.send(new DatagramPacket(pl, pl.length, InetAddress.getByName(HOST), p));
                }
                byte[] b = new byte[2048];
                DatagramPacket dp = new DatagramPacket(b, b.length);
                try {
                    ds.receive(dp);
                    log("  UDP " + p + " trả lời " + dp.getLength() + " byte: " + show(b, dp.getLength()));
                } catch (SocketTimeoutException ignored) {
                }
            } catch (Exception e) {
                log("  UDP " + p + " lỗi " + e.getClass().getSimpleName());
            }
        }
        log("Xong UDP.");
    }

    private int find(byte[] b, int len, int x, int y, int from) {
        for (int i = from; i < len - 1; i++) {
            if ((b[i] & 0xff) == x && (b[i + 1] & 0xff) == y) return i;
        }
        return -1;
    }

    private String show(byte[] b, int n) {
        StringBuilder t = new StringBuilder();
        int printable = 0;
        int m = Math.min(n, 160);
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
            for (int i = 0; i < Math.min(n, 48); i++) h.append(String.format(" %02x", b[i] & 0xff));
            t.append(h);
        }
        return t.toString();
    }
}
