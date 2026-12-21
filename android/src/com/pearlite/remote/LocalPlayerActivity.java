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
import android.widget.ScrollView;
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
    private String pageAlbum = "";
    private String pcVideoId = "";
    private String pcTitle = "";
    private double pcPosition;
    private String pcDevice = "";
    private int pcVolume;
    private boolean pcMuted;
    private String phoneSnapshotId = "";
    private double phoneSnapshotPosition;
    private boolean phoneSnapshotPlaying;
    private boolean pendingTransferToPc;
    /** True once the built-in YouTube Music page has a song; other apps' sessions are then ignored. */
    private boolean webHasSong;
    private boolean draggingVolume;
    private FrameLayout fullArtWrap;
    private ImageView fullArtPlaceholder;
    private ImageView fullToggleIcon;
    private TextView fullAlbumView;
    private ImageView sheetBack;
    private ImageView showOnPcIcon;
    private View chipDot;
    private TextView transferButton;
    private SeekBar volumeBar;
    private TextView volumeLabel;
    private ImageView muteButton;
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
            handler.removeCallbacks(this);
            if (pcClient == null || isFinishing()) return;
            final RemoteClient current = pcClient;
            network.execute(() -> {
                RemoteClient.Result result = current.state();
                handler.post(() -> {
                    if (current != pcClient || result == null) return;
                    if (result.ok()) {
                        RemoteClient.Playback state = RemoteClient.Playback.from(result.json);
                        pcCurrentlyPlaying = state.playing;
                        pcVideoId = state.videoId;
                        pcTitle = state.title;
                        pcPosition = state.position;
                        if (!state.device.isEmpty()) pcDevice = state.device;
                        if (computerMode) {
                            if (state.hasTrack) {
                                pageTitle = state.title;
                                pageArtist = state.artist;
                                pageAlbum = state.album;
                            } else {
                                pageTitle = "Nothing playing on the PC";
                                pageArtist = "Pick a song in Pear Lite on your computer";
                                pageAlbum = "";
                            }
                            position = state.position;
                            duration = state.duration;
                            playing = state.playing;
                            pcVolume = state.muted ? 0 : state.volume;
                            pcMuted = state.muted;
                            titleView.setText(pageTitle);
                            artistView.setText(pageArtist);
                            playPauseView.setImageResource(state.playing ? R.drawable.ic_pause : R.drawable.ic_play);
                            if (state.art != null && state.art.startsWith("https://")) loadArtworkForCard(state.art);
                            updateFullPlayer();
                        }
                        String name = pcDevice.isEmpty() ? current.address() : pcDevice;
                        pcStatusView.setText("Connected · " + name
                                + (state.version.isEmpty() ? "" : " · Pear Lite " + state.version));
                    } else {
                        pcTrackView.setText("PC not reachable");
                        pcStatusView.setText("Check the PC connection");
                    }
                    handler.removeCallbacks(this);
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
                    view.evaluateJavascript(RESUME_SCRIPT, null);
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

    /** Resume a song moved here from the PC: seek to where it was and play if it was playing. */
    private static final String RESUME_SCRIPT = "(() => { let r = null; try { r = JSON.parse(sessionStorage.getItem('pearLiteResume') || 'null'); } catch (e) {} if (!r || !r.id || new URLSearchParams(location.search).get('v') !== r.id) return; sessionStorage.removeItem('pearLiteResume'); let tries = 0; const go = () => { const v = document.querySelector('video'); if (v && v.readyState >= 1) { if (r.t > 1 && (!isFinite(v.duration) || r.t < v.duration - 2)) v.currentTime = r.t; if (r.play) v.play().catch(() => {}); else v.pause(); return; } if (++tries < 80) setTimeout(go, 250); }; go(); })()";

    private static final String AD_BLOCK_SCRIPT = "(() => { if (window.__pearLiteMobileAdBlock) return; window.__pearLiteMobileAdBlock=true; const css='.ytp-ad-overlay-container,.ytp-ad-text-overlay,.ytmusic-ad-slot-renderer,ytmusic-display-ad-renderer,ytmusic-promoted-sparkles-web-renderer{display:none!important;visibility:hidden!important}'; const addStyle=()=>{if(!document.getElementById('pear-lite-mobile-adblock')){const s=document.createElement('style');s.id='pear-lite-mobile-adblock';s.textContent=css;(document.head||document.documentElement).appendChild(s)}}; const prune=o=>{if(!o||typeof o!=='object')return;for(const k of ['adPlacements','adSlots','playerAds','adBreakHeartbeatParams'])delete o[k];if(o.playerResponse)prune(o.playerResponse)}; try{const parse=JSON.parse;JSON.parse=new Proxy(parse,{apply(t,self,args){const r=Reflect.apply(t,self,args);try{prune(r)}catch(e){}return r}});const json=Response.prototype.json;Response.prototype.json=new Proxy(json,{apply(t,self,args){return Reflect.apply(t,self,args).then(r=>{try{prune(r)}catch(e){}return r})}})}catch(e){} let saved=null; const deep=(root,sel)=>{try{const found=root.querySelector(sel);if(found)return found;for(const el of root.querySelectorAll('*'))if(el.shadowRoot){const nested=deep(el.shadowRoot,sel);if(nested)return nested}}catch(e){}return null};const skip=()=>{const p=deep(document,'#movie_player');if(!p||!p.classList.contains('ad-showing')){if(saved){const v=deep(document,'video');if(v){v.muted=saved.muted;v.playbackRate=saved.rate}saved=null}addStyle();return}const b=deep(document,'.ytp-skip-ad-button')||deep(document,'.ytp-ad-skip-button')||deep(document,'.ytp-ad-skip-button-modern');if(b){b.click();return}const v=deep(document,'video');if(v){if(!saved)saved={muted:v.muted,rate:v.playbackRate};v.muted=true;v.playbackRate=16}}; new MutationObserver(skip).observe(document.documentElement,{childList:true,subtree:true,attributes:true,attributeFilter:['class']});setInterval(skip,500);addStyle(); })()";

    private static final String MEDIA_REPORT_SCRIPT = "(() => { if (window.__pearLitePhoneReport) return; window.__pearLitePhoneReport = true; const deep=(root,sel)=>{try{const direct=root.querySelector(sel);if(direct)return direct;for(const el of root.querySelectorAll('*'))if(el.shadowRoot){const found=deep(el.shadowRoot,sel);if(found)return found}}catch(e){}return null}; const send=()=>{if(!window.PearLitePhone)return;const m=navigator.mediaSession&&navigator.mediaSession.metadata;const v=deep(document,'video');let title=m&&m.title||deep(document,'ytmusic-player-bar .title')?.textContent?.trim()||deep(document,'ytmusic-player-bar #title')?.textContent?.trim()||'';if(!title){title=(document.title||'').replace(/\\s*[-|]\\s*YouTube Music.*$/i,'').trim()}const artist=m&&m.artist||deep(document,'ytmusic-player-bar .byline')?.textContent?.trim()||deep(document,'ytmusic-player-bar #byline')?.textContent?.trim()||'';const img=deep(document,'ytmusic-player-bar img');const art=m&&m.artwork&&m.artwork.length?m.artwork[m.artwork.length-1].src:(img&&(img.currentSrc||img.src)||'');try{PearLitePhone.report(title,artist,v?v.currentTime||0:0,v&&Number.isFinite(v.duration)?v.duration:0,!!(v&&!v.paused&&!v.ended),art,(()=>{try{const p=deep(document,'#movie_player');const d=p&&p.getVideoData&&p.getVideoData();if(d&&d.video_id)return d.video_id}catch(e){}return new URLSearchParams(location.search).get('v')||''})())}catch(e){}};document.addEventListener('play',send,true);document.addEventListener('pause',send,true);document.addEventListener('timeupdate',send,true);document.addEventListener('loadedmetadata',send,true);setInterval(send,1000);send();})()";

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
        if (fullPlayerOverlay != null && fullPlayerOverlay.getVisibility() == View.VISIBLE && !computerMode) {
            hideFullPlayer();
            return;
        }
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
            default: return;
        }
        current.evaluateJavascript(script, null);
    }

    private void sendLocalOrExternalCommand(String command, double argument) {
        if (computerMode) {
            sendPcCommand(command, argument);
            return;
        }
        if (!webHasSong && PhoneMediaListenerService.dispatch(command, argument)) return;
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

        buildFullPlayer(frame);
        selectMode(false);
        return frame;
    }

    // ------------------------------------------------------------------ player sheet
    // One player for both sources, styled like the remote player screen: source chip,
    // Phone/Computer switch (switching moves the song and its position), big artwork,
    // seek bar, transport with ±10 s, volume, and a transfer button.

    private void buildFullPlayer(FrameLayout root) {
        fullPlayerOverlay = new FrameLayout(this);
        fullPlayerOverlay.setBackgroundColor(Ui.BG_PLAYER);
        fullPlayerOverlay.setVisibility(View.GONE);
        fullPlayerOverlay.setClickable(true);
        fullPlayerOverlay.setElevation(dp(24));
        LinearLayout outer = Ui.column(this);
        fullPlayerOverlay.addView(outer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Top bar: close, source chip, show-on-PC.
        LinearLayout topBar = Ui.row(this);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(6), dp(6), dp(6), dp(2));
        sheetBack = Ui.iconButton(this, R.drawable.ic_arrow_back, Ui.TEXT, 44, 22);
        sheetBack.setContentDescription("Back to YouTube Music");
        sheetBack.setOnClickListener(v -> hideFullPlayer());
        topBar.addView(sheetBack);
        LinearLayout chip = Ui.row(this);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setBackground(Ui.solid(Ui.BG_SURFACE, 16, this));
        chip.setPadding(dp(10), dp(6), dp(12), dp(6));
        chipDot = new View(this);
        chip.addView(chipDot, new LinearLayout.LayoutParams(dp(8), dp(8)));
        fullSourceView = Ui.text(this, "This phone", 12, Ui.TEXT_DIM, false);
        fullSourceView.setSingleLine(true);
        fullSourceView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        fullSourceView.setMaxWidth(dp(150));
        LinearLayout.LayoutParams chipTextParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chipTextParams.leftMargin = dp(8);
        chip.addView(fullSourceView, chipTextParams);
        LinearLayout.LayoutParams chipParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chipParams.leftMargin = dp(4);
        topBar.addView(chip, chipParams);
        topBar.addView(Ui.flexibleSpace(this));
        showOnPcIcon = Ui.iconButton(this, R.drawable.ic_show, Ui.TEXT_DIM, 44, 20);
        showOnPcIcon.setContentDescription("Show on PC");
        showOnPcIcon.setOnClickListener(v -> sendPcCommand("show", 0));
        topBar.addView(showOnPcIcon);
        outer.addView(topBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout content = Ui.column(this);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setPadding(dp(24), dp(4), dp(24), dp(28));
        scroll.addView(content);
        outer.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Where the music plays. Switching transfers the current song.
        LinearLayout modeRow = Ui.row(this);
        modeRow.setGravity(Gravity.CENTER);
        modeRow.setBackground(Ui.solid(Ui.BG_SURFACE, 22, this));
        modeRow.setPadding(dp(4), dp(4), dp(4), dp(4));
        phoneModeButton = modeButton("This phone", R.drawable.ic_music_note);
        computerModeButton = modeButton("Computer", R.drawable.ic_monitor);
        modeRow.addView(phoneModeButton, new LinearLayout.LayoutParams(0, dp(40), 1f));
        modeRow.addView(computerModeButton, new LinearLayout.LayoutParams(0, dp(40), 1f));
        phoneModeButton.setOnClickListener(v -> selectMode(false));
        computerModeButton.setOnClickListener(v -> selectMode(true));
        content.addView(modeRow, topMargin(2));

        // Connect card, only while Computer is chosen and no PC is paired yet.
        computerPanel = Ui.column(this);
        computerPanel.setPadding(dp(14), dp(12), dp(14), dp(12));
        computerPanel.setBackground(Ui.solid(Ui.BG_SURFACE, 14, this));
        computerPanel.addView(Ui.text(this, "Connect to Pear Lite on your PC", 14, Ui.TEXT, true));
        TextView connectHint = Ui.text(this, "Right-click the Pear Lite tray icon → Phone remote… for the address and PIN.", 12, Ui.TEXT_DIM, false);
        computerPanel.addView(connectHint, topMargin(4));
        LinearLayout connectionRow = Ui.row(this);
        connectionRow.setGravity(Gravity.CENTER_VERTICAL);
        pcAddressInput = new EditText(this);
        pcAddressInput.setSingleLine(true);
        pcAddressInput.setTextColor(Ui.TEXT);
        pcAddressInput.setHintTextColor(Ui.TEXT_FAINT);
        pcAddressInput.setHint("192.168.1.10:8765");
        pcAddressInput.setTextSize(14);
        pcAddressInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        pcAddressInput.setBackground(Ui.stroke(Ui.BG_PAGE, Ui.STROKE, 10, 1, this));
        pcAddressInput.setPadding(dp(10), dp(8), dp(10), dp(8));
        String lastHost = Prefs.lastHost(this);
        if (!lastHost.isEmpty()) pcAddressInput.setText(lastHost + ":" + Prefs.lastPort(this));
        connectionRow.addView(pcAddressInput, new LinearLayout.LayoutParams(0, dp(44), 1f));
        TextView connect = Ui.button(this, "Connect", true);
        LinearLayout.LayoutParams connectParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        connectParams.leftMargin = dp(8);
        connectionRow.addView(connect, connectParams);
        connect.setOnClickListener(v -> connectPc());
        computerPanel.addView(connectionRow, topMargin(10));
        pcPinInput = new EditText(this);
        pcPinInput.setSingleLine(true);
        pcPinInput.setHint("6-digit PIN (first time only)");
        pcPinInput.setTextColor(Ui.TEXT);
        pcPinInput.setHintTextColor(Ui.TEXT_FAINT);
        pcPinInput.setTextSize(14);
        pcPinInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        pcPinInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        pcPinInput.setBackground(Ui.stroke(Ui.BG_PAGE, Ui.STROKE, 10, 1, this));
        pcPinInput.setPadding(dp(10), dp(8), dp(10), dp(8));
        computerPanel.addView(pcPinInput, sized(ViewGroup.LayoutParams.MATCH_PARENT, dp(44), 8));
        pcTrackView = Ui.text(this, "", 12, Ui.TEXT_DIM, false);
        pcTrackView.setVisibility(View.GONE);
        computerPanel.addView(pcTrackView);
        content.addView(computerPanel, topMargin(14));

        // Artwork.
        int artSize = Math.min(getResources().getDisplayMetrics().widthPixels - dp(96), dp(340));
        artSize = Math.max(dp(140), Math.min(artSize, getResources().getDisplayMetrics().heightPixels - dp(380)));
        fullArtWrap = new FrameLayout(this);
        fullArtWrap.setBackground(Ui.gradient(0xFF2C2C2C, 0xFF232323, 6, this));
        fullArtWrap.setClipToOutline(true);
        fullArtworkView = new ImageView(this);
        fullArtworkView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        fullArtWrap.addView(fullArtworkView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        fullArtPlaceholder = new ImageView(this);
        fullArtPlaceholder.setImageResource(R.drawable.ic_music_note);
        fullArtPlaceholder.setColorFilter(0x44FFFFFF);
        fullArtWrap.addView(fullArtPlaceholder, new FrameLayout.LayoutParams(dp(64), dp(64), Gravity.CENTER));
        LinearLayout.LayoutParams artParams = new LinearLayout.LayoutParams(artSize, artSize);
        artParams.topMargin = dp(18);
        content.addView(fullArtWrap, artParams);

        fullTitleView = Ui.text(this, "Nothing playing", 23, Ui.TEXT, true);
        fullTitleView.setGravity(Gravity.CENTER);
        fullTitleView.setSingleLine(true);
        fullTitleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        content.addView(fullTitleView, topMargin(14));
        fullArtistView = Ui.text(this, "", 15, Ui.TEXT_DIM, false);
        fullArtistView.setGravity(Gravity.CENTER);
        fullArtistView.setSingleLine(true);
        fullArtistView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        content.addView(fullArtistView, topMargin(2));
        fullAlbumView = Ui.text(this, "", 12, Ui.TEXT_FAINT, false);
        fullAlbumView.setGravity(Gravity.CENTER);
        fullAlbumView.setSingleLine(true);
        fullAlbumView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        content.addView(fullAlbumView, topMargin(2));

        fullSeekBar = new SeekBar(this);
        fullSeekBar.setMax(1000);
        fullSeekBar.setProgressDrawable(getDrawable(R.drawable.seek_progress));
        fullSeekBar.setThumb(getDrawable(R.drawable.seek_thumb));
        fullSeekBar.setSplitTrack(false);
        fullSeekBar.setPadding(dp(7), dp(6), dp(7), dp(6));
        fullSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (fromUser && duration > 0) fullElapsedView.setText(Ui.formatTime(duration * value / 1000.0));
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
        content.addView(fullSeekBar, sized(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 14));
        LinearLayout times = Ui.row(this);
        times.setGravity(Gravity.CENTER_VERTICAL);
        fullElapsedView = Ui.timeText(this, 11.5f, Ui.TEXT_DIM);
        fullDurationView = Ui.timeText(this, 11.5f, Ui.TEXT_DIM);
        times.addView(fullElapsedView);
        times.addView(new View(this), new LinearLayout.LayoutParams(0, dp(1), 1f));
        times.addView(fullDurationView);
        content.addView(times, topMargin(0));

        // Transport.
        LinearLayout transport = Ui.row(this);
        transport.setGravity(Gravity.CENTER);
        transport.addView(transportButton(R.drawable.ic_prev, "Previous", v -> sendLocalOrExternalCommand("prev", 0)));
        transport.addView(seekButton(R.drawable.ic_back10, "Back 10 seconds", -10));
        transport.addView(buildToggle());
        transport.addView(seekButton(R.drawable.ic_forward10, "Forward 10 seconds", 10));
        transport.addView(transportButton(R.drawable.ic_next, "Next", v -> sendLocalOrExternalCommand("next", 0)));
        content.addView(transport, topMargin(10));

        // Volume: the PC's volume in Computer mode, the phone's media volume otherwise.
        LinearLayout volumeRow = Ui.row(this);
        volumeRow.setGravity(Gravity.CENTER_VERTICAL);
        muteButton = Ui.iconButton(this, R.drawable.ic_volume_up, Ui.TEXT_DIM, 44, 22);
        muteButton.setContentDescription("Mute");
        muteButton.setOnClickListener(v -> {
            if (computerMode) sendPcCommand("mute", pcMuted ? 0 : 1);
            else setPhoneVolume(phoneVolumePercent() > 0 ? 0 : 50);
        });
        volumeRow.addView(muteButton);
        volumeBar = new SeekBar(this);
        volumeBar.setMax(100);
        volumeBar.setProgressDrawable(getDrawable(R.drawable.volume_progress));
        volumeBar.setThumb(getDrawable(R.drawable.volume_thumb));
        volumeBar.setSplitTrack(false);
        volumeBar.setPadding(dp(6), dp(6), dp(6), dp(6));
        volumeBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (!fromUser) return;
                volumeLabel.setText(value + "%");
                if (!computerMode) setPhoneVolume(value);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { draggingVolume = true; }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                draggingVolume = false;
                if (computerMode) { pcVolume = bar.getProgress(); sendPcCommand("volume", pcVolume); }
            }
        });
        LinearLayout.LayoutParams volumeParams = new LinearLayout.LayoutParams(0, dp(32), 1f);
        volumeParams.leftMargin = dp(6);
        volumeParams.rightMargin = dp(8);
        volumeRow.addView(volumeBar, volumeParams);
        volumeLabel = Ui.timeText(this, 11.5f, Ui.TEXT_DIM);
        volumeLabel.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        volumeRow.addView(volumeLabel, new LinearLayout.LayoutParams(dp(52), dp(44)));
        content.addView(volumeRow, topMargin(6));

        // Transfer: same as tapping the other side of the switch.
        transferButton = Ui.button(this, "Play on computer", false);
        transferButton.setCompoundDrawablePadding(dp(8));
        transferButton.setOnClickListener(v -> selectMode(!computerMode));
        content.addView(transferButton, topMargin(12));

        pcStatusView = Ui.text(this, "", 11, Ui.TEXT_FAINT, false);
        pcStatusView.setGravity(Gravity.CENTER);
        content.addView(pcStatusView, topMargin(18));

        root.addView(fullPlayerOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private TextView modeButton(String label, int icon) {
        TextView button = Ui.text(this, label, 13, Ui.TEXT_DIM, true);
        button.setGravity(Gravity.CENTER);
        button.setCompoundDrawablesWithIntrinsicBounds(icon, 0, 0, 0);
        button.setCompoundDrawablePadding(dp(6));
        button.setPadding(dp(14), 0, dp(14), 0);
        button.setClickable(true);
        button.setFocusable(true);
        return button;
    }

    private View transportButton(int icon, String description, View.OnClickListener click) {
        ImageView view = Ui.iconButton(this, icon, Ui.TEXT, 44, 24);
        view.setContentDescription(description);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(44), dp(44));
        params.leftMargin = dp(2);
        params.rightMargin = dp(2);
        view.setLayoutParams(params);
        view.setOnClickListener(click);
        return view;
    }

    private View seekButton(int icon, String description, int seconds) {
        FrameLayout container = new FrameLayout(this);
        container.setBackground(Ui.circleRipple(this, 0));
        container.setClickable(true);
        container.setFocusable(true);
        container.setContentDescription(description);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(44), dp(44));
        params.leftMargin = dp(2);
        params.rightMargin = dp(2);
        container.setLayoutParams(params);
        ImageView image = new ImageView(this);
        image.setImageResource(icon);
        image.setColorFilter(Ui.TEXT);
        container.addView(image, new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER));
        TextView ten = Ui.text(this, "10", 7.5f, Ui.TEXT, true);
        ten.setGravity(Gravity.CENTER);
        container.addView(ten, new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER));
        container.setOnClickListener(v -> seekRelative(seconds));
        return container;
    }

    private View buildToggle() {
        FrameLayout button = new FrameLayout(this);
        button.setBackground(Ui.circleRipple(this, 0));
        button.setClickable(true);
        button.setFocusable(true);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(60), dp(60));
        params.leftMargin = dp(6);
        params.rightMargin = dp(6);
        button.setLayoutParams(params);
        View circle = new View(this);
        circle.setBackground(Ui.circle(Ui.TEXT));
        button.addView(circle, new FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER));
        fullToggleIcon = new ImageView(this);
        fullToggleIcon.setImageResource(R.drawable.ic_play);
        fullToggleIcon.setColorFilter(Color.BLACK);
        button.addView(fullToggleIcon, new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER));
        button.setContentDescription("Play or pause");
        button.setOnClickListener(v -> sendLocalOrExternalCommand("toggle", 0));
        return button;
    }

    private void seekRelative(int seconds) {
        if (computerMode) {
            sendPcCommand(seconds < 0 ? "back" : "forward", Math.abs(seconds));
            return;
        }
        double target = Math.max(0, position + seconds);
        if (duration > 0) target = Math.min(duration - 0.5, target);
        position = target;
        sendLocalOrExternalCommand("seek", target);
        updateFullPlayer();
    }

    private int phoneVolumePercent() {
        android.media.AudioManager audio = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
        if (audio == null) return 0;
        int max = audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
        return max <= 0 ? 0 : Math.round(100f * audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) / max);
    }

    private void setPhoneVolume(int percent) {
        android.media.AudioManager audio = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
        if (audio == null) return;
        int max = audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
        audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, Math.round(max * percent / 100f), 0);
        updateFullPlayer();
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

    /** Back to the YouTube Music page (phone mode only; in Computer mode the player is the screen). */
    private void hideFullPlayer() {
        if (computerMode) return;
        fullPlayerOverlay.setVisibility(View.GONE);
    }

    private void updateFullPlayer() {
        if (fullTitleView == null) return;
        boolean hasSong = pageTitle != null && !pageTitle.isEmpty();
        fullTitleView.setText(hasSong ? pageTitle : "Nothing playing");
        fullArtistView.setText(pageArtist);
        fullAlbumView.setText(pageAlbum);
        fullAlbumView.setVisibility(pageAlbum.isEmpty() ? View.GONE : View.VISIBLE);
        if (artwork != null) {
            fullArtworkView.setImageBitmap(artwork);
            fullArtPlaceholder.setVisibility(View.GONE);
        } else fullArtPlaceholder.setVisibility(View.VISIBLE);
        String pcName = pcDevice.isEmpty() ? Prefs.lastDevice(this) : pcDevice;
        if (pcName == null || pcName.isEmpty()) pcName = "Computer";
        fullSourceView.setText(computerMode ? pcName.toUpperCase(java.util.Locale.ROOT) : "THIS PHONE");
        chipDot.setBackground(Ui.circle(computerMode && pcClient == null ? Ui.TEXT_FAINT : Ui.ACCENT));
        fullElapsedView.setText(Ui.formatTime(position));
        fullDurationView.setText(Ui.formatTime(duration));
        fullToggleIcon.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        if (!draggingFullSeek) fullSeekBar.setProgress(duration > 0
                ? (int) Math.round(Math.min(1, position / duration) * 1000) : 0);
        if (!draggingVolume) {
            int volume = computerMode ? pcVolume : phoneVolumePercent();
            volumeBar.setProgress(volume);
            volumeLabel.setText(volume + "%");
            muteButton.setImageResource(volume == 0 ? R.drawable.ic_volume_off : R.drawable.ic_volume_up);
        }
    }

    /** Applies the chosen source to the switch, connect card and buttons, without moving music. */
    private void applyModeUi() {
        boolean connected = pcClient != null;
        phoneModeButton.setBackground(computerMode ? null : Ui.solid(Ui.ACCENT, 18, this));
        computerModeButton.setBackground(computerMode ? Ui.solid(Ui.ACCENT, 18, this) : null);
        phoneModeButton.setTextColor(computerMode ? Ui.TEXT_DIM : Ui.TEXT);
        computerModeButton.setTextColor(computerMode ? Ui.TEXT : Ui.TEXT_DIM);
        tintDrawables(phoneModeButton, computerMode ? Ui.TEXT_DIM : Ui.TEXT);
        tintDrawables(computerModeButton, computerMode ? Ui.TEXT : Ui.TEXT_DIM);
        computerPanel.setVisibility(computerMode && !connected ? View.VISIBLE : View.GONE);
        pcPinInput.setVisibility(connected ? View.GONE : View.VISIBLE);
        showOnPcIcon.setVisibility(connected ? View.VISIBLE : View.GONE);
        sheetBack.setVisibility(computerMode ? View.INVISIBLE : View.VISIBLE);
        transferButton.setText(computerMode ? "Play on this phone" : "Play on computer");
        transferButton.setCompoundDrawablesWithIntrinsicBounds(
                computerMode ? R.drawable.ic_music_note : R.drawable.ic_monitor, 0, 0, 0);
        tintDrawables(transferButton, Ui.TEXT);
        webView.setVisibility(computerMode ? View.INVISIBLE : View.VISIBLE);
        if (computerMode) showFullPlayer();
        if (pcStatusView.getText().length() == 0) pcStatusView.setText(connected
                ? "Connected · " + pcClient.address() : "Music plays on this phone");
        updateFullPlayer();
    }

    private static void tintDrawables(TextView view, int color) {
        for (android.graphics.drawable.Drawable d : view.getCompoundDrawables()) {
            if (d != null) d.mutate().setTint(color);
        }
    }

    /**
     * Switch where music plays. The song that is playing moves with you: same track,
     * same position, and it only keeps playing if it was playing before.
     */
    private void selectMode(boolean useComputer) {
        if (!modeInitialized) {
            modeInitialized = true;
            computerMode = useComputer;
            applyModeUi();
            return;
        }
        if (computerMode == useComputer) { applyModeUi(); return; }
        if (useComputer) {
            // Snapshot the phone before PC polling starts overwriting the shared fields.
            phoneSnapshotId = currentVideoId;
            phoneSnapshotPosition = position;
            phoneSnapshotPlaying = playing;
            computerMode = true;
            if (pcClient == null) {
                pendingTransferToPc = true;
                String host = Prefs.lastHost(this);
                if (!host.isEmpty() && Prefs.token(this, host, Prefs.lastPort(this)) != null) {
                    pcAddressInput.setText(host + ":" + Prefs.lastPort(this));
                    connectPc();
                } else {
                    pcStatusView.setText("Connect to your PC to move the music there");
                    pcAddressInput.requestFocus();
                }
            } else transferToPc();
        } else {
            pendingTransferToPc = false;
            computerMode = false;
            transferToPhone();
        }
        applyModeUi();
    }

    private void transferToPc() {
        pendingTransferToPc = false;
        final RemoteClient client = pcClient;
        if (client == null) return;
        final String videoId = phoneSnapshotId;
        final double at = phoneSnapshotPosition;
        final boolean wasPlaying = phoneSnapshotPlaying;
        if (wasPlaying) {
            if (webHasSong || !PhoneMediaListenerService.dispatch("pause", 0)) runCommand("pause", 0);
        }
        pcStatusView.setText(videoId.isEmpty()
                ? "No song to move: play one here first. Controlling your PC."
                : "Moving the song to your PC…");
        network.execute(() -> {
            RemoteClient.Result result = videoId.isEmpty()
                    ? (wasPlaying ? client.command("play") : client.ping())
                    : client.playVideo(videoId, at, wasPlaying);
            handler.post(() -> {
                if (!result.ok()) pcStatusView.setText("Couldn't reach the PC; music stays paused on the phone");
                else pcStatusView.setText("Playing on " + client.address());
                pcPoll.run();
            });
        });
    }

    private void transferToPhone() {
        final RemoteClient client = pcClient;
        final String videoId = pcVideoId;
        final String title = pcTitle;
        final double at = pcPosition;
        final boolean wasPlaying = pcCurrentlyPlaying;
        if (client != null && wasPlaying) sendPcCommand("pause", 0);
        if (!videoId.isEmpty()) openOnPhone(videoId, title, at, wasPlaying);
        else if (wasPlaying) runCommand("play", 0);
        artwork = null;
        lastArtworkUrl = "";
        pageAlbum = "";
        pcStatusView.setText(client == null ? "Music plays on this phone"
                : "PC connected · " + client.address() + " · music moved to this phone");
        fullPlayerOverlay.setVisibility(View.GONE);
    }

    /**
     * Plays the song on the phone at {@code at} seconds: in the YouTube Music app when one is installed
     * and notification access is on, otherwise in this app's own YouTube Music page.
     */
    private void openOnPhone(String videoId, String title, double at, boolean play) {
        WebView current = sharedWebView;
        if (PhoneMediaListenerService.openInYouTubeMusic(this, videoId, title, at, play)) {
            // Only one player at a time.
            if (current != null && webHasSong) current.evaluateJavascript("document.querySelector('video')?.pause()", null);
            return;
        }
        if (current == null) return;
        String id = safeJsonString(videoId);
        String script = "(()=>{try{sessionStorage.setItem('pearLiteResume',JSON.stringify({id:'" + id
                + "',t:" + safeNumber(at) + ",play:" + play + "}))}catch(e){}"
                + "location.href='https://music.youtube.com/watch?v='+encodeURIComponent('" + id + "')})()";
        current.evaluateJavascript(script, null);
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
                if (bitmap != null) runOnUiThread(() -> {
                    if (!url.equals(lastArtworkUrl)) return;
                    artwork = bitmap;
                    artworkView.setImageBitmap(bitmap);
                    updateFullPlayer();
                });
            } catch (Exception ignored) { }
        }, "pear-lite-pc-art").start();
    }

    private LinearLayout.LayoutParams sized(int width, int height, int topDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(width, height);
        params.topMargin = dp(topDp);
        return params;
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
                        handler.post(() -> pcStatusView.setText("Pairing failed: open Phone remote… on the PC for a new PIN"));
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
            pcStatusView.setText("Connected · " + candidate.address());
            applyModeUi();
            if (pendingTransferToPc && computerMode) transferToPc();
            else pcPoll.run();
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
        // Another app (e.g. a stopped YouTube Music / ReVanced session) must not replace the song
        // playing in Pear Lite's own page, unless that app is actually playing and ours isn't.
        if (webHasSong && (!isPlaying || playing)) return;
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
        if (computerMode) return;
        if (videoId != null && !videoId.isEmpty() && title != null && !title.trim().isEmpty()) webHasSong = true;
        currentVideoId = videoId == null ? "" : videoId;
        pageAlbum = "";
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
