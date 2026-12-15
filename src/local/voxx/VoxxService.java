package local.voxx;

import android.app.AppOpsManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.audiofx.AudioEffect;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Foreground service that keeps the global DynamicsProcessing effect alive.
 *
 * Remote tuning over adb, e.g.:
 *   adb shell am start-foreground-service -n local.voxx/.VoxxService \
 *       --ef comp_thr -34 --ef comp_makeup 13 --ei preset 3 --ez enabled true
 */
public class VoxxService extends Service {
    static final String EXTRA_RESTART = "restart";
    private static final String CHANNEL = "dsp";
    private static final long WATCHDOG_MS = 15_000;
    // Cap the watchdog backoff at 16x (4 min) so a device that never grants control isn't
    // hammered with a release/re-create every 15 s.
    private static final int MAX_WATCHDOG_SHIFT = 4;

    static volatile VoxxService instance;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final DspEngine engine = new DspEngine();
    private Params params;
    private AudioManager audio;
    private boolean devicesPrimed; // first callback just lists existing devices
    private int failStreak;        // consecutive failed re-attach attempts (drives backoff)
    private volatile String foregroundPackage; // last non-VOXX app brought to the foreground
    private volatile String playingPackage;    // app currently producing audio, if any
    private int announcedSession;              // audio session announced by a player (0 = none)
    private String announcedPackage;           // package that announced the session
    private AppProfiles profiles;
    private float appGain;    // per-app compensation currently applied to the DSP
    private float rampTarget; // where the ramp is heading
    private final Set<String> seenApps = new HashSet<>(); // apps that have produced audio
    private OverlayPanel livePanel; // floating tuning panel, if open

    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            boolean attached = engine.isAttached();
            boolean control = engine.hasControl();
            if (!attached || !control) {
                Log.w(DspEngine.TAG, "watchdog: re-attaching (attached=" + attached
                        + ", control=" + control + ", failStreak=" + failStreak + ")");
                engine.start(params, announcedSession);
                // A player's announced session dies when it recreates its audio sink; fall back
                // to the global mix rather than retrying a session that no longer exists.
                if (announcedSession != 0 && (!engine.isAttached() || !engine.hasControl())) {
                    Log.w(DspEngine.TAG, "announced session " + announcedSession
                            + " lost; falling back to global mix");
                    announcedSession = 0;
                    announcedPackage = null;
                    engine.start(params);
                }
                // If it still isn't healthy, back off instead of re-creating again in 15 s.
                failStreak = engine.isAttached() && engine.hasControl()
                        ? 0 : Math.min(failStreak + 1, MAX_WATCHDOG_SHIFT);
            } else {
                failStreak = 0;
            }
            handler.postDelayed(this, WATCHDOG_MS << failStreak);
        }
    };

    // App detection: polls recent usage events for the last foreground app. Only meaningful
    // once the user grants Usage Access (Settings > Apps > Special access > Usage access).
    private final Runnable appWatch = new Runnable() {
        @Override
        public void run() {
            if (hasUsageAccess(VoxxService.this)) {
                String fg = detectForeground();
                if (fg != null) foregroundPackage = fg;
            }
            detectAudioOwner();
            syncAppGain();
            noteAudioApp(playingPackage);
            noteAudioApp(announcedPackage);
            // An app can be the gain target from the foreground alone (no media session).
            // Only record it while audio is actually playing, so opening a utility with
            // nothing playing doesn't add it to the profile picker.
            if (audio.isMusicActive()) noteAudioApp(profilePackage());
            handler.postDelayed(this, 1000);
        }
    };

    // Players that support third-party effects announce their audio session; attaching to it
    // puts the effect on the same output thread as that app's audio (HDMI included).
    private final BroadcastReceiver effectReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            int session = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0);
            String pkg = intent.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME);
            boolean open = AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION.equals(
                    intent.getAction());
            Log.i(DspEngine.TAG, (open ? "open" : "close") + " session " + session
                    + " from " + pkg);
            if (open && session != 0) {
                announcedSession = session;
                announcedPackage = pkg;
                engine.start(params, session);
                syncAppGain();
            } else if (!open && session == announcedSession) {
                announcedSession = 0;
                announcedPackage = null;
                engine.start(params);
                syncAppGain();
            }
        }
    };

    // Output routing changes can drop global effects; re-attach shortly afterwards.
    private final AudioDeviceCallback deviceCallback = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
            if (!devicesPrimed) {
                devicesPrimed = true;
                return;
            }
            scheduleRestart();
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
            scheduleRestart();
        }
    };

    private final Runnable restart = () -> engine.start(params, announcedSession);

    static void send(Context c, Intent extras) {
        Intent i = new Intent(c, VoxxService.class);
        if (extras != null) i.putExtras(extras);
        c.startForegroundService(i);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        params = Params.load(this);
        profiles = AppProfiles.load(this);
        seenApps.addAll(getSharedPreferences("app_history", MODE_PRIVATE)
                .getStringSet("seen", Collections.emptySet()));
        audio = getSystemService(AudioManager.class);
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL, "VOXX", NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, CHANNEL)
                .setContentTitle("VOXX running")
                .setSmallIcon(R.drawable.icon)
                .setOngoing(true)
                .build();
        // The 3-arg startForeground() only exists on API 29+; minSdk is 28, so calling it
        // unconditionally throws NoSuchMethodError on Android 9. On 34+ the explicit type
        // must match the manifest's foregroundServiceType.
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(1, n);
        }

        engine.start(params);
        audio.registerAudioDeviceCallback(deviceCallback, handler);
        IntentFilter fx = new IntentFilter();
        fx.addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION);
        fx.addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(effectReceiver, fx, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(effectReceiver, fx);
        }
        handler.postDelayed(watchdog, WATCHDOG_MS);
        handler.postDelayed(appWatch, 1000);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getExtras() != null) {
            String compBefore = params.compressionKey();
            if (intent.hasExtra("preset")) params.applyPreset(intent.getIntExtra("preset", params.preset));
            if (intent.hasExtra("enabled")) params.enabled = intent.getBooleanExtra("enabled", true);
            for (String key : Params.FLOAT_KEYS) {
                if (intent.hasExtra(key)) params.set(key, intent.getFloatExtra(key, 0f));
            }
            params.save(this);
            // Some TV firmware ignores compressor updates on an effect that is already running,
            // so re-create it when the compressor settings changed. App gain alone stays live.
            boolean compChanged = !params.compressionKey().equals(compBefore);
            if (intent.getBooleanExtra(EXTRA_RESTART, false) || compChanged) {
                engine.start(params, announcedSession);
            } else {
                engine.apply(params);
            }
            if (intent.hasExtra("app_profiles")) {
                profiles = AppProfiles.load(this);
                syncAppGain();
            }
            // Experimental: attach to a specific audio session (0 = global mix).
            if (intent.hasExtra("session")) {
                engine.start(params, intent.getIntExtra("session", 0));
            }
            if (intent.getBooleanExtra("live_panel", false)) showLivePanel();
        }
        Log.i(DspEngine.TAG, "status: " + engine.status() + " | " + params);
        return START_STICKY;
    }

    private void scheduleRestart() {
        handler.removeCallbacks(restart);
        handler.postDelayed(restart, 1500);
    }

    Params params() {
        return params;
    }

    /** True when the user has granted Usage Access to VOXX. */
    static boolean hasUsageAccess(Context c) {
        AppOpsManager ops = c.getSystemService(AppOpsManager.class);
        return ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(), c.getPackageName()) == AppOpsManager.MODE_ALLOWED;
    }

    /** True when the user has granted VOXX notification access (needed to see media sessions). */
    static boolean hasNotificationAccess(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        return nm.isNotificationListenerAccessGranted(new ComponentName(c, MediaListener.class));
    }

    /** Most recent app other than VOXX that came to the foreground, or null. */
    private String detectForeground() {
        UsageStatsManager usm = getSystemService(UsageStatsManager.class);
        long now = System.currentTimeMillis();
        UsageEvents events = usm.queryEvents(now - 60_000, now);
        if (events == null) return null;
        UsageEvents.Event e = new UsageEvents.Event();
        String last = null;
        while (events.getNextEvent(e)) {
            // MOVE_TO_FOREGROUND (1) is ACTIVITY_RESUMED on API 29+.
            if (e.getEventType() == UsageEvents.Event.MOVE_TO_FOREGROUND
                    && !getPackageName().equals(e.getPackageName())) {
                last = e.getPackageName();
            }
        }
        return last;
    }

    /**
     * Tracks the app actually producing audio from its media session, since background playback
     * (e.g. a media app behind the launcher) never changes the foreground package. Needs
     * notification access, granted to MediaListener by the user.
     */
    private void detectAudioOwner() {
        MediaSessionManager msm = getSystemService(MediaSessionManager.class);
        List<MediaController> sessions;
        try {
            sessions = msm.getActiveSessions(new ComponentName(this, MediaListener.class));
        } catch (SecurityException e) {
            playingPackage = null; // notification access not granted
            return;
        }
        String found = null;
        String fgFound = null;
        for (MediaController c : sessions) {
            PlaybackState st = c.getPlaybackState();
            if (st == null) continue;
            int state = st.getState();
            if (state != PlaybackState.STATE_PLAYING && state != PlaybackState.STATE_BUFFERING) continue;
            String pkg = c.getPackageName();
            if (getPackageName().equals(pkg)) continue;
            if (pkg.equals(foregroundPackage)) fgFound = pkg; // prefer the app in front
            else if (found == null) found = pkg;
        }
        found = fgFound != null ? fgFound : found;
        if (found != null && !found.equals(playingPackage)) Log.i(DspEngine.TAG, "audio owner: " + found);
        playingPackage = found;
    }

    /** Package the gain profile should follow: the audio owner, else the foreground app. */
    String effectivePackage() {
        String fg = foregroundPackage;
        if (playingPackage == null) return fg;
        if (fg != null && fg.equals(playingPackage)) return fg;
        return playingPackage;
    }

    /** Package name shown as the current foreground app, or null until one is seen. */
    String foregroundPackage() {
        return foregroundPackage;
    }

    /** Package currently producing audio, or null. */
    String playingPackage() {
        return playingPackage;
    }

    /** Package that announced its audio session for effect processing, or null. */
    String announcedPackage() {
        return announcedPackage;
    }

    AppProfiles profiles() {
        return profiles;
    }

    /** Opens (or reopens) the floating live tuning panel. */
    void showLivePanel() {
        if (livePanel == null) livePanel = new OverlayPanel(this);
        livePanel.show();
    }

    /** True while the floating live panel is on screen. */
    boolean isLivePanelShowing() {
        return livePanel != null && livePanel.isShowing();
    }

    /** Re-applies the profile gain after the panel edits a profile. */
    void onProfilesChanged() {
        syncAppGain();
    }

    /** Applies an evening-strength preset from the panel without a service round-trip. */
    void applyPresetLive(int p) {
        params.switchPreset(p);
        params.save(this);
        // Re-create rather than reconfigure: some TV firmware ignores MBC updates on a live effect.
        engine.start(params, announcedSession);
    }

    /** Package whose profile is currently driving the gain: an announced player wins. */
    String profilePackage() {
        return announcedPackage != null ? announcedPackage : effectivePackage();
    }

    /** Remembers apps that produced audio, so the profile picker only offers real media apps. */
    private void noteAudioApp(String pkg) {
        if (pkg == null || !seenApps.add(pkg)) return;
        getSharedPreferences("app_history", MODE_PRIVATE).edit()
                .putStringSet("seen", new HashSet<>(seenApps)).apply();
    }

    /** Matches the live DSP gain to the foreground app's profile, ramping to avoid jumps. */
    private void syncAppGain() {
        float target = profiles != null && profiles.enabled
                ? profiles.gainFor(profilePackage()) : 0f;
        if (target == rampTarget) return;
        rampTarget = target;
        handler.removeCallbacks(rampStep);
        handler.post(rampStep);
    }

    // 0.5 dB every 40 ms (~12 dB/s): follows app switches quickly but without an audible jump.
    private final Runnable rampStep = new Runnable() {
        @Override
        public void run() {
            float diff = rampTarget - appGain;
            if (Math.abs(diff) <= 0.5f) {
                appGain = rampTarget;
                engine.setAppGain(appGain);
                Log.i(DspEngine.TAG, "app gain " + appGain + " dB for " + profilePackage());
            } else {
                appGain += Math.signum(diff) * 0.5f;
                engine.setAppGain(appGain);
                handler.postDelayed(this, 40);
            }
        }
    };

    String status() {
        String s = engine.status();
        if (engine.isAttached() && !engine.hasControl()) {
            s += " (no control - another effect may hold the output)";
        }
        return s;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (livePanel != null) livePanel.hide();
        audio.unregisterAudioDeviceCallback(deviceCallback);
        unregisterReceiver(effectReceiver);
        engine.release();
        instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
