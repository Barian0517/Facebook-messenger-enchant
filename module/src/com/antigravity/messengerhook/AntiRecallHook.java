package com.antigravity.messengerhook;

import android.app.Application;
import android.content.Context;

import org.json.JSONObject;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Full-Media Anti-Recall (防撤回) for Messenger 590.0.0.61.199 (Open + TAM/E2EE):
 * - Supports ALL message types: text, emoji, sticker, voice, photo, video
 *   by saving ALL col 82 == 0 rows (including null-text media rows) into SQLite
 *   AND caching/restoring child JQLResultSets (orca_temp_message_attachment_list, etc.).
 * - Injects a native Messenger "🚫" Reaction pill on rescued messages via:
 *   1) Cloning a real reaction child JQLResultSet template with "🚫" when a message had 0 reactions
 *   2) Injecting into MessageReactionsCount(X.9Lx) when reactions are built
 */
public final class AntiRecallHook {

    private static volatile Context appContext = null;

    // Verified fast-path schema for Messenger 590.0.0.61.199 (colCount == 124)
    private static final int VERIFIED_590_COL_COUNT = 124;

    private static final class MessageListSchema {
        final int colCount;
        final int msgIdCol;
        final int senderCol;
        final int textCol;
        final int threadIdCol;
        final int renderTypeCol;     // 82 in 590 (-1 if unknown in future version)
        final int openUnsentCol;     // 14 in 590
        final int tamUnsentCol;      // 23 in 590
        final int ephemeralFlagCol;  // 25 in 590
        final int ephemeralTypeCol;  // 31 in 590
        final int ephemeralStateCol; // 32 in 590
        final int unsentTsCol;       // 79 in 590
        final int stickerMetaCol;    // 101 in 590

        MessageListSchema(int colCount, int msgIdCol, int senderCol, int textCol, int threadIdCol,
                          int renderTypeCol, int openUnsentCol, int tamUnsentCol,
                          int ephemeralFlagCol, int ephemeralTypeCol, int ephemeralStateCol,
                          int unsentTsCol, int stickerMetaCol) {
            this.colCount = colCount;
            this.msgIdCol = msgIdCol;
            this.senderCol = senderCol;
            this.textCol = textCol;
            this.threadIdCol = threadIdCol;
            this.renderTypeCol = renderTypeCol;
            this.openUnsentCol = openUnsentCol;
            this.tamUnsentCol = tamUnsentCol;
            this.ephemeralFlagCol = ephemeralFlagCol;
            this.ephemeralTypeCol = ephemeralTypeCol;
            this.ephemeralStateCol = ephemeralStateCol;
            this.unsentTsCol = unsentTsCol;
            this.stickerMetaCol = stickerMetaCol;
        }
    }

    private static final MessageListSchema SCHEMA_590 = new MessageListSchema(
            124, 19, 33, 70, 73, 82, 14, 23, 25, 31, 32, 79, 101);

    // Maps colCount -> MessageListSchema (pre-populated with verified 590 schema; auto-discovers others!)
    private static final Map<Integer, MessageListSchema> schemaByColCount =
            Collections.synchronizedMap(new HashMap<>());
    static {
        schemaByColCount.put(VERIFIED_590_COL_COUNT, SCHEMA_590);
    }

    // Active schema reference for ChildResultSetUtils / getters
    private static volatile MessageListSchema activeSchema = SCHEMA_590;

    // Most recently loaded conversation threadId (used by ChatExporter)
    private static volatile String currentActiveThreadId = null;

    public static String getCurrentActiveThreadId() {
        return currentActiveThreadId;
    }

    public static Context getAppContext() {
        return appContext;
    }

    // Maps JQLResultSet -> (row -> RowOverrides)
    private static final Map<Object, Map<Integer, RowOverrides>> restoredSets =
            Collections.synchronizedMap(new WeakHashMap<>());

    // Maps tombstoneMsgId -> sourceMsgId (for restoring child attachment ResultSets)
    private static final Map<String, String> tombstoneToSource =
            Collections.synchronizedMap(new HashMap<>());

    // LRU cache of child JQLResultSets: (msgId + ":" + childName) -> JQLResultSet
    private static final Map<String, Object> savedChildResultSets =
            Collections.synchronizedMap(new LinkedHashMap<String, Object>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Object> eldest) {
                    return size() > 200;
                }
            });

    // Captured real reaction summary/list JQLResultSet templates for cloning native "🚫" reaction
    private static volatile Object reactionSummaryTemplate = null;
    private static volatile Object reactionListTemplate = null;
    private static volatile int reactionChildCol = -1;

    // Fast in-memory set of all recalled messageIds (preloaded from SQLite on startup)
    private static final java.util.Set<String> recalledMessageIds =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static final ThreadLocal<Boolean> CURRENT_ROW_IS_RECALLED = new ThreadLocal<>();

    private static final class RowOverrides {
        final String sourceMsgId;
        boolean isEphemeralOnly = false;
        final Map<Integer, String> strOverrides = new HashMap<>();
        final Map<Integer, Integer> intOverrides = new HashMap<>();
        final Map<Integer, Boolean> boolOverrides = new HashMap<>();
        final Map<Integer, Boolean> nullLongOverrides = new HashMap<>();
        final Map<Integer, Long> valLongOverrides = new HashMap<>();

        RowOverrides(String sourceMsgId) {
            this.sourceMsgId = sourceMsgId;
        }

        String toJson() {
            try {
                JSONObject root = new JSONObject();
                if (sourceMsgId != null) root.put("src", sourceMsgId);
                JSONObject s = new JSONObject();
                for (Map.Entry<Integer, String> e : strOverrides.entrySet()) s.put(String.valueOf(e.getKey()), e.getValue());
                JSONObject i = new JSONObject();
                for (Map.Entry<Integer, Integer> e : intOverrides.entrySet()) i.put(String.valueOf(e.getKey()), e.getValue());
                JSONObject b = new JSONObject();
                for (Map.Entry<Integer, Boolean> e : boolOverrides.entrySet()) b.put(String.valueOf(e.getKey()), e.getValue());
                JSONObject l = new JSONObject();
                for (Integer col : nullLongOverrides.keySet()) l.put(String.valueOf(col), 1);
                JSONObject vl = new JSONObject();
                for (Map.Entry<Integer, Long> e : valLongOverrides.entrySet()) vl.put(String.valueOf(e.getKey()), e.getValue());
                root.put("s", s);
                root.put("i", i);
                root.put("b", b);
                root.put("l", l);
                root.put("vl", vl);
                return root.toString();
            } catch (Throwable t) {
                return "{}";
            }
        }

        static RowOverrides fromJson(String json) {
            String src = null;
            if (json != null && !json.isEmpty()) {
                try {
                    src = new JSONObject(json).optString("src", null);
                } catch (Throwable ignored) {
                }
            }
            RowOverrides o = new RowOverrides(src);
            if (json == null || json.isEmpty()) return o;
            try {
                JSONObject root = new JSONObject(json);
                JSONObject s = root.optJSONObject("s");
                if (s != null) {
                    Iterator<String> it = s.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        o.strOverrides.put(Integer.parseInt(k), s.optString(k));
                    }
                }
                JSONObject i = root.optJSONObject("i");
                if (i != null) {
                    Iterator<String> it = i.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        int col = Integer.parseInt(k);
                        int val = i.optInt(k);
                        // Never restore col 10 (send_status) to 0 (SENDING/spinner); upgrade to 3 (SENT)!
                        if (col == 10 && val == 0) val = 3;
                        o.intOverrides.put(col, val);
                    }
                }
                JSONObject b = root.optJSONObject("b");
                if (b != null) {
                    Iterator<String> it = b.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        o.boolOverrides.put(Integer.parseInt(k), b.optBoolean(k));
                    }
                }
                JSONObject l = root.optJSONObject("l");
                if (l != null) {
                    Iterator<String> it = l.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        o.nullLongOverrides.put(Integer.parseInt(k), Boolean.TRUE);
                    }
                }
                JSONObject vl = root.optJSONObject("vl");
                if (vl != null) {
                    Iterator<String> it = vl.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        o.valLongOverrides.put(Integer.parseInt(k), vl.optLong(k));
                    }
                }
            } catch (Throwable ignored) {
            }
            return o;
        }
    }

    public static void setAppContext(Context ctx) {
        if (ctx != null && appContext == null) {
            appContext = ctx.getApplicationContext();
            MessageDatabaseHelper db = MessageDatabaseHelper.getInstance(appContext);
            if (db != null) {
                db.cleanupFalsePositiveRecalls();
                recalledMessageIds.addAll(db.getAllRecalledIds());
            }
        }
    }

    public static List<MessageDatabaseHelper.SavedMessage> getRecalledMessages(int limit) {
        MessageDatabaseHelper db = MessageDatabaseHelper.getInstance(appContext);
        if (db == null) return Collections.emptyList();
        return db.getRecalledMessages(limit);
    }

    private static volatile long lastSeenOldestMsgTs = Long.MAX_VALUE;
    private static volatile String lastSeenOldestMsgId = "";

    public static void resetScrollProgressTracker() {
        lastSeenOldestMsgTs = Long.MAX_VALUE;
        lastSeenOldestMsgId = "";
    }

    public static long getLastSeenOldestMsgTs() {
        return lastSeenOldestMsgTs;
    }

    public static String getLastSeenOldestMsgId() {
        return lastSeenOldestMsgId;
    }

    public static int getTotalSavedCount() {
        MessageDatabaseHelper db = MessageDatabaseHelper.getInstance(appContext);
        return db != null ? db.getTotalMessageCount() : 0;
    }

    public static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        ClassLoader cl = lpparam.classLoader;

        try {
            XposedHelpers.findAndHookMethod(Application.class, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    setAppContext((Application) param.thisObject);
                    ModuleConfig.syncFromProvider(appContext);
                }
            });
        } catch (Throwable ignored) {
        }

        // 1. Hook JQLResultSet.<init> + getters + getManualChildResultSet
        try {
            Class<?> jqlCls = XposedHelpers.findClass("com.facebook.msys.mci.JQLResultSet", cl);

            XposedBridge.hookAllConstructors(jqlCls, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object rs = param.thisObject;
                    if (rs != null) {
                        processJqlResultSet(rs);
                    }
                }
            });

            XposedHelpers.findAndHookMethod(jqlCls, "getString", int.class, int.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!ModuleConfig.antiRecallEnabled) return;
                    Map<Integer, RowOverrides> rowMap = restoredSets.get(param.thisObject);
                    if (rowMap == null) return;
                    RowOverrides ov = rowMap.get((Integer) param.args[0]);
                    if (ov != null) {
                        CURRENT_ROW_IS_RECALLED.set(Boolean.TRUE);
                        int col = (Integer) param.args[1];
                        if (ov.strOverrides.containsKey(col)) {
                            String val = ov.strOverrides.get(col);
                            // If this is the fallback media label, hide it when the live media attachment is cached
                            if (col == activeSchema.textCol && "[已防撤回：圖片/影片/語音/貼圖]".equals(val) && hasCachedAttachment(ov.sourceMsgId)) {
                                param.setResult(null);
                            } else {
                                param.setResult(val);
                            }
                        }
                    } else {
                        CURRENT_ROW_IS_RECALLED.remove();
                    }
                }
            });

            XposedHelpers.findAndHookMethod(jqlCls, "getInteger", int.class, int.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!ModuleConfig.antiRecallEnabled) return;
                    Map<Integer, RowOverrides> rowMap = restoredSets.get(param.thisObject);
                    if (rowMap == null) return;
                    RowOverrides ov = rowMap.get((Integer) param.args[0]);
                    if (ov != null) {
                        Integer val = ov.intOverrides.get((Integer) param.args[1]);
                        if (val != null) param.setResult(val);
                    }
                }
            });

            XposedHelpers.findAndHookMethod(jqlCls, "getNullableInteger", int.class, int.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!ModuleConfig.antiRecallEnabled) return;
                    Map<Integer, RowOverrides> rowMap = restoredSets.get(param.thisObject);
                    if (rowMap == null) return;
                    RowOverrides ov = rowMap.get((Integer) param.args[0]);
                    if (ov != null) {
                        Integer val = ov.intOverrides.get((Integer) param.args[1]);
                        if (val != null) param.setResult(val);
                    }
                }
            });

            XposedHelpers.findAndHookMethod(jqlCls, "getBoolean", int.class, int.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!ModuleConfig.antiRecallEnabled) return;
                    Map<Integer, RowOverrides> rowMap = restoredSets.get(param.thisObject);
                    if (rowMap == null) return;
                    RowOverrides ov = rowMap.get((Integer) param.args[0]);
                    if (ov != null) {
                        Boolean val = ov.boolOverrides.get((Integer) param.args[1]);
                        if (val != null) param.setResult(val);
                    }
                }
            });

            XposedHelpers.findAndHookMethod(jqlCls, "getNullableBoolean", int.class, int.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!ModuleConfig.antiRecallEnabled) return;
                    Map<Integer, RowOverrides> rowMap = restoredSets.get(param.thisObject);
                    if (rowMap == null) return;
                    RowOverrides ov = rowMap.get((Integer) param.args[0]);
                    if (ov != null) {
                        Boolean val = ov.boolOverrides.get((Integer) param.args[1]);
                        if (val != null) param.setResult(val);
                    }
                }
            });

            XposedHelpers.findAndHookMethod(jqlCls, "getNullableLong", int.class, int.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!ModuleConfig.antiRecallEnabled) return;
                    Map<Integer, RowOverrides> rowMap = restoredSets.get(param.thisObject);
                    if (rowMap == null) return;
                    RowOverrides ov = rowMap.get((Integer) param.args[0]);
                    if (ov == null) return;
                    int col = (Integer) param.args[1];
                    if (ov.valLongOverrides.containsKey(col)) {
                        param.setResult(ov.valLongOverrides.get(col));
                    } else if (ov.nullLongOverrides.containsKey(col)) {
                        param.setResult(null);
                    }
                }
            });

            XposedHelpers.findAndHookMethod(jqlCls, "getLong", int.class, int.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!ModuleConfig.antiRecallEnabled) return;
                    Map<Integer, RowOverrides> rowMap = restoredSets.get(param.thisObject);
                    if (rowMap == null) return;
                    RowOverrides ov = rowMap.get((Integer) param.args[0]);
                    if (ov == null) return;
                    int col = (Integer) param.args[1];
                    if (ov.valLongOverrides.containsKey(col)) {
                        param.setResult(ov.valLongOverrides.get(col));
                    } else if (ov.nullLongOverrides.containsKey(col)) {
                        param.setResult(0L);
                    }
                }
            });

            // Hook getChildResultSet(int row, int col) — Messenger 590 uses this for BOTH
            // attachments (photo/video/voice/sticker) AND reactions child ResultSets!
            XposedHelpers.findAndHookMethod(jqlCls, "getChildResultSet", int.class, int.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!ModuleConfig.antiRecallEnabled) return;
                    Object rs = param.thisObject;
                    short colCount = XposedHelpers.getShortField(rs, "mColumnCount");
                    MessageListSchema sch = schemaByColCount.get((int) colCount);
                    if (sch == null) return;

                    int row = (Integer) param.args[0];
                    int col = (Integer) param.args[1];
                    Object child = param.getResult();

                    String msgId = safeGetString(rs, row, sch.msgIdCol);
                    if (msgId != null && child != null && isNonEmptyResultSet(child)) {
                        String key = msgId + ":col:" + col;
                        savedChildResultSets.put(key, child);
                        persistJqlResultSetToDisk(key, child);
                        // Detect reaction child ResultSet (small colCount, typically < 15, containing emoji)
                        try {
                            short cCols = XposedHelpers.getShortField(child, "mColumnCount");
                            if (cCols > 0 && cCols < 20 && reactionSummaryTemplate == null) {
                                reactionSummaryTemplate = child;
                                reactionChildCol = col;
                                XposedBridge.log(MainHook.TAG + "Captured reaction child template at col=" + col + " (cols=" + cCols + ")");
                            }
                        } catch (Throwable ignored) {
                        }
                    }

                    Map<Integer, RowOverrides> rowMap = restoredSets.get(rs);
                    if (rowMap == null) return;
                    RowOverrides ov = rowMap.get(row);
                    if (ov == null) return;

                    CURRENT_ROW_IS_RECALLED.set(Boolean.TRUE);

                    if (child == null || !isNonEmptyResultSet(child)) {
                        // 1) Restore saved attachment child ResultSet (memory first, then disk!)
                        String srcId = ov.sourceMsgId != null ? ov.sourceMsgId : tombstoneToSource.get(msgId);
                        if (srcId != null) {
                            String key = srcId + ":col:" + col;
                            Object savedChild = savedChildResultSets.get(key);
                            if (savedChild == null) {
                                savedChild = loadJqlResultSetFromDisk(cl, key);
                                if (savedChild != null) {
                                    savedChildResultSets.put(key, savedChild);
                                }
                            }
                            if (savedChild != null) {
                                param.setResult(savedChild);
                                return;
                            }
                        }
                        // 2) Inject native reaction template on reaction child column so MessageReactionsCount builds "🚫"
                        if (col == reactionChildCol && reactionSummaryTemplate != null) {
                            param.setResult(reactionSummaryTemplate);
                        }
                    }
                }
            });

            // Hook getManualChildResultSet(int row, String name) for:
            //   1) Caching & restoring media/sticker/voice/photo/video attachment child ResultSets
            //   2) Capturing reaction templates & injecting native "🚫" reaction on recalled rows
            XposedHelpers.findAndHookMethod(jqlCls, "getManualChildResultSet", int.class, String.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!ModuleConfig.antiRecallEnabled) return;
                    Object rs = param.thisObject;
                    int row = (Integer) param.args[0];
                    String name = (String) param.args[1];
                    Object child = param.getResult();

                    // Capture reaction templates whenever any message has reactions
                    if (child != null && isNonEmptyResultSet(child)) {
                        if ("orca_temp_message_reactions_summary".equals(name) && reactionSummaryTemplate == null) {
                            reactionSummaryTemplate = child;
                        } else if ("orca_temp_message_reaction_list".equals(name) && reactionListTemplate == null) {
                            reactionListTemplate = child;
                        }
                    }

                    short colCount = XposedHelpers.getShortField(rs, "mColumnCount");
                    MessageListSchema sch = schemaByColCount.get((int) colCount);
                    if (sch == null) return;

                    String msgId = safeGetString(rs, row, sch.msgIdCol);
                    if (msgId != null && child != null && isNonEmptyResultSet(child)) {
                        if (name != null && name.contains("attachment")) {
                            savedChildResultSets.put(msgId + ":" + name, child);
                        }
                    }

                    // Check if this row is a recalled message
                    Map<Integer, RowOverrides> rowMap = restoredSets.get(rs);
                    if (rowMap == null) return;
                    RowOverrides ov = rowMap.get(row);
                    if (ov == null) return;

                    CURRENT_ROW_IS_RECALLED.set(Boolean.TRUE);

                    // Restore media/sticker/voice/photo/video attachment child ResultSet
                    if (name != null && name.contains("attachment") && (child == null || !isNonEmptyResultSet(child))) {
                        String srcId = ov.sourceMsgId != null ? ov.sourceMsgId : tombstoneToSource.get(msgId);
                        if (srcId != null) {
                            Object savedChild = savedChildResultSets.get(srcId + ":" + name);
                            if (savedChild != null) {
                                param.setResult(savedChild);
                            }
                        }
                    }

                    // Inject native "🚫" reaction if this recalled row has 0 reactions
                    if ("orca_temp_message_reactions_summary".equals(name)
                            && (child == null || !isNonEmptyResultSet(child))
                            && reactionSummaryTemplate != null) {
                        param.setResult(reactionSummaryTemplate);
                    } else if ("orca_temp_message_reaction_list".equals(name)
                            && (child == null || !isNonEmptyResultSet(child))
                            && reactionListTemplate != null) {
                        param.setResult(reactionListTemplate);
                    }
                }
            });

            XposedBridge.log(MainHook.TAG + "Hooked JQLResultSet v5 (all media types + native 🚫)");
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "Failed to hook JQLResultSet: " + t);
        }

        // 2. Hook reaction binder (auto-resolved by DexResolver, e.g. X.7fm.A04)
        //    Dynamically locates MessageReactionsCount & MessageReactions fields by type!
        try {
            Class<?> clsBinder = XposedHelpers.findClass(DexResolver.reactionBinderClass, cl);
            Class<?> mrcCls = XposedHelpers.findClass(
                    "com.facebook.xapp.messaging.reactions.multi.model.MessageReactionsCount", cl);
            Class<?> mrCls = XposedHelpers.findClass(
                    "com.facebook.messaging.model.messages.MessageReactions", cl);
            XposedBridge.hookAllMethods(clsBinder, DexResolver.reactionBinderMethod, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!ModuleConfig.antiRecallEnabled) return;
                    if (param.args == null || param.args.length < 3) return;
                    Object lastArg = param.args[param.args.length - 1];
                    if (!(lastArg instanceof Integer)) return;
                    int rowIndex = (Integer) lastArg;

                    // Locate the OrcaTempMessageList wrapper & MessageBuilder dynamically from args
                    boolean isRecalledRow = false;
                    Object msgBuilder = null;
                    for (int i = 0; i < param.args.length - 1; i++) {
                        Object arg = param.args[i];
                        if (arg == null) continue;
                        if (!isRecalledRow) {
                            Object parentRs = extractJqlResultSet(arg);
                            Map<Integer, RowOverrides> rowMap = (parentRs != null) ? restoredSets.get(parentRs) : null;
                            RowOverrides ov = (rowMap != null) ? rowMap.get(rowIndex) : null;
                            if (ov != null && !ov.isEphemeralOnly) {
                                isRecalledRow = true;
                            }
                        }
                        if (msgBuilder == null && hasFieldOfType(arg.getClass(), mrcCls)) {
                            msgBuilder = arg;
                        }
                    }
                    if (!isRecalledRow || msgBuilder == null) return;

                    try {
                        java.lang.reflect.Field fCount = findFieldOfType(msgBuilder.getClass(), mrcCls);
                        if (fCount != null) {
                            Object bannedCount = buildNativeBannedReactionsCount(cl, fCount.get(msgBuilder));
                            if (bannedCount != null) fCount.set(msgBuilder, bannedCount);
                        }
                        java.lang.reflect.Field fReact = findFieldOfType(msgBuilder.getClass(), mrCls);
                        if (fReact != null) {
                            Object bannedReactions = buildNativeBannedMessageReactions(cl, fReact.get(msgBuilder));
                            if (bannedReactions != null) fReact.set(msgBuilder, bannedReactions);
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(MainHook.TAG + "ReactionBinder set error: " + t);
                    }
                }
            });
            XposedBridge.log(MainHook.TAG + "Hooked " + DexResolver.reactionBinderClass + "." + DexResolver.reactionBinderMethod);
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "Skip reactionBinder hook: " + t);
        }

        // 2b. Hook ChildResultSetUtils.A00..A05 to persist & restore attachment JQLResultSets across restarts!
        try {
            Class<?> childUtilsCls = XposedHelpers.findClass("com.facebook.messenger.orca.ChildResultSetUtils", cl);
            String[] utilMethods = {"A00", "A01", "A02", "A03", "A04", "A05"};
            for (String mName : utilMethods) {
                XposedBridge.hookAllMethods(childUtilsCls, mName, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!ModuleConfig.antiRecallEnabled) return;
                        if (param.args == null || param.args.length < 2) return;
                        Object parentWrapper = param.args[0];
                        int rowIdx = (param.args[1] instanceof Integer) ? (Integer) param.args[1] : -1;
                        if (parentWrapper == null || rowIdx < 0) return;

                        Object parentRs = extractJqlResultSet(parentWrapper);
                        if (parentRs == null) return;
                        short parentCols = XposedHelpers.getShortField(parentRs, "mColumnCount");
                        MessageListSchema sch = schemaByColCount.get((int) parentCols);
                        if (sch == null) sch = activeSchema;
                        String msgId = safeGetString(parentRs, rowIdx, sch.msgIdCol);
                        if (msgId == null || msgId.isEmpty()) return;

                        Object child = param.getResult();
                        String key = msgId + ":cu_" + mName;

                        // Check FIRST if this row is a recalled message!
                        // (In Open/Group chats, recalled media rows may still have a non-empty tombstone A01!)
                        Map<Integer, RowOverrides> rowMap = restoredSets.get(parentRs);
                        RowOverrides ov = (rowMap != null) ? rowMap.get(rowIdx) : null;
                        if (ov != null) {
                            // Ephemeral / View-Once photo converted to permanent photo:
                            // persist its attachment while present, and restore from disk if expired!
                            if (ov.isEphemeralOnly) {
                                if (DexResolver.childAttachMethod.equals(mName) || "A00".equals(mName)) {
                                    if (child != null) {
                                        Object innerJql = extractJqlResultSet(child);
                                        if (innerJql != null && isNonEmptyResultSet(innerJql)) {
                                            savedChildResultSets.put(key, child);
                                            persistWrappedJqlToDisk(key, innerJql, child.getClass().getName());
                                            return;
                                        }
                                    }
                                    // Expired/cleared on server -> restore from disk!
                                    Object saved = savedChildResultSets.get(key);
                                    if (saved == null) {
                                        saved = loadWrappedJqlFromDisk(cl, key);
                                        if (saved != null) savedChildResultSets.put(key, saved);
                                    }
                                    if (saved != null) {
                                        param.setResult(saved);
                                        XposedBridge.log(MainHook.TAG + "Restored expired view-once photo: " + key);
                                    }
                                }
                                return;
                            }

                            // For auto-resolved reaction child method (590: A03), inject native "🚫" wrapper!
                            if (DexResolver.childReactionMethod.equals(mName)
                                    && (child == null || !isNonEmptyResultSet(extractJqlResultSet(child)))) {
                                Object bannedX7Fl = loadBannedReactionWrapper(cl);
                                if (bannedX7Fl != null) {
                                    param.setResult(bannedX7Fl);
                                    XposedBridge.log(MainHook.TAG + "Injected native 🚫 via ChildResultSetUtils." + mName + " for " + msgId);
                                    return;
                                }
                            }

                            // For auto-resolved attachment child method (590: A01/A00), restore or strip fake tombstone!
                            if (DexResolver.childAttachMethod.equals(mName) || "A00".equals(mName)) {
                                String srcId = ov.sourceMsgId != null ? ov.sourceMsgId : tombstoneToSource.get(msgId);
                                if (srcId != null) {
                                    String srcKey = srcId + ":cu_" + mName;
                                    Object saved = savedChildResultSets.get(srcKey);
                                    if (saved == null) {
                                        saved = loadWrappedJqlFromDisk(cl, srcKey);
                                        if (saved != null) savedChildResultSets.put(srcKey, saved);
                                    }
                                    if (saved != null) {
                                        param.setResult(saved);
                                        XposedBridge.log(MainHook.TAG + "Restored media child " + srcKey + " for " + msgId);
                                        return;
                                    }
                                }
                                // Plain text message had NO attachment before recall -> strip Messenger's fake
                                // "已刪除訊息" attachment so text messages don't show an extra deleted line!
                                param.setResult(null);
                                return;
                            }
                            return;
                        }

                        // Normal (non-recalled) row: cache & persist child ResultSet
                        if (child != null) {
                            Object innerJql = extractJqlResultSet(child);
                            if (innerJql != null && isNonEmptyResultSet(innerJql)) {
                                savedChildResultSets.put(key, child);
                                persistWrappedJqlToDisk(key, innerJql, child.getClass().getName());
                                if (DexResolver.childReactionMethod.equals(mName)) {
                                    saveBannedReactionTemplateIfMissing(innerJql, child.getClass().getName());
                                }
                            }
                        }
                    }
                });
            }
            XposedBridge.log(MainHook.TAG + "Hooked ChildResultSetUtils.A00..A05 for persistent media restore");
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "Skip ChildResultSetUtils hook: " + t);
        }

        try {
            Class<?> vjqCls = XposedHelpers.findClass("X.VJQ", cl);
            XposedBridge.hookAllMethods(vjqCls, "CYM", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!ModuleConfig.antiRecallEnabled) return;
                    if (param.args == null || param.args.length < 8) return;
                    int rowIndex = (Integer) param.args[7];

                    // Check if any argument wraps a JQLResultSet in restoredSets for this rowIndex
                    boolean isRecalledRow = Boolean.TRUE.equals(CURRENT_ROW_IS_RECALLED.get());
                    if (!isRecalledRow) {
                        for (int i = 0; i < 7; i++) {
                            Object arg = param.args[i];
                            if (arg == null) continue;
                            if (isRowInRestoredWrapper(arg, rowIndex)) {
                                isRecalledRow = true;
                                break;
                            }
                        }
                    }
                    if (!isRecalledRow) return;

                    Object existingMrc = param.getResult();
                    Object bannedMrc = buildNativeBannedReactionsCount(cl, existingMrc);
                    if (bannedMrc != null) {
                        param.setResult(bannedMrc);
                    }
                }
            });
            XposedBridge.log(MainHook.TAG + "Hooked X.VJQ.CYM for native 🚫 reaction pill");
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "Skip X.VJQ.CYM hook: " + t);
        }

        // 3b. Block sendVisualMessageOpened (TAM/E2EE) & UpdateEphemeralMediaStateRemoteDataSource (Open)
        //     so viewing a view-once photo NEVER marks it as "已查看" or expires it!
        try {
            Class<?> visualCls = XposedHelpers.findClass(DexResolver.visualMsgOpenedClass, cl);
            XposedBridge.hookAllMethods(visualCls, DexResolver.visualMsgOpenedMethod, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (ModuleConfig.saveEphemeralEnabled) {
                        param.setResult(null);
                        XposedBridge.log(MainHook.TAG + "Blocked sendVisualMessageOpened (view-once photo preserved!)");
                    }
                }
            });
            XposedBridge.log(MainHook.TAG + "Hooked " + DexResolver.visualMsgOpenedClass + "." + DexResolver.visualMsgOpenedMethod);
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "Skip visualMsgOpened hook: " + t);
        }

        try {
            Class<?> remoteEphCls = XposedHelpers.findClass(
                    "com.facebook.xapp.messaging.composer.broadcast.sdk.sender.viewonce.repo.remote.UpdateEphemeralMediaStateRemoteDataSource", cl);
            XposedBridge.hookAllMethods(remoteEphCls, "A00", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (ModuleConfig.saveEphemeralEnabled) {
                        param.setResult(null);
                        XposedBridge.log(MainHook.TAG + "Blocked UpdateEphemeralMediaStateRemoteDataSource.A00");
                    }
                }
            });
        } catch (Throwable ignored) {
        }

        // 4. Block notification unsend retraction
        try {
            XposedHelpers.findAndHookMethod(
                    "com.facebook.messenger.notification.engine.MSGOpenPathRenderedNotification",
                    cl,
                    "getIsUnsent",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (ModuleConfig.antiRecallEnabled && Boolean.TRUE.equals(param.getResult())) {
                                param.setResult(Boolean.FALSE);
                            }
                        }
                    });
        } catch (Throwable ignored) {
        }
    }

    private static void processJqlResultSet(Object rs) {
        MessageDatabaseHelper db = MessageDatabaseHelper.getInstance(appContext);
        if (db == null) return;

        try {
            int rowCount = XposedHelpers.getIntField(rs, "mRowCount");
            short colCount = XposedHelpers.getShortField(rs, "mColumnCount");
            if (rowCount <= 0 || colCount < 90 || colCount > 210) return;

            MessageListSchema sch = schemaByColCount.get((int) colCount);
            if (sch == null) {
                sch = autoDiscoverMessageListSchema(rs, rowCount, colCount);
                if (sch == null) return;
                schemaByColCount.put((int) colCount, sch);
                XposedBridge.log(MainHook.TAG + "Auto-discovered OrcaTempMessageList schema for colCount="
                        + colCount + " (msgId=" + sch.msgIdCol + ", sender=" + sch.senderCol
                        + ", text=" + sch.textCol + ", threadId=" + sch.threadIdCol + ")");
            }
            activeSchema = sch;

            Map<Integer, RowOverrides> rowRestores = null;

            for (int r = 0; r < rowCount; r++) {
                String msgId = safeGetString(rs, r, sch.msgIdCol);
                if (msgId == null || msgId.isEmpty()) continue;

                String sender = (sch.senderCol >= 0) ? safeGetString(rs, r, sch.senderCol) : "";
                String text = (sch.textCol >= 0) ? safeGetString(rs, r, sch.textCol) : null;
                String threadId = (sch.threadIdCol >= 0) ? safeGetString(rs, r, sch.threadIdCol) : "";
                if (threadId != null && !threadId.isEmpty()) {
                    currentActiveThreadId = threadId;
                }
                Long realTsObj = (colCount == VERIFIED_590_COL_COUNT) ? safeGetNullableLong(rs, r, 74) : null;
                long realMsgTs = (realTsObj != null && realTsObj > 1_000_000_000_000L) ? realTsObj : 0L;
                if (realMsgTs > 0 && realMsgTs < lastSeenOldestMsgTs) {
                    lastSeenOldestMsgTs = realMsgTs;
                    lastSeenOldestMsgId = msgId;
                } else if (lastSeenOldestMsgId.isEmpty() && r == 0) {
                    lastSeenOldestMsgId = msgId;
                }

                MessageDatabaseHelper.SavedMessage existing = db.getMessage(msgId);

                // Case A: Already a mapped recalled tombstone -> restore immediately
                if (existing != null && existing.isRecalled && existing.overridesJson != null && !existing.overridesJson.isEmpty()) {
                    if (ModuleConfig.antiRecallEnabled) {
                        if (rowRestores == null) rowRestores = new HashMap<>();
                        rowRestores.put(r, RowOverrides.fromJson(existing.overridesJson));
                    }
                    continue;
                }

                // Case B: Recalled tombstone row (matches EITHER tombstone placeholder text
                // OR col 23 isUnsent == true, so it works regardless of language or null text!)
                Integer renderType = (sch.renderTypeCol >= 0) ? safeGetInt(rs, r, sch.renderTypeCol) : null;
                Boolean isUnsentFlag = (sch.tamUnsentCol >= 0) ? safeGetBool(rs, r, sch.tamUnsentCol) : null;
                if (isUnsentPlaceholder(text) || Boolean.TRUE.equals(isUnsentFlag)) {
                    MessageDatabaseHelper.SavedMessage source = (existing != null && !existing.isRecalled)
                            ? existing
                            : findMatchingSourceForTombstone(db, msgId, threadId);
                    if (source != null) {
                        String displayText = (source.text != null && !source.text.isEmpty()) ? source.text : "";
                        RowOverrides ov = buildRestoreOverridesFromSnapshot(
                                rs, r, colCount, sch, source.messageId, source.snapshot, displayText);
                        tombstoneToSource.put(msgId, source.messageId);
                        recalledMessageIds.add(msgId);
                        recalledMessageIds.add(source.messageId);
                        if (!source.messageId.equals(msgId)) {
                            db.markSourceRecalled(source.messageId);
                        }
                        db.saveTombstoneMapping(msgId, threadId, sender,
                                displayText.isEmpty() ? "[貼圖/圖片/語音/影片]" : displayText,
                                ov.toJson());
                        XposedBridge.log(MainHook.TAG + "RESCUED RECALL: " + msgId + " <- " + source.messageId);
                        if (ModuleConfig.antiRecallEnabled) {
                            if (rowRestores == null) rowRestores = new HashMap<>();
                            rowRestores.put(r, ov);
                        }
                    }
                    continue;
                }

                // Case C: Normal user message (skip ONLY renderType == 1 admin/system notices)
                if (existing == null && (renderType == null || renderType != 1) && !Boolean.TRUE.equals(isUnsentFlag)) {
                    String snap = buildRowSnapshot(rs, r, colCount, sch);
                    String saveText = (text != null && !text.isEmpty()) ? text : "[媒體/貼圖/語音]";
                    db.insertNormalIfAbsent(msgId, threadId, sender, saveText, snap, realMsgTs);
                } else if (existing != null && !existing.isRecalled && realMsgTs > 0
                        && (renderType == null || renderType != 1) && !Boolean.TRUE.equals(isUnsentFlag)) {
                    // Backfill real msg_timestamp for existing rows if missing
                    db.insertNormalIfAbsent(msgId, threadId, sender, existing.text, existing.snapshot, realMsgTs);
                }
                if (existing != null && !existing.isRecalled
                        && isInPlaceRecalled(rs, r, colCount, sch, existing, text, renderType, isUnsentFlag)) {
                    String displayText = (existing.text != null && !existing.text.equals("[媒體/貼圖/語音]")) ? existing.text : "";
                    RowOverrides ov = buildRestoreOverridesFromSnapshot(
                            rs, r, colCount, sch, msgId, existing.snapshot, displayText);
                    tombstoneToSource.put(msgId, msgId);
                    recalledMessageIds.add(msgId);
                    db.saveTombstoneMapping(msgId, threadId, sender, existing.text, ov.toJson());
                    XposedBridge.log(MainHook.TAG + "RESCUED GROUP/OPEN IN-PLACE: " + msgId + " ov=" + ov.toJson());
                    if (ModuleConfig.antiRecallEnabled) {
                        if (rowRestores == null) rowRestores = new HashMap<>();
                        rowRestores.put(r, ov);
                    }
                    continue;
                }

                // Case E: View-Once / Ephemeral Photo (限時相片)
                if (ModuleConfig.saveEphemeralEnabled && sch.ephemeralStateCol >= 0) {
                    Integer ephType = (sch.ephemeralTypeCol >= 0) ? safeGetInt(rs, r, sch.ephemeralTypeCol) : null;
                    Boolean isEph = (sch.ephemeralFlagCol >= 0) ? safeGetBool(rs, r, sch.ephemeralFlagCol) : null;
                    if ((renderType != null && renderType == 8)
                            || (ephType != null && ephType > 0)
                            || Boolean.TRUE.equals(isEph)) {
                        RowOverrides ephOv = new RowOverrides(msgId);
                        ephOv.isEphemeralOnly = true;
                        ephOv.intOverrides.put(sch.ephemeralStateCol, 9);
                        if (rowRestores == null) rowRestores = new HashMap<>();
                        rowRestores.put(r, ephOv);
                    }
                }
            }

            if (rowRestores != null && !rowRestores.isEmpty()) {
                restoredSets.put(rs, rowRestores);
            }
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "processJqlResultSet error: " + t);
        }
    }

    /**
     * Dynamically discovers OrcaTempMessageList column indices if a future Messenger version
     * adds/removes columns (colCount != 124). Never affects the verified 590 (colCount == 124) fast path.
     */
    private static MessageListSchema autoDiscoverMessageListSchema(Object rs, int rowCount, int colCount) {
        int scanRows = Math.min(rowCount, 12);
        int msgIdCol = -1;
        int mediaUrlCol = -1;
        int transportTagCol = -1;
        int stickerMetaCol = -1;

        for (int r = 0; r < scanRows; r++) {
            for (int c = 0; c < colCount; c++) {
                String s = safeGetString(rs, r, c);
                if (s == null || s.isEmpty()) continue;
                if (msgIdCol == -1 && (s.startsWith("mid.") || s.startsWith("m_"))) {
                    msgIdCol = c;
                } else if (mediaUrlCol == -1 && s.startsWith("/messaging/lightspeed/media_fallback/")) {
                    mediaUrlCol = c;
                } else if (transportTagCol == -1 && (s.startsWith("AdvancedCrypto##") || (s.startsWith("##") && s.endsWith("###")))) {
                    transportTagCol = c;
                } else if (stickerMetaCol == -1 && s.startsWith("{")
                        && (s.contains("\"sticker\"") || s.contains("\"contextual_menu_actions\"") || s.contains("\"ai_bot_summon_metadata\""))) {
                    stickerMetaCol = c;
                }
            }
        }

        // Confirm this is actually OrcaTempMessageList (must have transportTag or mediaUrl + msgId)
        if (msgIdCol == -1 && transportTagCol != -1) {
            // TAM/E2EE fallback: find adjacent identical numeric ID columns (like col 19 & col 20)
            for (int c = 5; c < Math.min(40, colCount - 1); c++) {
                String a = safeGetString(rs, 0, c);
                String b = safeGetString(rs, 0, c + 1);
                if (a != null && a.equals(b) && a.matches("\\d{6,15}")) {
                    msgIdCol = c;
                    break;
                }
            }
        }
        if (msgIdCol == -1 || (mediaUrlCol == -1 && transportTagCol == -1)) {
            return null;
        }

        // Sender name is typically 2-4 columns before mediaUrlCol (non-URL, non-numeric)
        int senderCol = -1;
        if (mediaUrlCol > 3) {
            for (int c = mediaUrlCol - 1; c >= Math.max(0, mediaUrlCol - 5); c--) {
                String s = safeGetString(rs, 0, c);
                if (s != null && !s.isEmpty() && !s.matches("\\d+") && !s.startsWith("/") && !s.startsWith("http")) {
                    senderCol = c;
                    break;
                }
            }
        }

        // ThreadId is a numeric string column that stays identical across rows
        int threadIdCol = -1;
        if (scanRows >= 2) {
            for (int c = Math.max(0, msgIdCol + 1); c < colCount; c++) {
                if (c == msgIdCol || c == senderCol || c == mediaUrlCol || c == transportTagCol) continue;
                String s0 = safeGetString(rs, 0, c);
                if (s0 != null && s0.matches("\\d{7,20}")) {
                    boolean allSame = true;
                    for (int r = 1; r < scanRows; r++) {
                        if (!s0.equals(safeGetString(rs, r, c))) {
                            allSame = false;
                            break;
                        }
                    }
                    if (allSame) {
                        threadIdCol = c;
                        break;
                    }
                }
            }
        }

        // Message text is a non-URL, non-JSON, non-numeric string column after senderCol
        int textCol = -1;
        int startTextScan = (mediaUrlCol > 0) ? mediaUrlCol + 2 : msgIdCol + 2;
        for (int c = startTextScan; c < colCount; c++) {
            if (c == threadIdCol || c == transportTagCol || c == stickerMetaCol) continue;
            int nonEmptyCount = 0;
            boolean looksLikeText = false;
            for (int r = 0; r < scanRows; r++) {
                String s = safeGetString(rs, r, c);
                if (s != null && !s.isEmpty() && !s.startsWith("http") && !s.startsWith("/")
                        && !s.startsWith("{") && !s.startsWith("mid.") && !s.startsWith("m_")
                        && !s.startsWith("AdvancedCrypto##") && !s.startsWith("##")) {
                    nonEmptyCount++;
                    if (s.length() <= 2000) looksLikeText = true;
                }
            }
            if (looksLikeText && nonEmptyCount > 0) {
                textCol = c;
                break;
            }
        }

        return new MessageListSchema(colCount, msgIdCol, senderCol, textCol, threadIdCol,
                -1, -1, -1, -1, -1, -1, -1, stickerMetaCol);
    }

    private static boolean isInPlaceRecalled(Object rs, int row, int colCount,
                                             MessageListSchema sch,
                                             MessageDatabaseHelper.SavedMessage existing,
                                             String curText, Integer curRenderType, Boolean curUnsent23) {
        if (Boolean.TRUE.equals(curUnsent23)) return true;
        if (sch.openUnsentCol >= 0 && Boolean.TRUE.equals(safeGetBool(rs, row, sch.openUnsentCol))) return true;
        if (sch.unsentTsCol >= 0) {
            Long unsentTs = safeGetNullableLong(rs, row, sch.unsentTsCol);
            if (unsentTs != null && unsentTs > 1_000_000_000_000L) return true;
        }
        if (curRenderType != null && curRenderType == 1) return true;
        try {
            JSONObject root = new JSONObject(existing.snapshot);
            // Adaptive fallback for unknown future colCount: detect false->true bool flip
            if (sch.openUnsentCol == -1) {
                JSONObject bools = root.optJSONObject("b");
                if (bools != null) {
                    Iterator<String> it = bools.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        if (!bools.optBoolean(k) && Boolean.TRUE.equals(safeGetBool(rs, row, Integer.parseInt(k)))) {
                            return true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static MessageDatabaseHelper.SavedMessage findMatchingSourceForTombstone(
            MessageDatabaseHelper db, String tombstoneId, String threadId) {
        try {
            long tid = Long.parseLong(tombstoneId);
            for (long delta = 1; delta <= 10; delta++) {
                MessageDatabaseHelper.SavedMessage cand = db.getMessage(String.valueOf(tid - delta));
                if (cand != null && !cand.isRecalled
                        && (threadId == null || threadId.equals(cand.threadId))) {
                    return cand;
                }
            }
        } catch (NumberFormatException ignored) {
        }
        return null;
    }

    private static String buildRowSnapshot(Object rs, int row, int colCount, MessageListSchema sch) {
        try {
            JSONObject root = new JSONObject();
            JSONObject strs = new JSONObject();
            JSONObject ints = new JSONObject();
            JSONObject bools = new JSONObject();
            JSONObject nullLongs = new JSONObject();
            JSONObject valLongs = new JSONObject();

            for (int c = 0; c < colCount; c++) {
                if (c == sch.msgIdCol || c == sch.senderCol || c == sch.threadIdCol) continue;
                String s = safeGetString(rs, row, c);
                if (s != null && !s.isEmpty() && s.length() <= 2000) {
                    strs.put(String.valueOf(c), s);
                    continue;
                }
                Integer iv = safeGetInt(rs, row, c);
                if (iv != null) {
                    ints.put(String.valueOf(c), iv.intValue());
                    continue;
                }
                Boolean b = safeGetBool(rs, row, c);
                if (b != null) {
                    bools.put(String.valueOf(c), b.booleanValue());
                    continue;
                }
                Long lv = safeGetNullableLong(rs, row, c);
                if (lv != null) {
                    valLongs.put(String.valueOf(c), lv.longValue());
                } else if (isNullableLongNull(rs, row, c)) {
                    nullLongs.put(String.valueOf(c), 0);
                }
            }
            root.put("s", strs);
            root.put("i", ints);
            root.put("b", bools);
            root.put("l", nullLongs);
            root.put("vl", valLongs);
            return root.toString();
        } catch (Throwable t) {
            return "{}";
        }
    }

    private static RowOverrides buildRestoreOverridesFromSnapshot(Object rs, int row, int colCount,
                                                                  MessageListSchema sch,
                                                                  String sourceMsgId,
                                                                  String sourceSnapshotJson,
                                                                  String rescuedText) {
        RowOverrides ov = new RowOverrides(sourceMsgId);
        // For media messages where original text was null, if we have the live child ResultSet
        // keep textCol null so media renders cleanly; if after force-stop the child ResultSet is gone,
        // show a clear fallback label so the rescued media message never vanishes!
        boolean hasText = (rescuedText != null && !rescuedText.isEmpty()
                && !rescuedText.equals("[媒體/貼圖/語音]") && !rescuedText.equals("[貼圖/圖片/語音/影片]"));
        if (sch.textCol >= 0) {
            if (hasText) {
                ov.strOverrides.put(sch.textCol, rescuedText);
            } else {
                ov.strOverrides.put(sch.textCol, "[已防撤回：圖片/影片/語音/貼圖]");
            }
        }

        try {
            JSONObject root = new JSONObject(sourceSnapshotJson);
            JSONObject strs = root.optJSONObject("s");
            if (strs != null) {
                Iterator<String> it = strs.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    int c = Integer.parseInt(k);
                    if (c == sch.textCol) continue;
                    String oldS = strs.optString(k, "");
                    String curS = safeGetString(rs, row, c);
                    if (!oldS.isEmpty() && (curS == null || curS.isEmpty())) {
                        ov.strOverrides.put(c, oldS);
                    }
                }
            }
            JSONObject ints = root.optJSONObject("i");
            if (ints != null) {
                Iterator<String> it = ints.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    int c = Integer.parseInt(k);
                    int oldIv = ints.optInt(k);
                    // Never restore col 10 (send_status) to 0 (SENDING/uploading spinner); use 3 (SENT)!
                    if (c == 10 && oldIv == 0) oldIv = 3;
                    Integer curIv = safeGetInt(rs, row, c);
                    if (curIv != null && curIv.intValue() != oldIv) {
                        ov.intOverrides.put(c, oldIv);
                    }
                }
            }
            JSONObject bools = root.optJSONObject("b");
            if (bools != null) {
                Iterator<String> it = bools.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    int c = Integer.parseInt(k);
                    boolean oldBv = bools.optBoolean(k);
                    Boolean curBv = safeGetBool(rs, row, c);
                    if (!oldBv && Boolean.TRUE.equals(curBv)) {
                        ov.boolOverrides.put(c, Boolean.FALSE);
                    }
                }
            }
            JSONObject nullLongs = root.optJSONObject("l");
            if (nullLongs != null) {
                Iterator<String> it = nullLongs.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    int c = Integer.parseInt(k);
                    Long curLv = safeGetNullableLong(rs, row, c);
                    if (curLv != null && curLv > 1_000_000_000_000L) {
                        ov.nullLongOverrides.put(c, Boolean.TRUE);
                    }
                }
            }
            // Restore any non-null Long column (e.g. sticker_id) that was cleared on recall!
            JSONObject valLongs = root.optJSONObject("vl");
            if (valLongs != null) {
                Iterator<String> it = valLongs.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    int c = Integer.parseInt(k);
                    long oldLv = valLongs.optLong(k);
                    Long curLv = safeGetNullableLong(rs, row, c);
                    if (curLv == null || curLv.longValue() != oldLv) {
                        ov.valLongOverrides.put(c, oldLv);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return ov;
    }

    private static boolean hasFieldOfType(Class<?> cls, Class<?> targetType) {
        return findFieldOfType(cls, targetType) != null;
    }

    private static java.lang.reflect.Field findFieldOfType(Class<?> cls, Class<?> targetType) {
        Class<?> c = cls;
        while (c != null && c != Object.class) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (f.getType() == targetType) {
                    f.setAccessible(true);
                    return f;
                }
            }
            c = c.getSuperclass();
        }
        return null;
    }

    private static boolean hasRecalledMessageIdField(Object obj) {
        if (obj == null || recalledMessageIds.isEmpty()) return false;
        try {
            Class<?> c = obj.getClass();
            while (c != null && c != Object.class) {
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    if (f.getType() == String.class) {
                        f.setAccessible(true);
                        Object v = f.get(obj);
                        if (v instanceof String && recalledMessageIds.contains(v)) {
                            return true;
                        }
                    }
                }
                c = c.getSuperclass();
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static Object extractJqlResultSet(Object wrapper) {
        if (wrapper == null) return null;
        if ("com.facebook.msys.mci.JQLResultSet".equals(wrapper.getClass().getName())) {
            return wrapper;
        }
        try {
            Class<?> c = wrapper.getClass();
            while (c != null && c != Object.class) {
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    if (f.getType().isPrimitive() || f.getType() == String.class) continue;
                    f.setAccessible(true);
                    Object v = f.get(wrapper);
                    if (v != null && "com.facebook.msys.mci.JQLResultSet".equals(v.getClass().getName())) {
                        return v;
                    }
                }
                c = c.getSuperclass();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean hasCachedAttachment(String sourceMsgId) {
        if (sourceMsgId == null) return false;
        String prefix = sourceMsgId + ":";
        synchronized (savedChildResultSets) {
            for (String k : savedChildResultSets.keySet()) {
                if (k.startsWith(prefix)) return true;
            }
        }
        java.io.File f1 = getAttachmentCacheFile(sourceMsgId + ":cu_A01");
        if (f1 != null && f1.exists()) return true;
        java.io.File f0 = getAttachmentCacheFile(sourceMsgId + ":cu_A00");
        return f0 != null && f0.exists();
    }

    private static boolean isRowInRestoredWrapper(Object obj, int rowIndex) {
        return isRowInRestoredWrapperDepth(obj, rowIndex, 2);
    }

    private static boolean isRowInRestoredWrapperDepth(Object obj, int rowIndex, int depth) {
        if (obj == null) return false;
        if (restoredSets.containsKey(obj)) {
            Map<Integer, RowOverrides> m = restoredSets.get(obj);
            return m != null && m.containsKey(rowIndex);
        }
        if (depth <= 0) return false;
        try {
            Class<?> c = obj.getClass();
            while (c != null && c != Object.class) {
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    if (f.getType().isPrimitive() || f.getType() == String.class) continue;
                    f.setAccessible(true);
                    Object val = f.get(obj);
                    if (val != null && isRowInRestoredWrapperDepth(val, rowIndex, depth - 1)) {
                        return true;
                    }
                }
                c = c.getSuperclass();
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static java.io.File getAttachmentCacheFile(String key) {
        if (appContext == null || key == null) return null;
        java.io.File dir = new java.io.File(appContext.getFilesDir(), "ag_attachments");
        if (!dir.exists()) dir.mkdirs();
        String safe = key.replaceAll("[^a-zA-Z0-9._-]", "_");
        return new java.io.File(dir, safe + ".bin");
    }

    /**
     * Instantiates Redex-optimized X.E0Z subclasses (like X.7Fl, X.7Es) that may have 0 declared
     * constructors by trying a 1-arg constructor first and falling back to Unsafe.allocateInstance
     * + setting the inherited mResultSet field. Never returns an unwrapped JQLResultSet.
     */
    private static Object instantiateResultSetWrapper(ClassLoader cl, String wrapperClassName, Object jql) {
        try {
            Class<?> wrapperCls = XposedHelpers.findClass(wrapperClassName, cl);
            for (Constructor<?> c : wrapperCls.getDeclaredConstructors()) {
                Class<?>[] pt = c.getParameterTypes();
                if (pt.length == 1 && pt[0].isAssignableFrom(jql.getClass())) {
                    c.setAccessible(true);
                    return c.newInstance(jql);
                }
            }
            // Redex strips subclass <init> on X.7Fl; allocate via Unsafe and set inherited mResultSet
            Class<?> unsafeCls = Class.forName("sun.misc.Unsafe");
            java.lang.reflect.Field f = unsafeCls.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            Object unsafe = f.get(null);
            Method alloc = unsafeCls.getMethod("allocateInstance", Class.class);
            Object inst = alloc.invoke(unsafe, wrapperCls);
            // Set the inherited CQLResultSet field (obfuscated name on X.E0Z)
            boolean setOk = false;
            Class<?> c = wrapperCls;
            while (c != null && c != Object.class && !setOk) {
                for (java.lang.reflect.Field rf : c.getDeclaredFields()) {
                    if (rf.getType().isAssignableFrom(jql.getClass())) {
                        rf.setAccessible(true);
                        rf.set(inst, jql);
                        setOk = true;
                        break;
                    }
                }
                c = c.getSuperclass();
            }
            return setOk ? inst : null;
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "instantiateResultSetWrapper(" + wrapperClassName + ") error: " + t);
            return null;
        }
    }

    /**
     * Builds a clean 1-row native "🚫" reaction JQLResultSet wrapped in ChildResultSetUtils.<childReactionMethod>'s
     * exact return type (e.g. X.7Fl), so "🚫" works out-of-the-box even on fresh installs or dual-app clones
     * (user 999) before any reaction has ever been seen on disk!
     */
    private static Object synthesizeDefaultBannedReactionWrapper(ClassLoader cl) {
        try {
            Class<?> childUtilsCls = XposedHelpers.findClass("com.facebook.messenger.orca.ChildResultSetUtils", cl);
            String wrapperClassName = null;
            for (Method m : childUtilsCls.getDeclaredMethods()) {
                if (DexResolver.childReactionMethod.equals(m.getName())) {
                    wrapperClassName = m.getReturnType().getName();
                    break;
                }
            }
            if (wrapperClassName == null || wrapperClassName.isEmpty()) return null;

            byte[] colTypes = new byte[]{-126, -123, 5, 1, -123, -123, -126, -126, 5, 5, 5, 2, -124, 2};
            short[] valOff = new short[]{0, 0, 1, 0, 2, 1, 1, 2, 3, 4, 5, 3, 0, 4};
            short[] nullOff = new short[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 2};
            int[] ints = new int[]{0, 0};
            long[] longs = new long[]{0L, 1000000000L, 0L, System.currentTimeMillis(), 0L};
            boolean[] bools = new boolean[]{true};
            boolean[] nulls = new boolean[]{false, true, false};
            Object[] objs = new Object[]{"0", null, "🚫", "防撤回", "", ""};

            Class<?> jqlCls = XposedHelpers.findClass("com.facebook.msys.mci.JQLResultSet", cl);
            Constructor<?> ctor = jqlCls.getDeclaredConstructor(
                    byte[].class, short[].class, short[].class, short[].class,
                    short.class, short.class, short.class, short.class, short.class, short.class, short.class,
                    int.class, int[].class, long[].class, double[].class,
                    boolean[].class, boolean[].class, Object[].class, Map.class);
            ctor.setAccessible(true);
            Object jql = ctor.newInstance(
                    colTypes, valOff, nullOff, null,
                    (short) 14, (short) 2, (short) 5, (short) 0, (short) 1, (short) 3, (short) 6,
                    1, ints, longs, null, bools, nulls, objs, null);
            return instantiateResultSetWrapper(cl, wrapperClassName, jql);
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "synthesizeDefaultBannedReactionWrapper error: " + t);
            return null;
        }
    }

    private static void saveBannedReactionTemplateIfMissing(Object innerJql, String wrapperClassName) {
        try {
            java.io.File f = getAttachmentCacheFile("banned_reaction_a03_template");
            if (f == null || f.exists()) return;
            // Only save if this JQLResultSet contains "🚫" or any short emoji reaction
            Object storage = XposedHelpers.getObjectField(innerJql, "mStorage");
            if (storage == null) return;
            persistWrappedJqlToDisk("banned_reaction_a03_template", innerJql, wrapperClassName);
        } catch (Throwable ignored) {
        }
    }

    private static Object loadBannedReactionWrapper(ClassLoader cl) {
        try {
            java.io.File f = getAttachmentCacheFile("banned_reaction_a03_template");
            if (f == null || !f.exists()) {
                // Fall back to any existing *_cu_A03.bin file in ag_attachments!
                java.io.File dir = (appContext != null) ? new java.io.File(appContext.getFilesDir(), "ag_attachments") : null;
                if (dir != null && dir.exists()) {
                    java.io.File[] files = dir.listFiles();
                    if (files != null) {
                        for (java.io.File cand : files) {
                            if (cand.getName().endsWith("_cu_A03.bin")) {
                                f = cand;
                                break;
                            }
                        }
                    }
                }
            }
            if (f == null || !f.exists()) {
                // No captured reaction template on disk yet (e.g. fresh install or dual-app user 999):
                // synthesize a clean 1-row native "🚫" reaction JQLResultSet wrapped in ChildResultSetUtils.A03's return type!
                return synthesizeDefaultBannedReactionWrapper(cl);
            }

            try (java.io.ObjectInputStream ois = new java.io.ObjectInputStream(new java.io.FileInputStream(f))) {
                String wrapperClassName = ois.readUTF();
                byte[] colTypes = (byte[]) ois.readObject();
                short[] valOff = (short[]) ois.readObject();
                short[] nullOff = (short[]) ois.readObject();
                short[] idCols = (short[]) ois.readObject();
                short colCount = ois.readShort();
                short intCount = ois.readShort();
                short longCount = ois.readShort();
                short dblCount = ois.readShort();
                short boolCount = ois.readShort();
                short nullPrimCount = ois.readShort();
                short objCount = ois.readShort();
                int rowCount = ois.readInt();
                int[] ints = (int[]) ois.readObject();
                long[] longs = (long[]) ois.readObject();
                double[] dbls = (double[]) ois.readObject();
                boolean[] bools = (boolean[]) ois.readObject();
                boolean[] nulls = (boolean[]) ois.readObject();
                Object[] objs = (Object[]) ois.readObject();

                // Replace any short non-ASCII emoji string in objs[] with "🚫"
                if (objs != null) {
                    for (int i = 0; i < objs.length; i++) {
                        if (objs[i] instanceof String) {
                            String s = (String) objs[i];
                            if (s.length() > 0 && s.length() <= 8 && !s.matches("[a-zA-Z0-9._-]+")) {
                                objs[i] = "🚫";
                            }
                        }
                    }
                }

                Class<?> jqlCls = XposedHelpers.findClass("com.facebook.msys.mci.JQLResultSet", cl);
                Constructor<?> ctor = jqlCls.getDeclaredConstructor(
                        byte[].class, short[].class, short[].class, short[].class,
                        short.class, short.class, short.class, short.class, short.class, short.class, short.class,
                        int.class, int[].class, long[].class, double[].class,
                        boolean[].class, boolean[].class, Object[].class, Map.class);
                ctor.setAccessible(true);
                Object jql = ctor.newInstance(
                        colTypes, valOff, nullOff, idCols,
                        colCount, intCount, longCount, dblCount, boolCount, nullPrimCount, objCount,
                        1, ints, longs, dbls, bools, nulls, objs, null);

                if (wrapperClassName != null && !wrapperClassName.isEmpty()) {
                    return instantiateResultSetWrapper(cl, wrapperClassName, jql);
                }
                return null;
            }
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "loadBannedReactionWrapper error: " + t);
            return null;
        }
    }

    // Background executor for locally caching ALL remote media (photos, stickers, voice/audio, videos)
    private static final java.util.concurrent.ExecutorService mediaCacheExecutor =
            java.util.concurrent.Executors.newFixedThreadPool(2);

    private static java.io.File getLocalMediaFileForUrl(String key, String url) {
        if (appContext == null || key == null || url == null) return null;
        java.io.File dir = new java.io.File(appContext.getFilesDir(), "ag_media");
        if (!dir.exists()) dir.mkdirs();
        String safe = key.replaceAll("[^a-zA-Z0-9._-]", "_");
        String hash = Integer.toHexString(url.hashCode());
        return new java.io.File(dir, safe + "_" + hash + ".dat");
    }

    private static boolean isCacheableMediaUrl(String s) {
        if (s == null || !s.startsWith("https://")) return false;
        // Skip small 160x160 profile avatars
        if (s.contains("p160x160") || s.contains("s160x160")) return false;
        return s.contains("fbcdn.net") || s.contains("fbsbx.com")
                || s.contains("scontent") || s.contains("lookaside");
    }

    private static void cacheAllMediaUrlsAsync(final String key, final Object[] objs) {
        if (objs == null || appContext == null) return;
        java.util.Set<String> urls = new java.util.HashSet<>();
        for (Object o : objs) {
            if (o instanceof String) {
                String s = (String) o;
                if (isCacheableMediaUrl(s)) {
                    urls.add(s);
                }
            }
        }
        for (final String urlToFetch : urls) {
            final java.io.File outFile = getLocalMediaFileForUrl(key, urlToFetch);
            if (outFile == null || outFile.exists()) continue;
            mediaCacheExecutor.execute(() -> {
                java.net.HttpURLConnection conn = null;
                try {
                    if (outFile.exists()) return;
                    conn = (java.net.HttpURLConnection) new java.net.URL(urlToFetch).openConnection();
                    conn.setConnectTimeout(6000);
                    conn.setReadTimeout(12000);
                    conn.setRequestMethod("GET");
                    if (conn.getResponseCode() == 200) {
                        int len = conn.getContentLength();
                        if (len > 20 * 1024 * 1024) return; // cap at 20MB per file
                        java.io.File tmp = new java.io.File(outFile.getAbsolutePath() + ".tmp");
                        try (java.io.InputStream is = conn.getInputStream();
                             java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp)) {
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
                    if (conn != null) conn.disconnect();
                }
            });
        }
    }

    private static void persistWrappedJqlToDisk(String key, Object jqlRs, String wrapperClassName) {
        try {
            java.io.File f = getAttachmentCacheFile(key);
            if (f == null || f.exists()) return;
            Object storage = XposedHelpers.getObjectField(jqlRs, "mStorage");
            if (storage == null) return;

            byte[] colTypes = (byte[]) XposedHelpers.getObjectField(jqlRs, "mColumnTypes");
            short[] valOff = (short[]) XposedHelpers.getObjectField(jqlRs, "mColumnValueOffsets");
            short[] nullOff = (short[]) XposedHelpers.getObjectField(jqlRs, "mColumnNullabilityOffsets");
            short[] idCols = (short[]) XposedHelpers.getObjectField(jqlRs, "mIdentityColumns");
            short colCount = XposedHelpers.getShortField(jqlRs, "mColumnCount");
            short intCount = XposedHelpers.getShortField(jqlRs, "mIntCount");
            short longCount = XposedHelpers.getShortField(jqlRs, "mLongCount");
            short dblCount = XposedHelpers.getShortField(jqlRs, "mDoubleCount");
            short boolCount = XposedHelpers.getShortField(jqlRs, "mBoolCount");
            short nullPrimCount = XposedHelpers.getShortField(jqlRs, "mNullablePrimitiveCount");
            short objCount = XposedHelpers.getShortField(jqlRs, "mObjectCount");
            int rowCount = XposedHelpers.getIntField(jqlRs, "mRowCount");

            int[] ints = null;
            long[] longs = null;
            double[] dbls = null;
            boolean[] bools = null;
            boolean[] nulls = null;
            Object[] objs = null;
            for (java.lang.reflect.Field sf : storage.getClass().getDeclaredFields()) {
                sf.setAccessible(true);
                Object v = sf.get(storage);
                if (v instanceof int[]) ints = (int[]) v;
                else if (v instanceof long[]) longs = (long[]) v;
                else if (v instanceof double[]) dbls = (double[]) v;
                else if (v instanceof boolean[]) {
                    if (bools == null) bools = (boolean[]) v;
                    else nulls = (boolean[]) v;
                } else if (v instanceof Object[]) objs = (Object[]) v;
            }
            Object[] safeObjs = null;
            if (objs != null) {
                safeObjs = new Object[objs.length];
                for (int i = 0; i < objs.length; i++) {
                    if (objs[i] instanceof java.io.Serializable) {
                        safeObjs[i] = objs[i];
                    }
                }
            }

            try (java.io.ObjectOutputStream oos = new java.io.ObjectOutputStream(new java.io.FileOutputStream(f))) {
                oos.writeUTF(wrapperClassName != null ? wrapperClassName : "");
                oos.writeObject(colTypes);
                oos.writeObject(valOff);
                oos.writeObject(nullOff);
                oos.writeObject(idCols);
                oos.writeShort(colCount);
                oos.writeShort(intCount);
                oos.writeShort(longCount);
                oos.writeShort(dblCount);
                oos.writeShort(boolCount);
                oos.writeShort(nullPrimCount);
                oos.writeShort(objCount);
                oos.writeInt(rowCount);
                oos.writeObject(ints);
                oos.writeObject(longs);
                oos.writeObject(dbls);
                oos.writeObject(bools);
                oos.writeObject(nulls);
                oos.writeObject(safeObjs);
            }
            // Proactively cache ALL remote media URLs (photos, stickers, voice/audio, videos) locally!
            if (key.contains(":cu_A01") || key.contains(":cu_A00")) {
                cacheAllMediaUrlsAsync(key, safeObjs);
            }
            XposedBridge.log(MainHook.TAG + "Persisted media attachment to disk: " + key + " (" + wrapperClassName + ")");
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "persistWrappedJqlToDisk error: " + t);
        }
    }

    private static Object loadWrappedJqlFromDisk(ClassLoader cl, String key) {
        try {
            java.io.File f = getAttachmentCacheFile(key);
            if (f == null || !f.exists()) return null;
            try (java.io.ObjectInputStream ois = new java.io.ObjectInputStream(new java.io.FileInputStream(f))) {
                String wrapperClassName = ois.readUTF();
                byte[] colTypes = (byte[]) ois.readObject();
                short[] valOff = (short[]) ois.readObject();
                short[] nullOff = (short[]) ois.readObject();
                short[] idCols = (short[]) ois.readObject();
                short colCount = ois.readShort();
                short intCount = ois.readShort();
                short longCount = ois.readShort();
                short dblCount = ois.readShort();
                short boolCount = ois.readShort();
                short nullPrimCount = ois.readShort();
                short objCount = ois.readShort();
                int rowCount = ois.readInt();
                int[] ints = (int[]) ois.readObject();
                long[] longs = (long[]) ois.readObject();
                double[] dbls = (double[]) ois.readObject();
                boolean[] bools = (boolean[]) ois.readObject();
                boolean[] nulls = (boolean[]) ois.readObject();
                Object[] objs = (Object[]) ois.readObject();

                // Rewrite each cached remote media URL (photo/sticker/voice/video) to its local file:// copy!
                if (objs != null) {
                    String fallbackLocalUri = null;
                    for (int i = 0; i < objs.length; i++) {
                        if (objs[i] instanceof String) {
                            String s = (String) objs[i];
                            if (isCacheableMediaUrl(s)) {
                                java.io.File localF = getLocalMediaFileForUrl(key, s);
                                if (localF != null && localF.exists() && localF.length() > 0) {
                                    String localUri = "file://" + localF.getAbsolutePath();
                                    objs[i] = localUri;
                                    if (fallbackLocalUri == null) fallbackLocalUri = localUri;
                                }
                            }
                        }
                    }
                    if (fallbackLocalUri != null) {
                        for (int i = 0; i < objs.length; i++) {
                            if (objs[i] instanceof String && ((String) objs[i]).startsWith("/messaging/lightspeed/media_fallback/")) {
                                objs[i] = fallbackLocalUri;
                            }
                        }
                    }
                }

                Class<?> jqlCls = XposedHelpers.findClass("com.facebook.msys.mci.JQLResultSet", cl);
                Constructor<?> ctor = jqlCls.getDeclaredConstructor(
                        byte[].class, short[].class, short[].class, short[].class,
                        short.class, short.class, short.class, short.class, short.class, short.class, short.class,
                        int.class, int[].class, long[].class, double[].class,
                        boolean[].class, boolean[].class, Object[].class, Map.class);
                ctor.setAccessible(true);
                Object jql = ctor.newInstance(
                        colTypes, valOff, nullOff, idCols,
                        colCount, intCount, longCount, dblCount, boolCount, nullPrimCount, objCount,
                        rowCount, ints, longs, dbls, bools, nulls, objs, null);

                if (wrapperClassName != null && !wrapperClassName.isEmpty()) {
                    return instantiateResultSetWrapper(cl, wrapperClassName, jql);
                }
                return null;
            }
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "loadWrappedJqlFromDisk error: " + t);
            return null;
        }
    }

    private static Object findFbEmojiEnum(Class<?> enumCls) {
        Object[] consts = enumCls.getEnumConstants();
        if (consts == null || consts.length == 0) return null;
        for (Object c : consts) {
            if (c instanceof Enum && "FB_EMOJI".equals(((Enum<?>) c).name())) {
                return c;
            }
        }
        return consts.length > 2 ? consts[2] : consts[0];
    }

    private static Object buildNativeBannedMessageReactions(ClassLoader cl, Object existingReactions) {
        try {
            // Dynamically discover X.2qt (Reaction enum) from Reaction.<init>(Enum, String)
            Class<?> reactionCls = XposedHelpers.findClass(
                    "com.facebook.xapp.messaging.reactions.model.Reaction", cl);
            Class<?> reactionEnumCls = null;
            for (Constructor<?> c : reactionCls.getDeclaredConstructors()) {
                Class<?>[] pt = c.getParameterTypes();
                if (pt.length == 2 && pt[0].isEnum() && pt[1] == String.class) {
                    reactionEnumCls = pt[0];
                    break;
                }
            }
            if (reactionEnumCls == null) return existingReactions;
            Object emojiType = findFbEmojiEnum(reactionEnumCls);

            // Dynamically discover UserKey enum from UserKey.<init>(Enum, String)
            Class<?> userKeyCls = XposedHelpers.findClass("com.facebook.user.model.UserKey", cl);
            Class<?> userEnumCls = null;
            Constructor<?> ukCtor = null;
            for (Constructor<?> c : userKeyCls.getDeclaredConstructors()) {
                Class<?>[] pt = c.getParameterTypes();
                if (pt.length == 2 && pt[0].isEnum() && pt[1] == String.class) {
                    userEnumCls = pt[0];
                    ukCtor = c;
                    break;
                }
            }
            if (ukCtor == null) return existingReactions;
            Object[] userTypes = userEnumCls.getEnumConstants();
            Object fbUserType = (userTypes != null && userTypes.length > 0) ? userTypes[0] : null;
            ukCtor.setAccessible(true);
            Object uk = ukCtor.newInstance(fbUserType, "0");

            Class<?> rmdCls = XposedHelpers.findClass("com.facebook.messaging.model.messages.ReactionMetaData", cl);
            Constructor<?> rmdCtor = rmdCls.getDeclaredConstructor(
                    userKeyCls, reactionEnumCls, String.class, String.class, long.class);
            rmdCtor.setAccessible(true);
            Object rmd = rmdCtor.newInstance(uk, emojiType, "🚫", null, System.currentTimeMillis());

            // Dynamically find ImmutableListMultimap static (Object, Object) -> ImmutableListMultimap
            Class<?> ilmCls = XposedHelpers.findClass("com.google.common.collect.ImmutableListMultimap", cl);
            Method ofMethod = null;
            for (Method m : ilmCls.getDeclaredMethods()) {
                if (java.lang.reflect.Modifier.isStatic(m.getModifiers())
                        && m.getReturnType() == ilmCls
                        && m.getParameterTypes().length == 2
                        && m.getParameterTypes()[0] == Object.class
                        && m.getParameterTypes()[1] == Object.class) {
                    ofMethod = m;
                    break;
                }
            }
            if (ofMethod == null) return existingReactions;
            ofMethod.setAccessible(true);
            Object multimap = ofMethod.invoke(null, "🚫", rmd);

            // Dynamically find MessageReactions non-Parcel 1-arg constructor
            Class<?> mrCls = XposedHelpers.findClass("com.facebook.messaging.model.messages.MessageReactions", cl);
            for (Constructor<?> c : mrCls.getDeclaredConstructors()) {
                Class<?>[] pt = c.getParameterTypes();
                if (pt.length == 1 && pt[0].isInstance(multimap)) {
                    c.setAccessible(true);
                    return c.newInstance(multimap);
                }
            }
            return existingReactions;
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "buildNativeBannedMessageReactions error: " + t);
            return existingReactions;
        }
    }

    private static void persistJqlResultSetToDisk(String key, Object rs) {
        try {
            java.io.File f = getAttachmentCacheFile(key);
            if (f == null || f.exists()) return;
            Object storage = XposedHelpers.getObjectField(rs, "mStorage");
            if (storage == null) return;

            byte[] colTypes = (byte[]) XposedHelpers.getObjectField(rs, "mColumnTypes");
            short[] valOff = (short[]) XposedHelpers.getObjectField(rs, "mColumnValueOffsets");
            short[] nullOff = (short[]) XposedHelpers.getObjectField(rs, "mColumnNullabilityOffsets");
            short[] idCols = (short[]) XposedHelpers.getObjectField(rs, "mIdentityColumns");
            short colCount = XposedHelpers.getShortField(rs, "mColumnCount");
            short intCount = XposedHelpers.getShortField(rs, "mIntCount");
            short longCount = XposedHelpers.getShortField(rs, "mLongCount");
            short dblCount = XposedHelpers.getShortField(rs, "mDoubleCount");
            short boolCount = XposedHelpers.getShortField(rs, "mBoolCount");
            short nullPrimCount = XposedHelpers.getShortField(rs, "mNullablePrimitiveCount");
            short objCount = XposedHelpers.getShortField(rs, "mObjectCount");
            int rowCount = XposedHelpers.getIntField(rs, "mRowCount");

            int[] ints = null;
            long[] longs = null;
            double[] dbls = null;
            boolean[] bools = null;
            boolean[] nulls = null;
            Object[] objs = null;
            for (java.lang.reflect.Field sf : storage.getClass().getDeclaredFields()) {
                sf.setAccessible(true);
                Object v = sf.get(storage);
                if (v instanceof int[]) ints = (int[]) v;
                else if (v instanceof long[]) longs = (long[]) v;
                else if (v instanceof double[]) dbls = (double[]) v;
                else if (v instanceof boolean[]) {
                    if (bools == null) bools = (boolean[]) v;
                    else nulls = (boolean[]) v;
                } else if (v instanceof Object[]) objs = (Object[]) v;
            }
            // Sanitize Object[] so only Serializable elements (String, byte[], etc.) are written
            Object[] safeObjs = null;
            if (objs != null) {
                safeObjs = new Object[objs.length];
                for (int i = 0; i < objs.length; i++) {
                    if (objs[i] instanceof java.io.Serializable) {
                        safeObjs[i] = objs[i];
                    }
                }
            }

            try (java.io.ObjectOutputStream oos = new java.io.ObjectOutputStream(new java.io.FileOutputStream(f))) {
                oos.writeObject(colTypes);
                oos.writeObject(valOff);
                oos.writeObject(nullOff);
                oos.writeObject(idCols);
                oos.writeShort(colCount);
                oos.writeShort(intCount);
                oos.writeShort(longCount);
                oos.writeShort(dblCount);
                oos.writeShort(boolCount);
                oos.writeShort(nullPrimCount);
                oos.writeShort(objCount);
                oos.writeInt(rowCount);
                oos.writeObject(ints);
                oos.writeObject(longs);
                oos.writeObject(dbls);
                oos.writeObject(bools);
                oos.writeObject(nulls);
                oos.writeObject(safeObjs);
            }
        } catch (Throwable ignored) {
        }
    }

    private static Object loadJqlResultSetFromDisk(ClassLoader cl, String key) {
        try {
            java.io.File f = getAttachmentCacheFile(key);
            if (f == null || !f.exists()) return null;
            try (java.io.ObjectInputStream ois = new java.io.ObjectInputStream(new java.io.FileInputStream(f))) {
                byte[] colTypes = (byte[]) ois.readObject();
                short[] valOff = (short[]) ois.readObject();
                short[] nullOff = (short[]) ois.readObject();
                short[] idCols = (short[]) ois.readObject();
                short colCount = ois.readShort();
                short intCount = ois.readShort();
                short longCount = ois.readShort();
                short dblCount = ois.readShort();
                short boolCount = ois.readShort();
                short nullPrimCount = ois.readShort();
                short objCount = ois.readShort();
                int rowCount = ois.readInt();
                int[] ints = (int[]) ois.readObject();
                long[] longs = (long[]) ois.readObject();
                double[] dbls = (double[]) ois.readObject();
                boolean[] bools = (boolean[]) ois.readObject();
                boolean[] nulls = (boolean[]) ois.readObject();
                Object[] objs = (Object[]) ois.readObject();

                // Rewrite each cached remote media URL (photo/sticker/voice/video) to its local file:// copy!
                if (objs != null) {
                    String fallbackLocalUri = null;
                    for (int i = 0; i < objs.length; i++) {
                        if (objs[i] instanceof String) {
                            String s = (String) objs[i];
                            if (isCacheableMediaUrl(s)) {
                                java.io.File localF = getLocalMediaFileForUrl(key, s);
                                if (localF != null && localF.exists() && localF.length() > 0) {
                                    String localUri = "file://" + localF.getAbsolutePath();
                                    objs[i] = localUri;
                                    if (fallbackLocalUri == null) fallbackLocalUri = localUri;
                                }
                            }
                        }
                    }
                    if (fallbackLocalUri != null) {
                        for (int i = 0; i < objs.length; i++) {
                            if (objs[i] instanceof String && ((String) objs[i]).startsWith("/messaging/lightspeed/media_fallback/")) {
                                objs[i] = fallbackLocalUri;
                            }
                        }
                    }
                }

                Class<?> jqlCls = XposedHelpers.findClass("com.facebook.msys.mci.JQLResultSet", cl);
                Constructor<?> ctor = jqlCls.getDeclaredConstructor(
                        byte[].class, short[].class, short[].class, short[].class,
                        short.class, short.class, short.class, short.class, short.class, short.class, short.class,
                        int.class, int[].class, long[].class, double[].class,
                        boolean[].class, boolean[].class, Object[].class, Map.class);
                ctor.setAccessible(true);
                return ctor.newInstance(
                        colTypes, valOff, nullOff, idCols,
                        colCount, intCount, longCount, dblCount, boolCount, nullPrimCount, objCount,
                        rowCount, ints, longs, dbls, bools, nulls, objs, null);
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object buildNativeBannedReactionsCount(ClassLoader cl, Object existingMrc) {
        try {
            Class<?> reactionCls = XposedHelpers.findClass(
                    "com.facebook.xapp.messaging.reactions.model.Reaction", cl);
            Constructor<?> reactionCtor = null;
            Class<?> reactionEnumCls = null;
            for (Constructor<?> c : reactionCls.getDeclaredConstructors()) {
                Class<?>[] pt = c.getParameterTypes();
                if (pt.length == 2 && pt[0].isEnum() && pt[1] == String.class) {
                    reactionCtor = c;
                    reactionEnumCls = pt[0];
                    break;
                }
            }
            if (reactionCtor == null) return existingMrc;
            reactionCtor.setAccessible(true);
            Object bannedReaction = reactionCtor.newInstance(findFbEmojiEnum(reactionEnumCls), "🚫");

            Class<?> mrcItemCls = XposedHelpers.findClass(
                    "com.facebook.xapp.messaging.reactions.multi.model.MessageReactionCount", cl);
            Constructor<?> itemCtor = mrcItemCls.getDeclaredConstructor(
                    reactionCls, String.class, String.class, int.class, long.class, boolean.class);
            itemCtor.setAccessible(true);
            Object bannedItem = itemCtor.newInstance(
                    bannedReaction, "🚫", null, 1, System.currentTimeMillis(), false);

            Class<?> immListCls = XposedHelpers.findClass("com.google.common.collect.ImmutableList", cl);
            List<Object> newList = new ArrayList<>();
            long totalCount = 1L;
            if (existingMrc != null) {
                java.lang.reflect.Field fList = findFieldOfType(existingMrc.getClass(), immListCls);
                if (fList != null) {
                    Object existingList = fList.get(existingMrc);
                    if (existingList instanceof Iterable) {
                        for (Object item : (Iterable<?>) existingList) newList.add(item);
                    }
                }
                java.lang.reflect.Field fCnt = findFieldOfType(existingMrc.getClass(), long.class);
                if (fCnt != null) totalCount = fCnt.getLong(existingMrc) + 1L;
            }
            newList.add(bannedItem);

            Method copyOf = immListCls.getMethod("copyOf", java.util.Collection.class);
            Object imm = copyOf.invoke(null, newList);

            // Dynamically find MessageReactionsCount's non-Parcel 1-arg builder constructor
            Class<?> mrcCls = XposedHelpers.findClass(
                    "com.facebook.xapp.messaging.reactions.multi.model.MessageReactionsCount", cl);
            Constructor<?> mrcCtor = null;
            Class<?> builderCls = null;
            for (Constructor<?> c : mrcCls.getDeclaredConstructors()) {
                Class<?>[] pt = c.getParameterTypes();
                if (pt.length == 1 && !pt[0].getName().equals("android.os.Parcel")) {
                    mrcCtor = c;
                    builderCls = pt[0];
                    break;
                }
            }
            if (mrcCtor == null || builderCls == null) return existingMrc;

            Constructor<?> bCtor = builderCls.getDeclaredConstructor();
            bCtor.setAccessible(true);
            Object builder = bCtor.newInstance();
            java.lang.reflect.Field bList = findFieldOfType(builderCls, immListCls);
            if (bList != null) bList.set(builder, imm);
            java.lang.reflect.Field bCnt = findFieldOfType(builderCls, long.class);
            if (bCnt != null) bCnt.setLong(builder, totalCount);

            mrcCtor.setAccessible(true);
            return mrcCtor.newInstance(builder);
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "buildNativeBannedReactionsCount error: " + t);
            return existingMrc;
        }
    }

    private static boolean isNonEmptyResultSet(Object rs) {
        try {
            return XposedHelpers.getIntField(rs, "mRowCount") > 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String safeGetString(Object rs, int row, int col) {
        try {
            return (String) XposedHelpers.callMethod(rs, "getString", row, col);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Integer safeGetInt(Object rs, int row, int col) {
        try {
            return (Integer) XposedHelpers.callMethod(rs, "getNullableInteger", row, col);
        } catch (Throwable ignored) {
            try {
                return (Integer) XposedHelpers.callMethod(rs, "getInteger", row, col);
            } catch (Throwable ignored2) {
                return null;
            }
        }
    }

    private static Boolean safeGetBool(Object rs, int row, int col) {
        try {
            return (Boolean) XposedHelpers.callMethod(rs, "getNullableBoolean", row, col);
        } catch (Throwable ignored) {
            try {
                return (Boolean) XposedHelpers.callMethod(rs, "getBoolean", row, col);
            } catch (Throwable ignored2) {
                return null;
            }
        }
    }

    private static Long safeGetNullableLong(Object rs, int row, int col) {
        try {
            return (Long) XposedHelpers.callMethod(rs, "getNullableLong", row, col);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isNullableLongNull(Object rs, int row, int col) {
        try {
            return XposedHelpers.callMethod(rs, "getNullableLong", row, col) == null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isUnsentPlaceholder(String s) {
        if (s == null || s.isEmpty()) return false;
        String low = s.toLowerCase();
        return (s.contains("已收回") && s.contains("訊息"))
                || (s.contains("收回了") && s.contains("訊息"))
                || (s.contains("撤回了") && (s.contains("消息") || s.contains("訊息")))
                || low.contains("unsent a message")
                || low.contains("removed a message");
    }
}
