package app.losslesscaster.tv;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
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
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.exoplayer.DecoderReuseEvaluation;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.mkv.MatroskaExtractor;
import androidx.media3.ui.CaptionStyleCompat;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.SubtitleView;
import io.github.peerless2012.ass.media.AssHandler;
import io.github.peerless2012.ass.media.AssHandlerConfig;
import io.github.peerless2012.ass.media.extractor.AssMatroskaExtractor;
import io.github.peerless2012.ass.media.parser.AssSubtitleParserFactory;
import io.github.peerless2012.ass.media.type.AssRenderType;
import io.github.peerless2012.ass.media.widget.AssSubtitleView;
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
import java.util.HashSet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntConsumer;

public final class MainActivity extends Activity implements LinkServer.Listener, Player.Listener,
        AnalyticsListener, PcPlayer.Remote, Library.Listener, Controls.Host {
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
    private TextView offerView;
    private Controls bar;
    private Recents recents;
    private Journal journal;
    private AssHandler styled;
    private View styledView;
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
    private Map<String, String> video = Collections.emptyMap(); // the message that started it
    private Skips.Part offered;
    private long offeredAt;
    private long savedAt;
    private int chaptersFor;
    private long idleSince;
    private int retries;
    private long retriedAt;
    private boolean retrying;
    private final RateMeter meter = new RateMeter();
    private volatile boolean metering;
    private boolean settling;     // the screen is changing its refresh rate
    private boolean playAfter;
    private final Runnable settled = this::settled;
    private final ArrayDeque<String> notes = new ArrayDeque<>();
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
    private boolean styles;
    private List<String> choices;  // a list to pick from, in the panel
    private String choiceTitle = "";
    private IntConsumer choose;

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
        styles = prefs.getBoolean("styles", true);
        recents = new Recents(prefs);
        journal = new Journal(prefs);
        distrustStyles();
        id = prefs.getString("id", null);
        code = prefs.getString("code", null);
        if (id == null || code == null) {
            id = UUID.randomUUID().toString();
            code = String.format("%06d", new SecureRandom().nextInt(1_000_000));
            prefs.edit().putString("id", id).putString("code", code).apply();
        }
        name = deviceName(this);
        if (Build.VERSION.SDK_INT >= 27) { // so that casting can wake the TV
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        playerView = new PlayerView(this);
        playerView.setUseController(false);
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS);
        playerView.setVisibility(View.GONE);
        root.addView(playerView, new FrameLayout.LayoutParams(-1, -1));
        bar = new Controls(this, this);
        root.addView(bar, new FrameLayout.LayoutParams(-1, -1));
        offerView = text("", 18, 0xFF0E1116, true, 0);
        offerView.setBackgroundColor(Color.WHITE);
        offerView.setPadding(dp(20), dp(12), dp(20), dp(12));
        offerView.setVisibility(View.GONE);
        FrameLayout.LayoutParams corner = place(Gravity.BOTTOM | Gravity.END);
        corner.bottomMargin = dp(72);
        root.addView(offerView, corner);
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
        root.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    static String deviceName(Context c) {
        String name = Settings.Global.getString(c.getContentResolver(), "device_name");
        return name == null || name.isEmpty() ? Build.MODEL : name;
    }

    /** Styled subtitles run native code. If that ever took the app down, plain ones are used from then on. */
    private void distrustStyles() {
        if (!prefs.getBoolean("stylesBusy", false)) return;
        prefs.edit().putBoolean("stylesBusy", false).apply();
        if (Build.VERSION.SDK_INT < 30) return;
        List<ApplicationExitInfo> exits = getSystemService(ActivityManager.class)
                .getHistoricalProcessExitReasons(getPackageName(), 0, 1);
        if (!exits.isEmpty() && exits.get(0).getReason() == ApplicationExitInfo.REASON_CRASH_NATIVE) {
            styles = false;
            prefs.edit().putBoolean("styles", false).apply();
            note("Styled subtitles were turned off after a crash");
        }
    }

    /** Kept for a problem report. Never holds addresses, which can contain passwords. */
    private void note(String s) {
        notes.add(String.format("%tT ", System.currentTimeMillis()) + s);
        while (notes.size() > 150) notes.poll();
    }

    /** The TV may show its screensaver unless something plays or was only just paused. */
    private void stayAwake() {
        long now = System.currentTimeMillis();
        boolean busy = !key.isEmpty() && (player.isPlaying() || settling
                || player.getPlaybackState() == Player.STATE_BUFFERING);
        if (busy || idleSince == 0) idleSince = now;
        boolean on = busy || now - idleSince < 5 * 60_000;
        int flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
        if (on == ((getWindow().getAttributes().flags & flag) != 0)) return;
        if (on) getWindow().addFlags(flag);
        else getWindow().clearFlags(flag);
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
        Doorman.appOpen(this, true);
        idleSince = 0;
        try {
            link = new LinkServer(id, name, code, this);
            link.setJournal(() -> Journal.answer(prefs));
            if (announcer == null) announcer = new Announcer(this);
            announcer.start(name);
            note.setText("Waiting for your PC or phone");
        } catch (IOException e) {
            note.setText("Couldn't start: " + e.getMessage() + ". Close and reopen this app.");
        }
        sources = new Sources(link);
        styled = styles ? new AssHandler(AssRenderType.OVERLAY_CANVAS, new AssHandlerConfig(2000, 32, 1920 * 1080)) : null;
        subtitleClock = new SubtitleClock(this, styled);
        subtitleClock.setEnableDecoderFallback(true);
        // Decodes DTS and TrueHD here when neither the device nor the sound system can.
        subtitleClock.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON);
        player = new ExoPlayer.Builder(this, subtitleClock)
                .setMediaSourceFactory(mediaSources()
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
        if (styled != null) {
            SubtitleView view = playerView.getSubtitleView();
            if (view != null) {
                styledView = new AssSubtitleView(this, styled);
                view.addView(styledView, new ViewGroup.LayoutParams(-1, -1));
            }
            styled.init(player);
        }
        player.addListener(this);
        player.addAnalyticsListener(this);
        player.setVideoFrameMetadataListener((timeUs, releaseNs, format, mediaFormat) -> {
            if (!metering) return;
            float fps = meter.add(timeUs);
            if (fps <= 0) return;
            metering = false;
            onMain(() -> matchTo(fps));
        });
        controls = new PcPlayer(player, this);
        playerView.setPlayer(controls);
        showLibrary();
        main.post(ticker);
    }

    private DefaultMediaSourceFactory mediaSources() {
        if (styled == null) return new DefaultMediaSourceFactory(this);
        AssSubtitleParserFactory parsers = new AssSubtitleParserFactory(styled);
        ExtractorsFactory extractors = () -> {
            Extractor[] all = new DefaultExtractorsFactory().createExtractors();
            for (int i = 0; i < all.length; i++) {
                if (all[i] instanceof MatroskaExtractor) all[i] = new AssMatroskaExtractor(parsers, styled, 0);
            }
            return all;
        };
        return new DefaultMediaSourceFactory(this, extractors).setSubtitleParserFactory(parsers);
    }

    /** The video turned out to have this frame rate, which nobody had said before. */
    private void matchTo(float fps) {
        note("Frame rate " + fps);
        if (key.isEmpty() || !matchRate || !setRate(fps)) return;
        // The screen goes dark for a moment, so wait instead of missing a part.
        settling = true;
        playAfter = player.getPlayWhenReady();
        player.pause();
        main.removeCallbacks(settled);
        main.postDelayed(settled, 2500);
    }

    private void settled() {
        if (!settling) return;
        settling = false;
        if (player != null && playAfter) player.play();
    }

    private void unsettle() {
        settling = false;
        main.removeCallbacks(settled);
    }

    @Override protected void onStop() {
        super.onStop();
        remember();
        main.removeCallbacksAndMessages(null);
        if (announcer != null) announcer.stop();
        if (link != null) {
            link.close();
            link = null;
        }
        controls.cancel();
        unsettle();
        metering = false;
        playerView.setPlayer(null);
        player.release();
        player = null;
        if (styled != null) {
            if (styledView != null) ((ViewGroup) styledView.getParent()).removeView(styledView);
            styledView = null;
            styled.release();
            styled = null;
        }
        prefs.edit().putBoolean("stylesBusy", false).apply();
        key = "";
        failure = "";
        connected = false;
        resetRate();
        showPlayer(false);
        if (multicast != null && multicast.isHeld()) multicast.release();
        Doorman.appOpen(this, false);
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
            bar.hide();
            offerView.setVisibility(View.GONE);
            if (library.getVisibility() == View.VISIBLE) library.requestFocus();
        }
    }

    private boolean withPc() {
        return connected && !"phone".equals(partner);
    }

    private void showLibrary() {
        if (!withPc()) {
            String rows = recents.rows();
            if (!Doorman.allowed(this)) {
                rows += "f\tsetup\tOpen by itself when you cast\tOff. Press OK to set it up";
            }
            library.show("", "", rows);
        }
        boolean any = library.getCount() > 0;
        boolean had = library.getVisibility() == View.VISIBLE;
        library.setVisibility(any ? View.VISIBLE : View.GONE);
        if (any && !had && key.isEmpty()) library.requestFocus();
        hint.setVisibility(any ? View.GONE : View.VISIBLE);
        hint.setText(withPc() ? "To browse your videos from here, add a folder under \"Shared folders\" on the PC."
                : "Choose something on your phone to play it here.");
    }

    /** Asks for the permission to open over other apps, without which Android keeps the app closed. */
    private void setUpDoorman() {
        String where = "On this TV: Settings, Apps, Special app access, Display over other apps, Lossless Caster.";
        for (Intent i : new Intent[] {
                new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())),
                new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)}) {
            try {
                startActivity(i);
                note.setText("Allow Lossless Caster, then press Back.");
                return;
            } catch (RuntimeException e) {
                // not every TV has this screen
            }
        }
        note.setText(where);
    }

    // ---- asking the PC for things
    private void ask(String... kv) {
        if (link != null) link.send(Wire.map(kv));
    }

    @Override public void browse(String id) {
        ask("event", "browse", "id", id);
    }

    @Override public void open(String id) {
        if ("setup".equals(id)) {
            setUpDoorman();
            return;
        }
        if (id.startsWith(Recents.PREFIX)) {
            Map<String, String> m = recents.load(id);
            if (m == null) return;
            queue.clear();
            finished = "";
            controls.setNext(false);
            load(m, false);
            report();
            return;
        }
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
                remember();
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
                if (!key.equals(m.get("key"))) break;
                skips.update(m.get("skips"));
                boolean unread = !"1".equals(video.get("chapters")) && "1".equals(m.get("chapters"));
                for (String k : new String[] {"skips", "autoskip", "chapters", "track"}) {
                    if (m.get(k) != null) video.put(k, m.get(k));
                }
                if (unread && chaptersFor == loads) readChapters();
                break;
            case "subtiming":
                if (!key.equals(m.get("key"))) break;
                video.put("submap", m.get("submap"));
                video.put("subdelay", m.get("subdelay"));
                timeSubtitles(m);
                break;
            case "next":
                if (key.equals(m.get("after"))) advance();
                break;
            case "play": unsettle(); player.play(); break;
            case "pause": unsettle(); player.pause(); break;
            case "report":
                ask("event", "report", "text", problemReport());
                break;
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
        remember();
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
        if (!hasText) next.remove("suburl"); // subtitles were turned off in the meantime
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

    /** Passes over an intro and the like, or offers to. Works without the phone. */
    private void skipParts() {
        long position = key.isEmpty() ? 0 : player.getCurrentPosition();
        Skips.Part offer = key.isEmpty() || !player.isPlaying() ? null : skips.offer(position);
        if (offer != null) {
            Skips.Part part = skips.at(position);
            if (part != null) {
                pass(part);
                return;
            }
        }
        if (offer != offered) {
            offered = offer;
            offeredAt = System.currentTimeMillis();
        }
        boolean show = offer != null && System.currentTimeMillis() - offeredAt < 12_000
                && !bar.shown() && panel.getVisibility() != View.VISIBLE;
        if (show) offerView.setText(offer.label() + "   OK");
        offerView.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private void pass(Skips.Part part) {
        long end = player.getDuration();
        skipTarget = end > 0 ? Math.min(part.target, end) : part.target;
        skips.visited(part.start);
        note("Skip " + part.kind + " to " + skipTarget);
        player.seekTo(skipTarget);
        offered = null;
        offerView.setVisibility(View.GONE);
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

    /** Looks for an intro and credits among the chapters of the file itself. */
    private void readChapters() {
        if (!online || !"1".equals(video.get("chapters"))) return;
        Uri address = Uri.parse(video.get("url"));
        if (video.get("mime") != null && !video.get("mime").isEmpty()) return; // a playlist, not a file
        String kinds = video.get("autoskip");
        HashSet<String> auto = new HashSet<>(Arrays.asList((kinds == null ? "" : kinds).split("_")));
        long duration = player.getDuration();
        int turn = loads;
        DataSource.Factory from = sources;
        new Thread(() -> {
            try {
                List<Chapters.Chapter> found = Chapters.read((position, length) -> {
                    DataSource d = from.createDataSource();
                    try {
                        d.open(new DataSpec(address, position, length));
                        byte[] bytes = new byte[length];
                        int size = 0;
                        for (int n; size < length && (n = d.read(bytes, size, length - size)) >= 0; ) size += n;
                        return Arrays.copyOf(bytes, size);
                    } finally {
                        d.close();
                    }
                });
                List<Skips.Part> parts = Chapters.parts(found, duration, auto);
                onMain(() -> {
                    if (turn != loads) return;
                    note(found.size() + " chapters, " + parts.size() + " to skip");
                    skips.useChapters(parts);
                });
            } catch (IOException | RuntimeException e) {
                onMain(() -> note("Chapters not read: " + e.getClass().getSimpleName()));
            }
        }, "caster-chapters").start();
    }

    /** Keeps the place in a stream, for the list on the waiting screen. */
    private void remember() {
        if (key.isEmpty() || player == null || player.getDuration() < 60_000) return;
        savedAt = System.currentTimeMillis();
        journal.save(video.get("track"), player.getCurrentPosition(), player.getDuration(),
                player.getPlaybackState() == Player.STATE_ENDED);
        if (!online) return;
        recents.save(video, player.getCurrentPosition(), player.getDuration());
    }

    private String problemReport() {
        StringBuilder b = new StringBuilder("TV: ").append(name).append(", Android ").append(Build.VERSION.RELEASE)
                .append(", app ").append(LinkServer.VERSION).append(", opens by itself: ")
                .append(Doorman.allowed(this)).append(", styled subtitles: ").append(styles)
                .append("\nVideo: ").append(videoFormat).append("\nDecoder: ").append(videoDecoder)
                .append("\nSound: ").append(audioFormat).append("\nOutput: ").append(audioOut)
                .append("\nMissed frames: ").append(dropped).append('\n');
        for (String n : notes) b.append(n).append('\n');
        return b.toString();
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
        video = m;
        retries = 0;
        retrying = false;
        offered = null;
        unsettle();
        meter.reset();
        metering = !live && Float.parseFloat(m.get("fps")) <= 0;
        note("Load, start " + m.get("start"));
        bar.setTitle(m.get("title"));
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
                            .setLabel("Added subtitles").setId("added")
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
        remember();
        loads++;
        unsettle();
        metering = false;
        queue.clear();
        main.removeCallbacks(giveUp);
        controls.configure(false, 0, 0, false, false);
        player.stop();
        player.clearMediaItems();
        key = "";
        failure = "";
        resetRate();
        showPlayer(false);
        if (withPc()) browse(library.folder()); // refreshes the "watched" details
        else showLibrary();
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
        String why = e.getErrorCodeName() + (cause != null && cause.getMessage() != null
                ? ": " + cause.getMessage() : "");
        note("Error " + e.getErrorCodeName() + (cause == null ? "" : " " + cause.getClass().getSimpleName()));
        long now = System.currentTimeMillis();
        if (now - retriedAt > 60_000) retries = 0;
        boolean network = e.errorCode >= 2000 && e.errorCode < 3000;
        int most = network ? 6 : 1;
        if (!live && !key.isEmpty() && retries < most) {
            // Most breaks heal by themselves. The player keeps its place.
            retries++;
            retriedAt = now;
            retrying = true;
            int turn = loads;
            if (retries > 1) say("Connection trouble. Trying again...", 0);
            report();
            main.postDelayed(() -> {
                if (player == null || turn != loads) return;
                retrying = false;
                player.prepare();
            }, network ? Math.min(15_000, 1000L << retries - 1) : 500);
            return;
        }
        failure = why;
        report();
        if (connected || online) main.postDelayed(giveUp, 8000);
    }

    /** A player quietly skips tracks it can't decode, so check and tell the PC instead. */
    @Override public void onTracksChanged(Tracks tracks) {
        sendTracks();
        boolean fancy = false;
        for (Tracks.Group g : tracks.getGroups()) {
            Format f = g.getTrackFormat(0);
            fancy |= g.isSelected() && (MimeTypes.TEXT_SSA.equals(f.sampleMimeType) || MimeTypes.TEXT_SSA.equals(f.codecs));
        }
        if (styled != null && fancy != prefs.getBoolean("stylesBusy", false)) {
            prefs.edit().putBoolean("stylesBusy", fancy).commit(); // must be on disk before a crash
        }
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
        if (state == Player.STATE_READY) {
            if (retries > 0) hideBanner.run();
            if (chaptersFor != loads) {
                chaptersFor = loads;
                readChapters();
            }
        }
        if (state == Player.STATE_ENDED) {
            finished = key;
            remember();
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
        stayAwake();
        if (bar.shown()) bar.setButtons(buttons());
        if (!key.isEmpty() && player.isPlaying() && System.currentTimeMillis() - savedAt > 15_000) remember();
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
        else if (player.getPlaybackState() == Player.STATE_IDLE || settling) state = "buffering";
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
    private static final int ROWS = 8;

    private void styleSubtitles() {
        SubtitleView v = playerView.getSubtitleView();
        if (v == null) return;
        v.setApplyEmbeddedFontSizes(false);
        v.setStyle(new CaptionStyleCompat(Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null));
        v.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * subSize / 100f);
        v.setBottomPaddingFraction(subHeight / 100f);
    }

    /** Shows a list in the panel. picked is the row to start on. */
    private void ask(String title, List<String> rows, int picked, IntConsumer then) {
        bar.hide();
        choices = rows;
        choiceTitle = title;
        choose = then;
        panelRow = Math.max(0, picked);
        drawPanel();
    }

    private void closePanel() {
        choices = null;
        choose = null;
        panel.setVisibility(View.GONE);
    }

    private void openOptions() {
        bar.hide();
        choices = null;
        panelRow = 0;
        drawPanel();
    }

    private void drawPanel() {
        if (choices != null) {
            // Long lists move along with the row in focus.
            int from = Math.max(0, Math.min(panelRow - 5, choices.size() - 11));
            StringBuilder b = new StringBuilder(choiceTitle).append('\n');
            for (int i = from; i < Math.min(choices.size(), from + 11); i++) {
                b.append(i == panelRow ? "\n\u25B6  " : "\n      ").append(choices.get(i));
            }
            panel.setText(b.append("\n\nOK chooses, Back closes"));
            panel.setVisibility(View.VISIBLE);
            return;
        }
        String[] rows = {
            "Subtitle size:  " + subSize + "%",
            "Subtitle height:  " + subHeight,
            "Subtitle timing:  " + (subDelay == 0 ? "normal" : String.format("%.2f s %s",
                    Math.abs(subDelay) / 1000f, subDelay > 0 ? "later" : "earlier")),
            "Match movie frame rate:  " + (matchRate ? "on" : "off"),
            "Playback info:  " + (showInfo ? "on" : "off"),
            "Styled subtitles:  " + (styles ? "on" : "off"),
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
        if (choices != null) {
            if (code == KeyEvent.KEYCODE_DPAD_UP) panelRow = Math.max(0, panelRow - 1);
            else if (code == KeyEvent.KEYCODE_DPAD_DOWN) panelRow = Math.min(choices.size() - 1, panelRow + 1);
            else if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
                IntConsumer then = choose;
                int row = panelRow;
                closePanel();
                then.accept(row);
                return;
            }
            drawPanel();
            return;
        }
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
                case 5:
                    styles = !styles;
                    say("Styled subtitles change with the next start of this app", 4000);
                    break;
                case 6: if (pressed) controls.seekTo(0); break;
                default: if (pressed) skip(true); break;
            }
            styleSubtitles();
            prefs.edit().putInt("subSize", subSize).putInt("subHeight", subHeight)
                    .putBoolean("matchRate", matchRate).putBoolean("styles", styles).apply();
            if (pressed && panelRow >= 6) {
                closePanel();
                return;
            }
        }
        drawPanel();
    }

    private static String clock(long ms) {
        long s = ms / 1000;
        return String.format("%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60);
    }

    // ---- the bar over the video
    @Override public long position() {
        return controls.getCurrentPosition();
    }

    @Override public long duration() {
        return Math.max(0, controls.getDuration());
    }

    @Override public long buffered() {
        return controls.getBufferedPosition();
    }

    @Override public boolean playing() {
        return player.getPlayWhenReady();
    }

    @Override public void seekBy(long ms) {
        controls.seekTo(controls.getCurrentPosition() + ms);
    }

    @Override public void togglePlay() {
        unsettle();
        if (player.getPlayWhenReady()) player.pause();
        else player.play();
    }

    private List<Tracks.Group> groups(int type) {
        List<Tracks.Group> found = new ArrayList<>();
        for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
            if (g.getType() == type) found.add(g);
        }
        return found;
    }

    private List<String> buttons() {
        List<String> b = new ArrayList<>();
        b.add(playing() ? "Pause" : "Play");
        Skips.Part part = skips.offer(player.getCurrentPosition());
        if (part != null) b.add(part.label());
        if (!groups(C.TRACK_TYPE_TEXT).isEmpty()) b.add("Subtitles");
        if (groups(C.TRACK_TYPE_AUDIO).size() > 1) b.add("Audio");
        if (controls.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT)) b.add("Next");
        b.add("Options");
        return b;
    }

    @Override public void press(String button) {
        switch (button) {
            case "Pause": case "Play":
                togglePlay();
                bar.setButtons(buttons());
                break;
            case "Subtitles": pickTrack(C.TRACK_TYPE_TEXT); break;
            case "Audio": pickTrack(C.TRACK_TYPE_AUDIO); break;
            case "Next": bar.hide(); skip(true); break;
            case "Options": openOptions(); break;
            default:
                Skips.Part part = skips.offer(player.getCurrentPosition());
                bar.hide();
                if (part != null) pass(part);
                break;
        }
    }

    private static String describe(Format f, int number) {
        String language = f.language == null || "und".equals(f.language) ? ""
                : new java.util.Locale(f.language).getDisplayLanguage();
        StringBuilder b = new StringBuilder(language);
        if (f.label != null && !f.label.isEmpty() && !f.label.equalsIgnoreCase(language)) {
            b.append(b.length() > 0 ? " - " : "").append(f.label);
        }
        if (f.channelCount > 0) {
            b.append(b.length() > 0 ? ", " : "").append(kind(f.sampleMimeType)).append(' ')
                    .append(f.channelCount > 6 ? "7.1" : f.channelCount > 2 ? "5.1" : "2.0");
        }
        if ((f.selectionFlags & C.SELECTION_FLAG_FORCED) != 0) b.append(" (forced)");
        return b.length() == 0 ? "Track " + number : b.toString();
    }

    private void pickTrack(int type) {
        boolean text = type == C.TRACK_TYPE_TEXT;
        List<Tracks.Group> all = groups(type);
        List<String> rows = new ArrayList<>();
        if (text) rows.add("Off");
        int picked = 0;
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).isSelected()) picked = rows.size();
            rows.add(describe(all.get(i).getTrackFormat(0), i + 1));
        }
        ask(text ? "Subtitles" : "Audio", rows, picked, row -> {
            TrackSelectionParameters.Builder p = player.getTrackSelectionParameters().buildUpon();
            int i = text ? row - 1 : row;
            if (text) p.setTrackTypeDisabled(type, i < 0);
            p.clearOverridesOfType(type);
            if (i >= 0) {
                Tracks.Group g = all.get(i);
                p.setOverrideForType(new TrackSelectionOverride(g.getMediaTrackGroup(), 0));
                if (text) {
                    // The correction belongs to the added file; the video's own subtitles fit already.
                    boolean added = "Added subtitles".equals(g.getTrackFormat(0).label);
                    subtitleClock.timing = added ? Timing.parse(video.get("submap")) : null;
                }
            }
            player.setTrackSelectionParameters(p.build());
        });
    }

    // ---- TV remote
    private boolean playerKey(KeyEvent e) {
        int code = e.getKeyCode();
        boolean press = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER;
        boolean arrow = press || code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN
                || code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT;
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (panel.getVisibility() == View.VISIBLE) {
            if (arrow && down && !(press && e.getRepeatCount() > 0)) panelKey(code);
            return arrow;
        }
        switch (code) {
            case KeyEvent.KEYCODE_MEDIA_NEXT: if (down) controls.seekToNext(); return true;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS: if (down) controls.seekToPrevious(); return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY: if (down) { unsettle(); player.play(); } return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE: if (down) { unsettle(); player.pause(); } return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_SPACE:
                if (down && e.getRepeatCount() == 0) togglePlay();
                return true;
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD: if (down) seekBy(10_000); return true;
            case KeyEvent.KEYCODE_MEDIA_REWIND: if (down) seekBy(-10_000); return true;
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_INFO: if (down) openOptions(); return true;
            default: break;
        }
        if (!arrow) return false;
        if (!down) return true;
        if (!bar.shown()) {
            if (press) {
                if (e.getRepeatCount() > 0) return true;
                if (offerView.getVisibility() == View.VISIBLE && offered != null) {
                    pass(offered);
                    return true;
                }
                togglePlay();
            }
            bar.setButtons(buttons());
            boolean side = code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT;
            bar.show(!side && !press);
            if (side) bar.key(code, e.getRepeatCount());
            offerView.setVisibility(View.GONE);
            return true;
        }
        return bar.key(code, e.getRepeatCount());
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
            closePanel();
        } else if (bar.shown()) {
            bar.hide();
        } else {
            halt();
            report();
        }
    }
}
