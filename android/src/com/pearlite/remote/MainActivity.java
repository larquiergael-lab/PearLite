package com.pearlite.remote;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.Editable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * The whole app: one activity with a Connect screen (UDP discovery, manual
 * address, PIN pairing) and a Player screen that mirrors Pear Lite's mini
 * player. Networking follows docs/phone-remote.md v1.
 */
public final class MainActivity extends Activity {

    private static final long POLL_INTERVAL_MS = 1000;
    private static final long TICK_INTERVAL_MS = 250;
    private static final int VOLUME_STEP = 5;
    private static final int DEFAULT_PORT = 8765;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService net = Executors.newFixedThreadPool(4, new ThreadFactory() {
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "pearlite-net");
            thread.setDaemon(true);
            return thread;
        }
    });

    private FrameLayout root;
    private ArtworkLoader artLoader;
    private Discovery discovery;

    // ---- connection state ----
    private RemoteClient client;
    private String connectedHost = "";
    private int connectedPort = DEFAULT_PORT;
    private String connectedDevice = "";
    private RemoteClient.Playback playback = RemoteClient.Playback.empty();
    private long stateAtElapsed;
    private boolean polling;
    private boolean pollInFlight;
    private boolean playerShown;
    private boolean connecting;
    private boolean resumed;
    private boolean destroyed;
    private boolean draggingSeek;
    private String currentArtUrl = "";

    // ---- connect screen ----
    private ScrollView connectScreen;
    private LinearLayout discoveredContainer;
    private LinearLayout idleHintBox;
    private LinearLayout lastDeviceCard;
    private TextView lastDeviceName;
    private TextView lastDeviceAddress;
    private EditText manualAddress;
    private LinearLayout connectStatusBox;
    private ProgressBar connectStatusSpinner;
    private TextView connectStatusText;
    private ProgressBar scanSpinner;
    private TextView scanLabel;
    private final Map<String, Discovery.Device> discovered = new LinkedHashMap<String, Discovery.Device>();

    // ---- player screen ----
    private View playerScreen;
    private FrameLayout artWrap;
    private ImageView artView;
    private ImageView artPlaceholder;
    private TextView titleView;
    private TextView artistView;
    private TextView albumView;
    private SeekBar seekBar;
    private TextView elapsedView;
    private TextView durationView;
    private FrameLayout toggleButton;
    private ImageView toggleIcon;
    private View prevButton;
    private View nextButton;
    private View backTenButton;
    private View forwardTenButton;
    private SeekBar volumeBar;
    private TextView volumeLabel;
    private ImageView muteButton;
    private TextView chipText;
    private View statusDot;
    private LinearLayout errorBanner;
    private TextView errorText;
    private TextView footer;
    private int artSizePx;

    private Dialog pinDialog;

    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!polling || !playerShown || client == null || destroyed) {
                return;
            }
            pollNow();
            main.postDelayed(this, POLL_INTERVAL_MS);
        }
    };

    private final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            if (!polling || !playerShown || destroyed) {
                return;
            }
            updateProgress();
            main.postDelayed(this, TICK_INTERVAL_MS);
        }
    };

    private final Runnable refreshRunnable = new Runnable() {
        @Override
        public void run() {
            pollNow();
        }
    };

    private final Discovery.Listener discoveryListener = new Discovery.Listener() {
        @Override
        public void onDeviceFound(Discovery.Device device) {
            handleDeviceFound(device);
        }
    };

    // =============================================================== lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(0xFF0F0F0F);
        getWindow().setNavigationBarColor(0xFF0F0F0F);
        artLoader = new ArtworkLoader();

        root = new FrameLayout(this);
        root.setBackgroundColor(Ui.BG_PAGE);
        setContentView(root);

        buildConnectScreen();
        buildPlayerScreen();

        boolean restoredPlayer = false;
        if (savedInstanceState != null && savedInstanceState.getBoolean("player", false)) {
            String host = savedInstanceState.getString("host", "");
            int port = savedInstanceState.getInt("port", DEFAULT_PORT);
            String token = Prefs.token(this, host, port);
            if (!host.isEmpty() && token != null) {
                RemoteClient restored = new RemoteClient(host, port);
                restored.setToken(token);
                client = restored;
                connectedHost = host;
                connectedPort = port;
                connectedDevice = savedInstanceState.getString("device", "");
                playback = playbackFromBundle(savedInstanceState);
                stateAtElapsed = SystemClock.elapsedRealtime();
                restoredPlayer = true;
            }
        }

        if (restoredPlayer) {
            showPlayerScreen();
            applyPlayback(true);
            startPolling();
        } else {
            showConnectScreen();
            autoReconnect();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (playerShown && client != null) {
            startPolling();
        } else if (!playerShown) {
            startDiscovery();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        stopPolling();
        stopDiscovery();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        stopPolling();
        stopDiscovery();
        dismissPinDialog();
        main.removeCallbacks(volumeCommit);
        main.removeCallbacks(refreshRunnable);
        net.shutdownNow();
        if (artLoader != null) {
            artLoader.shutdown();
        }
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        boolean wasPlayer = playerShown;
        root.removeAllViews();
        buildConnectScreen();
        buildPlayerScreen();
        if (wasPlayer) {
            showPlayerScreen();
            applyPlayback(true);
        } else {
            showConnectScreen();
            redrawDiscoveredDevices();
        }
    }

    @Override
    public void onBackPressed() {
        if (playerShown) {
            disconnect();
            return;
        }
        super.onBackPressed();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (playerShown && client != null) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                adjustRemoteVolume(VOLUME_STEP);
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                adjustRemoteVolume(-VOLUME_STEP);
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_VOLUME_MUTE) {
                toggleMute();
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean("player", playerShown);
        outState.putString("host", connectedHost);
        outState.putInt("port", connectedPort);
        outState.putString("device", connectedDevice);
        outState.putBoolean("p.hasTrack", playback.hasTrack);
        outState.putString("p.title", playback.title);
        outState.putString("p.artist", playback.artist);
        outState.putString("p.album", playback.album);
        outState.putString("p.art", playback.art);
        outState.putBoolean("p.playing", playback.playing);
        outState.putDouble("p.position", playback.position);
        outState.putDouble("p.duration", playback.duration);
        outState.putInt("p.volume", playback.volume);
        outState.putBoolean("p.muted", playback.muted);
        outState.putString("p.device", playback.device);
        outState.putString("p.version", playback.version);
        outState.putInt("p.api", playback.api);
    }

    private RemoteClient.Playback playbackFromBundle(Bundle bundle) {
        RemoteClient.Playback state = RemoteClient.Playback.empty();
        state.hasTrack = bundle.getBoolean("p.hasTrack", false);
        state.title = safe(bundle.getString("p.title"));
        state.artist = safe(bundle.getString("p.artist"));
        state.album = safe(bundle.getString("p.album"));
        state.art = safe(bundle.getString("p.art"));
        state.playing = bundle.getBoolean("p.playing", false);
        state.position = bundle.getDouble("p.position", 0);
        state.duration = bundle.getDouble("p.duration", 0);
        state.volume = Ui.clampInt(bundle.getInt("p.volume", 0), 0, 100);
        state.muted = bundle.getBoolean("p.muted", false);
        state.device = safe(bundle.getString("p.device"));
        state.version = safe(bundle.getString("p.version"));
        state.api = bundle.getInt("p.api", 0);
        return state;
    }

    // ========================================================= connect screen

    private void buildConnectScreen() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Ui.BG_PAGE);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);

        FrameLayout center = new FrameLayout(this);
        center.setLayoutParams(new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        scroll.addView(center);

        LinearLayout column = Ui.column(this);
        int columnWidth = buildColumnWidth();
        FrameLayout.LayoutParams columnParams = new FrameLayout.LayoutParams(
                columnWidth, ViewGroup.LayoutParams.WRAP_CONTENT);
        columnParams.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        center.addView(column, columnParams);
        column.setPadding(dp(20), dp(24), dp(20), dp(32));

        // Brand header.
        LinearLayout header = Ui.row(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.pear_logo);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        header.addView(logo, new LinearLayout.LayoutParams(dp(52), dp(52)));
        LinearLayout brand = Ui.column(this);
        brand.setPadding(dp(14), 0, 0, 0);
        brand.addView(Ui.text(this, "Pear Lite Remote", 22, Ui.TEXT, true));
        brand.addView(Ui.text(this, "Control music on your PC", 13, Ui.TEXT_DIM, false));
        header.addView(brand);
        column.addView(header);
        column.addView(Ui.spacer(this, 18));

        TextView listenOnPhone = Ui.button(this, "Listen on this phone", true);
        listenOnPhone.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_music_note, 0, 0, 0);
        listenOnPhone.setCompoundDrawablePadding(dp(8));
        listenOnPhone.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                startActivity(new Intent(MainActivity.this, LocalPlayerActivity.class));
            }
        });
        column.addView(listenOnPhone, fullWidth());
        TextView phoneHint = Ui.text(this, "Play YouTube Music here with lock-screen controls", 12, Ui.TEXT_FAINT, false);
        column.addView(phoneHint, topMargin(8));
        column.addView(Ui.spacer(this, 18));

        // Manual address stays near the top so it is reachable while nearby discovery runs.
        TextView manualLabel = Ui.text(this, "CONNECT MANUALLY", 11, Ui.TEXT_FAINT, true);
        manualLabel.setLetterSpacing(0.12f);
        column.addView(manualLabel);
        LinearLayout manualCard = Ui.row(this);
        manualCard.setGravity(Gravity.CENTER_VERTICAL);
        manualCard.setBackground(Ui.ripple(Ui.BG_SURFACE, 12, this));
        manualCard.setPadding(dp(8), dp(8), dp(8), dp(8));
        manualAddress = new EditText(this);
        manualAddress.setHint("192.168.1.10 or 192.168.1.10:8765");
        manualAddress.setHintTextColor(Ui.TEXT_FAINT);
        manualAddress.setTextColor(Ui.TEXT);
        manualAddress.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        manualAddress.setTypeface(Typeface.create(Ui.SANS, Typeface.NORMAL));
        manualAddress.setSingleLine(true);
        manualAddress.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        manualAddress.setImeOptions(EditorInfo.IME_ACTION_GO);
        manualAddress.setBackground(Ui.stroke(Ui.BG_INPUT, Ui.STROKE, 10, 1, this));
        manualAddress.setPadding(dp(12), dp(10), dp(12), dp(10));
        manualAddress.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView view, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE
                        || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                    connectManually();
                    return true;
                }
                return false;
            }
        });
        LinearLayout.LayoutParams manualParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        manualCard.addView(manualAddress, manualParams);
        TextView manualConnect = Ui.button(this, "Connect", true);
        LinearLayout.LayoutParams manualConnectParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        manualConnectParams.leftMargin = dp(8);
        manualCard.addView(manualConnect, manualConnectParams);
        manualConnect.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                connectManually();
            }
        });
        column.addView(manualCard, topMargin(10));
        column.addView(Ui.spacer(this, 14));

        // Inline status / error line.
        connectStatusBox = Ui.row(this);
        connectStatusBox.setGravity(Gravity.CENTER_VERTICAL);
        connectStatusBox.setBackground(Ui.solid(Ui.BG_SURFACE, 10, this));
        connectStatusBox.setPadding(dp(12), dp(12), dp(12), dp(12));
        connectStatusBox.setVisibility(View.GONE);
        connectStatusSpinner = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        connectStatusSpinner.getIndeterminateDrawable().setColorFilter(Ui.ACCENT, PorterDuff.Mode.SRC_IN);
        connectStatusSpinner.setVisibility(View.GONE);
        connectStatusBox.addView(connectStatusSpinner, new LinearLayout.LayoutParams(dp(16), dp(16)));
        connectStatusText = Ui.text(this, "", 13, Ui.TEXT_DIM, false);
        connectStatusText.setLineSpacing(0, 1.2f);
        LinearLayout.LayoutParams statusTextParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        statusTextParams.leftMargin = dp(10);
        connectStatusBox.addView(connectStatusText, statusTextParams);
        column.addView(connectStatusBox);
        column.addView(Ui.spacer(this, 14));

        // Last used PC.
        lastDeviceCard = Ui.column(this);
        lastDeviceCard.setBackground(Ui.ripple(Ui.BG_SURFACE, 12, this));
        lastDeviceCard.setPadding(dp(14), dp(14), dp(14), dp(14));
        lastDeviceCard.setClickable(true);
        lastDeviceCard.setFocusable(true);
        LinearLayout lastRow = Ui.row(this);
        lastRow.setGravity(Gravity.CENTER_VERTICAL);
        ImageView lastIcon = Ui.icon(this, R.drawable.ic_monitor, 26);
        lastIcon.setColorFilter(Ui.TEXT_DIM);
        lastRow.addView(lastIcon);
        LinearLayout lastText = Ui.column(this);
        lastText.setPadding(dp(14), 0, dp(8), 0);
        lastDeviceName = Ui.text(this, "", 15, Ui.TEXT, true);
        lastDeviceAddress = Ui.text(this, "", 12, Ui.TEXT_DIM, false);
        lastText.addView(lastDeviceName);
        lastText.addView(lastDeviceAddress);
        lastRow.addView(lastText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView lastConnect = Ui.text(this, "Connect", 13, Ui.ACCENT, true);
        lastConnect.setPadding(dp(12), dp(8), dp(12), dp(8));
        lastRow.addView(lastConnect);
        ImageView forget = Ui.iconButton(this, R.drawable.ic_link_off, Ui.TEXT_FAINT, 36, 18);
        forget.setContentDescription("Forget this PC");
        forget.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                forgetLastDevice();
            }
        });
        lastRow.addView(forget);
        lastDeviceCard.addView(lastRow);
        lastDeviceCard.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                String host = Prefs.lastHost(MainActivity.this);
                if (!host.isEmpty()) {
                    connectTo(host, Prefs.lastPort(MainActivity.this), Prefs.lastDevice(MainActivity.this));
                }
            }
        });
        column.addView(lastDeviceCard);
        column.addView(Ui.spacer(this, 22));

        // Nearby PCs.
        LinearLayout nearbyHeader = Ui.row(this);
        nearbyHeader.setGravity(Gravity.CENTER_VERTICAL);
        TextView nearbyLabel = Ui.text(this, "NEARBY PCS", 11, Ui.TEXT_FAINT, true);
        nearbyLabel.setLetterSpacing(0.12f);
        nearbyHeader.addView(nearbyLabel);
        nearbyHeader.addView(Ui.flexibleSpace(this));
        scanSpinner = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        scanSpinner.getIndeterminateDrawable().setColorFilter(Ui.ACCENT, PorterDuff.Mode.SRC_IN);
        nearbyHeader.addView(scanSpinner, new LinearLayout.LayoutParams(dp(16), dp(16)));
        scanLabel = Ui.text(this, "Scanning\u2026", 12, Ui.TEXT_DIM, false);
        LinearLayout.LayoutParams scanLabelParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scanLabelParams.leftMargin = dp(8);
        nearbyHeader.addView(scanLabel, scanLabelParams);
        ImageView rescan = Ui.iconButton(this, R.drawable.ic_refresh, Ui.TEXT_DIM, 36, 18);
        rescan.setContentDescription("Scan again");
        rescan.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                refreshScan();
            }
        });
        LinearLayout.LayoutParams rescanParams = new LinearLayout.LayoutParams(dp(36), dp(36));
        rescanParams.leftMargin = dp(6);
        nearbyHeader.addView(rescan, rescanParams);
        column.addView(nearbyHeader);

        idleHintBox = Ui.column(this);
        TextView idleHint = Ui.text(this, "Looking for Pear Lite on your Wi-Fi\u2026", 13, Ui.TEXT_FAINT, false);
        idleHint.setLineSpacing(0, 1.25f);
        idleHintBox.addView(idleHint);
        column.addView(idleHintBox, topMargin(6));

        discoveredContainer = Ui.column(this);
        column.addView(discoveredContainer);

        column.addView(Ui.spacer(this, 24));

        TextView help = Ui.text(this, getString(R.string.connect_hint), 12, Ui.TEXT_FAINT, false);
        help.setLineSpacing(0, 1.3f);
        column.addView(help, topMargin(24));

        connectScreen = scroll;
    }

    private int buildColumnWidth() {
        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        int maxWidth = dp(560);
        int width = Math.min(screenWidth, maxWidth);
        int minWidth = screenWidth - dp(40);
        if (minWidth > 0 && minWidth < width) {
            width = minWidth;
        }
        if (width < dp(240)) {
            width = screenWidth;
        }
        return width;
    }

    private void updateLastDeviceCard() {
        String host = Prefs.lastHost(this);
        if (host == null || host.isEmpty()) {
            lastDeviceCard.setVisibility(View.GONE);
            return;
        }
        int port = Prefs.lastPort(this);
        String device = Prefs.lastDevice(this);
        lastDeviceName.setText(device == null || device.isEmpty() ? host : device);
        lastDeviceAddress.setText(host + ":" + port);
        lastDeviceCard.setVisibility(View.VISIBLE);
    }

    private void forgetLastDevice() {
        String host = Prefs.lastHost(this);
        int port = Prefs.lastPort(this);
        if (!host.isEmpty()) {
            Prefs.forget(this, host, port);
        }
        discovered.clear();
        redrawDiscoveredDevices();
        updateLastDeviceCard();
        toast("Forgotten");
    }

    private void setConnectStatus(String message, boolean spinner, boolean error) {
        if (connectStatusBox == null) {
            return;
        }
        if (message == null) {
            connectStatusBox.setVisibility(View.GONE);
            return;
        }
        connectStatusBox.setVisibility(View.VISIBLE);
        connectStatusBox.setBackground(Ui.solid(error ? Ui.ERROR_BG : Ui.BG_SURFACE, 10, this));
        connectStatusText.setText(message);
        connectStatusText.setTextColor(error ? Ui.ERROR_TEXT : Ui.TEXT_DIM);
        connectStatusSpinner.setVisibility(spinner ? View.VISIBLE : View.GONE);
    }

    private void connectManually() {
        if (manualAddress == null) {
            return;
        }
        String raw = manualAddress.getText().toString().trim();
        if (raw.isEmpty()) {
            setConnectStatus("Enter your PC's IP address, for example 192.168.1.10", false, true);
            return;
        }
        String value = raw.replaceFirst("(?i)^[a-z]+://", "");
        String host = value;
        int port = DEFAULT_PORT;
        int colon = value.lastIndexOf(':');
        if (colon > 0 && colon == value.indexOf(':')) {
            String portPart = value.substring(colon + 1);
            if (portPart.matches("\\d{1,5}")) {
                try {
                    port = Integer.parseInt(portPart);
                } catch (NumberFormatException ignored) {
                    port = DEFAULT_PORT;
                }
                host = value.substring(0, colon);
            }
        }
        host = host.replaceAll("/.*$", "");
        if (!host.matches("[A-Za-z0-9._-]{1,253}")) {
            setConnectStatus("That doesn't look like a valid address or host name.", false, true);
            return;
        }
        if (port < 1 || port > 65535) {
            setConnectStatus("The port must be between 1 and 65535.", false, true);
            return;
        }
        hideKeyboard(manualAddress);
        connectTo(host, port, null);
    }

    private void startDiscovery() {
        if (connectScreen == null) {
            return;
        }
        if (discovery != null && discovery.isRunning()) {
            return;
        }
        discovery = new Discovery(this, discoveryListener);
        discovery.start();
        if (scanSpinner != null) {
            scanSpinner.setVisibility(View.VISIBLE);
        }
        if (scanLabel != null) {
            scanLabel.setText("Scanning\u2026");
        }
    }

    private void stopDiscovery() {
        Discovery current = discovery;
        discovery = null;
        if (current != null) {
            current.stop();
        }
        if (scanSpinner != null) {
            scanSpinner.setVisibility(View.GONE);
        }
        if (scanLabel != null) {
            scanLabel.setText("Paused");
        }
    }

    private void refreshScan() {
        discovered.clear();
        redrawDiscoveredDevices();
        if (discovery != null) {
            discovery.requestScan();
        } else {
            startDiscovery();
        }
        if (scanLabel != null) {
            scanLabel.setText("Scanning\u2026");
        }
    }

    private void handleDeviceFound(Discovery.Device device) {
        if (destroyed || playerShown || device == null) {
            return;
        }
        boolean isNew = !discovered.containsKey(device.key());
        discovered.put(device.key(), device);
        if (!isNew || discoveredContainer == null) {
            return;
        }
        if (idleHintBox != null) {
            idleHintBox.setVisibility(View.GONE);
        }
        View card = buildDeviceCard(device);
        card.setAlpha(0f);
        card.setTranslationY(dp(8));
        discoveredContainer.addView(card);
        card.animate().alpha(1f).translationY(0f).setDuration(180).start();
    }

    private void redrawDiscoveredDevices() {
        if (discoveredContainer == null) {
            return;
        }
        discoveredContainer.removeAllViews();
        boolean any = false;
        for (Discovery.Device device : discovered.values()) {
            discoveredContainer.addView(buildDeviceCard(device));
            any = true;
        }
        if (idleHintBox != null) {
            idleHintBox.setVisibility(any ? View.GONE : View.VISIBLE);
        }
    }

    private View buildDeviceCard(final Discovery.Device device) {
        LinearLayout card = Ui.row(this);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(Ui.ripple(Ui.BG_SURFACE, 12, this));
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        card.setClickable(true);
        card.setFocusable(true);
        ImageView icon = Ui.icon(this, R.drawable.ic_monitor, 26);
        icon.setColorFilter(Ui.TEXT_DIM);
        card.addView(icon);
        LinearLayout texts = Ui.column(this);
        texts.setPadding(dp(14), 0, dp(8), 0);
        texts.addView(Ui.text(this, device.label(), 15, Ui.TEXT, true));
        String detail = device.ip + ":" + device.port;
        if (!device.version.isEmpty()) {
            detail += " \u00b7 v" + device.version;
        }
        texts.addView(Ui.text(this, detail, 12, Ui.TEXT_DIM, false));
        card.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(Ui.text(this, "Connect", 13, Ui.ACCENT, true));
        card.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                connectTo(device.ip, device.port, device.name);
            }
        });
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(8);
        card.setLayoutParams(params);
        return card;
    }

    // ========================================================= connecting flow

    private void autoReconnect() {
        String host = Prefs.lastHost(this);
        if (host.isEmpty()) {
            return;
        }
        String token = Prefs.token(this, host, Prefs.lastPort(this));
        if (token == null) {
            return;
        }
        RemoteClient cl = new RemoteClient(host, Prefs.lastPort(this));
        cl.setToken(token);
        verifyToken(cl, Prefs.lastDevice(this), true);
    }

    private void connectTo(final String host, final int port, final String deviceHint) {
        if (destroyed || connecting || playerShown) {
            return;
        }
        connecting = true;
        hideKeyboard(manualAddress);
        setConnectStatus("Connecting to " + host + ":" + port + "\u2026", true, false);
        final RemoteClient cl = new RemoteClient(host, port);
        submitTask(new Runnable() {
            @Override
            public void run() {
                final RemoteClient.Result info = cl.info();
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed) {
                            return;
                        }
                        if (info.transportFailed()) {
                            connecting = false;
                            setConnectStatus("Can't reach " + host + ":" + port
                                    + ". Check the address and that Pear Lite is running.", false, true);
                            return;
                        }
                        if (!info.ok() || info.json == null) {
                            connecting = false;
                            setConnectStatus("That address doesn't look like a Pear Lite PC.", false, true);
                            return;
                        }
                        String device = info.json.optString("device",
                                deviceHint == null ? host : deviceHint);
                        String token = Prefs.token(MainActivity.this, host, port);
                        if (token != null) {
                            cl.setToken(token);
                            verifyToken(cl, device, false);
                        } else {
                            connecting = false;
                            setConnectStatus(null, false, false);
                            promptPin(cl, device, false);
                        }
                    }
                });
            }
        });
    }

    /** Validates a stored token with /api/ping and /api/state, retrying briefly. */
    private void verifyToken(final RemoteClient cl, final String device, final boolean silent) {
        if (destroyed) {
            return;
        }
        connecting = true;
        final String who = device == null || device.isEmpty() ? cl.host : device;
        if (!silent) {
            setConnectStatus("Reconnecting to " + who + "\u2026", true, false);
        }
        submitTask(new Runnable() {
            @Override
            public void run() {
                final RemoteClient.Result ping;
                int attempts = silent ? 2 : 4;
                RemoteClient.Result lastPing = null;
                for (int attempt = 0; attempt < attempts; attempt++) {
                    lastPing = cl.ping();
                    if (lastPing.ok() || lastPing.unauthorized()) {
                        break;
                    }
                    if (!lastPing.transportFailed()) {
                        break;
                    }
                    if (attempt < attempts - 1) {
                        try {
                            Thread.sleep(500);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
                ping = lastPing;
                final RemoteClient.Result state;
                if (ping != null && ping.ok()) {
                    state = cl.state();
                } else {
                    state = null;
                }
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed) {
                            return;
                        }
                        connecting = false;
                        if (ping != null && ping.unauthorized()) {
                            handleExpiredToken(cl, who);
                            return;
                        }
                        if (ping == null || !ping.ok()) {
                            setConnectStatus("Can't reach " + who
                                    + ". Make sure Pear Lite is running on the same Wi-Fi.", false, true);
                            return;
                        }
                        if (state == null) {
                            setConnectStatus("Can't reach " + who + ".", false, true);
                            return;
                        }
                        if (state.unauthorized()) {
                            handleExpiredToken(cl, who);
                            return;
                        }
                        if (!state.ok()) {
                            setConnectStatus("Can't reach " + who + ".", false, true);
                            return;
                        }
                        setConnectStatus(null, false, false);
                        enterPlayer(cl, who);
                    }
                });
            }
        });
    }

    private void handleExpiredToken(RemoteClient cl, String device) {
        if (destroyed) {
            return;
        }
        Prefs.clearToken(this, cl.host, cl.port);
        cl.setToken(null);
        setConnectStatus("Pairing expired. Enter the PIN again.", false, true);
        promptPin(cl, device, true);
    }

    private void promptPin(final RemoteClient cl, final String device, final boolean pairingExpired) {
        if (destroyed || isFinishing()) {
            return;
        }
        dismissPinDialog();
        final String deviceName = device == null || device.isEmpty() ? cl.host : device;
        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(Ui.solid(Ui.BG_SURFACE, 18, this));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0.6f);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Color.TRANSPARENT);
        LinearLayout content = Ui.column(this);
        content.setPadding(dp(22), dp(22), dp(22), dp(18));
        scroll.addView(content);

        content.addView(Ui.text(this, "Pair with " + deviceName, 19, Ui.TEXT, true));
        TextView subtitle = Ui.text(this, pairingExpired
                        ? "Pairing expired. Enter the 6-digit PIN from Pear Lite again."
                        : "Enter the 6-digit PIN shown in Pear Lite. Open the tray icon and choose \u201cPhone remote\u2026\u201d.",
                12.5f, Ui.TEXT_DIM, false);
        subtitle.setLineSpacing(0, 1.25f);
        content.addView(subtitle, topMargin(8));

        final EditText pinEdit = new EditText(this);
        pinEdit.setInputType(InputType.TYPE_CLASS_NUMBER);
        pinEdit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        pinEdit.setTextColor(Ui.TEXT);
        pinEdit.setHintTextColor(Ui.TEXT_FAINT);
        pinEdit.setHint("123456");
        pinEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        pinEdit.setGravity(Gravity.CENTER);
        pinEdit.setLetterSpacing(0.35f);
        pinEdit.setSingleLine(true);
        pinEdit.setBackground(Ui.stroke(Ui.BG_INPUT, Ui.ACCENT, 12, 1, this));
        pinEdit.setPadding(dp(22), dp(12), dp(22), dp(12));
        content.addView(pinEdit, topMargin(18));

        final TextView error = Ui.text(this, "", 12.5f, Ui.ERROR_TEXT, false);
        error.setVisibility(View.GONE);
        content.addView(error, topMargin(10));

        LinearLayout buttons = Ui.row(this);
        buttons.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        TextView cancel = Ui.text(this, "Cancel", 13.5f, Ui.TEXT_DIM, true);
        cancel.setPadding(dp(16), dp(10), dp(16), dp(10));
        cancel.setBackground(Ui.ripple(0x00000000, 10, this));
        cancel.setClickable(true);
        cancel.setFocusable(true);
        final TextView pair = Ui.button(this, "Pair", true);
        buttons.addView(cancel);
        LinearLayout.LayoutParams pairParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pairParams.leftMargin = dp(8);
        buttons.addView(pair, pairParams);
        content.addView(buttons, topMargin(18));

        final Runnable submit = new Runnable() {
            @Override
            public void run() {
                final String pin = pinEdit.getText().toString().trim();
                if (!pin.matches("\\d{6}")) {
                    error.setText("Enter the 6-digit PIN.");
                    error.setVisibility(View.VISIBLE);
                    return;
                }
                error.setVisibility(View.GONE);
                pair.setEnabled(false);
                pair.setAlpha(0.6f);
                pair.setText("Pairing\u2026");
                hideKeyboard(pinEdit);
                submitTask(new Runnable() {
                    @Override
                    public void run() {
                        final RemoteClient.Result result = cl.pair(pin, Prefs.phoneName(MainActivity.this));
                        main.post(new Runnable() {
                            @Override
                            public void run() {
                                if (destroyed || pinDialog != dialog) {
                                    return;
                                }
                                pair.setEnabled(true);
                                pair.setAlpha(1f);
                                pair.setText("Pair");
                                if (result.ok() && result.json != null) {
                                    String token = result.json.optString("token", "");
                                    if (token.isEmpty()) {
                                        error.setText("The PC didn't return a token. Try again.");
                                        error.setVisibility(View.VISIBLE);
                                        return;
                                    }
                                    cl.setToken(token);
                                    Prefs.saveToken(MainActivity.this, cl.host, cl.port, token);
                                    String pairedDevice = result.json.optString("device", deviceName);
                                    dialog.dismiss();
                                    setConnectStatus(null, false, false);
                                    enterPlayer(cl, pairedDevice);
                                    return;
                                }
                                if (result.unauthorized()) {
                                    error.setText("Wrong PIN. Try again.");
                                    error.setVisibility(View.VISIBLE);
                                    pinEdit.setText("");
                                    pinEdit.requestFocus();
                                    showKeyboard(pinEdit);
                                } else if (result.status == 429) {
                                    startPairCountdown(error, pinEdit, pair, result.retryAfterSeconds());
                                } else if (result.status == 400) {
                                    error.setText("The PIN must be exactly 6 digits.");
                                    error.setVisibility(View.VISIBLE);
                                } else {
                                    error.setText("Can't reach " + deviceName
                                            + ". Check Wi-Fi and that Pear Lite is running.");
                                    error.setVisibility(View.VISIBLE);
                                }
                            }
                        });
                    }
                });
            }
        };

        pair.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                submit.run();
            }
        });
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                dialog.dismiss();
                setConnectStatus(null, false, false);
            }
        });
        pinEdit.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView view, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO
                        || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                    submit.run();
                    return true;
                }
                return false;
            }
        });
        pinEdit.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable editable) {
                if (error.getVisibility() == View.VISIBLE) {
                    error.setVisibility(View.GONE);
                }
            }
        });

        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dismissed) {
                if (pinDialog == dialog) {
                    pinDialog = null;
                    connecting = false;
                }
            }
        });
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setContentView(scroll);
        pinDialog = dialog;
        dialog.show();
        Window shown = dialog.getWindow();
        if (shown != null) {
            int width = Math.min(getResources().getDisplayMetrics().widthPixels - dp(48), dp(420));
            shown.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT);
        }
        pinEdit.requestFocus();
        pinEdit.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!destroyed) {
                    showKeyboard(pinEdit);
                }
            }
        }, 150);
    }

    private void startPairCountdown(final TextView error, final EditText pinEdit,
                                    final TextView pairButton, int seconds) {
        final int[] remaining = new int[]{Math.max(1, seconds)};
        pinEdit.setEnabled(false);
        pairButton.setEnabled(false);
        pairButton.setAlpha(0.5f);
        final Runnable[] tick = new Runnable[1];
        tick[0] = new Runnable() {
            @Override
            public void run() {
                if (destroyed || pinDialog == null) {
                    return;
                }
                if (remaining[0] <= 0) {
                    pinEdit.setEnabled(true);
                    pairButton.setEnabled(true);
                    pairButton.setAlpha(1f);
                    error.setVisibility(View.GONE);
                    return;
                }
                error.setText("Too many attempts, wait " + remaining[0] + "s");
                error.setVisibility(View.VISIBLE);
                remaining[0]--;
                main.postDelayed(tick[0], 1000);
            }
        };
        tick[0].run();
    }

    private void dismissPinDialog() {
        Dialog dialog = pinDialog;
        pinDialog = null;
        if (dialog != null) {
            try {
                dialog.dismiss();
            } catch (Exception ignored) {
                // already gone
            }
        }
    }

    private void enterPlayer(RemoteClient cl, String device) {
        if (destroyed || playerScreen == null) {
            return;
        }
        client = cl;
        connectedHost = cl.host;
        connectedPort = cl.port;
        connectedDevice = device == null ? "" : device;
        Prefs.saveLast(this, connectedHost, connectedPort, connectedDevice);
        if (cl.token() != null) {
            Prefs.saveToken(this, connectedHost, connectedPort, cl.token());
        }
        connecting = false;
        dismissPinDialog();
        setConnectStatus(null, false, false);
        playback = RemoteClient.Playback.empty();
        stateAtElapsed = SystemClock.elapsedRealtime();
        showPlayerScreen();
        applyPlayback(true);
        startPolling();
    }

    // ========================================================== player screen

    private void buildPlayerScreen() {
        final boolean landscape = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
        LinearLayout outer = Ui.column(this);
        outer.setBackgroundColor(Ui.BG_PLAYER);

        // Top bar: back/disconnect, connection chip, show-on-PC, overflow.
        LinearLayout topBar = Ui.row(this);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(6), dp(6), dp(6), dp(2));
        ImageView back = Ui.iconButton(this, R.drawable.ic_arrow_back, Ui.TEXT, 44, 22);
        back.setContentDescription("Disconnect");
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                disconnect();
            }
        });
        topBar.addView(back);

        LinearLayout chip = Ui.row(this);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setBackground(Ui.solid(Ui.BG_SURFACE, 16, this));
        chip.setPadding(dp(10), dp(6), dp(12), dp(6));
        statusDot = new View(this);
        statusDot.setBackground(Ui.circle(Ui.ACCENT));
        chip.addView(statusDot, new LinearLayout.LayoutParams(dp(8), dp(8)));
        chipText = Ui.text(this, "PC", 12, Ui.TEXT_DIM, false);
        chipText.setSingleLine(true);
        chipText.setEllipsize(android.text.TextUtils.TruncateAt.END);
        chipText.setMaxWidth(dp(150));
        LinearLayout.LayoutParams chipTextParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chipTextParams.leftMargin = dp(8);
        chip.addView(chipText, chipTextParams);
        LinearLayout.LayoutParams chipParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chipParams.leftMargin = dp(4);
        topBar.addView(chip, chipParams);
        topBar.addView(Ui.flexibleSpace(this));

        ImageView show = Ui.iconButton(this, R.drawable.ic_show, Ui.TEXT_DIM, 44, 20);
        show.setContentDescription("Show on PC");
        show.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                sendCommand("show", 0);
            }
        });
        topBar.addView(show);
        ImageView overflow = Ui.iconButton(this, R.drawable.ic_more_vert, Ui.TEXT_DIM, 44, 20);
        overflow.setContentDescription("More actions");
        overflow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                showOverflowMenu(view);
            }
        });
        topBar.addView(overflow);
        // A fixed height prevents the weighted flexible spacer in this horizontal bar from
        // expanding vertically on some vendor Android layouts and collapsing player content.
        outer.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));

        // Non-fatal error banner with retry.
        errorBanner = Ui.row(this);
        errorBanner.setGravity(Gravity.CENTER_VERTICAL);
        errorBanner.setBackground(Ui.solid(Ui.ERROR_BG, 10, this));
        errorBanner.setPadding(dp(12), dp(10), dp(8), dp(10));
        errorBanner.setVisibility(View.GONE);
        errorText = Ui.text(this, "", 13, Ui.ERROR_TEXT, false);
        errorText.setLineSpacing(0, 1.2f);
        errorBanner.addView(errorText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView retry = Ui.text(this, "Retry", 13, Ui.TEXT, true);
        retry.setPadding(dp(12), dp(6), dp(12), dp(6));
        retry.setBackground(Ui.ripple(0x00000000, 8, this));
        retry.setClickable(true);
        retry.setFocusable(true);
        retry.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                retryConnection();
            }
        });
        LinearLayout.LayoutParams retryParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        retryParams.leftMargin = dp(8);
        errorBanner.addView(retry, retryParams);
        LinearLayout.LayoutParams bannerParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bannerParams.leftMargin = dp(16);
        bannerParams.rightMargin = dp(16);
        bannerParams.bottomMargin = dp(4);
        outer.addView(errorBanner, bannerParams);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout content = Ui.column(this);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setPadding(dp(24), dp(6), dp(24), dp(28));
        scroll.addView(content);

        // Artwork with subtle placeholder.
        artWrap = new FrameLayout(this);
        artWrap.setBackground(Ui.gradient(0xFF2C2C2C, 0xFF232323, 6, this));
        artWrap.setClipToOutline(true);
        artView = new ImageView(this);
        artView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        artView.setAlpha(0f);
        artWrap.addView(artView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        artPlaceholder = new ImageView(this);
        artPlaceholder.setImageResource(R.drawable.ic_music_note);
        artPlaceholder.setScaleType(ImageView.ScaleType.FIT_CENTER);
        artPlaceholder.setColorFilter(0x44FFFFFF);
        artWrap.addView(artPlaceholder, new FrameLayout.LayoutParams(dp(64), dp(64), Gravity.CENTER));
        updateArtSize(landscape);
        content.addView(artWrap, new LinearLayout.LayoutParams(artSizePx, artSizePx));

        titleView = Ui.text(this, "Nothing playing", 23, Ui.TEXT, true);
        titleView.setGravity(Gravity.CENTER);
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        content.addView(titleView, fullWidth());

        artistView = Ui.text(this, "Open YouTube Music on your PC", 15, Ui.TEXT_DIM, false);
        artistView.setGravity(Gravity.CENTER);
        artistView.setSingleLine(true);
        artistView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        content.addView(artistView, fullWidth());

        albumView = Ui.text(this, "", 12, Ui.TEXT_FAINT, false);
        albumView.setGravity(Gravity.CENTER);
        albumView.setSingleLine(true);
        albumView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        content.addView(albumView, fullWidth());

        // Seekable progress.
        seekBar = new SeekBar(this);
        seekBar.setMax(1000);
        seekBar.setProgress(0);
        seekBar.setProgressDrawable(getDrawable(R.drawable.seek_progress));
        seekBar.setThumb(getDrawable(R.drawable.seek_thumb));
        seekBar.setSplitTrack(false);
        seekBar.setPadding(dp(7), dp(6), dp(7), dp(6));
        seekBar.setEnabled(false);
        seekBar.setAlpha(0.5f);
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (fromUser && playback.duration > 0.05) {
                    elapsedView.setText(Ui.formatTime(playback.duration * progress / 1000.0));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                draggingSeek = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                draggingSeek = false;
                if (client == null || playback.duration <= 0.05) {
                    return;
                }
                double seconds = playback.duration * bar.getProgress() / 1000.0;
                playback.position = seconds;
                stateAtElapsed = SystemClock.elapsedRealtime();
                updateProgress();
                sendCommand("seek", seconds);
            }
        });
        content.addView(seekBar, topMargin(14));

        LinearLayout times = Ui.row(this);
        times.setGravity(Gravity.CENTER_VERTICAL);
        elapsedView = Ui.timeText(this, 11.5f, Ui.TEXT_DIM);
        durationView = Ui.timeText(this, 11.5f, Ui.TEXT_DIM);
        times.addView(elapsedView);
        View timeSpacer = new View(this);
        times.addView(timeSpacer, new LinearLayout.LayoutParams(0, dp(1), 1f));
        times.addView(durationView);
        content.addView(times, fullWidth());

        // Transport row.
        LinearLayout transport = Ui.row(this);
        transport.setGravity(Gravity.CENTER);
        prevButton = makeTransportButton(R.drawable.ic_prev, "Previous");
        backTenButton = makeSeekButton(R.drawable.ic_back10, "Back 10 seconds");
        toggleButton = buildToggleButton();
        forwardTenButton = makeSeekButton(R.drawable.ic_forward10, "Forward 10 seconds");
        nextButton = makeTransportButton(R.drawable.ic_next, "Next");
        transport.addView(prevButton);
        transport.addView(backTenButton);
        transport.addView(toggleButton);
        transport.addView(forwardTenButton);
        transport.addView(nextButton);
        content.addView(transport, topMargin(10));

        // Volume row.
        LinearLayout volumeRow = Ui.row(this);
        volumeRow.setGravity(Gravity.CENTER_VERTICAL);
        muteButton = Ui.iconButton(this, R.drawable.ic_volume_up, Ui.TEXT_DIM, 44, 22);
        muteButton.setContentDescription("Mute");
        muteButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                toggleMute();
            }
        });
        volumeRow.addView(muteButton);
        volumeBar = new SeekBar(this);
        volumeBar.setMax(100);
        volumeBar.setProgress(0);
        volumeBar.setProgressDrawable(getDrawable(R.drawable.volume_progress));
        volumeBar.setThumb(getDrawable(R.drawable.volume_thumb));
        volumeBar.setSplitTrack(false);
        volumeBar.setPadding(dp(6), dp(6), dp(6), dp(6));
        volumeBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (!fromUser) {
                    return;
                }
                playback.volume = progress;
                playback.muted = false;
                updateVolumeUi(progress);
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                if (client != null) {
                    sendCommand("volume", bar.getProgress());
                }
            }
        });
        LinearLayout.LayoutParams volumeParams = new LinearLayout.LayoutParams(
                0, dp(32), 1f);
        volumeParams.leftMargin = dp(6);
        volumeParams.rightMargin = dp(8);
        volumeRow.addView(volumeBar, volumeParams);
        volumeLabel = Ui.timeText(this, 11.5f, Ui.TEXT_DIM);
        volumeLabel.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        volumeRow.addView(volumeLabel, new LinearLayout.LayoutParams(dp(52), dp(44)));
        content.addView(volumeRow, topMargin(6));

        // Show-on-PC action.
        TextView showButton = Ui.button(this, "Show on PC", false);
        showButton.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_show, 0, 0, 0);
        showButton.setCompoundDrawablePadding(dp(8));
        showButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                sendCommand("show", 0);
            }
        });
        content.addView(showButton, topMargin(12));

        footer = Ui.text(this, "", 11, Ui.TEXT_FAINT, false);
        footer.setGravity(Gravity.CENTER);
        content.addView(footer, topMargin(20));

        if (landscape) {
            // Landscape: artwork on the left, controls in their own scroll column on
            // the right so nothing is clipped on short phone screens.
            content.removeView(artWrap);
            content.setPadding(dp(10), dp(6), dp(20), dp(20));
            LinearLayout body = Ui.row(this);
            LinearLayout artColumn = Ui.column(this);
            artColumn.setGravity(Gravity.CENTER_HORIZONTAL);
            artColumn.setPadding(dp(20), dp(10), dp(4), dp(20));
            artColumn.addView(artWrap, new LinearLayout.LayoutParams(artSizePx, artSizePx));
            body.addView(artColumn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
            ScrollView controlsScroll = new ScrollView(this);
            controlsScroll.setVerticalScrollBarEnabled(false);
            controlsScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
            controlsScroll.addView(content);
            body.addView(controlsScroll, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            outer.addView(body, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        } else {
            outer.addView(scroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        }
        playerScreen = outer;
    }

    private View makeTransportButton(int drawableRes, String description) {
        ImageView view = Ui.iconButton(this, drawableRes, Ui.TEXT, 44, 24);
        view.setContentDescription(description);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(44), dp(44));
        params.leftMargin = dp(2);
        params.rightMargin = dp(2);
        view.setLayoutParams(params);
        view.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (v == prevButton) {
                    sendCommand("prev", 0);
                } else if (v == nextButton) {
                    sendCommand("next", 0);
                }
            }
        });
        return view;
    }

    private View makeSeekButton(int drawableRes, String description) {
        FrameLayout container = new FrameLayout(this);
        container.setBackground(Ui.circleRipple(this, 0));
        container.setClickable(true);
        container.setFocusable(true);
        container.setContentDescription(description);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(44), dp(44));
        params.leftMargin = dp(2);
        params.rightMargin = dp(2);
        container.setLayoutParams(params);
        ImageView icon = new ImageView(this);
        icon.setImageResource(drawableRes);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setColorFilter(Ui.TEXT);
        container.addView(icon, new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER));
        TextView ten = Ui.text(this, "10", 7.5f, Ui.TEXT, true);
        ten.setGravity(Gravity.CENTER);
        container.addView(ten, new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER));
        container.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (v == backTenButton) {
                    seekRelative(-10);
                } else {
                    seekRelative(10);
                }
            }
        });
        return container;
    }

    private FrameLayout buildToggleButton() {
        FrameLayout button = new FrameLayout(this);
        button.setBackground(Ui.circleRipple(this, 0));
        button.setClickable(true);
        button.setFocusable(true);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(52), dp(52));
        params.leftMargin = dp(4);
        params.rightMargin = dp(4);
        button.setLayoutParams(params);
        View circle = new View(this);
        circle.setBackground(Ui.circle(Ui.TEXT));
        button.addView(circle, new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER));
        toggleIcon = new ImageView(this);
        toggleIcon.setImageResource(R.drawable.ic_play);
        toggleIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        toggleIcon.setColorFilter(Color.BLACK);
        button.addView(toggleIcon, new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER));
        button.setContentDescription("Play");
        button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                onToggleClicked();
            }
        });
        return button;
    }

    private void updateArtSize(boolean landscape) {
        int width = getResources().getDisplayMetrics().widthPixels;
        int height = getResources().getDisplayMetrics().heightPixels;
        int size;
        if (landscape) {
            size = Math.min(width / 2 - dp(48), height - dp(120));
            size = Math.max(dp(120), Math.min(size, dp(300)));
        } else {
            size = Math.min(width - dp(96), dp(340));
            int heightBudget = height - dp(300);
            if (heightBudget > dp(120)) {
                size = Math.min(size, heightBudget);
            }
            if (size < dp(140)) {
                size = Math.max(dp(120), width - dp(96));
            }
        }
        artSizePx = size;
        if (artWrap != null) {
            ViewGroup.LayoutParams params = artWrap.getLayoutParams();
            if (params != null) {
                params.width = artSizePx;
                params.height = artSizePx;
                artWrap.setLayoutParams(params);
            }
        }
    }

    private void showPlayerScreen() {
        if (playerScreen == null) {
            return;
        }
        playerShown = true;
        stopDiscovery();
        root.removeAllViews();
        root.addView(playerScreen, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        hideErrorBanner();
        chipText.setText(deviceLabel());
        statusDot.setBackground(Ui.circle(Ui.ACCENT));
    }

    private void showConnectScreen() {
        if (connectScreen == null) {
            return;
        }
        playerShown = false;
        stopPolling();
        root.removeAllViews();
        root.addView(connectScreen, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        updateLastDeviceCard();
        redrawDiscoveredDevices();
        if (resumed) {
            startDiscovery();
        }
    }

    private void applyPlayback(boolean forceArtworkReload) {
        if (titleView == null) {
            return;
        }
        boolean hasTrack = playback.hasTrack;
        titleView.setText(hasTrack ? fallback(playback.title, "Unknown title") : "Nothing playing");
        artistView.setText(hasTrack
                ? fallback(playback.artist, "Unknown artist")
                : "Open YouTube Music on " + deviceLabel());
        if (hasTrack && !playback.album.isEmpty()) {
            albumView.setText(playback.album);
            albumView.setVisibility(View.VISIBLE);
        } else {
            albumView.setText("");
            albumView.setVisibility(View.GONE);
        }
        String art = playback.art == null ? "" : playback.art;
        if (forceArtworkReload || !art.equals(currentArtUrl)) {
            currentArtUrl = art;
            loadArtwork(art);
        }
        toggleIcon.setImageResource(playback.playing ? R.drawable.ic_pause : R.drawable.ic_play);
        toggleButton.setContentDescription(playback.playing ? "Pause" : "Play");
        setTransportEnabled(hasTrack);
        seekBar.setEnabled(hasTrack && playback.duration > 0.05);
        seekBar.setAlpha(hasTrack && playback.duration > 0.05 ? 1f : 0.5f);
        volumeBar.setProgress(Ui.clampInt(playback.volume, 0, 100));
        updateVolumeUi(playback.volume);
        chipText.setText(deviceLabel());
        footer.setText(buildFooter());
        updateProgress();
    }

    private void setTransportEnabled(boolean enabled) {
        View[] buttons = new View[]{prevButton, nextButton, backTenButton, forwardTenButton, toggleButton};
        for (View button : buttons) {
            if (button == null) {
                continue;
            }
            button.setEnabled(enabled);
            button.setAlpha(enabled ? 1f : 0.35f);
        }
    }

    private void loadArtwork(String url) {
        if (artView == null || artPlaceholder == null) {
            return;
        }
        if (url == null || url.isEmpty()) {
            artView.setImageDrawable(null);
            artView.setAlpha(0f);
            artPlaceholder.setAlpha(1f);
            return;
        }
        artView.setImageDrawable(null);
        artView.setAlpha(0f);
        artPlaceholder.setAlpha(1f);
        final String wanted = url;
        artLoader.load(wanted, Ui.dp(this, 512), new ArtworkLoader.Callback() {
            @Override
            public void onArtwork(String loadedUrl, Bitmap bitmap) {
                if (destroyed || !playerShown || bitmap == null || !wanted.equals(currentArtUrl)) {
                    return;
                }
                artView.setImageBitmap(bitmap);
                artView.animate().alpha(1f).setDuration(220).start();
                artPlaceholder.animate().alpha(0f).setDuration(220).start();
            }
        });
    }

    private void updateVolumeUi(int volume) {
        if (volumeBar == null) {
            return;
        }
        volumeBar.setProgress(Ui.clampInt(volume, 0, 100));
        boolean muted = playback.muted || volume == 0;
        volumeLabel.setText(playback.muted ? "Muted" : volume + "%");
        muteButton.setImageResource(muted ? R.drawable.ic_volume_off : R.drawable.ic_volume_up);
        muteButton.setColorFilter(playback.muted ? Ui.ACCENT : Ui.TEXT_DIM);
    }

    private void updateProgress() {
        if (seekBar == null || elapsedView == null) {
            return;
        }
        if (draggingSeek) {
            return;
        }
        double duration = playback.duration;
        double position = currentPosition();
        if (duration > 0.05) {
            seekBar.setProgress((int) Math.round(Ui.clampDouble(position / duration, 0, 1) * 1000));
        } else {
            seekBar.setProgress(0);
        }
        elapsedView.setText(Ui.formatTime(position));
        durationView.setText(duration > 0.05 ? Ui.formatTime(duration) : "--:--");
    }

    private double currentPosition() {
        double position = playback.position;
        if (playback.playing) {
            position += (SystemClock.elapsedRealtime() - stateAtElapsed) / 1000.0;
        }
        if (playback.duration > 0.05) {
            position = Math.min(position, playback.duration);
        }
        return Math.max(0, position);
    }

    private String buildFooter() {
        String version = playback.version.isEmpty() ? "" : "Pear Lite " + playback.version;
        String api = playback.api > 0 ? "api " + playback.api : "";
        if (!version.isEmpty() && !api.isEmpty()) {
            return "Connected \u00b7 " + version + " \u00b7 " + api;
        }
        if (!version.isEmpty()) {
            return "Connected \u00b7 " + version;
        }
        return "Connected";
    }

    private void showErrorBanner(String message) {
        if (errorBanner == null) {
            return;
        }
        errorText.setText(message);
        errorBanner.setVisibility(View.VISIBLE);
        if (statusDot != null) {
            statusDot.setBackground(Ui.circle(0xFFE0A83A));
        }
    }

    private void hideErrorBanner() {
        if (errorBanner != null) {
            errorBanner.setVisibility(View.GONE);
        }
        if (statusDot != null) {
            statusDot.setBackground(Ui.circle(Ui.ACCENT));
        }
    }

    private void retryConnection() {
        if (client == null) {
            return;
        }
        errorText.setText("Reconnecting to " + deviceLabel() + "\u2026");
        startPolling();
        pollNow();
    }

    private void disconnect() {
        stopPolling();
        client = null;
        connectedHost = "";
        connectedPort = DEFAULT_PORT;
        connectedDevice = "";
        playback = RemoteClient.Playback.empty();
        currentArtUrl = "";
        dismissPinDialog();
        showConnectScreen();
    }

    private void showOverflowMenu(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add(0, 5, 0, "Listen on this phone");
        menu.getMenu().add(0, 1, 1, "Show on PC");
        menu.getMenu().add(0, 2, 2, "Reconnect now");
        menu.getMenu().add(0, 3, 3, "Disconnect");
        menu.getMenu().add(0, 4, 4, "Forget this PC");
        menu.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() {
            @Override
            public boolean onMenuItemClick(android.view.MenuItem item) {
                switch (item.getItemId()) {
                    case 5:
                        startActivity(new Intent(MainActivity.this, LocalPlayerActivity.class));
                        return true;
                    case 1:
                        sendCommand("show", 0);
                        return true;
                    case 2:
                        retryConnection();
                        return true;
                    case 3:
                        disconnect();
                        return true;
                    case 4:
                        if (client != null) {
                            Prefs.forget(MainActivity.this, client.host, client.port);
                        }
                        disconnect();
                        toast("Forgotten");
                        return true;
                    default:
                        return false;
                }
            }
        });
        menu.show();
    }

    // ============================================================== networking

    private void startPolling() {
        if (client == null) {
            return;
        }
        if (polling) {
            pollNow();
            return;
        }
        polling = true;
        main.removeCallbacks(pollRunnable);
        main.removeCallbacks(tickRunnable);
        main.postDelayed(pollRunnable, 0);
        main.postDelayed(tickRunnable, TICK_INTERVAL_MS);
    }

    private void stopPolling() {
        polling = false;
        pollInFlight = false;
        main.removeCallbacks(pollRunnable);
        main.removeCallbacks(tickRunnable);
        main.removeCallbacks(refreshRunnable);
    }

    private void pollNow() {
        final RemoteClient cl = client;
        if (cl == null || pollInFlight || destroyed || !resumed) {
            return;
        }
        pollInFlight = true;
        submitTask(new Runnable() {
            @Override
            public void run() {
                final RemoteClient.Result result = cl.state();
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        pollInFlight = false;
                        if (destroyed || client != cl) {
                            return;
                        }
                        handleStateResult(result);
                    }
                });
            }
        });
    }

    private void handleStateResult(RemoteClient.Result result) {
        if (result.unauthorized()) {
            onUnauthorized();
            return;
        }
        if (result.transportFailed() || !result.ok()) {
            if (result.transportFailed()) {
                showErrorBanner("Can't reach " + deviceLabel() + " \u2014 retrying\u2026");
            } else {
                showErrorBanner("Pear Lite returned " + result.status + " \u2014 retrying\u2026");
            }
            return;
        }
        hideErrorBanner();
        playback = RemoteClient.Playback.from(result.json);
        stateAtElapsed = SystemClock.elapsedRealtime();
        if (!playback.device.isEmpty()) {
            connectedDevice = playback.device;
        }
        applyPlayback(false);
    }

    private void sendCommand(final String command, final double argument) {
        final RemoteClient cl = client;
        if (cl == null || destroyed) {
            return;
        }
        submitTask(new Runnable() {
            @Override
            public void run() {
                final RemoteClient.Result result = cl.command(command, argument);
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed || client != cl) {
                            return;
                        }
                        onCommandResult(command, result);
                    }
                });
            }
        });
    }

    private void onCommandResult(String command, RemoteClient.Result result) {
        if (result.unauthorized()) {
            onUnauthorized();
            return;
        }
        if (result.transportFailed()) {
            showErrorBanner("Can't reach " + deviceLabel() + " \u2014 retrying\u2026");
            return;
        }
        if (!result.ok()) {
            String code = result.errorCode();
            showErrorBanner("Command failed" + (code == null || code.isEmpty() ? "" : " (" + code + ")"));
            return;
        }
        hideErrorBanner();
        if ("show".equals(command)) {
            toast("Shown on " + deviceLabel());
        }
        main.removeCallbacks(refreshRunnable);
        main.postDelayed(refreshRunnable, 150);
    }

    private void onUnauthorized() {
        final RemoteClient cl = client;
        if (cl == null) {
            return;
        }
        final String device = deviceLabel();
        stopPolling();
        Prefs.clearToken(this, cl.host, cl.port);
        cl.setToken(null);
        client = null;
        connectedHost = "";
        connectedPort = DEFAULT_PORT;
        playback = RemoteClient.Playback.empty();
        currentArtUrl = "";
        showConnectScreen();
        setConnectStatus("Pairing expired. Enter the PIN again.", false, true);
        promptPin(cl, device, true);
    }

    // ================================================================ commands

    private void onToggleClicked() {
        if (client == null || !playback.hasTrack) {
            return;
        }
        double position = currentPosition();
        playback.playing = !playback.playing;
        playback.position = position;
        stateAtElapsed = SystemClock.elapsedRealtime();
        applyPlayback(false);
        sendCommand("toggle", 0);
    }

    private void seekRelative(double delta) {
        if (client == null || !playback.hasTrack) {
            return;
        }
        double position = currentPosition() + delta;
        if (playback.duration > 0.05) {
            position = Math.min(position, playback.duration);
        }
        playback.position = Math.max(0, position);
        stateAtElapsed = SystemClock.elapsedRealtime();
        updateProgress();
        sendCommand(delta < 0 ? "back" : "forward", Math.abs(delta));
    }

    private void toggleMute() {
        if (client == null) {
            return;
        }
        playback.muted = !playback.muted;
        updateVolumeUi(playback.volume);
        sendCommand("mute", playback.muted ? 1 : 0);
    }

    private void adjustRemoteVolume(int delta) {
        if (client == null) {
            return;
        }
        int volume = Ui.clampInt(playback.volume + delta, 0, 100);
        playback.volume = volume;
        playback.muted = false;
        updateVolumeUi(volume);
        toast("Volume " + volume + "%");
        final int target = volume;
        main.removeCallbacks(volumeCommit);
        volumeCommit = new Runnable() {
            @Override
            public void run() {
                if (destroyed) {
                    return;
                }
                sendCommand("volume", target);
            }
        };
        main.postDelayed(volumeCommit, 140);
    }

    private Runnable volumeCommit;

    // ================================================================= helpers

    /** Queues background work, tolerating the executor being shut down mid-flight. */
    private void submitTask(Runnable task) {
        if (destroyed) {
            return;
        }
        try {
            net.execute(task);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // Activity is going away; the result would be discarded anyway.
        }
    }

    private int dp(float value) {
        return Ui.dp(this, value);
    }

    private LinearLayout.LayoutParams fullWidth() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams topMargin(int dpValue) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(dpValue);
        return params;
    }

    private String deviceLabel() {
        if (connectedDevice != null && !connectedDevice.isEmpty()) {
            return connectedDevice;
        }
        if (connectedHost != null && !connectedHost.isEmpty()) {
            return connectedHost;
        }
        return "PC";
    }

    private static String fallback(String value, String fallbackValue) {
        return value == null || value.isEmpty() ? fallbackValue : value;
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private void toast(String message) {
        if (destroyed) {
            return;
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private void showKeyboard(View view) {
        if (view == null) {
            return;
        }
        InputMethodManager manager = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (manager != null) {
            manager.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT);
        }
    }

    private void hideKeyboard(View view) {
        if (view == null) {
            return;
        }
        InputMethodManager manager = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (manager != null) {
            manager.hideSoftInputFromWindow(view.getWindowToken(), 0);
        }
    }
}
