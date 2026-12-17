package dev.binh.xboxps3bridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

public final class MainActivity extends Activity {
    private static final int TAB_PADS = 0;
    private static final int TAB_TEST = 1;
    private static final int TAB_SETTINGS = 2;
    private static final String PREF_AUTO_PS3_ON_LAUNCH = "auto_ps3_on_launch";
    private static final String PREF_LANG = "ui_lang";
    private static boolean sessionAutoStartHandled = false;

    private final SuShell shell = new SuShell();
    private final BridgeRepo repo = new BridgeRepo(shell);
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private HandlerThread ioThread;
    private Handler ioHandler;
    private SharedPreferences prefs;

    private Models.BridgeSnapshot lastSnap = new Models.BridgeSnapshot();
    private boolean resumed = false;
    private boolean busySwitching = false;
    private int activeTab = TAB_PADS;
    private int testSlotIdx = 0;
    private boolean suppressSwitchEvents = false;
    private boolean seekingDeadzone = false;

    // Local fallback state when testing buttons in ADB mode (bridge off)
    private final Models.SlotInfo localTestSlot = new Models.SlotInfo(0);
    private boolean localTestActive = false;

    // Header & root banner
    private TextView tvBattery;
    private LinearLayout rootBanner;

    // Tab containers & nav buttons
    private View[] tabViews = new View[3];
    private TextView[] navBtns = new TextView[3];

    // Tab 1: Hero card
    private View heroDot;
    private TextView tvHeroTitle;
    private TextView tvHeroSub;
    private TextView tvHeroIdle;
    private TextView tvHeroCount;
    private TextView btnToggleMode;
    private TextView btnBtToggle;
    private TextView btnPing;
    private LinearLayout slotsContainer;

    // Tab 2: Test
    private final TextView[] testSlotBtns = new TextView[Models.MAX_SLOTS];
    private GamepadView gamepadView;
    private TextView tvTestBanner;
    private TextView tvTestAxes;
    private TextView tvTestRawKey;

    // Tab 3: Settings & Log
    private static final int[] SHUTDOWN_OPTS = new int[] { 0, 1, 5, 10, 15, 30 };
    private static final String[] LANG_OPTS = new String[] { "auto", "en", "vi" };
    private final TextView[] shutdownBtns = new TextView[SHUTDOWN_OPTS.length];
    private final TextView[] langBtns = new TextView[LANG_OPTS.length];
    private TextView btnHomeToggle;
    private TextView tvDzValue;
    private SeekBar sbDeadzone;
    private Switch swGrab;
    private Switch swVerbose;
    private Switch swAutoLaunch;
    private Switch swAutoStart;
    private TextView tvLog;

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            if (!resumed) return;
            ioHandler.post(() -> {
                Models.BridgeSnapshot snap = repo.pollSnapshot();
                if (snap.hasRoot && !snap.binaryInstalled) {
                    if (repo.installFromAssets(MainActivity.this, false)) {
                        snap = repo.pollSnapshot();
                    }
                }
                final Models.BridgeSnapshot out = snap;
                mainHandler.post(() -> {
                    applySnapshot(out);
                    scheduleNextPoll();
                });
            });
        }
    };

    private final BroadcastReceiver batteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int temp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
            int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            int pct = (level >= 0 && scale > 0) ? (level * 100 / scale) : -1;
            boolean chg = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL;
            if (pct >= 0 && tvBattery != null) {
                String txt = String.format(Locale.US, "%s%d%% · %.0f°C", chg ? "⚡ " : "", pct, temp / 10f);
                tvBattery.setText(txt);
                int col = pct < 25 ? Ui.AMBER : Ui.TEXT_SEC;
                tvBattery.setTextColor(col);
            }
        }
    };

    @Override
    protected void attachBaseContext(Context newBase) {
        String lang = newBase.getSharedPreferences("x360w_ui", MODE_PRIVATE)
                .getString(PREF_LANG, "auto");
        if ("en".equals(lang) || "vi".equals(lang)) {
            Locale loc = "vi".equals(lang) ? Locale.forLanguageTag("vi") : Locale.ENGLISH;
            Configuration cfg = new Configuration(newBase.getResources().getConfiguration());
            cfg.setLocale(loc);
            super.attachBaseContext(newBase.createConfigurationContext(cfg));
            return;
        }
        super.attachBaseContext(newBase);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("x360w_ui", MODE_PRIVATE);
        ioThread = new HandlerThread("x360w-io");
        ioThread.start();
        ioHandler = new Handler(ioThread.getLooper());

        setContentView(buildRootView());
        int startTab = TAB_PADS;
        if (savedInstanceState != null) {
            startTab = savedInstanceState.getInt("active_tab", TAB_PADS);
            testSlotIdx = savedInstanceState.getInt("test_slot", 0);
        }
        selectTab(startTab);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt("active_tab", activeTab);
        outState.putInt("test_slot", testSlotIdx);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        registerReceiver(batteryReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        triggerPollNow();
        if (activeTab == TAB_SETTINGS) refreshLog();
    }

    @Override
    protected void onPause() {
        resumed = false;
        mainHandler.removeCallbacks(pollTask);
        try { unregisterReceiver(batteryReceiver); } catch (IllegalArgumentException ignored) {}
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        resumed = false;
        mainHandler.removeCallbacksAndMessages(null);
        if (ioHandler != null) ioHandler.post(shell::close);
        if (ioThread != null) ioThread.quitSafely();
        super.onDestroy();
    }

    private void triggerPollNow() {
        mainHandler.removeCallbacks(pollTask);
        mainHandler.post(pollTask);
    }

    private void scheduleNextPoll() {
        if (!resumed) return;
        long delay;
        if (!lastSnap.hasRoot) {
            delay = 3000;
        } else if (activeTab == TAB_TEST && lastSnap.daemonAlive) {
            delay = 50;
        } else if (busySwitching) {
            delay = 350;
        } else if (activeTab == TAB_PADS) {
            delay = 700;
        } else {
            delay = 1800;
        }
        mainHandler.removeCallbacks(pollTask);
        mainHandler.postDelayed(pollTask, delay);
    }

    /* ---------- UI Construction ---------- */

    private View buildRootView() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(16), dp(14), dp(16), dp(10));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.addView(Ui.label(this, getString(R.string.app_name), 19, Ui.TEXT, true));
        titleCol.addView(Ui.label(this, getString(R.string.header_sub_fmt, Build.MODEL), 11, Ui.TEXT_DIM, false));
        header.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        tvBattery = Ui.label(this, "--%", 11, Ui.TEXT_SEC, true);
        tvBattery.setBackground(Ui.pill(this, Ui.CARD, Ui.BORDER));
        tvBattery.setPadding(dp(10), dp(5), dp(10), dp(5));
        header.addView(tvBattery);
        root.addView(header);

        // Root warning banner (hidden once granted)
        rootBanner = new LinearLayout(this);
        rootBanner.setOrientation(LinearLayout.HORIZONTAL);
        rootBanner.setGravity(Gravity.CENTER_VERTICAL);
        rootBanner.setBackground(Ui.box(this, Ui.RED_BG, Ui.withAlpha(Ui.RED, 130), 1, 12));
        rootBanner.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams rblp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rblp.setMargins(dp(16), 0, dp(16), dp(8));
        TextView tvRootMsg = Ui.label(this, getString(R.string.root_banner_msg), 12, Ui.TEXT, false);
        rootBanner.addView(tvRootMsg, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        rootBanner.addView(Ui.hSpace(this, 8));
        TextView btnRetryRoot = Ui.actionBtn(this, getString(R.string.btn_retry), Ui.RED, 0, Ui.TEXT, 11, 7, 12, 8);
        btnRetryRoot.setOnClickListener(v -> ioHandler.post(() -> {
            boolean ok = repo.connectRoot(true);
            mainHandler.post(() -> {
                toast(getString(ok ? R.string.toast_root_ok : R.string.toast_root_denied));
                triggerPollNow();
            });
        }));
        rootBanner.addView(btnRetryRoot);
        rootBanner.setVisibility(View.GONE);
        root.addView(rootBanner, rblp);

        // Content container
        FrameLayout content = new FrameLayout(this);
        tabViews[TAB_PADS] = buildPadsTab();
        tabViews[TAB_TEST] = buildTestTab();
        tabViews[TAB_SETTINGS] = buildSettingsTab();
        for (View tv : tabViews) {
            content.addView(tv, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        root.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom navigation
        root.addView(Ui.divider(this));
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setBackgroundColor(Ui.NAV_BG);
        nav.setPadding(dp(12), dp(8), dp(12), dp(10));
        String[] labels = new String[] {
            getString(R.string.tab_pads), getString(R.string.tab_test), getString(R.string.tab_settings)
        };
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            TextView b = Ui.actionBtn(this, labels[i], 0, 0, Ui.TEXT_SEC, 13, 9, 8, 10);
            b.setOnClickListener(v -> selectTab(idx));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = dp(8);
            nav.addView(b, lp);
            navBtns[i] = b;
        }
        root.addView(nav);
        return root;
    }

    private View buildPadsTab() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(6), dp(16), dp(18));

        // Hero USB Mode Card
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setBackground(Ui.box(this, Ui.CARD, Ui.BORDER, 1, 16));
        hero.setPadding(dp(16), dp(14), dp(16), dp(14));

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        heroDot = new View(this);
        heroDot.setBackground(Ui.dot(Ui.TEXT_DIM));
        topRow.addView(heroDot, new LinearLayout.LayoutParams(dp(10), dp(10)));
        topRow.addView(Ui.hSpace(this, 8));

        tvHeroTitle = Ui.label(this, getString(R.string.hero_checking), 14, Ui.TEXT, true);
        topRow.addView(tvHeroTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        tvHeroCount = Ui.label(this, getString(R.string.hero_count_fmt, 0), 11, Ui.TEXT_SEC, true);
        tvHeroCount.setBackground(Ui.pill(this, Ui.SURFACE, Ui.BORDER));
        tvHeroCount.setPadding(dp(10), dp(4), dp(10), dp(4));
        topRow.addView(tvHeroCount);
        hero.addView(topRow);

        hero.addView(Ui.vSpace(this, 4));
        tvHeroSub = Ui.label(this, getString(R.string.hero_reading_usb), 12, Ui.TEXT_SEC, false);
        hero.addView(tvHeroSub);

        tvHeroIdle = Ui.label(this, "", 11, Ui.TEXT_DIM, false);
        tvHeroIdle.setPadding(0, dp(3), 0, 0);
        tvHeroIdle.setVisibility(View.GONE);
        hero.addView(tvHeroIdle);

        hero.addView(Ui.vSpace(this, 14));
        btnToggleMode = Ui.actionBtn(this, getString(R.string.btn_enable_ps3), Ui.GREEN, 0, 0xFF041309, 14, 13, 16, 12);
        btnToggleMode.setOnClickListener(v -> toggleUsbMode());
        hero.addView(btnToggleMode);

        hero.addView(Ui.vSpace(this, 10));
        LinearLayout quickRow = new LinearLayout(this);
        quickRow.setOrientation(LinearLayout.HORIZONTAL);

        btnBtToggle = Ui.actionBtn(this, getString(R.string.bt_unknown), Ui.SURFACE, Ui.BORDER, Ui.TEXT, 12, 9, 8, 10);
        btnBtToggle.setOnClickListener(v -> {
            boolean target = !lastSnap.btEnabled;
            ioHandler.post(() -> {
                repo.setBluetooth(target);
                mainHandler.postDelayed(this::triggerPollNow, 900);
            });
            toast(getString(target ? R.string.toast_bt_enabling : R.string.toast_bt_disabling));
        });
        quickRow.addView(btnBtToggle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        quickRow.addView(Ui.hSpace(this, 8));

        TextView btnPair = Ui.actionBtn(this, getString(R.string.btn_pair), Ui.SURFACE, Ui.BORDER, Ui.TEXT, 12, 9, 8, 10);
        btnPair.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
            } catch (Throwable t) {
                toast(getString(R.string.toast_bt_settings_err));
            }
        });
        quickRow.addView(btnPair, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        quickRow.addView(Ui.hSpace(this, 8));

        btnPing = Ui.actionBtn(this, getString(R.string.btn_ping), Ui.SURFACE, Ui.BORDER, Ui.TEXT_SEC, 12, 9, 8, 10);
        btnPing.setOnClickListener(v -> {
            if (!lastSnap.daemonAlive) {
                toast(getString(R.string.toast_enable_ps3_first));
                return;
            }
            ioHandler.post(repo::pingPs3);
            toast(getString(R.string.toast_ping_sent));
        });
        quickRow.addView(btnPing, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        hero.addView(quickRow);
        box.addView(hero);

        box.addView(Ui.vSpace(this, 14));
        LinearLayout secRow = new LinearLayout(this);
        secRow.setOrientation(LinearLayout.HORIZONTAL);
        secRow.setGravity(Gravity.CENTER_VERTICAL);
        secRow.addView(Ui.label(this, getString(R.string.sec_slots), 11, Ui.TEXT_DIM, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView tvHint = Ui.label(this, getString(R.string.sec_slots_hint), 10, Ui.TEXT_DIM, false);
        secRow.addView(tvHint);
        box.addView(secRow);
        box.addView(Ui.vSpace(this, 8));

        slotsContainer = new LinearLayout(this);
        slotsContainer.setOrientation(LinearLayout.VERTICAL);
        box.addView(slotsContainer);

        sv.addView(box);
        return sv;
    }

    private View buildTestTab() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(6), dp(16), dp(18));

        // Slot selector pills
        LinearLayout sel = new LinearLayout(this);
        sel.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < Models.MAX_SLOTS; i++) {
            final int idx = i;
            TextView b = Ui.actionBtn(this, "P" + (i + 1), Ui.CARD, Ui.BORDER, Ui.TEXT_SEC, 12, 9, 8, 10);
            b.setOnClickListener(v -> {
                testSlotIdx = idx;
                refreshTestView();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = dp(8);
            sel.addView(b, lp);
            testSlotBtns[i] = b;
        }
        box.addView(sel);
        box.addView(Ui.vSpace(this, 10));

        tvTestBanner = Ui.label(this, "", 11, Ui.TEXT_SEC, false);
        tvTestBanner.setBackground(Ui.box(this, Ui.CARD, Ui.BORDER, 1, 10));
        tvTestBanner.setPadding(dp(12), dp(8), dp(12), dp(8));
        box.addView(tvTestBanner);
        box.addView(Ui.vSpace(this, 10));

        // Canvas card
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.box(this, Ui.CARD, Ui.BORDER, 1, 16));
        card.setPadding(dp(10), dp(10), dp(10), dp(12));

        gamepadView = new GamepadView(this);
        card.addView(gamepadView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(Ui.vSpace(this, 8));
        card.addView(Ui.divider(this));
        card.addView(Ui.vSpace(this, 8));

        tvTestAxes = Ui.label(this, "LX: 0   LY: 0   RX: 0   RY: 0\nLT: 0   RT: 0", 11, Ui.TEXT_SEC, false);
        tvTestAxes.setTypeface(Typeface.MONOSPACE);
        tvTestAxes.setGravity(Gravity.CENTER_HORIZONTAL);
        card.addView(tvTestAxes);

        card.addView(Ui.vSpace(this, 6));
        tvTestRawKey = Ui.label(this, getString(R.string.test_raw_key_fmt, "—", ""), 11, Ui.BLUE, true);
        tvTestRawKey.setTypeface(Typeface.MONOSPACE);
        tvTestRawKey.setGravity(Gravity.CENTER_HORIZONTAL);
        card.addView(tvTestRawKey);

        box.addView(card);
        box.addView(Ui.vSpace(this, 10));

        TextView tip = Ui.label(this, getString(R.string.test_tip), 11, Ui.TEXT_DIM, false);
        box.addView(tip);

        sv.addView(box);
        return sv;
    }

    private View buildSettingsTab() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(6), dp(16), dp(18));

        // Settings card
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.box(this, Ui.CARD, Ui.BORDER, 1, 16));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        card.addView(Ui.label(this, getString(R.string.sec_config), 11, Ui.TEXT_DIM, true));
        card.addView(Ui.vSpace(this, 12));

        // Deadzone slider
        LinearLayout dzRow = new LinearLayout(this);
        dzRow.setOrientation(LinearLayout.HORIZONTAL);
        dzRow.addView(Ui.label(this, getString(R.string.cfg_deadzone), 13, Ui.TEXT, false),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tvDzValue = Ui.label(this, "2500 (8%)", 12, Ui.GREEN, true);
        dzRow.addView(tvDzValue);
        card.addView(dzRow);

        sbDeadzone = new SeekBar(this);
        sbDeadzone.setMax(32); // 0..8000 step 250
        sbDeadzone.setProgress(10);
        sbDeadzone.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                int dz = progress * 250;
                tvDzValue.setText(formatDz(dz));
            }
            @Override
            public void onStartTrackingTouch(SeekBar sb) { seekingDeadzone = true; }
            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                seekingDeadzone = false;
                int dz = sb.getProgress() * 250;
                lastSnap.deadzone = dz;
                ioHandler.post(() -> repo.saveConfig(dz, swGrab.isChecked(), swVerbose.isChecked(), lastSnap.autoShutdownMin, true));
                toast(getString(R.string.toast_deadzone_fmt, formatDz(dz)));
            }
        });
        card.addView(sbDeadzone);
        card.addView(Ui.vSpace(this, 8));
        card.addView(Ui.divider(this));

        swGrab = addSwitchRow(card, getString(R.string.cfg_grab), getString(R.string.cfg_grab_sub), true);
        swGrab.setOnCheckedChangeListener((b, checked) -> {
            if (suppressSwitchEvents) return;
            ioHandler.post(() -> repo.saveConfig(sbDeadzone.getProgress() * 250, checked, swVerbose.isChecked(), lastSnap.autoShutdownMin, false));
        });

        card.addView(Ui.divider(this));
        swVerbose = addSwitchRow(card, getString(R.string.cfg_verbose), getString(R.string.cfg_verbose_sub), false);
        swVerbose.setOnCheckedChangeListener((b, checked) -> {
            if (suppressSwitchEvents) return;
            ioHandler.post(() -> repo.saveConfig(sbDeadzone.getProgress() * 250, swGrab.isChecked(), checked, lastSnap.autoShutdownMin, false));
        });

        card.addView(Ui.divider(this));
        swAutoLaunch = addSwitchRow(card, getString(R.string.cfg_auto_launch), getString(R.string.cfg_auto_launch_sub), true);
        swAutoLaunch.setOnCheckedChangeListener((b, checked) -> {
            if (suppressSwitchEvents) return;
            prefs.edit().putBoolean(PREF_AUTO_PS3_ON_LAUNCH, checked).apply();
            toast(getString(checked ? R.string.toast_auto_launch_on : R.string.toast_auto_launch_off));
        });

        card.addView(Ui.divider(this));
        swAutoStart = addSwitchRow(card, getString(R.string.cfg_auto_boot), getString(R.string.cfg_auto_boot_sub), false);
        swAutoStart.setOnCheckedChangeListener((b, checked) -> {
            if (suppressSwitchEvents) return;
            if (checked) {
                suppressSwitchEvents = true;
                swAutoStart.setChecked(false);
                suppressSwitchEvents = false;
                new AlertDialog.Builder(this)
                        .setTitle(R.string.dlg_auto_boot_title)
                        .setMessage(R.string.dlg_auto_boot_msg)
                        .setPositiveButton(R.string.btn_enable, (d, w) -> {
                            ioHandler.post(() -> {
                                boolean ok = repo.setAutoStart(true);
                                mainHandler.post(() -> {
                                    toast(getString(ok ? R.string.toast_auto_boot_on : R.string.toast_auto_boot_err));
                                    triggerPollNow();
                                });
                            });
                        })
                        .setNegativeButton(R.string.btn_cancel, null)
                        .show();
            } else {
                ioHandler.post(() -> {
                    repo.setAutoStart(false);
                    mainHandler.post(() -> {
                        toast(getString(R.string.toast_auto_boot_off));
                        triggerPollNow();
                    });
                });
            }
        });

        card.addView(Ui.divider(this));
        card.addView(Ui.vSpace(this, 10));
        card.addView(Ui.label(this, getString(R.string.cfg_shutdown), 13, Ui.TEXT, false));
        card.addView(Ui.label(this, getString(R.string.cfg_shutdown_sub), 11, Ui.TEXT_DIM, false));
        card.addView(Ui.vSpace(this, 8));
        LinearLayout sdRow = new LinearLayout(this);
        sdRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < SHUTDOWN_OPTS.length; i++) {
            final int mins = SHUTDOWN_OPTS[i];
            String lbl = (mins == 0) ? getString(R.string.opt_off) : getString(R.string.opt_min_fmt, mins);
            TextView b = Ui.actionBtn(this, lbl, Ui.SURFACE, Ui.BORDER, Ui.TEXT_SEC, 11, 7, 4, 8);
            b.setOnClickListener(v -> {
                lastSnap.autoShutdownMin = mins;
                ioHandler.post(() -> {
                    repo.saveConfig(sbDeadzone.getProgress() * 250, swGrab.isChecked(), swVerbose.isChecked(), mins, false);
                    mainHandler.postDelayed(this::triggerPollNow, 300);
                });
                toast(mins == 0 ? getString(R.string.toast_shutdown_off) : getString(R.string.toast_shutdown_fmt, mins));
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = dp(5);
            sdRow.addView(b, lp);
            shutdownBtns[i] = b;
        }
        card.addView(sdRow);

        card.addView(Ui.vSpace(this, 10));
        card.addView(Ui.divider(this));
        card.addView(Ui.vSpace(this, 10));
        card.addView(Ui.label(this, getString(R.string.cfg_language), 13, Ui.TEXT, false));
        card.addView(Ui.label(this, getString(R.string.cfg_language_sub), 11, Ui.TEXT_DIM, false));
        card.addView(Ui.vSpace(this, 8));
        LinearLayout langRow = new LinearLayout(this);
        langRow.setOrientation(LinearLayout.HORIZONTAL);
        int[] langRes = new int[] { R.string.lang_auto, R.string.lang_en, R.string.lang_vi };
        String curLang = prefs.getString(PREF_LANG, "auto");
        for (int i = 0; i < LANG_OPTS.length; i++) {
            final String code = LANG_OPTS[i];
            boolean sel = code.equals(curLang);
            TextView b = Ui.actionBtn(this, getString(langRes[i]),
                    sel ? Ui.GREEN_BG : Ui.SURFACE, sel ? Ui.GREEN : Ui.BORDER,
                    sel ? Ui.GREEN : Ui.TEXT_SEC, 11, 7, 6, 8);
            b.setOnClickListener(v -> {
                if (code.equals(prefs.getString(PREF_LANG, "auto"))) return;
                prefs.edit().putString(PREF_LANG, code).apply();
                recreate();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = dp(6);
            langRow.addView(b, lp);
            langBtns[i] = b;
        }
        card.addView(langRow);

        box.addView(card);
        box.addView(Ui.vSpace(this, 12));

        // System & Device card (escape hatches since app is Home launcher)
        LinearLayout sysCard = new LinearLayout(this);
        sysCard.setOrientation(LinearLayout.VERTICAL);
        sysCard.setBackground(Ui.box(this, Ui.CARD, Ui.BORDER, 1, 16));
        sysCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        sysCard.addView(Ui.label(this, getString(R.string.sec_system), 11, Ui.TEXT_DIM, true));
        sysCard.addView(Ui.vSpace(this, 10));

        LinearLayout sysRow1 = new LinearLayout(this);
        sysRow1.setOrientation(LinearLayout.HORIZONTAL);
        TextView btnSysSet = Ui.actionBtn(this, getString(R.string.btn_sys_settings), Ui.SURFACE, Ui.BORDER, Ui.TEXT, 11, 9, 6, 9);
        btnSysSet.setOnClickListener(v -> safeStart(new Intent(Settings.ACTION_SETTINGS)));
        sysRow1.addView(btnSysSet, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sysRow1.addView(Ui.hSpace(this, 6));

        TextView btnMagisk = Ui.actionBtn(this, getString(R.string.btn_magisk), Ui.SURFACE, Ui.BORDER, Ui.TEXT, 11, 9, 6, 9);
        btnMagisk.setOnClickListener(v -> {
            Intent it = getPackageManager().getLaunchIntentForPackage("com.topjohnwu.magisk");
            if (it != null) safeStart(it); else toast(getString(R.string.toast_no_magisk));
        });
        sysRow1.addView(btnMagisk, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sysRow1.addView(Ui.hSpace(this, 6));

        TextView btnOrigHome = Ui.actionBtn(this, getString(R.string.btn_orig_home), Ui.SURFACE, Ui.BORDER, Ui.TEXT, 11, 9, 6, 9);
        btnOrigHome.setOnClickListener(v -> ioHandler.post(() -> {
            String comp = repo.readFallbackHome();
            mainHandler.post(() -> {
                ComponentName cn = ComponentName.unflattenFromString(comp);
                Intent it = new Intent(Intent.ACTION_MAIN);
                if (cn != null) it.setComponent(cn);
                safeStart(it);
            });
        }));
        sysRow1.addView(btnOrigHome, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sysCard.addView(sysRow1);

        sysCard.addView(Ui.vSpace(this, 8));
        LinearLayout sysRow2 = new LinearLayout(this);
        sysRow2.setOrientation(LinearLayout.HORIZONTAL);
        btnHomeToggle = Ui.actionBtn(this, "Home: --", Ui.SURFACE, Ui.BORDER, Ui.BLUE, 11, 9, 6, 9);
        btnHomeToggle.setOnClickListener(v -> {
            boolean wantSelf = !lastSnap.isDefaultHome;
            ioHandler.post(() -> {
                repo.setDefaultHome(wantSelf);
                mainHandler.post(() -> {
                    toast(getString(wantSelf ? R.string.toast_home_self : R.string.toast_home_stock));
                    triggerPollNow();
                });
            });
        });
        sysRow2.addView(btnHomeToggle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f));
        sysRow2.addView(Ui.hSpace(this, 6));

        TextView btnReboot = Ui.actionBtn(this, getString(R.string.btn_reboot), Ui.AMBER_BG, Ui.withAlpha(Ui.AMBER, 130), Ui.AMBER, 11, 9, 6, 9);
        btnReboot.setOnClickListener(v -> confirmPower(getString(R.string.dlg_reboot_msg), () -> ioHandler.post(repo::rebootDevice)));
        sysRow2.addView(btnReboot, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sysRow2.addView(Ui.hSpace(this, 6));

        TextView btnOff = Ui.actionBtn(this, getString(R.string.btn_shutdown), Ui.RED_BG, Ui.withAlpha(Ui.RED, 140), 0xFFFCA5A5, 11, 9, 6, 9);
        btnOff.setOnClickListener(v -> confirmPower(getString(R.string.dlg_shutdown_msg),
                () -> ioHandler.post(repo::shutdownDevice)));
        sysRow2.addView(btnOff, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
        sysCard.addView(sysRow2);

        box.addView(sysCard);
        box.addView(Ui.vSpace(this, 12));

        // Maintenance & PS3xPAD guide
        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        TextView btnReinstall = Ui.actionBtn(this, getString(R.string.btn_reinstall), Ui.SURFACE, Ui.BORDER, Ui.TEXT, 12, 10, 10, 10);
        btnReinstall.setOnClickListener(v -> ioHandler.post(() -> {
            boolean ok = repo.installFromAssets(this, true);
            mainHandler.post(() -> {
                toast(getString(ok ? R.string.toast_reinstall_ok : R.string.toast_reinstall_err));
                triggerPollNow();
            });
        }));
        tools.addView(btnReinstall, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tools.addView(Ui.hSpace(this, 8));
        TextView btnGuide = Ui.actionBtn(this, getString(R.string.btn_guide), Ui.SURFACE, Ui.BORDER, Ui.BLUE, 12, 10, 10, 10);
        btnGuide.setOnClickListener(v -> showGuideDialog());
        tools.addView(btnGuide, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(tools);
        box.addView(Ui.vSpace(this, 12));

        // Log card
        LinearLayout logCard = new LinearLayout(this);
        logCard.setOrientation(LinearLayout.VERTICAL);
        logCard.setBackground(Ui.box(this, Ui.CARD, Ui.BORDER, 1, 16));
        logCard.setPadding(dp(14), dp(12), dp(14), dp(12));

        LinearLayout logHdr = new LinearLayout(this);
        logHdr.setOrientation(LinearLayout.HORIZONTAL);
        logHdr.setGravity(Gravity.CENTER_VERTICAL);
        logHdr.addView(Ui.label(this, getString(R.string.sec_log), 11, Ui.TEXT_DIM, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView btnRefreshLog = Ui.actionBtn(this, getString(R.string.btn_refresh), Ui.SURFACE, Ui.BORDER, Ui.TEXT_SEC, 11, 5, 10, 8);
        btnRefreshLog.setOnClickListener(v -> refreshLog());
        logHdr.addView(btnRefreshLog);
        logHdr.addView(Ui.hSpace(this, 6));
        TextView btnClearLog = Ui.actionBtn(this, getString(R.string.btn_clear), Ui.SURFACE, Ui.BORDER, Ui.TEXT_SEC, 11, 5, 10, 8);
        btnClearLog.setOnClickListener(v -> ioHandler.post(() -> {
            repo.clearLog();
            refreshLog();
        }));
        logHdr.addView(btnClearLog);
        logCard.addView(logHdr);
        logCard.addView(Ui.vSpace(this, 8));

        tvLog = Ui.label(this, getString(R.string.log_loading), 10, Ui.TEXT_SEC, false);
        tvLog.setTypeface(Typeface.MONOSPACE);
        tvLog.setBackground(Ui.box(this, Ui.BG, Ui.BORDER_SOFT, 1, 10));
        tvLog.setPadding(dp(10), dp(8), dp(10), dp(8));
        tvLog.setTextIsSelectable(true);
        logCard.addView(tvLog);

        box.addView(logCard);
        sv.addView(box);
        return sv;
    }

    private Switch addSwitchRow(LinearLayout parent, String title, String sub, boolean def) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, dp(10));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.addView(Ui.label(this, title, 13, Ui.TEXT, false));
        col.addView(Ui.label(this, sub, 11, Ui.TEXT_DIM, false));
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(Ui.hSpace(this, 10));

        Switch sw = new Switch(this);
        sw.setChecked(def);
        row.addView(sw);
        parent.addView(row);
        return sw;
    }

    private void selectTab(int tab) {
        activeTab = tab;
        for (int i = 0; i < 3; i++) {
            tabViews[i].setVisibility(i == tab ? View.VISIBLE : View.GONE);
            boolean on = (i == tab);
            navBtns[i].setBackground(on ? Ui.box(this, Ui.GREEN_BG, Ui.withAlpha(Ui.GREEN, 120), 1, 10) : null);
            navBtns[i].setTextColor(on ? Ui.GREEN : Ui.TEXT_SEC);
        }
        if (tab == TAB_SETTINGS) refreshLog();
        if (tab == TAB_TEST) refreshTestView();
        triggerPollNow();
    }

    /* ---------- State Binding ---------- */

    private void applySnapshot(Models.BridgeSnapshot snap) {
        lastSnap = snap;
        rootBanner.setVisibility(snap.hasRoot ? View.GONE : View.VISIBLE);

        boolean ps3 = snap.isPs3UsbMode() && snap.daemonAlive;
        if (snap.hasRoot && snap.binaryInstalled && !sessionAutoStartHandled) {
            sessionAutoStartHandled = true;
            if (!ps3 && !busySwitching && prefs.getBoolean(PREF_AUTO_PS3_ON_LAUNCH, true)) {
                setUsbMode(true);
                return;
            }
        }
        if (busySwitching) {
            if ((btnToggleMode.getTag() instanceof Boolean) && ((Boolean) btnToggleMode.getTag()) == ps3) {
                busySwitching = false;
            }
        }

        // Hero card
        if (!snap.hasRoot) {
            heroDot.setBackground(Ui.dot(Ui.RED));
            tvHeroTitle.setText(R.string.hero_no_root);
            tvHeroSub.setText(R.string.hero_no_root_sub);
            btnToggleMode.setText(R.string.btn_enable_ps3);
            btnToggleMode.setBackground(Ui.box(this, Ui.SURFACE, Ui.BORDER, 1, 12));
            btnToggleMode.setTextColor(Ui.TEXT_DIM);
        } else if (busySwitching) {
            boolean wantPs3 = Boolean.TRUE.equals(btnToggleMode.getTag());
            heroDot.setBackground(Ui.dot(Ui.AMBER));
            tvHeroTitle.setText(wantPs3 ? R.string.hero_switching_ps3 : R.string.hero_switching_adb);
            tvHeroSub.setText(R.string.hero_switching_sub);
            btnToggleMode.setText(R.string.btn_busy);
            btnToggleMode.setBackground(Ui.box(this, Ui.AMBER_BG, Ui.AMBER, 1, 12));
            btnToggleMode.setTextColor(Ui.AMBER);
        } else if (ps3) {
            heroDot.setBackground(Ui.dot(Ui.GREEN));
            tvHeroTitle.setText(R.string.hero_ps3_title);
            int linkRes = "CONFIGURED".equalsIgnoreCase(snap.usbState)
                    ? R.string.hero_ps3_configured
                    : "CONNECTED".equalsIgnoreCase(snap.usbState)
                        ? R.string.hero_ps3_connected
                        : R.string.hero_ps3_ready;
            tvHeroSub.setText(linkRes);
            btnToggleMode.setText(R.string.btn_disable_ps3);
            btnToggleMode.setBackground(Ui.box(this, Ui.RED_BG, Ui.withAlpha(Ui.RED, 160), 1, 12));
            btnToggleMode.setTextColor(0xFFFCA5A5);
        } else {
            heroDot.setBackground(Ui.dot(Ui.BLUE));
            String idStr = snap.usbVid.isEmpty() ? "18d1:4ee7" : snap.usbVid + ":" + snap.usbPid;
            tvHeroTitle.setText(getString(R.string.hero_adb_title_fmt, idStr));
            tvHeroSub.setText(getString(R.string.hero_adb_sub_fmt, snap.usbState));
            btnToggleMode.setText(R.string.btn_enable_ps3);
            btnToggleMode.setBackground(Ui.box(this, Ui.GREEN, 0, 0, 12));
            btnToggleMode.setTextColor(0xFF041309);
        }

        // Idle countdown indicator inside hero card
        if (!snap.hasRoot || snap.autoShutdownMin <= 0 || "DISABLED".equals(snap.idleState)) {
            tvHeroIdle.setVisibility(View.GONE);
        } else if ("COUNTDOWN".equals(snap.idleState) && snap.idleRemaining >= 0) {
            int m = snap.idleRemaining / 60;
            int sec = snap.idleRemaining % 60;
            tvHeroIdle.setText(getString(R.string.idle_countdown_fmt, m, sec));
            tvHeroIdle.setTextColor(snap.idleRemaining <= 60 ? Ui.RED : Ui.AMBER);
            tvHeroIdle.setVisibility(View.VISIBLE);
        } else if ("POWERED".equals(snap.idleState)) {
            tvHeroIdle.setText(getString(R.string.idle_powered_fmt, snap.autoShutdownMin));
            tvHeroIdle.setTextColor(Ui.TEXT_DIM);
            tvHeroIdle.setVisibility(View.VISIBLE);
        } else {
            tvHeroIdle.setVisibility(View.GONE);
        }

        int cnt = snap.connectedCount();
        tvHeroCount.setText(getString(R.string.hero_count_fmt, cnt));
        tvHeroCount.setTextColor(cnt > 0 ? Ui.GREEN : Ui.TEXT_SEC);

        btnBtToggle.setText(snap.btEnabled ? R.string.bt_on : R.string.bt_off);
        btnBtToggle.setTextColor(snap.btEnabled ? Ui.BLUE : Ui.TEXT_SEC);
        btnBtToggle.setBackground(snap.btEnabled
                ? Ui.box(this, Ui.BLUE_BG, Ui.withAlpha(Ui.BLUE, 120), 1, 10)
                : Ui.box(this, Ui.SURFACE, Ui.BORDER, 1, 10));

        btnPing.setTextColor(snap.daemonAlive ? Ui.TEXT : Ui.TEXT_DIM);

        // Slots list (only rebuild if on Pads tab to save CPU during 20Hz Test polling)
        if (activeTab == TAB_PADS) {
            renderSlots(snap);
        }
        if (activeTab == TAB_TEST) {
            refreshTestView();
        }

        // Sync settings widgets
        suppressSwitchEvents = true;
        if (!seekingDeadzone) {
            sbDeadzone.setProgress(Math.max(0, Math.min(32, snap.deadzone / 250)));
            tvDzValue.setText(formatDz(snap.deadzone));
        }
        swGrab.setChecked(snap.grab);
        swVerbose.setChecked(snap.verbose);
        swAutoLaunch.setChecked(prefs.getBoolean(PREF_AUTO_PS3_ON_LAUNCH, true));
        swAutoStart.setChecked(snap.autoStart);
        suppressSwitchEvents = false;

        for (int i = 0; i < SHUTDOWN_OPTS.length; i++) {
            boolean sel = (SHUTDOWN_OPTS[i] == snap.autoShutdownMin);
            shutdownBtns[i].setBackground(sel
                    ? Ui.box(this, Ui.GREEN_BG, Ui.GREEN, 1, 8)
                    : Ui.box(this, Ui.SURFACE, Ui.BORDER, 1, 8));
            shutdownBtns[i].setTextColor(sel ? Ui.GREEN : Ui.TEXT_SEC);
        }
        btnHomeToggle.setText(snap.isDefaultHome ? R.string.home_self : R.string.home_stock);
        btnHomeToggle.setTextColor(snap.isDefaultHome ? Ui.GREEN : Ui.TEXT_SEC);
    }

    private void renderSlots(Models.BridgeSnapshot snap) {
        slotsContainer.removeAllViews();
        for (int i = 0; i < Models.MAX_SLOTS; i++) {
            Models.SlotInfo s = snap.slots[i];
            int color = Ui.PLAYER_COLORS[i];
            if (i > 0) slotsContainer.addView(Ui.vSpace(this, 8));

            if (!s.connected) {
                LinearLayout empty = new LinearLayout(this);
                empty.setOrientation(LinearLayout.HORIZONTAL);
                empty.setGravity(Gravity.CENTER_VERTICAL);
                empty.setBackground(Ui.box(this, Ui.CARD_MUTED, Ui.BORDER_SOFT, 1, 12));
                empty.setPadding(dp(12), dp(10), dp(12), dp(10));

                TextView badge = Ui.label(this, "P" + (i + 1), 12, Ui.TEXT_DIM, true);
                badge.setGravity(Gravity.CENTER);
                badge.setBackground(Ui.box(this, Ui.SURFACE, Ui.BORDER_SOFT, 1, 8));
                empty.addView(badge, new LinearLayout.LayoutParams(dp(34), dp(28)));
                empty.addView(Ui.hSpace(this, 10));

                String pinMac = !snap.pinnedUniq[i].isEmpty()
                        ? getString(R.string.slot_pinned_fmt, Models.reverseBtMac(snap.pinnedUniq[i]))
                        : getString(R.string.slot_empty);
                empty.addView(Ui.label(this, pinMac, 12, Ui.TEXT_DIM, false));
                slotsContainer.addView(empty);
                continue;
            }

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(Ui.box(this, Ui.CARD, Ui.withAlpha(color, 110), 1, 14));
            card.setPadding(dp(12), dp(11), dp(12), dp(11));

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);

            TextView badge = Ui.label(this, "P" + (i + 1), 13, 0xFF06100A, true);
            badge.setGravity(Gravity.CENTER);
            badge.setBackground(Ui.box(this, color, 0, 0, 9));
            row.addView(badge, new LinearLayout.LayoutParams(dp(38), dp(38)));
            row.addView(Ui.hSpace(this, 11));

            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);
            String nick = prefs.getString("nick_" + s.uniq, "");
            String title = nick.isEmpty() ? s.name : nick;

            LinearLayout nameRow = new LinearLayout(this);
            nameRow.setOrientation(LinearLayout.HORIZONTAL);
            nameRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView tvName = Ui.label(this, title, 14, Ui.TEXT, true);
            tvName.setSingleLine(true);
            tvName.setEllipsize(TextUtils.TruncateAt.END);
            nameRow.addView(tvName, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            String led = s.ledLabel();
            if (!led.isEmpty()) {
                TextView tvLed = Ui.label(this, led, 9, color, true);
                tvLed.setBackground(Ui.pill(this, Ui.withAlpha(color, 36), Ui.withAlpha(color, 130)));
                tvLed.setPadding(dp(6), dp(2), dp(6), dp(2));
                nameRow.addView(Ui.hSpace(this, 6));
                nameRow.addView(tvLed);
            }
            info.addView(nameRow);

            String meta = (s.macDisplay.isEmpty() ? s.evPath : s.macDisplay)
                    + (s.vidPid.isEmpty() ? "" : " · " + s.vidPid)
                    + (s.evPath.isEmpty() ? "" : " · " + s.evPath.replace("/dev/input/", ""));
            info.addView(Ui.label(this, meta, 11, Ui.TEXT_SEC, false));

            if (!s.uniq.isEmpty()) {
                info.setClickable(true);
                info.setOnClickListener(v -> showRenameDialog(s.uniq, title, s.name));
            }
            row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(Ui.hSpace(this, 6));

            // Reorder + Test buttons
            final int slotIdx = i;
            if (i > 0) {
                TextView up = Ui.actionBtn(this, "▲", Ui.SURFACE, Ui.BORDER, Ui.TEXT_SEC, 11, 6, 8, 8);
                up.setOnClickListener(v -> swapSlots(slotIdx, slotIdx - 1));
                row.addView(up);
                row.addView(Ui.hSpace(this, 4));
            }
            if (i < Models.MAX_SLOTS - 1) {
                TextView dn = Ui.actionBtn(this, "▼", Ui.SURFACE, Ui.BORDER, Ui.TEXT_SEC, 11, 6, 8, 8);
                dn.setOnClickListener(v -> swapSlots(slotIdx, slotIdx + 1));
                row.addView(dn);
                row.addView(Ui.hSpace(this, 4));
            }
            TextView btTest = Ui.actionBtn(this, getString(R.string.btn_test), Ui.withAlpha(color, 36), Ui.withAlpha(color, 130), color, 11, 6, 9, 8);
            btTest.setOnClickListener(v -> {
                testSlotIdx = slotIdx;
                selectTab(TAB_TEST);
            });
            row.addView(btTest);

            card.addView(row);

            String active = s.activeButtonsText();
            if (!active.isEmpty()) {
                card.addView(Ui.vSpace(this, 6));
                TextView tvAct = Ui.label(this, getString(R.string.slot_pressing_fmt, active), 11, color, true);
                card.addView(tvAct);
            }
            slotsContainer.addView(card);
        }
    }

    private void refreshTestView() {
        for (int i = 0; i < Models.MAX_SLOTS; i++) {
            boolean conn = lastSnap.slots[i].connected;
            boolean sel = (i == testSlotIdx);
            int col = Ui.PLAYER_COLORS[i];
            testSlotBtns[i].setText((conn ? "● " : "") + "P" + (i + 1));
            if (sel) {
                testSlotBtns[i].setBackground(Ui.box(this, Ui.withAlpha(col, 42), col, 1.5f, 10));
                testSlotBtns[i].setTextColor(col);
            } else {
                testSlotBtns[i].setBackground(Ui.box(this, Ui.CARD, Ui.BORDER, 1, 10));
                testSlotBtns[i].setTextColor(conn ? Ui.TEXT : Ui.TEXT_DIM);
            }
        }

        Models.SlotInfo s;
        if (lastSnap.daemonAlive) {
            localTestActive = false;
            s = lastSnap.slots[testSlotIdx];
            if (s.connected) {
                tvTestBanner.setText(getString(R.string.test_banner_ps3_fmt, testSlotIdx + 1));
                tvTestBanner.setTextColor(Ui.GREEN);
            } else {
                tvTestBanner.setText(getString(R.string.test_banner_empty_fmt, testSlotIdx + 1));
                tvTestBanner.setTextColor(Ui.TEXT_SEC);
            }
        } else {
            Models.SlotInfo snapSlot = lastSnap.slots[testSlotIdx];
            if (localTestActive) {
                s = localTestSlot;
                s.connected = true;
            } else {
                s = snapSlot;
            }
            tvTestBanner.setText(R.string.test_banner_adb);
            tvTestBanner.setTextColor(Ui.BLUE);
        }

        gamepadView.update(s, Ui.PLAYER_COLORS[testSlotIdx], lastSnap.deadzone);
        tvTestAxes.setText(String.format(Locale.US,
                "LX:%6d  LY:%6d  RX:%6d  RY:%6d\nLT:%3d/255  RT:%3d/255  HAT:(%d,%d)",
                s.lx, s.ly, s.rx, s.ry, s.tl, s.tr, s.hatX, s.hatY));
        String hint = Models.keyCodeHint(s.lastKey, getString(R.string.key_unmapped));
        String state = (s.lastKey != 0) ? getString(s.lastKeyVal != 0 ? R.string.key_down : R.string.key_up) : "";
        tvTestRawKey.setText(getString(R.string.test_raw_key_fmt, hint, state));
    }

    /* ---------- Actions ---------- */

    private void toggleUsbMode() {
        setUsbMode(!(lastSnap.isPs3UsbMode() && lastSnap.daemonAlive));
    }

    private void setUsbMode(boolean wantPs3) {
        if (!lastSnap.hasRoot) {
            toast(getString(R.string.toast_root_needed));
            return;
        }
        if (busySwitching) return;
        sessionAutoStartHandled = true;
        busySwitching = true;
        btnToggleMode.setTag(wantPs3);
        int dz = lastSnap.deadzone;
        boolean grab = lastSnap.grab;
        boolean verbose = lastSnap.verbose;
        int sdMin = lastSnap.autoShutdownMin;

        applySnapshot(lastSnap);
        ioHandler.post(() -> {
            if (wantPs3) {
                repo.installFromAssets(this, false);
                repo.enablePs3Mode(dz, grab, verbose, sdMin);
            } else {
                repo.enableAdbMode();
            }
        });
        mainHandler.postDelayed(() -> {
            if (busySwitching) {
                busySwitching = false;
                triggerPollNow();
            }
        }, 4500);
        triggerPollNow();
    }

    private void swapSlots(int a, int b) {
        String[] uniqs = new String[Models.MAX_SLOTS];
        for (int i = 0; i < Models.MAX_SLOTS; i++) {
            uniqs[i] = !lastSnap.slots[i].uniq.isEmpty() ? lastSnap.slots[i].uniq : lastSnap.pinnedUniq[i];
        }
        String tmp = uniqs[a];
        uniqs[a] = uniqs[b];
        uniqs[b] = tmp;
        ioHandler.post(() -> {
            repo.saveSlotOrder(uniqs);
            mainHandler.postDelayed(this::triggerPollNow, 250);
        });
        toast(getString(R.string.toast_swapped_fmt, a + 1, b + 1));
    }

    private void showRenameDialog(String uniq, String current, String fallback) {
        EditText et = new EditText(this);
        et.setText(current);
        et.setHint(fallback);
        et.setTextColor(Ui.TEXT);
        et.setHintTextColor(Ui.TEXT_DIM);
        et.setSingleLine(true);
        et.setSelection(et.getText().length());
        FrameLayout wrap = new FrameLayout(this);
        wrap.setPadding(dp(20), dp(12), dp(20), dp(4));
        wrap.addView(et);
        new AlertDialog.Builder(this)
                .setTitle(R.string.dlg_rename_title)
                .setView(wrap)
                .setPositiveButton(R.string.btn_save, (d, w) -> {
                    String val = et.getText().toString().trim();
                    prefs.edit().putString("nick_" + uniq, val).apply();
                    renderSlots(lastSnap);
                })
                .setNeutralButton(R.string.btn_default, (d, w) -> {
                    prefs.edit().remove("nick_" + uniq).apply();
                    renderSlots(lastSnap);
                })
                .setNegativeButton(R.string.btn_cancel, null)
                .show();
    }

    private void showGuideDialog() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.dlg_guide_title)
                .setMessage(R.string.dlg_guide_body)
                .setPositiveButton(R.string.btn_close, null)
                .show();
    }

    private void refreshLog() {
        final String empty = getString(R.string.log_empty);
        ioHandler.post(() -> {
            String txt = repo.readLog(60, empty);
            mainHandler.post(() -> tvLog.setText(txt));
        });
    }

    /* ---------- ADB-mode local input preview on Test tab ---------- */

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (activeTab == TAB_TEST && !lastSnap.daemonAlive && isGamepadEvent(event)) {
            int sc = event.getScanCode();
            boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
            localTestActive = true;
            localTestSlot.lastKey = sc;
            localTestSlot.lastKeyVal = down ? 1 : 0;
            applyScanCode(localTestSlot, sc, down);
            refreshTestView();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent ev) {
        if (activeTab == TAB_TEST && !lastSnap.daemonAlive
                && (ev.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) {
            localTestActive = true;
            localTestSlot.lx = Math.round(ev.getAxisValue(MotionEvent.AXIS_X) * 32767f);
            localTestSlot.ly = Math.round(-ev.getAxisValue(MotionEvent.AXIS_Y) * 32767f);
            float rx = ev.getAxisValue(MotionEvent.AXIS_Z);
            float ry = ev.getAxisValue(MotionEvent.AXIS_RZ);
            if (rx == 0f && ev.getAxisValue(MotionEvent.AXIS_RX) != 0f) rx = ev.getAxisValue(MotionEvent.AXIS_RX);
            if (ry == 0f && ev.getAxisValue(MotionEvent.AXIS_RY) != 0f) ry = ev.getAxisValue(MotionEvent.AXIS_RY);
            localTestSlot.rx = Math.round(rx * 32767f);
            localTestSlot.ry = Math.round(-ry * 32767f);
            float lt = Math.max(ev.getAxisValue(MotionEvent.AXIS_BRAKE), ev.getAxisValue(MotionEvent.AXIS_LTRIGGER));
            float rt = Math.max(ev.getAxisValue(MotionEvent.AXIS_GAS), ev.getAxisValue(MotionEvent.AXIS_RTRIGGER));
            localTestSlot.tl = Math.max(0, Math.min(255, Math.round(lt * 255f)));
            localTestSlot.tr = Math.max(0, Math.min(255, Math.round(rt * 255f)));
            float hx = ev.getAxisValue(MotionEvent.AXIS_HAT_X);
            float hy = ev.getAxisValue(MotionEvent.AXIS_HAT_Y);
            localTestSlot.hatX = hx < -0.5f ? -1 : (hx > 0.5f ? 1 : 0);
            localTestSlot.hatY = hy < -0.5f ? -1 : (hy > 0.5f ? 1 : 0);
            localTestSlot.btn0 = (localTestSlot.btn0 & 0xF0)
                    | (localTestSlot.hatY < 0 ? 0x01 : 0)
                    | (localTestSlot.hatY > 0 ? 0x02 : 0)
                    | (localTestSlot.hatX < 0 ? 0x04 : 0)
                    | (localTestSlot.hatX > 0 ? 0x08 : 0);
            refreshTestView();
            return true;
        }
        return super.dispatchGenericMotionEvent(ev);
    }

    private static boolean isGamepadEvent(KeyEvent ev) {
        int src = ev.getSource();
        int sc = ev.getScanCode();
        if (sc >= 304 && sc <= 318) return true;
        InputDevice dev = ev.getDevice();
        if (dev != null && dev.isExternal()) {
            if ((src & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD) return true;
            if ((src & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) return true;
            if (sc == 158 || sc == 172) return true;
        }
        return false;
    }

    private static void setBit(Models.SlotInfo s, boolean isB1, int mask, boolean on) {
        if (isB1) s.btn1 = on ? (s.btn1 | mask) : (s.btn1 & ~mask);
        else s.btn0 = on ? (s.btn0 | mask) : (s.btn0 & ~mask);
    }

    private static void applyScanCode(Models.SlotInfo s, int sc, boolean on) {
        switch (sc) {
            case 304: setBit(s, true, 0x10, on); break;
            case 305: setBit(s, true, 0x20, on); break;
            case 307: setBit(s, true, 0x40, on); break;
            case 308: setBit(s, true, 0x80, on); break;
            case 310: setBit(s, true, 0x01, on); break;
            case 311: setBit(s, true, 0x02, on); break;
            case 172:
            case 316: setBit(s, true, 0x04, on); break;
            case 158:
            case 314: setBit(s, false, 0x20, on); break;
            case 315: setBit(s, false, 0x10, on); break;
            case 317: setBit(s, false, 0x40, on); break;
            case 318: setBit(s, false, 0x80, on); break;
            default: break;
        }
    }

    /* ---------- Helpers ---------- */

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (activeTab != TAB_PADS) {
            selectTab(TAB_PADS);
            return;
        }
        if (!lastSnap.isDefaultHome) {
            super.onBackPressed();
        }
    }

    private void safeStart(Intent it) {
        try {
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
        } catch (Throwable t) {
            toast(getString(R.string.toast_open_app_err));
        }
    }

    private void confirmPower(String msg, Runnable action) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.dlg_confirm_title)
                .setMessage(msg)
                .setPositiveButton(R.string.btn_confirm, (d, w) -> action.run())
                .setNegativeButton(R.string.btn_cancel, null)
                .show();
    }

    private static String formatDz(int dz) {
        return String.format(Locale.US, "%d (%d%%)", dz, Math.round(dz * 100f / 32768f));
    }

    private int dp(float v) {
        return Ui.dp(this, v);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
