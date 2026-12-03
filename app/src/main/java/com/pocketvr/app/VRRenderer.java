package com.pocketvr.app;

import android.graphics.SurfaceTexture;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/** Draws camera -> small scene picture (+ hand skeleton) -> screen, mono or split (VR box) with optional lens warp. */
public class VRRenderer implements GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {
    public interface Host { void onCamSurface(SurfaceTexture st); }

    private static final float[] LENS_K = {0f, 0.12f, 0.22f, 0.35f};
    private static final int[] BONES = {0,1,1,2,2,3,3,4, 0,5,5,6,6,7,7,8, 5,9,9,10,10,11,11,12, 9,13,13,14,14,15,15,16, 13,17,17,18,18,19,19,20, 0,17};

    private final Host host;
    private final NvCam cam;
    public volatile boolean stereo = true;
    public volatile boolean ghostFlat = true;      // v3.271: the see-through hand (mode 6) as a flat 2D picture: one fill + one line, no tubes inside the fingers, no lighting, 5 texture reads instead of ~30 (a lot lighter on a weak GPU)
    public volatile NvGameWorld world3 = null;              // the 3D game in the room (the sword monsters or the gun game, one at a time), drawn while its window is shown
    public volatile Win world3Win = null;
    public final Nv3DHands h3 = new Nv3DHands();         // 3D mode: hands as 3D models, 3D things in the room, the left-hand 🤟 sign that switches it
    private float ilyProg = 0f, ilyNx = 0f, ilyNy = 0f;
    private final int[] depthRb = new int[1];
    public volatile int lens = 1;
    public volatile float chroma = 0f;                    // lens colour fringes (red / blue edges): the three colours are drawn a hair apart at the edges, the other way round
    public volatile float fps = 0;
    public volatile int fpsCap = 0;                        // 0 = as fast as the screen allows; 30 / 45 = slow down to save heat and battery
    public volatile boolean autoRes = true;                // lower the size of the picture when the frame rate cannot be kept, and raise it again when there is room
    public volatile float sceneScale = 1f;                 // 0.6 .. 1
    private long lastScaleT = 0, lastFrameNs = 0;
    public volatile boolean predict = true;
    public volatile int envScene = 0;       // 0 = the camera picture, 1 = a made-up dusk city instead (a virtual room around you)
    public volatile int skel = 7;           // 0 off, 1 skeleton, 2 glass hand (camera cut-out), 3 glowing outline (camera cut-out), 4 real hand through, 5 glass hand from the model points only (no camera pixels), 6 glowing outline from the model points only
    public volatile float predMs = 0;
    public NvUi ui;
    private int progUi, uiTex = 0;
    private volatile float[] rotNow = new float[]{1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};
    public volatile boolean recenter = false;
    public volatile boolean cinema = false;                // dark room: no camera picture, only the windows marked showInCinema
    public volatile float eyeShift = 0.12f;                // VR split view: how far each eye's picture is moved towards the nose (fixes a doubled picture)
    public volatile float lift = 0f;                      // brightens a dark camera picture (0 = off)
    public volatile float sharpen = 0.5f;                  // camera picture sharpening 0..1
    private boolean shown(Win w) { return w.visible && (!cinema || w.showInCinema); }
    private final float[] mP = new float[16], mM = new float[16];
    private float tanH = 0.65f, tanV = 0.37f;           // what the windows are drawn with (the field of view you see)
    private float tanHc = 0.65f, tanVc = 0.37f;         // what the camera picture covers (hands, pointer)
    private float winZoom = 1f;                          // windows are drawn this much bigger in the VR split view
    private float camScale = 1f;                        // camera picture size relative to the scene (below 1 = smaller, with a dark border)
    public volatile float uiFov = 0.64f;                // v3.231: scale of the field of view the windows are drawn with over the camera picture (1 = as the camera says; measured on the phone: 0.67 -> windows move ~0.8x the room, 0.55 -> ~1.3x, 0.64 -> ~0.94x)
    public volatile float dbgHfCam = 0f, dbgHfUse = 0f; // (HUD) the camera's field of view the app reads from the phone, and the one it draws with
    public volatile float vrFov = 80f;                 // VR split view: how wide each eye's view is in degrees; should match the headset lenses
    private static final float PANEL_D = 1.5f;
    private int progPanel, progVid, progPano, progEnv;
    // ---- 360 picture around the user (replaces the camera picture while it is on) ----
    private volatile android.graphics.Bitmap panoBmp = null;
    private volatile int panoCmd = 0;                       // 1 = show panoBmp, 2 = switch off
    private volatile boolean panoOn = false;
    private int panoTex = 0;
    private float panoLon0 = 0f;
    private final float[] rm3 = new float[9];
    public boolean panoActive() { return panoOn || panoCmd == 1; }
    /** a whole-sky (equirectangular) picture to look around in; null = back to the camera */
    public void setPano(android.graphics.Bitmap b) { panoBmp = b; panoCmd = b == null ? 2 : 1; }
    private float cnx = 0, cny = 0;
    private volatile float[] rotPrev = null;
    private volatile long tPrev = 0, tLast = 0;
    private volatile float[] rotView = new float[]{1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};   // what the picture is drawn with (the turn, carried on to this very moment)
    public void setRotation(float[] m) {
        float[] c = m.clone();
        rotPrev = rotNow; tPrev = tLast; tLast = System.nanoTime();
        rotNow = c;
        synchronized (rhLock) { rhT[rhI] = System.nanoTime(); rhM[rhI] = c; rhI = (rhI + 1) % rhT.length; }
    }
    // camera picture timewarp: the picture is ~100 ms old when it is shown, so it is turned by how far the head has turned since it was taken
    public volatile boolean reproj = true;
    public volatile int camOffMs = 0;                     // v3.282: extra time (ms, may be negative) added on top of the picture's age when it is turned to match the head: the camera's time stamp is the START of the picture, and the turn sensor has its own delay; set by hand in the settings so the windows stay still against the room while the head turns
    public volatile int camLagMs = 80;                    // used when the picture's own time cannot be trusted
    public volatile float camLagMeasured = 0f;            // how old the picture really is when shown (ms); 0 = not known
    private final Object rhLock = new Object();
    private final long[] rhT = new long[160];
    private final float[][] rhM = new float[160][];
    private int rhI = 0;
    private float[] frameRot = null;
    private final float[] dm3 = new float[9];
    /** keep the turn a clean rotation (columns of length 1, at right angles) */
    private static void ortho(float[] m) {
        float a0 = m[0], a1 = m[1], a2 = m[2];
        float l = (float) Math.sqrt(a0 * a0 + a1 * a1 + a2 * a2); if (l < 1e-6f) return;
        a0 /= l; a1 /= l; a2 /= l;
        float b0 = m[4], b1 = m[5], b2 = m[6];
        float d = a0 * b0 + a1 * b1 + a2 * b2;
        b0 -= d * a0; b1 -= d * a1; b2 -= d * a2;
        l = (float) Math.sqrt(b0 * b0 + b1 * b1 + b2 * b2); if (l < 1e-6f) return;
        b0 /= l; b1 /= l; b2 /= l;
        m[0] = a0; m[1] = a1; m[2] = a2; m[4] = b0; m[5] = b1; m[6] = b2;
        m[8] = a1 * b2 - a2 * b1; m[9] = a2 * b0 - a0 * b2; m[10] = a0 * b1 - a1 * b0;
        m[3] = m[7] = m[11] = m[12] = m[13] = m[14] = 0f; m[15] = 1f;
    }

    /** the head's turn at a moment in the past, in between the two readings around it (smooth even when the sensor is slow) */
    private float[] rotBefore(long t) {
        synchronized (rhLock) {
            float[] a = null, b = null; long ta = Long.MIN_VALUE, tb = Long.MAX_VALUE;
            for (int i = 0; i < rhT.length; i++) {
                if (rhM[i] == null) continue;
                if (rhT[i] <= t && rhT[i] > ta) { ta = rhT[i]; a = rhM[i]; }
                if (rhT[i] > t && rhT[i] < tb) { tb = rhT[i]; b = rhM[i]; }
            }
            if (a == null || b == null || tb - ta > 100_000_000L) return a;
            float f = (float) (t - ta) / (float) (tb - ta);
            float[] o = new float[16];
            for (int i = 0; i < 16; i++) o[i] = a[i] + (b[i] - a[i]) * f;
            ortho(o);
            return o;
        }
    }

    /** once per picture: carry the last two readings on to this moment, so the view turns smoothly even if the sensor is slower than the screen */
    private float[] rvSm = null;
    private void updateView() {
        float[] r1 = rotNow; long t1 = tLast;
        long now = System.nanoTime();
        if (r1 == null) return;
        // the turning speed is measured over about 40 ms, not between the last two readings: the readings reach the app in bunches, so two neighbours can be
        // 0.3 ms or 9 ms apart in arrival time, and a speed taken from them jumps about (the windows then sway while you turn)
        float[] r0 = null; long t0 = 0;
        synchronized (rhLock) {
            int n = rhT.length;
            for (int k = 1; k < n; k++) {
                int idx = ((rhI - 1 - k) % n + n) % n;
                if (rhM[idx] == null || rhT[idx] == 0 || rhT[idx] > t1) break;
                r0 = rhM[idx]; t0 = rhT[idx];
                if (t1 - rhT[idx] >= 40_000_000L) break;
            }
        }
        float span = (t1 - t0) / 1e9f, dt = (now - t1) / 1e9f;
        if (r0 == null || span < 0.012f || span > 0.25f || dt <= 0f) { rotView = r1; rvSm = r1.clone(); return; }
        // how fast the head is turning (rad/s): the angle of R1 * R0^T over the time between the two readings
        float tr = 0f;
        for (int r = 0; r < 3; r++) for (int j = 0; j < 3; j++) tr += r1[j * 4 + r] * r0[j * 4 + r];
        float ang = (float) Math.acos(Math.max(-1f, Math.min(1f, (tr - 1f) * 0.5f)));
        float speed = ang / span;
        // sticky when still: the sensor's tiny noise must not make the windows tremble, so below a slow turn the view is not carried forward and is eased heavily;
        // from a calm turn upwards it follows at once (no lag while you really move your head)
        float f = Math.max(0f, Math.min(1f, (speed - 0.02f) / 0.05f));        // 1 deg/s and slower: held still; 4.6 deg/s and faster: follows at once      // (it was 0.04 .. 0.34 rad/s: a slow turn was eased more than a quicker one, and the windows swayed while turning)
        float k = Math.min(dt, 0.004f) / span * f;             // never look further ahead than 12 ms (25 ms made the windows swing past when the head stopped)
        float[] e = new float[9];
        for (int r = 0; r < 3; r++) for (int c = 0; c < 3; c++) {
            float dl = 0f;
            for (int j = 0; j < 3; j++) dl += r1[j * 4 + r] * r0[j * 4 + c];          // R1 * R0^T
            e[r * 3 + c] = (r == c ? 1f : 0f) + k * (dl - (r == c ? 1f : 0f));
        }
        float[] o = new float[16];
        for (int r = 0; r < 3; r++) for (int c = 0; c < 3; c++) {
            float sm = 0f;
            for (int j = 0; j < 3; j++) sm += e[r * 3 + j] * r1[c * 4 + j];
            o[c * 4 + r] = sm;
        }
        ortho(o);
        float[] pv = rvSm;
        if (pv != null) {
            float tq = 0f;
            for (int r = 0; r < 3; r++) for (int c = 0; c < 3; c++) tq += o[c * 4 + r] * pv[c * 4 + r];
            float dev = (float) Math.acos(Math.max(-1f, Math.min(1f, (tq - 1f) * 0.5f)));     // how far the new turn is from what is shown now (rad)
            float al = 0.15f + 0.85f * f;                                // turning slowly must not lag behind the room (the windows then seem to swim and tilt against the camera picture)
            if (f < 0.3f && dev < 0.0012f) al = 0f;                    // still and less than ~0.07 deg off: it does not move at all (no trembling)
                                  // held still: only 8 % of the way each picture, so hand tremor and sensor noise do not show                      // still: 10 % of the way each picture; turning: all the way
            for (int i = 0; i < 16; i++) o[i] = pv[i] + (o[i] - pv[i]) * al;
            ortho(o);
        }
        rvSm = o.clone();
        rotView = o;
    }
    public float[] rotCopy() { return rotNow; }
    public volatile NvMotion motion;
    private final float[] tE = new float[16], tF = new float[16];
    private void shiftBy(Win w, float[] m, float ux, float uy, float uz) {   // the user is at (ux,uy,uz); the window was set up at its base
        android.opengl.Matrix.setIdentityM(tE, 0);
        android.opengl.Matrix.translateM(tE, 0, w.wx - ux, w.wy - uy, w.wz - uz);
        android.opengl.Matrix.multiplyMM(tF, 0, tE, 0, m, 0);
        System.arraycopy(tF, 0, m, 0, 16);
    }
    public volatile boolean flatWins = false;             // off (default): every window is a real flat thing in the room, seen in true perspective (no roll correction of any kind). On: it is turned square to the screen instead (top edge level with the screen, no perspective)
    public volatile boolean floaty = false;               // windows stay perfectly still unless this is switched on
    public volatile int cursorSz = 0;                     // 0 small and faint, 1 medium, 2 large
    public volatile int curAnchor = 3;        // where the pointer sits: 0 between thumb tip and index tip, 1 on the index fingertip, 2 on the index fingertip worked out from its joints, 3 on the real fingertip seen in the camera pixels
    public volatile int menuGest = 2;         // how the menu is opened / closed: 0 hold a fist in front of the camera, 1 hold thumb + middle finger together, 2 (v3.235) an open hand with the thumb tucked across the palm
    public volatile int pointMode = 2;        // point to select: 0 off, 1 just stretch the finger (held), 2 light push, 3 firm push
    public volatile int pointGrip = 1;        // how tightly the other fingers must be folded: 0 loose, 1 medium, 2 tight
    private final NvPoint pt = new NvPoint();
    private float idxLr = 0.9f, idxLf = 0f, tfx = 0f, tfy = 0f;
    private long idxLfT = 0;
    public volatile String ptDbg = "";
    private long ptDbgT = 0, lastPtClickT = 0;
    private float pkProg = 0;
    public volatile boolean swayGate = true; public volatile float swayRate = 2.2f, swaySpd = 1.5f; public String swDbg = "";
    private float swAng = 0f, swRate = 0f; private long swLastT = 0, swayT = 0;
    // v3.249: the pointer's own animation (before / while / after a click)
    private boolean cWasPress = false; private long cPressT = 0, cRelT = 0; private float cHov = 0f, cAppr = 0f;
    private boolean pkOn = false;
    private float handSpd = 0, lastTx = 0, lastTy = 0;
    private float[] lastRef = null;
    private final float[] tA = new float[16], tB = new float[16], tC = new float[16], tD = new float[16];

    /** A floating window in the room: it keeps its place when the phone turns, can float a little, be grabbed by its bar, and be pulled bigger or smaller. */
    public static class Win {
        public boolean lowDock = false;                    // the keyboard: rises up from below at the bottom, and no other window has to slide away for it
        public boolean anchor = false;                      // the main menu: new windows prefer to sit right next to it
        public final NvContent c;
        public final float widthM;
        public volatile boolean visible = false, placeReq = false, showInCinema = false;
        long settleUntil = 0, sStart = 0, sCalm = 0, sLast = 0; float[] sFwd = new float[3];   // settling: until the head has been still for a moment (or a limit), the window keeps being put in front of the eyes
        public volatile boolean hasSaved = false;            // the user moved / resized it once: remember where, and put it back there next time
        public volatile float defYaw = 0, defPitch = 0;      // where it appears by default (before the user moved it)
        public volatile float svYaw = 0, svPitch = 0, svScale = 1f, svDist = 1.5f, placeDist = 0f;
        public volatile float wantScale = 0;                 // size to take when (re)placed in front of the user; 0 = normal
        public volatile boolean newOpen = false;             // just opened (not just re-centred): it comes in with a slide
        float slideDegP = 0f;                                // the same, upwards
        float slideDeg = 0f;                                 // at the start of the slide the window is this many degrees to the right of where it ends up (it starts behind its neighbour)
        float animA = 1f, animS = 1f;                        // fade and size while it comes in
        boolean animOn = false;
        long animT0 = 0;
        public volatile boolean ghost = false;             // just chosen from the menu: shown see-through in front of you, one more click opens it for real
        public boolean game = false;                       // a game window: while one is up the thumb + middle finger menu gesture and its double tap are off (a fast swipe looks like them)
        public boolean noGhost = false;                    // opens at once (the menu itself, keyboard, cinema screen ...)
        public String title = "";                          // shown on the little bar under the window
        public NvUi.Txt titleFn = null;                    // (or worked out each time)
        public Runnable onClose = null, onBack = null;     // the bar's close and back buttons
        public boolean noBar = false;                      // no title bar under this window
        int btex = 0, barHov = -1, barDrawnHov = -2; String barDrawnTitle = "";
        android.graphics.Bitmap bbmp = null;
        long confT0 = 0;                                   // when the ghost was confirmed (it fades up from see-through)
        float pendYaw = 0f;                                // degrees it still has to slide sideways (+ = to the right) to make room for a new window
        int texW = 0, texH = 0;
        public volatile float offYaw = 0, offPitch = 0;      // where it appears, relative to the view centre (degrees)
        float[] rot = null;
        float scale = 1f;
        int tex = 0;
        final float[] mv = new float[16], mvp = new float[16], inv = new float[16];
        float[] aimV = null;                               // where (a direction in the phone's view) it is to be put when it is placed next to others
        boolean shrunk = false;                            // it was made smaller to fit beside the others (back to the usual size next time it opens)
        float wx, wy, wz;                                  // where the user stood when this window was put up (walk-around)
        float yawA, pitchA, dragYawOff, dragPitchOff, dragS0 = 1f, dragSize0 = 1f, dist = 1.5f, dragD0 = 1.5f;
        final float phase = (float) (Math.random() * 6.28);
        Win(NvContent c, float w) { this.c = c; this.widthM = w; }
    }
    public final java.util.concurrent.CopyOnWriteArrayList<Win> wins = new java.util.concurrent.CopyOnWriteArrayList<>();
    private Win menuWin = null, dragWin = null;
    private float rayYaw = 0, rayPitch = 0;
    private boolean prevPinch = false;

    public Win addWindow(NvContent c, float widthM) {
        Win w = new Win(c, widthM);
        wins.add(w);
        if (c instanceof NvUi) { menuWin = w; w.showInCinema = true; }
        return w;
    }

    /** show / hide a window (it appears in front of you, shifted by the given angles) */
    public void setVisible(Win w, boolean v, float offYaw, float offPitch) {
        w.offYaw = offYaw; w.offPitch = offPitch; w.defYaw = offYaw; w.defPitch = offPitch;
        if (v && !w.visible && w.hasSaved) { w.offYaw = w.svYaw; w.offPitch = w.svPitch; w.wantScale = w.svScale; w.placeDist = w.svDist; }
        if (v && !w.visible) {
            w.placeReq = true; w.newOpen = true; w.pendYaw = 0f; w.confT0 = 0;
            NvUi u = ui;
            if (u != null && u.open && w != menuWin && !w.noGhost) { w.ghost = true; u.setOpen(false); }       // picked from the menu: the menu folds away, the new window waits for one more click
            else w.ghost = false;
        }
        if (!v) { w.ghost = false; w.pendYaw = 0f; }
        w.visible = v;
    }
    public void toggle(Win w, float offYaw, float offPitch) { setVisible(w, !w.visible, offYaw, offPitch); }
    public void hideMenu() { if (menuWin != null) menuWin.visible = false; }

    private void toggleMenuGL() {
        if (menuWin == null) return;
        if (menuWin.visible) { menuWin.visible = false; if (dragWin == menuWin) endDrag(); }
        else {
            menuWin.offYaw = menuWin.hasSaved ? menuWin.svYaw : 0; menuWin.offPitch = menuWin.hasSaved ? menuWin.svPitch : 0;
            if (menuWin.hasSaved) { menuWin.wantScale = menuWin.svScale; menuWin.placeDist = menuWin.svDist; }
            menuWin.placeReq = true; menuWin.newOpen = true; menuWin.visible = true; if (ui != null) ui.setOpen(true); }
    }

    private boolean anyVisible() { for (Win w : wins) if (shown(w)) return true; return false; }
    public void setWinScale(Win w, float s) { w.scale = Math.max(0.5f, Math.min(2.5f, s)); }

    private void computeProj() {
        float aspect = (float) sceneW / Math.max(1, sceneH);
        float hf = Math.max(0.8f, Math.min(1.9f, cam.fovEff()));
        tanH = (float) Math.tan(hf / 2f);
        tanV = tanH / aspect;
        winZoom = 1f;
        dbgHfCam = (float) Math.toDegrees(hf);
        {   // v3.231: measured on the phone, a window moved only ~0.67 of what the room (camera picture) moved when the head turned. The camera picture and the windows share one
            // field of view (this one), so the scale of the windows is trimmed here: a narrower view makes the windows turn faster against the screen (as the room does);
            // they are made smaller in the world by the same amount so on the screen they keep the size they had. Only with the camera picture in a single (not split) view.
            boolean camBg = !(stereo && vw > 1 && vh > 1) && !cinema && !panoOn && envScene == 0 && h3.mode != 3;
            float us = Math.max(0.5f, Math.min(1.2f, uiFov));
            if (camBg && us != 1f) { tanH *= us; tanV = tanH / aspect; winZoom = us; }
        }
        dbgHfUse = (float) Math.toDegrees(2.0 * Math.atan(tanH));
        tanHc = tanH; tanVc = tanV;
        float tanBase = tanH;
        if (stereo && vw > 1 && vh > 1) {
            // in the VR box every eye looks through a lens with its own field of view. If the picture is drawn with a different one,
            // the world turns faster or slower than your head (that is what makes you dizzy). So the scene is drawn with the lens' field of view,
            // and the camera picture is shown at its true angular size inside it.
            float ea = (float) (vw / 2) / vh;
            float scx = ea < aspect ? ea / aspect : 1f;
            float fv = Math.max(40f, Math.min(120f, vrFov));
            tanH = (float) Math.tan(Math.toRadians(fv) / 2.0) / scx;
            tanV = tanH / aspect;
            winZoom = Math.max(1f, Math.min(2.2f, tanH / tanBase)) * 1.2f;   // a wider view makes windows look smaller: make them bigger by the same amount
        }
        // the camera picture always fills the whole eye (a small picture with black borders is worse than a slight zoom),
        // so hands, cursor and pointer use the same mapping as the picture
        tanHc = tanH; tanVc = tanV;
        camScale = 1f;
        float fovy = (float) Math.toDegrees(2.0 * Math.atan(tanV));
        android.opengl.Matrix.perspectiveM(mP, 0, fovy, aspect, 0.05f, 20f);
    }

    // turn a window about the phone's own view axes (yaw about the vertical view axis, pitch about the horizontal one)
    private void turnWin(Win w, float[] rn, float th, float ph) {
        // the sideways turn is about the world's UP (not the phone's own vertical axis): when the head is tilted down or up while a window is put up or moved,
        // a turn about the phone's axis would put the window on a slanted circle, and it would slide up or down on screen as you turn your head to it
        float gx = rn[8], gy = rn[9], gz = rn[10], gl = (float) Math.sqrt(gx * gx + gy * gy + gz * gz);
        if (gl < 0.5f) { gx = 0f; gy = 1f; gz = 0f; } else { gx /= gl; gy /= gl; gz /= gl; }
        android.opengl.Matrix.setRotateM(tA, 0, th, gx, gy, gz);
        android.opengl.Matrix.setRotateM(tB, 0, ph, 1f, 0f, 0f);
        android.opengl.Matrix.multiplyMM(tC, 0, tA, 0, tB, 0);
        android.opengl.Matrix.multiplyMM(tD, 0, tC, 0, rn, 0);
        android.opengl.Matrix.transposeM(tA, 0, rn, 0);                    // rn is a pure turn: its transpose is its inverse
        android.opengl.Matrix.multiplyMM(tB, 0, tA, 0, tD, 0);
        android.opengl.Matrix.multiplyMM(tC, 0, tB, 0, w.rot, 0);
        w.rot = tC.clone();
    }

    // put a window at the exact place yaw/pitch degrees (right / up) from where the phone looks, facing the viewer.
    // The neighbours' places (yawA / pitchA) are measured this way, so the new window lands right beside them even when the head is tilted up or down
    // (a turn about the world's vertical would put it on a slanted circle and it would not line up with its neighbour)
    private void aimWin(Win w, float yawDeg, float pitchDeg) { aimDir(w, viewDir(yawDeg, pitchDeg)); }

    // turn the window (which faces straight ahead) by the smallest turn so that its middle is in the direction d (unit vector in the phone's view)
    private void aimDir(Win w, float[] d) {
        float ang = (float) Math.toDegrees(Math.acos(Math.max(-1f, Math.min(1f, -d[2]))));
        if (ang < 0.01f || Float.isNaN(ang)) return;
        float ax = d[1], ay = -d[0], al = (float) Math.sqrt(ax * ax + ay * ay);
        if (al < 1e-4f) { ax = 0f; ay = 1f; } else { ax /= al; ay /= al; }
        android.opengl.Matrix.setRotateM(tE, 0, ang, ax, ay, 0f);
        android.opengl.Matrix.multiplyMM(tF, 0, w.rot, 0, tE, 0);
        w.rot = tF.clone();
    }

    // Like the windows of a Quest: the window stands like a wall (top edge level with the floor, no sideways tilt) and its face looks at the eyes:
    // below eye level it tilts its face up, above eye level it tilts down, by the angle it sits below / above (TILT_K = 1: looking exactly at the eyes; at most TILT_MAX).
    // It turns about its own centre, so it does not move.
    private static final float TILT_K = 1.0f, TILT_MAX = 55f;   // below eye level the face tilts up, above it tilts down (towards the eyes)
    private void uprightAboutCentre(Win w) {
        float[] r = w.rot;
        if (r == null) return;
        float bx = r[8], by = r[9], bz = r[10];
        float hl = (float) Math.sqrt(bx * bx + by * by);
        if (hl < 0.2f) { levelRoll(r); return; }                       // facing almost straight up or down: only the sideways tilt is taken out
        float nx = bx / hl, ny = by / hl;
        float cx = w.wx - bx * w.dist - sux, cy = w.wy - by * w.dist - suy, cz = w.wz - bz * w.dist - suz;     // where its middle is, seen from the eyes
        float el = (float) Math.toDegrees(Math.atan2(cz, Math.sqrt(cx * cx + cy * cy)));                      // + above eye level, - below
        float t = Math.max(-TILT_MAX, Math.min(TILT_MAX, -TILT_K * el));                                       // + = face tilted up
        float ct = (float) Math.cos(Math.toRadians(t)), st = (float) Math.sin(Math.toRadians(t));
        float mx = nx * ct, my = ny * ct, mz = st;                                                             // the new back axis (points to the eyes)
        w.wx += w.dist * (mx - bx); w.wy += w.dist * (my - by); w.wz += w.dist * (mz - bz);                    // the middle stays where it is: the origin moves with the turn
        float rx = -ny, ry = nx;                                                                              // right (level)
        float ux = -st * nx, uy = -st * ny, uz = ct;                                                          // up (level)
        r[0] = rx; r[1] = ry; r[2] = 0f;                                                                      // top edge level with the floor: no sideways tilt at all
        r[4] = ux; r[5] = uy; r[6] = uz;
        r[8] = mx; r[9] = my; r[10] = mz;
    }

    // remove the sideways tilt (roll) from a window turn: keep where it faces, make its top edge point up (world up = +Z of the rotation sensor)
    private static void levelRoll(float[] r) {
        float bx = r[8], by = r[9], bz = r[10];                       // the window's back axis in the room
        if (Math.abs(bz) > 0.97f) return;                              // facing straight up or down: no sideways direction to level against
        float rx = -by, ry = bx;                                       // right = up x back, with up = (0,0,1)
        float rl = (float) Math.sqrt(rx * rx + ry * ry);
        if (rl < 1e-4f) return;
        rx /= rl; ry /= rl;
        float ux = by * 0f - bz * ry, uy = bz * rx - bx * 0f, uz = bx * ry - by * rx;   // up = back x right
        r[0] = rx; r[1] = ry; r[2] = 0f;
        r[4] = ux; r[5] = uy; r[6] = uz;
    }

    private final float[] lvl = new float[16];
    private float sux = 0, suy = 0, suz = 0;          // smoothed user position, so the estimate arriving in small steps looks smooth
    // When you have walked away from the spot where a window was put up, turning/pushing it "about that old spot" goes the wrong way.
    // So at the moment of grabbing, the window is re-based on where you stand now: same place in the room, now measured from you,
    // and turned to face you (the smallest turn that does it).
    private void rebase(Win w, float ux, float uy, float uz) {
        if (w.rot == null) return;
        float[] r = w.rot;
        float ax = -r[8], ay = -r[9], az = -r[10];
        float cx = w.wx + ax * w.dist, cy = w.wy + ay * w.dist, cz = w.wz + az * w.dist;
        float vx = cx - ux, vy = cy - uy, vz = cz - uz;
        float L = (float) Math.sqrt(vx * vx + vy * vy + vz * vz);
        if (!(L > 0.2f) || Float.isNaN(L)) return;
        float nx = vx / L, ny = vy / L, nz = vz / L;
        float kx = ay * nz - az * ny, ky = az * nx - ax * nz, kz = ax * ny - ay * nx;
        float s = (float) Math.sqrt(kx * kx + ky * ky + kz * kz), c = ax * nx + ay * ny + az * nz;
        if (c > -0.99f && s > 1e-4f) {
            android.opengl.Matrix.setRotateM(tE, 0, (float) Math.toDegrees(Math.atan2(s, c)), kx / s, ky / s, kz / s);
            android.opengl.Matrix.multiplyMM(tF, 0, tE, 0, w.rot, 0);
            w.rot = tF.clone();
        }
        w.wx = ux; w.wy = uy; w.wz = uz;
        w.dist = L; w.dragD0 = L;
    }

    public volatile boolean neck = false;                   // the eyes sit in front of the neck: turning the head also moves the eyes a little (gives depth to the windows)
    private float mux = 0, muy = 0, muz = 0, hpx = 0, hpy = 0, hpz = 0;
    private void smoothUser() {
        NvMotion mo = motion;
        if (mo != null && mo.enabled) {
            // dead zone: the held position only follows when the tracked position is more than 2.5 cm away from it, so small jitter in the tracking never moves the windows
            float dx = mo.px - hpx, dy = mo.py - hpy, dz = mo.pz - hpz, dl = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (dl > 0.025f) { float g = (1f - 0.025f / dl) * 0.2f; hpx += dx * g; hpy += dy * g; hpz += dz * g; }
            mux += (hpx - mux) * 0.12f; muy += (hpy - muy) * 0.12f; muz += (hpz - muz) * 0.12f;
        }
        else { mux = muy = muz = hpx = hpy = hpz = 0f; }
        float nx = 0f, ny = 0f, nz = 0f;
        float[] rn = rotView;
        if (neck && rn != null) {
            // the eyes are 9 cm above and 10 cm in front of the point the head turns around (the neck): where they are in the room = that offset turned by the head's turn
            final float ey = 0.09f, ez = -0.10f;
            nx = rn[1] * ey + rn[2] * ez; ny = rn[5] * ey + rn[6] * ez; nz = rn[9] * ey + rn[10] * ez;
        }
        sux = mux + nx; suy = muy + ny; suz = muz + nz;
    }

    /**
     * A window that comes up on its standard place (the user has not moved it yet) sits right next to the windows that are already up:
     * flush against the side of one of them (nearest to the standard place, the right side first), so the windows form a row and never lie on top of each other.
     * It then slides out from behind that neighbour into its place (see updateWin). Angles: positive yaw = to the right, positive pitch = up.
     */
    public volatile String placeDbg = "";                          // what the last placement did (shown in the HUD, to find out why a window did not land beside another)
    private float rowUx = 0f, rowUy = 1f, rowUz = 0f;                // the 'up' of the row of windows being built (the main menu's own up, in the phone's view): beside = along its own horizontal
    private float hitPw = 0.5f, hitPh = 0.4f, hitD = 1.5f;
    // a window tilted towards the eyes has its near edge closer than its middle, so it looks wider there: the distance (horizontal, m) of that near edge
    private static float nearD(float dh, float halfH, float sinTilt) { return Math.max(0.3f * dh, dh - halfH * Math.abs(sinTilt)); }
    private static float tiltSinOfEl(float elDeg) { return (float) Math.sin(Math.toRadians(Math.min(TILT_MAX, Math.abs(TILT_K * elDeg)))); }                      // the window being placed: its drawn width (m) and distance (m)
    // does a window put in the direction n (unit vector in the phone's view) land on another window? Measured along the row's horizontal (the same as where it is put),
    // so a window right beside its neighbour is not counted as overlapping it when the head is tilted up or down
    private boolean hitsAt(Win w, float[] nc, float hw, float hh) {
        float ux = rowUx, uy = rowUy, uz = rowUz;
        float fx = 0f, fy = 0f, fz = -1f, dp = fz * uz;
        fx -= dp * ux; fy -= dp * uy; fz -= dp * uz;                // straight ahead, flattened onto the row's horizontal
        float fl = (float) Math.sqrt(fx * fx + fy * fy + fz * fz);
        boolean flat = fl > 0.2f;
        float hx = 0f, hy = 0f, hz = 0f;
        if (flat) { fx /= fl; fy /= fl; fz /= fl; hx = uy * fz - uz * fy; hy = uz * fx - ux * fz; hz = ux * fy - uy * fx; }
        float elC = (float) Math.asin(Math.max(-1f, Math.min(1f, nc[0] * ux + nc[1] * uy + nc[2] * uz)));
        float azC = flat ? (float) Math.atan2(nc[0] * hx + nc[1] * hy + nc[2] * hz, nc[0] * fx + nc[1] * fy + nc[2] * fz) : 0f;
        float hwC = flat ? (float) Math.toDegrees(Math.atan(hitPw / 2f / nearD(hitD * Math.max(0.3f, (float) Math.cos(elC)), hitPh / 2f, tiltSinOfEl((float) Math.toDegrees(elC))))) : hw;
        float cyaw = (float) Math.toDegrees(Math.atan2(nc[0], -nc[2])), cpit = (float) Math.toDegrees(Math.asin(Math.max(-1f, Math.min(1f, nc[1]))));
        for (Win o : wins) {
            if (o == w || !shown(o) || o.rot == null || o.placeReq || o.showInCinema && cinema) continue;
            android.graphics.Bitmap ob = o.c.bitmap();
            if (ob == null || ob.getWidth() <= 0) continue;
            float opw0 = o.widthM * o.scale * winZoom, oph = opw0 * ob.getHeight() / ob.getWidth(), opw = opw0 * o.c.visFrac();
            float od = Math.max(0.3f, o.dist);
            float ohh = (float) Math.toDegrees(Math.atan(oph / 2f / od));
            float ohwView = (float) Math.toDegrees(Math.atan(opw / 2f / od));
            if (ohwView > 45f) continue;                       // something huge (the cinema screen): do not dodge it
            if (!flat) {
                float dy = Math.abs(cyaw - o.yawA); if (dy > 180f) dy = 360f - dy;
                if (dy < hw + ohwView + 0.3f && Math.abs(cpit - o.pitchA) < hh + ohh + 0.3f) return true;
                continue;
            }
            float[] no = viewDir(o.yawA, o.pitchA);
            if (Math.abs(o.yawA) > 90f) { no[0] = (float) (Math.sin(Math.toRadians(o.yawA)) * Math.cos(Math.toRadians(o.pitchA))); no[1] = (float) Math.sin(Math.toRadians(o.pitchA)); no[2] = (float) (-Math.cos(Math.toRadians(o.yawA)) * Math.cos(Math.toRadians(o.pitchA))); }
            float elO = (float) Math.asin(Math.max(-1f, Math.min(1f, no[0] * ux + no[1] * uy + no[2] * uz)));
            float azO = (float) Math.atan2(no[0] * hx + no[1] * hy + no[2] * hz, no[0] * fx + no[1] * fy + no[2] * fz);
            float dAz = Math.abs(azC - azO); if (dAz > Math.PI) dAz = (float) (2 * Math.PI) - dAz;
            float ohwAz = (float) Math.toDegrees(Math.atan(opw / 2f / nearD(od * Math.max(0.3f, (float) Math.cos(elO)), oph / 2f, o.rot[10])));
            float dEl = (float) Math.toDegrees(Math.abs(elC - elO));
            if (Math.toDegrees(dAz) < hwC + ohwAz + 0.3f && dEl < hh + ohh + 0.3f) return true;
        }
        return false;
    }

    private static final float OPEN_MAXW = 0.85f;               // a window opens at most this wide (metres at the standard distance): not too big for the view
    private static final float MAX_FRONT_YAW = 65f;              // a new window never goes further round than this: never to the side of you or behind you
    private float openScale(Win w) { return Math.min(1f, OPEN_MAXW / Math.max(0.1f, w.widthM)) * Math.max(0.5f, Math.min(2.2f, winSize)); }

    /**
     * A new window sits right next to the windows that are already up (not next to your body): flush against the right or left side of one of them,
     * or just above / below it, never on top of another one. Of all the free places beside the open windows it takes the one nearest to where you look,
     * so the group grows outwards from the middle. It never goes round to the side or behind you, and it slides out from behind its neighbour (see updateWin).
     * Angles: positive yaw = to the right, positive pitch = up.
     */
    // direction (unit vector in the phone's view) of a spot yaw / pitch degrees to the right / up of straight ahead
    private static float[] viewDir(float yawDeg, float pitchDeg) {
        float x = (float) Math.tan(Math.toRadians(yawDeg)), y = (float) Math.tan(Math.toRadians(pitchDeg)), z = -1f;
        float l = (float) Math.sqrt(x * x + y * y + 1f);
        return new float[]{x / l, y / l, z / l};
    }
    // turn a direction about the room's up axis (k = up, in view coords) by deg degrees (positive = to the left seen from above)
    private static float[] turnAboutUp(float[] n, float deg, float kx, float ky, float kz) {
        float c = (float) Math.cos(Math.toRadians(deg)), s = (float) Math.sin(Math.toRadians(deg));
        float dot = kx * n[0] + ky * n[1] + kz * n[2];
        float cx = ky * n[2] - kz * n[1], cy = kz * n[0] - kx * n[2], cz = kx * n[1] - ky * n[0];
        return new float[]{n[0] * c + cx * s + kx * dot * (1 - c), n[1] * c + cy * s + ky * dot * (1 - c), n[2] * c + cz * s + kz * dot * (1 - c)};
    }

    // a window's own 'up' axis, seen from the phone (the main menu may be a little tilted, and windows beside it are lined up along its own horizontal)
    private static float[] upInView(Win o, float[] rn) {
        float x = o.rot[4], y = o.rot[5], z = o.rot[6];
        float vx = rn[0] * x + rn[4] * y + rn[8] * z, vy = rn[1] * x + rn[5] * y + rn[9] * z, vz = rn[2] * x + rn[6] * y + rn[10] * z;
        float l = (float) Math.sqrt(vx * vx + vy * vy + vz * vz);
        return l > 1e-4f ? new float[]{vx / l, vy / l, vz / l} : new float[]{rn[8], rn[9], rn[10]};
    }
    private void avoidOverlap(Win w) {
        w.slideDeg = 0f; w.slideDegP = 0f; w.aimV = null;
        if (w.hasSaved) return;
        if (w.anchor || w.lowDock) return;                        // the main menu always opens straight in front of you, other windows make room by sitting beside it
        if (w.shrunk) { w.wantScale = 0f; w.shrunk = false; }
        android.graphics.Bitmap bm = w.c.bitmap();
        if (bm == null || bm.getWidth() <= 0) { placeDbg = "place: no picture yet"; return; }
        // it must join the others: first beside the main menu in front of you, then smaller, then further and further round the side (a row around you: turn your head to it)
        if (tryPlace(w, bm, 1f, MAX_FRONT_YAW, false)) return;
        if (tryPlace(w, bm, 0.8f, MAX_FRONT_YAW, false)) return;
        if (tryPlace(w, bm, 0.65f, MAX_FRONT_YAW, false)) return;
        if (tryPlace(w, bm, 1f, 120f, false)) return;
        if (tryPlace(w, bm, 1f, 175f, false)) return;
        tryPlace(w, bm, 0.65f, 175f, true);                       // the last resort (not joined to the menu): stacked above / below the standard place
    }

    private static float asinDeg(float x) { return (float) Math.toDegrees(Math.asin(Math.max(-1f, Math.min(1f, x)))); }

    private boolean tryPlace(Win w, android.graphics.Bitmap bm, float f, float maxYaw, boolean stack) {
        float sc = (w.wantScale > 0 ? w.wantScale : openScale(w)) * f, d = w.placeDist > 0f ? w.placeDist : PANEL_D;
        float pw = w.widthM * sc * winZoom * w.c.visFrac(), ph = w.widthM * sc * winZoom * bm.getHeight() / bm.getWidth();
        float hw = (float) Math.toDegrees(Math.atan(pw / 2f / d)), hh = (float) Math.toDegrees(Math.atan(ph / 2f / d));
        float baseY = w.offYaw, baseP = w.offPitch;
        hitPw = pw; hitPh = ph; hitD = d;
        float[] rv = rotView; float wux = rv[8], wuy = rv[9], wuz = rv[10];            // the room's up, seen from the phone
        rowUx = wux; rowUy = wuy; rowUz = wuz;
        for (Win an : wins) if (an != w && an.anchor && shown(an) && an.rot != null && !an.placeReq) { float[] ua = upInView(an, rv); rowUx = ua[0]; rowUy = ua[1]; rowUz = ua[2]; break; }
        final float gap = 1.4f;                                   // degrees between two windows
        int cap = 4 * wins.size() + 4;
        float[][] cv = new float[cap][];
        float[] cy = new float[cap], cp = new float[cap], sY = new float[cap], sP = new float[cap];
        boolean[] isAnchor = new boolean[cap], isVert = new boolean[cap];
        int nc = 0;
        for (Win o : wins) {
            if (o == w || !shown(o) || o.rot == null || o.placeReq || o.showInCinema && cinema) continue;
            android.graphics.Bitmap ob = o.c.bitmap();
            if (ob == null || ob.getWidth() <= 0) continue;
            float opw0 = o.widthM * o.scale * winZoom, oph = opw0 * ob.getHeight() / ob.getWidth(), opw = opw0 * o.c.visFrac();
            float od = Math.max(0.3f, o.dist);
            float ohw = (float) Math.toDegrees(Math.atan(opw / 2f / od)), ohh = (float) Math.toDegrees(Math.atan(oph / 2f / od));
            if (ohw > 50f) continue;                                  // the cinema screen: not one to sit next to
            float[] nv = viewDir(o.yawA, o.pitchA);
            if (Math.abs(o.yawA) > 90f) { double ya = Math.toRadians(o.yawA), pa = Math.toRadians(o.pitchA); nv = new float[]{(float) (Math.sin(ya) * Math.cos(pa)), (float) Math.sin(pa), (float) (-Math.cos(ya) * Math.cos(pa))}; }
            float[] ko = upInView(o, rv);                                                                   // beside = along that window's own horizontal
            float kx = o.rot[0], ky = o.rot[1], kz = o.rot[2];                                              // its own right axis (room) -> view
            float[] kr = {rv[0] * kx + rv[4] * ky + rv[8] * kz, rv[1] * kx + rv[5] * ky + rv[9] * kz, rv[2] * kx + rv[6] * ky + rv[10] * kz};
            float sinEl = nv[0] * ko[0] + nv[1] * ko[1] + nv[2] * ko[2];
            float cosEl = Math.max(0.3f, (float) Math.sqrt(Math.max(0f, 1f - sinEl * sinEl)));
            float elNb = asinDeg(nv[0] * wux + nv[1] * wuy + nv[2] * wuz);                                  // the neighbour's height above eye level: both windows lean by about this much
            float wo = (float) Math.toDegrees(Math.atan(opw / 2f / nearD(od * cosEl, oph / 2f, o.rot[10])));
            float wn = (float) Math.toDegrees(Math.atan(pw / 2f / nearD(d * cosEl, ph / 2f, tiltSinOfEl(elNb))));
            float dA = wo + wn + gap, ev = ohh + hh + gap;
            for (int v4 = 0; v4 < 4; v4++) {
                float[] q; float slY = 0f, slP = 0f;
                if (v4 < 2) { int sd = v4 == 0 ? 1 : -1; q = turnAboutUp(nv, -sd * dA, ko[0], ko[1], ko[2]); slY = -sd * dA; }       // right of it / left of it
                else { int sg = v4 == 2 ? 1 : -1; q = turnAboutUp(nv, sg * ev, kr[0], kr[1], kr[2]); slP = -sg * ev; }               // above it / below it
                cv[nc] = q; cy[nc] = (float) Math.toDegrees(Math.atan2(q[0], -q[2])); cp[nc] = asinDeg(q[1]);
                sY[nc] = slY; sP[nc] = slP; isAnchor[nc] = o.anchor; isVert[nc] = v4 >= 2; nc++;
            }
        }
        if (nc == 0) { placeDbg = "place: nothing to sit next to (menu shown=" + (menuWin != null && shown(menuWin)) + ")"; return true; }      // nothing to sit next to: the standard place
        int best = -1; float bestC = 1e9f;
        boolean anchorOnly = false;                                // a free place next to the main menu beats every other place
        for (int i = 0; i < nc; i++) if (isAnchor[i] && (stack || !isVert[i]) && Math.abs(cy[i]) <= maxYaw && Math.abs(cp[i]) <= 50f && !hitsAt(w, cv[i], hw, hh)) { anchorOnly = true; break; }
        for (int i = 0; i < nc; i++) {
            if (anchorOnly && !isAnchor[i]) continue;
            if (Math.abs(cy[i]) > maxYaw || Math.abs(cp[i]) > 50f) continue;
            if (isVert[i] && !stack) continue;                        // above / below only as the very last resort: windows must line up beside each other
            if (hitsAt(w, cv[i], hw, hh)) continue;
            float c = 0.75f * Math.abs(cy[i]) + 0.25f * Math.abs(cy[i] - baseY) + Math.abs(cp[i] - baseP) + (isVert[i] ? 30f : 0f) + (isAnchor[i] ? -25f : 0f) + (sY[i] > 0f ? 0.01f : 0f);     // the right side wins a tie
            if (c < bestC) { bestC = c; best = i; }
        }
        if (best < 0) {
            placeDbg = "place: no free spot beside anything (" + nc + " tried, size " + Math.round(f * 100) + "%, to " + Math.round(maxYaw) + " deg)";
            if (stack) for (int k = 1; k <= 4; k++) for (int sg = -1; sg <= 1; sg += 2) {
                float p = baseP + sg * k * (hh * 2f + gap);
                if (Math.abs(p) <= 50f && !hitsAt(w, viewDir(baseY, p), hw, hh)) { w.offPitch = p; if (f < 1f) { w.wantScale = sc; w.shrunk = true; } return true; }
            }
            return false;
        }
        placeDbg = String.format(java.util.Locale.US, "place: %d spots, menu-first=%b, pick %d at yaw %.0f pitch %.0f (half-width %.0f deg, size %d%%)", nc, anchorOnly, best, cy[best], cp[best], hw, Math.round(f * 100));
        w.aimV = cv[best]; w.offYaw = cy[best]; w.offPitch = cp[best];
        w.slideDeg = sY[best];                                    // it starts at the middle of its neighbour and slides out to its place
        w.slideDegP = sP[best];
        if (f < 1f) { w.wantScale = sc; w.shrunk = true; }          // it came in smaller to fit
        return true;
    }

    private boolean pushRightNext = true;                           // a window exactly in the middle gives way to the right first, then to the left, and so on
    private boolean prevUiOpen = false;

    /**
     * A window that is opened comes up straight in front of you. The windows already there that would lie under it slide sideways (to the right or the left,
     * taking turns) and stay in a row beside it: each one only moves as far as it needs to, and the ones next to it move on in turn.
     */
    private void placeCentre(Win w) {
        w.slideDeg = 0f; w.slideDegP = 0f; w.aimV = null;
        if (w.shrunk) { w.wantScale = 0f; w.shrunk = false; }
        if (w == menuWin && w.newOpen) w.slideDegP = -16f;           // the main menu rises up out of the navigation bar
        if (w.lowDock) w.slideDegP = -14f;                           // the keyboard rises up from the bottom
        float yc = 0f;                                              // the yaw the new window comes up at: straight ahead, or where the user left it
        if (w.hasSaved) yc = w.offYaw; else w.offYaw = 0f;
        android.graphics.Bitmap bm = w.c.bitmap();
        float aspect = (bm == null || bm.getWidth() <= 0) ? 0.62f : (float) bm.getHeight() / bm.getWidth();      // no picture yet (a browser still loading): a usual window shape
        float sc = w.wantScale > 0 ? w.wantScale : openScale(w), d = w.placeDist > 0f ? w.placeDist : PANEL_D;
        float pw = w.widthM * sc * winZoom * w.c.visFrac(), ph = pw * aspect / Math.max(0.2f, w.c.visFrac());
        float elN = w.offPitch;
        float hwN = (float) Math.toDegrees(Math.atan(pw / 2f / nearD(d, ph / 4f, tiltSinOfEl(elN))));      // half the lean allowance: windows touch in the middle, hardly any gap
        float hhN = (float) Math.toDegrees(Math.atan(ph / 2f / d));
        if (w.lowDock) { placeDbg = "place: keyboard at the bottom (nothing slides away)"; return; }
        final float gap = 0.0f;                                   // flush: the edges touch
        java.util.ArrayList<Win> right = new java.util.ArrayList<>(), left = new java.util.ArrayList<>();
        float[] hwO = new float[wins.size()], yf = new float[wins.size()];
        java.util.HashMap<Win, Integer> idx = new java.util.HashMap<>();
        int n = 0;
        for (Win o : wins) {
            if (o == w || !shown(o) || o.rot == null || o.placeReq || o.ghost || !o.c.occupies() || o.showInCinema && cinema) continue;
            android.graphics.Bitmap ob = o.c.bitmap();
            float oasp = (ob == null || ob.getWidth() <= 0) ? 0.62f : (float) ob.getHeight() / ob.getWidth();
            float opw = o.widthM * o.scale * winZoom * o.c.visFrac(), oph = opw * oasp / Math.max(0.2f, o.c.visFrac());
            float od = Math.max(0.3f, o.dist);
            float ohh = (float) Math.toDegrees(Math.atan(oph / 2f / od));
            if (Math.abs(o.pitchA - elN) >= ohh + hhN) continue;                      // above or below: no need to give way
            float cosE = Math.max(0.3f, (float) Math.cos(Math.toRadians(o.pitchA)));
            float ohw = (float) Math.toDegrees(Math.atan(opw / 2f / nearD(od * cosE, oph / 4f, o.rot[10])));
            if (ohw > 50f) continue;                                                   // the cinema screen
            float y = o.yawA + o.pendYaw - yc;                                         // seen from the new window's own middle
            while (y > 180f) y -= 360f; while (y < -180f) y += 360f;
            idx.put(o, n); hwO[n] = ohw; yf[n] = y; n++;
            if (Math.abs(y) < 1.5f) { if (pushRightNext) right.add(o); else left.add(o); pushRightNext = !pushRightNext; }
            else if (y > 0f) right.add(o); else left.add(o);
        }
        if (n == 0) { placeDbg = "place: in the middle (nothing to move)"; return; }
        final float[] yfF = yf;
        right.sort((a, b) -> Float.compare(yfF[idx.get(a)], yfF[idx.get(b)]));
        left.sort((a, b) -> Float.compare(yfF[idx.get(b)], yfF[idx.get(a)]));
        float cur = hwN + gap; int moved = 0;
        for (Win o : right) {
            int i = idx.get(o); float pos = yf[i];
            if (pos - hwO[i] < cur) { pos = cur + hwO[i]; o.pendYaw = pos - (yf[i] - o.pendYaw); moved++; }
            cur = pos + hwO[i] + gap;
        }
        cur = -hwN - gap;
        for (Win o : left) {
            int i = idx.get(o); float pos = yf[i];
            if (pos + hwO[i] > cur) { pos = cur - hwO[i]; o.pendYaw = pos - (yf[i] - o.pendYaw); moved++; }
            cur = pos - hwO[i] - gap;
        }
        placeDbg = "place: in the middle, " + moved + " window(s) slide aside (" + right.size() + " right, " + left.size() + " left)";
    }

    private static final long SETTLE_MAX_MS = 1500L, SETTLE_MIN_MS = 300L, SETTLE_CALM_MS = 400L;   // longest follow, shortest follow, how long the head must be still (v3.231: was 3.5 s: a window ran away from a finger that was reaching for it)
    private static final float SETTLE_CALM_DEG = 8f;                 // (deg per second) slower than this counts as still (was 14)
    private volatile long actMs = 0L;                                // last time a hand was pointing / poking / pinching: a window that is being used stops following the head at once
    private static final float ANIM_MS = 520f;                     // how long a window takes to slide in

    private void updateWin(Win w, float[] rn, float t) {
        float ux = sux, uy = suy, uz = suz;
        if (w.placeReq || w.rot == null) {
            placeCentre(w);
            if (w.newOpen) { w.newOpen = false; w.animOn = true; w.animT0 = System.nanoTime(); }     // a window that is opened (not just re-centred) slides in
            else w.animOn = false;
            android.opengl.Matrix.transposeM(tA, 0, rn, 0);
            w.rot = tA.clone();
            if (w.aimV != null) aimDir(w, w.aimV);
            else if (w.offYaw != 0f || w.offPitch != 0f) aimWin(w, w.offYaw, w.offPitch);
            w.scale = w.wantScale > 0 ? w.wantScale : openScale(w);
            w.dist = w.placeDist > 0f ? w.placeDist : PANEL_D;
            w.wx = ux; w.wy = uy; w.wz = uz;
            uprightAboutCentre(w);                                     // a wall standing straight up in the room, wherever the head was pitched when it was put up
            w.placeReq = false;
            { long nowS = System.nanoTime() / 1000000L; w.settleUntil = nowS + SETTLE_MAX_MS; w.sStart = nowS; w.sCalm = 0L; w.sLast = nowS; w.sFwd[0] = -rn[2]; w.sFwd[1] = -rn[6]; w.sFwd[2] = -rn[10]; }
        } else if (w.settleUntil != 0L) {
            // for a short while after it came up it is put in front of the eyes again every picture, so it is in the middle of the screen when the head has settled
            // (the phone's turn is still being corrected for a moment after a start / re-centre, and a head moves a little after the press)
            long nowS = System.nanoTime() / 1000000L;
            float fx = -rn[2], fy = -rn[6], fz = -rn[10];                // where the phone looks now (room), and how fast that turns
            float dotF = Math.max(-1f, Math.min(1f, fx * w.sFwd[0] + fy * w.sFwd[1] + fz * w.sFwd[2]));
            float dtS = Math.max(1f, nowS - w.sLast) / 1000f;
            float degPerS = (float) Math.toDegrees(Math.acos(dotF)) / dtS;
            w.sFwd[0] = fx; w.sFwd[1] = fy; w.sFwd[2] = fz; w.sLast = nowS;
            if (degPerS < SETTLE_CALM_DEG) w.sCalm += (long) (dtS * 1000f); else w.sCalm = 0L;
            boolean settled = w.sCalm >= SETTLE_CALM_MS && nowS - w.sStart >= SETTLE_MIN_MS;     // the head has been still for a moment: this is its place now
            boolean used = System.currentTimeMillis() - actMs < 300L;
            if (settled || used || nowS >= w.settleUntil || dragWin == w || w.pendYaw != 0f || w.placeReq) w.settleUntil = 0L;
            else {
                android.opengl.Matrix.transposeM(tA, 0, rn, 0);
                w.rot = tA.clone();
                if (w.aimV != null) aimDir(w, w.aimV);
                else if (w.offYaw != 0f || w.offPitch != 0f) aimWin(w, w.offYaw, w.offPitch);
                w.wx = ux; w.wy = uy; w.wz = uz;
                uprightAboutCentre(w);
            }
        }
        if (w.pendYaw != 0f && dragWin != w) {                        // sliding sideways to make room for a window that was just opened
            float st = Math.abs(w.pendYaw) < 0.1f ? w.pendYaw : w.pendYaw * 0.12f;
            turnWin(w, rn, -st, 0f);
            uprightAboutCentre(w);
            w.pendYaw -= st;
            if (Math.abs(w.pendYaw) < 1e-3f) w.pendYaw = 0f;
        } else if (dragWin == w) w.pendYaw = 0f;
        // where the window centre is now, seen from the phone: angle to the right and angle upwards
        android.opengl.Matrix.translateM(mM, 0, w.rot, 0, 0f, 0f, -w.dist);
        shiftBy(w, mM, ux, uy, uz);
        android.opengl.Matrix.multiplyMM(w.mv, 0, rn, 0, mM, 0);
        w.yawA = (float) Math.toDegrees(Math.atan2(w.mv[12], -w.mv[14]));
        w.pitchA = (float) Math.toDegrees(Math.atan2(w.mv[13], -w.mv[14]));
        if (dragWin == w && !resizing) {
            float th = (w.yawA - (rayYaw + w.dragYawOff)) * 0.95f;
            float ph = ((rayPitch + w.dragPitchOff) - w.pitchA) * 0.95f;
            th = Math.max(-20f, Math.min(20f, th));            // (a window in the hand does not lag behind it)
            ph = Math.max(-20f, Math.min(20f, ph));
            if (th != 0f || ph != 0f) turnWin(w, rn, th, ph);
            uprightAboutCentre(w);                             // and it stays standing straight while it is carried up or down
        }
        // (a window that is carried is kept standing straight in the room by uprightAboutCentre above: no turn to the phone's own horizontal, which would roll it when the head is tilted)
        float bx = 0f, by = 0f, bz = 0f;
        if (floaty && dragWin != w) {
            bx = 0.006f * (float) Math.sin(t * 0.6f + 1f + w.phase);
            by = 0.008f * (float) Math.sin(t * 0.9f + w.phase);
            bz = 0.010f * (float) Math.sin(t * 0.4f + 2f + w.phase);
        }
        // coming in: it starts behind its neighbour (a bit further away, a bit small, see-through, turned towards the middle) and slides out to its place
        float sx = 0f, sy = 0f, sz = 0f, tilt = 0f;
        w.animA = 1f; w.animS = 1f;
        if (w.animOn) {
            float x = (System.nanoTime() - w.animT0) / 1e6f / ANIM_MS;
            if (x >= 1f) w.animOn = false;
            else {
                float rest = 1f - x, e = 1f - rest * rest * rest, left = 1f - e;                 // ease out: quick at first, settles softly
                sx = w.dist * 2f * (float) Math.sin(Math.toRadians(w.slideDeg) / 2.0) * left;               // sideways, along the window's own right
                sy = w.dist * 2f * (float) Math.sin(Math.toRadians(w.slideDegP) / 2.0) * left;              // and upwards / downwards
                sz = -0.16f * left;                                                              // further away at first, comes forward
                tilt = Math.signum(w.slideDeg) * 14f * left;
                w.animA = Math.min(1f, x * 2.6f);
                w.animS = 0.9f + 0.1f * e;
            }
        }
        if (w.ghost) w.animA *= 0.38f;                                  // waiting for the confirming click: see-through
        else if (w.confT0 != 0) {
            float cx = (System.nanoTime() - w.confT0) / 1e6f / 420f;
            if (cx >= 1f) w.confT0 = 0; else { float cr = 1f - cx; w.animA *= 0.38f + 0.62f * (1f - cr * cr * cr); }
        }
        // a window is a thing in the room: its top edge is made level with the floor here every picture (whatever tilt its stored turn may still carry)
        float[] rl = lvl; System.arraycopy(w.rot, 0, rl, 0, 16); levelRoll(rl);
        android.opengl.Matrix.translateM(mM, 0, rl, 0, bx + sx, by + sy, -w.dist + bz + sz);
        if (tilt != 0f) android.opengl.Matrix.rotateM(mM, 0, tilt, 0f, 1f, 0f);
        shiftBy(w, mM, ux, uy, uz);
        android.opengl.Matrix.multiplyMM(w.mv, 0, rn, 0, mM, 0);
        if (flatWins) {                                                // optional: the place stays, the turn goes: square to the view axis, top edge level with the screen
            float fx = w.mv[12], fy = w.mv[13], fz = w.mv[14];
            java.util.Arrays.fill(w.mv, 0f);
            w.mv[0] = 1f; w.mv[5] = 1f; w.mv[10] = 1f; w.mv[15] = 1f;
            w.mv[12] = fx; w.mv[13] = fy; w.mv[14] = fz;
        }
        android.opengl.Matrix.multiplyMM(w.mvp, 0, mP, 0, w.mv, 0);
        android.opengl.Matrix.invertM(w.inv, 0, w.mv, 0);
    }

    private void computePanel() {
        { NvUi u0 = ui; boolean uo = u0 != null && u0.open;
          if (uo && !prevUiOpen && menuWin != null && menuWin.visible && !menuWin.placeReq && !menuWin.hasSaved) { menuWin.placeReq = true; menuWin.newOpen = true; menuWin.offYaw = 0f; }
          prevUiOpen = uo; }
        float[] rn = rotView;                                        // windows are fixed in the room: they do not follow the phone's tilt
        if (recenter) {
            recenter = false;
            if (resetLayoutReq) {                                    // the OK sign: forget where the windows were left, back to the standard places and sizes
                resetLayoutReq = false;
                for (Win w : wins) { w.hasSaved = false; w.wantScale = 0f; w.placeDist = 0f; w.offYaw = w.defYaw; w.offPitch = w.defPitch; }
                if (menuWin != null) { menuWin.offYaw = 0f; menuWin.offPitch = 0f; }
                if (ui != null) ui.toast("จัดหน้าต่างและขนาดใหม่แล้ว");
            }
            // every window that is up goes back in front of you (keeping the place the user gave it, relative to where you look now)
            for (Win w : wins) if (w.visible) {
                w.placeReq = true;
                if (w.hasSaved) { w.offYaw = w.svYaw; w.offPitch = w.svPitch; w.wantScale = w.svScale; w.placeDist = w.svDist; } else w.placeDist = 0f;
            }
        }
        computeProj();
        float t = (System.nanoTime() / 1e9f) % 600f;
        smoothUser();
        for (Win w : wins) if (shown(w)) updateWin(w, rn, t);
    }

    // where the pointing finger meets the window, in that window's picture pixels
    private boolean hitWin(Win w, float nx, float ny, float[] out) {
        android.graphics.Bitmap bm = w.c.bitmap();
        if (bm == null) return false;
        float dx = nx * tanHc, dy = ny * tanVc, dz = -1f;
        float[] mInv = w.inv;
        float ox = mInv[12], oy = mInv[13], oz = mInv[14];
        float Dz = mInv[2] * dx + mInv[6] * dy + mInv[10] * dz;
        float Dx = mInv[0] * dx + mInv[4] * dy + mInv[8] * dz;
        float Dy = mInv[1] * dx + mInv[5] * dy + mInv[9] * dz;
        if (Math.abs(Dz) < 1e-5f) return false;
        float t = -oz / Dz;
        if (t <= 0) return false;
        float lx = ox + t * Dx, ly = oy + t * Dy;
        float pw = w.widthM * w.scale * winZoom;
        float ph = pw * bm.getHeight() / bm.getWidth();
        float u = lx / pw + 0.5f, v = 0.5f - ly / ph;
        if (u < -0.05f || u > 1.05f || v < -0.05f || v > 1.05f) return false;
        out[0] = u * bm.getWidth();
        out[1] = v * bm.getHeight();
        return true;
    }

    private void endDrag() {
        if (dragWin != null) {
            Win dw = dragWin;
            if (dw.rot != null && !Float.isNaN(dw.yawA) && !Float.isNaN(dw.pitchA)) {
                dw.svYaw = dw.yawA; dw.svPitch = dw.pitchA; dw.svScale = dw.scale; dw.svDist = dw.dist;      // (no longer remembered for next time: a window that is opened always slides in next to the others)
            }
            if (dw.rot != null) { rebase(dw, sux, suy, suz); uprightAboutCentre(dw); }      // let go: it turns to look at where the eyes are now (same place in the room), and stays exactly like that
            dw.c.setDragging(false);
        }
        dragWin = null; dragEdgeKind = 0; dragMoveOnly = false;
        resizing = false;
    }

    private float[] lastRes, vel = new float[1];
    private long handT = 0;
    private float[] disp = new float[]{0};
    private float curX = 0, curY = 0;
    private boolean curOk = false;

    private volatile int imgW = 0, imgH = 0;
    private volatile boolean rot180 = false;
    private int sceneW = 0, sceneH = 0;
    private int[] fbo = new int[1], sceneTex = new int[1], camTex = new int[1];
    private SurfaceTexture st;
    private final Object lock = new Object();
    private boolean newFrame = false;
    private final float[] stm = new float[16];
    private int vw = 1, vh = 1;
    private int progCam, progCol, progFin, progRing, progCity;
    private int lutTex = 0; private long lutUp = 0;
    private float segTr = 3f; private int segLutTex = 0, segLutUse = 0; private NvCam.SegOut segLutFor = null; private int progSeg = 0; private final int[] segTex = new int[2]; private final NvCam.SegOut[] segUp = new NvCam.SegOut[2]; private boolean segDraw = false;
    private final NvWarp sgWarp = new NvWarp(); private final float[] sgNow = new float[42], sgPos = new float[NvWarp.NV * 2], sgMesh = new float[NvWarp.G * NvWarp.G * 6 * 4];
    private final java.nio.FloatBuffer sgBuf = java.nio.ByteBuffer.allocateDirect(NvWarp.G * NvWarp.G * 6 * 4 * 4).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer();
    private int[] maskFbo = new int[1], maskTex = new int[1], refFbo = new int[1], refTex = new int[1];   // maskTex: the hand shape from the model; refTex: the same, checked against the skin colour of the camera picture
    private int maskW = 0, maskH = 0;
    private FloatBuffer triBuf;
    private FloatBuffer quad, lineBuf, ptBuf;
    private long fc = 0, ft0 = 0;

    public VRRenderer(Host h, NvCam c) { host = h; cam = c; }

    public void setImage(int w, int h, boolean r180) { rot180 = r180; imgH = h; imgW = w; }

    @Override public void onFrameAvailable(SurfaceTexture s) { synchronized (lock) { newFrame = true; } }

    private static int sh(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        return s;
    }
    private static int prog(String vs, String fs) {
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, sh(GLES20.GL_VERTEX_SHADER, vs));
        GLES20.glAttachShader(p, sh(GLES20.GL_FRAGMENT_SHADER, fs));
        GLES20.glLinkProgram(p);
        return p;
    }
    private static FloatBuffer fb(int n) {
        return ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    // uniform places are looked up once per program (asking the driver by name every frame is wasted work)
    private final java.util.HashMap<Integer, java.util.HashMap<String, Integer>> ulc = new java.util.HashMap<>();
    private int ul(int prog, String n) {
        java.util.HashMap<String, Integer> m = ulc.get(prog);
        if (m == null) { m = new java.util.HashMap<>(); ulc.put(prog, m); }
        Integer v = m.get(n);
        if (v == null) { v = GLES20.glGetUniformLocation(prog, n); m.put(n, v); }
        return v;
    }

    @Override public void onSurfaceCreated(GL10 gl, EGLConfig cfg) {
        ulc.clear();
        java.util.Arrays.fill(alc, 0);
        depthRb[0] = 0;
        { NvGameWorld w3 = world3; if (w3 != null) w3.glLost(); }
        h3.lost();
        GLES20.glDisable(GLES20.GL_DITHER);                // no dithering: a little less work for every pixel
        panoTex = 0; panoOn = false;
        for (Win w : wins) if (w.c instanceof NvVideo) ((NvVideo) w.c).glLost();
        progDepth = prog(
            "attribute vec2 p; uniform float zs; varying vec2 pp; void main(){ gl_Position=vec4(p*zs,0.,1.); pp=p; }",
            "precision mediump float; uniform sampler2D dt; uniform float rf; uniform float op; uniform vec2 px; uniform float wp; uniform mat3 dm; uniform vec2 tn; varying vec2 pp;" +
            "vec3 turbo(float x){ x=clamp(x,0.,1.); vec3 c=vec3(0.13572138,0.09140261,0.10667330)+x*(vec3(4.61539260,2.19418839,12.64194608)+x*(vec3(-42.66032258,4.84296658,-60.58204836)+x*(vec3(132.13108234,-14.18503333,110.36276771)+x*(vec3(-152.94239396,4.27729857,-89.90310912)+x*vec3(59.28637943,2.82956604,27.34824973))))); return clamp(c,0.,1.); }" +
            "void main(){ vec2 q=pp;" +
            " if(wp>0.5){ vec3 d=dm*vec3(pp.x*tn.x,pp.y*tn.y,-1.); if(d.z>-0.02){ gl_FragColor=vec4(0.); return; } q=vec2(d.x/(-d.z)/tn.x, d.y/(-d.z)/tn.y); }" +     // the map was made from a picture taken a moment ago: it is turned by the head's turn since then, so it stays on the room
            " if(abs(q.x)>1. || abs(q.y)>1.){ gl_FragColor=vec4(0.); return; }" +
            " vec2 uv=vec2(q.x*0.5+0.5, 0.5-q.y*0.5); if(rf>0.5) uv=1.-uv;" +
            " float v=texture2D(dt,uv).r;" +
            " float gx=texture2D(dt,uv+vec2(px.x,0.)).r-texture2D(dt,uv-vec2(px.x,0.)).r, gy=texture2D(dt,uv+vec2(0.,px.y)).r-texture2D(dt,uv-vec2(0.,px.y)).r;" +
            " vec3 n=normalize(vec3(-gx*6., -gy*6., 1.)); float sh=0.55+0.6*dot(n, normalize(vec3(-0.4,0.5,0.8)));" +
            " float iso=1.-smoothstep(0.0,0.10,abs(fract(v*12.)-0.5)*2.);" +                        // thin lines at equal distances: the bumps and dents show as bends in them
            " vec3 c=turbo(v)*sh; c=mix(c, c*0.45, iso*0.6);" +
            " gl_FragColor=vec4(c*op, op); }");
        progCam = prog(
            "attribute vec2 p; uniform float zs; varying vec2 pp; void main(){ gl_Position=vec4(p*zs,0.,1.); pp=p; }",
            "#extension GL_OES_EGL_image_external : require\n#ifdef GL_FRAGMENT_PRECISION_HIGH\nprecision highp float;\n#else\nprecision mediump float;\n#endif\n" +
            "uniform samplerExternalOES tex; uniform vec2 px; uniform float amt; uniform float lift; uniform float rf; uniform float wp; uniform mat3 dm; uniform vec2 tn; uniform sampler2D mk; uniform float ha; uniform float dpt; uniform vec2 mpx; uniform float mz; uniform float mkOn; uniform vec4 sm; uniform float smOn; uniform float sy; uniform vec4 sb; uniform float sbOn; uniform sampler2D lut; uniform float lutOn; uniform float geo; uniform float so; uniform float tr; uniform sampler2D cl; varying vec2 pp;" +
            "float clog(vec3 c){ vec3 u=clamp(c*16.-0.5,0.,15.); float b0=floor(u.b), fb=u.b-b0, b1=min(b0+1.,15.);" +
            " vec2 x0=vec2(mod(b0,4.)*16.+u.r+0.5, floor(b0/4.)*16.+u.g+0.5)*(1./64.), x1=vec2(mod(b1,4.)*16.+u.r+0.5, floor(b1/4.)*16.+u.g+0.5)*(1./64.);" +
            " return (mix(texture2D(cl,x0).r,texture2D(cl,x1).r,fb)-0.5)*10.; }" +
            "float skinAt(vec3 c){ float cb=-0.169*c.r-0.331*c.g+0.5*c.b+0.5, cr=0.5*c.r-0.419*c.g-0.081*c.b+0.5, yy=0.299*c.r+0.587*c.g+0.114*c.b;" +
            " vec2 d=smOn>0.5 ? vec2(cb-sm.x,cr-sm.y)/(sm.zw*2.4) : vec2(cb-0.41,cr-0.60)/vec2(0.11,0.09);" +        // learnt skin colour of this person (Gaussian in Cb/Cr, brightness left out so shade does not matter), or a general one until it is learnt
            " float lum=smOn>0.5 ? 1.-smoothstep(0.30,0.48,abs(yy-sy)) : 1.;" +                                      // wood / furniture of a similar colour is usually darker or lighter than the palm
            " float bgk=1.;" +
            " if(smOn>0.5 && sbOn>0.5){ vec2 ds=vec2(cb-sm.x,cr-sm.y)/sm.zw, db=vec2(cb-sb.x,cr-sb.y)/sb.zw; float gs=exp(-0.5*dot(ds,ds)), gb=exp(-0.5*dot(db,db)); bgk=smoothstep(0.30,0.70,gs/(gs+gb+0.001)); }" +   // closer to the hand's colour than to the background's colour (floor, table)
            " if(lutOn>0.5){ float pr=texture2D(lut,clamp(vec2(cb,cr),0.,1.)).r; return smoothstep(0.35,0.70,pr)*smoothstep(0.02,0.10,yy); }" +                    // the colour table learnt from the real pixels of this hand and of the room round it
            " return (1.-smoothstep(0.7,1.15,length(d)))*lum*bgk*smoothstep(0.02,0.10,yy); }" +
            "void main(){ vec2 q=pp; if(wp>0.5){ vec3 d=dm*vec3(pp.x*tn.x,pp.y*tn.y,-1.); if(d.z>-0.02){ gl_FragColor=vec4(0.,0.,0.,1.-mkOn); return; } q=vec2(d.x/(-d.z)/tn.x, d.y/(-d.z)/tn.y); }" +
            " if(abs(q.x)>1.||abs(q.y)>1.){ gl_FragColor=vec4(0.,0.,0.,1.-mkOn); return; }" +
            " vec2 t=q*0.5+0.5; t=mix(t,1.-t,rf); vec2 uv=vec2(t.x,1.-t.y); vec4 c=texture2D(tex,uv); vec4 c0=c;" +
            " if(amt>0.&&mkOn<1.5){ vec4 b=(texture2D(tex,uv+vec2(px.x,0.))+texture2D(tex,uv-vec2(px.x,0.))+texture2D(tex,uv+vec2(0.,px.y))+texture2D(tex,uv-vec2(0.,px.y)))*0.25; c=clamp(c+(c-b)*amt,0.,1.); }" +
            " if(lift>0.){ c.rgb=min(pow(c.rgb,vec3(1./(1.+lift*0.8)))*(1.+lift*0.5),vec3(1.)); }" +
            // masked pass ("see the real hand through the windows"): the camera picture is drawn again, only where the hand is
            " if(mkOn>0.5){ vec2 mu=pp*mz*0.5+0.5;" +
            "  if(mkOn>1.5){" +                                               // refine: the model's hand shape (R = band, G = sure core) checked against the skin colour of THIS camera picture
            "   float gt=1.; if(so>0.5){ gt=texture2D(mk,mu).a; if(gt<0.04){ gl_FragColor=vec4(0.); return; } }" +                // outside the wide area round the current skeleton nothing can be hand (and nothing more is worked out there)
            "   float m=texture2D(mk,mu).r*0.25+(texture2D(mk,mu+vec2(mpx.x,0.)).r+texture2D(mk,mu-vec2(mpx.x,0.)).r+texture2D(mk,mu+vec2(0.,mpx.y)).r+texture2D(mk,mu-vec2(0.,mpx.y)).r)*0.125" +
            "    +(texture2D(mk,mu+mpx).r+texture2D(mk,mu-mpx).r+texture2D(mk,mu+vec2(mpx.x,-mpx.y)).r+texture2D(mk,mu+vec2(-mpx.x,mpx.y)).r)*0.0625;" +
            "   float gc=texture2D(mk,mu).g*0.4+(texture2D(mk,mu+vec2(mpx.x,0.)).g+texture2D(mk,mu-vec2(mpx.x,0.)).g+texture2D(mk,mu+vec2(0.,mpx.y)).g+texture2D(mk,mu-vec2(0.,mpx.y)).g)*0.15;" +
            "   float core=smoothstep(0.35,0.65,gc);" +
            "   if(so>0.5){ float g=texture2D(mk,mu).b*0.4+(texture2D(mk,mu+vec2(mpx.x,0.)).b+texture2D(mk,mu-vec2(mpx.x,0.)).b+texture2D(mk,mu+vec2(0.,mpx.y)).b+texture2D(mk,mu-vec2(0.,mpx.y)).b)*0.15; float segA=smoothstep(0.40,0.60,g); float a2=max(segA,core);" +
            "    if(so>1.5){ if(m<0.03&&g<0.05&&core<0.05){ gl_FragColor=vec4(0.); return; } vec2 o1=vec2(px.x*tr,0.), o2=vec2(0.,px.y*tr), o3=o1+o2, o4=o1-o2;" +                                        // the colours of THIS camera picture (not of the picture the cut was made from) decide inside the widened cut
            "     float lg=(clog(c0.rgb)*4.+(clog(texture2D(tex,uv+o1).rgb)+clog(texture2D(tex,uv-o1).rgb)+clog(texture2D(tex,uv+o2).rgb)+clog(texture2D(tex,uv-o2).rgb))*2.+clog(texture2D(tex,uv+o3).rgb)+clog(texture2D(tex,uv-o3).rgb)+clog(texture2D(tex,uv+o4).rgb)+clog(texture2D(tex,uv-o4).rgb))/16.;" +
            "     float cp=1./(1.+exp(-lg)); float dilA=smoothstep(0.30,0.55,m);" +                                  // m = the widened cut (R)
            "     a2=max(max(smoothstep(0.62,0.85,cp)*dilA, segA*smoothstep(0.15,0.45,cp)), core*smoothstep(0.05,0.20,cp)); a2=max(a2,smoothstep(0.78,0.90,g)*dpt); }" +
            "    a2*=smoothstep(0.10,0.45,gt); gl_FragColor=vec4(a2,a2,a2,a2)*ha; return; }" +   // the hand cut out of the real pixels (NvSeg), carried to where the hand is now
            "   float a=smoothstep(0.30,0.60,m); if(a<0.01&&core<0.01){ gl_FragColor=vec4(0.); return; }" +
            "   if(geo>0.5){ a=max(a,core); gl_FragColor=vec4(a,a,a,a)*ha; return; }" +                            // outline modes: the shape alone (steady, no flowing from the colour test)
            "   float sk=skinAt(c0.rgb);" +
            "   vec2 o1=vec2(px.x*2.,0.), o2=vec2(0.,px.y*2.), o3=vec2(px.x*2.,px.y*2.), o4=vec2(px.x*2.,-px.y*2.);" +
            "   float sa=(sk*2.+skinAt(texture2D(tex,uv+o1).rgb)+skinAt(texture2D(tex,uv-o1).rgb)+skinAt(texture2D(tex,uv+o2).rgb)+skinAt(texture2D(tex,uv-o2).rgb)" +
            "    +skinAt(texture2D(tex,uv+o3).rgb)+skinAt(texture2D(tex,uv-o3).rgb)+skinAt(texture2D(tex,uv+o4).rgb)+skinAt(texture2D(tex,uv-o4).rgb))*0.1;" +        // averaged over 9 taps: no speckles, smooth edge
            "   sk=sa;" +
            "   a=max(a*smoothstep(0.30,0.62,sk),core); gl_FragColor=vec4(a,a,a,a)*ha; return; }" +
            "  float m=texture2D(mk,mu).r*0.25+(texture2D(mk,mu+vec2(mpx.x,0.)).r+texture2D(mk,mu-vec2(mpx.x,0.)).r+texture2D(mk,mu+vec2(0.,mpx.y)).r+texture2D(mk,mu-vec2(0.,mpx.y)).r)*0.125" +
            "   +(texture2D(mk,mu+mpx).r+texture2D(mk,mu-mpx).r+texture2D(mk,mu+vec2(mpx.x,-mpx.y)).r+texture2D(mk,mu+vec2(-mpx.x,mpx.y)).r)*0.0625;" +
            "  float a=smoothstep(0.35,0.65,m); gl_FragColor=vec4(c.rgb*a,a); } else gl_FragColor=c; }");
        progCol = prog(
            "attribute vec2 p; uniform float ps; void main(){ gl_Position=vec4(p,0.,1.); gl_PointSize=ps; }",
            "precision mediump float; uniform vec4 col; uniform float rnd; void main(){ if (rnd>0.5 && length(gl_PointCoord-0.5)>0.5) discard; gl_FragColor=col; }");
        progSeg = prog(
            "attribute vec2 p; attribute vec2 t; varying vec2 uv; void main(){ gl_Position=vec4(p,0.,1.); uv=t; }",
            "precision mediump float; uniform sampler2D tex; uniform float w; varying vec2 uv; void main(){ vec4 t=texture2D(tex,uv); gl_FragColor=vec4(t.a,0.,t.r,w); }");
        segTex[0] = 0; segTex[1] = 0; segUp[0] = null; segUp[1] = null; segLutTex = 0; segLutFor = null;
        progFin = prog(
            "attribute vec2 p; varying vec2 c; void main(){ gl_Position=vec4(p,0.,1.); c=p; }",
            "precision mediump float; uniform sampler2D tex; uniform vec2 sc; uniform float k; uniform float sh; uniform float ca; varying vec2 c;" +
            "void main(){ vec2 q=c; q.x+=sh; float r2=dot(q,q); q*=1.+k*r2; vec2 uv=0.5+0.5*q*sc;" +
            " if(uv.x<0.||uv.x>1.||uv.y<0.||uv.y>1.){ gl_FragColor=vec4(0.,0.,0.,1.); return; }" +
            " if(abs(ca)<0.0005){ gl_FragColor=vec4(texture2D(tex,uv).rgb,1.); return; }" +
            " vec2 ur=0.5+0.5*q*(1.+ca*r2)*sc, ub=0.5+0.5*q*(1.-ca*r2)*sc;" +
            " gl_FragColor=vec4(texture2D(tex,clamp(ur,0.,1.)).r, texture2D(tex,uv).g, texture2D(tex,clamp(ub,0.,1.)).b, 1.); }");
        progUi = prog(
            "attribute vec2 p; varying vec2 uv; void main(){ gl_Position=vec4(p,0.,1.); uv=vec2(p.x*0.5+0.5, 0.5-p.y*0.5); }",
            "precision mediump float; uniform sampler2D tex; varying vec2 uv; void main(){ gl_FragColor=texture2D(tex,uv); }");
        uiTex = 0;
        for (Win w : wins) { w.tex = 0; w.texW = 0; w.texH = 0; w.btex = 0; w.barDrawnHov = -2; w.barDrawnTitle = ""; }      // a new graphics context: every window picture AND every title bar picture must be uploaded again in full (v3.232: the bar's was forgotten -> a black bar under the windows after screen lock / app switch)
        progRing = prog(
            "attribute vec2 p; varying vec2 uv; void main(){ gl_Position=vec4(p,0.,1.); uv=p*0.5+0.5; }",
            "precision mediump float; uniform sampler2D tex; uniform vec2 px; uniform float rad; uniform vec4 h0; uniform vec4 h1; uniform vec3 hs; uniform float gl; uniform float ha; uniform vec2 pm; varying vec2 uv;" +
            "float s(float x, float y){ return texture2D(tex,uv+vec2(x,y)*px*rad).r; }" +
            // how much of this spot belongs to the hand and not to the forearm: full over the palm and fingers, melting away from the wrist down the arm
            "float hf(vec4 h, vec2 q){ vec2 d=q-h.xy; float t=dot(d,h.zw); float L=hs.x; return smoothstep(-0.30*L,0.40*L,t)*(1.0-smoothstep(2.2*L,3.4*L,length(d))); }" +
            // the same for the neon line: the forearm is kept (the line runs on down the arm, and melts away only about one palm below the wrist)
            "float hf2(vec4 h, vec2 q){ vec2 d=q-h.xy; float t=dot(d,h.zw); float L=hs.x; return smoothstep(-1.15*L,-0.75*L,t)*(1.0-smoothstep(2.2*L,3.4*L,length(d))); }" +
            "float tq(vec2 o){ return texture2D(tex,uv+o*px).r; }" +
            "void main(){" +
            " if (gl > 4.5) {" +                                              // v3.271: the FLAT see-through hand: 5 texture reads, one fill, one line, a thin dark line just outside so it still shows on a bright wall, no lighting, no tubes. back of the hand = grey-blue fill + line + a cap at the wrist; palm = almost clear + a brighter line
            "  float mf = tq(vec2(0.))*0.36 + (tq(vec2(2.,0.))+tq(vec2(-2.,0.))+tq(vec2(0.,2.))+tq(vec2(0.,-2.)))*0.16;" +
            "  vec2 qf = vec2(uv.x*hs.y, uv.y);" +
            "  vec2 e0 = qf - h0.xy; float u0 = dot(e0, h0.zw), v0 = dot(e0, vec2(-h0.w, h0.z)); float c0 = clamp(v0/(0.45*hs.x), -1.0, 1.0); u0 += 0.03*hs.x*(1.0 - c0*c0);" +
            "  float fa0 = 1.0 - smoothstep(2.2*hs.x, 3.4*hs.x, length(e0));" +
            "  float Pf = 1.0;" +
            "  float ff = mix(smoothstep(-0.14*hs.x, -0.11*hs.x, u0), smoothstep(-0.40*hs.x, 0.04*hs.x, u0), 1.0)*fa0;" +
            "  float cf = (1.0 - smoothstep(0.0, 0.025*hs.x, abs(u0 + 0.115*hs.x)))*(1.0 - 1.0);" +
            "  if (hs.z > 1.5) {" +
            "   vec2 e1 = qf - h1.xy; float u1 = dot(e1, h1.zw), v1 = dot(e1, vec2(-h1.w, h1.z)); float c1 = clamp(v1/(0.45*hs.x), -1.0, 1.0); u1 += 0.03*hs.x*(1.0 - c1*c1);" +
            "   float fa1 = 1.0 - smoothstep(2.2*hs.x, 3.4*hs.x, length(e1));" +
            "   ff = max(ff, mix(smoothstep(-0.14*hs.x, -0.11*hs.x, u1), smoothstep(-0.40*hs.x, 0.04*hs.x, u1), 1.0)*fa1);" +
            "   cf = max(cf, (1.0 - smoothstep(0.0, 0.025*hs.x, abs(u1 + 0.115*hs.x)))*(1.0 - 1.0));" +
            "   if (length(e1) < length(e0)) Pf = 1.0;" +
            "  }" +
            "  float insf = smoothstep(0.40, 0.62, mf);" +
            "  float lnf = 1.0 - smoothstep(0.03, 0.26, abs(mf-0.5));" +
            "  float aFf = insf*mix(0.20, 0.07, Pf);" +
            "  float aRf = max(lnf*mix(0.70, 0.90, Pf), cf*insf*0.45);" +
            "  float aSf = (1.0 - smoothstep(0.30, 0.50, mf))*0.30*smoothstep(0.04, 0.30, mf);" +
            "  aFf *= ff; aRf = min(aRf*ff, 1.0); aSf *= ff;" +
            "  float aTf = min(aFf + aRf + aSf, 1.0);" +
            "  vec3 cFf = vec3(0.60, 0.74, 0.90), cRf = mix(vec3(0.92, 0.97, 1.0), vec3(0.97, 1.0, 1.0), Pf);" +
            "  gl_FragColor = vec4(min(cFf*aFf + cRf*aRf, vec3(aTf)), aTf)*ha; return;" +
            " }" +
            " if (gl > 3.5) {" +                                              // v3.256: the Meta Quest look: a thin light-blue line on the edge of the hand with a pale core, a thin pink-red copy of it a hair to the upper left (like the colour fringe in the Quest photos), and a faint blue glow outside; no fill; it runs on down the arm and melts away. (This branch comes first so the other styles' extra texture reads are skipped.)
            "  float mq = s(0.,0.)*0.25 + (s(1.,0.)+s(-1.,0.)+s(0.,1.)+s(0.,-1.))*0.125 + (s(1.,1.)+s(-1.,1.)+s(1.,-1.)+s(-1.,-1.))*0.0625;" +
            "  vec2 fo = vec2(2.,-1.);" +
            "  float m2 = tq(fo)*0.4 + (tq(fo+vec2(3.,0.))+tq(fo-vec2(3.,0.))+tq(fo+vec2(0.,3.))+tq(fo-vec2(0.,3.)))*0.15;" +
            "  float mg = tq(vec2(0.))*0.2 + (tq(vec2(8.,0.))+tq(vec2(-8.,0.))+tq(vec2(0.,8.))+tq(vec2(0.,-8.)))*0.2;" +
            "  vec2 q4 = vec2(uv.x*hs.y, uv.y);" +
            "  float f4 = hf2(h0, q4); if (hs.z > 1.5) f4 = max(f4, hf2(h1, q4));" +
            "  float core = 1.0 - smoothstep(0.0, 0.17, abs(mq-0.5));" +
            "  float fr = (1.0 - smoothstep(0.0, 0.17, abs(m2-0.5)))*0.8;" +
            "  float ga = 0.18*smoothstep(0.02, 0.5, mg)*(1.0 - smoothstep(0.35, 0.5, mq));" +
            "  vec3 cb = vec3(0.43,0.72,1.0), cw = vec3(0.90,0.95,1.0), cr = vec3(1.0,0.47,0.53);" +
            "  vec4 c = vec4(cb*ga, ga);" +
            "  c = vec4(cr*fr + c.rgb*(1.0-fr), fr + c.a*(1.0-fr));" +
            "  vec3 lc = mix(cb, cw, core*core*0.7);" +
            "  c = vec4(lc*core + c.rgb*(1.0-core), core + c.a*(1.0-core));" +
            "  gl_FragColor = c*f4*ha; return;" +
            " }" +
            " float m = s(0.,0.)*0.25 + (s(1.,0.)+s(-1.,0.)+s(0.,1.)+s(0.,-1.))*0.125 + (s(1.,1.)+s(-1.,1.)+s(1.,-1.)+s(-1.,-1.))*0.0625;" +
            " float w = (s(3.,0.)+s(-3.,0.)+s(0.,3.)+s(0.,-3.))*0.25;" +
            " float line = 1.0 - smoothstep(0.07, 0.34, abs(m-0.5));" +
            " float glow = 0.45*smoothstep(0.0,0.6,w)*(1.0-smoothstep(0.30,0.50,m));" +
            " float e = max(line, glow);" +
            " float dk = 0.40*(1.0 - smoothstep(0.0, 0.16, abs(m-0.28)));" +
            " float fl = 0.0;" +
            " if (gl > 2.5) {" +                                              // v3.247: the neon hand: a thin white core, a cyan line round it and a soft cyan halo (the look of the example the user sent)
            "  float mwn = texture2D(tex,uv).r*0.2 + (texture2D(tex,uv+vec2(7.,0.)*px).r + texture2D(tex,uv+vec2(-7.,0.)*px).r + texture2D(tex,uv+vec2(0.,7.)*px).r + texture2D(tex,uv+vec2(0.,-7.)*px).r + texture2D(tex,uv+vec2(5.,5.)*px).r + texture2D(tex,uv+vec2(-5.,5.)*px).r + texture2D(tex,uv+vec2(5.,-5.)*px).r + texture2D(tex,uv+vec2(-5.,-5.)*px).r)*0.1;" +
            "  vec2 q3 = vec2(uv.x*hs.y, uv.y);" +
            "  float f3 = hf2(h0, q3); if (hs.z > 1.5) f3 = max(f3, hf2(h1, q3));" +
            "  float core = 1.0 - smoothstep(0.03, 0.16, abs(m-0.5));" +
            "  float l2 = 1.0 - smoothstep(0.08, 0.30, abs(m-0.5));" +
            "  float halo = 1.0 - smoothstep(0.05, 0.50, abs(mwn-0.5));" +
            "  float a3 = max(max(halo*0.65, l2*0.92), core)*f3;" +
            "  vec3 c3 = mix(vec3(0.30,0.92,0.95), vec3(1.0), core*0.9);" +
            "  gl_FragColor = vec4(c3*a3, a3)*ha; return;" +
            " }" +
            " if (gl > 1.5) {" +                                              // v3.258: the see-through ghost hand, like a rendered hand in a dark scene: a barely lighter body, a soft glow just inside the edge that fades inwards, a thin faint edge line, a flat cut with a bright thin cap at the wrist
            "  float mw = tq(vec2(0.))*0.16 + (tq(vec2(4.5,0.))+tq(vec2(-4.5,0.))+tq(vec2(0.,4.5))+tq(vec2(0.,-4.5)))*0.09 + (tq(vec2(9.,0.))+tq(vec2(-9.,0.))+tq(vec2(0.,9.))+tq(vec2(0.,-9.))+tq(vec2(6.4,6.4))+tq(vec2(-6.4,6.4))+tq(vec2(6.4,-6.4))+tq(vec2(-6.4,-6.4)))*0.06;" +
            "  vec2 q2 = vec2(uv.x*hs.y, uv.y);" +
            // v3.261: two looks, like the two reference pictures. pm = how much each hand shows its PALM to the camera (0 = the back of the hand: a filled grey body with a soft glowing rim and a round cap at the wrist; 1 = the palm: almost clear glass with thin bright outlines on the fingers and a wrist that fades away)
            "  vec2 dd0 = q2 - h0.xy; float t0 = dot(dd0, h0.zw), s0 = dot(dd0, vec2(-h0.w, h0.z)); float k0 = clamp(s0/(0.45*hs.x), -1.0, 1.0); t0 += 0.03*hs.x*(1.0 - k0*k0);" +
            "  float far0 = 1.0 - smoothstep(2.2*hs.x, 3.4*hs.x, length(dd0));" +
            "  float f2 = mix(smoothstep(-0.14*hs.x, -0.11*hs.x, t0), smoothstep(-0.40*hs.x, 0.04*hs.x, t0), pm.x)*far0;" +
            "  float cp = (1.0 - smoothstep(0.0, 0.025*hs.x, abs(t0 + 0.115*hs.x)))*(1.0 - pm.x);" +
            "  float Pn = pm.x;" +
            "  if (hs.z > 1.5) {" +
            "   vec2 dd1 = q2 - h1.xy; float t1 = dot(dd1, h1.zw), s1 = dot(dd1, vec2(-h1.w, h1.z)); float k1 = clamp(s1/(0.45*hs.x), -1.0, 1.0); t1 += 0.03*hs.x*(1.0 - k1*k1);" +
            "   float far1 = 1.0 - smoothstep(2.2*hs.x, 3.4*hs.x, length(dd1));" +
            "   f2 = max(f2, mix(smoothstep(-0.14*hs.x, -0.11*hs.x, t1), smoothstep(-0.40*hs.x, 0.04*hs.x, t1), pm.y)*far1);" +
            "   cp = max(cp, (1.0 - smoothstep(0.0, 0.025*hs.x, abs(t1 + 0.115*hs.x)))*(1.0 - pm.y));" +
            "   if (length(dd1) < length(dd0)) Pn = pm.y;" +
            "  }" +
            "  float ins2 = smoothstep(0.40, 0.62, m);" +
            "  float glowin = ins2*pow(clamp((1.0 - mw)*2.0, 0.0, 1.0), 1.5);" +    // bright at the edge, fading inwards
            "  vec2 gd = vec2(s(1.,0.)-s(-1.,0.), s(0.,1.)-s(0.,-1.));" +      // which way the edge faces: a light from the upper right makes that side of the rim a little brighter
            "  float lit = clamp(dot(-gd/(length(gd)+0.0001), vec2(0.55,-0.55)), -1.0, 1.0)*0.5 + 0.5;" +   // v3.268: measured on the reference: light from the lower right (those edges shine, the left/top edges are dim)
            "  float lk = 1.0 - smoothstep(0.03, 0.20, abs(m-0.5));" +
            // back of the hand: the body is almost the same as what is behind it, only a glow just INSIDE the edge that fades inwards, no glow outside; palm: thin bright lines
            // v3.270: visible on a BRIGHT camera picture too. Three layers: a cool grey milky body (tints and dims what is behind it a little), a bright rim on top, and a thin dark shadow just outside the edge so the rim still shows over a white wall. (premultiplied: the shadow has colour 0 and alpha > 0, so it darkens)
            "  float aF = mix(ins2*0.16, ins2*0.05, Pn);" +
            "  float lineE = 1.0 - smoothstep(0.03, 0.20, abs(m-0.5));" +
            "  float rimB = (glowin*0.34 + lineE*0.30)*(0.50 + 0.50*lit) + pow(lit, 4.0)*(glowin*0.30 + lineE*0.50);" +
            "  float rimP = 0.75 + 0.25*lit;" +
            "  float rimPm = glowin*0.34*rimP + lineE*0.95*rimP;" +
            "  float aR = mix(rimB, rimPm, Pn);" +
            "  vec2 gb = texture2D(tex,uv).gb; float rimv = clamp(gb.x/max(gb.y,0.001), 0.0, 1.0);" +       // the tubes: bright where a finger's or the thumb's edge crosses the hand
            "  float innr = rimv*rimv*gb.y*mix(0.22, 0.75, Pn)*ins2;" +
            "  aR = max(max(aR, cp*ins2*0.45), innr);" +
            "  float outS = 1.0 - smoothstep(0.30, 0.50, m);" +
            "  float aS = outS*(0.30*smoothstep(0.04, 0.30, m) + 0.10*smoothstep(0.0, 0.5, mw));" +
            "  vec3 cF = vec3(0.60, 0.74, 0.90), cR = mix(vec3(0.92, 0.97, 1.0), vec3(0.97, 1.0, 1.0), Pn);" +
            "  aF *= f2; aR = min(aR*f2, 1.0); aS *= f2;" +
            "  float aT = min(aF + aR + aS, 1.0);" +
            "  gl_FragColor = vec4(min(cF*aF + cR*aR, vec3(aT)), aT)*ha; return;" +
            " }" +
            " if (gl > 0.5) {" +
            "  vec2 q = vec2(uv.x*hs.y, uv.y);" +
            "  float f = hf(h0, q); if (hs.z > 1.5) f = max(f, hf(h1, q));" +
            "  float ins = smoothstep(0.40, 0.62, m);" +
            "  fl = 0.24*ins*f;" +                                           // a thin clear white film over the hand, like frosted glass
            "  e *= 0.35 + 0.65*f; dk *= f;" +
            " }" +
            " float a = max(max(e, dk), fl);" +
            " gl_FragColor = vec4(vec3(0.92,0.97,1.0)*max(e, fl), a)*ha; }");
        progAA = prog(
            "attribute vec2 p; attribute vec4 q; varying vec4 vq; void main(){ gl_Position=vec4(p,0.,1.); vq=q; }",
            "precision mediump float; uniform vec3 col; uniform float sf; uniform float fade; varying vec4 vq;" +
            "void main(){ float t=clamp(vq.x,0.,vq.z); float d=length(vec2(vq.x-t,vq.y)); float al=clamp((1.-d)*vq.w/sf,0.,1.); gl_FragColor=vec4(col*al,al)*fade; }");
        aaBuf = fb(6 * 6 * 220);
        chainBuf = fb(8);
        progChain = prog(                                 // v3.259: one finger (or the thumb) as a smooth tube, seen from the front: how far each point is from the middle of the tube tells which way the skin faces, and so how bright the edge should be
            "attribute vec2 p; uniform vec2 sc; uniform vec2 org; varying vec2 sp; void main(){ gl_Position=vec4(p,0.,1.); sp=p*sc-org; }",
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\nprecision highp float;\n#else\nprecision mediump float;\n#endif\n" +
            "uniform vec2 a1; uniform vec2 a2; uniform vec2 a3; uniform vec4 rr; uniform float sf; varying vec2 sp;" +
            "float sg(vec2 a, vec2 b, float ra, float rb, out float cov, out float tt){ vec2 ba=b-a; float t=clamp(dot(sp-a,ba)/max(dot(ba,ba),1e-4),0.,1.); float r=max(mix(ra,rb,t),1.); float d=length(sp-a-ba*t); cov=clamp((r-d)/sf+0.5,0.,1.); tt=t; return d/r; }" +
            "void main(){ float c0,c1,c2,t0,t1,t2; float q0=sg(vec2(0.),a1,rr.x,rr.y,c0,t0); float q1=sg(a1,a2,rr.y,rr.z,c1,t1); float q2=sg(a2,a3,rr.z,rr.w,c2,t2);" +
            " float rho=q0; float fd=smoothstep(0.,0.45,t0); if(q1<rho){rho=q1;fd=1.;} if(q2<rho){rho=q2;fd=1.;}" +     // the round end at the knuckle fades out, so no arc shows across the palm
            " float cov=max(c0,max(c1,c2)); float rc=min(rho,1.); float nz=sqrt(max(0.,1.-rc*rc));" +
            " gl_FragColor=vec4(0.,(1.-nz)*fd*cov,cov,cov); }");
        progBody = prog(                                  // v3.262: the see-through hand (mode 6) as ONE smooth shape: every finger, the thumb, the palm and the thumb root are rounded bars whose edges melt into each other (a smooth union), so the knuckle gaps, the web and the wrist are all gentle curves, not corners
            "attribute vec2 p; uniform vec2 sc; uniform vec2 org; varying vec2 sp; void main(){ gl_Position=vec4(p,0.,1.); sp=p*sc-org; }",
                "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
                "precision highp float;\n" +
                "#else\n" +
                "precision mediump float;\n" +
                "#endif\n" +
                "uniform vec2 q[21]; uniform vec2 par; uniform float sf; varying vec2 sp;\n" +
                "float cap(vec2 a, vec2 b, float ra, float rb){ vec2 ba=b-a; float t=clamp(dot(sp-a,ba)/max(dot(ba,ba),1e-4),0.,1.); return length(sp-a-ba*t)-mix(ra,rb,t); }\n" +
                "float smn(float a, float b, float k){ float h=max(k-abs(a-b),0.)/k; return min(a,b)-h*h*k*0.25; }\n" +
                "vec2 v[6];\n" +
                "float psd(){ float d=1e9; float sg=1.; for(int i=0;i<5;i++){ vec2 a=v[i]; vec2 b=v[i+1]; vec2 e=b-a; vec2 w=sp-a; float t=clamp(dot(w,e)/max(dot(e,e),1e-6),0.,1.); vec2 pq=w-e*t; d=min(d,dot(pq,pq)); bool c1=sp.y>=a.y; bool c2=sp.y<b.y; bool c3=e.x*w.y>e.y*w.x; if((c1&&c2&&c3)||(!c1&&!c2&&!c3)) sg=-sg; } return sg*sqrt(d); }\n" +
                "void main(){\n" +
                " float size=par.x, gr=par.y;\n" +
                " float kf=0.115*size, kt=0.175*size;\n" +
                " float fi0=(0.085*1.53+gr)*size, fi1=(0.085*1.53+gr)*size, fi2=(0.078*1.53+gr)*size, fi3=(0.068*1.53+gr)*size;\n" +
                " float tip=-0.01*size;\n" +
                " vec2 t3=q[8]-q[7]; t3=q[8]+t3/max(length(t3),1e-3)*tip;\n" +
                " vec2 t7=q[12]-q[11]; t7=q[12]+t7/max(length(t7),1e-3)*tip;\n" +
                " vec2 t11=q[16]-q[15]; t11=q[16]+t11/max(length(t11),1e-3)*tip;\n" +
                " vec2 t15=q[20]-q[19]; t15=q[20]+t15/max(length(t15),1e-3)*tip;\n" +
                " float f0=min(min(cap(q[5],q[6],fi0,fi0*0.8833),cap(q[6],q[7],fi0*0.8833,fi0*0.7667)),cap(q[7],t3,fi0*0.7667,fi0*0.65));\n" +
                " float f1=min(min(cap(q[9],q[10],fi1,fi1*0.8833),cap(q[10],q[11],fi1*0.8833,fi1*0.7667)),cap(q[11],t7,fi1*0.7667,fi1*0.65));\n" +
                " float f2=min(min(cap(q[13],q[14],fi2,fi2*0.8833),cap(q[14],q[15],fi2*0.8833,fi2*0.7667)),cap(q[15],t11,fi2*0.7667,fi2*0.65));\n" +
                " float f3=min(min(cap(q[17],q[18],fi3,fi3*0.8833),cap(q[18],q[19],fi3*0.8833,fi3*0.7667)),cap(q[19],t15,fi3*0.7667,fi3*0.65));\n" +
                " float h0=(0.15+gr)*size, h1=(0.13+gr)*size, h2=(0.115+gr)*size, h3=(0.10+gr)*size;\n" +
                " vec2 t4=q[4]-q[3]; t4=q[4]+t4/max(length(t4),1e-3)*tip;\n" +
                " float th=min(min(cap(q[1],q[2],h0,h1),cap(q[2],q[3],h1,h2)),cap(q[3],t4,h2,h3));\n" +
                " vec2 V=q[17]-q[5]; float wk=length(V); V/=max(wk,1e-3);\n" +
                " float rh=0.14*size, hw=0.25*wk;\n" +
                " vec2 Wi=q[0]-V*hw, Wp=q[0]+V*hw, A=q[5]+V*0.02*size, B=q[17];\n" +
                " vec2 Hm=(B+Wp)*0.5+V*0.08*size;\n" +
                " v[0]=Wi; v[1]=A; v[2]=B; v[3]=Hm; v[4]=Wp; v[5]=Wi;\n" +
                " float pal=psd()-rh;\n" +
                " vec2 Q=q[2]+(q[3]-q[2])*0.3;\n" +
                " v[0]=q[0]; v[1]=q[2]; v[2]=Q; v[3]=q[5]; v[4]=A; v[5]=q[0];\n" +
                " float fl=psd()-0.03*size;\n" +
                " float d=smn(pal,fl,0.05*size);\n" +
                " d=smn(d,f0,kf); d=smn(d,f1,kf); d=smn(d,f2,kf); d=smn(d,f3,kf);\n" +
                " float then=cap(q[0],q[2],0.14*size*0.9,h1*0.95);\n" +
                " float wr=0.03*size;\n" +
                " float web=min(cap(Q,q[5],wr,wr),cap(q[1],q[5],wr*0.9,wr*0.9));\n" +
                " vec2 Uv=normalize(q[9]-q[0]); float wc=cap(q[0]+Uv*0.05*size,q[0]-Uv*0.35*size,0.17*size,0.17*size); d=smn(d,wc,kt); d=smn(d,then,kt); d=smn(d,th,kt); d=smn(d,web,kt);\n" +
                " float cov=clamp(0.5-d/sf,0.,1.);\n" +
                " gl_FragColor=vec4(cov);\n" +
                "}\n");
        triBuf = fb(4096);
        lutTex = 0; maskW = 0; maskFbo[0] = 0; maskTex[0] = 0; refFbo[0] = 0; refTex[0] = 0; depthTex[0] = 0; depthSeq = -1;
        progPanel = prog(
            "attribute vec2 p; uniform mat4 mvp; uniform vec2 hs; varying vec2 uv; void main(){ gl_Position=mvp*vec4(p*hs,0.,1.); uv=vec2(p.x*0.5+0.5, 0.5-p.y*0.5); }",
            "precision mediump float; uniform sampler2D tex; uniform float al; varying vec2 uv; void main(){ gl_FragColor=texture2D(tex,uv)*al; }");
        progVid = prog(
            "attribute vec2 p; uniform mat4 mvp; uniform vec2 hs; uniform vec2 off; uniform vec2 fit; uniform mat4 stm; varying vec2 uv; varying vec2 c;" +
            "void main(){ gl_Position=mvp*vec4(p*hs+off,0.,1.); c=p*0.5*fit+0.5; uv=(stm*vec4(c,0.,1.)).xy; }",
            "#extension GL_OES_EGL_image_external : require\nprecision mediump float; uniform samplerExternalOES tex; varying vec2 uv; varying vec2 c;" +
            "void main(){ if(c.x<0.||c.x>1.||c.y<0.||c.y>1.) gl_FragColor=vec4(0.,0.,0.,1.); else gl_FragColor=texture2D(tex,uv); }");
        progPano = prog(
            "attribute vec2 p; uniform vec2 tn; varying vec2 ray; void main(){ gl_Position=vec4(p,0.,1.); ray=p*tn; }",
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\nprecision highp float;\n#else\nprecision mediump float;\n#endif\n" +
            "uniform sampler2D tex; uniform mat3 rm; uniform float lon0; varying vec2 ray;" +
            "void main(){ vec3 d=normalize(vec3(ray,-1.)); vec3 w=d*rm; float lon=atan(w.x,w.y)+lon0; float lat=asin(clamp(w.z,-1.,1.));" +
            " gl_FragColor=texture2D(tex,vec2(fract(lon/6.2831853+0.5),0.5-lat/3.1415927)); }");
        progEnv = prog(                                  // the night scene of the 3D game: sky, moon, stars, far hills and a stone floor, all worked out per pixel from the way you look
            "attribute vec2 p; uniform vec2 tn; varying vec2 ray; void main(){ gl_Position=vec4(p,0.,1.); ray=p*tn; }",
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\nprecision highp float;\n#else\nprecision mediump float;\n#endif\n" +
            "uniform mat3 rm; uniform vec3 eo; varying vec2 ray;" +
            "float h21(vec2 p){ return fract(sin(dot(p,vec2(127.1,311.7)))*43758.5453); }" +
            "void main(){ vec3 d=normalize(vec3(ray,-1.)); vec3 w=d*rm; vec3 hor=vec3(0.40,0.15,0.20); vec3 col;" +
            " if(w.z<-0.004){ float t=eo.z/(-w.z); vec2 g=eo.xy+w.xy*t; vec2 c=g*0.8; vec2 f=fract(c); vec2 id=floor(c);" +
            "  float ln=step(0.05,f.x)*step(0.05,f.y); float sh=0.10+0.10*h21(id); vec3 gc=mix(vec3(0.02,0.02,0.03),vec3(sh*0.95,sh*0.9,sh*1.05),ln);" +
            "  float ring=smoothstep(0.0,1.0,1.0-clamp(t/9.,0.,1.)); gc+=vec3(0.10,0.05,0.02)*ring*0.5;" +
            "  float fog=clamp(t/26.,0.,1.); fog=fog*fog*(3.-2.*fog); col=mix(gc,hor,fog); }" +
            " else { float e=max(w.z,0.); col=mix(hor,vec3(0.02,0.02,0.10),pow(min(e*1.3,1.),0.55));" +
            "  vec3 md=normalize(vec3(0.5,0.8,0.42)); float m=dot(w,md); col+=vec3(1.,0.95,0.78)*smoothstep(0.9965,0.9985,m)+vec3(0.35,0.30,0.25)*pow(max(m,0.),70.);" +
            "  vec3 q=floor(w*110.); float st=step(0.9935,h21(q.xy+q.z*13.7)); col+=vec3(st*0.85)*smoothstep(0.12,0.5,e);" +
            "  float az=atan(w.y,w.x); float ridge=0.035+0.030*sin(az*4.+1.)+0.018*sin(az*11.+2.)+0.010*sin(az*27.);" +
            "  if(w.z<ridge) col=mix(vec3(0.035,0.025,0.05),hor*0.5,clamp(w.z/ridge,0.,1.)*0.5); }" +
            " gl_FragColor=vec4(col,1.); }");
        progCity = prog(                                 // an invented dusk city: sky, sun, layers of lit towers, a glowing round plaza and a mirror-like water floor, all worked out per pixel from the way you look
            "attribute vec2 p; uniform vec2 tn; varying vec2 ray; void main(){ gl_Position=vec4(p,0.,1.); ray=p*tn; }",
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\nprecision highp float;\n#else\nprecision mediump float;\n#endif\n" +
            "uniform mat3 rm; uniform vec3 eo; varying vec2 ray;" +
            "float h21(vec2 p){ return fract(sin(dot(p,vec2(127.1,311.7)))*43758.5453); }" +
            "vec3 sky(vec3 w){ float e=clamp(w.z,0.,1.); vec3 c=mix(vec3(1.0,0.68,0.74),vec3(0.62,0.38,0.80),smoothstep(0.0,0.32,e)); c=mix(c,vec3(0.09,0.10,0.34),smoothstep(0.28,0.95,e));" +
            " vec3 sd=normalize(vec3(0.62,-0.45,0.20)); float m=max(dot(w,sd),0.); c+=vec3(1.0,0.84,0.68)*(pow(m,36.)*0.55+smoothstep(0.9972,0.9988,m)); return c; }" +
            "vec4 tower(float az,float e,float K,float seed,float hmax,vec3 base){ float x=az*K; float col=floor(x); float fx=fract(x);" +
            " float hh=0.04+hmax*h21(vec2(col,seed)); if(e<0.||e>hh||fx<0.10||fx>0.90) return vec4(0.); float fy=e/hh;" +
            " vec2 wc=vec2(fx*7.,e*70.); vec2 cid=floor(wc)+vec2(col*3.1,seed); vec2 cf=fract(wc);" +
            " float lit=step(0.60,h21(cid))*step(0.2,cf.x)*step(cf.x,0.8)*step(0.2,cf.y)*step(cf.y,0.75);" +
            " vec3 c=base*(0.65+0.55*fy)+lit*vec3(1.0,0.84,0.52)*0.9; c+=vec3(0.35,0.9,1.0)*smoothstep(0.93,1.0,fy)*0.9; return vec4(c,1.); }" +
            "void main(){ vec3 d=normalize(vec3(ray,-1.)); vec3 w=d*rm; vec3 col;" +
            " if(w.z<-0.004){ float t=eo.z/(-w.z); vec2 g=eo.xy+w.xy*t; float r=length(g);" +
            "  vec3 rf=vec3(w.x,w.y,-w.z); vec3 wat=sky(rf)*0.55+vec3(0.02,0.04,0.10);" +
            "  float rip=0.5+0.5*sin(r*3.+h21(floor(g*2.))*6.); wat+=vec3(0.05,0.03,0.08)*rip;" +
            "  float R=7.0; float inside=1.0-smoothstep(R-0.12,R+0.12,r);" +
            "  float ring=smoothstep(0.43,0.5,abs(fract(r*0.9)-0.5)); vec3 pl=mix(vec3(0.07,0.06,0.17),vec3(0.18,0.11,0.36),0.5+0.5*sin(r*1.7));" +
            "  pl+=vec3(0.30,0.85,1.0)*ring*0.75*(1.0-smoothstep(0.,R,r)*0.45); pl+=sky(rf)*0.18;" +
            "  float edge=1.0-smoothstep(0.0,0.35,abs(r-R)); pl+=vec3(1.0,0.45,0.85)*edge*0.9;" +
            "  col=mix(wat,pl,inside); col+=vec3(1.0,0.45,0.85)*edge*(1.0-inside)*0.5;" +
            "  float fog=clamp(t/60.,0.,1.); col=mix(col,vec3(1.0,0.68,0.74)*0.9,fog*fog); }" +
            " else { col=sky(w); float az=atan(w.y,w.x); float e=asin(clamp(w.z,-1.,1.));" +
            "  vec4 a=tower(az,e,9.0,1.0,0.20,vec3(0.34,0.26,0.52)); col=mix(col,mix(a.rgb,vec3(0.95,0.62,0.72),0.45),a.a);" +
            "  vec4 b=tower(az,e,6.0,7.0,0.28,vec3(0.22,0.18,0.42)); col=mix(col,mix(b.rgb,vec3(0.95,0.62,0.72),0.22),b.a);" +
            "  vec4 c=tower(az,e,3.7,13.0,0.36,vec3(0.12,0.10,0.28)); col=mix(col,c.rgb,c.a); }" +
            " gl_FragColor=vec4(col,1.); }");
        quad = fb(8);
        quad.put(new float[]{-1,-1, 1,-1, -1,1, 1,1}).position(0);
        lineBuf = fb(BONES.length * 2 * 2 * 2);
        ptBuf = fb(21 * 2 * 2);

        GLES20.glGenTextures(1, camTex, 0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex[0]);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        sceneW = 0; sceneH = 0; fbo[0] = 0; sceneTex[0] = 0;
        android.opengl.Matrix.setIdentityM(stm, 0);
        st = new SurfaceTexture(camTex[0]);
        st.setOnFrameAvailableListener(this);
        host.onCamSurface(st);
    }

    @Override public void onSurfaceChanged(GL10 gl, int w, int h) { vw = w; vh = h; }

    private void makeScene(int iw, int ih) {
        int w = Math.max(320, Math.round(Math.min(iw, 1280) * Math.max(0.6f, Math.min(1f, sceneScale))) & ~1);
        int h = Math.max(2, Math.round(w * (float) ih / iw));
        if (sceneTex[0] != 0) { GLES20.glDeleteTextures(1, sceneTex, 0); GLES20.glDeleteFramebuffers(1, fbo, 0); }
        GLES20.glGenTextures(1, sceneTex, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, sceneTex[0]);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glGenFramebuffers(1, fbo, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0]);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, sceneTex[0], 0);
        if (depthRb[0] != 0) GLES20.glDeleteRenderbuffers(1, depthRb, 0);                    // depth, so 3D things in the room hide each other properly
        GLES20.glGenRenderbuffers(1, depthRb, 0);
        GLES20.glBindRenderbuffer(GLES20.GL_RENDERBUFFER, depthRb[0]);
        GLES20.glRenderbufferStorage(GLES20.GL_RENDERBUFFER, GLES20.GL_DEPTH_COMPONENT16, w, h);
        GLES20.glFramebufferRenderbuffer(GLES20.GL_FRAMEBUFFER, GLES20.GL_DEPTH_ATTACHMENT, GLES20.GL_RENDERBUFFER, depthRb[0]);
        sceneW = w; sceneH = h;
        maskW = 0;
        if (ui != null) { ui.resize(1024, 576); ui.markDirty(); }
        if (uiTex != 0) { GLES20.glDeleteTextures(1, new int[]{uiTex}, 0); uiTex = 0; }
    }

    // the hand model answers 20-30 times a second but the screen is drawn 60 times a second: between answers the points are moved on
    // by their measured speed. Times are the moments the pictures were TAKEN (from the camera thread), not the moments this loop noticed
    // them, so the speed is not shaken by the 16 ms steps of the draw loop and the lead covers the real delay of the picture.
    private float[] rfl = new float[NvFlow.NTRK * 2];          // the followers' moves at the time of the model's picture
    private final float[] hsx = new float[42], hsy = new float[42], kfR = new float[21], shO = new float[2];     // per hand, per point: how far it has moved since that picture
    private final boolean[] foh = new boolean[2];              // per hand: is it followed at the camera rate right now
    private float[] rTip = null;
    private final float[] tsx = new float[6], tsy = new float[6];
    private final boolean[] tuse = new boolean[6];
    private float[] dispDraw = new float[]{0}, corr = new float[1];
    private float[] drawRes = null;
    private long lastPredT = 0;
    private static final float HC_LO = 0.45f, HC_HI = 0.72f;
    private float handAlpha = 1f, handConfNow = 1f;
    /** speed with a dead zone: noise of the model while the hand rests must not become a guessed movement */
    private static final int[] ART_PALM = {0, 5, 9, 13, 17};
    private final float[] artV = new float[2], artV2 = new float[2];
    public volatile boolean tipFix = false;     // v3.279: the cut-out of the hand from the camera's pixels is only used (in modes 5/6) to fix the pointer on the real fingertip; it costs CPU that the hand model needs, so it is off by default
    public volatile boolean artic = true;       // v3.272: fingers look ahead by their speed relative to the palm
    private static float dz(float v) { float a = Math.abs(v) - 0.08f; return a <= 0f ? 0f : (v < 0f ? -a : a); }
    // ---- the wrist is held to the palm (v3.243): the model's wrist point and the move of the wrist that the follower guesses both wander on their own when the hand is waved;
    //      the wrist of a real hand does not wander away from the palm: it sits at a fixed place in the frame of the knuckles. That place is learnt slowly from the model's own answers,
    //      and the drawn wrist is put there, so it turns with the palm instead of swinging. Wherever the model's wrist clearly disagrees (hand turned edge-on, a different hand), the model's point is kept. ----
    public volatile boolean wristPin = true;
    private final float[] wpA = new float[2], wpB = new float[2], wpMax = new float[2];
    private final boolean[] wpOk = new boolean[2];
    private long wpT = 0;
    private static float sstep(float a, float b, float x) { float t = Math.max(0f, Math.min(1f, (x - a) / (b - a))); return t * t * (3f - 2f * t); }
    private static final int[] KN = {5, 9, 13, 17};

    private void wristPinStep(float[] r, long now) {
        int nh = r[0] >= 1 ? Math.min(2, Math.min((int) r[0], (r.length - 1) / 63)) : 0;
        if (nh <= 0 || dispDraw.length < r.length || imgH <= 0) { wpOk[0] = wpOk[1] = false; wpT = now; return; }
        float ar = (float) imgW / imgH;
        long dtm = wpT == 0 ? 16 : now - wpT; wpT = now;
        if (dtm > 300) { wpOk[0] = wpOk[1] = false; dtm = 16; }
        float al = 1f - (float) Math.exp(-Math.min(dtm, 100) / 800f);
        for (int h = 0; h < nh; h++) {
            int o = 1 + h * 63;
            // the picture's own (model) points: measure where the wrist sits in the frame of the knuckles
            float rkx = 0f, rky = 0f, dkx = 0f, dky = 0f;
            for (int k : KN) { rkx += r[o + k * 3]; rky += r[o + k * 3 + 1]; dkx += dispDraw[o + k * 3]; dky += dispDraw[o + k * 3 + 1]; }
            rkx /= 4f; rky /= 4f; dkx /= 4f; dky /= 4f;
            float rux = (r[o + 17 * 3] - r[o + 5 * 3]) * ar, ruy = r[o + 17 * 3 + 1] - r[o + 5 * 3 + 1], rwk = (float) Math.hypot(rux, ruy);
            float dux = (dispDraw[o + 17 * 3] - dispDraw[o + 5 * 3]) * ar, duy = dispDraw[o + 17 * 3 + 1] - dispDraw[o + 5 * 3 + 1], dwk = (float) Math.hypot(dux, duy);
            if (rwk < 1e-3f || dwk < 1e-3f) continue;
            rux /= rwk; ruy /= rwk; dux /= dwk; duy /= dwk;
            float rnx = -ruy, rny = rux, dnx = -duy, dny = dux;
            float mx = (r[o] - rkx) * ar, my = r[o + 1] - rky;
            float ma = Math.abs(mx * rnx + my * rny) / rwk, mb = (mx * rux + my * ruy) / rwk;     // behind the knuckle line / along it, in knuckle widths
            wpMax[h] = wpOk[h] ? Math.max(dwk, wpMax[h] * (1f - dtm / 30000f)) : dwk;
            float face = sstep(0.55f, 0.80f, dwk / wpMax[h]);                    // the palm is seen from the front: the knuckle line is as long as it ever gets
            float cons;
            if (!wpOk[h]) { wpA[h] = ma; wpB[h] = mb; wpOk[h] = true; cons = 1f; }
            else {
                cons = 1f - sstep(0.4f, 0.9f, (float) Math.hypot(ma - wpA[h], mb - wpB[h]));
                if (face > 0.5f) { float k2 = al * (0.15f + 0.85f * cons); wpA[h] += (ma - wpA[h]) * k2; wpB[h] += (mb - wpB[h]) * k2; }
            }
            float wgt = face * cons;
            if (wgt <= 0.01f) continue;
            float dx = (dispDraw[o] - dkx) * ar, dy = dispDraw[o + 1] - dky;
            float sg = (dx * dnx + dy * dny) >= 0f ? 1f : -1f;                      // the wrist is on the wrist side of the knuckle line
            float wx = dkx + (sg * wpA[h] * dnx + wpB[h] * dux) * dwk / ar, wy = dky + (sg * wpA[h] * dny + wpB[h] * duy) * dwk;
            dispDraw[o] += (wx - dispDraw[o]) * wgt; dispDraw[o + 1] += (wy - dispDraw[o + 1]) * wgt;
        }
    }

    // ---- v3.277: where does the graphics chip's time go? (each mark waits for the chip to finish what was sent: it slows the picture a little, so it is only on when asked)
    public volatile boolean profGpu = false;
    public volatile String profDbg = "";
    private final long[] prT = new long[8];
    private final double[] prSum = new double[8];
    private int prN = 0;
    private long prWin = 0;
    private void pmark(int i) {
        if (!profGpu) return;
        GLES20.glFinish();
        prT[i] = System.nanoTime();
    }
    private void pend() {
        if (!profGpu) { profDbg = ""; prN = 0; prWin = 0; java.util.Arrays.fill(prSum, 0); return; }
        for (int i = 1; i < 7; i++) prSum[i] += (prT[i] - prT[i - 1]) / 1e6;
        prSum[7] += (prT[6] - prT[0]) / 1e6;
        prN++;
        long t = System.nanoTime() / 1000000L;
        if (prWin == 0) prWin = t;
        if (t - prWin >= 1000 && prN > 0) {
            double n = prN;
            profDbg = String.format(java.util.Locale.US, "เวลา GPU ต่อเฟรม (ms): เตรียมมือ %.1f | กล้อง/พื้นหลัง %.1f | 3D %.1f | UI+หน้าต่าง %.1f | มือ+เคอร์เซอร์ %.1f | ขั้นสุดท้าย(เลนส์) %.1f | รวม %.1f", prSum[1] / n, prSum[2] / n, prSum[3] / n, prSum[4] / n, prSum[5] / n, prSum[6] / n, prSum[7] / n);
            java.util.Arrays.fill(prSum, 0); prN = 0; prWin = t;
        }
    }

    // ---- v3.273: real numbers instead of guesses: once a second, how smooth the drawing was and how old the hand data was when it was shown ----
    public volatile String perfDbg = "";
    private long pfLastT = 0, pfWinT = 0;
    private final float[] pfDt = new float[240], pfAge = new float[240];
    private int pfN = 0, pfA = 0, pfNew = 0, pfSlow33 = 0, pfSlow50 = 0, pfLowSec = 0;
    private void perfStep(long now, float[] r, boolean newAnswer) {
        if (pfLastT > 0) {
            float dt = now - pfLastT;
            if (dt < 500f) {
                if (pfN < pfDt.length) pfDt[pfN++] = dt;
                if (dt > 33f) pfSlow33++;
                if (dt > 50f) pfSlow50++;
            }
        }
        pfLastT = now;
        if (r[0] >= 1) { pfHadT = now; pfDropLatched = false; }
        else if (pfHadT > 0 && !pfDropLatched && now - pfHadT < 200) { pfDrop++; pfDropLatched = true; }       // a hand that was there a moment ago is gone: counted as a drop
        if (r[0] >= 1) {
            if (newAnswer) pfNew++;
            if (pfA < pfAge.length) pfAge[pfA++] = Math.max(0, now - handT);      // how old the picture the hand was found in is, at the moment it is shown (camera + model + waiting)
        }
        if (pfWinT == 0) pfWinT = now;
        if (now - pfWinT >= 1000) {
            float sec = (now - pfWinT) / 1000f;
            float mx = 0f, p95 = 0f, am = 0f, ap = 0f, ax = 0f;
            if (pfN > 0) {
                float[] c = java.util.Arrays.copyOf(pfDt, pfN); java.util.Arrays.sort(c);
                mx = c[pfN - 1]; p95 = c[Math.min(pfN - 1, (int) (pfN * 0.95f))];
            }
            if (pfA > 0) {
                float[] c = java.util.Arrays.copyOf(pfAge, pfA); java.util.Arrays.sort(c);
                for (float v : c) am += v;
                am /= pfA; ap = c[Math.min(pfA - 1, (int) (pfA * 0.95f))]; ax = c[pfA - 1];
            }
            perfDbg = String.format(java.util.Locale.US, "วัด: เฟรม %.0f/วิ ห่างสุด %.0f p95 %.0f ms (>33ms %d, >50ms %d) | ข้อมูลมืออายุ เฉลี่ย %.0f p95 %.0f สูงสุด %.0f ms | โมเดลตอบ %.0f Hz", pfN / sec, mx, p95, pfSlow33, pfSlow50, am, ap, ax, pfNew / sec);
            {   NvDepth dp = cam.depth;                                           // the depth network gives way while the screen is slow
                pfLowSec = (pfN / sec) < 45f ? pfLowSec + 1 : 0;
                if (dp != null) dp.slow = pfLowSec >= 3;
            }
            // v3.281: the last minute in numbers, so a "now and then" stutter / flicker can be counted and matched with garbage collection
            try {
                int gcN = Integer.parseInt(android.os.Debug.getRuntimeStat("art.gc.gc-count")), gcT = Integer.parseInt(android.os.Debug.getRuntimeStat("art.gc.gc-time"));
                if (pfGc0 >= 0) { pfGcN += gcN - pfGc0; pfGcT += gcT - pfGcT0; }
                pfGc0 = gcN; pfGcT0 = gcT;
            } catch (Throwable ignored) { }
            pfStall += pfSlow50;
            if (pf60T == 0) pf60T = now;
            if (now - pf60T >= 60000) {
                pf60 = String.format(java.util.Locale.US, "นาทีที่แล้ว: กระตุก>50ms %d ครั้ง | เก็บขยะแรม %d ครั้ง (%d ms) | มือหลุด %d ครั้ง", pfStall, pfGcN, pfGcT, pfDrop);
                pfStall = 0; pfGcN = 0; pfGcT = 0; pfDrop = 0; pf60T = now;
            }
            pfN = 0; pfA = 0; pfNew = 0; pfSlow33 = 0; pfSlow50 = 0; pfWinT = now;
        }
    }
    public volatile String pf60 = "";
    private int pfGc0 = -1, pfGcT0 = 0, pfGcN = 0, pfGcT = 0, pfStall = 0, pfDrop = 0;
    private long pf60T = 0, pfHadT = 0;
    private boolean pfDropLatched = false;

    private void predictNow(long now) {
        float[] r = cam.result;
        if (r != lastRes) {
            float[] prev = lastRes;
            long tPrev = handT;
            long tc = cam.resultCapT;
            if (tc <= 0 || tc > now) tc = now;
            lastRes = r; handT = tc;
            rfl = cam.resFl; rTip = cam.resTip;
            if (vel.length != r.length) vel = new float[r.length];
            if (prev != null && prev.length == r.length && r[0] >= 1 && tc - tPrev >= 8 && tc - tPrev < 350) {
                float dt = (tc - tPrev) / 1000f;
                for (int i = 1; i < r.length; i++) {
                    if ((i - 1) % 3 == 2) continue;
                    float v = (r[i] - prev[i]) / dt;
                    v = Math.max(-3f, Math.min(3f, v));
                    vel[i] = vel[i] * 0.4f + v * 0.6f;
                }
            } else if (prev == null || prev.length != r.length || r[0] < 1 || tc - tPrev >= 350) {
                java.util.Arrays.fill(vel, 0f);
            }
        }
        try { perfStep(now, r, r != drawRes); } catch (Throwable ignored) { }
        if (disp.length != r.length) disp = new float[r.length];
        // how far the whole hand has moved since the picture the model answered about (seen by the camera-rate follower): the points are moved on by that,
        // so the hand is drawn where it is now, not where it was ~100 ms ago
        // every hand has its own followers (palm and fingers): two hands moving in different ways do not pull on each other, and a hand that
        // turns or rolls has its fingers moved more than its palm (NvFlow.kFactors / shiftOf give the move of every single point)
        int nh = r[0] >= 1 ? Math.min(2, Math.min((int) r[0], (r.length - 1) / 63)) : 0;
        foh[0] = foh[1] = false;
        boolean fo = false;
        float[] fnow = cam.flowNow; int fmask = cam.flowMask;
        if (cam.flowOn && nh > 0 && now - cam.flowT < 150 && fnow != null && rfl != null && fnow.length >= 8 && rfl.length >= 8) {
            for (int hnd = 0; hnd < nh; hnd++) {
                int t0 = hnd * 2;
                boolean pok = (fmask & (1 << t0)) != 0, fok = (fmask & (2 << t0)) != 0;
                if (!pok && !fok) continue;
                float pdx = 0f, pdy = 0f, fdx = 0f, fdy = 0f;
                if (pok) { pdx = fnow[t0 * 2] - rfl[t0 * 2]; pdy = fnow[t0 * 2 + 1] - rfl[t0 * 2 + 1]; }
                if (fok) { fdx = fnow[(t0 + 1) * 2] - rfl[(t0 + 1) * 2]; fdy = fnow[(t0 + 1) * 2 + 1] - rfl[(t0 + 1) * 2 + 1]; }
                NvFlow.kFactors(r, 1 + hnd * 63, kfR);
                for (int lm = 0; lm < 21; lm++) {
                    boolean has = NvFlow.shiftOf(kfR[lm], pok, pdx, pdy, fok, fdx, fdy, shO);
                    hsx[hnd * 21 + lm] = has ? shO[0] : 0f; hsy[hnd * 21 + lm] = has ? shO[1] : 0f;
                }
                foh[hnd] = true; fo = true;
            }
        }
        boolean newAns = r != drawRes;                       // a new answer of the model arrived since the last frame
        float[] prevDraw = null;
        // each thumb / index / middle fingertip that is followed on its own is moved by its own amount (so a closing pinch shows up at the camera rate)
        java.util.Arrays.fill(tuse, false);
        if (fo && cam.tipsOn) {
            float[] tn = cam.tipNow; float[] rt = rTip;
            if (tn != null && rt != null && tn.length >= 18 && rt.length >= 18) {
                for (int hnd = 0; hnd < nh; hnd++) {
                    if (!foh[hnd]) continue;
                    for (int j = 0; j < 3; j++) {
                        int sl = hnd * 3 + j, lm = NvCam.TIPS[j];
                        if (tn[sl * 3 + 2] > 0.5f && rt[sl * 3 + 2] > 0.5f) {
                            float ex = tn[sl * 3] - rt[sl * 3], ey = tn[sl * 3 + 1] - rt[sl * 3 + 1];
                            if (Math.abs(ex - hsx[hnd * 21 + lm]) < 0.08f && Math.abs(ey - hsy[hnd * 21 + lm]) < 0.08f) { tsx[sl] = ex; tsy[sl] = ey; tuse[sl] = true; }
                        }
                    }
                }
            }
        }
        if (dispDraw.length != r.length) { dispDraw = new float[r.length]; corr = new float[r.length]; newAns = false; }
        else if (newAns && dispDraw.length > 0 && dispDraw[0] >= 1 && r[0] >= 1) prevDraw = dispDraw.clone();
        drawRes = r;
        long fdt = lastPredT == 0 ? 16 : Math.max(1, Math.min(60, now - lastPredT));
        lastPredT = now;
        {   // a hand the model only half believes in (a ghost hand on the floor) fades out; a sure hand stays solid. The fade is quick, the return is quicker
            float[] cf = cam.handConf(); float mx = 0f;
            for (int hi = 0; hi < nh; hi++) mx = Math.max(mx, cf != null && hi < cf.length ? cf[hi] : 1f);
            float tg = nh == 0 ? 1f : Math.min(1f, Math.max(0f, (mx - HC_LO) / (HC_HI - HC_LO))); tg = tg * tg * (3f - 2f * tg);
            handConfNow = mx;
            handAlpha += (tg - handAlpha) * Math.min(1f, fdt / (tg < handAlpha ? 160f : 70f));
        }
        float decay = (float) Math.exp(-fdt / 60f);
        for (int i = 0; i < r.length; i++) {
            float v = r[i], vt = r[i];
            if (i > 0) {
                int m = (i - 1) % 3;
                int hnd = (i - 1) / 63, lm = ((i - 1) % 63) / 3;
                float ax = 0f, ay = 0f;                         // the outline / skeleton moves with the palm + fingers followers only: the single fingertips jitter a little and made it bounce
                if (m != 2 && hnd < 2 && foh[hnd]) { ax = hsx[hnd * 21 + lm]; ay = hsy[hnd * 21 + lm]; }
                float bx = ax, by = ay;                         // the pointer and the pinch look at the fingertips' own movement
                if (m != 2 && hnd < 2) {
                    int j = lm == 4 ? 0 : (lm == 8 ? 1 : (lm == 12 ? 2 : -1));
                    if (j >= 0 && tuse[hnd * 3 + j]) { bx = tsx[hnd * 3 + j]; by = tsy[hnd * 3 + j]; }
                }
                if (m == 0) { v += ax; vt += bx; } else if (m == 1) { v += ay; vt += by; }
            }
            disp[i] = vt;
            if (i == 0 || (i - 1) % 3 == 2) { dispDraw[i] = v; continue; }
            // a new model answer corrects the points a little (the follower drifts a bit): instead of a jump, the difference melts away over ~90 ms
            if (prevDraw != null && prevDraw.length == r.length) {
                float c = prevDraw[i] - v;
                corr[i] = Math.abs(c) < 0.06f ? c : 0f;
            }
            corr[i] *= decay;
            dispDraw[i] = v + corr[i];
        }
        // the hand outline / skeleton is drawn where the hand is in the camera picture that is on screen right now (that picture is already a bit old),
        // so it sticks to the real hand; the pointer below looks ahead instead, to feel quick
        if (r[0] >= 1) {                                    // a hand that is not followed by the camera is drawn from its speed instead
            float dl = Math.max(0, Math.min(now - handT - 16, skel >= 2 ? 140 : 90)) / 1000f;       // drawn where the hand really is in the picture on screen: only a short, careful step on from the model's answer (a long guess made the outline float away from the hand)
            // v3.272: a hand that IS followed by the camera moves as a whole at the camera rate, but a finger that curls or opens is still only known at the model's rate.
            // So for those hands the fingers also look ahead by how fast they move RELATIVE to the palm (the palm's own speed is already handled by the follower), a short careful step.
            float[] pvx = artV, pvy = artV2;
            for (int hh = 0; hh < 2; hh++) {
                float sx = 0f, sy = 0f; int o = 1 + hh * 63;
                if (o + 62 < r.length) for (int k : ART_PALM) { sx += vel[o + k * 3]; sy += vel[o + k * 3 + 1]; }
                pvx[hh] = sx / ART_PALM.length; pvy[hh] = sy / ART_PALM.length;
            }
            float dlA = Math.max(0, Math.min(now - handT - 16, 100)) / 1000f;
            for (int i = 1; i < r.length; i++) {
                if ((i - 1) % 3 == 2) continue;
                int hnd = (i - 1) / 63;
                if (hnd >= 2 || !foh[hnd]) dispDraw[i] += dz(vel[i]) * dl * (skel >= 2 ? 0.95f : 0.7f);
                else if (artic && skel >= 2) {
                    int lm = ((i - 1) % 63) / 3, mm = (i - 1) % 3;
                    if (lm >= 1 && lm != 5 && lm != 9 && lm != 13 && lm != 17) {          // the fingers and the thumb (not the wrist or the knuckle line)
                        float rv = vel[i] - (mm == 0 ? pvx[hnd] : pvy[hnd]);
                        float st = dz(rv) * dlA * 0.8f;
                        dispDraw[i] += Math.max(-0.035f, Math.min(0.035f, st));
                    }
                }
            }
        }
        if (wristPin) { try { wristPinStep(r, now); } catch (Throwable ignored) { } }
        if (predict && r[0] >= 1) {
            // from the moment of the newest picture that was followed (or of the model's picture) to the moment this frame is shown
            float leadF = Math.max(0, Math.min(now - cam.flowT + 18, 90)) / 1000f, leadM = Math.max(0, Math.min(now - handT + 18, 140)) / 1000f;
            predMs = (fo ? leadF : leadM) * 1000f;
            for (int i = 1; i < r.length; i++) {
                if ((i - 1) % 3 == 2) continue;
                int hnd = (i - 1) / 63;
                disp[i] += dz(vel[i]) * ((hnd < 2 && foh[hnd]) ? leadF : leadM) * 0.9f;
            }
        } else predMs = 0;
    }

    /** the video picture, straight from the player's texture, in the top part of the window (the control bar is drawn over the rest) */
    private void drawVideo(Win w, NvVideo v, android.graphics.Bitmap bm) {
        if (v.st == null) {
            int[] t = new int[1];
            GLES20.glGenTextures(1, t, 0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, t[0]);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            v.glReady(new SurfaceTexture(t[0]), t[0]);
        }
        if (v.st == null) return;
        if (v.frameAvail) {
            v.frameAvail = false;
            try { v.st.updateTexImage(); v.st.getTransformMatrix(v.stm); } catch (Throwable ignored) { }
        }
        if (v.vw <= 0 || v.vh <= 0) return;
        float wa = (float) NvVideo.W / NvVideo.VH, va = (float) v.vw / v.vh;
        float fx = va > wa ? 1f : wa / va, fy = va > wa ? va / wa : 1f;
        float pw = w.widthM * w.scale * winZoom * w.animS;
        float hh = pw * bm.getHeight() / bm.getWidth() / 2f;
        float fr = (float) NvVideo.VH / bm.getHeight();
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glUseProgram(progVid);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, v.oes);
        GLES20.glUniform1i(ul(progVid, "tex"), 0);
        GLES20.glUniformMatrix4fv(ul(progVid, "mvp"), 1, false, w.mvp, 0);
        GLES20.glUniformMatrix4fv(ul(progVid, "stm"), 1, false, v.stm, 0);
        GLES20.glUniform2f(ul(progVid, "hs"), pw / 2f, hh * fr);
        GLES20.glUniform2f(ul(progVid, "off"), 0f, hh - hh * fr);
        GLES20.glUniform2f(ul(progVid, "fit"), fx, fy);
        drawQuad(progVid);
    }

    /** the camera picture, full screen; or (thru) only where the hand mask is, on top of what is already drawn (the real hand seen through the windows) */
    private void drawCamera(boolean thru) { drawCamera(thru ? 1 : 0); }
    private void drawCamera(int mode) {
        boolean thru = mode > 0;
        GLES20.glUseProgram(progCam);
        GLES20.glUniform1f(ul(progCam, "zs"), camScale);
        GLES20.glUniform1f(ul(progCam, "mkOn"), mode == 2 ? 2f : (mode == 1 ? 1f : 0f));
        GLES20.glUniform1i(ul(progCam, "mk"), 1);                // the mask sampler never shares unit 0 with the camera (two sampler types on one unit is an error)
        if (thru) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mode == 2 ? maskTex[0] : refTex[0]);
            GLES20.glUniform1i(ul(progCam, "mk"), 1);
            GLES20.glUniform2f(ul(progCam, "mpx"), 1f / maskW, 1f / maskH);
            GLES20.glUniform1f(ul(progCam, "mz"), camScale);
            if (mode == 1) { GLES20.glEnable(GLES20.GL_BLEND); GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA); } else GLES20.glDisable(GLES20.GL_BLEND);
        }
        float[] fr = frameRot, rn0 = rotView;
        boolean wp = reproj && fr != null && rn0 != null;
        if (wp) {
            for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) {
                float sum = 0f;
                for (int k = 0; k < 3; k++) sum += fr[k * 4 + i] * rn0[k * 4 + j];
                dm3[j * 3 + i] = sum;
            }
            GLES20.glUniformMatrix3fv(ul(progCam, "dm"), 1, false, dm3, 0);
            GLES20.glUniform2f(ul(progCam, "tn"), tanH, tanV);
        }
        GLES20.glUniform1f(ul(progCam, "wp"), wp ? 1f : 0f);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex[0]);
        GLES20.glUniform1i(ul(progCam, "tex"), 0);
        GLES20.glUniformMatrix4fv(ul(progCam, "stm"), 1, false, stm, 0);
        GLES20.glUniform1f(ul(progCam, "rf"), rot180 ? 1f : 0f);
        GLES20.glUniform2f(ul(progCam, "px"), 1f / Math.max(1, imgW), 1f / Math.max(1, imgH));
        {   // the learnt colour table (32 x 32 over Cb / Cr): a probability of "hand" for every colour
            byte[] lt = cam.lut; long ltT = cam.lutT;
            boolean lo = mode == 2 && lt != null && lt.length == 1024 && System.currentTimeMillis() - ltT < 3000;
            GLES20.glUniform1i(ul(progCam, "lut"), 2);
            GLES20.glUniform1f(ul(progCam, "geo"), (mode == 2 && skel != 4) ? 1f : 0f);
            GLES20.glUniform1f(ul(progCam, "so"), (mode == 2 && segDraw) ? (segLutUse != 0 ? 2f : 1f) : 0f);
            GLES20.glUniform1i(ul(progCam, "cl"), 3);
            GLES20.glUniform1f(ul(progCam, "tr"), segTr);
            GLES20.glUniform1f(ul(progCam, "ha"), handAlpha);
            {   float st = Math.min(1f, Math.max(0f, (handSpd - 0.10f) / 0.35f));   // a slow hand: deep inside the cut no colour check is needed (no holes); a fast one: every pixel is checked against the current colours
                GLES20.glUniform1f(ul(progCam, "dpt"), (mode == 2 && segDraw) ? 1f - st * st * (3f - 2f * st) : 0f); }
            if (mode == 2 && segDraw && segLutUse != 0) { GLES20.glActiveTexture(GLES20.GL_TEXTURE3); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, segLutUse); GLES20.glActiveTexture(GLES20.GL_TEXTURE0); }
            GLES20.glUniform1f(ul(progCam, "lutOn"), lo ? 1f : 0f);
            if (lo) {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE2);
                if (lutTex == 0) {
                    int[] t = new int[1]; GLES20.glGenTextures(1, t, 0); lutTex = t[0]; lutUp = 0;
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
                } else GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex);
                if (lutUp != ltT) {
                    GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
                    GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, 32, 32, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, java.nio.ByteBuffer.wrap(lt));
                    lutUp = ltT;
                }
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            }
        }
        { float[] sk = cam.skin; boolean ok = mode == 2 && sk != null && sk[2] > 0f && System.currentTimeMillis() - cam.skinT < 3000;
          GLES20.glUniform1f(ul(progCam, "smOn"), ok ? 1f : 0f);
          GLES20.glUniform1f(ul(progCam, "sy"), ok && sk.length > 5 ? sk[5] : 0.5f);
          boolean bo = ok && sk.length > 10 && sk[6] > 0.5f;
          GLES20.glUniform1f(ul(progCam, "sbOn"), bo ? 1f : 0f);
          GLES20.glUniform4f(ul(progCam, "sb"), bo ? sk[7] : 0f, bo ? sk[8] : 0f, bo ? sk[9] : 1f, bo ? sk[10] : 1f);
          GLES20.glUniform4f(ul(progCam, "sm"), ok ? sk[0] : 0f, ok ? sk[1] : 0f, ok ? sk[2] : 1f, ok ? sk[3] : 1f); }
        GLES20.glUniform1f(ul(progCam, "amt"), sharpen);
        GLES20.glUniform1f(ul(progCam, "lift"), lift);
        drawQuad(progCam);
        if (thru) { GLES20.glDisable(GLES20.GL_BLEND); GLES20.glActiveTexture(GLES20.GL_TEXTURE0); }
    }

    private void draw3D() {
        NvGameWorld wd = world3; Win ww = world3Win;
        if (wd == null || ww == null || !shown(ww) || cinema) return;
        try {
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glClear(GLES20.GL_DEPTH_BUFFER_BIT);
            if (wd.envActive()) {                                          // the room is swapped for the night scene
                float[] m = rotView;
                rm3[0] = m[0]; rm3[1] = m[1]; rm3[2] = m[2]; rm3[3] = m[4]; rm3[4] = m[5]; rm3[5] = m[6]; rm3[6] = m[8]; rm3[7] = m[9]; rm3[8] = m[10];
                GLES20.glUseProgram(progEnv);
                GLES20.glUniform2f(ul(progEnv, "tn"), tanH, tanV);
                GLES20.glUniformMatrix3fv(ul(progEnv, "rm"), 1, false, rm3, 0);
                GLES20.glUniform3f(ul(progEnv, "eo"), sux, suy, 1.15f);
                drawQuad(progEnv);
            }
            GLES20.glEnable(GLES20.GL_DEPTH_TEST);
            GLES20.glDepthFunc(GLES20.GL_LEQUAL);
            wd.drawWorld(mP, rotView, sux, suy, suz);
        } catch (Throwable ignored) { }
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
    }


    // ---- the title bar that floats under every window: back, name, more, bigger, smaller, close ----
    private static final int BAR_W = 900, BAR_H = 100, NBTN = 6;
    private static final float[] BAR_X = {56f, 770f, 640f, 570f, 842f, 500f};     // centres of the round buttons: 0 back, 1 more, 2 bigger (+), 3 smaller (-), 4 close, 5 keyboard
    public volatile java.util.function.Consumer<Win> onKeysBtn;                                            // the keyboard button of the bar (set by the activity)
    private Win barHovWin = null; private int barHovIdx = -1;
    private final float[] bg = new float[3], barMv = new float[16], barMvp = new float[16];

    private boolean barOn(Win w) { return shown(w) && w != menuWin && !w.noBar && !w.ghost && w.animA > 0.9f && !cinemaHidesBar(w); }
    private boolean cinemaHidesBar(Win w) { return w.c instanceof NvVideo; }

    /** width, height and how far down (metres, in the window's own plane) the bar is */
    private void barGeom(Win w, android.graphics.Bitmap bm) {
        float pw = w.widthM * w.scale * winZoom, ph = pw * bm.getHeight() / bm.getWidth();
        float dk = Math.max(1f, Math.min(5f, Math.max(0.3f, w.dist) / PANEL_D));                       // a window far away (or very big) gets a bar of the same size to the eye
        float bw = Math.max(0.62f * dk, Math.min(pw * 0.75f, 3.2f * dk)), bh = bw * BAR_H / BAR_W;     // grows with the window when it is made bigger           // always a big, easy bar, whatever the window's size
        bg[0] = bw; bg[1] = bh; bg[2] = -(ph / 2f + bh / 2f + 0.012f);                                  // stuck right under the window: one piece with it
    }

    private String barTitle(Win w) { try { return w.titleFn != null ? w.titleFn.get() : w.title; } catch (Throwable t) { return w.title; } }

    private void paintBar(Win w) {
        if (w.bbmp == null) w.bbmp = android.graphics.Bitmap.createBitmap(BAR_W, BAR_H, android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas cv = new android.graphics.Canvas(w.bbmp);
        cv.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR);
        android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        android.graphics.RectF pill = new android.graphics.RectF(2, 2, BAR_W - 2, BAR_H - 2);
        int ga = Math.min(255, NvUi.glass + 6);
        NvGlass.fill(cv, p, pill, (ga << 24) | 0x0F1628, pill.height() / 2f);
        NvGlass.ring(cv, p, pill, 0x33FFFFFF, 1.8f, pill.height() / 2f);
        float cy = BAR_H / 2f;
        for (int i = 0; i < NBTN; i++) {
            float cx = BAR_X[i], rr = 34f;
            boolean hot = w.barHov == i, dim = i == 0 && w.onBack == null;
            if (hot) NvGlass.fill(cv, p, new android.graphics.RectF(cx - rr, cy - rr, cx + rr, cy + rr), i == 4 ? 0xFFE5484D : 0x55FFFFFF, rr);
            cv.save(); cv.translate(cx, cy); cv.scale(1.35f, 1.35f); cv.translate(-cx, -cy);
            p.setShader(null); p.setStyle(android.graphics.Paint.Style.STROKE); p.setStrokeWidth(3.2f); p.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            p.setColor(dim ? 0x55FFFFFF : 0xFFFFFFFF);
            switch (i) {
                case 0: cv.drawLine(cx + 4, cy - 10, cx - 6, cy, p); cv.drawLine(cx - 6, cy, cx + 4, cy + 10, p); break;
                case 1: p.setStyle(android.graphics.Paint.Style.FILL); for (int k = -1; k <= 1; k++) cv.drawCircle(cx + k * 9, cy, 2.8f, p); break;
                case 2: cv.drawLine(cx - 9, cy, cx + 9, cy, p); cv.drawLine(cx, cy - 9, cx, cy + 9, p); break;
                case 20: cv.drawLine(cx - 9, cy - 3, cx - 9, cy - 9, p); cv.drawLine(cx - 9, cy - 9, cx - 3, cy - 9, p); cv.drawLine(cx + 9, cy + 3, cx + 9, cy + 9, p); cv.drawLine(cx + 9, cy + 9, cx + 3, cy + 9, p); cv.drawLine(cx + 9, cy - 3, cx + 9, cy - 9, p); cv.drawLine(cx + 9, cy - 9, cx + 3, cy - 9, p); cv.drawLine(cx - 9, cy + 3, cx - 9, cy + 9, p); cv.drawLine(cx - 9, cy + 9, cx - 3, cy + 9, p); break;
                case 3: cv.drawLine(cx - 9, cy, cx + 9, cy, p); break;
                case 5: { android.graphics.RectF kr = new android.graphics.RectF(cx - 11, cy - 7, cx + 11, cy + 7); cv.drawRoundRect(kr, 3, 3, p); p.setStyle(android.graphics.Paint.Style.FILL); for (int a = -1; a <= 1; a++) { cv.drawCircle(cx + a * 6, cy - 2.5f, 1.3f, p); cv.drawCircle(cx + a * 6, cy + 2f, 1.3f, p); } break; }
                default: cv.drawLine(cx - 8, cy - 8, cx + 8, cy + 8, p); cv.drawLine(cx + 8, cy - 8, cx - 8, cy + 8, p); break;
            }
            cv.restore();
            p.setStyle(android.graphics.Paint.Style.FILL);
        }
        String t = Tr.t(barTitle(w));
        NvGlass.font(p, true);
        p.setColor(0xFFFFFFFF); p.setTextAlign(android.graphics.Paint.Align.LEFT);
        float size = 36f, maxW = 340f;
        p.setTextSize(size);
        while (p.measureText(t) > maxW && size > 12) { size -= 1; p.setTextSize(size); }
        cv.drawText(t, 112f, cy + size * 0.35f, p);
        w.barDrawnHov = w.barHov; w.barDrawnTitle = barTitle(w);
    }

    private void drawBars() {
        for (Win w : wins) {
            if (!barOn(w)) continue;
            android.graphics.Bitmap bm = w.c.bitmap();
            if (bm == null) continue;
            w.barHov = (barHovWin == w) ? barHovIdx : -1;
            boolean fresh = w.btex == 0;
            if (fresh) {
                int[] t = new int[1];
                GLES20.glGenTextures(1, t, 0);
                w.btex = t[0];
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, w.btex);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            }
            String tt = barTitle(w);
            if (fresh || w.barHov != w.barDrawnHov || !tt.equals(w.barDrawnTitle)) {
                paintBar(w);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, w.btex);
                if (fresh) android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, w.bbmp, 0); else android.opengl.GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, w.bbmp);
            }
            barGeom(w, bm);
            android.opengl.Matrix.translateM(barMv, 0, w.mv, 0, 0f, bg[2], 0f);
            android.opengl.Matrix.multiplyMM(barMvp, 0, mP, 0, barMv, 0);
            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
            GLES20.glUseProgram(progPanel);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, w.btex);
            GLES20.glUniform1i(ul(progPanel, "tex"), 0);
            GLES20.glUniform1f(ul(progPanel, "al"), w.animA);
            GLES20.glUniformMatrix4fv(ul(progPanel, "mvp"), 1, false, barMvp, 0);
            GLES20.glUniform2f(ul(progPanel, "hs"), bg[0] / 2f, bg[1] / 2f);
            drawQuad(progPanel);
            GLES20.glDisable(GLES20.GL_BLEND);
        }
    }

    /** where the pointer is on the bar of this window: out = picture pixels of the bar; false = not on the bar */
    private boolean hitBar(Win w, float nx, float ny, float[] out) {
        if (!barOn(w)) return false;
        android.graphics.Bitmap bm = w.c.bitmap();
        if (bm == null) return false;
        float dx = nx * tanHc, dy = ny * tanVc, dz = -1f;
        float[] mInv = w.inv;
        float ox = mInv[12], oy = mInv[13], oz = mInv[14];
        float Dz = mInv[2] * dx + mInv[6] * dy + mInv[10] * dz;
        float Dx = mInv[0] * dx + mInv[4] * dy + mInv[8] * dz;
        float Dy = mInv[1] * dx + mInv[5] * dy + mInv[9] * dz;
        if (Math.abs(Dz) < 1e-5f) return false;
        float t = -oz / Dz;
        if (t <= 0) return false;
        float lx = ox + t * Dx, ly = oy + t * Dy;
        barGeom(w, bm);
        float u = lx / bg[0] + 0.5f, v = 0.5f - (ly - bg[2]) / bg[1];
        if (u < -0.03f || u > 1.03f || v < -0.35f || v > 1.35f) return false;
        out[0] = u * BAR_W; out[1] = v * BAR_H;
        return true;
    }

    /** v3.236: 1 left, 2 right, 3 top, 4 bottom side, 5 top-left, 6 top-right, 7 bottom-left, 8 bottom-right corner, 0 = the pointer is not on the outside rim of this window */
    private int edgeHit(Win w, float nx, float ny) {
        android.graphics.Bitmap bm = w.c.bitmap();
        if (bm == null || bm.getWidth() <= 0) return 0;
        float dx = nx * tanHc, dy = ny * tanVc, dz = -1f;
        float[] mInv = w.inv;
        float Dz = mInv[2] * dx + mInv[6] * dy + mInv[10] * dz;
        if (Math.abs(Dz) < 1e-5f) return 0;
        float t = -mInv[14] / Dz;
        if (t <= 0) return 0;
        float lx = mInv[12] + t * (mInv[0] * dx + mInv[4] * dy + mInv[8] * dz), ly = mInv[13] + t * (mInv[1] * dx + mInv[5] * dy + mInv[9] * dz);
        float pw = w.widthM * w.scale * winZoom, ph = pw * bm.getHeight() / bm.getWidth();
        float hw = pw / 2f, hh = ph / 2f, band = 0.10f * pw, bandS = 0.38f * pw, ovh = 0.16f * pw, rc = 0.11f * Math.min(pw, ph);   // v3.251: the left and right rims: a hit band almost 4 times wider than the top and bottom ones, and it runs on past the corners (the lit line does too)
        float ax = Math.abs(lx), ay = Math.abs(ly);
        if (ax > hw + bandS || ay > hh + ovh) return 0;
        if (ax <= hw && ay <= hh) return 0;                      // inside the picture: that is for what the window shows
        if (ax > hw + 0.05f * pw) return lx < 0f ? 1 : 2;        // clearly beside the window (even level with or above a corner): a side
        if (ay > hh + band) return 0;
        if (ax > hw - rc && ay > hh - rc) return ly > 0f ? (lx < 0f ? 5 : 6) : (lx < 0f ? 7 : 8);
        if (ax > hw) return lx < 0f ? 1 : 2;
        return ly > 0f ? 3 : 4;
    }

    // a point on a window (metres from its centre, x right, y up) -> the picture's pixels (centre = 0,0)
    private boolean edgePt(Win w, float lx, float ly, float[] out) {
        float[] in = {lx, ly, 0f, 1f}, v = new float[4];
        android.opengl.Matrix.multiplyMV(v, 0, w.mv, 0, in, 0);
        if (v[2] > -0.05f) return false;
        out[0] = v[0] / (-v[2]) / tanHc * sceneW / 2f * camScale;
        out[1] = v[1] / (-v[2]) / tanVc * sceneH / 2f * camScale;
        return true;
    }

    /** v3.253: while the page scrolls by itself: a short line where "zero" is, and a thin line from there to the pointer (brighter = faster) with an arrow head that shows the direction */
    private void drawScrollMark() {
        final Win w = scIndWin;
        if (w == null || !scrollOn) return;
        final float[] a = new float[2], b = new float[2];
        final float pw = w.widthM * w.scale * winZoom, u = sceneH / 720f;
        if (!edgePt(w, scLx - 0.06f * pw, scRefLy, a) || !edgePt(w, scLx + 0.06f * pw, scRefLy, b)) return;
        final float m = Math.abs(scAutoM);
        aaFade = 0.55f; aaBegin(); aaSeg(a[0], a[1], b[0], b[1], 2.2f * u); aaFlush(1f, 1f, 1f);
        if (m > 0.02f) {
            final float[] c = new float[2];
            if (edgePt(w, scLx, scRefLy, c)) {
                aaFade = 0.35f + 0.5f * m; aaBegin(); aaSeg(c[0], c[1], cnx * sceneW / 2f * camScale, cny * sceneH / 2f * camScale, 1.6f * u); aaFlush(0.55f, 0.9f, 1f);
            }
        }
        aaFade = 1f;
    }

    /** v3.236: the lit line along the rim the pointer is near: straight along a side, curved round a corner */
    private void drawEdgeGlow() {
        edgeAmt += (edgeTgt - edgeAmt) * 0.35f;
        final Win w = edgeShow;
        if (w == null) return;
        if (edgeAmt < 0.03f) { if (edgeTgt == 0f) edgeShow = null; return; }
        android.graphics.Bitmap bm = w.c.bitmap();
        if (bm == null || bm.getWidth() <= 0 || !shown(w)) return;
        final float pw = w.widthM * w.scale * winZoom, ph = pw * bm.getHeight() / bm.getWidth();
        final float hw = pw / 2f, hh = ph / 2f, g = 0.02f * pw, gS = 0.035f * pw, ins = 0.05f * pw, insS = -0.14f * pw, ra = 0.05f * pw;
        final java.util.ArrayList<float[]> pts = new java.util.ArrayList<>();
        final int k = edgeShowKind;
        if (k == 1 || k == 2) { float x = (k == 1 ? -1f : 1f) * (hw + gS); pts.add(new float[]{x, -hh + insS}); pts.add(new float[]{x, hh - insS}); }
        else if (k == 3 || k == 4) { float y = (k == 3 ? 1f : -1f) * (hh + g); pts.add(new float[]{-hw + ins, y}); pts.add(new float[]{hw - ins, y}); }
        else if (k >= 5) {
            final float sx = (k == 5 || k == 7) ? -1f : 1f, sy = (k == 5 || k == 6) ? 1f : -1f;
            final float R = g + ra;
            for (int i = 0; i <= 10; i++) {
                double a = Math.PI / 2.0 * i / 10.0;                                    // a quarter of a circle round the corner, centred on the corner itself
                pts.add(new float[]{sx * (hw + (float) Math.cos(a) * R), sy * (hh + (float) Math.sin(a) * R)});
            }
        }
        if (pts.size() < 2) return;
        final float[] a0 = new float[2], a1 = new float[2];
        final float u = sceneH / 540f, bright = dragEdgeKind > 0 && dragWin == w ? 1f : 0.85f;
        for (int pass = 0; pass < 2; pass++) {
            aaFade = (pass == 0 ? 0.25f : 0.95f * bright) * edgeAmt;
            aaBegin();
            for (int i = 0; i + 1 < pts.size(); i++) {
                if (!edgePt(w, pts.get(i)[0], pts.get(i)[1], a0) || !edgePt(w, pts.get(i + 1)[0], pts.get(i + 1)[1], a1)) continue;
                aaSeg(a0[0], a0[1], a1[0], a1[1], (pass == 0 ? (k == 1 || k == 2 ? 9f : 7f) : (k == 1 || k == 2 ? 2.8f : 2.2f)) * u);
            }
            if (pass == 0) aaFlush(0.75f, 0.9f, 1f); else aaFlush(1f, 1f, 1f);
        }
        aaFade = 1f;
    }

    /** v3.235: the pointer has gone off the window (a few pixels of room are allowed) */
    private boolean scrollOut(Win w) {
        android.graphics.Bitmap bm = w.c.bitmap();
        if (bm == null) return true;
        float[] q = new float[2];
        if (!hitWin(w, cnx, cny, q)) return true;
        float m = Math.max(bm.getWidth(), bm.getHeight()) * 0.02f;
        return q[0] < -m || q[1] < -m || q[0] > bm.getWidth() + m || q[1] > bm.getHeight() + m;
    }

    /** v3.235: an open hand, four fingers stretched, the thumb tucked across the palm (tip close to the roots of the middle / ring finger) */
    private boolean palmThumbIn(float[] r, float ar, float psize, boolean on) {
        if (psize < 1e-4f) return false;
        final float lim = on ? 1.25f : 1.45f;
        final float f8 = NvPoint.fold(r, 8, 5, ar), f12 = NvPoint.fold(r, 12, 9, ar), f16 = NvPoint.fold(r, 16, 13, ar), f20 = NvPoint.fold(r, 20, 17, ar);
        final float d9 = (float) Math.hypot((r[1 + 4 * 3] - r[1 + 9 * 3]) * ar, r[1 + 4 * 3 + 1] - r[1 + 9 * 3 + 1]) / psize;
        final float d13 = (float) Math.hypot((r[1 + 4 * 3] - r[1 + 13 * 3]) * ar, r[1 + 4 * 3 + 1] - r[1 + 13 * 3 + 1]) / psize;
        final float dm = Math.min(d9, d13);
        mnDbg = menuGest == 2 ? String.format(java.util.Locale.US, "เมนูแบมือ: ชี้ %.2f กลาง %.2f นาง %.2f ก้อย %.2f (ต้อง>%.2f) | โป้งห่างโคนนิ้ว %.2f (ต้อง<%.2f)", f8, f12, f16, f20, lim, dm, on ? 0.70f : 0.55f) : "";
        return f8 > lim && f12 > lim && f16 > lim && f20 > lim && dm < (on ? 0.70f : 0.55f);
    }

    /** v3.234: is the pointer near the bar under some window (a wider area than the bar itself; wider still once it is already near, so it does not flicker at the edge) */
    private boolean nearBarAt(float nx, float ny, boolean already) {
        final float um = already ? 0.35f : 0.12f, vTop = already ? -2.4f : -1.6f, vBot = already ? 2.8f : 2.0f;
        for (Win w : wins) {
            if (!barOn(w)) continue;
            android.graphics.Bitmap bm = w.c.bitmap();
            if (bm == null) continue;
            float dx = nx * tanHc, dy = ny * tanVc, dz = -1f;
            float[] mInv = w.inv;
            float ox = mInv[12], oy = mInv[13], oz = mInv[14];
            float Dz = mInv[2] * dx + mInv[6] * dy + mInv[10] * dz;
            float Dx = mInv[0] * dx + mInv[4] * dy + mInv[8] * dz;
            float Dy = mInv[1] * dx + mInv[5] * dy + mInv[9] * dz;
            if (Math.abs(Dz) < 1e-5f) continue;
            float t = -oz / Dz;
            if (t <= 0) continue;
            float lx = ox + t * Dx, ly = oy + t * Dy;
            barGeom(w, bm);
            float u = lx / bg[0] + 0.5f, v = 0.5f - (ly - bg[2]) / bg[1];
            if (u >= -um && u <= 1f + um && v >= vTop && v <= vBot) return true;
        }
        return false;
    }

    /** 0..5 = a round button, 6 = the empty part (grab to move the window), -1 = outside the pill */
    private int barRegion(float x, float y) {
        float cy = BAR_H / 2f;
        for (int i = 0; i < NBTN; i++) if (Math.hypot(x - BAR_X[i], y - cy) < 40f) return i;
        return (x >= 0 && x <= BAR_W && y >= -6 && y <= BAR_H + 6) ? 6 : -1;
    }

    private void barAct(Win w, int idx) {
        switch (idx) {
            case 0: if (w.onBack != null) try { w.onBack.run(); } catch (Throwable ignored) { } break;
            case 1: w.placeReq = true; w.newOpen = false; break;                                           // "more": bring it back in front of you
            case 2: w.scale = Math.min(3.0f, w.scale * 1.18f); w.wantScale = w.scale; break;               // bigger (+)
            case 3: w.scale = Math.max(0.35f, w.scale / 1.18f); w.wantScale = w.scale; break;              // smaller (-)
            case 5: { java.util.function.Consumer<Win> k = onKeysBtn; if (k != null) try { k.accept(w); } catch (Throwable ignored) { } break; }
            case 4: if (w.onClose != null) try { w.onClose.run(); } catch (Throwable ignored) { } else setVisible(w, false, 0f, 0f); break;
            default: break;
        }
    }

    private void drawWins() {
        for (Win w : wins) {
            if (!shown(w)) continue;
            android.graphics.Bitmap bm = w.c.bitmap();
            if (bm == null) continue;
            boolean d = w.c.takeDirty();
            if (w.tex == 0) {
                int[] t = new int[1];
                GLES20.glGenTextures(1, t, 0);
                w.tex = t[0];
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, w.tex);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
                w.c.markDirty();
                w.c.takeDirty();
                d = true;
            }
            if (d) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, w.tex);
                if (w.texW == bm.getWidth() && w.texH == bm.getHeight())
                    android.opengl.GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bm);   // same size: no new memory each time (smoother)
                else {
                    android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bm, 0);
                    w.texW = bm.getWidth(); w.texH = bm.getHeight();
                }
            }
            if (w.c instanceof NvVideo) drawVideo(w, (NvVideo) w.c, bm);
            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
            GLES20.glUseProgram(progPanel);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, w.tex);
            GLES20.glUniform1i(ul(progPanel, "tex"), 0);
            GLES20.glUniform1f(ul(progPanel, "al"), w.c instanceof NvVideo ? 1f : w.animA);
            GLES20.glUniformMatrix4fv(ul(progPanel, "mvp"), 1, false, w.mvp, 0);
            float pw = w.widthM * w.scale * winZoom * w.animS;
            GLES20.glUniform2f(ul(progPanel, "hs"), pw / 2f, pw * bm.getHeight() / bm.getWidth() / 2f);
            drawQuad(progPanel);
            GLES20.glDisable(GLES20.GL_BLEND);
        }
    }

    // finger pointer: index fingertip; pinch = thumb tip close to index tip (relative to hand size)
    private boolean pinching = false;
    private float pinchAmt = 0f, rippleX = 0f, rippleY = 0f;
    private float ratioF = 0f; private long ratioT = 0, onSince = 0, offSince = 0;     // the finger gap, eased; when a change of the pinch state started
    // v3.233 relative pinch (like YorkMR): with the pointer on something that can be clicked, the pinch also counts when the finger gap has CLOSED a little
    // (relShrink = the fraction it must close from where it was when the pointer arrived; 0 = off, only the fixed limits above). The fixed limits stay as they were.
    public volatile float relShrink = 0.30f;
    private long hovT = 0, relHold = 0, relUpT = 0, relLastT = 0; private float relBase = 0f, relMin = 0f, relBase0 = 0f; private boolean relOn = false;
    public volatile String relDbg = "";
    // v3.234: two fingers up together (index + middle, the other two folded) = scroll; and near the bar under a window the pointer sits between thumb and index
    public volatile boolean scrollPose = true, barAnchor = true;
    public volatile String scDbg = "", mnDbg = "";
    // v3.236: the rim of every window (like Quest 3): near it a line lights up; a straight edge = grab and move, a curved corner = pull to resize. Grab with a pinch or a fist.
    // v3.239: while the fingers close on a pinch the pointer stays where it was a moment before (and only follows the hand moving, measured at the point between thumb and index), so it does not sway off the target
    public volatile boolean pinchLatch = true;
    private boolean latchOn = false; private float latchCx = 0f, latchCy = 0f, latchMx = 0f, latchMy = 0f, cLagX = 0f, cLagY = 0f, lastRF = 1f; private long latchOpenT = 0;
    public volatile int edgeGrab = 1;                       // 0 off, 1 fist only (v3.246), 2 pinch or fist
    public volatile float winSize = 1.2f;                    // how big a window opens (1 = the old size; v3.238: 1.4 was a little too big)
    private Win edgeWin = null, edgeShow = null; private int edgeKind = 0, edgeShowKind = 0, dragEdgeKind = 0; private float edgeAmt = 0f, edgeTgt = 0f;
    private long edgeHovT = 0, fistSeenT = 0; private boolean fistGrabOn = false, dragMoveOnly = false;
    // v3.253: scroll like a middle mouse button: hold the two fingers and the page scrolls by itself; how far the hand is above / below the middle line decides how fast (near = slow, far = fast)
    public volatile int scrollAuto = 1;               // 0 follow the hand (the old way), 1 from the middle line of the window, 2 from the place where the scroll began
    public volatile float scrollSpd = 1.6f;           // top speed in window heights per second
    private float scRefY = -1f, scAutoM = 0f, scLx = 0f, scRefLy = 0f; private long scAutoT = 0; private Win scIndWin = null;
    private boolean scPoseRecent = false;       // v3.252: the two-finger pose was seen a moment ago (also after the scroll was lost by leaving the window): no new click or grab may start from it
    private boolean scrollOn = false, scRaw = false, scLost = false, barNear = false; private long scSince = 0, scRawT = 0; private Win scrollWin = null;
    private long popT = 0; private float popX = 0f, popY = 0f; private boolean popOk = false;
    private void holdPop(float nx, float ny, boolean ok) { popT = System.currentTimeMillis(); popX = nx; popY = ny; popOk = ok; }
    private long rippleT = 0;
    private long lastPinchT = 0, lostT = 0, mpSince = 0;
    private float sizeEma = 0, dnx = 0, dny = 0;
    // where the hand pointed in the last moments of a drag: when the fingers open to let go, the hand moves a little with them, and that used to drag the window along
    // (it slid on a little after it was put down). On let-go the window now goes to where the hand pointed just BEFORE the fingers started to open and stays there.
    private static final int DG_N = 32;
    private static final long DG_BACK_MS = 160L;
    private final float[] dgX = new float[DG_N], dgY = new float[DG_N];
    private final long[] dgT = new long[DG_N];
    private int dgI = 0, dgN = 0;
    private boolean dgFrozen = false;
    private float dgFx = 0f, dgFy = 0f;
    private boolean resizing = false, gripHot = false;
    private float rsD0 = 1f;
    private long dragT0 = 0;
    private boolean mpOn = false, mpLatched = false;
    private long mpT0 = 0, mpTapT = 0;
    private float mpProg = 0, mpNx = 0, mpNy = 0;

    // with two hands in view, one of them drives the pointer: the one that is pinching / poking, otherwise the one nearest to where the pointer was
    public volatile int mainHand = 0;                     // with two hands in view: 0 = the left hand drives the pointer, 1 = the right hand
    private volatile boolean resetLayoutReq = false;
    private long okT0 = 0; private float okProg = 0; private boolean okDone = false;
    private int selHand = 0, handBase = 0;
    private float selTx = 0, selTy = 0;
    private final float[] oneHand = new float[64];
    private float[] pickHand(float[] d) {
        int n = d.length > 0 ? (int) d[0] : 0;
        handBase = 0;
        if (n <= 1 || d.length < 1 + n * 63) { selHand = 0; return d; }
        float ar = (float) Math.max(1, imgW) / Math.max(1, imgH);
        int best = 0; float bestScore = 1e9f;
        if (palmMenu && n == 2) {                                      // the left hand carries the palm menu, so with two hands the right hand is always the pointer
            best = rot180 ? 0 : 1;                                    // (otherwise an open left palm would also be read as pinches / pokes of the pointer)
            selHand = best; handBase = best * 63;
            oneHand[0] = 1f;
            System.arraycopy(d, 1 + best * 63, oneHand, 1, 63);
            selTx = oneHand[25]; selTy = oneHand[26];
            return oneHand;
        }
        for (int i = 0; i < n; i++) {
            int b = 1 + i * 63;
            float tx = d[b + 24], ty = d[b + 25], ax = d[b + 12], ay = d[b + 13], kx = d[b + 36], ky = d[b + 37];
            float size = Math.max(1e-3f, (float) Math.hypot((d[b + 27] - d[b]) * ar, d[b + 28] - d[b + 1]));
            float rp = (float) Math.hypot((tx - ax) * ar, ty - ay) / size, rm = (float) Math.hypot((kx - ax) * ar, ky - ay) / size;
            boolean active = rp < 0.25f || rm < 0.25f;
            float score = (float) Math.hypot((tx - selTx) * ar, ty - selTy);
            if (active) score -= 10f;
            if (i == (n == 2 ? ((mainHand == 0) != rot180 ? 0 : 1) : i)) score -= 0.5f;     // the chosen main hand (hands are sorted left to right in the picture)
            if (i == selHand) score -= 0.08f;                          // a little loyalty to the hand already in use
            if (i == selHand && active) score -= 10f;                  // keep the hand that is in the middle of a gesture
            if (score < bestScore) { bestScore = score; best = i; }
        }
        selHand = best;
        handBase = best * 63;
        oneHand[0] = 1f;
        System.arraycopy(d, 1 + best * 63, oneHand, 1, 63);
        selTx = oneHand[25]; selTy = oneHand[26];
        return oneHand;
    }

    // ----- menu on the left palm (two hands): open the left hand with the palm to the camera and two round icons appear on it.
    // Poke one with the index finger of the other hand and hold it there for a moment: left icon = open / close the menu, right icon = put the screens back in front of you.
    public volatile boolean palmMenu = true;
    public volatile Runnable onPalmSettings;                  // the right icon: open / close the settings window (set by the activity)
    private long pmOpenT = 0, pmLostT = 0, pmHotT = 0;
    private float pmFade = 0f, pmDwell = 0f, pmAx = 0f, pmAy = 0f, pmBx = 0f, pmBy = 0f, pmR = 0f;
    private int pmHot = -1;
    private boolean pmLatch = false;

    private float spx(float[] d, int base, int k) { float hx = d[base + k * 3]; if (rot180) hx = 1f - hx; return (hx * 2f - 1f) * sceneW / 2f * camScale; }
    private float spy(float[] d, int base, int k) { float hy = d[base + k * 3 + 1]; if (rot180) hy = 1f - hy; return (1f - hy * 2f) * sceneH / 2f * camScale; }

    /** the 🤟 sign of the left hand (thumb, index and little finger out) held for a second switches 3D mode on / off; the ring over the hand shows the hold */
    private void ilyUpdate(long nowMs) {
        float[] d = dispDraw;
        int n = d != null && d.length >= 64 ? Math.min(2, (int) d[0]) : 0;
        int mask = 0;
        if (n >= 2 && d.length >= 127) mask = h3.gestureBoth ? 3 : (rot180 ? 2 : 1);      // two hands: the left one in the picture is the left hand (the other way round when the picture is turned)
        else if (n == 1) {
            float lf = cam.leftness(0);
            if (lf >= 0f && pmCal < 0f) lf = 1f - lf;
            mask = h3.gestureBoth || !(lf >= 0f && lf < 0.5f) ? 1 : 0;                      // a lone hand has to be a left one (the model's own guess)
        }
        float ar = (float) Math.max(1, imgW) / Math.max(1, imgH);
        ilyProg = h3.gestureStep(n > 0 ? d : null, mask, ar, nowMs);
        int ih = h3.ilyHand;
        if (ilyProg > 0f && ih >= 0 && d != null && d.length >= 1 + (ih + 1) * 63) {
            int b = 1 + ih * 63; float hx = d[b], hy = d[b + 1];
            if (rot180) { hx = 1f - hx; hy = 1f - hy; }
            ilyNx = hx * 2f - 1f; ilyNy = 1f - hy * 2f;
        }
    }

    private float pmCal = 0f;                                    // >0: the model's "left" label = the user's left hand (as assumed), <0: the other way round (learned whenever two hands are in view)
    private void palmMenu(long nowMs) {
        float[] d = dispDraw;                                    // what is drawn on the picture: the icon and the fingertip are lined up with what you see
        boolean two = palmMenu && d != null && d.length >= 64 && d[0] >= 1f && sceneW > 0;     // one hand is enough to SHOW the icons (the left palm); the other hand is only needed to poke
        boolean both = two && d.length >= 127 && d[0] >= 2f;
        boolean open = false, fin = false;
        float tx = 0f, ty = 0f;
        if (two) {
            int lh = both ? (rot180 ? 1 : 0) : 0, rh = 1 - lh;     // hands are ordered left to right in the picture (the other way round when the picture is turned); a lone hand is read as the left one
            int bL = 1 + lh * 63, bR = 1 + rh * 63;
            float ar = (float) Math.max(1, imgW) / Math.max(1, imgH);
            float wx = d[bL], wy = d[bL + 1];
            float size = (float) Math.hypot((d[bL + 27] - wx) * ar, d[bL + 28] - wy);
            boolean ext = size > 1e-3f;
            int[] tp = {8, 12, 16, 20}, pp = {6, 10, 14, 18};
            for (int q = 0; q < 4 && ext; q++) {
                float dt = (float) Math.hypot((d[bL + tp[q] * 3] - wx) * ar, d[bL + tp[q] * 3 + 1] - wy);
                float dp = (float) Math.hypot((d[bL + pp[q] * 3] - wx) * ar, d[bL + pp[q] * 3 + 1] - wy);
                if (!(dt > dp * 1.12f)) ext = false;              // all four fingers stretched out
            }
            // palm to the camera: for a left hand that shows the palm, the index knuckle -> pinky knuckle turn is one way round (the back of the hand: the other way)
            float v1x = (d[bL + 15] - wx) * ar, v1y = d[bL + 16] - wy, v2x = (d[bL + 51] - wx) * ar, v2y = d[bL + 52] - wy;
            boolean facing = (v1x * v2y - v1y * v2x) > 0.10f * size * size;      // (on the phone the palm side gave the opposite sign to the first guess)
            if (both) {                                                  // two hands in view: the left one in the picture IS the left hand, so this shows which way the model's left/right labels run on this phone
                float l0 = cam.leftness(0), l1 = cam.leftness(1);
                if (l0 >= 0f && l1 >= 0f && Math.abs(l0 - l1) > 0.3f) pmCal += ((l0 > l1 ? 1f : -1f) - pmCal) * 0.25f;
            }
            if (!both) { float lf = cam.leftness(0); if (lf >= 0f && pmCal < 0f) lf = 1f - lf; if (lf >= 0f && lf < 0.5f) facing = false; }      // a lone hand has to be the user's LEFT one (the model's own guess), so a right hand coming in with its back to the camera shows nothing
            open = ext && facing;
            // where the icons go: on the palm, next to each other across it (index side / little finger side), so they stay on the right sides when the hand turns
            float x0 = spx(d, bL, 0), y0 = spy(d, bL, 0), x9 = spx(d, bL, 9), y9 = spy(d, bL, 9);
            float L = (float) Math.hypot(x9 - x0, y9 - y0);
            float sxv = spx(d, bL, 5) - spx(d, bL, 17), syv = spy(d, bL, 5) - spy(d, bL, 17);
            float sl = (float) Math.hypot(sxv, syv);
            if (L > 1f && sl > 1f) {
                sxv /= sl; syv /= sl;
                float cx = x0 + (x9 - x0) * 0.52f, cy = y0 + (y9 - y0) * 0.52f, off = 0.25f * L;
                float u = sceneH / 540f;
                pmAx = cx + sxv * off; pmAy = cy + syv * off;
                pmBx = cx - sxv * off; pmBy = cy - syv * off;
                pmR = Math.max(11f * u, Math.min(42f * u, 0.18f * L));
            } else open = false;
            // the finger of the other hand: its index tip, with the finger stretched
            if (both) {
            float rwx = d[bR], rwy = d[bR + 1];
            float d8 = (float) Math.hypot((d[bR + 24] - rwx) * ar, d[bR + 25] - rwy), d6 = (float) Math.hypot((d[bR + 18] - rwx) * ar, d[bR + 19] - rwy);
            fin = d8 > d6 * 1.1f;
            tx = spx(d, bR, 8); ty = spy(d, bR, 8);
            }
        }
        if (open) { pmLostT = 0; if (pmOpenT == 0) pmOpenT = nowMs; }
        else { if (pmLostT == 0) pmLostT = nowMs; if (nowMs - pmLostT > 150) pmOpenT = 0; }
        boolean show = open && pmOpenT != 0 && nowMs - pmOpenT > 300;       // the palm has to stay open for a moment
        pmFade += ((show ? 1f : 0f) - pmFade) * (show ? 0.25f : 0.35f);
        if (pmFade < 0.02f && !show) pmFade = 0f;
        int hot = -1;
        if (show && fin) {
            float dA = (float) Math.hypot(tx - pmAx, ty - pmAy), dB = (float) Math.hypot(tx - pmBx, ty - pmBy);
            if (dA < pmR * 1.25f && dA <= dB) hot = 0; else if (dB < pmR * 1.25f) hot = 1;
        }
        if (hot != pmHot) { pmHot = hot; pmHotT = nowMs; if (hot < 0) pmLatch = false; }
        pmDwell = (hot >= 0 && !pmLatch) ? Math.min(1f, (nowMs - pmHotT) / 380f) : 0f;
        if (hot >= 0 && !pmLatch && pmDwell >= 1f) {
            pmLatch = true;                                                // once per visit: take the finger away to use it again
            float kx = sceneW / 2f * camScale, ky = sceneH / 2f * camScale;
            if (hot == 0) { holdPop(pmAx / kx, pmAy / ky, false); toggleMenuGL(); }
            else { holdPop(pmBx / kx, pmBy / ky, false); Runnable rs = onPalmSettings; if (rs != null) { try { rs.run(); } catch (Throwable ignored) { } } }
        }
    }

    private void drawPalmMenu() {
        if (pmFade < 0.02f) return;
        float u = sceneH / 540f, a = pmFade;
        for (int i = 0; i < 2; i++) {
            float x = i == 0 ? pmAx : pmBx, y = i == 0 ? pmAy : pmBy;
            boolean hot = pmHot == i;
            float rr = pmR * (hot ? 1.12f : 1f);
            float cr = i == 0 ? 0.62f : 1f, cg = i == 0 ? 0.82f : 0.78f, cb = i == 0 ? 1f : 0.35f;
            aaFade = 0.50f * a; aaBegin(); aaSeg(x, y, x, y, rr + 1.5f * u); aaFlush(1f, 1f, 1f);          // rim
            aaFade = 0.88f * a; aaBegin(); aaSeg(x, y, x, y, rr); aaFlush(0.09f, 0.10f, 0.14f);            // dark glass
            if (pmDwell > 0f && hot) { aaFade = a; aaBegin(); aaArc(x, y, rr * 0.80f, 0f, pmDwell, 2.6f * u); aaFlush(cr, cg, cb); }
            else { aaFade = 0.22f * a; aaBegin(); aaArc(x, y, rr * 0.80f, 0f, 1f, 1.8f * u); aaFlush(1f, 1f, 1f); }
            aaFade = a;
            aaBegin();
            if (i == 0) {                                                    // menu: four dots (a little grid of apps)
                float g = rr * 0.26f;
                for (int sx = -1; sx <= 1; sx += 2) for (int sy = -1; sy <= 1; sy += 2) aaSeg(x + sx * g, y + sy * g, x + sx * g, y + sy * g, rr * 0.12f);
            } else {                                                         // settings: a gear (a ring with eight teeth)
                aaArc(x, y, rr * 0.30f, 0f, 1f, 2.2f * u);
                for (int q = 0; q < 8; q++) {
                    float an = q * 0.7853982f, c = (float) Math.cos(an), sn = (float) Math.sin(an);
                    aaSeg(x + c * rr * 0.42f, y + sn * rr * 0.42f, x + c * rr * 0.56f, y + sn * rr * 0.56f, 2.6f * u);
                }
            }
            aaFlush(cr, cg, cb);
        }
        aaFade = 1f;
    }

    private boolean gameUp() {
        for (Win w : wins) if (w.game && shown(w)) return true;
        return false;
    }

    private void cursor() {
        palmMenu(System.currentTimeMillis());
        float[] r = pickHand(disp);
        long nowMs = System.currentTimeMillis();
        {                                                                // all the hands (one or two) for the 3D game, every frame; null when none is seen
            NvGameWorld wg = world3; Win wgw = world3Win;
            if (wg != null && wgw != null && shown(wgw)) {
                float[] dd = disp;
                wg.hands(dd != null && dd.length >= 64 && dd[0] >= 1f ? dd : null, (float) Math.max(1, imgW) / Math.max(1, imgH), tanHc, tanVc, rot180, nowMs);
            }
        }
        boolean hand = r.length >= 64 && r[0] >= 1;
        if (!hand) {
            pinchAmt *= 0.6f;
            curOk = false; pkOn = false; pkProg = 0; pt.reset();
            mpOn = false; mpSince = 0; mpProg = 0; mpLatched = false; ptDbg = "";
            if (lostT == 0) lostT = nowMs;
            // a short loss of the hand (detection blink) must not drop a grabbed window
            if (!(dragWin != null && nowMs - lostT < 700)) { pinching = false; prevPinch = false; endDrag(); }
            for (Win w : wins) if (shown(w)) { w.c.update(false, 0, 0, false); w.c.scroll(false, false, 0f, 0f); }
            scrollOn = false; scRaw = false; scSince = 0; scrollWin = null; barNear = false; edgeWin = null; edgeKind = 0; edgeTgt = 0f; fistGrabOn = false; latchOn = false;
            { NvGameWorld wd = world3; if (wd != null) wd.pointer(false, 0f, 0f, 0f, nowMs); }
            return;
        }
        lostT = 0;
        float ar = (float) Math.max(1, imgW) / Math.max(1, imgH);
        float tx = r[1 + 8 * 3], ty = r[1 + 8 * 3 + 1];
        float ax = r[1 + 4 * 3], ay = r[1 + 4 * 3 + 1];
        float kx = r[1 + 12 * 3], ky = r[1 + 12 * 3 + 1];
        float wx = r[1], wy = r[2], mx = r[1 + 9 * 3], my = r[1 + 9 * 3 + 1];
        float size = (float) Math.hypot((mx - wx) * ar, my - wy);
        sizeEma = sizeEma <= 0f ? size : sizeEma + (size - sizeEma) * (dragWin != null ? 0.35f : 0.15f);
        // while moving a window the pointer is the middle of the knuckles: it stays steady when the fingers pinch
        float kxn = (r[1 + 5 * 3] + r[1 + 9 * 3] + r[1 + 13 * 3]) / 3f, kyn = (r[1 + 5 * 3 + 1] + r[1 + 9 * 3 + 1] + r[1 + 13 * 3 + 1]) / 3f;
        if (rot180) { kxn = 1f - kxn; kyn = 1f - kyn; }
        float tnx = kxn * 2f - 1f, tny = 1f - kyn * 2f;
        float d = (float) Math.hypot((tx - ax) * ar, ty - ay);
        // the hand size the finger gap is compared with: the length of the palm, but when the hand points at the camera that gets short, so the palm width counts too
        float palmW = (float) Math.hypot((r[1 + 5 * 3] - r[1 + 17 * 3]) * ar, r[1 + 5 * 3 + 1] - r[1 + 17 * 3 + 1]);
        float psize = Math.max(size, 1.15f * palmW);
        float ratio = psize > 1e-4f ? d / psize : 9f;
        float dm = (float) Math.hypot((kx - ax) * ar, ky - ay);
        float ratioM = psize > 1e-4f ? dm / psize : 9f;
        // the gap is eased a little (one noisy look must not flip the pinch), and a change of state has to hold for a moment:
        // closing: below 0.12 at once, below 0.18 for 30 ms; opening: above 0.45 at once, above 0.31 for 50 ms
        ratioF = ratioF <= 0f || nowMs - ratioT > 300 ? ratio : ratioF + (ratio - ratioF) * 0.6f;
        ratioT = nowMs;
        // v3.250: a hand that is being waved (the palm turning fast about the wrist, or the fingertip fast across the picture) looks to the model like fingers closing, and gave clicks nobody meant.
        //         While it sways, no NEW click is started (a click that is already held is not touched); it must be calm for 150 ms.
        {
            float pax = (r[1 + 9 * 3] - r[1]) * ar, pay = r[1 + 9 * 3 + 1] - r[2];
            float pang = (float) Math.atan2(pay, pax);
            float dtS = Math.max(0.005f, Math.min(0.2f, (nowMs - swLastT) / 1000f));
            float dA = pang - swAng;
            while (dA > Math.PI) dA -= 2f * (float) Math.PI;
            while (dA < -Math.PI) dA += 2f * (float) Math.PI;
            if (swLastT == 0 || nowMs - swLastT > 300) dA = 0f;
            swRate += (Math.abs(dA) / dtS - swRate) * 0.3f;
            swAng = pang; swLastT = nowMs;
            if (swRate > swayRate || handSpd > swaySpd) swayT = nowMs;
            swDbg = swayGate ? String.format(java.util.Locale.US, "โบกมือ: หมุน %.1f/%.1f rad/s ปลายนิ้ว %.1f/%.1f %s", swRate, swayRate, handSpd, swaySpd, nowMs - swayT < 150 ? "→ กันคลิก" : "") : "";
        }
        final boolean swaying = (swayGate && nowMs - swayT < 150) || scPoseRecent;
        // v3.233: the pointer has been on something clickable a moment ago (set further down, each picture), and the hand is not in the pointing pose (that one has its own click)
        final boolean relHov = relShrink > 0.01f && nowMs - hovT < 200 && dragWin == null && !(pointMode > 0 && pt.pose) && !scRaw;
        final float relDt = relLastT == 0 ? 0.03f : Math.max(0.001f, Math.min(0.2f, (nowMs - relLastT) / 1000f));
        relLastT = nowMs;
        if (!relHov && !pinching) { relBase = 0f; relHold = 0; }
        if (!pinching) {
            offSince = 0;
            relOn = false;
            if (ratioF < 0.18f && !swaying) { pinching = true; onSince = 0; }
            else if (ratioF < 0.28f && !swaying) { if (onSince == 0) onSince = nowMs; else if (nowMs - onSince >= 30) { pinching = true; onSince = 0; } }
            else onSince = 0;
            if (relHov) {
                // the start: the widest the gap has been since the pointer arrived (it slowly forgets, so an old wide look does not stay for ever)
                relBase = Math.min(0.9f, Math.max(ratioF, relBase - relDt * 0.06f));
                final float drop = relBase - ratioF;
                if (!pinching && !swaying && relBase >= 0.26f && drop >= 0.07f && drop >= relBase * relShrink && nowMs - relUpT > 300) {
                    if (relHold == 0) relHold = nowMs;
                    else if (nowMs - relHold >= 40) { pinching = true; relOn = true; relMin = ratioF; relBase0 = relBase; relHold = 0; }
                } else relHold = 0;
                relDbg = String.format(java.util.Locale.US, "จีบใหม่: เริ่ม %.2f ตอนนี้ %.2f หด %.0f%%/%.0f%%", relBase, ratioF, relBase > 0.01f ? drop / relBase * 100f : 0f, relShrink * 100f);
            } else relDbg = relShrink > 0.01f ? "จีบใหม่: รอเคอร์เซอร์ถึงปุ่ม" : "";
        } else {
            onSince = 0;
            // a window that is being carried is held until the fingers are clearly opened (it is an object in the hand: one bad look must not drop it)
            final boolean carry = dragWin != null;
            if (relOn && !carry) {
                // a pinch that began as a small close: it ends when the gap has opened again about half-way back to where it started
                relMin = Math.min(relMin, ratioF);
                final float thr = Math.min(0.50f, relMin + Math.max(0.05f, (relBase0 - relMin) * 0.5f));
                if (ratioF > thr) { if (offSince == 0) offSince = nowMs; else if (nowMs - offSince >= 50) { pinching = false; offSince = 0; relOn = false; relUpT = nowMs; relBase = ratioF; } }
                else offSince = 0;
            } else if (ratioF > (carry ? 0.62f : 0.50f)) { pinching = false; offSince = 0; relOn = false; relUpT = nowMs; relBase = ratioF; }
            else if (ratioF > (carry ? 0.46f : 0.38f)) { if (offSince == 0) offSince = nowMs; else if (nowMs - offSince >= (carry ? 120 : 50)) { pinching = false; offSince = 0; relOn = false; relUpT = nowMs; relBase = ratioF; } }
            else offSince = 0;
        }
        if (menuGest == 0 && !prevPinch && dragWin == null && NvPoint.isFist(r, ar, 1.05f)) pinching = false;      // a tight fist is not a pinch (it only came from the thumb lying on the index finger)
        {   // v3.236: a fist also grabs the rim of a window (while the pointer is on it, or while a window that was taken by its rim is carried)
            // (easy to hold: a loosely curled hand counts, and a fist that flickers for a moment does not drop the window)
            final boolean fistG = edgeGrab >= 1 && !scRaw && !scPoseRecent && !mpOn && NvPoint.isFist(r, ar, fistGrabOn ? 1.7f : 1.4f);
            if (fistG) fistSeenT = nowMs;
            if (!pinching && fistG && (nowMs - edgeHovT < 400 || (dragWin != null && dragEdgeKind > 0))) { pinching = true; fistGrabOn = true; }
            else if (!pinching && dragMoveOnly && dragWin != null && nowMs - fistSeenT < 200) pinching = true;
            else if (!fistG && !(dragMoveOnly && dragWin != null)) fistGrabOn = false;
        }
        if (pinching) lastPinchT = nowMs;
        {   // v3.234: two fingers up together = scroll (held for a moment; a short blink of the hand does not end it)
            final float f8 = NvPoint.fold(r, 8, 5, ar), f12 = NvPoint.fold(r, 12, 9, ar), f16 = NvPoint.fold(r, 16, 13, ar), f20 = NvPoint.fold(r, 20, 17, ar);
            final float gap2 = psize > 1e-4f ? (float) Math.hypot((r[1 + 12 * 3] - r[1 + 8 * 3]) * ar, r[1 + 12 * 3 + 1] - r[1 + 8 * 3 + 1]) / psize : 9f;
            final boolean raw = scrollPose && !pinching && !prevPinch && dragWin == null && !mpOn && !gameUp() && pmFade < 0.05f
                    && f8 > 1.4f && f12 > 1.4f && f16 < 1.2f && f20 < 1.2f && gap2 < 0.45f;
            if (raw) { scRawT = nowMs; if (scSince == 0) scSince = nowMs; } else if (nowMs - scRawT > 250) { scSince = 0; scLost = false; }          // the pose must be let go of before a lost scroll can begin again (no ghost scrolling)
            scPoseRecent = nowMs - scRawT < 300 && scRawT != 0;
            final boolean was = scrollOn;
            scrollOn = !scLost && scSince != 0 && nowMs - scSince >= 150 && nowMs - scRawT <= 200;
            scRaw = (raw && !scLost) || scrollOn;
            if (scrollOn && !was) { rippleT = nowMs; rippleX = cnx; rippleY = cny; }
            scDbg = !scrollPose ? "" : String.format(java.util.Locale.US, "เลื่อน 2 นิ้ว: %s | ชี้ %.2f กลาง %.2f (ต้อง>1.4) นาง %.2f ก้อย %.2f (ต้อง<1.2) ห่างปลายนิ้ว %.2f (ต้อง<0.45)", scrollOn ? "กำลังเลื่อน" : raw ? "ตั้งท่า…" : scLost ? "หลุดหน้าต่าง: ปล่อยท่าแล้วทำใหม่" : "ไม่", f8, f12, f16, f20, gap2);
        }
        // how closed the fingers are (0..1), eased: the pointer ring tightens as the fingers close; a ripple goes out when the pinch lands
        float pinchTarget = (pinching || scrollOn) ? 1f : Math.max(0f, Math.min(0.85f, (0.36f - ratioF) / (0.36f - 0.17f)));
        pinchAmt += (pinchTarget - pinchAmt) * 0.35f;
        if (pinching && !prevPinch) { rippleT = nowMs; rippleX = cnx; rippleY = cny; }

        // point to select (NvPoint): the index finger out and the other fingers folded; what counts as the click is set in the Hands settings
        // (just stretch / light push / firm push). It looks like poking a button, but nothing is touched: it is a pose. Pinching stays the way to grab and drag.
        if (vel.length > handBase + 27) handSpd = (float) Math.hypot(vel[1 + handBase + 8 * 3], vel[1 + handBase + 8 * 3 + 1]);    // how fast the fingertip crosses the picture (picture widths per second)
        final boolean ptActive = pointMode > 0 && !gameUp() && pmFade < 0.05f;      // (not while a game is up, or the palm menu is shown: poking its icons is not a click on a window)
        pt.level = Math.max(0, pointMode - 1); pt.grip = pointGrip;
        boolean ptClick = false;
        if (ptActive) ptClick = pt.update(r, ar, nowMs, size, psize, ratio, ratioM, swaying ? 9f : handSpd, pinching); else pt.reset();
        pkOn = pt.press; pkProg = pt.prog;
        if (ptActive && nowMs - ptDbgT > 250) { ptDbgT = nowMs; ptDbg = pt.dbg(); } else if (!ptActive) ptDbg = "";
        final boolean ptPose = ptActive && pt.pose;
        if (pinching || pkOn || ptPose) actMs = nowMs;
        final boolean press = pinching || pkOn;
        if (ptClick) { rippleT = nowMs; rippleX = cnx; rippleY = cny; }

        // thumb + middle finger held together for a moment: show / hide the menu
        boolean mpPrev = mpOn;
        // with two hands the pointing pose (index out, thumb on the middle finger) IS this gesture, so poking a palm icon opened the menu first: it is off while the palm menu is in use
        boolean mpBlock = (palmMenu && disp != null && disp.length > 0 && disp[0] >= 2f) || gameUp();
        final boolean fistNow = NvPoint.isFist(r, ar, mpOn ? 1.45f : 1.25f);
        if (ptClick) lastPtClickT = nowMs;
        if (menuGest == 0) {                                                // hold a fist in front of the camera (not while pushing it forward to click)
            mpOn = !mpBlock && fistNow && handSpd < 0.5f && !(ptActive && pt.prog > 0.3f) && nowMs - lastPtClickT > 900;
        } else if (menuGest == 2) {                                         // v3.235: hold an open hand, thumb tucked across the palm, in front of the camera
            mpOn = !mpBlock && !scRaw && !pinching && palmThumbIn(r, ar, psize, mpOn) && handSpd < 0.5f && !(ptActive && pt.prog > 0.3f) && nowMs - lastPtClickT > 900;
        } else {                                                           // thumb + middle finger (the middle finger must be stretched out: a fist, or a pointing hand with the thumb resting on the folded middle finger, must not open the menu)
            mpOn = !mpBlock && (mpOn ? (ratioM < 0.32f && NvPoint.middleOut(r, ar, 1.1f)) : (ratioM < 0.20f && ratio > 0.35f && NvPoint.middleOut(r, ar, 1.2f)));
        }
        if (mpOn && !mpPrev) mpT0 = nowMs;
        if (menuGest == 1 && !mpOn && mpPrev && !mpLatched && nowMs - mpT0 < 500) {        // a quick tap; two quick taps = put the screens back in front of you
            if (nowMs - mpTapT < 1000) { recenter = true; mpTapT = 0; } else mpTapT = nowMs;
        }
        if (mpOn && !mpLatched) {
            if (mpSince == 0) mpSince = nowMs;
            mpProg = Math.min(1f, (nowMs - mpSince) / 700f);
            if (mpProg >= 1f) { holdPop(mpNx, mpNy, false); toggleMenuGL(); mpLatched = true; mpProg = 0; }
        } else if (!mpOn) { mpSince = 0; mpProg = 0; mpLatched = false; }
        float mhx = (kx + ax) * 0.5f, mhy = (ky + ay) * 0.5f;
        if (rot180) { mhx = 1f - mhx; mhy = 1f - mhy; }
        mpNx = mhx * 2f - 1f; mpNy = 1f - mhy * 2f;
        if (menuGest != 1) { mpNx = tnx; mpNy = tny; }                  // (the fist / open hand: the ring is shown on the knuckles)

        // where the pointer sits: 0 between thumb tip and index tip (closing the fingers does not push it off the target), 1 on the index tip itself,
        // 2 on the index tip worked out from the finger's JOINTS: the direction of the knuckle -> next joint (steadier than the tip, which shakes) and a smoothed finger length;
        // while the fingers close the length is kept, so the bending finger does not drag the pointer away from what was aimed at
        final boolean idxOutNow = NvPoint.fold(r, 8, 5, ar) > 1.3f;
        barNear = barAnchor && curOk && !scRaw && dragWin == null && nearBarAt(cnx, cny, barNear);       // v3.234: close to the bar under a window: the pointer sits between thumb and index (it stays put when the fingers close on a button)
        final int anc = (barNear && !(ptPose && idxOutNow)) ? 0 : ((curAnchor == 0 && ptPose && idxOutNow) ? 2 : curAnchor);
        float hx, hy;
        if (anc == 0) { hx = (tx + ax) * 0.5f; hy = (ty + ay) * 0.5f; }
        else if (anc == 1) { hx = tx; hy = ty; }
        else if (anc == 3) {                                                                // the real fingertip, found in the cut-out of the camera's pixels (NvTipPix), fixes the model's tip
            float fx = 0f, fy = 0f; boolean fok = false;
            NvCam.SegOut[] so = cam.segs;
            if (so != null && idxOutNow && !pinching && ratioF > 0.30f) {
                NvCam.SegOut bo = null; float bd = 0.15f;
                for (NvCam.SegOut o : so) {
                    if (o == null || o.lm == null || !o.tipOk || o.W <= 0 || o.H <= 0 || nowMs - o.t > 700) continue;
                    float dd2 = (float) Math.hypot(o.lm[0] / o.W - r[1], o.lm[1] / o.H - r[2]);
                    if (dd2 < bd) { bd = dd2; bo = o; }
                }
                if (bo != null) { fx = bo.tipDx; fy = bo.tipDy; fok = true; }
            }
            if (fok) { tfx += (fx - tfx) * 0.25f; tfy += (fy - tfy) * 0.25f; }
            else if (!pinching && ratioF > 0.30f) { tfx *= 0.9f; tfy *= 0.9f; }              // (while pinching the last fix is kept: the fingers meet there and the cut cannot tell the index from the thumb)
            hx = tx + tfx; hy = ty + tfy;
        }
        else {
            float bx = r[1 + 5 * 3] * ar, by = r[1 + 5 * 3 + 1];                           // the knuckle (first joint of the index finger)
            float px = r[1 + 6 * 3] * ar, py = r[1 + 6 * 3 + 1], qx = r[1 + 7 * 3] * ar, qy = r[1 + 7 * 3 + 1];
            float vx = (px - bx) * 0.4f + (qx - bx) * 0.6f, vy = (py - by) * 0.4f + (qy - by) * 0.6f;
            float vl = (float) Math.hypot(vx, vy);
            float lcur = (float) Math.hypot(tx * ar - bx, ty - by);
            float ux1 = px - bx, uy1 = py - by, ux2 = tx * ar - qx, uy2 = ty - qy;
            float n1 = (float) Math.hypot(ux1, uy1) * (float) Math.hypot(ux2, uy2);
            boolean straight = n1 > 1e-8f && (ux1 * ux2 + uy1 * uy2) / n1 > 0.93f;
            if (straight && pinchAmt < 0.2f && psize > 1e-4f) idxLr = Math.max(0.5f, Math.min(1.4f, idxLr + (lcur / psize - idxLr) * 0.05f));   // how long the finger is (compared with the hand): learnt while it is straight
            float len = lcur + (idxLr * psize - lcur) * Math.min(1f, pinchAmt * 1.2f);
            idxLf = idxLf <= 0f || nowMs - idxLfT > 300 ? len : idxLf + (len - idxLf) * 0.4f;
            idxLfT = nowMs;
            if (vl > 1e-6f && psize > 1e-4f) { hx = (bx + vx / vl * idxLf) / ar; hy = by + vy / vl * idxLf; }
            else { hx = tx; hy = ty; }
        }
        if (scRaw) { hx = (tx + kx) * 0.5f; hy = (ty + ky) * 0.5f; }                      // scrolling: the pointer is between the two raised fingertips
        if (rot180) { hx = 1f - hx; hy = 1f - hy; }
        float nx = hx * 2f - 1f, ny = 1f - hy * 2f;
        {   // v3.239: pinch latch
            final float mhx0 = (tx + ax) * 0.5f, mhy0 = (ty + ay) * 0.5f;
            final float mnx = (rot180 ? 1f - mhx0 : mhx0) * 2f - 1f, mny = 1f - (rot180 ? 1f - mhy0 : mhy0) * 2f;
            final boolean eligible = pinchLatch && anc != 0 && curOk && !scRaw && !(pointMode > 0 && pt.pose);
            final boolean closing = ratioF < 0.60f && ratioF < lastRF - 0.004f;
            if (!latchOn) {
                if (eligible && ratioF < 0.60f && (closing || pinching)) { latchOn = true; latchCx = cLagX; latchCy = cLagY; latchMx = mnx; latchMy = mny; latchOpenT = 0; }
            } else if (!eligible) latchOn = false;
            else if (!pinching && ratioF > 0.62f) { if (latchOpenT == 0) latchOpenT = nowMs; else if (nowMs - latchOpenT > 120) latchOn = false; }
            else latchOpenT = 0;
            lastRF = ratioF;
            if (latchOn) { nx = latchCx + (mnx - latchMx); ny = latchCy + (mny - latchMy); }
        }
        boolean hold = false;                                                  // (the pointer is never locked: it always follows the fingertip)
        if (!curOk) { cnx = nx; cny = ny; } else if (!hold) {
            // adaptive follow: a slow, shaky fingertip is calmed down, a quick one is followed almost exactly (sticks to the hand)
            float sp = (float) Math.hypot(nx - cnx, ny - cny);
            float al = Math.max(0.40f, Math.min(0.95f, 0.40f + sp * 9f));      // the points are already steadied at the source, so this only needs to calm the last bit
            cnx += (nx - cnx) * al; cny += (ny - cny) * al;
        }
        if (!curOk || !latchOn) { cLagX += (cnx - cLagX) * (curOk ? 0.25f : 1f); cLagY += (cny - cLagY) * (curOk ? 0.25f : 1f); }        // where the pointer was a little while ago (what the latch holds)
        curOk = true;
        if (dragWin != null) {
            dgT[dgI] = nowMs; dgX[dgI] = tnx; dgY[dgI] = tny; dgI = (dgI + 1) % DG_N; if (dgN < DG_N) dgN++;
            if (pinching && dgFrozen) dgFrozen = false;                            // pinched again before the window was let go: it follows the hand again
            if (!pinching && prevPinch && !dgFrozen && dgN > 0) {                  // the pinch has just opened: take the pointer from before the fingers started to open
                int pick = -1;
                for (int k = 1; k <= dgN; k++) {
                    int ix = ((dgI - k) % DG_N + DG_N) % DG_N;
                    if (dgT[ix] < dragT0) break;                                   // not from before this drag began
                    pick = ix;
                    if (nowMs - dgT[ix] >= DG_BACK_MS) break;                      // old enough: this one
                }
                if (pick >= 0) { dgFx = dgX[pick]; dgFy = dgY[pick]; dgFrozen = true; }
            }
            float gxT = dgFrozen ? dgFx : tnx, gyT = dgFrozen ? dgFy : tny;
            float ddx = gxT - dnx, ddy = gyT - dny;
            float dl = (float) Math.hypot(ddx, ddy);
            float stp = Math.min(dl * 0.9f, 0.5f);                      // it sticks to the hand: (almost) one to one
            if (dl > 1e-5f) { dnx += ddx / dl * stp; dny += ddy / dl * stp; }
            rayYaw = (float) Math.toDegrees(Math.atan(dnx * tanHc));
            rayPitch = (float) Math.toDegrees(Math.atan(dny * tanVc));
        } else {
            dgFrozen = false; dgN = 0;
            rayYaw = (float) Math.toDegrees(Math.atan(cnx * tanHc));
            rayPitch = (float) Math.toDegrees(Math.atan(cny * tanVc));
        }
        {                                                                // the fingertip's direction in the room, for the 3D game
            NvGameWorld wd = world3;
            if (wd != null) {
                float vx = cnx * tanHc, vy = cny * tanVc, vz = -1f;
                float[] rv3 = rotView;
                wd.pointer(true, rv3[0] * vx + rv3[1] * vy + rv3[2] * vz, rv3[4] * vx + rv3[5] * vy + rv3[6] * vz, rv3[8] * vx + rv3[9] * vy + rv3[10] * vz, nowMs);
            }
        }

        float[] o = new float[2];
        Win target = null, gripWin = null, barWin = null;
        int barReg = -1;
        if (dragWin == null && !mpOn) {
            for (int i = wins.size() - 1; i >= 0; i--) {                 // the one drawn last is in front
                Win w = wins.get(i);
                if (barOn(w) && hitBar(w, cnx, cny, o)) { int rg = barRegion(o[0], o[1]); if (rg >= 0) { barWin = w; barReg = rg; break; } }
                if (!shown(w) || !hitWin(w, cnx, cny, o)) continue;
                if (w.ghost) { target = w; break; }                       // a see-through window waiting for a click: it is hit anywhere
                if (w.c.inGrip(o[0], o[1])) { gripWin = w; break; }      // a bottom corner: pull it to resize
                if (w.c.covers(o[0], o[1])) { target = w; break; }
            }
        }
        // v3.236: the rim of a window: nothing else under the pointer, so see if it is just outside a window's edge (side = move) or corner (resize)
        Win edgeMove = null; edgeWin = null; edgeKind = 0;
        if (edgeGrab > 0 && dragWin == null && !mpOn && target == null && gripWin == null && barWin == null && !scRaw && !gameUp()) {
            for (int i = wins.size() - 1; i >= 0; i--) {
                Win w = wins.get(i);
                if (!shown(w) || w.ghost || w.game || w.noBar) continue;
                int k = edgeHit(w, cnx, cny);
                if (k > 0) { edgeWin = w; edgeKind = k; break; }
            }
            if (edgeGrab == 2 || fistGrabOn) { if (edgeKind >= 5) gripWin = edgeWin; else if (edgeKind >= 1) edgeMove = edgeWin; }      // v3.246: in the fist-only mode a pinch on the rim does nothing; only the fist takes it (the line still lights up)
        }
        if (edgeWin != null) edgeHovT = nowMs;
        if (fistGrabOn && edgeWin != null && gripWin == edgeWin) { edgeMove = edgeWin; gripWin = null; }          // a fist only moves a window, it never resizes it (a corner taken with a fist is just a hold on the window)
        if (edgeWin != null) { edgeShow = edgeWin; edgeShowKind = edgeKind; edgeTgt = 1f; }
        else if (dragWin != null && dragEdgeKind > 0) { edgeShow = dragWin; edgeShowKind = dragEdgeKind; edgeTgt = 1f; }
        else edgeTgt = 0f;
        barHovWin = barWin; barHovIdx = barWin != null ? barReg : -1;
        if (scrollOn) {
            // the scroll belongs to the window the pointer was on when it began; once the pointer leaves it, the scroll is over for good (the pose has to be let go of and made again)
            if (scrollWin == null) { if (target != null && !target.ghost) scrollWin = target; else scLost = true; }
            else if (scrollOut(scrollWin)) scLost = true;
            if (scLost) { scrollOn = false; scRaw = false; scrollWin = null; }
        } else scrollWin = null;
        if (dragWin == null && (target != null || gripWin != null || (barWin != null && barReg >= 0 && barReg < 6))) hovT = nowMs;      // v3.233: the pointer is on something that can be clicked / grabbed
        if (barWin != null && ((pinching && !prevPinch) || ptClick) && barReg >= 0 && barReg < 6) { holdPop(cnx, cny, false); barAct(barWin, barReg); }
        gripHot = gripWin != null || (dragWin != null && resizing);
        // OK sign (thumb and index in a ring, the other three fingers stretched out) held for a moment over empty space:
        // all windows go back to the standard places and sizes
        {
            boolean ext = true;
            int[] tp = {12, 16, 20}, pp = {10, 14, 18};
            for (int q = 0; q < 3; q++) {
                float dt = (float) Math.hypot((r[1 + tp[q] * 3] - wx) * ar, r[1 + tp[q] * 3 + 1] - wy);
                float dp = (float) Math.hypot((r[1 + pp[q] * 3] - wx) * ar, r[1 + pp[q] * 3 + 1] - wy);
                if (!(dt > dp * 1.12f)) ext = false;
            }
            if (pinching && ext && target == null && gripWin == null && dragWin == null && !mpOn) {
                if (okT0 == 0) okT0 = nowMs;
                okProg = Math.min(1f, (nowMs - okT0) / 1500f);
                if (okProg >= 1f && !okDone) { okDone = true; resetLayoutReq = true; recenter = true; holdPop(cnx, cny, true); }
            } else { okT0 = 0; okProg = 0; if (!pinching) okDone = false; }
        }
        if (target != null && target.ghost && ((pinching && !prevPinch) || ptClick)) {      // the confirming click: it opens for real
            target.ghost = false; target.confT0 = System.nanoTime(); holdPop(cnx, cny, false);
        }
        if (gripWin != null && pinching && !prevPinch) {
            if (motion != null && motion.enabled) rebase(gripWin, sux, suy, suz);
            dragWin = gripWin; resizing = true; dragEdgeKind = edgeWin == gripWin ? edgeKind : 0;
            dnx = tnx; dny = tny;
            rayYaw = (float) Math.toDegrees(Math.atan(dnx * tanHc)); rayPitch = (float) Math.toDegrees(Math.atan(dny * tanVc));
            rsD0 = Math.max(3f, (float) Math.hypot(rayYaw - gripWin.yawA, rayPitch - gripWin.pitchA));
            gripWin.dragS0 = gripWin.scale;
            gripWin.c.setDragging(true);
            wins.remove(gripWin); wins.add(gripWin);
        }
        Win gwin = (target != null && target.c.handleRecent()) ? target : ((barWin != null && barReg == 6) ? barWin : edgeMove);
        if (gwin != null && pinching && !prevPinch) {      // grabbed the bar under a window
            if (motion != null && motion.enabled) rebase(gwin, sux, suy, suz);
            dragWin = gwin; dragEdgeKind = gwin == edgeMove ? edgeKind : 0; dragMoveOnly = fistGrabOn && gwin == edgeMove;
            dnx = tnx; dny = tny;
            float gy = (float) Math.toDegrees(Math.atan(dnx * tanHc)), gp = (float) Math.toDegrees(Math.atan(dny * tanVc));
            rayYaw = gy; rayPitch = gp;
            gwin.dragYawOff = gwin.yawA - gy;
            gwin.dragPitchOff = gwin.pitchA - gp;
            gwin.dragS0 = gwin.scale;
            gwin.dragSize0 = Math.max(1e-3f, sizeEma);
            gwin.dragD0 = gwin.dist;
            dragT0 = nowMs;
            gwin.c.setDragging(true);
            wins.remove(gwin);                                          // bring to the front
            wins.add(gwin);
        }
        if (dragWin != null && resizing && pinching) {                 // the corner follows the hand: size = distance from the window centre
            float rd = (float) Math.hypot(rayYaw - dragWin.yawA, rayPitch - dragWin.pitchA);
            float tg = Math.max(0.5f, Math.min(2.5f, dragWin.dragS0 * rd / rsD0));
            dragWin.scale += (tg - dragWin.scale) * 0.3f;
        }
        if (dragWin != null && !resizing && pinching && !dragMoveOnly && nowMs - dragT0 > 180) {
            // push / pull: the hand coming closer to the camera brings the window closer, the hand going away pushes it away.
            // Small changes are ignored (soft dead zone) and it moves gently, so it does not stutter or run away.
            float lr = (float) Math.log(Math.max(1e-3f, sizeEma) / dragWin.dragSize0);
            float f = lr > 0.04f ? lr - 0.04f : (lr < -0.04f ? lr + 0.04f : 0f);
            float tgD = Math.max(0.5f, Math.min(Math.max(6f, dragWin.dragD0), dragWin.dragD0 * (float) Math.exp(-2.8f * f)));
            dragWin.dist += (tgD - dragWin.dist) * 0.25f;
        }
        // let go only when the pinch has been open for a moment (one bad detection must not drop the window)
        if (dragWin != null && !pinching && nowMs - lastPinchT > 350) endDrag();
        prevPinch = pinching;
        NvUi.poke = pkOn && !pinching;
        final float[] so = new float[2];
        final boolean sv = scrollOn && scrollWin != null && hitWin(scrollWin, cnx, cny, so);
        final boolean autoSc = scrollAuto > 0;
        scIndWin = null; scAutoM = 0f;
        if (!scrollOn) { scRefY = -1f; scAutoT = 0; }
        if (sv && autoSc) {
            android.graphics.Bitmap sbm = scrollWin.c.bitmap();
            if (sbm != null && sbm.getHeight() > 0) {
                final float bh = sbm.getHeight(), bw = sbm.getWidth();
                final float scNy = so[1] / bh;
                if (scRefY < 0f) scRefY = scrollAuto == 2 ? Math.max(0.1f, Math.min(0.9f, scNy)) : 0.5f;
                final float scD = scNy - scRefY, dz = 0.06f;
                final float m = Math.max(0f, Math.min(1f, (Math.abs(scD) - dz) / (0.38f - dz)));      // 0 inside the calm strip, 1 at about 38% of the window's height away
                scAutoM = scD < 0f ? -m : m;
                final float dtA = scAutoT == 0 ? 0.016f : Math.max(0.004f, Math.min(0.1f, (nowMs - scAutoT) / 1000f));
                scAutoT = nowMs;
                if (m > 0f) scrollWin.c.autoScroll((scD < 0f ? -1f : 1f) * (float) Math.pow(m, 1.6) * scrollSpd * bh, dtA);
                final float pwA = scrollWin.widthM * scrollWin.scale * winZoom, phA = pwA * bh / bw;
                scLx = (so[0] / bw - 0.5f) * pwA; scRefLy = (0.5f - scRefY) * phA; scIndWin = scrollWin;
            }
        }
        for (Win w : wins) {
            if (!shown(w)) continue;
            final boolean sc = scrollOn && w == scrollWin;
            if (!sc && w == target && dragWin == null && !w.ghost) w.c.update(true, o[0], o[1], press);
            else w.c.update(false, 0, 0, false);
            w.c.scroll(sc && !autoSc, sc && sv && !autoSc, so[0], so[1]);
        }
    }

    private void drawCursor() {
        drawScrollMark();
        float u = sceneH / 540f;
        drawEdgeGlow();
        // a small glass badge with three bars, one above the other, that light up from the top down while a gesture is held
        // (menu: thumb + middle finger; layout reset: OK sign). When all three are lit the badge pops and fades.
        drawPalmMenu();
        if (mpProg > 0f) drawHold(mpNx, mpNy, mpProg, false, 1f, 1f);
        if (okProg > 0f && curOk) drawHold(cnx, cny, okProg, true, 1f, 1f);
        if (ilyProg > 0f && ilyProg < 1f) drawHold(ilyNx, ilyNy, ilyProg, false, 1f, 1f);
        long pa0 = System.currentTimeMillis() - popT;
        if (popT != 0 && pa0 >= 0 && pa0 < 380) {
            float k = pa0 / 380f;
            drawHold(popX, popY, 1f, popOk, 1f + 0.55f * (1f - (1f - k) * (1f - k)), 1f - k);
        }
        if (!curOk || !anyVisible()) { cWasPress = false; cHov = 0f; cAppr = 0f; return; }
        float x = cnx * sceneW / 2f * camScale, y = cny * sceneH / 2f * camScale;
        // small and faint so it does not cover what you are pointing at. Like on Quest: the ring tightens as the fingers close,
        // the dot grows, and a soft ripple spreads from the point where the pinch landed.
        float[] ro = {8f, 12f, 18f}, ri = {2.6f, 4f, 6f}, fo = {0.55f, 0.7f, 1f};
        int cs = Math.max(0, Math.min(2, cursorSz));
        boolean pv = pinching || pkOn;
        float pa = Math.max(pinchAmt, pv ? 1f : 0f);
        long age = System.currentTimeMillis() - rippleT;
        if (rippleT != 0 && age >= 0 && age < 340) {
            float k = age / 340f, e = 1f - (1f - k) * (1f - k);
            float rx = rippleX * sceneW / 2f * camScale, ry = rippleY * sceneH / 2f * camScale;
            aaFade = 0.45f * (1f - k);
            aaBegin();
            aaSeg(rx, ry, rx, ry, ro[cs] * (0.9f + 2.6f * e) * u);
            aaFlush(1f, 1f, 1f);
        }
        // ---- v3.249: the pointer's animation. BEFORE a click: over something that can be clicked a soft halo breathes, and as the click gets near (the finger pushes in / the fingers close)
        //      a thin ring fills round the pointer. WHILE it is pressed: the pointer squeezes in and the dot swells. AFTER: a crisp ring bursts out, then a green ring closes back in ("done"), and the pointer springs back.
        final long nowC = System.currentTimeMillis();
        final boolean pvNow = pinching || pkOn;
        if (pvNow && !cWasPress) cPressT = nowC; else if (!pvNow && cWasPress) cRelT = nowC;
        cWasPress = pvNow;
        cHov += (((hovT != 0 && nowC - hovT < 220) ? 1f : 0f) - cHov) * 0.25f;
        cAppr += ((pvNow ? 0f : Math.max(pkProg, Math.min(1f, pinchAmt / 0.85f))) - cAppr) * 0.4f;
        if (cHov > 0.03f && !pvNow) {
            float br = 0.5f + 0.5f * (float) Math.sin(nowC / 170.0);
            aaFade = (0.16f + 0.12f * br) * cHov;
            aaBegin(); aaSeg(x, y, x, y, ro[cs] * (1.5f + 0.18f * br) * u); aaFlush(0.55f, 0.9f, 1f);
        }
        if (cAppr > 0.06f && !pvNow) {
            aaFade = 0.22f; aaBegin(); aaArc(x, y, ro[cs] * 1.85f * u, 0f, 1f, 1.5f * u); aaFlush(1f, 1f, 1f);
            aaFade = 0.95f; aaBegin(); aaArc(x, y, ro[cs] * 1.85f * u, 0f, Math.min(1f, cAppr), 2.1f * u); aaFlush(1f, 1f, 1f);
        }
        final long landAge = nowC - cPressT;
        float dotBoost = 1f;
        if (cPressT != 0 && landAge >= 0 && landAge < 260) {
            float k = landAge / 260f, e = 1f - (1f - k) * (1f - k);
            aaFade = 0.9f * (1f - k); aaBegin(); aaArc(x, y, ro[cs] * (1.1f + 2.4f * e) * u, 0f, 1f, (0.7f + 1.8f * (1f - k)) * u); aaFlush(1f, 1f, 1f);
            if (landAge < 200) dotBoost = 1f + 0.9f * (1f - landAge / 200f);
        }
        final long relAge = nowC - cRelT;
        float spring = 1f;
        if (cRelT != 0 && relAge >= 0 && relAge < 320 && !pvNow) {
            float k = relAge / 320f;
            spring = 1f + 0.30f * (float) Math.sin(k * Math.PI) * (1f - k);
            aaFade = 0.7f * (1f - k); aaBegin(); aaArc(x, y, ro[cs] * (2.4f - 1.3f * k) * u, 0f, 1f, 2.0f * u); aaFlush(0.4f, 1f, 0.6f);
        }
        aaFade = fo[cs];
        aaBegin();
        aaSeg(x, y, x, y, ro[cs] * (1f - 0.42f * pa) * (1f - 0.2f * pkProg) * spring * u);
        if (gripHot) aaFlush(0.13f, 0.72f, 0.81f); else aaFlush(0.55f + 0.45f * pa, 0.9f - 0.35f * pa, 1f - pa);
        aaFade = Math.min(1f, fo[cs] + 0.2f);
        aaBegin();
        aaSeg(x, y, x, y, ri[cs] * (1f + 0.6f * pa) * dotBoost * u);
        aaFlush(1f, 1f, 1f);
        aaFade = 1f;
    }

    /** part of a circle drawn as short capsules. Angles in turns (0 = top, clockwise); scene y points up. */
    private void aaArc(float cx, float cy, float r, float t0, float t1, float hw) {
        if (t1 - t0 < 0.002f) return;
        int n = Math.max(1, (int) Math.ceil((t1 - t0) * 48f));
        float px = cx + r * (float) Math.sin(t0 * 6.2831853f), py = cy + r * (float) Math.cos(t0 * 6.2831853f);
        for (int i = 1; i <= n; i++) {
            float t = t0 + (t1 - t0) * i / n;
            float qx = cx + r * (float) Math.sin(t * 6.2831853f), qy = cy + r * (float) Math.cos(t * 6.2831853f);
            aaSeg(px, py, qx, qy, hw);
            px = qx; py = qy;
        }
    }

    /**
     * The badge shown above the hand while a gesture is held: a round glass disc with a ring and a small picture, two different looks:
     *  - menu (thumb + middle finger): the ring FILLS clockwise and a grid of 3 x 3 dots lights up row by row, top to bottom;
     *  - layout reset (OK sign): like a countdown, the ring EMPTIES, and four corner brackets (a screen frame) close in towards the middle. In green.
     * When the hold is complete the badge swells and fades.
     */
    private void drawHold(float nx, float ny, float prog, boolean ok, float scale, float alpha) {
        float u = sceneH / 540f * scale;
        float x = nx * sceneW / 2f * camScale, y = ny * sceneH / 2f * camScale + 58f * sceneH / 540f;      // a little above the hand
        float[] c = ok ? new float[]{0.25f, 0.88f, 0.45f} : new float[]{0.62f, 0.82f, 1f};
        // rim, then the dark glass disc
        aaFade = 0.50f * alpha;
        aaBegin(); aaSeg(x, y, x, y, 31.5f * u); aaFlush(1f, 1f, 1f);
        aaFade = 0.88f * alpha;
        aaBegin(); aaSeg(x, y, x, y, 30f * u); aaFlush(0.09f, 0.10f, 0.14f);
        // the ring: a faint track, and the bright part
        aaFade = 0.20f * alpha;
        aaBegin(); aaArc(x, y, 23.5f * u, 0f, 1f, 2.1f * u); aaFlush(1f, 1f, 1f);
        aaFade = alpha;
        aaBegin();
        if (ok) aaArc(x, y, 23.5f * u, prog, 1f, 2.6f * u);       // countdown: what is left
        else aaArc(x, y, 23.5f * u, 0f, prog, 2.6f * u);          // filling up
        aaFlush(c[0], c[1], c[2]);
        if (!ok) {
            // 3 x 3 dots; a row lights up when the hold has reached it (top row first)
            for (int r = 0; r < 3; r++) {
                float f = Math.max(0f, Math.min(1f, prog * 3f - r));
                for (int q = 0; q < 3; q++) {
                    float dx = x + (q - 1) * 8.5f * u, dy = y + (1 - r) * 8.5f * u;
                    aaFade = 0.28f * alpha;
                    aaBegin(); aaSeg(dx, dy, dx, dy, 2.2f * u); aaFlush(1f, 1f, 1f);
                    if (f > 0f) { aaFade = alpha * f; aaBegin(); aaSeg(dx, dy, dx, dy, 2.5f * u); aaFlush(1f, 1f, 1f); }
                }
            }
        } else {
            // four corner brackets that close in as the time runs
            float sq = (15f - 7f * prog) * u, arm = 6f * u;
            aaFade = alpha;
            aaBegin();
            for (int sx = -1; sx <= 1; sx += 2) for (int sy = -1; sy <= 1; sy += 2) {
                aaSeg(x + sx * sq, y + sy * sq, x + sx * (sq - arm), y + sy * sq, 1.9f * u);
                aaSeg(x + sx * sq, y + sy * sq, x + sx * sq, y + sy * (sq - arm), 1.9f * u);
            }
            aaFlush(c[0], c[1], c[2]);
            if (prog > 0.75f) { aaFade = alpha * Math.min(1f, (prog - 0.75f) * 4f); aaBegin(); aaSeg(x, y, x, y, 2.4f * u); aaFlush(c[0], c[1], c[2]); }
        }
        aaFade = 1f;
    }

    private final int[] alc = new int[256];                    // attribute places already asked for (location + 1; 0 = not asked yet)
    private int attr(int prog, String n, int slot) {
        int k = prog * 2 + slot;
        if (k >= 0 && k < alc.length) {
            if (alc[k] == 0) alc[k] = GLES20.glGetAttribLocation(prog, n) + 1;
            return alc[k] - 1;
        }
        return GLES20.glGetAttribLocation(prog, n);
    }

    private void drawQuad(int prog) {
        int a = attr(prog, "p", 0);
        GLES20.glEnableVertexAttribArray(a);
        GLES20.glVertexAttribPointer(a, 2, GLES20.GL_FLOAT, false, 0, quad);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(a);
    }

    private void ensureMask() {
        if (maskW != 0 && maskW == sceneW * 3 / 4) return;
        if (maskTex[0] != 0) { GLES20.glDeleteTextures(1, maskTex, 0); GLES20.glDeleteFramebuffers(1, maskFbo, 0); }
        if (refTex[0] != 0) { GLES20.glDeleteTextures(1, refTex, 0); GLES20.glDeleteFramebuffers(1, refFbo, 0); }
        maskW = Math.max(2, sceneW * 3 / 4); maskH = Math.max(2, sceneH * 3 / 4);
        GLES20.glGenTextures(1, maskTex, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex[0]);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, maskW, maskH, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glGenFramebuffers(1, maskFbo, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, maskFbo[0]);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, maskTex[0], 0);
        GLES20.glGenTextures(1, refTex, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, refTex[0]);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, maskW, maskH, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glGenFramebuffers(1, refFbo, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, refFbo[0]);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, refTex[0], 0);
    }

    // hand shape (fingers as fat soft bars, palm filled) drawn to a small soft mask; the mask is blurred a little and a thin smooth line
    // is drawn along its middle value, with a faint glow outside: a clean single contour like the web version
    // step 1 of the outline: the soft hand shape into the small mask. This is done BEFORE the camera picture is started, so the big scene
    // picture is drawn in one go (switching away from it half way makes a phone GPU save and reload the whole picture: a lot of memory traffic)
    private boolean maskReady = false;
    private final float[] ringH = new float[8];
    /** half width of the bone ending at each landmark, in hand-size units (size = wrist to the root of the middle finger): the fingers get thinner towards the tip, the palm lines are wide */
    private static final float[] BONE_W = {0f, 0.10f, 0.11f, 0.105f, 0.09f, 0.10f, 0.088f, 0.078f, 0.068f, 0.10f, 0.092f, 0.082f, 0.07f, 0.10f, 0.088f, 0.078f, 0.066f, 0.10f, 0.072f, 0.064f, 0.056f};

    private void renderMask(float[] r) {
        maskReady = false;
        int n = (int) r[0];
        if (n <= 0 || sceneW == 0) return;
        ensureMask();
        maskReady = true;
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, maskFbo[0]);
        GLES20.glViewport(0, 0, maskW, maskH);
        GLES20.glColorMask(true, true, true, true);
        GLES20.glClearColor(0, 0, 0, 0);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        float hwS = sceneW / 2f, hhS = sceneH / 2f;
        final boolean thr = true, arm = skel == 4;
        for (int pass = 0; pass < 3; pass++) {              // pass 0: R = the skin-checked band around the hand; pass 1: G = the sure core; pass 2: A = a wide area round the CURRENT skeleton (nothing is accepted as hand outside it)
            if (thr) GLES20.glColorMask(pass == 0, pass == 1, pass == 0, pass == 2);
            for (int i = 0; i < n; i++) {
                float[] X = ohX, Y = ohY;
                for (int k = 0; k < 21; k++) {
                    float hx = r[1 + i * 63 + k * 3], hy = r[1 + i * 63 + k * 3 + 1];
                    if (rot180) { hx = 1f - hx; hy = 1f - hy; }
                    X[k] = (hx * 2f - 1f) * hwS * camScale; Y[k] = (1f - hy * 2f) * hhS * camScale;
                }
                float size = (float) Math.hypot(X[9] - X[0], Y[9] - Y[0]);
                boolean core = thr && pass == 1, gate = thr && pass == 2;
                float hw = Math.max(3f, size * (thr ? (core ? 0.034f : (arm ? 0.15f : 0.125f) + Math.min(0.10f, handSpd * 0.10f)) : 0.115f));
                aaBegin();
                for (int b2 = 0; b2 < BONES.length; b2 += 2) {
                    int p0 = BONES[b2], p1 = BONES[b2 + 1];
                    float x1 = X[p1], y1 = Y[p1];
                    if (p1 == 4 || p1 == 8 || p1 == 12 || p1 == 16 || p1 == 20) {
                        float dx = x1 - X[p0], dy = y1 - Y[p0], l = (float) Math.hypot(dx, dy);
                        if (l > 1e-3f) {
                            float ext = thr ? (core ? -0.0f : (gate ? 0.10f : (arm ? 0.05f : 0.015f)) * size) : -hw * 0.8f;   // see-through: the stroke reaches to the nail (the end cap adds the rest); the other modes keep the cap inside the fingertip
                            x1 += dx / l * ext; y1 += dy / l * ext;
                        }
                    }
                    // the width follows the real finger (so the gaps between the fingers stay open): the sure core a little inside of it, the colour-checked band a little outside of it
                    boolean palmLine = p1 == 1 || p1 == 5 || p1 == 9 || p1 == 13 || p1 == 17;
                    float wf = BONE_W[p1 < 21 ? p1 : 0];
                    float bwid = core ? (palmLine ? 0.10f : Math.max(0.028f, wf - 0.045f)) : gate ? wf + (arm ? 0.22f : 0.16f) + Math.min(0.12f, handSpd * 0.12f) : (arm ? wf + 0.06f + Math.min(0.06f, handSpd * 0.06f) : wf + 0.012f + Math.min(0.02f, handSpd * 0.02f));
                    aaSeg(X[p0], Y[p0], x1, y1, Math.max(3f, size * bwid));
                }
                if (thr) {
                    if (core) {                                                     // the root of the thumb joins the palm: sure hand (close to the palm only)
                        float cw = size * 0.06f; aaSeg(X[0], Y[0], X[2], Y[2], cw); aaSeg(X[1], Y[1], X[5], Y[5], cw); aaSeg(X[2], Y[2], X[5], Y[5], cw);
                    } else {
                        // the thumb root and the web between thumb and index: the triangle (wrist side of the thumb, thumb joint, root of the index) is filled, but nothing reaches out to the index's middle joint
                        float wh = size * (gate ? 0.22f : (arm ? 0.10f : 0.085f));
                        aaSeg(X[0], Y[0], X[2], Y[2], wh); aaSeg(X[1], Y[1], X[5], Y[5], wh); aaSeg(X[2], Y[2], X[5], Y[5], wh); aaSeg(X[3], Y[3], X[5], Y[5], wh * 0.8f);
                        aaSeg((X[2] + X[3]) / 2f, (Y[2] + Y[3]) / 2f, X[5], Y[5], wh);
                    }
                }
                aaSeg(X[0] + (X[9] - X[0]) * 0.32f, Y[0] + (Y[9] - Y[0]) * 0.32f, X[0] + (X[9] - X[0]) * 0.78f, Y[0] + (Y[9] - Y[0]) * 0.78f, size * (thr ? (core ? 0.25f : (gate ? 0.60f : 0.44f)) : 0.38f));
                if (arm && size > 1e-3f) {
                    float ax = (X[0] - X[9]) / size, ay = (Y[0] - Y[9]) / size;
                    aaSeg(X[0] + ax * size * 0.10f, Y[0] + ay * size * 0.10f, X[0] + ax * size * 5.0f, Y[0] + ay * size * 5.0f, size * (core ? 0.12f : (gate ? 0.50f : 0.36f)));
                }
                aaFlush(1f, 1f, 1f);
            }
        }
        GLES20.glColorMask(true, true, true, true);
        segDraw = false; segLutUse = 0;
        if (thr) { try { drawSegs(r, n); } catch (Throwable t) { segDraw = false; } }
    }

    /** puts the hand cut out of the real pixels (NvSeg) into the B channel of the mask, moved and turned to where the hand is NOW (the cut was made ~100 ms ago, the 21 points have moved since) */
    public volatile String segDbg = "";
    private final float[] sgP = new float[8];
    private static final int[] SG_PAL = {0, 5, 9, 13, 17};
    private void drawSegs(float[] r, int n) {
        cam.segArm = skel == 4;
        NvCam.SegOut[] ss = cam.segs;
        if (ss == null || progSeg == 0) { segDbg = "seg: ไม่มีข้อมูล (" + (progSeg == 0 ? "shader" : "null") + ") ผิดพลาด=" + cam.segErr; return; }
        String dbg = "seg: รอบ " + cam.segCount + " ข้าม " + cam.segSkips + " " + Math.round(cam.segMs) + "ms | มั่นใจมือ " + String.format("%.2f", handConfNow) + (handAlpha < 0.98f ? " (จาง " + String.format("%.2f", handAlpha) + ")" : "") + (cam.segErr.isEmpty() ? "" : " ผิดพลาด=" + cam.segErr);
        long now = System.currentTimeMillis();
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        for (int i = 0; i < n && i < 2; i++) {
            NvCam.SegOut s = ss[i];
            if (s == null || s.p == null || s.la == null) { dbg += " | มือ" + i + ": ยังไม่มีผลตัด"; continue; }
            if (now - s.t > 700) { dbg += " | มือ" + i + ": เก่า " + (now - s.t) + "ms"; continue; }
            if (s.arm != (skel == 4) || r.length < 1 + (i + 1) * 63) { dbg += " | มือ" + i + ": โหมดแขนไม่ตรง"; continue; }
            float W = s.W, H = s.H;
            // the cut is carried to where the hand is now finger by finger (NvWarp): the palm and every finger get their own turn, so a finger that moved on its own does not leave a second outline
            for (int k = 0; k < 21; k++) { sgNow[k * 2] = r[1 + i * 63 + k * 3] * W; sgNow[k * 2 + 1] = r[1 + i * 63 + k * 3 + 1] * H; }
            if (!sgWarp.warp(s.lm, sgNow, s.x0, s.y0, s.side, sgPos)) continue;
            float dev = sgWarp.resid, szc = (float) Math.hypot((r[1 + i * 63 + 27] - r[1 + i * 63]) * W, (r[1 + i * 63 + 28] - r[1 + i * 63 + 1]) * H);
            segTr = Math.min(6f, Math.max(3f, 0.012f * szc / Math.max(1f, W) * Math.max(1, imgW)));
            float t0 = Math.min(1f, Math.max(0f, (dev - 0.09f) / 0.14f));
            float w = 1f - t0 * t0 * (3f - 2f * t0);
            float ag = (now - s.t - 350f) / 350f; if (ag > 0f) w *= 1f - Math.min(1f, ag);
            dbg += String.format(" | มือ%d: เบี่ยง %.2f น้ำหนัก %.2f อายุ %dms", i, dev, w, now - s.t);
            if (w < 0.02f) continue;
            if (segTex[i] == 0) {
                int[] t = new int[1]; GLES20.glGenTextures(1, t, 0); segTex[i] = t[0]; segUp[i] = null;
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, segTex[i]);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            } else GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, segTex[i]);
            if (segUp[i] != s) {
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE_ALPHA, NvSeg.S, NvSeg.S, 0, GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, java.nio.ByteBuffer.wrap(s.la));
                segUp[i] = s;
            }
            if (segLutUse == 0 && s.cl != null && s.cl.length == 4096) {          // the colour table of the first hand in view (both hands are of the same person)
                if (segLutTex == 0) {
                    int[] t = new int[1]; GLES20.glGenTextures(1, t, 0); segLutTex = t[0]; segLutFor = null;
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, segLutTex);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
                } else GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, segLutTex);
                if (segLutFor != s) {
                    GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
                    GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, 64, 64, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, java.nio.ByteBuffer.wrap(s.cl));
                    segLutFor = s;
                }
                segLutUse = segLutTex;
            }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, segTex[i]);
            // the grid of the square area, every corner carried to now, then into the scene (same mapping as the 21 points)
            int G = NvWarp.G, nvt = 0;
            for (int v = 0; v < G; v++) {
                for (int u = 0; u < G; u++) {
                    int i00 = (v * (G + 1) + u) * 2, i10 = i00 + 2, i01 = ((v + 1) * (G + 1) + u) * 2, i11 = i01 + 2;
                    int[] ids = {i00, i10, i01, i10, i11, i01};
                    int[] us = {u, u + 1, u, u + 1, u + 1, u}, vs = {v, v, v + 1, v, v + 1, v + 1};
                    for (int c = 0; c < 6; c++) {
                        float qx = sgPos[ids[c]] / W, qy = sgPos[ids[c] + 1] / H;
                        if (rot180) { qx = 1f - qx; qy = 1f - qy; }
                        int o = nvt * 4;
                        sgMesh[o] = (qx * 2f - 1f) * camScale; sgMesh[o + 1] = (1f - qy * 2f) * camScale; sgMesh[o + 2] = us[c] / (float) G; sgMesh[o + 3] = vs[c] / (float) G;
                        nvt++;
                    }
                }
            }
            sgBuf.position(0); sgBuf.put(sgMesh, 0, nvt * 4); sgBuf.position(0);
            GLES20.glUseProgram(progSeg);
            GLES20.glColorMask(true, false, true, false);
            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, segTex[i]);
            GLES20.glUniform1i(ul(progSeg, "tex"), 0);
            GLES20.glUniform1f(ul(progSeg, "w"), w);
            int ap = attr(progSeg, "p", 0), at = attr(progSeg, "t", 1);
            GLES20.glEnableVertexAttribArray(ap); GLES20.glEnableVertexAttribArray(at);
            sgBuf.position(0); GLES20.glVertexAttribPointer(ap, 2, GLES20.GL_FLOAT, false, 16, sgBuf);
            sgBuf.position(2); GLES20.glVertexAttribPointer(at, 2, GLES20.GL_FLOAT, false, 16, sgBuf);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, nvt);
            GLES20.glDisableVertexAttribArray(ap); GLES20.glDisableVertexAttribArray(at);
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glColorMask(true, true, true, true);
            segDraw = true;
        }
        segDbg = dbg;
    }

    private final int[] scBox = new int[4];
    /** a rectangle (x, y, w, h in pixels of a w x h picture that covers the screen) round the hands with room for the cut and its widening (and the forearm when asked); false when there is no hand */
    private boolean handBox(float[] r, boolean arm, int w, int h) {
        int n = (int) r[0];
        if (n <= 0 || w <= 0 || h <= 0) return false;
        float hwS = w / 2f, hhS = h / 2f;
        float bx0 = 1e9f, by0 = 1e9f, bx1 = -1e9f, by1 = -1e9f, mg = 0f;
        for (int i = 0; i < n && i < 2; i++) {
            for (int k = 0; k < (arm ? 22 : 21); k++) {
                float hx, hy;
                if (k < 21) { hx = r[1 + i * 63 + k * 3]; hy = r[1 + i * 63 + k * 3 + 1]; }
                else {   // the end of the forearm: from the wrist away from the middle finger, 2.4 hand sizes
                    float x0 = r[1 + i * 63], y0 = r[1 + i * 63 + 1], x9 = r[1 + i * 63 + 27], y9 = r[1 + i * 63 + 28];
                    hx = x0 + (x0 - x9) * 2.4f; hy = y0 + (y0 - y9) * 2.4f;
                }
                if (rot180) { hx = 1f - hx; hy = 1f - hy; }
                float px = (hx * 2f - 1f) * hwS * camScale + hwS, py = (1f - hy * 2f) * hhS * camScale + hhS;
                bx0 = Math.min(bx0, px); bx1 = Math.max(bx1, px); by0 = Math.min(by0, py); by1 = Math.max(by1, py);
            }
            mg = Math.max(mg, Math.max(bx1 - bx0, by1 - by0) * 0.35f + 40f * w / Math.max(1, sceneW));
        }
        int x0 = Math.max(0, (int) (bx0 - mg)), y0 = Math.max(0, (int) (by0 - mg));
        int x1 = Math.min(w, (int) (bx1 + mg) + 1), y1 = Math.min(h, (int) (by1 + mg) + 1);
        if (x1 <= x0 || y1 <= y0) return false;
        scBox[0] = x0; scBox[1] = y0; scBox[2] = x1 - x0; scBox[3] = y1 - y0;
        return true;
    }

    /** the hand shape for the outline made from the 21 model points alone (no camera pixels at all): thick bones + palm, drawn into the same texture the outline reads */
    private void renderShapeMask(float[] r) {
        maskReady = false;
        int n = (int) r[0];
        if (n <= 0 || sceneW == 0) return;
        ensureMask();
        maskReady = true;
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, refFbo[0]);
        GLES20.glViewport(0, 0, maskW, maskH);
        GLES20.glColorMask(true, true, true, true);
        GLES20.glClearColor(0, 0, 0, 0);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        float hwS = sceneW / 2f, hhS = sceneH / 2f;
        float savedFade = aaFade; aaFade = 1f;
        for (int i = 0; i < n; i++) {
            float[] X = ohX, Y = ohY;
            for (int k = 0; k < 21; k++) {
                float hx = r[1 + i * 63 + k * 3], hy = r[1 + i * 63 + k * 3 + 1];
                if (rot180) { hx = 1f - hx; hy = 1f - hy; }
                X[k] = (hx * 2f - 1f) * hwS * camScale; Y[k] = (1f - hy * 2f) * hhS * camScale;
            }
            float size = (float) Math.hypot(X[9] - X[0], Y[9] - Y[0]);
            if (size < 1e-3f) continue;
            float grow = Math.min(0.03f, handSpd * 0.03f);                 // a fast hand: the shape is a little wider (the points are older than the real hand)
            if (skel == 6) { drawBody(i, X, Y, size, grow, hwS, hhS); continue; }
            aaBegin();
            // v3.256: a hand shaped like a real one (fitted to the silhouette of the user's own hand in two photos, with the real model points):
            // fingers wider at the knuckle and narrowing to a round tip, a thick thumb, a filled thumb root with a soft web, a wider palm and wrist.
            for (int f = 0; f < 4; f++) {
                int a0 = 5 + f * 4;                                   // the knuckle of this finger: 5, 9, 13, 17
                float r0 = (SHP_FI[f] * SHP_FS + grow) * size;
                for (int k = 0; k < 3; k++) {
                    int pa = a0 + k, pb = a0 + k + 1;
                    float ra = r0 * (1f - 0.078f * (k / 3f)), rb = r0 * (1f - 0.078f * ((k + 1) / 3f));
                    float bx2 = X[pb], by2 = Y[pb];
                    if (k == 2) { float dx = bx2 - X[pa], dy = by2 - Y[pa], l = (float) Math.hypot(dx, dy); if (l > 1e-3f) { bx2 += dx / l * 0.01f * size; by2 += dy / l * 0.01f * size; } }
                    aaTap(X[pa], Y[pa], bx2, by2, ra, rb, 4);
                }
            }
            final float th0 = (SHP_TH[0] * SHP_THS + grow) * size, th1 = (SHP_TH[1] * SHP_THS + grow) * size, th2 = (SHP_TH[2] * SHP_THS + grow) * size, th3 = (SHP_TH[3] * SHP_THS + grow) * size;
            aaTap(X[1], Y[1], X[2], Y[2], th0, th1, 4);
            aaTap(X[2], Y[2], X[3], Y[3], th1, th2, 4);
            {
                float dx = X[4] - X[3], dy = Y[4] - Y[3], l = (float) Math.hypot(dx, dy), ex = X[4], ey = Y[4];
                if (l > 1e-3f) { ex += dx / l * 0.01f * size; ey += dy / l * 0.01f * size; }
                aaTap(X[3], Y[3], ex, ey, th2, th3, 4);
            }
            {   // the palm: narrow at the wrist, wide at the knuckles; many cross strokes that overlap (so it is solid), and two straight strokes for its sides
                float ux = X[17] - X[5], uy = Y[17] - Y[5], wk = (float) Math.hypot(ux, uy);
                if (wk > 1e-3f) {
                    ux /= wk; uy /= wk;
                    float ex = 0.05f * size, hwW = SHP_WRIST * wk;
                    float ax = X[5] + ux * 0.02f * size, ay = Y[5] + uy * 0.02f * size, bx = X[17] + ux * ex, by = Y[17] + uy * ex;   // the thumb side of the palm stops a little inside the index finger, so no knob sticks out under it
                    float wax = X[0] - ux * hwW, way = Y[0] - uy * hwW, wbx = X[0] + ux * hwW, wby = Y[0] + uy * hwW;
                    float rh = Math.max(3f, size * (SHP_PALM + grow));
                    for (int q = 0; q <= 16; q++) {
                        float t = q / 16f;
                        aaSeg(wax + (ax - wax) * t, way + (ay - way) * t, wbx + (bx - wbx) * t, wby + (by - wby) * t, rh);
                    }
                    aaSeg(wax, way, ax, ay, rh); aaSeg(wbx, wby, bx, by, rh);
                    if (skel == 5 || skel == 7) {      // the forearm: the line runs on down the arm
                        float fx = X[0] - X[9], fy = Y[0] - Y[9], fl = (float) Math.hypot(fx, fy);
                        if (fl > 1e-3f) aaSeg(X[0], Y[0], X[0] + fx / fl * 1.1f * size, Y[0] + fy / fl * 1.1f * size, hwW + rh * 0.9f);
                    }
                    // the thumb root and the web between thumb and index finger: one filled shape with a gently curved web (no straight bar across)
                    float t2x = X[3] - X[2], t2y = Y[3] - Y[2], t2l = (float) Math.hypot(t2x, t2y);
                    float ox = X[5] - X[9], oy = Y[5] - Y[9], ol = (float) Math.hypot(ox, oy);
                    if (t2l > 1e-3f && ol > 1e-3f) {
                        t2x /= t2l; t2y /= t2l; ox /= ol; oy /= ol;
                        float nx = -t2y, ny = t2x;
                        if (nx * (X[9] - X[0]) + ny * (Y[9] - Y[0]) < 0f) { nx = -nx; ny = -ny; }      // the side of the thumb that faces the fingers
                        float rT = th1 + (th2 - th1) * 0.4f;
                        float tx = X[2] + (X[3] - X[2]) * 0.4f + nx * rT, ty = Y[2] + (Y[3] - Y[2]) * 0.4f + ny * rT;
                        float qx = X[2] + (X[3] - X[2]) * 0.1f - nx * rT, qy = Y[2] + (Y[3] - Y[2]) * 0.1f - ny * rT;
                        float rI = (SHP_FI[0] * SHP_FS + grow) * size;
                        float ix = X[5] + ox * rI * 0.9f, iy = Y[5] + oy * rI * 0.9f;
                        float mx = (tx + ix) / 2f, my = (ty + iy) / 2f;
                        float wx = X[0] - ux * hwW, wy = Y[0] - uy * hwW;
                        float gx = (wx + qx + tx + ix + X[5]) / 5f, gy = (wy + qy + ty + iy + Y[5]) / 5f;
                        float sx = gx - mx, sy = gy - my, sl = (float) Math.hypot(sx, sy);
                        if (sl > 1e-3f) { sx = mx + sx / sl * SHP_WEB * size; sy = my + sy / sl * SHP_WEB * size; } else { sx = mx; sy = my; }
                        // the bottom of the web is a rounded valley: a curve that is tangent to the upper edge of the thumb and to the side of the index finger
                        float idx = X[6] - X[5], idy = Y[6] - Y[5], il = (float) Math.hypot(idx, idy);
                        float cx = sx, cy = sy;
                        if (il > 1e-3f) {
                            float d1x = -t2x, d1y = -t2y, d2x = -idx / il, d2y = -idy / il;
                            float det = -d1x * d2y + d2x * d1y, rx = ix - tx, ry = iy - ty;
                            if (Math.abs(det) > 0.2f) {
                                float ca = (-rx * d2y + d2x * ry) / det, cb = (d1x * ry - d1y * rx) / det;
                                float kx = tx + d1x * ca, ky = ty + d1y * ca;
                                if (ca > 0f && cb > 0f && Math.hypot(kx - mx, ky - my) < 0.35f * size) { cx = kx; cy = ky; }
                            }
                        }
                        pvx[0] = wx; pvy[0] = wy; pvx[1] = qx; pvy[1] = qy; pvx[2] = tx; pvy[2] = ty;
                        for (int bi = 0; bi < 3; bi++) {
                            float bt = 0.25f * (bi + 1), b0 = (1f - bt) * (1f - bt), b1 = 2f * (1f - bt) * bt, b2 = bt * bt;
                            pvx[3 + bi] = b0 * tx + b1 * cx + b2 * ix; pvy[3 + bi] = b0 * ty + b1 * cy + b2 * iy;
                        }
                        pvx[6] = ix; pvy[6] = iy; pvx[7] = X[5]; pvy[7] = Y[5];
                        aaPoly(8, Math.max(3f, 0.03f * size));
                    }
                    aaSeg(X[0], Y[0], X[2], Y[2], th1 * 0.95f);
                }
            }
            aaFlush(1f, 1f, 1f);
        }
        if (skel == 6 && !ghostFlat) drawChains(r, n, hwS, hhS);
        aaFade = savedFade;
    }



    /** (v3.270: no longer used, the see-through hand now follows the real proportions) v3.267 "half way to the model": the see-through hand keeps the pose that is tracked but its proportions are pulled half way to the model hand (palm a little narrower, ring and little finger a little shorter, thumb a little longer). Limits keep a curled or turned hand from being stretched. */
    private void retarget(float[] X, float[] Y) {
        float ux = X[9] - X[0], uy = Y[9] - Y[0];
        float pl = (float) Math.hypot(ux, uy);
        if (pl < 1e-3f) return;
        ux /= pl; uy /= pl;
        float vx = -uy, vy = ux;
        float s5 = (X[5] - X[0]) * vx + (Y[5] - Y[0]) * vy, s17 = (X[17] - X[0]) * vx + (Y[17] - Y[0]) * vy;
        float pw = Math.abs(s17 - s5) / pl;                                  // palm width in palm lengths (the model: 0.71)
        if (pw > 0.05f) {
            float fp = Math.max(0.85f, Math.min(1f, 1f + (0.71f / pw - 1f) * 0.5f));
            for (int f = 0; f < 4; f++) {
                int m = 5 + f * 4;
                float s = (X[m] - X[0]) * vx + (Y[m] - Y[0]) * vy, ds = s * (fp - 1f);
                for (int j = 0; j < 4; j++) { X[m + j] += vx * ds; Y[m + j] += vy * ds; }
            }
        }
        final float[] T = {1.04f, 0f, 0.95f, 0.72f};                          // finger length / palm length in the model (middle finger is left alone)
        for (int f = 0; f < 4; f++) {
            if (f == 1) continue;
            int m = 5 + f * 4;
            float len = 0f;
            for (int j = 0; j < 3; j++) len += (float) Math.hypot(X[m + j + 1] - X[m + j], Y[m + j + 1] - Y[m + j]);
            float ratio = len / pl;
            if (ratio < 0.05f) continue;
            float fac = Math.max(0.82f, Math.min(1.10f, 1f + (T[f] / ratio - 1f) * 0.5f));
            for (int j = 1; j < 4; j++) { X[m + j] = X[m] + (X[m + j] - X[m]) * fac; Y[m + j] = Y[m] + (Y[m + j] - Y[m]) * fac; }
        }
        float tl = 0f;
        for (int j = 1; j < 4; j++) tl += (float) Math.hypot(X[j + 1] - X[j], Y[j + 1] - Y[j]);
        float tr = tl / pl;
        if (tr > 0.05f) {
            float fac = Math.max(0.9f, Math.min(1.25f, 1f + (1.33f / tr - 1f) * 0.5f));
            for (int j = 2; j < 5; j++) { X[j] = X[1] + (X[j] - X[1]) * fac; Y[j] = Y[1] + (Y[j] - Y[1]) * fac; }
        }
    }

    private final float[] bodyQ = new float[42];
    /** v3.262: draws one hand's smooth silhouette (mode 6) into the red channel of the shape picture */
    private void drawBody(int hand, float[] X, float[] Y, float size, float grow, float hwS, float hhS) {
        float mnx = 1e9f, mny = 1e9f, mxx = -1e9f, mxy = -1e9f;
        for (int k = 0; k < 21; k++) {
            mnx = Math.min(mnx, X[k]); mxx = Math.max(mxx, X[k]); mny = Math.min(mny, Y[k]); mxy = Math.max(mxy, Y[k]);
            bodyQ[k * 2] = X[k] - X[0]; bodyQ[k * 2 + 1] = Y[k] - Y[0];
        }
        float pad = size * 0.40f + aaSoft + 2f;
        mnx -= pad; mxx += pad; mny -= pad; mxy += pad;
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glUseProgram(progBody);
        int ap = attr(progBody, "p", 0);
        GLES20.glEnableVertexAttribArray(ap);
        chainBuf.position(0);
        chainBuf.put(mnx / hwS).put(mny / hhS).put(mxx / hwS).put(mny / hhS).put(mnx / hwS).put(mxy / hhS).put(mxx / hwS).put(mxy / hhS);
        chainBuf.position(0);
        GLES20.glVertexAttribPointer(ap, 2, GLES20.GL_FLOAT, false, 8, chainBuf);
        GLES20.glUniform2f(ul(progBody, "sc"), hwS, hhS);
        GLES20.glUniform2f(ul(progBody, "org"), X[0], Y[0]);
        GLES20.glUniform2fv(ul(progBody, "q"), 21, bodyQ, 0);
        GLES20.glUniform2f(ul(progBody, "par"), size, grow);
        GLES20.glUniform1f(ul(progBody, "sf"), aaSoft);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(ap);
        GLES20.glDisable(GLES20.GL_BLEND);
    }

    // v3.259 (the see-through hand, mode 6): after the silhouette, each finger and the thumb is drawn as a tube into the green and blue channels of the same picture:
    // blue = where a tube is, green = how steeply its skin turns away at that point (0 in the middle, 1 at its edge). The tubes are drawn far to near, so where the
    // thumb crosses the palm (or a curled finger crosses another) the nearer one's edge shows as a thin bright line, like a rendered hand model.
    private final float[][] chX = new float[5][4], chY = new float[5][4], chR = new float[5][4];
    private final float[] chZ = new float[5], ohZ = new float[21];
    private final int[] chOrd = new int[5];

    private void drawChains(float[] r, int n, float hwS, float hhS) {
        GLES20.glColorMask(false, true, true, false);
        GLES20.glClearColor(0, 0, 0, 0);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glUseProgram(progChain);
        int ap = attr(progChain, "p", 0);
        GLES20.glEnableVertexAttribArray(ap);
        GLES20.glUniform2f(ul(progChain, "sc"), hwS, hhS);
        GLES20.glUniform1f(ul(progChain, "sf"), aaSoft);
        for (int i = 0; i < n; i++) {
            float[] X = ohX, Y = ohY, Z = ohZ;
            for (int k = 0; k < 21; k++) {
                float hx = r[1 + i * 63 + k * 3], hy = r[1 + i * 63 + k * 3 + 1];
                if (rot180) { hx = 1f - hx; hy = 1f - hy; }
                X[k] = (hx * 2f - 1f) * hwS * camScale; Y[k] = (1f - hy * 2f) * hhS * camScale;
                Z[k] = r[1 + i * 63 + k * 3 + 2];
            }
            float size = (float) Math.hypot(X[9] - X[0], Y[9] - Y[0]);
            if (size < 1e-3f) continue;
            float grow = Math.min(0.03f, handSpd * 0.03f);
            for (int c = 0; c < 5; c++) {
                int a0 = c < 4 ? 5 + c * 4 : 1;
                float z = 0f;
                for (int j = 0; j < 4; j++) {
                    int id = a0 + j;
                    chX[c][j] = X[id]; chY[c][j] = Y[id]; z += Z[id] * 0.25f;
                    chR[c][j] = c < 4 ? (SHP_FI[c] * 1.53f + grow) * size * (1f - 0.35f * (j / 3f)) : (BODY_TH[j] + grow) * size;
                }
                float dx = chX[c][3] - chX[c][2], dy = chY[c][3] - chY[c][2], l = (float) Math.hypot(dx, dy);
                if (l > 1e-3f) { chX[c][3] -= dx / l * 0.01f * size; chY[c][3] -= dy / l * 0.01f * size; }
                chZ[c] = z; chOrd[c] = c;
            }
            for (int a = 1; a < 5; a++) {                      // far (big z) first, near last
                int v = chOrd[a], b = a - 1;
                while (b >= 0 && chZ[chOrd[b]] < chZ[v]) { chOrd[b + 1] = chOrd[b]; b--; }
                chOrd[b + 1] = v;
            }
            for (int q = 0; q < 5; q++) {
                int c = chOrd[q];
                float[] cx = chX[c], cy = chY[c], cr = chR[c];
                float mnx = Math.min(Math.min(cx[0], cx[1]), Math.min(cx[2], cx[3])), mxx = Math.max(Math.max(cx[0], cx[1]), Math.max(cx[2], cx[3]));
                float mny = Math.min(Math.min(cy[0], cy[1]), Math.min(cy[2], cy[3])), mxy = Math.max(Math.max(cy[0], cy[1]), Math.max(cy[2], cy[3]));
                float pad = Math.max(Math.max(cr[0], cr[1]), Math.max(cr[2], cr[3])) + aaSoft + 2f;
                mnx -= pad; mxx += pad; mny -= pad; mxy += pad;
                chainBuf.position(0);
                chainBuf.put(mnx / hwS).put(mny / hhS).put(mxx / hwS).put(mny / hhS).put(mnx / hwS).put(mxy / hhS).put(mxx / hwS).put(mxy / hhS);
                chainBuf.position(0);
                GLES20.glVertexAttribPointer(ap, 2, GLES20.GL_FLOAT, false, 8, chainBuf);
                GLES20.glUniform2f(ul(progChain, "org"), cx[0], cy[0]);
                GLES20.glUniform2f(ul(progChain, "a1"), cx[1] - cx[0], cy[1] - cy[0]);
                GLES20.glUniform2f(ul(progChain, "a2"), cx[2] - cx[0], cy[2] - cy[0]);
                GLES20.glUniform2f(ul(progChain, "a3"), cx[3] - cx[0], cy[3] - cy[0]);
                GLES20.glUniform4f(ul(progChain, "rr"), cr[0], cr[1], cr[2], cr[3]);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            }
        }
        GLES20.glDisableVertexAttribArray(ap);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glColorMask(true, true, true, true);
    }

    // step 2 of the outline: a thin line along the middle of the blurred mask, drawn on the scene picture

    // v3.261: does each hand show its PALM (1) or its BACK (0) to the camera? The turn from index knuckle to little-finger knuckle runs one way for a left palm / right back and the other way for a left back / right palm,
    // so the hand's side (left/right) is needed too: with two hands in view the left one in the picture is the left hand; with one hand the model's own left/right guess is used (and held when it is unsure).
    private final float[] pmSm = {0f, 0f}, pmTgt = {0f, 0f};
    private void updatePalmness(float[] r, int n) {
        float ar = (float) Math.max(1, imgW) / Math.max(1, imgH);
        for (int i = 0; i < n && i < 2; i++) {
            int b = 1 + i * 63;
            float wx = r[b], wy = r[b + 1];
            float size = (float) Math.hypot((r[b + 27] - wx) * ar, r[b + 28] - wy);
            if (size < 1e-3f) continue;
            float v1x = (r[b + 15] - wx) * ar, v1y = r[b + 16] - wy, v2x = (r[b + 51] - wx) * ar, v2y = r[b + 52] - wy;
            float cr = (v1x * v2y - v1y * v2x) / (size * size);        // measured on real phone pictures (v3.265): > 0 = palm for a RIGHT hand, < 0 = palm for a LEFT hand
            float side = 0f;                                            // +1 left hand, -1 right hand, 0 not sure
            if (n >= 2) {
                boolean leftInPic = rot180 ? i == 1 : i == 0;
                side = leftInPic ? 1f : -1f;
            } else {
                float lf = cam.leftness(i);
                if (lf >= 0f && pmCal < 0f) lf = 1f - lf;
                if (lf >= 0f && Math.abs(lf - 0.5f) > 0.12f) side = lf > 0.5f ? 1f : -1f;
            }
            if (side != 0f && Math.abs(cr) > 0.04f) pmTgt[i] = Math.max(0f, Math.min(1f, 0.5f - side * cr * 4f));   // edge-on hands stay where they were
            pmSm[i] += (pmTgt[i] - pmSm[i]) * 0.2f;
        }
    }

    private void drawOutline(float[] r) {
        int n = (int) r[0];
        if (n <= 0 || !maskReady) return;
        float hwS = sceneW / 2f, hhS = sceneH / 2f;
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        // the thin outline only needs to be worked out around the hands, not over the whole picture (a big saving on a weak GPU)
        float bx0 = 1e9f, by0 = 1e9f, bx1 = -1e9f, by1 = -1e9f, mg = 0f;
        for (int i = 0; i < n; i++) {
            float sz0 = 0f;
            for (int k = 0; k < 21; k++) {
                float hx = r[1 + i * 63 + k * 3], hy = r[1 + i * 63 + k * 3 + 1];
                if (rot180) { hx = 1f - hx; hy = 1f - hy; }
                float px = (hx * 2f - 1f) * hwS * camScale + hwS, py = (1f - hy * 2f) * hhS * camScale + hhS;
                bx0 = Math.min(bx0, px); bx1 = Math.max(bx1, px); by0 = Math.min(by0, py); by1 = Math.max(by1, py);
            }
            sz0 = Math.max(bx1 - bx0, by1 - by0);
            mg = Math.max(mg, sz0 * 0.35f + 40f);
        }
        int sx0 = Math.max(0, (int) (bx0 - mg)), sy0 = Math.max(0, (int) (by0 - mg));
        int sx1 = Math.min(sceneW, (int) (bx1 + mg)), sy1 = Math.min(sceneH, (int) (by1 + mg));
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
        GLES20.glScissor(sx0, sy0, Math.max(1, sx1 - sx0), Math.max(1, sy1 - sy0));
        GLES20.glUseProgram(progRing);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, refTex[0]);
        GLES20.glUniform1i(ul(progRing, "tex"), 0);
        GLES20.glUniform2f(ul(progRing, "px"), 1f / maskW, 1f / maskH);
        GLES20.glUniform1f(ul(progRing, "rad"), (skel == 6 || skel == 7) ? 4.0f : 3.0f);     // the soft styles blur the shape a little more, so the line is smoother
        GLES20.glUniform1f(ul(progRing, "ha"), handAlpha);
        // for the glass look: where each wrist is and which way the hand points (in picture-height units), so the film and the line melt away down the forearm
        float asp = (float) sceneW / Math.max(1, sceneH);
        float[] hu = ringH;
        java.util.Arrays.fill(hu, 0f);
        hu[3] = 1f; hu[7] = 1f;
        float palmL = 0.12f;
        for (int i = 0; i < n && i < 2; i++) {
            float x0 = r[1 + i * 63], y0 = r[1 + i * 63 + 1], x9 = r[1 + i * 63 + 27], y9 = r[1 + i * 63 + 28];
            if (rot180) { x0 = 1f - x0; y0 = 1f - y0; x9 = 1f - x9; y9 = 1f - y9; }
            float ux0 = (x0 * 2f - 1f) * camScale * 0.5f + 0.5f, uy0 = 0.5f - (y0 * 2f - 1f) * camScale * 0.5f;
            float ux9 = (x9 * 2f - 1f) * camScale * 0.5f + 0.5f, uy9 = 0.5f - (y9 * 2f - 1f) * camScale * 0.5f;
            float dx = (ux9 - ux0) * asp, dy = uy9 - uy0, dl = (float) Math.hypot(dx, dy);
            if (dl < 1e-4f) { dx = 0f; dy = 1f; dl = 1f; }
            hu[i * 4] = ux0 * asp; hu[i * 4 + 1] = uy0; hu[i * 4 + 2] = dx / dl; hu[i * 4 + 3] = dy / dl;
            if (i == 0) palmL = Math.max(0.03f, dl); else palmL = (palmL + Math.max(0.03f, dl)) * 0.5f;
        }
        GLES20.glUniform4f(ul(progRing, "h0"), hu[0], hu[1], hu[2], hu[3]);
        GLES20.glUniform4f(ul(progRing, "h1"), hu[4], hu[5], hu[6], hu[7]);
        GLES20.glUniform3f(ul(progRing, "hs"), palmL * 1.15f, asp, n);
        updatePalmness(r, n);
        GLES20.glUniform2f(ul(progRing, "pm"), pmSm[0], pmSm[1]);
        GLES20.glUniform1f(ul(progRing, "gl"), skel == 7 ? 4f : skel == 5 ? 3f : skel == 6 ? (ghostFlat ? 5f : 2f) : (skel == 2 ? 1f : 0f));
        drawQuad(progRing);
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
        GLES20.glDisable(GLES20.GL_BLEND);
    }

    // ---- soft-edged lines and dots: every stroke is a small quad whose edge fades over ~1.5 px, so nothing looks jagged ----
    private float[] depthRot = null;
    private int progDepth; private final int[] depthTex = new int[1]; private int depthSeq = -1;
    /** v3.274: the depth map (cam.depth) over the camera picture: colour = distance (near = warm), shading + thin lines = bumps and dents */
    private void drawDepthOverlay() {
        NvDepth dp = cam.depth;
        if (dp == null || !dp.on || progDepth == 0) return;
        byte[] t = dp.tex; int seq = dp.texSeq;
        if (t == null || t.length != NvDepth.N * NvDepth.N) return;
        if (depthTex[0] == 0) {
            GLES20.glGenTextures(1, depthTex, 0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, depthTex[0]);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, depthTex[0]);
        if (seq != depthSeq) {
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, NvDepth.N, NvDepth.N, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, java.nio.ByteBuffer.wrap(t));
            depthSeq = seq;
            float[] rb = rotBefore(dp.texCapNs - (long) (camLagMs * 1_000_000L));
            depthRot = rb == null ? null : rb.clone();
        }
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glUseProgram(progDepth);
        GLES20.glUniform1i(ul(progDepth, "dt"), 0);
        GLES20.glUniform1f(ul(progDepth, "zs"), camScale);
        GLES20.glUniform1f(ul(progDepth, "rf"), rot180 ? 1f : 0f);
        GLES20.glUniform1f(ul(progDepth, "op"), Math.max(0.1f, Math.min(0.95f, dp.opacity)));
        GLES20.glUniform2f(ul(progDepth, "px"), 1f / NvDepth.N, 1f / NvDepth.N);
        {
            float[] fr = depthRot, rn0 = rotView;
            boolean wp = reproj && fr != null && rn0 != null;
            if (wp) {
                for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) {
                    float sum = 0f;
                    for (int k = 0; k < 3; k++) sum += fr[k * 4 + i] * rn0[k * 4 + j];
                    dm3[j * 3 + i] = sum;
                }
                GLES20.glUniformMatrix3fv(ul(progDepth, "dm"), 1, false, dm3, 0);
                GLES20.glUniform2f(ul(progDepth, "tn"), tanH, tanV);
            }
            GLES20.glUniform1f(ul(progDepth, "wp"), wp ? 1f : 0f);
        }
        drawQuad(progDepth);
        GLES20.glDisable(GLES20.GL_BLEND);
    }

    private int progAA;
    private float aaFade = 1f;
    private FloatBuffer aaBuf, chainBuf;
    private int progChain, progBody;
    private int aaN = 0;
    private float aaSoft = 1.5f;

    private void aaBegin() { aaBuf.position(0); aaN = 0; }

    // v3.256: hand shape numbers (fractions of the hand size = wrist to middle knuckle)
    private static final float[] SHP_FI = {0.085f, 0.085f, 0.078f, 0.068f};     // finger radius at the knuckle: index, middle, ring, little
    private static final float SHP_FS = 1.40f;                                     // all fingers a little fuller than the first guess
    private static final float[] BODY_TH = {0.15f, 0.13f, 0.115f, 0.10f};      // v3.270: thumb radius of the see-through hand, fitted to the user's real thumb
    private static final float[] SHP_TH = {0.10f, 0.105f, 0.095f, 0.08f};          // thumb radius at its 4 joints
    private static final float SHP_THS = 1.55f;                                    // the thumb is much thicker than a finger
    private static final float SHP_PALM = 0.14f, SHP_WRIST = 0.347f, SHP_WEB = 0.06f;
    private final float[] pvx = new float[8], pvy = new float[8];

    /** a stroke that gets narrower (or wider) from r0 to r1 along its way: n short round strokes of steadily changing width */
    private void aaTap(float ax, float ay, float bx, float by, float r0, float r1, int n) {
        for (int k = 0; k < n; k++) {
            float t0 = k / (float) n, t1 = (k + 1) / (float) n, r = r0 + (r1 - r0) * (t0 + t1) * 0.5f;
            aaSeg(ax + (bx - ax) * t0, ay + (by - ay) * t0, ax + (bx - ax) * t1, ay + (by - ay) * t1, Math.max(3f, r));
        }
    }

    /** fills a flat shape (corners in pvx/pvy) with many overlapping strokes that run from its edge to its middle */
    private void aaPoly(int n, float hw) {
        float gx = 0f, gy = 0f;
        for (int i = 0; i < n; i++) { gx += pvx[i]; gy += pvy[i]; }
        gx /= n; gy /= n;
        for (int k = 0; k < n; k++) {
            int k2 = (k + 1) % n;
            for (int j = 0; j < 6; j++) {
                float t = j / 6f, ex = pvx[k] + (pvx[k2] - pvx[k]) * t, ey = pvy[k] + (pvy[k2] - pvy[k]) * t;
                float dx = gx - ex, dy = gy - ey, l = (float) Math.hypot(dx, dy);
                if (l < 1e-3f) continue;
                float sc = Math.min(hw, l * 0.5f) / l;
                aaSeg(ex + dx * sc, ey + dy * sc, gx, gy, hw);
            }
        }
    }

    // one rounded stroke from (x0,y0) to (x1,y1), half width hw, all in scene pixels centred on the picture
    private void aaSeg(float x0, float y0, float x1, float y1, float hw) {
        if ((aaN + 6) * 6 > aaBuf.capacity()) return;                  // the buffer is full: skip the stroke rather than crash
        float dx = x1 - x0, dy = y1 - y0;
        float len = (float) Math.hypot(dx, dy);
        if (len < 1e-3f) { dx = 1f; dy = 0f; len = 0f; } else { dx /= len; dy /= len; }
        float nx = -dy, ny = dx;
        float hwS = sceneW / 2f, hhS = sceneH / 2f;
        float lh = len / hw;
        float pad = hw + aaSoft;
        float pa = pad / hw;
        // the four corners go into a fixed array (nothing new is made here: this runs dozens of times every frame)
        float[] c = aaC;
        c[0] = x0 - dx * pad + nx * pad;  c[1] = y0 - dy * pad + ny * pad;  c[2] = -pa;      c[3] = pa;
        c[4] = x0 - dx * pad - nx * pad;  c[5] = y0 - dy * pad - ny * pad;  c[6] = -pa;      c[7] = -pa;
        c[8] = x1 + dx * pad + nx * pad;  c[9] = y1 + dy * pad + ny * pad;  c[10] = lh + pa; c[11] = pa;
        c[12] = x1 + dx * pad - nx * pad; c[13] = y1 + dy * pad - ny * pad; c[14] = lh + pa; c[15] = -pa;
        for (int k : AA_IDX) {
            int o = k * 4;
            aaBuf.put(c[o] / hwS).put(c[o + 1] / hhS).put(c[o + 2]).put(c[o + 3]).put(lh).put(hw);
            aaN++;
        }
    }
    private final float[] aaC = new float[16];
    private static final int[] AA_IDX = {0, 1, 2, 1, 3, 2};
    private final float[] ohX = new float[21], ohY = new float[21];

    private void aaFlush(float cr, float cg, float cb) {
        if (aaN == 0) return;
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glUseProgram(progAA);
        int ap = attr(progAA, "p", 0), aq = attr(progAA, "q", 1);
        GLES20.glEnableVertexAttribArray(ap);
        GLES20.glEnableVertexAttribArray(aq);
        aaBuf.position(0);
        GLES20.glVertexAttribPointer(ap, 2, GLES20.GL_FLOAT, false, 24, aaBuf);
        aaBuf.position(2);
        GLES20.glVertexAttribPointer(aq, 4, GLES20.GL_FLOAT, false, 24, aaBuf);
        GLES20.glUniform3f(ul(progAA, "col"), cr, cg, cb);
        GLES20.glUniform1f(ul(progAA, "sf"), aaSoft);
        GLES20.glUniform1f(ul(progAA, "fade"), aaFade);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, aaN);
        GLES20.glDisableVertexAttribArray(ap);
        GLES20.glDisableVertexAttribArray(aq);
        GLES20.glDisable(GLES20.GL_BLEND);
        aaBuf.position(0);
        aaN = 0;
    }

    private void drawSkeleton(float[] r) {
        int n = (int) r[0];
        if (n <= 0) return;
        float u = sceneH / 540f;
        float hwS = sceneW / 2f, hhS = sceneH / 2f;
        for (int i = 0; i < n; i++) {
            float[] X = ohX, Y = ohY;
            for (int k = 0; k < 21; k++) {
                float hx = r[1 + i * 63 + k * 3], hy = r[1 + i * 63 + k * 3 + 1];
                if (rot180) { hx = 1f - hx; hy = 1f - hy; }
                X[k] = (hx * 2f - 1f) * hwS * camScale; Y[k] = (1f - hy * 2f) * hhS * camScale;
            }
            aaBegin();
            for (int b = 0; b < BONES.length; b += 2) aaSeg(X[BONES[b]], Y[BONES[b]], X[BONES[b + 1]], Y[BONES[b + 1]], 5f * u);
            aaFlush(0.0f, 0.45f, 0.62f);
            aaBegin();
            for (int b = 0; b < BONES.length; b += 2) aaSeg(X[BONES[b]], Y[BONES[b]], X[BONES[b + 1]], Y[BONES[b + 1]], 2.4f * u);
            aaFlush(0.45f, 1f, 1f);
            aaBegin();
            for (int k = 0; k < 21; k++) aaSeg(X[k], Y[k], X[k], Y[k], 5.5f * u);
            aaFlush(1f, 1f, 1f);
        }
    }

    @Override public void onDrawFrame(GL10 gl) {
        int cap = fpsCap;
        if (cap > 0) {                                     // slow down: wait until it is time for the next picture
            long target = 1_000_000_000L / cap;
            long el = System.nanoTime() - lastFrameNs;
            if (el < target) { try { Thread.sleep((target - el) / 1_000_000L, (int) ((target - el) % 1_000_000L)); } catch (Throwable ignored) { } }
        }
        lastFrameNs = System.nanoTime();
        long now = System.nanoTime() / 1000000L;
        fc++;
        if (ft0 == 0) ft0 = now;
        if (now - ft0 >= 1000) {
            fps = fc * 1000f / (now - ft0); fc = 0; ft0 = now;
            // automatic picture size: step down 10 % when the frame rate is clearly under what we aim at, step up when it is at the aim for a while
            float aim = cap > 0 ? cap : 60f;
            if (autoRes) {
                if (fps < aim * 0.9f && now - lastScaleT > 2500 && sceneScale > 0.61f) { sceneScale = Math.max(0.6f, sceneScale - 0.1f); sceneW = 0; lastScaleT = now; }
                else if (fps >= aim - 1.5f && sceneScale < 0.99f && now - lastScaleT > 9000) { sceneScale = Math.min(1f, sceneScale + 0.1f); sceneW = 0; lastScaleT = now; }
            } else if (sceneScale < 1f) { sceneScale = 1f; sceneW = 0; }
        }

        updateView();
        pmark(0);
        int iw = imgW, ih = imgH;
        if (iw <= 0 || ih <= 0) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            GLES20.glViewport(0, 0, vw, vh);
            GLES20.glClearColor(0, 0, 0, 1);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            return;
        }
        if (sceneW == 0) makeScene(iw, ih);
        boolean upd;
        synchronized (lock) { upd = newFrame; newFrame = false; }
        if (upd && st != null) {
            try { st.updateTexImage(); st.getTransformMatrix(stm); } catch (Throwable ignored) { }
            // how old is this picture? the camera stamps it with the time it was taken; if that stamp makes sense, use it instead of a guess
            long lagNs = (long) camLagMs * 1_000_000L;
            try {
                long age = android.os.SystemClock.elapsedRealtimeNanos() - st.getTimestamp();
                if (age > 8_000_000L && age < 350_000_000L) {
                    camLagMeasured = camLagMeasured <= 0f ? age / 1e6f : camLagMeasured + (age / 1e6f - camLagMeasured) * 0.15f;     // (only shown in the settings)
                    lagNs = age;                                   // this very picture's own age: smoothing it would only add the jitter of when the screen happened to pick it up
                } else camLagMeasured = 0f;
            } catch (Throwable ignored) { camLagMeasured = 0f; }
            NvMotion mo2 = motion;
            lagNs += (long) camOffMs * 1_000_000L;
            if (mo2 != null) lagNs += (long) (mo2.offMs * 1e6f);           // how much older the picture really is than its time says (found by NvLagTune, the camera against the turn sensor)
            frameRot = reproj ? rotBefore(System.nanoTime() - lagNs) : null;
        }
        int pc = panoCmd;
        if (pc != 0) {
            panoCmd = 0;
            if (pc == 2) { panoOn = false; panoBmp = null; }
            else {
                android.graphics.Bitmap pb = panoBmp; panoBmp = null;
                if (pb != null) {
                    try {
                        int[] mx = new int[1];
                        GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, mx, 0);
                        int lim = Math.max(1024, mx[0]);
                        if (pb.getWidth() > lim) {
                            android.graphics.Bitmap b2 = android.graphics.Bitmap.createScaledBitmap(pb, lim, Math.max(1, (int) ((long) pb.getHeight() * lim / pb.getWidth())), true);
                            pb.recycle(); pb = b2;
                        }
                        if (panoTex == 0) { int[] t = new int[1]; GLES20.glGenTextures(1, t, 0); panoTex = t[0]; }
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, panoTex);
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
                        android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, pb, 0);
                        pb.recycle();
                        float[] m = rotView;                              // the picture's middle is where you are looking now
                        panoLon0 = -(float) Math.atan2(-m[2], -m[6]);
                        panoOn = true;
                    } catch (Throwable t) { panoOn = false; }
                }
            }
        }
        predictNow(now);                                    // where the hand is on screen right now (needed first: the outline mask is made before the scene picture)
        try { ilyUpdate(now); } catch (Throwable ignored) { ilyProg = 0f; }
        final boolean hide3 = h3.mode > 0 && h3.hideCam;     // 3D mode: the camera's own outline / skeleton of the hand is not shown, the 3D hand is
        cam.noCut = hide3 || (skel >= 5 && !tipFix);                                    // ... and the heavy cutting of the hand out of the camera's pixels is not done at all
        if (skel >= 5 && !hide3) {
            try { renderShapeMask(dispDraw); } catch (Throwable ignored) { maskReady = false; }   // the hand shape is drawn from the 21 model points alone: no camera pixels, so no lag from the cut-out and no mistakes when the room has the colour of the skin
        } else if (skel >= 2 && skel <= 4 && !hide3) {
            renderMask(dispDraw);
            if (maskReady) {                                          // the same for every hand mode: the shape is checked against the skin colour of the camera picture, so it sticks to the real hand
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, refFbo[0]);
                GLES20.glViewport(0, 0, maskW, maskH);
                GLES20.glClearColor(0, 0, 0, 0);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                if (handBox(dispDraw, skel == 4, maskW, maskH)) {         // the hand check is only worked out round the hands (on a weak GPU the whole picture used to be worked out each frame)
                    GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
                    GLES20.glScissor(scBox[0], scBox[1], scBox[2], scBox[3]);
                    drawCamera(2);
                    GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
                }
            }
        } else maskReady = false;
        pmark(1);
        // 1) scene picture: camera (or the 360 picture) + hand skeleton
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0]);
        GLES20.glViewport(0, 0, sceneW, sceneH);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);         // always start clean: the GPU then does not have to load last frame's picture back in
        if (panoOn && panoTex != 0) {
            float[] m = rotView;
            rm3[0] = m[0]; rm3[1] = m[1]; rm3[2] = m[2]; rm3[3] = m[4]; rm3[4] = m[5]; rm3[5] = m[6]; rm3[6] = m[8]; rm3[7] = m[9]; rm3[8] = m[10];
            GLES20.glUseProgram(progPano);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, panoTex);
            GLES20.glUniform1i(ul(progPano, "tex"), 0);
            GLES20.glUniform2f(ul(progPano, "tn"), tanH, tanV);
            GLES20.glUniformMatrix3fv(ul(progPano, "rm"), 1, false, rm3, 0);
            GLES20.glUniform1f(ul(progPano, "lon0"), panoLon0);
            drawQuad(progPano);
        } else if (h3.mode == 3 && !cinema && h3.drawScene(mP, rotView, sux, suy, suz)) {
            // the 3D place (sky, floor, towers) is drawn by Nv3DHands, as real 3D: it turns and moves with the head
        } else if ((envScene == 1 || h3.mode == 3) && !cinema) {
            float[] m = rotView;
            rm3[0] = m[0]; rm3[1] = m[1]; rm3[2] = m[2]; rm3[3] = m[4]; rm3[4] = m[5]; rm3[5] = m[6]; rm3[6] = m[8]; rm3[7] = m[9]; rm3[8] = m[10];
            GLES20.glUseProgram(progCity);
            GLES20.glUniform2f(ul(progCity, "tn"), tanH, tanV);
            GLES20.glUniformMatrix3fv(ul(progCity, "rm"), 1, false, rm3, 0);
            GLES20.glUniform3f(ul(progCity, "eo"), sux, suy, 1.15f);
            drawQuad(progCity);
        } else if (cinema) {
            GLES20.glClearColor(0.01f, 0.01f, 0.015f, 1f);          // the room goes dark: only the screen is left
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        } else {
        drawCamera(false);
        try { drawDepthOverlay(); } catch (Throwable ignored) { }
        }
        pmark(2);
        draw3D();
        pmark(3);
        computePanel();
        cursor();
        drawWins();
        drawBars();
        pmark(4);
        if (h3.mode > 0 && !cinema) {
            try { h3.frame(mP, rotView, dispDraw, handAlpha, rot180, tanH, tanV, sux, suy, suz, now); } catch (Throwable ignored) { }
        }
        if (!hide3) {
            if (skel == 4 && maskReady) drawCamera(true);
            if (skel == 1) drawSkeleton(dispDraw); else if (skel == 2 || skel == 3 || skel >= 5) drawOutline(dispDraw);
        }
        drawCursor();
        pmark(5);

        // 2) screen: mono or split, with lens warp
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glClearColor(0, 0, 0, 1);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(progFin);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, sceneTex[0]);
        GLES20.glUniform1i(ul(progFin, "tex"), 0);
        boolean s = stereo;
        int eyes = s ? 2 : 1;
        int ew = vw / eyes;
        float ea = (float) ew / vh, sa = (float) sceneW / sceneH;
        float scx = ea < sa ? ea / sa : 1f, scy = ea < sa ? 1f : sa / ea;
        GLES20.glUniform2f(ul(progFin, "sc"), scx, scy);
        GLES20.glUniform1f(ul(progFin, "k"), LENS_K[Math.max(0, Math.min(3, lens))]);
        GLES20.glUniform1f(ul(progFin, "ca"), stereo ? chroma : 0f);
        int ush = ul(progFin, "sh");
        for (int e = 0; e < eyes; e++) {
            GLES20.glViewport(e * ew, 0, ew, vh);
            GLES20.glUniform1f(ush, eyes == 2 ? (e == 0 ? -eyeShift : eyeShift) : 0f);   // each eye's picture is moved towards the nose so its middle sits in front of that lens
            drawQuad(progFin);
        }
        pmark(6);
        pend();
    }
}
