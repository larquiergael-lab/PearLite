package com.pearlite.remote;

import android.content.Context;
import android.content.SharedPreferences;

/** Private on-phone storage: last PC + per-PC pairing tokens. Never leaves the app's sandbox. */
final class Prefs {
    private static final String FILE = "pearlite_remote";
    private static final String KEY_LAST_HOST = "last_host";
    private static final String KEY_LAST_PORT = "last_port";
    private static final String KEY_LAST_DEVICE = "last_device";
    private static final String KEY_PHONE_NAME = "phone_name";

    private Prefs() {
    }

    private static SharedPreferences get(Context context) {
        return context.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    static void saveLast(Context context, String host, int port, String device) {
        get(context).edit()
                .putString(KEY_LAST_HOST, host)
                .putInt(KEY_LAST_PORT, port)
                .putString(KEY_LAST_DEVICE, device == null ? "" : device)
                .apply();
    }

    static String lastHost(Context context) {
        String value = get(context).getString(KEY_LAST_HOST, "");
        return value == null ? "" : value;
    }

    static int lastPort(Context context) {
        return get(context).getInt(KEY_LAST_PORT, 8765);
    }

    static String lastDevice(Context context) {
        String value = get(context).getString(KEY_LAST_DEVICE, "");
        return value == null ? "" : value;
    }

    static String token(Context context, String host, int port) {
        String value = get(context).getString(tokenKey(host, port), "");
        if (value == null || value.isEmpty()) {
            return null;
        }
        return value;
    }

    static void saveToken(Context context, String host, int port, String token) {
        if (token == null || token.isEmpty()) {
            return;
        }
        get(context).edit().putString(tokenKey(host, port), token).apply();
    }

    static void clearToken(Context context, String host, int port) {
        get(context).edit().remove(tokenKey(host, port)).apply();
    }

    static void forget(Context context, String host, int port) {
        SharedPreferences preferences = get(context);
        SharedPreferences.Editor editor = preferences.edit().remove(tokenKey(host, port));
        String lastHost = preferences.getString(KEY_LAST_HOST, "");
        if (host.equals(lastHost) && port == preferences.getInt(KEY_LAST_PORT, 8765)) {
            editor.remove(KEY_LAST_HOST).remove(KEY_LAST_PORT).remove(KEY_LAST_DEVICE);
        }
        editor.apply();
    }

    /** Name sent with the pairing request so the PC can label the phone. */
    static String phoneName(Context context) {
        SharedPreferences preferences = get(context);
        String name = preferences.getString(KEY_PHONE_NAME, "");
        if (name == null || name.trim().isEmpty()) {
            name = android.os.Build.MODEL;
            if (name == null || name.trim().isEmpty()) {
                name = "Android phone";
            }
            name = name.trim();
            preferences.edit().putString(KEY_PHONE_NAME, name).apply();
        }
        return name;
    }

    private static String tokenKey(String host, int port) {
        return "token:" + host + ":" + port;
    }
}
