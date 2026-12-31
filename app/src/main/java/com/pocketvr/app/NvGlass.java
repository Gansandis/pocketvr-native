package com.pocketvr.app;

import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;

/**
 * Universal Apple visionOS / Liquid Glass visual system shared by every PocketVR floating window,
 * dock, browser bar, keyboard, settings panel, and MR Desktop.
 */
final class NvGlass {
    private NvGlass() { }

    static final Typeface REG = Typeface.create("sans-serif", Typeface.NORMAL);
    static final Typeface MED = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    static final int TEXT = 0xFFFFFFFF;          // main text
    static final int TEXT2 = 0xCCFFFFFF;         // secondary text (80 %)
    static final int FILL = 0x26FFFFFF;          // a resting glass control (15 %)
    static final int FILL_HOT = 0x45FFFFFF;      // pointed at (27 %)
    static final int FILL_ON = 0x5CFFFFFF;       // chosen (36 %)
    static final int FILL_PRESS = 0x78FFFFFF;    // pressed (47 %)
    static final int RING = 0xE6FFFFFF;          // bright specular ring on hover
    static final int ACCENT = 0xFF0A84FF;        // blue
    static final int GREEN = 0xFF34C759;         // switch on

    /**
     * Liquid Glass panel: translucent frosted ice body, luminous top specular refraction band,
     * soft cool-ice bottom bounce, inner hairline highlight, and crisp pure-white outer glass rim.
     */
    static void panel(Canvas cv, Paint p, RectF r, float rad, float u) {
        // Clamp alpha so panels always stay authentically translucent Liquid Glass
        int a = Math.max(0x6C, Math.min(NvUi.glass, 0xA6));
        int aTop = Math.min(255, a + 0x10);
        int aBot = Math.max(0x58, a - 0x0C);

        // 1) Frosted translucent body (cool luminous slate-ice)
        p.setShader(new LinearGradient(
                r.left, r.top, r.right * 0.25f + r.left * 0.75f, r.bottom,
                new int[]{(aTop << 24) | 0x52607A, (a << 24) | 0x2F3B52, (aBot << 24) | 0x1E273A},
                new float[]{0f, 0.52f, 1f}, Shader.TileMode.CLAMP));
        p.setStyle(Paint.Style.FILL);
        cv.drawRoundRect(r, rad, rad, p);

        // 2) Top glossy specular refraction sheen
        p.setShader(new LinearGradient(
                0, r.top, 0, r.top + r.height() * 0.44f,
                new int[]{0x48FFFFFF, 0x16DCEEFF, 0x00FFFFFF},
                new float[]{0f, 0.42f, 1f}, Shader.TileMode.CLAMP));
        cv.drawRoundRect(r, rad, rad, p);

        // 3) Subtle bottom cool-glass internal bounce
        p.setShader(new LinearGradient(
                0, r.bottom - r.height() * 0.24f, 0, r.bottom,
                0x00FFFFFF, 0x1CB8DCFF, Shader.TileMode.CLAMP));
        cv.drawRoundRect(r, rad, rad, p);

        // 4) Soft inner frosted highlight ring
        RectF inner = new RectF(r.left + 1.5f * u, r.top + 1.5f * u, r.right - 1.5f * u, r.bottom - 1.5f * u);
        if (inner.width() > 4f && inner.height() > 4f) {
            p.setShader(new LinearGradient(0, inner.top, 0, inner.bottom, 0x55FFFFFF, 0x14A8D4FF, Shader.TileMode.CLAMP));
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1.0f * u);
            cv.drawRoundRect(inner, Math.max(0f, rad - 1.5f * u), Math.max(0f, rad - 1.5f * u), p);
        }

        // 5) Crisp outer Liquid Glass specular rim (brightest at top & diagonal edge)
        p.setShader(new LinearGradient(
                r.left, r.top, r.right * 0.35f + r.left * 0.65f, r.bottom,
                new int[]{0xEBFFFFFF, 0x62C8E4FF, 0x99FFFFFF},
                new float[]{0f, 0.50f, 1f}, Shader.TileMode.CLAMP));
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2.0f * u);
        cv.drawRoundRect(r, rad, rad, p);
        p.setShader(null);
        p.setStyle(Paint.Style.FILL);
    }

    static void fill(Canvas cv, Paint p, RectF r, int color, float rad) {
        p.setShader(null); p.setStyle(Paint.Style.FILL); p.setColor(color);
        cv.drawRoundRect(r, rad, rad, p);
    }

    static void ring(Canvas cv, Paint p, RectF r, int color, float w, float rad) {
        p.setShader(null); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(w); p.setColor(color);
        cv.drawRoundRect(r, rad, rad, p);
        p.setStyle(Paint.Style.FILL);
    }

    /** a control on the glass: fill by state, hairline rim, and a ring when pointed at */
    static void control(Canvas cv, Paint p, RectF r, float rad, float u, boolean on, boolean hot, boolean pressed) {
        controlA(cv, p, r, rad, u, on, hot ? 1f : 0f, pressed ? 1f : 0f);
    }

    static int lerp(int a, int b, float t) {
        t = Math.max(0f, Math.min(1f, t));
        int out = 0;
        for (int sh = 0; sh <= 24; sh += 8) {
            int ca = (a >>> sh) & 0xFF, cb = (b >>> sh) & 0xFF;
            out |= (Math.round(ca + (cb - ca) * t) & 0xFF) << sh;
        }
        return out;
    }

    /** same, with the pointed-at and pressed states as 0..1 amounts that are eased by the caller (so the change glides instead of jumping) */
    static void controlA(Canvas cv, Paint p, RectF r, float rad, float u, boolean on, float hot, float press) {
        int base = on ? FILL_ON : FILL;
        int c = lerp(base, on ? 0x6EFFFFFF : FILL_HOT, hot);
        c = lerp(c, FILL_PRESS, press);
        fill(cv, p, r, c, rad);
        // subtle top highlight inside each glass pill control
        p.setShader(new LinearGradient(0, r.top, 0, r.top + r.height() * 0.55f, 0x2AFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
        p.setStyle(Paint.Style.FILL);
        cv.drawRoundRect(r, rad, rad, p);
        p.setShader(null);
        ring(cv, p, r, lerp(on ? 0xCCFFFFFF : 0x4AFFFFFF, RING, hot), (1.3f + 1.2f * hot) * u, rad);
    }

    /** a circle badge (an icon on a soft coloured disc) */
    static void badge(Canvas cv, Paint p, RectF r, int c1, int c2) {
        p.setShader(new LinearGradient(0, r.top, 0, r.bottom, c1, c2, Shader.TileMode.CLAMP));
        p.setStyle(Paint.Style.FILL);
        cv.drawOval(r, p);
        p.setShader(null);
    }

    static void font(Paint p, boolean medium) { p.setTypeface(medium ? MED : REG); }
}
