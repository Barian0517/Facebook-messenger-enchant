package com.antigravity.messengerhook;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Toast;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import de.robv.android.xposed.XposedBridge;

/**
 * Streaming HTML chat history exporter + safe rate-limited auto-scroll history loader.
 *
 * - Auto-loader: Gently scrolls Messenger's active message list RecyclerView upward (~750ms/page)
 *   to trigger Messenger's own native pagination (works for both Open & E2EE chats without
 *   touching private APIs). Every loaded page is automatically deduplicated & saved into SQLite.
 * - HTML Exporter: Streams all collected messages for the current thread directly from SQLite
 *   to Downloads/MessengerExport/ as a clean, searchable dark-mode Messenger-style web page
 *   (safe for 100,000+ messages / 3+ years of history with <5MB RAM).
 */
public final class ChatExporter {

    private static final ExecutorService exportExecutor = Executors.newSingleThreadExecutor();
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());

    private static volatile boolean autoLoading = false;
    private static volatile String autoLoadThreadId = null;
    private static WeakReference<Activity> autoLoadActivityRef = new WeakReference<>(null);
    private static int lastKnownCount = 0;
    private static int stagnantTicks = 0;
    private static Runnable onProgressCallback = null;

    public static boolean isAutoLoading() {
        return autoLoading;
    }

    public static void setOnProgressCallback(Runnable cb) {
        onProgressCallback = cb;
    }

    public static String getAutoLoadStatusSummary(Context ctx) {
        String tid = autoLoading ? autoLoadThreadId : AntiRecallHook.getCurrentActiveThreadId();
        if (tid == null || tid.isEmpty()) return "尚未進入對話";
        MessageDatabaseHelper db = MessageDatabaseHelper.getInstance(ctx);
        if (db == null) return "資料庫未就緒";
        int cnt = db.getThreadMessageCount(tid);
        long oldest = db.getOldestTimestampForThread(tid);
        String oldestStr = (oldest > 1_000_000_000_000L)
                ? new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(new Date(oldest))
                : "未知";
        return (autoLoading ? "⏳ 自動拉取中 | " : "") + "本對話已收錄 " + cnt + " 則 (最舊: " + oldestStr + ")";
    }

    public static void toggleAutoLoadHistory(Activity activity) {
        if (autoLoading) {
            stopAutoLoad(activity, "已手動停止自動載入歷史訊息");
            return;
        }
        String tid = AntiRecallHook.getCurrentActiveThreadId();
        if (tid == null || tid.isEmpty()) {
            toast(activity, "請先進入要匯出的對話視窗");
            return;
        }
        View recycler = findMessageListView(activity);
        if (recycler == null) {
            toast(activity, "找不到對話列表，請確認目前停留在聊天室內");
            return;
        }
        XposedBridge.log(MainHook.TAG + "ChatExporter matched listView: " + recycler.getClass().getName()
                + " (" + recycler.getWidth() + "x" + recycler.getHeight() + ")");

        autoLoading = true;
        autoLoadThreadId = tid;
        autoLoadActivityRef = new WeakReference<>(activity);
        MessageDatabaseHelper db = MessageDatabaseHelper.getInstance(activity);
        lastKnownCount = (db != null) ? db.getThreadMessageCount(tid) : 0;
        stagnantTicks = 0;

        toast(activity, "開始自動向上載入歷史訊息…（再次點擊可隨時暫停）");
        notifyProgress();
        mainHandler.postDelayed(autoScrollTick, 600);
    }

    public static void stopAutoLoad(Context ctx, String reason) {
        autoLoading = false;
        mainHandler.removeCallbacks(autoScrollTick);
        notifyProgress();
        if (reason != null && ctx != null) {
            toast(ctx, reason);
        }
    }

    private static final Runnable autoScrollTick = new Runnable() {
        @Override
        public void run() {
            if (!autoLoading) return;
            Activity act = autoLoadActivityRef.get();
            if (act == null || act.isFinishing()) {
                stopAutoLoad(null, null);
                return;
            }
            View listView = findMessageListView(act);
            if (listView == null) {
                stopAutoLoad(act, "已離開聊天室，自動載入已暫停（進度已保存）");
                return;
            }

            // Trigger upward scroll to load older pages natively
            try {
                listView.scrollBy(0, -2400);
            } catch (Throwable ignored) {
            }
            dispatchSwipeDown(listView);

            MessageDatabaseHelper db = MessageDatabaseHelper.getInstance(act);
            int nowCount = (db != null && autoLoadThreadId != null)
                    ? db.getThreadMessageCount(autoLoadThreadId) : lastKnownCount;
            if (nowCount > lastKnownCount) {
                lastKnownCount = nowCount;
                stagnantTicks = 0;
            } else {
                stagnantTicks++;
            }
            notifyProgress();

            // Stop automatically after ~12 seconds (16 ticks) of no new messages
            if (stagnantTicks >= 16) {
                stopAutoLoad(act, "已達歷史最頂端或暫無更多舊訊息！共收錄 " + nowCount + " 則");
                return;
            }
            mainHandler.postDelayed(this, 750);
        }
    };

    private static void dispatchSwipeDown(final View target) {
        if (target == null || !target.isAttachedToWindow()) return;
        final int w = target.getWidth();
        final int h = target.getHeight();
        if (w <= 0 || h <= 0) return;

        final float x = w * 0.5f;
        final float startY = h * 0.25f;
        final float endY = h * 0.82f;
        final int steps = 5;
        final long downTime = SystemClock.uptimeMillis();

        try {
            MotionEvent down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, startY, 0);
            target.dispatchTouchEvent(down);
            down.recycle();
        } catch (Throwable ignored) {
            return;
        }

        for (int i = 1; i <= steps; i++) {
            final int step = i;
            mainHandler.postDelayed(() -> {
                if (!target.isAttachedToWindow()) return;
                long now = SystemClock.uptimeMillis();
                float y = startY + (endY - startY) * ((float) step / steps);
                try {
                    MotionEvent move = MotionEvent.obtain(downTime, now, MotionEvent.ACTION_MOVE, x, y, 0);
                    target.dispatchTouchEvent(move);
                    move.recycle();
                    if (step == steps) {
                        MotionEvent up = MotionEvent.obtain(downTime, now + 10, MotionEvent.ACTION_UP, x, endY, 0);
                        target.dispatchTouchEvent(up);
                        up.recycle();
                    }
                } catch (Throwable ignored) {
                }
            }, i * 22L);
        }
    }

    private static View findMessageListView(Activity activity) {
        if (activity == null) return null;
        try {
            View root = activity.getWindow().getDecorView();
            View[] bestRecycler = new View[1];
            int[] bestRecyclerArea = new int[1];
            View[] bestScrollable = new View[1];
            int[] bestScrollableArea = new int[1];
            scanScrollableViews(root, bestRecycler, bestRecyclerArea, bestScrollable, bestScrollableArea);
            if (bestRecycler[0] != null) return bestRecycler[0];
            return bestScrollable[0];
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isRecyclerOrListSubclass(Class<?> cls) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            String n = c.getName();
            if (n.contains("RecyclerView") || n.contains("ListView") || n.contains("ScrollView")) {
                return true;
            }
        }
        return false;
    }

    private static void scanScrollableViews(View v,
                                            View[] bestRecycler, int[] bestRecyclerArea,
                                            View[] bestScrollable, int[] bestScrollableArea) {
        if (v == null || v.getVisibility() != View.VISIBLE || !v.isShown()) return;
        int w = v.getWidth();
        int h = v.getHeight();
        if (w > 300 && h > 400) {
            int area = w * h;
            if (isRecyclerOrListSubclass(v.getClass())) {
                if (area > bestRecyclerArea[0]) {
                    bestRecyclerArea[0] = area;
                    bestRecycler[0] = v;
                }
                return;
            }
            try {
                if (v.canScrollVertically(-1) || v.canScrollVertically(1)) {
                    if (area > bestScrollableArea[0]) {
                        bestScrollableArea[0] = area;
                        bestScrollable[0] = v;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                scanScrollableViews(vg.getChildAt(i), bestRecycler, bestRecyclerArea, bestScrollable, bestScrollableArea);
            }
        }
    }

    /**
     * Streams the current conversation's entire SQLite history to a self-contained,
     * searchable HTML web page in Downloads/MessengerExport/.
     */
    public static void exportCurrentThreadToHtml(final Context ctx) {
        final String threadId = AntiRecallHook.getCurrentActiveThreadId();
        if (threadId == null || threadId.isEmpty()) {
            toast(ctx, "尚未偵測到當前對話，請先進入聊天室");
            return;
        }
        final MessageDatabaseHelper db = MessageDatabaseHelper.getInstance(ctx);
        if (db == null) {
            toast(ctx, "本地資料庫尚未就緒");
            return;
        }

        toast(ctx, "正在串流匯出 HTML 網頁版紀錄…");
        exportExecutor.execute(() -> {
            String dateTag = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(new Date());
            String fileName = "Messenger_" + threadId.replaceAll("[^a-zA-Z0-9_-]", "_") + "_" + dateTag + ".html";
            OutputStream os = null;
            String savedLocation = null;

            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
                    cv.put(MediaStore.Downloads.MIME_TYPE, "text/html");
                    cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/MessengerExport");
                    ContentResolver cr = ctx.getApplicationContext().getContentResolver();
                    Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (uri != null) {
                        os = cr.openOutputStream(uri);
                        savedLocation = "Download/MessengerExport/" + fileName;
                    }
                }
                if (os == null) {
                    File dir = new File(ctx.getApplicationContext().getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "MessengerExport");
                    if (!dir.exists()) dir.mkdirs();
                    File out = new File(dir, fileName);
                    os = new FileOutputStream(out);
                    savedLocation = out.getAbsolutePath();
                }

                try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(os, StandardCharsets.UTF_8), 32768)) {
                    writeHtmlHeader(w, threadId);

                    final SimpleDateFormat dayFmt = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault());
                    final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());
                    final String[] lastDay = {""};

                    int total = db.streamThreadMessages(threadId, (msgId, sender, text, ts, isRecalled) -> {
                        try {
                            Date d = new Date(ts > 0 ? ts : System.currentTimeMillis());
                            String day = dayFmt.format(d);
                            if (!day.equals(lastDay[0])) {
                                lastDay[0] = day;
                                w.write("<div class='day'>" + escapeHtml(day) + "</div>\n");
                            }
                            w.write("<div class='msg" + (isRecalled ? " recalled" : "") + "'>");
                            w.write("<div class='meta'><span class='sender'>" + escapeHtml(sender != null ? sender : "") + "</span>");
                            w.write("<span class='time'>" + timeFmt.format(d) + "</span>");
                            if (isRecalled) w.write("<span class='badge'>🚫 已防撤回</span>");
                            w.write("</div>");
                            w.write("<div class='body'>" + escapeHtml(text != null ? text : "").replace("\n", "<br>") + "</div>");
                            w.write("</div>\n");
                        } catch (Throwable ignored) {
                        }
                    });

                    writeHtmlFooter(w, total);
                    w.flush();
                    final String loc = savedLocation;
                    final int finalTotal = total;
                    XposedBridge.log(MainHook.TAG + "Exported " + finalTotal + " msgs to " + loc);
                    toast(ctx, "匯出完成！共 " + finalTotal + " 則\n已存至：" + loc);
                }
            } catch (Throwable t) {
                XposedBridge.log(MainHook.TAG + "Export HTML error: " + t);
                toast(ctx, "匯出失敗：" + t.getMessage());
            }
        });
    }

    private static void writeHtmlHeader(BufferedWriter w, String threadId) throws Exception {
        w.write("<!DOCTYPE html><html lang='zh-Hant'><head><meta charset='UTF-8'>");
        w.write("<meta name='viewport' content='width=device-width,initial-scale=1'>");
        w.write("<title>Messenger 對話匯出 - " + escapeHtml(threadId) + "</title>");
        w.write("<style>");
        w.write("body{margin:0;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;background:#121212;color:#e4e6eb;}");
        w.write(".topbar{position:sticky;top:0;background:#1e1e1e;padding:12px 16px;border-bottom:1px solid #333;display:flex;gap:10px;align-items:center;z-index:10;}");
        w.write(".topbar input{flex:1;padding:8px 12px;border-radius:20px;border:1px solid #444;background:#2a2a2a;color:#fff;font-size:14px;}");
        w.write(".topbar .stat{font-size:12px;color:#aaa;white-space:nowrap;}");
        w.write(".wrap{max-width:780px;margin:0 auto;padding:16px;}");
        w.write(".day{text-align:center;margin:20px 0 10px;font-size:12px;color:#8e8e93;}");
        w.write(".msg{background:#242526;border-radius:14px;padding:10px 14px;margin-bottom:8px;border:1px solid #2f3031;}");
        w.write(".msg.recalled{border-color:#ff453a;background:#2b1f20;}");
        w.write(".meta{display:flex;gap:8px;align-items:center;margin-bottom:4px;font-size:12px;}");
        w.write(".sender{font-weight:600;color:#58a6ff;}");
        w.write(".time{color:#8e8e93;}");
        w.write(".badge{background:#ff453a;color:#fff;padding:1px 6px;border-radius:10px;font-size:11px;}");
        w.write(".body{font-size:15px;line-height:1.45;word-break:break-word;}");
        w.write(".hidden{display:none!important;}");
        w.write("</style></head><body>");
        w.write("<div class='topbar'><input id='q' type='search' placeholder='搜尋關鍵字、發送者或 🚫…' oninput='filterMsgs()'><span class='stat' id='st'>載入中…</span></div>");
        w.write("<div class='wrap' id='list'>\n");
    }

    private static void writeHtmlFooter(BufferedWriter w, int total) throws Exception {
        w.write("</div><script>");
        w.write("const total=" + total + ";document.getElementById('st').textContent='共 '+total+' 則';");
        w.write("function filterMsgs(){const q=document.getElementById('q').value.trim().toLowerCase();");
        w.write("const items=document.querySelectorAll('.msg');let shown=0;");
        w.write("for(const el of items){const hit=!q||el.textContent.toLowerCase().includes(q);");
        w.write("el.classList.toggle('hidden',!hit);if(hit)shown++;}");
        w.write("document.getElementById('st').textContent=q?('符合 '+shown+' / '+total+' 則'):('共 '+total+' 則');}");
        w.write("</script></body></html>");
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private static void notifyProgress() {
        Runnable r = onProgressCallback;
        if (r != null) mainHandler.post(r);
    }

    private static void toast(Context ctx, String msg) {
        if (ctx == null) return;
        mainHandler.post(() -> Toast.makeText(ctx.getApplicationContext(), msg, Toast.LENGTH_LONG).show());
    }
}
