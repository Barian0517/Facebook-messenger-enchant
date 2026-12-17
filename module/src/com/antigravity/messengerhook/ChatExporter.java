package com.antigravity.messengerhook;

import android.app.Activity;
import android.content.ContentProvider;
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
import android.util.Base64;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Streaming HTML chat history exporter (with full photo/sticker/video/voice media support
 * for both Open/Group and E2EE/TAM chats) + safe rate-limited auto-scroll history loader.
 */
public final class ChatExporter {

    private static final ExecutorService exportExecutor = Executors.newSingleThreadExecutor();
    private static final ExecutorService tamCacheExecutor = Executors.newFixedThreadPool(2);
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());

    private static final Pattern UUID_PATTERN = Pattern.compile(
            "[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}"
    );

    // Captured E2EE TamAttachmentProvider URIs & URI template
    private static final ConcurrentHashMap<String, String> tamTokenToUri = new ConcurrentHashMap<>();
    private static final Set<String> tamCachingInFlight = ConcurrentHashMap.newKeySet();
    private static volatile String tamUriPrefix = null;
    private static volatile String tamUriSuffix = null;

    private static volatile boolean autoLoading = false;
    private static volatile boolean turboSkipping = false;
    private static volatile boolean autoExportOnFinish = true;
    private static volatile String autoLoadThreadId = null;
    private static WeakReference<Activity> autoLoadActivityRef = new WeakReference<>(null);
    private static volatile int lastKnownCount = 0;
    private static long lastTrackedOldestTs = Long.MAX_VALUE;
    private static String lastTrackedOldestId = "";
    private static int stagnantTicks = 0;
    private static Runnable onProgressCallback = null;

    /**
     * Hooks TamAttachmentProvider so E2EE/TAM content tokens (UUIDs) can be resolved
     * cleanly in-process via ContentResolver when exporting chat media.
     */
    public static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        XC_MethodHook uriCaptureHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args == null || param.args.length == 0) return;
                Object arg0 = param.args[0];
                if (!(arg0 instanceof Uri)) return;
                Uri uri = (Uri) arg0;
                String auth = uri.getAuthority();
                if (auth == null || !auth.contains("tam-attachment")) return;
                recordTamUri(uri.toString());
            }
        };

        try {
            Class<?> tamCls = XposedHelpers.findClass(
                    "com.facebook.xapp.messaging.composer.broadcast.transportagnostic.attachment.source.TamAttachmentProvider",
                    lpparam.classLoader
            );
            XposedBridge.hookAllMethods(tamCls, "openFile", uriCaptureHook);
            XposedBridge.hookAllMethods(tamCls, "openAssetFile", uriCaptureHook);
            XposedBridge.hookAllMethods(tamCls, "openTypedAssetFile", uriCaptureHook);
            XposedBridge.hookAllMethods(tamCls, "query", uriCaptureHook);
            XposedBridge.log(MainHook.TAG + "Hooked TamAttachmentProvider for E2EE media export");
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "TamAttachmentProvider direct hook skip: " + t);
        }

        // Also hook base ContentProvider.openAssetFile/openFile in case TamAttachmentProvider inherits them
        try {
            XposedHelpers.findAndHookMethod(ContentProvider.class, "openAssetFile",
                    Uri.class, String.class, uriCaptureHook);
            XposedHelpers.findAndHookMethod(ContentProvider.class, "openFile",
                    Uri.class, String.class, uriCaptureHook);
        } catch (Throwable ignored) {
        }
    }

    private static void recordTamUri(String uriStr) {
        if (uriStr == null) return;
        Matcher m = UUID_PATTERN.matcher(uriStr);
        if (!m.find()) return;
        String uuid = m.group().toUpperCase(Locale.US);
        tamTokenToUri.put(uuid, uriStr);

        String prefix = uriStr.substring(0, m.start());
        String suffix = uriStr.substring(m.end());
        if (!prefix.equals(tamUriPrefix)) {
            tamUriPrefix = prefix;
            tamUriSuffix = suffix;
            XposedBridge.log(MainHook.TAG + "Captured TAM URI template: " + prefix + "<UUID>" + suffix);
            saveTamTemplate(AntiRecallHook.getAppContext(), prefix, suffix);
        }
        // Immediately persist decrypted E2EE media to local disk while on screen so unloading never loses it
        cacheTamMediaAsync(uuid, uriStr);
    }

    private static File getTamLocalCacheFile(Context ctx, String uuid) {
        if (ctx == null || uuid == null) return null;
        File dir = new File(ctx.getFilesDir(), "ag_media");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, "tam_" + uuid.toUpperCase(Locale.US) + ".dat");
    }

    private static void cacheTamMediaAsync(final String uuid, final String uriStr) {
        final Context ctx = AntiRecallHook.getAppContext();
        if (ctx == null || uuid == null || uriStr == null) return;
        final File outFile = getTamLocalCacheFile(ctx, uuid);
        if (outFile == null || outFile.exists()) return;
        if (!tamCachingInFlight.add(uuid)) return;
        tamCacheExecutor.execute(() -> {
            try {
                if (outFile.exists()) return;
                try (InputStream is = ctx.getContentResolver().openInputStream(Uri.parse(uriStr))) {
                    if (is == null) return;
                    File tmp = new File(outFile.getAbsolutePath() + ".tmp");
                    try (FileOutputStream fos = new FileOutputStream(tmp)) {
                        byte[] buf = new byte[16384];
                        int n, total = 0;
                        while ((n = is.read(buf)) > 0 && total < 20 * 1024 * 1024) {
                            fos.write(buf, 0, n);
                            total += n;
                        }
                    }
                    if (tmp.length() > 0) {
                        tmp.renameTo(outFile);
                    } else {
                        tmp.delete();
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                tamCachingInFlight.remove(uuid);
            }
        });
    }

    private static void saveTamTemplate(Context ctx, String prefix, String suffix) {
        if (ctx == null || prefix == null) return;
        try {
            File f = new File(ctx.getFilesDir(), "ag_tam_template.txt");
            try (BufferedWriter bw = new BufferedWriter(new FileWriter(f))) {
                bw.write(prefix);
                bw.newLine();
                bw.write(suffix != null ? suffix : "");
            }
        } catch (Throwable ignored) {
        }
    }

    private static void loadTamTemplateIfNeeded(Context ctx) {
        if (tamUriPrefix != null || ctx == null) return;
        try {
            File f = new File(ctx.getFilesDir(), "ag_tam_template.txt");
            if (!f.exists()) return;
            try (BufferedReader br = new BufferedReader(new FileReader(f))) {
                String p = br.readLine();
                String s = br.readLine();
                if (p != null && !p.isEmpty()) {
                    tamUriPrefix = p;
                    tamUriSuffix = (s != null) ? s : "";
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static boolean isAutoLoading() {
        return autoLoading;
    }

    public static boolean isTurboSkipping() {
        return autoLoading && turboSkipping;
    }

    public static int getLiveSavedCount() {
        return lastKnownCount;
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
        String prefix = autoLoading ? (turboSkipping ? "⚡ 快進至斷點中 | " : "⏳ 邊滑邊存中 | ") : "";
        return prefix + "本對話已收錄 " + cnt + " 則 (最舊: " + oldestStr + ")";
    }

    /**
     * One-button mode: scrolls upward, continuously saves text + media to disk
     * (fast-forwarding past already-saved pages from previous sessions), and
     * automatically exports HTML when stopped or upon reaching the top.
     */
    public static void startScrollSaveAndExport(Activity activity) {
        if (autoLoading) {
            stopAutoLoadAndExport(activity, "已停止滑動，正在將已存紀錄匯出為 HTML…");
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

        AntiRecallHook.resetScrollProgressTracker();
        autoLoading = true;
        turboSkipping = false;
        autoExportOnFinish = true;
        autoLoadThreadId = tid;
        autoLoadActivityRef = new WeakReference<>(activity);
        MessageDatabaseHelper db = MessageDatabaseHelper.getInstance(activity);
        lastKnownCount = (db != null) ? db.getThreadMessageCount(tid) : 0;
        lastTrackedOldestTs = Long.MAX_VALUE;
        lastTrackedOldestId = "";
        stagnantTicks = 0;

        toast(activity, "開始邊滑邊存（文字與媒體即時寫入硬碟）！\n單擊橘色懸浮球可隨時停止並立即匯出 HTML");
        notifyProgress();
        mainHandler.postDelayed(autoScrollTick, 500);
    }

    public static void toggleAutoLoadHistory(Activity activity) {
        startScrollSaveAndExport(activity);
    }

    public static void stopAutoLoad(Context ctx, String reason) {
        autoLoading = false;
        turboSkipping = false;
        mainHandler.removeCallbacks(autoScrollTick);
        notifyProgress();
        if (reason != null && ctx != null) {
            toast(ctx, reason);
        }
    }

    public static void stopAutoLoadAndExport(Context ctx, String reason) {
        boolean shouldExport = autoExportOnFinish;
        stopAutoLoad(ctx, reason);
        if (shouldExport && ctx != null) {
            exportCurrentThreadToHtml(ctx);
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
                stopAutoLoadAndExport(act, "已離開聊天室，進度已保存並自動匯出 HTML…");
                return;
            }

            int scrollStep = turboSkipping ? -4800 : -2400;
            try {
                listView.scrollBy(0, scrollStep);
            } catch (Throwable ignored) {
            }
            dispatchSwipeDown(listView);

            MessageDatabaseHelper db = MessageDatabaseHelper.getInstance(act);
            int nowCount = (db != null && autoLoadThreadId != null)
                    ? db.getThreadMessageCount(autoLoadThreadId) : lastKnownCount;
            long seenOldestTs = AntiRecallHook.getLastSeenOldestMsgTs();
            String seenOldestId = AntiRecallHook.getLastSeenOldestMsgId();

            if (nowCount > lastKnownCount) {
                // Actively saving brand-new older messages
                lastKnownCount = nowCount;
                if (seenOldestTs < lastTrackedOldestTs) lastTrackedOldestTs = seenOldestTs;
                if (seenOldestId != null && !seenOldestId.isEmpty()) lastTrackedOldestId = seenOldestId;
                turboSkipping = false;
                stagnantTicks = 0;
            } else if (seenOldestTs < lastTrackedOldestTs
                    || (seenOldestId != null && !seenOldestId.isEmpty() && !seenOldestId.equals(lastTrackedOldestId))) {
                // Still moving backward past already-saved pages -> turbo fast-forward toward breakpoint!
                if (seenOldestTs < lastTrackedOldestTs) lastTrackedOldestTs = seenOldestTs;
                if (seenOldestId != null && !seenOldestId.isEmpty()) lastTrackedOldestId = seenOldestId;
                turboSkipping = true;
                stagnantTicks = 0;
            } else {
                turboSkipping = false;
                stagnantTicks++;
            }
            notifyProgress();

            if (stagnantTicks >= 20) {
                stopAutoLoadAndExport(act, "已達歷史最頂端（共收錄 " + nowCount + " 則），正在自動匯出 HTML…");
                return;
            }
            mainHandler.postDelayed(this, turboSkipping ? 360L : 700L);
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

    private static final class ExportedMedia {
        final String relPath;
        final String mime;
        final String inlineDataUri; // non-null for small images within inline budget

        ExportedMedia(String relPath, String mime, String inlineDataUri) {
            this.relPath = relPath;
            this.mime = mime;
            this.inlineDataUri = inlineDataUri;
        }
    }

    private static final class MediaInfo {
        final String ext;
        final String mime;

        MediaInfo(String ext, String mime) {
            this.ext = ext;
            this.mime = mime;
        }
    }

    private static final class MediaExportContext {
        final Context appCtx;
        final String exportFolder;
        final File fallbackDir;
        final Map<String, List<File>> agMediaIndex;
        int mediaCounter = 0;
        long inlineBudgetRemaining = 15L * 1024L * 1024L; // 15 MB inline cap for mobile Chrome

        MediaExportContext(Context appCtx, String exportFolder, File fallbackDir) {
            this.appCtx = appCtx;
            this.exportFolder = exportFolder;
            this.fallbackDir = fallbackDir;
            this.agMediaIndex = buildAgMediaIndex(appCtx);
        }
    }

    private static Map<String, List<File>> buildAgMediaIndex(Context appCtx) {
        Map<String, List<File>> map = new HashMap<>();
        try {
            File dir = new File(appCtx.getFilesDir(), "ag_media");
            File[] files = dir.listFiles();
            if (files == null) return map;
            for (File f : files) {
                if (!f.isFile() || f.length() < 500) continue;
                String name = f.getName();
                if (!name.endsWith(".dat")) continue;
                int idx = name.indexOf("_cu_A0");
                if (idx <= 0) continue;
                String safeMsgId = name.substring(0, idx);
                List<File> list = map.get(safeMsgId);
                if (list == null) {
                    list = new ArrayList<>();
                    map.put(safeMsgId, list);
                }
                list.add(f);
            }
        } catch (Throwable ignored) {
        }
        return map;
    }

    /**
     * Streams the current conversation's entire SQLite history + media files to
     * Download/MessengerExport/<ExportFolder>/index.html + media/.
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

        toast(ctx, "正在串流匯出 HTML 網頁與媒體檔案…");
        exportExecutor.execute(() -> {
            Context appCtx = ctx.getApplicationContext();
            loadTamTemplateIfNeeded(appCtx);

            String dateTag = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(new Date());
            String exportFolder = "Messenger_" + threadId.replaceAll("[^a-zA-Z0-9_-]", "_") + "_" + dateTag;
            OutputStream os = null;
            File fallbackExportDir = null;
            String savedLocation = null;

            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Downloads.DISPLAY_NAME, "index.html");
                    cv.put(MediaStore.Downloads.MIME_TYPE, "text/html");
                    cv.put(MediaStore.Downloads.RELATIVE_PATH,
                            Environment.DIRECTORY_DOWNLOADS + "/MessengerExport/" + exportFolder);
                    ContentResolver cr = appCtx.getContentResolver();
                    Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (uri != null) {
                        os = cr.openOutputStream(uri);
                        savedLocation = "Download/MessengerExport/" + exportFolder + "/index.html";
                    }
                }
                if (os == null) {
                    fallbackExportDir = new File(
                            appCtx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                            "MessengerExport/" + exportFolder
                    );
                    if (!fallbackExportDir.exists()) fallbackExportDir.mkdirs();
                    File out = new File(fallbackExportDir, "index.html");
                    os = new FileOutputStream(out);
                    savedLocation = out.getAbsolutePath();
                }

                final MediaExportContext mctx = new MediaExportContext(appCtx, exportFolder, fallbackExportDir);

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

                            String[] mimeHintOut = new String[1];
                            List<ExportedMedia> mediaItems = collectMediaForMessage(mctx, msgId, mimeHintOut);

                            w.write("<div class='msg" + (isRecalled ? " recalled" : "") + "'>");
                            w.write("<div class='meta'><span class='sender'>" + escapeHtml(sender != null ? sender : "") + "</span>");
                            w.write("<span class='time'>" + timeFmt.format(d) + "</span>");
                            if (isRecalled) w.write("<span class='badge'>🚫 已防撤回</span>");
                            w.write("</div>");

                            boolean isPlaceholderText = "[媒體/貼圖/語音]".equals(text) || "[媒體訊息]".equals(text);
                            if (text != null && !text.isEmpty() && !(isPlaceholderText && !mediaItems.isEmpty())) {
                                String displayText = text;
                                if (isPlaceholderText && mediaItems.isEmpty() && mimeHintOut[0] != null) {
                                    displayText = formatMimeHintLabel(mimeHintOut[0]);
                                }
                                w.write("<div class='body'>" + escapeHtml(displayText).replace("\n", "<br>") + "</div>");
                            }

                            if (!mediaItems.isEmpty()) {
                                w.write("<div class='media-wrap'>");
                                for (ExportedMedia em : mediaItems) {
                                    if (em.mime.startsWith("image/")) {
                                        String src = (em.inlineDataUri != null) ? em.inlineDataUri : em.relPath;
                                        w.write("<a href='" + escapeHtml(em.relPath) + "' target='_blank'>"
                                                + "<img class='media-img' src='" + src + "' loading='lazy'></a>");
                                    } else if (em.mime.startsWith("video/")) {
                                        w.write("<video class='media-vid' src='" + escapeHtml(em.relPath)
                                                + "' controls preload='none'></video>");
                                    } else if (em.mime.startsWith("audio/")) {
                                        w.write("<audio class='media-aud' src='" + escapeHtml(em.relPath)
                                                + "' controls preload='none'></audio>");
                                    } else {
                                        w.write("<a class='media-file' href='" + escapeHtml(em.relPath)
                                                + "' target='_blank'>📎 " + escapeHtml(em.relPath) + "</a>");
                                    }
                                }
                                w.write("</div>");
                            }

                            w.write("</div>\n");
                        } catch (Throwable ignored) {
                        }
                    });

                    writeHtmlFooter(w, total, mctx.mediaCounter);
                    w.flush();
                    final String loc = savedLocation;
                    final int finalTotal = total;
                    final int finalMedia = mctx.mediaCounter;
                    XposedBridge.log(MainHook.TAG + "Exported " + finalTotal + " msgs, " + finalMedia + " media to " + loc);
                    toast(ctx, "匯出完成！共 " + finalTotal + " 則訊息、" + finalMedia + " 個媒體\n位置：" + loc);
                }
            } catch (Throwable t) {
                XposedBridge.log(MainHook.TAG + "exportCurrentThreadToHtml error: " + t);
                toast(ctx, "匯出失敗：" + t.getMessage());
            }
        });
    }

    private static String formatMimeHintLabel(String mime) {
        if (mime.startsWith("image/webp")) return "[🏷️ 貼圖 (尚未載入原檔)]";
        if (mime.startsWith("image/")) return "[🖼️ 圖片 (尚未載入原圖)]";
        if (mime.startsWith("video/")) return "[🎬 影片 (尚未載入)]";
        if (mime.startsWith("audio/")) return "[🎙️ 語音 (尚未載入)]";
        return "[📎 媒體 (" + mime + ")]";
    }

    private static List<ExportedMedia> collectMediaForMessage(MediaExportContext mctx, String msgId, String[] mimeHintOut) {
        List<ExportedMedia> results = new ArrayList<>();
        if (msgId == null || msgId.isEmpty()) return results;
        String safeMsgId = msgId.replaceAll("[^a-zA-Z0-9._-]", "_");

        // 1. Open/Group locally cached media in files/ag_media/
        List<File> cachedFiles = mctx.agMediaIndex.get(safeMsgId);
        if (cachedFiles != null && !cachedFiles.isEmpty()) {
            // Largest first so full-res takes precedence over thumbnails
            Collections.sort(cachedFiles, (a, b) -> Long.compare(b.length(), a.length()));
            Set<Long> seenSizes = new HashSet<>();
            for (File f : cachedFiles) {
                long len = f.length();
                if (len < 500 || seenSizes.contains(len)) continue;
                seenSizes.add(len);
                byte[] bytes = readFileBytes(f, 20 * 1024 * 1024);
                if (bytes != null && bytes.length > 0) {
                    ExportedMedia em = writeExportedMedia(mctx, bytes, null);
                    if (em != null) results.add(em);
                }
            }
        }

        // 2. Attachment metadata (.bin) for E2EE UUID tokens, local paths, or uncached remote URLs
        File attDir = new File(mctx.appCtx.getFilesDir(), "ag_attachments");
        File binFile = new File(attDir, safeMsgId + "_cu_A01.bin");
        if (!binFile.exists()) {
            binFile = new File(attDir, safeMsgId + "_cu_A00.bin");
        }
        if (binFile.exists()) {
            Object[] objs = readAttachmentObjs(binFile);
            if (objs != null) {
                List<String> uuids = new ArrayList<>();
                List<String> localPaths = new ArrayList<>();
                List<String> remoteUrls = new ArrayList<>();
                String mimeHint = null;

                for (Object o : objs) {
                    if (!(o instanceof String)) continue;
                    String s = (String) o;
                    if (s.isEmpty()) continue;
                    if (mimeHint == null && (s.startsWith("image/") || s.startsWith("video/") || s.startsWith("audio/"))) {
                        mimeHint = s;
                    }
                    if (UUID_PATTERN.matcher(s).matches()) {
                        uuids.add(s);
                    } else if (s.startsWith("file:///") || s.startsWith("/data/")) {
                        localPaths.add(s);
                    } else if (s.startsWith("https://") && !s.contains("p160x160") && !s.contains("s160x160")
                            && (s.contains("fbcdn.net") || s.contains("fbsbx.com") || s.contains("scontent") || s.contains("lookaside"))) {
                        remoteUrls.add(s);
                    }
                }
                if (mimeHintOut != null) mimeHintOut[0] = mimeHint;

                // 2a. E2EE/TAM UUID content tokens (pairs of [full, preview])
                if (!uuids.isEmpty() && results.isEmpty()) {
                    Set<Integer> seenByteLens = new HashSet<>();
                    int i = 0;
                    while (i < uuids.size()) {
                        byte[] bytes = readTamTokenBytes(mctx.appCtx, uuids.get(i));
                        boolean paired = (i + 1 < uuids.size());
                        if (bytes == null && paired) {
                            // Fall back to preview token in the pair
                            bytes = readTamTokenBytes(mctx.appCtx, uuids.get(i + 1));
                        }
                        if (bytes != null && bytes.length >= 200 && seenByteLens.add(bytes.length)) {
                            ExportedMedia em = writeExportedMedia(mctx, bytes, mimeHint);
                            if (em != null) results.add(em);
                        }
                        i += paired ? 2 : 1;
                    }
                }

                // 2b. Local file paths
                if (!localPaths.isEmpty() && results.isEmpty()) {
                    Set<String> seen = new HashSet<>();
                    for (String p : localPaths) {
                        String path = p.startsWith("file://") ? p.substring(7) : p;
                        if (!seen.add(path)) continue;
                        File lf = new File(path);
                        if (lf.isFile() && lf.length() >= 200) {
                            byte[] bytes = readFileBytes(lf, 20 * 1024 * 1024);
                            if (bytes != null) {
                                ExportedMedia em = writeExportedMedia(mctx, bytes, mimeHint);
                                if (em != null) results.add(em);
                            }
                        }
                    }
                }

                // 2c. Remote URLs if ag_media hadn't cached them yet
                if (!remoteUrls.isEmpty() && results.isEmpty()) {
                    Set<String> seen = new HashSet<>();
                    for (String u : remoteUrls) {
                        if (!seen.add(u)) continue;
                        byte[] bytes = downloadUrlBytes(u, 15 * 1024 * 1024);
                        if (bytes != null && bytes.length >= 500) {
                            ExportedMedia em = writeExportedMedia(mctx, bytes, mimeHint);
                            if (em != null) results.add(em);
                            break; // one main attachment per URL group to keep export fast
                        }
                    }
                }
            }
        }

        return results;
    }

    private static byte[] readTamTokenBytes(Context appCtx, String uuid) {
        if (uuid == null || appCtx == null) return null;
        String upper = uuid.toUpperCase(Locale.US);
        // 1. Check our persistent live-saved local cache first (survives Messenger UI unloading)
        File localTam = getTamLocalCacheFile(appCtx, upper);
        if (localTam != null && localTam.isFile() && localTam.length() > 0) {
            byte[] cached = readFileBytes(localTam, 20 * 1024 * 1024);
            if (cached != null && cached.length > 0) return cached;
        }
        // 2. Fallback to live TamAttachmentProvider ContentResolver query
        List<String> candidates = new ArrayList<>();
        String exact = tamTokenToUri.get(upper);
        if (exact != null) candidates.add(exact);
        if (tamUriPrefix != null) {
            candidates.add(tamUriPrefix + uuid + (tamUriSuffix != null ? tamUriSuffix : ""));
        } else {
            candidates.add("content://com.facebook.orca.tam-attachment/" + uuid);
        }

        ContentResolver cr = appCtx.getContentResolver();
        for (String uriStr : candidates) {
            try (InputStream is = cr.openInputStream(Uri.parse(uriStr))) {
                if (is != null) {
                    byte[] data = readStreamBytes(is, 20 * 1024 * 1024);
                    if (data != null && data.length > 0) return data;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Object[] readAttachmentObjs(File binFile) {
        try (ObjectInputStream ois = new ObjectInputStream(new FileInputStream(binFile))) {
            ois.readUTF();    // wrapperClassName
            ois.readObject(); // colTypes
            ois.readObject(); // valOff
            ois.readObject(); // nullOff
            ois.readObject(); // idCols
            ois.readShort();  // colCount
            ois.readShort();  // intCount
            ois.readShort();  // longCount
            ois.readShort();  // dblCount
            ois.readShort();  // boolCount
            ois.readShort();  // nullPrimCount
            ois.readShort();  // objCount
            ois.readInt();    // rowCount
            ois.readObject(); // ints
            ois.readObject(); // longs
            ois.readObject(); // dbls
            ois.readObject(); // bools
            ois.readObject(); // nulls
            Object objs = ois.readObject();
            if (objs instanceof Object[]) return (Object[]) objs;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static ExportedMedia writeExportedMedia(MediaExportContext mctx, byte[] bytes, String mimeHint) {
        if (bytes == null || bytes.length == 0) return null;
        MediaInfo info = detectMediaType(bytes, mimeHint);
        mctx.mediaCounter++;
        String fileName = String.format(Locale.US, "m_%05d.%s", mctx.mediaCounter, info.ext);

        boolean written = false;
        if (Build.VERSION.SDK_INT >= 29 && mctx.fallbackDir == null) {
            try {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
                cv.put(MediaStore.Downloads.MIME_TYPE, info.mime);
                cv.put(MediaStore.Downloads.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS + "/MessengerExport/" + mctx.exportFolder + "/media");
                ContentResolver cr = mctx.appCtx.getContentResolver();
                Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri != null) {
                    try (OutputStream out = cr.openOutputStream(uri)) {
                        if (out != null) {
                            out.write(bytes);
                            written = true;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (!written && mctx.fallbackDir != null) {
            try {
                File mediaDir = new File(mctx.fallbackDir, "media");
                if (!mediaDir.exists()) mediaDir.mkdirs();
                try (FileOutputStream fos = new FileOutputStream(new File(mediaDir, fileName))) {
                    fos.write(bytes);
                    written = true;
                }
            } catch (Throwable ignored) {
            }
        }
        if (!written) return null;

        String inlineDataUri = null;
        if (info.mime.startsWith("image/") && bytes.length <= 180_000 && mctx.inlineBudgetRemaining >= bytes.length) {
            mctx.inlineBudgetRemaining -= bytes.length;
            inlineDataUri = "data:" + info.mime + ";base64," + Base64.encodeToString(bytes, Base64.NO_WRAP);
        }
        return new ExportedMedia("media/" + fileName, info.mime, inlineDataUri);
    }

    private static MediaInfo detectMediaType(byte[] b, String mimeHint) {
        if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
            return new MediaInfo("jpg", "image/jpeg");
        }
        if (b.length >= 8 && (b[0] & 0xFF) == 0x89 && b[1] == 0x50 && b[2] == 0x4E && b[3] == 0x47) {
            return new MediaInfo("png", "image/png");
        }
        if (b.length >= 6 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8') {
            return new MediaInfo("gif", "image/gif");
        }
        if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
            return new MediaInfo("webp", "image/webp");
        }
        if (b.length >= 12 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') {
            String brand = new String(b, 8, 4, StandardCharsets.US_ASCII);
            if ((mimeHint != null && mimeHint.startsWith("audio/")) || brand.startsWith("M4A")) {
                return new MediaInfo("m4a", "audio/mp4");
            }
            return new MediaInfo("mp4", "video/mp4");
        }
        if (b.length >= 4 && b[0] == 'O' && b[1] == 'g' && b[2] == 'g' && b[3] == 'S') {
            return new MediaInfo("ogg", "audio/ogg");
        }
        if (b.length >= 3 && ((b[0] == 'I' && b[1] == 'D' && b[2] == '3')
                || ((b[0] & 0xFF) == 0xFF && (b[1] & 0xE0) == 0xE0))) {
            return new MediaInfo("mp3", "audio/mpeg");
        }
        if (mimeHint != null) {
            if (mimeHint.startsWith("image/")) return new MediaInfo("jpg", mimeHint);
            if (mimeHint.startsWith("video/")) return new MediaInfo("mp4", mimeHint);
            if (mimeHint.startsWith("audio/")) return new MediaInfo("m4a", mimeHint);
        }
        return new MediaInfo("bin", "application/octet-stream");
    }

    private static byte[] readFileBytes(File f, int maxBytes) {
        if (f == null || !f.isFile() || f.length() > maxBytes) return null;
        try (FileInputStream fis = new FileInputStream(f)) {
            return readStreamBytes(fis, maxBytes);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] downloadUrlBytes(String urlStr, int maxBytes) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(8000);
            conn.setRequestMethod("GET");
            if (conn.getResponseCode() == 200) {
                try (InputStream is = conn.getInputStream()) {
                    return readStreamBytes(is, maxBytes);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    private static byte[] readStreamBytes(InputStream is, int maxBytes) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n, total = 0;
            while ((n = is.read(buf)) > 0) {
                total += n;
                if (total > maxBytes) return null;
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void writeHtmlHeader(BufferedWriter w, String threadId) throws Exception {
        w.write("<!DOCTYPE html>\n<html lang='zh-Hant'><head><meta charset='utf-8'>\n");
        w.write("<meta name='viewport' content='width=device-width,initial-scale=1'>\n");
        w.write("<title>Messenger 對話紀錄 - " + escapeHtml(threadId) + "</title>\n");
        w.write("<style>\n");
        w.write("body{margin:0;background:#121212;color:#e4e6eb;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;}\n");
        w.write(".bar{position:sticky;top:0;z-index:10;background:#1e1e1e;padding:12px 16px;border-bottom:1px solid #333;display:flex;gap:10px;align-items:center;flex-wrap:wrap;}\n");
        w.write(".bar h1{font-size:15px;margin:0;flex:1;}\n");
        w.write(".bar input{background:#2c2c2e;border:1px solid #444;color:#fff;padding:7px 12px;border-radius:18px;font-size:14px;width:220px;}\n");
        w.write(".wrap{max-width:860px;margin:0 auto;padding:16px;}\n");
        w.write(".day{text-align:center;color:#8e8e93;font-size:12px;margin:20px 0 10px;padding:4px 12px;background:#1e1e1e;border-radius:12px;display:inline-block;position:relative;left:50%;transform:translateX(-50%);}\n");
        w.write(".msg{background:#242526;border-radius:14px;padding:10px 14px;margin:8px 0;word-break:break-word;}\n");
        w.write(".msg.recalled{border-left:4px solid #ff453a;background:#2a1d1d;}\n");
        w.write(".meta{font-size:12px;color:#b0b3b8;margin-bottom:4px;display:flex;gap:8px;align-items:center;flex-wrap:wrap;}\n");
        w.write(".sender{font-weight:600;color:#4da3ff;}\n");
        w.write(".badge{background:#ff453a;color:#fff;padding:1px 6px;border-radius:8px;font-size:11px;}\n");
        w.write(".body{font-size:15px;line-height:1.45;color:#e4e6eb;}\n");
        w.write(".media-wrap{margin-top:8px;display:flex;flex-wrap:wrap;gap:8px;}\n");
        w.write(".media-img{max-width:320px;max-height:360px;border-radius:10px;display:block;object-fit:contain;background:#18191a;}\n");
        w.write(".media-vid{max-width:360px;max-height:360px;border-radius:10px;background:#000;}\n");
        w.write(".media-aud{max-width:320px;height:40px;}\n");
        w.write(".media-file{color:#4da3ff;text-decoration:none;font-size:13px;}\n");
        w.write(".footer{text-align:center;color:#8e8e93;font-size:12px;padding:24px;}\n");
        w.write("</style></head><body>\n");
        w.write("<div class='bar'><h1>Messenger 對話紀錄 (" + escapeHtml(threadId) + ")</h1>");
        w.write("<input id='q' type='search' placeholder='搜尋關鍵字 / 發送者…' oninput='filterMsgs()'></div>\n");
        w.write("<div class='wrap' id='list'>\n");
    }

    private static void writeHtmlFooter(BufferedWriter w, int total, int mediaCount) throws Exception {
        w.write("</div><div class='footer'>共匯出 " + total + " 則訊息、" + mediaCount + " 個媒體檔案</div>\n");
        w.write("<script>function filterMsgs(){var q=document.getElementById('q').value.toLowerCase();");
        w.write("var ms=document.getElementsByClassName('msg');");
        w.write("for(var i=0;i<ms.length;i++){ms[i].style.display=(!q||ms[i].textContent.toLowerCase().indexOf(q)>=0)?'':'none';}}</script>\n");
        w.write("</body></html>\n");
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
        Runnable cb = onProgressCallback;
        if (cb != null) {
            mainHandler.post(cb);
        }
    }

    private static void toast(Context ctx, String msg) {
        if (ctx == null) return;
        mainHandler.post(() -> Toast.makeText(ctx.getApplicationContext(), msg, Toast.LENGTH_LONG).show());
    }
}
