package local.voxx;

import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

/**
 * Floating "live" panel drawn over the playing app, so per-app gain can be tuned by ear while
 * the media keeps playing. It is hosted by {@link VoxxService}: an overlay is not an activity,
 * so showing it does not pause the app underneath.
 */
final class OverlayPanel {
    private static final int ID_GAIN = 0, ID_PRESET = 1, ID_PROFILES = 2;
    private static final float GAIN_STEP = 0.5f;

    // Palette, kept in step with MainActivity.
    private static final int PANEL = Color.rgb(23, 32, 51);
    private static final int BORDER = Color.rgb(41, 55, 83);
    private static final int ROW = Color.rgb(31, 42, 65);
    private static final int ROW_FOCUS = Color.rgb(44, 61, 97);
    private static final int ACCENT = Color.rgb(230, 190, 128);
    private static final int TEXT = Color.rgb(232, 238, 248);
    private static final int TEXT_DIM = Color.rgb(140, 157, 189);

    private final VoxxService service;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private WindowManager wm;
    private PanelRoot root;
    private View firstFocus;
    private TextView appVal, gainVal, presetVal, profilesVal;
    private String selectedPackage; // null = the default ("All other apps") profile

    OverlayPanel(VoxxService service) {
        this.service = service;
    }

    boolean isShowing() {
        return root != null;
    }

    void show() {
        if (root != null) return;
        wm = (WindowManager) service.getSystemService(Context.WINDOW_SERVICE);

        root = new PanelRoot(service);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(rounded(PANEL, 18, 1, BORDER));
        root.setPadding(dp(24), dp(18), dp(24), dp(16));

        TextView title = new TextView(service);
        title.setText("VOXX LIVE");
        title.setTextSize(13);
        title.setLetterSpacing(0.14f);
        title.setTextColor(ACCENT);
        root.addView(title);

        appVal = new TextView(service);
        appVal.setTextSize(23);
        appVal.setTextColor(TEXT);
        appVal.setPadding(0, dp(4), 0, dp(12));
        root.addView(appVal);

        gainVal = addSetting("App gain", ID_GAIN);
        presetVal = addSetting("Evening strength", ID_PRESET);
        profilesVal = addSetting("App volume profiles", ID_PROFILES);

        addAction("Close", this::hide);

        TextView hint = new TextView(service);
        hint.setText("\u25c0 \u25b6 adjusts  \u2022  BACK closes");
        hint.setTextSize(12);
        hint.setTextColor(TEXT_DIM);
        hint.setPadding(0, dp(10), 0, 0);
        root.addView(hint);

        // Focusable overlay: it takes remote input while open, and the media app keeps playing
        // because no activity is brought to the front.
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                panelWidth(), WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.BOTTOM | Gravity.END;
        lp.x = dp(40);
        lp.y = dp(40);

        try {
            wm.addView(root, lp);
        } catch (Throwable t) {
            // Overlay permission revoked while the panel was being opened.
            android.util.Log.e(DspEngine.TAG, "live panel could not be shown", t);
            root = null;
            wm = null;
            return;
        }
        if (firstFocus != null) firstFocus.requestFocus();
        refresh();
        handler.postDelayed(tick, 750);
    }

    void hide() {
        handler.removeCallbacksAndMessages(null);
        if (root != null && wm != null) {
            try {
                wm.removeView(root);
            } catch (Throwable ignored) {
                // The window may already be gone (e.g. the service is shutting down).
            }
        }
        root = null;
        wm = null;
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (root == null) return;
            refresh();
            handler.postDelayed(this, 750);
        }
    };

    // ---------------------------------------------------------------------------------------------
    // View building
    // ---------------------------------------------------------------------------------------------

    private TextView addSetting(String label, int id) {
        LinearLayout row = rowShell(label);

        TextView value = new TextView(service);
        value.setTextSize(19);
        value.setTextColor(rowTextColor(ACCENT));
        value.setDuplicateParentStateEnabled(true);
        value.setGravity(Gravity.END);
        row.addView(value);

        row.setOnClickListener(v -> step(id, 1));
        row.setOnKeyListener((v, code, ev) -> {
            if (ev.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                step(id, -1);
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                step(id, 1);
                return true;
            }
            return false;
        });
        root.addView(row, rowLp());
        if (firstFocus == null) firstFocus = row;
        return value;
    }

    private void addAction(String label, Runnable action) {
        LinearLayout row = rowShell(label);
        row.setOnClickListener(v -> action.run());
        root.addView(row, rowLp());
    }

    private LinearLayout rowShell(String label) {
        LinearLayout row = new LinearLayout(service);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(rowBackground());
        row.setFocusable(true);
        row.setClickable(true);
        row.setPadding(dp(18), dp(9), dp(18), dp(9));

        TextView name = new TextView(service);
        name.setText(label);
        name.setTextSize(19);
        name.setTextColor(rowTextColor(TEXT));
        name.setDuplicateParentStateEnabled(true);
        row.addView(name, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    private LinearLayout.LayoutParams rowLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(6);
        return lp;
    }

    private StateListDrawable rowBackground() {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, rounded(ROW_FOCUS, 14, 2, ACCENT));
        s.addState(new int[]{android.R.attr.state_pressed}, rounded(ROW_FOCUS, 14, 2, ACCENT));
        s.addState(new int[]{}, rounded(ROW, 14, 0, 0));
        return s;
    }

    private ColorStateList rowTextColor(int base) {
        return new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_focused}, new int[]{}},
                new int[]{Color.WHITE, base});
    }

    private GradientDrawable rounded(int color, float radiusDp, int strokeDp, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) d.setStroke(dp(strokeDp), strokeColor);
        return d;
    }

    private int panelWidth() {
        DisplayMetrics dm = service.getResources().getDisplayMetrics();
        return Math.min((int) (dm.widthPixels * 0.56f), dp(640));
    }

    private int dp(float v) {
        return Math.round(v * service.getResources().getDisplayMetrics().density);
    }

    // ---------------------------------------------------------------------------------------------
    // Behaviour
    // ---------------------------------------------------------------------------------------------

    private void step(int id, int dir) {
        VoxxService s = VoxxService.instance;
        if (s == null) return;
        AppProfiles profiles = s.profiles();
        if (id == ID_GAIN) {
            float v = profiles.gainFor(selectedPackage) + dir * GAIN_STEP;
            if (v < AppProfiles.MIN_GAIN || v > AppProfiles.MAX_GAIN) return;
            profiles.setGain(selectedPackage, v);
            profiles.save(service);
            s.onProfilesChanged();
        } else if (id == ID_PRESET) {
            int p = s.params().preset + dir;
            if (p < 0 || p >= Params.PRESET_NAMES.length) return;
            s.applyPresetLive(p);
        } else if (id == ID_PROFILES) {
            profiles.enabled = !profiles.enabled;
            profiles.save(service);
            s.onProfilesChanged();
        }
        refresh();
    }

    private void refresh() {
        VoxxService s = VoxxService.instance;
        if (s == null || root == null) return;
        selectedPackage = s.profilePackage();
        AppProfiles profiles = s.profiles();
        appVal.setText(selectedPackage == null ? "All other apps" : appLabel(selectedPackage));
        appVal.setTextColor(profiles.enabled ? TEXT : ACCENT);
        gainVal.setText(String.format(Locale.US, "\u25c0  %+.1f dB  \u25b6",
                profiles.gainFor(selectedPackage)));
        presetVal.setText("\u25c0  " + Params.PRESET_NAMES[s.params().preset] + "  \u25b6");
        profilesVal.setText(profiles.enabled ? "On" : "Off");
    }

    private String appLabel(String pkg) {
        PackageManager pm = service.getPackageManager();
        try {
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (PackageManager.NameNotFoundException e) {
            return pkg;
        }
    }

    /** Root view that closes the panel on BACK. */
    private final class PanelRoot extends LinearLayout {
        PanelRoot(Context c) {
            super(c);
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent e) {
            if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                if (e.getAction() == KeyEvent.ACTION_UP) hide();
                return true;
            }
            return super.dispatchKeyEvent(e);
        }
    }
}
