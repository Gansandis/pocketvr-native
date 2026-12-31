package com.pocketvr.app;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;

/**
 * v5.1: Native 60 FPS 3D Spatial Liquid Glass MR Desktop window (implements NvContent).
 * Renders live PC desktop video inside a sleek frosted-glass rounded 3D window that can be
 * grabbed, moved, resized, and clicked with your hand — while head turning stays locked 60 FPS
 * and all PocketVR mobile apps, menus, games, and Liquid Glass hands remain 100% active.
 */
public final class NvPcDesktop implements NvContent {
    public static final int W = 960;
    public static final int H = 606;
    private static final int PAD_X = 14;
    private static final int BAR_H = 44;
    private static final int BOT_H = 26;
    private static final int CONTENT_W = W - PAD_X * 2;
    private static final int CONTENT_H = H - BAR_H - BOT_H;

    private final NvPcLink pcLink;
    public Runnable onClose;

    private final Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
    private final Canvas cv = new Canvas(bmp);
    private final Paint pBg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pRim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pTxt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pImg = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint pCur = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final RectF cardR = new RectF(2, 2, W - 2, H - 2);
    private final RectF screenR = new RectF(PAD_X, BAR_H, W - PAD_X, BAR_H + CONTENT_H);
    private final RectF closeR = new RectF(W - 44, 8, W - 12, 36);
    private final Path clipCard = new Path();
    private final Path clipScreen = new Path();

    private volatile boolean dirty = true;
    private int lastDeskSeq = -1;
    private boolean dragging = false;
    private long lastHandleMs = 0L;
    private float curX = -1f, curY = -1f;
    private boolean curValid = false;
    private boolean curPinch = false;
    private boolean prevPinch = false;
    private long lastRedrawMs = 0L;

    public NvPcDesktop(NvPcLink pcLink) {
        this.pcLink = pcLink;
        clipCard.addRoundRect(cardR, 26f, 26f, Path.Direction.CW);
        clipScreen.addRoundRect(screenR, 14f, 14f, Path.Direction.CW);

        pRim.setStyle(Paint.Style.STROKE);
        pTxt.setColor(0xFFF0F6FF);
        pTxt.setTextSize(19f);
        pTxt.setFakeBoldText(true);
        redraw(null);
    }

    @Override
    public Bitmap bitmap() {
        return bmp;
    }

    @Override
    public boolean takeDirty() {
        try {
            int seq = pcLink != null ? pcLink.getDesktopSeq() : -1;
        long now = System.currentTimeMillis();
        if (seq != lastDeskSeq && pcLink != null && pcLink.hasDesktop()) {
            Bitmap d = pcLink.copyLatestDesktop();
            if (d != null) {
                redraw(d);
                d.recycle();
                lastDeskSeq = seq;
                lastRedrawMs = now;
                dirty = false;
                return true;
            }
        } else if (dirty || (now - lastRedrawMs > 600L)) {
            Bitmap d = (pcLink != null && pcLink.hasDesktop()) ? pcLink.copyLatestDesktop() : null;
            redraw(d);
            if (d != null) d.recycle();
            lastRedrawMs = now;
            dirty = false;
            return true;
        }
        } catch (Throwable ignored) { }
        return false;
    }

    @Override
    public void markDirty() {
        dirty = true;
    }

    @Override
    public void update(boolean valid, float x, float y, boolean pinch) {
        curValid = valid;
        curX = x;
        curY = y;
        curPinch = pinch;
        boolean clicked = valid && pinch && !prevPinch;

        if (valid) {
            // Top bar or bottom grab pill triggers window move handle
            if ((y >= 0 && y <= BAR_H && !closeR.contains(x, y)) || (y >= H - BOT_H - 12 && y <= H)) {
                lastHandleMs = System.currentTimeMillis();
            }
            if (clicked && closeR.contains(x, y)) {
                if (onClose != null) onClose.run();
                prevPinch = pinch;
                return;
            }
            if (!dragging && screenR.contains(x, y) && pcLink != null && pcLink.connected) {
                float nx = (x - screenR.left) / Math.max(1f, screenR.width());
                float ny = (y - screenR.top) / Math.max(1f, screenR.height());
                pcLink.sendMouse(nx, ny, pinch);
                dirty = true;
            }
        }
        prevPinch = pinch;
    }

    @Override
    public boolean handleRecent() {
        return (System.currentTimeMillis() - lastHandleMs) < 350L;
    }

    @Override
    public void setDragging(boolean d) {
        dragging = d;
        dirty = true;
    }

    @Override
    public boolean inGrip(float x, float y) {
        return (x >= W - 56 && y >= H - 56) || (x <= 56 && y >= H - 56);
    }

    @Override
    public boolean covers(float x, float y) {
        return x >= 0 && x <= W && y >= 0 && y <= H;
    }

    private void redraw(Bitmap desk) {
        bmp.eraseColor(Color.TRANSPARENT);
        cv.save();
        cv.clipPath(clipCard);

        // Frosted Liquid Glass translucent background
        pBg.setShader(new LinearGradient(0, 0, 0, H,
                new int[]{0xD01B273B, 0xC4111826, 0xD8152033},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        cv.drawRect(cardR, pBg);
        pBg.setShader(null);

        // Top glass sheen highlight
        pBg.setColor(0x28FFFFFF);
        cv.drawRect(0, 0, W, BAR_H * 0.55f, pBg);

        // Window traffic-light dots
        pBg.setColor(0xFFF2635F); cv.drawCircle(28, 22, 6.5f, pBg);
        pBg.setColor(0xFFF6C048); cv.drawCircle(48, 22, 6.5f, pBg);
        pBg.setColor(0xFF5AD078); cv.drawCircle(68, 22, 6.5f, pBg);

        // Title + Live connection status
        String st = (pcLink != null && pcLink.connected)
                ? ("MR Desktop  •  " + pcLink.status)
                : "MR Desktop  •  รอคอมเชื่อม (รัน pc\\run_connect_phone.bat)";
        pTxt.setColor(0xFFF2F7FF);
        pTxt.setTextSize(18f);
        cv.drawText(st, 90, 28, pTxt);

        // Close button pill
        pBg.setColor(curValid && closeR.contains(curX, curY) ? 0xCCE04858 : 0x55FFFFFF);
        cv.drawRoundRect(closeR, 10f, 10f, pBg);
        pTxt.setColor(Color.WHITE);
        pTxt.setTextSize(16f);
        cv.drawText("✕", closeR.centerX() - 6f, closeR.centerY() + 6f, pTxt);

        // Desktop live frame or waiting placeholder
        cv.save();
        cv.clipPath(clipScreen);
        if (desk != null && !desk.isRecycled()) {
            cv.drawBitmap(desk, new Rect(0, 0, desk.getWidth(), desk.getHeight()), screenR, pImg);
        } else {
            pBg.setColor(0xE80D131F);
            cv.drawRect(screenR, pBg);
            pTxt.setColor(0xFF9AC5FF);
            pTxt.setTextSize(26f);
            cv.drawText("PocketVR MR Desktop (60 FPS)", screenR.left + 40, screenR.centerY() - 18, pTxt);
            pTxt.setColor(0xFFB8C7DC);
            pTxt.setTextSize(19f);
            String ep = pcLink != null ? pcLink.hostEndpoint() : "LAN:9876";
            cv.drawText("เปิด pc\\run_connect_phone.bat บนคอม (LAN Host " + ep + ")", screenR.left + 40, screenR.centerY() + 20, pTxt);
        }
        cv.restore();

        // Inner screen glass border
        pRim.setColor(0x55C8E4FF);
        pRim.setStrokeWidth(1.5f);
        cv.drawRoundRect(screenR, 14f, 14f, pRim);

        // VisionOS bottom pill grab handle + resize corner hint
        pBg.setColor(dragging ? 0xFF8CE2FF : 0xB0D8E8FF);
        cv.drawRoundRect(new RectF(W * 0.5f - 78, H - 15, W * 0.5f + 78, H - 8), 4f, 4f, pBg);
        pRim.setColor(0x88B8D8FF);
        pRim.setStrokeWidth(2.5f);
        cv.drawArc(new RectF(W - 34, H - 34, W - 8, H - 8), 0, 90, false, pRim);

        // Liquid Glass cursor dot on MR Desktop
        if (curValid && screenR.contains(curX, curY)) {
            pCur.setStyle(Paint.Style.FILL);
            pCur.setColor(curPinch ? 0xE67CE8FF : 0xAAFFFFFF);
            cv.drawCircle(curX, curY, curPinch ? 8f : 6f, pCur);
            pCur.setStyle(Paint.Style.STROKE);
            pCur.setStrokeWidth(2f);
            pCur.setColor(Color.WHITE);
            cv.drawCircle(curX, curY, curPinch ? 13f : 9f, pCur);
        }

        cv.restore();

        // Crisp outer Liquid Glass specular rim
        pRim.setColor(dragging ? 0xFF8AE4FF : 0xCCE8F4FF);
        pRim.setStrokeWidth(2.5f);
        cv.drawRoundRect(cardR, 26f, 26f, pRim);
    }
}
