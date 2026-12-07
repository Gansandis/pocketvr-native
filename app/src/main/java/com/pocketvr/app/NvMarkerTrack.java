package com.pocketvr.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * v3.286: runs the marker reader (NvMarker) on its own thread, a few times a second, on the grey picture the camera thread hands over, and keeps what the screen shows:
 * which marker, how far, how it is tilted, how often it is found, and the camera's field of view that would make the distance come out right if the marker really is at
 * the distance the person said. Plain Java: no Android classes.
 */
final class NvMarkerTrack {
    public volatile boolean on = false;
    public volatile float sizeCm = 12.7f;            // the marker's side, black border to black border
    public volatile float trueDistCm = 100f;       // where the marker really is, when the person measures the camera's field of view
    public volatile String status = "";
    public volatile int seenId = -1;               // the nearest marker seen in the last second (-1 none)
    public volatile double seenDist = 0;           // metres (median of the last readings)
    public volatile long seenAtMs = 0;

    private final NvMarker det = new NvMarker();
    private final Object lock = new Object();
    private byte[] buf = new byte[0];
    private int bw, bh;
    private double tanHs;
    private boolean busy = false, ready = false;
    private long nextMs = 0, lastSeen = 0;
    private Thread th;
    private final boolean[] hist = new boolean[20];
    private int hn = 0;
    private final double[] dh = new double[7];
    private int dn = 0;
    private double runMs = 0;

    /** the camera thread asks for a buffer to put the grey picture in (null = not now); it must then call submit() or cancel() */
    byte[] borrow(int w, int h, long nowMs) {
        synchronized (lock) {
            if (!on || busy || nowMs < nextMs) return null;
            if (buf.length < w * h) buf = new byte[w * h];
            busy = true;
            if (th == null) { th = new Thread(this::work, "NvMarker"); th.setDaemon(true); th.start(); }
            return buf;
        }
    }
    void cancel() { synchronized (lock) { busy = false; } }
    void submit(int w, int h, double tanH) {
        synchronized (lock) { bw = w; bh = h; tanHs = tanH; ready = true; lock.notifyAll(); }
    }

    private void work() {
        while (true) {
            int w, h; double tanH;
            synchronized (lock) {
                while (!ready) { try { lock.wait(); } catch (InterruptedException e) { return; } }
                ready = false; w = bw; h = bh; tanH = tanHs;
            }
            long t0 = System.nanoTime();
            List<NvMarker.Hit> hits;
            String err = "";
            try { hits = det.detect(buf, w, h, tanH, sizeCm / 100.0); } catch (Throwable e) { hits = new ArrayList<>(); err = " | ผิดพลาด " + e; }
            runMs = 0.7 * runMs + 0.3 * (System.nanoTime() - t0) / 1e6;
            long now = System.nanoTime() / 1000000L;
            report(hits, tanH, w, now, err);
            synchronized (lock) { busy = false; nextMs = now + (now - lastSeen < 1500 ? 150 : 400); }
        }
    }

    private void report(List<NvMarker.Hit> hits, double tanH, int w, long now, String err) {
        Locale L = Locale.US;
        hist[hn++ % hist.length] = !hits.isEmpty();
        int found = 0, tot = Math.min(hn, hist.length);
        for (int i = 0; i < tot; i++) if (hist[i]) found++;
        if (hits.isEmpty()) {
            if (now - lastSeen > 1000) seenId = -1;
            status = String.format(L, "มาร์กเกอร์ (ขนาดที่ตั้ง %.1f ซม.): ไม่เจอ | จับได้ %d/%d รอบ | %.0f ms%s", sizeCm, found, tot, runMs, err);
            return;
        }
        NvMarker.Hit best = hits.get(0);
        for (NvMarker.Hit h : hits) if (h.dist < best.dist) best = h;
        lastSeen = now; seenAtMs = now; seenId = best.id;
        dh[dn++ % dh.length] = best.dist;
        int m = Math.min(dn, dh.length);
        double[] tmp = new double[m];
        System.arraycopy(dh, 0, tmp, 0, m);
        java.util.Arrays.sort(tmp);
        double med = tmp[m / 2];
        seenDist = med;
        double tilt = Math.toDegrees(Math.acos(Math.min(1.0, Math.abs(best.r[8]))));
        double lat = best.t[0], up = -best.t[1];
        String warn = best.sidePx < 28 ? " (เล็กไป ไกลเกิน)" : (best.reproj > 1.5 ? " (ไม่ชัด)" : "");
        StringBuilder sb = new StringBuilder(String.format(L, "มาร์กเกอร์ ID %d: ไกล %.2f ม. (ล่าสุด %.2f) | ขวา %+.2f ขึ้น %+.2f ม. | เอียง %.0f° | ในภาพ %.0f px | คลาดเส้นขอบ %.2f px%s | จับได้ %d/%d | %.0f ms",
                best.id, med, best.dist, lat, up, tilt, best.sidePx, best.reproj, warn, found, tot, runMs));
        if (hits.size() > 1) {
            sb.append(" | อื่นๆ:");
            for (NvMarker.Hit h : hits) if (h != best) sb.append(String.format(L, " ID %d %.2f ม.", h.id, h.dist));
        }
        // the camera's field of view that makes this distance the one measured with a tape (the marker's real size is known; so the apparent size gives the focal length)
        double dTrue = trueDistCm / 100.0;
        if (dTrue > 0.1 && med > 0.05 && best.sidePx >= 28) {
            double tanTrue = tanH * med / dTrue;
            sb.append(String.format(L, "\nถ้าวางห่างจริง %.0f ซม. มุมกล้อง ≈ %.0f° (ตอนนี้ใช้ %.0f°)", trueDistCm, Math.toDegrees(2 * Math.atan(tanTrue)), Math.toDegrees(2 * Math.atan(tanH))));
        }
        status = sb.toString() + err;
    }
}
