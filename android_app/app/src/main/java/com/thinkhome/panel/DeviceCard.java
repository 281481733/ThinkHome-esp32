package com.thinkhome.panel;

import android.app.AlertDialog;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.Locale;

/**
 * 原生设备卡片：开关/电锁、调光、灯带、窗帘、空调、地暖、新风、背景音乐、面板、电表、只读。
 * 状态刷新只调用 bind() 就地更新文字/滑块，不重建视图；操作时 showOptimistic() 立即反馈并在 hold 期内挡住旧状态。
 */
final class DeviceCard extends LinearLayout {
    static final int K_SWITCH = 1, K_LOCK = 2, K_DIMMER = 3, K_STRIP = 4, K_CURTAIN = 5, K_AC = 6,
            K_FLOOR = 7, K_FRESH = 8, K_MUSIC = 9, K_PANEL = 10, K_METER = 11, K_RO = 12;

    private static final String[] AC_MODE = {"制热", "制冷", "送风", "自动", "换气", "除湿"};                 // 1..6
    private static final String[] AC_FAN = {"自动", "高", "中", "低", "很高", "很低"};                        // 0..5
    private static final String[] AC_SWING = {"位置0", "位置1", "位置2", "位置3", "位置4", "位置5", "停止", "摆风", "自动", "垂直", "水平"}; // 0..10
    private static final int[] PALETTE = {0xFFFFFF, 0xFFD9A0, 0xFF3B30, 0xFF9500, 0xFFE6C200, 0xFF34C759, 0xFF0A84FF, 0xFFAF52DE, 0xFFFF2D95};
    private static final String[] PALETTE_NAME = {"白", "暖", "红", "橙", "黄", "绿", "蓝", "紫", "粉"};

    private final MainActivity host;
    final String topic;
    private final int kind;
    private Dev d;
    private long holdUntil = 0;
    private boolean dragging = false;
    private Runnable holdTask;
    private String swTopic = "";

    // 头部（2 列紧凑卡片：标题 + ⋯ 菜单、房间|类型 副标题、状态行）
    private TextView tvName, tvMeta, tvState, tvMenu;
    // 通用控件
    private TextView btnToggle;
    private SeekBar barA, barB;
    private TextView tvA, tvB;
    private int curBri = 100, curCct = 4000, curRgb = 0xFFFFFF, curPos = 100, curTemp = 22, curVol = 30, curSpeed = 0;
    private View[] swatches;
    // 窗帘
    private TextView btnOpen, btnPause, btnClose;
    // 空调 / 新风
    private TextView pillMode, pillTemp, pillFan, pillSwing, pillSpeed;
    // 电表
    private TextView tvKwh, tvKwhUnit, tvPower, tvVolt, tvCur, tvBase, btnSw;
    // 面板 / 只读
    private TextView tvNote;

    DeviceCard(MainActivity host, Dev dev, int kind) {
        super(host);
        this.host = host;
        this.topic = dev.t;
        this.kind = kind;
        this.d = dev;
        setOrientation(VERTICAL);
        setBackground(Ui.gd(host, Ui.CARD, 14, 1, Ui.LINE));
        int ph = Ui.dp(host, 12), pv = Ui.dp(host, 11);
        setPadding(ph, pv, ph, pv);
        buildHeader();
        buildControls();
        bind(dev);
    }

    static int kindOf(Dev d) {
        switch (d.f) {
            case 17: return K_SWITCH;
            case 18: return K_DIMMER;
            case 25: return K_STRIP;
            case 33: return K_CURTAIN;
            case 21: return K_AC;
            case 22: return K_FLOOR;
            case 23: return K_FRESH;
            case 24: return K_MUSIC;
            case 34: return K_LOCK;
            case 57: return K_METER;
            case 97: case 98: case 100: case 65: case 81: case 113: return K_PANEL;
            default: return K_RO;
        }
    }

    static String famName(int f) {
        switch (f) {
            case 17: return "灯控/开关";
            case 18: return "调光";
            case 25: return "RGBW灯带";
            case 33: return "窗帘";
            case 21: return "中央空调";
            case 20: return "机械设备风";
            case 22: return "中央地暖";
            case 19: return "恒温器";
            case 23: return "中央新风";
            case 24: return "背景音乐";
            case 34: return "有线电锁";
            case 49: return "安防";
            case 50: return "环境传感器";
            case 57: return "用电量/电表";
            case 145: return "系统终端";
            case 146: return "场景编程";
            case 97: return "总线面板";
            case 98: return "墙开联动";
            case 100: return "面板绑定";
            case 65: return "红外遥控";
            case 81: return "无线遥控";
            case 113: return "红外转发";
            default: return "0x" + String.format(Locale.US, "%02X", f);
        }
    }

    /** 与网页 targetOf 一致：下发指令后的期望状态；set# 调参无明确目标时返回 "" */
    static String targetOf(String m) {
        if (m == null) return "";
        if (m.equals("on") || m.equals("off") || m.equals("pause")) return m;
        if (m.startsWith("on#")) return m;
        if (m.startsWith("vol#")) return "on#" + m.substring(4);
        return "";
    }

    // ==================== 构建 ====================

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(host);
        r.setOrientation(HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    private void buildHeader() {
        LinearLayout top = row();
        tvName = Ui.tv(host, "", 15, Ui.TEXT, true);
        tvName.setSingleLine(true);
        tvName.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(tvName, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        tvMenu = Ui.btn(host, "⋯", 16, 0, Ui.MUTED, 16, 0, 0, 0, 0, true, Ui.RIP);
        tvMenu.setPadding(Ui.dp(host, 8), 0, Ui.dp(host, 0), 0);
        tvMenu.setOnClickListener(v -> host.devMenu(topic));
        top.addView(tvMenu, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(host, 28)));
        addView(top, Ui.full(host, 0));

        // 副标题：房间 | 设备类型（离线时整行标红）
        tvMeta = Ui.tv(host, "", 11, Ui.MUTED, false);
        tvMeta.setSingleLine(true);
        tvMeta.setEllipsize(TextUtils.TruncateAt.END);
        addView(tvMeta, Ui.full(host, 4));

        // 状态原文保留给内部绑定（2 列卡片里不再占一行）
        tvState = Ui.tv(host, "", 12, Ui.SUB, false);
    }

    private TextView makeToggle() {
        return Ui.btn(host, "", 14, Ui.OFFBG, Ui.OFF, 10, 1, Ui.LINE, 0, 11, true, Ui.RIP);
    }

    private void styleToggle(TextView t, boolean on, String label) {
        if (t == null) return;
        t.setText(label);
        if (on) Ui.restyle(host, t, Ui.ONBG, Ui.ON, 10, 1, Ui.ONLINE, Ui.RIP);
        else Ui.restyle(host, t, Ui.OFFBG, Ui.OFF, 10, 1, Ui.LINE, Ui.RIP);
    }

    private void styleAct(TextView t, boolean act) {
        if (t == null) return;
        if (act) Ui.restyle(host, t, Ui.SOFT, Ui.PRIMARY, 10, 1, Ui.BLUE_LINE, Ui.RIP);
        else Ui.restyle(host, t, Ui.CHIPBG, Ui.TEXT, 10, 1, Ui.LINE, Ui.RIP);
    }

    private TextView makePill() {
        TextView t = Ui.btn(host, "— ▾", 13, 0xFFF3F5F8, Ui.TEXT, 9, 1, Ui.LINE, 10, 8, false, Ui.RIP);
        t.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        return t;
    }

    private LinearLayout field(String label, TextView v) {
        LinearLayout col = new LinearLayout(host);
        col.setOrientation(VERTICAL);
        col.addView(Ui.tv(host, label, 11, Ui.MUTED, false));
        col.addView(v, Ui.full(host, 4));
        return col;
    }

    /** 电表数据行（半宽卡片用）：左侧标签 + 右侧数值 */
    private TextView meterLine(LinearLayout parent, String label) {
        LinearLayout r = row();
        r.addView(Ui.tv(host, label, 11, Ui.MUTED, false));
        r.addView(new View(host), new LinearLayout.LayoutParams(0, 1, 1f));
        TextView v = Ui.tv(host, "—", 12, Ui.TEXT, true);
        r.addView(v);
        LinearLayout.LayoutParams lp = Ui.full(host, 0);
        lp.topMargin = Ui.dp(host, 3);
        parent.addView(r, lp);
        return v;
    }

    private void buildControls() {
        switch (kind) {
            case K_SWITCH:
            case K_LOCK: {
                btnToggle = makeToggle();
                btnToggle.setOnClickListener(v -> {
                    Dev x = cur();
                    boolean on = x != null && x.s != null && x.s.startsWith("on");
                    host.sendCmd(topic, on ? "off" : "on", 450);
                });
                addView(btnToggle, Ui.full(host, 10));
                break;
            }
            case K_DIMMER:
            case K_STRIP: {
                btnToggle = makeToggle();
                btnToggle.setOnClickListener(v -> {
                    Dev x = cur();
                    boolean on = x != null && x.s != null && x.s.startsWith("on");
                    if (on) host.sendCmd(topic, "off", 450);
                    else if (kind == K_DIMMER) host.sendCmd(topic, "on#" + curBri + (d != null && d.cc ? "#" + curCct : ""), 450);
                    else host.sendCmd(topic, "on#" + curBri + "#" + curRgb, 450);
                });
                addView(btnToggle, Ui.full(host, 10));

                LinearLayout box = new LinearLayout(host);
                box.setOrientation(VERTICAL);

                LinearLayout r1 = row();
                r1.addView(Ui.tv(host, "亮度", 12, Ui.SUB, false));
                r1.addView(new View(host), new LinearLayout.LayoutParams(0, 1, 1f));
                tvA = Ui.tv(host, "100%", 12, Ui.TEXT, true);
                r1.addView(tvA);
                box.addView(r1, Ui.full(host, 8));

                barA = Ui.seek(host, 100, 100);
                barA.setOnSeekBarChangeListener(new Ui.SeekL() {
                    @Override public void onStartTrackingTouch(SeekBar s) {
                        dragging = true;
                        holdUntil = SystemClock.uptimeMillis() + 60000;
                    }
                    @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                        if (!fromUser) return;
                        curBri = p;
                        tvA.setText(p + "%");
                    }
                    @Override public void onStopTrackingTouch(SeekBar s) {
                        dragging = false;
                        curBri = s.getProgress();
                        if (kind == K_DIMMER) host.sendCmd(topic, "on#" + curBri + (d != null && d.cc ? "#" + curCct : ""), 700);
                        else host.sendCmd(topic, "on#" + curBri + "#" + curRgb, 700);
                    }
                });
                box.addView(barA, Ui.full(host, 0));

                if (kind == K_DIMMER) {
                    if (d != null && d.cc) {
                        LinearLayout r2 = row();
                        r2.addView(Ui.tv(host, "色温", 12, Ui.SUB, false));
                        r2.addView(new View(host), new LinearLayout.LayoutParams(0, 1, 1f));
                        tvB = Ui.tv(host, "4000K", 12, Ui.TEXT, true);
                        r2.addView(tvB);
                        box.addView(r2, Ui.full(host, 6));
                        barB = Ui.seek(host, 50, 20);
                        barB.setOnSeekBarChangeListener(new Ui.SeekL() {
                            @Override public void onStartTrackingTouch(SeekBar s) {
                                dragging = true;
                                holdUntil = SystemClock.uptimeMillis() + 60000;
                            }
                            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                                if (!fromUser) return;
                                curCct = 2000 + p * 100;
                                tvB.setText(curCct + "K");
                            }
                            @Override public void onStopTrackingTouch(SeekBar s) {
                                dragging = false;
                                curCct = 2000 + s.getProgress() * 100;
                                host.sendCmd(topic, "on#" + curBri + "#" + curCct, 700);
                            }
                        });
                        box.addView(barB, Ui.full(host, 0));
                    }
                } else {
                    LinearLayout r2 = row();
                    r2.addView(Ui.tv(host, "颜色", 12, Ui.SUB, false));
                    r2.addView(new View(host), new LinearLayout.LayoutParams(0, 1, 1f));
                    tvB = Ui.tv(host, "", 12, Ui.TEXT, true);
                    r2.addView(tvB);
                    box.addView(r2, Ui.full(host, 8));

                    swatches = new View[PALETTE.length];
                    int[] chunk = {5, 4};
                    int ci = 0;
                    for (int r = 0; r < chunk.length; r++) {
                        LinearLayout colors = row();
                        for (int c = 0; c < chunk[r] && ci < PALETTE.length; c++, ci++) {
                            final int col = PALETTE[ci];
                            FrameLayout cell = new FrameLayout(host);
                            View sw = new View(host);
                            sw.setBackground(Ui.gd(host, col, 24, 1, col == 0xFFFFFF ? Ui.LINE : 0));
                            FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(Ui.dp(host, 22), Ui.dp(host, 22), Gravity.CENTER);
                            cell.addView(sw, flp);
                            cell.setPadding(0, Ui.dp(host, 2), 0, Ui.dp(host, 2));
                            cell.setOnClickListener(v -> {
                                curRgb = col;
                                host.sendCmd(topic, "on#" + curBri + "#" + col, 700);
                            });
                            swatches[ci] = sw;
                            colors.addView(cell, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                        }
                        box.addView(colors, Ui.full(host, r == 0 ? 4 : 2));
                    }
                }
                addView(box, Ui.full(host, 2));
                break;
            }
            case K_CURTAIN: {
                LinearLayout three = row();
                btnOpen = Ui.btn(host, "全开", 13, Ui.CHIPBG, Ui.TEXT, 10, 1, Ui.LINE, 0, 10, false, Ui.RIP);
                btnPause = Ui.btn(host, "暂停", 13, Ui.CHIPBG, Ui.TEXT, 10, 1, Ui.LINE, 0, 10, false, Ui.RIP);
                btnClose = Ui.btn(host, "全关", 13, Ui.CHIPBG, Ui.TEXT, 10, 1, Ui.LINE, 0, 10, false, Ui.RIP);
                btnOpen.setOnClickListener(v -> host.sendCmd(topic, "on", 600));
                btnPause.setOnClickListener(v -> host.sendCmd(topic, "pause", 600));
                btnClose.setOnClickListener(v -> host.sendCmd(topic, "off", 600));
                three.addView(btnOpen, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                three.addView(btnPause, Ui.weight(1, host, 8));
                three.addView(btnClose, Ui.weight(1, host, 8));
                addView(three, Ui.full(host, 10));

                LinearLayout box = new LinearLayout(host);
                box.setOrientation(VERTICAL);
                LinearLayout r1 = row();
                r1.addView(Ui.tv(host, "开度", 12, Ui.SUB, false));
                r1.addView(new View(host), new LinearLayout.LayoutParams(0, 1, 1f));
                tvA = Ui.tv(host, "0%", 12, Ui.TEXT, true);
                r1.addView(tvA);
                box.addView(r1, Ui.full(host, 8));
                barA = Ui.seek(host, 100, 0);
                barA.setOnSeekBarChangeListener(new Ui.SeekL() {
                    @Override public void onStartTrackingTouch(SeekBar s) {
                        dragging = true;
                        holdUntil = SystemClock.uptimeMillis() + 60000;
                    }
                    @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                        if (!fromUser) return;
                        curPos = p;
                        tvA.setText(p + "%");
                    }
                    @Override public void onStopTrackingTouch(SeekBar s) {
                        dragging = false;
                        curPos = s.getProgress();
                        host.sendCmd(topic, "on#" + curPos, 700);
                    }
                });
                box.addView(barA, Ui.full(host, 0));
                addView(box, Ui.full(host, 2));
                break;
            }
            case K_AC: {
                btnToggle = makeToggle();
                btnToggle.setOnClickListener(v -> {
                    Dev x = cur();
                    boolean on = x != null && x.s != null && x.s.startsWith("on");
                    host.sendCmd(topic, on ? "off" : "on", 450);
                });
                addView(btnToggle, Ui.full(host, 10));

                pillMode = makePill();
                pillTemp = makePill();
                pillFan = makePill();
                pillSwing = makePill();
                pillMode.setOnClickListener(v -> pickAc("mode"));
                pillTemp.setOnClickListener(v -> pickAc("tmp"));
                pillFan.setOnClickListener(v -> pickAc("fan"));
                pillSwing.setOnClickListener(v -> pickAc("swing"));

                LinearLayout ac1 = row();
                ac1.addView(field("模式", pillMode), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                ac1.addView(field("温度", pillTemp), Ui.weight(1, host, 8));
                addView(ac1, Ui.full(host, 10));
                LinearLayout ac2 = row();
                ac2.addView(field("风速", pillFan), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                ac2.addView(field("摆风", pillSwing), Ui.weight(1, host, 8));
                addView(ac2, Ui.full(host, 8));
                break;
            }
            case K_FLOOR: {
                btnToggle = makeToggle();
                btnToggle.setOnClickListener(v -> {
                    Dev x = cur();
                    boolean on = x != null && x.s != null && x.s.startsWith("on");
                    if (on) host.sendCmd(topic, "off", 450);
                    else host.sendCmd(topic, "on#" + curTemp, 450);
                });
                addView(btnToggle, Ui.full(host, 10));

                LinearLayout box = new LinearLayout(host);
                box.setOrientation(VERTICAL);
                LinearLayout r1 = row();
                r1.addView(Ui.tv(host, "温度", 12, Ui.SUB, false));
                r1.addView(new View(host), new LinearLayout.LayoutParams(0, 1, 1f));
                tvA = Ui.tv(host, "22℃", 12, Ui.TEXT, true);
                r1.addView(tvA);
                box.addView(r1, Ui.full(host, 8));
                barA = Ui.seek(host, 19, 6);
                barA.setOnSeekBarChangeListener(new Ui.SeekL() {
                    @Override public void onStartTrackingTouch(SeekBar s) {
                        dragging = true;
                        holdUntil = SystemClock.uptimeMillis() + 60000;
                    }
                    @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                        if (!fromUser) return;
                        curTemp = 16 + p;
                        tvA.setText(curTemp + "℃");
                    }
                    @Override public void onStopTrackingTouch(SeekBar s) {
                        dragging = false;
                        curTemp = 16 + s.getProgress();
                        host.sendCmd(topic, "on#" + curTemp, 700);
                    }
                });
                box.addView(barA, Ui.full(host, 0));
                addView(box, Ui.full(host, 2));
                break;
            }
            case K_FRESH: {
                btnToggle = makeToggle();
                btnToggle.setOnClickListener(v -> {
                    Dev x = cur();
                    boolean on = x != null && x.s != null && x.s.startsWith("on");
                    if (on) host.sendCmd(topic, "off", 450);
                    else host.sendCmd(topic, "on#" + (curSpeed > 0 ? curSpeed : 2), 450);
                });
                addView(btnToggle, Ui.full(host, 10));
                pillSpeed = makePill();
                pillSpeed.setOnClickListener(v -> pickFresh());
                LinearLayout r1 = row();
                r1.addView(field("风速", pillSpeed), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                addView(r1, Ui.full(host, 10));
                break;
            }
            case K_MUSIC: {
                btnToggle = makeToggle();
                btnToggle.setOnClickListener(v -> {
                    Dev x = cur();
                    boolean on = x != null && x.s != null && x.s.startsWith("on");
                    if (on) host.sendCmd(topic, "off", 450);
                    else host.sendCmd(topic, "on#" + (curVol > 0 ? curVol : 30), 450);
                });
                addView(btnToggle, Ui.full(host, 10));

                LinearLayout box = new LinearLayout(host);
                box.setOrientation(VERTICAL);
                LinearLayout r1 = row();
                r1.addView(Ui.tv(host, "音量", 12, Ui.SUB, false));
                r1.addView(new View(host), new LinearLayout.LayoutParams(0, 1, 1f));
                tvA = Ui.tv(host, "30%", 12, Ui.TEXT, true);
                r1.addView(tvA);
                box.addView(r1, Ui.full(host, 8));
                barA = Ui.seek(host, 100, 30);
                barA.setOnSeekBarChangeListener(new Ui.SeekL() {
                    @Override public void onStartTrackingTouch(SeekBar s) {
                        dragging = true;
                        holdUntil = SystemClock.uptimeMillis() + 60000;
                    }
                    @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                        if (!fromUser) return;
                        curVol = p;
                        tvA.setText(p + "%");
                    }
                    @Override public void onStopTrackingTouch(SeekBar s) {
                        dragging = false;
                        curVol = s.getProgress();
                        Dev x = cur();
                        boolean on = x != null && x.s != null && x.s.startsWith("on");
                        host.sendCmd(topic, (on ? "vol#" : "on#") + curVol, 700);
                    }
                });
                box.addView(barA, Ui.full(host, 0));
                addView(box, Ui.full(host, 2));
                break;
            }
            case K_PANEL:
            case K_RO: {
                tvNote = Ui.tv(host, "", 12, Ui.SUB, false);
                addView(tvNote, Ui.full(host, 8));
                break;
            }
            case K_METER: {
                LinearLayout kr = row();
                kr.setGravity(Gravity.BOTTOM);
                tvKwh = Ui.tv(host, "—", 26, Ui.TEXT, true);
                kr.addView(tvKwh);
                tvKwhUnit = Ui.tv(host, " kWh（度）", 12, Ui.SUB, false);
                LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                ulp.setMarginStart(Ui.dp(host, 2));
                ulp.bottomMargin = Ui.dp(host, 3);
                kr.addView(tvKwhUnit, ulp);
                addView(kr, Ui.full(host, 6));

                tvBase = Ui.tv(host, "", 11, Ui.MUTED, false);
                tvBase.setSingleLine(true);
                tvBase.setEllipsize(TextUtils.TruncateAt.END);
                addView(tvBase, Ui.full(host, 0));

                LinearLayout mr = new LinearLayout(host);
                mr.setOrientation(VERTICAL);
                tvPower = meterLine(mr, "实时功率");
                tvVolt = meterLine(mr, "电压");
                tvCur = meterLine(mr, "电流");
                addView(mr, Ui.full(host, 12));

                btnSw = makeToggle();
                btnSw.setOnClickListener(v -> {
                    if (swTopic.isEmpty()) return;
                    Dev sd = host.dev(swTopic);
                    boolean on = sd != null && sd.s != null && sd.s.startsWith("on");
                    host.sendCmd(swTopic, on ? "off" : "on", 450);
                });
                btnSw.setVisibility(View.GONE);
                addView(btnSw, Ui.full(host, 2));
                break;
            }
            default:
                break;
        }
    }

    // ==================== 绑定 / 刷新 ====================

    void bind(Dev x) {
        if (x == null) return;
        d = x;
        String state = x.s == null ? "" : x.s;
        tvName.setText(x.label());
        boolean off = host.isOffline(x);
        tvMeta.setText((x.rm == null || x.rm.isEmpty() ? "未分组" : x.rm) + " | " + famName(x.f) + (off ? " | 离线" : ""));
        tvMeta.setTextColor(off ? Ui.DANGER : Ui.MUTED);
        tvState.setText("状态 " + (state.isEmpty() ? "-" : state));
        tvState.setTextColor(state.startsWith("on") ? Ui.ON : Ui.SUB);

        String[] p = parts(state);
        boolean on = p.length > 0 && "on".equals(p[0]);
        switch (kind) {
            case K_SWITCH:
                styleToggle(btnToggle, on, on ? "已开 · 点击关闭" : "已关 · 点击开启");
                break;
            case K_LOCK:
                styleToggle(btnToggle, on, on ? "已开锁 · 点击关锁" : "已关锁 · 点击开锁");
                break;
            case K_DIMMER:
            case K_STRIP:
                bindDimmer(x, p, on);
                break;
            case K_CURTAIN:
                bindCurtain(x, p, on);
                break;
            case K_AC:
                bindAc(p, on);
                break;
            case K_FLOOR:
                bindFloor(p, on);
                break;
            case K_FRESH:
                bindFresh(p, on);
                break;
            case K_MUSIC:
                bindMusic(p, on);
                break;
            case K_METER:
                bindMeter(x, p);
                break;
            case K_PANEL:
                bindPanel(p);
                break;
            default:
                if (tvNote != null) tvNote.setText("只读状态");
                break;
        }
    }

    private void bindDimmer(Dev x, String[] p, boolean on) {
        styleToggle(btnToggle, on, on ? "已开 · 点击关闭" : "已关 · 点击开启");
        curBri = p.length > 1 ? clamp((int) Math.round(pd(p[1])), 0, 100) : 100;
        if (tvA != null) tvA.setText(curBri + "%");
        if (barA != null && !dragging) barA.setProgress(curBri);
        if (kind == K_DIMMER) {
            if (x.cc && tvB != null) {
                double v1 = p.length > 2 ? pd(p[2]) : 0;
                curCct = (v1 >= 2000 && v1 <= 7000) ? (int) Math.round(v1) : 4000;
                tvB.setText(curCct + "K");
                if (barB != null && !dragging) barB.setProgress((curCct - 2000) / 100);
            }
        } else {
            double v1 = p.length > 2 ? pd(p[2]) : 0;
            curRgb = (p.length > 2 && v1 >= 0 && v1 <= 0xFFFFFF) ? (int) Math.round(v1) : 0xFFFFFF;
            int sel = nearestPalette(curRgb);
            if (tvB != null) tvB.setText(PALETTE_NAME[sel] + "  #" + String.format(Locale.US, "%06X", curRgb & 0xFFFFFF));
            if (swatches != null) {
                for (int i = 0; i < swatches.length; i++) {
                    if (swatches[i] == null) continue;
                    boolean s = (i == sel);
                    int col = PALETTE[i];
                    swatches[i].setBackground(Ui.gd(host, col, 24, s ? 2.5f : 1f,
                            s ? Ui.PRIMARY : (col == 0xFFFFFF ? Ui.LINE : 0)));
                }
            }
        }
    }

    private void bindCurtain(Dev x, String[] p, boolean on) {
        boolean pause = "pause".equals(x.s);
        int pos = on ? (p.length > 1 ? clamp((int) Math.round(pd(p[1])), 0, 100) : 100) : 0;
        curPos = pos;
        styleAct(btnOpen, pos == 100 && on);
        styleAct(btnPause, pause);
        styleAct(btnClose, "off".equals(x.s));
        if (tvA != null) tvA.setText(pos + "%");
        if (barA != null && !dragging) barA.setProgress(pos);
    }

    private void bindAc(String[] p, boolean on) {
        styleToggle(btnToggle, on, on ? "已开 · 点击关闭" : "已关 · 点击开启");
        int mode = p.length > 1 ? pInt(p[1]) : 0, tmp = p.length > 2 ? pInt(p[2]) : 0,
                fan = p.length > 3 ? pInt(p[3]) : 0, swing = p.length > 4 ? pInt(p[4]) : 0;
        if (pillMode != null) pillMode.setText((mode >= 1 && mode <= AC_MODE.length ? AC_MODE[mode - 1] : "未设置") + " ▾");
        if (pillTemp != null) pillTemp.setText((tmp > 0 ? tmp + "℃" : "未设置") + " ▾");
        if (pillFan != null) pillFan.setText((fan >= 0 && fan < AC_FAN.length ? AC_FAN[fan] : "未设置") + " ▾");
        if (pillSwing != null) pillSwing.setText((swing >= 0 && swing < AC_SWING.length ? AC_SWING[swing] : "未设置") + " ▾");
    }

    private void bindFloor(String[] p, boolean on) {
        styleToggle(btnToggle, on, on ? "已开 · 点击关闭" : "已关 · 点击开启");
        curTemp = p.length > 1 ? clamp((int) Math.round(pd(p[1])), 16, 35) : 22;
        if (tvA != null) tvA.setText(curTemp + "℃");
        if (barA != null && !dragging) barA.setProgress(curTemp - 16);
    }

    private void bindFresh(String[] p, boolean on) {
        styleToggle(btnToggle, on, on ? "已开 · 点击关闭" : "已关 · 点击开启");
        curSpeed = p.length > 1 ? clamp((int) Math.round(pd(p[1])), 0, 5) : 0;
        if (pillSpeed != null) pillSpeed.setText((curSpeed == 0 ? "自动" : curSpeed + " 档") + " ▾");
    }

    private void bindMusic(String[] p, boolean on) {
        styleToggle(btnToggle, on, on ? "已开 · 点击关闭" : "已关 · 点击开启");
        curVol = p.length > 1 ? clamp((int) Math.round(pd(p[1])), 0, 100) : 30;
        if (tvA != null) tvA.setText(curVol + "%");
        if (barA != null && !dragging) barA.setProgress(curVol);
    }

    private void bindMeter(Dev x, String[] p) {
        double raw = p.length > 1 ? pd(p[1]) : 0;
        double base = x.eb;
        if (p.length > 1) tvKwh.setText(String.format(Locale.US, "%.3f", Math.max(0, raw - base)));
        else tvKwh.setText("—");
        tvKwhUnit.setText(" kWh（度）");
        tvPower.setText(fmtMeter(p, 2, 1, "W"));
        tvVolt.setText(fmtMeter(p, 3, 1, "V"));
        tvCur.setText(fmtMeter(p, 4, 2, "A"));
        if (base > 0) {
            tvBase.setVisibility(View.VISIBLE);
            tvBase.setText("已清零起算 · 原始累计 " + String.format(Locale.US, "%.3f", raw) + " kWh");
        } else {
            tvBase.setVisibility(View.GONE);
        }
        swTopic = x.sw == null ? "" : x.sw;
        Dev sd = swTopic.isEmpty() ? null : host.dev(swTopic);
        if (sd != null) {
            boolean son = sd.s != null && sd.s.startsWith("on");
            btnSw.setVisibility(View.VISIBLE);
            styleToggle(btnSw, son, son ? "关联开关 · 已开（点按关闭）" : "关联开关 · 已关（点按开启）");
        } else {
            btnSw.setVisibility(View.GONE);
        }
    }

    private void bindPanel(String[] p) {
        String g = p.length > 1 ? p[1] : "";
        String name;
        switch (g) {
            case "1": name = "单击"; break;
            case "2": name = "双击"; break;
            case "3": name = "三击"; break;
            case "4": name = "四击"; break;
            case "240": name = "长按"; break;
            default: name = g; break;
        }
        tvNote.setText("按键事件 · " + (name.isEmpty() ? "-" : name) + "（只读）");
    }

    String getSwTopic() { return swTopic; }

    /** 乐观更新：立即按期望状态重绘，并在 holdMs 内挡住服务器旧状态 */
    void showOptimistic(Dev x, long holdMs) {
        holdUntil = SystemClock.uptimeMillis() + Math.max(60, holdMs);
        d = x;
        bind(x);
    }

    /** 状态/单设备轮询回来后刷新；hold 期间延迟到 hold 结束再绑定最新状态 */
    void refreshFromHost() {
        if (dragging) return;
        if (SystemClock.uptimeMillis() < holdUntil) {
            scheduleHold();
            return;
        }
        Dev x = host.dev(topic);
        if (x != null) bind(x);
    }

    private void scheduleHold() {
        if (holdTask != null) removeCallbacks(holdTask);
        holdTask = new Runnable() {
            @Override public void run() {
                long left = holdUntil - SystemClock.uptimeMillis();
                if (dragging) { postDelayed(this, 300); return; }
                if (left > 0) { postDelayed(this, left + 20); return; }
                holdTask = null;
                Dev x = host.dev(topic);
                if (x != null) bind(x);
            }
        };
        postDelayed(holdTask, 30);
    }

    private Dev cur() {
        Dev x = host.dev(topic);
        return x != null ? x : d;
    }

    // ==================== 空调 / 新风 弹窗 ====================

    private void pickAc(final String fld) {
        Dev x = cur();
        if (x == null) return;
        String[] p = parts(x.s);
        int mode = p.length > 1 ? pInt(p[1]) : 0, tmp = p.length > 2 ? pInt(p[2]) : 0,
                fan = p.length > 3 ? pInt(p[3]) : 0, swing = p.length > 4 ? pInt(p[4]) : 0;
        String[] items;
        int[] vals;
        int checked;
        String title;
        if ("mode".equals(fld)) {
            items = AC_MODE;
            vals = new int[items.length];
            for (int i = 0; i < items.length; i++) vals[i] = i + 1;
            title = "模式";
            checked = (mode >= 1 && mode <= AC_MODE.length) ? mode - 1 : -1;
        } else if ("tmp".equals(fld)) {
            items = new String[17];
            vals = new int[17];
            for (int i = 0; i < 17; i++) { vals[i] = 16 + i; items[i] = vals[i] + " ℃"; }
            title = "温度";
            checked = (tmp >= 16 && tmp <= 32) ? tmp - 16 : -1;
        } else if ("fan".equals(fld)) {
            items = AC_FAN;
            vals = new int[items.length];
            for (int i = 0; i < items.length; i++) vals[i] = i;
            title = "风速";
            checked = (fan >= 0 && fan < AC_FAN.length) ? fan : -1;
        } else {
            items = AC_SWING;
            vals = new int[items.length];
            for (int i = 0; i < items.length; i++) vals[i] = i;
            title = "摆风";
            checked = (swing >= 0 && swing < AC_SWING.length) ? swing : -1;
        }
        final int[] fv = vals;
        new AlertDialog.Builder(host).setTitle(title)
                .setSingleChoiceItems(items, checked, (dlg, which) -> {
                    dlg.dismiss();
                    Dev y = cur();
                    if (y == null) return;
                    host.sendCmd(topic, acMsg(y, fld, fv[which]), 600);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void pickFresh() {
        final String[] items = {"自动", "1 档", "2 档", "3 档", "4 档", "5 档"};
        int checked = (curSpeed >= 0 && curSpeed <= 5) ? curSpeed : -1;
        new AlertDialog.Builder(host).setTitle("新风风速")
                .setSingleChoiceItems(items, checked, (dlg, which) -> {
                    dlg.dismiss();
                    host.sendCmd(topic, "on#" + which, 600);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 与网页 acMsg 一致：on#模式#温度#风速#摆风（未开机时用 set#） */
    static String acMsg(Dev x, String field, int val) {
        String[] p = parts(x.s);
        boolean on = p.length > 0 && "on".equals(p[0]);
        int mode = p.length > 1 ? pInt(p[1]) : 0, tmp = p.length > 2 ? pInt(p[2]) : 0,
                fan = p.length > 3 ? pInt(p[3]) : 0, swing = p.length > 4 ? pInt(p[4]) : 0;
        if (mode <= 0) mode = 2;
        if (tmp <= 0) tmp = 26;
        if ("mode".equals(field)) mode = val;
        else if ("tmp".equals(field)) tmp = val;
        else if ("fan".equals(field)) fan = val;
        else if ("swing".equals(field)) swing = val;
        return (on ? "on" : "set") + "#" + mode + "#" + tmp + "#" + fan + "#" + swing;
    }

    // ==================== 小工具 ====================

    private static String[] parts(String s) {
        if (s == null) return new String[0];
        return s.split("#");
    }

    private static int pInt(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return 0; }
    }

    private static double pd(String s) {
        try { return Double.parseDouble(s.trim()); } catch (Exception e) { return 0; }
    }

    private static int clamp(int v, int a, int b) {
        return Math.max(a, Math.min(b, v));
    }

    private static String fmtMeter(String[] p, int idx, int dec, String unit) {
        if (p.length <= idx) return "—";
        double v = pd(p[idx]);
        if (v <= 0) return "—";
        return String.format(Locale.US, "%." + dec + "f " + unit, v);
    }

    /** 把设备回报的（可能已按亮度缩放的）RGB 归一化后匹配最近色板 */
    private static int nearestPalette(int rgb) {
        double r = (rgb >> 16) & 255, g = (rgb >> 8) & 255, b = rgb & 255;
        double mx = Math.max(1, Math.max(r, Math.max(g, b)));
        r /= mx; g /= mx; b /= mx;
        int best = 0;
        double bd = 1e9;
        for (int i = 0; i < PALETTE.length; i++) {
            int c = PALETTE[i];
            double cr = (c >> 16) & 255, cg = (c >> 8) & 255, cb = c & 255;
            double cm = Math.max(1, Math.max(cr, Math.max(cg, cb)));
            cr /= cm; cg /= cm; cb /= cm;
            double dist = (r - cr) * (r - cr) + (g - cg) * (g - cg) + (b - cb) * (b - cb);
            if (dist < bd) { bd = dist; best = i; }
        }
        return best;
    }
}
