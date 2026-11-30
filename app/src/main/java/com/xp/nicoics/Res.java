package com.xp.nicoics;

import android.content.Context;
import android.content.res.Resources;

final class Res {

    private static final String FALLBACK_SEPARATOR = " ";

    private static Resources resources;

    private Res() {
    }

    static void init(Context context) {
        if (resources == null) resources = context.getResources();
    }

    static String get(int id) {
        Resources r = resources;
        if (r == null) return String.valueOf(id);
        try {
            return r.getString(id);
        } catch (Exception ignored) {
            return String.valueOf(id);
        }
    }

    static String get(int id, Object... args) {
        Resources r = resources;
        if (r == null) return join(args);
        try {
            return r.getString(id, args);
        } catch (Exception ignored) {
            return join(args);
        }
    }

    static String[] array(int id) {
        Resources r = resources;
        if (r == null) return new String[0];
        try {
            return r.getStringArray(id);
        } catch (Exception ignored) {
            return new String[0];
        }
    }

    private static String join(Object[] args) {
        if (args == null || args.length == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (Object arg : args) {
            if (arg == null) continue;
            if (sb.length() > 0) sb.append(FALLBACK_SEPARATOR);
            sb.append(arg);
        }
        return sb.toString();
    }
}
