package com.antigravity.messengerhook;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * In-app draggable floating button attached to Messenger's Activity DecorView.
 * Syncs settings from ConfigProvider on every Activity resume.
 */
public final class FloatingOverlayManager {

    private static final String FLOAT_TAG = "AG_MESSENGER_FLOAT_BTN";
    private static WeakReference<TextView> currentButtonRef = new WeakReference<>(null);

    public static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        ReadReceiptHook.setOnPendingStateChanged(FloatingOverlayManager::refreshButtonBadge);
        ChatExporter.setOnProgressCallback(FloatingOverlayManager::refreshButtonBadge);

        XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Activity act = (Activity) param.thisObject;
                if (act == null || act.isFinishing()) return;
                AntiRecallHook.setAppContext(act);
                ModuleConfig.syncFromProvider(act);
                updateFloatingButton(act);
            }
        });
    }

    private static void updateFloatingButton(Activity activity) {
        try {
            View decor = activity.getWindow().getDecorView();
            if (!(decor instanceof FrameLayout)) return;
            FrameLayout root = (FrameLayout) decor;

            View existing = root.findViewWithTag(FLOAT_TAG);
            if (!ModuleConfig.showFloatEnabled) {
                if (existing != null) existing.setVisibility(View.GONE);
                return;
            }

            if (existing instanceof TextView) {
                existing.setVisibility(View.VISIBLE);
                currentButtonRef = new WeakReference<>((TextView) existing);
                refreshButtonBadge();
                return;
            }

            float density = activity.getResources().getDisplayMetrics().density;
            int padH = (int) (14 * density);
            int padV = (int) (10 * density);

            TextView btn = new TextView(activity);
            btn.setTag(FLOAT_TAG);
            btn.setTextColor(Color.WHITE);
            btn.setTextSize(13f);
            btn.setGravity(Gravity.CENTER);
            btn.setPadding(padH, padV, padH, padV);
            btn.setElevation(12 * density);

            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            lp.gravity = Gravity.TOP | Gravity.START;
            btn.setLayoutParams(lp);

            float defaultX = activity.getResources().getDisplayMetrics().widthPixels - (110 * density);
            float defaultY = activity.getResources().getDisplayMetrics().heightPixels * 0.45f;
            btn.setX(ModuleConfig.getFloatX(activity, defaultX));
            btn.setY(ModuleConfig.getFloatY(activity, defaultY));

            setupTouchAndClick(activity, btn);

            root.addView(btn);
            currentButtonRef = new WeakReference<>(btn);
            refreshButtonBadge();
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "updateFloatingButton error: " + t);
        }
    }

    private static void refreshButtonBadge() {
        TextView btn = currentButtonRef.get();
        if (btn == null) return;
        boolean hasPending = ReadReceiptHook.hasPendingThread();

        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(999f);
        if (ChatExporter.isAutoLoading()) {
            bg.setColor(Color.parseColor("#E6FF6D00"));
            bg.setStroke(3, Color.parseColor("#FFD180"));
            if (ChatExporter.isTurboSkipping()) {
                btn.setText("⚡ 快進中");
            } else {
                btn.setText("⏳ " + ChatExporter.getLiveSavedCount() + "則");
            }
        } else if (hasPending) {
            bg.setColor(Color.parseColor("#E60084FF"));
            bg.setStroke(3, Color.parseColor("#00E676"));
            btn.setText("● 已讀");
        } else {
            bg.setColor(Color.parseColor("#CC2C2C2E"));
            bg.setStroke(2, Color.parseColor("#66FFFFFF"));
            btn.setText("已讀");
        }
        btn.setBackground(bg);
    }

    private static void setupTouchAndClick(Activity activity, TextView btn) {
        final float[] dX = {0f};
        final float[] dY = {0f};
        final float[] downRawX = {0f};
        final float[] downRawY = {0f};
        final long[] downTime = {0L};
        final boolean[] moved = {false};
        final boolean[] longPressFired = {false};

        final Runnable longPressRunnable = () -> {
            if (!moved[0]) {
                longPressFired[0] = true;
                showControlDialog(activity);
            }
        };

        btn.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    dX[0] = v.getX() - event.getRawX();
                    dY[0] = v.getY() - event.getRawY();
                    downRawX[0] = event.getRawX();
                    downRawY[0] = event.getRawY();
                    downTime[0] = System.currentTimeMillis();
                    moved[0] = false;
                    longPressFired[0] = false;
                    v.postDelayed(longPressRunnable, 550);
                    return true;

                case MotionEvent.ACTION_MOVE:
                    float dx = Math.abs(event.getRawX() - downRawX[0]);
                    float dy = Math.abs(event.getRawY() - downRawY[0]);
                    if (dx > 12 || dy > 12) {
                        moved[0] = true;
                        v.removeCallbacks(longPressRunnable);
                    }
                    if (moved[0]) {
                        v.setX(event.getRawX() + dX[0]);
                        v.setY(event.getRawY() + dY[0]);
                    }
                    return true;

                case MotionEvent.ACTION_UP:
                    v.removeCallbacks(longPressRunnable);
                    if (moved[0]) {
                        ModuleConfig.saveFloatPos(activity, v.getX(), v.getY());
                    } else if (!longPressFired[0] && (System.currentTimeMillis() - downTime[0] < 550)) {
                        if (ChatExporter.isAutoLoading()) {
                            ChatExporter.stopAutoLoadAndExport(activity, "已停止滑動，正在自動匯出 HTML…");
                        } else {
                            ReadReceiptHook.sendReadReceiptForCurrentThread(activity);
                        }
                    }
                    return true;

                case MotionEvent.ACTION_CANCEL:
                    v.removeCallbacks(longPressRunnable);
                    return true;
            }
            return false;
        });
    }

    private static void showControlDialog(Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        try {
            ModuleConfig.syncFromProvider(activity);

            LinearLayout panel = new LinearLayout(activity);
            panel.setOrientation(LinearLayout.VERTICAL);
            panel.setPadding(48, 32, 48, 16);

            Switch swAntiRead = new Switch(activity);
            swAntiRead.setText("防已讀 (攔截自動已讀)");
            swAntiRead.setChecked(ModuleConfig.antiReadEnabled);
            swAntiRead.setOnCheckedChangeListener((b, isChecked) ->
                    ModuleConfig.setAntiRead(activity, isChecked));
            panel.addView(swAntiRead);

            Switch swAntiRecall = new Switch(activity);
            swAntiRecall.setText("防撤回 (SQLite 救回 + 🚫 標記)");
            swAntiRecall.setChecked(ModuleConfig.antiRecallEnabled);
            swAntiRecall.setPadding(0, 20, 0, 12);
            swAntiRecall.setOnCheckedChangeListener((b, isChecked) ->
                    ModuleConfig.setAntiRecall(activity, isChecked));
            panel.addView(swAntiRecall);

            Switch swEphemeral = new Switch(activity);
            swEphemeral.setText("保存限時相片 (解除閱後即焚)");
            swEphemeral.setChecked(ModuleConfig.saveEphemeralEnabled);
            swEphemeral.setPadding(0, 8, 0, 20);
            swEphemeral.setOnCheckedChangeListener((b, isChecked) ->
                    ModuleConfig.setSaveEphemeral(activity, isChecked));
            panel.addView(swEphemeral);

            TextView status = new TextView(activity);
            status.setText("當前攔截：" + ReadReceiptHook.getCurrentTargetSummary()
                    + "\n本地資料庫已收錄訊息：" + AntiRecallHook.getTotalSavedCount() + " 則"
                    + "\n對話匯出：" + ChatExporter.getAutoLoadStatusSummary(activity)
                    + "\nDEX 自動分析：" + DexResolver.lastStatus);
            status.setPadding(0, 12, 0, 16);
            panel.addView(status);

            final AlertDialog[] dialogRef = new AlertDialog[1];

            Button btnAutoLoad = new Button(activity);
            btnAutoLoad.setText(ChatExporter.isAutoLoading()
                    ? "⏹ 停止並立即匯出 HTML"
                    : "🚀 一鍵邊滑邊存並匯出 HTML");
            btnAutoLoad.setOnClickListener(v -> {
                if (dialogRef[0] != null) dialogRef[0].dismiss();
                ChatExporter.startScrollSaveAndExport(activity);
            });
            panel.addView(btnAutoLoad);

            Button btnExportHtml = new Button(activity);
            btnExportHtml.setText("🌐 僅匯出目前已存紀錄 (不滑動)");
            btnExportHtml.setOnClickListener(v -> {
                if (dialogRef[0] != null) dialogRef[0].dismiss();
                ChatExporter.exportCurrentThreadToHtml(activity);
            });
            panel.addView(btnExportHtml);

            TextView logHeader = new TextView(activity);
            logHeader.setPadding(0, 16, 0, 4);
            logHeader.setText("已救回的撤回訊息 (🚫)：");
            panel.addView(logHeader);

            StringBuilder sb = new StringBuilder();
            List<MessageDatabaseHelper.SavedMessage> recalled = AntiRecallHook.getRecalledMessages(20);
            if (recalled.isEmpty()) {
                sb.append("(尚無救回的撤回訊息)\n");
            } else {
                SimpleDateFormat sdf = new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault());
                for (MessageDatabaseHelper.SavedMessage m : recalled) {
                    sb.append("🚫 [").append(sdf.format(new Date(m.timestamp))).append("] ")
                            .append(m.text).append("\n");
                }
            }
            TextView logView = new TextView(activity);
            logView.setText(sb.toString());
            logView.setTextSize(12f);

            ScrollView sv = new ScrollView(activity);
            sv.addView(logView);
            panel.addView(sv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 320));

            dialogRef[0] = new AlertDialog.Builder(activity)
                    .setTitle("Messenger 防已讀 / 防撤回")
                    .setView(panel)
                    .setPositiveButton("一鍵發送已讀", (d, w) ->
                            ReadReceiptHook.sendReadReceiptForCurrentThread(activity))
                    .setNegativeButton("關閉", null)
                    .show();
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "showControlDialog error: " + t);
        }
    }
}
