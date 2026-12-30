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
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * PC Offload VR Streaming client (PocketVR <-> PC Server).
 *
 * Protocol (TCP port 9876, big-endian framing: [1-byte type][4-byte length][payload]):
 *   Phone -> PC:
 *     0x01 POSE : 16 floats (4x4 rotation matrix) + 1 float (timestamp sec) = 68 bytes
 *     0x02 CAM  : JPEG bytes of rear camera frame (for PC passthrough / hand tracking)
 *     0x03 META : UTF-8 JSON with target stream settings
 *   PC -> Phone:
 *     0x10 FRAME: JPEG bytes of PC-rendered VR frame
 *
 * Auto-discovery (UDP broadcast port 9877):
 *   PC broadcasts "POCKETVR_PC:<port>:<hostname>" every second so the phone finds it on LAN
 *   without typing an IP. Set host = "127.0.0.1" for USB tethering via `adb reverse tcp:9876 tcp:9876`.
 */
public final class NvPcLink {
    public static final int DEFAULT_PORT = 9876;
    public static final int DISCOVERY_PORT = 9877;

    private static final byte PKT_POSE = 0x01;
    private static final byte PKT_CAM = 0x02;
    private static final byte PKT_META = 0x03;
    private static final byte PKT_FRAME = 0x10;

    public volatile boolean active = false;
    public volatile boolean sendCam = true;
    public volatile boolean useUsb = false;                 // true -> force 127.0.0.1 (adb reverse)
    public volatile String manualHost = "";                 // optional manual IP override
    public volatile String discoveredHost = "";
    public volatile String discoveredName = "";
    public volatile int port = DEFAULT_PORT;

    public volatile boolean connected = false;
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
    private volatile boolean stopReq = false;

    private Thread netThread = null;
    private Thread discThread = null;
    private long lastPoseMs = 0L;
    private long lastCamMs = 0L;
    private final byte[] poseBuf = new byte[68];
    private final ByteBuffer poseBb = ByteBuffer.wrap(poseBuf).order(ByteOrder.BIG_ENDIAN);

    public synchronized void start() {
        if (active) return;
        active = true;
        stopReq = false;
        status = "กำลังค้นหาคอม...";
        startDiscovery();
        netThread = new Thread(this::netLoop, "NvPcLink-Net");
        netThread.setDaemon(true);
        netThread.start();
    }

    public synchronized void stop() {
        active = false;
        stopReq = true;
        connected = false;
        closeSocket();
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

    /** Copies/borrows the latest decoded PC frame safely for GL texture upload. */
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

    /** Called from sensor thread (~60 Hz throttled) to send 4x4 head rotation matrix to PC. */
    public void sendPose(float[] rot16) {
        if (!active || !connected || rot16 == null || rot16.length < 16) return;
        long now = System.currentTimeMillis();
        if (now - lastPoseMs < 14L) return;                 // ~70 Hz max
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

    /** Called from NvCam thread (~15-20 Hz) to send a lightweight JPEG camera frame to PC. */
    public void sendCameraBitmap(Bitmap bmp) {
        if (!active || !connected || !sendCam || bmp == null || bmp.isRecycled()) return;
        long now = System.currentTimeMillis();
        if (now - lastCamMs < 55L) return;                  // ~18 fps cap to keep latency low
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
            String json = String.format(java.util.Locale.US,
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

    private void startDiscovery() {
        if (discThread != null) return;
        discThread = new Thread(() -> {
            DatagramSocket ds = null;
            try {
                ds = new DatagramSocket(DISCOVERY_PORT);
                ds.setReuseAddress(true);
                ds.setSoTimeout(1500);
                byte[] buf = new byte[256];
                while (!stopReq && active) {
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
        }, "NvPcLink-Disc");
        discThread.setDaemon(true);
        discThread.start();
    }

    private void netLoop() {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        byte[] rxBuf = new byte[256 * 1024];

        while (!stopReq && active) {
            String host = targetHost();
            if (host == null || host.isEmpty()) {
                status = "รอสัญญาณคอม (เปิด pocketvr_pc_server.py บนคอม หรือเลือก USB)";
                sleepQuiet(500);
                continue;
            }
            Socket s = null;
            try {
                status = "กำลังเชื่อม " + host + ":" + port + "...";
                s = new Socket();
                s.connect(new InetSocketAddress(host, port), 2500);
                s.setTcpNoDelay(true);
                s.setSoTimeout(4000);
                sock = s;
                txOut = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 32768));
                DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 65536));
                connected = true;
                status = "เชื่อมต่อ " + (discoveredName.isEmpty() ? host : discoveredName) + " แล้ว";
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
                                status = String.format(java.util.Locale.US,
                                        "PC %s | %.0f fps | %dx%d | %.0f ms",
                                        useUsb ? "USB" : host, rxFps, rxW, rxH, pingMs);
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                if (active) status = "หลุดจาก " + host + " (กำลังเชื่อมใหม่...)";
            } finally {
                connected = false;
                txOut = null;
                closeSocket();
                if (s != null) try { s.close(); } catch (Throwable ignored) { }
            }
            if (active && !stopReq) sleepQuiet(1000);
        }
    }

    private void closeSocket() {
        Socket s = sock;
        sock = null;
        txOut = null;
        connected = false;
        if (s != null) try { s.close(); } catch (Throwable ignored) { }
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }
}
