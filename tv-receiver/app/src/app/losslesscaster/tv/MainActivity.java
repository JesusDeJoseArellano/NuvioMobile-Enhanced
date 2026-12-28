package app.losslesscaster.tv;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.AudioManager;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;
import androidx.media3.exoplayer.DecoderReuseEvaluation;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.ui.CaptionStyleCompat;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.SubtitleView;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class MainActivity extends Activity implements LinkServer.Listener, Player.Listener,
        AnalyticsListener, PcPlayer.Remote, Library.Listener {
    private static final long GRACE_MS = 90_000; // how long to wait for the PC to come back

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable ticker = this::tick;
    private PlayerView playerView;
    private View waiting;
    private TextView address;
    private TextView note;
    private TextView banner;
    private TextView infoView;
    private TextView panel;
    private TextView hint;
    private Library library;
    private ExoPlayer player;
    private PcPlayer controls;
    private SubtitleClock subtitleClock;
    private SharedPreferences prefs;
    private LinkServer link;
    private WifiManager.MulticastLock multicast;
    private String id;
    private String code;
    private String name;

    // What is on screen now
    private String key = "";
    private String failure = "";
    private int wantAudio;
    private int wantText;
    private boolean sidecar;
    private boolean tracksChecked;
    private final ArrayDeque<Map<String, String>> queue = new ArrayDeque<>();
    private String finished = "";
    private final Skips skips = new Skips();
    private long skipTarget = -1;
    private volatile boolean live;
    private boolean online;      // streaming from the internet, so the paired device may leave
    private String partner = "pc";
    private Sources sources;
    private Announcer announcer;
    private String how = "";
    private boolean connected;
    private int loads;
    private final Runnable giveUp = this::giveUp;
    private final Runnable hideBanner = () -> banner.setVisibility(View.GONE);

    // Settings, changed from the options panel
    private int subSize;      // percent
    private int subHeight;    // percent of the screen
    private int subDelay;     // milliseconds, positive is later
    private int sentDelay;    // the same, as chosen on the phone for this video
    private boolean matchRate;
    private boolean showInfo;
    private int panelRow;

    // For the info screen
    private Format videoFormat;
    private Format audioFormat;
    private String videoDecoder = "";
    private String audioOut = "";
    private long bandwidth;
    private int dropped;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        keepCrashReports();
        prefs = getSharedPreferences("receiver", MODE_PRIVATE);
        subSize = prefs.getInt("subSize", 100);
        subHeight = prefs.getInt("subHeight", 8);
        matchRate = prefs.getBoolean("matchRate", true);
        id = prefs.getString("id", null);
        code = prefs.getString("code", null);
        if (id == null || code == null) {
            id = UUID.randomUUID().toString();
            code = String.format("%06d", new SecureRandom().nextInt(1_000_000));
            prefs.edit().putString("id", id).putString("code", code).apply();
        }
        name = Settings.Global.getString(getContentResolver(), "device_name");
        if (name == null || name.isEmpty()) name = Build.MODEL;

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        playerView = new PlayerView(this);
        playerView.setShowSubtitleButton(true);
        playerView.setShowNextButton(true);
        playerView.setShowPreviousButton(true);
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS);
        playerView.setControllerAutoShow(false);
        playerView.setVisibility(View.GONE);
        root.addView(playerView, new FrameLayout.LayoutParams(-1, -1));
        waiting = buildWaiting();
        root.addView(waiting, new FrameLayout.LayoutParams(-1, -1));
        infoView = overlay(14);
        root.addView(infoView, place(Gravity.TOP | Gravity.START));
        panel = overlay(18);
        root.addView(panel, place(Gravity.CENTER_VERTICAL | Gravity.END));
        banner = overlay(20);
        root.addView(banner, place(Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        styleSubtitles();
        setContentView(root);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        root.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    private TextView overlay(int sp) {
        TextView t = text("", sp, Color.WHITE, false, 0);
        t.setBackgroundColor(0xD0101318);
        t.setPadding(dp(20), dp(14), dp(20), dp(14));
        t.setLineSpacing(0, 1.25f);
        t.setVisibility(View.GONE);
        return t;
    }

    private FrameLayout.LayoutParams place(int gravity) {
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(-2, -2, gravity);
        p.setMargins(dp(40), dp(32), dp(40), dp(32));
        return p;
    }

    private void say(String s, long ms) {
        banner.setText(s);
        banner.setVisibility(View.VISIBLE);
        main.removeCallbacks(hideBanner);
        if (ms > 0) main.postDelayed(hideBanner, ms);
    }

    /** If the app ever crashes, the reason is kept and sent to the PC next time. */
    private void keepCrashReports() {
        File file = new File(getFilesDir(), "crash.txt");
        Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, e) -> {
            try (PrintStream out = new PrintStream(new FileOutputStream(file))) {
                e.printStackTrace(out);
            } catch (IOException ignored) {
                // nothing more can be done
            }
            if (before != null) before.uncaughtException(thread, e);
        });
    }

    private void sendCrashReport() {
        File file = new File(getFilesDir(), "crash.txt");
        if (!file.exists() || link == null) return;
        try {
            String text = new String(Files.readAllBytes(file.toPath()), "UTF-8");
            link.send(Wire.map("event", "log", "text", "The TV app crashed earlier:\n"
                    + text.substring(0, Math.min(text.length(), 6000))));
        } catch (IOException e) {
            // it was only for diagnosis
        }
        file.delete();
    }

    // ---- waiting screen
    private View buildWaiting() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(dp(56), dp(32), dp(24), dp(32));
        box.addView(text("Lossless Caster", 34, Color.WHITE, true, 0));
        box.addView(text("Choose this TV in Lossless Caster or Nuvio.", 16, 0xFFB8C0CC, false, 6));
        box.addView(text("TV", 14, 0xFF8A94A3, false, 28));
        box.addView(text(name, 22, Color.WHITE, false, 2));
        box.addView(text("IP address", 14, 0xFF8A94A3, false, 16));
        address = text("", 28, Color.WHITE, true, 2);
        box.addView(address);
        box.addView(text("Pairing code", 14, 0xFF8A94A3, false, 16));
        box.addView(text(code.substring(0, 3) + " " + code.substring(3), 40, 0xFFFFB454, true, 2));
        note = text("", 16, 0xFFB8C0CC, false, 20);
        box.addView(note);

        library = new Library(this, this);
        library.setVisibility(View.GONE);
        hint = text("", 16, 0xFF8A94A3, false, 0);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(dp(40), 0, dp(40), 0);
        FrameLayout side = new FrameLayout(this);
        side.setPadding(0, dp(32), dp(48), dp(32));
        side.addView(library, new FrameLayout.LayoutParams(-1, -1));
        side.addView(hint, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout both = new LinearLayout(this);
        both.setBackgroundColor(Color.rgb(14, 17, 22));
        both.setBaselineAligned(false);
        both.addView(box, new LinearLayout.LayoutParams(0, -1, 2));
        both.addView(side, new LinearLayout.LayoutParams(0, -1, 3));
        return both;
    }

    private TextView text(String s, int sp, int color, boolean bold, int top) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(top);
        t.setLayoutParams(p);
        return t;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static String localAddresses() {
        List<String> found = new ArrayList<>();
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback() || n.isPointToPoint()) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLinkLocalAddress()) {
                        found.add(a.getHostAddress());
                    }
                }
            }
        } catch (IOException | NullPointerException e) {
            // shown as not connected
        }
        return found.isEmpty() ? "Not connected to a network" : android.text.TextUtils.join("  or  ", found);
    }

    // ---- lifecycle
    @Override protected void onStart() {
        super.onStart();
        address.setText(localAddresses());
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifi != null) {
            multicast = wifi.createMulticastLock("lossless-caster");
            multicast.setReferenceCounted(false);
            multicast.acquire(); // lets the TV hear the PC looking for it
        }
        try {
            link = new LinkServer(id, name, code, this);
            if (announcer == null) announcer = new Announcer(this);
            announcer.start(name);
            note.setText("Waiting for your PC or phone");
        } catch (IOException e) {
            note.setText("Couldn't start: " + e.getMessage() + ". Close and reopen this app.");
        }
        sources = new Sources(link);
        subtitleClock = new SubtitleClock(this);
        subtitleClock.setEnableDecoderFallback(true);
        // Decodes DTS and TrueHD here when neither the device nor the sound system can.
        subtitleClock.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON);
        player = new ExoPlayer.Builder(this, subtitleClock)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(this)
                        .setDataSourceFactory(sources)
                        .setLoadErrorHandlingPolicy(new DefaultLoadErrorHandlingPolicy() {
                            // A plain file can be picked up again after a network drop. A stream
                            // being converted can't, so the PC restarts that one itself.
                            @Override public int getMinimumLoadableRetryCount(int type) {
                                return live ? 0 : 15;
                            }
                        }))
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
                .setHandleAudioBecomingNoisy(true)
                .setSeekBackIncrementMs(10_000)
                .setSeekForwardIncrementMs(10_000)
                .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
                .build();
        player.addListener(this);
        player.addAnalyticsListener(this);
        controls = new PcPlayer(player, this);
        playerView.setPlayer(controls);
        showLibrary();
        main.post(ticker);
    }

    @Override protected void onStop() {
        super.onStop();
        main.removeCallbacksAndMessages(null);
        if (announcer != null) announcer.stop();
        if (link != null) {
            link.close();
            link = null;
        }
        controls.cancel();
        playerView.setPlayer(null);
        player.release();
        player = null;
        key = "";
        failure = "";
        connected = false;
        resetRate();
        showPlayer(false);
        if (multicast != null && multicast.isHeld()) multicast.release();
    }

    private void showPlayer(boolean on) {
        playerView.setVisibility(on ? View.VISIBLE : View.GONE);
        waiting.setVisibility(on ? View.GONE : View.VISIBLE);
        if (on) {
            playerView.requestFocus();
        } else {
            panel.setVisibility(View.GONE);
            infoView.setVisibility(View.GONE);
            banner.setVisibility(View.GONE);
            if (library.getVisibility() == View.VISIBLE) library.requestFocus();
        }
    }

    private void showLibrary() {
        boolean any = connected && library.getCount() > 0;
        library.setVisibility(any ? View.VISIBLE : View.GONE);
        hint.setVisibility(any ? View.GONE : View.VISIBLE);
        hint.setText(connected
                ? "phone".equals(partner) ? "Choose something on your phone to play it here."
                : "To browse your videos from here, add a folder under \"Shared folders\" on the PC."
                : "Your videos will appear here when your PC is connected.");
    }

    // ---- asking the PC for things
    private void ask(String... kv) {
        if (link != null) link.send(Wire.map(kv));
    }

    @Override public void browse(String id) {
        ask("event", "browse", "id", id);
    }

    @Override public void open(String id) {
        note.setText("Opening...");
        ask("event", "open", "id", id);
    }

    @Override public void seek(long ms) {
        ask("event", "seek", "pos", Long.toString(ms));
    }

    @Override public void skip(boolean forward) {
        if (forward && advance()) return;
        ask("event", forward ? "next" : "previous");
    }

    // ---- messages from the PC (background threads)
    private void onMain(Runnable r) {
        main.post(() -> {
            if (player != null) r.run();
        });
    }

    @Override public void onConnected(String app) {
        onMain(() -> {
            connected = true;
            partner = app;
            main.removeCallbacks(giveUp);
            hideBanner.run();
            note.setText("phone".equals(partner) ? "Phone connected" : "PC connected");
            library.show("", "", "");
            ask("event", "caps", "pcm", Integer.toString(SoundCheck.pcmChannels(this)),
                    "formats", SoundCheck.formats(this));
            sendCrashReport();
            if (!"phone".equals(partner)) browse("");
            showLibrary();
            report();
            sendTracks();
        });
    }

    @Override public void onDisconnected() {
        onMain(() -> {
            connected = false;
            note.setText("Waiting for your PC or phone");
            showLibrary();
            if (!key.isEmpty() && !online) {
                say("Lost the PC. Reconnecting...", 0);
                main.removeCallbacks(giveUp);
                main.postDelayed(giveUp, GRACE_MS);
            }
        });
    }

    @Override public void onCommand(Map<String, String> m) {
        onMain(() -> {
            try {
                command(m);
            } catch (RuntimeException e) {
                failure = "The receiver hit a problem: " + e;
            }
            report();
        });
    }

    private void command(Map<String, String> m) {
        String cmd = m.get("cmd");
        if (cmd == null) return;
        switch (cmd) {
            case "load":
                queue.clear();
                finished = "";
                player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                        .setPreferredAudioLanguage(null).setPreferredTextLanguage(null).build());
                load(m, false);
                break;
            case "queue":
                if (key.isEmpty()) break; // the video it should follow is gone
                queue.add(m);
                controls.setNext(true);
                break;
            case "unqueue":
                queue.clear();
                controls.setNext(false);
                break;
            case "skips":
                if (key.equals(m.get("key"))) skips.update(m.get("skips"));
                break;
            case "subtiming":
                if (key.equals(m.get("key"))) timeSubtitles(m);
                break;
            case "next":
                if (key.equals(m.get("after"))) advance();
                break;
            case "play": player.play(); break;
            case "pause": player.pause(); break;
            case "seek": player.seekTo(Long.parseLong(m.get("pos"))); break;
            case "stop": halt(); break;
            case "volume": setVolume(Float.parseFloat(m.get("level"))); break;
            case "list":
                library.show(m.get("id"), m.get("parent"), m.get("items"));
                showLibrary();
                if (key.isEmpty()) library.requestFocus(); // so the remote works right away
                break;
            case "tracks":
                wantAudio = Integer.parseInt(m.get("audio"));
                wantText = Integer.parseInt(m.get("text"));
                sidecar = false;
                tracksChecked = false;
                player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                        .clearOverrides()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, wantText < 0).build());
                onTracksChanged(player.getCurrentTracks());
                break;
            case "speed":
                player.setPlaybackSpeed(Math.max(0.25f, Math.min(4f, Float.parseFloat(m.get("rate")))));
                break;
            case "say":
                if (key.isEmpty()) note.setText(m.get("text"));
                else say(m.get("text"), 4000);
                break;
            case "update": update(m.get("key"), m.get("sha256")); break;
            default: break;
        }
    }

    /** Goes on to the next video in the queue, with the same languages. False if there is none. */
    private boolean advance() {
        Map<String, String> next = queue.poll();
        if (next == null) return false;
        String audio = null;
        String text = null;
        boolean hasText = false;
        for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
            for (int i = 0; i < g.length; i++) {
                if (!g.isTrackSelected(i)) continue;
                String language = g.getTrackFormat(i).language;
                if (g.getType() == C.TRACK_TYPE_AUDIO) audio = language;
                if (g.getType() == C.TRACK_TYPE_TEXT) {
                    text = language;
                    hasText = true;
                }
            }
        }
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setPreferredAudioLanguage(audio)
                .setPreferredTextLanguage(hasText ? text : null).build());
        load(next, hasText);
        controls.setNext(!queue.isEmpty());
        return true;
    }

    /** How the phone wants the subtitles of this video moved. */
    private void timeSubtitles(Map<String, String> m) {
        subtitleClock.timing = Timing.parse(m.get("submap"));
        String delay = m.get("subdelay");
        sentDelay = delay == null || delay.isEmpty() ? 0 : Integer.parseInt(delay);
        subtitleClock.delayUs = (subDelay + sentDelay) * 1000L;
    }

    /** Passes over an intro and the like. Works without the phone. */
    private void skipParts() {
        if (key.isEmpty() || !player.isPlaying()) return;
        Skips.Part part = skips.at(player.getCurrentPosition());
        if (part == null) return;
        long end = player.getDuration();
        skipTarget = end > 0 ? Math.min(part.target, end) : part.target;
        player.seekTo(skipTarget);
        switch (part.kind) {
            case "intro": say("Intro skipped", 2500); break;
            case "recap": say("Recap skipped", 2500); break;
            default: say("Credits skipped", 2500); break;
        }
    }

    @Override public void onPositionDiscontinuity(Player.PositionInfo from, Player.PositionInfo to, int reason) {
        if (reason != Player.DISCONTINUITY_REASON_SEEK || player == null
                || player.getPlaybackState() == Player.STATE_IDLE) return;
        if (to.positionMs == skipTarget) skipTarget = -1;
        else skips.visited(to.positionMs);
    }

    private void load(Map<String, String> m, boolean keepText) {
        int turn = ++loads;
        main.removeCallbacks(giveUp);
        player.stop();
        live = "1".equals(m.get("live"));
        how = m.get("how");
        videoFormat = null;
        audioFormat = null;
        videoDecoder = "";
        audioOut = "";
        dropped = 0;
        controls.configure(live, Long.parseLong(m.get("offset")), Long.parseLong(m.get("duration")),
                "1".equals(m.get("previous")), "1".equals(m.get("next")));
        key = m.get("key");
        failure = "";
        skips.reset(m.get("skips"));
        skipTarget = -1;
        timeSubtitles(m);
        tracksChecked = false;
        wantAudio = Integer.parseInt(m.get("audio"));
        wantText = Integer.parseInt(m.get("text"));
        String address = m.get("url");
        online = address != null && !address.isEmpty();
        String sub = m.get("sub");
        String subAddress = m.get("suburl");
        boolean subOnline = subAddress != null && !subAddress.isEmpty();
        sidecar = subOnline || sub != null && !sub.isEmpty();
        Map<String, String> headers = new HashMap<>();
        try {
            if (m.get("headers") != null) headers = Wire.decode(m.get("headers"));
        } catch (IOException e) {
            // play without them
        }
        sources.use(headers, subOnline ? subAddress : "");
        player.setPlaybackSpeed(m.get("rate") == null ? 1f : Float.parseFloat(m.get("rate")));

        MediaItem.Builder item = new MediaItem.Builder()
                .setUri(online ? Uri.parse(address) : uri(key))
                .setMediaMetadata(new MediaMetadata.Builder().setTitle(m.get("title")).build());
        if (m.get("mime") != null && !m.get("mime").isEmpty()) item.setMimeType(m.get("mime"));
        if (sidecar) {
            item.setSubtitleConfigurations(Collections.singletonList(
                    new MediaItem.SubtitleConfiguration.Builder(subOnline
                            ? Uri.parse(subAddress) : uri(sub))
                            .setMimeType(m.get("submime") == null ? MimeTypes.TEXT_VTT : m.get("submime"))
                            .setLabel("Added subtitles")
                            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()));
        }
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .clearOverrides()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !sidecar && wantText < 0 && !keepText)
                .build());
        player.setMediaItem(item.build(), Long.parseLong(m.get("start")));
        player.setPlayWhenReady(!"1".equals(m.get("paused")));
        showPlayer(true);
        hideBanner.run();
        // Changing the refresh rate blanks the screen and HDMI sound for a moment.
        long wait = matchRate && setRate(Float.parseFloat(m.get("fps"))) ? 2500 : 0;
        main.postDelayed(() -> {
            if (player != null && turn == loads) player.prepare();
        }, wait);
    }

    // ---- frame rate
    private static float misfit(float refresh, float fps) {
        float n = refresh / fps;
        return n < 0.99f ? 9 : Math.abs(n - Math.round(n)) / Math.round(n);
    }

    /** Picks the refresh rate that shows every frame for equally long. True if it changes. */
    private boolean setRate(float fps) {
        if (fps < 10 || fps > 121) return false;
        Display display = getWindowManager().getDefaultDisplay();
        Display.Mode now = display.getMode();
        Display.Mode best = now;
        for (Display.Mode m : display.getSupportedModes()) {
            if (m.getPhysicalWidth() != now.getPhysicalWidth()
                    || m.getPhysicalHeight() != now.getPhysicalHeight()) continue;
            if (misfit(m.getRefreshRate(), fps) < misfit(best.getRefreshRate(), fps) - 0.0003f) best = m;
        }
        useMode(best.getModeId());
        return best.getModeId() != now.getModeId();
    }

    private void resetRate() {
        useMode(0);
    }

    private void useMode(int id) {
        WindowManager.LayoutParams p = getWindow().getAttributes();
        if (p.preferredDisplayModeId != id) {
            p.preferredDisplayModeId = id;
            getWindow().setAttributes(p);
        }
    }

    // ---- updating this app
    private void update(String apk, String sha256) {
        note.setText("Receiving the update...");
        LinkServer from = link;
        new Thread(() -> {
            try {
                Updater.install(this, from, apk, sha256);
            } catch (Exception e) {
                onMain(() -> {
                    note.setText("Update failed: " + e.getMessage());
                    ask("event", "log", "text", "TV app update failed: " + e);
                });
            }
        }, "caster-update").start();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (!Updater.ACTION.equals(intent.getAction())) return;
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) startActivity(confirm);
        } else if (status != PackageInstaller.STATUS_SUCCESS) {
            note.setText("Update not installed: "
                    + intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
        }
    }

    private static Uri uri(String key) {
        return Uri.parse(PipeDataSource.SCHEME + "://pc" + key);
    }

    private void halt() {
        loads++;
        queue.clear();
        main.removeCallbacks(giveUp);
        controls.configure(false, 0, 0, false, false);
        player.stop();
        player.clearMediaItems();
        key = "";
        failure = "";
        resetRate();
        showPlayer(false);
        if (connected && !"phone".equals(partner)) browse(library.folder()); // refreshes the "watched" details
    }

    /** Leaves the player when nobody told us what to do next. */
    private void giveUp() {
        if (player == null || key.isEmpty()) return;
        String why = failure;
        halt();
        note.setText(why.isEmpty() ? (connected ? "Connected" : "Waiting for your PC or phone") : why);
        report();
    }

    private void fail(String why) {
        failure = why;
        player.stop();
        report();
        if (connected || online) main.postDelayed(giveUp, 8000);
    }

    // ---- player events
    @Override public void onPlayerError(PlaybackException e) {
        Throwable cause = e.getCause();
        failure = e.getErrorCodeName() + (cause != null && cause.getMessage() != null
                ? ": " + cause.getMessage() : "");
        report();
        if (connected || online) main.postDelayed(giveUp, 8000);
    }

    /** A player quietly skips tracks it can't decode, so check and tell the PC instead. */
    @Override public void onTracksChanged(Tracks tracks) {
        sendTracks();
        if (key.isEmpty() || tracksChecked || tracks.isEmpty()) return;
        tracksChecked = true;
        List<Tracks.Group> audio = new ArrayList<>();
        List<Tracks.Group> text = new ArrayList<>();
        boolean hasVideo = false;
        boolean videoOk = false;
        for (Tracks.Group g : tracks.getGroups()) {
            switch (g.getType()) {
                case C.TRACK_TYPE_VIDEO:
                    hasVideo = true;
                    videoOk |= g.isSupported(true);
                    break;
                case C.TRACK_TYPE_AUDIO: audio.add(g); break;
                case C.TRACK_TYPE_TEXT: text.add(g); break;
                default: break;
            }
        }
        if (hasVideo && !videoOk) {
            fail("This TV has no decoder for the video format");
            return;
        }
        // An online stream can list its tracks differently here, so an unknown number means "any".
        if (online && wantAudio >= audio.size()) wantAudio = -1;
        if (wantAudio < 0 && !audio.isEmpty()) {
            boolean any = false;
            for (Tracks.Group g : audio) any |= g.isSupported(true);
            if (!any) {
                fail("This TV can't play the audio format");
                return;
            }
        }
        if (wantAudio >= 0 && (wantAudio >= audio.size() || !audio.get(wantAudio).isSupported(true))) {
            fail("This TV can't play the audio format");
            return;
        }
        TrackSelectionParameters.Builder p = player.getTrackSelectionParameters().buildUpon();
        if (wantAudio >= 0) {
            p.setOverrideForType(new TrackSelectionOverride(audio.get(wantAudio).getMediaTrackGroup(), 0));
        }
        int t = sidecar ? text.size() - 1 : wantText;
        if (t >= 0 && t < text.size()) {
            p.setOverrideForType(new TrackSelectionOverride(text.get(t).getMediaTrackGroup(), 0));
        }
        TrackSelectionParameters chosen = p.build();
        main.post(() -> {
            if (player != null) player.setTrackSelectionParameters(chosen);
        });
    }

    /** Tells the phone what there is to choose from, numbered the way the "tracks" command counts. */
    private void sendTracks() {
        if (!connected || !"phone".equals(partner) || key.isEmpty() || player == null) return;
        Tracks tracks = player.getCurrentTracks();
        if (tracks.isEmpty()) return;
        StringBuilder audio = new StringBuilder();
        StringBuilder text = new StringBuilder();
        for (Tracks.Group g : tracks.getGroups()) {
            boolean sound = g.getType() == C.TRACK_TYPE_AUDIO;
            if (!sound && g.getType() != C.TRACK_TYPE_TEXT) continue;
            Format f = g.getTrackFormat(0);
            StringBuilder out = sound ? audio : text;
            if (out.length() > 0) out.append('\n');
            out.append(g.isSelected() ? 1 : 0).append('\t')
                    .append(plain(f.language)).append('\t')
                    .append(plain(f.label)).append('\t')
                    .append((f.selectionFlags & C.SELECTION_FLAG_FORCED) != 0 ? 1 : 0).append('\t')
                    .append(plain(f.codecs != null && !sound ? f.codecs : f.sampleMimeType)).append('\t')
                    .append(Math.max(f.channelCount, 0));
        }
        link.send(Wire.map("event", "tracks", "key", key, "audio", audio.toString(), "text", text.toString()));
    }

    private static String plain(String s) {
        return s == null ? "" : s.replace('\t', ' ').replace('\n', ' ');
    }

    @Override public void onPlaybackStateChanged(int state) {
        if (state == Player.STATE_ENDED) {
            finished = key;
            Map<String, String> next = queue.peek();
            if (next == null) {
                main.postDelayed(giveUp, 5000);
            } else {
                int turn = loads;
                say("Up next: " + next.get("title"), 2500);
                main.postDelayed(() -> {
                    if (player != null && turn == loads) advance();
                }, 2500);
            }
        }
        report();
    }

    @Override public void onIsPlayingChanged(boolean playing) {
        report();
    }

    // ---- status to the PC
    private void tick() {
        skipParts();
        report();
        showInfo();
        if (key.isEmpty()) address.setText(localAddresses());
        main.postDelayed(ticker, key.isEmpty() ? 1500 : 500);
    }

    private void report() {
        if (link == null || player == null) return;
        String state;
        if (!failure.isEmpty()) state = "error";
        else if (key.isEmpty()) state = "stopped";
        else if (player.getPlaybackState() == Player.STATE_ENDED) state = "ended";
        else if (player.getPlaybackState() == Player.STATE_BUFFERING) state = "buffering";
        else if (player.getPlaybackState() == Player.STATE_IDLE) state = "buffering";
        else state = player.getPlayWhenReady() ? "playing" : "paused";
        link.send(Wire.map("key", key, "state", state, "error", failure, "finished", finished,
                "pos", Long.toString(Math.max(0, player.getCurrentPosition())),
                "dur", Long.toString(Math.max(0, player.getDuration())),
                "buffered", Long.toString(Math.max(0, player.getBufferedPosition())),
                "volume", Float.toString(getVolume())));
    }

    private AudioManager audio() {
        return (AudioManager) getSystemService(AUDIO_SERVICE);
    }

    private float getVolume() {
        AudioManager a = audio();
        if (a.isVolumeFixed()) return player.getVolume();
        return a.getStreamVolume(AudioManager.STREAM_MUSIC)
                / (float) Math.max(1, a.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
    }

    private void setVolume(float v) {
        v = Math.max(0, Math.min(1, v));
        AudioManager a = audio();
        if (a.isVolumeFixed()) {
            player.setVolume(v);
        } else {
            a.setStreamVolume(AudioManager.STREAM_MUSIC,
                    Math.round(v * a.getStreamMaxVolume(AudioManager.STREAM_MUSIC)), 0);
        }
    }

    // ---- info screen
    @Override public void onVideoInputFormatChanged(EventTime t, Format f, DecoderReuseEvaluation e) {
        videoFormat = f;
    }

    @Override public void onAudioInputFormatChanged(EventTime t, Format f, DecoderReuseEvaluation e) {
        audioFormat = f;
    }

    @Override public void onVideoDecoderInitialized(EventTime t, String name, long at, long took) {
        videoDecoder = name;
    }

    @Override public void onAudioTrackInitialized(EventTime t, AudioSink.AudioTrackConfig c) {
        int channels = Integer.bitCount(c.channelConfig);
        boolean pcm = c.encoding == C.ENCODING_PCM_16BIT || c.encoding == C.ENCODING_PCM_24BIT
                || c.encoding == C.ENCODING_PCM_32BIT || c.encoding == C.ENCODING_PCM_FLOAT;
        audioOut = (pcm ? "uncompressed, " + channels + " channels"
                : "original signal passed to your sound system") + ", " + c.sampleRate / 1000f + " kHz";
    }

    @Override public void onBandwidthEstimate(EventTime t, int ms, long bytes, long estimate) {
        bandwidth = estimate;
    }

    @Override public void onDroppedVideoFrames(EventTime t, int count, long ms) {
        dropped += count;
    }

    private static String kind(String mime) {
        return mime == null ? "?" : mime.substring(mime.indexOf('/') + 1).toUpperCase(java.util.Locale.ROOT);
    }

    private void showInfo() {
        if (!showInfo || key.isEmpty()) {
            infoView.setVisibility(View.GONE);
            return;
        }
        StringBuilder b = new StringBuilder("Sent as: ").append(how);
        if (videoFormat != null) {
            b.append("\nVideo: ").append(kind(videoFormat.sampleMimeType)).append(' ')
                    .append(videoFormat.width).append('x').append(videoFormat.height);
            if (videoFormat.colorInfo != null) {
                int c = videoFormat.colorInfo.colorTransfer;
                if (c == C.COLOR_TRANSFER_ST2084) b.append(" HDR10");
                else if (c == C.COLOR_TRANSFER_HLG) b.append(" HLG");
            }
            b.append("\nVideo decoder: ").append(videoDecoder);
        }
        if (audioFormat != null) {
            b.append("\nSound: ").append(kind(audioFormat.sampleMimeType)).append(", ")
                    .append(audioFormat.channelCount).append(" channels");
            b.append("\nSound output: ").append(audioOut);
        }
        b.append(String.format("\nScreen: %.2f Hz", getWindowManager().getDefaultDisplay()
                .getMode().getRefreshRate()));
        b.append("\nBuffered: ").append(player.getTotalBufferedDuration() / 1000).append(" s");
        if (bandwidth > 0) b.append("\nConnection: about ").append(bandwidth / 1_000_000).append(" Mbps");
        b.append("\nSkipped frames: ").append(dropped);
        infoView.setText(b);
        infoView.setVisibility(View.VISIBLE);
    }

    // ---- options panel, opened with Up on the remote
    private static final int ROWS = 7;

    private void styleSubtitles() {
        SubtitleView v = playerView.getSubtitleView();
        if (v == null) return;
        v.setApplyEmbeddedFontSizes(false);
        v.setStyle(new CaptionStyleCompat(Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null));
        v.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * subSize / 100f);
        v.setBottomPaddingFraction(subHeight / 100f);
    }

    private void drawPanel() {
        String[] rows = {
            "Subtitle size:  " + subSize + "%",
            "Subtitle height:  " + subHeight,
            "Subtitle timing:  " + (subDelay == 0 ? "normal" : String.format("%.2f s %s",
                    Math.abs(subDelay) / 1000f, subDelay > 0 ? "later" : "earlier")),
            "Match movie frame rate:  " + (matchRate ? "on" : "off"),
            "Playback info:  " + (showInfo ? "on" : "off"),
            "Start from the beginning",
            "Next video",
        };
        StringBuilder b = new StringBuilder("Options\n");
        for (int i = 0; i < rows.length; i++) {
            b.append(i == panelRow ? "\n\u25B6  " : "\n      ").append(rows[i]);
        }
        panel.setText(b.append("\n\nLeft and Right change, Back closes"));
        panel.setVisibility(View.VISIBLE);
    }

    private void panelKey(int code) {
        int step = 0;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP: panelRow = (panelRow + ROWS - 1) % ROWS; break;
            case KeyEvent.KEYCODE_DPAD_DOWN: panelRow = (panelRow + 1) % ROWS; break;
            case KeyEvent.KEYCODE_DPAD_LEFT: step = -1; break;
            default: step = 1; break;
        }
        if (step != 0) {
            boolean pressed = code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT;
            switch (panelRow) {
                case 0: subSize = Math.max(50, Math.min(250, subSize + 10 * step)); break;
                case 1: subHeight = Math.max(0, Math.min(60, subHeight + 2 * step)); break;
                case 2:
                    subDelay = pressed ? 0 : Math.max(-60_000, Math.min(60_000, subDelay + 250 * step));
                    subtitleClock.delayUs = (subDelay + sentDelay) * 1000L;
                    break;
                case 3: matchRate = !matchRate; break;
                case 4: showInfo = !showInfo; showInfo(); break;
                case 5: if (pressed) controls.seekTo(0); break;
                default: if (pressed) skip(true); break;
            }
            styleSubtitles();
            prefs.edit().putInt("subSize", subSize).putInt("subHeight", subHeight)
                    .putBoolean("matchRate", matchRate).apply();
            if (pressed && panelRow >= 5) {
                panel.setVisibility(View.GONE);
                return;
            }
        }
        drawPanel();
    }

    private static String clock(long ms) {
        long s = ms / 1000;
        return String.format("%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60);
    }

    // ---- TV remote
    private boolean playerKey(KeyEvent e) {
        int code = e.getKeyCode();
        boolean arrow = code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN
                || code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT
                || code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER;
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (panel.getVisibility() == View.VISIBLE) {
            if (arrow && down) panelKey(code);
            return arrow;
        }
        if (code == KeyEvent.KEYCODE_MEDIA_NEXT || code == KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
            if (down) {
                if (code == KeyEvent.KEYCODE_MEDIA_NEXT) controls.seekToNext();
                else controls.seekToPrevious();
            }
            return true;
        }
        boolean menu = code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_INFO;
        if (menu || (code == KeyEvent.KEYCODE_DPAD_UP && !playerView.isControllerFullyVisible())) {
            if (down) {
                playerView.hideController();
                panelRow = 0;
                drawPanel();
            }
            return true;
        }
        if ((code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT)
                && !playerView.isControllerFullyVisible()) {
            if (down) {
                long step = e.getRepeatCount() > 5 ? 30_000 : 10_000;
                controls.seekTo(controls.getCurrentPosition()
                        + (code == KeyEvent.KEYCODE_DPAD_LEFT ? -step : step));
                say(clock(controls.getCurrentPosition()), 1500);
            }
            return true;
        }
        return playerView.dispatchKeyEvent(e);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (!key.isEmpty() && e.getKeyCode() != KeyEvent.KEYCODE_BACK
                && playerKey(e)) {
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override public void onBackPressed() {
        if (key.isEmpty()) {
            if (library.getVisibility() == View.VISIBLE && library.parent() != null
                    && !library.folder().isEmpty()) {
                browse(library.parent());
            } else {
                super.onBackPressed();
            }
        } else if (panel.getVisibility() == View.VISIBLE) {
            panel.setVisibility(View.GONE);
        } else if (playerView.isControllerFullyVisible()) {
            playerView.hideController();
        } else {
            halt();
            report();
        }
    }
}
