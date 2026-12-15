package com.antigravity.messengerhook;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;

public final class ModuleConfig {
    private static final String LOCAL_PREFS = "ag_messenger_hook_local";
    private static final String KEY_FLOAT_X = "float_x";
    private static final String KEY_FLOAT_Y = "float_y";

    public static volatile boolean antiReadEnabled = true;
    public static volatile boolean antiRecallEnabled = true;
    public static volatile boolean saveEphemeralEnabled = true;
    public static volatile boolean unlockStickersEnabled = true;
    public static volatile boolean showFloatEnabled = true;

    public static void syncFromProvider(Context ctx) {
        if (ctx == null) return;
        try {
            Bundle res = ctx.getApplicationContext().getContentResolver()
                    .call(ConfigProvider.CONTENT_URI, ConfigProvider.METHOD_GET_CONFIG, null, null);
            if (res != null) {
                antiReadEnabled = res.getBoolean(ConfigProvider.KEY_ANTI_READ, true);
                antiRecallEnabled = res.getBoolean(ConfigProvider.KEY_ANTI_RECALL, true);
                saveEphemeralEnabled = res.getBoolean(ConfigProvider.KEY_SAVE_EPHEMERAL, true);
                unlockStickersEnabled = res.getBoolean(ConfigProvider.KEY_UNLOCK_STICKERS, true);
                showFloatEnabled = res.getBoolean(ConfigProvider.KEY_SHOW_FLOAT, true);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void setAntiRead(Context ctx, boolean enabled) {
        antiReadEnabled = enabled;
        pushToProvider(ctx, ConfigProvider.KEY_ANTI_READ, enabled);
    }

    public static void setAntiRecall(Context ctx, boolean enabled) {
        antiRecallEnabled = enabled;
        pushToProvider(ctx, ConfigProvider.KEY_ANTI_RECALL, enabled);
    }

    public static void setSaveEphemeral(Context ctx, boolean enabled) {
        saveEphemeralEnabled = enabled;
        pushToProvider(ctx, ConfigProvider.KEY_SAVE_EPHEMERAL, enabled);
    }

    public static void setUnlockStickers(Context ctx, boolean enabled) {
        unlockStickersEnabled = enabled;
        pushToProvider(ctx, ConfigProvider.KEY_UNLOCK_STICKERS, enabled);
    }

    public static void setShowFloat(Context ctx, boolean enabled) {
        showFloatEnabled = enabled;
        pushToProvider(ctx, ConfigProvider.KEY_SHOW_FLOAT, enabled);
    }

    private static void pushToProvider(Context ctx, String key, boolean val) {
        if (ctx == null) return;
        try {
            Bundle b = new Bundle();
            b.putBoolean(key, val);
            ctx.getApplicationContext().getContentResolver()
                    .call(ConfigProvider.CONTENT_URI, ConfigProvider.METHOD_SET_CONFIG, null, b);
        } catch (Throwable ignored) {
        }
    }

    public static void saveFloatPos(Context ctx, float x, float y) {
        if (ctx == null) return;
        try {
            ctx.getApplicationContext()
                    .getSharedPreferences(LOCAL_PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putFloat(KEY_FLOAT_X, x)
                    .putFloat(KEY_FLOAT_Y, y)
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    public static float getFloatX(Context ctx, float defVal) {
        if (ctx == null) return defVal;
        try {
            return ctx.getApplicationContext()
                    .getSharedPreferences(LOCAL_PREFS, Context.MODE_PRIVATE)
                    .getFloat(KEY_FLOAT_X, defVal);
        } catch (Throwable ignored) {
            return defVal;
        }
    }

    public static float getFloatY(Context ctx, float defVal) {
        if (ctx == null) return defVal;
        try {
            return ctx.getApplicationContext()
                    .getSharedPreferences(LOCAL_PREFS, Context.MODE_PRIVATE)
                    .getFloat(KEY_FLOAT_Y, defVal);
        } catch (Throwable ignored) {
            return defVal;
        }
    }
}
