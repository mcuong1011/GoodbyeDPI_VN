package vn.goodbyedpi;

import android.content.Context;
import android.content.SharedPreferences;

import vn.goodbyedpi.core.Splitter;

/** User choices, kept in private SharedPreferences. */
final class Settings {
    private static final String FILE = "settings";
    private static final String MODE = "split_mode";
    private static final String ALL_HOSTS = "all_hosts";

    private Settings() {}

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    static int mode(Context context) {
        int mode = prefs(context).getInt(MODE, Splitter.MODE_COMPATIBLE);
        return mode == Splitter.MODE_STRONG ? Splitter.MODE_STRONG : Splitter.MODE_COMPATIBLE;
    }

    static void setMode(Context context, int mode) {
        prefs(context).edit().putInt(MODE, mode).apply();
    }

    static boolean allHosts(Context context) {
        return prefs(context).getBoolean(ALL_HOSTS, false);
    }

    static void setAllHosts(Context context, boolean allHosts) {
        prefs(context).edit().putBoolean(ALL_HOSTS, allHosts).apply();
    }
}
