package local.voxx;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.HashMap;
import java.util.Map;

/**
 * Per-app volume compensation, persisted separately from the DSP parameters.
 *
 * Each package maps to a gain in dB added on top of the configured input gain. The default
 * applies to apps without an entry, and to the "nothing detected" case.
 */
final class AppProfiles {
    static final float MIN_GAIN = -12f;
    static final float MAX_GAIN = 12f;
    private static final String PREFS = "app_profiles";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_DEFAULT = "default_gain";
    private static final String KEY_GAIN = "gain:";

    boolean enabled = true;
    float defaultGain = 0f;
    private final Map<String, Float> gains = new HashMap<>();

    /** Compensation for an app; the default applies when nothing is detected. */
    float gainFor(String pkg) {
        if (pkg == null) return defaultGain;
        Float g = gains.get(pkg);
        return g != null ? g : defaultGain;
    }

    boolean hasCustomGain(String pkg) {
        return pkg != null && gains.containsKey(pkg);
    }

    /** Sets a gain for a package, or the default when pkg is null. Clamped to a safe range. */
    void setGain(String pkg, float db) {
        db = Math.max(MIN_GAIN, Math.min(MAX_GAIN, db));
        if (pkg == null) defaultGain = db;
        else gains.put(pkg, db);
    }

    void clearGain(String pkg) {
        if (pkg != null) gains.remove(pkg);
    }

    static AppProfiles load(Context c) {
        SharedPreferences sp = prefs(c);
        AppProfiles p = new AppProfiles();
        p.enabled = sp.getBoolean(KEY_ENABLED, true);
        p.defaultGain = sp.getFloat(KEY_DEFAULT, 0f);
        for (Map.Entry<String, ?> e : sp.getAll().entrySet()) {
            String k = e.getKey();
            if (k.startsWith(KEY_GAIN) && e.getValue() instanceof Float) {
                p.gains.put(k.substring(KEY_GAIN.length()), (Float) e.getValue());
            }
        }
        return p;
    }

    void save(Context c) {
        SharedPreferences.Editor ed = prefs(c).edit().clear()
                .putBoolean(KEY_ENABLED, enabled)
                .putFloat(KEY_DEFAULT, defaultGain);
        for (Map.Entry<String, Float> e : gains.entrySet()) {
            ed.putFloat(KEY_GAIN + e.getKey(), e.getValue());
        }
        ed.apply();
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
