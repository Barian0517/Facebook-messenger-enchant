package com.antigravity.messengerhook;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;

/**
 * Persistent local SQLite database inside Messenger's private data directory.
 * Stores all OrcaTempMessageList (colCount=124) messages with thread_id, sender_name,
 * text (col 70), and full column snapshot so both in-place recalls (Open chats) and
 * new-tombstone-row recalls (TAM/E2EE chats where msgId increments) are accurately restored.
 */
public final class MessageDatabaseHelper extends SQLiteOpenHelper {

    private static final String DB_NAME = "ag_messenger_anti_recall_v5.db";
    private static final int DB_VERSION = 2;
    private static final String TABLE_MESSAGES = "messages";

    private static volatile MessageDatabaseHelper instance;

    public static final class SavedMessage {
        public final String messageId;
        public final String threadId;
        public final String senderName;
        public final String text;
        public final String snapshot;
        public final String overridesJson;
        public final long timestamp;
        public final boolean isRecalled;

        public SavedMessage(String messageId, String threadId, String senderName, String text,
                            String snapshot, String overridesJson, long timestamp, boolean isRecalled) {
            this.messageId = messageId;
            this.threadId = threadId;
            this.senderName = senderName;
            this.text = text;
            this.snapshot = snapshot;
            this.overridesJson = overridesJson;
            this.timestamp = timestamp;
            this.isRecalled = isRecalled;
        }
    }

    private MessageDatabaseHelper(Context context) {
        super(context.getApplicationContext(), DB_NAME, null, DB_VERSION);
    }

    public static synchronized MessageDatabaseHelper getInstance(Context ctx) {
        if (instance == null && ctx != null) {
            instance = new MessageDatabaseHelper(ctx);
        }
        return instance;
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL(
                "CREATE TABLE IF NOT EXISTS " + TABLE_MESSAGES + " (" +
                        "message_id TEXT PRIMARY KEY, " +
                        "thread_id TEXT DEFAULT '', " +
                        "sender_name TEXT DEFAULT '', " +
                        "text TEXT DEFAULT '', " +
                        "snapshot TEXT NOT NULL, " +
                        "overrides_json TEXT DEFAULT '', " +
                        "timestamp INTEGER DEFAULT 0, " +
                        "is_recalled INTEGER DEFAULT 0, " +
                        "msg_timestamp INTEGER DEFAULT 0" +
                        ")"
        );
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_v4_thread ON " + TABLE_MESSAGES + "(thread_id, sender_name, is_recalled, timestamp DESC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_v5_export ON " + TABLE_MESSAGES + "(thread_id, msg_timestamp ASC)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            try {
                db.execSQL("ALTER TABLE " + TABLE_MESSAGES + " ADD COLUMN msg_timestamp INTEGER DEFAULT 0");
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_v5_export ON " + TABLE_MESSAGES + "(thread_id, msg_timestamp ASC)");
            } catch (Throwable ignored) {
            }
        }
    }

    public synchronized void insertNormalIfAbsent(String messageId, String threadId, String senderName,
                                                  String text, String snapshot) {
        insertNormalIfAbsent(messageId, threadId, senderName, text, snapshot, 0L);
    }

    public synchronized void insertNormalIfAbsent(String messageId, String threadId, String senderName,
                                                  String text, String snapshot, long msgTimestamp) {
        if (messageId == null || text == null || text.isEmpty()) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues cv = new ContentValues();
            cv.put("message_id", messageId);
            cv.put("thread_id", threadId != null ? threadId : "");
            cv.put("sender_name", senderName != null ? senderName : "");
            cv.put("text", text);
            cv.put("snapshot", snapshot != null ? snapshot : "{}");
            cv.put("timestamp", System.currentTimeMillis());
            cv.put("is_recalled", 0);
            cv.put("msg_timestamp", msgTimestamp > 0 ? msgTimestamp : System.currentTimeMillis());
            long rowId = db.insertWithOnConflict(TABLE_MESSAGES, null, cv, SQLiteDatabase.CONFLICT_IGNORE);
            // Backfill real msg_timestamp if row already existed with 0
            if (rowId == -1L && msgTimestamp > 0) {
                ContentValues up = new ContentValues();
                up.put("msg_timestamp", msgTimestamp);
                db.update(TABLE_MESSAGES, up, "message_id = ? AND (msg_timestamp IS NULL OR msg_timestamp = 0)",
                        new String[]{messageId});
            }
        } catch (Throwable ignored) {
        }
    }

    public synchronized void saveTombstoneMapping(String tombstoneId, String threadId, String senderName,
                                                  String rescuedText, String overridesJson) {
        if (tombstoneId == null) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues cv = new ContentValues();
            cv.put("message_id", tombstoneId);
            cv.put("thread_id", threadId != null ? threadId : "");
            cv.put("sender_name", senderName != null ? senderName : "");
            cv.put("text", rescuedText != null ? rescuedText : "");
            cv.put("snapshot", "{}");
            cv.put("overrides_json", overridesJson != null ? overridesJson : "");
            cv.put("timestamp", System.currentTimeMillis());
            cv.put("is_recalled", 1);
            db.insertWithOnConflict(TABLE_MESSAGES, null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        } catch (Throwable ignored) {
        }
    }

    public synchronized void markSourceRecalled(String sourceMsgId) {
        if (sourceMsgId == null) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues cv = new ContentValues();
            cv.put("is_recalled", 1);
            db.update(TABLE_MESSAGES, cv, "message_id = ?", new String[]{sourceMsgId});
        } catch (Throwable ignored) {
        }
    }

    public synchronized SavedMessage getMessage(String messageId) {
        if (messageId == null) return null;
        Cursor c = null;
        try {
            SQLiteDatabase db = getReadableDatabase();
            c = db.query(TABLE_MESSAGES,
                    new String[]{"message_id", "thread_id", "sender_name", "text",
                            "snapshot", "overrides_json", "timestamp", "is_recalled"},
                    "message_id = ?",
                    new String[]{messageId},
                    null, null, null);
            if (c != null && c.moveToFirst()) {
                return fromCursor(c);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
        return null;
    }

    /**
     * Finds the most recent non-recalled message in the same thread (preferring same sender)
     * to pair with a newly created TAM/E2EE tombstone row.
     */
    public synchronized SavedMessage findLatestUnrecalledInThread(String threadId, String senderName) {
        if (threadId == null || threadId.isEmpty()) return null;
        Cursor c = null;
        try {
            SQLiteDatabase db = getReadableDatabase();
            c = db.query(TABLE_MESSAGES,
                    new String[]{"message_id", "thread_id", "sender_name", "text",
                            "snapshot", "overrides_json", "timestamp", "is_recalled"},
                    "thread_id = ? AND sender_name = ? AND is_recalled = 0 AND text != ''",
                    new String[]{threadId, senderName != null ? senderName : ""},
                    null, null, "timestamp DESC", "1");
            if (c != null && c.moveToFirst()) {
                return fromCursor(c);
            }
            if (c != null) c.close();
            // Fallback: same thread regardless of senderName
            c = db.query(TABLE_MESSAGES,
                    new String[]{"message_id", "thread_id", "sender_name", "text",
                            "snapshot", "overrides_json", "timestamp", "is_recalled"},
                    "thread_id = ? AND is_recalled = 0 AND text != ''",
                    new String[]{threadId},
                    null, null, "timestamp DESC", "1");
            if (c != null && c.moveToFirst()) {
                return fromCursor(c);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
        return null;
    }

    public synchronized List<SavedMessage> getRecalledMessages(int limit) {
        List<SavedMessage> list = new ArrayList<>();
        Cursor c = null;
        try {
            SQLiteDatabase db = getReadableDatabase();
            c = db.query(TABLE_MESSAGES,
                    new String[]{"message_id", "thread_id", "sender_name", "text",
                            "snapshot", "overrides_json", "timestamp", "is_recalled"},
                    "is_recalled = 1 AND overrides_json != ''",
                    null, null, null,
                    "timestamp DESC",
                    String.valueOf(limit));
            if (c != null) {
                while (c.moveToNext()) {
                    list.add(fromCursor(c));
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
        return list;
    }

    /**
     * Cleans up any historical false-positive in-place recall entries (such as Reels/XMA cards
     * whose fallback text cleared on hydration without any actual isUnsent bool or unsentTimestamp).
     */
    public synchronized void cleanupFalsePositiveRecalls() {
        try {
            SQLiteDatabase db = getWritableDatabase();
            db.execSQL(
                    "UPDATE " + TABLE_MESSAGES +
                            " SET is_recalled = 0, overrides_json = '' " +
                            " WHERE is_recalled = 1 AND message_id LIKE 'mid.%' " +
                            " AND overrides_json LIKE '%\"b\":{}%' AND overrides_json LIKE '%\"l\":{}%'"
            );
        } catch (Throwable ignored) {
        }
    }

    public synchronized java.util.Set<String> getAllRecalledIds() {
        java.util.Set<String> set = new java.util.HashSet<>();
        Cursor c = null;
        try {
            SQLiteDatabase db = getReadableDatabase();
            c = db.rawQuery("SELECT message_id FROM " + TABLE_MESSAGES + " WHERE is_recalled = 1", null);
            if (c != null) {
                while (c.moveToNext()) {
                    String id = c.getString(0);
                    if (id != null && !id.isEmpty()) set.add(id);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
        return set;
    }

    public synchronized int getThreadMessageCount(String threadId) {
        if (threadId == null || threadId.isEmpty()) return 0;
        Cursor c = null;
        try {
            SQLiteDatabase db = getReadableDatabase();
            c = db.rawQuery("SELECT COUNT(*) FROM " + TABLE_MESSAGES
                    + " WHERE thread_id = ? AND (is_recalled = 0 OR overrides_json != '')",
                    new String[]{threadId});
            if (c != null && c.moveToFirst()) return c.getInt(0);
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
        return 0;
    }

    public synchronized long getOldestTimestampForThread(String threadId) {
        if (threadId == null || threadId.isEmpty()) return 0L;
        Cursor c = null;
        try {
            SQLiteDatabase db = getReadableDatabase();
            c = db.rawQuery("SELECT MIN(CASE WHEN msg_timestamp > 0 THEN msg_timestamp ELSE timestamp END) FROM "
                    + TABLE_MESSAGES + " WHERE thread_id = ? AND (is_recalled = 0 OR overrides_json != '')",
                    new String[]{threadId});
            if (c != null && c.moveToFirst()) return c.getLong(0);
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
        return 0L;
    }

    /**
     * Streams all messages in a thread ordered chronologically (oldest -> newest)
     * directly to a callback without loading all rows into RAM (safe for 100,000+ messages).
     */
    public interface RowConsumer {
        void accept(String messageId, String senderName, String text, long ts, boolean isRecalled);
    }

    public synchronized int streamThreadMessages(String threadId, RowConsumer consumer) {
        if (threadId == null || threadId.isEmpty() || consumer == null) return 0;
        Cursor c = null;
        int count = 0;
        try {
            SQLiteDatabase db = getReadableDatabase();
            c = db.rawQuery(
                    "SELECT message_id, sender_name, text, " +
                            "CASE WHEN msg_timestamp > 0 THEN msg_timestamp ELSE timestamp END AS ts, " +
                            "is_recalled " +
                            "FROM " + TABLE_MESSAGES + " " +
                            "WHERE thread_id = ? AND (is_recalled = 0 OR overrides_json != '') " +
                            "ORDER BY ts ASC, message_id ASC",
                    new String[]{threadId});
            if (c != null) {
                while (c.moveToNext()) {
                    consumer.accept(
                            c.getString(0),
                            c.getString(1),
                            c.getString(2),
                            c.getLong(3),
                            c.getInt(4) == 1
                    );
                    count++;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
        return count;
    }

    public synchronized int getTotalMessageCount() {
        Cursor c = null;
        try {
            SQLiteDatabase db = getReadableDatabase();
            c = db.rawQuery("SELECT COUNT(*) FROM " + TABLE_MESSAGES + " WHERE is_recalled = 0", null);
            if (c != null && c.moveToFirst()) {
                return c.getInt(0);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
        return 0;
    }

    private static SavedMessage fromCursor(Cursor c) {
        return new SavedMessage(
                c.getString(0),
                c.getString(1),
                c.getString(2),
                c.getString(3),
                c.getString(4),
                c.getString(5),
                c.getLong(6),
                c.getInt(7) == 1
        );
    }
}
