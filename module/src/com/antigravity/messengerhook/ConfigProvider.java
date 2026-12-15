package com.antigravity.messengerhook;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

/**
 * Exported ContentProvider in com.antigravity.messengerhook so both the module's
 * MainActivity and the hooked com.facebook.orca process read/write the exact same
 * live settings without needing world-readable files.
 */
public class ConfigProvider extends ContentProvider {

    public static final String AUTHORITY = "com.antigravity.messengerhook.config";
    public static final Uri CONTENT_URI = Uri.parse("content://" + AUTHORITY);

    public static final String METHOD_GET_CONFIG = "get_config";
    public static final String METHOD_SET_CONFIG = "set_config";

    public static final String KEY_ANTI_READ = "anti_read";
    public static final String KEY_ANTI_RECALL = "anti_recall";
    public static final String KEY_SAVE_EPHEMERAL = "save_ephemeral";
    public static final String KEY_UNLOCK_STICKERS = "unlock_stickers";
    public static final String KEY_SHOW_FLOAT = "show_float";

    private static final String PREFS_NAME = "ag_module_settings";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Context ctx = getContext();
        if (ctx == null) return null;
        SharedPreferences sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);

        if (METHOD_GET_CONFIG.equals(method)) {
            Bundle out = new Bundle();
            out.putBoolean(KEY_ANTI_READ, sp.getBoolean(KEY_ANTI_READ, true));
            out.putBoolean(KEY_ANTI_RECALL, sp.getBoolean(KEY_ANTI_RECALL, true));
            out.putBoolean(KEY_SAVE_EPHEMERAL, sp.getBoolean(KEY_SAVE_EPHEMERAL, true));
            out.putBoolean(KEY_UNLOCK_STICKERS, sp.getBoolean(KEY_UNLOCK_STICKERS, true));
            out.putBoolean(KEY_SHOW_FLOAT, sp.getBoolean(KEY_SHOW_FLOAT, true));
            return out;
        } else if (METHOD_SET_CONFIG.equals(method) && extras != null) {
            SharedPreferences.Editor ed = sp.edit();
            if (extras.containsKey(KEY_ANTI_READ)) {
                ed.putBoolean(KEY_ANTI_READ, extras.getBoolean(KEY_ANTI_READ, true));
            }
            if (extras.containsKey(KEY_ANTI_RECALL)) {
                ed.putBoolean(KEY_ANTI_RECALL, extras.getBoolean(KEY_ANTI_RECALL, true));
            }
            if (extras.containsKey(KEY_SAVE_EPHEMERAL)) {
                ed.putBoolean(KEY_SAVE_EPHEMERAL, extras.getBoolean(KEY_SAVE_EPHEMERAL, true));
            }
            if (extras.containsKey(KEY_UNLOCK_STICKERS)) {
                ed.putBoolean(KEY_UNLOCK_STICKERS, extras.getBoolean(KEY_UNLOCK_STICKERS, true));
            }
            if (extras.containsKey(KEY_SHOW_FLOAT)) {
                ed.putBoolean(KEY_SHOW_FLOAT, extras.getBoolean(KEY_SHOW_FLOAT, true));
            }
            ed.apply();
            Bundle out = new Bundle();
            out.putBoolean("ok", true);
            return out;
        }
        return null;
    }

    @Override public Cursor query(Uri uri, String[] p, String s, String[] sa, String so) { return null; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues v) { return null; }
    @Override public int delete(Uri uri, String s, String[] sa) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] sa) { return 0; }
}
