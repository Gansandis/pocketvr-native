package com.pocketvr.app;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Pre-launch & in-session Mode Switcher overlay for PocketVR.
 *   0 = Standalone (Phone VR/MR)
 *   1 = PC Link Client (Phone connects to PC server over Wi-Fi / Manual IP / USB)
 *   2 = LAN Host Offload (Phone opens TCP :9876 on LAN so a PC/worker connects to it and processes VR for the phone)
 */
public final class NvLauncher {
    public static final int MODE_STANDALONE = 0;
    public static final int MODE_PC_LINK = 1;
    public static final int MODE_LAN_HOST = 2;

    public interface Callback {
        void onStartMode(int mode, boolean useUsb, String manualIp, boolean stereo);
    }

    private final Context ctx;
    private final Callback cb;
    private final FrameLayout overlay;
    private final TextView tvIpInfo;
    private final TextView tvLanHint;
    private final LinearLayout[] modeCards = new LinearLayout[3];
    private final LinearLayout pcOptsBox;
    private final EditText etPcIp;
    private final Button btnConnType;
    private final Button btnStereo;
    private final Button btnStart;

    private int selectedMode = MODE_LAN_HOST;
    private boolean useUsb = false;
    private boolean stereo = false;
    private boolean startedOnce = false;

    public NvLauncher(Context ctx, Callback cb) {
        this.ctx = ctx;
        this.cb = cb;

        overlay = new FrameLayout(ctx);
        overlay.setBackgroundColor(0xCC090E18);
        overlay.setClickable(true);
        overlay.setFocusable(true);

        ScrollView scroll = new ScrollView(ctx);
        scroll.setFillViewport(true);
        overlay.addView(scroll, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = dp(18);
        root.setPadding(pad, dp(14), pad, dp(14));
        scroll.addView(root, new FrameLayout.LayoutParams(-1, -2));

        LinearLayout hdr = new LinearLayout(ctx);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(hdr, new LinearLayout.LayoutParams(-1, -2));

        TextView title = new TextView(ctx);
        title.setText("PocketVR v5.0 • Liquid Glass");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        title.setTypeface(null, Typeface.BOLD);
        hdr.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));

        tvIpInfo = new TextView(ctx);
        tvIpInfo.setTextColor(0xFF8CC8FF);
        tvIpInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hdr.addView(tvIpInfo, new LinearLayout.LayoutParams(-2, -2));

        TextView sub = new TextView(ctx);
        sub.setText("เลือกโหมดก่อนเริ่มใช้งาน (สลับโหมดหลังเข้า VR ได้ตลอดเวลาผ่านปุ่ม \"โหมด\" หรือเมนู VR)");
        sub.setTextColor(0xFFA8B3C5);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(-1, -2);
        subLp.topMargin = dp(4);
        subLp.bottomMargin = dp(10);
        root.addView(sub, subLp);

        LinearLayout cardsRow = new LinearLayout(ctx);
        cardsRow.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(cardsRow, new LinearLayout.LayoutParams(-1, -2));

        modeCards[0] = makeModeCard(MODE_STANDALONE, "โหมดมือถือ (Standalone)",
                "รันและประมวลผลทั้งหมดบนมือถือ\nMR กล้อง + มือ + เกม + หน้าต่างลอย");
        modeCards[1] = makeModeCard(MODE_PC_LINK, "เชื่อมต่อคอม (PC Link)",
                "มือถือเชื่อมไปหาคอม (Wi-Fi / USB)\nคอมเรนเดอร์ VR แล้วส่งภาพกลับ");
        modeCards[2] = makeModeCard(MODE_LAN_HOST, "แลนโฮสต์ (ให้เครื่องอื่นประมวลผลแทน)",
                "มือถือเปิดห้องรอรับบน LAN (:9876)\nให้คอมเชื่อมเข้ามาประมวลผล VR แทน (ไม่ติด Firewall)");

        for (int i = 0; i < 3; i++) {
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, -1, 1f);
            if (i > 0) clp.leftMargin = dp(8);
            cardsRow.addView(modeCards[i], clp);
        }

        // PC Link client options
        pcOptsBox = new LinearLayout(ctx);
        pcOptsBox.setOrientation(LinearLayout.HORIZONTAL);
        pcOptsBox.setGravity(Gravity.CENTER_VERTICAL);
        pcOptsBox.setBackground(roundBg(0x99162236, 0x88A8D8FF, 18));
        pcOptsBox.setPadding(dp(12), dp(8), dp(12), dp(8));
        LinearLayout.LayoutParams pcLp = new LinearLayout.LayoutParams(-1, -2);
        pcLp.topMargin = dp(10);
        root.addView(pcOptsBox, pcLp);

        btnConnType = makeSmallBtn("การเชื่อม: Wi-Fi อัตโนมัติ", 0xFF223452);
        btnConnType.setOnClickListener(v -> {
            useUsb = !useUsb;
            refreshUi();
        });
        pcOptsBox.addView(btnConnType, new LinearLayout.LayoutParams(-2, dp(38)));

        etPcIp = new EditText(ctx);
        etPcIp.setHint("IP คอม (เว้นว่าง = ค้นหาอัตโนมัติในวง LAN)");
        etPcIp.setHintTextColor(0xFF7D8B9F);
        etPcIp.setTextColor(Color.WHITE);
        etPcIp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        etPcIp.setSingleLine(true);
        etPcIp.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        etPcIp.setBackground(roundBg(0xFF0E141F, 0xFF364866, 8));
        etPcIp.setPadding(dp(10), dp(6), dp(10), dp(6));
        LinearLayout.LayoutParams ipLp = new LinearLayout.LayoutParams(0, dp(38), 1f);
        ipLp.leftMargin = dp(10);
        pcOptsBox.addView(etPcIp, ipLp);

        // LAN Host hint banner
        tvLanHint = new TextView(ctx);
        tvLanHint.setTextColor(0xFF9CE8B0);
        tvLanHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvLanHint.setBackground(roundBg(0xFF10241A, 0xFF287A46, 10));
        tvLanHint.setPadding(dp(12), dp(8), dp(12), dp(8));
        LinearLayout.LayoutParams lhLp = new LinearLayout.LayoutParams(-1, -2);
        lhLp.topMargin = dp(10);
        root.addView(tvLanHint, lhLp);

        // Bottom controls
        LinearLayout bottom = new LinearLayout(ctx);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams botLp = new LinearLayout.LayoutParams(-1, -2);
        botLp.topMargin = dp(12);
        root.addView(bottom, botLp);

        btnStereo = makeSmallBtn("แยกจอ VR Box: ปิด", 0xFF232C3D);
        btnStereo.setOnClickListener(v -> {
            stereo = !stereo;
            refreshUi();
        });
        bottom.addView(btnStereo, new LinearLayout.LayoutParams(-2, dp(44)));

        View spacer = new View(ctx);
        bottom.addView(spacer, new LinearLayout.LayoutParams(dp(12), 1));

        btnStart = new Button(ctx);
        btnStart.setText("เริ่มเข้าสู่โหมด VR");
        btnStart.setAllCaps(false);
        btnStart.setTextColor(Color.WHITE);
        btnStart.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        btnStart.setTypeface(null, Typeface.BOLD);
        btnStart.setBackground(roundBg(0xFF1F6FEB, 0xFF58A6FF, 12));
        btnStart.setOnClickListener(v -> {
            startedOnce = true;
            hide();
            if (cb != null) {
                cb.onStartMode(selectedMode, useUsb, etPcIp.getText().toString().trim(), stereo);
            }
        });
        bottom.addView(btnStart, new LinearLayout.LayoutParams(0, dp(44), 1f));

        refreshUi();
    }

    public View getView() {
        return overlay;
    }

    public boolean isShowing() {
        return overlay.getVisibility() == View.VISIBLE;
    }

    public void show(int currentMode, boolean curUsb, String curIp, boolean curStereo) {
        selectedMode = currentMode;
        useUsb = curUsb;
        stereo = curStereo;
        if (curIp != null && !curIp.equals(etPcIp.getText().toString())) {
            etPcIp.setText(curIp);
        }
        String ip = NvPcLink.detectLocalIp();
        tvIpInfo.setText(ip.isEmpty() ? "Wi-Fi: ยังไม่ได้เชื่อมต่อ" : ("IP มือถือ: " + ip + ":9876"));
        tvLanHint.setText(ip.isEmpty()
                ? "ต่อ Wi-Fi วงเดียวกับคอม แล้วรัน pc\\run_connect_phone.bat บนคอมเพื่อให้คอมเชื่อมเข้ามาประมวลผลแทน"
                : ("เมื่อกดเริ่ม มือถือจะเปิดพอร์ต " + ip + ":9876 — บนคอมรัน pc\\run_connect_phone.bat เพื่อเชื่อมเข้ามาประมวลผล VR แทนอัตโนมัติ"));
        refreshUi();
        overlay.setVisibility(View.VISIBLE);
        overlay.bringToFront();
    }

    public void hide() {
        overlay.setVisibility(View.GONE);
    }

    private LinearLayout makeModeCard(int mode, String title, String desc) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(12), dp(12), dp(12));
        card.setClickable(true);
        card.setOnClickListener(v -> {
            selectedMode = mode;
            refreshUi();
        });

        TextView t = new TextView(ctx);
        t.setText(title);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t.setTypeface(null, Typeface.BOLD);
        card.addView(t);

        TextView d = new TextView(ctx);
        d.setText(desc);
        d.setTextColor(0xFFB4C0D2);
        d.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, -2);
        dlp.topMargin = dp(6);
        card.addView(d, dlp);

        return card;
    }

    private Button makeSmallBtn(String text, int bg) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        b.setBackground(roundBg(bg, 0xFF475B7A, 10));
        b.setPadding(dp(12), 0, dp(12), 0);
        return b;
    }

    private void refreshUi() {
        for (int i = 0; i < 3; i++) {
            boolean sel = (i == selectedMode);
            modeCards[i].setBackground(roundBg(
                    sel ? 0xFF1A2D4A : 0xFF141A24,
                    sel ? 0xFF58A6FF : 0xFF2B3547,
                    12));
        }
        pcOptsBox.setVisibility(selectedMode == MODE_PC_LINK ? View.VISIBLE : View.GONE);
        tvLanHint.setVisibility(selectedMode == MODE_LAN_HOST ? View.VISIBLE : View.GONE);
        btnConnType.setText(useUsb ? "การเชื่อม: สาย USB (adb reverse)" : "การเชื่อม: Wi-Fi อัตโนมัติ");
        etPcIp.setEnabled(!useUsb);
        etPcIp.setAlpha(useUsb ? 0.45f : 1f);
        btnStereo.setText(stereo ? "แยกจอ VR Box: เปิด" : "แยกจอ VR Box: ปิด");
        String modeLabel = selectedMode == MODE_PC_LINK ? "PC Link" : selectedMode == MODE_LAN_HOST ? "LAN Host" : "มือถือ";
        btnStart.setText((startedOnce ? "สลับเป็นโหมด " : "เริ่มใช้งานโหมด ") + modeLabel);
    }

    private GradientDrawable roundBg(int fill, int stroke, int radDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radDp));
        g.setStroke(dp(1), stroke);
        return g;
    }

    private int dp(int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
