package com.xp.nicoics;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.res.Resources;

import java.util.Locale;

/**
 * In-app language override. The device locale is used by default; the
 * user can pin the app UI to one language from the main screen, stored
 * as SharedPreferences("nico_legacy", "app_lang"): "" = follow device,
 * otherwise one of CODES. apply() must be called at the top of every
 * activity's onCreate, before setContentView, so all layouts and
 * getString() calls resolve against the chosen locale.
 */
public class Lang {

    public static final String PREFS = "nico_legacy";
    public static final String KEY = "app_lang";

    /** Parallel arrays: persisted code and its self-name for the picker. */
    public static final String[] CODES = {"", "ja", "en", "zh_TW", "zh_CN", "ko", "hi"};
    public static final String[] NAMES = {"", "日本語", "English", "繁體中文", "简体中文", "한국어", "हिन्दी"};

    public static String load(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String v = p.getString(KEY, "");
        return (v != null) ? v : "";
    }

    public static void save(Context ctx, String code) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        p.edit().putString(KEY, code).commit();
    }

    public static int indexOf(String code) {
        for (int i = 0; i < CODES.length; i++) {
            if (CODES[i].equals(code)) return i;
        }
        return 0;
    }

    /** Display name for a code ("" shows the localized "follow device" label). */
    public static String displayName(Context ctx, String code) {
        int i = indexOf(code);
        if (i <= 0) return ctx.getString(R.string.lang_system);
        return NAMES[i];
    }

    private static Locale localeFor(String code) {
        if ("ja".equals(code)) return new Locale("ja");
        if ("en".equals(code)) return new Locale("en");
        if ("zh_TW".equals(code)) return new Locale("zh", "TW");
        if ("zh_CN".equals(code)) return new Locale("zh", "CN");
        if ("ko".equals(code)) return new Locale("ko");
        if ("hi".equals(code)) return new Locale("hi");
        return null;
    }

    /**
     * Point this activity's resources at the saved locale. With no
     * override saved, the device (system) locale is (re)applied, which
     * also undoes an earlier in-process override when the user switches
     * back to "follow device".
     */
    public static void apply(Activity a) {
        Locale loc = localeFor(load(a));
        if (loc == null) {
            try {
                loc = Resources.getSystem().getConfiguration().locale;
            } catch (Exception ignored) {}
        }
        if (loc == null) return;
        Locale.setDefault(loc);
        Resources res = a.getResources();
        Configuration cfg = new Configuration(res.getConfiguration());
        cfg.locale = loc;
        res.updateConfiguration(cfg, res.getDisplayMetrics());
    }
}
