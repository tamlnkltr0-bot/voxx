package local.voxx;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

/**
 * Turns a long BACK press into "open the live panel", without leaving the playing app.
 *
 * BACK is swallowed whole while the service is enabled: a short press is replayed as the
 * system back action, a long press opens the panel. That way holding BACK never leaks repeated
 * back presses into the media app.
 */
public class VoxxAccessibilityService extends AccessibilityService {
    private static final long HOLD_MS = 600;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean opened; // the hold fired; swallow the rest of this key press

    private final Runnable openOnHold = () -> {
        if (!Settings.canDrawOverlays(this)) return;
        opened = true;
        openPanel();
    };

    @Override
    protected void onServiceConnected() {
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
            setServiceInfo(info);
        }
    }

    @Override
    public boolean onKeyEvent(KeyEvent event) {
        if (event.getKeyCode() != KeyEvent.KEYCODE_BACK) return false;

        // Finish swallowing the press that opened the panel, so its release doesn't close it.
        if (opened) {
            if (event.getAction() == KeyEvent.ACTION_UP) opened = false;
            return true;
        }

        if (isPanelShowing()) return false; // the panel wants BACK itself

        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (event.getRepeatCount() == 0) {
                handler.removeCallbacks(openOnHold);
                handler.postDelayed(openOnHold, HOLD_MS);
            }
            return true; // never let a held BACK repeat into the app
        }
        if (event.getAction() == KeyEvent.ACTION_UP) {
            handler.removeCallbacks(openOnHold);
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
        } catch (Throwable ignored) {
            // Background start restriction; the service normally runs already.
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
    }
}
