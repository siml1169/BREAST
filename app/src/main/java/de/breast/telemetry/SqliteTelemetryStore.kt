package de.breast.telemetry

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class EnforcedScheduleRecord(
    val id: Long = 0L,
    val targetDate: String,
    val dayOfWeekCode: String,
    val hcSignature: String,
    val dhwSignature: String = "",
    val startMinute: Int,
    val endMinute: Int,
    val durationMinutes: Int,
    val targetTempC: Double,
    val avgGrossCtPerKwh: Double = 0.0,
    val avgSpotNetCtPerKwh: Double = 0.0,
    val estWindowCostEuro: Double = 0.0,
    val estDailyCostEuro: Double = 0.0,
    val estElectricityKwh: Double = 0.0,
    val estAveragePowerKw: Double = 0.0,
    val estModulationPct: Double = 0.0,
    val estOutdoorTempC: Double? = null,
    val estCop: Double? = null,
    val preferenceId: String = "balanced",
    val enforcedAtIso: String,
    val status: String = STATUS_ENFORCED,
    val summaryText: String? = null,
    val physicsBreakdown: String? = null
) {
    companion object {
        const val STATUS_ENFORCED = "ENFORCED"
        const val STATUS_SUPERSEDED = "SUPERSEDED"
        const val STATUS_KEPT_BY_USER = "KEPT_BY_USER"
    }
}

interface TelemetryStore {
    suspend fun recordSnapshot(snapshot: HeatPumpTelemetrySnapshot)
    suspend fun getRecentSnapshots(limit: Int = 25000): List<HeatPumpTelemetrySnapshot>
    suspend fun getSnapshotsSince(epochSeconds: Long): List<HeatPumpTelemetrySnapshot>
    suspend fun getSnapshotsForDate(dateStr: String): List<HeatPumpTelemetrySnapshot>
    suspend fun getSnapshotCount(): Int
    suspend fun clearAll()
    suspend fun purgeSnapshotsWithSetpointAbove(thresholdC: Double): Int
    suspend fun exportAsCsv(): String
    suspend fun exportAsJson(): String
    suspend fun computeWindowAverages(limit: Int = 25000): TelemetryWindowAverage?
    suspend fun recordEnforcedSchedule(record: EnforcedScheduleRecord) {}
    suspend fun getLatestEnforcedSchedule(targetDate: String): EnforcedScheduleRecord? = null
    suspend fun getEnforcedSchedules(limit: Int = 60): List<EnforcedScheduleRecord> = emptyList()
}

data class TelemetryWindowAverage(
    val sampleCount: Int,
    val avgOutdoorTempC: Double,
    val avgSupplyTempC: Double,
    val avgReturnTempC: Double,
    val avgDeltaTC: Double,
    val avgModulationPct: Double,
    val calculatedEpochSeconds: Long = System.currentTimeMillis() / 1000L
)

class SqliteTelemetryStore(
    context: Context,
    val dbName: String = DB_NAME
) : SQLiteOpenHelper(context, dbName, null, DB_VERSION), TelemetryStore {

    companion object {
        const val DB_NAME = "breast_telemetry.db"
        const val DB_VERSION = 4

        const val TABLE_SNAPSHOTS = "telemetry_snapshots"
        const val COL_ID = "id"
        const val COL_TIMESTAMP_ISO = "timestamp_iso"
        const val COL_EPOCH_SECONDS = "epoch_seconds"
        const val COL_OUTDOOR_TEMP = "outdoor_temp"
        const val COL_SUPPLY_TEMP = "supply_temp"
        const val COL_RETURN_TEMP = "return_temp"
        const val COL_CONDENSER_TEMP = "condenser_temp"
        const val COL_SETPOINT_TEMP = "setpoint_temp"
        const val COL_MODULATION_PCT = "modulation_pct"
        const val COL_DEMAND = "demand"
        const val COL_CH_STATUS = "ch_status"
        const val COL_SPOT_GROSS_CT = "spot_gross_ct"
        const val COL_SPOT_NET_CT = "spot_net_ct"
        const val COL_DHW_TEMP = "dhw_temp"
        const val COL_REFRIGERANT_STATUS = "refrigerant_status"
        const val COL_COMPRESSOR_STARTS = "compressor_starts"

        const val TABLE_ENFORCED_SCHEDULES = "enforced_schedules"
        const val COL_SCHED_TARGET_DATE = "target_date"
        const val COL_SCHED_DAY_CODE = "day_of_week"
        const val COL_SCHED_HC_SIG = "hc_signature"
        const val COL_SCHED_DHW_SIG = "dhw_signature"
        const val COL_SCHED_START_MIN = "start_minute"
        const val COL_SCHED_END_MIN = "end_minute"
        const val COL_SCHED_DURATION_MIN = "duration_minutes"
        const val COL_SCHED_TARGET_TEMP = "target_temp_c"
        const val COL_SCHED_AVG_GROSS_CT = "avg_gross_ct"
        const val COL_SCHED_AVG_NET_CT = "avg_spot_net_ct"
        const val COL_SCHED_WIN_COST_EUR = "est_window_cost_eur"
        const val COL_SCHED_DAILY_COST_EUR = "est_daily_cost_eur"
        const val COL_SCHED_ELEC_KWH = "est_electricity_kwh"
        const val COL_SCHED_AVG_POWER_KW = "est_average_power_kw"
        const val COL_SCHED_MOD_PCT = "est_modulation_pct"
        const val COL_SCHED_OUTDOOR_TEMP = "est_outdoor_temp_c"
        const val COL_SCHED_COP = "est_cop"
        const val COL_SCHED_PREF_ID = "preference_id"
        const val COL_SCHED_ENFORCED_AT = "enforced_at_iso"
        const val COL_SCHED_STATUS = "status"
        const val COL_SCHED_SUMMARY = "summary_text"
        const val COL_SCHED_PHYSICS = "physics_breakdown"
    }

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    private fun createEnforcedSchedulesTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_ENFORCED_SCHEDULES (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_SCHED_TARGET_DATE TEXT NOT NULL,
                $COL_SCHED_DAY_CODE TEXT NOT NULL,
                $COL_SCHED_HC_SIG TEXT NOT NULL,
                $COL_SCHED_DHW_SIG TEXT NOT NULL DEFAULT '',
                $COL_SCHED_START_MIN INTEGER NOT NULL,
                $COL_SCHED_END_MIN INTEGER NOT NULL,
                $COL_SCHED_DURATION_MIN INTEGER NOT NULL,
                $COL_SCHED_TARGET_TEMP REAL NOT NULL,
                $COL_SCHED_AVG_GROSS_CT REAL NOT NULL DEFAULT 0.0,
                $COL_SCHED_AVG_NET_CT REAL NOT NULL DEFAULT 0.0,
                $COL_SCHED_WIN_COST_EUR REAL NOT NULL DEFAULT 0.0,
                $COL_SCHED_DAILY_COST_EUR REAL NOT NULL DEFAULT 0.0,
                $COL_SCHED_ELEC_KWH REAL NOT NULL DEFAULT 0.0,
                $COL_SCHED_AVG_POWER_KW REAL NOT NULL DEFAULT 0.0,
                $COL_SCHED_MOD_PCT REAL NOT NULL DEFAULT 0.0,
                $COL_SCHED_OUTDOOR_TEMP REAL,
                $COL_SCHED_COP REAL,
                $COL_SCHED_PREF_ID TEXT NOT NULL DEFAULT 'balanced',
                $COL_SCHED_ENFORCED_AT TEXT NOT NULL,
                $COL_SCHED_STATUS TEXT NOT NULL DEFAULT 'ENFORCED',
                $COL_SCHED_SUMMARY TEXT,
                $COL_SCHED_PHYSICS TEXT
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_enforced_sched_date_status ON $TABLE_ENFORCED_SCHEDULES ($COL_SCHED_TARGET_DATE, $COL_SCHED_STATUS, $COL_ID)"
        )
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_SNAPSHOTS (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_TIMESTAMP_ISO TEXT NOT NULL,
                $COL_EPOCH_SECONDS INTEGER NOT NULL,
                $COL_OUTDOOR_TEMP REAL,
                $COL_SUPPLY_TEMP REAL,
                $COL_RETURN_TEMP REAL,
                $COL_CONDENSER_TEMP REAL,
                $COL_SETPOINT_TEMP REAL,
                $COL_MODULATION_PCT REAL,
                $COL_DEMAND TEXT,
                $COL_CH_STATUS TEXT,
                $COL_SPOT_GROSS_CT REAL,
                $COL_SPOT_NET_CT REAL,
                $COL_DHW_TEMP REAL,
                $COL_REFRIGERANT_STATUS TEXT,
                $COL_COMPRESSOR_STARTS INTEGER
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_telemetry_epoch ON $TABLE_SNAPSHOTS ($COL_EPOCH_SECONDS)"
        )
        createEnforcedSchedulesTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            runCatching {
                db.execSQL("ALTER TABLE $TABLE_SNAPSHOTS ADD COLUMN $COL_DHW_TEMP REAL")
            }
        }
        if (oldVersion < 3) {
            createEnforcedSchedulesTable(db)
        }
        if (oldVersion < 4) {
            runCatching {
                db.execSQL("ALTER TABLE $TABLE_SNAPSHOTS ADD COLUMN $COL_REFRIGERANT_STATUS TEXT")
            }
            runCatching {
                db.execSQL("ALTER TABLE $TABLE_SNAPSHOTS ADD COLUMN $COL_COMPRESSOR_STARTS INTEGER")
            }
        }
    }

    override suspend fun recordSnapshot(snapshot: HeatPumpTelemetrySnapshot) = withContext(Dispatchers.IO) {
        val values = ContentValues().apply {
            put(COL_TIMESTAMP_ISO, snapshot.timestampIso)
            put(COL_EPOCH_SECONDS, snapshot.epochSeconds)
            snapshot.outdoorTempC?.let { put(COL_OUTDOOR_TEMP, it) } ?: putNull(COL_OUTDOOR_TEMP)
            snapshot.supplyTempC?.let { put(COL_SUPPLY_TEMP, it) } ?: putNull(COL_SUPPLY_TEMP)
            snapshot.returnTempC?.let { put(COL_RETURN_TEMP, it) } ?: putNull(COL_RETURN_TEMP)
            snapshot.condenserTempC?.let { put(COL_CONDENSER_TEMP, it) } ?: putNull(COL_CONDENSER_TEMP)
            snapshot.setpointTempC?.let { put(COL_SETPOINT_TEMP, it) } ?: putNull(COL_SETPOINT_TEMP)
            snapshot.modulationPct?.let { put(COL_MODULATION_PCT, it) } ?: putNull(COL_MODULATION_PCT)
            snapshot.demand?.let { put(COL_DEMAND, it) } ?: putNull(COL_DEMAND)
            snapshot.chStatus?.let { put(COL_CH_STATUS, it) } ?: putNull(COL_CH_STATUS)
            snapshot.spotPriceGrossCt?.let { put(COL_SPOT_GROSS_CT, it) } ?: putNull(COL_SPOT_GROSS_CT)
            snapshot.spotPriceNetCt?.let { put(COL_SPOT_NET_CT, it) } ?: putNull(COL_SPOT_NET_CT)
            snapshot.dhwTempC?.let { put(COL_DHW_TEMP, it) } ?: putNull(COL_DHW_TEMP)
            snapshot.refrigerantStatus?.let { put(COL_REFRIGERANT_STATUS, it) } ?: putNull(COL_REFRIGERANT_STATUS)
            snapshot.compressorStarts?.let { put(COL_COMPRESSOR_STARTS, it) } ?: putNull(COL_COMPRESSOR_STARTS)
        }
        writableDatabase.insert(TABLE_SNAPSHOTS, null, values)
        Unit
    }

    override suspend fun getRecentSnapshots(limit: Int): List<HeatPumpTelemetrySnapshot> = withContext(Dispatchers.IO) {
        val list = mutableListOf<HeatPumpTelemetrySnapshot>()
        readableDatabase.rawQuery(
            "SELECT * FROM $TABLE_SNAPSHOTS ORDER BY $COL_EPOCH_SECONDS DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(cursorToSnapshot(cursor))
            }
        }
        list.reversed() // return chronological order
    }

    override suspend fun getSnapshotsSince(epochSeconds: Long): List<HeatPumpTelemetrySnapshot> = withContext(Dispatchers.IO) {
        val list = mutableListOf<HeatPumpTelemetrySnapshot>()
        readableDatabase.rawQuery(
            "SELECT * FROM $TABLE_SNAPSHOTS WHERE $COL_EPOCH_SECONDS >= ? ORDER BY $COL_EPOCH_SECONDS ASC",
            arrayOf(epochSeconds.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(cursorToSnapshot(cursor))
            }
        }
        list
    }

    override suspend fun getSnapshotsForDate(dateStr: String): List<HeatPumpTelemetrySnapshot> = withContext(Dispatchers.IO) {
        val list = mutableListOf<HeatPumpTelemetrySnapshot>()
        readableDatabase.rawQuery(
            "SELECT * FROM $TABLE_SNAPSHOTS WHERE $COL_TIMESTAMP_ISO LIKE ? ORDER BY $COL_EPOCH_SECONDS ASC",
            arrayOf("$dateStr%")
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(cursorToSnapshot(cursor))
            }
        }
        list
    }

    override suspend fun getSnapshotCount(): Int = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM $TABLE_SNAPSHOTS", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    override suspend fun computeWindowAverages(limit: Int): TelemetryWindowAverage? = withContext(Dispatchers.IO) {
        val query = """
            SELECT 
                COUNT(*), 
                AVG($COL_OUTDOOR_TEMP), 
                AVG($COL_SUPPLY_TEMP), 
                AVG($COL_RETURN_TEMP), 
                AVG(CASE WHEN $COL_SUPPLY_TEMP IS NOT NULL AND $COL_RETURN_TEMP IS NOT NULL THEN ($COL_SUPPLY_TEMP - $COL_RETURN_TEMP) ELSE NULL END),
                AVG($COL_MODULATION_PCT)
            FROM (
                SELECT * FROM $TABLE_SNAPSHOTS 
                ORDER BY $COL_EPOCH_SECONDS DESC 
                LIMIT ?
            )
        """.trimIndent()
        readableDatabase.rawQuery(query, arrayOf(limit.toString())).use { cursor ->
            if (cursor.moveToFirst() && cursor.getInt(0) > 0) {
                TelemetryWindowAverage(
                    sampleCount = cursor.getInt(0),
                    avgOutdoorTempC = cursor.getDouble(1),
                    avgSupplyTempC = cursor.getDouble(2),
                    avgReturnTempC = cursor.getDouble(3),
                    avgDeltaTC = cursor.getDouble(4),
                    avgModulationPct = cursor.getDouble(5)
                )
            } else null
        }
    }

    override suspend fun clearAll() = withContext(Dispatchers.IO) {
        writableDatabase.delete(TABLE_SNAPSHOTS, null, null)
        Unit
    }

    suspend fun safeDevModeClearCopy(context: Context): Boolean = withContext(Dispatchers.IO) {
        try {
            val originalDbFile = context.getDatabasePath(dbName)
            val copyDbFile = java.io.File(context.cacheDir, "dev_copy_${dbName}")
            if (originalDbFile.exists()) {
                originalDbFile.copyTo(copyDbFile, overwrite = true)
            } else {
                copyDbFile.writeText("dev_test_placeholder")
            }
            // Safely delete the copy so user's real DB is never harmed
            val deleted = copyDbFile.delete()
            deleted || !copyDbFile.exists()
        } catch (e: Exception) {
            false
        }
    }

    override suspend fun purgeSnapshotsWithSetpointAbove(thresholdC: Double): Int = withContext(Dispatchers.IO) {
        writableDatabase.delete(TABLE_SNAPSHOTS, "$COL_SETPOINT_TEMP > ?", arrayOf(thresholdC.toString()))
    }

    override suspend fun exportAsCsv(): String = withContext(Dispatchers.IO) {
        val sb = StringBuilder()
        sb.appendLine(HeatPumpTelemetrySnapshot.CSV_HEADER)
        val all = getRecentSnapshots(limit = 10000)
        for (snap in all) {
            sb.appendLine(snap.toCsvRow())
        }
        sb.toString()
    }

    override suspend fun exportAsJson(): String = withContext(Dispatchers.IO) {
        val all = getRecentSnapshots(limit = 10000)
        json.encodeToString(all)
    }

    private fun cursorToSnapshot(cursor: Cursor): HeatPumpTelemetrySnapshot {
        fun getDoubleOrNull(col: String): Double? {
            val idx = cursor.getColumnIndexOrThrow(col)
            return if (cursor.isNull(idx)) null else cursor.getDouble(idx)
        }

        fun getStringOrNull(col: String): String? {
            val idx = cursor.getColumnIndexOrThrow(col)
            return if (cursor.isNull(idx)) null else cursor.getString(idx)
        }

        return HeatPumpTelemetrySnapshot(
            timestampIso = cursor.getString(cursor.getColumnIndexOrThrow(COL_TIMESTAMP_ISO)),
            epochSeconds = cursor.getLong(cursor.getColumnIndexOrThrow(COL_EPOCH_SECONDS)),
            outdoorTempC = getDoubleOrNull(COL_OUTDOOR_TEMP),
            supplyTempC = getDoubleOrNull(COL_SUPPLY_TEMP),
            returnTempC = getDoubleOrNull(COL_RETURN_TEMP),
            condenserTempC = getDoubleOrNull(COL_CONDENSER_TEMP),
            setpointTempC = getDoubleOrNull(COL_SETPOINT_TEMP),
            modulationPct = getDoubleOrNull(COL_MODULATION_PCT),
            demand = getStringOrNull(COL_DEMAND),
            chStatus = getStringOrNull(COL_CH_STATUS),
            spotPriceGrossCt = getDoubleOrNull(COL_SPOT_GROSS_CT),
            spotPriceNetCt = getDoubleOrNull(COL_SPOT_NET_CT),
            dhwTempC = cursor.getColumnIndex(COL_DHW_TEMP).takeIf { it >= 0 }?.let { if (cursor.isNull(it)) null else cursor.getDouble(it) },
            refrigerantStatus = cursor.getColumnIndex(COL_REFRIGERANT_STATUS).takeIf { it >= 0 }?.let { if (cursor.isNull(it)) null else cursor.getString(it) },
            compressorStarts = cursor.getColumnIndex(COL_COMPRESSOR_STARTS).takeIf { it >= 0 }?.let { if (cursor.isNull(it)) null else cursor.getInt(it) }
        )
    }

    override suspend fun recordEnforcedSchedule(record: EnforcedScheduleRecord) = withContext(Dispatchers.IO) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            // Skip duplicate insert if identical active ENFORCED schedule is already realized for this date
            if (record.status == EnforcedScheduleRecord.STATUS_ENFORCED) {
                var alreadyRealized = false
                db.rawQuery(
                    """
                    SELECT $COL_SCHED_HC_SIG, $COL_SCHED_DHW_SIG, $COL_SCHED_TARGET_TEMP
                    FROM $TABLE_ENFORCED_SCHEDULES
                    WHERE $COL_SCHED_TARGET_DATE = ? AND $COL_SCHED_STATUS = ?
                    ORDER BY $COL_ID DESC LIMIT 1
                    """.trimIndent(),
                    arrayOf(record.targetDate, EnforcedScheduleRecord.STATUS_ENFORCED)
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        val existingHc = cursor.getString(0)
                        val existingDhw = cursor.getString(1)
                        val existingTemp = cursor.getDouble(2)
                        alreadyRealized = existingHc == record.hcSignature &&
                            existingDhw == record.dhwSignature &&
                            kotlin.math.abs(existingTemp - record.targetTempC) < 0.05
                    }
                }
                if (alreadyRealized) {
                    db.setTransactionSuccessful()
                    return@withContext
                }
                val supersede = ContentValues().apply {
                    put(COL_SCHED_STATUS, EnforcedScheduleRecord.STATUS_SUPERSEDED)
                }
                db.update(
                    TABLE_ENFORCED_SCHEDULES,
                    supersede,
                    "$COL_SCHED_TARGET_DATE = ? AND $COL_SCHED_STATUS = ?",
                    arrayOf(record.targetDate, EnforcedScheduleRecord.STATUS_ENFORCED)
                )
            }

            val values = ContentValues().apply {
                put(COL_SCHED_TARGET_DATE, record.targetDate)
                put(COL_SCHED_DAY_CODE, record.dayOfWeekCode)
                put(COL_SCHED_HC_SIG, record.hcSignature)
                put(COL_SCHED_DHW_SIG, record.dhwSignature)
                put(COL_SCHED_START_MIN, record.startMinute)
                put(COL_SCHED_END_MIN, record.endMinute)
                put(COL_SCHED_DURATION_MIN, record.durationMinutes)
                put(COL_SCHED_TARGET_TEMP, record.targetTempC)
                put(COL_SCHED_AVG_GROSS_CT, record.avgGrossCtPerKwh)
                put(COL_SCHED_AVG_NET_CT, record.avgSpotNetCtPerKwh)
                put(COL_SCHED_WIN_COST_EUR, record.estWindowCostEuro)
                put(COL_SCHED_DAILY_COST_EUR, record.estDailyCostEuro)
                put(COL_SCHED_ELEC_KWH, record.estElectricityKwh)
                put(COL_SCHED_AVG_POWER_KW, record.estAveragePowerKw)
                put(COL_SCHED_MOD_PCT, record.estModulationPct)
                record.estOutdoorTempC?.let { put(COL_SCHED_OUTDOOR_TEMP, it) } ?: putNull(COL_SCHED_OUTDOOR_TEMP)
                record.estCop?.let { put(COL_SCHED_COP, it) } ?: putNull(COL_SCHED_COP)
                put(COL_SCHED_PREF_ID, record.preferenceId)
                put(COL_SCHED_ENFORCED_AT, record.enforcedAtIso)
                put(COL_SCHED_STATUS, record.status)
                record.summaryText?.let { put(COL_SCHED_SUMMARY, it) } ?: putNull(COL_SCHED_SUMMARY)
                record.physicsBreakdown?.let { put(COL_SCHED_PHYSICS, it) } ?: putNull(COL_SCHED_PHYSICS)
            }
            db.insert(TABLE_ENFORCED_SCHEDULES, null, values)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        Unit
    }

    override suspend fun getLatestEnforcedSchedule(targetDate: String): EnforcedScheduleRecord? = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery(
            """
            SELECT * FROM $TABLE_ENFORCED_SCHEDULES
            WHERE $COL_SCHED_TARGET_DATE = ? AND $COL_SCHED_STATUS = ?
            ORDER BY $COL_ID DESC LIMIT 1
            """.trimIndent(),
            arrayOf(targetDate, EnforcedScheduleRecord.STATUS_ENFORCED)
        ).use { cursor ->
            if (cursor.moveToFirst()) cursorToEnforcedSchedule(cursor) else null
        }
    }

    override suspend fun getEnforcedSchedules(limit: Int): List<EnforcedScheduleRecord> = withContext(Dispatchers.IO) {
        val list = mutableListOf<EnforcedScheduleRecord>()
        readableDatabase.rawQuery(
            "SELECT * FROM $TABLE_ENFORCED_SCHEDULES ORDER BY $COL_ID DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(cursorToEnforcedSchedule(cursor))
            }
        }
        list
    }

    private fun cursorToEnforcedSchedule(cursor: Cursor): EnforcedScheduleRecord {
        fun getDoubleOrNull(col: String): Double? {
            val idx = cursor.getColumnIndexOrThrow(col)
            return if (cursor.isNull(idx)) null else cursor.getDouble(idx)
        }
        fun getStringOrNull(col: String): String? {
            val idx = cursor.getColumnIndexOrThrow(col)
            return if (cursor.isNull(idx)) null else cursor.getString(idx)
        }
        return EnforcedScheduleRecord(
            id = cursor.getLong(cursor.getColumnIndexOrThrow(COL_ID)),
            targetDate = cursor.getString(cursor.getColumnIndexOrThrow(COL_SCHED_TARGET_DATE)),
            dayOfWeekCode = cursor.getString(cursor.getColumnIndexOrThrow(COL_SCHED_DAY_CODE)),
            hcSignature = cursor.getString(cursor.getColumnIndexOrThrow(COL_SCHED_HC_SIG)),
            dhwSignature = cursor.getString(cursor.getColumnIndexOrThrow(COL_SCHED_DHW_SIG)),
            startMinute = cursor.getInt(cursor.getColumnIndexOrThrow(COL_SCHED_START_MIN)),
            endMinute = cursor.getInt(cursor.getColumnIndexOrThrow(COL_SCHED_END_MIN)),
            durationMinutes = cursor.getInt(cursor.getColumnIndexOrThrow(COL_SCHED_DURATION_MIN)),
            targetTempC = cursor.getDouble(cursor.getColumnIndexOrThrow(COL_SCHED_TARGET_TEMP)),
            avgGrossCtPerKwh = cursor.getDouble(cursor.getColumnIndexOrThrow(COL_SCHED_AVG_GROSS_CT)),
            avgSpotNetCtPerKwh = cursor.getDouble(cursor.getColumnIndexOrThrow(COL_SCHED_AVG_NET_CT)),
            estWindowCostEuro = cursor.getDouble(cursor.getColumnIndexOrThrow(COL_SCHED_WIN_COST_EUR)),
            estDailyCostEuro = cursor.getDouble(cursor.getColumnIndexOrThrow(COL_SCHED_DAILY_COST_EUR)),
            estElectricityKwh = cursor.getDouble(cursor.getColumnIndexOrThrow(COL_SCHED_ELEC_KWH)),
            estAveragePowerKw = cursor.getDouble(cursor.getColumnIndexOrThrow(COL_SCHED_AVG_POWER_KW)),
            estModulationPct = cursor.getDouble(cursor.getColumnIndexOrThrow(COL_SCHED_MOD_PCT)),
            estOutdoorTempC = getDoubleOrNull(COL_SCHED_OUTDOOR_TEMP),
            estCop = getDoubleOrNull(COL_SCHED_COP),
            preferenceId = cursor.getString(cursor.getColumnIndexOrThrow(COL_SCHED_PREF_ID)),
            enforcedAtIso = cursor.getString(cursor.getColumnIndexOrThrow(COL_SCHED_ENFORCED_AT)),
            status = cursor.getString(cursor.getColumnIndexOrThrow(COL_SCHED_STATUS)),
            summaryText = getStringOrNull(COL_SCHED_SUMMARY),
            physicsBreakdown = getStringOrNull(COL_SCHED_PHYSICS)
        )
    }
}
