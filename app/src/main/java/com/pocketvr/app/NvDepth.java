package com.pocketvr.app;

import org.tensorflow.lite.Interpreter;
import org.tensorflow.lite.gpu.GpuDelegate;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * EXPERIMENTAL depth from the camera picture (v3.274), no ARCore, no depth sensor.
 * A small depth network (MiDaS v2.1 small, 256 x 256) gives, for every pixel, a RELATIVE inverse depth (bigger = nearer; the scale and the offset are unknown).
 * The scale is taken from the user's own hand: the length of the palm in the picture tells how far the hand is (the real palm is about 10 cm), the depth value at the
 * palm is then set to that distance: Z = k / d. It is a rough measure (the hand is seen at an angle, the offset of the network's output is not known), good for
 * "this wall is about 3 m away, that table 1 m", not for a ruler. Without a hand in view the last scale is kept.
 * The network runs on its own thread, at most about twice a second, so it does not slow the hand model.
 */
public class NvDepth {
    public interface Source { int count(); InputStream open(int i) throws IOException; }

    public static final int N = 256;
    public volatile boolean on = false;
    public volatile boolean slow = false;           // set by the renderer while the screen is slower than 45 fps
    public volatile float opacity = 0.6f;
    public volatile String status = "";
    public volatile Source source;
    /** the picture for the screen: 256 x 256 bytes, bright = near (the renderer uploads it when texSeq changes) */
    public volatile byte[] tex;
    public volatile int texSeq = 0;
    public volatile float zNear = 0.15f, zFar = 6f;
    public volatile boolean metric = false;           // true once the scale is known from a hand
    // results in metres (when metric)
    public volatile float zc, zl, zr, zt, zb, zmin, roomW;
    public volatile float inferMs = 0;
    public volatile String mode = "";

    private final ExecutorService ex = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "nv-depth"); t.setPriority(Thread.NORM_PRIORITY - 1); return t; });
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private long lastRun = 0;
    private Interpreter it;
    private GpuDelegate gpu;
    private boolean failed = false;
    private volatile long penalty = 0;
    private ByteBuffer in;
    private final float[][][][] out = new float[1][N][N][1];
    private final float[] d = new float[N * N], ds = new float[N * N], zbuf = new float[N * N];
    private boolean haveDs = false;
    private float k = 0f; private int kBad = 0;
    private float handZ = 0f;
    private final int[] snap = new int[640 * 360];
    private int sw, sh;
    private final float[] hand = new float[63];
    private boolean handOk = false;
    private float hFovS = 1.15f;
    private long capNsS = 0;
    private String gpuWhy = "";
    /** System.nanoTime() of the camera picture the newest depth map was computed from (the screen turns the map with the head by the turn since then) */
    public volatile long texCapNs = 0;

    /** called from the camera thread with the colour picture given to the hand model (ARGB ints) and the newest hand result */
    public void offer(int[] px, int w, int h, float[] res, float hFov, long nowMs) {
        if (!on || failed || px == null || w * h > snap.length) return;
        // v3.276: the video showed 1.3 s per picture on the processor and the hand model slowing down (150 -> 200 ms) while it ran: so it only works about 40 % of the time, and hardly at all while the screen is below 45 fps
        long gap = penalty + (slow ? 4000L : Math.max(250L, (long) (inferMs * 1.5f)));
        if (nowMs - lastRun < gap || !busy.compareAndSet(false, true)) return;
        lastRun = nowMs;
        System.arraycopy(px, 0, snap, 0, w * h);
        sw = w; sh = h; hFovS = hFov; capNsS = nowMs * 1000000L;
        handOk = res != null && res.length >= 64 && res[0] >= 1;
        if (handOk) { System.arraycopy(res, 1, hand, 0, 63); }
        ex.execute(() -> {
            try { run(); penalty = 0; } catch (Throwable t) { status = "ความลึก: ผิดพลาด " + t; if (it == null) penalty = 20000L; else failed = true; }    // could not load (no network, ...): try again in 20 s
            finally { busy.set(false); }
        });
    }

    private void open() throws Exception {
        Source s = source;
        ByteBuffer mb;
        if (s != null && s.count() > 0) {                      // the model was put into the app in pieces (assets/depth)
            long total = 0; byte[][] parts = new byte[s.count()][];
            for (int i = 0; i < parts.length; i++) {
                try (InputStream is = s.open(i)) {
                    java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(20 << 20);
                    byte[] b = new byte[1 << 16]; int n;
                    while ((n = is.read(b)) > 0) bo.write(b, 0, n);
                    parts[i] = bo.toByteArray(); total += parts[i].length;
                }
            }
            mb = ByteBuffer.allocateDirect((int) total).order(ByteOrder.nativeOrder());
            for (byte[] p : parts) mb.put(p);
            mb.rewind();
        } else {                                               // otherwise it is downloaded once (66 MB) and kept on the phone
            java.io.File mf = modelFile;
            if (mf == null) throw new IOException("ไม่มีที่เก็บโมเดล");
            if (!mf.exists() || mf.length() < 60_000_000L) download(mf);
            try (java.io.FileInputStream fi = new java.io.FileInputStream(mf); java.nio.channels.FileChannel ch = fi.getChannel()) {
                mb = ByteBuffer.allocateDirect((int) ch.size()).order(ByteOrder.nativeOrder());
                while (mb.hasRemaining() && ch.read(mb) > 0) { }
                mb.rewind();
            }
        }
        in = ByteBuffer.allocateDirect(N * N * 3 * 4).order(ByteOrder.nativeOrder());
        // first the graphics chip; if that does not start or gives rubbish, the processor
        try {
            Interpreter.Options o = new Interpreter.Options();
            gpu = new GpuDelegate();
            o.addDelegate(gpu);
            it = new Interpreter(mb, o);
            infer();
            if (!validOut()) throw new IllegalStateException("gpu output");
            mode = "GPU";
        } catch (Throwable t) {
            try { if (it != null) it.close(); } catch (Throwable ignored) { }
            try { if (gpu != null) gpu.close(); } catch (Throwable ignored) { }
            it = null; gpu = null;
            String why = String.valueOf(t.getMessage()); if (why.length() > 70) why = why.substring(0, 70);
            gpuWhy = t.getClass().getSimpleName() + " " + why.replace('\n', ' ');
            Interpreter.Options o = new Interpreter.Options();
            o.setNumThreads(2);                                // two, not four: the hand model and the camera need the other cores
            it = new Interpreter(mb, o);
            infer();
            mode = "CPU (GPU ไม่ติด: " + gpuWhy + ")";
        }
    }

    public volatile java.io.File modelFile;
    public static final String URL = "https://github.com/isl-org/MiDaS/releases/download/v2_1/model_opt.tflite";

    private void download(java.io.File dst) throws IOException {
        java.io.File tmp = new java.io.File(dst.getPath() + ".part");
        String u = URL;
        java.net.HttpURLConnection c = null;
        for (int hop = 0; hop < 6; hop++) {                    // GitHub answers with a redirect to its file server
            c = (java.net.HttpURLConnection) new java.net.URL(u).openConnection();
            c.setInstanceFollowRedirects(false); c.setConnectTimeout(15000); c.setReadTimeout(30000);
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) { u = c.getHeaderField("Location"); c.disconnect(); continue; }
            if (code != 200) throw new IOException("โหลดโมเดลไม่ได้ (HTTP " + code + ")");
            break;
        }
        long len = c.getContentLengthLong(), got = 0, lastShow = 0;
        try (InputStream is = c.getInputStream(); java.io.FileOutputStream fo = new java.io.FileOutputStream(tmp)) {
            byte[] b = new byte[1 << 16]; int n;
            while ((n = is.read(b)) > 0) {
                fo.write(b, 0, n); got += n;
                long t = System.currentTimeMillis();
                if (t - lastShow > 500) { lastShow = t; status = String.format(java.util.Locale.US, "ความลึก: กำลังโหลดโมเดล (ครั้งเดียว) %.0f / %.0f MB", got / 1e6, len / 1e6); }
            }
        } finally { c.disconnect(); }
        if (got < 60_000_000L) { tmp.delete(); throw new IOException("ไฟล์โมเดลไม่ครบ (" + got + " ไบต์)"); }
        if (!tmp.renameTo(dst)) throw new IOException("เก็บไฟล์โมเดลไม่ได้");
    }

    private boolean validOut() {
        float mn = 1e30f, mx = -1e30f;
        for (int y = 0; y < N; y += 8) for (int x = 0; x < N; x += 8) { float v = out[0][y][x][0]; if (Float.isNaN(v) || Float.isInfinite(v)) return false; mn = Math.min(mn, v); mx = Math.max(mx, v); }
        return mx - mn > 1e-3f;
    }

    private void infer() {
        it.run(in, out);
    }

    private void run() throws Exception {
        if (it == null) { status = "ความลึก: กำลังโหลดโมเดล…"; open(); }
        long t0 = System.nanoTime();
        // picture -> 256 x 256 (bilinear), normalised the way the network was trained
        in.rewind();
        final float[] mean = {0.485f, 0.456f, 0.406f}, std = {0.229f, 0.224f, 0.225f};
        for (int y = 0; y < N; y++) {
            float fy = (y + 0.5f) * sh / N - 0.5f; int y0 = Math.max(0, Math.min(sh - 1, (int) Math.floor(fy))), y1 = Math.min(sh - 1, y0 + 1); float wy = Math.max(0f, Math.min(1f, fy - y0));
            for (int x = 0; x < N; x++) {
                float fx = (x + 0.5f) * sw / N - 0.5f; int x0 = Math.max(0, Math.min(sw - 1, (int) Math.floor(fx))), x1 = Math.min(sw - 1, x0 + 1); float wx = Math.max(0f, Math.min(1f, fx - x0));
                int p00 = snap[y0 * sw + x0], p10 = snap[y0 * sw + x1], p01 = snap[y1 * sw + x0], p11 = snap[y1 * sw + x1];
                for (int c = 0; c < 3; c++) {
                    int sft = 16 - 8 * c;
                    float v = (1 - wy) * ((1 - wx) * ((p00 >> sft) & 255) + wx * ((p10 >> sft) & 255)) + wy * ((1 - wx) * ((p01 >> sft) & 255) + wx * ((p11 >> sft) & 255));
                    in.putFloat((v / 255f - mean[c]) / std[c]);
                }
            }
        }
        in.rewind();
        infer();
        inferMs += ((System.nanoTime() - t0) / 1e6f - inferMs) * (inferMs == 0 ? 1f : 0.3f);
        float mn = 1e30f, mx = -1e30f;
        for (int y = 0; y < N; y++) for (int x = 0; x < N; x++) {
            float v = Math.max(0f, out[0][y][x][0]);
            ds[y * N + x] = haveDs ? ds[y * N + x] * 0.3f + v * 0.7f : v;
        }
        haveDs = true;
        for (int i = 0; i < N * N; i++) { mn = Math.min(mn, ds[i]); mx = Math.max(mx, ds[i]); }
        // the scale from the hand
        float zHand = 0f, dHand = 0f;
        if (handOk) {
            float aspect = (float) sw / Math.max(1, sh), th = (float) Math.tan(hFovS / 2f);
            float l1 = len(0, 9, aspect), l2 = len(5, 17, aspect);
            float z1 = l1 > 0.04f ? 0.10f / (l1 * 2f * th) : 1e9f, z2 = l2 > 0.03f ? 0.073f / (l2 * 2f * th) : 1e9f;
            zHand = Math.min(z1, z2);
            int[] ids = {0, 5, 9, 13, 17};
            float[] vv = new float[ids.length];
            for (int i = 0; i < ids.length; i++) {
                int px = Math.max(0, Math.min(N - 1, (int) (hand[ids[i] * 3] * N))), py = Math.max(0, Math.min(N - 1, (int) (hand[ids[i] * 3 + 1] * N)));
                vv[i] = ds[py * N + px];
            }
            Arrays.sort(vv); dHand = vv[vv.length / 2];
            if (zHand > 0.12f && zHand < 1.2f && dHand > 0.05f * mx) {
                float kc = zHand * dHand;
                if (k <= 0f) { k = kc; kBad = 0; }
                else if (kc > k * 2.5f || kc < k / 2.5f) { if (++kBad >= 3) { k = kc; kBad = 0; } }
                else { k += (kc - k) * 0.25f; kBad = 0; }
                handZ = zHand;
            }
        }
        metric = k > 0f;
        byte[] t = new byte[N * N];
        if (metric) {
            float dmin = Math.max(1e-3f, 0.02f * mx);
            for (int i = 0; i < N * N; i++) {
                float z = Math.max(zNear, Math.min(zFar, k / Math.max(dmin, ds[i])));
                zbuf[i] = z;
                t[i] = (byte) Math.max(0, Math.min(255, Math.round((1f - (z - zNear) / (zFar - zNear)) * 255f)));
            }
            float th = (float) Math.tan(hFovS / 2f);
            zc = med(0.4f, 0.6f, 0.4f, 0.6f); zl = med(0.04f, 0.16f, 0.35f, 0.65f); zr = med(0.84f, 0.96f, 0.35f, 0.65f);
            zt = med(0.35f, 0.65f, 0.04f, 0.16f); zb = med(0.35f, 0.65f, 0.84f, 0.96f);
            float[] all = zbuf.clone(); Arrays.sort(all); zmin = all[all.length / 20];
            roomW = (zl + zr) * 0.8f * th;
            status = String.format(java.util.Locale.US, "ความลึก[%s %.0f ms]: สเกลจากมือ ✓ (มือห่าง %.2f m) | กลาง %.1f ซ้าย %.1f ขวา %.1f บน %.1f ล่าง %.1f m | ใกล้สุด %.1f m | กว้างคร่าวๆ %.1f m", mode, inferMs, handZ, zc, zl, zr, zt, zb, zmin, roomW);
        } else {
            float span = Math.max(1e-3f, mx - mn);
            for (int i = 0; i < N * N; i++) t[i] = (byte) Math.max(0, Math.min(255, Math.round((ds[i] - mn) / span * 255f)));
            status = String.format(java.util.Locale.US, "ความลึก[%s %.0f ms]: ยังไม่รู้สเกล — ชูมือให้กล้องเห็นฝ่ามือสักครู่ (ตอนนี้เป็นแค่ใกล้/ไกลเทียบกัน)", mode, inferMs);
        }
        tex = t; texCapNs = capNsS; texSeq++;
    }

    private float len(int a, int b, float aspect) {
        float dx = (hand[a * 3] - hand[b * 3]), dy = (hand[a * 3 + 1] - hand[b * 3 + 1]) / aspect;
        return (float) Math.hypot(dx, dy);
    }

    private float med(float x0, float x1, float y0, float y1) {
        int ix0 = (int) (x0 * N), ix1 = (int) (x1 * N), iy0 = (int) (y0 * N), iy1 = (int) (y1 * N);
        int n = (ix1 - ix0) * (iy1 - iy0); float[] a = new float[n]; int j = 0;
        for (int y = iy0; y < iy1; y++) for (int x = ix0; x < ix1; x++) a[j++] = zbuf[y * N + x];
        Arrays.sort(a); return a[n / 2];
    }

    public void close() {
        try { ex.shutdownNow(); } catch (Throwable ignored) { }
        try { if (it != null) it.close(); } catch (Throwable ignored) { }
        try { if (gpu != null) gpu.close(); } catch (Throwable ignored) { }
    }
}
