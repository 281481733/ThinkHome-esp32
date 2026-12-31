package com.thinkhome.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 智家控制（原生 Android 端，v4.0）：不依赖 WebView，直接调用 ESP32 网桥的 /api/* JSON 接口。
 * 底部四个标签页：首页 / 房间 / 场景 / 设置，另含「总线模块」「开关绑定」二级页。
 * 首页：顶部一排类型磁贴（开着数量 + 离线数量，点图标一键关闭该类型开着的设备）+ 场景快捷条
 *       + 全部设备（全部 / 按类型 / 按网关 + 设备类型筛选，按使用频率自动排序，最常用排最前）；
 * 房间页：各房间分组（全开 / 全关 / 删除房间）+ 未分组；
 * 场景页：执行 / 录制 / 删除；设置页：网桥地址与扫描、网关管理、WiFi/巴法云、配网热点、OTA、设备管理。
 * 刷新策略与网页一致：前台 2 秒整包；下发指令后 1.2 秒跳过整包并只轮询该设备 /api/dev。
 */
public class MainActivity extends Activity {
    private static final String PREFS = "thinkhome";
    private static final String KEY_BASE = "base";
    private static final String KEY_HIDE = "hideoff";
    private static final String KEY_USAGE = "usage";
    private static final int[] POLL_DELAYS = {250, 600, 1000, 1500, 2200, 3000};
    private static final int HGROUP_ALL = 0, HGROUP_TYPE = 1, HGROUP_GW = 2;
    static final int CAT_ALL = 0, CAT_ENV = 1, CAT_LIGHT = 2, CAT_HVAC = 3, CAT_CURTAIN = 4, CAT_DEV = 5;
    private static final int TAB_HOME = 0, TAB_ROOMS = 1, TAB_SCENES = 2, TAB_SETTINGS = 3;
    private static final int REQ_OTA = 51;

    private SharedPreferences sp;
    private Api api;
    private final Handler h = new Handler(Looper.getMainLooper());
    private ExecutorService netExec;
    private ExecutorService stateExec;

    // 运行态
    private boolean visible = false;
    private boolean stateInFlight = false;
    private boolean tried = false;
    private boolean online = false;
    private long cmdStamp = 0;
    private long skipFullUntil = 0;
    private int baseGen = 0;
    private int scnSeqSeen = -1;
    private boolean hideOff = false;
    private final List<String> favTopics = new ArrayList<>();   // 自定义常用设备（空 = 按使用频率 Top10）
    private static final String KEY_FAV = "fav";
    private String roomsSel = null;        // 房间页当前选中的房间（ROOM_UN 表示未分组）
    private String roomShown = null;       // 上次渲染的房间（用于切换时回到顶部）
    private static final String ROOM_UN = "\u0001未分组";
    private int statusBarH = 0;
    private int curTab = TAB_HOME;
    private int subPage = 0;           // 0 无，1 总线模块，2 开关绑定
    private int homeGroup = HGROUP_TYPE;   // 首页设备列表分组：全部 / 按类型 / 按网关
    private int homeCat = CAT_ALL;         // 首页顶部磁贴筛选
    private int homeFam = -1;              // 首页设备类型筛选（fam）

    // 数据
    private final LinkedHashMap<String, Dev> devs = new LinkedHashMap<>();
    private final List<Gw> gws = new ArrayList<>();
    private final List<String> rooms = new ArrayList<>();
    private final List<Scene> scenes = new ArrayList<>();
    private final List<Ign> devign = new ArrayList<>();
    private final List<String> gwign = new ArrayList<>();
    private final List<Term> terms = new ArrayList<>();
    private final List<String> ignoredTerms = new ArrayList<>();
    private final List<Bind> binds = new ArrayList<>();
    private GwScan gwScan = new GwScan();
    private LrnInfo lrn = new LrnInfo();
    private OtaInfo ota = new OtaInfo();
    private ScnInfo scn = new ScnInfo();
    private String gwAuto = "", bindMsg = "";
    private String fwVer = "", fwIp = "", fwSsid = "", cfgUid = "", gwIp = "";
    private int wifiOn = 1, gwOn = 0, gwAll = 0, mqttOn = 0, apOn = 0, cmdq = 0, termCount = 0;
    private int nvsU = 0, nvsT = 0;
    private long uptime = 0;

    // 使用频率（自动排序：最常用排最前）
    private final Map<String, Integer> usage = new HashMap<>();
    private int usageVer = 0;
    private boolean homeScrollToAnchor = false;
    private View homeAnchor;

    // 视图骨架
    private FrameLayout pageHost;
    private LinearLayout topBar, bottomNav;
    private final View[] navIcons = new View[4];
    private final TextView[] navLabels = new TextView[4];
    private ScrollView pageHome, pageRooms, pageScenes, pageSettings, pageSub;
    private LinearLayout homeContent, roomsRoot, content, scenesContent, settingsContent, subContent;
    private LinearLayout roomsChips;
    private ScrollView scroll;
    private View dot;
    private TextView tvSub, tvTitle, tvBack, tvConnBanner, tvScnBanner, tvHomeStatus;
    private ScrollView roomScroll;

    // 输入框与草稿
    private EditText etBase, etSsid, etPass, etUid, etGwIp, etOtaUrl;
    private String draftBase, draftSsid, draftPass, draftUid, draftGwIp, draftOtaUrl;
    private LinearLayout lanBox;
    private TextView tvLanStatus, tvWifiMsg, wifiListBox;

    // 局域网扫描 / WiFi 扫描状态
    private final List<String> lanFound = new ArrayList<>();
    private boolean lanScanning = false;
    private String lanMsg = "";
    private final boolean[] lanCancel = {false};
    private final List<String> wifiNets = new ArrayList<>();
    private boolean wifiScanning = false;
    private String wifiMsg = "";
    private final List<String> otaLog = new ArrayList<>();

    // 绑定页
    private String bindDev = "", bindGesture = "1";
    private EditText etBindCh, etBindPanel, etBindKey, etBindGch;
    private String draftBindCh, draftBindPanel, draftBindKey, draftBindGch;

    // 签名
    private String chipsSig, roomsSig, bannerSig, homeSig, scenesSig, settingsSig, subSig;
    private final Map<String, DeviceCard> cards = new HashMap<>();
    private final Map<String, Long> cmdSeq = new HashMap<>();
    private DeviceCard detailCard;
    private Toast toast;

    // ==================== 生命周期 ====================

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        sp = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        hideOff = sp.getBoolean(KEY_HIDE, false);
        loadUsage();
        loadFav();
        String savedBase = sp.getString(KEY_BASE, Api.DEF);
        api = new Api(savedBase);
        draftBase = api.base();
        netExec = Executors.newFixedThreadPool(3);
        stateExec = Executors.newSingleThreadExecutor();
        // 内容延伸到状态栏下方（透明状态栏 + 深色图标），首页渐变 / 顶栏白色自然铺到屏幕最顶部
        Window win = getWindow();
        win.setStatusBarColor(Color.TRANSPARENT);
        try {
            win.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        } catch (Exception ignored) {}
        buildUi();
        switchTab(TAB_HOME);
        autoFindBaseIfNeeded(savedBase);
    }

    /** 首次安装未保存网桥地址时自动扫描当前网段；不硬编码任何现场内网 IP */
    private void autoFindBaseIfNeeded(String saved) {
        if (saved != null && !saved.trim().isEmpty()) return;
        toast("正在自动查找网桥…");
        new Thread(() -> LanScan.scan(new LanScan.Cb() {
            @Override public void onFound(String url, int done, int total) {}
            @Override public void onDone(List<String> found) {
                runOnUiThread(() -> {
                    if (found == null || found.isEmpty()) {
                        toast("未自动找到网桥，请到「设置 → 网桥地址」填写或点「扫描局域网」");
                        return;
                    }
                    String u = found.get(0);
                    api.setBase(u);
                    draftBase = u;
                    sp.edit().putString(KEY_BASE, u).apply();
                    toast("已自动连接网桥：" + u);
                    scheduleState(0);
                });
            }
        }, new boolean[]{false})).start();
    }

    private void loadUsage() {
        usage.clear();
        String s = sp.getString(KEY_USAGE, "");
        for (String p : s.split(",")) {
            int e = p.lastIndexOf('=');
            if (e <= 0 || e >= p.length() - 1) continue;
            try {
                int v = Integer.parseInt(p.substring(e + 1).trim());
                if (v > 0) usage.put(p.substring(0, e), v);
            } catch (Exception ignored) {}
        }
        usageVer++;
    }

    private void saveUsage() {
        List<Map.Entry<String, Integer>> es = new ArrayList<>(usage.entrySet());
        Collections.sort(es, (a, b) -> b.getValue() - a.getValue());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < es.size() && i < 240; i++) {
            if (sb.length() > 0) sb.append(',');
            sb.append(es.get(i).getKey()).append('=').append(es.get(i).getValue());
        }
        sp.edit().putString(KEY_USAGE, sb.toString()).apply();
    }

    private int useCount(String t) {
        Integer n = usage.get(t);
        return n == null ? 0 : n;
    }

    private void bumpUsage(String t) {
        if (t == null || t.isEmpty()) return;
        Integer n = usage.get(t);
        usage.put(t, (n == null ? 0 : n) + 1);
        usageVer++;
        saveUsage();
    }

    /** 按使用次数降序（最常用排最前）；次数相同在线优先，其余保持原顺序 */
    private List<Dev> sortByUse(List<Dev> list) {
        List<Dev> out = new ArrayList<>(list);
        Collections.sort(out, (a, b) -> {
            int ua = useCount(a.t), ub = useCount(b.t);
            if (ua != ub) return ub - ua;
            boolean oa = isOffline(a), ob = isOffline(b);
            if (oa != ob) return oa ? 1 : -1;
            return 0;
        });
        return out;
    }

    private static List<String> splitList(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        for (String x : s.split(",")) if (!x.trim().isEmpty()) out.add(x.trim());
        return out;
    }

    private static List<Integer> splitInts(String s) {
        List<Integer> out = new ArrayList<>();
        if (s == null) return out;
        for (String x : s.split(",")) {
            try { if (!x.trim().isEmpty()) out.add(Integer.parseInt(x.trim())); } catch (Exception ignored) {}
        }
        return out;
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
        scheduleState(0);
    }

    @Override
    protected void onStop() {
        visible = false;
        h.removeCallbacks(statePoll);
        h.removeCallbacks(stateTick);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        visible = false;
        lanCancel[0] = true;
        h.removeCallbacksAndMessages(null);
        netExec.shutdownNow();
        stateExec.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (subPage != 0) { switchTab(curTab); return; }
        if (curTab != TAB_HOME) { switchTab(TAB_HOME); return; }
        super.onBackPressed();
    }

    // ==================== 通用小工具 ====================

    private LinearLayout vbox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private LinearLayout hbox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    private LinearLayout.LayoutParams lp(int w, int h, float weight) {
        return new LinearLayout.LayoutParams(w, h, weight);
    }

    private LinearLayout.LayoutParams lpM(int w, int h, float weight, int startDp, int topDp, int endDp, int bottomDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h, weight);
        p.setMarginStart(Ui.dp(this, startDp));
        p.topMargin = Ui.dp(this, topDp);
        p.setMarginEnd(Ui.dp(this, endDp));
        p.bottomMargin = Ui.dp(this, bottomDp);
        return p;
    }

    private LinearLayout card() {
        LinearLayout c = vbox();
        c.setBackground(Ui.gd(this, Ui.CARD, 16, 1, 0xFFEAF0F8));
        int p = Ui.dp(this, 14);
        c.setPadding(p, p, p, p);
        return c;
    }

    private void addCard(LinearLayout parent, LinearLayout card) {
        parent.addView(card, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, 0, 12));
    }

    private TextView sectTitle(String s) { return Ui.tv(this, s, 16, Ui.TEXT, true); }

    private TextView hintTv(String s) {
        TextView t = Ui.tv(this, s, 11, Ui.MUTED, false);
        t.setLineSpacing(Ui.dp(this, 2), 1f);
        return t;
    }

    private TextView btnPrimary(String s) {
        return Ui.btn(this, s, 12, Ui.PRIMARY, Color.WHITE, 10, 0, 0, 12, 8, true, Ui.RIP_W);
    }

    private TextView btnSoft(String s) {
        return Ui.btn(this, s, 12, Ui.SOFT, Ui.PRIMARY, 10, 0, 0, 11, 7, false, Ui.RIP);
    }

    private TextView btnLine(String s) {
        return Ui.btn(this, s, 12, Ui.CARD, Ui.SUB, 10, 1, Ui.LINE, 11, 7, false, Ui.RIP);
    }

    private TextView btnDanger(String s) {
        return Ui.btn(this, s, 12, Ui.DANGERBG, Ui.DANGER, 10, 0, 0, 11, 7, false, 0x22C0392B);
    }

    private EditText et(String hint, String value, int type) {
        EditText e = new EditText(this);
        e.setInputType(type);
        e.setSingleLine(true);
        e.setHint(hint);
        e.setHintTextColor(Ui.MUTED);
        e.setTextSize(14);
        e.setTextColor(Ui.TEXT);
        e.setText(value == null ? "" : value);
        e.setBackground(Ui.gd(this, 0xFFF7F9FC, 9, 1, Ui.LINE));
        int ph = Ui.dp(this, 10), pv = Ui.dp(this, 9);
        e.setPadding(ph, pv, ph, pv);
        return e;
    }

    private void divider(LinearLayout col) {
        View v = new View(this);
        v.setBackgroundColor(Ui.LINE);
        col.addView(v, lpM(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(this, 1)), 0, 0, 12, 0, 10));
    }

    private View hline() {
        View v = new View(this);
        v.setBackgroundColor(Ui.LINE);
        return v;
    }

    // ==================== 界面骨架（顶栏 + 页面容器 + 底部导航） ====================

    private void buildUi() {
        int sbId = getResources().getIdentifier("status_bar_height", "dimen", "android");
        statusBarH = sbId > 0 ? getResources().getDimensionPixelSize(sbId) : 0;
        LinearLayout root = vbox();
        root.setBackgroundColor(Ui.BG);

        // 顶栏（首页以外的页面使用；二级页显示返回）
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.VERTICAL);
        topBar.setBackgroundColor(Color.WHITE);
        topBar.setPadding(Ui.dp(this, 14), statusBarH + Ui.dp(this, 4), Ui.dp(this, 12), Ui.dp(this, 6));
        LinearLayout trow = hbox();
        tvBack = Ui.btn(this, "‹", 26, 0, Ui.PRIMARY, 16, 0, 0, 0, 0, true, Ui.RIP);
        tvBack.setPadding(0, 0, Ui.dp(this, 10), Ui.dp(this, 2));
        tvBack.setVisibility(View.GONE);
        tvBack.setOnClickListener(v -> switchTab(curTab));
        trow.addView(tvBack, new LinearLayout.LayoutParams(Ui.dp(this, 34), Ui.dp(this, 36)));
        tvTitle = Ui.tv(this, "房间", 19, Ui.TEXT, true);
        trow.addView(tvTitle, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        topBar.addView(trow);
        LinearLayout subRow = hbox();
        dot = new View(this);
        dot.setBackground(Ui.gd(this, 0xFFB0B6BE, 5, 0, 0));
        subRow.addView(dot, new LinearLayout.LayoutParams(Ui.dp(this, 8), Ui.dp(this, 8)));
        tvSub = Ui.tv(this, "正在连接…", 11, Ui.SUB, false);
        tvSub.setSingleLine(true);
        tvSub.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams slp = lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        slp.setMarginStart(Ui.dp(this, 6));
        subRow.addView(tvSub, slp);
        LinearLayout.LayoutParams srp = lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0);
        srp.topMargin = Ui.dp(this, 2);
        topBar.addView(subRow, srp);
        root.addView(topBar, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0));
        root.addView(hline(), lpM(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(this, 0.5f)), 0, 0, 0, 0, 0));

        // 连接失败横幅
        tvConnBanner = Ui.tv(this, "", 12, Ui.DANGER, false);
        tvConnBanner.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        tvConnBanner.setBackgroundColor(Ui.DANGERBG);
        tvConnBanner.setOnClickListener(v -> switchTab(TAB_SETTINGS));
        tvConnBanner.setVisibility(View.GONE);
        root.addView(tvConnBanner, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0));

        // 页面容器
        pageHost = new FrameLayout(this);
        root.addView(pageHost, lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        pageHome = new ScrollView(this);
        pageHome.setFillViewport(true);
        pageHome.setVerticalScrollBarEnabled(false);
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFFDCEAFF, 0xFFE9F2FF, 0xFFF4F6FA});
        pageHome.setBackground(g);
        homeContent = vbox();
        homeContent.setPadding(Ui.dp(this, 16), statusBarH + Ui.dp(this, 2), Ui.dp(this, 16), Ui.dp(this, 22));
        pageHome.addView(homeContent, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pageHost.addView(pageHome, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 房间页：顶部操作 chips（新建房间 / 隐藏离线）+ 内部滚动（各房间 + 未分组）
        LinearLayout roomsPage = vbox();
        roomsPage.setBackgroundColor(Ui.BG);
        roomsChips = makeChipsRow();
        roomsPage.addView(wrapScroll(roomsChips), lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0));
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        content = vbox();
        content.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 28));
        scroll.addView(content, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        roomsPage.addView(scroll, lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        roomScroll = scroll;
        roomsView = roomsPage;
        pageHost.addView(roomsPage, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        pageScenes = new ScrollView(this);
        pageScenes.setFillViewport(true);
        pageScenes.setVerticalScrollBarEnabled(false);
        pageScenes.setBackgroundColor(Ui.BG);
        scenesContent = vbox();
        scenesContent.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 28));
        pageScenes.addView(scenesContent, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pageHost.addView(pageScenes, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        pageSettings = new ScrollView(this);
        pageSettings.setFillViewport(true);
        pageSettings.setVerticalScrollBarEnabled(false);
        pageSettings.setBackgroundColor(Ui.BG);
        settingsContent = vbox();
        settingsContent.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 30));
        pageSettings.addView(settingsContent, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pageHost.addView(pageSettings, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        pageSub = new ScrollView(this);
        pageSub.setFillViewport(true);
        pageSub.setVerticalScrollBarEnabled(false);
        pageSub.setBackgroundColor(Ui.BG);
        subContent = vbox();
        subContent.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 30));
        pageSub.addView(subContent, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pageHost.addView(pageSub, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 场景录制横幅（全局，底部导航上方）
        tvScnBanner = Ui.tv(this, "", 12, Ui.WARN, false);
        tvScnBanner.setPadding(Ui.dp(this, 12), Ui.dp(this, 7), Ui.dp(this, 12), Ui.dp(this, 7));
        tvScnBanner.setBackground(Ui.gd(this, Ui.WARNBG, 8, 0, 0));
        tvScnBanner.setClickable(true);
        tvScnBanner.setOnClickListener(v -> stopScene());
        tvScnBanner.setVisibility(View.GONE);
        LinearLayout.LayoutParams bnlp = lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0);
        bnlp.setMargins(Ui.dp(this, 12), Ui.dp(this, 4), Ui.dp(this, 12), Ui.dp(this, 4));
        root.addView(tvScnBanner, bnlp);

        // 底部导航：首页 / 房间 / 场景 / 设置
        bottomNav = new LinearLayout(this);
        bottomNav.setOrientation(LinearLayout.HORIZONTAL);
        bottomNav.setBackgroundColor(Color.WHITE);
        bottomNav.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 8));
        String[] names = {"首页", "房间", "场景", "设置"};
        int[] icons = {Icons.HOME, Icons.ROOMS, Icons.SCENES, Icons.SETTINGS};
        for (int i = 0; i < 4; i++) {
            final int tab = i;
            LinearLayout item = vbox();
            item.setGravity(Gravity.CENTER_HORIZONTAL);
            item.setClickable(true);
            item.setFocusable(true);
            Icons ic = new Icons(this, icons[i], Ui.MUTED);
            item.addView(ic, new LinearLayout.LayoutParams(Ui.dp(this, 24), Ui.dp(this, 24)));
            TextView lb = Ui.tv(this, names[i], 11, Ui.MUTED, false);
            LinearLayout.LayoutParams llp = lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0);
            llp.topMargin = Ui.dp(this, 3);
            item.addView(lb, llp);
            item.setOnClickListener(v -> switchTab(tab));
            bottomNav.addView(item, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            navIcons[i] = ic;
            navLabels[i] = lb;
        }
        root.addView(hline(), lp(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(this, 0.5f)), 0));
        root.addView(bottomNav, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0));

        setContentView(root);
    }

    private LinearLayout roomsView;

    private void switchTab(int t) {
        curTab = t;
        subPage = 0;
        pageHome.setVisibility(t == TAB_HOME ? View.VISIBLE : View.GONE);
        roomsView.setVisibility(t == TAB_ROOMS ? View.VISIBLE : View.GONE);
        pageScenes.setVisibility(t == TAB_SCENES ? View.VISIBLE : View.GONE);
        pageSettings.setVisibility(t == TAB_SETTINGS ? View.VISIBLE : View.GONE);
        pageSub.setVisibility(View.GONE);
        topBar.setVisibility(t == TAB_HOME ? View.GONE : View.VISIBLE);
        tvBack.setVisibility(View.GONE);
        tvTitle.setText(t == TAB_ROOMS ? "房间" : (t == TAB_SCENES ? "场景" : "设置"));
        for (int i = 0; i < 4; i++) {
            boolean on = i == t;
            int col = on ? Ui.PRIMARY : Ui.MUTED;
            if (navIcons[i] instanceof Icons) ((Icons) navIcons[i]).setColor(col);
            navLabels[i].setTextColor(col);
            navLabels[i].setTypeface(android.graphics.Typeface.DEFAULT, on ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        }
        updateHeaderAndBanner();
        if (t == TAB_HOME) { homeSig = null; rebuildHome(); }
        else if (t == TAB_ROOMS) { roomsSig = null; rebuildRoomsPage(); }
        else if (t == TAB_SCENES) { scenesSig = null; rebuildScenesPage(); }
        else { rebuildSettings(); rebuildSettingsIfNeeded(); }
    }

    private void openSub(int p) {
        subPage = p;
        subSig = null;
        pageHome.setVisibility(View.GONE);
        roomsView.setVisibility(View.GONE);
        pageScenes.setVisibility(View.GONE);
        pageSettings.setVisibility(View.GONE);
        pageSub.setVisibility(View.VISIBLE);
        topBar.setVisibility(View.VISIBLE);
        tvBack.setVisibility(View.VISIBLE);
        tvTitle.setText(p == 1 ? "总线模块" : "开关绑定");
        for (int i = 0; i < 4; i++) {
            boolean on = i == curTab;
            if (navIcons[i] instanceof Icons) ((Icons) navIcons[i]).setColor(on ? Ui.PRIMARY : Ui.MUTED);
            navLabels[i].setTextColor(on ? Ui.PRIMARY : Ui.MUTED);
            navLabels[i].setTypeface(android.graphics.Typeface.DEFAULT, on ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        }
        updateHeaderAndBanner();
        subContent.removeAllViews();
        buildSub();
    }

    private LinearLayout makeChipsRow() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 0));
        return r;
    }

    private HorizontalScrollView wrapScroll(View v) {
        HorizontalScrollView s = new HorizontalScrollView(this);
        s.setHorizontalScrollBarEnabled(false);
        s.setOverScrollMode(View.OVER_SCROLL_NEVER);
        s.addView(v, new HorizontalScrollView.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return s;
    }

    // ==================== 顶栏状态 / 横幅 ====================

    private void updateHeaderAndBanner() {
        if (!tried) {
            if (tvSub != null) tvSub.setText("正在连接…");
            if (dot != null) dot.setBackground(Ui.gd(this, 0xFFB0B6BE, 5, 0, 0));
            if (tvConnBanner != null) tvConnBanner.setVisibility(View.GONE);
            if (tvHomeStatus != null) tvHomeStatus.setText("正在连接…");
            return;
        }
        if (online) {
            String sub = (fwIp.isEmpty() ? "已连接" : "已连接 " + fwIp) + " · 网关 " + gwOn + "/" + gwAll + " 在线";
            int offN = 0;
            for (Dev d : devs.values()) if (isOffline(d)) offN++;
            if (offN > 0) sub += " · " + offN + " 台离线";
            if (mqttOn == 0) sub += " · 巴法云离线";
            if (apOn == 1) sub += " · 配网热点";
            if (cmdq > 0) sub += " · " + cmdq + " 条待补发";
            if (tvSub != null) tvSub.setText(sub);
            if (dot != null) dot.setBackground(Ui.gd(this, gwOn > 0 ? 0xFF34C759 : 0xFFFF9F0A, 5, 0, 0));
            if (tvConnBanner != null) tvConnBanner.setVisibility(View.GONE);
            if (tvHomeStatus != null) tvHomeStatus.setText(sub);
        } else {
            if (tvSub != null) tvSub.setText("无法连接 · 正在重试…");
            if (dot != null) dot.setBackground(Ui.gd(this, 0xFFE5484D, 5, 0, 0));
            if (tvConnBanner != null) {
                tvConnBanner.setText("无法连接 " + api.base() + "，正在重试…（点此修改地址或扫描局域网）");
                tvConnBanner.setVisibility(View.VISIBLE);
            }
            if (tvHomeStatus != null) tvHomeStatus.setText("无法连接 " + api.base() + " · 点右上角重试或到设置修改");
        }
    }

    private void setOnline(boolean ok) {
        online = ok;
        updateHeaderAndBanner();
    }

    private void updateScnBanner() {
        String txt = "";
        if (scn != null && scn.a) txt = "正在录制场景「" + scn.name + "」：还剩 " + Math.max(0, scn.left) + " 秒…（点此提前结束）";
        if (txt.equals(bannerSig)) return;
        bannerSig = txt;
        if (txt.isEmpty()) tvScnBanner.setVisibility(View.GONE);
        else {
            tvScnBanner.setText(txt);
            tvScnBanner.setVisibility(View.VISIBLE);
        }
    }

    // ==================== 状态轮询 ====================

    private final Runnable statePoll = new Runnable() {
        @Override public void run() { fetchState(); }
    };
    private final Runnable stateTick = new Runnable() {
        @Override public void run() { if (visible) scheduleState(0); }
    };

    private void scheduleState(long delay) {
        h.removeCallbacks(statePoll);
        h.postDelayed(statePoll, Math.max(0, delay));
    }

    private void refreshAfter(long... delays) {
        for (long d : delays) h.postDelayed(stateTick, Math.max(0, d));
    }

    private void fetchState() {
        if (!visible || stateInFlight) return;
        long now = SystemClock.uptimeMillis();
        if (now < skipFullUntil) {
            scheduleState(skipFullUntil - now + 20);
            return;
        }
        stateInFlight = true;
        final long stamp = cmdStamp;
        final int gen = baseGen;
        stateExec.execute(() -> {
            final Api.Resp r = api.state();
            runOnUiThread(() -> {
                stateInFlight = false;
                if (gen != baseGen) {
                    if (visible) scheduleState(0);
                    return;
                }
                if (!visible) return;
                tried = true;
                if (r.ok && r.j != null) {
                    if (stamp != cmdStamp) {
                        scheduleState(400);
                        return;
                    }
                    applyState(r.j);
                    scheduleState((gwScan.active || ota.busy) ? 1000 : 2000);
                } else {
                    setOnline(false);
                    if (curTab == TAB_HOME && homeSig != null) { homeSig = null; rebuildHome(); }
                    scheduleState(1800);
                }
            });
        });
    }

    private void applyState(JSONObject j) {
        tried = true;
        setOnline(true);
        String nv = j.optString("ver", "");
        if (!nv.isEmpty()) fwVer = nv;
        fwIp = j.optString("ip", "");
        fwSsid = j.optString("ssid", "");
        cfgUid = j.optString("uid", "");
        gwIp = j.optString("gwip", "");
        wifiOn = j.optInt("wifi", 1);
        gwOn = j.optInt("gw", 0);
        gwAll = j.optInt("gwall", 0);
        mqttOn = j.optInt("mqtt", 0);
        apOn = j.optInt("ap", 0);
        cmdq = j.optInt("cmdq", 0);
        uptime = j.optLong("uptime", 0);
        gwAuto = j.optString("gwauto", "");
        bindMsg = j.optString("bindmsg", "");
        JSONObject nvs = j.optJSONObject("nvs");
        if (nvs != null) { nvsU = nvs.optInt("u", 0); nvsT = nvs.optInt("t", 0); }

        JSONObject otaJ = j.optJSONObject("ota");
        if (otaJ != null) {
            OtaInfo no = new OtaInfo();
            no.busy = otaJ.optInt("busy", 0) == 1;
            no.pct = otaJ.optInt("pct", 0);
            no.err = otaJ.optInt("err", 0);
            no.msg = otaJ.optString("msg", "");
            no.ver = otaJ.optString("ver", "");
            no.build = otaJ.optString("build", "");
            ota = no;
        }

        JSONObject lj = j.optJSONObject("lrn");
        if (lj != null) {
            LrnInfo nl = new LrnInfo();
            nl.a = lj.optInt("a", 0) == 1;
            nl.left = lj.optLong("left", 0);
            nl.res = lj.optString("res", "");
            nl.t = lj.optString("t", "");
            nl.m = lj.optString("m", "");
            lrn = nl;
        }

        gws.clear();
        JSONArray ga = j.optJSONArray("gws");
        if (ga != null) {
            for (int i = 0; i < ga.length(); i++) {
                JSONObject o = ga.optJSONObject(i);
                if (o == null) continue;
                Gw g = new Gw();
                g.ip = o.optString("ip", "");
                g.i = o.optInt("i", i);
                g.n = o.optString("n", "");
                g.on = o.optInt("on", 0) == 1;
                g.cid = o.optString("cid", "");
                g.hb = o.optInt("hb", 0);
                g.dev = o.optInt("dev", 0);
                gws.add(g);
            }
        }

        gwign.clear();
        JSONArray gwi = j.optJSONArray("gwign");
        if (gwi != null) for (int i = 0; i < gwi.length(); i++) gwign.add(gwi.optString(i, ""));

        JSONObject gs = j.optJSONObject("gwscan");
        if (gs != null) {
            GwScan ngs = new GwScan();
            ngs.active = gs.optInt("active", 0) == 1;
            ngs.auto = gs.optInt("auto", 0) == 1;
            ngs.done = gs.optInt("done", 0) == 1;
            ngs.pct = gs.optInt("pct", 0);
            JSONArray fa = gs.optJSONArray("found");
            if (fa != null) for (int i = 0; i < fa.length(); i++) {
                JSONObject o = fa.optJSONObject(i);
                if (o == null) continue;
                GwFound f = new GwFound();
                f.ip = o.optString("ip", "");
                f.k = o.optInt("k", 1);
                f.cid = o.optString("cid", "");
                ngs.found.add(f);
            }
            gwScan = ngs;
        }

        rooms.clear();
        JSONArray ra = j.optJSONArray("rooms");
        if (ra != null) for (int i = 0; i < ra.length(); i++) {
            String r = ra.optString(i, "");
            if (!r.isEmpty()) rooms.add(r);
        }

        scenes.clear();
        JSONArray sa = j.optJSONArray("scenes");
        if (sa != null) for (int i = 0; i < sa.length(); i++) {
            JSONObject o = sa.optJSONObject(i);
            if (o == null) continue;
            Scene s = new Scene();
            s.id = o.optInt("id", 0);
            s.n = o.optInt("n", 0);
            s.name = o.optString("name", "");
            scenes.add(s);
        }

        devign.clear();
        JSONArray ia = j.optJSONArray("devign");
        if (ia != null) for (int i = 0; i < ia.length(); i++) {
            JSONObject o = ia.optJSONObject(i);
            if (o == null) continue;
            Ign g = new Ign();
            g.i = o.optInt("i", i);
            g.t = o.optString("t", "");
            g.n = o.optString("n", "");
            devign.add(g);
        }

        terms.clear();
        JSONArray ta = j.optJSONArray("terms");
        if (ta != null) for (int i = 0; i < ta.length(); i++) {
            JSONObject o = ta.optJSONObject(i);
            if (o == null) continue;
            Term t = new Term();
            t.t = o.optString("t", "");
            t.n = o.optString("n", "");
            t.gw = o.optInt("gw", 0);
            t.hw = o.optInt("hw", 0);
            t.v = o.optString("v", "");
            t.phy = o.optLong("phy", 0);
            t.f = o.optInt("f", 0);
            t.on = o.optInt("on", 0);
            t.age = o.optLong("age", 0);
            terms.add(t);
        }
        termCount = terms.size();

        ignoredTerms.clear();
        JSONArray ig = j.optJSONArray("ignored");
        if (ig != null) for (int i = 0; i < ig.length(); i++) ignoredTerms.add(ig.optString(i, ""));

        binds.clear();
        JSONArray ba = j.optJSONArray("binds");
        if (ba != null) for (int i = 0; i < ba.length(); i++) {
            JSONObject o = ba.optJSONObject(i);
            if (o == null) continue;
            Bind b = new Bind();
            b.t = o.optString("t", "");
            b.k = o.optInt("k", 0);
            b.g = o.optInt("g", 0);
            b.ty = o.optInt("ty", 0);
            b.a1 = o.optInt("a1", 0);
            binds.add(b);
        }

        ScnInfo ns = new ScnInfo();
        JSONObject so = j.optJSONObject("scn");
        if (so != null) {
            ns.a = so.optInt("a", 0) == 1;
            ns.left = so.optLong("left", 0);
            ns.seq = so.optLong("seq", 0);
            ns.res = so.optString("res", "");
            ns.name = so.optString("name", "");
            ns.m = so.optString("m", "");
        }
        boolean scnChanged = ns.seq != scn.seq;
        scn = ns;
        if (scnSeqSeen < 0) scnSeqSeen = (int) ns.seq;
        else if (scnChanged) {
            scnSeqSeen = (int) ns.seq;
            if (!ns.m.isEmpty()) toast(ns.m);
        }

        LinkedHashMap<String, Dev> nd = new LinkedHashMap<>();
        JSONArray da = j.optJSONArray("devs");
        if (da != null) for (int i = 0; i < da.length(); i++) {
            JSONObject o = da.optJSONObject(i);
            if (o == null) continue;
            Dev d = Dev.from(o);
            if (!d.t.isEmpty()) nd.put(d.t, d);
        }
        devs.clear();
        devs.putAll(nd);

        if (bindDev.isEmpty() || !devs.containsKey(bindDev)) pickDefaultBindDev();

        updateHeaderAndBanner();
        updateScnBanner();
        if (curTab == TAB_HOME) rebuildHome(); else homeSig = null;
        if (curTab == TAB_ROOMS) rebuildRoomsPage();
        if (curTab == TAB_SCENES) rebuildScenesPage();
        if (curTab == TAB_SETTINGS && subPage == 0) rebuildSettingsIfNeeded();
        if (subPage != 0) rebuildSubIfNeeded();
        refreshCards();
    }

    private void refreshCards() {
        for (DeviceCard c : cards.values()) c.refreshFromHost();
        if (detailCard != null) detailCard.refreshFromHost();
    }

    private void applyDev(Dev nd) {
        if (nd == null || nd.t.isEmpty()) return;
        devs.put(nd.t, nd);
        DeviceCard c = cards.get(nd.t);
        if (c != null) c.refreshFromHost();
        for (DeviceCard m : cards.values()) {
            if (!m.topic.equals(nd.t) && nd.t.equals(m.getSwTopic())) m.refreshFromHost();
        }
        if (detailCard != null) {
            if (detailCard.topic.equals(nd.t) || nd.t.equals(detailCard.getSwTopic())) detailCard.refreshFromHost();
        }
        // 首页 / 房间页的紧凑卡片状态跟随单设备轮询更新
        if (curTab == TAB_HOME) { homeSig = null; rebuildHome(); }
        else if (curTab == TAB_ROOMS) { roomsSig = null; rebuildRoomsPage(); }
    }

    // ==================== 设备工具 ====================

    Dev dev(String topic) { return devs.get(topic); }

    private Gw gwOf(int i) {
        for (Gw g : gws) if (g.i == i) return g;
        return null;
    }

    boolean isOffline(Dev d) {
        Gw g = gwOf(d.gw);
        return g == null || !g.on;
    }

    String gwLabel(int i) {
        Gw g = gwOf(i);
        if (g == null) return "网关 #" + (i + 1);
        String n = g.n == null || g.n.isEmpty() ? g.ip : g.n;
        return n;
    }

    private static boolean isOn(String s) { return s != null && s.startsWith("on"); }

    /** P9C 电表关联的开关设备（d.sw）；没有则返回 null */
    private Dev meterSwitch(Dev d) {
        if (d == null || d.f != 57 || d.sw == null || d.sw.isEmpty()) return null;
        return devs.get(d.sw);
    }

    private static boolean isCtrl(Dev d) {
        int k = DeviceCard.kindOf(d);
        return k != DeviceCard.K_METER && k != DeviceCard.K_RO && k != DeviceCard.K_PANEL;
    }

    static boolean inCat(int cat, int f) {
        switch (cat) {
            case CAT_ENV: return f == 50 || f == 49;
            case CAT_LIGHT: return f == 17 || f == 18 || f == 25 || f == 146;
            case CAT_HVAC: return f == 21 || f == 22 || f == 23 || f == 20 || f == 19;
            case CAT_CURTAIN: return f == 33;
            case CAT_DEV:
                return !(f == 50 || f == 49 || f == 17 || f == 18 || f == 25 || f == 146
                        || f == 21 || f == 22 || f == 23 || f == 20 || f == 19 || f == 33);
            default: return true;
        }
    }

    private static String cntHtml(List<Dev> list) {
        int m = 0;
        for (Dev d : list) if (d.f == 57) m++;
        return m > 0 ? ("共 " + list.size() + " 路（控制 " + (list.size() - m) + " · 电表 " + m + "）") : (list.size() + " 路");
    }

    // ==================== 首页 ====================

    // ---------- 类型磁贴统计 / 一键关闭 ----------

    static String catName(int cat) {
        switch (cat) {
            case CAT_ENV: return "环境";
            case CAT_LIGHT: return "灯";
            case CAT_HVAC: return "暖通";
            case CAT_CURTAIN: return "窗帘";
            case CAT_DEV: return "设备";
            default: return "全部";
        }
    }

    static String catUnit(int cat) {
        switch (cat) {
            case CAT_LIGHT: return "盏";
            case CAT_CURTAIN: return "扇";
            case CAT_HVAC: case CAT_DEV: return "台";
            default: return "个";
        }
    }

    /** 可“开着 / 关着”控制的设备（电表、面板、只读传感器、电锁不算） */
    static boolean isOnLike(Dev d) {
        int k = DeviceCard.kindOf(d);
        return k == DeviceCard.K_SWITCH || k == DeviceCard.K_DIMMER || k == DeviceCard.K_STRIP
                || k == DeviceCard.K_CURTAIN || k == DeviceCard.K_AC || k == DeviceCard.K_FLOOR
                || k == DeviceCard.K_FRESH || k == DeviceCard.K_MUSIC;
    }

    /** 某类型当前开着且在线可控的设备（点磁贴时全部关闭） */
    private List<Dev> onListOfCat(int cat) {
        List<Dev> out = new ArrayList<>();
        for (Dev d : devs.values()) {
            if (!inCat(cat, d.f)) continue;
            if (isOffline(d) || !isOnLike(d) || !isOn(d.s)) continue;
            out.add(d);
        }
        return out;
    }

    private int catOffCount(int cat) {
        int n = 0;
        for (Dev d : devs.values()) if (inCat(cat, d.f) && isOffline(d)) n++;
        return n;
    }

    private String catSub(int cat) {
        int n = 0, on = 0;
        for (Dev d : devs.values()) {
            if (!inCat(cat, d.f)) continue;
            n++;
            if (!isOffline(d) && isOnLike(d) && isOn(d.s)) on++;
        }
        if (n == 0) return "—";
        if (cat == CAT_ENV) return n + " 个";
        if (on > 0) return on + catUnit(cat) + "开着";
        if (cat == CAT_DEV) return n + "个设备";
        return "全关";
    }

    private void confirmCloseCat(final int cat) {
        final List<Dev> onList = onListOfCat(cat);
        if (onList.isEmpty()) return;
        final String label = catName(cat), unit = catUnit(cat);
        new AlertDialog.Builder(this)
                .setTitle("关闭全部" + label + "？")
                .setMessage("当前有 " + onList.size() + " " + unit + label + "开着，确认全部关闭？\n只关闭在线且开着的设备，离线设备会自动跳过。")
                .setPositiveButton("全部关闭", (dlg, w) -> closeDevices(onList, label, unit))
                .setNegativeButton("取消", null)
                .show();
    }

    /** 批量下发 off：先乐观更新界面，再在后台逐条下发，完成后整包校准 */
    private void closeDevices(final List<Dev> list, final String label, final String unit) {
        if (list == null || list.isEmpty()) return;
        final List<String> topics = new ArrayList<>();
        cmdStamp++;
        skipFullUntil = Math.max(skipFullUntil, SystemClock.uptimeMillis() + 1800);
        for (Dev d : list) {
            topics.add(d.t);
            nextSeq(d.t);
            Dev opt = d.copy();
            opt.s = "off";
            devs.put(d.t, opt);
            bumpUsage(d.t);
            DeviceCard c = cards.get(d.t);
            if (c != null) c.showOptimistic(opt, 1600);
            if (detailCard != null && detailCard.topic.equals(d.t)) detailCard.showOptimistic(opt, 1600);
        }
        refreshHome(false);
        toast("正在关闭 " + topics.size() + " " + unit + label + "…");
        netExec.execute(() -> {
            int ok = 0, fail = 0;
            for (String t : topics) {
                Api.Resp r = api.set(t, "off");
                if (r.ok) ok++; else fail++;
            }
            final int fok = ok, ffail = fail;
            runOnUiThread(() -> {
                toast(ffail == 0 ? ("已关闭 " + fok + " " + unit + label) : ("已关闭 " + fok + " 个，" + ffail + " 个失败"));
                refreshAfter(300, 900, 1800);
            });
        });
    }

    // ---------- 首页结构 ----------

    private String homeSig() {
        StringBuilder b = new StringBuilder();
        b.append(online ? 1 : 0).append(tried ? 1 : 0).append('|').append(fwIp).append('|').append(gwOn).append('/').append(gwAll)
                .append('|').append(cmdq).append('|').append(mqttOn).append('|').append(hideOff ? 1 : 0)
                .append('|').append(favTopics.toString()).append('|').append(usageVer).append('|');
        for (Scene sc : scenes) b.append(sc.id).append(':').append(sc.name).append(':').append(sc.n).append(',');
        b.append('|');
        for (Gw g : gws) b.append(g.i).append(':').append(g.n).append(':').append(g.ip).append(':').append(g.on ? 1 : 0).append(',');
        b.append('|');
        for (Dev d : devs.values()) {
            b.append(d.t).append(':').append(d.label()).append(':').append(d.rm).append(':').append(d.f)
                    .append(':').append(d.s).append(':').append(d.gw).append(',');
        }
        return b.toString();
    }

    // ---------- 常用设备（自定义 / 按使用频率 Top10） ----------

    private void loadFav() {
        favTopics.clear();
        String s = sp.getString(KEY_FAV, "");
        for (String p : s.split(",")) {
            String t = p.trim();
            if (!t.isEmpty() && !favTopics.contains(t)) favTopics.add(t);
        }
    }

    private void saveFav() {
        StringBuilder sb = new StringBuilder();
        for (String t : favTopics) {
            if (sb.length() > 0) sb.append(',');
            sb.append(t);
        }
        sp.edit().putString(KEY_FAV, sb.toString()).apply();
    }

    /** 首页「常用设备」：有自定义就按自定义（最多 10 个）；没有自定义时取使用频率最高的 10 个 */
    private List<Dev> commonList() {
        List<Dev> out = new ArrayList<>();
        if (!favTopics.isEmpty()) {
            for (String t : favTopics) {
                Dev d = devs.get(t);
                if (d == null) continue;
                if (hideOff && isOffline(d)) continue;
                out.add(d);
                if (out.size() >= 10) break;
            }
            return out;
        }
        for (Dev d : sortByUse(new ArrayList<>(devs.values()))) {
            if (hideOff && isOffline(d)) continue;
            out.add(d);
            if (out.size() >= 10) break;
        }
        return out;
    }

    /** 自定义常用设备：多选最多 10 个（可按使用频率恢复默认） */
    private void showCommonPicker() {
        if (devs.isEmpty()) {
            toast("还没有设备");
            return;
        }
        final List<Dev> all = sortByUse(new ArrayList<>(devs.values()));
        final String[] labels = new String[all.size()];
        final boolean[] checked = new boolean[all.size()];
        List<String> cur = new ArrayList<>(favTopics);
        if (cur.isEmpty()) {
            for (int i = 0; i < Math.min(10, all.size()); i++) cur.add(all.get(i).t);
        }
        for (int i = 0; i < all.size(); i++) {
            Dev d = all.get(i);
            String rm = d.rm == null || d.rm.isEmpty() ? "未分组" : d.rm;
            labels[i] = d.label() + " · " + rm + " · " + DeviceCard.famName(d.f) + (isOffline(d) ? " · 离线" : "");
            checked[i] = cur.contains(d.t);
        }
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("自定义常用设备（最多 10 个）")
                .setMultiChoiceItems(labels, checked, (d, which, isChecked) -> {
                    if (!isChecked) return;
                    int n = 0;
                    for (boolean b : checked) if (b) n++;
                    if (n > 10) {
                        checked[which] = false;
                        if (d instanceof AlertDialog) ((AlertDialog) d).getListView().setItemChecked(which, false);
                        toast("最多选 10 个常用设备");
                    }
                })
                .setPositiveButton("保存", (d, w) -> {
                    favTopics.clear();
                    for (int i = 0; i < all.size(); i++) if (checked[i]) favTopics.add(all.get(i).t);
                    saveFav();
                    toast(favTopics.isEmpty() ? "未选择，已恢复默认（按使用频率 Top 10）" : "已保存 " + favTopics.size() + " 个常用设备");
                    refreshHome(false);
                })
                .setNeutralButton("恢复默认", (d, w) -> {
                    favTopics.clear();
                    saveFav();
                    toast("已恢复默认：按使用频率 Top 10");
                    refreshHome(false);
                })
                .setNegativeButton("取消", null)
                .create();
        dlg.show();
    }

    private void refreshHome(boolean toDevices) {
        homeScrollToAnchor = toDevices;
        homeSig = null;
        rebuildHome();
    }

    private LinearLayout chipRow() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    private HorizontalScrollView homeChipsWrap(LinearLayout row) {
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setOverScrollMode(View.OVER_SCROLL_NEVER);
        hs.addView(row, new HorizontalScrollView.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return hs;
    }

    private void rebuildHome() {
        if (homeContent == null) return;
        String sig = homeSig();
        if (sig.equals(homeSig)) return;
        homeSig = sig;
        int keepY = pageHome.getScrollY();
        homeContent.removeAllViews();
        homeAnchor = null;

        // 标题 + 状态
        LinearLayout tr = hbox();
        LinearLayout tl = vbox();
        tl.addView(Ui.tv(this, "智家控制", 21, Ui.TEXT, true));
        tvHomeStatus = Ui.tv(this, "", 11, Ui.SUB, false);
        tvHomeStatus.setSingleLine(true);
        tvHomeStatus.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams stlp = lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0);
        stlp.topMargin = Ui.dp(this, 2);
        tl.addView(tvHomeStatus, stlp);
        tr.addView(tl, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView refresh = Ui.btn(this, "⟳", 16, 0x99FFFFFF, Ui.PRIMARY, 18, 0, 0, 0, 0, true, Ui.RIP);
        refresh.setOnClickListener(v -> {
            toast("正在刷新…");
            scheduleState(0);
        });
        tr.addView(refresh, new LinearLayout.LayoutParams(Ui.dp(this, 34), Ui.dp(this, 34)));
        homeContent.addView(tr, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, 0, 0));
        updateHeaderAndBanner();

        int offN = 0;
        for (Dev d : devs.values()) if (isOffline(d)) offN++;

        // 顶部一排：灯 / 暖通 / 窗帘（显示开着数量，点图标关闭该类型开着设备）+ 离线（显示 / 隐藏离线设备）
        LinearLayout tiles = hbox();
        tiles.setGravity(Gravity.TOP);
        addTile(tiles, CAT_LIGHT, "灯", Icons.LIGHT, 0xFFF5A623);
        addTile(tiles, CAT_HVAC, "暖通", Icons.HVAC, 0xFF4A90E2);
        addTile(tiles, CAT_CURTAIN, "窗帘", Icons.CURTAIN, 0xFF8B7CF6);
        addOfflineTile(tiles, offN);
        homeContent.addView(tiles, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));
        TextView tip0 = Ui.tv(this, "点类型 = 关闭该类型全部开着设备 · 点「离线」= 隐藏 / 显示离线设备", 10, Ui.MUTED, false);
        homeContent.addView(tip0, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 5, 0, 0));

        // 场景快捷条（横向滚动，点击执行）
        if (!scenes.isEmpty()) {
            LinearLayout sh = hbox();
            sh.setGravity(Gravity.CENTER_VERTICAL);
            sh.addView(Ui.tv(this, "场景", 14, Ui.TEXT, true), lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView more = Ui.btn(this, "管理 ›", 12, 0, Ui.PRIMARY, 8, 0, 0, 4, 2, true, Ui.RIP);
            more.setOnClickListener(v -> switchTab(TAB_SCENES));
            sh.addView(more);
            homeContent.addView(sh, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 10, 0, 0));
            LinearLayout srow = chipRow();
            for (final Scene sc : scenes) {
                TextView pill = Ui.btn(this, sc.name, 12, Ui.CARD, Ui.TEXT, 14, 1, Ui.LINE, 12, 6, false, Ui.RIP);
                pill.setOnClickListener(v -> runScene(sc.id));
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                plp.setMarginEnd(Ui.dp(this, 6));
                srow.addView(pill, plp);
            }
            homeContent.addView(homeChipsWrap(srow), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 6, 0, 0));
        }

        // 常用设备：只显示最常用的 10 个（可自定义），不再列出其他设备
        final List<Dev> common = commonList();
        LinearLayout dh = hbox();
        dh.setGravity(Gravity.CENTER_VERTICAL);
        dh.addView(Ui.tv(this, "常用设备", 16, Ui.TEXT, true));
        TextView cnt = Ui.tv(this, favTopics.isEmpty() ? "使用频率 Top " + common.size() : "自定义 " + common.size() + " 个", 11, Ui.MUTED, false);
        cnt.setSingleLine(true);
        cnt.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams clp = lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        clp.setMarginStart(Ui.dp(this, 8));
        dh.addView(cnt, clp);
        TextView edit = Ui.btn(this, "自定义", 12, Ui.SOFT, Ui.PRIMARY, 12, 0, 0, 10, 4, false, Ui.RIP);
        edit.setOnClickListener(v -> showCommonPicker());
        Ui.rowChild(dh, edit, 6, 0);
        homeContent.addView(dh, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 12, 0, 7));

        if (devs.isEmpty()) {
            LinearLayout ec = card();
            ec.addView(Ui.tv(this, online ? "还没有发现设备" : "未连接网桥", 14, Ui.TEXT, true));
            ec.addView(hintTv(online ? "网关在线后会自动扫线并在总线发现新模块，稍等片刻或到设置里查看网关状态。" : "请到「设置」填写网桥地址或扫描局域网查找。"), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
            homeContent.addView(ec, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, 0, 10));
        } else if (common.isEmpty()) {
            LinearLayout ec = card();
            ec.addView(Ui.tv(this, hideOff ? "离线设备已隐藏" : "没有可显示的常用设备", 14, Ui.TEXT, true));
            ec.addView(hintTv(hideOff ? "点上方「离线」即可重新显示离线设备；也可点「自定义」挑选常用设备。" : "点右上「自定义」选择最多 10 个常用设备。"), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
            homeContent.addView(ec, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, 0, 10));
        } else {
            addBigGrid(homeContent, common);
        }
        TextView tip = Ui.tv(this, "点按 = 开关 · 长按 = 进入设备设置（风速 / 亮度 / 温度 / 开度等）", 10, Ui.MUTED, false);
        tip.setGravity(Gravity.CENTER);
        homeContent.addView(tip, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));

        if (keepY > 0) {
            pageHome.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
                @Override public void onGlobalLayout() {
                    pageHome.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                    pageHome.scrollTo(0, keepY);
                }
            });
        }
    }

    private void addHomeSection(String title, String sub) { addSectionTo(homeContent, title, sub); }

    private void addSectionTo(LinearLayout parent, String title, String sub) {
        LinearLayout hd = hbox();
        hd.setGravity(Gravity.CENTER_VERTICAL);
        hd.addView(Ui.tv(this, title, 15, Ui.TEXT, true));
        if (sub != null && !sub.isEmpty()) {
            TextView st = Ui.tv(this, sub, 11, Ui.MUTED, false);
            st.setSingleLine(true);
            st.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams slp = lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            slp.setMarginStart(Ui.dp(this, 8));
            hd.addView(st, slp);
        }
        parent.addView(hd, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 12, 0, 7));
    }

    private void addHomeGwSection(Gw g, List<Dev> list) {
        LinearLayout hd = hbox();
        hd.setGravity(Gravity.CENTER_VERTICAL);
        String name = g.n == null || g.n.isEmpty() ? g.ip : g.n;
        hd.addView(Ui.tv(this, name, 15, Ui.TEXT, true));
        TextView st = Ui.tv(this, g.on ? "在线" : "离线", 11, g.on ? Ui.ON : Ui.DANGER, false);
        st.setPadding(Ui.dp(this, 7), Ui.dp(this, 2), Ui.dp(this, 7), Ui.dp(this, 2));
        st.setBackground(Ui.gd(this, g.on ? Ui.ONBG : Ui.DANGERBG, 8, 0, 0));
        Ui.rowChild(hd, st, 8, 0);
        int onC = 0;
        for (Dev d : list) if (!isOffline(d) && isOnLike(d) && isOn(d.s)) onC++;
        String sub = cntHtml(list) + (onC > 0 ? " · " + onC + " 个开着" : "") + " · " + g.ip;
        TextView info = Ui.tv(this, sub, 11, Ui.MUTED, false);
        info.setSingleLine(true);
        info.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams clp = lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        clp.setMarginStart(Ui.dp(this, 8));
        hd.addView(info, clp);
        homeContent.addView(hd, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 12, 0, 7));
    }

    /** 两列大卡片网格（首页常用设备 / 房间设备共用，参考图尺寸）：点按 = 开关，长按 = 进设备设置 */
    private void addBigGrid(LinearLayout parent, List<Dev> list) {
        int n = list.size();
        int h = Ui.dp(this, 116);
        for (int i = 0; i < n; i += 2) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.TOP);
            for (int c = 0; c < 2; c++) {
                int idx = i + c;
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, h, 1f);
                if (c > 0) clp.setMarginStart(Ui.dp(this, 10));
                if (idx < n) row.addView(homeDevTile(list.get(idx)), clp);
                else row.addView(new View(this), clp);
            }
            parent.addView(row, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, 0, 10));
        }
    }

    private int devIcon(Dev d) {
        int k = DeviceCard.kindOf(d);
        if (k == DeviceCard.K_SWITCH || k == DeviceCard.K_DIMMER || k == DeviceCard.K_STRIP) return Icons.LIGHT;
        if (k == DeviceCard.K_CURTAIN) return Icons.CURTAIN;
        if (k == DeviceCard.K_AC) return Icons.AC;
        if (k == DeviceCard.K_FLOOR || k == DeviceCard.K_FRESH) return Icons.HVAC;
        if (k == DeviceCard.K_MUSIC) return Icons.MUSIC;
        if (k == DeviceCard.K_LOCK) return Icons.LOCK;
        if (k == DeviceCard.K_METER) return Icons.METER;
        if (k == DeviceCard.K_PANEL) return Icons.PANEL;
        return Icons.DEVICE;
    }

    private int devIconColor(Dev d) {
        boolean off = isOffline(d);
        boolean ctrlable = isOnLike(d) || isCtrl(d);
        boolean on = !off && ctrlable && isOn(d.s);
        if (off) return 0xFFB8BEC8;
        if (ctrlable && !on) return 0xFF9AA4B2;   // 关着的可控设备图标置灰，开着的用类型色
        if (d.f == 57) {
            Dev sw = meterSwitch(d);
            if (sw != null && !isOn(sw.s)) return 0xFF9AA4B2;   // 电表跟着关联开关亮/灰
        }
        switch (devIcon(d)) {
            case Icons.LIGHT: return 0xFFF5A623;
            case Icons.CURTAIN: return 0xFF8B7CF6;
            case Icons.AC: case Icons.HVAC: return 0xFF4A90E2;
            case Icons.MUSIC: return 0xFFFF6B8A;
            case Icons.LOCK: return 0xFF34C759;
            case Icons.METER: return 0xFF10B981;
            case Icons.PANEL: return 0xFF9AA4B2;
            default: return 0xFF9AA4B2;
        }
    }

    /** 类型磁贴：显示开着数量，点按 = 关闭该类型全部开着设备 */
    private void addTile(LinearLayout row, final int cat, final String label, int iconType, int color) {
        LinearLayout item = vbox();
        item.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout box = new FrameLayout(this);
        box.setBackground(Ui.gd(this, 0xFFFFFFFF, 18, 1, 0xFFEDF2FA));
        Icons ic = new Icons(this, iconType, color);
        box.addView(ic, new FrameLayout.LayoutParams(Ui.dp(this, 26), Ui.dp(this, 26), Gravity.CENTER));
        item.addView(box, new LinearLayout.LayoutParams(Ui.dp(this, 52), Ui.dp(this, 52)));
        item.addView(Ui.tv(this, label, 12, Ui.TEXT, false), lpM(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 5, 0, 0));
        final int onN = onListOfCat(cat).size();
        TextView sb = Ui.tv(this, catSub(cat), 10, onN > 0 ? 0xFFF08C00 : Ui.MUTED, onN > 0);
        sb.setSingleLine(true);
        sb.setEllipsize(TextUtils.TruncateAt.END);
        item.addView(sb, lpM(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 2, 0, 0));
        item.setOnClickListener(v -> {
            if (onN > 0) confirmCloseCat(cat);
            else toast("「" + label + "」当前全关");
        });
        row.addView(item, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    }

    /** 最右磁贴：显示 / 隐藏离线设备（切换 hideOff，与房间页、设置里的开关同步） */
    private void addOfflineTile(LinearLayout row, final int offN) {
        final boolean active = hideOff;
        LinearLayout item = vbox();
        item.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout box = new FrameLayout(this);
        box.setBackground(Ui.rip(this, Ui.gd(this, active ? Ui.SOFT : 0xFFFFFFFF, 18, active ? 1.5f : 1, active ? Ui.PRIMARY : 0xFFEDF2FA), Ui.RIP));
        Icons ic = new Icons(this, Icons.OFFLINE, offN > 0 ? 0xFFE5484D : 0xFF34C759);
        box.addView(ic, new FrameLayout.LayoutParams(Ui.dp(this, 26), Ui.dp(this, 26), Gravity.CENTER));
        item.addView(box, new LinearLayout.LayoutParams(Ui.dp(this, 52), Ui.dp(this, 52)));
        item.addView(Ui.tv(this, "离线", 12, active ? Ui.PRIMARY : Ui.TEXT, active), lpM(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 5, 0, 0));
        String subTxt;
        if (offN == 0) subTxt = "全部在线";
        else if (active) subTxt = "已隐藏 · 点显示";
        else subTxt = offN + " 台 · 点隐藏";
        TextView sb = Ui.tv(this, subTxt, 10, offN == 0 ? Ui.ON : (active ? Ui.PRIMARY : Ui.DANGER), offN > 0);
        sb.setSingleLine(true);
        sb.setEllipsize(TextUtils.TruncateAt.END);
        item.addView(sb, lpM(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 2, 0, 0));
        item.setOnClickListener(v -> {
            if (hideOff || offN > 0) {
                hideOff = !hideOff;
                sp.edit().putBoolean(KEY_HIDE, hideOff).apply();
                roomsSig = null;
                if (curTab == TAB_ROOMS) rebuildRoomsPage();
                refreshHome(false);
                toast(hideOff ? "已隐藏 " + offN + " 台离线设备" : "已显示全部设备");
            } else {
                toast("当前没有离线设备");
            }
        });
        row.addView(item, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    }

    /** 两列大设备卡（参考图样式）：左上大图标 + 右上圆形电源键，左下名称 + 「房间 | 状态」。点按 = 开关，长按 = 设置 */
    private View homeDevTile(final Dev d) {
        boolean off = isOffline(d);
        Dev swDev = meterSwitch(d);
        boolean hasSw = swDev != null;
        boolean ctrlable = isOnLike(d) || isCtrl(d) || hasSw;
        boolean onNow = (hasSw && !isCtrl(d)) ? isOn(swDev.s) : isOn(d.s);
        boolean onState = !off && ctrlable && onNow;
        LinearLayout c = vbox();
        c.setPadding(Ui.dp(this, 12), Ui.dp(this, 11), Ui.dp(this, 12), Ui.dp(this, 11));
        int bg = off ? 0xFFFBF1F0 : (onState ? 0xFFFFFAF0 : Ui.CARD);
        int bd = off ? 0xFFF0D6D3 : (onState ? 0xFFF5E2BE : 0xFFE9EEF6);
        c.setBackground(Ui.rip(this, Ui.gd(this, bg, 18, 1, bd), Ui.RIP));

        // 顶部：大图标（左） + 电源圆钮（右）
        LinearLayout top = hbox();
        top.setGravity(Gravity.TOP);
        FrameLayout iconBox = new FrameLayout(this);
        int iconBg = off ? 0xFFF6E4E2 : (onState ? 0xFFFFEFD2 : 0xFFF2F5FA);
        iconBox.setBackground(Ui.gd(this, iconBg, 14, 0, 0));
        Icons ic = new Icons(this, devIcon(d), devIconColor(d));
        iconBox.addView(ic, new FrameLayout.LayoutParams(Ui.dp(this, 30), Ui.dp(this, 30), Gravity.CENTER));
        top.addView(iconBox, new LinearLayout.LayoutParams(Ui.dp(this, 46), Ui.dp(this, 46)));
        top.addView(new View(this), lp(0, 1, 1f));
        if (ctrlable) {
            FrameLayout pwr = new FrameLayout(this);
            int pbg, pfg;
            if (off) { pbg = 0xFFF7DAD7; pfg = 0xFFE5484D; }
            else if (onState) { pbg = 0xFF34C759; pfg = 0xFFFFFFFF; }
            else { pbg = 0xFFEDF0F5; pfg = 0xFF7A8492; }
            pwr.setBackground(Ui.gd(this, pbg, 17, 0, 0));
            Icons pic = new Icons(this, Icons.POWER, pfg);
            pwr.addView(pic, new FrameLayout.LayoutParams(Ui.dp(this, 19), Ui.dp(this, 19), Gravity.CENTER));
            pwr.setOnClickListener(v -> homeDevTap(d));
            top.addView(pwr, new LinearLayout.LayoutParams(Ui.dp(this, 34), Ui.dp(this, 34)));
        } else if (d.f == 57) {
            TextView tag = Ui.tv(this, "电表", 10, 0xFF10B981, true);
            tag.setBackground(Ui.gd(this, 0xFFE7F7F1, 10, 0, 0));
            tag.setPadding(Ui.dp(this, 7), Ui.dp(this, 3), Ui.dp(this, 7), Ui.dp(this, 3));
            top.addView(tag);
        }
        c.addView(top);
        c.addView(new View(this), lp(0, 0, 1f));

        // 名称
        TextView nm = Ui.tv(this, d.label(), 15, Ui.TEXT, true);
        nm.setSingleLine(true);
        nm.setEllipsize(TextUtils.TruncateAt.END);
        c.addView(nm);
        // 副标题：房间 | 状态
        String st;
        if (off) st = "离线";
        else if (ctrlable) st = onNow ? "开着" : "关着";
        else st = d.f == 57 ? "电表" : "—";
        String rm = d.rm == null ? "" : d.rm.trim();
        String subTxt = rm.isEmpty() ? st : (rm + " | " + st);
        int subColor = off ? Ui.DANGER : (onState ? 0xFFE07A00 : Ui.SUB);
        TextView sub = Ui.tv(this, subTxt, 11, subColor, onState);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        c.addView(sub, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));

        c.setOnClickListener(v -> homeDevTap(d));
        c.setOnLongClickListener(v -> {
            openDevDialog(d.t);
            return true;
        });
        return c;
    }

    private void homeDevTap(Dev d) {
        if (isOffline(d)) { toast("「" + d.label() + "」所属网关离线"); return; }
        if (isCtrl(d)) {
            boolean on = isOnLike(d) ? onStateOf(d) : isOn(d.s);
            sendCmd(d.t, on ? "off" : "on", 500);
            return;
        }
        // 电表（P9C 断路器）：点卡片 / 电源钮 = 开关关联的开关设备
        Dev sw = meterSwitch(d);
        if (sw != null) {
            if (isOffline(sw)) { toast("关联开关「" + sw.label() + "」所属网关离线"); return; }
            sendCmd(sw.t, isOn(sw.s) ? "off" : "on", 500);
            return;
        }
        openDevDialog(d.t);
    }

    private static boolean onStateOf(Dev d) {
        return isOnLike(d) && isOn(d.s);
    }

    private void addTwoCol(LinearLayout parent, List<View> tiles) {
        int n = tiles.size();
        for (int i = 0; i < n; i += 2) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.TOP);
            for (int c = 0; c < 2; c++) {
                int idx = i + c;
                LinearLayout.LayoutParams plp;
                if (idx < n) {
                    plp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                    row.addView(tiles.get(idx), plp);
                } else {
                    plp = new LinearLayout.LayoutParams(0, 1, 1f);
                    row.addView(new View(this), plp);
                }
                if (c == 1) plp.setMarginStart(Ui.dp(this, 11));
            }
            parent.addView(row, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, 0, 11));
        }
    }

    private void openDevDialog(final String topic) {
        final Dev d = devs.get(topic);
        if (d == null) return;
        LinearLayout box = vbox();
        int pad = Ui.dp(this, 14);
        box.setPadding(pad, Ui.dp(this, 6), pad, pad);
        DeviceCard c = new DeviceCard(this, d.copy(), DeviceCard.kindOf(d));
        detailCard = c;
        box.addView(c, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0));
        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        new AlertDialog.Builder(this).setView(sv).setNegativeButton("关闭", null)
                .setOnDismissListener(dlg -> detailCard = null)
                .show();
    }

    // ==================== 房间页（各房间 + 未分组设备） ====================

    private void refreshRooms() {
        roomsSig = null;
        if (curTab == TAB_ROOMS) rebuildRoomsPage();
    }

    private void rebuildRoomsPage() {
        if (content == null || roomsChips == null) return;
        int offN = 0;
        for (Dev d : devs.values()) if (isOffline(d)) offN++;
        List<Dev> base = new ArrayList<>();
        for (Dev d : devs.values()) if (!hideOff || !isOffline(d)) base.add(d);
        final List<Dev> un = new ArrayList<>();
        for (Dev d : base) if (d.rm == null || d.rm.isEmpty()) un.add(d);

        // 当前选中的房间：默认第一个房间，没有房间时选「未分组」
        String sel = roomsSel;
        boolean selOk = sel != null && (ROOM_UN.equals(sel) ? (!un.isEmpty() || rooms.isEmpty()) : rooms.contains(sel));
        if (!selOk) sel = rooms.isEmpty() ? (un.isEmpty() ? null : ROOM_UN) : rooms.get(0);
        roomsSel = sel;

        // 顶部：各房间名称标签 + 未分组 + 新建房间 + 隐藏/显示离线
        List<ChipSpec> chips = new ArrayList<>();
        for (final String room : rooms) {
            int n = 0;
            for (Dev d : base) if (room.equals(d.rm)) n++;
            chips.add(new ChipSpec(room + " " + n, room.equals(sel), () -> selectRoom(room)));
        }
        chips.add(new ChipSpec("未分组 " + un.size(), ROOM_UN.equals(sel), () -> selectRoom(ROOM_UN)));
        chips.add(new ChipSpec("＋ 新建房间", false, 1, this::promptRoomAdd));
        if (offN > 0 || hideOff) {
            chips.add(new ChipSpec((hideOff ? "显示离线 " : "隐藏离线 ") + offN, hideOff, () -> {
                hideOff = !hideOff;
                sp.edit().putBoolean(KEY_HIDE, hideOff).apply();
                roomsSig = null;
                if (curTab == TAB_ROOMS) rebuildRoomsPage();
                if (curTab == TAB_HOME) refreshHome(false);
            }));
        }
        String cs = chipsSigOf(chips);
        if (!cs.equals(chipsSig)) {
            chipsSig = cs;
            fillChips(roomsChips, chips);
        }

        StringBuilder sig = new StringBuilder();
        sig.append(online ? 1 : 0).append('|').append(tried ? 1 : 0).append('|').append(hideOff ? 1 : 0).append('|').append(usageVer).append('|')
                .append(sel == null ? "" : sel).append('|');
        for (String r : rooms) sig.append(r).append(',');
        sig.append('|');
        for (Gw g : gws) sig.append(g.i).append(':').append(g.on ? 1 : 0).append(':').append(g.n).append(':').append(g.ip).append(',');
        sig.append('|');
        for (Dev d : base) {
            Dev sw = meterSwitch(d);
            sig.append(d.t).append(':').append(d.label()).append(':').append(d.rm).append(':').append(d.f)
                    .append(':').append(d.gw).append(':').append(d.cc ? 1 : 0).append(':').append(d.sw)
                    .append(':').append(d.s).append(':').append(sw == null ? "" : sw.s).append('.');
        }
        if (sig.toString().equals(roomsSig)) return;
        roomsSig = sig.toString();

        String selKey = sel == null ? "" : sel;
        boolean selChanged = roomShown == null || !roomShown.equals(selKey);
        int keepY = selChanged || roomScroll == null ? 0 : roomScroll.getScrollY();
        roomShown = selKey;
        content.removeAllViews();
        cards.clear();

        if (sel == null) {
            content.addView(emptyHint(offN), fillLp());
        } else {
            boolean isUn = ROOM_UN.equals(sel);
            List<Dev> rl = new ArrayList<>();
            if (isUn) rl.addAll(un);
            else for (Dev d : base) if (sel.equals(d.rm)) rl.add(d);
            List<Dev> sorted = sortByUse(rl);
            content.addView(roomHeader(isUn ? "未分组" : sel, sorted, !isUn));
            if (sorted.isEmpty()) {
                LinearLayout ec = card();
                ec.addView(Ui.tv(this, isUn ? "没有未分组设备" : "这个房间暂时没有设备", 13, Ui.TEXT, true));
                ec.addView(hintTv(isUn ? "所有设备都已分到各个房间。" : "长按「未分组」里的设备 → 右上角 ⋯ → 移动到房间，即可放进这个房间。"), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
                content.addView(ec, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 2, 0, 10));
            } else {
                addBigGrid(content, sorted);
                TextView rtip = Ui.tv(this, "点按 = 开关 · 长按 = 进入设备设置（风速 / 亮度 / 温度 / 开度等）", 10, Ui.MUTED, false);
                rtip.setGravity(Gravity.CENTER);
                content.addView(rtip, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 2, 0, 0));
            }
        }
        if (selChanged && roomScroll != null) roomScroll.post(() -> roomScroll.scrollTo(0, 0));
        else if (keepY > 0 && roomScroll != null) roomScroll.post(() -> roomScroll.scrollTo(0, keepY));
    }

    private void selectRoom(String room) {
        roomsSel = room;
        roomsSig = null;
        if (curTab == TAB_ROOMS) rebuildRoomsPage();
    }

    void devMenu(String topic) {
        final Dev d = devs.get(topic);
        if (d == null) return;
        final boolean off = isOffline(d);
        final String[] items = off ? new String[]{"移动到房间", "改名", "删除离线设备"} : new String[]{"移动到房间", "改名"};
        new AlertDialog.Builder(this)
                .setTitle(d.label())
                .setItems(items, (dlg, which) -> {
                    if (which == 0) pickRoom(topic);
                    else if (which == 1) renameDev(topic);
                    else confirmDeleteDev(topic);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private TextView emptyHint(int offN) {
        String txt;
        if (!online && devs.isEmpty()) txt = "正在连接网桥，请稍候…";
        else if (hideOff && offN > 0) txt = "已隐藏 " + offN + " 台离线设备，点上方「显示离线」查看";
        else txt = "还没有设备";
        TextView t = Ui.tv(this, txt, 13, Ui.MUTED, false);
        t.setPadding(0, Ui.dp(this, 24), 0, 0);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    private View roomHeader(final String room, List<Dev> list, boolean canOp) {
        LinearLayout hd = new LinearLayout(this);
        hd.setOrientation(LinearLayout.HORIZONTAL);
        hd.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hdlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hdlp.topMargin = Ui.dp(this, 2);
        hdlp.bottomMargin = Ui.dp(this, 10);
        hd.setLayoutParams(hdlp);
        hd.addView(Ui.tv(this, room, 17, Ui.TEXT, true));
        TextView cnt = Ui.tv(this, cntHtml(list), 11, Ui.MUTED, false);
        cnt.setSingleLine(true);
        cnt.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        clp.setMarginStart(Ui.dp(this, 8));
        hd.addView(cnt, clp);
        if (canOp) {
            TextView on = Ui.btn(this, "全开", 12, Ui.SOFT, Ui.PRIMARY, 9, 0, 0, 9, 5, false, Ui.RIP);
            on.setOnClickListener(v -> roomOp(room, "on"));
            Ui.rowChild(hd, on, 4, 0);
            TextView off = Ui.btn(this, "全关", 12, Ui.CARD, Ui.SUB, 9, 1, Ui.LINE, 9, 5, false, Ui.RIP);
            off.setOnClickListener(v -> roomOp(room, "off"));
            Ui.rowChild(hd, off, 4, 0);
            TextView del = Ui.btn(this, "删除", 12, Ui.DANGERBG, Ui.DANGER, 9, 0, 0, 8, 5, false, 0x22C0392B);
            del.setOnClickListener(v -> confirmDelRoom(room));
            Ui.rowChild(hd, del, 4, 0);
        }
        return hd;
    }

    private LinearLayout.LayoutParams fillLp() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    // ==================== 筛选 chips 复用 ====================

    private static final class ChipSpec {
        final String text;
        final boolean active;
        final int style;
        final Runnable click;

        ChipSpec(String text, boolean active, Runnable click) { this(text, active, 0, click); }

        ChipSpec(String text, boolean active, int style, Runnable click) {
            this.text = text;
            this.active = active;
            this.style = style;
            this.click = click;
        }
    }

    private TextView chipView(ChipSpec c) {
        final Runnable r = c.click;
        TextView t;
        if (c.style == 1) {
            t = Ui.btn(this, c.text, 13, Ui.SOFT, Ui.PRIMARY, 17, 0, 0, 12, 7, false, Ui.RIP);
        } else {
            t = Ui.btn(this, c.text, 13, c.active ? Ui.PRIMARY : Ui.CARD, c.active ? Color.WHITE : Ui.SUB,
                    17, c.active ? 0 : 1, Ui.LINE, 12, 7, c.active, c.active ? Ui.RIP_W : Ui.RIP);
        }
        if (r != null) t.setOnClickListener(v -> r.run());
        return t;
    }

    private static String chipsSigOf(List<ChipSpec> l) {
        StringBuilder sb = new StringBuilder();
        for (ChipSpec c : l) sb.append(c.style).append(c.text).append(c.active ? '1' : '0').append('\u0001');
        return sb.toString();
    }

    private void fillChips(LinearLayout row, List<ChipSpec> list) {
        row.removeAllViews();
        for (ChipSpec c : list) {
            TextView t = chipView(c);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(Ui.dp(this, 6));
            row.addView(t, lp);
        }
    }

    // ==================== 场景页 ====================

    private void rebuildScenesPage() {
        StringBuilder sig = new StringBuilder();
        sig.append(online ? 1 : 0).append('|').append(scn.a ? 1 : 0).append('|').append(binds.size()).append('|').append(scenes.size()).append('|');
        for (Scene s : scenes) sig.append(s.id).append(':').append(s.name).append(':').append(s.n).append('\u0001');
        if (sig.toString().equals(scenesSig)) return;
        scenesSig = sig.toString();
        scenesContent.removeAllViews();

        // 开关绑定入口：把墙面开关 / 面板按键绑定到设备、场景或房间
        LinearLayout bc = card();
        LinearLayout br = hbox();
        br.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout bcol = vbox();
        bcol.addView(sectTitle("开关绑定"));
        bcol.addView(hintTv("把墙面开关 / 面板按键绑定到设备、场景或房间，按一下即执行。"), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
        br.addView(bcol, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView bgo = btnSoft("管理 " + binds.size() + " ›");
        bgo.setOnClickListener(v -> openSub(2));
        Ui.rowChild(br, bgo, 8, 0);
        bc.addView(br);
        addCard(scenesContent, bc);

        // 录制卡
        LinearLayout rc = card();
        rc.addView(sectTitle("录制新场景"));
        rc.addView(hintTv("点「录制场景」起名后，20 秒内到旧面板 / 原 App 上执行一次场景，ESP32 会抓取设备变化并保存为本地场景（最多 8 个），之后一键执行即可。"), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
        if (scn.a) {
            TextView run = btnPrimary("正在录制「" + scn.name + "」还剩 " + Math.max(0, scn.left) + " 秒 · 点此提前结束");
            run.setBackground(Ui.gd(this, Ui.WARN, 10, 0, 0));
            run.setOnClickListener(v -> stopScene());
            rc.addView(run, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 10, 0, 0));
        } else {
            TextView rec = btnPrimary("＋ 录制场景");
            rec.setOnClickListener(v -> promptRecordScene());
            rc.addView(rec, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 10, 0, 0));
        }
        addCard(scenesContent, rc);

        // 场景列表
        scenesContent.addView(Ui.tv(this, "我的场景（" + scenes.size() + "）", 16, Ui.TEXT, true), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 8));
        if (scenes.isEmpty()) {
            LinearLayout ec = card();
            ec.addView(hintTv("暂无场景。录好一个后会出现「▶ 执行 / 删除」按钮，并可在首页「常用场景」显示。"));
            addCard(scenesContent, ec);
        }
        for (final Scene s : scenes) {
            LinearLayout c = card();
            c.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12));
            LinearLayout r = hbox();
            LinearLayout col = vbox();
            TextView nm = Ui.tv(this, s.name, 15, Ui.TEXT, true);
            nm.setSingleLine(true);
            nm.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(nm);
            col.addView(Ui.tv(this, s.n + " 条动作 · 本地场景", 11, Ui.MUTED, false), lpM(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 3, 0, 0));
            r.addView(col, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView run = btnSoft("▶ 执行");
            run.setOnClickListener(v -> runScene(s.id));
            r.addView(run, lpM(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 6, 0, 6, 0));
            TextView del = btnLine("删除");
            del.setOnClickListener(v -> confirmDelScene(s.id, s.name));
            r.addView(del, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0));
            c.addView(r);
            addCard(scenesContent, c);
        }

        TextView foot = hintTv("场景由 ESP32 本地保存与执行，不依赖巴法云；执行后各设备状态会自动刷新。");
        scenesContent.addView(foot, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 6, 0, 0));
    }

    // ==================== 设置页 ====================

    private void saveDrafts() {
        if (etBase != null) draftBase = etBase.getText().toString();
        if (etSsid != null) draftSsid = etSsid.getText().toString();
        if (etPass != null) draftPass = etPass.getText().toString();
        if (etUid != null) draftUid = etUid.getText().toString();
        if (etGwIp != null) draftGwIp = etGwIp.getText().toString();
        if (etOtaUrl != null) draftOtaUrl = etOtaUrl.getText().toString();
    }

    private void clearFocusNow() {
        View f = getCurrentFocus();
        if (f != null) f.clearFocus();
    }

    private boolean settingsEditing() {
        View f = getCurrentFocus();
        if (f == null) return false;
        if (!(f instanceof EditText)) return false;
        return isChildOf(f, settingsContent);
    }

    private boolean subEditing() {
        View f = getCurrentFocus();
        if (f == null || !(f instanceof EditText)) return false;
        return isChildOf(f, subContent);
    }

    private static boolean isChildOf(View v, ViewGroup parent) {
        if (parent == null) return false;
        while (v != null) {
            if (v == parent) return true;
            if (!(v.getParent() instanceof View)) return false;
            v = (View) v.getParent();
        }
        return false;
    }

    private String settingsSig() {
        StringBuilder b = new StringBuilder();
        b.append(online ? 1 : 0).append('|').append(fwVer).append('|').append(fwIp).append('|').append(termCount)
                .append('|').append(nvsU).append('|').append(wifiOn).append('|').append(fwSsid).append('|').append(cfgUid)
                .append('|').append(mqttOn).append('|').append(cmdq).append('|').append(apOn).append('|');
        for (Gw g : gws) b.append(g.ip).append(':').append(g.n).append(':').append(g.on ? 1 : 0).append(':').append(g.dev).append(',');
        b.append('|');
        for (String s : gwign) b.append(s).append(',');
        b.append('|').append(gwAuto).append('|');
        b.append(gwScan.active ? 1 : 0).append(gwScan.done ? 1 : 0).append(gwScan.auto ? 1 : 0).append(gwScan.pct).append(':');
        for (GwFound f : gwScan.found) b.append(f.ip).append('/').append(f.k).append(',');
        b.append('|');
        for (Ign ig : devign) b.append(ig.i).append(':').append(ig.t).append(',');
        b.append('|').append(lanScanning ? 1 : 0).append(lanMsg).append(lanFound.toString());
        b.append('|').append(wifiScanning ? 1 : 0).append(wifiMsg).append(wifiNets.toString());
        b.append('|').append(ota.busy ? 1 : 0).append(ota.pct).append(ota.msg).append(otaLog.toString());
        return b.toString();
    }

    private void rebuildSettingsIfNeeded() {
        if (settingsContent == null || subPage != 0) return;
        if (settingsEditing()) return;
        if (settingsSig().equals(settingsSig)) return;
        rebuildSettings();
    }

    private void rebuildSettings() {
        if (settingsContent == null) return;
        saveDrafts();
        settingsContent.removeAllViews();

        // ---------- 1. 网桥连接 ----------
        LinearLayout c1 = card();
        c1.addView(sectTitle("网桥连接"));
        c1.addView(hintTv("ESP32 网桥地址（例如 192.168.x.x）。点「扫描局域网」可自动找。"), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
        etBase = et("192.168.x.x", draftBase, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        c1.addView(etBase, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));
        LinearLayout br = hbox();
        TextView save = btnPrimary("保存并连接");
        save.setOnClickListener(v -> saveBaseFromField());
        br.addView(save, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 0, 0, 4, 0));
        TextView scan = btnSoft("扫描局域网");
        scan.setOnClickListener(v -> startLanScan());
        br.addView(scan, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 4, 0, 0, 0));
        c1.addView(br, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 10, 0, 0));
        tvLanStatus = Ui.tv(this, lanMsg, 11, lanScanning ? Ui.PRIMARY : (lanMsg.startsWith("未找到") || lanMsg.startsWith("扫描失败") ? Ui.DANGER : Ui.MUTED), false);
        c1.addView(tvLanStatus, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 6, 0, 0));
        lanBox = vbox();
        c1.addView(lanBox);
        for (final String url : lanFound) {
            LinearLayout r = hbox();
            r.addView(Ui.tv(this, url, 13, Ui.TEXT, false), lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView use = btnSoft("使用");
            use.setOnClickListener(v -> {
                if (etBase != null) etBase.setText(url);
                draftBase = url;
                toast("已填入 " + url + "，点「保存并连接」");
            });
            r.addView(use, lpM(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));
            lanBox.addView(r);
        }
        addCard(settingsContent, c1);

        // ---------- 2. 系统状态 ----------
        LinearLayout c2 = card();
        c2.addView(sectTitle("系统状态"));
        StringBuilder info = new StringBuilder();
        info.append(online ? "已连接 " : "未连接 ").append(api.base());
        if (!fwVer.isEmpty()) info.append(" · 固件 ").append(fwVer);
        if (uptime > 0) info.append(" · 运行 ").append(uptime / 60).append(" 分钟");
        info.append("\n设备 ").append(devs.size()).append(" 路 · 模块 ").append(termCount).append(" 个");
        if (nvsT > 0) info.append(" · NVS ").append(nvsU).append("/").append(nvsT);
        if (cmdq > 0) info.append(" · 待补发 ").append(cmdq).append(" 条");
        if (apOn == 1) info.append(" · 配网热点已开");
        info.append("\nWiFi ").append(fwSsid.isEmpty() ? "-" : fwSsid).append(wifiOn == 1 ? "" : "（未连接）")
                .append(" · 巴法云 ").append(mqttOn == 1 ? "在线" : "离线");
        for (Gw g : gws) {
            info.append("\n网关 ").append(g.n == null || g.n.isEmpty() ? "?" : g.n).append(" ").append(g.ip)
                    .append(g.on ? " 在线" : " 离线").append(" · ").append(g.dev).append(" 路");
        }
        TextView tvInfo = Ui.tv(this, info.toString(), 12, Ui.SUB, false);
        tvInfo.setLineSpacing(Ui.dp(this, 3), 1f);
        c2.addView(tvInfo, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));
        addCard(settingsContent, c2);

        // ---------- 3. 网关管理 ----------
        LinearLayout c3 = card();
        c3.addView(sectTitle("网关管理"));
        c3.addView(hintTv("新网关（开放 3030 或发 UDP 1011 广播）会自动发现并自动加入；手动「移除」过的不会再被自动加回，可点「恢复自动发现」或手动添加。"), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
        if (gws.isEmpty()) c3.addView(hintTv("还没有网关，点下方「开始扫描网关」或填 IP 手动添加。"), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));
        for (final Gw g : gws) {
            LinearLayout blk = vbox();
            blk.setBackground(Ui.gd(this, 0xFFF7F9FC, 12, 1, Ui.LINE));
            int bp = Ui.dp(this, 10);
            blk.setPadding(bp, bp, bp, bp);
            blk.setLayoutParams(lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));
            LinearLayout r1 = hbox();
            String nm = g.n == null || g.n.isEmpty() ? g.ip : g.n;
            r1.addView(Ui.tv(this, nm, 14, Ui.TEXT, true), lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView st = Ui.tv(this, g.on ? "在线" : "离线", 11, g.on ? Ui.ON : Ui.DANGER, false);
            st.setPadding(Ui.dp(this, 7), Ui.dp(this, 2), Ui.dp(this, 7), Ui.dp(this, 2));
            st.setBackground(Ui.gd(this, g.on ? Ui.ONBG : Ui.DANGERBG, 8, 0, 0));
            r1.addView(st);
            blk.addView(r1);
            blk.addView(Ui.tv(this, g.ip + " · " + g.dev + " 路设备 · 网关 #" + (g.i + 1)
                    + (g.cid.isEmpty() ? "" : " · coord " + g.cid.substring(0, Math.min(8, g.cid.length()))), 11, Ui.MUTED, false),
                    lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 3, 0, 0));
            LinearLayout r2 = hbox();
            TextView rn = btnSoft("改名");
            rn.setOnClickListener(v -> gwRename(g.ip, g.n == null ? "" : g.n));
            r2.addView(rn, lpM(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 6, 0, 0));
            TextView dl = btnDanger("移除");
            dl.setOnClickListener(v -> confirmGwDel(g.ip));
            r2.addView(dl, lpM(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 6, 0, 0, 0));
            blk.addView(r2, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 6, 0, 0));
            c3.addView(blk);
        }
        if (!gwign.isEmpty()) {
            c3.addView(Ui.tv(this, "已手动移除（不会自动加回）", 12, Ui.SUB, false), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 10, 0, 4));
            for (final String ip : gwign) {
                LinearLayout r = hbox();
                r.addView(Ui.tv(this, ip, 13, Ui.TEXT, false), lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                TextView al = btnSoft("恢复自动发现");
                al.setOnClickListener(v -> gwAllow(ip));
                r.addView(al);
                c3.addView(r, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
            }
        }
        LinearLayout ar = hbox();
        etGwIp = et("手动添加网关 IP，如 192.168.x.x", draftGwIp, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        ar.addView(etGwIp, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 0, 0, 6, 0));
        TextView addB = btnPrimary("添加");
        addB.setOnClickListener(v -> {
            String ip = etGwIp == null ? "" : etGwIp.getText().toString().trim();
            if (ip.isEmpty()) { toast("请填写网关 IP"); return; }
            draftGwIp = "";
            gwAct("add", ip, null, "已添加网关，正在连接");
        });
        ar.addView(addB, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0));
        c3.addView(ar, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 10, 0, 0));

        // 扫描
        LinearLayout sr = hbox();
        TextView gsBtn = btnSoft("开始扫描网关");
        gsBtn.setOnClickListener(v -> startGwScan());
        sr.addView(gsBtn, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0));
        String gtxt;
        if (gwScan.active) gtxt = (gwScan.auto ? "自动扫描 " : "扫描中 ") + gwScan.pct + "%…";
        else if (gwScan.done) gtxt = "扫描完成，发现 " + gwScan.found.size() + " 台";
        else gtxt = "后台每 5 分钟自动扫描一次";
        TextView stv = Ui.tv(this, gtxt, 11, gwScan.active ? Ui.PRIMARY : Ui.MUTED, false);
        sr.addView(stv, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 8, 0, 0, 0));
        c3.addView(sr, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 10, 0, 0));
        if (!gwAuto.isEmpty()) c3.addView(Ui.tv(this, gwAuto, 11, Ui.ON, false), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
        if (gwScan.active) {
            ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            pb.setMax(100);
            pb.setProgress(gwScan.pct);
            pb.setProgressTintList(android.content.res.ColorStateList.valueOf(Ui.PRIMARY));
            c3.addView(pb, lpM(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 6), 0, 0, 6, 0, 0));
        }
        if (!gwScan.found.isEmpty()) {
            Set<String> added = new HashSet<>();
            for (Gw g : gws) added.add(g.ip);
            for (final GwFound f : gwScan.found) {
                LinearLayout r = hbox();
                String desc = f.ip + (f.k == 3 ? " · UDP 广播" + (f.cid.isEmpty() ? "" : " · " + f.cid.substring(0, Math.min(8, f.cid.length())))
                        : (f.k == 2 ? " · 网页设备(可能 P9S)" : " · 3030 网关"));
                r.addView(Ui.tv(this, desc, 12, Ui.TEXT, false), lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                if (added.contains(f.ip)) {
                    r.addView(Ui.tv(this, "✓ 已添加", 12, Ui.ON, false));
                } else {
                    TextView ab = btnSoft("＋ 添加");
                    ab.setOnClickListener(v -> gwAct("add", f.ip, null, "已添加网关，正在连接"));
                    r.addView(ab);
                }
                c3.addView(r, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 6, 0, 0));
            }
        }
        addCard(settingsContent, c3);

        // ---------- 4. WiFi / 巴法云 ----------
        LinearLayout c4 = card();
        c4.addView(sectTitle("WiFi / 巴法云"));
        c4.addView(hintTv("修改后设备自动重启并按新配置连接；若新 WiFi 连不上，会自动开配网热点 ThinkHome-Setup（192.168.4.1），不会变砖。"), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
        c4.addView(Ui.tv(this, "WiFi 名称（2.4GHz）", 11, Ui.SUB, false), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));
        etSsid = et("WiFi 名称", draftSsid != null ? draftSsid : fwSsid, InputType.TYPE_CLASS_TEXT);
        c4.addView(etSsid, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
        c4.addView(Ui.tv(this, "WiFi 密码（留空表示不改）", 11, Ui.SUB, false), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));
        etPass = et("不修改请留空", draftPass == null ? "" : draftPass, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        c4.addView(etPass, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
        c4.addView(Ui.tv(this, "巴法云用户私钥 UID", 11, Ui.SUB, false), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));
        etUid = et("巴法云 UID", draftUid != null ? draftUid : cfgUid, InputType.TYPE_CLASS_TEXT);
        c4.addView(etUid, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
        LinearLayout wr = hbox();
        TextView saveCfg = btnPrimary("保存并重启");
        saveCfg.setOnClickListener(v -> {
            final String ssid = etSsid.getText().toString().trim();
            final String pass = etPass.getText().toString();
            final String uid = etUid.getText().toString().trim();
            if (ssid.isEmpty()) { toast("请填写 WiFi 名称"); return; }
            new AlertDialog.Builder(this).setTitle("保存配置并重启")
                    .setMessage("WiFi：" + ssid + (pass.isEmpty() ? "（密码不改）" : "") + "\n保存后网桥将重启并按新配置连接，约 20 秒。")
                    .setPositiveButton("保存并重启", (dlg, w) -> netExec.execute(() -> {
                        final Api.Resp r = api.config(ssid, pass, uid);
                        runOnUiThread(() -> toast(r.ok ? "已保存，网桥正在重启…" : "保存失败：" + (r.err == null ? "未知错误" : r.err)));
                    }))
                    .setNegativeButton("取消", null).show();
        });
        wr.addView(saveCfg, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 0, 0, 4, 0));
        TextView wifiBtn = btnSoft(wifiScanning ? "扫描中…" : "扫描附近 WiFi");
        wifiBtn.setOnClickListener(v -> startWifiScan());
        wr.addView(wifiBtn, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 4, 0, 0, 0));
        c4.addView(wr, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 10, 0, 0));
        if (!wifiMsg.isEmpty()) c4.addView(Ui.tv(this, wifiMsg, 11, Ui.MUTED, false), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 6, 0, 0));
        for (final String net : wifiNets) {
            int bar = net.lastIndexOf('|');
            String ss = bar > 0 ? net.substring(0, bar) : net;
            String rs = bar > 0 ? net.substring(bar + 1) : "";
            LinearLayout r = hbox();
            r.addView(Ui.tv(this, ss + (rs.isEmpty() ? "" : "  (" + rs + "dBm)"), 13, Ui.TEXT, false), lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView use = btnSoft("填入");
            use.setOnClickListener(v -> {
                if (etSsid != null) etSsid.setText(ss);
                draftSsid = ss;
                toast("已填入 WiFi 名称：" + ss);
            });
            r.addView(use);
            c4.addView(r, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 5, 0, 0));
        }
        addCard(settingsContent, c4);

        // ---------- 5. 配网热点 ----------
        LinearLayout c5 = card();
        c5.addView(sectTitle("配网热点"));
        c5.addView(hintTv("换 WiFi 或现场初始化时可主动开启热点：手机连上 ThinkHome-Setup 后打开 http://192.168.4.1 配置。"), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
        LinearLayout apr = hbox();
        TextView apOnB = btnSoft("开启配网热点");
        apOnB.setOnClickListener(v -> doApMode(""));
        apr.addView(apOnB, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 0, 0, 4, 0));
        TextView apOffB = btnLine("关闭热点");
        apOffB.setOnClickListener(v -> doApMode("off"));
        apr.addView(apOffB, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 4, 0, 0, 0));
        c5.addView(apr, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 10, 0, 0));
        c5.addView(Ui.tv(this, apOn == 1 ? "当前：配网热点已开启（ThinkHome-Setup / 192.168.4.1）" : "当前：配网热点未开启", 11, apOn == 1 ? Ui.ON : Ui.MUTED, false),
                lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 6, 0, 0));
        addCard(settingsContent, c5);

        // ---------- 6. 固件升级 OTA ----------
        LinearLayout c6 = card();
        c6.addView(sectTitle("固件升级 OTA"));
        c6.addView(hintTv("不用插 USB：上传编译好的 .bin 固件，或填写局域网 / 外网的 HTTP 下载地址。固件写入备用分区，完成后自动重启，约 20 秒后恢复。"), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
        c6.addView(Ui.tv(this, "当前固件 " + (fwVer.isEmpty() ? "—" : fwVer) + (ota.busy ? " · 升级中 " + ota.pct + "%" : ""), 12, Ui.SUB, false),
                lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));
        if (ota.busy) {
            ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            pb.setMax(100);
            pb.setProgress(ota.pct);
            pb.setProgressTintList(android.content.res.ColorStateList.valueOf(Ui.PRIMARY));
            c6.addView(pb, lpM(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 6), 0, 0, 6, 0, 0));
        }
        if (!ota.msg.isEmpty()) c6.addView(Ui.tv(this, ota.msg, 11, ota.err == 1 ? Ui.DANGER : Ui.SUB, false),
                lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 6, 0, 0));
        TextView pick = btnPrimary("选择 .bin 固件并升级");
        pick.setOnClickListener(v -> pickOtaFile());
        c6.addView(pick, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 10, 0, 0));
        LinearLayout ourl = hbox();
        etOtaUrl = et("固件下载地址，如 http://192.168.x.x/fw.bin", draftOtaUrl == null ? "" : draftOtaUrl, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        ourl.addView(etOtaUrl, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 0, 0, 6, 0));
        TextView byUrl = btnSoft("从 URL 升级");
        byUrl.setOnClickListener(v -> {
            final String u = etOtaUrl == null ? "" : etOtaUrl.getText().toString().trim();
            if (u.isEmpty()) { toast("请填写固件 http(s) 下载地址"); return; }
            new AlertDialog.Builder(this).setTitle("从 URL 升级固件")
                    .setMessage("确认从以下地址下载并升级？升级期间请勿断电。\n" + u)
                    .setPositiveButton("确认升级", (dlg, w) -> {
                        draftOtaUrl = u;
                        doOtaJob("已开始下载固件", () -> api.otaUrl(u));
                    }).setNegativeButton("取消", null).show();
        });
        ourl.addView(byUrl, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0));
        c6.addView(ourl, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));
        LinearLayout omr = hbox();
        TextView reboot = btnLine("重启 ESP32");
        reboot.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle("重启 ESP32").setMessage("重启网桥？约 20 秒后恢复。")
                .setPositiveButton("重启", (dlg, w) -> doOtaJob("正在重启…", () -> api.reboot())).setNegativeButton("取消", null).show());
        omr.addView(reboot, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 0, 0, 4, 0));
        TextView meterB = btnLine("立即查询 P9 用电量");
        meterB.setOnClickListener(v -> doOtaJob("已发起查询", () -> api.meter()));
        omr.addView(meterB, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 4, 0, 0, 0));
        c6.addView(omr, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 10, 0, 0));
        addCard(settingsContent, c6);

        // ---------- 7. 设备管理 ----------
        LinearLayout c7 = card();
        c7.addView(sectTitle("设备管理"));
        LinearLayout hideRow = hbox();
        hideRow.addView(Ui.tv(this, "隐藏离线设备（所属网关离线）", 13, Ui.TEXT, false), lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch sw = new Switch(this);
        sw.setChecked(hideOff);
        sw.setOnCheckedChangeListener((btn, checked) -> {
            hideOff = checked;
            sp.edit().putBoolean(KEY_HIDE, hideOff).apply();
            roomsSig = null;
            if (curTab == TAB_ROOMS) rebuildRoomsPage();
            homeSig = null;
            rebuildHome();
        });
        hideRow.addView(sw);
        c7.addView(hideRow, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 10, 0, 0));
        LinearLayout mer = hbox();
        TextView clr = btnLine("电表全部清零");
        clr.setOnClickListener(v -> confirmEnergy("clearall"));
        mer.addView(clr, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 0, 0, 4, 0));
        TextView rst = btnLine("恢复原始累计");
        rst.setOnClickListener(v -> confirmEnergy("restoreall"));
        mer.addView(rst, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 4, 0, 0, 0));
        c7.addView(mer, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));
        c7.addView(Ui.tv(this, "已删除的离线设备（" + devign.size() + "）", 12, Ui.SUB, false), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 12, 0, 0));
        if (devign.isEmpty()) {
            c7.addView(Ui.tv(this, "暂无。离线设备可在设备卡片「⋯ → 删除离线设备」里删除。", 11, Ui.MUTED, false), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
        } else {
            for (int i = 0; i < devign.size(); i++) {
                final Ign ig = devign.get(i);
                final LinearLayout r = hbox();
                String label = (ig.n != null && !ig.n.isEmpty() ? ig.n : "未命名") + "  ·  " + ig.t;
                r.addView(Ui.tv(this, label, 12, Ui.TEXT, false), lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                TextView b = btnSoft("恢复");
                b.setOnClickListener(v -> {
                    r.setVisibility(View.GONE);
                    netExec.execute(() -> {
                        final Api.Resp rr = api.devRestore(ig.i);
                        runOnUiThread(() -> {
                            if (rr.ok) {
                                toast(rr.j != null ? rr.j.optString("msg", "已恢复") : "已恢复");
                                refreshAfter(250, 1200);
                            } else {
                                r.setVisibility(View.VISIBLE);
                                toast("恢复失败：" + (rr.err == null ? "未知错误" : rr.err));
                            }
                        });
                    });
                });
                r.addView(b);
                c7.addView(r, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 6, 0, 0));
            }
        }
        addCard(settingsContent, c7);

        // ---------- 8. 总线模块 / 开关绑定 / 网页 ----------
        LinearLayout c8 = card();
        c8.addView(sectTitle("更多功能"));
        LinearLayout mrow = hbox();
        TextView bus = btnSoft("总线模块（" + termCount + "）");
        bus.setOnClickListener(v -> openSub(1));
        mrow.addView(bus, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 0, 0, 4, 0));
        TextView bnd = btnSoft("开关绑定（" + binds.size() + "）");
        bnd.setOnClickListener(v -> openSub(2));
        mrow.addView(bnd, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 4, 0, 0, 0));
        c8.addView(mrow, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 10, 0, 0));
        TextView openWeb = btnLine("在浏览器打开完整网页（OTA / 配网 / 网关管理）");
        openWeb.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(api.base() + "/")));
            } catch (Exception e) {
                toast("无法打开浏览器");
            }
        });
        c8.addView(openWeb, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));
        addCard(settingsContent, c8);

        TextView foot = hintTv("状态每 2 秒自动刷新；单设备改名 / 移房间 / 删离线设备在设备卡片「⋯」或首页长按里操作。");
        settingsContent.addView(foot);

        settingsSig = settingsSig();
    }

    private void saveBaseFromField() {
        String raw = etBase == null ? "" : etBase.getText().toString().trim();
        if (raw.isEmpty()) { toast("请输入网桥地址"); return; }
        if (!raw.startsWith("http://") && !raw.startsWith("https://")) raw = "http://" + raw;
        if (raw.indexOf("://") + 3 >= raw.length() || raw.endsWith("://")) { toast("地址格式不正确"); return; }
        draftBase = raw;
        switchBase(raw);
    }

    private void switchBase(String nb) {
        nb = Api.normalize(nb);
        draftBase = nb;
        if (etBase != null) etBase.setText(nb);
        sp.edit().putString(KEY_BASE, nb).apply();
        if (nb.equals(api.base())) {
            scheduleState(0);
            toast("正在重新连接…");
            return;
        }
        api.setBase(nb);
        baseGen++;
        devs.clear();
        gws.clear();
        rooms.clear();
        scenes.clear();
        devign.clear();
        gwign.clear();
        terms.clear();
        ignoredTerms.clear();
        binds.clear();
        gwScan = new GwScan();
        lrn = new LrnInfo();
        scn = new ScnInfo();
        scnSeqSeen = -1;
        cmdSeq.clear();
        cards.clear();
        detailCard = null;
        content.removeAllViews();
        chipsSig = roomsSig = bannerSig = homeSig = scenesSig = settingsSig = subSig = null;
        homeGroup = HGROUP_TYPE;
        homeCat = CAT_ALL;
        homeFam = -1;
        roomsSel = null;
        roomShown = null;
        usage.clear();
        usageVer++;
        saveUsage();
        cmdStamp++;
        tried = false;
        online = false;
        fwVer = fwIp = fwSsid = cfgUid = gwIp = "";
        cmdq = 0;
        gwOn = 0;
        gwAll = 0;
        mqttOn = 0;
        apOn = 0;
        uptime = 0;
        termCount = 0;
        nvsU = nvsT = 0;
        lanFound.clear();
        lanMsg = "";
        wifiNets.clear();
        wifiMsg = "";
        updateHeaderAndBanner();
        if (curTab == TAB_HOME) { homeSig = null; rebuildHome(); }
        else if (curTab == TAB_ROOMS) { roomsSig = null; rebuildRoomsPage(); }
        else if (curTab == TAB_SCENES) { scenesSig = null; rebuildScenesPage(); }
        else { rebuildSettings(); }
        scheduleState(0);
        toast("已切换到 " + nb);
    }

    private void startLanScan() {
        saveDrafts();
        clearFocusNow();
        lanFound.clear();
        lanMsg = "正在扫描当前网段（约 5~10 秒）…";
        lanScanning = true;
        lanCancel[0] = true;   // 先取消可能还在跑的上一次
        final boolean[] cancel = {false};
        lanCancel[0] = false;
        if (curTab == TAB_SETTINGS) rebuildSettings();
        new Thread(() -> LanScan.scan(new LanScan.Cb() {
            @Override public void onFound(final String url, int done, int total) {
                runOnUiThread(() -> {
                    lanFound.add(url);
                    lanMsg = "发现网桥：" + url;
                    if (curTab == TAB_SETTINGS && !settingsEditing()) rebuildSettings();
                });
            }
            @Override public void onDone(final List<String> found) {
                runOnUiThread(() -> {
                    lanScanning = false;
                    lanMsg = found.isEmpty() ? "未找到智家网桥：请确认手机与 ESP32 在同一个 WiFi" : "扫描完成：发现 " + found.size() + " 台，点「使用」填入";
                    if (curTab == TAB_SETTINGS && !settingsEditing()) rebuildSettings();
                });
            }
        }, cancel)).start();
    }

    private void startWifiScan() {
        saveDrafts();
        clearFocusNow();
        wifiScanning = true;
        wifiNets.clear();
        wifiMsg = "正在扫描附近 WiFi…";
        if (curTab == TAB_SETTINGS) rebuildSettings();
        netExec.execute(() -> {
            final Api.Resp r = api.wifiScan();
            runOnUiThread(() -> {
                wifiScanning = false;
                if (r.ok && r.j != null) {
                    wifiNets.clear();
                    JSONArray a = r.j.optJSONArray("nets");
                    if (a != null) for (int i = 0; i < a.length(); i++) {
                        JSONObject o = a.optJSONObject(i);
                        if (o == null) continue;
                        wifiNets.add(o.optString("s", "") + "|" + o.optInt("r", 0));
                    }
                    wifiMsg = wifiNets.isEmpty() ? "未扫描到网络" : "发现 " + wifiNets.size() + " 个网络，点「填入」选用";
                } else {
                    wifiMsg = "扫描失败：" + (r.err == null ? "未知错误" : r.err);
                }
                if (curTab == TAB_SETTINGS && !settingsEditing()) rebuildSettings();
            });
        });
    }

    private void gwAct(String mode, String ip, String name, String okText) {
        clearFocusNow();
        netExec.execute(() -> {
            final Api.Resp r = api.gateway(mode, ip, name);
            runOnUiThread(() -> {
                if (r.ok) {
                    String m = r.j != null ? r.j.optString("msg", okText) : okText;
                    toast(!m.isEmpty() ? m : okText);
                    refreshAfter(200, 1200);
                    if (curTab == TAB_SETTINGS) { settingsSig = null; rebuildSettingsIfNeeded(); }
                } else {
                    toast("失败：" + (r.err == null ? "未知错误" : r.err));
                }
            });
        });
    }

    private void gwRename(String ip, String cur) {
        showInput("网关改名", "网关「" + ip + "」的名称（留空恢复默认）", cur, true, v -> {
            draftGwIp = "";
            gwAct("name", ip, v, "已保存");
        });
    }

    private void confirmGwDel(final String ip) {
        new AlertDialog.Builder(this).setTitle("移除网关")
                .setMessage("移除网关 " + ip + "？\n该网关下的设备通道会一并移除；移除后不会被自动扫描加回（可随时手动添加或点「恢复自动发现」）。")
                .setPositiveButton("移除", (dlg, w) -> {
                    gwAct("del", ip, null, "已移除");
                    if (curTab == TAB_SETTINGS) h.postDelayed(() -> { settingsSig = null; rebuildSettingsIfNeeded(); }, 500);
                })
                .setNegativeButton("取消", null).show();
    }

    private void gwAllow(String ip) { gwAct("allow", ip, null, "已恢复自动发现"); }

    private void startGwScan() {
        clearFocusNow();
        netExec.execute(() -> {
            final Api.Resp r = api.gwScan(true);
            runOnUiThread(() -> {
                if (r.ok) {
                    toast("已开始扫描网关…");
                    scheduleState(0);
                } else {
                    toast("扫描失败：" + (r.err == null ? "未知错误" : r.err));
                }
            });
        });
    }

    private void doApMode(String mode) {
        clearFocusNow();
        netExec.execute(() -> {
            final Api.Resp r = api.apMode(mode);
            runOnUiThread(() -> {
                if (r.ok) {
                    String m = r.j != null ? r.j.optString("msg", "") : "";
                    if ("off".equals(mode)) toast(!m.isEmpty() ? m : "已关闭热点");
                    else {
                        String ap = r.j != null ? r.j.optString("ap", "192.168.4.1") : "192.168.4.1";
                        toast("已开启热点 ThinkHome-Setup，手机连上后打开 http://" + ap + "/");
                    }
                    refreshAfter(400, 1200);
                } else {
                    toast("失败：" + (r.err == null ? "未知错误" : r.err));
                }
            });
        });
    }

    private void doOtaJob(String okText, final Job job) {
        clearFocusNow();
        otaLog.add(okText);
        netExec.execute(() -> {
            final Api.Resp r = job.run();
            runOnUiThread(() -> {
                if (r.ok) {
                    String m = r.j != null ? r.j.optString("msg", okText) : okText;
                    toast(!m.isEmpty() ? m : okText);
                    refreshAfter(400, 1200);
                } else {
                    toast("失败：" + (r.err == null ? "未知错误" : r.err));
                }
            });
        });
    }

    private void pickOtaFile() {
        try {
            Intent it = new Intent(Intent.ACTION_GET_CONTENT);
            it.setType("*/*");
            it.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(Intent.createChooser(it, "选择固件 .bin 文件"), REQ_OTA);
        } catch (Exception e) {
            toast("无法打开文件选择器");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_OTA || res != RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        String name = uri.getLastPathSegment();
        if (name == null) name = "firmware.bin";
        final String fname = name;
        final byte[] buf;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) { toast("无法读取文件"); return; }
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] tmp = new byte[8192];
            int n;
            while ((n = in.read(tmp)) > 0) {
                bo.write(tmp, 0, n);
                if (bo.size() > 4 * 1024 * 1024) { toast("文件过大（超过 4MB），不像是固件"); return; }
            }
            buf = bo.toByteArray();
        } catch (Exception e) {
            toast("读取文件失败：" + e.getClass().getSimpleName());
            return;
        }
        if (buf.length < 1024) { toast("文件太小，可能不是 .bin 固件"); return; }
        new AlertDialog.Builder(this).setTitle("上传固件并升级")
                .setMessage("文件：" + fname + "\n大小：" + (buf.length / 1024) + " KB\n确认升级？升级期间请勿断电，完成后设备自动重启（约 20 秒）。")
                .setPositiveButton("确认升级", (dlg, w) -> {
                    otaLog.add("upload");
                    toast("正在上传固件 " + (buf.length / 1024) + " KB…");
                    netExec.execute(() -> {
                        final Api.Resp r = api.otaUpload(buf, fname);
                        runOnUiThread(() -> {
                            if (r.ok) {
                                String m = r.j != null ? r.j.optString("msg", "升级完成，设备正在重启") : "升级完成，设备正在重启";
                                toast(m);
                                refreshAfter(1500, 5000, 10000, 20000);
                            } else {
                                toast("升级失败：" + (r.err == null ? "未知错误" : r.err));
                            }
                        });
                    });
                })
                .setNegativeButton("取消", null).show();
    }

    // ==================== 二级页：总线模块 / 开关绑定 ====================

    private static String hwName(int hw) {
        switch (hw) {
            case 5: return "P8C 8路灯控";
            case 8: return "8路灯控模块";
            case 10: return "P9C 断路器";
            case 11: return "P8C 8路灯控";
            case 13: return "K8pro 八键面板";
            case 16: return "K8pro 八键面板";
            case 19: return "RGBW 灯带";
            case 22: return "16键总线面板";
            case 24: return "P4DC 四路调光";
            case 32: return "0x0020 模块";
            case 56: return "P9S 主机";
            case 59: return "0x003B 模块";
            case 87: return "触摸面板";
            case 128: return "P9X-KT 空调";
            case 129: return "P9X-DN 地暖";
            case 130: return "P9X-XF 新风";
            case 131: return "P9X-YY 影音";
            case 132: return "P9X-CL 窗帘";
            default: return "hw 0x" + Integer.toHexString(hw).toUpperCase(Locale.US);
        }
    }

    private static String ageTxt(long s) {
        if (s < 60) return s + " 秒前";
        if (s < 3600) return (s / 60) + " 分前";
        return (s / 3600) + " 小时前";
    }

    private static String gestName(int g) {
        switch (g) {
            case 1: return "单击";
            case 2: return "双击";
            case 3: return "三击";
            case 4: return "四击";
            case 240: return "长按";
            default: return "0x" + Integer.toHexString(g).toUpperCase(Locale.US);
        }
    }

    private void rebuildSubIfNeeded() {
        if (subPage == 0) return;
        if (subPage == 1) {
            String sig = subSig1();
            if (sig.equals(subSig)) return;
            buildSub();
        } else {
            if (subEditing() && !lrn.a) return;
            String sig = subSig2();
            if (sig.equals(subSig)) return;
            buildSub();
        }
    }

    private String subSig1() {
        StringBuilder b = new StringBuilder("1|");
        for (Term t : terms) b.append(t.t).append(':').append(t.n).append(':').append(t.on).append(':').append(t.age).append(',');
        b.append('|').append(ignoredTerms);
        return b.toString();
    }

    private String subSig2() {
        StringBuilder b = new StringBuilder("2|");
        b.append(lrn.a ? 1 : 0).append(':').append(lrn.left).append(':').append(lrn.m).append(':').append(lrn.res).append('|').append(bindMsg).append('|').append(bindDev).append('|');
        for (Bind x : binds) b.append(x.t).append(':').append(x.k).append(':').append(x.g).append(':').append(x.ty).append(':').append(x.a1).append(',');
        b.append('|');
        for (Dev d : devs.values()) if (isCtrl(d)) b.append(d.t).append(':').append(d.label()).append(',');
        return b.toString();
    }

    private void buildSub() {
        if (subPage == 1) {
            subSig = subSig1();
            buildBusPage();
        } else {
            subSig = subSig2();
            buildBindPage();
        }
    }

    private void buildBusPage() {
        subContent.removeAllViews();
        LinearLayout c = card();
        c.addView(sectTitle("总线终端（自动发现）"));
        c.addView(hintTv("新模块挂到 RS-485 总线后会自动扫线、激活并分配主题上线；挂上后等约 3 分钟，或点「立即扫描」。超过 4 分钟无任何上报的终端会标为离线。"), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
        TextView scanB = btnPrimary("立即扫描总线");
        scanB.setOnClickListener(v -> doOtaJob("已发起总线扫描", () -> api.scan()));
        c.addView(scanB, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 10, 0, 0));
        c.addView(Ui.tv(this, "共 " + terms.size() + " 个终端", 11, Ui.MUTED, false), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));
        addCard(subContent, c);

        if (terms.isEmpty()) {
            LinearLayout ec = card();
            ec.addView(Ui.tv(this, "还没有发现任何总线终端", 14, Ui.TEXT, true));
            ec.addView(hintTv("确认网关在线且 RS-485 接线正常，稍后会自动出现。"), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
            addCard(subContent, ec);
        }
        for (final Term t : terms) {
            LinearLayout c2 = card();
            c2.setPadding(Ui.dp(this, 12), Ui.dp(this, 11), Ui.dp(this, 12), Ui.dp(this, 11));
            LinearLayout r1 = hbox();
            String nm = t.n == null || t.n.isEmpty() ? t.t : t.n;
            r1.addView(Ui.tv(this, nm, 14, Ui.TEXT, true), lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView st = Ui.tv(this, t.on == 1 ? "在线" : "离线", 11, t.on == 1 ? Ui.ON : Ui.DANGER, false);
            st.setPadding(Ui.dp(this, 7), Ui.dp(this, 2), Ui.dp(this, 7), Ui.dp(this, 2));
            st.setBackground(Ui.gd(this, t.on == 1 ? Ui.ONBG : Ui.DANGERBG, 8, 0, 0));
            r1.addView(st);
            c2.addView(r1);
            String meta = t.t + "\n" + hwName(t.hw) + " · v" + t.v + " · fam 0x" + Integer.toHexString(t.f).toUpperCase(Locale.US)
                    + " · " + (t.on == 1 ? "在线" : ageTxt(t.age));
            TextView mt = Ui.tv(this, meta, 11, Ui.MUTED, false);
            mt.setLineSpacing(Ui.dp(this, 2), 1f);
            c2.addView(mt, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
            LinearLayout r2 = hbox();
            TextView rn = btnSoft("改名");
            rn.setOnClickListener(v -> showInput("终端改名", "终端 " + t.t + " 的名称（留空恢复默认）", t.n == null ? "" : t.n, true, v2 -> {
                doOtaJob("已保存", () -> api.term("name", t.t, v2));
            }));
            r2.addView(rn, lpM(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 6, 0, 0));
            TextView dl = btnDanger("删除");
            dl.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle("删除终端")
                    .setMessage("删除终端 " + nm + "（" + t.t + "）？\n删除后不会被自动扫线加回，可在下方「已删除的终端」恢复。")
                    .setPositiveButton("删除", (dlg, w) -> doOtaJob("已删除", () -> api.term("del", t.t, null)))
                    .setNegativeButton("取消", null).show());
            r2.addView(dl, lpM(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 6, 0, 0, 0));
            c2.addView(r2, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 6, 0, 0));
            addCard(subContent, c2);
        }

        LinearLayout c3 = card();
        c3.addView(sectTitle("已删除的终端（忽略列表）"));
        c3.addView(hintTv("删除后不会再被自动扫线加回来；点「恢复」可重新纳入发现。"), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
        if (ignoredTerms.isEmpty()) {
            c3.addView(Ui.tv(this, "暂无", 12, Ui.MUTED, false), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 6, 0, 0));
        } else {
            for (final String tid : ignoredTerms) {
                LinearLayout r = hbox();
                r.addView(Ui.tv(this, tid, 12, Ui.TEXT, false), lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                TextView b = btnSoft("恢复");
                b.setOnClickListener(v -> doOtaJob("已恢复", () -> api.term("restore", tid, null)));
                r.addView(b);
                c3.addView(r, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 6, 0, 0));
            }
        }
        addCard(subContent, c3);
    }

    private void pickDefaultBindDev() {
        for (Dev d : devs.values()) {
            if (isCtrl(d) && !isOffline(d)) { bindDev = d.t; return; }
        }
        for (Dev d : devs.values()) {
            if (isCtrl(d)) { bindDev = d.t; return; }
        }
        bindDev = "";
    }

    private void buildBindPage() {
        saveBindDrafts();
        subContent.removeAllViews();
        if (bindDev.isEmpty() || !devs.containsKey(bindDev)) pickDefaultBindDev();

        // 简易绑定
        LinearLayout c1 = card();
        c1.addView(sectTitle("简易绑定：选灯 → 按键 → 完成"));
        c1.addView(hintTv("① 选一盏要控制的设备  ② 点「开始学习绑定」  ③ 30 秒内到现场按一下要用的墙开 / 面板按键，网关会自动写绑定表。不用填 TID、通道、手势。"), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
        String targetLabel;
        if (bindDev.isEmpty()) targetLabel = "目标设备：未选择 ▾";
        else {
            Dev bd = devs.get(bindDev);
            targetLabel = "目标设备：" + bd.label() + " · " + DeviceCard.famName(bd.f) + " ▾";
        }
        TextView pick = btnLine(targetLabel);
        pick.setSingleLine(true);
        pick.setEllipsize(TextUtils.TruncateAt.END);
        pick.setOnClickListener(v -> pickBindDev());
        c1.addView(pick, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 10, 0, 0));
        if (lrn.a) {
            LinearLayout lb = vbox();
            lb.setBackground(Ui.gd(this, Ui.WARNBG, 9, 0, 0));
            int p = Ui.dp(this, 10);
            lb.setPadding(p, p, p, p);
            lb.addView(Ui.tv(this, "学习绑定中… 还剩 " + Math.max(0, lrn.left) + " 秒，请到现场按一下墙开 / 面板按键", 12, Ui.WARN, true));
            if (!lrn.m.isEmpty()) lb.addView(Ui.tv(this, lrn.m, 11, Ui.SUB, false), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 3, 0, 0));
            c1.addView(lb, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));
        }
        if (!bindMsg.isEmpty()) {
            c1.addView(Ui.tv(this, "最近结果：" + bindMsg, 11, Ui.SUB, false), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));
        }
        TextView easy = btnPrimary("开始学习绑定（30 秒）");
        easy.setOnClickListener(v -> {
            if (bindDev.isEmpty()) { toast("请先选择一盏设备"); return; }
            saveBindDrafts();
            clearFocusNow();
            doOtaJob("学习绑定已开始，请在 30 秒内按墙开 / 面板按键", () -> api.bindEasy(bindDev));
            refreshAfter(600, 1500);
        });
        c1.addView(easy, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 10, 0, 0));
        addCard(subContent, c1);

        // 高级绑定
        LinearLayout c2 = card();
        c2.addView(sectTitle("高级绑定"));
        c2.addView(hintTv("手填面板 TID / 键号 / 手势 / 全局通道；目标设备与通道沿用上方所选设备（通道一般为 1~8）。"), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
        c2.addView(Ui.tv(this, "面板 / 墙开 TID（16 位十六进制）", 11, Ui.SUB, false), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));
        etBindPanel = et("如 081BE101181111A1", draftBindPanel == null ? "" : draftBindPanel, InputType.TYPE_CLASS_TEXT);
        c2.addView(etBindPanel, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
        LinearLayout rowCh = hbox();
        LinearLayout colCh = vbox();
        colCh.addView(Ui.tv(this, "目标通道 CH（1~8）", 11, Ui.SUB, false));
        etBindCh = et("1", draftBindCh != null ? draftBindCh : "1", InputType.TYPE_CLASS_NUMBER);
        colCh.addView(etBindCh, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
        rowCh.addView(colCh, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 0, 8, 5, 0));
        LinearLayout colKey = vbox();
        colKey.addView(Ui.tv(this, "面板键号 1~10", 11, Ui.SUB, false));
        etBindKey = et("1", draftBindKey != null ? draftBindKey : "1", InputType.TYPE_CLASS_NUMBER);
        colKey.addView(etBindKey, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
        rowCh.addView(colKey, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 5, 8, 0, 0));
        c2.addView(rowCh);
        LinearLayout rowG = hbox();
        LinearLayout colG = vbox();
        colG.addView(Ui.tv(this, "手势", 11, Ui.SUB, false));
        final TextView tvGest = btnLine("手势：" + gestName(Integer.parseInt(bindGesture)) + " ▾");
        tvGest.setOnClickListener(v -> {
            final int[] vals = {1, 2, 3, 4, 240};
            final String[] names = {"单击", "双击", "三击", "四击", "长按(0xF0)"};
            int cur = 0;
            for (int i = 0; i < vals.length; i++) if (String.valueOf(vals[i]).equals(bindGesture)) cur = i;
            new AlertDialog.Builder(this).setTitle("选择手势").setSingleChoiceItems(names, cur, (dlg, which) -> {
                dlg.dismiss();
                bindGesture = String.valueOf(vals[which]);
                rebuildBindNow();
            }).setNegativeButton("取消", null).show();
        });
        colG.addView(tvGest, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
        rowG.addView(colG, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 0, 8, 0, 0));
        LinearLayout colG2 = vbox();
        colG2.addView(Ui.tv(this, "全局通道（留空自动换算）", 11, Ui.SUB, false));
        etBindGch = et("自动", draftBindGch == null ? "" : draftBindGch, InputType.TYPE_CLASS_NUMBER);
        colG2.addView(etBindGch, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 4, 0, 0));
        rowG.addView(colG2, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 8, 8, 0, 0));
        c2.addView(rowG);
        LinearLayout bRow = hbox();
        TextView bl = btnSoft("学习绑定");
        bl.setOnClickListener(v -> doBindOp("learn"));
        bRow.addView(bl, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 0, 0, 3, 0));
        TextView bd = btnPrimary("直接绑定");
        bd.setOnClickListener(v -> doBindOp("bind"));
        bRow.addView(bd, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 3, 0, 3, 0));
        TextView bu = btnDanger("解绑该键");
        bu.setOnClickListener(v -> doBindOp("unbind"));
        bRow.addView(bu, lpM(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 3, 0, 0, 0));
        c2.addView(bRow, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 12, 0, 0));
        addCard(subContent, c2);

        // 绑定表
        LinearLayout c3 = card();
        c3.addView(sectTitle("网关当前绑定表（" + binds.size() + "）"));
        if (binds.isEmpty()) {
            c3.addView(hintTv("暂无绑定表回执；完成一次绑定或读取后会出现。"), lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 6, 0, 0));
        } else {
            for (Bind b : binds) {
                TextView row = Ui.tv(this, "面板 " + b.t + "\n键 " + b.k + " · " + gestName(b.g) + " → 类型 " + b.ty + " · 通道/参数 " + b.a1, 12, Ui.TEXT, false);
                row.setLineSpacing(Ui.dp(this, 2), 1f);
                c3.addView(row, lpM(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 8, 0, 0));
            }
        }
        addCard(subContent, c3);
    }

    private void saveBindDrafts() {
        if (etBindPanel != null) draftBindPanel = etBindPanel.getText().toString();
        if (etBindCh != null) draftBindCh = etBindCh.getText().toString();
        if (etBindKey != null) draftBindKey = etBindKey.getText().toString();
        if (etBindGch != null) draftBindGch = etBindGch.getText().toString();
    }

    private void rebuildBindNow() {
        saveBindDrafts();
        subSig = null;
        buildSub();
    }

    private void pickBindDev() {
        final List<Dev> list = new ArrayList<>();
        for (Dev d : devs.values()) if (isCtrl(d)) list.add(d);
        if (list.isEmpty()) { toast("没有可绑定的设备"); return; }
        String[] names = new String[list.size()];
        int checked = 0;
        for (int i = 0; i < list.size(); i++) {
            Dev d = list.get(i);
            names[i] = d.label() + "  ·  " + (d.rm == null || d.rm.isEmpty() ? "未分组" : d.rm) + "  ·  " + DeviceCard.famName(d.f);
            if (d.t.equals(bindDev)) checked = i;
        }
        new AlertDialog.Builder(this).setTitle("选择要控制的设备").setSingleChoiceItems(names, checked, (dlg, which) -> {
            dlg.dismiss();
            bindDev = list.get(which).t;
            rebuildBindNow();
        }).setNegativeButton("取消", null).show();
    }

    private void doBindOp(final String mode) {
        if (bindDev.isEmpty()) { toast("请先在上方选择目标设备"); return; }
        final String ch = etBindCh == null ? "1" : etBindCh.getText().toString().trim();
        final String panel = etBindPanel == null ? "" : etBindPanel.getText().toString().trim();
        final String key = etBindKey == null ? "1" : etBindKey.getText().toString().trim();
        final String gch = etBindGch == null ? "" : etBindGch.getText().toString().trim();
        if (!"unbind".equals(mode) && panel.isEmpty()) { toast("请填写面板 TID，或使用上方简易绑定"); return; }
        saveBindDrafts();
        clearFocusNow();
        final String g = bindGesture;
        netExec.execute(() -> {
            final Api.Resp r = api.bindOp(mode, bindDev, ch, panel, key, g, gch);
            runOnUiThread(() -> {
                if (r.ok) {
                    String m = r.j != null ? r.j.optString("msg", "成功") : "成功";
                    String gchOut = r.j != null ? r.j.optString("gch", "") : "";
                    toast("成功：" + m + (gchOut.isEmpty() ? "" : "（全局通道 " + gchOut + "）"));
                } else {
                    toast("失败：" + (r.err == null ? "未知错误" : r.err));
                }
                refreshAfter(600, 1500);
            });
        });
    }

    // ==================== 指令下发 + 单设备轮询 ====================

    private long nextSeq(String t) {
        long v = cmdSeq.containsKey(t) ? cmdSeq.get(t) : 0;
        v++;
        cmdSeq.put(t, v);
        return v;
    }

    private long seqOf(String t) {
        return cmdSeq.containsKey(t) ? cmdSeq.get(t) : 0;
    }

    void sendCmd(final String topic, final String msg, final long holdMs) {
        final Dev before = devs.get(topic);
        if (before == null) return;
        final String prev = before.s == null ? "" : before.s;
        final String tgt = DeviceCard.targetOf(msg);
        bumpUsage(topic);
        cmdStamp++;
        skipFullUntil = Math.max(skipFullUntil, SystemClock.uptimeMillis() + 1200);
        final long seq = nextSeq(topic);
        final Dev opt = before.copy();
        opt.s = tgt.isEmpty() ? msg : tgt;
        devs.put(topic, opt);
        DeviceCard c = cards.get(topic);
        if (c != null) c.showOptimistic(opt, holdMs);
        if (detailCard != null && detailCard.topic.equals(topic)) detailCard.showOptimistic(opt, holdMs);
        else if (detailCard != null && topic.equals(detailCard.getSwTopic())) detailCard.refreshFromHost();
        for (DeviceCard m : cards.values()) {
            if (!m.topic.equals(topic) && topic.equals(m.getSwTopic())) m.refreshFromHost();
        }
        if (curTab == TAB_HOME) { homeSig = null; rebuildHome(); }
        else if (curTab == TAB_ROOMS) { roomsSig = null; rebuildRoomsPage(); }
        netExec.execute(() -> {
            final Api.Resp r = api.set(topic, msg);
            runOnUiThread(() -> {
                if (r.ok) {
                    boolean queued = r.j != null && r.j.optInt("q", 0) == 1;
                    if (queued) toast(r.j.optString("msg", "网关短暂离线，已入队等待补发"));
                    else schedulePoll(topic, seq, tgt, prev, 0);
                } else {
                    toast("控制失败：" + (r.err == null ? "网络异常" : r.err));
                    netExec.execute(() -> {
                        final Api.Resp rr = api.dev(topic);
                        runOnUiThread(() -> {
                            if (rr.ok && rr.j != null) {
                                JSONObject dj = rr.j.optJSONObject("d");
                                if (dj != null) applyDev(Dev.from(dj));
                            }
                        });
                    });
                }
            });
        });
    }

    private void schedulePoll(final String topic, final long seq, final String tgt, final String prev, final int step) {
        if (seq != seqOf(topic) || step >= POLL_DELAYS.length) return;
        h.postDelayed(() -> {
            if (!visible || seq != seqOf(topic)) return;
            netExec.execute(() -> {
                final Api.Resp r = api.dev(topic);
                runOnUiThread(() -> {
                    if (!visible || seq != seqOf(topic)) return;
                    String s = null;
                    if (r.ok && r.j != null) {
                        JSONObject dj = r.j.optJSONObject("d");
                        if (dj != null) {
                            Dev nd = Dev.from(dj);
                            applyDev(nd);
                            s = nd.s;
                        }
                    }
                    boolean done = s != null && !s.isEmpty() && (tgt != null && !tgt.isEmpty()
                            ? (s.equals(tgt) || s.startsWith(tgt + "#"))
                            : !s.equals(prev));
                    if (!done) schedulePoll(topic, seq, tgt, prev, step + 1);
                });
            });
        }, POLL_DELAYS[step]);
    }

    // ==================== 设备操作 ====================

    private interface Job { Api.Resp run(); }
    private interface TextCb { void on(String v); }

    private void runApi(final String okText, final Job job) {
        netExec.execute(() -> {
            final Api.Resp r = job.run();
            runOnUiThread(() -> {
                if (r.ok) {
                    String m = r.j != null ? r.j.optString("msg", "") : "";
                    toast(!m.isEmpty() ? m : okText);
                    refreshAfter(250, 1200);
                } else {
                    toast("操作失败：" + (r.err == null ? "未知错误" : r.err));
                }
            });
        });
    }

    private void toast(String s) {
        if (s == null || s.isEmpty()) return;
        if (toast != null) toast.cancel();
        toast = Toast.makeText(this, s, Toast.LENGTH_SHORT);
        toast.show();
    }

    void renameDev(final String topic) {
        Dev d = devs.get(topic);
        if (d == null) return;
        showInput("设备改名", "留空恢复默认名称", d.n == null ? "" : d.n, true, v -> runApi("已保存", () -> api.name(topic, v)));
    }

    void pickRoom(final String topic) {
        final Dev d = devs.get(topic);
        if (d == null) return;
        final List<String> items = new ArrayList<>();
        items.add("未分组");
        items.addAll(rooms);
        int checked = d.rm == null || d.rm.isEmpty() ? 0 : items.indexOf(d.rm);
        if (checked < 0) checked = 0;
        final String[] arr = items.toArray(new String[0]);
        new AlertDialog.Builder(this).setTitle("选择房间")
                .setSingleChoiceItems(arr, checked, (dlg, which) -> {
                    dlg.dismiss();
                    String target = which == 0 ? "" : arr[which];
                    String cur = d.rm == null ? "" : d.rm;
                    if (target.equals(cur)) return;
                    runApi("已移动", () -> api.roomMove(topic, target));
                })
                .setNegativeButton("取消", null)
                .show();
    }

    void confirmDeleteDev(final String topic) {
        final Dev d = devs.get(topic);
        if (d == null) return;
        if (!isOffline(d)) {
            toast("仅支持删除离线设备（该设备所属网关在线）");
            return;
        }
        new AlertDialog.Builder(this).setTitle("删除离线设备")
                .setMessage("删除「" + d.label() + "」？\n删除后不再显示，也不会被网关重连/上报自动加回；可在「设置 → 设备管理 → 已删除的离线设备」恢复。")
                .setPositiveButton("删除", (dlg, w) -> runApi("已删除", () -> api.devDel(topic)))
                .setNegativeButton("取消", null)
                .show();
    }

    private void showInput(String title, String msg, String initial, final boolean allowEmpty, final TextCb cb) {
        final EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_TEXT);
        et.setSingleLine(true);
        et.setText(initial == null ? "" : initial);
        et.setSelectAllOnFocus(true);
        et.setTextSize(15);
        FrameLayout box = new FrameLayout(this);
        int pad = Ui.dp(this, 20);
        box.setPadding(pad, Ui.dp(this, 8), pad, 0);
        box.addView(et, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        final AlertDialog dlg = new AlertDialog.Builder(this).setTitle(title).setMessage(msg).setView(box)
                .setPositiveButton("确定", null).setNegativeButton("取消", null).show();
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String t = et.getText().toString().trim();
            if (!allowEmpty && t.isEmpty()) {
                toast("名称不能为空");
                return;
            }
            dlg.dismiss();
            cb.on(t);
        });
    }

    private void promptRoomAdd() {
        showInput("新建房间", "房间名称（如 客厅 / 主卧，最多 20 字）", "", false, v -> runApi("已新建房间", () -> api.roomAdd(v)));
    }

    private void confirmDelRoom(final String room) {
        new AlertDialog.Builder(this).setTitle("删除房间").setMessage("删除房间「" + room + "」？房间内设备会变为未分组。")
                .setPositiveButton("删除", (dlg, w) -> runApi("已删除房间", () -> api.roomDel(room)))
                .setNegativeButton("取消", null)
                .show();
    }

    /** 房间全开/全关实际会下发的设备（与固件 webRoomOp 一致：开关/调光/灯带 + P9 电表关联开关） */
    private List<Dev> roomOpTargets(final String room) {
        List<Dev> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Dev d : devs.values()) {
            if (!room.equals(d.rm == null ? "" : d.rm)) continue;
            int k = DeviceCard.kindOf(d);
            Dev t = null;
            if (k == DeviceCard.K_SWITCH || k == DeviceCard.K_DIMMER || k == DeviceCard.K_STRIP) t = d;
            else if (d.f == 57) t = meterSwitch(d);
            if (t != null && !seen.contains(t.t)) {
                seen.add(t.t);
                out.add(t);
            }
        }
        return out;
    }

    void roomOp(final String room, final String op) {
        final boolean on = "on".equals(op);
        final List<Dev> targets = roomOpTargets(room);
        final Map<String, String> prev = new HashMap<>();
        for (Dev d : targets) {
            if (isOffline(d)) continue;
            prev.put(d.t, d.s);
            if (on) { if (!isOn(d.s)) d.s = "on"; }
            else d.s = "off";
        }
        roomsSig = null;
        homeSig = null;
        if (curTab == TAB_ROOMS) rebuildRoomsPage();
        else if (curTab == TAB_HOME) refreshHome(false);
        refreshCards();

        netExec.execute(() -> {
            final Api.Resp r = api.roomOp(room, op);
            runOnUiThread(() -> {
                if (r.ok && (r.j == null || r.j.optInt("ok", 1) == 1)) {
                    toast(r.j != null ? r.j.optString("msg", "已下发") : "已下发");
                    refreshAfter(600, 1400, 2400);
                } else {
                    // 后端拒绝（如该房间没有可控制的在线灯光）时回滚乐观状态
                    for (Map.Entry<String, String> e : prev.entrySet()) {
                        Dev d = devs.get(e.getKey());
                        if (d != null) d.s = e.getValue();
                    }
                    roomsSig = null;
                    homeSig = null;
                    if (curTab == TAB_ROOMS) rebuildRoomsPage();
                    else if (curTab == TAB_HOME) refreshHome(false);
                    refreshCards();
                    String err = r.j != null && !r.j.optString("err", "").isEmpty()
                            ? r.j.optString("err", "") : (r.err == null ? "未知错误" : r.err);
                    toast("失败：" + err);
                    refreshAfter(800);
                }
            });
        });
    }

    private void confirmEnergy(final String mode) {
        boolean clear = "clearall".equals(mode);
        new AlertDialog.Builder(this).setTitle(clear ? "电表全部清零" : "恢复原始累计")
                .setMessage(clear ? "把当前所有电表的累计值记为零点（仅 ESP32 记录基线，不改电表硬件），确定？" : "恢复显示电表硬件的原始累计值，确定？")
                .setPositiveButton("确定", (dlg, w) -> runApi("操作完成", () -> api.energy(mode)))
                .setNegativeButton("取消", null)
                .show();
    }

    // ==================== 场景 ====================

    private void runScene(final int id) {
        netExec.execute(() -> {
            final Api.Resp r = api.sceneRun(id);
            runOnUiThread(() -> {
                if (r.ok) {
                    toast(r.j != null ? r.j.optString("msg", "已执行场景") : "已执行场景");
                    refreshAfter(900, 1900);
                } else {
                    toast("执行失败：" + (r.err == null ? "未知错误" : r.err));
                }
            });
        });
    }

    private void confirmDelScene(final int id, String name) {
        new AlertDialog.Builder(this).setTitle("删除场景").setMessage("删除场景「" + name + "」？")
                .setPositiveButton("删除", (dlg, w) -> runApi("已删除", () -> api.sceneDel(id)))
                .setNegativeButton("取消", null)
                .show();
    }

    private void promptRecordScene() {
        showInput("录制场景",
                "给场景起个名字（如 回家 / 观影 / 睡眠）。开始后请在 20 秒内执行一次旧系统 App / 面板上的场景，ESP32 会自动抓取设备变化并添加。",
                "", false, v -> runApi("已开始录制", () -> api.sceneStart(v, 20)));
    }

    private void stopScene() {
        if (scn == null || !scn.a) return;
        netExec.execute(() -> {
            final Api.Resp r = api.sceneStop();
            runOnUiThread(() -> {
                if (r.ok) toast(r.j != null ? r.j.optString("msg", "已结束录制") : "已结束录制");
                refreshAfter(200);
            });
        });
    }
}
