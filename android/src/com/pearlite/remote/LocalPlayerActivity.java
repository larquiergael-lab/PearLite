package com.pearlite.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.provider.Settings;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.EditText;
import android.widget.Button;
import android.text.InputFilter;
import android.text.InputType;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.SeekBar;
import android.widget.Toast;

import java.lang.ref.WeakReference;

/** Plays YouTube Music on the phone and exposes media-session controls. */
public final class LocalPlayerActivity extends Activity {
    private static final String HOME = "https://music.youtube.com/";
    private static WeakReference<LocalPlayerActivity> active = new WeakReference<>(null);
    private static WebView sharedWebView;
    private WebView webView;
    private ImageView artworkView;
    private TextView titleView;
    private TextView artistView;
    private TextView accessHint;
    private ImageView playPauseView;
    private FrameLayout fullPlayerOverlay;
    private ImageView fullArtworkView;
    private TextView fullTitleView;
    private TextView fullArtistView;
    private TextView fullSourceView;
    private TextView fullElapsedView;
    private TextView fullDurationView;
    private SeekBar fullSeekBar;
    private boolean draggingFullSeek;
    private Bitmap artwork;
    private String lastArtworkUrl = "";
    private String pageTitle = "YouTube Music";
    private String pageArtist = "Pear Lite on this phone";
    private String currentVideoId = "";
    private double position;
    private double duration;
    private boolean playing;
    private boolean computerMode;
    private boolean modeInitialized;
    private boolean localWasPlayingOnSwitch;
    private boolean pcWasPlayingOnSwitch;
    private boolean pcCurrentlyPlaying;
    private boolean serviceStarted;
    private LinearLayout computerPanel;
    private TextView phoneModeButton;
    private TextView computerModeButton;
    private EditText pcAddressInput;
    private EditText pcPinInput;
    private TextView pcStatusView;
    private TextView pcTrackView;
    private RemoteClient pcClient;
    private final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService network = java.util.concurrent.Executors.newSingleThreadExecutor();
    private final Runnable pcPoll = new Runnable() {
        @Override public void run() {
            if (pcClient == null || isFinishing()) return;
            final RemoteClient current = pcClient;
            network.execute(() -> {
                RemoteClient.Result result = current.state();
                handler.post(() -> {
                    if (current != pcClient || result == null) return;
                    if (result.ok()) {
                        RemoteClient.Playback state = RemoteClient.Playback.from(result.json);
                        pcTrackView.setText(state.hasTrack ? state.title + "\n" + state.artist : "Nothing playing on PC");
                        pcCurrentlyPlaying = state.playing;
                        if (computerMode && state.hasTrack) {
                            pageTitle = state.title;
                            pageArtist = state.artist;
                            position = state.position;
                            duration = state.duration;
                            playing = state.playing;
                            titleView.setText(state.title);
                            pcTrackView.setText(state.title + "\n" + state.artist);
                            artistView.setText(state.artist);
                            playPauseView.setImageResource(state.playing ? R.drawable.ic_pause : R.drawable.ic_play);
                            updateFullPlayer();
                            if (state.art != null && state.art.startsWith("https://")) loadArtworkForCard(state.art);
                        }
                        pcStatusView.setText("PC connected · " + current.address());
                    } else {
                        pcTrackView.setText("PC not reachable");
                        pcStatusView.setText("Check the PC connection");
                    }
                    handler.postDelayed(this, 1200);
                });
            });
        }
    };

    static void dispatchCommand(String command, double argument) {
        LocalPlayerActivity activity = active.get();
        if (activity != null) {
            activity.runOnUiThread(() -> activity.sendLocalOrExternalCommand(command, argument));
            return;
        }
        WebView view = sharedWebView;
        if (view == null) return;
        view.post(() -> {
            String script;
            switch (command) {
                case "play": script = "document.querySelector('video')?.play()"; break;
                case "pause": script = "window.__pearLiteUserPauseAt=Date.now();document.querySelector('video')?.pause()"; break;
                case "toggle": script = "window.__pearLiteUserPauseAt=Date.now();(()=>{const v=document.querySelector('video');if(v)v.paused?v.play():v.pause()})()"; break;
                case "next": script = "document.querySelector('.next-button')?.click()"; break;
                case "prev": script = "document.querySelector('.previous-button')?.click()"; break;
                case "seek": script = "(()=>{const v=document.querySelector('video');if(v)v.currentTime=" + safeNumber(argument) + "})()"; break;
                default: return;
            }
            view.evaluateJavascript(script, null);
        });
    }

    static void onPhoneMedia(String title, String artist, String album, double position,
                             double duration, boolean playing, Bitmap art, String packageName, String videoId) {
        LocalPlayerActivity activity = active.get();
        if (activity == null) return;
        activity.runOnUiThread(() -> activity.updateExternalMedia(
                title, artist, position, duration, playing, art, packageName, videoId));
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        active = new WeakReference<>(this);
        webView = sharedWebView;
        if (webView == null) {
            webView = new WebView(getApplicationContext());
            sharedWebView = webView;
        } else if (webView.getParent() instanceof ViewGroup) {
            ((ViewGroup) webView.getParent()).removeView(webView);
        }
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setLoadsImagesAutomatically(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        webView.addJavascriptInterface(new PageBridge(this), "PearLitePhone");
        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (request != null && isAdUrl(request.getUrl().getHost(), request.getUrl().getPath())) {
                    return new WebResourceResponse("text/plain", "UTF-8", 403, "Blocked by Pear Lite",
                            java.util.Collections.singletonMap("Cache-Control", "no-store"),
                            new java.io.ByteArrayInputStream(new byte[0]));
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                if (url != null && url.startsWith("https://music.youtube.com")) {
                    view.evaluateJavascript(BACKGROUND_SCRIPT, null);
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (url != null && url.startsWith("https://music.youtube.com")) {
                    view.evaluateJavascript(BACKGROUND_SCRIPT, null);
                    view.evaluateJavascript(MEDIA_REPORT_SCRIPT, null);
                    view.evaluateJavascript(AD_BLOCK_SCRIPT, null);
                }
            }
        });
        setContentView(buildPlayerLayout());
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 731);
        }
        startPlaybackService();
        if (state != null && state.getString("url") != null) webView.loadUrl(state.getString("url"));
        else webView.loadUrl(HOME);
    }

    private static boolean isAdUrl(String rawHost, String rawPath) {
        if (rawHost == null) return false;
        String host = rawHost.toLowerCase(java.util.Locale.ROOT);
        String path = rawPath == null ? "" : rawPath.toLowerCase(java.util.Locale.ROOT);
        String[] domains = {"doubleclick.net", "googlesyndication.com", "googleadservices.com",
                "googletagservices.com", "google-analytics.com", "2mdn.net", "adservice.google.com",
                "adtrafficquality.google", "googleads.g.doubleclick.net", "ads.youtube.com"};
        for (String domain : domains) if (host.equals(domain) || host.endsWith("." + domain)) return true;
        return host.equals("imasdk.googleapis.com")
                || ((host.equals("youtube.com") || host.endsWith(".youtube.com"))
                    && (path.startsWith("/pagead/") || path.startsWith("/api/stats/ads")
                        || path.startsWith("/pcs/activeview") || path.startsWith("/get_midroll_")
                        || path.startsWith("/ptracking") || path.startsWith("/api/stats/atr")));
    }

    private void startPlaybackService() {
        Intent intent = new Intent(this, LocalPlaybackService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent);
        else startService(intent);
        serviceStarted = true;
    }

    /** Keeps YouTube Music playing with the screen locked: the page always sees itself as visible,
     *  and a pause the user did not ask for while the screen is off is undone. */
    private static final String BACKGROUND_SCRIPT = "(() => { if (window.__pearLiteBg) return; window.__pearLiteBg = true; const hd = Object.getOwnPropertyDescriptor(Document.prototype, 'hidden'); window.__pearLiteReallyHidden = () => { try { return !!hd.get.call(document); } catch (e) { return false; } }; try { Object.defineProperty(document, 'hidden', { configurable: true, get: () => false }); Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => 'visible' }); Object.defineProperty(document, 'webkitHidden', { configurable: true, get: () => false }); Object.defineProperty(document, 'webkitVisibilityState', { configurable: true, get: () => 'visible' }); } catch (e) {} const block = e => e.stopImmediatePropagation(); for (const t of ['visibilitychange', 'webkitvisibilitychange', 'freeze']) window.addEventListener(t, block, true); document.addEventListener('pause', ev => { const v = ev.target; if (!(v instanceof HTMLMediaElement) || v.ended) return; if (Date.now() - (window.__pearLiteUserPauseAt || 0) < 3000) return; if (!window.__pearLiteReallyHidden()) return; setTimeout(() => { if (v.paused && !v.ended) v.play().catch(() => {}); }, 250); }, true); })()";

    private static final String AD_BLOCK_SCRIPT = "(() => { if (window.__pearLiteMobileAdBlock) return; window.__pearLiteMobileAdBlock=true; const css='.ytp-ad-overlay-container,.ytp-ad-text-overlay,.ytmusic-ad-slot-renderer,ytmusic-display-ad-renderer,ytmusic-promoted-sparkles-web-renderer{display:none!important;visibility:hidden!important}'; const addStyle=()=>{if(!document.getElementById('pear-lite-mobile-adblock')){const s=document.createElement('style');s.id='pear-lite-mobile-adblock';s.textContent=css;(document.head||document.documentElement).appendChild(s)}}; const prune=o=>{if(!o||typeof o!=='object')return;for(const k of ['adPlacements','adSlots','playerAds','adBreakHeartbeatParams'])delete o[k];if(o.playerResponse)prune(o.playerResponse)}; try{const parse=JSON.parse;JSON.parse=new Proxy(parse,{apply(t,self,args){const r=Reflect.apply(t,self,args);try{prune(r)}catch(e){}return r}});const json=Response.prototype.json;Response.prototype.json=new Proxy(json,{apply(t,self,args){return Reflect.apply(t,self,args).then(r=>{try{prune(r)}catch(e){}return r})}})}catch(e){} let saved=null; const deep=(root,sel)=>{try{const found=root.querySelector(sel);if(found)return found;for(const el of root.querySelectorAll('*'))if(el.shadowRoot){const nested=deep(el.shadowRoot,sel);if(nested)return nested}}catch(e){}return null};const skip=()=>{const p=deep(document,'#movie_player');if(!p||!p.classList.contains('ad-showing')){if(saved){const v=deep(document,'video');if(v){v.muted=saved.muted;v.playbackRate=saved.rate}saved=null}addStyle();return}const b=deep(document,'.ytp-skip-ad-button')||deep(document,'.ytp-ad-skip-button')||deep(document,'.ytp-ad-skip-button-modern');if(b){b.click();return}const v=deep(document,'video');if(v){if(!saved)saved={muted:v.muted,rate:v.playbackRate};v.muted=true;v.playbackRate=16}}; new MutationObserver(skip).observe(document.documentElement,{childList:true,subtree:true,attributes:true,attributeFilter:['class']});setInterval(skip,500);addStyle(); })()";

    private static final String MEDIA_REPORT_SCRIPT = "(() => { if (window.__pearLitePhoneReport) return; window.__pearLitePhoneReport = true; const deep=(root,sel)=>{try{const direct=root.querySelector(sel);if(direct)return direct;for(const el of root.querySelectorAll('*'))if(el.shadowRoot){const found=deep(el.shadowRoot,sel);if(found)return found}}catch(e){}return null}; const send=()=>{if(!window.PearLitePhone)return;const m=navigator.mediaSession&&navigator.mediaSession.metadata;const v=deep(document,'video');let title=m&&m.title||deep(document,'ytmusic-player-bar .title')?.textContent?.trim()||deep(document,'ytmusic-player-bar #title')?.textContent?.trim()||'';if(!title){title=(document.title||'').replace(/\\s*[-|]\\s*YouTube Music.*$/i,'').trim()}const artist=m&&m.artist||deep(document,'ytmusic-player-bar .byline')?.textContent?.trim()||deep(document,'ytmusic-player-bar #byline')?.textContent?.trim()||'';const img=deep(document,'ytmusic-player-bar img');const art=m&&m.artwork&&m.artwork.length?m.artwork[m.artwork.length-1].src:(img&&(img.currentSrc||img.src)||'');try{PearLitePhone.report(title,artist,v?v.currentTime||0:0,v&&Number.isFinite(v.duration)?v.duration:0,!!(v&&!v.paused&&!v.ended),art,new URLSearchParams(location.search).get('v')||'')}catch(e){}};document.addEventListener('play',send,true);document.addEventListener('pause',send,true);document.addEventListener('timeupdate',send,true);document.addEventListener('loadedmetadata',send,true);setInterval(send,1000);send();})()";

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 731 && (grantResults.length == 0
                || grantResults[0] != android.content.pm.PackageManager.PERMISSION_GRANTED)) {
            Toast.makeText(this, "Allow notifications for lock-screen playback controls.", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        if (webView != null) state.putString("url", webView.getUrl());
    }

    @Override
    protected void onDestroy() {
        if (active.get() == this) active.clear();
        handler.removeCallbacks(pcPoll);
        network.shutdownNow();
        // Keep the WebView attached to the foreground playback service's process across
        // Activity destruction; detach its view only, without destroying its media pipeline.
        if (webView != null && webView.getParent() instanceof ViewGroup) {
            ((ViewGroup) webView.getParent()).removeView(webView);
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    private void runCommand(String command, double argument) {
        WebView current = sharedWebView;
        if (current == null) return;
        String script;
        switch (command) {
            case "play": script = "(()=>{const v=document.querySelector('video');if(v&&v.paused){v.play().catch(()=>document.querySelector('#play-pause-button')?.click())}else if(!v)document.querySelector('#play-pause-button')?.click()})()"; break;
            case "pause": script = "window.__pearLiteUserPauseAt=Date.now();(()=>{const v=document.querySelector('video');if(v&&!v.paused)v.pause();else if(!v)document.querySelector('#play-pause-button')?.click()})()"; break;
            case "toggle": script = "window.__pearLiteUserPauseAt=Date.now();(()=>{const v=document.querySelector('video');if(v){if(v.paused)v.play();else v.pause()}else document.querySelector('#play-pause-button')?.click()})()"; break;
            case "next": script = "document.querySelector('.next-button')?.click()"; break;
            case "prev": script = "document.querySelector('.previous-button')?.click()"; break;
            case "seek": script = "(()=>{const v=document.querySelector('video');if(v)v.currentTime=" + safeNumber(argument) + "})()"; break;
            case "openVideo": script = "location.href='https://music.youtube.com/watch?v='+" + safeJsonString(currentVideoId); break;
            default: return;
        }
        current.evaluateJavascript(script, null);
    }

    private void sendLocalOrExternalCommand(String command, double argument) {
        if (computerMode) {
            sendPcCommand(command, argument);
            return;
        }
        if (PhoneMediaListenerService.dispatch(command, argument)) return;
        runCommand(command, argument);
    }

    private static String safeJsonString(String value) {
        try { return new org.json.JSONObject().put("v", value).getString("v").replace("'", "\\'"); }
        catch (Exception ignored) { return ""; }
    }

    private static String safeNumber(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) return "0";
        return Double.toString(Math.max(0, Math.min(86400, value)));
    }

    private View buildPlayerLayout() {
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(Color.BLACK);
        frame.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(12), dp(10), dp(8), dp(10));
        card.setBackground(Ui.ripple(Ui.BG_PLAYER, 14, this));
        card.setElevation(dp(8));

        artworkView = new ImageView(this);
        artworkView.setImageResource(R.drawable.ic_music_note);
        artworkView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        card.addView(artworkView, new LinearLayout.LayoutParams(dp(52), dp(52)));

        LinearLayout text = Ui.column(this);
        text.setGravity(Gravity.CENTER_VERTICAL);
        text.setPadding(dp(12), 0, dp(8), 0);
        titleView = Ui.text(this, "Waiting for a song…", 14, Ui.TEXT, true);
        titleView.setContentDescription("Open full-screen player");
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleView.setOnClickListener(v -> showFullPlayer());
        artistView = Ui.text(this, "Play music in YouTube Music", 12, Ui.TEXT_DIM, false);
        artistView.setSingleLine(true);
        artistView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        text.addView(titleView);
        text.addView(artistView, topMargin(4));
        card.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageView previous = miniControl(R.drawable.ic_prev, "Previous song");
        previous.setOnClickListener(v -> sendLocalOrExternalCommand("prev", 0));
        card.addView(previous, new LinearLayout.LayoutParams(dp(40), dp(48)));
        playPauseView = miniControl(R.drawable.ic_play, "Play or pause");
        playPauseView.setOnClickListener(v -> sendLocalOrExternalCommand("toggle", 0));
        card.addView(playPauseView, new LinearLayout.LayoutParams(dp(44), dp(48)));
        ImageView next = miniControl(R.drawable.ic_next, "Next song");
        next.setOnClickListener(v -> sendLocalOrExternalCommand("next", 0));
        card.addView(next, new LinearLayout.LayoutParams(dp(40), dp(48)));

        FrameLayout.LayoutParams cardParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        cardParams.setMargins(dp(12), dp(58), dp(12), 0);
        frame.addView(card, cardParams);
        card.setOnClickListener(v -> showFullPlayer());

        accessHint = Ui.text(this, "Enable Pear Lite in Android Notification access to show and control the song playing in YouTube Music.", 12, Ui.TEXT, true);
        accessHint.setGravity(Gravity.CENTER);
        accessHint.setPadding(dp(12), dp(10), dp(12), dp(10));
        accessHint.setBackground(Ui.ripple(Ui.BG_SURFACE, 12, this));
        accessHint.setOnClickListener(v -> openNotificationAccess());
        FrameLayout.LayoutParams hintParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        hintParams.setMargins(dp(12), dp(142), dp(12), 0);
        frame.addView(accessHint, hintParams);
        accessHint.setVisibility(PhoneMediaListenerService.hasAccess(this) ? View.GONE : View.VISIBLE);

        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setGravity(Gravity.CENTER);
        phoneModeButton = Ui.text(this, "PHONE", 12, Ui.TEXT, true);
        phoneModeButton.setGravity(Gravity.CENTER);
        phoneModeButton.setPadding(dp(18), dp(10), dp(18), dp(10));
        computerModeButton = Ui.text(this, "COMPUTER", 12, Ui.TEXT_DIM, true);
        computerModeButton.setGravity(Gravity.CENTER);
        computerModeButton.setPadding(dp(18), dp(10), dp(18), dp(10));
        modeRow.addView(phoneModeButton);
        modeRow.addView(computerModeButton);
        FrameLayout.LayoutParams modeParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        modeParams.bottomMargin = dp(230);
        frame.addView(modeRow, modeParams);
        phoneModeButton.setOnClickListener(v -> selectMode(false));
        computerModeButton.setOnClickListener(v -> selectMode(true));

        computerPanel = new LinearLayout(this);
        computerPanel.setOrientation(LinearLayout.VERTICAL);
        computerPanel.setPadding(dp(12), dp(10), dp(12), dp(10));
        computerPanel.setBackground(Ui.ripple(Ui.BG_PLAYER, 14, this));
        computerPanel.setElevation(dp(8));
        TextView computerHeading = Ui.text(this, "COMPUTER PLAYER", 11, Ui.TEXT_DIM, true);
        computerPanel.addView(computerHeading);
        LinearLayout connectionRow = new LinearLayout(this);
        connectionRow.setGravity(Gravity.CENTER_VERTICAL);
        pcAddressInput = new EditText(this);
        pcAddressInput.setSingleLine(true);
        pcAddressInput.setTextColor(Ui.TEXT);
        pcAddressInput.setHintTextColor(Ui.TEXT_FAINT);
        pcAddressInput.setHint("PC address (e.g. 192.168.1.10:8765)");
        pcAddressInput.setTextSize(13);
        pcAddressInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        pcAddressInput.setBackground(Ui.stroke(Ui.BG_PAGE, Ui.STROKE, 8, 1, this));
        pcAddressInput.setPadding(dp(8), dp(7), dp(8), dp(7));
        String lastHost = Prefs.lastHost(this);
        if (!lastHost.isEmpty()) pcAddressInput.setText(lastHost + ":" + Prefs.lastPort(this));
        connectionRow.addView(pcAddressInput, new LinearLayout.LayoutParams(0, dp(42), 1f));
        TextView connect = Ui.button(this, "Connect", true);
        LinearLayout.LayoutParams connectParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(42));
        connectParams.leftMargin = dp(8);
        connectionRow.addView(connect, connectParams);
        connect.setOnClickListener(v -> connectPc());
        computerPanel.addView(connectionRow, topMargin(7));
        pcPinInput = new EditText(this);
        pcPinInput.setSingleLine(true);
        pcPinInput.setHint("6-digit PIN (first pairing)");
        pcPinInput.setTextColor(Ui.TEXT);
        pcPinInput.setHintTextColor(Ui.TEXT_FAINT);
        pcPinInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        pcPinInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        pcPinInput.setBackground(Ui.stroke(Ui.BG_PAGE, Ui.STROKE, 8, 1, this));
        pcPinInput.setPadding(dp(8), dp(7), dp(8), dp(7));
        computerPanel.addView(pcPinInput, topMargin(6));
        pcStatusView = Ui.text(this, "Not connected", 11, Ui.TEXT_DIM, false);
        computerPanel.addView(pcStatusView, topMargin(5));
        pcTrackView = Ui.text(this, "Connect to control your PC's music", 12, Ui.TEXT, true);
        pcTrackView.setOnClickListener(v -> showFullPlayer());
        pcTrackView.setMaxLines(2);
        pcTrackView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        computerPanel.addView(pcTrackView, topMargin(3));
        LinearLayout pcControls = new LinearLayout(this);
        pcControls.setGravity(Gravity.CENTER);
        addPcControl(pcControls, "Previous", "prev");
        addPcControl(pcControls, "Play / Pause", "toggle");
        addPcControl(pcControls, "Next", "next");
        computerPanel.addView(pcControls, topMargin(3));
        FrameLayout.LayoutParams computerParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        computerParams.setMargins(dp(12), 0, dp(12), dp(12));
        frame.addView(computerPanel, computerParams);
        buildFullPlayer(frame);
        selectMode(false);
        return frame;
    }

    private void buildFullPlayer(FrameLayout root) {
        fullPlayerOverlay = new FrameLayout(this);
        fullPlayerOverlay.setBackgroundColor(0xFF101010);
        fullPlayerOverlay.setVisibility(View.GONE);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setPadding(dp(24), dp(18), dp(24), dp(28));
        fullPlayerOverlay.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView close = Ui.text(this, "⌄", 30, Ui.TEXT, true);
        close.setGravity(Gravity.CENTER);
        close.setContentDescription("Close full-screen player");
        close.setOnClickListener(v -> fullPlayerOverlay.setVisibility(View.GONE));
        header.addView(close, new LinearLayout.LayoutParams(dp(48), dp(48)));
        fullSourceView = Ui.text(this, "Playing on this phone", 14, Ui.TEXT_DIM, true);
        fullSourceView.setGravity(Gravity.CENTER);
        header.addView(fullSourceView, new LinearLayout.LayoutParams(0, dp(48), 1f));
        content.addView(header);
        View spacer = new View(this);
        content.addView(spacer, new LinearLayout.LayoutParams(1, 0, 1f));

        fullArtworkView = new ImageView(this);
        fullArtworkView.setImageResource(R.drawable.ic_music_note);
        fullArtworkView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        int artSize = Math.min(getResources().getDisplayMetrics().widthPixels - dp(56), dp(340));
        content.addView(fullArtworkView, new LinearLayout.LayoutParams(artSize, artSize));

        fullTitleView = Ui.text(this, "Waiting for a song…", 23, Ui.TEXT, true);
        fullTitleView.setGravity(Gravity.CENTER);
        fullTitleView.setSingleLine(true);
        fullTitleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        content.addView(fullTitleView, topMargin(22));
        fullArtistView = Ui.text(this, "", 16, Ui.TEXT_DIM, false);
        fullArtistView.setGravity(Gravity.CENTER);
        fullArtistView.setSingleLine(true);
        fullArtistView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        content.addView(fullArtistView, topMargin(6));

        fullSeekBar = new SeekBar(this);
        fullSeekBar.setMax(1000);
        fullSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (fromUser && duration > 0) fullArtistView.setContentDescription(
                        Ui.formatTime(duration * value / 1000.0));
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { draggingFullSeek = true; }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                draggingFullSeek = false;
                if (duration > 0) {
                    position = duration * bar.getProgress() / 1000.0;
                    sendLocalOrExternalCommand("seek", position);
                    updateFullPlayer();
                }
            }
        });
        content.addView(fullSeekBar, topMargin(24));
        LinearLayout times = new LinearLayout(this);
        fullElapsedView = Ui.timeText(this, 12, Ui.TEXT_DIM);
        times.addView(fullElapsedView);
        View timeSpace = new View(this);
        times.addView(timeSpace, new LinearLayout.LayoutParams(0, dp(1), 1f));
        fullDurationView = Ui.timeText(this, 12, Ui.TEXT_DIM);
        fullDurationView.setText(Ui.formatTime(duration));
        times.addView(fullDurationView);
        content.addView(times);

        View controlsSpacer = new View(this);
        content.addView(controlsSpacer, new LinearLayout.LayoutParams(1, 0, 1f));
        LinearLayout controls = new LinearLayout(this);
        controls.setGravity(Gravity.CENTER);
        ImageView previous = miniControl(R.drawable.ic_prev, "Previous song");
        previous.setOnClickListener(v -> sendLocalOrExternalCommand("prev", 0));
        controls.addView(previous);
        ImageView play = miniControl(R.drawable.ic_play, "Play or pause");
        play.setOnClickListener(v -> sendLocalOrExternalCommand("toggle", 0));
        fullPlayerOverlay.setTag(play);
        controls.addView(play, new LinearLayout.LayoutParams(dp(64), dp(64)));
        ImageView next = miniControl(R.drawable.ic_next, "Next song");
        next.setOnClickListener(v -> sendLocalOrExternalCommand("next", 0));
        controls.addView(next);
        content.addView(controls);
        root.addView(fullPlayerOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private final Runnable fullPlayerTick = new Runnable() {
        @Override public void run() {
            if (fullPlayerOverlay == null || fullPlayerOverlay.getVisibility() != View.VISIBLE) return;
            updateFullPlayer();
            handler.postDelayed(this, 500);
        }
    };

    private void showFullPlayer() {
        fullPlayerOverlay.setVisibility(View.VISIBLE);
        updateFullPlayer();
        handler.removeCallbacks(fullPlayerTick);
        handler.post(fullPlayerTick);
    }

    private void updateFullPlayer() {
        if (fullTitleView == null) return;
        fullTitleView.setText(pageTitle);
        fullArtistView.setText(pageArtist);
        if (artwork != null) fullArtworkView.setImageBitmap(artwork);
        fullSourceView.setText(computerMode ? "Playing on computer" : "Playing on this phone");
        fullElapsedView.setText(Ui.formatTime(position));
        fullDurationView.setText(Ui.formatTime(duration));
        ImageView bigPlay = (ImageView) fullPlayerOverlay.getTag();
        bigPlay.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        bigPlay.setContentDescription(playing ? "Pause" : "Play");
        if (!draggingFullSeek && duration > 0) {
            fullSeekBar.setProgress((int) Math.round(Math.min(1, position / duration) * 1000));
        }
    }

    private void selectMode(boolean useComputer) {
        if (!modeInitialized) {
            modeInitialized = true;
            computerMode = !useComputer;
        }
        if (computerMode == useComputer) {
            computerPanel.setVisibility(useComputer ? View.VISIBLE : View.GONE);
            return;
        }
        computerMode = useComputer;
        if (useComputer) {
            localWasPlayingOnSwitch = playing;
            if (localWasPlayingOnSwitch) runCommand("pause", 0);
            final String videoId = currentVideoId;
            if (pcClient != null && !videoId.isEmpty()) {
                network.execute(() -> {
                    RemoteClient.Result handoff = pcClient.playVideo(videoId);
                    if (!handoff.ok()) handler.post(() -> pcStatusView.setText(
                            "PC connected; couldn't transfer this video, using PC controls"));
                });
            } else if (pcClient != null && localWasPlayingOnSwitch) {
                sendPcCommand("play", 0);
            }
        } else {
            pcWasPlayingOnSwitch = pcCurrentlyPlaying;
            if (pcClient != null && pcWasPlayingOnSwitch) sendPcCommand("pause", 0);
            if (pcWasPlayingOnSwitch && !currentVideoId.isEmpty()) {
                runCommand("openVideo", 0);
            } else if (pcWasPlayingOnSwitch) runCommand("play", 0);
        }
        webView.setVisibility(useComputer ? View.INVISIBLE : View.VISIBLE);
        computerPanel.setVisibility(useComputer ? View.VISIBLE : View.GONE);
        phoneModeButton.setBackground(Ui.ripple(useComputer ? Ui.BG_PLAYER : Ui.ACCENT, 10, this));
        computerModeButton.setBackground(Ui.ripple(useComputer ? Ui.ACCENT : Ui.BG_PLAYER, 10, this));
        phoneModeButton.setTextColor(useComputer ? Ui.TEXT_DIM : Ui.TEXT);
        computerModeButton.setTextColor(useComputer ? Ui.TEXT : Ui.TEXT_DIM);
        if (useComputer && pcClient == null) pcAddressInput.requestFocus();
    }

    private void loadArtworkForCard(String url) {
        if (url.equals(lastArtworkUrl)) return;
        lastArtworkUrl = url;
        new Thread(() -> {
            try {
                java.net.HttpURLConnection connection = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                connection.setConnectTimeout(4000);
                connection.setReadTimeout(4000);
                Bitmap bitmap;
                try (java.io.InputStream in = connection.getInputStream()) { bitmap = BitmapFactory.decodeStream(in); }
                finally { connection.disconnect(); }
                if (bitmap != null) runOnUiThread(() -> artworkView.setImageBitmap(bitmap));
            } catch (Exception ignored) { }
        }, "pear-lite-pc-art").start();
    }

    private void addPcControl(LinearLayout row, String label, String command) {
        TextView button = Ui.text(this, label, 12, Ui.TEXT, true);
        button.setGravity(Gravity.CENTER);
        button.setBackground(Ui.ripple(Ui.BG_SURFACE_HI, 10, this));
        button.setPadding(dp(14), dp(8), dp(14), dp(8));
        button.setOnClickListener(v -> sendPcCommand(command, 0));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(40));
        params.leftMargin = dp(4);
        params.rightMargin = dp(4);
        row.addView(button, params);
    }

    private void connectPc() {
        String value = pcAddressInput.getText().toString().trim().replaceFirst("(?i)^https?://", "");
        int port = 8765;
        int colon = value.lastIndexOf(':');
        if (colon > 0) {
            try { port = Integer.parseInt(value.substring(colon + 1)); value = value.substring(0, colon); }
            catch (NumberFormatException ignored) { pcStatusView.setText("Address must end with a port, e.g. :8765"); return; }
        }
        String host = value.replaceAll("/.*$", "").trim();
        if (host.isEmpty() || port < 1 || port > 65535) {
            pcStatusView.setText("Enter a valid PC address and port");
            return;
        }
        final String finalHost = host;
        final int finalPort = port;
        final String enteredPin = pcPinInput.getText().toString().trim();
        pcStatusView.setText("Connecting to " + host + ":" + port + "…");
        network.execute(() -> {
            RemoteClient candidate = new RemoteClient(finalHost, finalPort);
            RemoteClient.Result info = candidate.info();
            if (info.ok()) {
                String token = Prefs.token(this, finalHost, finalPort);
                if (token != null) {
                    candidate.setToken(token);
                    finishPcConnect(candidate);
                } else {
                    String pin = enteredPin;
                    if (!pin.matches("\\d{6}")) {
                        handler.post(() -> pcStatusView.setText("Enter the 6-digit PIN from the PC tray menu"));
                        return;
                    }
                    RemoteClient.Result paired = candidate.pair(pin, Prefs.phoneName(this));
                    if (!paired.ok() || paired.json == null) {
                        handler.post(() -> pcStatusView.setText("Pairing failed: check PIN and PC firewall"));
                        return;
                    }
                    candidate.setToken(paired.json.optString("token", ""));
                    Prefs.saveToken(this, finalHost, finalPort, candidate.token());
                    Prefs.saveLast(this, finalHost, finalPort, paired.json.optString("device", finalHost));
                    finishPcConnect(candidate);
                }
            } else handler.post(() -> pcStatusView.setText("PC unreachable; check same Wi-Fi and firewall"));
        });
    }

    private void finishPcConnect(RemoteClient candidate) {
        handler.post(() -> {
            pcClient = candidate;
            pcPinInput.setVisibility(View.GONE);
            pcStatusView.setText("PC connected · " + candidate.address());
            pcPoll.run();
        });
    }

    private void sendPcCommand(String command, double argument) {
        RemoteClient current = pcClient;
        if (current == null) {
            pcStatusView.setText("Connect to your PC first");
            return;
        }
        network.execute(() -> {
            RemoteClient.Result result = current.command(command, argument);
            handler.post(() -> {
                if (result.ok()) pcPoll.run();
                else pcStatusView.setText("PC command failed; reconnect to Pear Lite");
            });
        });
    }

    private int dp(float value) { return Ui.dp(this, value); }

    private ImageView miniControl(int icon, String description) {
        ImageView view = Ui.iconButton(this, icon, Ui.TEXT, 44, 22);
        view.setContentDescription(description);
        return view;
    }

    private LinearLayout.LayoutParams topMargin(int value) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(value);
        return params;
    }

    private void openNotificationAccess() {
        try { startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); }
        catch (Exception ignored) { }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (accessHint != null) accessHint.setVisibility(
                PhoneMediaListenerService.hasAccess(this) ? View.GONE : View.VISIBLE);
    }

    private void updateExternalMedia(String title, String artist, double pos, double dur,
                                     boolean isPlaying, Bitmap art, String packageName, String videoId) {
        if (computerMode) return;
        if (title == null || title.trim().isEmpty()) {
            if (!PhoneMediaListenerService.hasActiveSession()) return;
            title = packageName != null && packageName.contains("youtube")
                    ? "YouTube Music" : "Music on this phone";
        }
        pageTitle = title.trim();
        pageArtist = artist == null || artist.trim().isEmpty() ? "" : artist.trim();
        currentVideoId = videoId == null ? "" : videoId;
        position = Math.max(0, pos);
        duration = Math.max(0, dur);
        playing = isPlaying;
        titleView.setText(pageTitle);
        artistView.setText(pageArtist);
        playPauseView.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        playPauseView.setContentDescription(playing ? "Pause" : "Play");
        if (art != null) {
            artwork = art;
            artworkView.setImageBitmap(art);
            fullArtworkView.setImageBitmap(art);
        }
        artworkView.setOnClickListener(v -> showFullPlayer());
        accessHint.setVisibility(View.GONE);
        updateFullPlayer();
    }

    private void updateFromPage(String title, String artist, double pos, double dur, boolean isPlaying, String artUrl, String videoId) {
        currentVideoId = videoId == null ? "" : videoId;
        pageTitle = title == null || title.trim().isEmpty() ? "YouTube Music" : title.trim();
        pageArtist = artist == null || artist.trim().isEmpty() ? "Play music in YouTube Music" : artist.trim();
        position = Math.max(0, pos);
        duration = Math.max(0, dur);
        playing = isPlaying;
        if (titleView != null) titleView.setText(pageTitle);
        if (artistView != null) artistView.setText(pageArtist);
        if (playPauseView != null) {
            playPauseView.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
            playPauseView.setContentDescription(playing ? "Pause" : "Play");
        }
        updateFullPlayer();
        LocalPlaybackService.updateFromPage(pageTitle, pageArtist, "", position, duration, playing);
        if (artUrl != null && artUrl.startsWith("https://") && !artUrl.equals(lastArtworkUrl)) {
            lastArtworkUrl = artUrl;
            new Thread(() -> {
                try {
                    java.net.URL url = new java.net.URL(artUrl);
                    java.net.HttpURLConnection connection = (java.net.HttpURLConnection) url.openConnection();
                    connection.setConnectTimeout(4000);
                    connection.setReadTimeout(4000);
                    connection.setInstanceFollowRedirects(true);
                    Bitmap bitmap;
                    try (java.io.InputStream in = connection.getInputStream()) {
                        bitmap = BitmapFactory.decodeStream(in);
                    } finally { connection.disconnect(); }
                    if (bitmap != null) runOnUiThread(() -> {
                        artwork = bitmap;
                        if (artworkView != null) artworkView.setImageBitmap(bitmap);
                        if (fullArtworkView != null) fullArtworkView.setImageBitmap(bitmap);
                        LocalPlaybackService.updateArtworkFromPage(bitmap);
                    });
                } catch (Exception ignored) { }
            }, "pear-lite-artwork").start();
        }
    }

    static final class PageBridge {
        PageBridge(LocalPlayerActivity activity) { }

        @JavascriptInterface
        public void report(String title, String artist, double position, double duration,
                           boolean playing, String art, String videoId) {
            LocalPlayerActivity target = active.get();
            if (target != null) target.runOnUiThread(() -> target.updateFromPage(
                    title, artist, position, duration, playing, art, videoId));
            else LocalPlaybackService.updateFromPage(title, artist, "", position, duration, playing);
        }
    }
}
