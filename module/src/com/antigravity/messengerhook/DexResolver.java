package com.antigravity.messengerhook;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import de.robv.android.xposed.XposedBridge;

/**
 * Pure-Java automatic DEX obfuscation resolver (inspired by DexKit's anchor-based lookup +
 * version-keyed cache, with zero native .so dependencies).
 *
 * - Scans Messenger's base.apk DEX files ONCE per Messenger version update using stable anchors
 *   (string constants, superclasses, un-obfuscated JNI/model references).
 * - Caches all resolved obfuscated class & method names keyed by (sourceDir + lastModified + length).
 * - Falls back to verified Messenger 590.0.0.61.199 symbols so existing functionality never breaks.
 */
public final class DexResolver {

    private static final String PREFS_NAME = "ag_dex_resolver_cache_v1";

    // Verified defaults for Messenger 590.0.0.61.199
    public static volatile String markReadClass = "X.4Z2";
    public static volatile String markReadMethod = "A02";
    public static volatile String submitCbClass = "X.3BJ";
    public static volatile String submitCbMethod = "A02";
    public static volatile String markReadIdClass = "X.AJg";
    public static volatile String markReadIdMethod = "A00";
    public static volatile String reactionBinderClass = "X.7fm";
    public static volatile String reactionBinderMethod = "A04";
    public static volatile String childAttachMethod = "A01";
    public static volatile String childReactionMethod = "A03";
    public static volatile String visualMsgOpenedClass = "X.9rV";
    public static volatile String visualMsgOpenedMethod = "Fpp";

    public static volatile String lastStatus = "使用預設映射 (590.0.0.61.199)";
    private static volatile boolean initialized = false;

    public static synchronized void resolve(String apkPath, String dataDir) {
        if (initialized) return;
        initialized = true;
        if (apkPath == null || apkPath.isEmpty()) return;

        File apkFile = new File(apkPath);
        if (!apkFile.exists()) return;
        String fingerprint = apkFile.length() + "_" + apkFile.lastModified();
        File cacheFile = (dataDir != null && !dataDir.isEmpty())
                ? new File(new File(dataDir, "files"), "ag_dex_cache.properties")
                : null;

        // Try loading from cache first (0ms startup!)
        if (cacheFile != null && loadFromFileCache(cacheFile, fingerprint)) {
            lastStatus = "快取命中 (" + markReadClass + "." + markReadMethod
                    + ", " + reactionBinderClass + "." + reactionBinderMethod
                    + ", CU:" + childAttachMethod + "/" + childReactionMethod + ")";
            XposedBridge.log(MainHook.TAG + "DexResolver cache hit: " + lastStatus);
            return;
        }

        // Perform fast pure-Java DEX anchor scan
        long t0 = System.currentTimeMillis();
        Map<String, String> found = scanApkForAnchors(apkFile);
        long elapsed = System.currentTimeMillis() - t0;

        if (found.containsKey("markReadClass")) markReadClass = found.get("markReadClass");
        if (found.containsKey("markReadMethod")) markReadMethod = found.get("markReadMethod");
        if (found.containsKey("submitCbClass")) submitCbClass = found.get("submitCbClass");
        if (found.containsKey("submitCbMethod")) submitCbMethod = found.get("submitCbMethod");
        if (found.containsKey("markReadIdClass")) markReadIdClass = found.get("markReadIdClass");
        if (found.containsKey("markReadIdMethod")) markReadIdMethod = found.get("markReadIdMethod");
        if (found.containsKey("reactionBinderClass")) reactionBinderClass = found.get("reactionBinderClass");
        if (found.containsKey("reactionBinderMethod")) reactionBinderMethod = found.get("reactionBinderMethod");
        if (found.containsKey("childAttachMethod")) childAttachMethod = found.get("childAttachMethod");
        if (found.containsKey("childReactionMethod")) childReactionMethod = found.get("childReactionMethod");
        if (found.containsKey("visualMsgOpenedClass")) visualMsgOpenedClass = found.get("visualMsgOpenedClass");
        if (found.containsKey("visualMsgOpenedMethod")) visualMsgOpenedMethod = found.get("visualMsgOpenedMethod");

        if (cacheFile != null) {
            saveToFileCache(cacheFile, fingerprint);
        }

        lastStatus = "自動分析完成 (" + elapsed + "ms, " + found.size() + "/10): "
                + markReadClass + "." + markReadMethod + ", "
                + markReadIdClass + "." + markReadIdMethod + ", "
                + reactionBinderClass + "." + reactionBinderMethod + ", "
                + "CU:" + childAttachMethod + "/" + childReactionMethod;
        XposedBridge.log(MainHook.TAG + "DexResolver: " + lastStatus);
    }

    public static void clearCache(Context ctx) {
        if (ctx == null) return;
        try {
            File f = new File(ctx.getApplicationContext().getFilesDir(), "ag_dex_cache.properties");
            if (f.exists()) f.delete();
        } catch (Throwable ignored) {
        }
    }

    private static boolean loadFromFileCache(File cacheFile, String fingerprint) {
        if (!cacheFile.exists()) return false;
        try (java.io.FileInputStream fis = new java.io.FileInputStream(cacheFile)) {
            java.util.Properties p = new java.util.Properties();
            p.load(fis);
            if (!fingerprint.equals(p.getProperty("fp", ""))) return false;
            markReadClass = p.getProperty("markReadClass", markReadClass);
            markReadMethod = p.getProperty("markReadMethod", markReadMethod);
            submitCbClass = p.getProperty("submitCbClass", submitCbClass);
            submitCbMethod = p.getProperty("submitCbMethod", submitCbMethod);
            markReadIdClass = p.getProperty("markReadIdClass", markReadIdClass);
            markReadIdMethod = p.getProperty("markReadIdMethod", markReadIdMethod);
            reactionBinderClass = p.getProperty("reactionBinderClass", reactionBinderClass);
            reactionBinderMethod = p.getProperty("reactionBinderMethod", reactionBinderMethod);
            childAttachMethod = p.getProperty("childAttachMethod", childAttachMethod);
            childReactionMethod = p.getProperty("childReactionMethod", childReactionMethod);
            visualMsgOpenedClass = p.getProperty("visualMsgOpenedClass", visualMsgOpenedClass);
            visualMsgOpenedMethod = p.getProperty("visualMsgOpenedMethod", visualMsgOpenedMethod);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void saveToFileCache(File cacheFile, String fingerprint) {
        try {
            File parent = cacheFile.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            java.util.Properties p = new java.util.Properties();
            p.setProperty("fp", fingerprint);
            p.setProperty("markReadClass", markReadClass);
            p.setProperty("markReadMethod", markReadMethod);
            p.setProperty("submitCbClass", submitCbClass);
            p.setProperty("submitCbMethod", submitCbMethod);
            p.setProperty("markReadIdClass", markReadIdClass);
            p.setProperty("markReadIdMethod", markReadIdMethod);
            p.setProperty("reactionBinderClass", reactionBinderClass);
            p.setProperty("reactionBinderMethod", reactionBinderMethod);
            p.setProperty("childAttachMethod", childAttachMethod);
            p.setProperty("childReactionMethod", childReactionMethod);
            p.setProperty("visualMsgOpenedClass", visualMsgOpenedClass);
            p.setProperty("visualMsgOpenedMethod", visualMsgOpenedMethod);
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(cacheFile)) {
                p.store(fos, "Facebook-messenger-enchant DexResolver cache");
            }
        } catch (Throwable ignored) {
        }
    }

    private static Map<String, String> scanApkForAnchors(File apkFile) {
        Map<String, String> found = new HashMap<>();
        try (ZipFile zf = new ZipFile(apkFile)) {
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String name = e.getName();
                if (!name.startsWith("classes") || !name.endsWith(".dex")) continue;
                // Stop early if all 12 targets are resolved
                if (found.size() >= 12) break;

                byte[] dex = readEntry(zf, e);
                if (dex != null && dex.length > 112) {
                    scanSingleDex(dex, found);
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "DexResolver scanApk error: " + t);
        }
        return found;
    }

    private static byte[] readEntry(ZipFile zf, ZipEntry e) {
        try (InputStream is = zf.getInputStream(e)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream((int) Math.max(4096, e.getSize()));
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) > 0) {
                baos.write(buf, 0, n);
            }
            return baos.toByteArray();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void scanSingleDex(byte[] data, Map<String, String> found) {
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if (data[0] != 'd' || data[1] != 'e' || data[2] != 'x' || data[3] != '\n') return;

        int strIdsSize = bb.getInt(56);
        int strIdsOff = bb.getInt(60);
        int typeIdsSize = bb.getInt(64);
        int typeIdsOff = bb.getInt(68);
        int protoIdsSize = bb.getInt(72);
        int protoIdsOff = bb.getInt(76);
        int methodIdsSize = bb.getInt(88);
        int methodIdsOff = bb.getInt(92);
        int classDefsSize = bb.getInt(96);
        int classDefsOff = bb.getInt(100);

        // Quick pass over string table to find anchor string indices
        int idxMarkAsRead = -1;
        int idxMarkAsReadId = -1;
        int idxMailboxFeature = -1;
        int idxMrcType = -1;
        int idxChildUtilsType = -1;
        int idxNativeAttach = -1;
        int idxNativeReactSummary = -1;
        int idxNativeReactList = -1;
        int idxMailboxCbType = -1;
        int idxVisualOpened = -1;

        String[] strings = new String[strIdsSize];
        for (int i = 0; i < strIdsSize; i++) {
            int off = bb.getInt(strIdsOff + i * 4);
            int p = off;
            while ((data[p] & 0x80) != 0) p++;
            p++;
            int end = p;
            while (end < data.length && data[end] != 0) end++;
            String s = new String(data, p, end - p, StandardCharsets.UTF_8);
            strings[i] = s;

            if (s.equals("markAsReadThread")) idxMarkAsRead = i;
            else if (s.equals("markAsReadThreadWithThreadIdentifier")) idxMarkAsReadId = i;
            else if (s.equals("Lcom/facebook/msys/mca/MailboxFeature;")) idxMailboxFeature = i;
            else if (s.equals("Lcom/facebook/xapp/messaging/reactions/multi/model/MessageReactionsCount;")) idxMrcType = i;
            else if (s.equals("Lcom/facebook/messenger/orca/ChildResultSetUtils;")) idxChildUtilsType = i;
            else if (s.equals("getOrcaTempMessageAttachmentListFromOrcaTempMessageListNative")) idxNativeAttach = i;
            else if (s.equals("getOrcaTempMessageReactionsSummaryFromOrcaTempMessageListNative")) idxNativeReactSummary = i;
            else if (s.equals("getOrcaTempMessageReactionListFromOrcaTempMessageListNative")) idxNativeReactList = i;
            else if (s.equals("Lcom/facebook/msys/mca/MailboxCallback;")) idxMailboxCbType = i;
            else if (s.equals("sendVisualMessageOpened")) idxVisualOpened = i;
        }

        // Skip this DEX completely if it contains NONE of our anchors! (~20ms fast path)
        boolean wantMarkRead = !found.containsKey("markReadClass") && idxMarkAsRead != -1;
        boolean wantMarkReadId = !found.containsKey("markReadIdClass") && idxMarkAsReadId != -1;
        boolean wantReactionBinder = !found.containsKey("reactionBinderClass")
                && idxMrcType != -1 && idxNativeReactSummary != -1;
        boolean wantChildUtils = (!found.containsKey("childAttachMethod") || !found.containsKey("childReactionMethod"))
                && idxChildUtilsType != -1 && (idxNativeAttach != -1 || idxNativeReactList != -1 || idxNativeReactSummary != -1);
        boolean wantVisualOpened = !found.containsKey("visualMsgOpenedClass") && idxVisualOpened != -1;

        if (!wantMarkRead && !wantMarkReadId && !wantReactionBinder && !wantChildUtils && !wantVisualOpened) {
            return;
        }

        String[] types = new String[typeIdsSize];
        for (int i = 0; i < typeIdsSize; i++) {
            types[i] = strings[bb.getInt(typeIdsOff + i * 4)];
        }

        // Precompute anchor method IDs
        Set<Integer> mrcInitMids = new HashSet<>();
        Set<Integer> nativeAttachMids = new HashSet<>();
        Set<Integer> nativeReactMids = new HashSet<>();
        Set<Integer> submitCbCandidateMids = new HashSet<>();

        for (int i = 0; i < methodIdsSize; i++) {
            int cIdx = bb.getShort(methodIdsOff + i * 8) & 0xFFFF;
            int pIdx = bb.getShort(methodIdsOff + i * 8 + 2) & 0xFFFF;
            int nIdx = bb.getInt(methodIdsOff + i * 8 + 4);
            String cn = types[cIdx];
            String mn = strings[nIdx];
            if (wantReactionBinder && idxMrcType != -1
                    && cn.equals("Lcom/facebook/xapp/messaging/reactions/multi/model/MessageReactionsCount;")
                    && mn.equals("<init>")) {
                mrcInitMids.add(i);
            }
            if (cn.equals("Lcom/facebook/messenger/orca/ChildResultSetUtils;")) {
                if (mn.equals("getOrcaTempMessageAttachmentListFromOrcaTempMessageListNative")) {
                    nativeAttachMids.add(i);
                } else if (mn.equals("getOrcaTempMessageReactionListFromOrcaTempMessageListNative")
                        || mn.equals("getOrcaTempMessageReactionsSummaryFromOrcaTempMessageListNative")) {
                    nativeReactMids.add(i);
                }
            }
            if (wantMarkRead && idxMailboxCbType != -1) {
                // Check if method returns Z and has 3 params ending with MailboxCallback
                int retIdx = bb.getInt(protoIdsOff + pIdx * 12 + 4);
                int paramsOff = bb.getInt(protoIdsOff + pIdx * 12 + 8);
                if (types[retIdx].equals("Z") && paramsOff != 0 && bb.getInt(paramsOff) == 3) {
                    int p2 = bb.getShort(paramsOff + 4 + 4) & 0xFFFF;
                    if (types[p2].equals("Lcom/facebook/msys/mca/MailboxCallback;")) {
                        submitCbCandidateMids.add(i);
                    }
                }
            }
        }

        // Scan class_defs
        int[] posRef = new int[1];
        for (int i = 0; i < classDefsSize; i++) {
            int base = classDefsOff + i * 32;
            int cIdx = bb.getInt(base);
            int superIdx = bb.getInt(base + 8);
            int cdataOff = bb.getInt(base + 24);
            if (cdataOff == 0) continue;

            String clsDesc = types[cIdx];
            String superDesc = (superIdx >= 0 && superIdx < typeIdsSize) ? types[superIdx] : "";

            boolean isChildUtilsClass = clsDesc.equals("Lcom/facebook/messenger/orca/ChildResultSetUtils;");
            boolean isMailboxFeatureSub = superDesc.equals("Lcom/facebook/msys/mca/MailboxFeature;");

            if (!isChildUtilsClass && !isMailboxFeatureSub && !wantMarkReadId && !wantReactionBinder && !wantVisualOpened) {
                continue;
            }

            posRef[0] = cdataOff;
            int sf = readUleb128(data, posRef);
            int if_ = readUleb128(data, posRef);
            int dm = readUleb128(data, posRef);
            int vm = readUleb128(data, posRef);
            for (int k = 0; k < sf + if_; k++) {
                readUleb128(data, posRef);
                readUleb128(data, posRef);
            }

            for (int pass = 0; pass < 2; pass++) {
                int mcount = (pass == 0) ? dm : vm;
                int mid = 0;
                for (int k = 0; k < mcount; k++) {
                    mid += readUleb128(data, posRef);
                    readUleb128(data, posRef); // access flags
                    int codeOff = readUleb128(data, posRef);
                    if (codeOff == 0) continue;

                    int insnsSize = bb.getInt(codeOff + 12);
                    int insnsStart = codeOff + 16;

                    boolean hitMarkReadStr = false;
                    boolean hitMarkReadIdStr = false;
                    boolean hitMrcInit = false;
                    boolean hitNativeAttach = false;
                    boolean hitNativeReact = false;
                    boolean hitVisualOpenedStr = false;
                    int hitSubmitCbMid = -1;

                    for (int j = 0; j < insnsSize; j++) {
                        int word = bb.getShort(insnsStart + j * 2) & 0xFFFF;
                        int op = word & 0xFF;
                        if (op == 0x1a && j + 1 < insnsSize) { // const-string
                            int sidx = bb.getShort(insnsStart + (j + 1) * 2) & 0xFFFF;
                            if (wantMarkRead && sidx == idxMarkAsRead) hitMarkReadStr = true;
                            if (wantMarkReadId && sidx == idxMarkAsReadId) hitMarkReadIdStr = true;
                            if (wantVisualOpened && sidx == idxVisualOpened) hitVisualOpenedStr = true;
                        } else if (op == 0x1b && j + 2 < insnsSize) { // const-string/jumbo
                            int sidx = (bb.getShort(insnsStart + (j + 1) * 2) & 0xFFFF)
                                    | ((bb.getShort(insnsStart + (j + 2) * 2) & 0xFFFF) << 16);
                            if (wantMarkRead && sidx == idxMarkAsRead) hitMarkReadStr = true;
                            if (wantMarkReadId && sidx == idxMarkAsReadId) hitMarkReadIdStr = true;
                            if (wantVisualOpened && sidx == idxVisualOpened) hitVisualOpenedStr = true;
                        } else if ((op >= 0x6e && op <= 0x72) || (op >= 0x74 && op <= 0x78)) {
                            if (j + 1 < insnsSize) {
                                int callMid = bb.getShort(insnsStart + (j + 1) * 2) & 0xFFFF;
                                if (wantReactionBinder && mrcInitMids.contains(callMid)) hitMrcInit = true;
                                if (nativeAttachMids.contains(callMid)) hitNativeAttach = true;
                                if (nativeReactMids.contains(callMid)) hitNativeReact = true;
                                if (wantMarkRead && submitCbCandidateMids.contains(callMid)) hitSubmitCbMid = callMid;
                            }
                        }
                    }

                    int mNameIdx = bb.getInt(methodIdsOff + mid * 8 + 4);
                    String mName = strings[mNameIdx];
                    int mProtoIdx = bb.getShort(methodIdsOff + mid * 8 + 2) & 0xFFFF;

                    if (hitMarkReadStr && isMailboxFeatureSub && !found.containsKey("markReadClass")) {
                        int pOff = bb.getInt(protoIdsOff + mProtoIdx * 12 + 8);
                        if (pOff != 0 && bb.getInt(pOff) == 1 && types[bb.getShort(pOff + 4) & 0xFFFF].equals("J")) {
                            found.put("markReadClass", descToJava(clsDesc));
                            found.put("markReadMethod", mName);
                            if (hitSubmitCbMid != -1) {
                                int scIdx = bb.getShort(methodIdsOff + hitSubmitCbMid * 8) & 0xFFFF;
                                int snIdx = bb.getInt(methodIdsOff + hitSubmitCbMid * 8 + 4);
                                found.put("submitCbClass", descToJava(types[scIdx]));
                                found.put("submitCbMethod", strings[snIdx]);
                            }
                        }
                    }

                    if (hitMarkReadIdStr && !found.containsKey("markReadIdClass")) {
                        int pOff = bb.getInt(protoIdsOff + mProtoIdx * 12 + 8);
                        if (pOff != 0 && bb.getInt(pOff) == 5) {
                            found.put("markReadIdClass", descToJava(clsDesc));
                            found.put("markReadIdMethod", mName);
                        }
                    }

                    if (hitMrcInit && hitNativeReact && !found.containsKey("reactionBinderClass")) {
                        found.put("reactionBinderClass", descToJava(clsDesc));
                        found.put("reactionBinderMethod", mName);
                    }

                    if (hitVisualOpenedStr && !found.containsKey("visualMsgOpenedClass")) {
                        found.put("visualMsgOpenedClass", descToJava(clsDesc));
                        found.put("visualMsgOpenedMethod", mName);
                    }

                    if (isChildUtilsClass) {
                        if (hitNativeAttach && !found.containsKey("childAttachMethod")) {
                            found.put("childAttachMethod", mName);
                        }
                        if (hitNativeReact && !found.containsKey("childReactionMethod")) {
                            found.put("childReactionMethod", mName);
                        }
                    }
                }
            }
        }
    }

    private static String descToJava(String desc) {
        if (desc.startsWith("L") && desc.endsWith(";")) {
            return desc.substring(1, desc.length() - 1).replace('/', '.');
        }
        return desc;
    }

    private static int readUleb128(byte[] data, int[] posRef) {
        int result = 0;
        int shift = 0;
        int pos = posRef[0];
        while (true) {
            int b = data[pos++] & 0xFF;
            result |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) break;
            shift += 7;
        }
        posRef[0] = pos;
        return result;
    }
}
