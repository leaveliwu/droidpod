package me.hyunseob.droidpod;

import static me.hyunseob.droidpod.MainUi.DONE;
import static me.hyunseob.droidpod.MainUi.TAB_HOME;
import static me.hyunseob.droidpod.MainUi.TAB_SETTINGS;
import static me.hyunseob.droidpod.MainUi.TODO;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import android.util.DisplayMetrics;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.json.JSONObject;

public class MainActivity extends Activity {
    // Palette tokens shared with tsfunnel/authorize.go (Canon utility standard).
    private static final int BG = 0xFF141619;
    private static final int SURFACE = 0xFF1C2026;
    private static final int SURFACE_ALT = 0xFF1E2227;
    private static final int STROKE = 0xFF2A3038;
    private static final int BUTTON = 0xFF262C34;
    private static final int BUTTON_STROKE = 0xFF353D47;
    private static final int TEXT = 0xFFF1F3F5;
    private static final int TEXT_DIM = 0xFF9AA4B0;
    private static final int HINT = 0xFF8B96A3;

    private static final int GREEN = 0xFF3FB950;
    private static final int GREEN_TEXT = 0xFF56D364;
    private static final int GREEN_PRIMARY = 0xFF1F7A31;
    private static final int GREEN_SURFACE = 0xFF16281E;
    private static final int GREEN_STROKE = 0xFF274835;

    private static final int AMBER = 0xFFD29922;
    private static final int AMBER_TEXT = 0xFFF0B072;
    private static final int AMBER_SURFACE = 0xFF292014;
    private static final int AMBER_STROKE = 0xFF543D1D;

    private static final int BLUE = 0xFF6CB6FF;
    private static final int RED = 0xFFF87171;
    private static final int GRAY = 0xFF8B949E;

    /** Caps content width on tablets and landscape screens so cards and labels stay balanced. */
    private static final int MAX_CONTENT_DP = 600;

    private static final int REQ_NOTIFICATIONS = 1001;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private int refreshTick;
    private final Runnable refresher = new Runnable() {
        @Override
        public void run() {
            // The client count lives in tsfunnel; ask for it every few seconds.
            if (refreshTick++ % 3 == 0) ControlClient.pollControl(MainActivity.this);
            if (wadbTick++ % 3 == 1) pollWadbStatus();
            refreshPermissionStatuses();
            updateUi();
            handler.postDelayed(this, 1000);
        }
    };

    private int activeTab = TAB_HOME;
    private boolean checksExpanded = false;
    private int manualSetupStep = -1;
    private OnBackInvokedCallback backCallback;
    private boolean backCallbackRegistered = false;

    // Navigation & top-level containers
    private ScrollView scroll;
    private LinearLayout contentColumn;
    private int keyboardHeight;
    private TextView tabHomeBtn;
    private TextView tabSettingsBtn;
    private LinearLayout setupContainer;
    private LinearLayout homeContainer;
    private LinearLayout settingsContainer;

    // First-run Setup views
    private TextView setupProgressText;
    private View setupRestrictedBox;
    private SetupStep[] setupSteps;
    private TextView tailnetSwitchHint;

    // Home views
    private LinearLayout statusBanner;
    private View statusDot;
    private ProgressBar statusSpinner;
    private TextView statusTitle;
    private TextView statusDetail;
    private Button statusActionBtn;
    private LinearLayout warningBanner;
    private TextView warningText;
    private Button warningActionBtn;
    private TextView codeText;
    private TextView copyCodeLink;
    private TextView regenCodeLink;
    private LinearLayout pairingLockBox;
    private TextView pairingLockText;
    private TextView pairingUnlockLink;
    private TextView urlText;
    private TextView connectionNames;
    private TextView copyUrlLink;
    private TextView shareUrlLink;
    private LinearLayout agentGuide;
    private TextView agentHint;
    private Button setupPromptButton;
    private Button firstPromptButton;
    private TextView clientsText;
    private Button revokeButton;
    private LinearLayout clientsListBox;
    private String lastClientsSignature = "";
    private final Set<String> revokingClientIds = new HashSet<>();
    private Switch guardSwitch;
    private Switch overlaySwitch;

    // Settings views
    private TextView modeFunnelSeg;
    private TextView modeTailnetSeg;
    private EditText hostInput;
    /** The confirmation for settings that arrived by intent, while it is showing. */
    private AlertDialog pendingSetupDialog;
    private TextView webhookBadge;
    private EditText webhookUrlInput;
    private EditText webhookSecretInput;
    private EditText webhookPackagesInput;
    private Button webhookTestButton;
    private TextView webhookStatus;
    private boolean webhookTesting;
    private TextView checksSummaryText;
    private LinearLayout checksListBox;
    private View settingsRestrictedBox;
    private SetupStep[] settingsSteps;

    // Background screen (wireless debugging) card views and state.
    private Switch wadbSwitch;
    private TextView wadbStatusText;
    private TextView wadbDetailText;
    private EditText wadbPairInput;
    private Button wadbPairButton;
    private Button wadbShellButton;
    private Button wadbForgetButton;
    private Button bgTestButton;
    private Button bgStopButton;
    private final Button[] bgModeButtons = new Button[3];
    private TextView bgModeDesc;
    private TextView shizukuStatusText;
    private Button shizukuOpenButton;
    private Button shizukuAuthButton;
    private String lastShellBackend = "";
    private String lastShizukuState = "";
    private int wadbTick;
    private boolean wadbPollBusy;
    private boolean wadbToggleBusy;
    private boolean wadbSwitchSyncing;
    // Permissions card status lines, keyed by permission id.
    private final java.util.Map<String, TextView> permStatusTexts = new java.util.HashMap<>();
    private TextView permDetailText;
    private String lastWadbStatus = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setBackgroundDrawable(new ColorDrawable(BG));
        // The recents thumbnail would show the pairing code to anything that
        // can capture the screen while the app switcher is open.
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false);

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        contentColumn = new LinearLayout(this);
        contentColumn.setOrientation(LinearLayout.VERTICAL);
        root.addView(contentColumn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // targetSdk 35+ draws edge to edge. Pad the ScrollView for top/side bars
        // and extend bottom padding for gesture bar & IME keyboard.
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            int l, t, r, b;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets i = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                l = i.left;
                t = i.top;
                r = i.right;
                b = i.bottom;
            } else {
                l = insets.getSystemWindowInsetLeft();
                t = insets.getSystemWindowInsetTop();
                r = insets.getSystemWindowInsetRight();
                b = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(l, t, r, 0);
            root.setPadding(dp(20), dp(16), dp(20), dp(32) + b);
            keyboardHeight = Build.VERSION.SDK_INT >= 30
                    ? insets.getInsets(WindowInsets.Type.ime()).bottom : (b > dp(160) ? b : 0);
            applyContentMaxWidth(root);
            revealFocusedField();
            return insets;
        });
        root.setPadding(dp(20), dp(16), dp(20), dp(32));
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if ((r - l) != (or - ol)) applyContentMaxWidth(root);
        });

        contentColumn.addView(buildTopBar());

        setupContainer = buildSetupView();
        homeContainer = buildHomeView();
        settingsContainer = buildSettingsView();

        contentColumn.addView(setupContainer, topMargin(18));
        contentColumn.addView(homeContainer, topMargin(18));
        contentColumn.addView(settingsContainer, topMargin(18));

        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = () -> selectTab(TAB_HOME);
        }

        setContentView(scroll);
        handleIncomingIntent(getIntent());
        BridgeService.ensureStarted(this);
        updateUi();
    }

    @Override
    protected void onDestroy() {
        if (pendingSetupDialog != null) pendingSetupDialog.dismiss();
        super.onDestroy();
        syncBackCallback(false);
    }

    private void syncBackCallback(boolean intercept) {
        if (Build.VERSION.SDK_INT < 33 || backCallback == null) return;
        if (intercept && !backCallbackRegistered) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
            backCallbackRegistered = true;
        } else if (!intercept && backCallbackRegistered) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
            backCallbackRegistered = false;
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (activeTab == TAB_SETTINGS) {
            selectTab(TAB_HOME);
            return;
        }
        super.onBackPressed();
    }

    // ---- Top bar ----------------------------------------------------------

    private View buildTopBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setMinimumHeight(dp(48));

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.mipmap.ic_launcher);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(30), dp(30));
        ilp.rightMargin = dp(10);
        bar.addView(icon, ilp);

        TextView title = text("DroidPod", 20, TEXT, true);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setPadding(dp(3), dp(3), dp(3), dp(3));
        GradientDrawable segBg = new GradientDrawable();
        segBg.setCornerRadius(dp(10));
        segBg.setColor(SURFACE_ALT);
        segBg.setStroke(dp(1), STROKE);
        seg.setBackground(segBg);

        tabHomeBtn = segTab("Home");
        tabHomeBtn.setOnClickListener(v -> selectTab(TAB_HOME));
        tabSettingsBtn = segTab("Settings");
        tabSettingsBtn.setOnClickListener(v -> selectTab(TAB_SETTINGS));

        seg.addView(tabHomeBtn);
        LinearLayout.LayoutParams slp = wrap();
        slp.leftMargin = dp(2);
        seg.addView(tabSettingsBtn, slp);
        bar.addView(seg, wrap());
        return bar;
    }

    private TextView segTab(String label) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(13);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(38));
        t.setPadding(dp(14), dp(8), dp(14), dp(8));
        return t;
    }

    private void selectTab(int tab) {
        if (activeTab == tab) return;
        activeTab = tab;
        syncBackCallback(activeTab == TAB_SETTINGS);
        scroll.scrollTo(0, 0);
        updateUi();
    }

    // ---- First-Run Setup View --------------------------------------------

    private LinearLayout buildSetupView() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(text("Finish setup", 18, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        setupProgressText = text("", 13, TEXT_DIM, true);
        header.addView(setupProgressText, wrap());
        container.addView(header);

        TextView intro = text("Complete these steps once to turn this phone into a standalone MCP server.",
                13, TEXT_DIM, false);
        intro.setLineSpacing(dp(2), 1f);
        container.addView(intro, topMargin(4));

        setupRestrictedBox = buildRestrictedHint();
        container.addView(setupRestrictedBox, topMargin(14));

        String[] titles = {
            "Allow notifications",
            "Enable Accessibility service",
            "Enable Notification access",
            "Disable battery optimization",
            "Connect Tailscale & Funnel"
        };
        setupSteps = new SetupStep[titles.length];
        for (int i = 0; i < titles.length; i++) {
            final int idx = i;
            setupSteps[i] = new SetupStep(i + 1, titles[i], () -> {
                manualSetupStep = (manualSetupStep == idx) ? -1 : idx;
                updateUi();
            });
            container.addView(setupSteps[i].view, topMargin(10));
        }

        tailnetSwitchHint = text("Want private tailnet-only access instead of Public Funnel? Switch mode in Settings →",
                12, BLUE, true);
        tailnetSwitchHint.setPadding(dp(16), dp(12), dp(16), dp(12));
        tailnetSwitchHint.setMinHeight(dp(48));
        tailnetSwitchHint.setGravity(Gravity.CENTER_VERTICAL);
        tailnetSwitchHint.setOnClickListener(v -> selectTab(TAB_SETTINGS));
        container.addView(tailnetSwitchHint, topMargin(6));

        return container;
    }

    private void applyContentMaxWidth(View parent) {
        int available = parent.getWidth() - parent.getPaddingLeft() - parent.getPaddingRight();
        if (available <= 0) {
            available = getResources().getDisplayMetrics().widthPixels - dp(40);
        }
        int target = Math.min(available, dp(MAX_CONTENT_DP));
        ViewGroup.LayoutParams lp = contentColumn.getLayoutParams();
        if (lp != null && lp.width != target) {
            lp.width = target;
            contentColumn.setLayoutParams(lp);
        }
    }

    // ---- Home View (Live / Paused Dashboard) -----------------------------

    private LinearLayout buildHomeView() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);

        // 1) Status Hero Banner
        statusBanner = new LinearLayout(this);
        statusBanner.setOrientation(LinearLayout.HORIZONTAL);
        statusBanner.setGravity(Gravity.CENTER_VERTICAL);
        statusBanner.setPadding(dp(18), dp(16), dp(18), dp(16));

        LinearLayout statusCol = new LinearLayout(this);
        statusCol.setOrientation(LinearLayout.VERTICAL);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        statusDot = new View(this);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(GREEN_TEXT);
        statusDot.setBackground(dotBg);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dlp.rightMargin = dp(8);
        titleRow.addView(statusDot, dlp);

        statusSpinner = makeSpinner(GREEN_TEXT);
        LinearLayout.LayoutParams splp = new LinearLayout.LayoutParams(dp(15), dp(15));
        splp.rightMargin = dp(8);
        statusSpinner.setVisibility(View.GONE);
        titleRow.addView(statusSpinner, splp);

        statusTitle = text("", 16, GREEN_TEXT, true);
        titleRow.addView(statusTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        statusDetail = text("", 13, TEXT_DIM, false);
        statusDetail.setLineSpacing(dp(2), 1f);
        statusCol.addView(titleRow);
        statusCol.addView(statusDetail, topMargin(3));

        statusActionBtn = button("Pause", false);
        statusBanner.addView(statusCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams alp = wrap();
        alp.leftMargin = dp(12);
        statusBanner.addView(statusActionBtn, alp);
        container.addView(statusBanner);

        // 2) Inline Warning Banner (shown only if a permission/service drops after setup)
        warningBanner = new LinearLayout(this);
        warningBanner.setOrientation(LinearLayout.HORIZONTAL);
        warningBanner.setGravity(Gravity.CENTER_VERTICAL);
        warningBanner.setPadding(dp(16), dp(12), dp(14), dp(12));
        GradientDrawable wbg = new GradientDrawable();
        wbg.setCornerRadius(dp(12));
        wbg.setColor(AMBER_SURFACE);
        wbg.setStroke(dp(1), AMBER_STROKE);
        warningBanner.setBackground(wbg);

        warningText = text("", 13, AMBER_TEXT, true);
        warningText.setLineSpacing(dp(2), 1f);
        warningActionBtn = button("Fix", false);
        warningActionBtn.setOnClickListener(v -> {
            checksExpanded = true;
            selectTab(TAB_SETTINGS);
        });
        warningBanner.addView(warningText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams flp = wrap();
        flp.leftMargin = dp(10);
        warningBanner.addView(warningActionBtn, flp);
        container.addView(warningBanner, topMargin(12));

        // 3) Connect Card (Pairing Code + MCP URL)
        LinearLayout connectCard = card();

        LinearLayout codeHeader = new LinearLayout(this);
        codeHeader.setGravity(Gravity.CENTER_VERTICAL);
        codeHeader.addView(text("Pairing code", 13, TEXT_DIM, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        copyCodeLink = inlineAction("Copy", BLUE, false);
        copyCodeLink.setOnClickListener(v -> copy("Pairing code", Prefs.getPairingCode(this), true));
        regenCodeLink = inlineAction("New", BLUE, true);
        regenCodeLink.setOnClickListener(v -> {
            Prefs.rotatePairingCode(this);
            updateUi();
            Toast.makeText(this, "New pairing code. Existing clients stay connected.", Toast.LENGTH_SHORT).show();
        });
        codeHeader.addView(copyCodeLink, wrap());
        codeHeader.addView(regenCodeLink, wrap());
        connectCard.addView(codeHeader);

        codeText = text("", 32, TEXT, false);
        codeText.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        codeText.setLetterSpacing(0.06f);
        // Keeps the code out of accessibility trees that skip unimportant views;
        // PhoneAccessibilityService.ownSafe also redacts it as a second layer.
        codeText.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        connectCard.addView(codeText, topMargin(2));

        TextView codeHint = text("Enter this code on the browser consent page when connecting a new client.",
                12, TEXT_DIM, false);
        codeHint.setLineSpacing(dp(2), 1f);
        connectCard.addView(codeHint, topMargin(6));

        // Shown only while wrong codes have locked pairing. Anyone who can
        // reach the consent page can cause the lock; only this button lifts it.
        pairingLockBox = new LinearLayout(this);
        pairingLockBox.setGravity(Gravity.CENTER_VERTICAL);
        pairingLockText = text("", 12, AMBER_TEXT, true);
        pairingLockText.setLineSpacing(dp(2), 1f);
        pairingLockBox.addView(pairingLockText,
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        pairingUnlockLink = inlineAction("Unlock", BLUE, true);
        pairingUnlockLink.setOnClickListener(v -> unlockPairing());
        pairingLockBox.addView(pairingUnlockLink, wrap());
        pairingLockBox.setVisibility(View.GONE);
        connectCard.addView(pairingLockBox, topMargin(6));

        addDivider(connectCard, 16);

        LinearLayout urlHeader = new LinearLayout(this);
        urlHeader.setGravity(Gravity.CENTER_VERTICAL);
        urlHeader.addView(text("MCP URL", 13, TEXT_DIM, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        copyUrlLink = inlineAction("Copy", BLUE, false);
        copyUrlLink.setOnClickListener(v -> copy("MCP URL", BridgeState.get().mcpUrl, false));
        shareUrlLink = inlineAction("Share", BLUE, true);
        shareUrlLink.setOnClickListener(v -> {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_TEXT, BridgeState.get().mcpUrl);
            startActivity(Intent.createChooser(send, "Share MCP URL"));
        });
        urlHeader.addView(copyUrlLink, wrap());
        urlHeader.addView(shareUrlLink, wrap());
        connectCard.addView(urlHeader, topMargin(10));

        connectionNames = text("", 15, TEXT, false);
        connectionNames.setTypeface(Typeface.MONOSPACE);
        connectionNames.setLineSpacing(dp(4), 1f);
        connectCard.addView(connectionNames, topMargin(6));

        urlText = text("", 13, TEXT, false);
        urlText.setTypeface(Typeface.MONOSPACE);
        urlText.setTextIsSelectable(true);
        urlText.setLineSpacing(dp(2), 1f);
        connectCard.addView(urlText, topMargin(2));

        agentGuide = new LinearLayout(this);
        agentGuide.setOrientation(LinearLayout.VERTICAL);
        addDivider(agentGuide, 16);
        agentHint = text("", 13, TEXT_DIM, false);
        agentHint.setLineSpacing(dp(2), 1f);
        agentGuide.addView(agentHint, topMargin(12));
        firstPromptButton = button("复制第一条提示词", true);
        setupPromptButton = button("复制给 agent 的提示词", false);
        agentGuide.addView(firstPromptButton, topMargin(10));
        agentGuide.addView(setupPromptButton, topMargin(10));
        connectCard.addView(agentGuide);
        container.addView(connectCard, topMargin(14));

        // 4) Access & Protection Card
        LinearLayout accessCard = card();
        accessCard.addView(text("Access & Protection", 16, TEXT, true));

        clientsText = text("", 13, TEXT_DIM, false);
        clientsText.setLineSpacing(dp(2), 1f);
        revokeButton = dangerButton("Revoke All");
        revokeButton.setOnClickListener(v -> confirmRevokeAll());
        accessCard.addView(settingRow("Connected clients", clientsText, revokeButton), topMargin(14));

        clientsListBox = new LinearLayout(this);
        clientsListBox.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable clBg = new GradientDrawable();
        clBg.setCornerRadius(dp(10));
        clBg.setColor(BG);
        clBg.setStroke(dp(1), STROKE);
        clientsListBox.setBackground(clBg);
        clientsListBox.setVisibility(View.GONE);
        accessCard.addView(clientsListBox, topMargin(12));

        addDivider(accessCard, 14);

        TextView guardDesc = text("Blocks banking, 2FA authenticators, password managers, and wallets",
                12, TEXT_DIM, false);
        guardDesc.setLineSpacing(dp(2), 1f);
        guardSwitch = new Switch(this);
        int[][] states = {{android.R.attr.state_checked}, {}};
        guardSwitch.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        guardSwitch.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        guardSwitch.setMinHeight(dp(48));
        guardSwitch.setChecked(Prefs.sensitiveGuardEnabled(this));
        guardSwitch.setOnCheckedChangeListener((v, on) -> {
            Prefs.setSensitiveGuard(this, on);
            Toast.makeText(this, on ? "Sensitive apps are protected."
                    : "Sensitive apps are no longer protected.", Toast.LENGTH_SHORT).show();
        });
        guardSwitch.setContentDescription("Protect sensitive apps");
        accessCard.addView(settingRow("Protect sensitive apps", guardDesc, guardSwitch), topMargin(14));

        addDivider(accessCard, 14);

        TextView overlayDesc = text("Shows a glowing screen border, a status label, and a cursor that glides to "
                        + "each tap and swipe while an agent is in control. Inputs wait up to 0.3 s for the cursor.",
                12, TEXT_DIM, false);
        overlayDesc.setLineSpacing(dp(2), 1f);
        overlaySwitch = new Switch(this);
        overlaySwitch.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        overlaySwitch.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        overlaySwitch.setMinHeight(dp(48));
        overlaySwitch.setChecked(Prefs.showOverlayEnabled(this));
        overlaySwitch.setOnCheckedChangeListener((v, on) -> {
            Prefs.setShowOverlay(this, on);
            Toast.makeText(this, on ? "Control indicator enabled."
                    : "Control indicator hidden.", Toast.LENGTH_SHORT).show();
        });
        overlaySwitch.setContentDescription("Control indicator");
        accessCard.addView(settingRow("Control indicator", overlayDesc, overlaySwitch), topMargin(14));

        container.addView(accessCard, topMargin(14));
        return container;
    }

    // ---- Settings View ---------------------------------------------------

    private LinearLayout buildSettingsView() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);

        // 1) Network & Hostname Card
        LinearLayout netCard = card();
        netCard.addView(text("Network", 16, TEXT, true));

        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        modeRow.setPadding(dp(3), dp(3), dp(3), dp(3));
        GradientDrawable mbg = new GradientDrawable();
        mbg.setCornerRadius(dp(10));
        mbg.setColor(BG);
        mbg.setStroke(dp(1), STROKE);
        modeRow.setBackground(mbg);

        modeFunnelSeg = modeSegment("Public Funnel");
        modeFunnelSeg.setOnClickListener(v -> switchMode(Prefs.MODE_FUNNEL));
        modeTailnetSeg = modeSegment("Tailnet Only");
        modeTailnetSeg.setOnClickListener(v -> switchMode(Prefs.MODE_TAILNET));
        modeRow.addView(modeFunnelSeg, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        mlp.leftMargin = dp(4);
        modeRow.addView(modeTailnetSeg, mlp);
        netCard.addView(modeRow, topMargin(12));

        TextView modeHint = text("Public Funnel: for Claude, ChatGPT, Meta Muse · "
                + "Tailnet Only: private to your Tailscale devices", 12, TEXT_DIM, false);
        modeHint.setLineSpacing(dp(2), 1f);
        netCard.addView(modeHint, topMargin(8));

        addDivider(netCard, 16);
        netCard.addView(text("Tailscale hostname", 13, TEXT_DIM, true), topMargin(14));

        SharedPreferences sp = getSharedPreferences(Prefs.PREFS, MODE_PRIVATE);
        hostInput = field(sp.getString(Prefs.KEY_HOSTNAME, Prefs.DEFAULT_HOSTNAME), "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        Button saveHost = button("Save & Restart", false);
        saveHost.setOnClickListener(v -> saveHostname());

        LinearLayout hostRow = new LinearLayout(this);
        hostRow.setGravity(Gravity.CENTER_VERTICAL);
        hostRow.addView(hostInput, new LinearLayout.LayoutParams(0, dp(48), 1f));
        LinearLayout.LayoutParams hlp = wrap();
        hlp.leftMargin = dp(8);
        hostRow.addView(saveHost, hlp);
        netCard.addView(hostRow, topMargin(8));
        container.addView(netCard);

        // 2) Notification Webhook Card
        LinearLayout hookCard = card();
        LinearLayout hookHeader = new LinearLayout(this);
        hookHeader.setGravity(Gravity.CENTER_VERTICAL);
        hookHeader.addView(text("Notification webhook", 16, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        webhookBadge = text("", 12, TEXT_DIM, true);
        hookHeader.addView(webhookBadge, wrap());
        hookCard.addView(hookHeader);

        TextView hookDesc = text("Pushes each new notification as JSON to a public or tailnet endpoint.",
                12, TEXT_DIM, false);
        hookDesc.setLineSpacing(dp(2), 1f);
        hookCard.addView(hookDesc, topMargin(4));

        hookCard.addView(text("Webhook URL", 13, TEXT_DIM, true), topMargin(14));
        // Visible-password keeps the URL readable here while PhoneAccessibilityService
        // treats it as a password field and never reads it back to remote clients.
        webhookUrlInput = field(Prefs.webhookUrl(this), "https://example.com/hook",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        hookCard.addView(webhookUrlInput, fieldParams());

        hookCard.addView(text("Signing secret (optional)", 13, TEXT_DIM, true), topMargin(12));
        webhookSecretInput = field(Prefs.webhookSecret(this), "Signs each delivery with HMAC-SHA256",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        hookCard.addView(webhookSecretInput, fieldParams());

        hookCard.addView(text("Apps filter (optional)", 13, TEXT_DIM, true), topMargin(12));
        webhookPackagesInput = field(Prefs.webhookPackages(this), "com.whatsapp, com.kakao.talk",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        hookCard.addView(webhookPackagesInput, fieldParams());
        hookCard.addView(text("Leave blank to send every app allowed by Sensitive App Guard.", 12, TEXT_DIM, false),
                topMargin(6));

        Button saveHook = button("Save", false);
        saveHook.setOnClickListener(v -> saveWebhook(true));
        webhookTestButton = button("Send Test", false);
        webhookTestButton.setOnClickListener(v -> sendTestWebhook());
        hookCard.addView(buttonRow(saveHook, webhookTestButton), topMargin(14));

        webhookStatus = text("", 12, TEXT_DIM, false);
        webhookStatus.setLineSpacing(dp(2), 1f);
        hookCard.addView(webhookStatus, topMargin(10));
        container.addView(hookCard, topMargin(14));

        // 3) System Checks Card (collapsible)
        LinearLayout checksCard = card();
        LinearLayout checksHeader = new LinearLayout(this);
        checksHeader.setGravity(Gravity.CENTER_VERTICAL);
        checksHeader.setMinimumHeight(dp(44));
        checksHeader.addView(text("System checks", 16, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        checksSummaryText = text("", 13, GREEN_TEXT, true);
        checksHeader.addView(checksSummaryText, wrap());
        checksHeader.setOnClickListener(v -> {
            checksExpanded = !checksExpanded;
            updateUi();
        });
        checksCard.addView(checksHeader);

        checksListBox = new LinearLayout(this);
        checksListBox.setOrientation(LinearLayout.VERTICAL);

        settingsRestrictedBox = buildRestrictedHint();
        checksListBox.addView(settingsRestrictedBox, topMargin(12));

        String[] titles = {
            "Notifications",
            "Accessibility service",
            "Notification access",
            "Battery optimization",
            "Tailscale & Funnel"
        };
        settingsSteps = new SetupStep[titles.length];
        for (int i = 0; i < titles.length; i++) {
            settingsSteps[i] = new SetupStep(i + 1, titles[i], null);
            checksListBox.addView(settingsSteps[i].view, topMargin(10));
        }
        checksCard.addView(checksListBox);
        container.addView(checksCard, topMargin(14));

        // Spike card (virtual-display-spike branch): can this app launch a
        // third-party app onto a virtual display it created? See SPIKE.md.
        LinearLayout spikeCard = card();
        spikeCard.addView(text("Virtual display spike", 16, TEXT, true));
        TextView spikeDesc = text("Creates a virtual display and tries to launch the "
                + "calculator onto it. Nothing appears on this screen either way; "
                + "the result is shown here and saved to vd-spike-result.json.",
                12, TEXT_DIM, false);
        spikeDesc.setLineSpacing(dp(2), 1f);
        spikeCard.addView(spikeDesc, topMargin(4));
        TextView spikeResult = text("", 12, TEXT_DIM, false);
        spikeResult.setLineSpacing(dp(2), 1f);
        Button spikeButton = button("Run spike", false);
        spikeButton.setOnClickListener(v -> {
            spikeButton.setEnabled(false);
            spikeResult.setText("Running…");
            new Thread(() -> {
                org.json.JSONObject result = VirtualDisplaySpike.run(this);
                runOnUiThread(() -> {
                    spikeResult.setText(VirtualDisplaySpike.summarize(result));
                    spikeButton.setEnabled(true);
                });
            }, "vd-spike-ui").start();
        });
        spikeCard.addView(spikeButton, topMargin(12));
        spikeCard.addView(spikeResult, topMargin(10));
        container.addView(spikeCard, topMargin(14));

        container.addView(buildPermissionsCard(), topMargin(14));
        container.addView(buildNotificationsCard(), topMargin(14));
        container.addView(buildWadbCard(), topMargin(14));
        container.addView(buildAgentEventsCard(), topMargin(14));
        container.addView(buildHumanizeUnlockCard(), topMargin(14));

        // 4) Version & security footer
        TextView footer = text("DroidPod v" + appVersionName() + " · OAuth 2.0 (PKCE S256) · Standalone tsnet",
                12, HINT, false);
        footer.setGravity(Gravity.CENTER_HORIZONTAL);
        container.addView(footer, topMargin(20));

        return container;
    }


    // ---- Permissions card --------------------------------------------------
    // Every permission the background features need, its live state, what
    // it is for, and a button that deep-links straight to that switch
    // (package-scoped where Android allows). MIUI sometimes ignores the
    // deep link; then we fall back to App info and show the text path.


    // ---- Notifications card (fork.4) --------------------------------------
    // Shade slimming: our resident notification is IMPORTANCE_MIN and
    // dismissible; the two system ones cannot be removed from code, so
    // this card explains the long-press minimize and deep-links settings.

    private LinearLayout buildNotificationsCard() {
        LinearLayout card = card();
        card.addView(text("通知栏瘦身", 16, TEXT, true));
        TextView desc = text("通知栏里常见的三条：\n"
                + "1.「DroidPod 运行中」是我们的常驻通知，已降到最低级别"
                + "（无声音、无震动、折叠在底部），安卓 13 起可直接划掉，划掉不影响后台运行。\n"
                + "2.「已连接到无线调试」是安卓系统的：走无线调试后端时消不掉；"
                + "改用 Shizuku 后端（后台屏幕卡）并关掉无线调试，这条就没了。\n"
                + "3.「DroidPod 正在其他应用的上层显示」是系统的悬浮窗警告，悬浮球开着就有，代码也消不掉。\n"
                + "后两条只能手动最小化：长按那条通知 → 点「更多设置」或齿轮 → 选「静默/最小化」"
                + "（MIUI 里也可能叫「不重要通知」），之后它只折叠在通知栏底部，不再占地方。",
                12, TEXT_DIM, false);
        desc.setLineSpacing(dp(2), 1f);
        card.addView(desc, topMargin(4));
        Button all = button("打开 DroidPod 通知设置", false);
        all.setOnClickListener(v -> openDeepLink(appNotificationIntent(),
                "设置 → 应用 → DroidPod → 通知管理"));
        card.addView(all, topMargin(10));
        Button resident = button("常驻通知渠道设置（可设为静默）", false);
        resident.setOnClickListener(v -> openDeepLink(
                channelNotificationIntent(BridgeService.CHANNEL_ID),
                "设置 → 应用 → DroidPod → 通知管理 → DroidPod 运行中"));
        card.addView(resident, topMargin(8));
        Button alerts = button("提醒通知渠道设置（掉线/恢复）", false);
        alerts.setOnClickListener(v -> openDeepLink(
                channelNotificationIntent(BridgeService.ALERT_CHANNEL_ID),
                "设置 → 应用 → DroidPod → 通知管理 → DroidPod 提醒"));
        card.addView(alerts, topMargin(8));
        return card;
    }

    private Intent channelNotificationIntent(String channelId) {
        Intent i = new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS);
        i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        i.putExtra(Settings.EXTRA_CHANNEL_ID, channelId);
        return i;
    }

    private LinearLayout buildPermissionsCard() {
        LinearLayout card = card();
        card.addView(text("权限清单", 16, TEXT, true));
        TextView desc = text("后台屏幕和悬浮窗需要的权限都在这里。点按钮直达对应开关，"
                + "不用自己翻菜单；跳不过去时会自动打开应用详情，并显示文字路径。",
                12, TEXT_DIM, false);
        desc.setLineSpacing(dp(2), 1f);
        card.addView(desc, topMargin(4));

        addPermRow(card, "accessibility", "无障碍",
                "读界面、点击、打字。后台屏操作全靠它。",
                "去开启", v -> openDeepLink(accessibilityIntent(),
                        "设置 → 更多设置 → 无障碍 → 已下载的应用 → DroidPod Accessibility"));
        addPermRow(card, "listener", "通知读取",
                "读通知、通知快捷回复。",
                "去开启", v -> openDeepLink(notificationListenerIntent(),
                        "设置 → 应用 → 权限管理 → 通知读取 → DroidPod Notifications"));
        addPermRow(card, "battery", "电池优化豁免",
                "防止 MIUI 后台杀掉 DroidPod（昨晚掉线就是它）。",
                "去开启", v -> openDeepLink(
                        new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri()),
                        "设置 → 应用 → DroidPod → 省电策略 → 无限制"));
        addPermRow(card, "overlay", "悬浮窗",
                "后台工作时在主屏显示悬浮球/小窗（阶段 5）。",
                "去开启", v -> openDeepLink(
                        new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, packageUri()),
                        "设置 → 应用 → DroidPod → 权限 → 显示悬浮窗"));
        addPermRow(card, "notifications", "通知权限",
                "掉线/恢复/需接管时通知你。",
                "去开启", v -> openDeepLink(appNotificationIntent(),
                        "设置 → 应用 → DroidPod → 通知管理 → 允许通知"));
        addPermRow(card, "wireless", "无线调试",
                "后台虚拟屏的 shell 通道（Shizuku 就绪后可关，见后台屏幕卡）。"
                        + "走无线调试时被系统关掉，DroidPod 会自动重开（见下）。",
                "去开启", v -> openDeepLink(WadbWatchdog.wirelessDebuggingIntent(),
                        "设置 → 更多设置 → 开发者选项 → 无线调试"));
        addPermRow(card, "dev", "开发者选项",
                "无线调试的入口开关。",
                "去开启", v -> openDeepLink(
                        new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
                        "设置 → 我的设备 → 全部参数 → 连点 MIUI 版本 7 次，再到 更多设置 → 开发者选项"));
        // WRITE_SECURE_SETTINGS: shell-granted, shown and revocable here.
        addPermRow(card, "secure", "修改系统设置（自动重开无线调试）",
                "配对后由 shell 自动授予。无线调试被系统关掉时，DroidPod 用它写回"
                        + " adb_wifi_enabled=1 自动恢复。撤销后需手动重开无线调试。",
                "授予", v -> setSecureSettingsGrant(true));
        Button revoke = button("撤销「修改系统设置」", false);
        revoke.setOnClickListener(v -> setSecureSettingsGrant(false));
        card.addView(revoke, topMargin(8));

        permDetailText = text(WadbWatchdog.diagSummary(this), 12, TEXT_DIM, false);
        permDetailText.setLineSpacing(dp(2), 1f);
        permDetailText.setTextIsSelectable(true);
        card.addView(permDetailText, topMargin(10));
        refreshPermissionStatuses();
        return card;
    }

    private void addPermRow(LinearLayout card, String id, String title, String purpose,
                            String action, View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView head = text(title, 13, TEXT, true);
        TextView status = text("状态：…", 12, TEXT_DIM, false);
        TextView why = text(purpose, 12, TEXT_DIM, false);
        why.setLineSpacing(dp(2), 1f);
        texts.addView(head);
        texts.addView(status);
        texts.addView(why);
        permStatusTexts.put(id, status);
        row.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button b = button(action, false);
        b.setOnClickListener(click);
        row.addView(b);
        card.addView(row, topMargin(12));
    }

    private Intent accessibilityIntent() {
        Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
        String component = new android.content.ComponentName(
                getPackageName(), PhoneAccessibilityService.class.getName()).flattenToString();
        i.putExtra(":settings:fragment_args_key", component);
        Bundle args = new Bundle();
        args.putString(":settings:fragment_args_key", component);
        i.putExtra(":settings:show_fragment_args", args);
        return i;
    }

    private Intent notificationListenerIntent() {
        Intent i = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
        String component = new android.content.ComponentName(
                getPackageName(), NotificationBridgeService.class.getName()).flattenToString();
        i.putExtra(":settings:fragment_args_key", component);
        Bundle args = new Bundle();
        args.putString(":settings:fragment_args_key", component);
        i.putExtra(":settings:show_fragment_args", args);
        return i;
    }

    private Intent appNotificationIntent() {
        Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
        i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        return i;
    }

    /** Deep link first; on failure, App info plus the text path to follow. */
    private void openDeepLink(Intent intent, String textPath) {
        try {
            startActivity(intent);
        } catch (RuntimeException e) {
            if (permDetailText != null) {
                permDetailText.setText("直达失败，已打开应用详情。手动路径：" + textPath);
            }
            open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri()), null);
        }
    }

    private void setSecureSettingsGrant(boolean grant) {
        if (!grant) WadbWatchdog.setSecureSettingsOptOut(this, true);
        if (grant) WadbWatchdog.setSecureSettingsOptOut(this, false);
        if (permDetailText != null) {
            permDetailText.setText(grant ? "正在通过 shell 授予…" : "正在通过 shell 撤销…");
        }
        new Thread(() -> {
            boolean ok = WadbWatchdog.requestGrant(this, grant);
            runOnUiThread(() -> {
                if (permDetailText != null) permDetailText.setText(WadbWatchdog.lastEvent);
                refreshPermissionStatuses();
                pollWadbStatus();
            });
        }, "secure-settings-grant").start();
    }

    private void refreshPermissionStatuses() {
        if (permStatusTexts.isEmpty()) return;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        setPermStatus("accessibility", PhoneAccessibilityService.instance != null);
        setPermStatus("listener", NotificationBridgeService.instance != null);
        setPermStatus("battery",
                pm != null && pm.isIgnoringBatteryOptimizations(getPackageName()));
        setPermStatus("overlay", Settings.canDrawOverlays(this));
        setPermStatus("notifications", notificationsAllowed());
        setPermStatus("dev", Settings.Global.getInt(getContentResolver(),
                Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1);
        TextView wireless = permStatusTexts.get("wireless");
        if (wireless != null) {
            boolean shizukuReady = ShizukuState.READY.equals(lastShizukuState);
            String label = shizukuReady ? "可关（Shizuku 已就绪）"
                    : "connected".equals(lastWadbStatus) ? "已连接"
                    : "no_port".equals(lastWadbStatus) ? "未开（会自动重开）"
                    : lastWadbStatus.isEmpty() ? "未知" : wadbStatusLabel(lastWadbStatus);
            setText(wireless, "状态：" + label
                    + "（系统开关 adb_wifi_enabled="
                    + WadbWatchdog.wirelessDebuggingSetting(this) + "）");
        }
        if (permDetailText != null) permDetailText.setText(WadbWatchdog.diagSummary(this));
        TextView secure = permStatusTexts.get("secure");
        if (secure != null) {
            boolean granted = WadbWatchdog.secureSettingsGranted(this);
            setText(secure, "状态：" + (granted ? "已授予（shell 自动授予）"
                    : ShizukuState.READY.equals(lastShizukuState)
                            ? "未授予（走 Shizuku 时不需要）"
                            : WadbWatchdog.secureSettingsOptOut(this)
                                    ? "未授予（你已撤销，不会自动再授）"
                                    : "未授予（配对连接后自动授予）"));
        }
    }

    private void setPermStatus(String id, boolean ok) {
        TextView t = permStatusTexts.get(id);
        if (t != null) setText(t, "状态：" + (ok ? "已开" : "未开，点右侧按钮去开"));
    }

    /** What the background feature is missing, for the status line. */
    private String missingPermissionsHint(JSONObject res) {
        if (!res.optBoolean("on", false)) return "";
        java.util.List<String> missing = new java.util.ArrayList<>();
        if (PhoneAccessibilityService.instance == null) missing.add("无障碍（权限清单）");
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm == null || !pm.isIgnoringBatteryOptimizations(getPackageName())) {
            missing.add("电池优化豁免（权限清单）");
        }
        if (!notificationsAllowed()) missing.add("通知权限（权限清单）");
        // Shizuku ready: wireless debugging and the secure-settings
        // grant are not missing anything — that is the point.
        JSONObject shizuku = res.optJSONObject("shizuku");
        boolean shizukuReady = shizuku != null
                && ShizukuState.READY.equals(shizuku.optString("state", ""));
        if (!shizukuReady && "no_port".equals(res.optString("status", ""))) {
            missing.add(WadbWatchdog.secureSettingsGranted(this)
                    ? "无线调试（正在自动重开）" : "无线调试（点「打开无线调试」）");
        }
        if (!shizukuReady && res.optBoolean("paired", false)
                && !WadbWatchdog.secureSettingsGranted(this)
                && !WadbWatchdog.secureSettingsOptOut(this)) {
            missing.add("修改系统设置（连接后自动授予）");
        }
        return String.join("、", missing);
    }


    // ---- Agent event bridge card (stage 6) ---------------------------------
    // Background-display lifecycle + take-over requests to the same
    // webhook as notifications, for Muse or another agent.
    // Default off; see docs/agent-events.md.

    private LinearLayout buildAgentEventsCard() {
        LinearLayout card = card();
        card.addView(text("Agent 事件桥", 16, TEXT, true));
        TextView desc = text("后台屏掉线、自动恢复、恢复失败、出现登录/验证码/支付界面，"
                + "还有你在悬浮窗里给 agent 发的消息，都会推给 Muse 等 agent。"
                + "agent 用长连接（phone_wait_event）挂着等时消息秒达，"
                + "不用填 webhook 地址，也不用轮询；填了上方 Notification webhook "
                + "地址的话，同一事件还会再发一份到那个地址。"
                + "默认关；只发事件类型和 App 包名，不发界面内容。"
                + "例外：悬浮窗消息会带上你打的文字（bg_user_message），"
                + "消息同时存在手机队列里，agent 用 phone_status 读取、"
                + "phone_ack_messages 确认，桥关着也不丢。",
                12, TEXT_DIM, false);
        desc.setLineSpacing(dp(2), 1f);
        card.addView(desc, topMargin(4));
        addAgentSwitch(card, null, "启用 Agent 事件桥", Webhooks.agentEventsEnabled(this));
        String[][] types = {
            {"bg_display_dropped", "后台屏掉线"},
            {"bg_display_recovered", "自动恢复"},
            {"bg_display_recovery_failed", "恢复失败需人工"},
            {"bg_takeover_needed", "需接管（登录/验证码/支付）"},
            {"bg_task_status", "后台任务状态变化"},
            {"bg_user_message", "悬浮窗给 agent 的消息（带文字）"},
        };
        for (String[] t : types) {
            addAgentSwitch(card, t[0], t[1], Webhooks.agentEventTypeEnabled(this, t[0]));
        }
        return card;
    }

    // ---- Humanize + auto-unlock card (fork) ------------------------------
    // Human-like input shaping (default standard) and optional lock-screen
    // auto-unlock with a Keystore-encrypted PIN (default off).

    private LinearLayout buildHumanizeUnlockCard() {
        LinearLayout card = card();
        card.addView(text("拟人优化与自动解锁", 16, TEXT, true));
        TextView desc = text("拟人优化：点击落点和按下时长随机、滑动走曲线、动作间随机停顿、"
                + "打字逐段输入、同一 App 操作太密会自动放慢。目的是让操作更像真人手指，"
                + "减少被 App 风控识别为自动化的概率。藏不住的：无障碍服务开着、"
                + "后台屏是虚拟屏，App 理论上能查到，这两点改不掉。"
                + "标准档最像真人但最慢，关掉最快但最机械。",
                12, TEXT_DIM, false);
        desc.setLineSpacing(dp(2), 1f);
        card.addView(desc, topMargin(4));

        LinearLayout levelRow = new LinearLayout(this);
        levelRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] labels = {"关", "轻", "标准"};
        Button[] levelButtons = new Button[3];
        for (int i = 0; i < 3; i++) {
            final int level = i;
            levelButtons[i] = button("拟人：" + labels[i], Humanize.level(this) == i);
            levelButtons[i].setOnClickListener(v -> {
                Humanize.setLevel(this, level);
                for (int j = 0; j < 3; j++) {
                    levelButtons[j].setText((j == level ? "● " : "") + "拟人：" + labels[j]);
                }
            });
            if (Humanize.level(this) == i) levelButtons[i].setText("● 拟人：" + labels[i]);
            levelRow.addView(levelButtons[i], new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        card.addView(levelRow, topMargin(12));

        TextView unlockDesc = text("自动解锁（默认关）：开启后把锁屏 PIN/密码存在手机里"
                + "（加密存储，不明文落盘、不回传 agent），agent 锁屏时能自己解锁继续干活。"
                + "风险直说：手机丢了、又开了这个，等于锁屏白设——只建议备用机开，主力机别开。"
                + "连续解锁失败 3 次会自动清除 PIN 并停用，防锁死。关掉开关立刻清除 PIN。",
                12, TEXT_DIM, false);
        unlockDesc.setLineSpacing(dp(2), 1f);
        card.addView(unlockDesc, topMargin(14));

        LinearLayout unlockRow = new LinearLayout(this);
        unlockRow.setOrientation(LinearLayout.HORIZONTAL);
        unlockRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView unlockLabel = text("自动解锁", 13, TEXT, true);
        unlockRow.addView(unlockLabel, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch unlockSwitch = new Switch(this);
        unlockSwitch.setChecked(UnlockStore.enabled(this));
        unlockSwitch.setContentDescription("自动解锁");
        unlockSwitch.setOnCheckedChangeListener((v, on) -> {
            if (on) {
                promptUnlockPin(unlockSwitch);
            } else {
                UnlockStore.clear(this);
            }
        });
        unlockRow.addView(unlockSwitch);
        card.addView(unlockRow, topMargin(10));
        return card;
    }

    private void promptUnlockPin(Switch unlockSwitch) {
        EditText input = new EditText(this);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setHint("锁屏 PIN 或密码");
        new AlertDialog.Builder(this)
                .setTitle("设置自动解锁")
                .setMessage("输入这台手机的锁屏 PIN/密码。它会加密存在手机本地，"
                        + "只用于锁屏时自动解锁，不会发给 agent 或任何服务器。"
                        + "只建议备用机开启。")
                .setView(input)
                .setNegativeButton("取消", (d, w) -> unlockSwitch.setChecked(false))
                .setPositiveButton("保存并开启", (d, w) -> {
                    String pin = input.getText().toString();
                    if (pin.isEmpty() || !UnlockStore.savePin(this, pin)) {
                        unlockSwitch.setChecked(false);
                    }
                })
                .setOnCancelListener(d -> unlockSwitch.setChecked(false))
                .show();
    }

    private void addAgentSwitch(LinearLayout card, String type, String label, boolean checked) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView tv = text(label, 13, TEXT, type == null);
        row.addView(tv, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch sw = new Switch(this);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((v, on) -> getSharedPreferences(Prefs.PREFS, MODE_PRIVATE)
                .edit().putBoolean(type == null ? Prefs.KEY_AGENT_EVENTS
                        : Prefs.agentEventKey(type), on).apply());
        row.addView(sw);
        card.addView(row, topMargin(10));
    }

    // ---- Background screen (wireless debugging) card ----------------------
    // tsfunnel holds an ADB-over-TLS connection to this phone's own adbd,
    // which gives it shell identity for the background virtual display.
    // This card drives POST /control/wadb; WadbDiscovery feeds it ports.
    // The pairing code is never logged or persisted, and the input is
    // cleared as soon as a pairing attempt starts.

    private LinearLayout buildWadbCard() {
        LinearLayout card = card();
        card.addView(text("Background screen", 16, TEXT, true));
        TextView desc = text("开启后，DroidPod 以 shell 身份把应用放到一块后台虚拟屏幕上操作，"
                + "不占用你正在看的屏幕。shell 通道有两条：优先 Shizuku（推荐，见下），"
                + "Shizuku 没就绪时自动回退无线调试。shell 权限远超普通应用：能启动应用、"
                + "注入点击和输入、读取界面。只在你信任已连接的客户端时开启。默认关闭。"
                + "下面的总开关管 shell 授权（两条通道一起开/关）；「开启模式」管后台屏"
                + "什么时候开、什么时候关。总开关关着时后台屏一律不可用，模式在开启后生效。"
                + "不需要点自检才能用：DroidPod 启动时会自动把开启参数交给后台服务，"
                + "agent 第一次后台操作就能自动开屏（模式为「关闭」时除外）。"
                + "走无线调试时配对只需一次，「忘记配对」可撤销；配对后 DroidPod 会用 shell "
                + "给自己授予「修改系统设置」权限（下方权限清单可撤销），无线调试被系统关掉时"
                + "自动重新打开、重连并恢复后台屏幕，自动恢复失败才会通知你。"
                + "端口变化 DroidPod 会自动发现，不用重新配对。",
                12, TEXT_DIM, false);
        desc.setLineSpacing(dp(2), 1f);
        card.addView(desc, topMargin(4));

        TextView switchDesc = text("默认关闭。这个总开关同时控制 Shizuku 与无线调试两条 shell 通道；"
                + "关掉后后台屏幕不可用（不管开启模式选哪档），正在运行的后台屏立即关闭。", 12, TEXT_DIM, false);
        switchDesc.setLineSpacing(dp(2), 1f);
        wadbSwitch = new Switch(this);
        int[][] states = {{android.R.attr.state_checked}, {}};
        wadbSwitch.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        wadbSwitch.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        wadbSwitch.setMinHeight(dp(48));
        wadbSwitch.setContentDescription("启用后台屏幕");
        wadbSwitch.setOnCheckedChangeListener((v, on) -> {
            if (!wadbSwitchSyncing) setWadbEnabled(on);
        });
        card.addView(settingRow("启用后台屏幕", switchDesc, wadbSwitch), topMargin(14));

        // Opening mode (fork.8): resident / ondemand (default) / off.
        card.addView(text("开启模式", 14, TEXT, true), topMargin(14));
        LinearLayout modeRow = new LinearLayout(this);
        String[] modeLabels = {"常驻", "需要时启动", "关闭"};
        String[] modeValues = {Prefs.BG_MODE_RESIDENT, Prefs.BG_MODE_ONDEMAND, Prefs.BG_MODE_OFF};
        for (int i = 0; i < modeLabels.length; i++) {
            Button b = button(modeLabels[i], false);
            b.setContentDescription("开启模式：" + modeLabels[i]);
            String mode = modeValues[i];
            b.setOnClickListener(v -> setBgMode(mode));
            bgModeButtons[i] = b;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = dp(8);
            modeRow.addView(b, lp);
        }
        card.addView(modeRow, topMargin(8));
        bgModeDesc = text("", 12, TEXT_DIM, false);
        bgModeDesc.setLineSpacing(dp(2), 1f);
        card.addView(bgModeDesc, topMargin(8));
        refreshBgModeUi();

        wadbStatusText = text("状态：正在查询…", 13, TEXT, true);
        card.addView(wadbStatusText, topMargin(12));

        addDivider(card, 16);
        card.addView(text("Shizuku（推荐，免无线调试弹窗）", 14, TEXT, true), topMargin(14));
        TextView shizukuDesc = text("装 Shizuku → 打开无线调试，在 Shizuku 里用无线调试激活一次 → "
                + "点下面「请求 Shizuku 授权」允许 DroidPod → 之后就可以关掉无线调试，"
                + "后台屏幕照常开，不再弹「已连接到无线调试」，也不会周期弹窗恢复。"
                + "手机重启后 Shizuku 需要重新激活一次（再开无线调试激活即可，授权不用重给）。"
                + "Shizuku 没就绪时自动回退到下面的无线调试配对。", 12, TEXT_DIM, false);
        shizukuDesc.setLineSpacing(dp(2), 1f);
        card.addView(shizukuDesc, topMargin(4));
        shizukuStatusText = text("Shizuku：正在查询…", 13, TEXT, true);
        card.addView(shizukuStatusText, topMargin(10));
        shizukuOpenButton = button("打开 Shizuku", false);
        shizukuOpenButton.setOnClickListener(v -> openShizukuApp());
        shizukuAuthButton = button("请求 Shizuku 授权", true);
        shizukuAuthButton.setOnClickListener(v -> requestShizukuPermission());
        card.addView(buttonRow(shizukuOpenButton, shizukuAuthButton), topMargin(10));

        addDivider(card, 16);
        card.addView(text("无线调试（回退通道）", 14, TEXT, true), topMargin(14));
        Button devOptions = button("打开开发者选项", false);
        devOptions.setOnClickListener(v -> open(
                new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
                new Intent(Settings.ACTION_SETTINGS)));
        Button wireless = button("打开无线调试", false);
        wireless.setOnClickListener(v -> openWirelessDebugging());
        card.addView(buttonRow(devOptions, wireless), topMargin(12));

        addDivider(card, 16);
        card.addView(text("配对（只需一次）", 14, TEXT, true), topMargin(14));
        TextView pairHint = text("先打开无线调试，点「使用配对码配对设备」，"
                + "把弹窗里的 6 位码填到这里。切回本页时弹窗可能消失，"
                + "那就用下面的通知输入，弹窗不用关。",
                12, TEXT_DIM, false);
        pairHint.setLineSpacing(dp(2), 1f);
        card.addView(pairHint, topMargin(4));

        // Password variation masks the code on screen and in the
        // accessibility tree, like the webhook secret field.
        wadbPairInput = field("", "6 位配对码",
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        wadbPairInput.setFilters(new InputFilter[] {new InputFilter.LengthFilter(6)});
        wadbPairButton = button("配对", true);
        wadbPairButton.setOnClickListener(v -> pairWadb());
        LinearLayout pairRow = new LinearLayout(this);
        pairRow.setGravity(Gravity.CENTER_VERTICAL);
        pairRow.addView(wadbPairInput, new LinearLayout.LayoutParams(0, dp(48), 1f));
        LinearLayout.LayoutParams plp = wrap();
        plp.leftMargin = dp(8);
        pairRow.addView(wadbPairButton, plp);
        card.addView(pairRow, topMargin(10));

        Button notifyPair = button("在通知里输入配对码", false);
        notifyPair.setOnClickListener(v -> pairWadbByNotification());
        card.addView(notifyPair, topMargin(10));

        addDivider(card, 16);
        wadbShellButton = button("验证 shell 身份", false);
        wadbShellButton.setOnClickListener(v -> verifyWadbShell());
        wadbForgetButton = dangerButton("忘记配对");
        wadbForgetButton.setOnClickListener(v -> confirmForgetWadb());
        card.addView(buttonRow(wadbShellButton, wadbForgetButton), topMargin(14));

        bgTestButton = button("自检后台屏幕", true);
        bgTestButton.setOnClickListener(v -> testBackgroundScreen());
        bgStopButton = button("关闭后台屏幕", false);
        bgStopButton.setOnClickListener(v -> stopBackgroundScreen());
        card.addView(buttonRow(bgTestButton, bgStopButton), topMargin(10));
        // keep_active toggle (fork.4): an always-active virtual display can
        // disturb other apps' background playback (Bilibili report). Off =
        // virtual display sleeps with the main screen; bg apps may pause
        // while the main screen is off. Applies on next bg start.
        Switch keepActiveSwitch = new Switch(this);
        keepActiveSwitch.setChecked(getSharedPreferences(Prefs.PREFS, MODE_PRIVATE)
                .getBoolean(Prefs.KEY_BG_KEEP_ACTIVE, true));
        keepActiveSwitch.setOnCheckedChangeListener((v, on) -> {
            getSharedPreferences(Prefs.PREFS, MODE_PRIVATE).edit()
                    .putBoolean(Prefs.KEY_BG_KEEP_ACTIVE, on).apply();
            BgParams.pushAsync(this);
        });
        card.addView(settingRow("后台屏保持活跃",
                text("开：主屏息屏/锁屏时后台屏继续跑。关：后台屏随主屏休眠，"
                        + "可避免干扰哔哩哔哩等后台播放，但息屏时后台任务可能暂停。下次开后台屏生效。",
                        12, TEXT_DIM, false),
                keepActiveSwitch), topMargin(12));
        LinearLayout bubbleRow = new LinearLayout(this);
        bubbleRow.setOrientation(LinearLayout.HORIZONTAL);
        bubbleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView bubbleLabel = text("后台悬浮球（点开看画面/发消息）", 13, TEXT, true);
        bubbleRow.addView(bubbleLabel, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch bubbleSwitch = new Switch(this);
        bubbleSwitch.setChecked(OverlayBubble.enabled(this));
        bubbleSwitch.setOnCheckedChangeListener((v, checked) -> {
            OverlayBubble.setEnabled(this, checked);
            if (checked && !Settings.canDrawOverlays(this)) {
                openDeepLink(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, packageUri()),
                        "设置 → 应用 → DroidPod → 权限 → 显示悬浮窗");
            }
        });
        bubbleRow.addView(bubbleSwitch);
        card.addView(bubbleRow, topMargin(12));

        wadbDetailText = text("", 12, TEXT_DIM, false);
        wadbDetailText.setLineSpacing(dp(2), 1f);
        wadbDetailText.setTextIsSelectable(true);
        card.addView(wadbDetailText, topMargin(10));
        return card;
    }

    private interface WadbCallback {
        void done(JSONObject res, Exception err);
    }

    private static JSONObject wadbBody(String op) {
        try {
            return new JSONObject().put("op", op);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /** One /control/wadb call on a background thread; callback on the UI thread. */
    private void wadbCall(JSONObject body, int timeoutMs, WadbCallback cb) {
        new Thread(() -> {
            JSONObject res = null;
            Exception err = null;
            try {
                res = ControlClient.controlCall("POST", "/control/wadb", body, timeoutMs);
            } catch (Exception e) {
                err = e;
            }
            JSONObject r = res;
            Exception er = err;
            runOnUiThread(() -> cb.done(r, er));
        }, "wadb-ui").start();
    }

    private static boolean wadbOk(JSONObject res, Exception err) {
        return err == null && res != null
                && res.optInt("http_status", 0) == 200 && res.optBoolean("ok", false);
    }

    private static String wadbError(JSONObject res, Exception err) {
        if (err != null || res == null) return "连不上本机服务，稍后再试。";
        String error = res.optString("error", "");
        return error.isEmpty() ? "本机服务拒绝了请求（" + res.optInt("http_status", 0) + "）。" : error;
    }

    private void setWadbDetail(String message) {
        if (wadbDetailText != null) setText(wadbDetailText, message);
    }

    private void pollWadbStatus() {
        if (wadbStatusText == null || wadbPollBusy) return;
        wadbPollBusy = true;
        wadbCall(wadbBody("status"), 4000, (res, err) -> {
            wadbPollBusy = false;
            if (err != null || res == null || res.optInt("http_status", 0) != 200) {
                setText(wadbStatusText, "状态：未知（本机服务未响应）");
                return;
            }
            applyWadbStatus(res);
        });
    }

    /** Reflects a /control/wadb answer in the card; also keeps discovery in step. */
    private void applyWadbStatus(JSONObject res) {
        if (wadbStatusText == null) return;
        String status = res.optString("status", "");
        lastWadbStatus = status;
        StringBuilder line = new StringBuilder("状态：").append(wadbStatusLabel(status));
        line.append(" · 开启模式：").append(bgModeLabel(Prefs.bgMode(this)));
        JSONObject bgState = res.optJSONObject("bg");
        if (bgState != null && bgState.optBoolean("running", false)) line.append(" · 后台屏运行中");
        // tsfunnel restarted or mode drifted: re-push parameters.
        if (bgState != null && (!bgState.optBoolean("params_ready", false)
                || !Prefs.bgMode(this).equals(bgState.optString("bg_mode", "")))) {
            BgParams.pushAsyncThrottled(this);
        }
        lastShellBackend = res.optString("shell_backend", "");
        if ("shizuku".equals(lastShellBackend)) line.append(" · 当前后端：Shizuku");
        else if ("wadb".equals(lastShellBackend)) line.append(" · 当前后端：无线调试");
        String missing = missingPermissionsHint(res);
        if (!missing.isEmpty()) line.append(" · 缺：").append(missing);
        if (res.optBoolean("paired", false)) line.append(" · 已配对");
        int port = res.optInt("port", 0);
        if (port > 0) line.append(" · 端口 ").append(port);
        setText(wadbStatusText, line.toString());
        applyShizukuStatus(res.optJSONObject("shizuku"));
        if (wadbToggleBusy) return;
        boolean on = res.optBoolean("on", false);
        if (wadbSwitch.isChecked() != on) {
            wadbSwitchSyncing = true;
            wadbSwitch.setChecked(on);
            wadbSwitchSyncing = false;
        }
        // Self-heal discovery: feature on but this process (re)started
        // since, or turned off elsewhere while discovery still runs.
        // While Shizuku serves shell there is no port to track.
        boolean shizukuReady = ShizukuState.READY.equals(lastShizukuState);
        if (on && !shizukuReady && !WadbDiscovery.isRunning()) {
            WadbDiscovery.start(this);
        } else if ((!on || shizukuReady) && WadbDiscovery.isRunning()) {
            WadbDiscovery.stop();
        }
    }

    private static String wadbStatusLabel(String status) {
        switch (status) {
            case "off": return "已关";
            case "unpaired": return "未配对";
            case "no_port": return "无线调试未开";
            case "ready": return "就绪";
            case "connected": return "已连接";
            case "refused": return "被拒";
            case "failed": return "失败";
            default: return status.isEmpty() ? "未知" : status;
        }
    }

    /** Reflects the shizuku object of a /control/wadb answer in the card. */
    private void applyShizukuStatus(JSONObject shizuku) {
        if (shizukuStatusText == null) return;
        if (shizuku == null) {
            // Older tsfunnel or the query failed: ask the app side
            // directly so the card still shows the real state.
            String state = ShizukuShell.state(this);
            lastShizukuState = state;
            setText(shizukuStatusText, "Shizuku：" + ShizukuState.label(state));
            return;
        }
        lastShizukuState = shizuku.optString("state", "");
        StringBuilder line = new StringBuilder("Shizuku：")
                .append(ShizukuState.label(lastShizukuState));
        if (ShizukuState.READY.equals(lastShizukuState)) {
            line.append(" · 后台屏幕优先走 Shizuku，可关无线调试");
        } else if (ShizukuState.UNAUTHORIZED.equals(lastShizukuState)) {
            line.append(" · 点「请求 Shizuku 授权」允许 DroidPod");
        } else if (ShizukuState.INACTIVE.equals(lastShizukuState)) {
            line.append(" · 打开 Shizuku，用无线调试激活一次");
        } else if (ShizukuState.NOT_INSTALLED.equals(lastShizukuState)) {
            line.append(" · 先安装 Shizuku（shizuku.rikka.app）");
        }
        setText(shizukuStatusText, line.toString());
        if (shizukuAuthButton != null) {
            setEnabled(shizukuAuthButton,
                    ShizukuState.UNAUTHORIZED.equals(lastShizukuState));
        }
    }

    private void openShizukuApp() {
        Intent launch = getPackageManager()
                .getLaunchIntentForPackage(ShizukuShell.SHIZUKU_PACKAGE);
        if (launch == null) {
            setWadbDetail("还没装 Shizuku：到 shizuku.rikka.app 下载安装，"
                    + "再回来打开它、用无线调试激活一次。");
            return;
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        open(launch, null);
    }

    private void requestShizukuPermission() {
        if (ShizukuShell.requestPermission(this)) {
            setWadbDetail("已向 Shizuku 请求授权：在弹出的 Shizuku 对话框里允许 DroidPod，"
                    + "之后后台屏自动可用，不用点自检（自检只是可选验证）。");
        } else if (ShizukuState.READY.equals(ShizukuShell.state(this))) {
            setWadbDetail("Shizuku 已授权且就绪，后台屏幕会优先走 Shizuku。");
        } else if (ShizukuState.INACTIVE.equals(ShizukuShell.state(this))) {
            setWadbDetail("Shizuku 还没激活：先打开无线调试，再到 Shizuku 里用无线调试激活一次，"
                    + "回来再请求授权。");
        } else if (ShizukuState.NOT_INSTALLED.equals(ShizukuShell.state(this))) {
            setWadbDetail("还没装 Shizuku：到 shizuku.rikka.app 下载安装。");
        } else {
            setWadbDetail("Shizuku 拒绝了再次请求（可能选过「不再询问」）："
                    + "打开 Shizuku，在已授权应用里手动允许 DroidPod。");
        }
        pollWadbStatus();
    }

    private static String bgModeLabel(String mode) {
        if (Prefs.BG_MODE_RESIDENT.equals(mode)) return "常驻";
        if (Prefs.BG_MODE_OFF.equals(mode)) return "关闭";
        return "需要时启动";
    }

    /** Shows the current opening mode (default 需要时启动, upgrades too). */
    private void refreshBgModeUi() {
        String mode = Prefs.bgMode(this);
        String[] values = {Prefs.BG_MODE_RESIDENT, Prefs.BG_MODE_ONDEMAND, Prefs.BG_MODE_OFF};
        for (int i = 0; i < bgModeButtons.length; i++) {
            if (bgModeButtons[i] != null) styleButton(bgModeButtons[i], values[i].equals(mode));
        }
        if (bgModeDesc == null) return;
        String detail;
        if (Prefs.BG_MODE_RESIDENT.equals(mode)) {
            detail = "常驻保持开启，掉线后自动恢复重开；切到这一档时 shell 就绪就立即开屏，"
                    + "没就绪则等 shell 回来自动开。悬浮窗/下方按钮手动关闭后，"
                    + "下一次后台操作或重新切档再开。";
        } else if (Prefs.BG_MODE_OFF.equals(mode)) {
            detail = "后台屏不开：agent 的后台操作会被明确拒绝并说明模式已关闭；"
                    + "正在运行的后台屏已立即关闭。shell 配对和 Shizuku 授权仍可在这里管理。";
        } else {
            detail = "agent 第一次后台操作时自动开屏；每次后台操作刷新计时，"
                    + "2 分钟没有后台操作自动关闭（不发通知），下一次操作自动再开。"
                    + "悬浮窗停止按钮或下方「关闭后台屏幕」立即关闭。";
        }
        setText(bgModeDesc, "当前档位：" + bgModeLabel(mode) + "。" + detail
                + "总开关关着时本模式不生效。");
    }

    private void setBgMode(String mode) {
        if (mode.equals(Prefs.bgMode(this))) {
            refreshBgModeUi();
            return;
        }
        getSharedPreferences(Prefs.PREFS, MODE_PRIVATE).edit()
                .putString(Prefs.KEY_BG_MODE, mode).apply();
        refreshBgModeUi();
        // Sync to tsfunnel at once: off stops a running display,
        // resident opens it when shell is ready.
        BgParams.pushAsync(this);
        if (Prefs.BG_MODE_OFF.equals(mode)) {
            setWadbDetail("开启模式已切到「关闭」：后台屏已关，agent 的后台操作会被拒绝，"
                    + "直到你在这里改回「需要时启动」或「常驻」。");
        } else if (Prefs.BG_MODE_RESIDENT.equals(mode)) {
            setWadbDetail("开启模式已切到「常驻」：shell 就绪就立即开屏并保持，掉线自动恢复；"
                    + "shell 没就绪时等它回来自动开。");
        } else {
            setWadbDetail("开启模式已切到「需要时启动」：下一次后台操作自动开屏，"
                    + "2 分钟没有后台操作自动关闭。");
        }
        pollWadbStatus();
    }

    private void setWadbEnabled(boolean on) {
        wadbToggleBusy = true;
        setEnabled(wadbSwitch, false);
        if (!on) WadbDiscovery.stop();
        wadbCall(wadbBody(on ? "on" : "off"), 8000, (res, err) -> {
            wadbToggleBusy = false;
            setEnabled(wadbSwitch, true);
            if (wadbOk(res, err)) {
                if (on) {
                    // Hand over jar/metrics/mode so the display can open
                    // without a self-check; resident opens right away.
                    BgParams.pushAsync(this);
                    if (!ShizukuState.READY.equals(lastShizukuState)) {
                        WadbDiscovery.start(this);
                    }
                }
                applyWadbStatus(res);
                setWadbDetail(on
                        ? "已开启。Shizuku 就绪就走 Shizuku；否则打开无线调试并完成配对（只需一次）。"
                                + "不用点自检，agent 后台操作会自动开屏（模式为「关闭」时除外）。"
                        : "已关闭，后台屏幕不可用（Shizuku 通道也一并关，正在运行的后台屏已停）。"
                                + "配对和开启模式保留，重新开启不用再配对。");
            } else {
                wadbSwitchSyncing = true;
                wadbSwitch.setChecked(!on);
                wadbSwitchSyncing = false;
                if (!on) WadbDiscovery.start(this);
                setWadbDetail((on ? "开启失败：" : "关闭失败：") + wadbError(res, err));
            }
            pollWadbStatus();
        });
    }

    private void openWirelessDebugging() {
        // Deep-link to the wireless-debugging toggle inside Developer
        // options; ROMs that ignore the fragment args just land on the
        // Developer options list, and a hard failure falls back to it too.
        Intent i = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        i.putExtra(":settings:fragment_args_key", "toggle_adb_wireless");
        Bundle args = new Bundle();
        args.putString(":settings:fragment_args_key", "toggle_adb_wireless");
        i.putExtra(":settings:show_fragment_args", args);
        open(i, new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
    }

    private void pairWadb() {
        String code = wadbPairInput.getText().toString().trim();
        if (!code.matches("\\d{6}")) {
            setWadbDetail("请输入弹窗里的 6 位数字配对码。");
            return;
        }
        int port = WadbDiscovery.pairingPort();
        if (port <= 0) {
            setWadbDetail("还没发现配对端口：先打开无线调试，点「使用配对码配对设备」，"
                    + "等弹窗出现后再点配对。开关没开的话先打开上面的开关。");
            return;
        }
        wadbPairInput.setText("");
        setEnabled(wadbPairButton, false);
        setWadbDetail("正在配对…");
        JSONObject body = wadbBody("pair");
        try {
            body.put("port", port).put("code", code);
        } catch (Exception ignored) {
        }
        wadbCall(body, 15000, (res, err) -> {
            setEnabled(wadbPairButton, true);
            if (wadbOk(res, err)) {
                applyWadbStatus(res);
                setWadbDetail("配对成功。");
            } else {
                setWadbDetail("配对失败：" + wadbError(res, err)
                        + " 确认弹窗还在、配对码没输错，再重试。");
            }
            pollWadbStatus();
        });
    }

    private void pairWadbByNotification() {
        if (!wadbSwitch.isChecked()) {
            setWadbDetail("先打开上面的开关，再配对。");
            return;
        }
        if (!notificationsAllowed()) {
            requestNotifications();
            setWadbDetail("需要先允许通知，才能在通知里输入配对码。");
            return;
        }
        if (!WadbDiscovery.isRunning()) WadbDiscovery.start(this);
        WadbPairReceiver.postPairPrompt(this);
        setWadbDetail("已发通知：在无线调试里点「使用配对码配对设备」，"
                + "下拉通知栏，点「输入配对码」回复弹窗里的 6 位码。弹窗不用关。");
        openWirelessDebugging();
    }

    private void verifyWadbShell() {
        setEnabled(wadbShellButton, false);
        setWadbDetail("正在验证 shell 身份…");
        wadbCall(wadbBody("shell_id"), 10000, (res, err) -> {
            setEnabled(wadbShellButton, true);
            if (wadbOk(res, err)) {
                applyWadbStatus(res);
                String id = res.optString("shell_id", "").trim();
                String backend = res.optString("shell_backend", "");
                setWadbDetail(id.isEmpty()
                        ? "已连接，但本机服务没有返回 shell 身份。"
                        : "shell 身份（" + ("shizuku".equals(backend) ? "Shizuku" : "无线调试")
                                + "）：" + id);
            } else {
                setWadbDetail("验证失败：" + wadbError(res, err));
            }
            pollWadbStatus();
        });
    }

    private void confirmForgetWadb() {
        new AlertDialog.Builder(this)
                .setTitle("忘记配对？")
                .setMessage("DroidPod 将删除与无线调试的配对，后台屏幕立刻不可用。"
                        + "之后要再用，需要重新配对一次。")
                .setNegativeButton("取消", null)
                .setPositiveButton("忘记配对", (dialog, which) -> forgetWadb())
                .show();
    }

    private void forgetWadb() {
        setEnabled(wadbForgetButton, false);
        setWadbDetail("正在忘记配对…");
        wadbCall(wadbBody("forget"), 8000, (res, err) -> {
            setEnabled(wadbForgetButton, true);
            if (wadbOk(res, err)) {
                applyWadbStatus(res);
                setWadbDetail("已忘记配对。");
            } else {
                setWadbDetail("忘记配对失败：" + wadbError(res, err));
            }
            pollWadbStatus();
        });
    }

    // Stage 2: open the scrcpy background display with the calculator on
    // it and report what accessibility can see there. The jar ships in
    // assets; it is extracted to private storage and the Go side pushes
    // it to /data/local/tmp over the wadb connection.
    private void testBackgroundScreen() {
        if (!wadbSwitch.isChecked()) {
            setWadbDetail("先打开上面的总开关。Shizuku 就绪走 Shizuku，否则需无线调试已配对连接。");
            return;
        }
        if (Prefs.BG_MODE_OFF.equals(Prefs.bgMode(this))) {
            setWadbDetail("开启模式是「关闭」，后台屏不开（含自检）。"
                    + "先把开启模式改成「需要时启动」或「常驻」再自检。");
            return;
        }
        setEnabled(bgTestButton, false);
        setWadbDetail("正在开后台屏幕（推 jar、起 scrcpy、启动计算器）…");
        new Thread(() -> {
            String jarPath;
            try {
                jarPath = BgParams.extractJar(this);
            } catch (Exception e) {
                runOnUiThread(() -> {
                    setEnabled(bgTestButton, true);
                    setWadbDetail("解出 scrcpy jar 失败：" + e);
                });
                return;
            }
            DisplayMetrics dm = new DisplayMetrics();
            getWindowManager().getDefaultDisplay().getRealMetrics(dm);
            JSONObject body = wadbBody("bg_start");
            try {
                body.put("jar_path", jarPath)
                        .put("width", dm.widthPixels)
                        .put("height", dm.heightPixels)
                        .put("dpi", dm.densityDpi)
                        .put("package", "com.miui.calculator")
                        .put("mode", Prefs.bgMode(this))
                        .put("keep_active", getSharedPreferences(Prefs.PREFS, MODE_PRIVATE)
                                .getBoolean(Prefs.KEY_BG_KEEP_ACTIVE, true));
            } catch (Exception ignored) {
            }
            JSONObject res = null;
            Exception err = null;
            try {
                res = ControlClient.controlCall("POST", "/control/wadb", body, 70000);
            } catch (Exception e) {
                err = e;
            }
            JSONObject r = res;
            Exception er = err;
            runOnUiThread(() -> {
                setEnabled(bgTestButton, true);
                if (!wadbOk(r, er)) {
                    setWadbDetail("开后台屏幕失败：" + wadbError(r, er));
                    pollWadbStatus();
                    return;
                }
                JSONObject bg = r.optJSONObject("bg");
                int displayId = bg == null ? -1 : bg.optInt("display_id", -1);
                StringBuilder sb = new StringBuilder();
                sb.append("后台屏幕已开：display ").append(displayId)
                        .append("，计算器已启动到该屏，主屏不受影响。");
                String backend = r.optString("shell_backend", "");
                if (!backend.isEmpty()) {
                    sb.append("shell 后端：")
                            .append("shizuku".equals(backend) ? "Shizuku" : "无线调试")
                            .append("。");
                }
                sb.append("\n");
                if (bg != null) {
                    sb.append("scrcpy server 运行中，视频流已收 ")
                            .append(bg.optLong("video_kb", 0)).append(" KB。\n");
                }
                setWadbDetail(sb.toString());
                probeBackgroundDisplay(displayId, sb);
                pollWadbStatus();
            });
        }, "bg-test").start();
    }

    // Stage 3 self-check: on the background display, read the calculator
    // tree through accessibility and tap 123×456= by node performAction
    // (MIUI drops injected input on background displays), then read the
    // result back. The main screen is never touched. Accessibility may
    // need a few seconds to track the new display (launch grace).
    private void probeBackgroundDisplay(int displayId, StringBuilder prefix) {
        new Thread(() -> {
            String result = runBackgroundSelfCheck(displayId);
            String text = prefix + result;
            runOnUiThread(() -> setWadbDetail(text));
        }, "bg-selfcheck").start();
    }

    private String runBackgroundSelfCheck(int displayId) {
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        if (ax == null) return "自检失败：无障碍服务未运行";
        try {
            ax.guardScreen(true, displayId);
            JSONObject treeParams = new JSONObject()
                    .put("_display_id", displayId)
                    .put("_launch_grace", true)
                    .put("max_nodes", 300);
            JSONObject tree = ax.getTree(treeParams).optJSONObject("screen");
            int nodes = tree == null ? 0 : tree.optInt("node_count", 0);
            String pkg = tree == null ? "" : tree.optString("package", "");
            if (!"com.miui.calculator".equals(pkg)) {
                return "自检失败：后台屏前台是 " + (pkg.isEmpty() ? "（无）" : pkg)
                        + "，不是计算器；无障碍读到 " + nodes + " 个节点";
            }
            StringBuilder sb = new StringBuilder();
            sb.append("无障碍读到 display ").append(displayId).append("：")
                    .append(nodes).append(" 个节点，计算器在该屏上。\n");
            // Clear any previous expression, then 123×456= by res_id.
            String[] seq = {"btn_c_s", "digit_1", "digit_2", "digit_3", "op_mul",
                    "digit_4", "digit_5", "digit_6", "btn_equal_s"};
            for (String resId : seq) {
                JSONObject clickParams = new JSONObject()
                        .put("_display_id", displayId)
                        .put("_launch_grace", true)
                        .put("res_id", resId)
                        .put("return_tree", false);
                JSONObject out = ax.click(clickParams);
                if (!BridgeException.SENT.equals(out.optString("outcome"))) {
                    return sb + "自检失败：点 " + resId + " 未送达（"
                            + out.optString("error_code", out.optString("outcome")) + "）";
                }
                Thread.sleep(350);
            }
            Thread.sleep(800);
            JSONObject after = ax.getTree(treeParams).optJSONObject("screen");
            String treeText = after == null ? "" : after.optString("tree", "");
            boolean ok = treeText.contains("56088");
            sb.append(ok
                    ? "自检通过：后台屏计算器 123×456 = 56088，主屏未被占用。"
                    : "自检未通过：读回的界面里没有 56088。");
            if (!ok) {
                // First lines of the tree are enough to see what it shows.
                String[] lines = treeText.split("\n");
                sb.append("\n界面前几行：");
                for (int i = 0; i < Math.min(6, lines.length); i++) {
                    sb.append("\n").append(lines[i]);
                }
            }
            return sb.toString();
        } catch (Exception e) {
            return "自检失败：" + e;
        }
    }

    private void stopBackgroundScreen() {
        setEnabled(bgStopButton, false);
        setWadbDetail("正在关闭后台屏幕…");
        wadbCall(wadbBody("bg_stop"), 10000, (res, err) -> {
            setEnabled(bgStopButton, true);
            if (wadbOk(res, err)) {
                applyWadbStatus(res);
                setWadbDetail("后台屏幕已关闭，scrcpy server 已停，虚拟屏消失。");
            } else {
                setWadbDetail("关闭失败：" + wadbError(res, err));
            }
            pollWadbStatus();
        });
    }


    private View buildRestrictedHint() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(12), dp(14), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(AMBER_SURFACE);
        bg.setStroke(dp(1), AMBER_STROKE);
        box.setBackground(bg);

        box.addView(text("Allow restricted settings first (Android 13+)", 14, AMBER_TEXT, true));
        TextView body = text("Android blocks Accessibility and Notification access for sideloaded apps. "
                + "Open App info → top-right ⋮ menu → Allow restricted settings. "
                + "If missing, try switching Accessibility on once and return.",
                12, TEXT, false);
        body.setLineSpacing(dp(2), 1f);
        box.addView(body, topMargin(4));
        Button open = button("Open App Info", false);
        open.setOnClickListener(v -> open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri()), null));
        box.addView(open, topMargin(10, true));
        return box;
    }

    // ---- State Sync -------------------------------------------------------

    private void updateUi() {
        MainUi ui = MainUi.of(readUiInputs());
        if (ui.markSetupCompleted) {
            getSharedPreferences(Prefs.PREFS, MODE_PRIVATE).edit()
                    .putBoolean(Prefs.KEY_SETUP_COMPLETED, true).apply();
        }
        manualSetupStep = ui.manualSetupStep;
        render(ui);
    }

    /** Reads everything one pass over the screen depends on. */
    private MainUi.Inputs readUiInputs() {
        MainUi.Inputs in = new MainUi.Inputs();
        // One snapshot for the whole pass, so the screen never mixes two states.
        in.st = BridgeState.get();
        in.tailnetOnly = Prefs.MODE_TAILNET.equals(Prefs.networkMode(this));
        in.paused = Prefs.isPaused(this);

        in.notifOk = notificationsAllowed();
        in.accessOk = PhoneAccessibilityService.instance != null;
        in.listenerOk = NotificationBridgeService.instance != null;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        in.batteryOk = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        BridgeService.refreshPowerAndDataState(this);

        in.setupCompletedOnce = getSharedPreferences(Prefs.PREFS, MODE_PRIVATE)
                .getBoolean(Prefs.KEY_SETUP_COMPLETED, false);
        in.activeTab = activeTab;
        in.manualSetupStep = manualSetupStep;
        in.checksExpanded = checksExpanded;
        in.sdk = Build.VERSION.SDK_INT;
        in.elapsedNow = SystemClock.elapsedRealtime();
        in.nowSeconds = System.currentTimeMillis() / 1000L;
        in.pairingCode = Prefs.getPairingCode(this);
        in.guardOn = Prefs.sensitiveGuardEnabled(this);
        in.overlayOn = Prefs.showOverlayEnabled(this);
        in.webhookConfigured = !Prefs.webhookUrl(this).isEmpty();
        in.webhookTesting = webhookTesting;
        return in;
    }

    /** Draws what {@link MainUi} worked out. */
    private void render(MainUi ui) {
        setupContainer.setVisibility(ui.showFirstRunSetup ? View.VISIBLE : View.GONE);
        homeContainer.setVisibility(ui.activeTab == TAB_HOME && !ui.showFirstRunSetup ? View.VISIBLE : View.GONE);
        settingsContainer.setVisibility(ui.activeTab == TAB_SETTINGS ? View.VISIBLE : View.GONE);

        styleSegTab(tabHomeBtn, ui.activeTab == TAB_HOME);
        styleSegTab(tabSettingsBtn, ui.activeTab == TAB_SETTINGS);

        // ---- First-Run Setup
        Runnable tsRun = runner(ui.tsRun);
        setText(setupProgressText, ui.done + " of 5 ready");
        setupRestrictedBox.setVisibility(
                ui.needRestricted && (ui.activeSetupIdx == 1 || ui.activeSetupIdx == 2) ? View.VISIBLE : View.GONE);

        bindStep(setupSteps[0], ui.notifOk ? DONE : TODO, ui.activeSetupIdx == 0,
                "Notifications",
                "Shows the persistent status notification that keeps the server alive.",
                "Allow Notifications", true, this::requestNotifications, null, null);
        bindStep(setupSteps[1], ui.accessOk ? DONE : TODO, ui.activeSetupIdx == 1,
                "Accessibility service",
                "Lets connected agents read the screen and perform taps. Turn on DroidPod Accessibility.",
                "Open Accessibility Settings", true,
                () -> open(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), null), null, null);
        bindStep(setupSteps[2], ui.listenerOk ? DONE : TODO, ui.activeSetupIdx == 2,
                "Notification access",
                "Lets agents read incoming notifications and send inline replies. Turn on DroidPod Notifications.",
                "Open Notification Access", true,
                () -> open(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS), null), null, null);
        bindStep(setupSteps[3], ui.batteryOk ? DONE : TODO, ui.activeSetupIdx == 3,
                "Battery optimization",
                "Prevents Android from freezing the server while the device sits idle.",
                "Allow Background Use", true, this::requestBatteryExemption, null, null);
        bindStep(setupSteps[4], ui.tsState, ui.activeSetupIdx == 4,
                ui.tsTitle, ui.tsDesc, ui.tsAction, ui.tsPrimary, tsRun, ui.tsSubDone, ui.tsSubProgress);
        tailnetSwitchHint.setVisibility(!ui.live && !ui.tailnetOnly ? View.VISIBLE : View.GONE);

        // ---- Home Hero Banner
        styleBanner(surfaceOf(ui.bannerTone), strokeOf(ui.bannerTone));
        showStatusIndicator(ui.spinning, textOf(ui.indicatorTone));
        statusTitle.setTextColor(textOf(ui.titleTone));
        setText(statusTitle, ui.statusTitle);
        setText(statusDetail, ui.statusDetail);
        setText(statusActionBtn, ui.statusAction);
        styleButton(statusActionBtn, ui.statusPrimary);
        Runnable statusRun = runner(ui.statusRun);
        statusActionBtn.setOnClickListener(v -> statusRun.run());

        // Home warning banner when a permission drops, Tailscale key expiry is
        // close, or Android killed the app.
        if (ui.warningVisible) {
            warningBanner.setVisibility(View.VISIBLE);
            setText(warningText, ui.warningText);
            setText(warningActionBtn, ui.warningAction);
            Runnable warningRun = runner(ui.warningRun);
            warningActionBtn.setOnClickListener(v -> warningRun.run());
        } else {
            warningBanner.setVisibility(View.GONE);
        }

        // Home Connect & Access cards
        setText(codeText, ui.codeText);
        if (ui.pairingLockText != null) {
            setText(pairingLockText, ui.pairingLockText);
            pairingLockBox.setVisibility(View.VISIBLE);
        } else {
            pairingLockBox.setVisibility(View.GONE);
        }

        connectionNames.setVisibility(ui.connectionNames == null ? View.GONE : View.VISIBLE);
        if (ui.connectionNames != null) setText(connectionNames, ui.connectionNames);
        setText(urlText, ui.urlText);
        urlText.setTextColor(ui.hasUrl ? TEXT : TEXT_DIM);
        setEnabled(copyUrlLink, ui.hasUrl);
        setEnabled(shareUrlLink, ui.hasUrl);

        agentGuide.setVisibility(ui.setupPrompt != null || ui.firstPrompt != null ? View.VISIBLE : View.GONE);
        if (ui.agentHint != null) setText(agentHint, ui.agentHint);
        bindPrompt(setupPromptButton, ui.setupPrompt);
        bindPrompt(firstPromptButton, ui.firstPrompt);

        setText(clientsText, ui.clientsText);
        setEnabled(revokeButton, ui.canRevoke);
        renderClientsList(ui.clientList);
        if (guardSwitch.isChecked() != ui.guardOn) {
            guardSwitch.setChecked(ui.guardOn);
        }
        if (overlaySwitch.isChecked() != ui.overlayOn) {
            overlaySwitch.setChecked(ui.overlayOn);
        }

        // ---- Settings views
        styleModeSegment(modeFunnelSeg, !ui.tailnetOnly);
        styleModeSegment(modeTailnetSeg, ui.tailnetOnly);

        setText(webhookBadge, ui.webhookBadge);
        webhookBadge.setTextColor(textOf(ui.webhookBadgeTone));
        setText(webhookStatus, ui.webhookLine);
        webhookStatus.setTextColor(textOf(ui.webhookLineTone));
        setEnabled(webhookTestButton, ui.webhookTestEnabled);

        checksListBox.setVisibility(ui.showChecks ? View.VISIBLE : View.GONE);
        setText(checksSummaryText, ui.checksSummary);
        checksSummaryText.setTextColor(textOf(ui.checksTone));
        settingsRestrictedBox.setVisibility(ui.needRestricted ? View.VISIBLE : View.GONE);

        bindStep(settingsSteps[0], ui.notifOk ? DONE : TODO, !ui.notifOk,
                "Notifications", "Keeps the server status notification visible.",
                "Allow", false, this::requestNotifications, null, null);
        bindStep(settingsSteps[1], ui.accessOk ? DONE : TODO, !ui.accessOk,
                "Accessibility service", "Turn on DroidPod Accessibility to read and operate the screen.",
                "Open Settings", false,
                () -> open(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), null), null, null);
        bindStep(settingsSteps[2], ui.listenerOk ? DONE : TODO, !ui.listenerOk,
                "Notification access", "Turn on DroidPod Notifications to read and reply to notifications.",
                "Open Settings", false,
                () -> open(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS), null), null, null);
        bindStep(settingsSteps[3], ui.batteryOk ? DONE : TODO, !ui.batteryOk,
                "Battery optimization", "Allow unrestricted background operation.",
                "Allow", false, this::requestBatteryExemption, null, null);
        bindStep(settingsSteps[4], ui.tsState, !ui.live,
                ui.tsTitle, ui.tsDesc, ui.tsAction, ui.tsPrimary, tsRun, ui.tsSubDone, ui.tsSubProgress);
    }

    /** What a tap on a button {@link MainUi} described does. Null when there is nothing to tap. */
    private Runnable runner(MainUi.Action action) {
        if (action == null) return null;
        String url = action.url;
        switch (action.act) {
            case TOGGLE_PAUSE:
                return this::togglePause;
            case OPEN_TAILSCALE:
                return () -> openTailscale(url);
            case OPEN_WEB:
                return () -> open(new Intent(Intent.ACTION_VIEW, Uri.parse(url)), null);
            case SHOW_CHECKS:
                return () -> {
                    checksExpanded = true;
                    selectTab(TAB_SETTINGS);
                };
            case DISMISS_KILL_NOTICE:
                return () -> {
                    BridgeService.dismissBackgroundKillNotice(this);
                    updateUi();
                };
            default:
                throw new IllegalStateException("No handler for " + action.act);
        }
    }

    private static int textOf(MainUi.Tone tone) {
        switch (tone) {
            case GREEN:
                return GREEN_TEXT;
            case AMBER:
                return AMBER_TEXT;
            case DIM:
                return TEXT_DIM;
            default:
                return TEXT;
        }
    }

    private static int surfaceOf(MainUi.Tone tone) {
        switch (tone) {
            case GREEN:
                return GREEN_SURFACE;
            case AMBER:
                return AMBER_SURFACE;
            default:
                return SURFACE;
        }
    }

    private static int strokeOf(MainUi.Tone tone) {
        switch (tone) {
            case GREEN:
                return GREEN_STROKE;
            case AMBER:
                return AMBER_STROKE;
            default:
                return STROKE;
        }
    }

    private void bindStep(SetupStep step, int state, boolean expanded, String title,
                          String desc, String actionLabel, boolean primary, Runnable run,
                          String subDone, String subProgress) {
        step.setTitle(title);
        step.set(state, expanded, desc, actionLabel, primary, run, subDone, subProgress);
    }

    private boolean notificationsAllowed() {
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        }
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        return nm == null || nm.areNotificationsEnabled();
    }

    private String appVersionName() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return TextUtils.isEmpty(v) ? "0.7.1" : v;
        } catch (Exception e) {
            return "0.7.1";
        }
    }

    // ---- Actions ----------------------------------------------------------

    private void requestNotifications() {
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
        } else {
            openNotificationSettings();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_NOTIFICATIONS || Build.VERSION.SDK_INT < 33) return;
        boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (!granted && !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
            openNotificationSettings();
        }
        updateUi();
    }

    private void openNotificationSettings() {
        Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
        i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        open(i, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri()));
    }

    private void requestBatteryExemption() {
        open(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri()),
                new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
    }

    private void togglePause() {
        boolean pause = !Prefs.isPaused(this);
        BridgeService.setPaused(this, pause);
        updateUi();
        Toast.makeText(this, pause ? "Paused. Remote access is off."
                : "Resumed. Connected clients can reach this phone again.", Toast.LENGTH_SHORT).show();
    }

    private void renderClientsList(List<BridgeState.ConnectedClient> clients) {
        if (clients == null || clients.isEmpty()) {
            clientsListBox.setVisibility(View.GONE);
            if (!lastClientsSignature.isEmpty()) {
                clientsListBox.removeAllViews();
                lastClientsSignature = "";
            }
            return;
        }
        clientsListBox.setVisibility(View.VISIBLE);
        StringBuilder sig = new StringBuilder();
        for (BridgeState.ConnectedClient c : clients) {
            sig.append(c.clientId).append('|').append(c.clientName).append('|').append(c.createdAt)
                    .append('|').append(revokingClientIds.contains(c.clientId) ? '1' : '0').append('\n');
        }
        String nextSig = sig.toString();
        if (nextSig.equals(lastClientsSignature)) return;
        lastClientsSignature = nextSig;

        clientsListBox.removeAllViews();
        for (int i = 0; i < clients.size(); i++) {
            if (i > 0) {
                View sep = new View(this);
                sep.setBackgroundColor(STROKE);
                clientsListBox.addView(sep, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
            }
            BridgeState.ConnectedClient c = clients.get(i);
            clientsListBox.addView(buildClientRow(c));
        }
    }

    private View buildClientRow(BridgeState.ConnectedClient c) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(8), dp(10), dp(8));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        TextView nameView = text(c.clientName, 14, TEXT, true);
        nameView.setSingleLine(true);
        nameView.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(nameView);

        String sub = formatClientMeta(c);
        TextView metaView = text(sub, 12, TEXT_DIM, false);
        metaView.setSingleLine(true);
        metaView.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(metaView, topMargin(2));

        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        boolean revoking = revokingClientIds.contains(c.clientId);
        TextView revokeLink = inlineAction(revoking ? "Revoking…" : "Revoke", RED, true);
        setEnabled(revokeLink, !revoking);
        revokeLink.setContentDescription("Revoke " + c.clientName);
        revokeLink.setOnClickListener(v -> confirmRevokeClient(c));
        LinearLayout.LayoutParams rlp = wrap();
        rlp.leftMargin = dp(8);
        row.addView(revokeLink, rlp);
        return row;
    }

    private static String formatClientMeta(BridgeState.ConnectedClient c) {
        String id = shortClientId(c.clientId);
        if (c.createdAt <= 0L) return id;
        String date = new SimpleDateFormat("MMM d, HH:mm", Locale.US).format(new Date(c.createdAt * 1000L));
        return "Paired " + date + " · " + id;
    }

    private static String shortClientId(String id) {
        if (id == null) return "";
        return id.length() > 14 ? id.substring(0, 14) + "…" : id;
    }

    private void confirmRevokeClient(BridgeState.ConnectedClient c) {
        new AlertDialog.Builder(this)
                .setTitle("Revoke " + c.clientName + "?")
                .setMessage("This client loses access right away. "
                        + "To connect again, it has to be approved with the pairing code.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Revoke", (dialog, which) -> revokeClient(c))
                .show();
    }

    private void revokeClient(BridgeState.ConnectedClient c) {
        if (!revokingClientIds.add(c.clientId)) return;
        updateUi();
        new Thread(() -> {
            String message;
            try {
                boolean revoked = ControlClient.revokeClient(c.clientId);
                message = revoked ? "Revoked " + c.clientName + "."
                        : c.clientName + " was already revoked.";
            } catch (Exception e) {
                message = "Could not reach the server. Nothing was revoked; try again in a moment.";
            }
            final String toast = message;
            runOnUiThread(() -> {
                revokingClientIds.remove(c.clientId);
                Toast.makeText(this, toast, Toast.LENGTH_LONG).show();
                ControlClient.pollControl(this);
                updateUi();
            });
        }, "droidpod-revoke-one").start();
    }

    private void unlockPairing() {
        setEnabled(pairingUnlockLink, false);
        new Thread(() -> {
            String message;
            try {
                ControlClient.unlockPairing();
                message = "Pairing unlocked. Enter the code again on the consent page.";
            } catch (Exception e) {
                message = "Could not reach the server. Pairing is still locked; try again in a moment.";
            }
            final String toast = message;
            runOnUiThread(() -> {
                Toast.makeText(this, toast, Toast.LENGTH_LONG).show();
                setEnabled(pairingUnlockLink, true);
                ControlClient.pollControl(this);
                updateUi();
            });
        }, "droidpod-pairing-unlock").start();
    }

    private void confirmRevokeAll() {
        new AlertDialog.Builder(this)
                .setTitle("Revoke all clients?")
                .setMessage("Every connected client loses access right away. "
                        + "To connect again, a client has to be approved with the pairing code.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Revoke All", (dialog, which) -> revokeAll())
                .show();
    }

    private void revokeAll() {
        setEnabled(revokeButton, false);
        new Thread(() -> {
            String message;
            try {
                int revoked = ControlClient.revokeAll();
                message = revoked == 1 ? "Revoked 1 client." : "Revoked " + revoked + " clients.";
            } catch (Exception e) {
                message = "Could not reach the server. Nothing was revoked; try again in a moment.";
            }
            final String toast = message;
            runOnUiThread(() -> {
                Toast.makeText(this, toast, Toast.LENGTH_LONG).show();
                ControlClient.pollControl(this);
                updateUi();
            });
        }, "droidpod-revoke").start();
    }

    private void saveHostname() {
        String host = SetupExtras.cleanHostname(hostInput.getText().toString());
        if (host.isEmpty()) {
            Toast.makeText(this, "Use letters, digits and hyphens.", Toast.LENGTH_SHORT).show();
            return;
        }
        hostInput.setText(host);
        hostInput.clearFocus();
        Intent svc = new Intent(this, BridgeService.class);
        svc.putExtra(Prefs.KEY_HOSTNAME, host);
        svc.putExtra(BridgeService.EXTRA_FORCE_RESTART, true);
        startForegroundService(svc);
        Toast.makeText(this, "Restarting as " + host, Toast.LENGTH_SHORT).show();
    }

    private void switchMode(String mode) {
        if (mode.equals(Prefs.networkMode(this))) return;
        BridgeService.setNetworkMode(this, mode);
        updateUi();
        Toast.makeText(this, Prefs.MODE_TAILNET.equals(mode)
                ? "Tailnet Only. Restarting; public access is off."
                : "Public Funnel. Restarting; the MCP URL is public again.", Toast.LENGTH_SHORT).show();
    }

    /** Stores what the webhook fields hold. Returns false, with a toast, when the URL cannot be used. */
    private boolean saveWebhook(boolean announce) {
        String url = webhookUrlInput.getText().toString().trim();
        String secret = webhookSecretInput.getText().toString().trim();
        String packages = webhookPackagesInput.getText().toString().trim();
        if (!url.isEmpty() && !Prefs.looksLikeWebhookUrl(url)) {
            Toast.makeText(this, "Enter a full http:// or https:// URL.", Toast.LENGTH_SHORT).show();
            return false;
        }
        Prefs.saveWebhook(this, url, secret, packages);
        webhookUrlInput.setText(url);
        webhookSecretInput.setText(secret);
        webhookPackagesInput.setText(Prefs.webhookPackages(this));
        for (EditText e : new EditText[] {webhookUrlInput, webhookSecretInput, webhookPackagesInput}) {
            e.clearFocus();
        }
        if (announce) {
            Toast.makeText(this, url.isEmpty() ? "Webhook is off." : "Webhook saved.", Toast.LENGTH_SHORT).show();
        }
        updateUi();
        return true;
    }

    /** Saves the fields first, so the test always exercises what is on screen. */
    private void sendTestWebhook() {
        if (webhookTesting || !saveWebhook(false)) return;
        if (Prefs.webhookUrl(this).isEmpty()) {
            Toast.makeText(this, "Add a webhook URL first.", Toast.LENGTH_SHORT).show();
            return;
        }
        webhookTesting = true;
        updateUi();
        new Thread(() -> {
            Webhooks.sendTestWebhook(this);
            runOnUiThread(() -> {
                webhookTesting = false;
                updateUi();
            });
        }, "droidpod-webhook-test").start();
    }

    private void bindPrompt(Button button, String prompt) {
        button.setVisibility(prompt == null ? View.GONE : View.VISIBLE);
        button.setOnClickListener(prompt == null ? null : v -> copy("Agent prompt", prompt, false));
    }

    private void copy(String what, String value, boolean sensitive) {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm == null || value == null || value.isEmpty()) return;
        ClipData clip = ClipData.newPlainText(what, value);
        if (sensitive && Build.VERSION.SDK_INT >= 33) {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
        }
        cm.setPrimaryClip(clip);
        if (Build.VERSION.SDK_INT < 33) {
            Toast.makeText(this, what + " copied", Toast.LENGTH_SHORT).show();
        }
    }

    /** Opens a sign-in or help link, and only one that is on tailscale.com over https. */
    private void openTailscale(String url) {
        if (!SafeUrls.isTailscale(url)) {
            Toast.makeText(this, "That link is not a Tailscale link, so it was not opened.", Toast.LENGTH_SHORT).show();
            return;
        }
        open(new Intent(Intent.ACTION_VIEW, Uri.parse(url)), null);
    }

    private void open(Intent intent, Intent fallback) {
        try {
            startActivity(intent);
        } catch (RuntimeException e) {
            if (fallback != null) {
                open(fallback, null);
            } else {
                Toast.makeText(this, "Could not open that screen on this device.", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private Uri packageUri() {
        return Uri.parse("package:" + getPackageName());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIncomingIntent(intent);
    }

    /**
     * Tailscale settings can arrive as extras on the intent that opens the
     * app, which is how adb provisions a device. This is the launcher
     * activity, so any other app on the phone can send the same intent: the
     * settings are only offered here, and applied when the user confirms.
     */
    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        String rawHost = intent.getStringExtra(Prefs.KEY_HOSTNAME);
        String rawKey = intent.getStringExtra(Prefs.KEY_AUTHKEY);
        if (rawHost == null && rawKey == null) return;
        // Offer them once: not again when the activity is rebuilt.
        intent.removeExtra(Prefs.KEY_HOSTNAME);
        intent.removeExtra(Prefs.KEY_AUTHKEY);

        String host = SetupExtras.cleanHostname(rawHost);
        String key = rawKey == null ? "" : rawKey.trim();
        if (!key.isEmpty() && !SetupExtras.isAuthKey(key)) {
            Toast.makeText(this, "Ignored setup data that is not a Tailscale auth key.", Toast.LENGTH_LONG).show();
            key = "";
        }
        SharedPreferences sp = getSharedPreferences(Prefs.PREFS, MODE_PRIVATE);
        boolean newHost = !host.isEmpty()
                && !host.equals(sp.getString(Prefs.KEY_HOSTNAME, Prefs.DEFAULT_HOSTNAME));
        if (!newHost && key.isEmpty()) return;
        if (pendingSetupDialog != null) pendingSetupDialog.dismiss();

        StringBuilder message = new StringBuilder("Something outside the app (adb, or another app on this phone) asked to change DroidPod's Tailscale settings:\n");
        if (newHost) message.append("\n• Hostname: ").append(host);
        if (!key.isEmpty()) {
            message.append("\n• A Tailscale auth key. This phone will join the tailnet the key belongs to.");
        }
        message.append("\n\nApply only if you started this yourself. The server restarts.");
        final String applyHost = newHost ? host : null;
        final String applyKey = key.isEmpty() ? null : key;
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Apply Tailscale settings?")
                .setMessage(message.toString())
                .setCancelable(false)
                .setNegativeButton("Ignore", null)
                .setPositiveButton("Apply", (d, which) -> {
                    if (applyHost != null && hostInput != null) hostInput.setText(applyHost);
                    BridgeService.start(this, applyHost, applyKey);
                })
                .create();
        dialog.setOnDismissListener(d -> {
            if (pendingSetupDialog == d) pendingSetupDialog = null;
        });
        dialog.show();
        // A window drawn over the dialog must not be able to pass a tap on to it.
        if (dialog.getWindow() != null) dialog.getWindow().getDecorView().setFilterTouchesWhenObscured(true);
        for (int which : new int[] {AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE}) {
            Button b = dialog.getButton(which);
            if (b != null) b.setFilterTouchesWhenObscured(true);
        }
        pendingSetupDialog = dialog;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!BridgeState.get().serviceRunning) BridgeService.ensureStarted(this);
        BridgeService.refreshPowerAndDataState(this);
        BridgeService.refreshAlertNotification(this);
        handler.post(refresher);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(refresher);
    }

    // ---- View helpers -----------------------------------------------------

    /** Progressive setup row: aligned vertical rail across completed rows and active card. */
    private final class SetupStep {
        final LinearLayout view;
        final TextView icon;
        final TextView titleView;
        final TextView desc;
        final LinearLayout progressBox;
        final LinearLayout subDoneRow;
        final TextView subDoneText;
        final LinearLayout subWaitRow;
        final TextView subWaitText;
        final Button action;
        private Runnable onAction;
        private int shownState = -1;
        private boolean shownExpanded = false;

        SetupStep(int index, String title, Runnable onHeaderTap) {
            view = new LinearLayout(MainActivity.this);
            view.setOrientation(LinearLayout.VERTICAL);

            LinearLayout header = new LinearLayout(MainActivity.this);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setMinimumHeight(dp(36));

            icon = new TextView(MainActivity.this);
            icon.setGravity(Gravity.CENTER);
            icon.setTextSize(11);
            icon.setTypeface(Typeface.DEFAULT_BOLD);
            icon.setIncludeFontPadding(false);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(22), dp(22));
            ilp.rightMargin = dp(12);
            header.addView(icon, ilp);

            titleView = text(index + ". " + title, 14, TEXT, true);
            header.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            view.addView(header);

            desc = text("", 13, TEXT_DIM, false);
            desc.setLineSpacing(dp(2), 1f);
            LinearLayout.LayoutParams dlp = topMargin(8);
            dlp.leftMargin = dp(34);
            view.addView(desc, dlp);

            // Multi-stage progress block (used while connecting / issuing ACME TLS certificate).
            progressBox = new LinearLayout(MainActivity.this);
            progressBox.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams plp = topMargin(10);
            plp.leftMargin = dp(34);
            view.addView(progressBox, plp);

            subDoneRow = new LinearLayout(MainActivity.this);
            subDoneRow.setOrientation(LinearLayout.HORIZONTAL);
            subDoneRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView check = new TextView(MainActivity.this);
            check.setText("✓");
            check.setTextSize(12);
            check.setTextColor(GREEN_TEXT);
            check.setTypeface(Typeface.DEFAULT_BOLD);
            LinearLayout.LayoutParams clp = wrap();
            clp.rightMargin = dp(8);
            subDoneRow.addView(check, clp);
            subDoneText = text("", 13, TEXT, true);
            subDoneRow.addView(subDoneText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            progressBox.addView(subDoneRow);

            subWaitRow = new LinearLayout(MainActivity.this);
            subWaitRow.setOrientation(LinearLayout.HORIZONTAL);
            subWaitRow.setGravity(Gravity.CENTER_VERTICAL);
            ProgressBar spin = makeSpinner(GREEN_TEXT);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(dp(15), dp(15));
            slp.rightMargin = dp(8);
            subWaitRow.addView(spin, slp);
            subWaitText = text("", 13, TEXT_DIM, false);
            subWaitText.setLineSpacing(dp(2), 1f);
            subWaitRow.addView(subWaitText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            progressBox.addView(subWaitRow, topMargin(6));

            action = button("", true);
            action.setMinWidth(dp(180));
            action.setMinimumWidth(dp(180));
            action.setPadding(dp(20), 0, dp(20), 0);
            action.setOnClickListener(v -> {
                if (onAction != null) onAction.run();
            });
            LinearLayout.LayoutParams alp = topMargin(12, true);
            alp.leftMargin = dp(34);
            view.addView(action, alp);

            if (onHeaderTap != null) {
                header.setOnClickListener(v -> onHeaderTap.run());
            }
        }

        void setTitle(String title) {
            setText(titleView, title);
        }

        void set(int state, boolean expanded, String description, String actionLabel, boolean primary,
                 Runnable run, String subDone, String subProgress) {
            boolean showDetail = expanded && state != DONE;
            if (state != shownState || showDetail != shownExpanded) {
                shownState = state;
                shownExpanded = showDetail;

                GradientDrawable cardBg = new GradientDrawable();
                cardBg.setCornerRadius(dp(12));
                if (showDetail) {
                    cardBg.setColor(SURFACE);
                    cardBg.setStroke(dp(1), state == TODO ? BUTTON_STROKE : STROKE);
                    view.setPadding(dp(16), dp(14), dp(16), dp(16));
                } else {
                    cardBg.setColor(Color.TRANSPARENT);
                    // Keep the exact same horizontal inset as active cards so all 5 icons share one vertical axis.
                    view.setPadding(dp(16), dp(6), dp(16), dp(6));
                }
                view.setBackground(cardBg);

                GradientDrawable ibg = new GradientDrawable();
                ibg.setShape(GradientDrawable.OVAL);
                if (state == DONE) {
                    ibg.setColor(GREEN_PRIMARY);
                    icon.setText("✓");
                    icon.setTextColor(Color.WHITE);
                    titleView.setTextColor(TEXT_DIM);
                } else if (showDetail) {
                    ibg.setColor(Color.TRANSPARENT);
                    ibg.setStroke(dp(2), state == TODO ? GREEN : GREEN_TEXT);
                    icon.setText("");
                    titleView.setTextColor(TEXT);
                } else {
                    ibg.setColor(Color.TRANSPARENT);
                    ibg.setStroke(dp(1.5f), 0xFF484F58);
                    icon.setText("");
                    titleView.setTextColor(TEXT_DIM);
                }
                icon.setBackground(ibg);
            }

            boolean showDesc = showDetail && description != null;
            desc.setVisibility(showDesc ? View.VISIBLE : View.GONE);
            if (showDesc) setText(desc, description);

            boolean showProgress = showDetail && (subDone != null || subProgress != null);
            progressBox.setVisibility(showProgress ? View.VISIBLE : View.GONE);
            if (showProgress) {
                boolean hasDone = subDone != null;
                subDoneRow.setVisibility(hasDone ? View.VISIBLE : View.GONE);
                if (hasDone) setText(subDoneText, subDone);
                boolean hasWait = subProgress != null;
                subWaitRow.setVisibility(hasWait ? View.VISIBLE : View.GONE);
                if (hasWait) {
                    setText(subWaitText, subProgress);
                    ((LinearLayout.LayoutParams) subWaitRow.getLayoutParams()).topMargin = hasDone ? dp(6) : 0;
                }
            }

            boolean showAction = showDetail && state == TODO && actionLabel != null;
            action.setVisibility(showAction ? View.VISIBLE : View.GONE);
            if (showAction) {
                setText(action, actionLabel);
                styleButton(action, primary);
            }
            onAction = run;
        }
    }

    private ProgressBar makeSpinner(int tintColor) {
        ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        pb.setIndeterminate(true);
        pb.setIndeterminateTintList(ColorStateList.valueOf(tintColor));
        return pb;
    }

    private void styleBanner(int fill, int stroke) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(fill);
        bg.setStroke(dp(1), stroke);
        statusBanner.setBackground(bg);
    }

    private void showStatusIndicator(boolean spinning, int color) {
        statusSpinner.setVisibility(spinning ? View.VISIBLE : View.GONE);
        statusDot.setVisibility(spinning ? View.GONE : View.VISIBLE);
        if (spinning) {
            statusSpinner.setIndeterminateTintList(ColorStateList.valueOf(color));
        } else {
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            bg.setColor(color);
            statusDot.setBackground(bg);
        }
    }

    private void styleSegTab(TextView tab, boolean active) {
        Object cur = tab.getTag();
        if (cur != null && (Boolean) cur == active) return;
        tab.setTag(active);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(7));
        bg.setColor(active ? 0xFF2D333B : Color.TRANSPARENT);
        tab.setBackground(bg);
        tab.setTextColor(active ? Color.WHITE : TEXT_DIM);
    }

    private TextView modeSegment(String label) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(13);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(44));
        t.setPadding(dp(10), dp(10), dp(10), dp(10));
        return t;
    }

    private void styleModeSegment(TextView seg, boolean active) {
        Object cur = seg.getTag();
        if (cur != null && (Boolean) cur == active) return;
        seg.setTag(active);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(7));
        bg.setColor(active ? GREEN_PRIMARY : Color.TRANSPARENT);
        seg.setBackground(bg);
        seg.setTextColor(active ? Color.WHITE : TEXT_DIM);
    }

    private TextView inlineAction(String label, int color, boolean trailing) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(13);
        t.setTextColor(color);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setMinHeight(dp(44));
        t.setGravity(Gravity.CENTER);
        // Align the trailing inline link flush with the card's right edge (matching Pause / Revoke All / Switch).
        t.setPadding(dp(10), dp(8), trailing ? dp(2) : dp(10), dp(8));
        return t;
    }

    private View settingRow(String title, TextView detail, View control) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.addView(text(title, 14, TEXT, true));
        col.addView(detail, topMargin(2));

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams clp = wrap();
        clp.leftMargin = dp(12);
        row.addView(control, clp);
        return row;
    }

    private void addDivider(LinearLayout card, int topDp) {
        View divider = new View(this);
        divider.setBackgroundColor(STROKE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        lp.topMargin = dp(topDp);
        card.addView(divider, lp);
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(SURFACE);
        bg.setStroke(dp(1), STROKE);
        card.setBackground(bg);
        return card;
    }

    private EditText field(String value, String hint, int inputType) {
        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setInputType(inputType);
        e.setText(value);
        e.setHint(hint);
        e.setHintTextColor(HINT);
        e.setTextColor(TEXT);
        e.setTextSize(14);
        e.setTypeface(Typeface.MONOSPACE);
        e.setImeOptions(EditorInfo.IME_ACTION_DONE);
        e.setPadding(dp(12), 0, dp(12), 0);
        e.setMinHeight(dp(48));
        e.setMinimumHeight(dp(48));
        if (Build.VERSION.SDK_INT >= 26) e.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        e.setOnFocusChangeListener((v, focused) -> {
            if (focused) revealFocusedField();
        });
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(8));
        bg.setColor(BG);
        bg.setStroke(dp(1), BUTTON_STROKE);
        e.setBackground(bg);
        return e;
    }

    private void revealFocusedField() {
        if (keyboardHeight <= 0) return;
        scroll.post(() -> {
            View focused = getCurrentFocus();
            if (!(focused instanceof EditText) || keyboardHeight <= 0) return;
            Rect r = new Rect(0, 0, focused.getWidth(), focused.getHeight());
            scroll.offsetDescendantRectToMyCoords(focused, r);
            int top = scroll.getScrollY() + scroll.getPaddingTop() + dp(36);
            int bottom = scroll.getScrollY() + scroll.getHeight() - keyboardHeight - dp(16);
            if (r.bottom > bottom) {
                scroll.smoothScrollBy(0, r.bottom - bottom);
            } else if (r.top < top) {
                scroll.smoothScrollBy(0, r.top - top);
            }
        });
    }

    private LinearLayout.LayoutParams fieldParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        lp.topMargin = dp(6);
        return lp;
    }

    private TextView text(String value, int sp, int color, boolean medium) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (medium) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    private Button button(String label, boolean primary) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(44));
        b.setMinimumHeight(dp(44));
        b.setPadding(dp(14), 0, dp(14), 0);
        b.setStateListAnimator(null);
        styleButton(b, primary);
        return b;
    }

    private Button dangerButton(String label) {
        Button b = button(label, false);
        b.setTextColor(RED);
        b.setTag(null);
        return b;
    }

    private void styleButton(Button b, boolean primary) {
        Object current = b.getTag();
        if (current != null && (Boolean) current == primary) return;
        b.setTag(primary);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(9));
        bg.setColor(primary ? GREEN_PRIMARY : BUTTON);
        if (!primary) bg.setStroke(dp(1), BUTTON_STROKE);
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(dp(9));
        mask.setColor(Color.WHITE);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), bg, mask));
        b.setTextColor(primary ? Color.WHITE : TEXT);
    }

    private LinearLayout buttonRow(Button first, Button second) {
        LinearLayout row = new LinearLayout(this);
        row.addView(first, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(8);
        row.addView(second, lp);
        return row;
    }

    private static void setText(TextView view, String value) {
        if (!value.contentEquals(view.getText())) view.setText(value);
    }

    private static void setEnabled(View v, boolean enabled) {
        v.setEnabled(enabled);
        v.setAlpha(enabled ? 1f : 0.4f);
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | (alpha << 24);
    }

    private LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams topMargin(int dps) {
        return topMargin(dps, false);
    }

    private LinearLayout.LayoutParams topMargin(int dps, boolean wrapWidth) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                wrapWidth ? ViewGroup.LayoutParams.WRAP_CONTENT : ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(dps);
        return lp;
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
