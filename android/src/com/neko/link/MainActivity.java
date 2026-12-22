package com.neko.link;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * NekoLink home screen — 奶油猫咖 (Cream cat cafe) UI.
 * All controls keep their original behaviour; only the visuals changed.
 */
public class MainActivity extends Activity {
    private static final int BG = Color.parseColor("#FFF7EE");
    private static final int INK = Color.parseColor("#274E70");
    private static final int INK_SOFT = Color.parseColor("#517EA2");
    private static final int GRAY = Color.parseColor("#968E82");
    private static final int WHITE = Color.parseColor("#FFFFFF");
    private static final int BLUE = Color.parseColor("#6FABE0");
    private static final int BLUE_SOFT = Color.parseColor("#E6F3FF");
    private static final int BLUE_DEEP = Color.parseColor("#366B99");
    private static final int GREEN_BG = Color.parseColor("#DFF7EB");
    private static final int GREEN_FG = Color.parseColor("#21805E");
    private static final int YELLOW_BG = Color.parseColor("#FFF0D0");
    private static final int YELLOW_FG = Color.parseColor("#9C6918");
    private static final int BLUE_CHIP_BG = Color.parseColor("#E6EFFF");
    private static final int BLUE_CHIP_FG = Color.parseColor("#3F66B0");
    private static final int GRAY_CHIP_BG = Color.parseColor("#EFEBE5");
    private static final int GRAY_CHIP_FG = Color.parseColor("#8A8378");
    private static final int LINE = Color.parseColor("#F1E9DE");
    private static final int PEACH = Color.parseColor("#FFEAD3");
    private static final int PEACH_BTN = Color.parseColor("#FFDFC0");
    private static final int PINK_BTN = Color.parseColor("#FFDDD5");
    private static final int PINK_FG = Color.parseColor("#A54436");
    private static final int DEEP_BTN_FG = Color.parseColor("#27588A");

    private HeaderView header;
    private TextView tvHeroEyebrow, tvHeroTitle, tvHeroPill;
    private TextView tvA11yValue, tvBgValue, tvRootValue, tvKeepValue;
    private LinearLayout chipA11y, chipBg, chipRoot, chipKeep;
    private TextView tvAddr, tvToken, tvTipBody;
    private Button btnToggle;
    private ToggleView keepAwakeToggle;
    private volatile boolean rootProbeRunning = false;
    private long lastRootProbeAt = 0L;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            long now = SystemClock.elapsedRealtime();
            if (!rootProbeRunning && now - lastRootProbeAt >= 5000L) {
                lastRootProbeAt = now;
                rootProbeRunning = true;
                new Thread(() -> {
                    try { RootManager.check(false); } finally {
                        rootProbeRunning = false;
                        handler.post(MainActivity.this::updateState);
                    }
                }, "neko-root-refresh").start();
            }
            updateState();
            handler.postDelayed(this, 1000);
        }
    };

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private int sp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, getResources().getDisplayMetrics()));
    }

    private GradientDrawable round(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private GradientDrawable roundStroke(int color, int radiusDp, int strokeColor, int strokeDp) {
        GradientDrawable g = round(color, radiusDp);
        g.setStroke(dp(strokeDp), strokeColor);
        return g;
    }

    private TextView smallLabel(String text, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        return t;
    }

    private TextView bigText(String text, float spSize, int color, boolean bold, boolean mono) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, spSize);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        if (mono) t.setTypeface(Typeface.MONOSPACE);
        t.setIncludeFontPadding(false);
        return t;
    }

    private Button pillButton(String text, int bg, int fg, int strokeColor, boolean bold) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.setTextColor(fg);
        if (bold) b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(strokeColor == 0 ? round(bg, 28) : roundStroke(bg, 28, strokeColor, 1));
        b.setElevation(dp(2));
        b.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
        b.setMinHeight(0);
        b.setMinWidth(0);
        b.setPadding(dp(8), 0, dp(8), 0);
        b.setGravity(Gravity.CENTER);
        b.setStateListAnimator(null);
        return b;
    }

    private LinearLayout.LayoutParams lp(int w, int h, int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.topMargin = dp(top);
        return p;
    }

    private LinearLayout row2(View left, View right) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(0, dp(54), 1f);
        l.rightMargin = dp(6);
        LinearLayout.LayoutParams r = new LinearLayout.LayoutParams(0, dp(54), 1f);
        r.leftMargin = dp(6);
        row.addView(left, l);
        row.addView(right, r);
        return row;
    }

    private LinearLayout makeChip(String label, TextView[] valueOut) {
        LinearLayout chip = new LinearLayout(this);
        chip.setOrientation(LinearLayout.VERTICAL);
        chip.setPadding(dp(11), dp(10), dp(6), dp(10));
        chip.setBackground(round(GREEN_BG, 20));
        chip.setElevation(dp(2));
        chip.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
        TextView l = smallLabel(label, Color.parseColor("#8E8B8A"));
        TextView v = bigText("—", 15, GREEN_FG, true, false);
        v.setMaxLines(1);
        chip.addView(l);
        LinearLayout.LayoutParams vp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vp.topMargin = dp(5);
        chip.addView(v, vp);
        valueOut[0] = v;
        return chip;
    }

    private void styleChip(LinearLayout chip, TextView value, int bg, int fg) {
        chip.setBackground(round(bg, 20));
        value.setTextColor(fg);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        HotPolicy.load(this);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        }
        getWindow().setStatusBarColor(BLUE);
        getWindow().setNavigationBarColor(BG);
        int ui = View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        if (Build.VERSION.SDK_INT >= 23) ui |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        getWindow().getDecorView().setSystemUiVisibility(ui);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFitsSystemWindows(true);
        scroll.setFillViewport(true);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(page);

        header = new HeaderView(this);
        page.addView(header, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(150)));

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), 0, dp(16), dp(24));
        page.addView(content);

        // ---------------- hero card
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.HORIZONTAL);
        hero.setPadding(dp(18), dp(16), dp(10), dp(16));
        hero.setBackground(round(WHITE, 30));
        hero.setElevation(dp(6));
        hero.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams heroLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        heroLp.topMargin = dp(2);
        content.addView(hero, heroLp);

        LinearLayout heroLeft = new LinearLayout(this);
        heroLeft.setOrientation(LinearLayout.VERTICAL);
        heroLeft.setClipToPadding(false);
        LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        hero.addView(heroLeft, hl);
        tvHeroEyebrow = bigText("今天也在乖乖听话喵", 13, Color.parseColor("#C7B9A8"), false, false);
        heroLeft.addView(tvHeroEyebrow);
        tvHeroTitle = bigText("手机交给我", 30, INK, true, false);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tl.topMargin = dp(6);
        heroLeft.addView(tvHeroTitle, tl);
        tvHeroPill = bigText("服务运行中 · 局域网直连", 13, BLUE_DEEP, true, false);
        tvHeroPill.setBackground(round(BLUE_SOFT, 16));
        tvHeroPill.setPadding(dp(12), dp(7), dp(12), dp(7));
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pl.topMargin = dp(12);
        heroLeft.addView(tvHeroPill, pl);
        WhaleBadgeView whaleBadge = new WhaleBadgeView(this);
        LinearLayout.LayoutParams wbl = new LinearLayout.LayoutParams(dp(82), dp(82));
        wbl.leftMargin = dp(4);
        hero.addView(whaleBadge, wbl);

        // ---------------- chips
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        TextView[] v = new TextView[1];
        chipA11y = makeChip("无障碍", v); tvA11yValue = v[0];
        TextView[] v2 = new TextView[1];
        chipBg = makeChip("后台启动", v2); tvBgValue = v2[0];
        TextView[] v3 = new TextView[1];
        chipRoot = makeChip("Root", v3); tvRootValue = v3[0];
        TextView[] v4 = new TextView[1];
        chipKeep = makeChip("保持亮屏", v4); tvKeepValue = v4[0];
        LinearLayout[] chipViews = new LinearLayout[]{chipA11y, chipBg, chipRoot, chipKeep};
        for (int i = 0; i < 4; i++) {
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i < 3) cp.rightMargin = dp(8);
            chips.addView(chipViews[i], cp);
        }
        LinearLayout.LayoutParams chipsLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chipsLp.topMargin = dp(16);
        content.addView(chips, chipsLp);

        // ---------------- address / token card
        LinearLayout conn = new LinearLayout(this);
        conn.setOrientation(LinearLayout.VERTICAL);
        conn.setPadding(dp(18), dp(16), dp(18), dp(16));
        conn.setBackground(round(WHITE, 28));
        conn.setElevation(dp(5));
        conn.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
        LinearLayout.LayoutParams connLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        connLp.topMargin = dp(16);
        content.addView(conn, connLp);

        TextView addrLabel = smallLabel("连接地址", GRAY);
        conn.addView(addrLabel);
        tvAddr = bigText("未连接 Wi-Fi", 19, INK, true, true);
        tvAddr.setTextIsSelectable(true);
        LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        al.topMargin = dp(6);
        conn.addView(tvAddr, al);

        View div = new View(this);
        div.setBackgroundColor(LINE);
        LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        dl.topMargin = dp(12);
        dl.bottomMargin = dp(10);
        conn.addView(div, dl);

        TextView tokLabel = smallLabel("访问令牌", GRAY);
        conn.addView(tokLabel);
        LinearLayout tokRow = new LinearLayout(this);
        tokRow.setOrientation(LinearLayout.HORIZONTAL);
        tokRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams trl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        trl.topMargin = dp(8);
        conn.addView(tokRow, trl);
        tvToken = bigText("", 12, Color.parseColor("#61605D"), true, true);
        tvToken.setBackground(round(BG, 16));
        tvToken.setPadding(dp(10), dp(9), dp(10), dp(9));
        tvToken.setTextIsSelectable(true);
        tvToken.setLineSpacing(0, 1.15f);
        LinearLayout.LayoutParams tokenLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tokRow.addView(tvToken, tokenLp);
        Button copyBtn = pillButton("复制", PEACH_BTN, Color.parseColor("#855424"), 0, true);
        LinearLayout.LayoutParams cbl = new LinearLayout.LayoutParams(dp(62), dp(40));
        cbl.leftMargin = dp(8);
        tokRow.addView(copyBtn, cbl);
        copyBtn.setOnClickListener(v1 -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("NekoLink token", AppConfig.token(this)));
            Toast.makeText(this, "令牌已复制", Toast.LENGTH_SHORT).show();
        });

        // ---------------- action buttons
        btnToggle = pillButton("停止服务", PINK_BTN, PINK_FG, 0, true);
        btnToggle.setOnClickListener(v1 -> {
            if (LinkService.isRunning()) stopService(new Intent(this, LinkService.class));
            else LinkService.start(this);
            handler.postDelayed(this::updateState, 300);
        });
        Button btnA11y = pillButton("打开无障碍设置", Color.parseColor("#DFF0FF"), DEEP_BTN_FG, Color.parseColor("#C6E0F8"), true);
        btnA11y.setOnClickListener(v1 -> {
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                Toast.makeText(this, "在列表里找到 NekoLink 手机控制并开启", Toast.LENGTH_LONG).show();
            } catch (Throwable e) {
                Toast.makeText(this, "打不开设置：" + e.getMessage(), Toast.LENGTH_SHORT).show();
            }
        });
        Button btnRoot = pillButton("重新申请 / 检查 Root", BG, Color.parseColor("#4E5D70"), Color.parseColor("#D6C9BA"), false);
        btnRoot.setOnClickListener(v1 -> {
            Toast.makeText(this, "正在向 Root 管理器申请，请在弹窗里允许", Toast.LENGTH_SHORT).show();
            new Thread(() -> {
                RootManager.refresh();
                runOnUiThread(this::updateState);
            }).start();
        });
        Button btnOverlay = pillButton("允许后台启动", BG, Color.parseColor("#4E5D70"), Color.parseColor("#D6C9BA"), false);
        btnOverlay.setOnClickListener(v1 -> {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
                Toast.makeText(this, "找到 NekoLink 并允许显示在其他应用上层", Toast.LENGTH_LONG).show();
            } catch (Throwable e) {
                Toast.makeText(this, "打不开设置：" + e.getMessage(), Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams r1 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r1.topMargin = dp(18);
        content.addView(row2(btnToggle, btnA11y), r1);
        LinearLayout.LayoutParams r2 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r2.topMargin = dp(10);
        content.addView(row2(btnRoot, btnOverlay), r2);

        // ---------------- keep awake card
        LinearLayout keepCard = new LinearLayout(this);
        keepCard.setOrientation(LinearLayout.HORIZONTAL);
        keepCard.setGravity(Gravity.CENTER_VERTICAL);
        keepCard.setPadding(dp(18), dp(14), dp(16), dp(14));
        keepCard.setBackground(round(WHITE, 26));
        keepCard.setElevation(dp(5));
        keepCard.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
        LinearLayout.LayoutParams kl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        kl.topMargin = dp(16);
        content.addView(keepCard, kl);
        LinearLayout keepText = new LinearLayout(this);
        keepText.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams ktl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        keepCard.addView(keepText, ktl);
        keepText.addView(bigText("操控时保持亮屏", 16, INK, true, false));
        TextView keepSub = bigText("60 秒无操控自动释放", 13, GRAY, false, false);
        LinearLayout.LayoutParams ksl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ksl.topMargin = dp(5);
        keepText.addView(keepSub, ksl);
        keepAwakeToggle = new ToggleView(this);
        keepAwakeToggle.setChecked(AwakeKeeper.isAuto(this));
        keepAwakeToggle.setContentDescription("操控时保持亮屏");
        LinearLayout.LayoutParams twl = new LinearLayout.LayoutParams(dp(58), dp(32));
        keepCard.addView(keepAwakeToggle, twl);
        keepAwakeToggle.setOnClickListener(v1 -> {
            boolean on = !keepAwakeToggle.isChecked();
            keepAwakeToggle.setChecked(on);
            AwakeKeeper.setAuto(this, on);
            Toast.makeText(this, on ? "操控时保持亮屏已开启" : "操控时保持亮屏已关闭", Toast.LENGTH_SHORT).show();
        });

        // ---------------- tip card
        LinearLayout tip = new LinearLayout(this);
        tip.setOrientation(LinearLayout.VERTICAL);
        tip.setPadding(dp(18), dp(14), dp(18), dp(14));
        tip.setBackground(round(PEACH, 26));
        LinearLayout.LayoutParams tl2 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tl2.topMargin = dp(16);
        content.addView(tip, tl2);
        tip.addView(bigText("使用小贴士", 14, Color.parseColor("#8D5B2A"), true, false));
        tvTipBody = bigText("", 13, Color.parseColor("#846B54"), false, false);
        tvTipBody.setLineSpacing(0, 1.25f);
        LinearLayout.LayoutParams tbl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tbl.topMargin = dp(6);
        tip.addView(tvTipBody, tbl);

        TextView footer = bigText("NekoLink v" + AppConfig.VERSION + " · 鱼鱼的远程小手", 11, Color.parseColor("#A69280"), false, false);
        footer.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams fl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fl.topMargin = dp(16);
        content.addView(footer, fl);

        setContentView(scroll);
        LinkService.start(this);
        updateState();
        logConfig();
    }

    private void logConfig() {
        try {
            JSONObject o = new JSONObject();
            o.put("id", AppConfig.deviceId(this));
            o.put("model", Build.MANUFACTURER + " " + Build.MODEL);
            o.put("device", Build.DEVICE);
            o.put("android", Build.VERSION.RELEASE);
            o.put("port", AppConfig.PORT);
            o.put("ips", new JSONArray(AppConfig.localIpv4()));
            Log.i("NekoLink", "CONFIG " + o);
        } catch (Throwable ignored) {
        }
    }

    private void updateState() {
        boolean run = LinkService.isRunning();
        boolean a11y = NekoAccessibilityService.get() != null;
        boolean root = RootManager.granted;
        boolean rootChecked = RootManager.checked;
        boolean overlay = false;
        try { overlay = Settings.canDrawOverlays(this); } catch (Throwable ignored) {}
        boolean backgroundStart = AppConfig.canBackgroundStart(this, root);
        if (header != null) header.setRunning(run);

        tvHeroEyebrow.setText(run ? "今天也在乖乖听话喵" : "先休息一下喵");
        tvHeroTitle.setText(run ? "手机交给我" : "服务已停止");
        tvHeroPill.setText(run ? "服务运行中 · 局域网直连" : "服务已停止 · 点下面按钮启动");
        tvHeroPill.setTextColor(run ? BLUE_DEEP : GRAY_CHIP_FG);
        tvHeroPill.setBackground(round(run ? BLUE_SOFT : GRAY_CHIP_BG, 16));

        if (a11y) {
            tvA11yValue.setText("已连接");
            styleChip(chipA11y, tvA11yValue, GREEN_BG, GREEN_FG);
        } else {
            tvA11yValue.setText("未连接");
            styleChip(chipA11y, tvA11yValue, GRAY_CHIP_BG, GRAY_CHIP_FG);
        }
        if (backgroundStart) {
            tvBgValue.setText("已允许");
            styleChip(chipBg, tvBgValue, GREEN_BG, GREEN_FG);
        } else {
            tvBgValue.setText("未允许");
            styleChip(chipBg, tvBgValue, YELLOW_BG, YELLOW_FG);
        }
        if (root) {
            tvRootValue.setText("已授权");
            styleChip(chipRoot, tvRootValue, GREEN_BG, GREEN_FG);
        } else if (rootChecked) {
            tvRootValue.setText("未授权");
            styleChip(chipRoot, tvRootValue, YELLOW_BG, YELLOW_FG);
        } else {
            tvRootValue.setText("检查中");
            styleChip(chipRoot, tvRootValue, GRAY_CHIP_BG, GRAY_CHIP_FG);
        }
        boolean autoKeep = AwakeKeeper.isAuto(this);
        if (AwakeKeeper.isHeld()) {
            tvKeepValue.setText("保持中");
            styleChip(chipKeep, tvKeepValue, BLUE_CHIP_BG, BLUE_CHIP_FG);
        } else if (!autoKeep) {
            tvKeepValue.setText("已关闭");
            styleChip(chipKeep, tvKeepValue, GRAY_CHIP_BG, GRAY_CHIP_FG);
        } else {
            tvKeepValue.setText("60s 自动");
            styleChip(chipKeep, tvKeepValue, BLUE_CHIP_BG, BLUE_CHIP_FG);
        }

        StringBuilder addr = new StringBuilder();
        for (String ip : AppConfig.localIpv4()) {
            if (addr.length() > 0) addr.append("  /  ");
            addr.append(ip).append(" : ").append(AppConfig.PORT);
        }
        if (addr.length() == 0) {
            tvAddr.setText("未连接 Wi-Fi");
            tvAddr.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        } else {
            tvAddr.setText(addr.toString());
            tvAddr.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        }
        tvToken.setText(AppConfig.token(this));

        btnToggle.setText(run ? "停止服务" : "启动服务");
        if (run) {
            btnToggle.setBackground(round(PINK_BTN, 28));
            btnToggle.setTextColor(PINK_FG);
        } else {
            btnToggle.setBackground(round(Color.parseColor("#DFF0FF"), 28));
            btnToggle.setTextColor(DEEP_BTN_FG);
        }

        if (!a11y) {
            tvTipBody.setText("点「打开无障碍设置」→ 已安装的服务 → NekoLink 手机控制 → 开启喵。");
        } else if (!backgroundStart) {
            tvTipBody.setText("后台启动还差一步：小米 / 红米请在应用信息 → 其他权限里允许「后台弹出界面」，并保留悬浮窗权限喵。");
        } else if (!root && rootChecked) {
            tvTipBody.setText("当前是无障碍模式；小米 / 红米记得给 NekoLink 加锁并允许自启动；若无法启动别的 App，请点「允许后台启动」喵。");
        } else if (root) {
            tvTipBody.setText("Root 已授权，Shell 与按键注入可用；小米 / 红米记得给 NekoLink 加锁并允许自启动喵。");
        } else {
            tvTipBody.setText("小米 / 红米记得给 NekoLink 加锁并允许自启动喵。");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.removeCallbacks(refresh);
        handler.post(refresh);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(refresh);
        super.onPause();
    }

    // ============================================================ custom drawn pieces

    static void drawWhale(Canvas c, float cx, float cy, float s, int body, int belly, int eye, Paint p) {
        p.setStyle(Paint.Style.FILL);
        p.setColor(body);
        c.drawOval(cx - s * .42f, cy - s * .30f, cx + s * .34f, cy + s * .30f, p);
        Path tail = new Path();
        tail.moveTo(cx + s * .22f, cy + s * .02f);
        tail.lineTo(cx + s * .56f, cy - s * .18f);
        tail.lineTo(cx + s * .56f, cy + s * .20f);
        tail.close();
        c.drawPath(tail, p);
        p.setColor(belly);
        c.drawOval(cx - s * .34f, cy + s * .10f, cx + s * .26f, cy + s * .31f, p);
        p.setColor(eye);
        c.drawOval(cx - s * .20f, cy - s * .10f, cx - s * .12f, cy - s * .02f, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Math.max(2f, s / 28f));
        p.setStrokeCap(Paint.Cap.ROUND);
        c.drawArc(cx - s * .24f, cy - s * .02f, cx - s * .02f, cy + s * .16f, 15, 135, false, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(body);
        c.drawOval(cx - s * .13f, cy - s * .43f, cx - s * .05f, cy - s * .35f, p);
        c.drawOval(cx - s * .02f, cy - s * .38f, cx + s * .07f, cy - s * .30f, p);
    }

    /** Blue wavy header with whale badge, brand and dynamic status pill. */
    public static class HeaderView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float den;
        private boolean running = true;

        public HeaderView(Context c) {
            super(c);
            den = c.getResources().getDisplayMetrics().density;
            setWillNotDraw(false);
        }

        private float d(float v) { return v * den; }

        void setRunning(boolean r) {
            if (running != r) {
                running = r;
                invalidate();
            }
        }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            int w = MeasureSpec.getSize(wSpec);
            setMeasuredDimension(w, Math.round(d(150)));
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            // blue watercolor header
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.parseColor("#6FABE0"));
            c.drawRect(0, 0, w, h, p);
            p.setColor(Color.parseColor("#90C8F5"));
            c.drawOval(w * .34f, -d(150), w + d(110), d(150), p);
            p.setColor(Color.parseColor("#6FABE0"));
            c.drawOval(-d(100), -d(150), w * .74f, d(140), p);
            // bubbles
            p.setColor(Color.argb(120, 255, 255, 255));
            c.drawOval(w - d(110), d(78), w - d(94), d(94), p);
            c.drawOval(w - d(82), d(104), w - d(72), d(114), p);
            // cream wave bottom
            p.setColor(BG);
            c.drawOval(-d(80), d(98), w + d(80), d(290), p);
            // whale circle badge
            float cx = d(50), cy = d(66), r = d(31);
            p.setColor(BG);
            c.drawOval(cx - r, cy - r, cx + r, cy + r, p);
            drawWhale(c, cx + d(2), cy + d(3), d(40), BLUE, BG, Color.parseColor("#274C70"), p);
            // brand text
            p.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
            p.setTextSize(d(25));
            p.setColor(INK);
            c.drawText("NekoLink", d(90), d(53), p);
            p.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            p.setTextSize(d(12));
            p.setColor(INK_SOFT);
            c.drawText("鱼鱼的远程小手", d(92), d(76), p);
            // status pill
            RectF badge = new RectF(w - d(114), d(32), w - d(18), d(64));
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.WHITE);
            c.drawRoundRect(badge, d(16), d(16), p);
            int dotColor = running ? Color.parseColor("#37BF89") : Color.parseColor("#C7A79B");
            p.setColor(dotColor);
            float dx = badge.left + d(17), dy = badge.centerY();
            c.drawOval(dx - d(5), dy - d(5), dx + d(5), dy + d(5), p);
            p.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
            p.setTextSize(d(13));
            p.setColor(running ? Color.parseColor("#237C5C") : Color.parseColor("#9A6A58"));
            c.drawText(running ? "在岗中" : "已停止", badge.left + d(29), badge.centerY() + d(5), p);
        }
    }

    /** Peach circle with a cute whale. */
    public static class WhaleBadgeView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        public WhaleBadgeView(Context c) {
            super(c);
            setWillNotDraw(false);
        }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            int w = MeasureSpec.getSize(wSpec);
            int h = MeasureSpec.getSize(hSpec);
            int s = Math.min(w, h);
            setMeasuredDimension(s, s);
        }

        @Override
        protected void onDraw(Canvas c) {
            float s = Math.min(getWidth(), getHeight());
            float cx = s / 2f, cy = s / 2f;
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.parseColor("#FFE9D3"));
            c.drawCircle(cx, cy, s / 2f, p);
            drawWhale(c, cx + s * .03f, cy + s * .05f, s * .68f, BLUE, Color.parseColor("#ECF6FF"), INK, p);
        }
    }

    /** Small rounded toggle switch used for keep-awake. */
    public static class ToggleView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean checked = true;

        public ToggleView(Context c) {
            super(c);
            setClickable(true);
            setFocusable(true);
            setWillNotDraw(false);
        }

        boolean isChecked() { return checked; }

        void setChecked(boolean v) {
            if (checked != v) {
                checked = v;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            float r = h / 2f;
            p.setStyle(Paint.Style.FILL);
            p.setColor(checked ? BLUE : Color.parseColor("#D8D2C8"));
            c.drawRoundRect(new RectF(0, 0, w, h), r, r, p);
            float pad = h * .11f;
            float rad = h / 2f - pad;
            float cx = checked ? (w - h / 2f) : (h / 2f);
            float cy = h / 2f;
            p.setColor(Color.WHITE);
            c.drawCircle(cx, cy, rad, p);
        }
    }
}
