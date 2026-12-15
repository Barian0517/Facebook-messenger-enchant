package com.antigravity.messengerhook;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {
    public static final String TARGET_PACKAGE = "com.facebook.orca";
    public static final String TAG = "[MessengerHook] ";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PACKAGE.equals(lpparam.packageName)) {
            return;
        }
        XposedBridge.log(TAG + "Loaded in " + lpparam.packageName + " (process=" + lpparam.processName + ")");

        try {
            ReadReceiptHook.init(lpparam);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "ReadReceiptHook init error: " + t);
        }

        try {
            AntiRecallHook.init(lpparam);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "AntiRecallHook init error: " + t);
        }

        try {
            FloatingOverlayManager.init(lpparam);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "FloatingOverlayManager init error: " + t);
        }
    }
}
