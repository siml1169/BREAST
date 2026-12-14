package de.breast.daemon

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import de.breast.api.PointTApiClient
import de.breast.api.SwitchProgramResource
import de.breast.auth.AndroidPrefsScheduleStateStore
import de.breast.auth.AndroidPrefsSpotCache
import de.breast.auth.AndroidPrefsTokenStore
import de.breast.auth.SingleKeyAuthException
import de.breast.auth.SingleKeyAuthManager
import de.breast.auth.UserSettingsStore
import de.breast.optimizer.DailySwitchSchedulePlan
import de.breast.optimizer.HolisticOptimizationConfig
import de.breast.optimizer.SwitchProgramScheduler
import de.breast.optimizer.SwitchScheduleConfig
import de.breast.optimizer.TimeWindow
import de.breast.spot.SpotPriceClient
import de.breast.spot.SpotPriceSlot
import de.breast.spot.SpotPriceSource
import de.breast.telemetry.EnforcedScheduleRecord
import de.breast.telemetry.HeatPumpTelemetrySnapshot
import de.breast.telemetry.SqliteTelemetryStore
import de.breast.telemetry.TelemetryStore
import de.breast.weather.WeatherForecastClient
import de.breast.ui.BreastI18n
import de.breast.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

@Serializable
data class ScheduleSyncState(
    val lastSyncedTodayDate: String? = null,
    val lastSyncedTomorrowDate: String? = null,
    val lastAppliedSliderTempC: Double? = null,
    val lastAppliedOperationHours: Double? = null,
    val lastAppliedBudgetEuro: Double? = null,
    val lastSyncTimestampIso: String? = null,
    val todayWindowSummary: String? = null,
    val tomorrowWindowSummary: String? = null,
    val lastRunLog: String? = null,
    val appliedScheduleSignatures: Map<String, String> = emptyMap(),
    val appliedScheduleNote: String? = null,
    val manualAdjustmentDetected: Boolean = false,
    val manualAdjustmentHint: String? = null,
    val lastAppliedSettingsSignature: String? = null,
    val appliedPreferenceId: String? = null,
    val todayPhysicsBreakdown: String? = null,
    val tomorrowPhysicsBreakdown: String? = null,
    val todayWindowEndMinute: Int? = null,
    val tomorrowWindowEndMinute: Int? = null,
    val tomorrowAppliedSliderTempC: Double? = null,
    val tomorrowAppliedOperationHours: Double? = null,
    val tomorrowAppliedPreferenceId: String? = null,
    val holidayModeStatus: de.breast.api.HolidayModeStatus? = null
)

interface ScheduleStateStore {
    suspend fun loadState(): ScheduleSyncState
    suspend fun saveState(state: ScheduleSyncState)
}

@Serializable
enum class CurrentScheduleSource {
    BREAST_DB,
    MANUAL_OVERRIDE,
    LEGACY_HP
}

@Serializable
data class ScheduleChallenge(
    val targetDate: String,
    val dayOfWeekCode: String,
    val isToday: Boolean,
    val currentSource: CurrentScheduleSource,
    val currentStartMinute: Int?,
    val currentEndMinute: Int?,
    val currentTempC: Double?,
    val currentHcSignature: String,
    val currentSummary: String?,
    val currentEstCostEuro: Double?,
    val currentDailyCostEuro: Double?,
    val currentAvgGrossCt: Double?,
    val currentElectricityKwh: Double?,
    val currentOutdoorTempC: Double?,
    val currentCop: Double?,
    val isHalfRunTimeReached: Boolean,
    val isMiddayLocked: Boolean,
    val elapsedRuntimeMinutes: Int,
    val totalCurrentMinutes: Int,
    val challengerPlan: DailySwitchSchedulePlan,
    val challengerSummary: String,
    val changeReason: String
)

@Serializable
data class HourlyCheckResult(
    val timestampIso: String,
    val checkedSpotApi: Boolean,
    val tomorrowPricesAvailable: Boolean,
    val pushedToHeatPump: Boolean,
    val syncedDates: List<String>,
    val logs: List<String>,
    val pendingChallenges: List<ScheduleChallenge> = emptyList()
)

private data class LiveHpSnapshot(
    val hcProg: SwitchProgramResource?,
    val onSetpoint: String,
    val offSetpoint: String,
    val operationMode: String?,
    val comfortTempC: Double?,
    val signaturesByDay: Map<String, String>,
    val activeHolidayMode: de.breast.api.HolidayModeStatus? = null
)

private data class TargetEvaluationResult(
    val planToSync: DailySwitchSchedulePlan? = null,
    val challenge: ScheduleChallenge? = null,
    val manualAdjustmentReason: String? = null
)

class AutoScheduleDaemon(
    private val spotClient: SpotPriceClient,
    private val pointTClient: PointTApiClient,
    private val scheduler: SwitchProgramScheduler,
    private val stateStore: ScheduleStateStore,
    private val explicitGatewayId: String? = null,
    private val dryRun: Boolean = false,
    private val telemetryStore: TelemetryStore? = null,
    private val spotSources: List<SpotPriceSource> = SpotPriceSource.ALL,
    private val weatherClient: WeatherForecastClient? = null,
    private val holisticConfig: HolisticOptimizationConfig? = null,
    private val settingsStore: UserSettingsStore? = null,
    private val onSpotSlotsFetched: ((List<SpotPriceSlot>) -> Unit)? = null
) {
    companion object {
        const val DAY_AHEAD_RELEASE_START_HOUR = 12
        private val SUMMARY_TIME_REGEX = Regex("""(\d{2}):(\d{2})\s*[–-]\s*(\d{2}):(\d{2})""")

        fun extractEndMinute(summary: String): Int? {
            val match = SUMMARY_TIME_REGEX.find(summary) ?: return null
            val eh = match.groupValues[3].toIntOrNull() ?: return null
            val em = match.groupValues[4].toIntOrNull() ?: return null
            return eh * 60 + em
        }

        internal fun formatPlanSummary(
            plan: DailySwitchSchedulePlan,
            cfg: SwitchScheduleConfig,
            holisticConfig: HolisticOptimizationConfig?
        ): String {
            val win = plan.sharedWindows.firstOrNull() ?: return "No window scheduled"
            val sh = win.startMinutes / 60
            val sm = win.startMinutes % 60
            val eh = win.endMinutes / 60
            val em = win.endMinutes % 60
            val hours = plan.plannedOperationMinutes / 60.0
            val budgetNote = if (plan.budgetCutMinutes > 0) " (budget-cut -${plan.budgetCutMinutes}m)" else ""
            val prefTitle = holisticConfig?.preference?.title ?: "Standard Window"

            val setbackLabelTemp = String.format(java.util.Locale.US, "%.1f", cfg.inactiveOffTempC)
            val isDecoupled = plan.heatingWindows != plan.dhwWindows && plan.dhwWindows.isNotEmpty()
            val spLines = if (isDecoupled) {
                val hcLines = plan.heatingSwitchPoints.joinToString("\n") { sp ->
                    val timeHm = String.format("%02d:%02d", sp.time / 60, sp.time % 60)
                    val isComfort = sp.setpoint == cfg.heatingOnSetpoint || sp.setpoint.contains("comfort", ignoreCase = true)
                    val label = if (isComfort) {
                        "comfort2 @ ${plan.targetHeatingTempC}°C (HEATING ON)"
                    } else {
                        "${sp.setpoint} @ ${setbackLabelTemp}°C (SETBACK)"
                    }
                    "    ► $timeHm  $label"
                }
                val isSunday = plan.dayOfWeekCode == "Su"
                val dhwLines = plan.dhwSwitchPoints.joinToString("\n") { sp ->
                    val timeHm = String.format("%02d:%02d", sp.time / 60, sp.time % 60)
                    val isOn = sp.setpoint == cfg.dhwOnSetpoint || sp.setpoint.equals("low", ignoreCase = true)
                    val label = if (isOn) {
                        if (isSunday) "low @ 42°C (Thermal Disinfection 11:30–13:30, Space Heating Eco)"
                        else "low @ 42°C (DHW ON)"
                    } else {
                        "off (STANDBY)"
                    }
                    "    ► $timeHm  $label"
                }
                "  ► Space Heating (HC1):\n$hcLines\n  ► Hot Water (DHW1):\n$dhwLines"
            } else {
                plan.heatingSwitchPoints.joinToString("\n") { sp ->
                    val timeHm = String.format("%02d:%02d", sp.time / 60, sp.time % 60)
                    val isComfort = sp.setpoint == cfg.heatingOnSetpoint || sp.setpoint.contains("comfort", ignoreCase = true)
                    val label = if (isComfort) {
                        "comfort2 @ ${plan.targetHeatingTempC}°C (HEATING ON)  •  DHW low @ 42°C"
                    } else {
                        "${sp.setpoint} @ ${setbackLabelTemp}°C (SETBACK)  •  DHW off"
                    }
                    "  ► $timeHm  $label"
                }
            }

            val costInfo = if (plan.estimatedDailyTotalCostEuro > plan.estimatedDailyCostEuro + 0.02) {
                String.format(
                    java.util.Locale.US,
                    "Est. %.2f € win (%.2f € 24h)",
                    plan.estimatedDailyCostEuro,
                    plan.estimatedDailyTotalCostEuro
                )
            } else {
                String.format(java.util.Locale.US, "Est. %.2f €", plan.estimatedDailyCostEuro)
            }

            val ecoNote = if (plan.estimatedSetbackHeatingElectricityKwh > 0.1) {
                String.format(java.util.Locale.US, " + %.1f Eco", plan.estimatedSetbackHeatingElectricityKwh)
            } else ""

            val modInfo = if (plan.estimatedDhwElectricityKwh > 0.05) {
                val chKwh = plan.estimatedElectricityKwh
                val winTotalKwh = chKwh + plan.estimatedDhwElectricityKwh
                String.format(
                    java.util.Locale.US,
                    " (%.1f kWh: %.1f CH + %.1f DHW%s • %.1f kWh 24h @ ~%.0f%% mod)",
                    winTotalKwh,
                    chKwh,
                    plan.estimatedDhwElectricityKwh,
                    ecoNote,
                    plan.estimatedDailyTotalElectricityKwh,
                    plan.estimatedModulationPct
                )
            } else if (plan.estimatedDailyTotalElectricityKwh > plan.estimatedElectricityKwh + 0.05) {
                String.format(
                    java.util.Locale.US,
                    " (%.1f kWh win%s • %.1f kWh 24h @ ~%.0f%% mod)",
                    plan.estimatedElectricityKwh,
                    ecoNote,
                    plan.estimatedDailyTotalElectricityKwh,
                    plan.estimatedModulationPct
                )
            } else if (plan.estimatedElectricityKwh > 0.0) {
                String.format(java.util.Locale.US, " (%.1f kWh @ ~%.0f%% mod)", plan.estimatedElectricityKwh, plan.estimatedModulationPct)
            } else ""

            return String.format(
                "%02d:%02d – %02d:%02d  (%.1f h%s)  •  %s\nAvg %.1f ct/kWh gross  •  %s%s  •  Target %.1f °C\nTranslated Switch Points:\n%s",
                sh, sm, eh, em, hours, budgetNote, prefTitle,
                win.averageGrossCtPerKwh,
                costInfo,
                modInfo,
                plan.targetHeatingTempC,
                spLines
            )
        }

        fun extractEndMinuteFromSignature(sig: String): Int? {
            if (sig.isBlank()) return null
            val parsed = sig.split(";").mapNotNull { part ->
                val kv = part.split(":")
                if (kv.size == 2) {
                    val min = kv[0].trim().toIntOrNull()
                    val sp = kv[1].trim()
                    if (min != null) min to sp else null
                } else null
            }.sortedBy { it.first }
            val ecoIdx = parsed.indexOfLast {
                it.second.equals("eco", ignoreCase = true) || it.second.equals("off", ignoreCase = true)
            }
            return if (ecoIdx > 0) parsed[ecoIdx].first else null
        }

        /**
         * Promotes yesterday's Day-Ahead Tomorrow slot into Today's slot after midnight (or restores
         * Today/Tomorrow from SQLite enforced_schedules if available) and drops stale past-day
         * window cards so UI panels and early daemon returns never remain stuck on yesterday's date.
         */
        fun reconcileStateForDay(
            state: ScheduleSyncState,
            todayStr: String,
            tomorrowStr: String,
            dbTodayRecord: EnforcedScheduleRecord? = null,
            dbTomorrowRecord: EnforcedScheduleRecord? = null
        ): ScheduleSyncState {
            val todayAlreadyCurrent = state.lastSyncedTodayDate == todayStr
            val promotedFromTomorrow = !todayAlreadyCurrent && state.lastSyncedTomorrowDate == todayStr

            val nextTodayDate: String?
            val nextTodaySummary: String?
            val nextTodayPhysics: String?
            val nextTodayEndMin: Int?
            var nextTempC = state.lastAppliedSliderTempC
            var nextHours = state.lastAppliedOperationHours
            var nextPrefId = state.appliedPreferenceId

            when {
                todayAlreadyCurrent -> {
                    nextTodayDate = todayStr
                    nextTodaySummary = state.todayWindowSummary ?: dbTodayRecord?.summaryText
                    nextTodayPhysics = state.todayPhysicsBreakdown ?: dbTodayRecord?.physicsBreakdown
                    nextTodayEndMin = state.todayWindowEndMinute ?: dbTodayRecord?.endMinute
                    if (dbTodayRecord != null) {
                        nextTempC = dbTodayRecord.targetTempC
                        nextPrefId = dbTodayRecord.preferenceId
                    }
                }
                promotedFromTomorrow -> {
                    nextTodayDate = todayStr
                    nextTodaySummary = state.tomorrowWindowSummary ?: dbTodayRecord?.summaryText
                    nextTodayPhysics = state.tomorrowPhysicsBreakdown ?: dbTodayRecord?.physicsBreakdown
                    nextTodayEndMin = state.tomorrowWindowEndMinute ?: dbTodayRecord?.endMinute
                    nextTempC = dbTodayRecord?.targetTempC ?: state.tomorrowAppliedSliderTempC ?: state.lastAppliedSliderTempC
                    nextHours = state.tomorrowAppliedOperationHours ?: state.lastAppliedOperationHours
                    nextPrefId = dbTodayRecord?.preferenceId ?: state.tomorrowAppliedPreferenceId ?: state.appliedPreferenceId
                }
                dbTodayRecord != null -> {
                    nextTodayDate = todayStr
                    nextTodaySummary = dbTodayRecord.summaryText
                    nextTodayPhysics = dbTodayRecord.physicsBreakdown
                    nextTodayEndMin = dbTodayRecord.endMinute
                    nextTempC = dbTodayRecord.targetTempC
                    nextPrefId = dbTodayRecord.preferenceId
                }
                else -> {
                    nextTodayDate = null
                    nextTodaySummary = null
                    nextTodayPhysics = null
                    nextTodayEndMin = null
                }
            }

            val tomorrowAlreadyCurrent = state.lastSyncedTomorrowDate == tomorrowStr
            val nextTomorrowDate: String?
            val nextTomorrowSummary: String?
            val nextTomorrowPhysics: String?
            val nextTomorrowEndMin: Int?
            val nextTomorrowTempC: Double?
            val nextTomorrowHours: Double?
            val nextTomorrowPrefId: String?

            when {
                tomorrowAlreadyCurrent -> {
                    nextTomorrowDate = tomorrowStr
                    nextTomorrowSummary = state.tomorrowWindowSummary ?: dbTomorrowRecord?.summaryText
                    nextTomorrowPhysics = state.tomorrowPhysicsBreakdown ?: dbTomorrowRecord?.physicsBreakdown
                    nextTomorrowEndMin = state.tomorrowWindowEndMinute ?: dbTomorrowRecord?.endMinute
                    nextTomorrowTempC = dbTomorrowRecord?.targetTempC ?: state.tomorrowAppliedSliderTempC
                    nextTomorrowHours = state.tomorrowAppliedOperationHours
                    nextTomorrowPrefId = dbTomorrowRecord?.preferenceId ?: state.tomorrowAppliedPreferenceId
                }
                dbTomorrowRecord != null -> {
                    nextTomorrowDate = tomorrowStr
                    nextTomorrowSummary = dbTomorrowRecord.summaryText
                    nextTomorrowPhysics = dbTomorrowRecord.physicsBreakdown
                    nextTomorrowEndMin = dbTomorrowRecord.endMinute
                    nextTomorrowTempC = dbTomorrowRecord.targetTempC
                    nextTomorrowHours = null
                    nextTomorrowPrefId = dbTomorrowRecord.preferenceId
                }
                else -> {
                    nextTomorrowDate = null
                    nextTomorrowSummary = null
                    nextTomorrowPhysics = null
                    nextTomorrowEndMin = null
                    nextTomorrowTempC = null
                    nextTomorrowHours = null
                    nextTomorrowPrefId = null
                }
            }

            return state.copy(
                lastSyncedTodayDate = nextTodayDate,
                lastSyncedTomorrowDate = nextTomorrowDate,
                lastAppliedSliderTempC = nextTempC,
                lastAppliedOperationHours = nextHours,
                todayWindowSummary = nextTodaySummary,
                tomorrowWindowSummary = nextTomorrowSummary,
                todayPhysicsBreakdown = nextTodayPhysics,
                tomorrowPhysicsBreakdown = nextTomorrowPhysics,
                todayWindowEndMinute = nextTodayEndMin,
                tomorrowWindowEndMinute = nextTomorrowEndMin,
                appliedPreferenceId = nextPrefId,
                tomorrowAppliedSliderTempC = nextTomorrowTempC,
                tomorrowAppliedOperationHours = nextTomorrowHours,
                tomorrowAppliedPreferenceId = nextTomorrowPrefId
            )
        }
    }

    suspend fun runHourlyCheckCycle(
        now: ZonedDateTime = ZonedDateTime.now(SpotPriceClient.BERLIN_ZONE),
        forcePush: Boolean = false,
        interactiveChallengeCheck: Boolean = false,
        approvedChallengeDates: Set<String> = emptySet()
    ): HourlyCheckResult {
        val logs = mutableListOf<String>()
        val nowIso = now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val today = now.toLocalDate()
        val tomorrow = today.plusDays(1)
        val todayStr = today.toString()
        val tomorrowStr = tomorrow.toString()

        // 1. Online Adaptive Thermal Observer: Calibrate Hbld and cooldown rate from recent nocturnal setback
        var effectiveHolisticConfig = holisticConfig
        var liveReturnTempC: Double? = null
        var liveOutdoorTempC: Double? = null
        var liveDhwTankTempC: Double? = null
        if (telemetryStore != null && settingsStore != null) {
            val snapshots = telemetryStore.getRecentSnapshots(limit = 2500)
            val latestSnap = snapshots.lastOrNull()
            // Exclude DHW/disinfection coil return temps (36-66°C) so screed model never collapses to 0% mod
            liveReturnTempC = HeatPumpTelemetrySnapshot.extractCleanScreedReturnTempC(snapshots)
            liveOutdoorTempC = latestSnap?.outdoorTempC
            liveDhwTankTempC = latestSnap?.dhwTempC
            val observer = de.breast.telemetry.AdaptiveThermalObserver(
                latitude = settingsStore.weatherLatitude,
                longitude = settingsStore.weatherLongitude
            )
            val calib = observer.performOnlineCalibration(snapshots, settingsStore)
            if (calib != null) {
                logs.add("[$nowIso] ${calib.logMessage}")
            }
            effectiveHolisticConfig = settingsStore.buildHolisticOptimizationConfig(
                liveStartingReturnTempC = liveReturnTempC,
                liveOutdoorTempC = liveOutdoorTempC,
                liveDhwTankTempC = liveDhwTankTempC
            )
        }

        val rawState = stateStore.loadState()
        val dbTodayRecord = telemetryStore?.getLatestEnforcedSchedule(todayStr)
        val dbTomorrowRecord = telemetryStore?.getLatestEnforcedSchedule(tomorrowStr)
        val state = reconcileStateForDay(
            state = rawState,
            todayStr = todayStr,
            tomorrowStr = tomorrowStr,
            dbTodayRecord = dbTodayRecord,
            dbTomorrowRecord = dbTomorrowRecord
        )
        if (state != rawState) {
            stateStore.saveState(state)
        }

        val cfg = scheduler.config
        val currentSignature = "${cfg.targetHeatingTempC}_${cfg.inactiveOffTempC}_${cfg.targetOperationHoursPerDay}_${effectiveHolisticConfig?.preference?.id}_${effectiveHolisticConfig?.buildingLossKwPerK}_${effectiveHolisticConfig?.targetDailyRuntimeHours}_${effectiveHolisticConfig?.dailyBudgetEuro}_${cfg.dailyBudgetEuro}_${effectiveHolisticConfig?.eheaterEnabled}_${effectiveHolisticConfig?.eheaterBivalenceTempC}_${effectiveHolisticConfig?.eheaterMaxPowerWithCompKw}_${effectiveHolisticConfig?.eheaterDelayKMin}"
        val settingsChanged = state.lastAppliedSettingsSignature != currentSignature

        // If a manual adjustment was previously detected on the heat pump, pause background runs until resolved in foreground
        if (state.manualAdjustmentDetected && !forcePush && !interactiveChallengeCheck) {
            val hint = state.manualAdjustmentHint ?: "manual adjustment detected, no further change"
            logs.add("[$nowIso] $hint (Auto-sync paused to preserve manual edits on the heat pump).")
            return HourlyCheckResult(
                timestampIso = nowIso,
                checkedSpotApi = false,
                tomorrowPricesAvailable = state.lastSyncedTomorrowDate == tomorrowStr,
                pushedToHeatPump = false,
                syncedDates = emptyList(),
                logs = logs
            )
        }

        // Strict Background Rule: once per day on Day-Ahead publish (>= 12:00 CET) + missed-day catch-up.
        // Database is primary source of truth for already-realized schedules, with ScheduleSyncState fallback for upgrades.
        val todayAlreadyAppliedInStore = (dbTodayRecord != null) || (state.lastSyncedTodayDate == todayStr || state.lastSyncedTomorrowDate == todayStr)
        val tomorrowAlreadyAppliedInStore = (dbTomorrowRecord != null) || (state.lastSyncedTomorrowDate == tomorrowStr)

        val todayAlreadyApplied = !forcePush && !interactiveChallengeCheck && todayAlreadyAppliedInStore
        val needsTodaySync = forcePush || interactiveChallengeCheck || !todayAlreadyApplied

        val isDynamic = spotClient.tariffConfig.pricingModel == de.breast.spot.TariffPricingModel.DYNAMIC_SPOT
        val tomorrowPricesReady = !isDynamic || now.hour >= DAY_AHEAD_RELEASE_START_HOUR
        val tomorrowAlreadyApplied = !forcePush && !interactiveChallengeCheck && tomorrowAlreadyAppliedInStore
        val needsTomorrowSync = (forcePush || interactiveChallengeCheck || tomorrowPricesReady) && !tomorrowAlreadyApplied

        val todayDayCode = SwitchProgramScheduler.toBoschDayOfWeek(today.dayOfWeek)
        val tomorrowDayCode = SwitchProgramScheduler.toBoschDayOfWeek(tomorrow.dayOfWeek)
        val currentMinuteOfDay = now.hour * 60 + now.minute

        // Midday Lock & Half-Runtime Protection
        val isMiddayLocked = SwitchProgramScheduler.isMiddayLocked(now.hour)
        val existingTodayWindowsFromState = when {
            dbTodayRecord != null -> listOf(
                TimeWindow(
                    startMinutes = dbTodayRecord.startMinute,
                    endMinutes = dbTodayRecord.endMinute,
                    date = dbTodayRecord.targetDate,
                    dayOfWeekCode = dbTodayRecord.dayOfWeekCode
                )
            )
            state.lastSyncedTomorrowDate == todayStr -> SwitchProgramScheduler.parseWindowsFromSummary(state.tomorrowWindowSummary)
            state.lastSyncedTodayDate == todayStr -> SwitchProgramScheduler.parseWindowsFromSummary(state.todayWindowSummary)
            else -> state.appliedScheduleSignatures[todayDayCode]?.let { sig ->
                val endMin = extractEndMinuteFromSignature(sig)
                val startMin = sig.split(";").firstOrNull()?.substringBefore(":")?.toIntOrNull()
                if (startMin != null && endMin != null && endMin > startMin) {
                    listOf(TimeWindow(startMin, endMin, todayStr, todayDayCode))
                } else emptyList()
            }.orEmpty()
        }
        val isTodayHalfRunReached = SwitchProgramScheduler.isHalfRunTimeReached(
            windows = existingTodayWindowsFromState,
            currentMinuteOfDay = currentMinuteOfDay
        )
        val isTodayLocked = isMiddayLocked || isTodayHalfRunReached
        val todayExplicitlyApproved = todayStr in approvedChallengeDates
        val effectiveNeedsTodaySync = when {
            todayExplicitlyApproved -> true
            interactiveChallengeCheck && !isMiddayLocked -> true
            isTodayLocked -> {
                val winDesc = existingTodayWindowsFromState.firstOrNull()?.let { w ->
                    String.format("%02d:%02d - %02d:%02d (%d min)", w.startMinutes / 60, w.startMinutes % 60, w.endMinutes / 60, w.endMinutes % 60, w.durationMinutes)
                }
                val winNote = winDesc?.let { " ($it)" } ?: ""
                val reason = if (isMiddayLocked) {
                    "Midday Lock active (>= 12:00 CET, current hour=${now.hour})"
                } else {
                    "Half of runtime reached (${currentMinuteOfDay / 60}:${String.format("%02d", currentMinuteOfDay % 60)})"
                }
                logs.add(
                    "[$nowIso] $reason. Today's ($todayStr, $todayDayCode) schedule$winNote is locked and will not be modified. Only updating tomorrow's schedule."
                )
                false
            }
            else -> needsTodaySync
        }

        if (!effectiveNeedsTodaySync && !needsTomorrowSync && !interactiveChallengeCheck) {
            val note = state.appliedScheduleNote?.let { " [Noted: $it]" } ?: ""
            logs.add(
                "[$nowIso] Schedule already applied & noted$note (today=$todayStr, tomorrowSynced=${if (tomorrowAlreadyAppliedInStore) tomorrowStr else (if (isDynamic) "pending 12:00" else "ready")})."
            )
            return HourlyCheckResult(
                timestampIso = nowIso,
                checkedSpotApi = false,
                tomorrowPricesAvailable = tomorrowAlreadyAppliedInStore,
                pushedToHeatPump = false,
                syncedDates = emptyList(),
                logs = logs
            )
        }

        if (isDynamic) {
            logs.add("[$nowIso] Checking EPEX Spot Day-Ahead prices (sources=${spotSources.joinToString { it.id }}, hour=${now.hour}:00)...")
        } else {
            logs.add("[$nowIso] Composing prices for ${spotClient.tariffConfig.pricingModel.displayName}...")
        }
        val spotSlots = spotClient.fetchDayAheadPrices(today, tomorrow, spotSources)
        if (spotSlots.isNotEmpty()) {
            runCatching { onSpotSlotsFetched?.invoke(spotSlots) }
        }

        val resolvedGatewayOrNull = explicitGatewayId ?: if (!dryRun) {
            runCatching { pointTClient.getGateways().firstOrNull()?.deviceId }.getOrNull()
        } else {
            "DRY_RUN_GATEWAY"
        }
        val isDryRunEffective = dryRun || (resolvedGatewayOrNull == null)
        val gatewayId = resolvedGatewayOrNull ?: "DRY_RUN_GATEWAY"

        val store = telemetryStore
        if (resolvedGatewayOrNull != null && !isDryRunEffective && store != null) {
            runCatching {
                val nowSec = now.toInstant().epochSecond
                val currentSpot = spotSlots.firstOrNull { slot ->
                    nowSec in slot.startEpochSeconds until slot.endEpochSeconds
                }
                val snap = pointTClient.getHeatPumpTelemetry(
                    gatewayId = gatewayId,
                    spotPriceGrossCt = currentSpot?.totalGrossCtPerKwh,
                    spotPriceNetCt = currentSpot?.spotNetCtPerKwh
                )
                store.recordSnapshot(snap)
                logs.add(
                    "[$nowIso] Telemetry logged: Outdoor=${snap.outdoorTempC ?: "?"}°C, Supply=${snap.supplyTempC ?: "?"}°C, " +
                        "Return=${snap.returnTempC ?: "?"}°C (ΔT=${String.format("%.1f", snap.deltaTempC ?: 0.0)}K), " +
                        "Mod=${snap.modulationPct?.toInt() ?: 0}%, Demand=${snap.demand ?: "idle"}"
                )
            }.onFailure { err ->
                logs.add("[$nowIso] Telemetry logging notice: ${err.message}")
            }
        }

        // 2. Online Adaptive Power Observer: Learn compressor electrical power strictly from completed
        // yesterday's Bosch eMon energy / Berlin-local runtime (never partial mid-day today, which
        // previously ping-ponged lastLearnedPowerDate and polluted estimatedPowerKw).
        val currentSettingsStore = settingsStore
        if (resolvedGatewayOrNull != null && !isDryRunEffective && store != null && currentSettingsStore != null) {
            runCatching {
                val powerObserver = de.breast.telemetry.AdaptivePowerObserver()
                val completedYesterday = today.minusDays(1)
                val powerCalib = powerObserver.performOnlineCalibration(
                    targetDate = completedYesterday,
                    snapshots = store.getRecentSnapshots(limit = 2500),
                    pointTClient = pointTClient,
                    gatewayId = gatewayId,
                    store = currentSettingsStore,
                    forceRecalibrate = forcePush
                )
                if (powerCalib != null) {
                    logs.add("[$nowIso] ${powerCalib.logMessage}")
                    effectiveHolisticConfig = currentSettingsStore.buildHolisticOptimizationConfig(
                        liveStartingReturnTempC = liveReturnTempC,
                        liveOutdoorTempC = liveOutdoorTempC,
                        liveDhwTankTempC = liveDhwTankTempC
                    )
                }
            }.onFailure { err ->
                logs.add("[$nowIso] Adaptive power calibration notice: ${err.message}")
            }
        }

        val todayComplete = scheduler.hasCompleteDayPrices(today, spotSlots)
        val tomorrowComplete = scheduler.hasCompleteDayPrices(tomorrow, spotSlots)

        val weatherForecast = weatherClient?.let { client ->
            runCatching { client.fetchHourlyForecast(today, 2) }.getOrDefault(emptyList())
        } ?: emptyList()

        // Resolve yesterday's end minute for inter-day thermal continuity across BOTH today & tomorrow optimizations
        val yesterdayDate = today.minusDays(1)
        val yesterdayStr = yesterdayDate.toString()
        val yesterdayDayCode = SwitchProgramScheduler.toBoschDayOfWeek(yesterdayDate.dayOfWeek)
        val dbYesterdayRecord = telemetryStore?.getLatestEnforcedSchedule(yesterdayStr)
        val yesterdayEndMinute = dbYesterdayRecord?.endMinute
            ?: if (state.lastSyncedTodayDate == yesterdayStr) {
                state.todayWindowEndMinute ?: state.todayWindowSummary?.let { extractEndMinute(it) }
            } else {
                state.appliedScheduleSignatures[yesterdayDayCode]?.let { extractEndMinuteFromSignature(it) }
            }

        val existingTodayEndMinute = existingTodayWindowsFromState.lastOrNull()?.endMinutes
            ?: state.todayWindowEndMinute
            ?: if (state.lastSyncedTomorrowDate == todayStr) state.tomorrowWindowEndMinute else null
            ?: state.todayWindowSummary?.let { extractEndMinute(it) }

        val todayConfig = effectiveHolisticConfig?.copy(
            liveStartingReturnTempC = liveReturnTempC,
            previousDayWindowEndMinute = yesterdayEndMinute
        )
        val shouldBuildToday = todayComplete && (
            todayExplicitlyApproved ||
                !isTodayLocked ||
                (interactiveChallengeCheck && !isMiddayLocked) ||
                state.todayWindowSummary == null
            )
        val todayPlan = if (shouldBuildToday) {
            scheduler.buildDailySwitchSchedule(today, spotSlots, weatherForecast, todayConfig)
        } else null

        val tomorrowPrefEndMin = if (todayExplicitlyApproved || (!isTodayLocked && (!interactiveChallengeCheck || !todayAlreadyAppliedInStore))) {
            todayPlan?.heatingWindows?.lastOrNull()?.endMinutes ?: existingTodayEndMinute
        } else {
            existingTodayEndMinute
        }

        var tomorrowPlan: DailySwitchSchedulePlan? = null
        if (tomorrowComplete && (tomorrowPricesReady || forcePush || needsTomorrowSync || interactiveChallengeCheck)) {
            val tomorrowConfig = effectiveHolisticConfig?.copy(
                liveStartingReturnTempC = liveReturnTempC,
                previousDayWindowEndMinute = tomorrowPrefEndMin
            )
            tomorrowPlan = scheduler.buildDailySwitchSchedule(tomorrow, spotSlots, weatherForecast, tomorrowConfig)
            if (tomorrowPlan != null) {
                val priceNote = if (isDynamic) "Tomorrow's ($tomorrowStr) Day-Ahead prices published!" else "Tomorrow's ($tomorrowStr) ${spotClient.tariffConfig.pricingModel.displayName} schedule compiled!"
                logs.add("[$nowIso] $priceNote Computed holistic schedule window.")
            }
        } else if (tomorrowPricesReady && !tomorrowComplete) {
            logs.add("[$nowIso] Tomorrow's ($tomorrowStr) Day-Ahead prices not yet published (12:00-15:00 window). Will retry next hour.")
        }

        if (!dryRun && resolvedGatewayOrNull == null) {
            logs.add("[$nowIso] Notice: Could not connect to Bosch gateway (SingleKey ID session expired or offline). Evaluated schedule in preview mode.")
        }

        // Inspect live Bosch HP schedule so we can detect manual adjustments AND compare against DB
        val liveHpSnapshot = if (!isDryRunEffective) {
            runCatching { inspectLiveHpSnapshot(gatewayId, today) }.getOrNull()
        } else null

        // Reconcile half-runtime lock against live HP if DB/state didn't know about a running HP window
        val liveTodayWindowsFromHp = liveHpSnapshot?.hcProg?.let { prog ->
            SwitchProgramScheduler.parseWindowsFromSwitchPoints(prog.switchPoints, todayDayCode, liveHpSnapshot.onSetpoint)
        }.orEmpty()
        val effectiveExistingTodayWindows = if (existingTodayWindowsFromState.isNotEmpty()) existingTodayWindowsFromState else liveTodayWindowsFromHp
        val liveTodayHalfRunReached = SwitchProgramScheduler.isHalfRunTimeReached(effectiveExistingTodayWindows, currentMinuteOfDay)

        val latestHolidayStatus = liveHpSnapshot?.activeHolidayMode ?: state.holidayModeStatus
        val isTodayHoliday = !forcePush && liveHpSnapshot?.activeHolidayMode?.isHolidayOn(today, today) == true
        val isTomorrowHoliday = !forcePush && liveHpSnapshot?.activeHolidayMode?.isHolidayOn(tomorrow, today) == true
        val tomorrowHolidayPeriod = liveHpSnapshot?.activeHolidayMode?.activePeriodOn(tomorrow)
        val todayHolidayPeriod = liveHpSnapshot?.activeHolidayMode?.activePeriodOn(today)

        val plansToSync = mutableListOf<DailySwitchSchedulePlan>()
        val pendingChallenges = mutableListOf<ScheduleChallenge>()

        if (interactiveChallengeCheck) {
            // Check Today (only before midday OR if explicitly approved OR manual HP edit on today)
            val hpTodaySig = liveHpSnapshot?.signaturesByDay?.get(todayDayCode).orEmpty()
            val expectedTodaySig = dbTodayRecord?.hcSignature ?: state.appliedScheduleSignatures[todayDayCode]
            val manualOnToday = liveHpSnapshot != null && expectedTodaySig != null && (
                (hpTodaySig.isNotBlank() && hpTodaySig != expectedTodaySig) ||
                    (liveHpSnapshot.operationMode != null && !liveHpSnapshot.operationMode.equals("auto", ignoreCase = true))
                )
            if (isTodayHoliday) {
                logs.add("[$nowIso] Today ($todayStr) is inside Bosch Holiday Mode (${liveHpSnapshot?.activeHolidayMode?.summary}). Skipping today's schedule sync.")
            } else if (todayPlan != null && (todayExplicitlyApproved || !isMiddayLocked || manualOnToday)) {
                val evalToday = evaluateTargetForChallenge(
                    targetDate = todayStr,
                    dayOfWeekCode = todayDayCode,
                    isToday = true,
                    candidatePlan = todayPlan,
                    dbRecord = dbTodayRecord,
                    liveHp = liveHpSnapshot,
                    expectedSigFromState = expectedTodaySig,
                    legacySummary = if (state.lastSyncedTomorrowDate == todayStr) state.tomorrowWindowSummary else if (state.lastSyncedTodayDate == todayStr) state.todayWindowSummary else null,
                    legacyTempC = state.lastAppliedSliderTempC,
                    existingWindows = effectiveExistingTodayWindows,
                    isHalfRunReached = liveTodayHalfRunReached,
                    isMiddayLocked = isMiddayLocked,
                    currentMinuteOfDay = currentMinuteOfDay,
                    settingsChanged = settingsChanged,
                    approvedChallengeDates = approvedChallengeDates,
                    cfg = cfg,
                    holisticConfig = effectiveHolisticConfig,
                    nowIso = nowIso,
                    logs = logs
                )
                evalToday.planToSync?.let { plansToSync.add(it) }
                evalToday.challenge?.let { pendingChallenges.add(it) }
            }

            // Check Tomorrow when Day-Ahead / pricing is available (unless tomorrow falls in Bosch Holiday Mode)
            if (isTomorrowHoliday) {
                logs.add("[$nowIso] Tomorrow ($tomorrowStr) is inside Bosch Holiday Mode (${tomorrowHolidayPeriod?.let { "${it.startDate} – ${it.endDate}, ${it.formatBrief()}" } ?: liveHpSnapshot?.activeHolidayMode?.summary}). Skipping tomorrow's schedule push.")
            } else if (tomorrowPlan != null) {
                val expectedTomorrowSig = dbTomorrowRecord?.hcSignature ?: state.appliedScheduleSignatures[tomorrowDayCode]
                val evalTomorrow = evaluateTargetForChallenge(
                    targetDate = tomorrowStr,
                    dayOfWeekCode = tomorrowDayCode,
                    isToday = false,
                    candidatePlan = tomorrowPlan,
                    dbRecord = dbTomorrowRecord,
                    liveHp = liveHpSnapshot,
                    expectedSigFromState = expectedTomorrowSig,
                    legacySummary = if (state.lastSyncedTomorrowDate == tomorrowStr) state.tomorrowWindowSummary else null,
                    legacyTempC = state.lastAppliedSliderTempC,
                    existingWindows = emptyList(),
                    isHalfRunReached = false,
                    isMiddayLocked = false,
                    currentMinuteOfDay = currentMinuteOfDay,
                    settingsChanged = settingsChanged,
                    approvedChallengeDates = approvedChallengeDates,
                    cfg = cfg,
                    holisticConfig = effectiveHolisticConfig,
                    nowIso = nowIso,
                    logs = logs
                )
                evalTomorrow.planToSync?.let { plansToSync.add(it) }
                evalTomorrow.challenge?.let { pendingChallenges.add(it) }
            }
        } else {
            // Non-interactive (background cron / direct unit-test calls)
            if (!isTodayHoliday && todayPlan != null && effectiveNeedsTodaySync && (!isTodayHalfRunReached || todayExplicitlyApproved)) {
                plansToSync.add(todayPlan)
            }
            if (isTomorrowHoliday) {
                logs.add("[$nowIso] Tomorrow ($tomorrowStr) is inside Bosch Holiday Mode (${tomorrowHolidayPeriod?.let { "${it.startDate} – ${it.endDate}, ${it.formatBrief()}" } ?: liveHpSnapshot?.activeHolidayMode?.summary}). Skipping tomorrow's schedule push.")
            } else if (tomorrowPlan != null && (forcePush || needsTomorrowSync)) {
                plansToSync.add(tomorrowPlan)
            }

            // Background safety: verify HP isn't in Bosch Holiday/Vacation mode and hasn't been manually modified
            if (!isDryRunEffective && !forcePush && liveHpSnapshot != null) {
                val holiday = liveHpSnapshot.activeHolidayMode
                if (isTodayHoliday && holiday != null) {
                    val todayHolidaySummary = todayHolidayPeriod?.let {
                        "🏖 Bosch Holiday Mode (${it.startDate} – ${it.endDate})\n${it.formatBrief()}"
                    } ?: "🏖 ${holiday.summary}"
                    val tomorrowHolidaySummary = tomorrowHolidayPeriod?.let {
                        "🏖 Bosch Holiday Mode (${it.startDate} – ${it.endDate})\n${it.formatBrief()}"
                    } ?: state.tomorrowWindowSummary
                    logs.add("[$nowIso] Bosch Holiday/Vacation Mode active (${holiday.summary}). Background auto-sync paused automatically until vacation ends.")
                    stateStore.saveState(
                        state.copy(
                            todayWindowSummary = todayHolidaySummary,
                            todayPhysicsBreakdown = null,
                            tomorrowWindowSummary = tomorrowHolidaySummary,
                            tomorrowPhysicsBreakdown = if (tomorrowHolidayPeriod != null) null else state.tomorrowPhysicsBreakdown,
                            holidayModeStatus = latestHolidayStatus,
                            lastRunLog = logs.joinToString("\n")
                        )
                    )
                    return HourlyCheckResult(
                        timestampIso = nowIso,
                        checkedSpotApi = true,
                        tomorrowPricesAvailable = tomorrowComplete,
                        pushedToHeatPump = false,
                        syncedDates = emptyList(),
                        logs = logs
                    )
                }
            }
            if (!isDryRunEffective && !forcePush && plansToSync.isNotEmpty() && liveHpSnapshot != null) {
                val expectedTodaySig = dbTodayRecord?.hcSignature ?: state.appliedScheduleSignatures[todayDayCode]
                if (!expectedTodaySig.isNullOrBlank()) {
                    val currentSig = liveHpSnapshot.signaturesByDay[todayDayCode].orEmpty()
                    val hcMode = liveHpSnapshot.operationMode
                    var detectionReason = ""
                    val manualDetected = if (currentSig.isNotBlank() && currentSig != expectedTodaySig) {
                        detectionReason = "Switch points on heat pump for $todayDayCode differ ($currentSig vs $expectedTodaySig)"
                        true
                    } else if (hcMode != null && !hcMode.equals("auto", ignoreCase = true)) {
                        detectionReason = "Operation mode on heat pump is '$hcMode' (expected 'auto')"
                        true
                    } else false

                    if (manualDetected) {
                        val hint = "manual adjustment detected, no further change"
                        logs.add("[$nowIso] Manual adjustment detected on heat pump ($detectionReason). Don't try to bring it back: $hint")
                        stateStore.saveState(
                            state.copy(
                                manualAdjustmentDetected = true,
                                manualAdjustmentHint = hint,
                                holidayModeStatus = latestHolidayStatus,
                                lastRunLog = logs.joinToString("\n")
                            )
                        )
                        return HourlyCheckResult(
                            timestampIso = nowIso,
                            checkedSpotApi = true,
                            tomorrowPricesAvailable = tomorrowComplete,
                            pushedToHeatPump = false,
                            syncedDates = emptyList(),
                            logs = logs
                        )
                    }
                }
            }
        }

        val shouldPushNow = plansToSync.isNotEmpty() && (
            forcePush ||
                interactiveChallengeCheck ||
                (effectiveNeedsTodaySync && todayComplete) ||
                (needsTomorrowSync && tomorrowComplete)
            )
        if (!shouldPushNow) {
            if (pendingChallenges.isNotEmpty()) {
                logs.add("[$nowIso] Schedule challenger(s) awaiting user confirmation (${pendingChallenges.joinToString { it.targetDate }}).")
            }
            val holidayTomorrowSummary = if (isTomorrowHoliday && tomorrowHolidayPeriod != null) {
                "🏖 Bosch Holiday Mode (${tomorrowHolidayPeriod.startDate} – ${tomorrowHolidayPeriod.endDate})\n${tomorrowHolidayPeriod.formatBrief()}"
            } else state.tomorrowWindowSummary
            // Reconcile state log & holiday status without touching locked summaries
            stateStore.saveState(
                state.copy(
                    tomorrowWindowSummary = holidayTomorrowSummary,
                    tomorrowPhysicsBreakdown = if (isTomorrowHoliday && tomorrowHolidayPeriod != null) null else state.tomorrowPhysicsBreakdown,
                    holidayModeStatus = latestHolidayStatus,
                    lastRunLog = logs.joinToString("\n")
                )
            )
            return HourlyCheckResult(
                timestampIso = nowIso,
                checkedSpotApi = true,
                tomorrowPricesAvailable = tomorrowComplete,
                pushedToHeatPump = false,
                syncedDates = emptyList(),
                logs = logs,
                pendingChallenges = pendingChallenges
            )
        }

        for (plan in plansToSync) {
            logs.add(
                "[$nowIso] Plan ${plan.date} (${plan.dayOfWeekCode}): ${plan.plannedOperationMinutes} min " +
                    "(Budget Cut: ${plan.budgetCutMinutes} min) | Est. Cost: ${String.format("%.2f", plan.estimatedDailyCostEuro)} EUR | " +
                    "Slider Temp: ${plan.targetHeatingTempC}°C"
            )
            plan.sharedWindows.forEachIndexed { i, w ->
                logs.add("   Window ${i + 1}: ${w.formatWindow()}")
            }
        }

        val syncResult = scheduler.syncSchedulesToHeatPumpDetailed(
            apiClient = pointTClient,
            gatewayId = gatewayId,
            plans = plansToSync,
            dryRun = isDryRunEffective,
            currentMinuteOfDay = currentMinuteOfDay,
            todayDayCode = todayDayCode,
            forcePush = forcePush,
            allowOverrideProtectedToday = todayExplicitlyApproved
        )
        logs.addAll(syncResult.logs)

        val syncSucceeded = syncResult.isSuccess
        val syncedPlans = if (syncSucceeded) {
            plansToSync.filter { it.dayOfWeekCode !in syncResult.protectedDays }
        } else emptyList()

        // Record every realized schedule into SQLite (deduplicated inside TelemetryStore)
        if (syncSucceeded && store != null) {
            for (plan in syncedPlans) {
                val summary = formatPlanSummary(plan, cfg, effectiveHolisticConfig)
                val record = toEnforcedScheduleRecord(
                    plan = plan,
                    summary = summary,
                    nowIso = nowIso,
                    prefId = effectiveHolisticConfig?.preference?.id ?: "balanced"
                )
                runCatching { store.recordEnforcedSchedule(record) }
            }
        }

        val effectiveTodayPlan = syncedPlans.firstOrNull { it.date == todayStr }
        val effectiveTomorrowPlan = syncedPlans.firstOrNull { it.date == tomorrowStr }

        val updatedSignatures = if (syncSucceeded) {
            state.appliedScheduleSignatures +
                syncResult.appliedHcSignatures +
                syncResult.protectedDays.mapNotNull { day -> syncResult.liveHcSignatureByDay[day]?.let { day to it } }
        } else {
            state.appliedScheduleSignatures
        }

        val appliedNote = if (syncSucceeded && syncedPlans.isNotEmpty()) {
            "Applied schedule on $nowIso: " + syncedPlans.joinToString(" | ") { p ->
                "${p.date} (${p.dayOfWeekCode}): Target=${p.targetHeatingTempC}°C, Window=${p.sharedWindows.joinToString { it.formatWindow() }}"
            }
        } else {
            state.appliedScheduleNote
        }

        // Heal today's UI summary if live HP switch points drifted from cached todayWindowSummary (e.g., after the 07:59 bug or rollback)
        val protectedTodayFallbackSummary = if (effectiveTodayPlan == null && liveTodayWindowsFromHp.isNotEmpty()) {
            val win = liveTodayWindowsFromHp.first()
            val expectedLiveStr = String.format("%02d:%02d", win.startMinutes / 60, win.startMinutes % 60)
            if (state.todayWindowSummary == null || !state.todayWindowSummary.startsWith(expectedLiveStr)) {
                dbTodayRecord?.summaryText
                    ?: if (state.lastSyncedTomorrowDate == todayStr) state.tomorrowWindowSummary else {
                        String.format(
                            "%02d:%02d – %02d:%02d  (%.1f h)  •  Active on Heat Pump\nTarget %.1f °C",
                            win.startMinutes / 60, win.startMinutes % 60,
                            win.endMinutes / 60, win.endMinutes % 60,
                            win.durationMinutes / 60.0,
                            liveHpSnapshot?.comfortTempC ?: state.lastAppliedSliderTempC ?: cfg.targetHeatingTempC
                        )
                    }
            } else null
        } else null

        val effectiveTodaySummary = when {
            effectiveTodayPlan != null -> formatPlanSummary(effectiveTodayPlan, cfg, effectiveHolisticConfig)
            protectedTodayFallbackSummary != null -> protectedTodayFallbackSummary
            state.lastSyncedTomorrowDate == todayStr -> state.tomorrowWindowSummary ?: state.todayWindowSummary
            else -> state.todayWindowSummary
        }

        val effectiveTodayPhysics = when {
            effectiveTodayPlan != null -> effectiveTodayPlan.physicsBreakdown
            state.lastSyncedTomorrowDate == todayStr -> state.tomorrowPhysicsBreakdown ?: state.todayPhysicsBreakdown
            else -> state.todayPhysicsBreakdown
        }

        val effectiveTodayDate = when {
            effectiveTodayPlan != null -> todayStr
            state.lastSyncedTomorrowDate == todayStr -> todayStr
            syncResult.protectedDays.contains(todayDayCode) -> todayStr
            else -> state.lastSyncedTodayDate
        }

        val effectiveTodayEndMin = when {
            effectiveTodayPlan != null -> effectiveTodayPlan.heatingWindows.lastOrNull()?.endMinutes
            syncResult.protectedDays.contains(todayDayCode) && liveTodayWindowsFromHp.isNotEmpty() -> liveTodayWindowsFromHp.last().endMinutes
            state.lastSyncedTomorrowDate == todayStr -> state.tomorrowWindowEndMinute ?: state.todayWindowEndMinute
            else -> state.todayWindowEndMinute
        }

        val todayWasProtectedOrKept = effectiveTodayPlan == null && isTodayLocked
        val effectiveAppliedSliderTemp = if (todayWasProtectedOrKept && state.lastAppliedSliderTempC != null) {
            state.lastAppliedSliderTempC
        } else if (syncedPlans.isNotEmpty()) {
            cfg.targetHeatingTempC
        } else {
            state.lastAppliedSliderTempC
        }
        val effectiveAppliedHours = if (todayWasProtectedOrKept && state.lastAppliedOperationHours != null) {
            state.lastAppliedOperationHours
        } else if (syncedPlans.isNotEmpty()) {
            cfg.targetOperationHoursPerDay
        } else {
            state.lastAppliedOperationHours
        }
        val effectiveAppliedBudget = if (todayWasProtectedOrKept && state.lastAppliedBudgetEuro != null) {
            state.lastAppliedBudgetEuro
        } else if (syncedPlans.isNotEmpty()) {
            cfg.dailyBudgetEuro
        } else {
            state.lastAppliedBudgetEuro
        }
        val effectiveAppliedPreferenceId = if (todayWasProtectedOrKept && state.appliedPreferenceId != null) {
            state.appliedPreferenceId
        } else if (syncedPlans.isNotEmpty()) {
            effectiveHolisticConfig?.preference?.id ?: state.appliedPreferenceId
        } else {
            state.appliedPreferenceId
        }

        val effectiveTomorrowSummary = effectiveTomorrowPlan?.let { formatPlanSummary(it, cfg, effectiveHolisticConfig) }
            ?: if (isTomorrowHoliday && tomorrowHolidayPeriod != null) {
                "🏖 Bosch Holiday Mode (${tomorrowHolidayPeriod.startDate} – ${tomorrowHolidayPeriod.endDate})\n${tomorrowHolidayPeriod.formatBrief()}"
            } else if (state.lastSyncedTomorrowDate == tomorrowStr) state.tomorrowWindowSummary
            else null

        val effectiveTomorrowPhysics = effectiveTomorrowPlan?.physicsBreakdown
            ?: if (isTomorrowHoliday && tomorrowHolidayPeriod != null) null
            else if (state.lastSyncedTomorrowDate == tomorrowStr) state.tomorrowPhysicsBreakdown
            else null

        val effectiveTomorrowDate = if (effectiveTomorrowPlan != null) {
            tomorrowStr
        } else if (state.lastSyncedTomorrowDate == tomorrowStr) {
            tomorrowStr
        } else {
            null
        }

        val effectiveTomorrowEndMin = effectiveTomorrowPlan?.heatingWindows?.lastOrNull()?.endMinutes
            ?: if (state.lastSyncedTomorrowDate == tomorrowStr) state.tomorrowWindowEndMinute
            else null

        val effectiveTomorrowAppliedTemp = effectiveTomorrowPlan?.targetHeatingTempC
            ?: if (state.lastSyncedTomorrowDate == tomorrowStr) state.tomorrowAppliedSliderTempC
            else null

        val effectiveTomorrowAppliedHours = if (effectiveTomorrowPlan != null) {
            cfg.targetOperationHoursPerDay
        } else if (state.lastSyncedTomorrowDate == tomorrowStr) {
            state.tomorrowAppliedOperationHours
        } else {
            null
        }

        val effectiveTomorrowAppliedPrefId = if (effectiveTomorrowPlan != null) {
            effectiveHolisticConfig?.preference?.id ?: state.tomorrowAppliedPreferenceId
        } else if (state.lastSyncedTomorrowDate == tomorrowStr) {
            state.tomorrowAppliedPreferenceId
        } else {
            null
        }

        val keepManualFlag = state.manualAdjustmentDetected &&
            pendingChallenges.any { it.currentSource == CurrentScheduleSource.MANUAL_OVERRIDE }

        val newState = ScheduleSyncState(
            lastSyncedTodayDate = effectiveTodayDate,
            lastSyncedTomorrowDate = effectiveTomorrowDate,
            lastAppliedSliderTempC = effectiveAppliedSliderTemp,
            lastAppliedOperationHours = effectiveAppliedHours,
            lastAppliedBudgetEuro = effectiveAppliedBudget,
            lastSyncTimestampIso = if (syncedPlans.isNotEmpty()) nowIso else state.lastSyncTimestampIso,
            todayWindowSummary = effectiveTodaySummary,
            tomorrowWindowSummary = effectiveTomorrowSummary,
            todayPhysicsBreakdown = effectiveTodayPhysics,
            tomorrowPhysicsBreakdown = effectiveTomorrowPhysics,
            todayWindowEndMinute = effectiveTodayEndMin,
            tomorrowWindowEndMinute = effectiveTomorrowEndMin,
            lastRunLog = logs.joinToString("\n"),
            appliedScheduleSignatures = updatedSignatures,
            appliedScheduleNote = appliedNote,
            manualAdjustmentDetected = keepManualFlag,
            manualAdjustmentHint = if (keepManualFlag) state.manualAdjustmentHint else null,
            lastAppliedSettingsSignature = if (syncedPlans.isNotEmpty() && (!todayWasProtectedOrKept || effectiveTomorrowPlan != null)) currentSignature else state.lastAppliedSettingsSignature,
            appliedPreferenceId = effectiveAppliedPreferenceId,
            tomorrowAppliedSliderTempC = effectiveTomorrowAppliedTemp,
            tomorrowAppliedOperationHours = effectiveTomorrowAppliedHours,
            tomorrowAppliedPreferenceId = effectiveTomorrowAppliedPrefId,
            holidayModeStatus = latestHolidayStatus
        )
        stateStore.saveState(newState)

        return HourlyCheckResult(
            timestampIso = nowIso,
            checkedSpotApi = true,
            tomorrowPricesAvailable = tomorrowComplete,
            pushedToHeatPump = syncedPlans.isNotEmpty(),
            syncedDates = syncedPlans.map { it.date },
            logs = logs,
            pendingChallenges = pendingChallenges
        )
    }

    private suspend fun inspectLiveHpSnapshot(
        gatewayId: String,
        referenceDate: java.time.LocalDate = java.time.LocalDate.now(SpotPriceClient.BERLIN_ZONE)
    ): LiveHpSnapshot {
        val hcProgName = pointTClient.getActiveSwitchProgramName(gatewayId, "/heatingCircuits/hc1")
        val existingHcProg = pointTClient.getSwitchProgram(gatewayId, "/heatingCircuits/hc1/switchPrograms/$hcProgName")
        val (onSetpoint, offSetpoint) = scheduler.detectOnAndOffSetpoints(
            existingPoints = existingHcProg?.switchPoints.orEmpty(),
            defaultOn = scheduler.config.heatingOnSetpoint,
            defaultOff = scheduler.config.heatingOffSetpoint
        )
        val hcMode = pointTClient.getResource(gatewayId, "/heatingCircuits/hc1/operationMode")
            ?.value?.toString()?.trim('"', ' ', '\'')
        val comfortTemp = pointTClient.getResource(gatewayId, "/heatingCircuits/hc1/temperatureLevels/$onSetpoint")
            ?.value?.toString()?.toDoubleOrNull()
        val sigByDay = listOf("Mo", "Tu", "We", "Th", "Fr", "Sa", "Su")
            .map { d -> d to scheduler.computeDaySignature(existingHcProg?.switchPoints.orEmpty(), d) }
            .filter { it.second.isNotBlank() }
            .toMap()
        val holidayStatus = runCatching {
            pointTClient.fetchHolidayModeStatus(gatewayId, referenceDate)
        }.getOrNull()
        return LiveHpSnapshot(
            hcProg = existingHcProg,
            onSetpoint = onSetpoint,
            offSetpoint = offSetpoint,
            operationMode = hcMode,
            comfortTempC = comfortTemp,
            signaturesByDay = sigByDay,
            activeHolidayMode = holidayStatus
        )
    }

    private suspend fun evaluateTargetForChallenge(
        targetDate: String,
        dayOfWeekCode: String,
        isToday: Boolean,
        candidatePlan: DailySwitchSchedulePlan,
        dbRecord: EnforcedScheduleRecord?,
        liveHp: LiveHpSnapshot?,
        expectedSigFromState: String?,
        legacySummary: String?,
        legacyTempC: Double?,
        existingWindows: List<TimeWindow>,
        isHalfRunReached: Boolean,
        isMiddayLocked: Boolean,
        currentMinuteOfDay: Int,
        settingsChanged: Boolean,
        approvedChallengeDates: Set<String>,
        cfg: SwitchScheduleConfig,
        holisticConfig: HolisticOptimizationConfig?,
        nowIso: String,
        logs: MutableList<String>
    ): TargetEvaluationResult {
        val challengerSig = scheduler.computeDaySignature(candidatePlan.heatingSwitchPoints, dayOfWeekCode)
        val liveHpSig = liveHp?.signaturesByDay?.get(dayOfWeekCode).orEmpty()
        val expectedSig = dbRecord?.hcSignature ?: expectedSigFromState
        val isManualOnHp = liveHp != null && !expectedSig.isNullOrBlank() && (
            (liveHpSig.isNotBlank() && liveHpSig != expectedSig) ||
                (liveHp.operationMode != null && !liveHp.operationMode.equals("auto", ignoreCase = true))
            )

        val hasRealizedBreast = dbRecord != null || (!legacySummary.isNullOrBlank() && expectedSigFromState != null)
        val hasExisting = hasRealizedBreast || isManualOnHp

        // Case 1: Fresh day (e.g., Day-Ahead prices just published) -> auto-enforce directly!
        if (!hasExisting) {
            return TargetEvaluationResult(planToSync = candidatePlan)
        }

        // Case 2: Determine active baseline properties (Manual Bosch Edit vs Enforced DB Record vs Legacy State)
        val currentSource = when {
            isManualOnHp -> CurrentScheduleSource.MANUAL_OVERRIDE
            dbRecord != null -> CurrentScheduleSource.BREAST_DB
            else -> CurrentScheduleSource.LEGACY_HP
        }
        val activeHpWindows = liveHp?.hcProg?.let {
            SwitchProgramScheduler.parseWindowsFromSwitchPoints(it.switchPoints, dayOfWeekCode, liveHp.onSetpoint)
        }.orEmpty()
        val baselineWindows = when {
            isManualOnHp && activeHpWindows.isNotEmpty() -> activeHpWindows
            dbRecord != null -> listOf(TimeWindow(dbRecord.startMinute, dbRecord.endMinute, dbRecord.targetDate, dbRecord.dayOfWeekCode))
            existingWindows.isNotEmpty() -> existingWindows
            activeHpWindows.isNotEmpty() -> activeHpWindows
            else -> SwitchProgramScheduler.parseWindowsFromSummary(legacySummary)
        }
        val currentStartMin = baselineWindows.firstOrNull()?.startMinutes
        val currentEndMin = baselineWindows.lastOrNull()?.endMinutes
        val currentSig = when {
            isManualOnHp -> liveHpSig.ifBlank { "manual(${liveHp?.operationMode ?: "?"})" }
            dbRecord != null -> dbRecord.hcSignature
            liveHpSig.isNotBlank() -> liveHpSig
            else -> expectedSigFromState.orEmpty()
        }
        val currentTempC = when {
            isManualOnHp -> liveHp?.comfortTempC ?: dbRecord?.targetTempC ?: legacyTempC
            dbRecord != null -> dbRecord.targetTempC
            else -> liveHp?.comfortTempC ?: legacyTempC
        }

        val matchesPlan = !isManualOnHp &&
            challengerSig == currentSig &&
            (currentTempC == null || kotlin.math.abs(candidatePlan.targetHeatingTempC - currentTempC) < 0.05)

        if (matchesPlan) {
            // Already realized! Seed DB record if migrating from legacy prefs.
            val store = telemetryStore
            if (dbRecord == null && store != null) {
                val summary = formatPlanSummary(candidatePlan, cfg, holisticConfig)
                runCatching {
                    store.recordEnforcedSchedule(
                        toEnforcedScheduleRecord(candidatePlan, summary, nowIso, holisticConfig?.preference?.id ?: "balanced")
                    )
                }
            }
            logs.add("[$nowIso] $targetDate ($dayOfWeekCode): Schedule already matches DB & heat pump ($challengerSig @ ${candidatePlan.targetHeatingTempC}°C).")
            return TargetEvaluationResult()
        }

        if (targetDate in approvedChallengeDates) {
            logs.add("[$nowIso] User confirmed switching $targetDate ($dayOfWeekCode) to new challenger ($challengerSig @ ${candidatePlan.targetHeatingTempC}°C).")
            return TargetEvaluationResult(planToSync = candidatePlan)
        }

        val totalMinutes = if (currentStartMin != null && currentEndMin != null && currentEndMin > currentStartMin) {
            currentEndMin - currentStartMin
        } else 0
        val elapsedMinutes = if (isToday && totalMinutes > 0 && currentStartMin != null) {
            (currentMinuteOfDay - currentStartMin).coerceIn(0, totalMinutes)
        } else 0

        val tempChanged = currentTempC != null && kotlin.math.abs(candidatePlan.targetHeatingTempC - currentTempC) >= 0.05
        val reason = when {
            currentSource == CurrentScheduleSource.MANUAL_OVERRIDE ->
                if (liveHp?.operationMode != null && !liveHp.operationMode.equals("auto", ignoreCase = true)) {
                    "Manual heat pump override (mode=${liveHp.operationMode})"
                } else {
                    "Manual adjustment detected on Bosch heat pump"
                }
            settingsChanged || tempChanged -> "App settings / target temperature updated"
            isHalfRunReached -> "Weather/calibration shifted while running schedule >50% elapsed"
            else -> "Updated weather forecast or adaptive calibration"
        }

        val challengerSummary = formatPlanSummary(candidatePlan, cfg, holisticConfig)
        return TargetEvaluationResult(
            challenge = ScheduleChallenge(
                targetDate = targetDate,
                dayOfWeekCode = dayOfWeekCode,
                isToday = isToday,
                currentSource = currentSource,
                currentStartMinute = currentStartMin,
                currentEndMinute = currentEndMin,
                currentTempC = currentTempC,
                currentHcSignature = currentSig,
                currentSummary = dbRecord?.summaryText ?: legacySummary,
                currentEstCostEuro = dbRecord?.estWindowCostEuro,
                currentDailyCostEuro = dbRecord?.estDailyCostEuro,
                currentAvgGrossCt = dbRecord?.avgGrossCtPerKwh,
                currentElectricityKwh = dbRecord?.estElectricityKwh,
                currentOutdoorTempC = dbRecord?.estOutdoorTempC,
                currentCop = dbRecord?.estCop,
                isHalfRunTimeReached = isHalfRunReached,
                isMiddayLocked = isMiddayLocked,
                elapsedRuntimeMinutes = elapsedMinutes,
                totalCurrentMinutes = totalMinutes,
                challengerPlan = candidatePlan,
                challengerSummary = challengerSummary,
                changeReason = reason
            )
        )
    }

    private fun toEnforcedScheduleRecord(
        plan: DailySwitchSchedulePlan,
        summary: String,
        nowIso: String,
        prefId: String
    ): EnforcedScheduleRecord {
        val firstWin = plan.sharedWindows.firstOrNull()
        val lastWin = plan.sharedWindows.lastOrNull()
        val startMin = firstWin?.startMinutes ?: 0
        val endMin = lastWin?.endMinutes ?: 0
        return EnforcedScheduleRecord(
            targetDate = plan.date,
            dayOfWeekCode = plan.dayOfWeekCode,
            hcSignature = scheduler.computeDaySignature(plan.heatingSwitchPoints, plan.dayOfWeekCode),
            dhwSignature = scheduler.computeDaySignature(plan.dhwSwitchPoints, plan.dayOfWeekCode),
            startMinute = startMin,
            endMinute = endMin,
            durationMinutes = plan.plannedOperationMinutes,
            targetTempC = plan.targetHeatingTempC,
            avgGrossCtPerKwh = firstWin?.averageGrossCtPerKwh ?: 0.0,
            avgSpotNetCtPerKwh = firstWin?.averageSpotNetCtPerKwh ?: 0.0,
            estWindowCostEuro = plan.estimatedDailyCostEuro,
            estDailyCostEuro = plan.estimatedDailyTotalCostEuro,
            estElectricityKwh = plan.estimatedElectricityKwh,
            estAveragePowerKw = plan.estimatedAveragePowerKw,
            estModulationPct = plan.estimatedModulationPct,
            estOutdoorTempC = plan.estimatedAvgOutdoorTempC,
            estCop = plan.estimatedCop,
            preferenceId = prefId,
            enforcedAtIso = nowIso,
            status = EnforcedScheduleRecord.STATUS_ENFORCED,
            summaryText = summary,
            physicsBreakdown = plan.physicsBreakdown
        )
    }

    suspend fun startBackgroundLoop(onCycleCompleted: ((HourlyCheckResult) -> Unit)? = null) {
        while (coroutineContext.isActive) {
            val now = ZonedDateTime.now(SpotPriceClient.BERLIN_ZONE)
            val result = runCatching {
                runHourlyCheckCycle(now)
            }.getOrElse { e ->
                val errIso = now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                HourlyCheckResult(
                    timestampIso = errIso,
                    checkedSpotApi = false,
                    tomorrowPricesAvailable = false,
                    pushedToHeatPump = false,
                    syncedDates = emptyList(),
                    logs = listOf("[$errIso] ERROR: ${e.message}")
                )
            }
            onCycleCompleted?.invoke(result)

            val afterRun = ZonedDateTime.now(SpotPriceClient.BERLIN_ZONE)
            val nextHour = afterRun.plusHours(1).withMinute(0).withSecond(5).withNano(0)
            val sleepMillis = Duration.between(afterRun, nextHour).toMillis().coerceAtLeast(10_000L)
            delay(sleepMillis)
        }
    }
}

/**
 * Built-in Android `JobService` (`JobScheduler`) that executes every hour in the background,
 * checking for newly published Day-Ahead spot prices starting at 12:00 (12:00-15:00 CET),
 * keeping the SingleKey ID OAuth refresh token alive, pushing the updated single-window
 * Heating & Warm Water schedule back to the Bosch heat pump, and notifying the user immediately
 * if re-authentication is ever needed.
 */
class SpotScheduleJobService : JobService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        activeJob = serviceScope.launch {
            val httpClient = OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .build()

            val tokenStore = AndroidPrefsTokenStore(applicationContext)
            val stateStore = AndroidPrefsScheduleStateStore(applicationContext)
            val settingsStore = UserSettingsStore(applicationContext)

            val authManager = SingleKeyAuthManager(httpClient, tokenStore)
            val pointTClient = PointTApiClient(httpClient, authManager)
            val spotClient = SpotPriceClient(httpClient, settingsStore.buildTariffConfig())
            val userSettings = settingsStore
            val telemetryStore = if (userSettings.telemetryCollectionEnabled) {
                SqliteTelemetryStore(applicationContext)
            } else {
                null
            }
            val recentSnaps = telemetryStore?.getRecentSnapshots(limit = 24).orEmpty()
            val recentSnap = recentSnaps.lastOrNull()
            val cleanScreedReturnC = HeatPumpTelemetrySnapshot.extractCleanScreedReturnTempC(recentSnaps)
            val outdoorTempC = recentSnap?.outdoorTempC
            val scheduler = SwitchProgramScheduler(settingsStore.buildScheduleConfig(averageOutdoorTempC = outdoorTempC))

            val weatherClient = WeatherForecastClient(
                httpClient = httpClient,
                latitude = settingsStore.weatherLatitude,
                longitude = settingsStore.weatherLongitude
            )
            val holisticConfig = if (settingsStore.holisticOptimizationEnabled) {
                settingsStore.buildHolisticOptimizationConfig(
                    liveStartingReturnTempC = cleanScreedReturnC,
                    liveOutdoorTempC = recentSnap?.outdoorTempC,
                    liveDhwTankTempC = recentSnap?.dhwTempC
                )
            } else {
                null
            }

            val spotCache = AndroidPrefsSpotCache(applicationContext)
            // 1. Proactively validate/refresh SingleKey ID token so we detect credential expiry immediately
            val daemon = AutoScheduleDaemon(
                spotClient = spotClient,
                pointTClient = pointTClient,
                scheduler = scheduler,
                stateStore = stateStore,
                dryRun = false,
                telemetryStore = telemetryStore,
                spotSources = settingsStore.getOrderedSpotSources(),
                weatherClient = weatherClient,
                holisticConfig = holisticConfig,
                settingsStore = settingsStore,
                onSpotSlotsFetched = { slots -> spotCache.saveSlots(slots) }
            )

            val success = runCatching {
                val res = daemon.runHourlyCheckCycle()
                BreastNotificationHelper.clearCredentialIssueNotification(applicationContext)
                if (res.pushedToHeatPump && res.syncedDates.isNotEmpty()) {
                    BreastNotificationHelper.notifyScheduleSynced(
                        context = applicationContext,
                        syncedDates = res.syncedDates,
                        targetTempC = scheduler.config.targetHeatingTempC,
                        runtimeHours = scheduler.config.targetOperationHoursPerDay
                    )
                }
                true
            }.getOrElse { err ->
                if (err is SingleKeyAuthException) {
                    BreastNotificationHelper.notifyCredentialIssue(
                        context = applicationContext,
                        message = err.message
                    )
                    false
                } else {
                    false
                }
            }

            BreastNotificationHelper.updateBackgroundActiveNotification(applicationContext)
            jobFinished(params, !success)
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        activeJob?.cancel()
        return true
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val JOB_ID = 42012
        private const val JOB_ID_ONE_SHOT = 42013
        const val ACTION_SYSTEM_CRON_TICK = "de.breast.ACTION_SYSTEM_CRON_TICK"
        const val ACTION_TELEMETRY_TICK = "de.breast.ACTION_TELEMETRY_TICK"

        fun scheduleHourlyBackgroundSync(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            val component = ComponentName(context, SpotScheduleJobService::class.java)
            val jobInfo = JobInfo.Builder(JOB_ID, component)
                .setPeriodic(TimeUnit.HOURS.toMillis(1))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .build()
            scheduler.schedule(jobInfo)
            scheduleNextSystemAlarm(context)
        }

        fun triggerImmediateSyncJob(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            val component = ComponentName(context, SpotScheduleJobService::class.java)
            val jobInfo = JobInfo.Builder(JOB_ID_ONE_SHOT, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setMinimumLatency(0L)
                .setOverrideDeadline(TimeUnit.SECONDS.toMillis(30))
                .build()
            scheduler.schedule(jobInfo)
        }

        fun scheduleNextSystemAlarm(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val now = ZonedDateTime.now(SpotPriceClient.BERLIN_ZONE)
            // Target :05 past the next hour (especially 12:05, 13:05, 14:05, 15:05 CET when EPEX prices publish)
            val nextTick = now.plusHours(1).withMinute(5).withSecond(0).withNano(0)
            val triggerAtMillis = nextTick.toInstant().toEpochMilli()

            val intent = Intent(context, ScheduleAlarmReceiver::class.java).apply {
                action = ACTION_SYSTEM_CRON_TICK
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
            val pi = PendingIntent.getBroadcast(context, 420, intent, flags)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
            } else {
                am.setWindow(AlarmManager.RTC_WAKEUP, triggerAtMillis, TimeUnit.MINUTES.toMillis(5), pi)
            }
        }

        fun cancelBackgroundSync(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            scheduler.cancel(JOB_ID)
            scheduler.cancel(JOB_ID_ONE_SHOT)

            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, ScheduleAlarmReceiver::class.java).apply {
                action = ACTION_SYSTEM_CRON_TICK
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
            val pi = PendingIntent.getBroadcast(context, 420, intent, flags)
            am.cancel(pi)
        }

        fun isHourlyJobScheduled(context: Context): Boolean {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            return scheduler.allPendingJobs.any { it.id == JOB_ID }
        }

        fun scheduleNextTelemetryAlarm(context: Context, intervalMinutes: Int = 15) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intervalClamped = intervalMinutes.coerceIn(1, 60)
            val triggerAtMillis = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(intervalClamped.toLong())

            val intent = Intent(context, ScheduleAlarmReceiver::class.java).apply {
                action = ACTION_TELEMETRY_TICK
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
            val pi = PendingIntent.getBroadcast(context, 421, intent, flags)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
            }
        }

        fun cancelTelemetryAlarm(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, ScheduleAlarmReceiver::class.java).apply {
                action = ACTION_TELEMETRY_TICK
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
            val pi = PendingIntent.getBroadcast(context, 421, intent, flags)
            am.cancel(pi)
        }
    }
}

/**
 * OS-level BroadcastReceiver that handles device reboot (`BOOT_COMPLETED`)
 * and app update (`MY_PACKAGE_REPLACED`).
 * Exported to Android OS, strictly limited to system boot events.
 */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        BreastNotificationHelper.updateBackgroundActiveNotification(context)

        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val settings = UserSettingsStore(context)
                if (settings.autoBackgroundEnabled) {
                    SpotScheduleJobService.scheduleHourlyBackgroundSync(context)
                }
                if (settings.telemetryCollectionEnabled) {
                    SpotScheduleJobService.scheduleNextTelemetryAlarm(context, settings.telemetryIntervalMinutes)
                }
            }
        }
    }
}

/**
 * Internal non-exported BroadcastReceiver that handles System-level `AlarmManager` cron ticks:
 * 1. `ACTION_SYSTEM_CRON_TICK` (Day-ahead spot price fetch & schedule sync)
 * 2. `ACTION_TELEMETRY_TICK` (Periodic thermodynamic telemetry snapshot)
 *
 * Configured as `android:exported="false"` in AndroidManifest to prevent external apps
 * from spoofing alarms or triggering unauthorized background work.
 */
class ScheduleAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val settings = UserSettingsStore(context)

        if (action == SpotScheduleJobService.ACTION_TELEMETRY_TICK) {
            if (settings.telemetryCollectionEnabled) {
                SpotScheduleJobService.scheduleNextTelemetryAlarm(context, settings.telemetryIntervalMinutes)
                CoroutineScope(Dispatchers.IO).launch {
                    runCatching {
                        val tokenStore = AndroidPrefsTokenStore(context)
                        val httpClient = OkHttpClient.Builder()
                            .connectTimeout(15, TimeUnit.SECONDS)
                            .readTimeout(15, TimeUnit.SECONDS)
                            .build()
                        val authManager = SingleKeyAuthManager(httpClient, tokenStore)
                        val pointTClient = PointTApiClient(httpClient, authManager)
                        val telemetryStore = SqliteTelemetryStore(context)

                        val gw = pointTClient.getGateways().firstOrNull() ?: return@launch
                        val nowEpochSec = System.currentTimeMillis() / 1000L
                        val spotCache = AndroidPrefsSpotCache(context)
                        var currentSpot = spotCache.findSlotForEpoch(nowEpochSec)
                        if (currentSpot == null) {
                            // Cache miss (e.g. first tick after upgrade/midnight): seed cache once
                            val todayLocal = ZonedDateTime.now(SpotPriceClient.BERLIN_ZONE).toLocalDate()
                            val fetched = runCatching {
                                SpotPriceClient(httpClient, settings.buildTariffConfig())
                                    .fetchDayAheadPrices(todayLocal, todayLocal.plusDays(1), settings.getOrderedSpotSources())
                            }.getOrDefault(emptyList())
                            if (fetched.isNotEmpty()) {
                                spotCache.saveSlots(fetched, nowEpochSec)
                                currentSpot = spotCache.findSlotForEpoch(nowEpochSec)
                            }
                        }
                        val snap = pointTClient.getHeatPumpTelemetry(
                            gatewayId = gw.deviceId,
                            spotPriceGrossCt = currentSpot?.totalGrossCtPerKwh,
                            spotPriceNetCt = currentSpot?.spotNetCtPerKwh
                        )
                        telemetryStore.recordSnapshot(snap)
                    }
                }
            } else {
                SpotScheduleJobService.cancelTelemetryAlarm(context)
            }
            return
        }

        BreastNotificationHelper.updateBackgroundActiveNotification(context)

        if (action == SpotScheduleJobService.ACTION_SYSTEM_CRON_TICK) {
            if (settings.autoBackgroundEnabled) {
                SpotScheduleJobService.scheduleNextSystemAlarm(context)
                SpotScheduleJobService.triggerImmediateSyncJob(context)
            }
        }
    }
}

/**
 * System notification helper for:
 * 1. High-priority credential alerts when Bosch SingleKey ID requires re-authentication.
 * 2. Background schedule sync confirmations.
 * 3. Ongoing background monitoring status badge (telemetry collection & spot sync).
 */
object BreastNotificationHelper {
    const val EXTRA_PROMPT_LOGIN = "de.breast.EXTRA_PROMPT_LOGIN"

    private const val CHANNEL_AUTH_ALERTS = "breast_auth_alerts"
    private const val CHANNEL_SYNC_STATUS = "breast_sync_status"
    private const val CHANNEL_BACKGROUND_STATUS = "breast_telemetry_status_v2"

    private const val NOTIF_ID_AUTH_ALERT = 9001
    private const val NOTIF_ID_SYNC_STATUS = 9002
    private const val NOTIF_ID_BACKGROUND_STATUS = 9003

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val settings = UserSettingsStore(context)
        val n = BreastI18n.notificationsFor(settings.appLanguage)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        // Clean up legacy channel so Android doesn't retain old IMPORTANCE_LOW settings
        try {
            nm.deleteNotificationChannel("breast_background_status")
        } catch (_: Exception) {}

        val authChannel = NotificationChannel(
            CHANNEL_AUTH_ALERTS,
            n.channelAuthName,
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = n.channelAuthDesc
            enableVibration(true)
        }

        val syncChannel = NotificationChannel(
            CHANNEL_SYNC_STATUS,
            n.channelSyncName,
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = n.channelSyncDesc
        }

        val bgChannel = NotificationChannel(
            CHANNEL_BACKGROUND_STATUS,
            n.channelBgName,
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = n.channelBgDesc
            setShowBadge(true)
            setSound(null, null)
            enableVibration(false)
        }

        nm.createNotificationChannel(authChannel)
        nm.createNotificationChannel(syncChannel)
        nm.createNotificationChannel(bgChannel)
    }

    fun notifyCredentialIssue(context: Context, message: String) {
        ensureChannels(context)
        val settings = UserSettingsStore(context)
        val n = BreastI18n.notificationsFor(settings.appLanguage)
        val localizedMessage = BreastI18n.localizeAuthErrorMessage(message, settings.appLanguage)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val tapIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_PROMPT_LOGIN, true)
        }
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        val pendingIntent = PendingIntent.getActivity(context, 101, tapIntent, pendingFlags)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_AUTH_ALERTS)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }

        val notification = builder
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(n.authAlertTitle)
            .setContentText(localizedMessage)
            .setStyle(Notification.BigTextStyle().bigText("$localizedMessage\n${n.authAlertTapPrompt}"))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        nm.notify(NOTIF_ID_AUTH_ALERT, notification)
    }

    fun clearCredentialIssueNotification(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_ID_AUTH_ALERT)
    }

    fun notifyScheduleSynced(
        context: Context,
        syncedDates: List<String>,
        targetTempC: Double,
        runtimeHours: Double
    ) {
        ensureChannels(context)
        val settings = UserSettingsStore(context)
        val n = BreastI18n.notificationsFor(settings.appLanguage)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val tapIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        val pendingIntent = PendingIntent.getActivity(context, 102, tapIntent, pendingFlags)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_SYNC_STATUS)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }

        val summary = String.format(
            java.util.Locale.US,
            n.syncStatusSummaryFormat,
            runtimeHours,
            targetTempC,
            syncedDates.joinToString(", ")
        )

        val notification = builder
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle(n.syncStatusTitle)
            .setContentText(summary)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        nm.notify(NOTIF_ID_SYNC_STATUS, notification)
    }

    fun updateBackgroundActiveNotification(context: Context) {
        val settings = UserSettingsStore(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (!settings.autoBackgroundEnabled && !settings.telemetryCollectionEnabled) {
            nm.cancel(NOTIF_ID_BACKGROUND_STATUS)
            return
        }

        ensureChannels(context)
        val n = BreastI18n.notificationsFor(settings.appLanguage)

        val tapIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        val pendingIntent = PendingIntent.getActivity(context, 103, tapIntent, pendingFlags)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_BACKGROUND_STATUS)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context).apply {
                setPriority(Notification.PRIORITY_DEFAULT)
            }
        }

        val telemMinutes = settings.telemetryIntervalMinutes
        val telemIntervalStr = if (telemMinutes == 1) n.interval1Min else if (telemMinutes == 60) n.interval1Hour else String.format(java.util.Locale.US, n.intervalNMinFormat, telemMinutes)

        val title: String
        val contentText: String
        val bigText: String

        if (settings.telemetryCollectionEnabled && settings.autoBackgroundEnabled) {
            title = n.bgTitleTelemetryAndAuto
            contentText = String.format(java.util.Locale.US, n.bgContentTelemetryAndAuto, telemIntervalStr)
            bigText = String.format(java.util.Locale.US, n.bgBigTextTelemetryAndAuto, telemIntervalStr)
        } else if (settings.telemetryCollectionEnabled) {
            title = n.bgTitleTelemetryOnly
            contentText = String.format(java.util.Locale.US, n.bgContentTelemetryOnly, telemIntervalStr)
            bigText = String.format(java.util.Locale.US, n.bgBigTextTelemetryOnly, telemIntervalStr)
        } else {
            title = n.bgTitleSyncOnly
            contentText = n.bgContentSyncOnly
            bigText = n.bgBigTextSyncOnly
        }

        val notification = builder
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle(title)
            .setContentText(contentText)
            .setStyle(Notification.BigTextStyle().bigText(bigText))
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

        nm.notify(NOTIF_ID_BACKGROUND_STATUS, notification)
    }

    fun clearBackgroundActiveNotification(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_ID_BACKGROUND_STATUS)
    }
}
