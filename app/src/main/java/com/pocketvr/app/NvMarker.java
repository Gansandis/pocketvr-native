package com.pocketvr.app;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * v3.286: reads ArUco markers (the 4x4 dictionary, ids 0..49) from a grey picture and gives how far away each one is and how it is turned. Plain Java, no OpenCV, no Android.
 *
 * The steps: (1) a local threshold (the pixel is dark when it is darker than the mean of its neighbourhood) on the picture and on copies of it half, a quarter and an eighth
 * the size (so near and far markers both have a border thin enough for the local threshold); (2) the dark blobs that look like a square border: the corners are found
 * from the blob's convex hull; (3) the picture is sampled in a 6x6 grid through the four corners (the border must be all dark), the 4x4 middle read as 16 bits and
 * compared with the dictionary in the four turns; (4) the pose from the homography of the four corners and the camera's field of view (the marker's side in metres is
 * given by the caller).
 */
final class NvMarker {
    static final int[] CODES = {46386,3994,13101,39238,21662,31181,40494,50418,65242,53078,63889,4519,3767,10767,9393,9790,18021,26112,27742,30383,34443,45099,52437,56706,65095,38001,44260,42324,8483,13423,17429,22450,40655,61643,2222,2345,6261,1279,3574,7258,5912,10792,12940,14514,9448,12011,11583,19300,20526,20499};
    static final int HW = 14;                                           // half window of the local threshold, pixels (at every scale)

    static final class Hit {
        int id, scale;
        float[] x = new float[4], y = new float[4];                     // corners in the marker's own order (top-left, top-right, bottom-right, bottom-left), pixels of the picture given
        float sidePx;
        double[] r = new double[9];                                     // marker -> camera, row-major (x right, y down, z forward, as OpenCV)
        double[] t = new double[3];                                     // metres
        double dist, reproj;                                            // metres; pixels
    }

    /** @param g grey picture, w*h bytes; @param tanH tan(half of the horizontal field of view); @param sizeM the marker's side (black border to black border) in metres */
    // work space kept between pictures, so that a run makes (almost) no garbage for the collector to stop the app for
    private int[] wsII = new int[0], wsLab = new int[0], wsPar = new int[1024];
    private boolean[] wsDark = new boolean[0];
    private final byte[][] wsDown = new byte[4][];

    List<Hit> detect(byte[] g, int w, int h, double tanH, double sizeM) {
        List<Hit> all = new ArrayList<>();
        byte[] cur = g; int cw = w, ch = h, lvl = 0;
        for (int sc = 1; sc <= 8 && cw >= 80 && ch >= 45; sc *= 2) {
            findAt(cur, cw, ch, sc, g, w, h, tanH, sizeM, all);
            int nw = cw / 2, nh = ch / 2;
            if (wsDown[lvl] == null || wsDown[lvl].length < nw * nh) wsDown[lvl] = new byte[nw * nh];
            byte[] nx = wsDown[lvl++];
            for (int y = 0; y < nh; y++) for (int x = 0; x < nw; x++) {
                int i = 2 * y * cw + 2 * x;
                nx[y * nw + x] = (byte) (((cur[i] & 255) + (cur[i + 1] & 255) + (cur[i + cw] & 255) + (cur[i + cw + 1] & 255) + 2) >> 2);
            }
            cur = nx; cw = nw; ch = nh;
        }
        // the same marker found at two scales: keep the better one
        List<Hit> out = new ArrayList<>();
        for (Hit a : all) {
            boolean dup = false;
            for (int i = 0; i < out.size(); i++) {
                Hit b = out.get(i);
                if (b.id != a.id) continue;
                float ax = (a.x[0] + a.x[2]) * 0.5f, ay = (a.y[0] + a.y[2]) * 0.5f, bx = (b.x[0] + b.x[2]) * 0.5f, by = (b.y[0] + b.y[2]) * 0.5f;
                if (Math.hypot(ax - bx, ay - by) < 0.4 * Math.max(a.sidePx, b.sidePx)) { dup = true; if (a.reproj < b.reproj) out.set(i, a); break; }
            }
            if (!dup) out.add(a);
        }
        return out;
    }

    // ------------------------------------------------------------------ one scale
    private void findAt(byte[] c, int cw, int ch, int sc, byte[] g, int w, int h, double tanH, double sizeM, List<Hit> out) {
        // integral image
        if (wsII.length < (cw + 1) * (ch + 1)) wsII = new int[(cw + 1) * (ch + 1)];
        int[] ii = wsII;
        Arrays.fill(ii, 0, (cw + 1) * (ch + 1), 0);
        for (int y = 0; y < ch; y++) {
            int row = 0;
            for (int x = 0; x < cw; x++) { row += c[y * cw + x] & 255; ii[(y + 1) * (cw + 1) + x + 1] = ii[y * (cw + 1) + x + 1] + row; }
        }
        if (wsDark.length < cw * ch) wsDark = new boolean[cw * ch];
        boolean[] dark = wsDark;
        for (int y = 0; y < ch; y++) {
            int y0 = Math.max(0, y - HW), y1 = Math.min(ch, y + HW + 1);
            for (int x = 0; x < cw; x++) {
                int x0 = Math.max(0, x - HW), x1 = Math.min(cw, x + HW + 1);
                int sum = ii[y1 * (cw + 1) + x1] - ii[y0 * (cw + 1) + x1] - ii[y1 * (cw + 1) + x0] + ii[y0 * (cw + 1) + x0];
                int n = (x1 - x0) * (y1 - y0);
                dark[y * cw + x] = (c[y * cw + x] & 255) * n < sum - 10 * n;
            }
        }
        // connected blobs (8 neighbours), union-find
        if (wsLab.length < cw * ch) wsLab = new int[cw * ch];
        int[] lab = wsLab;
        Arrays.fill(lab, 0, cw * ch, 0);
        int[] par = wsPar; int nl = 1;
        for (int y = 0; y < ch; y++) for (int x = 0; x < cw; x++) {
            int i = y * cw + x;
            if (!dark[i]) continue;
            int a = x > 0 ? lab[i - 1] : 0, b = (y > 0 && x > 0) ? lab[i - cw - 1] : 0, d = y > 0 ? lab[i - cw] : 0, e = (y > 0 && x < cw - 1) ? lab[i - cw + 1] : 0;
            int m = 0;
            if (a != 0) m = a; else if (b != 0) m = b; else if (d != 0) m = d; else if (e != 0) m = e;
            if (m == 0) {
                if (nl >= par.length) wsPar = par = Arrays.copyOf(par, par.length * 2);
                par[nl] = nl; lab[i] = nl++;
            } else {
                lab[i] = m = find(par, m);
                if (a != 0) union(par, m, a); if (b != 0) union(par, m, b); if (d != 0) union(par, m, d); if (e != 0) union(par, m, e);
            }
        }
        int[] area = new int[nl], minx = new int[nl], maxx = new int[nl], miny = new int[nl], maxy = new int[nl];
        Arrays.fill(minx, Integer.MAX_VALUE); Arrays.fill(miny, Integer.MAX_VALUE); Arrays.fill(maxx, -1); Arrays.fill(maxy, -1);
        for (int y = 0; y < ch; y++) for (int x = 0; x < cw; x++) {
            int i = y * cw + x;
            if (lab[i] == 0) continue;
            int r = find(par, lab[i]); lab[i] = r;
            area[r]++; if (x < minx[r]) minx[r] = x; if (x > maxx[r]) maxx[r] = x; if (y < miny[r]) miny[r] = y; if (y > maxy[r]) maxy[r] = y;
        }
        // candidates: big enough, not cut by the picture's edge, not mostly empty box
        int[] cand = new int[nl]; int nc = 0;
        for (int r = 1; r < nl; r++) {
            if (par[r] != r || area[r] == 0) continue;
            int bw = maxx[r] - minx[r] + 1, bh = maxy[r] - miny[r] + 1;
            if (bw < 14 || bh < 14 || bw > 0.95 * ch || bh > 0.95 * ch) continue;
            if (minx[r] <= 0 || miny[r] <= 0 || maxx[r] >= cw - 1 || maxy[r] >= ch - 1) continue;
            if (area[r] < 0.18 * bw * bh || area[r] < 0.3 * bw * bw * 0.5) continue;
            if ((double) Math.max(bw, bh) / Math.min(bw, bh) > 3.0) continue;
            cand[nc++] = r;
        }
        // the biggest first, and no more than 40
        Integer[] ord = new Integer[nc];
        for (int k = 0; k < nc; k++) ord[k] = cand[k];
        Arrays.sort(ord, (p, q) -> Integer.compare(area[q], area[p]));
        for (int k = 0; k < Math.min(40, nc); k++) {
            int r = ord[k];
            double[] q = quadOf(lab, cw, r, minx[r], maxx[r], miny[r], maxy[r], area[r]);
            if (q == null) continue;
            Hit hit = decode(g, w, h, q, sc, tanH, sizeM);
            if (hit != null) out.add(hit);
        }
    }

    private static int find(int[] p, int a) { while (p[a] != a) { p[a] = p[p[a]]; a = p[a]; } return a; }
    private static void union(int[] p, int a, int b) { a = find(p, a); b = find(p, b); if (a != b) { if (a < b) p[b] = a; else p[a] = b; } }

    /** the four corners (x0,y0,...,x3,y3) of the blob, or null when it is not square-like */
    private static double[] quadOf(int[] lab, int cw, int r, int x0, int x1, int y0, int y1, int blobArea) {
        int n = 0;
        int[] px = new int[2 * (y1 - y0 + 1)], py = new int[2 * (y1 - y0 + 1)];
        for (int y = y0; y <= y1; y++) {
            int l = -1, rr = -1;
            for (int x = x0; x <= x1; x++) if (lab[y * cw + x] == r) { l = x; break; }
            if (l < 0) continue;
            for (int x = x1; x >= l; x--) if (lab[y * cw + x] == r) { rr = x; break; }
            px[n] = l; py[n++] = y;
            if (rr != l) { px[n] = rr; py[n++] = y; }
        }
        if (n < 8) return null;
        // convex hull (monotone chain) of the row ends
        Integer[] idx = new Integer[n];
        for (int i = 0; i < n; i++) idx[i] = i;
        final int[] fx = px, fy = py;
        Arrays.sort(idx, (a, b) -> fx[a] != fx[b] ? Integer.compare(fx[a], fx[b]) : Integer.compare(fy[a], fy[b]));
        int[] hull = new int[2 * n]; int k = 0;
        for (int i = 0; i < n; i++) {
            while (k >= 2 && cross(px, py, hull[k - 2], hull[k - 1], idx[i]) <= 0) k--;
            hull[k++] = idx[i];
        }
        for (int i = n - 2, t = k + 1; i >= 0; t = Math.max(t, k + 1), i--) {
            while (k >= t && cross(px, py, hull[k - 2], hull[k - 1], idx[i]) <= 0) k--;
            hull[k++] = idx[i];
        }
        k--;
        if (k < 4) return null;
        // the two farthest apart, then the farthest on each side
        int A = 0, B = 0; double best = -1;
        for (int i = 0; i < k; i++) for (int j = i + 1; j < k; j++) {
            double dx = px[hull[i]] - px[hull[j]], dy = py[hull[i]] - py[hull[j]], d = dx * dx + dy * dy;
            if (d > best) { best = d; A = hull[i]; B = hull[j]; }
        }
        int C = -1, D = -1; double cmax = 0, dmax = 0;
        double ax = px[A], ay = py[A], bx = px[B], by = py[B];
        for (int i = 0; i < k; i++) {
            double s = (bx - ax) * (py[hull[i]] - ay) - (by - ay) * (px[hull[i]] - ax);
            if (s > cmax) { cmax = s; C = hull[i]; } else if (-s > dmax) { dmax = -s; D = hull[i]; }
        }
        if (C < 0 || D < 0) return null;
        double[] qx = {ax, px[C], bx, px[D]}, qy = {ay, py[C], by, py[D]};
        // in turn around the middle
        double mx = (qx[0] + qx[1] + qx[2] + qx[3]) / 4, my = (qy[0] + qy[1] + qy[2] + qy[3]) / 4;
        Integer[] o = {0, 1, 2, 3};
        final double[] gx = qx, gy = qy; final double cx = mx, cy = my;
        Arrays.sort(o, (a, b) -> Double.compare(Math.atan2(gy[a] - cy, gx[a] - cx), Math.atan2(gy[b] - cy, gx[b] - cx)));
        double[] res = new double[8];
        for (int i = 0; i < 4; i++) { res[2 * i] = qx[o[i]]; res[2 * i + 1] = qy[o[i]]; }
        double qa = 0;
        for (int i = 0; i < 4; i++) { int j = (i + 1) & 3; qa += res[2 * i] * res[2 * j + 1] - res[2 * j] * res[2 * i + 1]; }
        if (qa < 0) {            // make it the same turn as the marker grid (0,0)-(6,0)-(6,6)-(0,6)
            double t0 = res[2], t1 = res[3]; res[2] = res[6]; res[3] = res[7]; res[6] = t0; res[7] = t1;
            qa = -qa;
        }
        qa *= 0.5;
        if (qa < 100) return null;
        double ratio = blobArea / qa;
        if (ratio < 0.38 || ratio > 1.0) return null;
        // the hull must hug the quad (a circle, a triangle or a bent shape fails here)
        double tol = 0.06 * Math.sqrt(qa) + 1.5;
        for (int i = 0; i < k; i++) {
            double worst = -1e9;
            for (int e = 0; e < 4; e++) {
                int f = (e + 1) & 3;
                double ex = res[2 * f] - res[2 * e], ey = res[2 * f + 1] - res[2 * e + 1], len = Math.hypot(ex, ey);
                double dd = (ex * (py[hull[i]] - res[2 * e + 1]) - ey * (px[hull[i]] - res[2 * e])) / len;      // + inside (same turn as the grid)
                double outward = -dd;
                if (outward > worst) worst = outward;
            }
            if (worst > tol) return null;
        }
        // sides must not differ too much
        double s0 = Math.hypot(res[2] - res[0], res[3] - res[1]), s1 = Math.hypot(res[4] - res[2], res[5] - res[3]), s2 = Math.hypot(res[6] - res[4], res[7] - res[5]), s3 = Math.hypot(res[0] - res[6], res[1] - res[7]);
        double mn = Math.min(Math.min(s0, s1), Math.min(s2, s3)), mxs = Math.max(Math.max(s0, s1), Math.max(s2, s3));
        if (mn < 0.3 * mxs) return null;
        return res;
    }

    private static long cross(int[] px, int[] py, int a, int b, int c) {
        return (long) (px[b] - px[a]) * (py[c] - py[a]) - (long) (py[b] - py[a]) * (px[c] - px[a]);
    }

    // ------------------------------------------------------------------ reading the grid and the pose
    private static Hit decode(byte[] g, int w, int h, double[] q, int sc, double tanH, double sizeM) {
        double[] qx = new double[4], qy = new double[4];
        for (int i = 0; i < 4; i++) { qx[i] = q[2 * i] * sc + (sc - 1) * 0.5; qy[i] = q[2 * i + 1] * sc + (sc - 1) * 0.5; }   // to the full picture
        double[] H = homography(new double[]{0, 6, 6, 0}, new double[]{0, 0, 6, 6}, qx, qy);
        if (H == null) return null;
        double[][] cell = new double[6][6];
        double lo = 1e9, hi = -1e9;
        for (int i = 0; i < 6; i++) for (int j = 0; j < 6; j++) {
            double s = 0;
            for (int a = -1; a <= 1; a++) for (int b = -1; b <= 1; b++) {
                double u = j + 0.5 + 0.22 * a, v = i + 0.5 + 0.22 * b, dn = H[6] * u + H[7] * v + 1;
                s += bil(g, w, h, (H[0] * u + H[1] * v + H[2]) / dn, (H[3] * u + H[4] * v + H[5]) / dn);
            }
            cell[i][j] = s / 9; lo = Math.min(lo, cell[i][j]); hi = Math.max(hi, cell[i][j]);
        }
        if (hi - lo < 30) return null;
        double thr = otsu(cell);
        // the border: all dark
        for (int i = 0; i < 6; i++) for (int j = 0; j < 6; j++) if ((i == 0 || j == 0 || i == 5 || j == 5) && cell[i][j] >= thr) return null;
        // the white margin around the marker: a square found INSIDE a bigger black pattern has none. A home print often has a thin margin on one side
        // (or the table behind the paper is dark), so three of the four sides being light is enough.
        {
            int lightSides = 0;
            for (int side = 0; side < 4; side++) {
                double best = 0;
                for (int ring = 0; ring < 2; ring++) {                    // just outside (a thin print margin) and a little further (a blurred small marker)
                    double off = ring == 0 ? 0.22 : 0.5, qs = 0;
                    for (int k = 0; k < 6; k++) {
                        double a = k + 0.5, u, v;
                        switch (side) { case 0: u = a; v = -off; break; case 1: u = 6 + off; v = a; break; case 2: u = a; v = 6 + off; break; default: u = -off; v = a; }
                        double dn = H[6] * u + H[7] * v + 1;
                        qs += bil(g, w, h, (H[0] * u + H[1] * v + H[2]) / dn, (H[3] * u + H[4] * v + H[5]) / dn);
                    }
                    best = Math.max(best, qs / 6);
                }
                if (best >= thr + 0.1 * (hi - thr)) lightSides++;
            }
            if (lightSides < 3) return null;
        }
        int[][] bit = new int[4][4];
        for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++) bit[i][j] = cell[i + 1][j + 1] >= thr ? 1 : 0;
        // the four turns: the marker's top-left may be any of the four corners
        for (int rot = 0; rot < 4; rot++) {
            int code = 0;
            for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++) code = (code << 1) | bit[i][j];
            for (int id = 0; id < CODES.length; id++) {
                if (CODES[id] != code) continue;
                // the grid read turned `rot` times clockwise equals the marker: the marker's top-left is the picture corner number (4 - rot) % 4 of the quad
                Hit hit = new Hit();
                hit.id = id; hit.scale = sc;
                int first = (4 - rot) & 3;
                for (int i = 0; i < 4; i++) { hit.x[i] = (float) qx[(first + i) & 3]; hit.y[i] = (float) qy[(first + i) & 3]; }
                hit.sidePx = (float) (Math.hypot(hit.x[1] - hit.x[0], hit.y[1] - hit.y[0]) + Math.hypot(hit.x[2] - hit.x[1], hit.y[2] - hit.y[1]) + Math.hypot(hit.x[3] - hit.x[2], hit.y[3] - hit.y[2]) + Math.hypot(hit.x[0] - hit.x[3], hit.y[0] - hit.y[3])) / 4f;
                refineCorners(g, w, h, hit);
                pose(hit, w, h, tanH, sizeM);
                return hit;
            }
            int[][] nb = new int[4][4];                                  // turn the bits a quarter clockwise
            for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++) nb[j][3 - i] = bit[i][j];
            bit = nb;
        }
        return null;
    }

    private static double otsu(double[][] c) {
        double[] v = new double[36]; int n = 0;
        for (double[] r : c) for (double x : r) v[n++] = x;
        Arrays.sort(v);
        double bestT = (v[0] + v[35]) / 2, bestS = -1;
        for (int k = 1; k < 36; k++) {
            double m0 = 0, m1 = 0;
            for (int i = 0; i < k; i++) m0 += v[i]; m0 /= k;
            for (int i = k; i < 36; i++) m1 += v[i]; m1 /= (36 - k);
            double s = k * (36 - k) * (m1 - m0) * (m1 - m0);
            if (s > bestS) { bestS = s; bestT = (v[k - 1] + v[k]) / 2; }
        }
        return bestT;
    }

    private static double bil(byte[] g, int w, int h, double x, double y) {
        if (x < 0) x = 0; if (y < 0) y = 0; if (x > w - 1.001) x = w - 1.001; if (y > h - 1.001) y = h - 1.001;
        int ix = (int) x, iy = (int) y; double fx = x - ix, fy = y - iy;
        int i = iy * w + ix;
        double a = (g[i] & 255) * (1 - fx) + (g[i + 1] & 255) * fx, b = (g[i + w] & 255) * (1 - fx) + (g[i + w + 1] & 255) * fx;
        return a * (1 - fy) + b * fy;
    }

    /** homography mapping (sx,sy) to (dx,dy), four points, h33 = 1; null when it cannot be solved */
    static double[] homography(double[] sx, double[] sy, double[] dx, double[] dy) {
        double[][] m = new double[8][9];
        for (int i = 0; i < 4; i++) {
            m[2 * i][0] = sx[i]; m[2 * i][1] = sy[i]; m[2 * i][2] = 1; m[2 * i][6] = -dx[i] * sx[i]; m[2 * i][7] = -dx[i] * sy[i]; m[2 * i][8] = dx[i];
            m[2 * i + 1][3] = sx[i]; m[2 * i + 1][4] = sy[i]; m[2 * i + 1][5] = 1; m[2 * i + 1][6] = -dy[i] * sx[i]; m[2 * i + 1][7] = -dy[i] * sy[i]; m[2 * i + 1][8] = dy[i];
        }
        for (int c = 0; c < 8; c++) {
            int p = c;
            for (int r = c + 1; r < 8; r++) if (Math.abs(m[r][c]) > Math.abs(m[p][c])) p = r;
            if (Math.abs(m[p][c]) < 1e-12) return null;
            double[] t = m[c]; m[c] = m[p]; m[p] = t;
            for (int r = 0; r < 8; r++) {
                if (r == c) continue;
                double f = m[r][c] / m[c][c];
                for (int k = c; k < 9; k++) m[r][k] -= f * m[c][k];
            }
        }
        double[] H = new double[9];
        for (int i = 0; i < 8; i++) H[i] = m[i][8] / m[i][i];
        H[8] = 1;
        return H;
    }

    /** the marker's place from the four corners: camera x right, y down, z forward (OpenCV); the marker's x right, y down, z into the paper */
    private static void pose(Hit hit, int w, int h, double tanH, double sizeM) {
        double f = ((w - 1) * 0.5) / tanH, cx = (w - 1) * 0.5, cy = (h - 1) * 0.5, hs = sizeM / 2;
        double[] X = {-hs, hs, hs, -hs}, Y = {-hs, -hs, hs, hs}, un = new double[4], vn = new double[4];
        for (int i = 0; i < 4; i++) { un[i] = (hit.x[i] - cx) / f; vn[i] = (hit.y[i] - cy) / f; }
        double[] H = homography(X, Y, un, vn);
        if (H == null) { hit.dist = Double.NaN; return; }
        double[] h1 = {H[0], H[3], H[6]}, h2 = {H[1], H[4], H[7]}, h3 = {H[2], H[5], H[8]};
        double lam = 2.0 / (norm(h1) + norm(h2));
        double sg = (h3[2] * lam) < 0 ? -1 : 1;
        double[] r1 = {sg * lam * h1[0], sg * lam * h1[1], sg * lam * h1[2]}, r2 = {sg * lam * h2[0], sg * lam * h2[1], sg * lam * h2[2]};
        double[] t = {sg * lam * h3[0], sg * lam * h3[1], sg * lam * h3[2]};
        double[] r3 = {r1[1] * r2[2] - r1[2] * r2[1], r1[2] * r2[0] - r1[0] * r2[2], r1[0] * r2[1] - r1[1] * r2[0]};
        double[] R = {r1[0], r2[0], r3[0], r1[1], r2[1], r3[1], r1[2], r2[2], r3[2]};
        for (int it = 0; it < 10; it++) {                                // the nearest true turn
            double[] inv = inv3(R);
            if (inv == null) break;
            for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) R[3 * i + j] = 0.5 * (R[3 * i + j] + inv[3 * j + i]);
        }
        hit.r = R; hit.t = t; hit.dist = norm(t);
        double e = 0;
        for (int i = 0; i < 4; i++) {
            double xc = R[0] * X[i] + R[1] * Y[i] + t[0], yc = R[3] * X[i] + R[4] * Y[i] + t[1], zc = R[6] * X[i] + R[7] * Y[i] + t[2];
            e += Math.hypot(cx + f * xc / zc - hit.x[i], cy + f * yc / zc - hit.y[i]);
        }
        hit.reproj = e / 4;
        refinePose(hit, X, Y, f, cx, cy);
    }

    /** a few Levenberg-Marquardt steps on the six numbers of the pose to make the corners fall where they were seen */
    private static void refinePose(Hit hit, double[] X, double[] Y, double f, double cx, double cy) {
        double[] R = hit.r.clone(), t = hit.t.clone();
        double lam = 1e-3, cur = cost(R, t, X, Y, hit, f, cx, cy);
        for (int it = 0; it < 12; it++) {
            double[][] J = new double[8][6]; double[] r0 = resid(R, t, X, Y, hit, f, cx, cy);
            for (int p = 0; p < 6; p++) {
                double[] R2 = R, t2 = t.clone(); double eps = p < 3 ? 1e-4 : 1e-4 * Math.max(0.1, hit.dist);
                if (p < 3) { double[] d = new double[3]; d[p] = eps; R2 = mul(rodrigues(d), R); } else t2[p - 3] += eps;
                double[] r1 = resid(R2, t2, X, Y, hit, f, cx, cy);
                for (int k = 0; k < 8; k++) J[k][p] = (r1[k] - r0[k]) / eps;
            }
            double[][] A = new double[6][7];
            for (int i = 0; i < 6; i++) {
                for (int j = 0; j < 6; j++) { double s = 0; for (int k = 0; k < 8; k++) s += J[k][i] * J[k][j]; A[i][j] = s; }
                double b = 0; for (int k = 0; k < 8; k++) b += J[k][i] * r0[k];
                A[i][6] = -b; A[i][i] *= (1 + lam);
            }
            double[] dx = solve6(A);
            if (dx == null) break;
            double[] Rn = mul(rodrigues(new double[]{dx[0], dx[1], dx[2]}), R), tn = {t[0] + dx[3], t[1] + dx[4], t[2] + dx[5]};
            if (tn[2] <= 0) { lam *= 10; continue; }
            double c2 = cost(Rn, tn, X, Y, hit, f, cx, cy);
            if (c2 < cur) { R = Rn; t = tn; cur = c2; lam = Math.max(1e-6, lam * 0.3); } else lam *= 10;
            if (lam > 1e6) break;
        }
        hit.r = R; hit.t = t; hit.dist = norm(t); hit.reproj = Math.sqrt(cur / 4);
    }

    private static double[] resid(double[] R, double[] t, double[] X, double[] Y, Hit hit, double f, double cx, double cy) {
        double[] r = new double[8];
        for (int i = 0; i < 4; i++) {
            double xc = R[0] * X[i] + R[1] * Y[i] + t[0], yc = R[3] * X[i] + R[4] * Y[i] + t[1], zc = R[6] * X[i] + R[7] * Y[i] + t[2];
            r[2 * i] = cx + f * xc / zc - hit.x[i]; r[2 * i + 1] = cy + f * yc / zc - hit.y[i];
        }
        return r;
    }
    private static double cost(double[] R, double[] t, double[] X, double[] Y, Hit hit, double f, double cx, double cy) {
        double[] r = resid(R, t, X, Y, hit, f, cx, cy); double s = 0;
        for (double v : r) s += v * v;
        return s;
    }
    private static double[] rodrigues(double[] w) {
        double th = Math.sqrt(w[0] * w[0] + w[1] * w[1] + w[2] * w[2]);
        if (th < 1e-12) return new double[]{1, 0, 0, 0, 1, 0, 0, 0, 1};
        double x = w[0] / th, y = w[1] / th, z = w[2] / th, c = Math.cos(th), s = Math.sin(th), v = 1 - c;
        return new double[]{c + x * x * v, x * y * v - z * s, x * z * v + y * s, y * x * v + z * s, c + y * y * v, y * z * v - x * s, z * x * v - y * s, z * y * v + x * s, c + z * z * v};
    }
    private static double[] mul(double[] a, double[] b) {
        double[] r = new double[9];
        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) { double s = 0; for (int k = 0; k < 3; k++) s += a[3 * i + k] * b[3 * k + j]; r[3 * i + j] = s; }
        return r;
    }
    private static double[] solve6(double[][] m) {
        int n = 6;
        for (int c = 0; c < n; c++) {
            int p = c;
            for (int r = c + 1; r < n; r++) if (Math.abs(m[r][c]) > Math.abs(m[p][c])) p = r;
            if (Math.abs(m[p][c]) < 1e-14) return null;
            double[] tmp = m[c]; m[c] = m[p]; m[p] = tmp;
            for (int r = 0; r < n; r++) {
                if (r == c) continue;
                double fct = m[r][c] / m[c][c];
                for (int k = c; k <= n; k++) m[r][k] -= fct * m[c][k];
            }
        }
        double[] x = new double[n];
        for (int i = 0; i < n; i++) x[i] = m[i][n] / m[i][i];
        return x;
    }


    /** the four corners to a fraction of a pixel: a line is fitted to each side from the place where the picture goes from dark to light, the lines are crossed */
    private static void refineCorners(byte[] g, int w, int h, Hit hit) {
        double[][] ln = new double[4][];                                  // each side as  a*x + b*y = c  with (a,b) unit
        for (int e = 0; e < 4; e++) {
            int f = (e + 1) & 3;
            double px = hit.x[e], py = hit.y[e], qx = hit.x[f], qy = hit.y[f], len = Math.hypot(qx - px, qy - py);
            if (len < 12) return;
            double dx = (qx - px) / len, dy = (qy - py) / len, nx = -dy, ny = dx;
            int ns = (int) Math.max(6, Math.min(24, len / 4));
            double rad = Math.max(1.6, Math.min(6.0, 0.07 * len));
            double[] ox = new double[ns], oy = new double[ns]; int m = 0;
            for (int k = 0; k < ns; k++) {
                double t = 0.12 + 0.76 * (k + 0.5) / ns, sx = px + (qx - px) * t, sy = py + (qy - py) * t;
                int np = (int) Math.round(2 * rad / 0.5) + 1;
                double[] pr = new double[np];
                for (int i = 0; i < np; i++) { double o = -rad + 0.5 * i; pr[i] = bil(g, w, h, sx + nx * o, sy + ny * o); }
                int bi = -1; double bg = 0;
                for (int i = 1; i < np - 1; i++) { double gr = Math.abs(pr[i + 1] - pr[i - 1]); if (gr > bg) { bg = gr; bi = i; } }
                if (bi < 0 || bg < 20) continue;                              // no clear dark/light edge here
                double a = Math.abs(pr[bi] - pr[bi - 1]), c = Math.abs(pr[bi + 1] - pr[bi]), sub = 0;
                double den = a - 2 * Math.abs(pr[bi + 1] - pr[bi - 1]) * 0 + 0;
                // the centre of the steepest part: weighted by the gradient of the three neighbouring steps
                double g0 = Math.abs(pr[bi] - pr[bi - 1]), g1 = Math.abs(pr[bi + 1] - pr[bi]);
                double centre = -rad + 0.5 * bi - 0.25 + 0.5 * (g1 / Math.max(1e-9, g0 + g1));
                ox[m] = sx + nx * centre; oy[m] = sy + ny * centre; m++;
            }
            if (m < 5) return;
            // the line through the points; points far off the line are dropped once
            double[] L = fitLine(ox, oy, m, null);
            boolean[] keep = new boolean[m]; int kc = 0;
            for (int i = 0; i < m; i++) { keep[i] = Math.abs(L[0] * ox[i] + L[1] * oy[i] - L[2]) < 1.2; if (keep[i]) kc++; }
            if (kc < 5) return;
            ln[e] = fitLine(ox, oy, m, keep);
        }
        double[] nx = new double[4], ny = new double[4];
        for (int i = 0; i < 4; i++) {
            double[] a = ln[(i + 3) & 3], b = ln[i];                       // the sides that meet at corner i
            double det = a[0] * b[1] - a[1] * b[0];
            if (Math.abs(det) < 0.2) return;
            nx[i] = (a[2] * b[1] - a[1] * b[2]) / det; ny[i] = (a[0] * b[2] - a[2] * b[0]) / det;
            if (Math.hypot(nx[i] - hit.x[i], ny[i] - hit.y[i]) > 0.1 * hit.sidePx + 2.0) return;   // it moved too far: do not trust
        }
        for (int i = 0; i < 4; i++) { hit.x[i] = (float) nx[i]; hit.y[i] = (float) ny[i]; }
        hit.sidePx = (float) ((Math.hypot(hit.x[1] - hit.x[0], hit.y[1] - hit.y[0]) + Math.hypot(hit.x[2] - hit.x[1], hit.y[2] - hit.y[1]) + Math.hypot(hit.x[3] - hit.x[2], hit.y[3] - hit.y[2]) + Math.hypot(hit.x[0] - hit.x[3], hit.y[0] - hit.y[3])) / 4);
    }

    /** the line a*x + b*y = c (unit normal) through the points (the ones marked in keep, or all) by least squares on the distance */
    private static double[] fitLine(double[] x, double[] y, int n, boolean[] keep) {
        double mx = 0, my = 0; int c = 0;
        for (int i = 0; i < n; i++) if (keep == null || keep[i]) { mx += x[i]; my += y[i]; c++; }
        mx /= c; my /= c;
        double sxx = 0, sxy = 0, syy = 0;
        for (int i = 0; i < n; i++) if (keep == null || keep[i]) { double dx = x[i] - mx, dy = y[i] - my; sxx += dx * dx; sxy += dx * dy; syy += dy * dy; }
        double th = 0.5 * Math.atan2(2 * sxy, sxx - syy);                  // direction of the line
        double a = -Math.sin(th), b = Math.cos(th);                        // normal... of a line along (cos, sin)
        a = Math.sin(th); b = -Math.cos(th);
        return new double[]{a, b, a * mx + b * my};
    }

    private static double norm(double[] a) { return Math.sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]); }

    private static double[] inv3(double[] m) {
        double a = m[0], b = m[1], c = m[2], d = m[3], e = m[4], f = m[5], g = m[6], h = m[7], i = m[8];
        double A = e * i - f * h, B = -(d * i - f * g), C = d * h - e * g, det = a * A + b * B + c * C;
        if (Math.abs(det) < 1e-12) return null;
        double s = 1 / det;
        return new double[]{A * s, -(b * i - c * h) * s, (b * f - c * e) * s, B * s, (a * i - c * g) * s, -(a * f - c * d) * s, C * s, -(a * h - b * g) * s, (a * e - b * d) * s};
    }
}
