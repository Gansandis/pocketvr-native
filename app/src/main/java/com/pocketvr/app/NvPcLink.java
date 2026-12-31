package com.pocketvr.app;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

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
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

/**
 * Unified PC/LAN Offload VR Streaming engine (PocketVR <-> Compute Worker).
 *
 * v4.2.1-fix:
 *   - Dedicated background TX thread (txThread) so sendPose() called from SensorEventListener
 *     (main UI thread) never throws NetworkOnMainThreadException and never kills the socket.
 *   - Latest-frame-only non-blocking TX queue (drops stale frames, zero lag accumulation).
 *   - Broadcasts LAN Host beacon on both 255.255.255.255 and subnet broadcast (Hotspot friendly).
 */
public final class NvPcLink {
    public static final int DEFAULT_PORT = 9876;
    public static final int PC_DISCOVERY_PORT = 9877;
    public static final int PHONE_HOST_DISCOVERY_PORT = 9878;

    private static final byte PKT_POSE = 0x01;
    private static final byte PKT_CAM = 0x02;
    private static final byte PKT_META = 0x03;
    private static final byte PKT_MOUSE = 0x04;
    private static final byte PKT_FRAME = 0x10;
    private static final byte PKT_OVERLAY = 0x11;
    private static final byte PKT_HANDS = 0x12;
    private static final byte PKT_DESKTOP = 0x13;
    private static final byte PKT_AUDIO = 0x14;
    private static final byte PKT_HANDMASK = 0x15;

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
    public volatile boolean frameIsOverlay = false;
    public volatile String status = "ปิด";

    private volatile Bitmap latestFrame = null;
    private volatile int frameSeq = 0;
    private volatile long lastFrameMs = 0L;
    private final Object frameLock = new Object();

    private volatile Bitmap latestDesktop = null;
    private volatile int desktopSeq = 0;
    private final Object desktopLock = new Object();

    private volatile float[] pcHands = null;
    private volatile long pcHandsMs = 0L;
    private volatile Bitmap latestHandMask = null;
    private volatile int handMaskSeq = 0;
    private volatile long handMaskMs = 0L;
    private final Object handMaskLock = new Object();
    private volatile long lastAudioMs = 0L;
    private AudioTrack audioTrack = null;
    private final Object audioLock = new Object();

    private final Object txQueueLock = new Object();
    private final float[] pendingPose = new float[16];
    private float pendingPoseSec = 0f;
    private boolean hasPendingPose = false;
    private byte[] pendingCamJpeg = null;
    private byte[] pendingMetaBytes = null;
    private boolean hasPendingMouse = false;
    private float pendingMouseX = 0f, pendingMouseY = 0f;
    private boolean pendingMouseDown = false;
    private final byte[] mouseBuf = new byte[9];
    private final ByteBuffer mouseBb = ByteBuffer.wrap(mouseBuf).order(ByteOrder.BIG_ENDIAN);

    private volatile DataOutputStream txOut = null;
    private volatile Socket sock = null;
    private volatile ServerSocket serverSock = null;
    private volatile boolean stopReq = false;

    private Thread netThread = null;
    private Thread txThread = null;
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
        txThread = new Thread(this::txLoop, "NvPcLink-Tx");
        txThread.setDaemon(true);
        txThread.start();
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
        synchronized (txQueueLock) {
            hasPendingPose = false;
            pendingCamJpeg = null;
            pendingMetaBytes = null;
            txQueueLock.notifyAll();
        }
        if (discThread != null) { discThread.interrupt(); discThread = null; }
        if (txThread != null) { txThread.interrupt(); txThread = null; }
        if (netThread != null) { netThread.interrupt(); netThread = null; }
        synchronized (frameLock) {
            if (latestFrame != null) {
                try { latestFrame.recycle(); } catch (Throwable ignored) { }
                latestFrame = null;
            }
            lastFrameMs = 0L;
            frameSeq++;
        }
        synchronized (desktopLock) {
            if (latestDesktop != null) { try { latestDesktop.recycle(); } catch (Throwable ignored) { } latestDesktop = null; }
            desktopSeq++;
        }
        pcHands = null; pcHandsMs = 0L;
        rxFps = 0f;
        status = "ปิด";
    }

    public boolean hasFrame() {
        if (!active || latestFrame == null) return false;
        if (connected) return true;
        // Hold last rendered frame briefly during micro-reconnects to prevent screen flicker
        return (System.currentTimeMillis() - lastFrameMs) < 1200L;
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

    public boolean hasDesktop() {
        return active && latestDesktop != null;
    }

    public int getDesktopSeq() {
        return desktopSeq;
    }

    public Bitmap copyLatestDesktop() {
        synchronized (desktopLock) {
            if (latestDesktop == null || latestDesktop.isRecycled()) return null;
            try {
                return latestDesktop.copy(Bitmap.Config.ARGB_8888, false);
            } catch (Throwable t) {
                return null;
            }
        }
    }

    public boolean hasPcHands() {
        return active && connected && pcHands != null && (System.currentTimeMillis() - pcHandsMs) < 1500L;
    }

    public float[] getPcHands() {
        return pcHands;
    }

    public void sendMouse(float nx, float ny, boolean down) {
        if (!active || !connected) return;
        synchronized (txQueueLock) {
            pendingMouseX = Math.max(0f, Math.min(1f, nx));
            pendingMouseY = Math.max(0f, Math.min(1f, ny));
            pendingMouseDown = down;
            hasPendingMouse = true;
            txQueueLock.notify();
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

    /** Safe to call from Main UI / Sensor thread — never performs socket I/O directly. */
    public void sendPose(float[] rot16) {
        if (!active || !connected || rot16 == null || rot16.length < 16) return;
        long now = System.currentTimeMillis();
        if (now - lastPoseMs < 14L) return;
        lastPoseMs = now;
        synchronized (txQueueLock) {
            System.arraycopy(rot16, 0, pendingPose, 0, 16);
            pendingPoseSec = (now & 0xFFFFFFL) / 1000f;
            hasPendingPose = true;
            txQueueLock.notify();
        }
    }

    /** Compresses JPEG on caller background thread and hands off latest frame to txThread. */
    public void sendCameraBitmap(Bitmap bmp) {
        if (!active || !connected || !sendCam || bmp == null || bmp.isRecycled()) return;
        long now = System.currentTimeMillis();
        if (now - lastCamMs < 55L) return;
        lastCamMs = now;
        try {
            Bitmap scaled = bmp;
            boolean created = false;
            int w = bmp.getWidth(), h = bmp.getHeight();
            if (w > 640) {
                int nw = 640;
                int nh = Math.max(2, Math.round(h * (nw / (float) w)));
                scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true);
                created = true;
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream(16384);
            scaled.compress(Bitmap.CompressFormat.JPEG, 80, baos);
            if (created) scaled.recycle();
            byte[] jpeg = baos.toByteArray();
            synchronized (txQueueLock) {
                pendingCamJpeg = jpeg;
                txQueueLock.notify();
            }
        } catch (Throwable ignored) { }
    }

    public void sendMeta(int targetW, int targetH, boolean stereo, float fovDeg) {
        if (!active || !connected) return;
        try {
            String json = String.format(Locale.US,
                    "{\"w\":%d,\"h\":%d,\"stereo\":%s,\"fov\":%.1f}",
                    targetW, targetH, stereo ? "true" : "false", fovDeg);
            byte[] b = json.getBytes("UTF-8");
            synchronized (txQueueLock) {
                pendingMetaBytes = b;
                txQueueLock.notify();
            }
        } catch (Throwable ignored) { }
    }

    private void txLoop() {
        float[] localPose = new float[16];
        while (!stopReq && active) {
            byte[] meta = null;
            boolean sendPoseNow = false;
            float poseSec = 0f;
            byte[] cam = null;
            boolean sendMouseNow = false;
            float mx = 0f, my = 0f;
            boolean mdown = false;

            synchronized (txQueueLock) {
                while (!stopReq && active && (!connected || txOut == null || (!hasPendingPose && pendingCamJpeg == null && pendingMetaBytes == null && !hasPendingMouse))) {
                    try {
                        txQueueLock.wait(200L);
                    } catch (InterruptedException e) {
                        if (stopReq || !active) return;
                    }
                }
                if (stopReq || !active) return;
                if (pendingMetaBytes != null) {
                    meta = pendingMetaBytes;
                    pendingMetaBytes = null;
                }
                if (hasPendingPose) {
                    System.arraycopy(pendingPose, 0, localPose, 0, 16);
                    poseSec = pendingPoseSec;
                    hasPendingPose = false;
                    sendPoseNow = true;
                }
                if (pendingCamJpeg != null) {
                    cam = pendingCamJpeg;
                    pendingCamJpeg = null;
                }
                if (hasPendingMouse) {
                    mx = pendingMouseX; my = pendingMouseY; mdown = pendingMouseDown;
                    hasPendingMouse = false;
                    sendMouseNow = true;
                }
            }

            DataOutputStream out = txOut;
            if (out == null || !connected) continue;
            try {
                if (meta != null) {
                    out.writeByte(PKT_META);
                    out.writeInt(meta.length);
                    out.write(meta);
                }
                if (sendPoseNow) {
                    poseBb.clear();
                    for (int i = 0; i < 16; i++) poseBb.putFloat(localPose[i]);
                    poseBb.putFloat(poseSec);
                    out.writeByte(PKT_POSE);
                    out.writeInt(68);
                    out.write(poseBuf, 0, 68);
                }
                if (cam != null) {
                    out.writeByte(PKT_CAM);
                    out.writeInt(cam.length);
                    out.write(cam);
                }
                if (sendMouseNow) {
                    mouseBb.clear();
                    mouseBb.putFloat(mx);
                    mouseBb.putFloat(my);
                    mouseBb.put((byte) (mdown ? 1 : 0));
                    out.writeByte(PKT_MOUSE);
                    out.writeInt(9);
                    out.write(mouseBuf, 0, 9);
                }
                out.flush();
            } catch (Throwable t) {
                if (txOut == out) closeSocket();
            }
        }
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
                        // Also send to subnet broadcast addresses (helps Mobile Hotspot)
                        try {
                            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
                            while (ifaces != null && ifaces.hasMoreElements()) {
                                NetworkInterface ni = ifaces.nextElement();
                                if (!ni.isUp() || ni.isLoopback()) continue;
                                List<InterfaceAddress> list = ni.getInterfaceAddresses();
                                for (InterfaceAddress ia : list) {
                                    InetAddress bcast = ia.getBroadcast();
                                    if (bcast != null) {
                                        try {
                                            ds.send(new DatagramPacket(msg, msg.length, bcast, PHONE_HOST_DISCOVERY_PORT));
                                        } catch (Throwable ignored) { }
                                    }
                                }
                            }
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

    /** Zero-copy fast blit of latest PC desktop directly onto caller Canvas (no 2MB Bitmap copy/GC!) */
    public boolean drawLatestDesktop(Canvas cv, RectF dst, Paint p) {
        synchronized (desktopLock) {
            if (latestDesktop == null || latestDesktop.isRecycled()) return false;
            cv.drawBitmap(latestDesktop, null, dst, p);
            return true;
        }
    }

    private void netLoop() {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        BitmapFactory.Options deskOpts = new BitmapFactory.Options();
        deskOpts.inPreferredConfig = Bitmap.Config.RGB_565;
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
                s.setKeepAlive(true);
                s.setSoTimeout(8000);
                sock = s;
                txOut = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 32768));
                DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 65536));
                connected = true;
                status = (hostMode ? "LAN Host เชื่อม " : "PC ") + peerAddr + " แล้ว";
                sendMeta(1600, 900, false, 80f);

                long fpsT0 = System.currentTimeMillis();
                int fpsCnt = 0;
                long prevFrameMs = fpsT0;

                while (!stopReq && active && connected) {
                    int type = in.readUnsignedByte();
                    int len = in.readInt();
                    if (len <= 0 || len > 4 * 1024 * 1024) break;
                    if (rxBuf.length < len) rxBuf = new byte[Math.max(len, rxBuf.length * 2)];
                    in.readFully(rxBuf, 0, len);
                    if (type == PKT_DESKTOP) {
                        Bitmap bmp = BitmapFactory.decodeByteArray(rxBuf, 0, len, deskOpts);
                        if (bmp != null) {
                            long now = System.currentTimeMillis();
                            rxW = bmp.getWidth();
                            rxH = bmp.getHeight();
                            // Clear full-screen override so native 60fps 3D scene & NvPcDesktop render smoothly
                            synchronized (frameLock) {
                                if (latestFrame != null) { try { latestFrame.recycle(); } catch (Throwable ignored) { } latestFrame = null; }
                                lastFrameMs = 0L;
                            }
                            synchronized (desktopLock) {
                                Bitmap old = latestDesktop;
                                latestDesktop = bmp;
                                desktopSeq++;
                                if (old != null && old != bmp) { try { old.recycle(); } catch (Throwable ignored) { } }
                            }
                            pingMs = pingMs <= 0f ? (now - prevFrameMs) : pingMs * 0.85f + (now - prevFrameMs) * 0.15f;
                            prevFrameMs = now;
                            fpsCnt++;
                            if (now - fpsT0 >= 1000L) {
                                rxFps = fpsCnt * 1000f / (now - fpsT0);
                                fpsCnt = 0;
                                fpsT0 = now;
                                status = String.format(Locale.US,
                                        "%s %s | %.0f fps | %dx%d | %.0f ms%s",
                                        hostMode ? "LAN Host" : "PC", peerAddr, rxFps, rxW, rxH, pingMs,
                                        (hasPcHands() ? " | Hands" : "") + (hasHandMask() ? " | AI-Mask" : "") + (hasAudio() ? " | Audio" : ""));
                            }
                        }
                    } else if (type == PKT_AUDIO && len > 0) {
                        playAudioPcm(rxBuf, len);
                    } else if (type == PKT_HANDMASK && len > 0) {
                        Bitmap mb = BitmapFactory.decodeByteArray(rxBuf, 0, len, opts);
                        if (mb != null) {
                            synchronized (handMaskLock) {
                                Bitmap old = latestHandMask;
                                latestHandMask = mb;
                                handMaskSeq++;
                                handMaskMs = System.currentTimeMillis();
                                if (old != null && old != mb) { try { old.recycle(); } catch (Throwable ignored) { } }
                            }
                        }
                    } else if (type == PKT_HANDS && len >= 4 && (len % 4) == 0) {
                        int nf = len / 4;
                        if (nf >= 1 && nf <= 130) {
                            float[] arr = new float[nf];
                            ByteBuffer.wrap(rxBuf, 0, len).order(ByteOrder.BIG_ENDIAN).asFloatBuffer().get(arr);
                            pcHands = arr;
                            pcHandsMs = System.currentTimeMillis();
                        }
                    } else if (type == PKT_FRAME || type == PKT_OVERLAY) {
                        boolean isOv = (type == PKT_OVERLAY);
                        Bitmap bmp = BitmapFactory.decodeByteArray(rxBuf, 0, len, opts);
                        if (bmp != null) {
                            long now = System.currentTimeMillis();
                            rxW = bmp.getWidth();
                            rxH = bmp.getHeight();
                            synchronized (frameLock) {
                                Bitmap old = latestFrame;
                                latestFrame = bmp;
                                frameIsOverlay = isOv;
                                lastFrameMs = now;
                                frameSeq++;
                                if (old != null && old != bmp) {
                                    try { old.recycle(); } catch (Throwable ignored) { }
                                }
                            }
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
                releaseAudioTrack();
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

    public boolean hasHandMask() {
        return connected && latestHandMask != null && (System.currentTimeMillis() - handMaskMs) < 1200L;
    }

    public int getHandMaskSeq() {
        return handMaskSeq;
    }

    public boolean uploadHandMaskToBoundTex() {
        synchronized (handMaskLock) {
            if (latestHandMask == null || latestHandMask.isRecycled()) return false;
            android.opengl.GLUtils.texImage2D(android.opengl.GLES20.GL_TEXTURE_2D, 0, latestHandMask, 0);
            return true;
        }
    }

    public boolean hasAudio() {
        return connected && (System.currentTimeMillis() - lastAudioMs) < 2000L;
    }

    private void playAudioPcm(byte[] pcm, int len) {
        synchronized (audioLock) {
            try {
                if (audioTrack == null) {
                    int sr = 44100;
                    int minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
                    int bufSize = Math.max(minBuf * 2, 16384);
                    AudioAttributes attrs = new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build();
                    AudioFormat fmt = new AudioFormat.Builder()
                            .setSampleRate(sr)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build();
                    audioTrack = new AudioTrack.Builder()
                            .setAudioAttributes(attrs)
                            .setAudioFormat(fmt)
                            .setBufferSizeInBytes(bufSize)
                            .setTransferMode(AudioTrack.MODE_STREAM)
                            .build();
                    audioTrack.play();
                }
                audioTrack.write(pcm, 0, len, AudioTrack.WRITE_NON_BLOCKING);
                lastAudioMs = System.currentTimeMillis();
            } catch (Throwable ignored) {
                releaseAudioTrack();
            }
        }
    }

    private void releaseAudioTrack() {
        synchronized (audioLock) {
            AudioTrack at = audioTrack;
            audioTrack = null;
            if (at != null) {
                try { at.pause(); } catch (Throwable ignored) { }
                try { at.flush(); } catch (Throwable ignored) { }
                try { at.release(); } catch (Throwable ignored) { }
            }
        }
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
