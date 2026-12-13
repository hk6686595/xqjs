package com.xq.assist.stats

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * 本地统计库 `xq_stats.db`：设备档案、使用会话/事件、象棋日志、同步水位。
 *
 * 全量日志与统计只落本机；MantleDB 同步状态靠 chess_log.uploaded 与 kv_meta 水位，
 * 不额外建发件箱表——设备档案每次幂等覆盖、日志按 uploaded 批量补发。
 */
class StatsDbHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    companion object {
        const val DB_NAME = "xq_stats.db"
        const val DB_VERSION = 1
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE device (
                device_id TEXT PRIMARY KEY,
                manufacturer TEXT, model TEXT, android_release TEXT, sdk_int INTEGER,
                abi TEXT, screen_w INTEGER, screen_h INTEGER, density REAL,
                version_code INTEGER, version_name TEXT, first_seen INTEGER, last_seen INTEGER
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE usage_session (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                start_ts INTEGER, end_ts INTEGER, duration_ms INTEGER,
                source TEXT, game_source TEXT, end_reason TEXT
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE usage_event (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ts INTEGER, type TEXT, game_source TEXT, engine_kind TEXT,
                side INTEGER, mode TEXT, duration_ms INTEGER, detail_json TEXT
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE chess_log (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ts INTEGER, mode TEXT, game_source TEXT, engine_kind TEXT,
                fen TEXT, best_move TEXT, notation TEXT,
                score_cp INTEGER, mate_in INTEGER, depth INTEGER, nodes INTEGER,
                elapsed_ms INTEGER, side_to_move INTEGER, perspective INTEGER,
                flipped INTEGER, piece_count INTEGER, issues_count INTEGER,
                issues_text TEXT, confidence REAL,
                uploaded INTEGER NOT NULL DEFAULT 0, created_at INTEGER
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE TABLE kv_meta (key TEXT PRIMARY KEY, value TEXT)")
        db.execSQL("CREATE INDEX idx_chess_uploaded ON chess_log(uploaded)")
        db.execSQL("CREATE INDEX idx_event_type ON usage_event(type)")
        db.execSQL("CREATE INDEX idx_session_start ON usage_session(start_ts)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // version 1：尚无历史版本。未来在此做增量迁移，不要 drop 丢用户日志。
    }

    // ---- 设备 ----

    fun upsertDevice(d: DeviceInfo) {
        val existingFirstSeen = getDevice()?.firstSeen
        val v = ContentValues().apply {
            put("device_id", d.deviceId)
            put("manufacturer", d.manufacturer)
            put("model", d.model)
            put("android_release", d.androidRelease)
            put("sdk_int", d.sdkInt)
            put("abi", d.abi)
            put("screen_w", d.screenW)
            put("screen_h", d.screenH)
            put("density", d.density)
            put("version_code", d.versionCode)
            put("version_name", d.versionName)
            put("first_seen", existingFirstSeen ?: d.firstSeen)
            put("last_seen", d.lastSeen)
        }
        writableDatabase.insertWithOnConflict(
            "device", null, v, SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    fun getDevice(): DeviceInfo? {
        val c = readableDatabase.query("device", null, null, null, null, null, "device_id LIMIT 1")
        return c.use { if (it.moveToFirst()) it.toDevice() else null }
    }

    private fun Cursor.toDevice(): DeviceInfo = DeviceInfo(
        deviceId = optString("device_id").orEmpty(),
        manufacturer = optString("manufacturer").orEmpty(),
        model = optString("model").orEmpty(),
        androidRelease = optString("android_release").orEmpty(),
        sdkInt = optInt("sdk_int") ?: 0,
        abi = optString("abi").orEmpty(),
        screenW = optInt("screen_w") ?: 0,
        screenH = optInt("screen_h") ?: 0,
        density = optFloat("density") ?: 1f,
        versionCode = optInt("version_code") ?: 0,
        versionName = optString("version_name").orEmpty(),
        firstSeen = optLong("first_seen") ?: 0L,
        lastSeen = optLong("last_seen") ?: 0L,
    )

    // ---- 会话 / 事件 ----

    fun startSession(startTs: Long, source: String, gameSource: String?): Long {
        val v = ContentValues().apply {
            put("start_ts", startTs)
            put("end_ts", null as String?)
            put("duration_ms", null as String?)
            put("source", source)
            put("game_source", gameSource)
            put("end_reason", null as String?)
        }
        return writableDatabase.insert("usage_session", null, v)
    }

    fun endSession(id: Long?, endTs: Long, durationMs: Long, reason: String) {
        if (id == null) return
        val v = ContentValues().apply {
            put("end_ts", endTs)
            put("duration_ms", durationMs)
            put("end_reason", reason)
        }
        writableDatabase.update("usage_session", v, "id=? AND end_ts IS NULL", arrayOf(id.toString()))
    }

    fun insertEvent(
        type: String,
        ts: Long,
        gameSource: String?,
        engineKind: String?,
        side: Int,
        mode: String?,
        durationMs: Long,
        detailJson: String?,
    ) {
        val v = ContentValues().apply {
            put("ts", ts)
            put("type", type)
            put("game_source", gameSource)
            put("engine_kind", engineKind)
            put("side", side)
            put("mode", mode)
            put("duration_ms", durationMs)
            put("detail_json", detailJson)
        }
        writableDatabase.insert("usage_event", null, v)
    }

    // ---- 象棋日志 ----

    fun insertChessLog(r: AnalysisRecord): Long {
        val v = ContentValues().apply {
            put("ts", r.ts)
            put("mode", r.mode)
            put("game_source", r.gameSource)
            put("engine_kind", r.engineKind)
            put("fen", r.fen)
            put("best_move", r.bestMove)
            put("notation", r.notation)
            put("score_cp", r.scoreCp)
            put("mate_in", r.mateIn)
            put("depth", r.depth)
            put("nodes", r.nodes)
            put("elapsed_ms", r.elapsedMs)
            put("side_to_move", r.sideToMove)
            put("perspective", r.perspective)
            put("flipped", if (r.flipped) 1 else 0)
            put("piece_count", r.pieceCount)
            put("issues_count", r.issuesCount)
            put("issues_text", r.issuesText)
            put("confidence", r.confidence)
            put("uploaded", 0)
            put("created_at", r.ts)
        }
        return writableDatabase.insert("chess_log", null, v)
    }

    fun pendingLogs(limit: Int): List<ChessLogRow> {
        val out = ArrayList<ChessLogRow>()
        val c = readableDatabase.query(
            "chess_log", null, "uploaded=0", null, null, null, "id ASC", limit.toString(),
        )
        c.use {
            while (it.moveToNext()) out.add(it.toChessLog())
        }
        return out
    }

    fun markLogsUploaded(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val stmt = db.compileStatement("UPDATE chess_log SET uploaded=1 WHERE id=?")
            for (id in ids) {
                stmt.bindLong(1, id)
                stmt.executeUpdateDelete()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun Cursor.toChessLog(): ChessLogRow = ChessLogRow(
        id = optLong("id") ?: 0L,
        ts = optLong("ts") ?: 0L,
        mode = optString("mode").orEmpty(),
        gameSource = optString("game_source").orEmpty(),
        engineKind = optString("engine_kind").orEmpty(),
        fen = optString("fen"),
        bestMove = optString("best_move"),
        notation = optString("notation"),
        scoreCp = optInt("score_cp"),
        mateIn = optInt("mate_in"),
        depth = optInt("depth"),
        nodes = optLong("nodes"),
        elapsedMs = optLong("elapsed_ms") ?: 0L,
        sideToMove = optInt("side_to_move") ?: 0,
        perspective = optInt("perspective") ?: 0,
        flipped = (optInt("flipped") ?: 0) != 0,
        pieceCount = optInt("piece_count") ?: 0,
        issuesCount = optInt("issues_count") ?: 0,
        issuesText = optString("issues_text"),
        confidence = optFloat("confidence"),
        uploaded = (optInt("uploaded") ?: 0) != 0,
    )

    // ---- 键值水位 ----

    fun kvGet(key: String): String? {
        val c = readableDatabase.query(
            "kv_meta", arrayOf("value"), "key=?", arrayOf(key),
            null, null, null, "1",
        )
        return c.use { if (it.moveToFirst()) it.getString(0) else null }
    }

    fun kvSet(key: String, value: String) {
        val v = ContentValues().apply {
            put("key", key)
            put("value", value)
        }
        writableDatabase.insertWithOnConflict(
            "kv_meta", null, v, SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    // ---- 本机统计 ----

    fun localStats(): LocalStats {
        val db = readableDatabase

        val pending = db.rawQuery(
            "SELECT COUNT(*) FROM chess_log WHERE uploaded=0", null,
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

        val lastLogTs = db.rawQuery(
            "SELECT MAX(ts) FROM chess_log", null,
        ).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else 0L }

        val events = ArrayList<EventRow>()
        db.query(
            "usage_event", arrayOf("id", "ts", "type"),
            null, null, null, null, "id ASC",
        ).use { c ->
            while (c.moveToNext()) {
                events.add(
                    EventRow(
                        id = c.getLong(0),
                        ts = c.getLong(1),
                        type = c.getString(2) ?: "",
                        gameSource = null, engineKind = null, side = 0,
                        mode = null, durationMs = 0L, detailJson = null,
                    ),
                )
            }
        }

        val sessions = ArrayList<SessionRow>()
        db.query(
            "usage_session", null, null, null, null, null, "id ASC",
        ).use { c ->
            while (c.moveToNext()) {
                sessions.add(
                    SessionRow(
                        id = c.optLong("id") ?: 0L,
                        startTs = c.optLong("start_ts") ?: 0L,
                        endTs = c.optLong("end_ts"),
                        durationMs = c.optLong("duration_ms"),
                        source = c.optString("source"),
                        gameSource = c.optString("game_source"),
                        endReason = c.optString("end_reason"),
                    ),
                )
            }
        }

        return StatsAggregator.aggregate(events, sessions, pending, lastLogTs)
    }

    // ---- Cursor 可空读取扩展 ----

    private fun Cursor.col(name: String): Int = getColumnIndex(name)

    private fun Cursor.optString(name: String): String? {
        val i = col(name)
        return if (i < 0 || isNull(i)) null else getString(i)
    }

    private fun Cursor.optInt(name: String): Int? {
        val i = col(name)
        return if (i < 0 || isNull(i)) null else getInt(i)
    }

    private fun Cursor.optLong(name: String): Long? {
        val i = col(name)
        return if (i < 0 || isNull(i)) null else getLong(i)
    }

    private fun Cursor.optFloat(name: String): Float? {
        val i = col(name)
        return if (i < 0 || isNull(i)) null else getFloat(i)
    }
}
