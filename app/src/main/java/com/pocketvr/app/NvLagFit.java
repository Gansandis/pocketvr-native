package com.pocketvr.app;

/**
 * Measures, from the head's own movement, how much older the camera picture really is than its time stamp says (compared with the turn sensor), and how much the
 * camera's angle of view differs from what the app thinks. No Android classes: it can be tested on any computer.
 *
 * Every pair of pictures gives two things: M = how far the middle of the room moved in the picture (measured from the pixels), and P(t) = how far it SHOULD have moved
 * according to the turn sensor, when the sensor is read at the time t. If the sensor is read at the right time and the angle of view is right, M = P. So for each
 * possible extra delay t (-100 .. +100 ms) we ask how well  M = s * P(t)  fits over ALL the pairs of the last ten seconds (s is a free scale: the angle-of-view error).
 * The delay with the smallest error is the answer. The same idea as finding the delay between two recordings by sliding one over the other; it does not need a
 * step-by-step correction loop, so it cannot run away.
 *
 * A fit is only trusted when the head really moved (a still head tells nothing), the best delay is inside the tried range, and the error curve has a clear dip
 * (a flat curve = the head moved at a steady speed, where every delay looks the same).
 */
final class NvLagFit {
    static final int N = 21;
    static final double T0 = -100.0, DT = 10.0;              // candidate extra delays in ms: -100, -90, ... +100
    static double tau(int i) { return T0 + DT * i; }

    private final double[] smp = new double[N], spp = new double[N];
    private double smm = 0;
    private int n = 0;

    static final class Result {
        boolean ok;           // trusted
        double tauMs;         // extra delay found (positive = the picture is older than assumed)
        double scale;         // measured movement / sensor movement (1 = the angle of view is right)
        double sharp;         // how clear the dip is (0..1, share of the movement explained by the delay)
        double rms;           // typical movement per pair (picture units)
        int n;
        String why = "";
    }

    void reset() { java.util.Arrays.fill(smp, 0); java.util.Arrays.fill(spp, 0); smm = 0; n = 0; }
    int count() { return n; }

    /** one pair: measured movement (mx, my) and the sensor's movement for every candidate delay (px[i], py[i]) */
    void add(double mx, double my, double[] px, double[] py) {
        if (Double.isNaN(mx + my)) return;
        for (int i = 0; i < N; i++) if (Double.isNaN(px[i] + py[i])) return;
        smm += mx * mx + my * my;
        for (int i = 0; i < N; i++) { smp[i] += mx * px[i] + my * py[i]; spp[i] += px[i] * px[i] + py[i] * py[i]; }
        n++;
    }

    Result solve() {
        Result r = new Result();
        r.n = n;
        if (n < 50) { r.why = "ข้อมูลน้อย (" + n + ")"; return r; }
        r.rms = Math.sqrt(smm / n);
        if (r.rms < 0.012) { r.why = "หันหัวน้อยไป"; return r; }
        double[] err = new double[N];
        int best = -1;
        for (int i = 0; i < N; i++) {
            if (spp[i] < 1e-12) { err[i] = Double.MAX_VALUE; continue; }
            err[i] = smm - smp[i] * smp[i] / spp[i];                  // error with the best scale for this delay
            if (best < 0 || err[i] < err[best]) best = i;
        }
        if (best < 0) { r.why = "คำนวณไม่ได้"; return r; }
        if (best == 0 || best == N - 1) { r.why = "ค่าอยู่ขอบช่วง"; return r; }
        // a smooth dip: the neighbours 30 ms either side must be clearly worse
        int a = Math.max(0, best - 3), b = Math.min(N - 1, best + 3);
        double edge = 0.5 * (err[a] + err[b]);
        r.sharp = (edge - err[best]) / Math.max(smm, 1e-12);
        // the lowest point between the grid points (parabola through three neighbours)
        double e0 = err[best - 1], e1 = err[best], e2 = err[best + 1];
        double den = e0 - 2 * e1 + e2;
        double off = den > 1e-15 ? 0.5 * (e0 - e2) / den : 0.0;
        off = Math.max(-1.0, Math.min(1.0, off));
        r.tauMs = tau(best) + off * DT;
        r.scale = smp[best] / spp[best];
        if (r.sharp < 0.015) { r.why = "ไม่ชัด (หันหัวสม่ำเสมอเกินไป)"; return r; }
        if (r.scale < 0.6 || r.scale > 1.6) { r.why = "มุมมองผิดปกติ x" + String.format(java.util.Locale.US, "%.2f", r.scale); return r; }
        r.ok = true;
        return r;
    }
}
