package de.breast.optimizer

import de.breast.api.PointTApiClient
import de.breast.api.SwitchPoint
import de.breast.spot.SpotPriceClient
import de.breast.spot.SpotPriceSlot
import de.breast.weather.HourlyWeatherForecast
import kotlinx.serialization.Serializable
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.math.roundToInt

@Serializable
data class HeatingTemperatureSlider(
    val minTempC: Double = 15.0,
    val maxTempC: Double = 30.0,
    val stepSizeC: Double = 0.5,
    val currentValueC: Double = 21.5
) {
    val snappedTempC: Double
        get() = snap(currentValueC)

    fun snap(rawTempC: Double): Double {
        val clamped = rawTempC.coerceIn(minTempC, maxTempC)
        val steps = ((clamped - minTempC) / stepSizeC).roundToInt()
        return minTempC + (steps * stepSizeC)
    }

    fun withValue(newTempC: Double): HeatingTemperatureSlider =
        copy(currentValueC = snap(newTempC))

    val totalSteps: Int
        get() = ((maxTempC - minTempC) / stepSizeC).roundToInt()

    fun stepIndexFor(tempC: Double = snappedTempC): Int =
        ((snap(tempC) - minTempC) / stepSizeC).roundToInt().coerceIn(0, totalSteps)

    fun tempForStepIndex(stepIndex: Int): Double =
        snap(minTempC + stepIndex * stepSizeC)
}

@Serializable
data class OperationDurationSlider(
    val minHours: Double = 0.5,
    val maxHours: Double = 16.0,
    val stepHours: Double = 0.5,
    val currentHours: Double = 6.0
) {
    val snappedHours: Double
        get() = snap(currentHours)

    val snappedMinutes: Int
        get() = (snappedHours * 60.0).roundToInt()

    fun snap(rawHours: Double): Double {
        val clamped = rawHours.coerceIn(minHours, maxHours)
        val steps = ((clamped - minHours) / stepHours).roundToInt()
        return minHours + (steps * stepHours)
    }

    fun withHours(newHours: Double): OperationDurationSlider =
        copy(currentHours = snap(newHours))

    val totalSteps: Int
        get() = ((maxHours - minHours) / stepHours).roundToInt()

    fun stepIndexFor(hours: Double = snappedHours): Int =
        ((snap(hours) - minHours) / stepHours).roundToInt().coerceIn(0, totalSteps)

    fun hoursForStepIndex(stepIndex: Int): Double =
        snap(minHours + stepIndex * stepHours)
}

@Serializable
data class TimeWindow(
    val date: String,
    val dayOfWeekCode: String,
    val startMinutes: Int,
    val endMinutes: Int,
    val setpoint: String,
    val averageGrossCtPerKwh: Double,
    val averageSpotNetCtPerKwh: Double,
    val estimatedWindowCostEuro: Double = 0.0,
    val estimatedElectricityKwh: Double = 0.0,
    val estimatedAveragePowerKw: Double = 0.0,
    val estimatedModulationPct: Double = 0.0
) {
    constructor(
        startMinutes: Int,
        endMinutes: Int,
        date: String = "",
        dayOfWeekCode: String = "",
        setpoint: String = "comfort"
    ) : this(
        date = date,
        dayOfWeekCode = dayOfWeekCode,
        startMinutes = startMinutes,
        endMinutes = endMinutes,
        setpoint = setpoint,
        averageGrossCtPerKwh = 0.0,
        averageSpotNetCtPerKwh = 0.0
    )

    val durationMinutes: Int get() = endMinutes - startMinutes

    fun formatWindow(): String {
        val sh = startMinutes / 60
        val sm = startMinutes % 60
        val eh = endMinutes / 60
        val em = endMinutes % 60
        val modInfo = if (estimatedModulationPct > 0.0) {
            String.format(java.util.Locale.US, " (%.1f kWh @ ~%.0f%% mod)", estimatedElectricityKwh, estimatedModulationPct)
        } else if (estimatedElectricityKwh > 0.0) {
            String.format(java.util.Locale.US, " (%.1f kWh)", estimatedElectricityKwh)
        } else ""
        return String.format(
            java.util.Locale.US,
            "%s (%s) %02d:%02d - %02d:%02d (%3d min) | Avg Spot: %5.2f ct/kWh (Gross: %5.2f ct/kWh) | Est. Cost: %.2f EUR%s",
            date,
            dayOfWeekCode,
            sh,
            sm,
            eh,
            em,
            durationMinutes,
            averageSpotNetCtPerKwh,
            averageGrossCtPerKwh,
            estimatedWindowCostEuro,
            modInfo
        )
    }
}

@Serializable
data class DailySwitchSchedulePlan(
    val date: String,
    val dayOfWeekCode: String,
    val sharedWindows: List<TimeWindow>,
    val plannedOperationMinutes: Int,
    val budgetCutMinutes: Int,
    val estimatedDailyCostEuro: Double,
    val dailyBudgetEuro: Double?,
    val targetHeatingTempC: Double,
    val heatingWindows: List<TimeWindow>,
    val heatingSwitchPoints: List<SwitchPoint>,
    val dhwWindows: List<TimeWindow>,
    val dhwSwitchPoints: List<SwitchPoint>,
    val estimatedElectricityKwh: Double = 0.0,
    val estimatedDailyTotalElectricityKwh: Double = estimatedElectricityKwh,
    val estimatedDailyTotalCostEuro: Double = estimatedDailyCostEuro,
    val estimatedSetbackElectricityKwh: Double = 0.0,
    val estimatedSetbackCostEuro: Double = 0.0,
    val estimatedSetbackHeatingElectricityKwh: Double = 0.0,
    val estimatedSetbackHeatingCostEuro: Double = 0.0,
    val estimatedSetbackActiveMinutes: Int = 0,
    val estimatedAveragePowerKw: Double = 0.0,
    val estimatedModulationPct: Double = 0.0,
    val estimatedDhwElectricityKwh: Double = 0.0,
    val estimatedDhwCostEuro: Double = 0.0,
    val physicsBreakdown: String? = null,
    val estimatedAvgOutdoorTempC: Double? = null,
    val estimatedCop: Double? = null
)

@Serializable
data class SwitchScheduleConfig(
    val windowCount: Int = 1,
    val targetOperationHoursPerDay: Double = 6.0,
    val minOperationHoursPerDay: Double = 1.5,
    val minWindowMinutes: Int = 45,
    val minGapBetweenWindowsMinutes: Int = 180,
    val temperatureSlider: HeatingTemperatureSlider = HeatingTemperatureSlider(currentValueC = 21.5),
    val inactiveOffTempC: Double = 17.0,
    val syncSetbackTemp: Boolean = false,
    val dailyBudgetEuro: Double? = null,
    val estimatedPowerKw: Double = 0.92,
    val autoPowerModulationEnabled: Boolean = false,
    val maxSwitchPointsPerDay: Int = 2,
    val timeRasterMinutes: Int = 15,
    val heatingOnSetpoint: String = "comfort2",
    val heatingOffSetpoint: String = "eco",
    val dhwOnSetpoint: String = "low",
    val dhwOffSetpoint: String = "off",
    val zeroPriceExtensionEnabled: Boolean = false,
    val zeroPriceThresholdNetCtPerKwh: Double = 0.5,
    val autoWeatherAdaptiveHoursEnabled: Boolean = false,
    val averageOutdoorTempC: Double? = null,
    val decoupleDhwScheduleEnabled: Boolean = false,
    val thermalDisinfectionEnabled: Boolean = false,
    val thermalDisinfectionWeeklyDay: String = "Su",
    val thermalDisinfectionTimeMinutes: Int = 720,
    val maxAllowedInterDayOffHours: Double = 16.0,
    val previousDayWindowEndMinute: Int? = null
) {
    val targetHeatingTempC: Double get() = temperatureSlider.snappedTempC
}

class SwitchProgramScheduler(
    val config: SwitchScheduleConfig = SwitchScheduleConfig()
) {
    companion object {
        fun toBoschDayOfWeek(dayOfWeek: DayOfWeek): String = when (dayOfWeek) {
            DayOfWeek.MONDAY -> "Mo"
            DayOfWeek.TUESDAY -> "Tu"
            DayOfWeek.WEDNESDAY -> "We"
            DayOfWeek.THURSDAY -> "Th"
            DayOfWeek.FRIDAY -> "Fr"
            DayOfWeek.SATURDAY -> "Sa"
            DayOfWeek.SUNDAY -> "Su"
        }

        private val DAY_ORDER = listOf("Mo", "Tu", "We", "Th", "Fr", "Sa", "Su")

        fun parseWindowsFromSummary(summary: String?): List<TimeWindow> {
            if (summary.isNullOrBlank()) return emptyList()
            val regex = Regex("""(\d{1,2}):(\d{2})\s*[–\-]\s*(\d{1,2}):(\d{2})""")
            val match = regex.find(summary) ?: return emptyList()
            val sh = match.groupValues[1].toIntOrNull() ?: return emptyList()
            val sm = match.groupValues[2].toIntOrNull() ?: return emptyList()
            val eh = match.groupValues[3].toIntOrNull() ?: return emptyList()
            val em = match.groupValues[4].toIntOrNull() ?: return emptyList()
            val start = sh * 60 + sm
            val end = eh * 60 + em
            return if (end > start) listOf(TimeWindow(start, end)) else emptyList()
        }

        fun parseWindowsFromSwitchPoints(
            points: List<SwitchPoint>,
            dayOfWeekCode: String,
            onSetpoint: String
        ): List<TimeWindow> {
            val dayPoints = points
                .filter { it.dayOfWeek.equals(dayOfWeekCode, ignoreCase = true) }
                .sortedBy { it.time }
            if (dayPoints.isEmpty()) return emptyList()

            val windows = mutableListOf<TimeWindow>()
            var windowStart: Int? = null

            for (pt in dayPoints) {
                val isOn = pt.setpoint.equals(onSetpoint, ignoreCase = true) ||
                    pt.setpoint.contains("comfort", ignoreCase = true) ||
                    pt.setpoint.contains("high", ignoreCase = true)
                if (isOn) {
                    if (windowStart == null) {
                        windowStart = pt.time
                    }
                } else {
                    if (windowStart != null) {
                        if (pt.time > windowStart) {
                            windows.add(TimeWindow(windowStart, pt.time))
                        }
                        windowStart = null
                    }
                }
            }
            if (windowStart != null && windowStart < 1440) {
                windows.add(TimeWindow(windowStart, 1440))
            }
            return windows
        }

        const val MIDDAY_LOCK_HOUR = 12

        fun isMiddayLocked(hour: Int): Boolean = hour >= MIDDAY_LOCK_HOUR

        fun isHalfRunTimeReached(
            windows: List<TimeWindow>,
            currentMinuteOfDay: Int
        ): Boolean {
            if (windows.isEmpty()) return false
            val totalDuration = windows.sumOf { (it.endMinutes - it.startMinutes).coerceAtLeast(0) }
            if (totalDuration <= 0) return false

            // Check cumulative elapsed runtime across all scheduled windows
            val elapsedMinutes = windows.sumOf { w ->
                (currentMinuteOfDay - w.startMinutes).coerceIn(0, w.endMinutes - w.startMinutes)
            }
            if (elapsedMinutes * 2 >= totalDuration) {
                return true
            }

            // Also check if any single window is running and past its 50% midpoint, or already finished
            for (w in windows) {
                val dur = w.endMinutes - w.startMinutes
                val halfPoint = w.startMinutes + (dur / 2)
                if (currentMinuteOfDay >= halfPoint) {
                    return true
                }
            }
            return false
        }
    }

    private data class RasterSlot(
        val index: Int,
        val startMinutes: Int,
        val endMinutes: Int,
        val spotNetCt: Double,
        val grossCt: Double,
        val slotCostEuro: Double
    )

    fun hasCompleteDayPrices(date: LocalDate, spotSlots: List<SpotPriceSlot>): Boolean {
        val dayStartEpoch = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val dayEndEpoch = date.plusDays(1).atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond

        val coveredSeconds = spotSlots.sumOf { slot ->
            val overlapStart = maxOf(slot.startEpochSeconds, dayStartEpoch)
            val overlapEnd = minOf(slot.endEpochSeconds, dayEndEpoch)
            (overlapEnd - overlapStart).coerceAtLeast(0L)
        }
        return coveredSeconds >= 23L * 3600L
    }

    suspend fun resolveActiveHeatingOnSetpoint(
        apiClient: PointTApiClient,
        gatewayId: String,
        hcId: String = "hc1"
    ): String {
        val hcProgName = apiClient.getActiveSwitchProgramName(gatewayId, "/heatingCircuits/$hcId")
        val existingHcProg = apiClient.getSwitchProgram(gatewayId, "/heatingCircuits/$hcId/switchPrograms/$hcProgName")
        val (detectedOn, _) = detectOnAndOffSetpoints(
            existingPoints = existingHcProg?.switchPoints.orEmpty(),
            defaultOn = config.heatingOnSetpoint,
            defaultOff = config.heatingOffSetpoint
        )
        return detectedOn
    }

    suspend fun fetchHardwareTemperatureSlider(
        apiClient: PointTApiClient,
        gatewayId: String,
        hcId: String = "hc1"
    ): HeatingTemperatureSlider {
        val onLevel = resolveActiveHeatingOnSetpoint(apiClient, gatewayId, hcId)
        val node = apiClient.getResource(gatewayId, "/heatingCircuits/$hcId/temperatureLevels/$onLevel")
            ?: apiClient.getResource(gatewayId, "/heatingCircuits/$hcId/temperatureLevels/${config.heatingOnSetpoint}")
            ?: apiClient.getResource(gatewayId, "/heatingCircuits/$hcId/manualRoomSetpoint")
        val minVal = node?.minValue ?: 15.0
        val maxVal = node?.maxValue ?: 30.0
        val stepVal = node?.stepSize ?: 0.5
        val currVal = node?.value?.toString()?.toDoubleOrNull() ?: config.targetHeatingTempC
        return HeatingTemperatureSlider(
            minTempC = minVal,
            maxTempC = maxVal,
            stepSizeC = stepVal,
            currentValueC = currVal
        )
    }

    suspend fun resolveActiveHeatingOffSetpoint(
        apiClient: PointTApiClient,
        gatewayId: String,
        hcId: String = "hc1"
    ): String {
        val hcProgName = apiClient.getActiveSwitchProgramName(gatewayId, "/heatingCircuits/$hcId")
        val existingHcProg = apiClient.getSwitchProgram(gatewayId, "/heatingCircuits/$hcId/switchPrograms/$hcProgName")
        val (_, detectedOff) = detectOnAndOffSetpoints(
            existingPoints = existingHcProg?.switchPoints.orEmpty(),
            defaultOn = config.heatingOnSetpoint,
            defaultOff = config.heatingOffSetpoint
        )
        return detectedOff
    }

    suspend fun fetchHardwareSetbackTempC(
        apiClient: PointTApiClient,
        gatewayId: String,
        hcId: String = "hc1"
    ): Double? {
        val offLevel = resolveActiveHeatingOffSetpoint(apiClient, gatewayId, hcId)
        val node = apiClient.getResource(gatewayId, "/heatingCircuits/$hcId/temperatureLevels/$offLevel")
            ?: apiClient.getResource(gatewayId, "/heatingCircuits/$hcId/temperatureLevels/${config.heatingOffSetpoint}")
        return node?.value?.toString()?.toDoubleOrNull()?.coerceIn(15.0, 21.0)
    }

    suspend fun applySetbackTemperatureSliderValue(
        apiClient: PointTApiClient,
        gatewayId: String,
        sliderTempC: Double,
        hcId: String = "hc1"
    ): Double {
        val setbackSlider = HeatingTemperatureSlider(minTempC = 15.0, maxTempC = 21.0, stepSizeC = 0.5)
        val snapped = setbackSlider.snap(sliderTempC)
        val offLevel = resolveActiveHeatingOffSetpoint(apiClient, gatewayId, hcId)
        apiClient.setHeatingTemperatureLevel(
            gatewayId = gatewayId,
            hcId = hcId,
            levelName = offLevel,
            temperatureCelsius = snapped
        )
        return snapped
    }

    suspend fun applyTemperatureSliderValue(
        apiClient: PointTApiClient,
        gatewayId: String,
        sliderTempC: Double,
        hcId: String = "hc1"
    ): Double {
        val snapped = config.temperatureSlider.snap(sliderTempC)
        val onLevel = resolveActiveHeatingOnSetpoint(apiClient, gatewayId, hcId)
        apiClient.setHeatingTemperatureLevel(
            gatewayId = gatewayId,
            hcId = hcId,
            levelName = onLevel,
            temperatureCelsius = snapped
        )
        return snapped
    }

    fun buildDailySwitchSchedule(
        date: LocalDate,
        spotSlots: List<SpotPriceSlot>,
        weatherForecast: List<HourlyWeatherForecast> = emptyList(),
        holisticConfig: HolisticOptimizationConfig? = null
    ): DailySwitchSchedulePlan? {
        if (holisticConfig != null) {
            val effectiveHolistic = if (holisticConfig.previousDayWindowEndMinute == null && config.previousDayWindowEndMinute != null) {
                holisticConfig.copy(previousDayWindowEndMinute = config.previousDayWindowEndMinute)
            } else {
                holisticConfig
            }
            val holisticOptimizer = HolisticScheduleOptimizer(config = effectiveHolistic)
            val plan = holisticOptimizer.buildSchedule(date, spotSlots, weatherForecast)
            if (plan != null) return plan
        }

        val rasterSlots = buildDayRasterSlots(date, spotSlots)
        if (rasterSlots.isEmpty()) return null

        val dayCode = toBoschDayOfWeek(date.dayOfWeek)
        val dateStr = date.toString()
        val targetMaxMinutes = if (config.autoWeatherAdaptiveHoursEnabled && config.averageOutdoorTempC != null) {
            val tOut = config.averageOutdoorTempC
            // Base demand: 3.5h at 16°C; +0.5h for every 1°C colder. Clamped to [minHours, 16.0h]
            val adaptiveHours = (3.5 + 0.5 * (16.0 - tOut)).coerceIn(config.minOperationHoursPerDay, 16.0)
            (adaptiveHours * 60.0).roundToInt()
        } else {
            (config.targetOperationHoursPerDay * 60.0).roundToInt()
        }

        val sharedWindows = findOptimalSharedWindowsWithBudget(dateStr, dayCode, rasterSlots, targetMaxMinutes)
        val plannedMinutes = sharedWindows.sumOf { it.durationMinutes }
        val budgetCutMinutes = if (config.dailyBudgetEuro != null) {
            (targetMaxMinutes - plannedMinutes).coerceAtLeast(0)
        } else {
            0
        }
        val totalCostEuro = sharedWindows.sumOf { it.estimatedWindowCostEuro }

        val isSundayDisinfection = config.thermalDisinfectionEnabled &&
            (date.dayOfWeek == DayOfWeek.SUNDAY || dayCode.equals(config.thermalDisinfectionWeeklyDay, ignoreCase = true))
        val tdStartMin = config.thermalDisinfectionTimeMinutes - 30
        val tdEndMin = config.thermalDisinfectionTimeMinutes + 90

        val heatingWindows = sharedWindows.map { it.copy(setpoint = config.heatingOnSetpoint) }
        val dhwWindows = if (config.decoupleDhwScheduleEnabled) {
            if (isSundayDisinfection) {
                listOf(
                    TimeWindow(
                        date = dateStr,
                        dayOfWeekCode = dayCode,
                        startMinutes = tdStartMin,
                        endMinutes = tdEndMin,
                        setpoint = config.dhwOnSetpoint
                    )
                )
            } else {
                val dhwDurationMin = 60
                val dhwSlotsCount = (dhwDurationMin / config.timeRasterMinutes).coerceAtLeast(1)
                val minSlot = (660 / config.timeRasterMinutes).coerceIn(0, rasterSlots.size - dhwSlotsCount)
                val maxSlot = (960 / config.timeRasterMinutes).coerceIn(minSlot + dhwSlotsCount, rasterSlots.size)
                var bestSlot = minSlot
                var bestCost = Double.MAX_VALUE
                for (s in minSlot..(maxSlot - dhwSlotsCount)) {
                    val cost = (s until (s + dhwSlotsCount)).sumOf { rasterSlots[it].slotCostEuro }
                    if (cost < bestCost) {
                        bestCost = cost
                        bestSlot = s
                    }
                }
                listOf(
                    TimeWindow(
                        date = dateStr,
                        dayOfWeekCode = dayCode,
                        startMinutes = rasterSlots[bestSlot].startMinutes,
                        endMinutes = rasterSlots[bestSlot + dhwSlotsCount - 1].endMinutes,
                        setpoint = config.dhwOnSetpoint
                    )
                )
            }
        } else {
            sharedWindows.map { it.copy(setpoint = config.dhwOnSetpoint) }
        }

        val heatingSwitchPoints = windowsToSwitchPoints(
            dayOfWeekCode = dayCode,
            windows = heatingWindows,
            onSetpoint = config.heatingOnSetpoint,
            offSetpoint = config.heatingOffSetpoint,
            maxSwitchPoints = config.maxSwitchPointsPerDay
        )

        val dhwSwitchPoints = windowsToSwitchPoints(
            dayOfWeekCode = dayCode,
            windows = dhwWindows,
            onSetpoint = config.dhwOnSetpoint,
            offSetpoint = config.dhwOffSetpoint,
            maxSwitchPoints = config.maxSwitchPointsPerDay
        )

        val totalKwh = sharedWindows.sumOf { it.estimatedElectricityKwh }
        val avgPower = if (plannedMinutes > 0) totalKwh / (plannedMinutes / 60.0) else 0.0
        val avgMod = if (sharedWindows.isNotEmpty()) sharedWindows.map { it.estimatedModulationPct }.average() else 0.0

        return DailySwitchSchedulePlan(
            date = dateStr,
            dayOfWeekCode = dayCode,
            sharedWindows = sharedWindows,
            plannedOperationMinutes = plannedMinutes,
            budgetCutMinutes = budgetCutMinutes,
            estimatedDailyCostEuro = totalCostEuro,
            dailyBudgetEuro = config.dailyBudgetEuro,
            targetHeatingTempC = config.targetHeatingTempC,
            heatingWindows = heatingWindows,
            heatingSwitchPoints = heatingSwitchPoints,
            dhwWindows = dhwWindows,
            dhwSwitchPoints = dhwSwitchPoints,
            estimatedElectricityKwh = totalKwh,
            estimatedAveragePowerKw = avgPower,
            estimatedModulationPct = avgMod
        )
    }

    private fun buildDayRasterSlots(
        date: LocalDate,
        spotSlots: List<SpotPriceSlot>
    ): List<RasterSlot> {
        val dayStartEpoch = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val dayEndEpoch = date.plusDays(1).atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond

        val relevant = spotSlots.filter { it.endEpochSeconds > dayStartEpoch && it.startEpochSeconds < dayEndEpoch }
        if (relevant.isEmpty()) return emptyList()

        val raster = config.timeRasterMinutes.coerceAtLeast(15)
        val slotHours = raster / 60.0
        val numSlots = 1440 / raster
        val result = mutableListOf<RasterSlot>()

        val effectivePowerKw = if (config.autoPowerModulationEnabled && config.averageOutdoorTempC != null) {
            val tOut = config.averageOutdoorTempC
            val tFlow = 21.5 + 0.75 * (20.0 - tOut)
            val cop = ((273.15 + tFlow) / kotlin.math.max(4.0, tFlow - tOut) * 0.46).coerceIn(1.6, 6.5)
            val heatLossKw = kotlin.math.max(0.0, 21.5 - tOut) * 0.150
            val dailyHeatNeed = 24.0 * heatLossKw
            val targetHours = kotlin.math.max(1.0, config.targetOperationHoursPerDay)
            val thPower = (dailyHeatNeed / targetHours).coerceIn(1.8, 9.0)
            (thPower / cop + 0.04).coerceIn(0.45, 2.40)
        } else {
            config.estimatedPowerKw
        }

        for (i in 0 until numSlots) {
            val startMin = i * raster
            val endMin = (i + 1) * raster
            val slotMidEpoch = dayStartEpoch + startMin * 60L + (raster * 30L)
            val matching = relevant.firstOrNull { slotMidEpoch in it.startEpochSeconds until it.endEpochSeconds }
                ?: relevant.minByOrNull { kotlin.math.abs(it.startEpochSeconds - slotMidEpoch) }
                ?: continue

            val slotEnergyKwh = effectivePowerKw * slotHours
            val slotCostEuro = (matching.totalGrossCtPerKwh / 100.0) * slotEnergyKwh

            result.add(
                RasterSlot(
                    index = i,
                    startMinutes = startMin,
                    endMinutes = endMin,
                    spotNetCt = matching.spotNetCtPerKwh,
                    grossCt = matching.totalGrossCtPerKwh,
                    slotCostEuro = slotCostEuro
                )
            )
        }
        return result
    }

    private fun findOptimalSharedWindowsWithBudget(
        dateStr: String,
        dayCode: String,
        rasterSlots: List<RasterSlot>,
        effectiveMaxMinutes: Int = ((config.targetOperationHoursPerDay * 60.0).roundToInt())
    ): List<TimeWindow> {
        val raster = config.timeRasterMinutes.coerceAtLeast(15)
        val n = rasterSlots.size
        // Reserve the final 23:45 switchpoint slot for turning OFF so the next day never inherits ON across midnight
        val usableN = (n - 1).coerceAtLeast(1)

        val numWindows = config.windowCount.coerceIn(1, (config.maxSwitchPointsPerDay / 2).coerceAtLeast(1))
        val maxOnSlots = (effectiveMaxMinutes / raster).coerceIn(numWindows, usableN)
        val minOnSlots = ((config.minOperationHoursPerDay * 60.0) / raster).roundToInt()
            .coerceIn(numWindows, maxOnSlots)
        val minWindowSlots = (config.minWindowMinutes / raster).coerceIn(1, maxOnSlots / numWindows)
        val minGapSlots = (config.minGapBetweenWindowsMinutes / raster).coerceAtLeast(1)

        val prefixGross = DoubleArray(n + 1)
        val prefixNet = DoubleArray(n + 1)
        val prefixEuro = DoubleArray(n + 1)
        for (i in 0 until n) {
            prefixGross[i + 1] = prefixGross[i] + rasterSlots[i].grossCt
            prefixNet[i + 1] = prefixNet[i] + rasterSlots[i].spotNetCt
            prefixEuro[i + 1] = prefixEuro[i] + rasterSlots[i].slotCostEuro
        }

        val budget = config.dailyBudgetEuro
        val inf = 1e12

        // Fast & exact sliding-window search for a single contiguous lowest-price window (2 switch points/day: 1 ON + 1 OFF)
        if (numWindows == 1) {
            var chosenLen = minOnSlots
            var chosenStartIdx = 0

            for (on in maxOnSlots downTo minOnSlots) {
                var bestStart = 0
                var bestEuro = inf
                for (startIdx in 0..(usableN - on)) {
                    val endIdx = startIdx + on
                    val winEuro = prefixEuro[endIdx] - prefixEuro[startIdx]
                    if (winEuro < bestEuro - 1e-9) {
                        bestEuro = winEuro
                        bestStart = startIdx
                    }
                }
                chosenLen = on
                chosenStartIdx = bestStart
                if (budget == null || bestEuro <= budget + 1e-9) {
                    break
                }
            }

            var startIdx = chosenStartIdx
            var endIdx = chosenStartIdx + chosenLen

            // OPPORTUNITY EXTENSION (Zero / Negative Spot Price Absorber):
            // If contiguous adjacent slots have spot price <= threshold (e.g. <= 0.5 ct/kWh),
            // seamlessly expand forward and backward into free energy to pre-charge floors & buffer!
            if (config.zeroPriceExtensionEnabled) {
                while (endIdx < usableN && rasterSlots[endIdx].spotNetCt <= config.zeroPriceThresholdNetCtPerKwh) {
                    val nextEnd = endIdx + 1
                    val newCost = prefixEuro[nextEnd] - prefixEuro[startIdx]
                    if (budget != null && newCost > budget + 1e-9) break
                    endIdx = nextEnd
                }
                while (startIdx > 0 && rasterSlots[startIdx - 1].spotNetCt <= config.zeroPriceThresholdNetCtPerKwh) {
                    val prevStart = startIdx - 1
                    val newCost = prefixEuro[endIdx] - prefixEuro[prevStart]
                    if (budget != null && newCost > budget + 1e-9) break
                    startIdx = prevStart
                }
                chosenLen = endIdx - startIdx
                chosenStartIdx = startIdx
            }

            val avgGross = (prefixGross[endIdx] - prefixGross[chosenStartIdx]) / chosenLen
            val avgNet = (prefixNet[endIdx] - prefixNet[chosenStartIdx]) / chosenLen
            val winEuro = prefixEuro[endIdx] - prefixEuro[chosenStartIdx]
            val winDurationH = (rasterSlots[endIdx - 1].endMinutes - rasterSlots[chosenStartIdx].startMinutes) / 60.0
            val effectivePowerKw = if (rasterSlots.isNotEmpty() && winDurationH > 0 && rasterSlots[0].grossCt > 0.0) {
                (rasterSlots[0].slotCostEuro / (rasterSlots[0].grossCt / 100.0)) / (raster / 60.0)
            } else config.estimatedPowerKw
            val winKwh = effectivePowerKw * winDurationH
            val modPct = if (config.autoPowerModulationEnabled) {
                (effectivePowerKw / 2.40 * 100.0).coerceIn(20.0, 100.0)
            } else 0.0

            return listOf(
                TimeWindow(
                    date = dateStr,
                    dayOfWeekCode = dayCode,
                    startMinutes = rasterSlots[chosenStartIdx].startMinutes,
                    endMinutes = rasterSlots[endIdx - 1].endMinutes,
                    setpoint = config.heatingOnSetpoint,
                    averageGrossCtPerKwh = avgGross,
                    averageSpotNetCtPerKwh = avgNet,
                    estimatedWindowCostEuro = winEuro,
                    estimatedElectricityKwh = winKwh,
                    estimatedAveragePowerKw = effectivePowerKw,
                    estimatedModulationPct = modPct
                )
            )
        }

        val dp = Array(numWindows + 1) { Array(usableN + 1) { DoubleArray(maxOnSlots + 1) { inf } } }
        val back = Array(numWindows + 1) { Array(usableN + 1) { IntArray(maxOnSlots + 1) { -1 } } }

        for (i in 0..usableN) {
            dp[0][i][0] = 0.0
        }

        for (w in 1..numWindows) {
            for (i in 1..usableN) {
                for (on in 0..maxOnSlots) {
                    if (dp[w][i - 1][on] < dp[w][i][on]) {
                        dp[w][i][on] = dp[w][i - 1][on]
                        back[w][i][on] = -1
                    }

                    val maxLen = minOf(i, on)
                    for (len in minWindowSlots..maxLen) {
                        val startIdx = i - len
                        val prevEnd = if (w == 1) startIdx else (startIdx - minGapSlots)
                        if (prevEnd < 0) continue

                        val prevCost = dp[w - 1][prevEnd][on - len]
                        if (prevCost >= inf) continue

                        val windowEuro = prefixEuro[i] - prefixEuro[startIdx]
                        val candidateEuro = prevCost + windowEuro
                        if (candidateEuro < dp[w][i][on]) {
                            dp[w][i][on] = candidateEuro
                            back[w][i][on] = startIdx
                        }
                    }
                }
            }
        }

        var chosenOnSlots = maxOnSlots
        if (budget != null) {
            var foundWithinBudget = false
            for (on in maxOnSlots downTo minOnSlots) {
                val costEuro = dp[numWindows][usableN][on]
                if (costEuro <= budget + 1e-9) {
                    chosenOnSlots = on
                    foundWithinBudget = true
                    break
                }
            }
            if (!foundWithinBudget) {
                chosenOnSlots = minOnSlots
            }
        }

        var currW = numWindows
        while (currW > 1 && dp[currW][usableN][chosenOnSlots] >= inf) {
            currW -= 1
        }
        if (dp[currW][usableN][chosenOnSlots] >= inf) {
            return emptyList()
        }

        val windows = mutableListOf<TimeWindow>()
        var currI = usableN
        var currOn = chosenOnSlots

        while (currW > 0 && currI > 0 && currOn > 0) {
            val b = back[currW][currI][currOn]
            if (b == -1) {
                currI -= 1
            } else if (b >= 0) {
                val startIdx = b
                val endIdx = currI
                val len = endIdx - startIdx
                val avgGross = (prefixGross[endIdx] - prefixGross[startIdx]) / len
                val avgNet = (prefixNet[endIdx] - prefixNet[startIdx]) / len
                val winEuro = prefixEuro[endIdx] - prefixEuro[startIdx]
                val winDurationH = (rasterSlots[endIdx - 1].endMinutes - rasterSlots[startIdx].startMinutes) / 60.0
                val effectivePowerKw = if (rasterSlots.isNotEmpty() && winDurationH > 0 && rasterSlots[0].grossCt > 0.0) {
                    (rasterSlots[0].slotCostEuro / (rasterSlots[0].grossCt / 100.0)) / (raster / 60.0)
                } else config.estimatedPowerKw
                val winKwh = effectivePowerKw * winDurationH
                val modPct = if (config.autoPowerModulationEnabled) {
                    (effectivePowerKw / 2.40 * 100.0).coerceIn(20.0, 100.0)
                } else 0.0

                windows.add(
                    TimeWindow(
                        date = dateStr,
                        dayOfWeekCode = dayCode,
                        startMinutes = rasterSlots[startIdx].startMinutes,
                        endMinutes = rasterSlots[endIdx - 1].endMinutes,
                        setpoint = config.heatingOnSetpoint,
                        averageGrossCtPerKwh = avgGross,
                        averageSpotNetCtPerKwh = avgNet,
                        estimatedWindowCostEuro = winEuro,
                        estimatedElectricityKwh = winKwh,
                        estimatedAveragePowerKw = effectivePowerKw,
                        estimatedModulationPct = modPct
                    )
                )
                currOn -= len
                currI = if (currW == 1) startIdx else (startIdx - minGapSlots)
                currW -= 1
            } else {
                break
            }
        }

        return windows.sortedBy { it.startMinutes }
    }

    internal fun windowsToSwitchPoints(
        dayOfWeekCode: String,
        windows: List<TimeWindow>,
        onSetpoint: String,
        offSetpoint: String,
        maxSwitchPoints: Int,
        rasterOverrideMinutes: Int? = null,
        currentMinuteOfDay: Int? = null
    ): List<SwitchPoint> {
        val raster = (rasterOverrideMinutes ?: config.timeRasterMinutes).coerceAtLeast(15)
        val maxTime = 1440 - raster
        val points = mutableListOf<SwitchPoint>()
        val maxWindows = (maxSwitchPoints / 2).coerceAtLeast(1)

        val selectedWindows = if (windows.size > maxWindows && currentMinuteOfDay != null) {
            windows.filter { it.endMinutes > currentMinuteOfDay }
                .take(maxWindows)
                .ifEmpty { windows.takeLast(maxWindows) }
        } else {
            windows.take(maxWindows)
        }

        for (win in selectedWindows) {
            val startMin = ((win.startMinutes / raster) * raster).coerceIn(0, maxTime - raster)
            val endMin = (((win.endMinutes + raster - 1) / raster) * raster).coerceIn(startMin + raster, maxTime)
            points.add(SwitchPoint(dayOfWeek = dayOfWeekCode, setpoint = onSetpoint, time = startMin))
            points.add(SwitchPoint(dayOfWeek = dayOfWeekCode, setpoint = offSetpoint, time = endMin))
        }

        return points.sortedBy { it.time }
    }

    internal fun detectOnAndOffSetpoints(
        existingPoints: List<SwitchPoint>,
        defaultOn: String,
        defaultOff: String
    ): Pair<String, String> {
        val distinct = existingPoints.map { it.setpoint }.distinct()
        if (distinct.isEmpty()) return defaultOn to defaultOff
        // Priority order ensures "off" is chosen before "low" on DHW circuits where "low" (42°C) is the ON setpoint
        val offPriority = listOf("off", "eco", "setback", "night", "low")
        val detectedOff = offPriority.firstNotNullOfOrNull { candidate ->
            distinct.firstOrNull { it.equals(candidate, ignoreCase = true) }
        }
            ?: existingPoints.maxByOrNull { it.time }?.setpoint
            ?: defaultOff
        val detectedOn = distinct.firstOrNull { it != detectedOff }
            ?: existingPoints.minByOrNull { it.time }?.setpoint
            ?: defaultOn
        return detectedOn to detectedOff
    }

    fun mergeWithExistingWeekSchedule(
        existingSwitchPoints: List<SwitchPoint>,
        updatedDays: Map<String, List<SwitchPoint>>
    ): List<SwitchPoint> {
        val kept = existingSwitchPoints.filter { it.dayOfWeek !in updatedDays.keys }
        val combined = kept + updatedDays.values.flatten()
        return combined.sortedWith(
            compareBy<SwitchPoint>(
                { DAY_ORDER.indexOf(it.dayOfWeek).let { idx -> if (idx == -1) 99 else idx } },
                { it.time }
            )
        )
    }

    /**
     * Computes a canonical signature string for the switch points of a specific day of the week.
     * Used for detecting manual adjustments on the heat pump outside this application.
     */
    fun computeDaySignature(points: List<SwitchPoint>, dayOfWeekCode: String): String {
        return points
            .filter { it.dayOfWeek.equals(dayOfWeekCode, ignoreCase = true) }
            .sortedBy { it.time }
            .joinToString(";") { "${it.time}:${it.setpoint}" }
    }

    data class SyncDetailedResult(
        val logs: List<String>,
        val appliedHcSignatures: Map<String, String>,
        val isSuccess: Boolean,
        val protectedDays: Set<String> = emptySet(),
        val liveHcSignatureByDay: Map<String, String> = emptyMap(),
        val liveTodayWindows: List<TimeWindow> = emptyList()
    )

    suspend fun syncSchedulesToHeatPumpDetailed(
        apiClient: PointTApiClient,
        gatewayId: String,
        plans: List<DailySwitchSchedulePlan>,
        hcId: String = "hc1",
        dhwId: String = "dhw1",
        dryRun: Boolean = true,
        currentMinuteOfDay: Int? = null,
        todayDayCode: String? = null,
        forcePush: Boolean = false,
        allowOverrideProtectedToday: Boolean = false
    ): SyncDetailedResult {
        val logs = mutableListOf<String>()
        val prefix = if (dryRun) "[DRY-RUN]" else "[LIVE-SYNC]"
        val sliderTemp = config.targetHeatingTempC
        val protectedDays = mutableSetOf<String>()
        var liveTodayWindows = emptyList<TimeWindow>()

        if (dryRun) {
            var hcUpdatesByDay = plans.associate { it.dayOfWeekCode to it.heatingSwitchPoints }
            if (!allowOverrideProtectedToday && todayDayCode != null && currentMinuteOfDay != null) {
                val isMidday = currentMinuteOfDay >= MIDDAY_LOCK_HOUR * 60
                if (isMidday) {
                    hcUpdatesByDay = hcUpdatesByDay.filterKeys { it != todayDayCode }
                    protectedDays.add(todayDayCode)
                    val reason = "midday lock active (${currentMinuteOfDay / 60}:${String.format("%02d", currentMinuteOfDay % 60)} >= 12:00)"
                    logs.add("$prefix Protected today's ($todayDayCode) running schedule: $reason. Preserving today.")
                }
            }
            logs.add(
                "$prefix Would set Heating Target Temperature Slider on /heatingCircuits/$hcId: " +
                    "${sliderTemp}°C (range ${config.temperatureSlider.minTempC}..${config.temperatureSlider.maxTempC}°C, step ${config.temperatureSlider.stepSizeC}°C)"
            )
            logs.add("$prefix Would update /heatingCircuits/$hcId/switchPrograms/A and /dhwCircuits/$dhwId/switchPrograms/A for days ${hcUpdatesByDay.keys}:")
            plans.filter { it.dayOfWeekCode in hcUpdatesByDay.keys }.forEach { plan ->
                plan.heatingSwitchPoints.forEach { hcSp ->
                    val stateLabel = if (hcSp.setpoint == config.heatingOnSetpoint) "ON (${sliderTemp}°C)" else "OFF"
                    logs.add("   ${hcSp.dayOfWeek} ${hcSp.formatTimeHm()} (t=${hcSp.time}) -> Space Heating=$stateLabel")
                }
                plan.dhwSwitchPoints.forEach { dhwSp ->
                    logs.add("   ${dhwSp.dayOfWeek} ${dhwSp.formatTimeHm()} (t=${dhwSp.time}) -> Hot Water=${dhwSp.setpoint}")
                }
            }
            val drySignatures = hcUpdatesByDay.mapValues { (day, pts) -> computeDaySignature(pts, day) }
            return SyncDetailedResult(logs, drySignatures, isSuccess = true, protectedDays = protectedDays)
        }

        // 1. Read existing HC1 and DHW1 switchPrograms first so we match the hardware's exact setpoint names & raster
        val hcProgName = apiClient.getActiveSwitchProgramName(gatewayId, "/heatingCircuits/$hcId")
        val hcProgPath = "/heatingCircuits/$hcId/switchPrograms/$hcProgName"
        val existingHcProg = apiClient.getSwitchProgram(gatewayId, hcProgPath)
        val (hcOnSetpoint, hcOffSetpoint) = detectOnAndOffSetpoints(
            existingPoints = existingHcProg?.switchPoints.orEmpty(),
            defaultOn = config.heatingOnSetpoint,
            defaultOff = config.heatingOffSetpoint
        )
        val hcRaster = existingHcProg?.switchPointTimeRaster ?: config.timeRasterMinutes
        val hcMaxPerDay = minOf(
            existingHcProg?.maxNbOfSwitchPointsPerDay ?: config.maxSwitchPointsPerDay,
            config.maxSwitchPointsPerDay
        )

        val dhwProgName = apiClient.getActiveSwitchProgramName(gatewayId, "/dhwCircuits/$dhwId")
        val dhwProgPath = "/dhwCircuits/$dhwId/switchPrograms/$dhwProgName"
        val existingDhwProg = apiClient.getSwitchProgram(gatewayId, dhwProgPath)
        val (dhwOnSetpoint, dhwOffSetpoint) = detectOnAndOffSetpoints(
            existingPoints = existingDhwProg?.switchPoints.orEmpty(),
            defaultOn = config.dhwOnSetpoint,
            defaultOff = config.dhwOffSetpoint
        )
        val dhwRaster = existingDhwProg?.switchPointTimeRaster ?: config.timeRasterMinutes
        val dhwMaxPerDay = existingDhwProg?.maxNbOfSwitchPointsPerDay ?: 4

        val liveHcSignatureByDay = DAY_ORDER
            .map { day -> day to computeDaySignature(existingHcProg?.switchPoints.orEmpty(), day) }
            .filter { it.second.isNotBlank() }
            .toMap()

        // 2. Build switchPoints using hardware-detected setpoint names, time raster, and per-day switch point cap
        var hcUpdatesByDay = plans.mapIndexed { idx, plan ->
            plan.dayOfWeekCode to windowsToSwitchPoints(
                dayOfWeekCode = plan.dayOfWeekCode,
                windows = plan.heatingWindows.ifEmpty { plan.sharedWindows },
                onSetpoint = hcOnSetpoint,
                offSetpoint = hcOffSetpoint,
                maxSwitchPoints = hcMaxPerDay,
                rasterOverrideMinutes = hcRaster,
                currentMinuteOfDay = if (idx == 0) currentMinuteOfDay else null
            )
        }.toMap()
        var dhwUpdatesByDay = plans.mapIndexed { idx, plan ->
            plan.dayOfWeekCode to windowsToSwitchPoints(
                dayOfWeekCode = plan.dayOfWeekCode,
                windows = plan.dhwWindows.ifEmpty { plan.sharedWindows },
                onSetpoint = dhwOnSetpoint,
                offSetpoint = dhwOffSetpoint,
                maxSwitchPoints = dhwMaxPerDay,
                rasterOverrideMinutes = dhwRaster,
                currentMinuteOfDay = if (idx == 0) currentMinuteOfDay else null
            )
        }.toMap()

        // HARDWARE RUNTIME & MIDDAY LOCK PROTECTION:
        // Once midday arrives (12:00 CET or currentMinuteOfDay >= 720), or if today's running schedule has reached half its runtime,
        // DO NOT overwrite today's switch points on the heat pump (unless user explicitly confirmed override via modal).
        if (todayDayCode != null && currentMinuteOfDay != null) {
            val existingTodayWindows = parseWindowsFromSwitchPoints(
                points = existingHcProg?.switchPoints.orEmpty(),
                dayOfWeekCode = todayDayCode,
                onSetpoint = hcOnSetpoint
            )
            liveTodayWindows = existingTodayWindows
            if (!allowOverrideProtectedToday) {
                val isMidday = currentMinuteOfDay >= MIDDAY_LOCK_HOUR * 60
                val halfReached = isHalfRunTimeReached(existingTodayWindows, currentMinuteOfDay)
                if (isMidday || halfReached) {
                    if (hcUpdatesByDay.containsKey(todayDayCode)) {
                        hcUpdatesByDay = hcUpdatesByDay.filterKeys { it != todayDayCode }
                        dhwUpdatesByDay = dhwUpdatesByDay.filterKeys { it != todayDayCode }
                        protectedDays.add(todayDayCode)
                        val runningWinStr = existingTodayWindows.firstOrNull()?.let { w ->
                            String.format("%02d:%02d - %02d:%02d (%d min)", w.startMinutes / 60, w.startMinutes % 60, w.endMinutes / 60, w.endMinutes % 60, w.durationMinutes)
                        } ?: "active window"
                        val reason = if (isMidday) {
                            "midday lock active (${currentMinuteOfDay / 60}:${String.format("%02d", currentMinuteOfDay % 60)} >= 12:00)"
                        } else {
                            "half of run time reached (${currentMinuteOfDay / 60}:${String.format("%02d", currentMinuteOfDay % 60)})"
                        }
                        logs.add(
                            "$prefix Protected today's ($todayDayCode) running schedule ($runningWinStr): " +
                                "$reason. Preserving existing switch points on heat pump."
                        )
                    }
                }
            }
        }

        if (hcUpdatesByDay.isEmpty() && dhwUpdatesByDay.isEmpty()) {
            logs.add("$prefix All candidate days protected; skipped heat pump write.")
            return SyncDetailedResult(
                logs = logs,
                appliedHcSignatures = emptyMap(),
                isSuccess = true,
                protectedDays = protectedDays,
                liveHcSignatureByDay = liveHcSignatureByDay,
                liveTodayWindows = liveTodayWindows
            )
        }

        // 3. Update ONLY the Heating ON target temperature level when switch points are actually pushed
        val prevComfortNode = apiClient.getResource(gatewayId, "/heatingCircuits/$hcId/temperatureLevels/$hcOnSetpoint")
        val prevComfortVal = prevComfortNode?.value?.toString() ?: "?"
        val comfortTempOk = apiClient.setHeatingTemperatureLevel(
            gatewayId = gatewayId,
            hcId = hcId,
            levelName = hcOnSetpoint,
            temperatureCelsius = sliderTemp
        )

        // Sync setback (eco) temperature only if user configured it in BREAST;
        // otherwise preserve any manual HomeCom Easy adjustment (only restoring legacy 15.0°C floor to 17.0°C).
        val ecoNode = apiClient.getResource(gatewayId, "/heatingCircuits/$hcId/temperatureLevels/$hcOffSetpoint")
        val currentEcoC = ecoNode?.value?.toString()?.toDoubleOrNull()
        val desiredEcoC = config.inactiveOffTempC.coerceIn(15.0, 21.0)
        val setbackStatus = if (config.syncSetbackTemp) {
            if (currentEcoC == null || kotlin.math.abs(currentEcoC - desiredEcoC) >= 0.1) {
                val updated = apiClient.setHeatingTemperatureLevel(
                    gatewayId = gatewayId,
                    hcId = hcId,
                    levelName = hcOffSetpoint,
                    temperatureCelsius = desiredEcoC
                )
                "setback $hcOffSetpoint: ${currentEcoC ?: "?"}°C -> ${desiredEcoC}°C (ok=$updated)"
            } else {
                "setback $hcOffSetpoint=${currentEcoC}°C (synced)"
            }
        } else if (currentEcoC != null && currentEcoC <= 15.0) {
            val restored = apiClient.setHeatingTemperatureLevel(
                gatewayId = gatewayId,
                hcId = hcId,
                levelName = hcOffSetpoint,
                temperatureCelsius = 17.0
            )
            "restored setback $hcOffSetpoint: 15.0°C -> 17.0°C (ok=$restored)"
        } else {
            "setback $hcOffSetpoint=${currentEcoC ?: "?"}°C (untouched)"
        }

        logs.add(
            "$prefix PUT /heatingCircuits/$hcId/temperatureLevels/$hcOnSetpoint: $prevComfortVal°C -> ${sliderTemp}°C (ok=$comfortTempOk) | $setbackStatus"
        )

        val mergedHcPoints = mergeWithExistingWeekSchedule(
            existingSwitchPoints = existingHcProg?.switchPoints.orEmpty(),
            updatedDays = hcUpdatesByDay
        )
        val hcPutRes = apiClient.putSwitchProgramDetailed(
            gatewayId = gatewayId,
            programResourcePath = hcProgPath,
            switchPoints = mergedHcPoints,
            existingProgram = existingHcProg
        )
        val hcAuto = apiClient.setHeatingOperationMode(gatewayId, hcId, "auto")
        logs.add(
            "$prefix PUT $hcProgPath [setpoints=$hcOnSetpoint/$hcOffSetpoint, raster=${hcRaster}m, pts=${mergedHcPoints.size}] -> " +
                "ok=${hcPutRes.ok} (HTTP ${hcPutRes.httpCode}, fmt=${hcPutRes.usedFormat}), mode=auto($hcAuto)" +
                if (!hcPutRes.ok && hcPutRes.responseBody.isNotBlank()) "\n   Err: ${hcPutRes.responseBody}" else ""
        )

        val mergedDhwPoints = mergeWithExistingWeekSchedule(
            existingSwitchPoints = existingDhwProg?.switchPoints.orEmpty(),
            updatedDays = dhwUpdatesByDay
        )
        val dhwPutRes = apiClient.putSwitchProgramDetailed(
            gatewayId = gatewayId,
            programResourcePath = dhwProgPath,
            switchPoints = mergedDhwPoints,
            existingProgram = existingDhwProg
        )
        val dhwOwnProg = apiClient.setDhwOperationMode(gatewayId, dhwId, "ownprogram")
        logs.add(
            "$prefix PUT $dhwProgPath [setpoints=$dhwOnSetpoint/$dhwOffSetpoint, raster=${dhwRaster}m, pts=${mergedDhwPoints.size}] -> " +
                "ok=${dhwPutRes.ok} (HTTP ${dhwPutRes.httpCode}, fmt=${dhwPutRes.usedFormat}), mode=ownprogram($dhwOwnProg)" +
                if (!dhwPutRes.ok && dhwPutRes.responseBody.isNotBlank()) "\n   Err: ${dhwPutRes.responseBody}" else ""
        )

        val appliedSignatures = hcUpdatesByDay.mapValues { (day, points) ->
            computeDaySignature(points, day)
        }
        val isSuccess = hcPutRes.ok && dhwPutRes.ok

        return SyncDetailedResult(
            logs = logs,
            appliedHcSignatures = appliedSignatures,
            isSuccess = isSuccess,
            protectedDays = protectedDays,
            liveHcSignatureByDay = liveHcSignatureByDay,
            liveTodayWindows = liveTodayWindows
        )
    }

    suspend fun syncSchedulesToHeatPump(
        apiClient: PointTApiClient,
        gatewayId: String,
        plans: List<DailySwitchSchedulePlan>,
        hcId: String = "hc1",
        dhwId: String = "dhw1",
        dryRun: Boolean = true,
        currentMinuteOfDay: Int? = null,
        todayDayCode: String? = null
    ): List<String> {
        return syncSchedulesToHeatPumpDetailed(
            apiClient = apiClient,
            gatewayId = gatewayId,
            plans = plans,
            hcId = hcId,
            dhwId = dhwId,
            dryRun = dryRun,
            currentMinuteOfDay = currentMinuteOfDay,
            todayDayCode = todayDayCode
        ).logs
    }
}
