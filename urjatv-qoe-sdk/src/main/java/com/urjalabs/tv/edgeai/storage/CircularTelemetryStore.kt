package com.urjalabs.tv.edgeai.storage

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Flash-wear-safe Circular SQLite Store (`WAL` mode) capped strictly at [MAX_SLOTS] (500 rows, <3 MB)
 * using `slot_id = incidentSeq % 500` with `CONFLICT_REPLACE` so 8 GB eMMC STB flash can never fill up.
 */
class CircularTelemetryStore(context: Context) :
    SQLiteOpenHelper(context, "urjatv_otlp_ring.db", null, 1) {

    companion object {
        const val MAX_SLOTS = 500
        private const val TABLE = "otlp_incidents"
    }

    private var writeSeq: Long = 0L

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.execSQL("PRAGMA synchronous = NORMAL")
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE (
                slot_id INTEGER PRIMARY KEY,
                created_ms INTEGER NOT NULL,
                root_cause INTEGER NOT NULL,
                anomaly_score REAL NOT NULL,
                otlp_protobuf BLOB NOT NULL,
                diagnostic_json TEXT NOT NULL,
                uploaded INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS $TABLE")
        onCreate(db)
    }

    @Synchronized
    fun recordIncident(
        timestampMs: Long,
        rootCauseCode: Int,
        anomalyScore: Float,
        otlpProtoBytes: ByteArray,
        diagnosticJson: String
    ): Int {
        val db = writableDatabase
        if (writeSeq == 0L) {
            db.rawQuery("SELECT COUNT(*) FROM $TABLE", null).use { c ->
                if (c.moveToFirst()) writeSeq = c.getLong(0)
            }
        }
        val slotId = (writeSeq % MAX_SLOTS).toInt()
        writeSeq++

        val cv = ContentValues().apply {
            put("slot_id", slotId)
            put("created_ms", timestampMs)
            put("root_cause", rootCauseCode)
            put("anomaly_score", anomalyScore)
            put("otlp_protobuf", otlpProtoBytes)
            put("diagnostic_json", diagnosticJson)
            put("uploaded", 0)
        }
        db.insertWithOnConflict(TABLE, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        return countStoredIncidents()
    }

    fun countStoredIncidents(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM $TABLE", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }
}
