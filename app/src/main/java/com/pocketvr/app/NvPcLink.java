package com.pocketvr.app;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Enumeration;
import java.util.Locale;

/**
 * Unified PC/LAN Offload VR Streaming engine (PocketVR <-> Compute Worker).
 *
 * Supports two connection roles using the exact same low-latency protocol (TCP port 9876):
 *   1) Client Mode (hostMode = false):
 *        Phone connects to a PC server (auto-discovered via UDP 9877, manual IP, or USB 127.0.0.1).
 *   2) LAN Host Offload Mode (hostMode = true):
 *        Phone opens a TCP ServerSocket on port 9876 and broadcasts "POCKETVR_PHONE:9876:<ip>"
 *        on UDP 9878. A PC/worker on LAN connects outbound to the phone (bypassing PC firewall),
 *        receives the phone's 60 Hz gyro (POSE) + camera frames (CAM), renders VR/MR on the PC,
 *        and streams rendered frames (FRAME) right back to the phone.
 */
public final class NvPcLink {
    public static final int DEFAULT_PORT = 9876;
    public static final int PC_DISCOVERY_PORT = 9877;
    public static final int PHONE_HOST_DISCOVERY_PORT = 9878;

    private static final byte PKT_POSE = 0x01;
    private static final byte PKT_CAM = 0x02;
    private static final byte PKT_META = 0x03;
    private static final byte PKT_FRAME = 0x10;

    public volatile boolean active = false;
    public volatile boolean hostMode = false;               // false = connect to PC; true = Phone hosts LAN server for worker to connect & process
    public volatile boolean sendCam = true;
    public volatile boolean useUsb = false;                 // true -> force 127.0.0.1 (adb reverse, client mode)
    public volatile String manualHost = "";                 // optional manual IP override (client mode)
    public volatile String discoveredHost = "";
    public volatile String discoveredName = "";
    public volatile String localIp = "";
    public volatile int port = DEFAULT_PORT;

    public volatile boolean connected = false;
    public volatile String peerAddr = "";
    public volatile float rxFps = 0f;
    public volatile float pingMs = 0f;
    public volatile int rxW = 0, rxH = 0;
    public volatile String status = "ปิด";

    private volatile Bitmap latestFrame = null;
    private volatile int frameSeq = 0;
    private final Object frameLock = new Object();

    private final Object txLock = new Object();
    private volatile DataOutputStream txOut = null;
    private volatile Socket sock = null;
    private volatile ServerSocket serverSock = null;
    private volatile boolean stopReq = false;

    private Thread netThread = null;
    private Thread discThread = null;
    private long lastPoseMs = 0L;
    private long lastCamMs = 0L;
    private final byte[] poseBuf = new byte[68];
    private final ByteBuffer poseBb = ByteBuffer.wrap(poseBuf).order(ByteOrder.BIG_ENDIAN);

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
        localIp = detectLocalIp();
        status = hostMode
                ? ("LAN Host รอเครื่องประมวลผล: " + (localIp.isEmpty() ? "<Wi-Fi>" : localIp) + ":" + port)
                : "กำลังค้นหาคอม...";
        if (hostMode) startHostBeacon();
        else startClientDiscovery();
        netThread = new Thread(this::netLoop, "NvPcLink-Net");
        netThread.setDaemon(true);
        netThread.start();
    }

    public synchronized void stop() {
        active = false;
        stopReq = true;
        connected = false;
        peerAddr = "";
        closeSocket();
        closeServerSocket();
        if (discThread != null) { discThread.interrupt(); discThread = null; }
        if (netThread != null) { netThread.interrupt(); netThread = null; }
        synchronized (frameLock) {
            if (latestFrame != null) {
                try { latestFrame.recycle(); } catch (Throwable ignored) { }
                latestFrame = null;
            }
            frameSeq++;
        }
        rxFps = 0f;
        status = "ปิด";
    }

    public boolean hasFrame() {
        return active && connected && latestFrame != null;
    }

    public int getFrameSeq() {
        return frameSeq;
    }

    public Bitmap copyLatestFrame() {
        synchronized (frameLock) {
            if (latestFrame == null || latestFrame.isRecycled()) return null;
            try {
                return latestFrame.copy(Bitmap.Config.ARGB_8888, false);
            } catch (Throwable t) {
                return null;
            }
        }
    }

    public String targetHost() {
        if (useUsb) return "127.0.0.1";
        if (manualHost != null && !manualHost.trim().isEmpty()) return manualHost.trim();
        return discoveredHost;
    }

    public String hostEndpoint() {
        String ip = detectLocalIp();
        if (!ip.isEmpty()) localIp = ip;
        return (localIp.isEmpty() ? "<Wi-Fi IP>" : localIp) + ":" + port;
    }

    public void sendPose(float[] rot16) {
        if (!active || !connected || rot16 == null || rot16.length < 16) return;
        long now = System.currentTimeMillis();
        if (now - lastPoseMs < 14L) return;
        lastPoseMs = now;
        DataOutputStream out = txOut;
        if (out == null) return;
        synchronized (txLock) {
            try {
                poseBb.clear();
                for (int i = 0; i < 16; i++) poseBb.putFloat(rot16[i]);
                poseBb.putFloat((now & 0xFFFFFFL) / 1000f);
                out.writeByte(PKT_POSE);
                out.writeInt(68);
                out.write(poseBuf, 0, 68);
                out.flush();
            } catch (Throwable t) {
                closeSocket();
            }
        }
    }

    public void sendCameraBitmap(Bitmap bmp) {
        if (!active || !connected || !sendCam || bmp == null || bmp.isRecycled()) return;
        long now = System.currentTimeMillis();
        if (now - lastCamMs < 55L) return;
        lastCamMs = now;
        DataOutputStream out = txOut;
        if (out == null) return;
        try {
            Bitmap scaled = bmp;
            boolean created = false;
            int w = bmp.getWidth(), h = bmp.getHeight();
            if (w > 320) {
                int nw = 320;
                int nh = Math.max(2, Math.round(h * (nw / (float) w)));
                scaled = Bitmap.createScaledBitmap(bmp, nw, nh, false);
                created = true;
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream(16384);
            scaled.compress(Bitmap.CompressFormat.JPEG, 58, baos);
            if (created) scaled.recycle();
            byte[] jpeg = baos.toByteArray();
            synchronized (txLock) {
                DataOutputStream o2 = txOut;
                if (o2 == null) return;
                o2.writeByte(PKT_CAM);
                o2.writeInt(jpeg.length);
                o2.write(jpeg);
                o2.flush();
            }
        } catch (Throwable t) {
            closeSocket();
        }
    }

    public void sendMeta(int targetW, int targetH, boolean stereo, float fovDeg) {
        if (!active || !connected) return;
        DataOutputStream out = txOut;
        if (out == null) return;
        try {
            String json = String.format(Locale.US,
                    "{\"w\":%d,\"h\":%d,\"stereo\":%s,\"fov\":%.1f}",
                    targetW, targetH, stereo ? "true" : "false", fovDeg);
            byte[] b = json.getBytes("UTF-8");
            synchronized (txLock) {
                DataOutputStream o2 = txOut;
                if (o2 == null) return;
                o2.writeByte(PKT_META);
                o2.writeInt(b.length);
                o2.write(b);
                o2.flush();
            }
        } catch (Throwable ignored) { }
    }

    private void startClientDiscovery() {
        if (discThread != null) return;
        discThread = new Thread(() -> {
            DatagramSocket ds = null;
            try {
                ds = new DatagramSocket(PC_DISCOVERY_PORT);
                ds.setReuseAddress(true);
                ds.setSoTimeout(1500);
                byte[] buf = new byte[256];
                while (!stopReq && active && !hostMode) {
                    try {
                        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                        ds.receive(pkt);
                        String msg = new String(pkt.getData(), 0, pkt.getLength(), "UTF-8").trim();
                        if (msg.startsWith("POCKETVR_PC:")) {
                            String[] parts = msg.split(":");
                            if (parts.length >= 2) {
                                int p = DEFAULT_PORT;
                                try { p = Integer.parseInt(parts[1]); } catch (Throwable ignored) { }
                                port = p;
                                discoveredHost = pkt.getAddress().getHostAddress();
                                discoveredName = parts.length >= 3 ? parts[2] : discoveredHost;
                            }
                        }
                    } catch (java.net.SocketTimeoutException ignored) { }
                }
            } catch (Throwable ignored) {
            } finally {
                if (ds != null) try { ds.close(); } catch (Throwable ignored) { }
            }
        }, "NvPcLink-ClientDisc");
        discThread.setDaemon(true);
        discThread.start();
    }

    private void startHostBeacon() {
        if (discThread != null) return;
        discThread = new Thread(() -> {
            DatagramSocket ds = null;
            try {
                ds = new DatagramSocket();
                ds.setBroadcast(true);
                while (!stopReq && active && hostMode) {
                    String ip = detectLocalIp();
                    if (!ip.isEmpty()) {
                        localIp = ip;
                        byte[] msg = ("POCKETVR_PHONE:" + port + ":" + ip).getBytes("UTF-8");
                        try {
                            ds.send(new DatagramPacket(msg, msg.length,
                                    InetAddress.getByName("255.255.255.255"), PHONE_HOST_DISCOVERY_PORT));
                        } catch (Throwable ignored) { }
                    }
                    sleepQuiet(1000);
                }
            } catch (Throwable ignored) {
            } finally {
                if (ds != null) try { ds.close(); } catch (Throwable ignored) { }
            }
        }, "NvPcLink-HostBeacon");
        discThread.setDaemon(true);
        discThread.start();
    }

    private void netLoop() {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        byte[] rxBuf = new byte[256 * 1024];

        while (!stopReq && active) {
            Socket s = null;
            try {
                if (hostMode) {
                    if (serverSock == null || serverSock.isClosed()) {
                        ServerSocket ss = new ServerSocket();
                        ss.setReuseAddress(true);
                        ss.bind(new InetSocketAddress(port));
                        ss.setSoTimeout(1500);
                        serverSock = ss;
                    }
                    status = "LAN Host รอเครื่องประมวลผลเชื่อมมาที่ " + hostEndpoint();
                    try {
                        s = serverSock.accept();
                    } catch (java.net.SocketTimeoutException e) {
                        continue;
                    }
                    peerAddr = s.getInetAddress() != null ? s.getInetAddress().getHostAddress() : "LAN";
                } else {
                    String host = targetHost();
                    if (host == null || host.isEmpty()) {
                        status = "รอสัญญาณคอม (เปิด run_pc_server.bat หรือเลือก USB)";
                        sleepQuiet(500);
                        continue;
                    }
                    status = "กำลังเชื่อม " + host + ":" + port + "...";
                    s = new Socket();
                    s.connect(new InetSocketAddress(host, port), 2500);
                    peerAddr = useUsb ? "USB" : (discoveredName.isEmpty() ? host : discoveredName);
                }

                s.setTcpNoDelay(true);
                s.setSoTimeout(4000);
                sock = s;
                txOut = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 32768));
                DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 65536));
                connected = true;
                status = (hostMode ? "LAN Host เชื่อม " : "PC ") + peerAddr + " แล้ว";
                sendMeta(960, 540, false, 80f);

                long fpsT0 = System.currentTimeMillis();
                int fpsCnt = 0;
                long prevFrameMs = fpsT0;

                while (!stopReq && active && connected) {
                    int type = in.readUnsignedByte();
                    int len = in.readInt();
                    if (len <= 0 || len > 4 * 1024 * 1024) break;
                    if (rxBuf.length < len) rxBuf = new byte[Math.max(len, rxBuf.length * 2)];
                    in.readFully(rxBuf, 0, len);
                    if (type == PKT_FRAME) {
                        Bitmap bmp = BitmapFactory.decodeByteArray(rxBuf, 0, len, opts);
                        if (bmp != null) {
                            rxW = bmp.getWidth();
                            rxH = bmp.getHeight();
                            synchronized (frameLock) {
                                Bitmap old = latestFrame;
                                latestFrame = bmp;
                                frameSeq++;
                                if (old != null && old != bmp) {
                                    try { old.recycle(); } catch (Throwable ignored) { }
                                }
                            }
                            long now = System.currentTimeMillis();
                            pingMs = pingMs <= 0f ? (now - prevFrameMs) : pingMs * 0.85f + (now - prevFrameMs) * 0.15f;
                            prevFrameMs = now;
                            fpsCnt++;
                            if (now - fpsT0 >= 1000L) {
                                rxFps = fpsCnt * 1000f / (now - fpsT0);
                                fpsCnt = 0;
                                fpsT0 = now;
                                status = String.format(Locale.US,
                                        "%s %s | %.0f fps | %dx%d | %.0f ms",
                                        hostMode ? "LAN Host" : "PC", peerAddr, rxFps, rxW, rxH, pingMs);
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                if (active) {
                    status = hostMode
                            ? ("เครื่องประมวลผลหลุด รอเชื่อมใหม่ที่ " + hostEndpoint())
                            : ("หลุดจาก " + peerAddr + " (กำลังเชื่อมใหม่...)");
                }
            } finally {
                connected = false;
                txOut = null;
                closeSocket();
                if (s != null) try { s.close(); } catch (Throwable ignored) { }
            }
            if (active && !stopReq) sleepQuiet(600);
        }
        closeServerSocket();
    }

    private void closeSocket() {
        Socket s = sock;
        sock = null;
        txOut = null;
        connected = false;
        if (s != null) try { s.close(); } catch (Throwable ignored) { }
    }

    private void closeServerSocket() {
        ServerSocket ss = serverSock;
        serverSock = null;
        if (ss != null) try { ss.close(); } catch (Throwable ignored) { }
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }
}
