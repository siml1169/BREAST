package de.breast.telemetry

import de.breast.api.PointTApiClient
import de.breast.spot.SpotPriceClient
import java.time.Instant
import java.time.LocalDate
import kotlin.math.max
import kotlin.math.min

/**
 * Persistence contract for adaptive electrical power parameters.
 */
interface PowerParametersStore {
    var estimatedPowerKw: Double
    var learnedPowerCycleCount: Int
    var lastLearnedPowerDate: String?
    val parasiticBaselinePowerKw: Double
}

/**
 * Result of an online electrical power observation and calibration step.
 */
data class PowerObservationResult(
    val date: String,
    val activeHeatingHours: Double,
    val recordedEnergyKwh: Double,
    val averagePowerKw: Double,
    val averageModulationPct: Double,
    val inferredReferencePowerKw: Double,
    val previousEstimatedPowerKw: Double,
    val updatedEstimatedPowerKw: Double,
    val cycleCount: Int,
    val isUpdated: Boolean,
    val logMessage: String
)

/**
 * Online adaptive power draw observer.
 *
 * Continuously learns the true heat pump electrical power characteristics by correlating
 * the recorded electrical energy consumption (E) over active runtime duration (Δt)
 * with the time-weighted compressor modulation percentage (M).
 *
 * Physics principle:
 *   Average Electrical Power: P_meas = E_rec / Δt_active
 *
 * Single-phase linear inverter power relationship (230V × 8A = 1.84 kW @ 100% mod):
 *   P_elec(M) = P_parasitic + P_rated * (M / 100.0) = P_parasitic + P_compRef50 * (M / 50.0)
 *   P_compRef_obs = (P_meas - P_parasitic) / (M / 50.0)
 *
 * Parameter refinement via recursive Exponential Moving Average (EMA):
 *   P_compRef_(k+1) = (1 - α) * P_compRef_(k) + α * P_compRef_obs
 */
class AdaptivePowerObserver(
    val learningRateEma: Double = 0.15,
    val minActiveHours: Double = 0.75,
    val minRecordedEnergyKwh: Double = 0.20,
    val minAverageModulationPct: Double = 15.0,
    val minAllowedPowerKw: Double = 0.35,
    val maxAllowedPowerKw: Double = 2.40
) {
    /**
     * Ingests a completed space heating cycle with measured energy, duration, and modulation,
     * updating the calibrated reference electrical power via recursive EMA.
     */
    fun observeCycle(
        date: String,
        activeHeatingHours: Double,
        recordedEnergyKwh: Double,
        averageModulationPct: Double,
        store: PowerParametersStore,
        applyToStore: Boolean = true,
        forceUpdate: Boolean = false
    ): PowerObservationResult? {
        if (activeHeatingHours < minActiveHours || recordedEnergyKwh < minRecordedEnergyKwh || averageModulationPct < minAverageModulationPct) {
            return null
        }

        val measuredAvgPowerKw = recordedEnergyKwh / activeHeatingHours
        val parasitic = store.parasiticBaselinePowerKw.coerceIn(0.010, 0.150)

        // Single-phase linear inverter power model:
        // P_elec(M) = P_parasitic + P_rated * (M / 100.0) = P_parasitic + P_compRef50 * (M / 50.0)
        val modFactor = max(0.15, averageModulationPct / 50.0)
        val measuredCompPowerKw = max(0.10, measuredAvgPowerKw - parasitic)
        val inferredCompRefKw = (measuredCompPowerKw / modFactor).coerceIn(0.20, 2.00)
        val inferredTotalRefKw = inferredCompRefKw + parasitic

        val prevPower = store.estimatedPowerKw
        val prevCompRef = max(0.20, prevPower - parasitic)

        // Recursive Exponential Moving Average (EMA) update
        val newCompRef = (1.0 - learningRateEma) * prevCompRef + learningRateEma * inferredCompRefKw
        val newTotalPower = (newCompRef + parasitic).coerceIn(minAllowedPowerKw, maxAllowedPowerKw)
        // Monotonic date guard: never re-apply an already-incorporated or older date unless forceUpdate is true
        val lastLearned = store.lastLearnedPowerDate
        val isAlreadyIncorporated = lastLearned != null && date <= lastLearned
        val targetCycleCount = if (isAlreadyIncorporated) store.learnedPowerCycleCount else store.learnedPowerCycleCount + 1

        if (applyToStore && (!isAlreadyIncorporated || forceUpdate)) {
            store.estimatedPowerKw = newTotalPower
            store.learnedPowerCycleCount = targetCycleCount
            if (lastLearned == null || date > lastLearned) {
                store.lastLearnedPowerDate = date
            }
        }

        val logMsg = String.format(
            java.util.Locale.US,
            "Adaptive Power Calibration (%s): E=%.2f kWh, t=%.1fh -> P_meas=%.2f kW @ %.0f%% mod. Inferred P_ref=%.2f kW. Updated estimatedPowerKw: %.2f -> %.2f kW (EMA α=%.2f, cycle #%d)",
            date,
            recordedEnergyKwh,
            activeHeatingHours,
            measuredAvgPowerKw,
            averageModulationPct,
            inferredTotalRefKw,
            prevPower,
            if (isAlreadyIncorporated && !applyToStore) prevPower else newTotalPower,
            learningRateEma,
            targetCycleCount
        )

        return PowerObservationResult(
            date = date,
            activeHeatingHours = activeHeatingHours,
            recordedEnergyKwh = recordedEnergyKwh,
            averagePowerKw = measuredAvgPowerKw,
            averageModulationPct = averageModulationPct,
            inferredReferencePowerKw = inferredTotalRefKw,
            previousEstimatedPowerKw = prevPower,
            updatedEstimatedPowerKw = newTotalPower,
            cycleCount = targetCycleCount,
            isUpdated = !isAlreadyIncorporated && applyToStore,
            logMessage = logMsg
        )
    }

    /**
     * Inspects historical telemetry snapshots and queries the Bosch recording API
     * (/recordings/heatSources/emon/ch/compressor) to perform online calibration for a given date.
     */
    suspend fun performOnlineCalibration(
        targetDate: LocalDate,
        snapshots: List<HeatPumpTelemetrySnapshot>,
        pointTClient: PointTApiClient? = null,
        gatewayId: String? = null,
        store: PowerParametersStore,
        applyToStore: Boolean = true,
        forceRecalibrate: Boolean = false
    ): PowerObservationResult? {
        val dateStr = targetDate.toString()
        val lastLearned = store.lastLearnedPowerDate
        if (lastLearned != null && dateStr <= lastLearned && applyToStore && !forceRecalibrate) {
            return null
        }

        // 1. Fetch compressor electrical energy recording for target date
        val totalEnergyKwh = if (pointTClient != null && !gatewayId.isNullOrBlank()) {
            val recordingNode = runCatching {
                pointTClient.fetchRecording(
                    gatewayId = gatewayId,
                    resourcePath = "/recordings/heatSources/emon/ch/compressor",
                    interval = dateStr
                )
            }.getOrNull()
            recordingNode?.recording
                ?.filter { (it.c ?: 1) > 0 }
                ?.mapNotNull { it.y }
                ?.sum() ?: 0.0
        } else {
            0.0
        }

        // 2. Filter telemetry snapshots for space heating during target local Europe/Berlin date
        // (Bosch eMon daily buckets align to local calendar day, not UTC ISO string prefix)
        val dateSnaps = snapshots.filter { s ->
            val snapLocalDate = Instant.ofEpochSecond(s.epochSeconds)
                .atZone(SpotPriceClient.BERLIN_ZONE)
                .toLocalDate()
            snapLocalDate == targetDate &&
                s.modulationPct != null &&
                s.modulationPct > 5.0 &&
                s.isHeatingActive &&
                !s.isDhwActive &&
                !s.isThermalDisinfectionActive
        }.sortedBy { it.epochSeconds }

        if (dateSnaps.isEmpty()) return null

        val avgMod = dateSnaps.mapNotNull { it.modulationPct }.average()

        // Calculate active heating duration
        var activeSeconds = 0L
        for (i in dateSnaps.indices) {
            val prevEpoch = if (i > 0) dateSnaps[i - 1].epochSeconds else null
            val currEpoch = dateSnaps[i].epochSeconds
            if (prevEpoch != null && (currEpoch - prevEpoch) in 60..1800) {
                activeSeconds += (currEpoch - prevEpoch)
            } else {
                activeSeconds += 900L // 15 min default for isolated or boundary sample
            }
        }
        val activeHours = max(0.5, activeSeconds / 3600.0)

        val effectiveEnergyKwh = if (totalEnergyKwh >= minRecordedEnergyKwh) {
            totalEnergyKwh
        } else {
            // If eMon is not available (e.g. gateway offline / mock), derive an initial
            // observation from active runtime using current estimated power scaled to modulation
            val modFactor = max(0.15, avgMod / 50.0)
            (store.estimatedPowerKw * modFactor * activeHours).coerceAtLeast(minRecordedEnergyKwh)
        }

        return observeCycle(
            date = dateStr,
            activeHeatingHours = activeHours,
            recordedEnergyKwh = effectiveEnergyKwh,
            averageModulationPct = avgMod,
            store = store,
            applyToStore = applyToStore,
            forceUpdate = forceRecalibrate
        )
    }
}
