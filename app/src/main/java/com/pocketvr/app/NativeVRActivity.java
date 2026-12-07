package com.pocketvr.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.opengl.GLSurfaceView;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

/** Separate native VR screen: own camera, own hand model, own drawing. Tap top-left = split/full, top-right = lens strength, back = return. */
public class NativeVRActivity extends Activity implements VRRenderer.Host, NvCam.Listener {
    private GLSurfaceView gl;
    private VRRenderer rend;
    private NvCam cam;
    private NvDepth depth;
    private volatile String benchTxt = "";
    private boolean benching = false;

    /** v3.278: one tap, real numbers: the hand model on the graphics chip and on the processor, one after the other, each for 6 s after a short warm-up; then the setting is put back */
    private void benchHands() {
        if (benching || cam == null || hands == null) return;
        benching = true;
        final boolean keep = cam.handsGpu;
        final float[][] acc = new float[2][3];             // [mode][sumMs, sumHz, n]
        final String[] nm = {"GPU", "CPU"};
        benchTxt = "วัดโมเดลมือ: เริ่ม… ชูมือค้างไว้ในภาพ";
        final Runnable[] phase = new Runnable[1];
        final int[] mode = {0};
        phase[0] = () -> {
            final int m = mode[0];
            cam.handsGpu = (m == 0);
            benchTxt = "วัดโมเดลมือ: กำลังวัด " + nm[m] + " … (ชูมือค้างไว้)";
            for (int i = 0; i < 12; i++) {                 // warm-up 3 s (the model is opened again), then samples every 0.5 s for 6 s
                final boolean sample = i >= 6;
                ui.postDelayed(() -> {
                    if (sample && hands.inferMs > 1f) { acc[m][0] += hands.inferMs; acc[m][1] += cam.detHz; acc[m][2] += 1f; }
                }, 500L * (i + 1));
            }
            ui.postDelayed(() -> {
                if (m == 0) { mode[0] = 1; phase[0].run(); return; }
                cam.handsGpu = keep;
                StringBuilder sb = new StringBuilder("วัดโมเดลมือ (เสร็จ): ");
                for (int k = 0; k < 2; k++) {
                    float n = Math.max(1f, acc[k][2]);
                    sb.append(nm[k]).append(' ').append(Math.round(acc[k][0] / n)).append(" ms / ").append(String.format(java.util.Locale.US, "%.1f", acc[k][1] / n)).append(" Hz").append(k == 0 ? "  |  " : "");
                }
                sb.append("  (อุณหภูมิ ").append(String.format(java.util.Locale.US, "%.0f", tempC)).append("°C; ตั้งกลับเป็น ").append(keep ? "GPU" : "CPU").append(")");
                benchTxt = sb.toString();
                benching = false;
            }, 6500L);
        };
        phase[0].run();
    }
    private NvHands hands;
    private TextView hud;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile String err = "";
    private boolean hudOn = true;
    private android.hardware.SensorManager sm;
    private android.hardware.Sensor rotSensor;
    private android.hardware.Sensor magSensor;
    public volatile boolean compass = true;                  // the compass sensor slowly corrects the turn sensor's sideways drift
    private volatile float dbgYaw = 0f, dbgAdj = 0f;          // (shown in the HUD) the sideways turn put on the sensor's picture, and the part of it from the holding of the facing
    private volatile float dbgTurn = 0f, dbgSlow = 0f; private volatile boolean dbgLock = false; private volatile int dbgAcc = 0, dbgType = 0;   // (HUD) how fast the sensor says the head turns, whether the facing is being held
    private final android.hardware.SensorEventListener sl = new android.hardware.SensorEventListener() {
        private final float[] r = new float[16], o = new float[16], gm = new float[16], out = new float[16];
        private boolean haveG = false, haveD = false;
        private double delta = 0;                            // radians: how far the turn sensor has drifted from the compass
        private long lastMagT = 0, prevT = 0;
        private double tgtF = 0, turnRate = 0, slow = 0, adj = 0, hRef = 0;
        private boolean lock = false, havePrev2 = false;
        private static final int HN = 96;                    // the last ~0.5 s of readings
        private final float[][] hm = new float[HN][16];
        private final long[] ht = new long[HN];
        private final double[] hAdj = new double[HN];
        private int hw = 0, hc = 0;
        private double catchUp = 0.0;                        // (rad) given back after a swallowed turn, fading out
        private long prevT2 = 0;
        private final float[] prev2 = new float[16];
        private final float[] prev = new float[16];
        private boolean havePrev = false;
        /** the angle between two turns (rad) from the DIFFERENCE of the matrices: ||A-B||^2 = 8 sin^2(angle/2); acos of the trace cannot see below ~0.03 deg in a float */
        private double angBetween(float[] a, float[] b) {
            double d = 0;
            for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) { double x = (double) a[j * 4 + i] - (double) b[j * 4 + i]; d += x * x; }
            return 2.0 * Math.asin(Math.min(1.0, Math.sqrt(d / 8.0)));
        }
        private float[] mapped(float[] values) {
            android.hardware.SensorManager.getRotationMatrixFromVector(r, values);
            int rot = getWindowManager().getDefaultDisplay().getRotation();
            if (rot == android.view.Surface.ROTATION_90) { android.hardware.SensorManager.remapCoordinateSystem(r, android.hardware.SensorManager.AXIS_Y, android.hardware.SensorManager.AXIS_MINUS_X, o); return o; }
            if (rot == android.view.Surface.ROTATION_270) { android.hardware.SensorManager.remapCoordinateSystem(r, android.hardware.SensorManager.AXIS_MINUS_Y, android.hardware.SensorManager.AXIS_X, o); return o; }
            return r;
        }
        private double heading(float[] m) { return Math.atan2(-m[6], -m[2]); }   // where the back camera points, turned about "up"
        @Override public void onSensorChanged(android.hardware.SensorEvent e) {
            try {
                boolean isMag = magSensor != null && e.sensor.getType() == android.hardware.Sensor.TYPE_ROTATION_VECTOR && rotSensor != null && rotSensor.getType() == android.hardware.Sensor.TYPE_GAME_ROTATION_VECTOR;
                float[] m = mapped(e.values);
                if (isMag) {
                    if (!haveG || e.accuracy < 2) return;
                    if (Math.abs(m[10]) > 0.8f || Math.abs(gm[10]) > 0.8f) return;       // looking straight up/down: the turn angle is undefined
                    double tgt = heading(m) - heading(gm);
                    while (tgt > Math.PI) tgt -= 2 * Math.PI;
                    while (tgt < -Math.PI) tgt += 2 * Math.PI;
                    long now = e.timestamp;
                    double dt = lastMagT == 0 ? 0 : Math.min(0.5, (now - lastMagT) / 1e9);
                    lastMagT = now;
                    if (!haveD) { delta = tgt; tgtF = tgt; haveD = true; }
                    else if (compass) {
                        // the compass inside a VR box is disturbed by its magnets and the phone's own parts, so its reading wanders: it is smoothed over ~4 s, and the
                        // view is only nudged while you are really turning your head (the nudge hides in the motion), never while you look at a still screen
                        double d = tgt - tgtF;
                        while (d > Math.PI) d -= 2 * Math.PI;
                        while (d < -Math.PI) d += 2 * Math.PI;
                        tgtF += d * Math.min(1.0, dt / 4.0);
                        double err = tgtF - delta;
                        while (err > Math.PI) err -= 2 * Math.PI;
                        while (err < -Math.PI) err += 2 * Math.PI;
                        if (turnRate > 0.35 && Math.abs(err) > Math.toRadians(1.5)) {
                            double step = err * dt / 8.0;
                            double mx = Math.toRadians(0.4) * dt;
                            delta += Math.max(-mx, Math.min(mx, step));
                        }
                    }
                    return;
                }
                if (havePrev) {                                                 // how fast the head turns now (rad/s), smoothed
                    double ang = angBetween(m, prev);
                    double dts = (e.timestamp - prevT) / 1e9;
                    if (dts > 0 && dts < 0.1) turnRate = turnRate * 0.9 + (ang / dts) * 0.1;
                }
                System.arraycopy(m, 0, prev, 0, 16); prevT = e.timestamp; havePrev = true;
                System.arraycopy(m, 0, gm, 0, 16);
                haveG = true;
                // when the head is still (under ~1 degree a second for a while) the picture must not creep: whatever slow turn the sensor still reports is its drift,
                // so the facing is held where it was and the creep is taken out (it is the same sideways drift for every window, whatever its cause)
                {
                    // The sensor is read 200 times a second and every reading has a little noise: measured from one reading to the next that noise looks like a turn of 3-4 degrees
                    // a second even when the head is quite still, so the "still" test never passed and the facing was never held (the pictures slid on slowly). The turn is
                    // now taken over about 0.15 s (the noise shrinks to a fraction of a degree a second), and when the head starts to turn again the little that was swallowed
                    // while that was being noticed is given back smoothly.
                    System.arraycopy(m, 0, hm[hw], 0, 16); ht[hw] = e.timestamp; hAdj[hw] = adj; hw = (hw + 1) % HN; if (hc < HN) hc++;
                    int oi = -1;
                    for (int k = 2; k <= hc; k++) {
                        int ix = (hw - k + HN) % HN;
                        if ((e.timestamp - ht[ix]) / 1e9 >= 0.15) { oi = ix; break; }
                    }
                    double dtC = prevT2 == 0 ? 0 : Math.min(0.2, (e.timestamp - prevT2) / 1e9);
                    prevT2 = e.timestamp;
                    if (catchUp != 0.0) { catchUp *= Math.exp(-dtC / 0.10); if (Math.abs(catchUp) < 1e-5) catchUp = 0.0; }
                    boolean vg = vis.good;
                    if (vg) {
                        // the picture of the room tells a drift from a slow real turn, so the facing is not held any more: what the hold had swallowed is given back slowly
                        if (lock) { lock = false; adj += catchUp; catchUp = 0.0; }
                        adj *= Math.exp(-dtC / 3.0);
                        if (Math.abs(adj) < 1e-5) adj = 0.0;
                    }
                    if (oi >= 0 && !vg) {
                        double ang2 = angBetween(m, hm[oi]);
                        slow = ang2 / Math.max(0.05, (e.timestamp - ht[oi]) / 1e9);
                        boolean flat = Math.abs(m[10]) <= 0.8f;                           // the turn angle is undefined looking straight up or down
                        if (slow < (lock ? 0.035 : 0.02) && flat) {
                            double hh = heading(m);
                            double base = compass && haveD ? delta : 0.0;
                            if (!lock) { lock = true; adj += catchUp; catchUp = 0.0; hRef = hh + base + adj; }
                            adj = hRef - hh - base;
                            while (adj > Math.PI) adj -= 2 * Math.PI;
                            while (adj < -Math.PI) adj += 2 * Math.PI;
                        } else if (lock) {
                            lock = false;                                                 // the head turns: what was swallowed in the last 0.15 s is given back over a moment
                            double back = hAdj[oi];
                            double diff = adj - back;
                            while (diff > Math.PI) diff -= 2 * Math.PI;
                            while (diff < -Math.PI) diff += 2 * Math.PI;
                            adj = back; catchUp = diff;
                        }
                    }
                }
                double visA = vis.step(motion, System.nanoTime() / 1000000L);
                double yawT = (compass && haveD ? delta : 0.0) + adj + catchUp + visA;
                dbgYaw = (float) Math.toDegrees(yawT); dbgAdj = (float) Math.toDegrees(adj);
                dbgTurn = (float) Math.toDegrees(turnRate); dbgSlow = (float) Math.toDegrees(slow); dbgLock = lock; dbgAcc = e.accuracy; dbgType = e.sensor.getType();
                if (yawT != 0.0) {
                    float c = (float) Math.cos(yawT), s = (float) Math.sin(yawT);
                    System.arraycopy(m, 0, out, 0, 16);
                    for (int k = 0; k < 4; k++) { out[k] = c * m[k] - s * m[4 + k]; out[4 + k] = s * m[k] + c * m[4 + k]; }
                    rend.setRotation(out);
                } else rend.setRotation(m);
                if (motion != null && motion.wanted()) motion.pushRot(android.os.SystemClock.elapsedRealtimeNanos(), rend.rotCopy());       // when it ARRIVED: the same time the renderer files the turn under
            } catch (Throwable ignored) { }
        }
        @Override public void onAccuracyChanged(android.hardware.Sensor s, int acc) { }
    };
    private final NvUi menu = new NvUi();
    private VRRenderer.Win wMenu, wClock, wStats, wKeys, wFruit, wSword, wSword3, wGun;
    private NvSword3D sword3o;                 // the sword game (its 3D world)
    private NvGunWorld gunWorld;                // the gun game
    private NvGunWindow gunWin;
    private int gunPrevHands = -1;              // how many hands were asked for before the gun game raised it to two
    private NvKeyboard kbd;
    private NvMedia media;
    private NvSettings settings;
    private VRRenderer.Win wSet;
    private NvVideo video;
    private VRRenderer.Win wMedia, wVideo;
    private final java.util.concurrent.ExecutorService bgIo = java.util.concurrent.Executors.newSingleThreadExecutor();
    private final NvBrowser[] brs = new NvBrowser[3];             // up to three browser windows at once
    private final VRRenderer.Win[] bws = new VRRenderer.Win[3];
    private static final float[] BYAW = {0f, 52f, -52f};
    private NvMotion motion;
    private final NvVisYaw vis = new NvVisYaw();                // takes the slow sideways drift out of the turn sensor with the help of the camera picture
    private final long t0 = System.currentTimeMillis();
    private boolean swRunning = false;
    private long swStart = 0, swAcc = 0;
    // ---- heat and battery: read the battery temperature and the phone's own heat level; when it gets warm, draw / look for hands a bit less often ----
    private int eco = 1;                                    // 0 off, 1 automatic, 2 always light (45 fps), 3 always lighter (30 fps)
    private int ecoLevel = 0;                               // what is applied now: 0 none, 1 = 45 fps, 2 = 30 fps
    private float tempC = 0f;
    private int thermal = 0;
    private long ecoHotT = 0;

    private void updateEco(long nowMs) {
        try {
            android.content.Intent bi = registerReceiver(null, new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
            if (bi != null) tempC = bi.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0) / 10f;
        } catch (Throwable ignored) { }
        try {
            if (android.os.Build.VERSION.SDK_INT >= 29) thermal = ((android.os.PowerManager) getSystemService(POWER_SERVICE)).getCurrentThermalStatus();
        } catch (Throwable ignored) { }
        int want = (thermal >= 3 || tempC >= 44f) ? 2 : ((thermal >= 2 || tempC >= 41f) ? 1 : 0);
        int old = ecoLevel;
        if (eco == 0) ecoLevel = 0;
        else if (eco == 2) ecoLevel = 1;
        else if (eco == 3) ecoLevel = 2;
        else {
            if (want >= ecoLevel) ecoHotT = nowMs;
            if (want > ecoLevel) ecoLevel = want;
            else if (want < ecoLevel && nowMs - ecoHotT > 40000) ecoLevel = want;       // only after it has been cooler for 40 s
        }
        if (ecoLevel != old && menu != null) menu.toast(ecoLevel > old ? "เครื่องอุ่น: ลดความเร็วเพื่อประหยัดความร้อน" : "กลับเป็นความเร็วปกติ");
        rend.fpsCap = ecoLevel == 0 ? 0 : (ecoLevel == 1 ? 45 : 30);
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (cam != null && rend != null) {
                float f = rend.fps;
                long p = cam.detPaceMs;
                updateEco(System.currentTimeMillis());
                updateStatus();
                float fcap = rend.fpsCap;                                  // judge the drawing speed against what is asked of it (a 30 fps cap is not "too slow")
                float fLo = fcap > 0 ? fcap * 0.8f : 28f, fHi = fcap > 0 ? fcap * 0.95f : 40f;
                if (f >= fHi) p = Math.max(0, p - 20); else if (f > 0 && f < fLo) p = Math.min(100, p + 15);
                cam.detPaceMs = p;
                cam.ecoMode = ecoLevel;                                    // when warm the model rests only while the hand is still (see NvCam.stillPaceMs), not all the time
                for (NvBrowser b : brs) if (b != null) b.poll();
                savePrefsIfChanged();
                saveAutoLag();
                if (!rigSaved && cam.rig.isLearned()) saveRig();                  // the hand has just been learned: keep it
                if (motion != null && motion.enabled) menu.markDirty();      // so the numbers on the walk-around button stay fresh
                if (hudOn) {
                    hud.setText(Tr.t((System.currentTimeMillis() - t0 < 15000 ? (rend.menuGest == 0 ? "กำมือค้างไว้หน้ากล้อง = เปิด/ปิดเมนู\n" : rend.menuGest == 2 ? "แบมือ (พับนิ้วโป้งเข้าฝ่ามือ) ค้างไว้หน้ากล้อง = เปิด/ปิดเมนู\n" : "จีบนิ้วโป้ง+นิ้วกลางค้างไว้ = เปิด/ปิดเมนู\n") : "") + String.format("native v3.288 | วาด %.0f fps | กล้อง %.0f | ตรวจ %.0f Hz | โมเดล %.0f ms | แปลง %.0f ms | เว้น %d ms | นำหน้า %.0f ms | ตามมือ %s | 🌡 %.0f°C%s | ภาพ %d%%%s",
                            f, cam.camFps, cam.detHz, hands.inferMs, cam.convMs, p, rend.predMs, cam.flowOn ? (cam.flowOk ? "✓" : "–") : "ปิด", tempC, ecoLevel > 0 ? " (ประหยัด " + (ecoLevel == 1 ? "45" : "30") + ")" : "", Math.round(rend.sceneScale * 100f), err.isEmpty() ? "" : "\n! " + err) + "\n" + memStr() + winStr() + (lastExit.isEmpty() || System.currentTimeMillis() - t0 > 90000 ? "" : "\n" + lastExit) + (rend.placeDbg.isEmpty() ? "" : "\n" + rend.placeDbg) + (rend.skel >= 2 ? "\n" + rend.segDbg : "") + (rend.ptDbg.isEmpty() ? "" : "\n" + rend.ptDbg) + (rend.relDbg.isEmpty() ? "" : "\n" + rend.relDbg) + (rend.scDbg.isEmpty() ? "" : "\n" + rend.scDbg) + (rend.perfDbg.isEmpty() ? "" : "\n" + rend.perfDbg) + (rend.pf60.isEmpty() ? "" : "\n" + rend.pf60) + (motion != null && motion.autoOn && !motion.autoNote.isEmpty() ? "\n" + motion.autoNote : "") + (marker != null && marker.on && !marker.status.isEmpty() ? "\n" + marker.status : "") + (rend.profDbg.isEmpty() ? "" : "\n" + rend.profDbg) + (benchTxt.isEmpty() ? "" : "\n" + benchTxt) + (depth != null && depth.on && !depth.status.isEmpty() ? "\n" + depth.status : "") + (rend.mnDbg.isEmpty() ? "" : "\n" + rend.mnDbg) + (rend.swDbg.isEmpty() ? "" : "\n" + rend.swDbg) + (VirtualBrowser.dbg.isEmpty() ? "" : "\n" + VirtualBrowser.dbg) + (voice != null && voice.isOn() ? "\n🎙 " + voiceMsg + (heard.isEmpty() ? "" : "\nได้ยิน: " + heard) : "")));
                } else hud.setText("");
            }
            ui.postDelayed(this, 500);
        }
    };

    // ---- why did the app close last time? (no computer to read logcat: it is kept here and shown on the screen for a while after the next start)
    private volatile String lastExit = "";
    private void installCrashLog() {
        try {
            final android.content.SharedPreferences sp = getSharedPreferences("pvr_crash", MODE_PRIVATE);
            StringBuilder sb = new StringBuilder();
            String j = sp.getString("java", "");
            if (!j.isEmpty()) { sb.append("เด้งรอบก่อน (java): ").append(j); sp.edit().remove("java").apply(); }
            try {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
                    java.util.List<android.app.ApplicationExitInfo> l = am.getHistoricalProcessExitReasons(getPackageName(), 0, 1);
                    if (l != null && !l.isEmpty()) {
                        android.app.ApplicationExitInfo x = l.get(0);
                        long seen = sp.getLong("exitSeen", 0L);
                        if (x.getTimestamp() != seen) {
                            sp.edit().putLong("exitSeen", x.getTimestamp()).apply();
                            int r = x.getReason();
                            String nm = r == 1 ? "ปิดเอง" : r == 2 ? "ระบบสั่งปิด (SIGNAL)" : r == 3 ? "ระบบปิดเพราะแรมต่ำ (LOW_MEMORY)" : r == 4 ? "java crash" : r == 5 ? "native crash" : r == 6 ? "ANR (ค้าง)" : r == 7 ? "เริ่มแอปไม่สำเร็จ" : r == 8 ? "เปลี่ยนสิทธิ์" : r == 9 ? "ใช้ทรัพยากรเกิน" : r == 10 ? "ผู้ใช้สั่งปิด" : r == 11 ? "ผู้ใช้บังคับหยุด" : r == 12 ? "dependency ตาย" : r == 13 ? "ระบบปิดด้วยเหตุอื่น (OTHER: มักเป็นตัวจัดการแรมของเครื่อง)" : r == 14 ? "ถูกแช่แข็ง (FREEZER)" : "reason " + r;
                            if (sb.length() > 0) sb.append("\n");
                            sb.append("ปิดรอบก่อน: ").append(nm).append(" | ").append(x.getDescription()).append(" | แรมที่ใช้ ").append(x.getRss() / 1048576L).append(" MB");
                        }
                    }
                }
            } catch (Throwable ignored) { }
            String stS = sp.getString("state", ""); sp.edit().remove("state").putInt("trim", 0).apply();
            if (!stS.isEmpty() && sb.length() > 0) sb.append("\nก่อนปิดรอบนั้น: ").append(stS);
            lastExit = sb.toString();
            final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((th, e) -> {
                try {
                    java.io.StringWriter sw = new java.io.StringWriter();
                    e.printStackTrace(new java.io.PrintWriter(sw));
                    String st = sw.toString();
                    if (st.length() > 700) st = st.substring(0, 700);
                    sp.edit().putString("java", "thread " + th.getName() + " | " + st).commit();
                } catch (Throwable ignored) { }
                if (prev != null) prev.uncaughtException(th, e);
            });
        } catch (Throwable ignored) { }
    }
        private String visStr() {
        if (!vis.on) return "\nภาพช่วยกันไหล: ปิด";
        return String.format(java.util.Locale.US, "\nภาพช่วยกันไหล: %s | จุดที่ใช้ %d | เหลือคลาด %+.2f°/ว | เรียนรู้ไหลของเซนเซอร์ %+.2f°/ว | แก้รวม %+.2f° %s", vis.good ? "ทำงาน" : "รอภาพดีๆ", motion.resUsed, Math.toDegrees(vis.lastRate), Math.toDegrees(vis.biasRate), Math.toDegrees(vis.adj()), vis.note);
    }
    private long lagSavedMs = 0L; private float lagSaved = 0f;
    private String rollStr() {                                 // how far the phone is tilted sideways from the true vertical (from gravity), to tell a real tilt from a wrong one
        float[] m = rend.rotCopy();
        if (m == null || m.length < 16) return "";
        double hl = Math.hypot(m[8], m[9]);
        if (hl < 0.25) return "\nเอียงเครื่อง: เงยหรือก้มเกือบสุด วัดไม่ได้";
        return String.format(java.util.Locale.US, "\nเอียงเครื่องจากแนวดิ่งจริง %+.1f° (+ = โลกหมุนตามเข็ม, − = ทวนเข็ม) | เงย %+.0f°", Math.toDegrees(Math.atan2(m[8], m[9])), Math.toDegrees(Math.asin(Math.max(-1.0, Math.min(1.0, -m[10])))));
    }
    private String fovStr() {                                  // (v3.231) the camera's field of view the phone reports, the scale for the windows, and what is drawn with
        float c = rend.dbgHfCam, u = rend.dbgHfUse;
        if (c <= 0f) return "";
        return String.format(java.util.Locale.US, "\nมุมกล้อง %.0f° | สเกล UI %.2f → ใช้ %.0f°", c, rend.uiFov, u);
    }
    private String lagStr() {
        NvLagTune t = motion.tune;
        if (!t.on) return "\nจูนเวลากล้อง-ไจโร: ปิด";
        long now = System.currentTimeMillis();
        if (now - lagSavedMs > 10000 && Math.abs(t.offMs - lagSaved) >= 1.0 && !t.isDead()) {          // keep what it found for the next time
            lagSavedMs = now; lagSaved = (float) t.offMs;
            try { getSharedPreferences("pvr_3d", MODE_PRIVATE).edit().putFloat("camOff", lagSaved).apply(); } catch (Throwable ignored) { }
        }
        return String.format(java.util.Locale.US, "\nจูนเวลากล้อง-ไจโร: %s | ภาพเก่ากว่าเวลาที่บอก %+.0f ms | คลาดล่าสุด %+.0f ms | รอบ %d %s", t.isDead() ? "ปิดตัวเอง" : t.good ? "ทำงาน" : "รอให้หันหัว", t.offMs, t.lastE, t.batches, t.note);
    }
    private void loadLag() {
        try { motion.tune.offMs = Math.max(-NvLagTune.MAX_OFF, Math.min(NvLagTune.MAX_OFF, getSharedPreferences("pvr_3d", MODE_PRIVATE).getFloat("camOff", 0f))); lagSaved = (float) motion.tune.offMs; } catch (Throwable ignored) { }
    }
    private String winStr() {                                  // where every window's middle is, seen from the middle of the screen (+ right, + up): to find out why a window is off to a side
        StringBuilder sb = new StringBuilder();
        try {
            for (VRRenderer.Win w : rend.wins) {
                if (!w.visible || w.rot == null) continue;
                if (sb.length() > 0) sb.append(" | ");
                String t = w.title == null || w.title.isEmpty() ? "?" : w.title;
                sb.append(t).append(String.format(java.util.Locale.US, " x%+.1f y%+.1f", w.yawA, w.pitchA)).append(w.settleUntil != 0L ? " [ตามหัว]" : " [ล็อก]");
            }
        } catch (Throwable ignored) { }
        return sb.length() == 0 ? "" : "\nหน้าต่าง(องศา): " + sb + String.format(java.util.Locale.US, " | หมุนเสริม %+.1f (ค้างทิศ %+.1f)\nเซนเซอร์ชนิด %d ความแม่น %d | หัวหมุน %.1f°/ว | ช้า %.2f°/ว | %s", dbgYaw, dbgAdj, dbgType, dbgAcc, dbgTurn, dbgSlow, dbgLock ? "กำลังล็อกทิศ" : "ไม่ล็อกทิศ") + visStr() + lagStr() + fovStr() + rollStr() + h3Str();
    }
    private long memT = 0; private String memTxt = ""; private int memBase = -1; private long memBaseT = 0;
    private volatile boolean fgNow = true; private volatile int trimLvl = 0;
    @Override public void onTrimMemory(int level) {                // the system asks the app to use less memory: noted, so the next start can show it
        super.onTrimMemory(level);
        if (level > trimLvl) trimLvl = level;
        try { getSharedPreferences("pvr_crash", MODE_PRIVATE).edit().putInt("trim", trimLvl).apply(); } catch (Throwable ignored) { }
    }
    private void saveState(String mem) {                           // the state a little before the app closes (read at the next start)
        try { getSharedPreferences("pvr_crash", MODE_PRIVATE).edit().putString("state", mem + " | " + (fgNow ? "อยู่หน้าจอ" : "อยู่พื้นหลัง") + " | trim " + trimLvl).apply(); } catch (Throwable ignored) { }
    }
    private String memStr() {                                      // every 10 s: how much memory the app really holds, split by kind, and how much it grew since the first minute
        long now = System.currentTimeMillis();
        if (now - memT < 10000 && !memTxt.isEmpty()) return memTxt;
        memT = now;
        try {
            android.os.Debug.MemoryInfo mi = new android.os.Debug.MemoryInfo();
            android.os.Debug.getMemoryInfo(mi);
            int tot = mi.getTotalPss() >> 10;
            int jv = parseKb(mi.getMemoryStat("summary.java-heap")) >> 10, nt = parseKb(mi.getMemoryStat("summary.native-heap")) >> 10, gr = parseKb(mi.getMemoryStat("summary.graphics")) >> 10;
            if (memBase < 0 && now - t0 > 60000) { memBase = tot; memBaseT = now; }
            String d = memBase < 0 ? " (วัดฐานที่ 1 นาที)" : String.format(java.util.Locale.US, " (%+d MB ใน %d นาที)", tot - memBase, (now - memBaseT) / 60000);
            memTxt = String.format(java.util.Locale.US, "แรมรวม %d MB | java %d native %d กราฟิก %d%s", tot, jv, nt, gr, d);
            saveState("แรมรวม " + tot + " MB");
        } catch (Throwable e) { memTxt = "แรม: อ่านไม่ได้"; }
        return memTxt;
    }
    private static int parseKb(String v) { try { return v == null ? 0 : Integer.parseInt(v.trim()); } catch (Throwable e) { return 0; } }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        installCrashLog();
        hands = new NvHands();
        cam = new NvCam(this, hands, this);
        depth = new NvDepth();                                   // v3.274: depth from the camera picture (the model files are in assets/depth, in pieces)
        try {
            final java.util.ArrayList<String> dn = new java.util.ArrayList<>();
            String[] all = getAssets().list("depth");
            if (all != null) for (String n : all) if (n.contains(".part")) dn.add(n);
            java.util.Collections.sort(dn);
            depth.source = new NvDepth.Source() {
                public int count() { return dn.size(); }
                public java.io.InputStream open(int i) throws java.io.IOException { return getAssets().open("depth/" + dn.get(i)); }
            };
        } catch (Throwable ignored) { }
        depth.modelFile = new java.io.File(getFilesDir(), "midas_v21_small.tflite");
        cam.depth = depth;
        cam.detPaceMs = 0;
        rend = new VRRenderer(this, cam);
        rend.onKeysBtn = w -> {                                              // the keyboard button of the bar under every window: it types into THAT window
            if (wKeys.visible) { kbd.sink = null; rend.setVisible(wKeys, false, 0f, 0f); return; }
            if (w.c instanceof NvBrowser) { NvBrowser nb = (NvBrowser) w.c; if (nb.kbHost != null) { nb.kbHost.showKeyboard(nb.pageSink); return; } }
            if (w.c instanceof NvAppWin) { NvAppWin na = (NvAppWin) w.c; if (na.kbHost != null) { na.kbHost.showKeyboard(na.sink); return; } }
            rend.toggle(wKeys, 0f, -24f);
        };
        motion = new NvMotion();
        motion.rot = () -> rend.rotCopy();
        cam.motion = motion;
        marker = new NvMarkerTrack();
        cam.marker = marker;
        rend.motion = motion;
        loadPrefs();
        try { NvShizuku.init(); } catch (Throwable ignored) { }
        rend.ui = menu;
        wMenu = rend.addWindow(menu, 0.95f);      // starts hidden: pinch thumb + middle finger and hold to bring it up
        wMenu.noGhost = true; wMenu.anchor = true;                      // new windows prefer to sit right next to the main menu
        buildWindows();
        buildMenu();
        final NvSplash splash = new NvSplash();                          // the start-up animation: a window that shows for a few seconds and goes
        final VRRenderer.Win wSplash = rend.addWindow(splash, 0.9f); wSplash.noGhost = true; wSplash.noBar = true;
        rend.toggle(wSplash, 0f, 0f);
        ui.postDelayed(() -> { if (wSplash.visible) rend.toggle(wSplash, 0f, 0f); }, NvSplash.TOTAL_MS + 150);
        for (int i = 0; i < 7; i++) winApply(i);
        gl = new GLSurfaceView(this);
        gl.setEGLContextClientVersion(2);
        gl.setPreserveEGLContextOnPause(false);
        gl.setRenderer(rend);
        gl.setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY);
        FrameLayout root = new FrameLayout(this);
        root.addView(gl);
        hud = new TextView(this);
        hud.setTextColor(Color.WHITE);
        hud.setTextSize(11);
        hud.setBackgroundColor(0x66000000);
        hud.setPadding(12, 4, 12, 4);
        root.addView(hud, new FrameLayout.LayoutParams(-2, -2));
        setContentView(root);
        root.setOnTouchListener((v, e) -> {
            if (e.getAction() == MotionEvent.ACTION_DOWN) {
                float x = e.getX() / v.getWidth(), y = e.getY() / v.getHeight();
                if (y < 0.25f) {
                    if (x < 0.33f) rend.stereo = !rend.stereo;
                    else if (x > 0.67f) rend.lens = (rend.lens + 1) % 4;
                    else hudOn = !hudOn;
                }
            }
            return true;
        });
        initVoice();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 7);
    }

    // small floating windows (start hidden; opened from the menu)
    private void buildWindows() {
        final java.text.SimpleDateFormat tf = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US);
        final java.text.SimpleDateFormat df = new java.text.SimpleDateFormat("EEE d MMM", new java.util.Locale("th"));
        final NvPanel clock = new NvPanel(600, 300, "นาฬิกา / จับเวลา");
        clock.refreshMs = 200;
        clock.body = (cv, p, w, h) -> {
            float u = h / 300f;
            p.setShader(null);
            p.setStyle(android.graphics.Paint.Style.FILL);
            p.setTextAlign(android.graphics.Paint.Align.CENTER);
            java.util.Date now = new java.util.Date();
            p.setColor(0xFFFFFFFF);
            p.setTextSize(66 * u);
            cv.drawText(tf.format(now), w / 2f, 112 * u, p);
            p.setColor(0xFFB8BEC8);
            p.setTextSize(20 * u);
            cv.drawText(df.format(now), w / 2f, 142 * u, p);
            long e = swAcc + (swRunning ? System.currentTimeMillis() - swStart : 0);
            p.setColor(0xFF9EE7F2);
            p.setTextSize(32 * u);
            cv.drawText(String.format(java.util.Locale.US, "%02d:%02d.%d", e / 60000, (e / 1000) % 60, (e / 100) % 10), w / 2f, 182 * u, p);
        };
        clock.add(new NvUi.Btn("", () -> swRunning ? "⏸ หยุด" : "▶ เริ่ม", null, () -> swRunning, 0, 0, () -> {
            long n = System.currentTimeMillis();
            if (swRunning) { swAcc += n - swStart; swRunning = false; } else { swStart = n; swRunning = true; }
        }), 40, 198, 250, 52);
        clock.add(new NvUi.Btn("", () -> "↺ รีเซ็ต", null, null, 0, 0, () -> { swRunning = false; swAcc = 0; }), 310, 198, 250, 52);
        wClock = rend.addWindow(clock, 0.55f);
        clock.onClose = () -> rend.setVisible(wClock, false, 0f, 0f);
        wClock.title = "นาฬิกา"; wClock.onClose = clock.onClose;

        final NvPanel stats = new NvPanel(560, 300, "สถานะระบบ");
        stats.refreshMs = 500;
        stats.body = (cv, p, w, h) -> {
            float u = h / 300f;
            p.setShader(null);
            p.setStyle(android.graphics.Paint.Style.FILL);
            p.setTextAlign(android.graphics.Paint.Align.LEFT);
            p.setColor(0xFFFFFFFF);
            p.setTextSize(21 * u);
            String[] ln = {
                String.format("วาด %.0f fps   กล้อง %.0f fps", rend.fps, cam.camFps),
                String.format("ตรวจมือ %.0f ครั้ง/วิ   โมเดล %.0f ms", cam.detHz, hands.inferMs),
                String.format("แปลงภาพ %.0f ms   เว้น %d ms", cam.convMs, cam.detPaceMs),
                String.format("คาดการณ์นำหน้า %.0f ms", rend.predMs),
                err.isEmpty() ? "ไม่มีข้อผิดพลาด" : "! " + err};
            for (int i = 0; i < ln.length; i++) cv.drawText(ln[i], 30 * u, (86 + i * 36) * u, p);
        };
        wStats = rend.addWindow(stats, 0.55f);
        stats.onClose = () -> rend.setVisible(wStats, false, 0f, 0f);
        wStats.title = "สถานะ"; wStats.onClose = stats.onClose;

        final NvFruit fruitGame = new NvFruit();
        wFruit = rend.addWindow(fruitGame, 1.0f);
        fruitGame.onClose = () -> rend.setVisible(wFruit, false, 0f, 0f);
        wFruit.title = "เกมฟันผลไม้"; wFruit.onClose = fruitGame.onClose;
        wFruit.game = true;

        final NvSword3D sword3 = new NvSword3D();
        wSword3 = rend.addWindow(sword3, 0.42f);
        sword3.onClose = () -> rend.setVisible(wSword3, false, 0f, 0f);
        wSword3.title = "เกมฟันดาบ 3D"; wSword3.onClose = sword3.onClose;
        rend.world3 = sword3; rend.world3Win = wSword3; wSword3.game = true;
        sword3o = sword3;

        gunWorld = new NvGunWorld();
        gunWorld.handMode = true;                                     // the gun lives in your hands (two hands are looked for while this game is open)
        gunWin = new NvGunWindow(gunWorld);
        wGun = rend.addWindow(gunWin, 0.46f);
        gunWin.onClose = () -> closeGun();
        wGun.title = "เกมยิงปืน FPS"; wGun.onClose = gunWin.onClose; wGun.game = true;

        final NvKeyboard kb = new NvKeyboard();
        kb.copier = s -> runOnUiThread(() -> {
            try {
                android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("pocketvr", s));
            } catch (Throwable ignored) { }
        });
        wKeys = rend.addWindow(kb, 0.80f); wKeys.noGhost = true;
        kbd = kb;
        kb.onClose = () -> { kb.sink = null; rend.setVisible(wKeys, false, 0f, 0f); };
        wKeys.noBar = true; wKeys.lowDock = true;

        settings = new NvSettings();
        wSet = rend.addWindow(settings, 1.5f);
        rend.onPalmSettings = () -> rend.toggle(wSet, 0f, 5f);
        wSet.showInCinema = true;
        settings.onClose = () -> rend.setVisible(wSet, false, 0f, 0f);
        wSet.title = "ตั้งค่า"; wSet.onClose = settings.onClose;

        // gallery, 360 viewer and cinema
        video = new NvVideo(this);
        wVideo = rend.addWindow(video, 1.7f); wVideo.noGhost = true;
        wVideo.showInCinema = true; wKeys.showInCinema = true;
        video.onClose = () -> { video.release(); rend.setVisible(wVideo, false, 0f, 0f); rend.cinema = false; };
        wVideo.noBar = true;
        media = new NvMedia(this);
        wMedia = rend.addWindow(media, 1.3f);
        wMedia.showInCinema = true;
        media.onClose = () -> { rend.setPano(null); media.panoOn = false; rend.setVisible(wMedia, false, 0f, 0f); };
        wMedia.title = "แกลเลอรี"; wMedia.onClose = media.onClose;
        media.host = new NvMedia.Host() {
            @Override public void onPano(final android.net.Uri u) {
                if (rend.panoActive()) { rend.setPano(null); media.panoOn = false; return; }
                media.panoOn = true;                                       // button shows "exit" while it loads
                bgIo.execute(() -> {
                    android.graphics.Bitmap b = media.decode(u, 4096);
                    if (b == null) { media.panoOn = false; return; }
                    rend.setPano(b);
                });
            }
            @Override public void onVideo(android.net.Uri u) {
                rend.setPano(null); media.panoOn = false;
                video.open(u);
                rend.cinema = true;                                       // the room goes dark: only the screen (and the menu) stay
                rend.setVisible(wVideo, true, 0f, 4f);
                rend.recenter = true;
                rend.setVisible(wMedia, false, 0f, 0f);                   // the cinema takes the place of the gallery
            }
        };
    }

    // ---- permission to read the phone's pictures and videos (asked once, with the phone in the hand) ----
    private String[] mediaPerms() {
        return android.os.Build.VERSION.SDK_INT >= 33
                ? new String[]{Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO}
                : new String[]{Manifest.permission.READ_EXTERNAL_STORAGE};
    }

    private boolean hasMediaPerm() {
        for (String s : mediaPerms()) if (checkSelfPermission(s) == PackageManager.PERMISSION_GRANTED) return true;   // "some photos only" on newer Android still counts
        return false;
    }

    private void openGallery() {
        if (!hasMediaPerm()) {
            menu.toast("ถอดแว่นแล้วกดอนุญาตบนหน้าจอ");
            runOnUiThread(() -> requestPermissions(mediaPerms(), 77));
            return;
        }
        if (!media.isLoaded()) media.reload();
        rend.setVisible(wMedia, true, 0f, 0f);
    }

    private NvBrowser browserSlot(final int i) {
        if (brs[i] != null) return brs[i];
        final NvBrowser b = new NvBrowser(this, ui);
        b.kbHost = s -> { kbd.sink = s; kbd.clear(); if (!wKeys.visible) rend.setVisible(wKeys, true, 0f, -28f); };
        final VRRenderer.Win w = rend.addWindow(b, 1.25f);
        w.showInCinema = true;
        bws[i] = w; winApply(7 + i);
        b.onClose = () -> { b.close(); rend.setVisible(w, false, 0f, 0f); if (kbd != null) kbd.sink = null; };
        w.title = "เบราว์เซอร์"; w.titleFn = () -> b.pageTitle(); w.onClose = b.onClose; w.onBack = () -> b.nav("back");
        b.onNewWindow = () -> openBrowser(-1);
        brs[i] = b; bws[i] = w;
        return b;
    }

    /** show browser window i (or the first free one when i < 0) */
    private void openBrowser(int want) {
        int i = want;
        if (i < 0) { for (int k = 0; k < brs.length; k++) if (bws[k] == null || !bws[k].visible) { i = k; break; } }
        if (i < 0) { menu.toast("เปิดเบราว์เซอร์ได้สูงสุด 3 หน้าต่าง"); return; }
        NvBrowser b = browserSlot(i);
        rend.setVisible(bws[i], true, BYAW[i], 4f);
        if (!b.isOpen()) b.open("https://www.google.com");
        b.setActive(true);
    }

    // Android does not let a normal app put another app's screen into its own window, so for the apps that have a website version
    // the floating browser opens that website instead. (package, address, name, icon)
    private static final String[][] WEB = {
        {"com.google.android.youtube", "https://m.youtube.com", "YouTube", "▶"},
        {"com.facebook.katana", "https://m.facebook.com", "Facebook", "📘"},
        {"com.zhiliaoapp.musically", "https://www.tiktok.com", "TikTok", "🎵"},
        {"com.ss.android.ugc.trill", "https://www.tiktok.com", "TikTok", "🎵"},
        {"com.instagram.android", "https://www.instagram.com", "Instagram", "📷"},
        {"com.twitter.android", "https://x.com", "X (Twitter)", "🐦"},
        {"com.netflix.mediaclient", "https://www.netflix.com", "Netflix", "🎬"},
        {"com.spotify.music", "https://open.spotify.com", "Spotify", "🎧"},
        {"com.google.android.apps.maps", "https://www.google.com/maps", "แผนที่", "🗺"},
        {"com.google.android.gm", "https://mail.google.com", "Gmail", "✉"},
        {"com.discord", "https://discord.com/app", "Discord", "💬"},
        {"com.whatsapp", "https://web.whatsapp.com", "WhatsApp", "🟢"},
        {"org.telegram.messenger", "https://web.telegram.org", "Telegram", "✈"},
        {"com.reddit.frontpage", "https://www.reddit.com", "Reddit", "👽"},
        {"tv.twitch.android.app", "https://www.twitch.tv", "Twitch", "🎮"},
        {"com.shopee.th", "https://shopee.co.th", "Shopee", "🛍"},
        {"com.lazada.android", "https://www.lazada.co.th", "Lazada", "🛒"},
        {"com.google.android.apps.photos", "https://photos.google.com", "Google Photos", "🖼"},
        {"com.android.chrome", "https://www.google.com", "Chrome", "🌐"},
    };
    private static String webFor(String pkg) { for (String[] w : WEB) if (w[0].equals(pkg)) return w[1]; return null; }

    /** open a website in a floating browser window (a free one if there is one) */
    private void openWebFloating(String url) {
        int i = -1;
        for (int k = 0; k < brs.length; k++) if (bws[k] == null || !bws[k].visible) { i = k; break; }
        if (i < 0) i = 0;
        NvBrowser b = browserSlot(i);
        rend.setVisible(bws[i], true, BYAW[i], 4f);
        if (!b.isOpen()) b.open(url); else b.navigate(url);
        b.setActive(true);
        menu.toast("เปิดหน้าต่างลอยแล้ว");
    }

    // ---- real apps in floating windows (through Shizuku) ----
    private final NvAppWin[] aps = new NvAppWin[2];
    private final VRRenderer.Win[] aws = new VRRenderer.Win[2];
    private static final float[] AYAW = {0f, 50f};

    private NvAppWin appSlot(final int i) {
        if (aps[i] != null) return aps[i];
        final NvAppWin a = new NvAppWin(this, ui);
        a.kbHost = s -> { kbd.sink = s; kbd.clear(); if (!wKeys.visible) rend.setVisible(wKeys, true, 0f, -28f); };
        final VRRenderer.Win w = rend.addWindow(a, 1.25f);
        w.showInCinema = true;
        aws[i] = w; winApply(10 + i);
        a.onClose = () -> { a.close(); rend.setVisible(w, false, 0f, 0f); if (kbd != null) kbd.sink = null; };
        w.title = "แอป"; w.onClose = a.onClose;
        aps[i] = a;
        return a;
    }

    /** open an installed app inside a floating window; false = Shizuku is not ready, nothing was done */
    private boolean openRealApp(String pkg, String comp, String name) {
        if (!NvShizuku.ready()) return false;
        int i = -1;
        for (int k = 0; k < aps.length; k++) if (aps[k] != null && aps[k].isOpen() && pkg.equals(aps[k].pkg())) { i = k; break; }      // already open: bring it up again
        if (i < 0) for (int k = 0; k < aps.length; k++) if (aws[k] == null || !aws[k].visible) { i = k; break; }
        if (i < 0) { menu.toast("เปิดแอปลอยได้สูงสุด 2 หน้าต่าง"); return true; }
        NvAppWin a = appSlot(i);
        rend.setVisible(aws[i], true, AYAW[i], 0f);
        a.open(pkg, comp, name);
        a.setActive(true);
        menu.toast("กำลังเปิด " + name);
        return true;
    }

    private int browsersShown() { int n = 0; for (VRRenderer.Win w : bws) if (w != null && w.visible) n++; return n; }

    // ================= settings window =================
    private void refreshGlass() {
        menu.markDirty();
        for (VRRenderer.Win w : rend.wins) w.c.markDirty();
    }

    private void buildSettings() {
        final NvSettings s = settings;
        s.cat("","Hands");
        s.toggle("✋", "คาดการณ์มือ (ตามมือทัน)", () -> rend.predict, () -> rend.predict = !rend.predict);
        s.cycle("🔍", "ความละเอียดตรวจมือ", () -> cam.detW + " px" + (cam.detW <= 320 ? " (เร็ว)" : cam.detW >= 640 ? " (แม่นสุด)" : ""), () -> cam.detW = cam.detW <= 320 ? 480 : (cam.detW <= 480 ? 640 : 320));
        s.cycle("🙌", "จำนวนมือที่ตรวจ", () -> cam.handsN == 2 ? "2 ข้าง (เปลี่ยนเป็น 1 เองถ้าไม่ใช้)" : "ข้างเดียว (เร็ว)", () -> cam.handsN = cam.handsN == 2 ? 1 : 2);
        s.toggle("🎞", "ตามมือต่อระหว่างโมเดล (ลดหน่วง)", () -> cam.flowOn, () -> cam.flowOn = !cam.flowOn);
        s.toggle("🤏", "ตามปลายนิ้วต่อระหว่างโมเดล (ท่าจีบไวขึ้น)", () -> cam.tipsOn, () -> cam.tipsOn = !cam.tipsOn);
        s.toggle("🙋", "ตรวจเฉพาะมือผู้ใช้ (ตัดมือคนอื่นที่อยู่ไกลออกไป)", () -> hands.onlyMine, () -> hands.onlyMine = !hands.onlyMine);
        s.cycle("", "ระยะมือที่รับ", () -> String.format("%.1f ม.", hands.maxDistM), () -> hands.maxDistM = hands.maxDistM < 0.7f ? 0.85f : hands.maxDistM < 0.9f ? 1.1f : hands.maxDistM < 1.2f ? 1.5f : 0.6f);
        s.toggle("", "ล็อกมือผู้ใช้ (ตามมือที่อยู่ในภาพต่อเนื่อง 1 วินาที มือใหม่จากที่อื่นไม่รับ)", () -> hands.lockMine, () -> hands.lockMine = !hands.lockMine);
        s.toggle("🖐", "เมนูบนฝ่ามือซ้าย (แบมือซ้าย จิ้มไอคอนด้วยนิ้วมือขวา)", () -> rend.palmMenu, () -> rend.palmMenu = !rend.palmMenu);
        s.toggle("🦴", "โครงมือนิ่ง (เรียนรู้ความยาวนิ้วของคุณ นิ้วไม่ยืดหด สั่นน้อย ไม่หลุดง่าย)", () -> cam.rigOn, () -> { cam.rigOn = !cam.rigOn; saveRig(); });
        s.cycle("📏", "โครงมือ: การเรียนรู้", () -> cam.rig.isLearned() ? "เรียนรู้แล้ว (กดเพื่อเรียนรู้ใหม่)" : "แบมือหันหน้าเข้ากล้องค้างไว้ " + Math.round(cam.rig.progress() * 100f) + "%", () -> { cam.rig.resetLearning(); rigSaved = false; saveRig(); });
        s.cycle("🎯", "จุดเคอร์เซอร์", () -> rend.curAnchor == 0 ? "ระหว่างนิ้วโป้งกับนิ้วชี้" : rend.curAnchor == 1 ? "ปลายนิ้วชี้ (ตรงๆ)" : rend.curAnchor == 2 ? "ปลายนิ้วชี้ (คำนวณจากข้อต่อ)" : "ปลายนิ้วชี้ (ตามพิกเซลจริง)", () -> rend.curAnchor = (rend.curAnchor + 1) % 4);
        s.cycle("📋", "ท่าเปิด/ปิดเมนู", () -> rend.menuGest == 0 ? "กำมือค้างไว้หน้ากล้อง" : rend.menuGest == 2 ? "แบมือ พับนิ้วโป้งเข้าฝ่ามือ ค้างไว้" : "จีบนิ้วโป้ง+นิ้วกลางค้างไว้", () -> rend.menuGest = (rend.menuGest + 1) % 3);
        s.cycle("👉", "คลิกด้วยท่ากำ/ชี้ (กำมือหรือชี้ แล้วดันมือไปข้างหน้านิดหน่อย)", () -> rend.pointMode == 0 ? "ปิด" : rend.pointMode == 1 ? "แค่ยื่น (ชี้ค้างไว้)" : rend.pointMode == 2 ? "จิ้มเบา (ยื่นแล้วดันไปข้างหน้านิดหน่อย)" : "จิ้มจริง (ดันไปข้างหน้าชัดๆ)", () -> rend.pointMode = (rend.pointMode + 1) % 4);
        s.cycle("🤏", "คลิกจีบแบบใหม่ (เคอร์เซอร์อยู่บนปุ่ม แล้วนิ้วโป้ง-นิ้วชี้หดเข้าหากันนิดเดียวก็คลิก ไม่ต้องจีบจนชิด)", () -> rend.relShrink < 0.01f ? "ปิด (ใช้ระยะตายตัวแบบเดิม)" : "หดแค่ " + Math.round(rend.relShrink * 100f) + "% ก็คลิก (น้อย = ไวขึ้น)", () -> rend.relShrink = rend.relShrink < 0.01f ? 0.20f : rend.relShrink < 0.25f ? 0.30f : rend.relShrink < 0.35f ? 0.40f : rend.relShrink < 0.45f ? 0.50f : 0f);
        s.toggle("↕", "เลื่อนหน้าจอด้วยชูสองนิ้วชิดกัน (นิ้วชี้+นิ้วกลางชู นิ้วนางกับก้อยหุบ แล้วขยับมือขึ้น-ลง)", () -> rend.scrollPose, () -> rend.scrollPose = !rend.scrollPose);
        s.toggle("🎯", "เข้าใกล้แถบใต้หน้าต่าง: เคอร์เซอร์ย้ายไปอยู่ระหว่างนิ้วโป้งกับนิ้วชี้เอง (จิ้มปุ่มบนแถบง่ายขึ้น)", () -> rend.barAnchor, () -> rend.barAnchor = !rend.barAnchor);
        s.cycle("✊", "ความแน่นของนิ้วที่หุบ (ท่ากำ/ชี้)", () -> rend.pointGrip == 0 ? "หลวม" : rend.pointGrip == 1 ? "กลาง" : "แน่น", () -> rend.pointGrip = (rend.pointGrip + 1) % 3);
        s.toggle("🧊", "เปิดมือ 3D ตั้งแต่เปิดแอป (แทนเส้นมือจากกล้อง ลดความร้อน)", () -> boot3d, () -> { boot3d = !boot3d; save3d(); });
        s.cycle("🫱", "มือหลัก (ตอนยกสองมือ)", () -> rend.mainHand == 0 ? "มือซ้าย" : "มือขวา", () -> rend.mainHand = rend.mainHand == 0 ? 1 : 0);
        s.cycle("🖐", "โมเดลมือ 3D: แบบ", () -> Nv3DHands.STYLE_N[Math.max(0, Math.min(Nv3DHands.STYLE_N.length - 1, rend.h3.style))], () -> { rend.h3.style = (rend.h3.style + 1) % Nv3DHands.STYLE_N.length; save3d(); });
        s.cycle("🎨", "โมเดลมือ 3D: สี", () -> Nv3DHands.COLOR_N[Math.max(0, Math.min(Nv3DHands.COLOR_N.length - 1, rend.h3.color))], () -> { rend.h3.color = (rend.h3.color + 1) % Nv3DHands.COLOR_N.length; save3d(); });
        s.step("🔆", "โมเดลมือ 3D: ความทึบ", () -> Math.round(rend.h3.opacity * 100f) + "%",
                () -> { rend.h3.opacity = Math.max(0.3f, Math.round((rend.h3.opacity - 0.1f) * 10f) / 10f); save3d(); },
                () -> { rend.h3.opacity = Math.min(1f, Math.round((rend.h3.opacity + 0.1f) * 10f) / 10f); save3d(); });
        s.step("☝", "โมเดลมือ 3D: ความหนานิ้ว", () -> Math.round(rend.h3.thick * 100f) + "%",
                () -> { rend.h3.thick = Math.max(0.7f, Math.round((rend.h3.thick - 0.1f) * 10f) / 10f); save3d(); },
                () -> { rend.h3.thick = Math.min(1.4f, Math.round((rend.h3.thick + 0.1f) * 10f) / 10f); save3d(); });
        s.toggle("🙈", "โมเดลมือ 3D: ซ่อนเส้นรอบมือจากกล้องตอนเปิดโหมด 3D", () -> rend.h3.hideCam, () -> { rend.h3.hideCam = !rend.h3.hideCam; save3d(); });

        s.cat("","Performance");
        s.cycle("🌡", "ความร้อน / ประหยัดพลังงาน", () -> (eco == 0 ? "ปิด" : eco == 1 ? "อัตโนมัติ" : eco == 2 ? "ประหยัด 45 fps" : "ประหยัดมาก 30 fps") + " • " + Math.round(tempC) + "°C" + (ecoLevel > 0 ? " (กำลังลดความเร็ว)" : ""), () -> eco = (eco + 1) % 4);
        s.toggle("🖼", "ปรับความละเอียดภาพอัตโนมัติ (ให้ลื่น)", () -> rend.autoRes, () -> rend.autoRes = !rend.autoRes);
        s.cycle("⚡", "ชุดตั้งค่าเร็ว (ลื่น / ร้อน)", () -> perfName(), () -> perfNext());
        s.cycle("🧠", "ตัวประมวลผลตรวจมือ", () -> cam.handsGpu ? "การ์ดจอ GPU (ค่าเดิม)" : "CPU (ลองถ้าภาพแลค)", () -> cam.handsGpu = !cam.handsGpu);

        s.cat("","Display");
        s.cycle("", "มองในที่มืด", () -> cam.night == 0 ? "ปิด" : cam.night == 1 ? "กลาง" : "สูง", () -> { cam.setNight((cam.night + 1) % 3); rend.lift = cam.night == 0 ? 0f : cam.night == 1 ? 0.6f : 1.0f; });
        s.step("🪟", "ความทึบของแผง", () -> Math.round(NvUi.glass * 100f / 255f) + " %",
                () -> { NvUi.glass = Math.max(0x40, NvUi.glass - 0x10); refreshGlass(); },
                () -> { NvUi.glass = Math.min(0xFF, NvUi.glass + 0x10); refreshGlass(); });
        s.cycle("🖱", "เคอร์เซอร์", () -> rend.cursorSz == 0 ? "เล็กจาง" : rend.cursorSz == 1 ? "กลาง" : "ใหญ่", () -> rend.cursorSz = (rend.cursorSz + 1) % 3);
        s.cycle("🦴", "โครงมือ", () -> rend.skel == 0 ? "ปิด" : rend.skel == 1 ? "เส้นโครง" : rend.skel == 2 ? "มือกระจกใส (เส้นขอบ + ฟิล์ม)" : rend.skel == 3 ? "เส้นขอบเรืองแสง" : rend.skel == 4 ? "มือจริงทะลุจอ" : rend.skel == 5 ? "เส้นนีออนสีฟ้า จากจุดโมเดล (ไม่จับพิกเซล)" : rend.skel == 6 ? "มือโมเดลโปร่งใส ทับมือจริง (หลังมือ = เนื้อเทาอมฟ้า+ขอบสว่าง+เงา | ฝ่ามือ = ใสเห็นแค่เส้นขอบนิ้ว)" : "สไตล์ Meta Quest จากจุดโมเดล (ไม่จับพิกเซล)", () -> rend.skel = (rend.skel + 1) % 8);
        s.toggle("📊", "ตัวเลขบนจอ", () -> hudOn, () -> hudOn = !hudOn);
        s.step("✨", "ความคมภาพกล้อง", () -> rend.sharpen <= 0.01f ? "ปิด (เร็วสุด)" : Math.round(rend.sharpen * 100f) + " %",
                () -> rend.sharpen = Math.max(0f, Math.round((rend.sharpen - 0.1f) * 10f) / 10f),
                () -> rend.sharpen = Math.min(1f, Math.round((rend.sharpen + 0.1f) * 10f) / 10f));
        s.toggle("📐", "หน้าต่างหันตรงเข้าจอ (ปิด = เหมือนอยู่ในห้องจริง)", () -> rend.flatWins, () -> rend.flatWins = !rend.flatWins);
        s.toggle("🎈", "หน้าต่างลอยเบาๆ", () -> rend.floaty, () -> rend.floaty = !rend.floaty);

        s.cat("","VR");
        s.toggle("👆", "เคอร์เซอร์ตรงปลายนิ้วชี้จริงจากภาพกล้อง (กิน CPU แย่งโมเดลมือ: ปิด = มือตามเร็วขึ้น เคอร์เซอร์ใช้ตำแหน่งจากโมเดล)", () -> rend.tipFix, () -> { rend.tipFix = !rend.tipFix; try { getSharedPreferences("pvr_3d", MODE_PRIVATE).edit().putBoolean("tipfix", rend.tipFix).apply(); } catch (Throwable ignored) { } });
        s.toggle("🤏", "นิ้วงอ/หุบ: เดาล่วงหน้าตามความเร็วนิ้ว (ลดอาการตามไม่ทัน)", () -> rend.artic, () -> { rend.artic = !rend.artic; try { getSharedPreferences("pvr_3d", MODE_PRIVATE).edit().putBoolean("artic", rend.artic).apply(); } catch (Throwable ignored) { } });
        s.toggle("📏", "วัดความลึกจากภาพกล้อง (ทดลอง, หนัก; เปิดครั้งแรกจะโหลดโมเดล 66MB ต้องต่อเน็ต; ชูฝ่ามือให้เห็นเพื่อรู้สเกล)", () -> depth != null && depth.on, () -> { if (depth != null) depth.on = !depth.on; });
        s.step("🌈", "แผนที่ความลึก: ความทึบ", () -> depth == null ? "-" : Math.round(depth.opacity * 100f) + "%",
                () -> { if (depth != null) depth.opacity = Math.max(0.1f, Math.round((depth.opacity - 0.1f) * 10f) / 10f); },
                () -> { if (depth != null) depth.opacity = Math.min(0.95f, Math.round((depth.opacity + 0.1f) * 10f) / 10f); });
        s.toggle("⏱", "วัดเวลา GPU แต่ละขั้นของการวาด (โชว์บนจอ; ช้าลงเล็กน้อย เปิดเฉพาะตอนวัด)", () -> rend.profGpu, () -> rend.profGpu = !rend.profGpu);
        s.toggle("🪶", "มือโปร่งใส (โหมด 6) แบบแบน 2D — เบากว่ามาก ปิด = แบบเงา/เส้นในนิ้ว (หนัก)", () -> rend.ghostFlat, () -> { rend.ghostFlat = !rend.ghostFlat; try { getSharedPreferences("pvr_3d", MODE_PRIVATE).edit().putBoolean("flat", rend.ghostFlat).apply(); } catch (Throwable ignored) { } });
        s.toggle("🥽", "แยกจอซ้าย-ขวา", () -> rend.stereo, () -> rend.stereo = !rend.stereo);
        s.cycle("👓", "เลนส์ (ชดเชยความโค้ง)", () -> rend.lens == 0 ? "ปิด" : rend.lens == 1 ? "เบา" : rend.lens == 2 ? "กลาง" : "แรง", () -> rend.lens = (rend.lens + 1) % 4);
        s.step("🔭", "มุมมองต่อตา (ให้ตรงกับเลนส์แว่น)", () -> Math.round(rend.vrFov) + " °",
                () -> rend.vrFov = Math.max(50f, rend.vrFov - 5f),
                () -> rend.vrFov = Math.min(110f, rend.vrFov + 5f));
        s.step("🌈", "แก้ขอบสีแดง/ฟ้า (สีเหลื่อมจากเลนส์)", () -> String.format("%+.3f", rend.chroma),
                () -> rend.chroma = Math.max(-0.06f, Math.round((rend.chroma - 0.005f) * 1000f) / 1000f),
                () -> rend.chroma = Math.min(0.06f, Math.round((rend.chroma + 0.005f) * 1000f) / 1000f));
        s.toggle("🦴", "จำลองการหมุนรอบคอ (ให้หน้าต่างมีมิติลึกตอนหันหัว)", () -> rend.neck, () -> rend.neck = !rend.neck);
        s.toggle("🎯", "ชดเชยภาพกล้องตามการหันหัว (ลดหน่วง)", () -> rend.reproj, () -> rend.reproj = !rend.reproj);
        s.step("🕐", "ความหน่วงของภาพกล้อง (ปรับให้ภาพนิ่งตอนหันหัว)", () -> rend.camLagMeasured > 0f ? "อัตโนมัติ " + Math.round(rend.camLagMeasured) + " ms" : rend.camLagMs + " ms",
                () -> rend.camLagMs = Math.max(0, rend.camLagMs - 10),
                () -> rend.camLagMs = Math.min(250, rend.camLagMs + 10));
        s.step("⏲", "ชดเชยเวลาภาพกล้องเพิ่ม (ถ้าหันหัวแล้วหน้าต่างไหลเทียบกับห้อง ลองเพิ่ม/ลดทีละ 10)", () -> (rend.camOffMs > 0 ? "+" : "") + rend.camOffMs + " ms",
                () -> { rend.camOffMs = Math.max(-80, rend.camOffMs - 10); try { getSharedPreferences("pvr_3d", MODE_PRIVATE).edit().putInt("camoff", rend.camOffMs).apply(); } catch (Throwable ignored) { } },
                () -> { rend.camOffMs = Math.min(150, rend.camOffMs + 10); try { getSharedPreferences("pvr_3d", MODE_PRIVATE).edit().putInt("camoff", rend.camOffMs).apply(); } catch (Throwable ignored) { } });
        s.toggle("📌", "ตรึงเคอร์เซอร์ตอนปิดนิ้ว (ตอนจีบ เคอร์เซอร์อยู่ที่เดิมก่อนนิ้วเริ่มหุบ ไม่ส่ายตามปลายนิ้ว)", () -> rend.pinchLatch, () -> rend.pinchLatch = !rend.pinchLatch);
        s.cycle("↕", "วิธีเลื่อนด้วยสองนิ้ว", () -> rend.scrollAuto == 0 ? "ลากตามมือ" : rend.scrollAuto == 1 ? "เลื่อนเองจากกลางหน้าต่าง (เหมือนเมาส์กลาง)" : "เลื่อนเองจากจุดที่เริ่ม", () -> rend.scrollAuto = (rend.scrollAuto + 1) % 3);
        s.step("⏩", "ความเร็วเลื่อนสูงสุด (ยิ่งมืออยู่ห่างกลางยิ่งไว) หน่วย: หน้าต่างต่อวินาที", () -> String.format(java.util.Locale.US, "%.1f", rend.scrollSpd),
                () -> rend.scrollSpd = Math.max(0.4f, Math.round((rend.scrollSpd - 0.2f) * 10f) / 10f),
                () -> rend.scrollSpd = Math.min(3.5f, Math.round((rend.scrollSpd + 0.2f) * 10f) / 10f));
        s.toggle("🌀", "กันคลิกลั่นตอนโบกมือ (ไม่เริ่มคลิกใหม่ขณะมือหมุนหรือแกว่งเร็ว)", () -> rend.swayGate, () -> rend.swayGate = !rend.swayGate);
        s.toggle("📍", "ตรึงข้อมือไว้กับฝ่ามือ (ข้อมือหมุนตามฝ่ามือ ไม่ส่ายแยกเองตอนโบกมือ)", () -> rend.wristPin, () -> rend.wristPin = !rend.wristPin);
        s.cycle("🔲", "จับขอบหน้าต่าง (เคอร์เซอร์เข้าใกล้ขอบแล้วเส้นเรืองขึ้น: ขอบตรง = ลากย้าย, มุมโค้ง = ย่อ/ขยาย แบบ Quest 3)", () -> rend.edgeGrab == 0 ? "ปิด" : rend.edgeGrab == 1 ? "กำมือเท่านั้น" : "จีบหรือกำมือ", () -> rend.edgeGrab = (rend.edgeGrab + 1) % 3);
        s.step("📏", "ขนาดเริ่มต้นของหน้าต่างที่เปิดใหม่ (1.0 = ขนาดเดิมก่อน v3.236)", () -> String.format(java.util.Locale.US, "%.1f เท่า", rend.winSize),
                () -> rend.winSize = Math.max(0.6f, Math.round((rend.winSize - 0.1f) * 10f) / 10f),
                () -> rend.winSize = Math.min(2.0f, Math.round((rend.winSize + 0.1f) * 10f) / 10f));
        s.step("📐", "สเกลมุมมองของหน้าต่าง (ให้หน้าต่างติดห้องตอนหันหัว: 1.00 = ตามกล้อง, น้อยลง = หน้าต่างขยับตามห้องมากขึ้น)", () -> String.format(java.util.Locale.US, "%.2f", rend.uiFov),
                () -> rend.uiFov = Math.max(0.5f, Math.round((rend.uiFov - 0.03f) * 100f) / 100f),
                () -> rend.uiFov = Math.min(1.2f, Math.round((rend.uiFov + 0.03f) * 100f) / 100f));
        s.toggle("🔲", "ตรวจมาร์กเกอร์ ArUco (ทดลอง: ตอนนี้แค่บอกรหัส ระยะ และมุมบน HUD ยังไม่ผูกกับหน้าต่าง)", () -> marker.on, () -> { marker.on = !marker.on; saveMarker(); });
        s.step("🔲", "ขนาดจริงของมาร์กเกอร์ (ด้านดำถึงดำ วัดด้วยไม้บรรทัด)", () -> String.format(java.util.Locale.US, "%.1f ซม.", marker.sizeCm),
                () -> { marker.sizeCm = Math.max(5f, Math.round((marker.sizeCm - 0.1f) * 10f) / 10f); saveMarker(); }, () -> { marker.sizeCm = Math.min(60f, Math.round((marker.sizeCm + 0.1f) * 10f) / 10f); saveMarker(); });
        s.step("🔲", "ระยะที่วางมาร์กเกอร์จริงตอนวัดมุมกล้อง (วัดจากกล้องมือถือถึงแผ่น)", () -> String.format("%.0f ซม.", marker.trueDistCm),
                () -> { marker.trueDistCm = Math.max(30f, marker.trueDistCm - 5f); saveMarker(); }, () -> { marker.trueDistCm = Math.min(400f, marker.trueDistCm + 5f); saveMarker(); });
        s.step("📷", "มุมกล้องที่ใช้วาด (ถ้าหันหัวแล้วหน้าต่างไหลตามสัดส่วนการหัน ลองตั้งตามที่วัดได้บน HUD)", () -> cam.fovOverrideDeg > 0 ? String.format("%.0f°", cam.fovOverrideDeg) : String.format("ตามเครื่อง %.0f°", Math.toDegrees(cam.hFov)),
                () -> { float v = cam.fovOverrideDeg > 0 ? cam.fovOverrideDeg : (float) Math.toDegrees(cam.hFov); cam.fovOverrideDeg = Math.max(30f, Math.round(v) - 1f); saveCamFov(); },
                () -> { float v = cam.fovOverrideDeg > 0 ? cam.fovOverrideDeg : (float) Math.toDegrees(cam.hFov); cam.fovOverrideDeg = Math.min(110f, Math.round(v) + 1f); saveCamFov(); });
        s.action("📷", "ตั้งมุมกล้องตามค่าที่ตัววัดได้ล่าสุด (บรรทัด 'มุมกล้องจากการวัด' บน HUD) หรือกลับเป็นตามเครื่อง", "ใช้ค่าที่วัดได้", () -> runOnUiThread(() -> {
            float e = motion != null ? motion.fovEstDeg : 0f;
            if (e > 30f && e < 110f) cam.fovOverrideDeg = Math.round(e); else cam.fovOverrideDeg = 0f;
            saveCamFov();
        }));
        s.toggle("🔁", "วัดเวลาภาพกล้องกับเซนเซอร์หมุนเองทุก 10 วินาที (แค่หันหัวตามปกติ ไม่ต้องกดอะไร จำค่าไว้ในเครื่อง)", () -> motion.autoOn, () -> { motion.autoOn = !motion.autoOn; motion.autoSeq++; });
        s.toggle("⏲", "จูนเวลากล้อง-ไจโรเอง (ลองใช้ — ปิดไว้ก่อน: ยังไม่นิ่งบนเครื่องจริง)", () -> motion.tune.on, () -> { motion.tune.on = !motion.tune.on; if (motion.tune.on) motion.tune.reset(); else motion.offMs = 0f; });
        s.step("👁", "แก้ภาพซ้อน (ขยับเข้าหาจมูก)", () -> String.format("%.2f", rend.eyeShift),
                () -> rend.eyeShift = Math.max(-0.20f, Math.round((rend.eyeShift - 0.03f) * 100f) / 100f),
                () -> rend.eyeShift = Math.min(0.40f, Math.round((rend.eyeShift + 0.03f) * 100f) / 100f));

        s.cat("","Position");
        s.toggle("👁", "กล้องช่วยกันจอไหลข้าง (ลองใช้ — ปิดไว้ก่อน: ฉากใกล้ๆ อ่านมือสั่นเป็นการหมุน)", () -> vis.on, () -> { vis.on = !vis.on; motion.visOn = vis.on; });
        s.toggle("🧭", "เข็มทิศช่วยแก้ทิศ (กันจอไหล)", () -> compass, () -> compass = !compass);
        s.action("🏁", "วัดความเร็วโมเดลมือ GPU เทียบ CPU (ชูมือค้างไว้ในภาพประมาณ 25 วินาที ผลขึ้นบนจอ)", "เริ่มวัด", () -> runOnUiThread(this::benchHands));
        s.action("📍", "จัดหน้าต่างมาตรงหน้า", "จัดกลางใหม่", () -> rend.recenter = true);
        s.cycle("🚶", "เดินรอบได้", () -> motion.enabled ? (motion.err.isEmpty() ? String.format("เปิด %.1f,%.1f ม.", motion.px, motion.py) : "ผิดพลาด") : "ปิดอยู่", () -> {
            motion.enabled = !motion.enabled;
            motion.reset();
            for (VRRenderer.Win w : rend.wins) w.placeReq = true;
        });
        s.step("📏", "ขนาดห้อง (ความไวเดิน)", () -> String.format("ประมาณ %.1f ม.", motion.depthM),
                () -> motion.depthM = Math.max(1.5f, motion.depthM - 0.5f),
                () -> motion.depthM = Math.min(8f, motion.depthM + 0.5f));
        s.cycle("📐", "ปรับเทียบการเดิน", () -> motion.calibrating ? String.format("วัดได้ %.2f ม.", motion.calWalked()) : "เดิน 1 ม. แล้วกด", () -> {
            if (!motion.enabled) return;
            if (!motion.calibrating) motion.calStart(); else motion.calEnd(1.0f);
        });
        s.step("⏱", "หน่วงภาพกล้องตอนเดิน", () -> motion.tsReal ? "ใช้เวลาจากภาพ" : motion.lagMs + " ms",
                () -> motion.lagMs = Math.max(20, motion.lagMs - 20),
                () -> motion.lagMs = Math.min(200, motion.lagMs + 20));

        s.cat("","System");
        s.toggle("🎙", "สั่งด้วยเสียง (เฮ้ พ็อกเก็ต)", () -> voice != null && voice.isOn(), () -> toggleVoice());
        s.cycle("🌐", "ภาษาที่ฟัง", () -> voiceLangMode == 0 ? "ตามภาษาแอป" : voiceLangMode == 1 ? "ไทย" : voiceLangMode == 2 ? "อังกฤษ (English)" : "ไทย+อังกฤษ (สลับกัน)", () -> { voiceLangMode = (voiceLangMode + 1) % 4; if (voice != null && voice.isOn()) { voice.stop(); voice.start(); } });
        s.cycle("", "ภาษา", () -> Tr.thai ? "ไทย" : "English", () -> { Tr.setThai(!Tr.thai); refreshGlass(); settings.markDirty(); });
        s.cycle("🔌", "Shizuku (เปิดแอปจริงแบบลอย)", () -> NvShizuku.statusText() + (NvShizuku.ready() ? " | " + NvShizuku.inputInfo() : ""), () -> {
            NvShizuku.request();
            if (NvShizuku.ready()) { NvShizuku.restartInput(getPackageCodePath()); menu.toast("ตัวช่วยสัมผัสเร็ว: เริ่มใหม่"); }
            else menu.toast("Shizuku: " + NvShizuku.statusText());
        });
        s.action("♻", "คืนค่าตั้งต้นทั้งหมด", "รีเซ็ต", () -> { applyPrefs(defaults); resetWins(); refreshGlass(); savePrefsNow(); menu.toast("คืนค่าตั้งต้นแล้ว"); });
        s.action("🕸", "เวอร์ชันเว็บ (สำรอง)", "เปิด", () -> runOnUiThread(() -> {
            try { startActivity(new android.content.Intent(this, MainActivity.class)); } catch (Throwable t) { err = "web: " + t; }
            finish();
        }));
        s.action("⏻", "ออกจากแอป", "ออก", () -> runOnUiThread(() -> finishAffinity()));

        s.build();
    }

    // ---- quick sets for speed / heat (they only set the ordinary switches that are also in the list: heat setting, picture size, sharpening) ----
    private static final float[] PERF_SHARP = {0.5f, 0.2f, 0f};
    private static final int[] PERF_ECO = {1, 1, 3};
    private int perfIdx() {
        for (int i = 0; i < 3; i++) if (eco == PERF_ECO[i] && rend.autoRes && Math.abs(rend.sharpen - PERF_SHARP[i]) < 0.02f) return i;
        return -1;
    }
    private String perfName() {
        int i = perfIdx();
        return i == 0 ? "สวยสุด (ความคม 50%)" : i == 1 ? "สมดุล (ความคม 20%)" : i == 2 ? "เย็น/ลื่นสุด (ไม่เพิ่มความคม, ลดเหลือ 30 fps)" : "กำหนดเอง";
    }
    private void perfNext() {
        int n = (perfIdx() + 1) % 3;
        eco = PERF_ECO[n]; rend.autoRes = true; rend.sharpen = PERF_SHARP[n];
    }

    // ================= saved settings (kept when the app is closed) =================
    private static final String[] PK = {"ptMode", "ptGrip", "predict", "detW", "floaty", "glass", "cursorSz", "skel", "hud", "sharpen", "stereo", "lens", "eyeShift", "compass", "depthM", "lagMs", "handsN", "vrFov", "reproj", "camLagMs", "mainHand", "chroma", "handsGpu", "neck4", "flow", "eco", "autoRes", "tips", "pmenu", "lang", "lock", "range", "night", "scene", "anchor2", "menuG", "uiFov", "relShrink", "scrollPose", "barAnchor", "menuG2", "edgeG", "winSizeOld", "winSize", "pinchLatch", "skelV2", "skelV3", "wristPin", "edgeFist", "swayGate", "scrollAuto", "scrollSpd", "skelQ"};
    private boolean boot3d = false, rigSaved = false;
    /** the learned bone lengths and the switch of the steady skeleton are kept, so the hand is learned once */
    private void saveRig() {
        try {
            getSharedPreferences("pvr_rig", MODE_PRIVATE).edit().putString("p", cam.rig.isLearned() ? cam.rig.save() : "").putBoolean("on", cam.rigOn).apply();
            if (cam.rig.isLearned()) rigSaved = true;
        } catch (Throwable ignored) { }
    }
    private void loadRig() {
        try {
            android.content.SharedPreferences sp = getSharedPreferences("pvr_rig", MODE_PRIVATE);
            cam.rigOn = sp.getBoolean("on", true);
            rigSaved = cam.rig.load(sp.getString("p", ""));
        } catch (Throwable ignored) { }
    }
    private void save3d() {
        try {
            Nv3DHands h = rend.h3;
            getSharedPreferences("pvr_3d", MODE_PRIVATE).edit().putInt("style", h.style).putInt("color", h.color).putFloat("op", h.opacity).putFloat("th", h.thick)
                    .putBoolean("ges", h.gesture).putBoolean("both", h.gestureBoth).putBoolean("hide", h.hideCam).putInt("last", h.lastMode).putBoolean("boot2", boot3d).apply();
        } catch (Throwable ignored) { }
    }
    private void load3d() {
        try {
            android.content.SharedPreferences sp = getSharedPreferences("pvr_3d", MODE_PRIVATE);
            Nv3DHands h = rend.h3;
            h.style = Math.max(0, Math.min(2, sp.getInt("style", 0))); h.color = Math.max(0, Math.min(Nv3DHands.COLORS.length - 1, sp.getInt("color", 0)));
            h.opacity = Math.max(0.3f, Math.min(1f, sp.getFloat("op", 0.9f))); h.thick = Math.max(0.7f, Math.min(1.4f, sp.getFloat("th", 1f)));
            h.gesture = sp.getBoolean("ges", true); h.gestureBoth = sp.getBoolean("both", false); h.hideCam = sp.getBoolean("hide", true);
            h.lastMode = sp.getInt("last", 1) == 3 ? 3 : 1;
            boot3d = sp.getBoolean("boot2", false);
            rend.ghostFlat = sp.getBoolean("flat", true);
            rend.artic = sp.getBoolean("artic", true);
            rend.tipFix = sp.getBoolean("tipfix", false);
            rend.camOffMs = sp.getInt("camoff", 0);
            cam.fovOverrideDeg = Math.max(0f, Math.min(110f, sp.getFloat("camFov", 0f)));
            if (marker != null) { marker.on = sp.getBoolean("mkOn", false); marker.sizeCm = Math.max(5f, Math.min(60f, sp.getFloat("mkCm2", 12.7f))); marker.trueDistCm = Math.max(30f, Math.min(400f, sp.getFloat("mkDist", 100f))); }
            if (motion != null) { motion.autoOffMs = Math.max(-60f, Math.min(120f, sp.getFloat("camAuto", 0f))); motion.autoOn = sp.getBoolean("camAutoOn", true); autoSavedSeq = motion.autoSeq; }
            if (boot3d) h.mode = 1;                                    // the 3D hand is the hand of the app (the camera-pixel cut-out is the heavy, flickery one)
        } catch (Throwable ignored) { }
    }
    private String h3Str() { return rend.h3.mode > 0 ? "\n" + rend.h3.dbg : ""; }
    private double[] defaults;
    private double[] lastSaved;

    private double[] snapPrefs() {
        return new double[]{rend.pointMode, rend.pointGrip, rend.predict ? 1 : 0, cam.detW, rend.floaty ? 1 : 0, NvUi.glass, rend.cursorSz, rend.skel, hudOn ? 1 : 0,
                rend.sharpen, rend.stereo ? 1 : 0, rend.lens, rend.eyeShift, compass ? 1 : 0, motion.depthM, motion.lagMs, cam.handsN, rend.vrFov, rend.reproj ? 1 : 0, rend.camLagMs, rend.mainHand, rend.chroma, cam.handsGpu ? 1 : 0, rend.neck ? 1 : 0, cam.flowOn ? 1 : 0, eco, rend.autoRes ? 1 : 0, cam.tipsOn ? 1 : 0, rend.palmMenu ? 1 : 0, Tr.thai ? 1 : 0, hands.lockMine ? 1 : 0, hands.maxDistM, cam.night, rend.envScene, rend.curAnchor, rend.menuGest, rend.uiFov, rend.relShrink, rend.scrollPose ? 1 : 0, rend.barAnchor ? 1 : 0, rend.menuGest, rend.edgeGrab, 1.4f, rend.winSize, rend.pinchLatch ? 1 : 0, 1, 1, rend.wristPin ? 1 : 0, 1, rend.swayGate ? 1 : 0, rend.scrollAuto, rend.scrollSpd, 1};
    }

    private void applyPrefs(double[] v) {
        load3d(); loadLag(); loadRig();
        rend.pointMode = Math.max(0, Math.min(3, (int) v[0])); rend.pointGrip = Math.max(0, Math.min(2, (int) v[1])); rend.predict = v[2] > 0.5; cam.detW = (int) v[3]; rend.floaty = v[4] > 0.5;
        NvUi.glass = (int) v[5]; rend.cursorSz = (int) v[6]; rend.skel = (int) v[7]; hudOn = v[8] > 0.5;
        rend.sharpen = (float) v[9]; rend.stereo = v[10] > 0.5; rend.lens = (int) v[11]; rend.eyeShift = (float) v[12]; compass = v[13] > 0.5;
        motion.depthM = (float) v[14]; motion.lagMs = (int) v[15]; cam.handsN = Math.max(1, Math.min(2, (int) v[16])); rend.vrFov = (float) Math.max(50, Math.min(110, v[17]));
        rend.reproj = v[18] > 0.5; rend.camLagMs = Math.max(0, Math.min(250, (int) v[19])); rend.mainHand = v[20] > 0.5 ? 1 : 0; rend.chroma = (float) Math.max(-0.06, Math.min(0.06, v[21])); cam.handsGpu = v[22] > 0.5; rend.neck = v[23] > 0.5; cam.flowOn = v[24] > 0.5; eco = Math.max(0, Math.min(3, (int) v[25])); rend.autoRes = v[26] > 0.5; cam.tipsOn = v[27] > 0.5; rend.palmMenu = v[28] > 0.5; Tr.setThai(v.length > 29 && v[29] > 0.5); if (v.length > 31) { hands.lockMine = v[30] > 0.5; hands.maxDistM = (float) Math.max(0.4, Math.min(2.0, v[31])); } if (v.length > 32) { cam.night = Math.max(0, Math.min(2, (int) v[32])); rend.lift = cam.night == 0 ? 0f : cam.night == 1 ? 0.6f : 1.0f; } if (v.length > 33) rend.envScene = Math.max(0, Math.min(1, (int) v[33])); if (v.length > 34) rend.curAnchor = Math.max(0, Math.min(3, (int) v[34])); if (v.length > 35) rend.menuGest = Math.max(0, Math.min(1, (int) v[35])); if (v.length > 36) rend.uiFov = Math.max(0.5f, Math.min(1.2f, (float) v[36])); if (v.length > 37) rend.relShrink = (float) Math.max(0.0, Math.min(0.6, v[37])); if (v.length > 38) rend.scrollPose = v[38] > 0.5; if (v.length > 39) rend.barAnchor = v[39] > 0.5; rend.menuGest = v.length > 40 ? Math.max(0, Math.min(2, (int) v[40])) : 2; if (v.length > 41) rend.edgeGrab = Math.max(0, Math.min(2, (int) v[41])); if (v.length > 43) rend.winSize = Math.max(0.6f, Math.min(2.0f, (float) v[43])); if (v.length > 44) rend.pinchLatch = v[44] > 0.5; rend.skel = Math.max(0, Math.min(7, rend.skel)); rend.wristPin = v[47] > 0.5; rend.swayGate = v[49] > 0.5; rend.scrollAuto = Math.max(0, Math.min(2, (int) v[50])); rend.scrollSpd = Math.max(0.4f, Math.min(3.5f, (float) v[51]));
    }

    // ----- where the windows were left (turn, height, size, distance) -----
    private final float[][] winSv = new float[12][5];
    private double[] lastWin;
    private VRRenderer.Win winAt(int i) {
        switch (i) { case 0: return wMenu; case 1: return wClock; case 2: return wStats; case 3: return wKeys; case 4: return wSet; case 5: return wVideo; case 6: return wMedia; case 10: return aws[0]; case 11: return aws[1]; default: return i - 7 < bws.length ? bws[i - 7] : null; }
    }
    private void winApply(int i) {
        // window places are not kept any more: every window that opens slides in next to the others (settings are still kept)
    }
    private double[] winSnap() {
        return new double[60];                                                        // nothing about window places is kept
    }
    private void resetWins() {
        for (int i = 0; i < 12; i++) {
            java.util.Arrays.fill(winSv[i], 0f);
            VRRenderer.Win w = winAt(i);
            if (w != null) { w.hasSaved = false; w.placeDist = 0f; w.wantScale = 0f; }
        }
    }

    private void loadPrefs() {
        defaults = snapPrefs();
        try {
            android.content.SharedPreferences.Editor ed0 = getSharedPreferences("pocketvr_native", MODE_PRIVATE).edit();      // forget the places saved by older versions
            for (int i = 0; i < 12; i++) for (int k = 0; k < 5; k++) ed0.remove("w" + i + "_" + k);
            ed0.apply();
        } catch (Throwable ignored) { }
        lastWin = winSnap();
        try {
            android.content.SharedPreferences sp = getSharedPreferences("pocketvr_native", MODE_PRIVATE);
            double[] v = defaults.clone();
            for (int i = 0; i < PK.length; i++) if (sp.contains(PK[i])) v[i] = sp.getFloat(PK[i], (float) v[i]);
            boolean mig = false;
            if (!sp.contains("skelQ")) v[7] = 7;       // v3.254: the hand drawn from the model points in the Meta Quest style is the new default
            if (!sp.contains("edgeFist") && (int) v[41] != 0) v[41] = 1;       // v3.246: grabbing the rim of a window is by fist only; a value saved before means something else
            if (!sp.contains("skelV3")) { int k = (int) v[7]; if (k == 2) v[7] = 5; else if (k == 3) v[7] = 6; mig = true; }       // saved before v3.242: the two camera-pixel outlines become the new ones made from the model points only (v3.240 already wrote "skelV2" without changing the mode, so a new key is used)
            applyPrefs(v);
            if (mig) { lastSaved = snapPrefs(); savePrefsNow(); }
        } catch (Throwable ignored) { }
        lastSaved = snapPrefs();
    }

    private void savePrefsNow() {
        try {
            double[] v = snapPrefs();
            android.content.SharedPreferences.Editor ed = getSharedPreferences("pocketvr_native", MODE_PRIVATE).edit();
            for (int i = 0; i < PK.length; i++) ed.putFloat(PK[i], (float) v[i]);
            ed.apply();
            lastSaved = v; lastWin = winSnap();
        } catch (Throwable ignored) { }
    }

    private void saveCamFov() { try { getSharedPreferences("pvr_3d", MODE_PRIVATE).edit().putFloat("camFov", cam.fovOverrideDeg).apply(); } catch (Throwable ignored) { } }
    private NvMarkerTrack marker;
    private void saveMarker() { try { getSharedPreferences("pvr_3d", MODE_PRIVATE).edit().putBoolean("mkOn", marker.on).putFloat("mkCm2", marker.sizeCm).putFloat("mkDist", marker.trueDistCm).apply(); } catch (Throwable ignored) { } }
    private int autoSavedSeq = 0;
    private void saveAutoLag() {                    // the picture's delay measured by itself (NvLagFit): kept on the phone, it is the same every time
        NvMotion m = motion;
        if (m == null || m.autoSeq == autoSavedSeq) return;
        autoSavedSeq = m.autoSeq;
        try { getSharedPreferences("pvr_3d", MODE_PRIVATE).edit().putFloat("camAuto", m.autoOffMs).putBoolean("camAutoOn", m.autoOn).apply(); } catch (Throwable ignored) { }
    }
    private void savePrefsIfChanged() {
        if (lastSaved == null || !java.util.Arrays.equals(lastSaved, snapPrefs()) || lastWin == null || !java.util.Arrays.equals(lastWin, winSnap())) savePrefsNow();
    }


    // ---- voice commands ("เฮ้ พ็อกเก็ต ...") ----
    private NvVoice voice;
    private int voiceLangMode = 0;                                   // 0 follows the app language, 1 Thai, 2 English, 3 both (switches each time)
    private boolean voiceResume = false, voiceAfterPerm = false;
    private int lastTyped = 0;

    private boolean micOk() { return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED; }

    private void initVoice() {
        voice = new NvVoice(this, new NvVoice.Out() {
            @Override public void onCommand(String t) { try { runVoice(t); } catch (Throwable x) { say("คำสั่งผิดพลาด: " + x.getClass().getSimpleName()); } }
            @Override public void onDictate(String t) { try { dictate(t); } catch (Throwable x) { say("พิมพ์ไม่ได้: " + x.getClass().getSimpleName()); } }
            @Override public void onState(String s) { voiceMsg = s; if (!s.isEmpty()) menu.toast(s); }
            @Override public void onHeard(String s) { heard = s; }
        });
        voice.langSrc = c -> voiceLangMode == 1 ? "th-TH" : voiceLangMode == 2 ? "en-US" : voiceLangMode == 3 ? (c % 2 == 0 ? "th-TH" : "en-US") : (Tr.thai ? "th-TH" : "en-US");
    }

    private volatile String voiceMsg = "", heard = "";
    private void say(String s) { voiceMsg = s; menu.toast(s); try { settings.markDirty(); menu.markDirty(); } catch (Throwable ignored) { } }

    private void voiceAsk(final boolean once) {
        if (!micOk()) { voiceAfterPerm = true; voiceOnce = once; menu.toast("ถอดแว่นแล้วกดอนุญาตไมโครโฟนบนหน้าจอ"); runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 78)); return; }
        if (once) voice.listenOnce(); else voice.start();
        menu.markDirty(); settings.markDirty();
    }
    private boolean voiceOnce = false;

    private void toggleVoice() {
        if (voice.isOn()) { voice.stop(); say("ปิดสั่งเสียงแล้ว"); } else voiceAsk(false);
        menu.markDirty(); settings.markDirty();
    }

    private static boolean has(String n, String... ks) { for (String k : ks) if (n.contains(NvVoice.norm(k))) return true; return false; }
    private static boolean startsWith(String n, String... ks) { for (String k : ks) if (n.startsWith(NvVoice.norm(k))) return true; return false; }
    private static String after(String raw, String... ks) {
        String low = raw.toLowerCase(java.util.Locale.ROOT).trim();
        for (String k : ks) { int i = low.indexOf(k); if (i >= 0) return raw.trim().substring(Math.min(raw.trim().length(), i + k.length())).trim(); }
        return "";
    }

    private int firstBrowser() { for (int k = 0; k < brs.length; k++) if (brs[k] != null && bws[k] != null && bws[k].visible) return k; return -1; }

    /** the renderer draws one 3D game at a time (rend.world3): opening one closes the other */
    private void openGame(boolean gun) {
        if (gun) {
            if (wSword3 != null && wSword3.visible) rend.setVisible(wSword3, false, 0f, 0f);
            rend.world3 = gunWorld; rend.world3Win = wGun;
            if (cam.handsN < 2) { gunPrevHands = cam.handsN; cam.handsN = 2; }           // the gun needs both hands: one holds it, the other pulls the trigger
            showWin(wGun, 0f, 15f);
        } else {
            closeGun();
            rend.world3 = sword3o; rend.world3Win = wSword3;
            showWin(wSword3, 0f, 30f);
        }
    }
    private void closeGun() {
        if (gunWin != null) gunWin.stop();
        hideWin(wGun);
        if (gunPrevHands > 0) { cam.handsN = gunPrevHands; gunPrevHands = -1; }
    }

    private void hideWin(VRRenderer.Win w) { if (w != null && w.visible) rend.setVisible(w, false, 0f, 0f); }
    private void showWin(VRRenderer.Win w, float yaw, float pitch) { if (w != null && !w.visible) rend.setVisible(w, true, yaw, pitch); }

    /** web app names the way people say them (Thai and English), matched to the WEB list by name */
    private static final String[][] WEBSAY = {
        {"YouTube", "ยูทูป", "ยูทูบ", "youtube", "you tube"}, {"Facebook", "เฟซบุ๊ก", "เฟซบุค", "เฟส", "facebook"}, {"TikTok", "ติ๊กต๊อก", "ติ๊กต็อก", "ติกตอก", "tiktok", "tik tok"},
        {"Instagram", "อินสตาแกรม", "ไอจี", "instagram"}, {"X (Twitter)", "ทวิตเตอร์", "twitter"}, {"Netflix", "เน็ตฟลิกซ์", "เน็ตฟลิก", "netflix"}, {"Spotify", "สปอติฟาย", "สปอตติฟาย", "spotify"},
        {"แผนที่", "แผนที่", "แมพ", "maps", "google map"}, {"Gmail", "จีเมล", "อีเมล", "gmail", "email"}, {"Discord", "ดิสคอร์ด", "discord"}, {"WhatsApp", "วอทส์แอป", "วอตส์แอป", "whatsapp"},
        {"Telegram", "เทเลแกรม", "telegram"}, {"Reddit", "เรดดิต", "เรดดิท", "reddit"}, {"Twitch", "ทวิตช์", "twitch"}, {"Shopee", "ช็อปปี้", "ช้อปปี้", "ช็อปปี", "shopee"},
        {"Lazada", "ลาซาด้า", "lazada"}, {"Google Photos", "กูเกิลโฟโต้", "กูเกิลโฟโตส์", "google photos"},
    };

    private String webUrlFor(String n) {
        for (String[] a : WEBSAY) {
            boolean hit = false;
            for (int i = 1; i < a.length; i++) if (n.contains(NvVoice.norm(a[i]))) { hit = true; break; }
            if (!hit) continue;
            for (String[] w : WEB) if (w[2].equals(a[0])) return w[1];
        }
        return null;
    }

    private void closeAllWindows() {
        for (int k = 0; k < brs.length; k++) if (brs[k] != null && bws[k] != null && bws[k].visible) { brs[k].setActive(false); rend.setVisible(bws[k], false, 0f, 0f); }
        hideWin(wKeys); hideWin(wSet); hideWin(wFruit); hideWin(wSword3); closeGun(); hideWin(wClock); hideWin(wStats); hideWin(wMedia);
        if (wVideo.visible) video.onClose.run();
    }

    private void dictate(String t) {
        String n = NvVoice.norm(t);
        if (startsWith(n, "เสร็จ", "จบ", "หยุดพิมพ์", "พอ", "ยกเลิก", "stop", "done")) { voice.dictating = false; say("เลิกพิมพ์ด้วยเสียงแล้ว"); return; }
        NvKeyboard.Sink sk = kbd == null ? null : kbd.sink;
        if (sk == null) { voice.dictating = false; say("ไม่มีช่องพิมพ์ (แตะช่องพิมพ์ก่อน)"); return; }
        if (startsWith(n, "ลบ", "delete", "undo")) { for (int i = 0; i < Math.max(1, lastTyped); i++) sk.onBackspace(); lastTyped = 0; say("ลบแล้ว"); return; }
        if (n.equals(NvVoice.norm("ส่ง")) || n.equals(NvVoice.norm("ค้นหา")) || n.equals(NvVoice.norm("เอนเตอร์")) || n.equals(NvVoice.norm("ตกลง")) || n.equals("enter") || n.equals("search") || n.equals("send")) {
            sk.onEnter(kbd.text()); lastTyped = 0; say("กด Enter แล้ว"); return;
        }
        String s = t.trim();
        sk.onText(s); lastTyped = s.length();
        say("พิมพ์: " + s);
    }


    private static final String[] FILLER = {"เปิดให้หน่อย", "ให้หน่อย", "หน่อย", "ให้ที", "เปิดแอป", "เปิดหน้าต่าง", "เปิด", "ปิด", "แอปพลิเคชัน", "แอป", "หน้าต่าง", "ขอ", "ช่วย", "ไปที่", "ไปยัง", "ไป", "open", "launch", "start", "run", "show", "close", "the", "app", "please", "window", "go to"};
    /** last resort: the spoken words are compared by sound with the name of EVERY button / app / tool in the menu; the best (clear) match is pressed */
    private boolean fuzzyOpen(String raw, boolean close) {
        java.util.List<String> heard = new java.util.ArrayList<>();
        heard.add(raw);
        for (String s : voice.alts) if (s != null && !s.trim().isEmpty() && !heard.contains(s.trim())) heard.add(s.trim());
        NvUi.Btn best = null; float bs = 0f, second = 0f;
        for (NvUi.Btn b : menu.allButtons()) {
            if (b.act == null) continue;
            String nm; try { nm = b.label.get(); } catch (Throwable t) { continue; }
            if (nm == null || nm.isEmpty()) continue;
            String nm2 = Tr.t(nm);
            float sc = 0f;
            for (String h : heard) {
                String hh = h.toLowerCase(java.util.Locale.ROOT);
                for (String f : FILLER) hh = hh.replace(f, " ");
                sc = Math.max(sc, Math.max(NvVoice.similar(hh, nm), nm2.equals(nm) ? 0f : NvVoice.similar(hh, nm2)));
                sc = Math.max(sc, NvVoice.similar(h, nm) * 0.96f);
            }
            if (sc > bs) { second = bs; bs = sc; best = b; } else if (sc > second) second = sc;
        }
        if (best == null || bs < 0.72f || (second > bs - 0.04f && bs < 1f)) return false;
        final NvUi.Btn hit = best;
        boolean isOn = hit.on != null && hit.on.get();
        if (close && hit.on != null && !isOn) { say("ปิดอยู่แล้ว: " + hit.label.get()); return true; }
        if (!close && hit.on != null && isOn) { say("เปิดอยู่แล้ว: " + hit.label.get()); return true; }
        if (close && hit.on == null) { say("ปิดอันนี้ด้วยเสียงไม่ได้: " + hit.label.get()); return true; }
        say((close ? "ปิด " : "เปิด ") + hit.label.get());
        runOnUiThread(() -> { try { hit.act.run(); } catch (Throwable t) { say("ทำไม่ได้: " + t.getClass().getSimpleName()); } });
        return true;
    }

    private void runVoice(String raw) {
        final String n = NvVoice.norm(raw);
        if (n.isEmpty()) return;
        // stop listening
        if (has(n, "หยุดฟัง", "ปิดสั่งเสียง", "เลิกฟัง", "stop listening")) { voice.stop(); say("ปิดสั่งเสียงแล้ว"); return; }
        // dictation
        if (startsWith(n, "พิมพ์", "type ", "dictate")) {
            String rest = after(raw, "พิมพ์", "type", "dictate");
            if (kbd == null || kbd.sink == null) { say("แตะช่องพิมพ์ก่อน แล้วค่อยพูดว่า \"พิมพ์\""); return; }
            if (!rest.isEmpty()) { dictate(rest); return; }
            voice.dictating = true; lastTyped = 0; say("พูดข้อความได้เลย — จบด้วย \"เสร็จ\" / \"ส่ง\"");
            return;
        }
        // search
        if (startsWith(n, "ค้นหา", "search", "เสิร์ช", "หาใน", "google") || (startsWith(n, "หา") && n.length() > 3)) {
            String q = after(raw, "ค้นหา", "search", "เสิร์ช", "google");
            if (q.isEmpty() && raw.trim().startsWith("หา")) q = raw.trim().substring(2).trim();
            if (q.toLowerCase(java.util.Locale.ROOT).startsWith("for ")) q = q.substring(4).trim();
            if (q.isEmpty()) { say("จะค้นหาอะไร?"); return; }
            int b = firstBrowser();
            if (b >= 0) { brs[b].navigate(q); say("ค้นหา: " + q); }
            else { try { openWebFloating("https://www.google.com/search?q=" + java.net.URLEncoder.encode(q, "UTF-8")); } catch (Throwable t) { openWebFloating("https://www.google.com"); } say("ค้นหา: " + q); }
            return;
        }
        // browser navigation
        if (has(n, "ย้อนกลับ", "ถอยหลัง", "goback", "pageback") || n.equals("กลับ") || n.equals("back")) { int b = firstBrowser(); if (b >= 0) { brs[b].nav("back"); say("ย้อนกลับ"); } else say("ไม่มีเบราว์เซอร์ที่เปิดอยู่"); return; }
        if (has(n, "ไปข้างหน้า", "ถัดไป", "forward", "goforward")) { int b = firstBrowser(); if (b >= 0) { brs[b].nav("forward"); say("ไปข้างหน้า"); } return; }
        if (has(n, "รีเฟรช", "โหลดใหม่", "refresh", "reload")) { int b = firstBrowser(); if (b >= 0) { brs[b].nav("reload"); say("โหลดใหม่"); } return; }
        // video
        if (wVideo.visible && has(n, "หยุดวิดีโอ", "พักวิดีโอ", "เล่นต่อ", "เล่นวิดีโอ", "หยุดชั่วคราว", "pause", "play", "resume")) { video.playPause(); say(video.isPlaying() ? "เล่นต่อ" : "หยุดชั่วคราว"); return; }
        if (wVideo.visible && (n.equals("หยุด") || n.equals("เล่น") || n.equals("พัก"))) { video.playPause(); say(video.isPlaying() ? "เล่นต่อ" : "หยุดชั่วคราว"); return; }
        // controls
        if (has(n, "จัดกลาง", "รีเซ็ตกลาง", "รีเซนเตอร์", "recenter", "recentre", "re-center", "centerthe", "กลางจอ", "จัดใหม่", "resetview")) { rend.recenter = true; say("จัดกลางใหม่แล้ว"); return; }
        if (has(n, "ภาษาอังกฤษ", "english")) { Tr.setThai(false); refreshGlass(); settings.markDirty(); say("English"); return; }
        if (has(n, "ภาษาไทย", "thai")) { Tr.setThai(true); refreshGlass(); settings.markDirty(); say("ภาษาไทย"); return; }
        if (has(n, "ช่วยด้วย", "ทำอะไรได้", "คำสั่ง", "help", "whatcanyou", "commands")) {
            say("ลอง: เปิดเบราว์เซอร์ · เปิดยูทูป · ค้นหา … · ปิดทั้งหมด · พิมพ์ · จัดกลาง · โหมดโรงหนัง · เปิดเกมผลไม้");
            return;
        }
        boolean close = startsWith(n, "ปิด", "close", "เก็บ", "ซ่อน", "hide", "turnoff", "shutdown", "exit", "dismiss") || has(n, "ปิด");
        boolean open = !close;
        if (close && (has(n, "ทั้งหมด", "ทุกอัน", "ทุกหน้าต่าง", "closeall", "allwindows", "everything", "allapps"))) { closeAllWindows(); say("ปิดหน้าต่างทั้งหมดแล้ว"); return; }
        // web apps
        String url = webUrlFor(n);
        if (url != null) {
            if (close) { int b = firstBrowser(); if (b >= 0) { brs[b].setActive(false); rend.setVisible(bws[b], false, 0f, 0f); say("ปิดแล้ว"); } return; }
            openWebFloating(url); return;
        }
        if (has(n, "เบราว์เซอร์", "เบราเซอร์", "เว็บ", "browser", "chrome", "โครม", "internet", "webpage")) {
            if (close) { for (int k = 0; k < brs.length; k++) if (brs[k] != null && bws[k] != null && bws[k].visible) { brs[k].setActive(false); rend.setVisible(bws[k], false, 0f, 0f); } say("ปิดเบราว์เซอร์แล้ว"); }
            else { openBrowser(-1); say("เปิดเบราว์เซอร์"); }
            return;
        }
        if (has(n, "แป้นพิมพ์", "คีย์บอร์ด", "keyboard")) { if (close) hideWin(wKeys); else showWin(wKeys, 0f, -24f); say(close ? "ปิดคีย์บอร์ด" : "เปิดคีย์บอร์ด"); return; }
        if (has(n, "ตั้งค่า", "settings")) { if (close) hideWin(wSet); else showWin(wSet, 0f, 5f); say(close ? "ปิดตั้งค่า" : "เปิดตั้งค่า"); return; }
        if (has(n, "ฟันผลไม้", "เกมผลไม้", "ผลไม้", "fruit", "slicing")) { if (close) hideWin(wFruit); else showWin(wFruit, 0f, 2f); say(close ? "ปิดเกมผลไม้" : "เปิดเกมผลไม้"); return; }
        if (has(n, "เกมปืน", "ยิงปืน", "ยิงมอนสเตอร์", "ปืน", "fps", "gun", "shooter")) { if (close) closeGun(); else openGame(true); say(close ? "ปิดเกมปืน" : "เปิดเกมปืน"); return; }
        if (has(n, "ฟันดาบ", "เกมดาบ", "ดาบ", "มอนสเตอร์", "sword", "monster")) { if (close) hideWin(wSword3); else openGame(false); say(close ? "ปิดเกมดาบ" : "เปิดเกมดาบ"); return; }
        if (has(n, "นาฬิกา", "จับเวลา", "clock", "timer")) { if (close) hideWin(wClock); else showWin(wClock, 18f, 0f); say(close ? "ปิดนาฬิกา" : "เปิดนาฬิกา"); return; }
        if (has(n, "สถานะ", "status")) { if (close) hideWin(wStats); else showWin(wStats, -18f, 0f); say(close ? "ปิดสถานะ" : "เปิดสถานะ"); return; }
        if (has(n, "ฉากเมือง", "ฉากเสมือน", "โลกเสมือน", "virtualscene", "virtualworld", "citysc", "virtualroom")) { rend.envScene = close ? 0 : 1; say(close ? "กลับเป็นภาพกล้อง" : "เปิดฉากเมืองเสมือน"); return; }
        if (has(n, "โรงหนัง", "cinema", "theater")) { rend.cinema = !close; rend.recenter = true; say(close ? "ปิดโหมดโรงหนัง" : "เปิดโหมดโรงหนัง"); return; }
        if (has(n, "แกลเลอรี", "แกลลอรี่", "รูป", "ภาพ", "วิดีโอ", "gallery", "photos", "pictures", "videos")) {
            if (close) { if (wMedia.visible) media.onClose.run(); if (wVideo.visible) video.onClose.run(); say("ปิดแล้ว"); }
            else { openGallery(); say("เปิดแกลเลอรี"); }
            return;
        }
        if (has(n, "กอริลลา", "กอริลล่า", "gorilla")) {
            if (close) return;
            try {
                Intent gi = getPackageManager().getLaunchIntentForPackage("com.htmltoapk.gorillaworld");
                if (gi == null) say("ยังไม่ได้ติดตั้ง Gorilla World"); else { gi.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(gi); }
            } catch (Throwable t) { say("เปิด Gorilla World ไม่ได้"); }
            return;
        }
        if (has(n, "เมนู", "menu")) { menu.setOpen(open); say(open ? "เปิดเมนู" : "ปิดเมนู"); return; }
        if (fuzzyOpen(raw, close)) return;
        say("ไม่เข้าใจ: " + raw.trim() + "  (พูดว่า \"ช่วยด้วย\")");
    }


    // ---- status shown on the menu dock (clock is drawn by the menu itself) ----
    private long statT = 0;
    private void updateStatus() {
        long now = System.currentTimeMillis();
        if (now - statT < 4000 || menu == null) return;
        statT = now;
        boolean ch = false;
        try {
            android.content.Intent bi = registerReceiver(null, new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
            if (bi != null) {
                int lv = bi.getIntExtra("level", -1), sc = bi.getIntExtra("scale", 100), st = bi.getIntExtra("status", -1);
                int pct = sc > 0 && lv >= 0 ? lv * 100 / sc : -1;
                boolean cg = st == 2 || st == 5;
                if (pct != menu.battery || cg != menu.charging) { menu.battery = pct; menu.charging = cg; ch = true; }
            }
        } catch (Throwable ignored) { }
        try {
            int bars = -1; String kind = "";
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            android.net.NetworkInfo ni = cm == null ? null : cm.getActiveNetworkInfo();
            if (ni != null && ni.isConnected()) {
                if (ni.getType() == android.net.ConnectivityManager.TYPE_WIFI) {
                    kind = "Wi-Fi"; bars = 3;
                    try {
                        android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                        bars = Math.max(1, Math.min(4, android.net.wifi.WifiManager.calculateSignalLevel(wm.getConnectionInfo().getRssi(), 5)));
                    } catch (Throwable ignored) { }
                } else { kind = "มือถือ"; bars = 3; }
            }
            if (bars != menu.net || !kind.equals(menu.netKind)) { menu.net = bars; menu.netKind = kind; ch = true; }
        } catch (Throwable ignored) { }
        boolean mo = voice != null && voice.isOn();
        if (mo != menu.micOn) { menu.micOn = mo; ch = true; }
        if (ch) menu.markDirty();
    }

    /** the search field of the menu: the on-screen keyboard types into the filter */
    private void startMenuSearch() {
        runOnUiThread(() -> {
            if (kbd == null) return;
            kbd.sink = new NvKeyboard.Sink() {
                @Override public void onText(String t) { menu.filter = menu.filter + t; menu.relayout(); }
                @Override public void onBackspace() { String f = menu.filter; if (!f.isEmpty()) { menu.filter = f.substring(0, f.length() - 1); menu.relayout(); } }
                @Override public void onEnter(String all) { hideWin(wKeys); kbd.sink = null; }
            };
            showWin(wKeys, 0f, -24f);
        });
    }

    private void buildMenu() {
        buildSettings();
        final int GA = 0xFF5A5A63, GB = 0xFF38383E;
        final java.util.List<NvUi.Btn> webs = menu.addTab("", "เว็บแอป", "เว็บแอปยอดนิยม (เปิดเป็นหน้าต่างลอย)");
        final java.util.List<NvUi.Btn> tools = menu.addTab("", "เครื่องมือ", "เครื่องมือและระบบ");
        java.util.Set<String> shownW = new java.util.HashSet<>();
        for (String[] w : WEB) {
            if (!shownW.add(w[2])) continue;
            final String url = w[1];
            NvUi.Btn wb = new NvUi.Btn(w[3], () -> w[2], () -> "เปิดลอย", null, 0xFF3A6FD8, 0xFF2547A0, () -> openWebFloating(url));
            webs.add(wb);
            loadLogo(wb, url);
        }
        menu.home.add(new NvUi.Btn("🌐", () -> "เบราว์เซอร์", () -> browsersShown() > 0 ? browsersShown() + " หน้าต่าง" : "ปิดอยู่", () -> browsersShown() > 0, GA, GB, () -> {
            if (browsersShown() > 0) {                                     // hide them all (they keep their pages and rest quietly)
                for (int k = 0; k < brs.length; k++) if (brs[k] != null && bws[k].visible) { brs[k].setActive(false); rend.setVisible(bws[k], false, 0f, 0f); }
            } else {
                boolean any = false;                                         // bring back the ones that were open
                for (int k = 0; k < brs.length; k++) if (brs[k] != null && brs[k].isOpen()) { rend.setVisible(bws[k], true, BYAW[k], 4f); brs[k].setActive(true); any = true; }
                if (!any) openBrowser(0);
            }
        }));
        menu.home.add(new NvUi.Btn("🖼", () -> "แกลเลอรี/โรงหนัง", () -> rend.panoActive() ? "กำลังดูภาพ 360°" : (wVideo.visible ? "กำลังเล่นวิดีโอ" : (wMedia.visible ? "เปิดอยู่" : "รูป วิดีโอ 360°")), () -> wMedia.visible || wVideo.visible || rend.panoActive(), GA, GB, () -> {
            if (wMedia.visible) { media.onClose.run(); }
            else if (wVideo.visible) { video.onClose.run(); }
            else openGallery();
        }));
        menu.home.add(new NvUi.Btn("🎬", () -> "โหมดโรงหนัง", () -> rend.cinema ? "ห้องมืด เห็นแค่จอ" : "ปิดอยู่ (เห็นห้องจริง)", () -> rend.cinema, GA, GB, () -> { rend.cinema = !rend.cinema; rend.recenter = true; }));
        menu.home.add(new NvUi.Btn("⚙", () -> "ตั้งค่า", () -> wSet.visible ? "เปิดอยู่" : "ควบคุม แสดงผล VR ทดลอง", () -> wSet.visible, GA, GB, () -> rend.toggle(wSet, 0f, 5f)));
        tools.add(new NvUi.Btn("🌆", () -> "ฉากเมืองเสมือน", () -> rend.envScene == 1 ? "เปิดอยู่ (แทนภาพกล้อง)" : "ปิดอยู่ (เห็นห้องจริง)", () -> rend.envScene == 1, 0xFF8A5AE0, 0xFF5A32A8, () -> rend.envScene = rend.envScene == 1 ? 0 : 1));
        tools.add(new NvUi.Btn("🧊", () -> "โหมด 3D", () -> Nv3DHands.MODE_N[Math.max(0, Math.min(3, rend.h3.mode))] + " — กดเพื่อเปลี่ยน", () -> rend.h3.mode > 0, 0xFF3FA7D6, 0xFF2A6C99, () -> {
            Nv3DHands h = rend.h3;
            h.mode = h.mode == 0 ? 1 : h.mode == 1 ? 3 : 0;               // off -> hands only -> full 3D scene -> off
            if (h.mode > 0) h.lastMode = h.mode;
            save3d();
        }));
        tools.add(new NvUi.Btn("🤟", () -> "ท่ามือซ้าย 🤟🏻 สลับโหมด 3D", () -> rend.h3.gesture ? "เปิดอยู่ (ค้างท่า 1 วินาที)" : "ปิดอยู่", () -> rend.h3.gesture, GA, GB, () -> { rend.h3.gesture = !rend.h3.gesture; save3d(); }));
        tools.add(new NvUi.Btn("🙌", () -> "ท่า 🤟 ใช้ได้ทั้งสองมือ", () -> rend.h3.gestureBoth ? "เปิดอยู่ (เผื่อมือซ้ายไม่ติด)" : "ปิดอยู่ (เฉพาะมือซ้าย)", () -> rend.h3.gestureBoth, GA, GB, () -> { rend.h3.gestureBoth = !rend.h3.gestureBoth; save3d(); }));
        tools.add(new NvUi.Btn("🦍", () -> "Gorilla World", () -> "เปิดเกมกอริลลา (ต้องติดตั้งแยก)", null, GA, GB, () -> runOnUiThread(() -> {
            try {
                android.content.Intent gi = getPackageManager().getLaunchIntentForPackage("com.htmltoapk.gorillaworld");
                if (gi == null) { err = "ยังไม่ได้ติดตั้ง Gorilla World"; android.widget.Toast.makeText(this, "ยังไม่ได้ติดตั้ง Gorilla World", android.widget.Toast.LENGTH_LONG).show(); }
                else { gi.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(gi); }
            } catch (Throwable t) { err = "gorilla: " + t; }
        })));
        tools.add(new NvUi.Btn("🎙", () -> "สั่งด้วยเสียง", () -> voice.isOn() ? "ฟังอยู่ — \"เฮ้ พ็อกเก็ต\" แล้วสั่ง" : "ปิดอยู่ (กดเพื่อเปิด)", () -> voice.isOn(), 0xFFE0506A, 0xFFA02A42, () -> toggleVoice()));
        tools.add(new NvUi.Btn("🗣", () -> "พูดคำสั่งตอนนี้", () -> "ไม่ต้องมีคำปลุก พูดได้ 8 วินาที", null, GA, GB, () -> voiceAsk(true)));
        tools.add(new NvUi.Btn("⚔", () -> "เกมฟันดาบ 3D", () -> wSword3.visible ? "เปิดอยู่" : "มอนสเตอร์ 3D ในห้อง", () -> wSword3.visible, GA, GB, () -> { if (wSword3.visible) hideWin(wSword3); else openGame(false); }));
        tools.add(new NvUi.Btn("🔫", () -> "เกมยิงปืน FPS", () -> wGun.visible ? "เปิดอยู่" : "ยิงมอนสเตอร์ในห้อง ใช้สองมือ", () -> wGun.visible, GA, GB, () -> { if (wGun.visible) closeGun(); else openGame(true); }));
        tools.add(new NvUi.Btn("🍉", () -> "เกมฟันผลไม้", () -> wFruit.visible ? "เปิดอยู่" : "ปัดนิ้วฟันผลไม้", () -> wFruit.visible, GA, GB, () -> rend.toggle(wFruit, 0f, 2f)));
        tools.add(new NvUi.Btn("⏱", () -> "นาฬิกา/จับเวลา", () -> wClock.visible ? "เปิดอยู่" : "ปิดอยู่", () -> wClock.visible, GA, GB, () -> rend.toggle(wClock, 18f, 0f)));
        tools.add(new NvUi.Btn("📈", () -> "สถานะระบบ", () -> wStats.visible ? "เปิดอยู่" : "ปิดอยู่", () -> wStats.visible, GA, GB, () -> rend.toggle(wStats, -18f, 0f)));
        menu.home.add(new NvUi.Btn("📍", () -> "จัดกลางใหม่", () -> "วางเมนูตรงหน้า", null, GA, GB, () -> rend.recenter = true));
        tools.add(new NvUi.Btn("🕸", () -> "เวอร์ชันเว็บ (สำรอง)", () -> "เปิดหน้าเว็บเดิม", null, 0xFF8D6BFF, 0xFF4A2FB8, () -> runOnUiThread(() -> {
            try { startActivity(new android.content.Intent(this, MainActivity.class)); } catch (Throwable t) { err = "web: " + t; }
            finish();
        })));
        tools.add(new NvUi.Btn("⏻", () -> "ออกจากแอป", () -> "ปิด PocketVR", null, 0xFF6A3036, 0xFF4A2024, () -> runOnUiThread(() -> finishAffinity())));

        menu.onMic = () -> toggleVoice();
        menu.onSearch = () -> startMenuSearch();
        menu.dock.add(new NvUi.Btn("🏠", () -> "เมนู", null, () -> menu.open, 0, 0, () -> menu.toggleOpen()));
        menu.dock.add(new NvUi.Btn("⌨", () -> "คีย์บอร์ด", null, () -> wKeys.visible, 0, 0, () -> rend.toggle(wKeys, 0f, -24f)));
        menu.dock.add(new NvUi.Btn("🥽", () -> "แยกจอ", null, () -> rend.stereo, 0, 0, () -> rend.stereo = !rend.stereo));
        menu.dock.add(new NvUi.Btn("👓", () -> "เลนส์", null, () -> rend.lens > 0, 0, 0, () -> rend.lens = (rend.lens + 1) % 4));
        menu.dock.add(new NvUi.Btn("✋", () -> "คาดการณ์", null, () -> rend.predict, 0, 0, () -> rend.predict = !rend.predict));
        try {
            android.content.pm.PackageManager pm = getPackageManager();
            android.content.Intent q = new android.content.Intent(android.content.Intent.ACTION_MAIN);
            q.addCategory(android.content.Intent.CATEGORY_LAUNCHER);
            java.util.List<android.content.pm.ResolveInfo> infos = pm.queryIntentActivities(q, 0);
            java.util.List<android.content.pm.ResolveInfo> keep = new java.util.ArrayList<>();
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (android.content.pm.ResolveInfo ri : infos) {
                String p = ri.activityInfo.packageName;
                if (p.equals(getPackageName()) || !seen.add(p)) continue;
                keep.add(ri);
            }
            java.util.Collections.sort(keep, (a, b) -> String.valueOf(a.loadLabel(pm)).compareToIgnoreCase(String.valueOf(b.loadLabel(pm))));
            for (int i = 0; i < keep.size() && i < 60; i++) {
                final android.content.pm.ResolveInfo ri = keep.get(i);
                final String label = String.valueOf(ri.loadLabel(pm));
                final String pkg = ri.activityInfo.packageName;
                final String webUrl = webFor(pkg);
                final String comp = ri.activityInfo.packageName + "/" + ri.activityInfo.name;
                final Runnable outside = () -> runOnUiThread(() -> {
                    try {
                        android.content.Intent li = getPackageManager().getLaunchIntentForPackage(pkg);
                        if (li != null) startActivity(li);
                    } catch (Throwable ignored) { }
                });
                NvUi.Btn b = new NvUi.Btn("", () -> label,
                        () -> NvShizuku.ready() ? "📱 เปิดลอย" : (webUrl != null ? "🌐 เปิดลอย" : "เปิดนอก VR"),
                        null, 0xFF3A3F4B, 0xFF262932, () -> {
                    if (openRealApp(pkg, comp, label)) return;                          // the real app, in a floating window
                    if (NvShizuku.alive()) { NvShizuku.request(); menu.toast("กดอนุญาต PocketVR ในหน้าต่าง Shizuku แล้วลองใหม่"); return; }
                    if (webUrl != null) openWebFloating(webUrl); else outside.run();
                });
                b.icon = iconOf(ri.loadIcon(pm));
                menu.apps.add(b);
            }
        } catch (Throwable t) { err = "apps: " + t; }
        menu.relayout();
    }

    /** the real logo of a website for its card: kept on the phone after the first time (so it also shows offline), fetched in the background */
    private void loadLogo(final NvUi.Btn b, final String url) {
        new Thread(() -> {
            try {
                String host = android.net.Uri.parse(url).getHost();
                if (host == null) return;
                java.io.File f = new java.io.File(getCacheDir(), "logo_" + host.replaceAll("[^a-z0-9.]", "_") + ".png");
                android.graphics.Bitmap src = f.exists() ? android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath()) : null;
                if (src == null) {
                    java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL("https://www.google.com/s2/favicons?domain=" + host + "&sz=128").openConnection();
                    c.setConnectTimeout(6000); c.setReadTimeout(6000);
                    try (java.io.InputStream in = c.getInputStream()) { src = android.graphics.BitmapFactory.decodeStream(in); }
                    if (src == null) return;
                    try (java.io.FileOutputStream o = new java.io.FileOutputStream(f)) { src.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, o); } catch (Throwable ignored) { }
                }
                // on a light rounded plate, so a dark or white logo is seen on the dark card
                android.graphics.Bitmap bm = android.graphics.Bitmap.createBitmap(160, 160, android.graphics.Bitmap.Config.ARGB_8888);
                android.graphics.Canvas cv = new android.graphics.Canvas(bm);
                android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG | android.graphics.Paint.FILTER_BITMAP_FLAG);
                p.setColor(0xFFF4F6FA);
                cv.drawRoundRect(new android.graphics.RectF(0, 0, 160, 160), 36, 36, p);
                cv.drawBitmap(src, null, new android.graphics.RectF(30, 30, 130, 130), p);
                b.icon = bm;
                runOnUiThread(() -> menu.relayout());
            } catch (Throwable ignored) { }
        }, "logo").start();
    }

    private static android.graphics.Bitmap iconOf(android.graphics.drawable.Drawable d) {
        android.graphics.Bitmap bm = android.graphics.Bitmap.createBitmap(96, 96, android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c = new android.graphics.Canvas(bm);
        d.setBounds(0, 0, 96, 96);
        d.draw(c);
        return bm;
    }

    @Override public void onRequestPermissionsResult(int rc, String[] p, int[] r) {
        if (rc == 78) {
            if (r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED) { if (voiceAfterPerm) { if (voiceOnce) voice.listenOnce(); else voice.start(); } }
            else menu.toast("ยังไม่ได้รับอนุญาตไมโครโฟน");
            voiceAfterPerm = false;
            return;
        }
        if (rc == 77) {                                                  // pictures / videos permission (the app keeps running if it is refused)
            if (hasMediaPerm()) { media.reload(); rend.setVisible(wMedia, true, 0f, 0f); }
            else menu.toast("ยังไม่ได้รับอนุญาตให้อ่านรูป");
            return;
        }
        if (r.length == 0 || r[0] != PackageManager.PERMISSION_GRANTED) finish();
        else { gl.onPause(); gl.onResume(); }
    }

    private void immersive() {
        try {                                                  // the picture also under the camera hole / notch (on the side of the front camera), so the app is really full screen
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                android.view.WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.layoutInDisplayCutoutMode = android.os.Build.VERSION.SDK_INT >= 30 ? 3 : 1;    // ALWAYS (30+) / SHORT_EDGES
                getWindow().setAttributes(lp);
            }
        } catch (Throwable ignored) { }
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    /** is the VR screen in front? (a floating app that jumps onto the phone's own screen makes this false) */
    public static volatile boolean resumed = false;

    @Override protected void onResume() {
        fgNow = true;
        super.onResume();
        resumed = true;
        immersive();
        if (voiceResume && voice != null && micOk()) { voiceResume = false; voice.start(); }
        gl.onResume();
        try {
            sm = (android.hardware.SensorManager) getSystemService(SENSOR_SERVICE);
            rotSensor = sm.getDefaultSensor(android.hardware.Sensor.TYPE_GAME_ROTATION_VECTOR);
            if (rotSensor == null) rotSensor = sm.getDefaultSensor(android.hardware.Sensor.TYPE_ROTATION_VECTOR);
            magSensor = rotSensor != null && rotSensor.getType() == android.hardware.Sensor.TYPE_GAME_ROTATION_VECTOR ? sm.getDefaultSensor(android.hardware.Sensor.TYPE_ROTATION_VECTOR) : null;
            if (rotSensor != null) {                                 // fast readings (200 per second) so turning the head looks smooth
                boolean okFast = false;
                try { okFast = sm.registerListener(sl, rotSensor, 5000); } catch (Throwable ignored) { }
                if (!okFast) sm.registerListener(sl, rotSensor, android.hardware.SensorManager.SENSOR_DELAY_GAME);
            }
            if (magSensor != null) sm.registerListener(sl, magSensor, android.hardware.SensorManager.SENSOR_DELAY_UI);
            else err = "no turn sensor";
        } catch (Throwable t) { err = "sensor: " + t; }
        rend.recenter = true;
        ui.post(tick);
    }

    @Override protected void onPause() {
        fgNow = false;
        resumed = false;
        savePrefsNow();
        ui.removeCallbacks(tick);
        try { if (sm != null) sm.unregisterListener(sl); } catch (Throwable ignored) { }
        voiceResume = voice != null && voice.isOn() && !voice.once();
        if (voice != null) voice.stop();
        cam.stop();
        gl.onPause();
        super.onPause();
    }

    @Override protected void onDestroy() {
        try { if (video != null) video.release(); } catch (Throwable ignored) { }
        bgIo.shutdown();
        for (NvBrowser b : brs) { try { if (b != null) b.close(); } catch (Throwable ignored) { } }
        super.onDestroy();
    }

    @Override public void onWindowFocusChanged(boolean f) { super.onWindowFocusChanged(f); if (f) immersive(); }

    // called on the drawing thread when a new camera texture exists
    @Override public void onCamSurface(SurfaceTexture st) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) cam.start(st);
    }

    @Override public void onImageSize(int w, int h, boolean rot180) { rend.setImage(w, h, rot180); }

    @Override public void onError(String msg) { err = msg; }
}
