package de.breast.telemetry

import kotlinx.serialization.Serializable

@Serializable
data class HeatPumpTelemetrySnapshot(
    val timestampIso: String,
    val epochSeconds: Long,
    val outdoorTempC: Double?,
    val supplyTempC: Double?,
    val returnTempC: Double?,
    val condenserTempC: Double? = null,
    val setpointTempC: Double? = null,
    val modulationPct: Double? = null,
    val demand: String? = null,
    val chStatus: String? = null,
    val spotPriceGrossCt: Double? = null,
    val spotPriceNetCt: Double? = null,
    val dhwTempC: Double? = null,
    val refrigerantStatus: String? = null,
    val compressorStarts: Int? = null
) {
    val deltaTempC: Double?
        get() = if (supplyTempC != null && returnTempC != null) supplyTempC - returnTempC else null

    /**
     * Detects active thermal disinfection (Legionellen-Schutz) cycle.
     * The Bosch controller engages the auxiliary immersion heater (Zuheizer, 6 kW) to lift the
     * DHW storage cylinder above 60°C - 68°C while the heat pump compressor rests at 0% modulation.
     */
    val isThermalDisinfectionActive: Boolean
        get() = ((condenserTempC ?: 0.0) >= 55.0 || (returnTempC ?: 0.0) >= 50.0) &&
            ((modulationPct ?: 0.0) <= 5.0) &&
            (demand?.contains("dhw", ignoreCase = true) == true || (condenserTempC ?: 0.0) >= 60.0)

    val isDhwActive: Boolean
        get() = if (isThermalDisinfectionActive) {
            true
        } else if (refrigerantStatus?.equals("defrost", ignoreCase = true) == true) {
            false
        } else if (!refrigerantStatus.isNullOrBlank()) {
            refrigerantStatus.equals("dhw", ignoreCase = true)
        } else if (demand != null) {
            demand.contains("dhw", ignoreCase = true)
        } else {
            // Legacy / synthetic fallback when demand was not captured by the API:
            // DHW coil return loop is hotter than space heating flow (supplyTempC < returnTempC)
            // or high condenser temperature > 42°C during modulation
            (supplyTempC != null && returnTempC != null && supplyTempC < returnTempC && (modulationPct ?: 0.0) > 10.0) ||
                ((condenserTempC ?: 0.0) > 42.0 && (modulationPct ?: 0.0) > 10.0)
        }

    val isDefrostActive: Boolean
        get() = if (!refrigerantStatus.isNullOrBlank()) {
            refrigerantStatus.equals("defrost", ignoreCase = true)
        } else {
            ((modulationPct ?: 0.0) > 5.0) && !isDhwActive && !isThermalDisinfectionActive && (
                demand?.contains("defrost", ignoreCase = true) == true ||
                    (supplyTempC != null && returnTempC != null && (supplyTempC - returnTempC) < -0.2)
            )
        }

    val isHeatingActive: Boolean
        get() = !isDhwActive && !isDefrostActive && !isThermalDisinfectionActive && ((modulationPct ?: 0.0) > 5.0) && (
            if (!refrigerantStatus.isNullOrBlank()) {
                refrigerantStatus.equals("heating", ignoreCase = true)
            } else {
                demand?.contains("ch", ignoreCase = true) == true ||
                    demand?.contains("hc", ignoreCase = true) == true ||
                    demand?.contains("frost", ignoreCase = true) == true ||
                    (demand == null && chStatus?.equals("on", ignoreCase = true) == true && (modulationPct ?: 0.0) > 10.0 && (deltaTempC ?: 0.0) > 0.5)
            }
        )

    val isIdle: Boolean
        get() = !isHeatingActive && !isDhwActive && !isDefrostActive && !isThermalDisinfectionActive && ((modulationPct ?: 0.0) <= 5.0)

    fun toCsvRow(): String {
        return listOf(
            timestampIso,
            epochSeconds,
            outdoorTempC?.let { String.format("%.2f", it) } ?: "",
            supplyTempC?.let { String.format("%.2f", it) } ?: "",
            returnTempC?.let { String.format("%.2f", it) } ?: "",
            condenserTempC?.let { String.format("%.2f", it) } ?: "",
            setpointTempC?.let { String.format("%.2f", it) } ?: "",
            modulationPct?.let { String.format("%.1f", it) } ?: "",
            demand ?: "",
            chStatus ?: "",
            spotPriceGrossCt?.let { String.format("%.2f", it) } ?: "",
            spotPriceNetCt?.let { String.format("%.2f", it) } ?: "",
            refrigerantStatus ?: "",
            compressorStarts?.toString() ?: ""
        ).joinToString(",")
    }

    companion object {
        const val CSV_HEADER = "timestamp_iso,epoch_seconds,outdoor_temp_c,supply_temp_c,return_temp_c,condenser_temp_c,setpoint_temp_c,modulation_pct,demand,ch_status,spot_price_gross_ct,spot_price_net_ct,refrigerant_status,compressor_starts"

        const val MIN_VALID_SCREED_RETURN_C = 14.0
        const val MAX_VALID_SCREED_RETURN_C = 33.5

        /**
         * Returns the most recent floor-screed return temperature from [snapshots], excluding
         * DHW charging cycles, thermal disinfection, defrost, and post-DHW residual hot-coil readings
         * where returnTempC reflects the 36-66°C DHW heat-exchanger loop instead of the floor slab.
         */
        fun extractCleanScreedReturnTempC(
            snapshots: List<HeatPumpTelemetrySnapshot>,
            lookbackCount: Int = 24
        ): Double? {
            return snapshots.asReversed().take(lookbackCount).firstNotNullOfOrNull { s ->
                val ret = s.returnTempC ?: return@firstNotNullOfOrNull null
                if (s.isDhwActive || s.isThermalDisinfectionActive || s.isDefrostActive) return@firstNotNullOfOrNull null
                if (ret !in MIN_VALID_SCREED_RETURN_C..MAX_VALID_SCREED_RETURN_C) return@firstNotNullOfOrNull null
                val sup = s.supplyTempC
                if (sup != null && ret > sup + 1.5) return@firstNotNullOfOrNull null
                ret
            }
        }
    }
}
