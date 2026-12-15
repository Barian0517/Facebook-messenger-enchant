package com.antigravity.messengerhook;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Unlocks client-side "無法取得貼圖集" (Pack unavailable) restrictions in Messenger's Sticker Store
 * (e.g. Facebook-only / legacy packs like "Facebook Foxes" that still exist on CDN).
 *
 * Uses pure un-obfuscated class com.facebook.stickers.model.StickerCapabilities and hooks its
 * boolean capability checks (isCapableForInterface / isValid) so the Download button is enabled.
 */
public final class StickerUnlockHook {

    public static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        ClassLoader cl = lpparam.classLoader;
        try {
            Class<?> capCls = XposedHelpers.findClass(
                    "com.facebook.stickers.model.StickerCapabilities", cl);
            for (Method m : capCls.getDeclaredMethods()) {
                if (m.getReturnType() == boolean.class && !"equals".equals(m.getName())) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (ModuleConfig.unlockStickersEnabled && Boolean.FALSE.equals(param.getResult())) {
                                param.setResult(Boolean.TRUE);
                            }
                        }
                    });
                }
            }
            XposedBridge.log(MainHook.TAG + "Hooked StickerCapabilities boolean methods for sticker pack unlock");
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "Skip StickerUnlockHook: " + t);
        }
    }
}
