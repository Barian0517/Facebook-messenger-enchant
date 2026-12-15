package com.antigravity.messengerhook;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Intercepts Messenger 590.0.0.61.199 read-receipt calls:
 * - X.4Z2.A02(long threadId) -> MailboxSDK.markAsReadThread
 * - X.AJg.A00(Long, String, String, Function0, Function0) -> markAsReadThreadWithThreadIdentifier
 *
 * Captures the latest conversation target so the floating window can send a read receipt on demand.
 */
public final class ReadReceiptHook {

    private static final ThreadLocal<Boolean> SUPPRESS_SUBMIT = new ThreadLocal<>();
    private static volatile boolean manualReadInProgress = false;

    // Captured target 1: X.4Z2.A02(long threadId)
    private static volatile Object lastSdkFeature = null;
    private static volatile long lastThreadId = -1L;

    // Captured target 2: X.AJg.A00(...)
    private static volatile Object lastAjgInstance = null;
    private static volatile Object[] lastAjgArgs = null;
    private static volatile Method lastAjgMethod = null;

    private static volatile Runnable onPendingStateChanged = null;

    public static void setOnPendingStateChanged(Runnable listener) {
        onPendingStateChanged = listener;
    }

    public static boolean hasPendingThread() {
        return (lastSdkFeature != null && lastThreadId != -1L)
                || (lastAjgInstance != null && lastAjgArgs != null && lastAjgMethod != null);
    }

    public static String getCurrentTargetSummary() {
        if (lastSdkFeature != null && lastThreadId != -1L) {
            return "Thread ID: " + lastThreadId;
        }
        if (lastAjgArgs != null && lastAjgArgs.length > 1 && lastAjgArgs[1] != null) {
            return "Thread: " + lastAjgArgs[1];
        }
        return "尚未攔截到未讀對話";
    }

    public static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        ClassLoader cl = lpparam.classLoader;

        // 1. Hook MailboxSDK.markAsReadThread(long) (auto-resolved by DexResolver)
        try {
            XposedHelpers.findAndHookMethod(
                    DexResolver.markReadClass, cl, DexResolver.markReadMethod, long.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!ModuleConfig.antiReadEnabled || manualReadInProgress) {
                        return;
                    }
                    long threadId = (Long) param.args[0];
                    lastSdkFeature = param.thisObject;
                    lastThreadId = threadId;
                    SUPPRESS_SUBMIT.set(Boolean.TRUE);
                    XposedBridge.log(MainHook.TAG + "Blocked auto markAsReadThread: " + threadId);
                    notifyStateChanged();
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    SUPPRESS_SUBMIT.remove();
                }
            });
            XposedBridge.log(MainHook.TAG + "Hooked " + DexResolver.markReadClass + "." + DexResolver.markReadMethod + "(long)");
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "Failed to hook markRead: " + t);
        }

        // 2. Hook MailboxCallback submit helper (auto-resolved by DexResolver)
        try {
            Class<?> clsSubmit = XposedHelpers.findClass(DexResolver.submitCbClass, cl);
            Class<?> clsCb = XposedHelpers.findClass("com.facebook.msys.mca.MailboxCallback", cl);
            XposedBridge.hookAllMethods(clsSubmit, DexResolver.submitCbMethod, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (Boolean.TRUE.equals(SUPPRESS_SUBMIT.get())
                            && param.args != null && param.args.length == 3
                            && clsCb.isInstance(param.args[2])) {
                        param.setResult(Boolean.TRUE);
                    }
                }
            });
            XposedBridge.log(MainHook.TAG + "Hooked " + DexResolver.submitCbClass + "." + DexResolver.submitCbMethod);
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "Failed to hook submitCb: " + t);
        }

        // 3. Hook markAsReadThreadWithThreadIdentifier (auto-resolved by DexResolver)
        try {
            Class<?> clsAjg = XposedHelpers.findClass(DexResolver.markReadIdClass, cl);
            XposedBridge.hookAllMethods(clsAjg, DexResolver.markReadIdMethod, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!ModuleConfig.antiReadEnabled || manualReadInProgress) {
                        return;
                    }
                    if (param.args != null && param.args.length == 5) {
                        lastAjgInstance = param.thisObject;
                        lastAjgArgs = param.args.clone();
                        if (param.method instanceof Method) {
                            lastAjgMethod = (Method) param.method;
                        }
                        XposedBridge.log(MainHook.TAG + "Blocked auto markAsReadThreadWithThreadIdentifier: " + param.args[1]);
                        param.setResult(null);
                        notifyStateChanged();
                    }
                }
            });
            XposedBridge.log(MainHook.TAG + "Hooked " + DexResolver.markReadIdClass + "." + DexResolver.markReadIdMethod);
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "Failed to hook markReadWithId: " + t);
        }
    }

    public static void sendReadReceiptForCurrentThread(Context ctx) {
        if (!hasPendingThread()) {
            showToast(ctx, "目前沒有待發送已讀的對話");
            return;
        }

        manualReadInProgress = true;
        boolean sent = false;
        try {
            if (lastSdkFeature != null && lastThreadId != -1L) {
                long tid = lastThreadId;
                XposedHelpers.callMethod(lastSdkFeature, DexResolver.markReadMethod, tid);
                XposedBridge.log(MainHook.TAG + "Manual markAsReadThread sent: " + tid);
                lastThreadId = -1L;
                sent = true;
            }
            if (lastAjgInstance != null && lastAjgArgs != null && lastAjgMethod != null) {
                lastAjgMethod.setAccessible(true);
                lastAjgMethod.invoke(lastAjgInstance, lastAjgArgs);
                XposedBridge.log(MainHook.TAG + "Manual markAsReadThreadWithThreadIdentifier sent");
                lastAjgArgs = null;
                sent = true;
            }
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "Manual send read receipt failed: " + t);
            showToast(ctx, "發送已讀失敗：" + t.getMessage());
        } finally {
            manualReadInProgress = false;
            notifyStateChanged();
        }

        if (sent) {
            showToast(ctx, "已對當前對話發送已讀 ✓");
        }
    }

    private static void notifyStateChanged() {
        Runnable r = onPendingStateChanged;
        if (r != null) {
            new Handler(Looper.getMainLooper()).post(r);
        }
    }

    private static void showToast(Context ctx, String msg) {
        if (ctx == null) return;
        new Handler(Looper.getMainLooper()).post(() ->
                Toast.makeText(ctx.getApplicationContext(), msg, Toast.LENGTH_SHORT).show());
    }
}
