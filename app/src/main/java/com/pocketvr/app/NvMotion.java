package com.pocketvr.app;

import android.media.Image;

import java.nio.ByteBuffer;

import android.os.SystemClock;

/**
 * EXPERIMENTAL walk-around estimate without ARCore.
 * The turn of the head is known from the gyro, so every tracked spot in the camera picture is first "un-turned"; what is left over is
 * caused by the body moving: sideways/up shift of the whole picture = moved sideways/up, picture growing from its centre = walked forward.
 * The real depth of the room is not known, so a fixed distance is assumed (depthM). It drifts, which is why it is a separate switch.
 */
public class NvMotion {
    public interface RotSource { float[] get(); }       // 4x4 world->view turn, as the renderer uses it

    public volatile boolean enabled = false;
    /**
     * Turn check by the picture (works even when walking-around is off): how far the picture of the room has moved sideways/up compared with what the gyro said.
     * A phone's turn sensor drifts, and nothing in it can tell a drift from a very slow real turn; the camera can: if the room stands still in the picture, the phone did not turn.
     * resX / resY: the mean left-over shift of the room's spots (picture units, -1..1 = the picture's half width / half height) over the last `resSpan` seconds;
     * resSeq counts the results; they are only given when enough spots agree and the head was not turning fast (then the gyro and the picture are not in step).
     */
    static volatile long testClockMs = -1L;             // only the tests set this (a made-up clock); in the app it stays -1
    static long clockMs() { return testClockMs >= 0 ? testClockMs : System.nanoTime() / 1000000L; }
    public volatile boolean visOn = false;              // off to begin with: on the phone it read a small shake of the hand as a turn (see NvVisYaw) and left the windows turned
    /** is the camera picture worth looking at at all (walking, the drift helper or the timing helper)? */
    public boolean wanted() { return enabled || visOn || tune.on || autoOn; }
    public volatile float resX = 0f, resY = 0f, resSpan = 0f, resTanH = 0.8f;
    public volatile int resSeq = 0, resUsed = 0;
    public volatile long resMs = 0L;
    public volatile float depthM = 3.0f;                // assumed distance of what the camera sees
    public volatile float px = 0, py = 0, pz = 0;       // where the user is, metres, world axes
    public volatile float quality = 0;                  // share of spots that agree, 0..1
    public volatile RotSource rot;
    public volatile boolean rot180 = false;
    public volatile float[] hands;                      // latest hand result [n, 21*(x,y,z) per hand], in the camera picture: spots on a hand are not the room

    private float[] hb = new float[16];                 // up to 2 hand boxes: x0,y0,x1,y1 (0..1 of the picture), already grown
    private int nhb = 0;
    private float lastA = 0, lastB = 0, lastC = 0;      // movement of the picture last time: where to look first when walking fast
    private void makeBoxes() {
        nhb = 0;
        float[] r = hands;
        if (r == null || r.length < 64 || r[0] < 1) return;
        int n = Math.min(2, (int) r[0]);
        for (int h = 0; h < n; h++) {
            float x0 = 9, y0 = 9, x1 = -9, y1 = -9;
            for (int i = 0; i < 21; i++) {
                int o = 1 + h * 63 + i * 3;
                if (o + 1 >= r.length) break;
                x0 = Math.min(x0, r[o]); x1 = Math.max(x1, r[o]); y0 = Math.min(y0, r[o + 1]); y1 = Math.max(y1, r[o + 1]);
            }
            if (x1 < x0) continue;
            float mx = 0.10f + 0.25f * (x1 - x0), my = 0.10f + 0.25f * (y1 - y0);      // hand moves between looks, and the result is a little old
            hb[nhb * 4] = x0 - mx; hb[nhb * 4 + 1] = y0 - my; hb[nhb * 4 + 2] = x1 + mx; hb[nhb * 4 + 3] = y1 + my;
            nhb++;
        }
    }
    private boolean inHand(float px, float py) {
        float u = (px + 0.5f) / GW, v = (py + 0.5f) / GH;
        for (int i = 0; i < nhb; i++) if (u >= hb[i * 4] && u <= hb[i * 4 + 2] && v >= hb[i * 4 + 1] && v <= hb[i * 4 + 3]) return true;
        return false;
    }

    private static final int GW = 128, GH = 96, NX = 8, NY = 6, PR = 3, SR = 8, K = 3;      // K: compare with the picture K looks ago (3x the movement, same noise)
    private final byte[][] frames = new byte[K + 1][GW * GH];
    private final float[][] rots = new float[K + 1][];
    private final long[] tss = new long[K + 1];
    private byte[] prev, cur;
    private int wr = 0, count = 0;
    private float[] rotPrev = null, rotPrevAlt = null, rotNewAlt = null;
    public volatile int tracked = 0, usedN = 0, looks = 0;     // frames = how many pictures it has looked at
    public volatile String err = "";
    private long lastMs = 0;

    // calibration: walk a known 1 m sideways between calStart() and calEnd(); the assumed depth is then corrected to match
    // ---- turn history: the camera picture is a little old, so the turn must be the one from the moment it was taken ----
    private static final int RN = 512;                  // the turn sensor gives ~200 readings a second: 512 = 2.5 s back (64 was only 0.3 s, too short for the timing measurement)
    private final long[] rts = new long[RN];
    private final float[][] rms = new float[RN][];
    private int rhead = 0;
    public volatile boolean tsReal = false;             // camera times are on the same clock as the sensors
    public volatile int lagMs = 70;                     // otherwise: assume the picture is this old when it arrives
    /** finds by itself how much older the picture really is than its time says (see NvLagTune); offMs is added to the picture's age everywhere */
    public final NvLagTune tune = new NvLagTune();
    public volatile float offMs = 0f;
    // ---- v3.283: measures the picture's delay itself every 10 s from the head's own movement (NvLagFit): no button, nothing to do but turn the head now and then ----
    public volatile boolean autoOn = true;
    public volatile float autoOffMs = 0f;               // learned: the picture is this much older than its time says (ms); loaded from / saved to the phone by the activity
    public volatile String autoNote = "";
    public volatile int autoSeq = 0;                     // counts the changes of autoOffMs (so they can be saved)
    public volatile float fovScale = 1f, fovEstDeg = 0f;
    private final NvLagFit fit = new NvLagFit();
    private long fitT0 = 0, lookPrevAt = 0L, lookNewAt = 0L;
    private int fitEdge = 0;
    private final long[] looksAt = new long[4];
    private static final long ALT_NS = 20_000_000L;      // the same pictures are also looked up this much earlier, to see how the answer changes with the lag
    private final float[][] rotsAlt = new float[K + 1][];
    public volatile String how = "", size = "";

    private volatile long newestNs = 0L;
    public synchronized void pushRot(long tsNs, float[] m) {
        newestNs = tsNs;
        rhead = (rhead + 1) % RN;
        rts[rhead] = tsNs; rms[rhead] = m.clone();
    }
    private synchronized float[] rotAt(long tsNs) {
        // the turn at that moment, in between the two readings around it (the same as the renderer does), so a few ms more or less really changes the answer
        float[] a = null, b = null; long ta = Long.MIN_VALUE, tb = Long.MAX_VALUE, newest = Long.MIN_VALUE;
        for (int i = 0; i < RN; i++) {
            if (rms[i] == null) continue;
            if (rts[i] > newest) newest = rts[i];
            if (rts[i] <= tsNs && rts[i] > ta) { ta = rts[i]; a = rms[i]; }
            if (rts[i] > tsNs && rts[i] < tb) { tb = rts[i]; b = rms[i]; }
        }
        if (tsNs > newest + 15_000_000L) return null;                // a moment the sensor has not told us about yet: do not use the latest one for it
        if (a == null && b == null) return null;
        if (a == null) return (tb - tsNs) < 150_000_000L ? b : null;
        if (b == null) return (tsNs - ta) < 150_000_000L ? a : null;
        if (tb - ta > 100_000_000L) return (tsNs - ta <= tb - tsNs ? tsNs - ta : tb - tsNs) < 150_000_000L ? (tsNs - ta <= tb - tsNs ? a : b) : null;
        float f = (float) (tsNs - ta) / (float) (tb - ta);
        float[] o = new float[16];
        for (int i = 0; i < 16; i++) o[i] = a[i] + (b[i] - a[i]) * f;
        return o;
    }

    private float cx0, cy0;
    public volatile boolean calibrating = false;
    public void calStart() { cx0 = px; cy0 = py; calibrating = true; }
    public float calWalked() { return (float) Math.hypot(px - cx0, py - cy0); }
    public boolean calEnd(float knownM) {
        calibrating = false;
        float d = calWalked();
        if (d < 0.08f) return false;
        depthM = Math.max(1f, Math.min(25f, depthM * knownM / d));
        return true;
    }

    public void reset() { px = py = pz = 0; count = 0; quality = 0; tracked = 0; usedN = 0; }

    public void feed(Image img, float hFov) {
        long now = clockMs();
        if (now - lastMs < 55) return;                  // ~18 looks a second is enough, and cheap
        RotSource rs = rot;
        if (rs == null) return;
        float[] rn = null;
        long nowEl = SystemClock.elapsedRealtimeNanos();
        long imgTs = img.getTimestamp();
        long offNs = tune.on ? (long) (tune.offMs * 1e6) : (autoOn ? (long) (autoOffMs * 1e6) : 0L);
        offMs = tune.on ? (float) tune.offMs : (autoOn ? autoOffMs : 0f);
        long look = 0L;
        long age = nowEl - imgTs;
        if (age > 8_000_000L && age < 350_000_000L) { look = imgTs - offNs; rn = rotAt(look); how = "เวลาภาพ"; }       // the picture's own time makes sense (the same test the renderer uses)
        if (rn == null) { look = nowEl - lagMs * 1_000_000L - offNs; rn = rotAt(look); how = "หน่วง" + lagMs; }
        float[] rnAlt = look != 0L ? rotAt(look - ALT_NS) : null;
        if (rn == null) { rn = rs.get(); how = "ล่าสุด"; rnAlt = null; }
        if (rn == null) return;
        lastMs = now;
        looks++;
        Image.Plane pl = img.getPlanes()[0];
        ByteBuffer yb = pl.getBuffer();
        int rowS = pl.getRowStride(), w = img.getWidth(), h = img.getHeight();
        size = w + "x" + h;
        byte[] dst = frames[wr];
        int lim = yb.limit();
        for (int y = 0; y < GH; y++) {
            int iy = Math.min(h - 2, y * h / GH);                 // works for any picture size, also small ones
            int r0 = iy * rowS, r1 = r0 + rowS;
            for (int x = 0; x < GW; x++) {
                int o = Math.min(w - 2, x * w / GW);
                if (r1 + o + 1 >= lim) { dst[y * GW + x] = dst[Math.max(0, y * GW + x - 1)]; continue; }
                int v = (yb.get(r0 + o) & 0xFF) + (yb.get(r0 + o + 1) & 0xFF) + (yb.get(r1 + o) & 0xFF) + (yb.get(r1 + o + 1) & 0xFF);
                dst[y * GW + x] = (byte) (v >> 2);
            }
        }
        rots[wr] = rn; rotsAlt[wr] = rnAlt; looksAt[wr] = look;
        tss[wr] = tsReal ? imgTs : nowEl;
        float tanH = (float) Math.tan(hFov / 2.0), tanV = tanH * h / w;
        if (count >= K) {
            int old = (wr + 1) % (K + 1);                // the picture K looks ago
            cur = dst; prev = frames[old]; rotPrev = rots[old]; rotPrevAlt = rotsAlt[old]; rotNewAlt = rnAlt;
            spanNs = tss[wr] - tss[old];
            lookPrevAt = looksAt[old]; lookNewAt = look;
            if (rotPrev != null) {
                try { track(rn, tanH, tanV); } catch (Throwable t) { quality = 0; err = String.valueOf(t); }
            }
        }
        wr = (wr + 1) % (K + 1);
        count++;
    }

    private long spanNs = 0L;
    private boolean calmTurn = false;
    private int g(byte[] im, int x, int y) { return im[y * GW + x] & 0xFF; }

    private void track(float[] rn, float tanH, float tanV) {
        // turn from the old view to the new view (3x3), R = rn * rotPrev^T
        float[] a = rotPrev, b = rn;
        float[] R = new float[9];
        // while the head is turning fast the gyro and the picture are never perfectly in step, which would look like walking: skip those moments
        float tr = a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[4] * b[4] + a[5] * b[5] + a[6] * b[6] + a[8] * b[8] + a[9] * b[9] + a[10] * b[10];
        float cosT = Math.max(-1f, Math.min(1f, (tr - 1f) * 0.5f));
        if (cosT < 0.985f) { quality = 0; lastA = lastB = lastC = 0; return; }
        if (!(enabled || visOn || tune.on) && cosT > 0.99997f) return;                // only the timing measurement is running and the head is (nearly) still: nothing to learn, no work       // more than ~10 degrees in these looks
        calmTurn = cosT > 0.9993f;                                                   // under ~2 degrees in these looks: the gyro and the picture are in step
        for (int i = 0; i < 3; i++)
            for (int j = 0; j < 3; j++)
                R[i * 3 + j] = b[0 * 4 + i] * a[0 * 4 + j] + b[1 * 4 + i] * a[1 * 4 + j] + b[2 * 4 + i] * a[2 * 4 + j];   // column-major 4x4
        makeBoxes();
        final int M = NX * NY;
        float[] ex = new float[M], ey = new float[M], rx = new float[M], ry = new float[M];
        int n = 0;
        int cw = (GW - 2 * (PR + SR + 2)) / NX, ch = (GH - 2 * (PR + SR + 2)) / NY;
        int m0 = PR + SR + 2;
        for (int cy = 0; cy < NY; cy++) {
            for (int cx = 0; cx < NX; cx++) {
                // the most textured spot in this cell
                int bx = -1, by = -1, bs = 0;
                for (int y = m0 + cy * ch; y < m0 + (cy + 1) * ch; y += 2) {
                    for (int x = m0 + cx * cw; x < m0 + (cx + 1) * cw; x += 2) {
                        if (inHand(x, y)) continue;
                        int s = Math.abs(g(prev, x + 2, y) - g(prev, x - 2, y)) + Math.abs(g(prev, x, y + 2) - g(prev, x, y - 2));
                        if (s > bs) { bs = s; bx = x; by = y; }
                    }
                }
                if (bs < 30) continue;
                // where this spot would be if only the head had turned
                float dx = pixToDx(bx), dy = pixToDy(by);
                float vx = dx * tanH, vy = dy * tanV, vz = -1f;
                float wx = R[0] * vx + R[1] * vy + R[2] * vz, wy = R[3] * vx + R[4] * vy + R[5] * vz, wz = R[6] * vx + R[7] * vy + R[8] * vz;
                if (wz > -0.2f) continue;
                float pdx = wx / -wz / tanH, pdy = wy / -wz / tanV;
                float ppx = dxToPix(pdx + lastA + lastC * dx), ppy = dyToPix(pdy + lastB + lastC * dy);      // start looking where last time's movement suggests
                int ix = Math.round(ppx), iy = Math.round(ppy);
                if (ix < PR + SR || ix >= GW - PR - SR || iy < PR + SR || iy >= GH - PR - SR) continue;
                // block match around the predicted place
                int best = Integer.MAX_VALUE, bmx = 0, bmy = 0;
                int[][] sad = new int[2 * SR + 1][2 * SR + 1];
                for (int oy = -SR; oy <= SR; oy++) {
                    for (int ox = -SR; ox <= SR; ox++) {
                        int s = 0;
                        for (int py2 = -PR; py2 <= PR; py2++)
                            for (int px2 = -PR; px2 <= PR; px2++)
                                s += Math.abs(g(prev, bx + px2, by + py2) - g(cur, ix + ox + px2, iy + oy + py2));
                        sad[oy + SR][ox + SR] = s;
                        if (s < best) { best = s; bmx = ox; bmy = oy; }
                    }
                }
                if (best > 20 * (2 * PR + 1) * (2 * PR + 1)) continue;
                if (inHand(ix + bmx, iy + bmy)) continue;
                if (Math.abs(bmx) == SR || Math.abs(bmy) == SR) continue;      // best at the edge of the search = not trustworthy
                float fxs = bmx, fys = bmy;
                int l = sad[bmy + SR][bmx - 1 + SR], c0 = sad[bmy + SR][bmx + SR], r = sad[bmy + SR][bmx + 1 + SR];
                int u = sad[bmy - 1 + SR][bmx + SR], d = sad[bmy + 1 + SR][bmx + SR];
                if (l - 2 * c0 + r > 0) fxs += 0.5f * (l - r) / (float) (l - 2 * c0 + r);
                if (u - 2 * c0 + d > 0) fys += 0.5f * (u - d) / (float) (u - 2 * c0 + d);
                float mdx = pixToDx(ix + fxs), mdy = pixToDy(iy + fys);
                ex[n] = dx; ey[n] = dy; rx[n] = mdx - pdx; ry[n] = mdy - pdy;
                n++;
            }
        }
        tracked = n;
        if (n < 10) { quality = 0; lastA = lastB = lastC = 0; return; }
        boolean[] use = new boolean[n];
        java.util.Arrays.fill(use, true);
        float[] sol = new float[3];
        int used = n;
        for (int it = 0; it < 3; it++) {
            if (!fit(ex, ey, rx, ry, use, n, sol)) { quality = 0; return; }
            float[] res = new float[n];
            for (int i = 0; i < n; i++) {
                float qx = rx[i] - sol[0] - sol[2] * ex[i], qy = ry[i] - sol[1] - sol[2] * ey[i];
                res[i] = (float) Math.sqrt(qx * qx + qy * qy);
            }
            float[] sorted = res.clone();
            java.util.Arrays.sort(sorted);
            float lim = Math.max(0.01f, 3.5f * sorted[n / 2]);     // near things move more than far things: do not throw them all away
            used = 0;
            for (int i = 0; i < n; i++) { use[i] = res[i] <= lim; if (use[i]) used++; }
            if (used < 8) { quality = 0; return; }
        }
        if (!fit(ex, ey, rx, ry, use, n, sol)) { quality = 0; return; }
        usedN = used;
        lagSample(rn, tanH, tanV, sol, used);
        try { fitSample(rn, tanH, tanV, sol, used); } catch (Throwable t) { err = "fit:" + t; }
        if (used >= 14 && calmTurn && spanNs > 30_000_000L && spanNs < 600_000_000L) {   // enough spots agree, no fast turn: a result for the turn check
            resX = sol[0]; resY = sol[1]; resSpan = spanNs / 1e9f; resTanH = tanH; resUsed = used; resMs = clockMs(); resSeq++;
        }
        lastA = sol[0] * 0.9f; lastB = sol[1] * 0.9f; lastC = sol[2] * 0.9f;
        quality = used / (float) (NX * NY);
        if (used < 10) return;
        float Z = depthM;
        float tx = -sol[0] * Z * tanH, ty = -sol[1] * Z * tanV, tzf = sol[2] * Z;
        float mag = (float) Math.sqrt(tx * tx + ty * ty + tzf * tzf);
        if (!(mag > 1e-6f) || Float.isNaN(mag) || Float.isInfinite(mag)) return;       // never let a 0/0 or a bad number into the position
        float shrink = Math.max(0f, mag - 0.003f) / mag;                   // soft: tiny values fade out instead of switching on and off (no stepping)
        tx *= shrink; ty *= shrink; tzf *= shrink; mag *= shrink;
        if (mag <= 0f) return;
        if (mag > 0.30f) { float k = 0.30f / mag; tx *= k; ty *= k; tzf *= k; }
        tx /= K; ty /= K; tzf /= K;                                        // this was K looks of walking: spread it out
        // view axes: x right, y up, z backwards -> world axes with the transpose of the turn
        float vx = tx, vy = ty, vz = -tzf;
        px += rn[0] * vx + rn[1] * vy + rn[2] * vz;
        py += rn[4] * vx + rn[5] * vy + rn[6] * vz;
        pz += rn[8] * vx + rn[9] * vy + rn[10] * vz;
        // you walk on a floor: sideways/forward may be far, but up/down is limited, and the whole thing stays within a sane size.
        // (a window sent far up or down by small errors would be gone when you turn back)
        // (the sensors' world: x east, y north, z UP: so z is the up/down one)
        pz = Math.max(-0.30f, Math.min(0.30f, pz * 0.99f));
        px = Math.max(-12f, Math.min(12f, px)); py = Math.max(-12f, Math.min(12f, py));
        if (Float.isNaN(px + py + pz)) { px = py = pz = 0; }
    }

    /** where the middle of the picture goes between two pictures, if only the head turned (picture units): the same formula as the spots in track() */
    private static boolean centreShift(float[] a, float[] b, float tanH, float tanV, float[] out) {
        float r2 = 0f, r5 = 0f, r8 = 0f;
        for (int k = 0; k < 3; k++) { r2 += b[k * 4 + 0] * a[k * 4 + 2]; r5 += b[k * 4 + 1] * a[k * 4 + 2]; r8 += b[k * 4 + 2] * a[k * 4 + 2]; }
        if (!(r8 > 0.2f)) return false;                   // R[2], R[5], R[8] of the turn between the two pictures (the third column)
        out[0] = -r2 / r8 / tanH; out[1] = -r5 / r8 / tanV;
        return true;
    }

    /**
     * Gives NvLagTune one pair of pictures: the left-over shift of the room's middle after the turn sensor's answer (sol), and how that answer would change if the pictures
     * were taken ALT_NS earlier (the same turn looked up at an earlier time): g, per ms of extra lag.
     */
    private void lagSample(float[] rn, float tanH, float tanV, float[] sol, int used) {
        if (!tune.on || rotPrev == null || rotPrevAlt == null || rotNewAlt == null || spanNs < 30_000_000L || spanNs > 600_000_000L) return;
        float[] p0 = new float[2], p1 = new float[2];
        if (!centreShift(rotPrev, rn, tanH, tanV, p0) || !centreShift(rotPrevAlt, rotNewAlt, tanH, tanV, p1)) return;
        double k = 1.0 / (ALT_NS / 1e6);
        tune.add(sol[0], sol[1], (p1[0] - p0[0]) * k, (p1[1] - p0[1]) * k, used, clockMs());
    }

    /** a pair of pictures waiting until the turn sensor has caught up with the moments that have to be looked up (the sensor's readings reach us later than the picture) */
    private static final class Pend { double mx, my; long prevAt, newAt; float tanH, tanV; }
    private final java.util.ArrayDeque<Pend> pend = new java.util.ArrayDeque<>();
    private int gCall = 0, gUsed = 0, gSol = 0, gDone = 0, gLate = 0;      // how many pairs got how far in this window (shown when it fails)
    private static final long LOOK_AHEAD_NS = 110_000_000L;                 // the grid goes to -100 ms: that moment must already be known

    private void fitSample(float[] rn, float tanH, float tanV, float[] sol, int used) {
        if (!autoOn || tune.on) return;
        gCall++;
        if (used < 14 || lookPrevAt == 0L || lookNewAt == 0L || spanNs < 30_000_000L || spanNs > 600_000_000L) { fitTryFlush(tanH); return; }
        gUsed++;
        if (Math.abs(sol[0]) > 0.05f || Math.abs(sol[1]) > 0.05f) { fitTryFlush(tanH); return; }           // a bad match, not a timing error
        gSol++;
        float[] p0 = new float[2];
        if (!centreShift(rotPrev, rn, tanH, tanV, p0)) return;
        Pend q = new Pend();
        q.mx = p0[0] + sol[0]; q.my = p0[1] + sol[1]; q.prevAt = lookPrevAt; q.newAt = lookNewAt; q.tanH = tanH; q.tanV = tanV;
        pend.addLast(q);
        while (pend.size() > 12) { pend.pollFirst(); gLate++; }
        fitTryFlush(tanH);
    }

    private void fitTryFlush(float tanH) {
        long newest = newestNs;
        double[] px = new double[NvLagFit.N], py = new double[NvLagFit.N];
        float[] pp = new float[2];
        java.util.Iterator<Pend> it = pend.iterator();
        while (it.hasNext()) {
            Pend q = it.next();
            if (q.newAt + LOOK_AHEAD_NS > newest) continue;                  // the sensor has not told us about those moments yet: wait
            it.remove();
            boolean ok = true;
            for (int i = 0; i < NvLagFit.N && ok; i++) {
                long d = (long) (NvLagFit.tau(i) * 1e6);
                float[] a = rotAt(q.prevAt - d), b = rotAt(q.newAt - d);
                if (a == null || b == null || !centreShift(a, b, q.tanH, q.tanV, pp)) ok = false; else { px[i] = pp[0]; py[i] = pp[1]; }
            }
            if (!ok) { gLate++; continue; }
            fit.add(q.mx, q.my, px, py);
            gDone++;
        }
        long now = clockMs();
        if (fitT0 == 0) fitT0 = now;
        if (now - fitT0 >= 10000) {
            boolean done = fitSolve(tanH);
            if (done || now - fitT0 >= 30000) { fit.reset(); fitT0 = now; gCall = gUsed = gSol = gDone = gLate = 0; }
        }
    }

    /** every 10 s: the best extra delay of the last window; true when there was enough to judge (good or not) */
    private boolean fitSolve(float tanH) {
        NvLagFit.Result r = fit.solve();
        java.util.Locale L = java.util.Locale.US;
        if (!r.ok) {
            autoNote = String.format(L, "เวลากล้องอัตโนมัติ %+.0f ms | รอบนี้วัดไม่ได้: %s | คู่ภาพ: ตามได้ %d → จุดพอ %d → ไม่เพี้ยน %d → ครบ %d (หลุด %d) | จุดที่ตามได้ %d ใช้ได้ %d", autoOffMs, r.why, gCall, gUsed, gSol, gDone, gLate, tracked, usedN);
            return r.n >= 50;
        }
        fovScale = (float) r.scale;
        fovEstDeg = (float) Math.toDegrees(2.0 * Math.atan(tanH / Math.max(0.3, r.scale)));
        double step = r.tauMs;                                         // extra delay still missing (+ = the picture is older than assumed)
        String fov = Math.abs(r.scale - 1.0) > 0.05 ? String.format(L, " | มุมกล้องจากการวัด ≈ %.0f°", fovEstDeg) : "";
        if (Math.abs(step) < 4.0) {
            autoNote = String.format(L, "เวลากล้องอัตโนมัติ %+.0f ms | วัดได้คลาด %+.0f ms (นิ่งแล้ว) ชัด %.0f%%%s", autoOffMs, step, r.sharp * 100, fov);
            fitEdge = 0;
            return true;
        }
        float nu = (float) (autoOffMs + 0.6 * step);
        boolean edge = nu <= -60f || nu >= 120f;
        nu = Math.max(-60f, Math.min(120f, nu));
        fitEdge = edge ? fitEdge + 1 : 0;
        if (fitEdge >= 3) { autoOn = false; autoOffMs = 0f; autoSeq++; autoNote = "เวลากล้องอัตโนมัติ: ปิดตัวเอง (ค่าชนขอบช่วง ไม่ใช่เรื่องเวลา)"; return true; }
        autoOffMs = nu; autoSeq++;
        autoNote = String.format(L, "เวลากล้องอัตโนมัติ %+.0f ms | วัดได้คลาด %+.0f ms (ปรับแล้ว) ชัด %.0f%%%s", autoOffMs, step, r.sharp * 100, fov);
        return true;
    }

    // least squares for  dx = a + c*x,  dy = b + c*y
    private static boolean fit(float[] ex, float[] ey, float[] rx, float[] ry, boolean[] use, int n, float[] out) {
        double N = 0, Sx = 0, Sy = 0, Sxx = 0, Syy = 0, Rx = 0, Ry = 0, Rxx = 0, Ryy = 0;
        for (int i = 0; i < n; i++) {
            if (!use[i]) continue;
            N++; Sx += ex[i]; Sy += ey[i]; Sxx += ex[i] * ex[i]; Syy += ey[i] * ey[i];
            Rx += rx[i]; Ry += ry[i]; Rxx += rx[i] * ex[i]; Ryy += ry[i] * ey[i];
        }
        // unknowns a,b,c:  [N 0 Sx; 0 N Sy; Sx Sy Sxx+Syy] * [a b c] = [Rx Ry Rxx+Ryy]
        double[][] m = {{N, 0, Sx, Rx}, {0, N, Sy, Ry}, {Sx, Sy, Sxx + Syy, Rxx + Ryy}};
        for (int i = 0; i < 3; i++) {
            int p = i;
            for (int r = i + 1; r < 3; r++) if (Math.abs(m[r][i]) > Math.abs(m[p][i])) p = r;
            double[] tmp = m[i]; m[i] = m[p]; m[p] = tmp;
            if (Math.abs(m[i][i]) < 1e-9) return false;
            for (int r = 0; r < 3; r++) {
                if (r == i) continue;
                double f = m[r][i] / m[i][i];
                for (int c = i; c < 4; c++) m[r][c] -= f * m[i][c];
            }
        }
        out[0] = (float) (m[0][3] / m[0][0]);
        out[1] = (float) (m[1][3] / m[1][1]);
        out[2] = (float) (m[2][3] / m[2][2]);
        return true;
    }

    // picture pixel <-> what the user sees (x right, y up, -1..1), the same convention as the pointer
    private float pixToDx(float x) { float d = (x + 0.5f) / GW * 2f - 1f; return rot180 ? -d : d; }
    private float pixToDy(float y) { float d = 1f - (y + 0.5f) / GH * 2f; return rot180 ? -d : d; }
    private float dxToPix(float d) { if (rot180) d = -d; return (d + 1f) * 0.5f * GW - 0.5f; }
    private float dyToPix(float d) { if (rot180) d = -d; return (1f - d) * 0.5f * GH - 0.5f; }
}
