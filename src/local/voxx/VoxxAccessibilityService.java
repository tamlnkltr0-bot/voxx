package local.voxx;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Turns a long BACK press into "open the live panel", without leaving the playing app.
 *
 * BACK is swallowed whole while the service is enabled: a short press is replayed as the
 * system back action, a long press opens the panel. That way holding BACK never leaks repeated
 * back presses into the media app.
 */
public class VoxxAccessibilityService extends AccessibilityService {
    private static final long HOLD_MS = 600;
    private static final String DEBUG_PREFS = "panel_debug";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean opened; // the hold fired; swallow the rest of this key press

    private final Runnable openOnHold = () -> {
        if (!Settings.canDrawOverlays(this)) {
            note("hold: overlay not allowed");
            return;
        }
        opened = true;
        note("hold: opening panel");
        openPanel();
    };

    @Override
    protected void onServiceConnected() {
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
            setServiceInfo(info);
        }
        note("shortcut enabled");
    }

    @Override
    public boolean onKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            note("seen " + KeyEvent.keyCodeToString(event.getKeyCode()));
        }
        if (event.getKeyCode() != KeyEvent.KEYCODE_BACK) return false;

        // Finish swallowing the press that opened the panel, so its release doesn't close it.
        if (opened) {
            if (event.getAction() == KeyEvent.ACTION_UP) {
                opened = false;
                note("hold released: panel open");
            }
            return true;
        }

        if (isPanelShowing()) return false; // the panel wants BACK itself

        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (event.getRepeatCount() == 0) {
                handler.removeCallbacks(openOnHold);
                handler.postDelayed(openOnHold, HOLD_MS);
                note("BACK down");
            }
            return true; // never let a held BACK repeat into the app
        }
        if (event.getAction() == KeyEvent.ACTION_UP) {
            handler.removeCallbacks(openOnHold);
            note("BACK up: replayed");
            performGlobalAction(GLOBAL_ACTION_BACK);
            return true;
        }
        return false;
    }

    private boolean isPanelShowing() {
        VoxxService s = VoxxService.instance;
        return s != null && s.isLivePanelShowing();
    }

    private void openPanel() {
        VoxxService s = VoxxService.instance;
        if (s != null) {
            s.showLivePanel();
            return;
        }
        try {
            Intent i = new Intent(this, VoxxService.class);
            i.putExtra("live_panel", true);
            startForegroundService(i);
        } catch (Throwable t) {
            note("start service failed: " + t);
        }
    }

    /** Records the last shortcut event so the settings screen can show it without adb. */
    private void note(String what) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        getSharedPreferences(DEBUG_PREFS, MODE_PRIVATE).edit()
                .putString("last", time + "  " + what)
                .apply();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
    }
}
