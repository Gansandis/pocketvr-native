package com.pocketvr.app;

import android.graphics.Bitmap;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Enumeration;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Built-in LAN Host HTTP/MJPEG + Telemetry & Remote Control server on the Android phone.
 *
 * When enabled, any PC or phone on the same Wi-Fi network can open http://<phone-ip>:8080
 * in a web browser to view the live PocketVR stream (/stream), inspect live head-tracking
 * rotation (/pose), and remotely switch modes or recenter (/cmd?a=...).
 */
public final class NvLanHost {
    public static final int DEFAULT_PORT = 8080;
    public static final int DISCOVERY_PORT = 9878;

    public interface CmdListener {
        void onRemoteCmd(String action);
    }

    public volatile boolean active = false;
    public volatile int port = DEFAULT_PORT;
    public volatile String hostIp = "";
    public volatile String url = "";
    public volatile String status = "ปิด";
    public volatile String currentModeName = "Standalone";
    public volatile CmdListener listener;

    private final AtomicInteger clientCount = new AtomicInteger(0);
    private volatile ServerSocket serverSock;
    private volatile boolean stopReq = false;
    private Thread acceptThread;
    private Thread discThread;

    private final Object frameLock = new Object();
    private volatile byte[] latestJpeg = null;
    private volatile int frameSeq = 0;
    private long lastCamMs = 0L;

    private final float[] lastRot = new float[]{
            1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1
    };

    public int getClients() {
        return clientCount.get();
    }

    public static String detectLocalIp() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            String fallback = "";
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                String name = ni.getName() == null ? "" : ni.getName().toLowerCase(Locale.US);
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress() && !a.isLinkLocalAddress()) {
                        String ip = a.getHostAddress();
                        if (name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan")) {
                            return ip;
                        }
                        if (fallback.isEmpty()) fallback = ip;
                    }
                }
            }
            return fallback;
        } catch (Throwable ignored) {
            return "";
        }
    }

    public synchronized void start() {
        if (active) return;
        active = true;
        stopReq = false;
        hostIp = detectLocalIp();
        url = hostIp.isEmpty() ? ("http://<IP>:" + port) : ("http://" + hostIp + ":" + port);
        status = "LAN Host: " + url + " (0 เครื่อง)";

        acceptThread = new Thread(this::acceptLoop, "NvLanHost-HTTP");
        acceptThread.setDaemon(true);
        acceptThread.start();

        discThread = new Thread(this::discoveryLoop, "NvLanHost-Disc");
        discThread.setDaemon(true);
        discThread.start();
    }

    public synchronized void stop() {
        active = false;
        stopReq = true;
        ServerSocket ss = serverSock;
        serverSock = null;
        if (ss != null) try { ss.close(); } catch (Throwable ignored) { }
        if (acceptThread != null) { acceptThread.interrupt(); acceptThread = null; }
        if (discThread != null) { discThread.interrupt(); discThread = null; }
        clientCount.set(0);
        status = "ปิด";
    }

    public void updatePose(float[] rot16) {
        if (!active || rot16 == null || rot16.length < 16) return;
        synchronized (lastRot) {
            System.arraycopy(rot16, 0, lastRot, 0, 16);
        }
    }

    /** Called from NvCam thread (~15 fps) to feed MJPEG frames to connected LAN clients. */
    public void offerCameraBitmap(Bitmap bmp) {
        if (!active || clientCount.get() <= 0 || bmp == null || bmp.isRecycled()) return;
        long now = System.currentTimeMillis();
        if (now - lastCamMs < 65L) return;
        lastCamMs = now;
        try {
            Bitmap scaled = bmp;
            boolean created = false;
            int w = bmp.getWidth(), h = bmp.getHeight();
            if (w > 480) {
                int nw = 480;
                int nh = Math.max(2, Math.round(h * (nw / (float) w)));
                scaled = Bitmap.createScaledBitmap(bmp, nw, nh, false);
                created = true;
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream(24576);
            scaled.compress(Bitmap.CompressFormat.JPEG, 65, baos);
            if (created) scaled.recycle();
            byte[] jpeg = baos.toByteArray();
            synchronized (frameLock) {
                latestJpeg = jpeg;
                frameSeq++;
                frameLock.notifyAll();
            }
        } catch (Throwable ignored) { }
    }

    private void refreshStatus() {
        if (!active) return;
        String ip = detectLocalIp();
        if (!ip.isEmpty()) {
            hostIp = ip;
            url = "http://" + hostIp + ":" + port;
        }
        status = "LAN Host: " + url + " (" + clientCount.get() + " เครื่อง)";
    }

    private void discoveryLoop() {
        DatagramSocket ds = null;
        try {
            ds = new DatagramSocket();
            ds.setBroadcast(true);
            while (!stopReq && active) {
                String ip = detectLocalIp();
                if (!ip.isEmpty()) {
                    hostIp = ip;
                    url = "http://" + hostIp + ":" + port;
                    byte[] msg = ("POCKETVR_HOST:" + port + ":" + hostIp).getBytes("UTF-8");
                    try {
                        ds.send(new DatagramPacket(msg, msg.length, InetAddress.getByName("255.255.255.255"), DISCOVERY_PORT));
                    } catch (Throwable ignored) { }
                }
                try { Thread.sleep(1500); } catch (InterruptedException ignored) { break; }
            }
        } catch (Throwable ignored) {
        } finally {
            if (ds != null) try { ds.close(); } catch (Throwable ignored) { }
        }
    }

    private void acceptLoop() {
        try {
            ServerSocket ss = new ServerSocket(port);
            ss.setReuseAddress(true);
            serverSock = ss;
            refreshStatus();
            while (!stopReq && active) {
                Socket sock = ss.accept();
                sock.setTcpNoDelay(true);
                Thread t = new Thread(() -> handleClient(sock), "NvLanHost-Client");
                t.setDaemon(true);
                t.start();
            }
        } catch (Throwable t) {
            if (active && !stopReq) status = "LAN Host ผิดพลาด: " + t.getMessage();
        }
    }

    private void handleClient(Socket sock) {
        try {
            sock.setSoTimeout(5000);
            BufferedReader in = new BufferedReader(new InputStreamReader(sock.getInputStream(), "UTF-8"));
            String reqLine = in.readLine();
            if (reqLine == null || reqLine.isEmpty()) return;
            String[] parts = reqLine.split(" ");
            String path = parts.length >= 2 ? parts[1] : "/";
            String line;
            while ((line = in.readLine()) != null && !line.isEmpty()) { }

            OutputStream out = sock.getOutputStream();
            if (path.startsWith("/stream")) {
                serveStream(sock, out);
            } else if (path.startsWith("/pose")) {
                servePose(out);
            } else if (path.startsWith("/cmd")) {
                String action = "";
                int idx = path.indexOf("a=");
                if (idx >= 0) {
                    action = path.substring(idx + 2);
                    int amp = action.indexOf('&');
                    if (amp >= 0) action = action.substring(0, amp);
                }
                CmdListener l = listener;
                if (l != null && !action.isEmpty()) l.onRemoteCmd(action);
                sendText(out, "application/json; charset=utf-8", "{\"ok\":true,\"action\":\"" + action + "\"}");
            } else {
                sendText(out, "text/html; charset=utf-8", buildDashboardHtml());
            }
        } catch (Throwable ignored) {
        } finally {
            try { sock.close(); } catch (Throwable ignored) { }
        }
    }

    private void serveStream(Socket sock, OutputStream out) {
        clientCount.incrementAndGet();
        refreshStatus();
        try {
            sock.setSoTimeout(0);
            String hdr = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                    "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                    "Connection: close\r\n\r\n";
            out.write(hdr.getBytes("UTF-8"));
            out.flush();
            int lastSeq = -1;
            while (!stopReq && active) {
                byte[] jpeg;
                synchronized (frameLock) {
                    if (frameSeq == lastSeq || latestJpeg == null) {
                        frameLock.wait(500);
                    }
                    if (!active || stopReq) break;
                    if (latestJpeg == null || frameSeq == lastSeq) continue;
                    jpeg = latestJpeg;
                    lastSeq = frameSeq;
                }
                String partHdr = "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + jpeg.length + "\r\n\r\n";
                out.write(partHdr.getBytes("UTF-8"));
                out.write(jpeg);
                out.write("\r\n".getBytes("UTF-8"));
                out.flush();
            }
        } catch (Throwable ignored) {
        } finally {
            clientCount.decrementAndGet();
            refreshStatus();
        }
    }

    private void servePose(OutputStream out) throws Exception {
        float[] r = new float[16];
        synchronized (lastRot) { System.arraycopy(lastRot, 0, r, 0, 16); }
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"mode\":\"").append(currentModeName).append("\",\"clients\":").append(clientCount.get()).append(",\"rot\":[");
        for (int i = 0; i < 16; i++) {
            if (i > 0) sb.append(',');
            sb.append(String.format(Locale.US, "%.4f", r[i]));
        }
        sb.append("]}");
        sendText(out, "application/json; charset=utf-8", sb.toString());
    }

    private static void sendText(OutputStream out, String contentType, String body) throws Exception {
        byte[] b = body.getBytes("UTF-8");
        String hdr = "HTTP/1.1 200 OK\r\nContent-Type: " + contentType + "\r\nContent-Length: " + b.length + "\r\nConnection: close\r\n\r\n";
        out.write(hdr.getBytes("UTF-8"));
        out.write(b);
        out.flush();
    }

    private String buildDashboardHtml() {
        return "<!doctype html><html lang='th'><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<title>PocketVR LAN Host</title>"
                + "<style>body{margin:0;background:#0d1117;color:#f0f6fc;font-family:system-ui,sans-serif;display:flex;flex-direction:column;align-items:center;padding:16px}"
                + ".card{background:#161b22;border:1px solid #30363d;border-radius:14px;padding:14px;max-width:760px;width:100%;box-sizing:border-box}"
                + "img{width:100%;border-radius:10px;background:#000;min-height:240px;object-fit:contain}"
                + ".row{display:flex;flex-wrap:wrap;gap:8px;margin-top:12px}"
                + "button{background:#238636;color:#fff;border:0;border-radius:8px;padding:10px 14px;font-size:14px;cursor:pointer}"
                + "button.alt{background:#1f6feb}button.gray{background:#30363d}"
                + ".meta{font-size:13px;color:#8b949e;margin:8px 0}</style></head><body>"
                + "<div class='card'><h2 style='margin:0 0 6px'>PocketVR LAN Host</h2>"
                + "<div class='meta' id='info'>เชื่อมต่อกับ " + url + "</div>"
                + "<img src='/stream' alt='PocketVR Live Stream'/>"
                + "<div class='row'>"
                + "<button class='alt' onclick=\"cmd('recenter')\">จัดกลางใหม่ (Recenter)</button>"
                + "<button class='alt' onclick=\"cmd('stereo')\">สลับแยกจอ VR Box</button>"
                + "<button class='gray' onclick=\"cmd('hud')\">เปิด/ปิด HUD</button>"
                + "<button onclick=\"cmd('mode_standalone')\">โหมดมือถือ</button>"
                + "<button onclick=\"cmd('mode_pc')\">สลับไป PC Link</button>"
                + "</div></div>"
                + "<script>function cmd(a){fetch('/cmd?a='+a);}"
                + "setInterval(()=>fetch('/pose').then(r=>r.json()).then(d=>{"
                + "document.getElementById('info').textContent='โหมด: '+d.mode+' | เครื่องที่เชื่อมต่อ: '+d.clients;"
                + "}).catch(()=>{}),1000);</script></body></html>";
    }
}
