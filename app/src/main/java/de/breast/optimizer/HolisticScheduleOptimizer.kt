package de.breast.optimizer

import de.breast.api.SwitchPoint
import de.breast.spot.SpotPriceClient
import de.breast.spot.SpotPriceSlot
import de.breast.weather.HourlyWeatherForecast
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

enum class OptimizationPreference(
    val id: String,
    val title: String,
    val subtitle: String,
    val weightComfort: Double,
    val weightBudget: Double,
    val weightEfficiency: Double,
    val minExpansionRatio: Double,
    val maxExpansionRatio: Double,
    val maxOffHours: Double
) {
    COMFORT(
        id = "comfort",
        title = "Comfort Priority",
        subtitle = "60% Comfort, 20% Budget, 20% Efficiency — Up to +20% runtime to preserve floor warmth",
        weightComfort = 0.60,
        weightBudget = 0.20,
        weightEfficiency = 0.20,
        minExpansionRatio = 0.0,
        maxExpansionRatio = 0.20,
        maxOffHours = 8.0
    ),
    BUDGET(
        id = "budget",
        title = "Budget Priority",
        subtitle = "Strict runtime adherence (+0% extra) — Minimizes cost at lowest spot price window",
        weightComfort = 0.15,
        weightBudget = 0.70,
        weightEfficiency = 0.15,
        minExpansionRatio = 0.0,
        maxExpansionRatio = 0.00,
        maxOffHours = 12.0
    ),
    EFFICIENCY(
        id = "efficiency",
        title = "Efficiency Priority",
        subtitle = "Maximum bang for buck (COP/Price) — Expands up to +35% during cheap/warm solar hours",
        weightComfort = 0.15,
        weightBudget = 0.35,
        weightEfficiency = 0.50,
        minExpansionRatio = 0.0,
        maxExpansionRatio = 0.35,
        maxOffHours = 9.0
    ),
    BALANCED(
        id = "balanced",
        title = "Balanced",
        subtitle = "33% Comfort, 33% Budget, 33% Efficiency — Up to +25% runtime for midday solar alignment",
        weightComfort = 0.334,
        weightBudget = 0.333,
        weightEfficiency = 0.333,
        minExpansionRatio = 0.0,
        maxExpansionRatio = 0.25,
        maxOffHours = 9.0
    );

    /**
     * Calculates the extra runtime allowance dynamically as a function of the set runtime,
     * harmonized to the scheduler's discrete time quantizer (e.g. 0.5h slider step or 0.25h slot raster).
     */
    fun calculateHarmonizedExtraHours(targetHours: Double, quantizerHours: Double = 0.5): Double {
        if (maxExpansionRatio <= 0.0 || targetHours <= 0.0 || quantizerHours <= 0.0) return 0.0
        val rawExtra = targetHours * maxExpansionRatio
        val steps = (rawExtra / quantizerHours).roundToInt()
        return (steps * quantizerHours).coerceAtLeast(quantizerHours)
    }

    val minDeltaHours: Double get() = 0.0
    val maxDeltaHours: Double get() = calculateHarmonizedExtraHours(8.0, 0.5)

    companion object {
        fun fromId(id: String?): OptimizationPreference {
            return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: BALANCED
        }
    }
}

data class HolisticOptimizationConfig(
    val targetHeatingTempC: Double = 21.5,
    val setbackTempC: Double = 17.0,
    val targetDailyRuntimeHours: Double = 6.0,
    val estimatedPowerKw: Double = 0.92,
    val ratedMaxElecPowerKw: Double = 1.84,
    val buildingLossKwPerK: Double = 0.150,
    val heatPumpNominalThermalKw: Double = 4.5,
    val heatPumpMinThermalKw: Double = 1.8,
    val heatPumpMaxThermalKw: Double = 9.0,
    val circulationPumpKw: Double = 0.04,
    val parasiticBaselinePowerKw: Double = 0.050, // 50W continuous baseline rule of thumb (circulation pump + electronics)
    val customMeasuredParasiticLoadKw: Double? = null,
    val minElecPowerKw: Double = 0.25,
    val maxElecPowerKw: Double = 2.40,
    val autoPowerModulationEnabled: Boolean = true,
    val useEmpiricalGroundTruthModulation: Boolean = true,
    val calibratedModulationAt10C: Double = 42.0,
    val calibratedModulationSlopePerK: Double = 5.0,
    val floorScreedCapacityKwhPerK: Double = 5.0,
    val indoorThermalMassKwhPerK: Double = 8.5,
    val maxThermalBufferingK: Double = 1.2,
    val baselineInternalGainsKw: Double = 0.35, // 350W domestic internal & solar gains
    val minContinuousRunMinutes: Int = 90, // Amortizes compressor startup ramp
    val maxSwitchPointsPerDay: Int = 2,
    val timeRasterMinutes: Int = 15,
    val durationQuantizerHours: Double = 0.5, // Harmonizes extra duration to discrete scheduler steps (default 0.5h = 30 min)
    val autoSubZeroRuntimeExpansionEnabled: Boolean = true,
    val heatingOnSetpoint: String = "comfort2",
    val heatingOffSetpoint: String = "eco",
    val dhwOnSetpoint: String = "low",
    val dhwOffSetpoint: String = "off",
    val dailyBudgetEuro: Double? = null,
    val zeroPriceThresholdNetCtPerKwh: Double = 0.5,
    val preference: OptimizationPreference = OptimizationPreference.BALANCED,
    val storageTransmissionEfficiency: Double = 0.88,
    val grossBaseFloorCtPerKwh: Double = 25.40,
    val coolingRateKPerHour: Double = 0.20,
    val liveStartingReturnTempC: Double? = null,
    val liveOutdoorTempC: Double? = null,
    val liveDhwTankTempC: Double? = null,
    val adaptiveCycleCount: Int = 0,
    val dhwModelingEnabled: Boolean = false,
    val dhwDailyEnergyKwh: Double = 1.90, // ~1.7-2.0 kWh empirical DHW cycle (105-120 min @ 0.93 kW)
    val dhwAveragePowerKw: Double = 0.93,
    val thermalDisinfectionEnabled: Boolean = false,
    val thermalDisinfectionWeeklyDay: String = "Su",
    val thermalDisinfectionTimeMinutes: Int = 720,
    val thermalDisinfectionEnergyKwh: Double = 7.0,
    val decoupleDhwScheduleEnabled: Boolean = false,
    val maxAllowedInterDayOffHours: Double = 16.0,
    val previousDayWindowEndMinute: Int? = null,
    val dhwTargetDurationMinutes: Int = 150,
    val dhwStandingLossRateKPerHour: Double = 0.29,
    val dhwCoilWarmupLagHours: Double = 1.25, // Empirically calibrated ~75 min coil/lower-tank warmup before upper TW1 lifts
    val dhwActiveLiftRateKPerHour: Double = 5.2,
    val dhwComfortTargetTempC: Double = 48.5,
    val eheaterEnabled: Boolean = true,
    val eheaterBivalenceTempC: Double = 0.0,
    val eheaterMaxPowerWithCompKw: Double = 3.0,
    val eheaterDelayKMin: Int = 300
)

data class ScoredRasterSlot(
    val index: Int,
    val startMinutes: Int,
    val endMinutes: Int,
    val outdoorTempC: Double,
    val supplyTempC: Double,
    val cop: Double,
    val spotNetCtPerKwh: Double,
    val totalGrossCtPerKwh: Double,
    val deliveredHeatCostCtPerKwh: Double,
    val effectiveCompositeScore: Double,
    val slotCostEuro: Double
)

private data class CandidateWindow(
    val startIdx: Int,
    val length: Int,
    val durationHours: Double,
    val deltaHours: Double,
    val euroCost: Double,
    val electricityKwh: Double,
    val avgPowerKw: Double,
    val modulationPct: Double,
    val rawBudget: Double,
    val rawEfficiency: Double,
    val rawComfort: Double,
    var score: Double = 0.0
)

private data class WindowEvalResult(
    val windowCostEuro: Double,
    val dailyCostEuro: Double,
    val windowElectricityKwh: Double,
    val dailyElectricityKwh: Double,
    val avgPowerKw: Double,
    val modulationPct: Double,
    val dhwElectricityKwh: Double = 0.0,
    val dhwCostEuro: Double = 0.0,
    val setbackHeatingElectricityKwh: Double = 0.0,
    val setbackHeatingCostEuro: Double = 0.0,
    val setbackStandbyElectricityKwh: Double = 0.0,
    val setbackStandbyCostEuro: Double = 0.0,
    val setbackActiveMinutes: Int = 0,
    val eheaterElectricityKwh: Double = 0.0,
    val eheaterCostEuro: Double = 0.0,
    val eheaterMinutes: Int = 0
) {
    // Controllable scheduled cost (window + DHW + standby) used by the dailyBudgetEuro duration cutter;
    // autonomous hardware setback (eco) heating is reported in dailyCostEuro / dailyElectricityKwh
    // but cannot be eliminated by truncating the scheduled comfort window.
    val euroCost: Double get() = kotlin.math.max(0.0, dailyCostEuro - setbackHeatingCostEuro)
    val electricityKwh: Double get() = windowElectricityKwh
}

private data class DedicatedDhwOptimizationResult(
    val dhwWindows: List<TimeWindow>,
    val dhwSlotIndices: Set<Int>,
    val requiredSlots: Int,
    val projectedStartTempC: Double,
    val strategyLabel: String
)

class HolisticScheduleOptimizer(
    val config: HolisticOptimizationConfig = HolisticOptimizationConfig(),
    val copModel: CopThermodynamicModel = CopThermodynamicModel(),
    val energyModel: BuildingEnergyBalanceModel = BuildingEnergyBalanceModel(
        buildingLossCoefficientKwPerK = config.buildingLossKwPerK,
        heatPumpNominalThermalPowerKw = config.heatPumpNominalThermalKw,
        floorScreedThermalCapacityKwhPerK = config.floorScreedCapacityKwhPerK,
        maxThermalBufferingK = config.maxThermalBufferingK,
        baselineInternalGainsKw = config.baselineInternalGainsKw
    )
) {
    companion object {
        val BERLIN_ZONE: ZoneId = ZoneId.of("Europe/Berlin")
    }

    fun buildSchedule(
        date: LocalDate,
        spotSlots: List<SpotPriceSlot>,
        weatherForecast: List<HourlyWeatherForecast> = emptyList()
    ): DailySwitchSchedulePlan? {
        val dayStartEpoch = date.atStartOfDay(BERLIN_ZONE).toInstant().epochSecond
        val dayEndEpoch = date.plusDays(1).atStartOfDay(BERLIN_ZONE).toInstant().epochSecond

        // 1. Filter and build raster slots for this day
        val daySpots = spotSlots.filter { slot ->
            slot.endEpochSeconds > dayStartEpoch && slot.startEpochSeconds < dayEndEpoch
        }
        if (daySpots.isEmpty()) return null

        val rasterMinutes = config.timeRasterMinutes.coerceIn(5, 60)
        val slotsPerDay = 1440 / rasterMinutes

        // Map hourly weather to lookup array
        val hourlyTemps = DoubleArray(24) { h ->
            val matching = weatherForecast.firstOrNull { wf ->
                runCatching {
                    val ldt = java.time.LocalDateTime.parse(wf.dateTime)
                    ldt.toLocalDate() == date && ldt.hour == h
                }.getOrDefault(false)
            }
            matching?.outdoorTempC ?: 8.0 // default 8°C if missing
        }

        // 2. Score each raster slot using thermodynamic COP and effective heat cost
        val scoredSlots = mutableListOf<ScoredRasterSlot>()
        for (i in 0 until slotsPerDay) {
            val startMin = i * rasterMinutes
            val endMin = startMin + rasterMinutes
            val slotStartEpoch = dayStartEpoch + startMin * 60L
            val slotEndEpoch = dayStartEpoch + endMin * 60L
            val hourOfDay = (startMin / 60).coerceIn(0, 23)

            // Find overlapping spot price slot
            val matchedSpot = daySpots.firstOrNull { s ->
                val overlapStart = max(s.startEpochSeconds, slotStartEpoch)
                val overlapEnd = min(s.endEpochSeconds, slotEndEpoch)
                (overlapEnd - overlapStart) > 0
            } ?: daySpots.minByOrNull { kotlin.math.abs(it.startEpochSeconds - slotStartEpoch) }
            ?: continue

            val outdoorT = hourlyTemps[hourOfDay]
            val supplyT = copModel.estimateSupplyTempC(
                outdoorTempC = outdoorT,
                targetRoomTempC = config.targetHeatingTempC
            )
            val cop = copModel.calculateCop(outdoorT, supplyT)
            val heatCostCt = copModel.computeDeliveredHeatCostCtPerKwh(matchedSpot.totalGrossCtPerKwh, cop)
            val middayBonus = copModel.computeMiddayBonusMultiplier(hourOfDay)

            // Composite score: lower is better. Midday Carnot advantage reduces effective score
            val score = heatCostCt / middayBonus

            // Electrical cost of this slot (using calibrated electrical power draw if set, otherwise thermalPower / COP)
            val elecPowerKw = if (config.estimatedPowerKw > 0.1) config.estimatedPowerKw else (config.heatPumpNominalThermalKw / cop)
            val slotCostEuro = (elecPowerKw * (rasterMinutes / 60.0)) * (matchedSpot.totalGrossCtPerKwh / 100.0)

            scoredSlots.add(
                ScoredRasterSlot(
                    index = i,
                    startMinutes = startMin,
                    endMinutes = endMin,
                    outdoorTempC = outdoorT,
                    supplyTempC = supplyT,
                    cop = cop,
                    spotNetCtPerKwh = matchedSpot.spotNetCtPerKwh,
                    totalGrossCtPerKwh = matchedSpot.totalGrossCtPerKwh,
                    deliveredHeatCostCtPerKwh = heatCostCt,
                    effectiveCompositeScore = score,
                    slotCostEuro = slotCostEuro
                )
            )
        }

        if (scoredSlots.isEmpty()) return null

        // 3. Closed-Loop Digital Twin & Dynamic Thermal Energy Requirement
        val nowZone = java.time.ZonedDateTime.now(BERLIN_ZONE)
        val todayDate = nowZone.toLocalDate()

        // Harmonize early forecast hours with live outdoor sensor if available
        val effectiveHourlyTemps = if (date == todayDate && config.liveOutdoorTempC != null && hourlyTemps.isNotEmpty()) {
            val liveT = config.liveOutdoorTempC
            val forecastFirst = hourlyTemps.first()
            val offset = liveT - forecastFirst
            hourlyTemps.mapIndexed { h, t ->
                val blendWeight = max(0.0, 1.0 - (h / 12.0))
                t + offset * blendWeight
            }.toDoubleArray()
        } else {
            hourlyTemps
        }

        val dayCode = toBoschDayOfWeek(date.dayOfWeek)
        val dateStr = date.toString()
        val isSundayDisinfection = config.thermalDisinfectionEnabled &&
            (date.dayOfWeek == java.time.DayOfWeek.SUNDAY || dayCode.equals(config.thermalDisinfectionWeeklyDay, ignoreCase = true))
        val tdStartMin = config.thermalDisinfectionTimeMinutes - 30 // 11:30
        val tdEndMin = config.thermalDisinfectionTimeMinutes + 90   // 13:30

        val isDhwSatisfied = config.liveDhwTankTempC != null && config.liveDhwTankTempC >= 55.0
        val shouldModelCompressorDhw = !isSundayDisinfection && !isDhwSatisfied &&
            (config.dhwModelingEnabled || config.decoupleDhwScheduleEnabled)
        val effectiveDhwDailyEnergyKwh = if (shouldModelCompressorDhw) config.dhwDailyEnergyKwh else 0.0

        val setbackContinuousPowerKw = config.customMeasuredParasiticLoadKw ?: (config.circulationPumpKw + 0.005)
        val controlSimulator = if (config.useEmpiricalGroundTruthModulation) {
            ControlUnitSimulator(
                buildingLossKwPerK = config.buildingLossKwPerK,
                screedThermalMassKwhPerK = config.floorScreedCapacityKwhPerK,
                indoorThermalMassKwhPerK = config.indoorThermalMassKwhPerK,
                calibratedModAt10C = config.calibratedModulationAt10C,
                calibratedModSlopePerK = config.calibratedModulationSlopePerK,
                cutInHysteresisK = 1.2,
                cutOutHysteresisK = 0.5,
                heatingCurveSlope = 0.65,
                comfortRoomTempC = config.targetHeatingTempC,
                setbackRoomTempC = config.setbackTempC,
                nominalThermalKw = config.heatPumpNominalThermalKw,
                circulationPumpKw = config.circulationPumpKw,
                standbyPowerKw = setbackContinuousPowerKw,
                parasiticBaselinePowerKw = config.customMeasuredParasiticLoadKw ?: config.parasiticBaselinePowerKw,
                baselineInternalGainsKw = config.baselineInternalGainsKw,
                dhwDailyElectricityKwh = effectiveDhwDailyEnergyKwh,
                dhwCycleDurationMinutes = config.dhwTargetDurationMinutes,
                dhwCyclePowerKw = config.dhwAveragePowerKw,
                ratedMaxElecPowerKw = config.ratedMaxElecPowerKw,
                minElecPowerKw = config.minElecPowerKw,
                maxElecPowerKw = config.maxElecPowerKw,
                estimatedElectricalPowerKw = config.estimatedPowerKw,
                eheaterEnabled = config.eheaterEnabled && config.eheaterMaxPowerWithCompKw > 0.05,
                eheaterStagePowerKw = config.eheaterMaxPowerWithCompKw.coerceIn(0.0, 9.0),
                eheaterMaxOutdoorTempC = config.eheaterBivalenceTempC,
                eheaterTriggerDelayMinutes = ((config.eheaterDelayKMin / 300.0) * 90.0).roundToInt().coerceIn(30, 300)
            )
        } else null

        val cleanLiveReturnTempC = config.liveStartingReturnTempC?.takeIf {
            it in de.breast.telemetry.HeatPumpTelemetrySnapshot.MIN_VALID_SCREED_RETURN_C..de.breast.telemetry.HeatPumpTelemetrySnapshot.MAX_VALID_SCREED_RETURN_C
        }
        val projectedMidnightReturn: Double? = if (cleanLiveReturnTempC != null) {
            if (date == todayDate) {
                cleanLiveReturnTempC
            } else if (date == todayDate.plusDays(1)) {
                // Project from current live return temp to midnight
                val currentHour = nowZone.hour + nowZone.minute / 60.0
                val remainingHours = max(0.0, 24.0 - currentHour)
                val decayK = remainingHours * config.coolingRateKPerHour * 0.35
                val setbackFloor = controlSimulator?.estimateTargetReturnTempC(effectiveHourlyTemps.firstOrNull() ?: 8.0, config.setbackTempC) ?: 21.0
                max(setbackFloor, cleanLiveReturnTempC - decayK)
            } else {
                null
            }
        } else {
            null
        }

        val startingOutdoorForReturn = if (date == todayDate && config.liveOutdoorTempC != null) {
            config.liveOutdoorTempC
        } else {
            effectiveHourlyTemps.firstOrNull() ?: 8.0
        }

        val targetComfortReturn = controlSimulator?.estimateTargetReturnTempC(
            outdoorTempC = startingOutdoorForReturn,
            targetRoomTempC = config.targetHeatingTempC
        ) ?: ((config.targetHeatingTempC + 0.65 * (20.0 - startingOutdoorForReturn) - 4.5).coerceIn(16.0, 45.0))

        val dailyEnergyNeedKwh = energyModel.calculateDailyThermalEnergyNeedKwh(
            targetRoomTempC = config.targetHeatingTempC,
            hourlyOutdoorTempsC = effectiveHourlyTemps.toList(),
            scheduledComfortHours = config.targetDailyRuntimeHours,
            coolingRateKPerHour = config.coolingRateKPerHour,
            liveStartingReturnTempC = projectedMidnightReturn ?: cleanLiveReturnTempC,
            targetComfortReturnTempC = targetComfortReturn
        )
        val physicalNominalHours = energyModel.calculateNominalRequiredHours(dailyEnergyNeedKwh)
        val userTargetHours = config.targetDailyRuntimeHours

        // Dynamic extra hours as a function of the set runtime, harmonized with scheduler quantifier
        val extraHours = config.preference.calculateHarmonizedExtraHours(
            targetHours = userTargetHours,
            quantizerHours = config.durationQuantizerHours
        )
        val hasZeroPrices = scoredSlots.any { it.spotNetCtPerKwh <= config.zeroPriceThresholdNetCtPerKwh }

        // Displaceable evening peak load (hours 17..21)
        val eveningHeatNeedKwh = (17..21).sumOf { h ->
            energyModel.calculateLossRateKw(config.targetHeatingTempC, hourlyTemps[h])
        }
        val maxArbitrageBufferHours = min(
            extraHours,
            eveningHeatNeedKwh / max(1.0, config.heatPumpNominalThermalKw)
        )

        val rasterH = rasterMinutes / 60.0
        val usableN = scoredSlots.size - 1 // Leave room for explicit 23:45 OFF point
        val minContinuousSlots = (config.minContinuousRunMinutes / rasterMinutes).coerceAtLeast(1)

        val avgDayOutdoorT = if (effectiveHourlyTemps.isNotEmpty()) effectiveHourlyTemps.average() else 8.0
        val q = config.durationQuantizerHours.coerceAtLeast(0.25)

        // Sub-zero anti-eHeater runtime expansion:
        // Compressing 24h frost heat loss into a short 8h window forces 100% compressor saturation
        // and trips Bosch Stage-1 eHeater (COP 1.0). Automatically widen the runtime corridor on true sub-zero days (<= 0.0°C avg).
        val subZeroCeilBoostH = if (config.autoSubZeroRuntimeExpansionEnabled &&
            config.preference != OptimizationPreference.BUDGET &&
            avgDayOutdoorT <= 0.0
        ) {
            val rawBoost = when {
                avgDayOutdoorT <= -3.0 -> 4.0
                avgDayOutdoorT <= -1.0 -> 3.0
                else -> 2.0
            }
            kotlin.math.ceil(rawBoost / q) * q
        } else 0.0

        val subZeroFloorLiftH = if (config.autoSubZeroRuntimeExpansionEnabled &&
            config.preference != OptimizationPreference.BUDGET &&
            avgDayOutdoorT <= 0.0
        ) {
            val rawLift = when {
                avgDayOutdoorT <= -3.0 -> 3.0
                avgDayOutdoorT <= -1.0 -> 2.5
                else -> 2.0
            }
            val quantized = kotlin.math.ceil(rawLift / q) * q
            val maxSafeFloor = if (isSundayDisinfection) 10.5 else 14.0
            max(0.0, min(maxSafeFloor, userTargetHours + quantized) - userTargetHours)
        } else 0.0

        // Define the normal duration corridor:
        // Floor is anchored to user target runtime (+ sub-zero anti-eHeater lift when <= 0.0°C).
        // Ceiling expands proportionally to user target runtime + sub-zero frost allowance.
        val baseMinH = userTargetHours + subZeroFloorLiftH
        val baseMaxH = (userTargetHours + extraHours + subZeroCeilBoostH).coerceAtMost(18.0).coerceAtLeast(baseMinH)

        val normalMinSlots = max(minContinuousSlots, (baseMinH / rasterH).roundToInt()).coerceIn(1, usableN)
        val normalMaxSlots = min(usableN, (baseMaxH / rasterH).roundToInt()).coerceAtLeast(normalMinSlots)

        val prefixScore = DoubleArray(scoredSlots.size + 1)
        val prefixGross = DoubleArray(scoredSlots.size + 1)
        val prefixNet = DoubleArray(scoredSlots.size + 1)
        val prefixFixedEuro = DoubleArray(scoredSlots.size + 1)
        val prefixHeatCostCoeff = DoubleArray(scoredSlots.size + 1)
        val prefixPumpCost = DoubleArray(scoredSlots.size + 1)
        val prefixInvCop = DoubleArray(scoredSlots.size + 1)
        val prefixOutdoorT = DoubleArray(scoredSlots.size + 1)

        for (i in scoredSlots.indices) {
            prefixScore[i + 1] = prefixScore[i] + scoredSlots[i].effectiveCompositeScore
            prefixGross[i + 1] = prefixGross[i] + scoredSlots[i].totalGrossCtPerKwh
            prefixNet[i + 1] = prefixNet[i] + scoredSlots[i].spotNetCtPerKwh
            prefixFixedEuro[i + 1] = prefixFixedEuro[i] + scoredSlots[i].slotCostEuro

            val grossPerKwh = scoredSlots[i].totalGrossCtPerKwh / 100.0
            val cop = max(1.0, scoredSlots[i].cop)
            prefixHeatCostCoeff[i + 1] = prefixHeatCostCoeff[i] + (grossPerKwh / cop) * rasterH
            prefixPumpCost[i + 1] = prefixPumpCost[i] + (config.circulationPumpKw * grossPerKwh) * rasterH
            prefixInvCop[i + 1] = prefixInvCop[i] + (1.0 / cop)
            prefixOutdoorT[i + 1] = prefixOutdoorT[i] + scoredSlots[i].outdoorTempC
        }

        val slotGrossCt = DoubleArray(scoredSlots.size) { scoredSlots[it].totalGrossCtPerKwh }

        // 4. Dedicated Budget/Efficiency DHW Schedule Optimization (before Space Heating so 3-way diverter valve slots are known)
        val nowHourOfDay = nowZone.hour + nowZone.minute / 60.0
        val dedicatedDhwResult: DedicatedDhwOptimizationResult? = if (config.decoupleDhwScheduleEnabled) {
            if (isSundayDisinfection) {
                val startSlot = (tdStartMin / rasterMinutes).coerceIn(0, usableN - 1)
                val endSlot = (tdEndMin / rasterMinutes).coerceIn(startSlot + 1, usableN)
                val len = max(1, endSlot - startSlot)
                val avgGrossDhw = (prefixGross[endSlot] - prefixGross[startSlot]) / len
                val avgNetDhw = (prefixNet[endSlot] - prefixNet[startSlot]) / len
                val dhwCost = config.thermalDisinfectionEnergyKwh * (avgGrossDhw / 100.0)
                DedicatedDhwOptimizationResult(
                    dhwWindows = listOf(
                        TimeWindow(
                            date = dateStr,
                            dayOfWeekCode = dayCode,
                            startMinutes = tdStartMin,
                            endMinutes = tdEndMin,
                            setpoint = config.dhwOnSetpoint,
                            averageGrossCtPerKwh = avgGrossDhw,
                            averageSpotNetCtPerKwh = avgNetDhw,
                            estimatedWindowCostEuro = dhwCost,
                            estimatedElectricityKwh = config.thermalDisinfectionEnergyKwh,
                            estimatedAveragePowerKw = config.dhwAveragePowerKw,
                            estimatedModulationPct = 48.0
                        )
                    ),
                    dhwSlotIndices = emptySet(),
                    requiredSlots = len,
                    projectedStartTempC = config.liveDhwTankTempC ?: 42.0,
                    strategyLabel = "Thermal Disinfection Window - Space Heating Paused"
                )
            } else if (!isDhwSatisfied) {
                optimizeDedicatedDhwSchedule(
                    date = date,
                    todayDate = todayDate,
                    nowHourOfDay = nowHourOfDay,
                    dateStr = dateStr,
                    dayCode = dayCode,
                    usableN = usableN,
                    rasterMinutes = rasterMinutes,
                    scoredSlots = scoredSlots,
                    prefixGross = prefixGross,
                    prefixNet = prefixNet,
                    prefixOutdoorT = prefixOutdoorT,
                    controlSimulator = controlSimulator
                )
            } else null
        } else null
        val activeDhwSlotIndices: Set<Int> = dedicatedDhwResult?.dhwSlotIndices ?: emptySet()

        // 5. Multi-Criteria Candidate Window Evaluation with Two-Stage Budget Verification
        val lagSlots = (2.5 / rasterH).roundToInt() // 2.5h screed diffusion delay

        fun evaluateSlotCountRange(slotRange: IntRange, filterBudget: Boolean = true): List<CandidateWindow> {
            val result = mutableListOf<CandidateWindow>()
            for (on in slotRange) {
                val durH = on * rasterH
                val deltaH = durH - userTargetHours

                for (startIdx in 0..(usableN - on)) {
                    val endIdx = startIdx + on
                    val candStartMin = scoredSlots[startIdx].startMinutes
                    val candEndMin = scoredSlots[endIdx - 1].endMinutes

                    // Thermal Disinfection Blackout: On Sunday, disallow Space Heating overlapping 11:30–13:30
                    if (isSundayDisinfection && durH <= 11.5) {
                        val overlapsDisinfection = candStartMin < tdEndMin && candEndMin > tdStartMin
                        if (overlapsDisinfection) {
                            continue
                        }
                    }

                    // Inter-day continuous off-gap and candidate starting return temp
                    val prevEndMin = config.previousDayWindowEndMinute
                    val interDayOffHours = if (prevEndMin != null) {
                        ((1440 - prevEndMin) + candStartMin) / 60.0
                    } else null

                    val candidateInitialReturn = if (projectedMidnightReturn != null) {
                        val hoursPastMidnight = candStartMin / 60.0
                        val decayPastMidnightK = hoursPastMidnight * config.coolingRateKPerHour * 0.35
                        val setbackFloor = controlSimulator?.estimateTargetReturnTempC(effectiveHourlyTemps.firstOrNull() ?: 8.0, config.setbackTempC) ?: 20.5
                        max(setbackFloor, projectedMidnightReturn - decayPastMidnightK)
                    } else null

                    val metrics = computeWindowMetrics(
                        startIdx = startIdx,
                        endIdx = endIdx,
                        dailyEnergyNeedKwh = dailyEnergyNeedKwh,
                        prefixHeatCostCoeff = prefixHeatCostCoeff,
                        prefixPumpCost = prefixPumpCost,
                        prefixInvCop = prefixInvCop,
                        prefixFixedEuro = prefixFixedEuro,
                        prefixOutdoorT = prefixOutdoorT,
                        rasterH = rasterH,
                        hourlyTemps = hourlyTemps,
                        slotGrossCt = slotGrossCt,
                        rasterMinutes = rasterMinutes,
                        controlSimulator = controlSimulator,
                        initialReturnTempC = candidateInitialReturn ?: projectedMidnightReturn,
                        dhwSlotIndices = activeDhwSlotIndices
                    )

                    if (filterBudget && config.dailyBudgetEuro != null && metrics.euroCost > config.dailyBudgetEuro + 1e-6) {
                        continue // exceeds budget
                    }

                    // A. Budget Utility (Evaluates average electricity price per kWh + peak arbitrage waste + COP-1.0 eHeater cost penalty)
                    val frostRiskFactor = if (avgDayOutdoorT <= 4.0) 2.5 else 1.0
                    val avgGrossCtPerKwh = (prefixGross[endIdx] - prefixGross[startIdx]) / on
                    val wasteHours = max(0.0, (durH - baseMinH) - (maxArbitrageBufferHours + subZeroCeilBoostH))
                    val wastePenalty = wasteHours * (config.grossBaseFloorCtPerKwh / 100.0) * 10.0
                    val excessOffHours = if (interDayOffHours != null) max(0.0, interDayOffHours - config.maxAllowedInterDayOffHours) else 0.0
                    val interDayCooldownPenalty = if (excessOffHours > 0.0) (1.2 * frostRiskFactor) * excessOffHours.pow(1.5) else 0.0
                    val frostGapBudgetPenalty = if (excessOffHours > 0.0 && avgDayOutdoorT <= 4.0) excessOffHours * 3.5 else 0.0
                    val disinfectionCollisionPenalty = if (isSundayDisinfection && (candStartMin < tdEndMin && candEndMin > tdStartMin)) 500.0 else 0.0

                    // Real COP-1.0 auxiliary electric heater (eHeater) economic penalty:
                    // Prices the excess kWh wasted by resistive heating vs compressor COP into ct/kWh-equivalent.
                    val avgWindowCop = (on.toDouble() / max(1e-4, prefixInvCop[endIdx] - prefixInvCop[startIdx])).coerceIn(1.5, 8.0)
                    val eheaterWasteEuro = metrics.eheaterCostEuro * (1.0 - 1.0 / avgWindowCop)
                    val baseChKwh = max(1.0, metrics.windowElectricityKwh - metrics.eheaterElectricityKwh)
                    val eheaterBudgetPenaltyCt = (eheaterWasteEuro * 100.0) / baseChKwh

                    val rawBudget = avgGrossCtPerKwh + wastePenalty + frostGapBudgetPenalty + eheaterBudgetPenaltyCt + disinfectionCollisionPenalty

                    // B. Efficiency Utility (Carnot specific consumption + cold-restart rebound + eHeater COP collapse penalty)
                    val effSum = prefixScore[endIdx] - prefixScore[startIdx]
                    val avgEffScore = effSum / on
                    val reboundPenalty = if (deltaH < -0.5) 0.05 * (deltaH * deltaH) else 0.0
                    val longerDurationBonus = if (config.preference == OptimizationPreference.EFFICIENCY) {
                        // In efficiency mode: prefer longer daytime window (up to +2.0h above target) at low inverter modulation.
                        -0.05 * max(0.0, durH - userTargetHours)
                    } else 0.0
                    val frostGapEffPenalty = if (excessOffHours > 0.0 && avgDayOutdoorT <= 4.0) 0.25 * interDayCooldownPenalty else 0.0
                    val eheaterEffPenalty = if (metrics.eheaterElectricityKwh > 0.01) {
                        val eheaterShare = (metrics.eheaterElectricityKwh / max(1.0, metrics.windowElectricityKwh)).coerceIn(0.0, 1.0)
                        avgEffScore * eheaterShare * 2.5
                    } else 0.0
                    val rawEfficiency = avgEffScore + reboundPenalty + longerDurationBonus + frostGapEffPenalty + eheaterEffPenalty + disinfectionCollisionPenalty

                    // C. Comfort Utility (Screed diffusion delay ~2.5h + runtime deficit penalty + off-gap cooldown + inter-day cooldown)
                    val emitStart = startIdx + lagSlots
                    val emitEnd = endIdx + lagSlots
                    var activeOverlap = 0
                    for (s in emitStart until emitEnd) {
                        val slotMod = s % slotsPerDay
                        val minuteOfDay = slotMod * rasterMinutes
                        // Active occupancy: morning (06:30-08:30) and evening (17:00-22:30)
                        if (minuteOfDay in 390..510 || minuteOfDay in 1020..1350) {
                            activeOverlap++
                        }
                    }
                    val activeFrac = activeOverlap.toDouble() / on.toDouble()
                    val runtimeDeficit = max(0.0, userTargetHours - durH)
                    val underheatPenalty = if (runtimeDeficit > 0.0) 2.5 * runtimeDeficit.pow(1.6) else 0.0
                    val offHours = 24.0 - durH
                    val cooldownPenalty = if (offHours > config.preference.maxOffHours) {
                        0.5 * (offHours - config.preference.maxOffHours).pow(1.5)
                    } else 0.0
                    val rawComfort = (1.0 - activeFrac) + underheatPenalty + cooldownPenalty + interDayCooldownPenalty + disinfectionCollisionPenalty

                    result.add(
                        CandidateWindow(
                            startIdx = startIdx,
                            length = on,
                            durationHours = durH,
                            deltaHours = deltaH,
                            euroCost = metrics.euroCost,
                            electricityKwh = metrics.electricityKwh,
                            avgPowerKw = metrics.avgPowerKw,
                            modulationPct = metrics.modulationPct,
                            rawBudget = rawBudget,
                            rawEfficiency = rawEfficiency,
                            rawComfort = rawComfort
                        )
                    )
                }
            }
            return result
        }

        // Stage 1: Evaluate candidate windows strictly within the normal target corridor
        val candidates = evaluateSlotCountRange(normalMinSlots..normalMaxSlots, filterBudget = true).toMutableList()
        var isBudgetForcedCut = false

        val chosenWindow = if (candidates.isNotEmpty()) {
            val minBud = candidates.minOf { it.rawBudget }
            val maxBud = candidates.maxOf { it.rawBudget }
            val rangeBud = max(1e-4, maxBud - minBud)

            val minEff = candidates.minOf { it.rawEfficiency }
            val maxEff = candidates.maxOf { it.rawEfficiency }
            val rangeEff = max(1e-4, maxEff - minEff)

            val minComf = candidates.minOf { it.rawComfort }
            val maxComf = candidates.maxOf { it.rawComfort }
            val rangeComf = max(1e-4, maxComf - minComf)

            val pref = config.preference
            for (c in candidates) {
                val normBud = (c.rawBudget - minBud) / rangeBud
                val normEff = (c.rawEfficiency - minEff) / rangeEff
                val normComf = (c.rawComfort - minComf) / rangeComf
                c.score = pref.weightBudget * normBud + pref.weightEfficiency * normEff + pref.weightComfort * normComf
            }

            candidates.minByOrNull { it.score } ?: candidates.first()
        } else if (config.dailyBudgetEuro != null) {
            // Stage 2: Budget ceiling breached by every window in target corridor.
            // Progressive Nuanced Adjustment: Search downwards slot by slot from (normalMinSlots - 1)
            // down to minContinuousSlots to find the MAXIMUM possible runtime that fits within the budget.
            isBudgetForcedCut = true
            var bestScaledWindow: CandidateWindow? = null

            for (on in (normalMinSlots - 1) downTo minContinuousSlots) {
                val candidatesAtDur = evaluateSlotCountRange(on..on, filterBudget = true)
                if (candidatesAtDur.isNotEmpty()) {
                    val minBud = candidatesAtDur.minOf { it.rawBudget }
                    val maxBud = candidatesAtDur.maxOf { it.rawBudget }
                    val rangeBud = max(1e-4, maxBud - minBud)

                    val minEff = candidatesAtDur.minOf { it.rawEfficiency }
                    val maxEff = candidatesAtDur.maxOf { it.rawEfficiency }
                    val rangeEff = max(1e-4, maxEff - minEff)

                    val minComf = candidatesAtDur.minOf { it.rawComfort }
                    val maxComf = candidatesAtDur.maxOf { it.rawComfort }
                    val rangeComf = max(1e-4, maxComf - minComf)

                    val pref = config.preference
                    for (c in candidatesAtDur) {
                        val normBud = (c.rawBudget - minBud) / rangeBud
                        val normEff = (c.rawEfficiency - minEff) / rangeEff
                        val normComf = (c.rawComfort - minComf) / rangeComf
                        c.score = pref.weightBudget * normBud + pref.weightEfficiency * normEff + pref.weightComfort * normComf
                    }
                    bestScaledWindow = candidatesAtDur.minByOrNull { it.score } ?: candidatesAtDur.first()
                    break // Stop at the longest duration that satisfies the budget!
                }
            }

            bestScaledWindow ?: run {
                // Fallback: If even after searching down to minContinuousSlots, the cost still exceeds budget,
                // scan all possible minContinuousSlots windows across the day to find the absolute cheapest one
                var bestStart = 0
                var bestCost = Double.MAX_VALUE
                val initM = computeWindowMetrics(
                    startIdx = 0,
                    endIdx = minContinuousSlots,
                    dailyEnergyNeedKwh = dailyEnergyNeedKwh,
                    prefixHeatCostCoeff = prefixHeatCostCoeff,
                    prefixPumpCost = prefixPumpCost,
                    prefixInvCop = prefixInvCop,
                    prefixFixedEuro = prefixFixedEuro,
                    prefixOutdoorT = prefixOutdoorT,
                    rasterH = rasterH,
                    hourlyTemps = hourlyTemps,
                    slotGrossCt = slotGrossCt,
                    rasterMinutes = rasterMinutes,
                    controlSimulator = controlSimulator,
                    initialReturnTempC = projectedMidnightReturn,
                    dhwSlotIndices = activeDhwSlotIndices
                )
                var bestM = initM
                for (s in 0..(usableN - minContinuousSlots)) {
                    val m = computeWindowMetrics(
                        startIdx = s,
                        endIdx = s + minContinuousSlots,
                        dailyEnergyNeedKwh = dailyEnergyNeedKwh,
                        prefixHeatCostCoeff = prefixHeatCostCoeff,
                        prefixPumpCost = prefixPumpCost,
                        prefixInvCop = prefixInvCop,
                        prefixFixedEuro = prefixFixedEuro,
                        prefixOutdoorT = prefixOutdoorT,
                        rasterH = rasterH,
                        hourlyTemps = hourlyTemps,
                        slotGrossCt = slotGrossCt,
                        rasterMinutes = rasterMinutes,
                        controlSimulator = controlSimulator,
                        initialReturnTempC = projectedMidnightReturn,
                        dhwSlotIndices = activeDhwSlotIndices
                    )
                    if (m.euroCost < bestCost - 1e-9) {
                        bestCost = m.euroCost
                        bestStart = s
                        bestM = m
                    }
                }
                val durH = minContinuousSlots * rasterH
                CandidateWindow(
                    startIdx = bestStart,
                    length = minContinuousSlots,
                    durationHours = durH,
                    deltaHours = durH - userTargetHours,
                    euroCost = bestM.euroCost,
                    electricityKwh = bestM.electricityKwh,
                    avgPowerKw = bestM.avgPowerKw,
                    modulationPct = bestM.modulationPct,
                    rawBudget = bestM.euroCost,
                    rawEfficiency = 0.0,
                    rawComfort = 1.0
                )
            }
        } else {
            // Unreachable fallback for safety
            CandidateWindow(
                startIdx = 0,
                length = minContinuousSlots,
                durationHours = minContinuousSlots * rasterH,
                deltaHours = (minContinuousSlots * rasterH) - userTargetHours,
                euroCost = 0.0,
                electricityKwh = 0.0,
                avgPowerKw = 0.0,
                modulationPct = 0.0,
                rawBudget = 0.0,
                rawEfficiency = 0.0,
                rawComfort = 1.0
            )
        }

        var startIdx = chosenWindow.startIdx
        var endIdx = startIdx + chosenWindow.length

        // Zero / Negative price extension up to the arbitrage limit (strictly bounded by daily budget if set)
        if (hasZeroPrices) {
            val maxAllowedSlots = ((baseMaxH + maxArbitrageBufferHours) / rasterH).roundToInt().coerceAtLeast(chosenWindow.length)
            while (endIdx < usableN && (endIdx - startIdx) < maxAllowedSlots && scoredSlots[endIdx].spotNetCtPerKwh <= config.zeroPriceThresholdNetCtPerKwh) {
                val nextMetrics = computeWindowMetrics(
                    startIdx = startIdx,
                    endIdx = endIdx + 1,
                    dailyEnergyNeedKwh = dailyEnergyNeedKwh,
                    prefixHeatCostCoeff = prefixHeatCostCoeff,
                    prefixPumpCost = prefixPumpCost,
                    prefixInvCop = prefixInvCop,
                    prefixFixedEuro = prefixFixedEuro,
                    prefixOutdoorT = prefixOutdoorT,
                    rasterH = rasterH,
                    hourlyTemps = hourlyTemps,
                    slotGrossCt = slotGrossCt,
                    rasterMinutes = rasterMinutes,
                    controlSimulator = controlSimulator,
                    initialReturnTempC = projectedMidnightReturn,
                    dhwSlotIndices = activeDhwSlotIndices
                )
                if (config.dailyBudgetEuro != null && nextMetrics.euroCost > config.dailyBudgetEuro + 1e-6) break
                endIdx++
            }
            while (startIdx > 0 && (endIdx - startIdx) < maxAllowedSlots && scoredSlots[startIdx - 1].spotNetCtPerKwh <= config.zeroPriceThresholdNetCtPerKwh) {
                val nextMetrics = computeWindowMetrics(
                    startIdx = startIdx - 1,
                    endIdx = endIdx,
                    dailyEnergyNeedKwh = dailyEnergyNeedKwh,
                    prefixHeatCostCoeff = prefixHeatCostCoeff,
                    prefixPumpCost = prefixPumpCost,
                    prefixInvCop = prefixInvCop,
                    prefixFixedEuro = prefixFixedEuro,
                    prefixOutdoorT = prefixOutdoorT,
                    rasterH = rasterH,
                    hourlyTemps = hourlyTemps,
                    slotGrossCt = slotGrossCt,
                    rasterMinutes = rasterMinutes,
                    controlSimulator = controlSimulator,
                    initialReturnTempC = projectedMidnightReturn,
                    dhwSlotIndices = activeDhwSlotIndices
                )
                if (config.dailyBudgetEuro != null && nextMetrics.euroCost > config.dailyBudgetEuro + 1e-6) break
                startIdx--
            }
        }

        val finalMetrics = computeWindowMetrics(
            startIdx = startIdx,
            endIdx = endIdx,
            dailyEnergyNeedKwh = dailyEnergyNeedKwh,
            prefixHeatCostCoeff = prefixHeatCostCoeff,
            prefixPumpCost = prefixPumpCost,
            prefixInvCop = prefixInvCop,
            prefixFixedEuro = prefixFixedEuro,
            prefixOutdoorT = prefixOutdoorT,
            rasterH = rasterH,
            hourlyTemps = hourlyTemps,
            slotGrossCt = slotGrossCt,
            rasterMinutes = rasterMinutes,
            controlSimulator = controlSimulator,
            initialReturnTempC = projectedMidnightReturn,
            dhwSlotIndices = activeDhwSlotIndices
        )

        val chosenLen = endIdx - startIdx
        val avgGross = (prefixGross[endIdx] - prefixGross[startIdx]) / chosenLen
        val avgNet = (prefixNet[endIdx] - prefixNet[startIdx]) / chosenLen

        val sharedWindow = TimeWindow(
            date = dateStr,
            dayOfWeekCode = dayCode,
            startMinutes = scoredSlots[startIdx].startMinutes,
            endMinutes = scoredSlots[endIdx - 1].endMinutes,
            setpoint = config.heatingOnSetpoint,
            averageGrossCtPerKwh = avgGross,
            averageSpotNetCtPerKwh = avgNet,
            estimatedWindowCostEuro = finalMetrics.windowCostEuro,
            estimatedElectricityKwh = finalMetrics.windowElectricityKwh,
            estimatedAveragePowerKw = finalMetrics.avgPowerKw,
            estimatedModulationPct = finalMetrics.modulationPct
        )

        val plannedMinutes = sharedWindow.durationMinutes
        val baselineReferenceMinutes = (userTargetHours * 60.0).roundToInt()
        val budgetCutMinutes = if (isBudgetForcedCut) {
            max(0, baselineReferenceMinutes - plannedMinutes)
        } else {
            0
        }

        val heatingWindows = listOf(sharedWindow.copy(setpoint = config.heatingOnSetpoint))
        val heatingSwitchPoints = windowsToSwitchPoints(
            dayOfWeekCode = dayCode,
            windows = heatingWindows,
            onSetpoint = config.heatingOnSetpoint,
            offSetpoint = config.heatingOffSetpoint
        )

        val dhwWindows = if (config.decoupleDhwScheduleEnabled) {
            dedicatedDhwResult?.dhwWindows.orEmpty()
        } else {
            listOf(sharedWindow.copy(setpoint = config.dhwOnSetpoint))
        }

        val dhwSwitchPoints = windowsToSwitchPoints(
            dayOfWeekCode = dayCode,
            windows = dhwWindows,
            onSetpoint = config.dhwOnSetpoint,
            offSetpoint = config.dhwOffSetpoint
        )

        val avgOutdoorT = hourlyTemps.take(24).average()
        val minOutdoorT = hourlyTemps.take(24).minOrNull() ?: avgOutdoorT
        val maxOutdoorT = hourlyTemps.take(24).maxOrNull() ?: avgOutdoorT
        val winOutdoorT = (prefixOutdoorT[endIdx] - prefixOutdoorT[startIdx]) / chosenLen
        val hours = plannedMinutes / 60.0
        val daytimeLossRateKw = kotlin.math.max(0.0, (config.targetHeatingTempC - avgOutdoorT) * config.buildingLossKwPerK - config.baselineInternalGainsKw)
        val daytimeThermalNeedKwh = daytimeLossRateKw * hours
        val recoveryThermalNeedKwh = kotlin.math.max(0.0, dailyEnergyNeedKwh - daytimeThermalNeedKwh)
        val flowTemp = config.targetHeatingTempC + (controlSimulator?.heatingCurveSlope ?: 0.65) * (20.0 - winOutdoorT)
        val liftK = kotlin.math.max(4.0, flowTemp - winOutdoorT)
        val cop = (1.0 / (0.00542 * liftK + 0.060)).coerceIn(1.8, 8.5)

        val dhwSlotsOutsideCh = activeDhwSlotIndices.count { it !in startIdx until endIdx }
        val chWindowNetHours = kotlin.math.max(0.0, hours - (activeDhwSlotIndices.count { it in startIdx until endIdx } * rasterH))
        val offHours = kotlin.math.max(0.0, 24.0 - hours - dhwSlotsOutsideCh * rasterH)
        val setbackElecKwh = kotlin.math.max(0.0, finalMetrics.dailyElectricityKwh - finalMetrics.windowElectricityKwh - finalMetrics.dhwElectricityKwh)
        val setbackCostEuro = kotlin.math.max(0.0, finalMetrics.dailyCostEuro - finalMetrics.windowCostEuro - finalMetrics.dhwCostEuro)
        val setbackHeatingKwh = finalMetrics.setbackHeatingElectricityKwh
        val setbackHeatingCostEuro = finalMetrics.setbackHeatingCostEuro
        val setbackActiveHours = finalMetrics.setbackActiveMinutes / 60.0
        val setbackStandbyKwh = if (setbackHeatingKwh > 0.01) {
            kotlin.math.max(0.0, finalMetrics.setbackStandbyElectricityKwh)
        } else {
            setbackElecKwh
        }
        val setbackStandbyCostEuro = if (setbackHeatingKwh > 0.01) {
            kotlin.math.max(0.0, finalMetrics.setbackStandbyCostEuro)
        } else {
            setbackCostEuro
        }
        val setbackStandbyHours = kotlin.math.max(0.0, offHours - setbackActiveHours)
        val setbackPowerW = if (setbackStandbyHours > 0.05) ((setbackStandbyKwh / setbackStandbyHours) * 1000.0).roundToInt() else 45

        val breakdown = buildString {
            appendLine("1. Weather Conditions (DWD ICON Forecast):")
            appendLine(String.format(java.util.Locale.US, "   • 24h Average Outdoor Temp: %.1f°C (Min %.1f°C, Max %.1f°C)", avgOutdoorT, minOutdoorT, maxOutdoorT))
            appendLine(String.format(java.util.Locale.US, "   • Window Operating Ambient Temp: %.1f°C", winOutdoorT))
            appendLine(String.format(java.util.Locale.US, "   • Indoor - Outdoor Delta T: %.1f K", config.targetHeatingTempC - avgOutdoorT))
            appendLine()
            val adaptiveNote = if (config.adaptiveCycleCount > 0) {
                String.format(java.util.Locale.US, " (Adaptive online learned from %d nocturnal cycles)", config.adaptiveCycleCount)
            } else {
                " (Calibrated baseline)"
            }
            appendLine("2. Thermal Demand (2R2C Coupled State-Space):")
            appendLine(String.format(java.util.Locale.US, "   • Building Loss Coeff (Hbld): %.3f kW/K%s", config.buildingLossKwPerK, adaptiveNote))
            appendLine(String.format(java.util.Locale.US, "   • Screed Cooldown Rate (κ): %.2f K/h", config.coolingRateKPerHour))
            appendLine(String.format(java.util.Locale.US, "   • Domestic & Solar Gains Offset: %.2f kW", config.baselineInternalGainsKw))
            if (cleanLiveReturnTempC != null) {
                appendLine(String.format(java.util.Locale.US, "   • Live Measured Screed Return: %.1f°C (Target return: %.1f°C)", cleanLiveReturnTempC, targetComfortReturn))
            }
            appendLine(String.format(java.util.Locale.US, "   • Active Daytime Net Heat Loss: %.2f kWh_th (%.2f kW × %.1fh)", daytimeThermalNeedKwh, daytimeLossRateKw, hours))
            appendLine(String.format(java.util.Locale.US, "   • Nocturnal Reheat Mass Recovery: %.2f kWh_th (Cscreed = %.1f kWh/K)", recoveryThermalNeedKwh, config.floorScreedCapacityKwhPerK))
            appendLine(String.format(java.util.Locale.US, "   • Total Daily Thermal Demand: %.2f kWh_th", dailyEnergyNeedKwh))
            appendLine()

            appendLine("3. Inverter Modulation & Thermodynamics:")
            appendLine(String.format(java.util.Locale.US, "   • Rated Single-Phase Power (230V × 8A): %.2f kW @ 100%% mod", config.ratedMaxElecPowerKw))
            appendLine(String.format(java.util.Locale.US, "   • Target Flow Temp: %.1f°C (Carnot Lift: %.1f K)", flowTemp, liftK))
            appendLine(String.format(java.util.Locale.US, "   • Thermodynamic Reciprocal COP: %.2f", cop))
            appendLine(String.format(java.util.Locale.US, "   • Bosch Inverter Speed: ~%.0f%% modulation", finalMetrics.modulationPct))
            appendLine(String.format(java.util.Locale.US, "   • Active Electrical Draw: %.2f kW", finalMetrics.avgPowerKw))
            val dhwElec = finalMetrics.dhwElectricityKwh
            val dhwCost = finalMetrics.dhwCostEuro
            val spaceHeatingKwh = finalMetrics.windowElectricityKwh
            val spaceHeatingCost = finalMetrics.windowCostEuro

            val isDisinfectionDay = date.dayOfWeek == java.time.DayOfWeek.SUNDAY ||
                (config.thermalDisinfectionWeeklyDay.equals("Su", ignoreCase = true) && date.dayOfWeek == java.time.DayOfWeek.SUNDAY)
            val disElecKwh = if (isDisinfectionDay && config.thermalDisinfectionEnabled) config.thermalDisinfectionEnergyKwh else 0.0
            val disSlot = (config.thermalDisinfectionTimeMinutes / 15).coerceIn(0, 95)
            val disPrice = if (disSlot in slotGrossCt.indices) slotGrossCt[disSlot] else if (slotGrossCt.isNotEmpty()) slotGrossCt.average() else 30.0
            val disCostEuro = if (disElecKwh > 0.0) disElecKwh * (disPrice / 100.0) else 0.0

            appendLine(String.format(java.util.Locale.US, "   • Active Space Heating Window: %.1f kWh (%.1fh CH net @ %.2f kW)", spaceHeatingKwh, chWindowNetHours, finalMetrics.avgPowerKw))
            val ehGuardStr = if (config.eheaterEnabled && config.eheaterMaxPowerWithCompKw > 0.05) {
                String.format(
                    java.util.Locale.US,
                    "Enabled (Bivalence <= %.0f°C, Cap %.0f kW, Delay %d K·min)",
                    config.eheaterBivalenceTempC,
                    config.eheaterMaxPowerWithCompKw,
                    config.eheaterDelayKMin
                )
            } else {
                "Locked Out (CH eHeater disabled)"
            }
            appendLine("   • eHeater Hardware Guardrails: $ehGuardStr")
            if (finalMetrics.eheaterElectricityKwh > 0.01) {
                appendLine(
                    String.format(
                        java.util.Locale.US,
                        "   • CH Aux Electric Heater (eHeater, COP 1.0): +%.1f kWh (+%.2f € | %.1fh sub-zero ramp assist)",
                        finalMetrics.eheaterElectricityKwh,
                        finalMetrics.eheaterCostEuro,
                        finalMetrics.eheaterMinutes / 60.0
                    )
                )
            }
            if (dhwElec > 0.0) {
                val dhwModeTag = if (dedicatedDhwResult != null) dedicatedDhwResult.strategyLabel else "3-way valve inside CH window"
                appendLine(String.format(java.util.Locale.US, "   • Domestic Hot Water (DHW Model): +%.2f kWh (+%.2f € | %s)", dhwElec, dhwCost, dhwModeTag))
            } else if (config.dhwModelingEnabled) {
                if (isSundayDisinfection) {
                    appendLine(String.format(java.util.Locale.US, "   • Domestic Hot Water (DHW): Handled by Sunday Thermal Disinfection (live tank %.1f°C)", config.liveDhwTankTempC ?: 45.0))
                } else {
                    appendLine(String.format(java.util.Locale.US, "   • Domestic Hot Water (DHW): 0.0 kWh (Storage temperature %.1f°C satisfied)", config.liveDhwTankTempC ?: 56.5))
                }
            }
            if (disElecKwh > 0.0) {
                appendLine(String.format(java.util.Locale.US, "   • Thermal Disinfection (Sunday 12:00 eHeater): +%.1f kWh (+%.2f € @ 12:00 spot rate)", disElecKwh, disCostEuro))
            }
            if (setbackHeatingKwh > 0.05) {
                appendLine(
                    String.format(
                        java.util.Locale.US,
                        "   • Setback Heating (eco %.1f°C): +%.2f kWh (+%.2f € | %.1fh active cruising)",
                        config.setbackTempC,
                        setbackHeatingKwh,
                        setbackHeatingCostEuro,
                        setbackActiveHours
                    )
                )
                appendLine(String.format(java.util.Locale.US, "   • Setback Standby & Circulation Draw: %.2f kWh (%.1fh @ %dW)", setbackStandbyKwh, setbackStandbyHours, setbackPowerW))
            } else {
                appendLine(String.format(java.util.Locale.US, "   • Setback Parasitic & Circulation Draw: %.2f kWh (%.1fh @ %dW)", setbackElecKwh, offHours, setbackPowerW))
            }
            appendLine(String.format(java.util.Locale.US, "   • 24-Hour Total Electrical Consumption: %.1f kWh", finalMetrics.dailyElectricityKwh + disElecKwh))
            appendLine()
            appendLine("4. Tariff & Cost:")
            appendLine(String.format(java.util.Locale.US, "   • EPEX Spot Average (Window): %.1f ct/kWh gross (%.1f ct/kWh net)", avgGross, avgNet))
            appendLine(String.format(java.util.Locale.US, "   • Space Heating Window Cost: %.2f €", spaceHeatingCost))
            if (dhwCost > 0.0) {
                appendLine(String.format(java.util.Locale.US, "   • Domestic Hot Water Cost: +%.2f €", dhwCost))
            }
            if (disElecKwh > 0.0) {
                appendLine(String.format(java.util.Locale.US, "   • Thermal Disinfection Cost: +%.2f €", disCostEuro))
            }
            if (setbackHeatingKwh > 0.05) {
                appendLine(String.format(java.util.Locale.US, "   • Setback Heating Cost (eco %.1f°C): +%.2f €", config.setbackTempC, setbackHeatingCostEuro))
                appendLine(String.format(java.util.Locale.US, "   • Setback Standby & Circulation Cost: %.2f €", setbackStandbyCostEuro))
            } else {
                appendLine(String.format(java.util.Locale.US, "   • Setback Standby & Circulation Cost: %.2f €", setbackCostEuro))
            }
            appendLine(String.format(java.util.Locale.US, "   • 24-Hour Total Electricity Cost: %.2f €", finalMetrics.dailyCostEuro + disCostEuro))
            appendLine()
            appendLine("5. Dynamic Runtime Corridor (Harmonized Quantizer):")
            appendLine(String.format(java.util.Locale.US, "   • Target Daily Runtime (Slider): %.1f h", userTargetHours))
            val extraPct = (config.preference.maxExpansionRatio * 100.0).roundToInt()
            val quantizerMin = (config.durationQuantizerHours * 60.0).roundToInt()
            appendLine(String.format(java.util.Locale.US, "   • Preference Mode: %s (+%d%% expansion allowance)", config.preference.title, extraPct))
            appendLine(String.format(java.util.Locale.US, "   • Scheduler Quantizer Step: %.2f h (%d min)", config.durationQuantizerHours, quantizerMin))
            appendLine(String.format(java.util.Locale.US, "   • Setback Temperature (HC1 eco): %.1f°C", config.setbackTempC))
            appendLine(String.format(java.util.Locale.US, "   • Harmonized Extra Corridor Allowance: +%.1f h (Corridor: %.1fh .. %.1fh)", extraHours, baseMinH, baseMaxH))
            if (subZeroCeilBoostH > 0.0 || subZeroFloorLiftH > 0.0) {
                appendLine(String.format(java.util.Locale.US, "   • Sub-Zero Anti-eHeater Expansion: +%.1fh floor / +%.1fh ceiling (24h avg %.1f°C <= 0.0°C)", subZeroFloorLiftH, subZeroCeilBoostH, avgDayOutdoorT))
            }
            appendLine(String.format(java.util.Locale.US, "   • Search Slots Evaluated: %d .. %d raster slots (%d-min raster)", normalMinSlots, normalMaxSlots, rasterMinutes))
            val deltaHPlanned = hours - userTargetHours
            val sign = if (deltaHPlanned >= 0.0) "+" else ""
            appendLine(String.format(java.util.Locale.US, "   • Applied Schedule Duration: %.1f h (%s%.1f h vs target slider)", hours, sign, deltaHPlanned))
            appendLine()
            appendLine("6. Decoupled Circuits & Inter-Day Continuity:")
            if (config.previousDayWindowEndMinute != null) {
                val prevEndMin = config.previousDayWindowEndMinute
                val interDayOffH = ((1440 - prevEndMin) + scoredSlots[startIdx].startMinutes) / 60.0
                val excessH = max(0.0, interDayOffH - config.maxAllowedInterDayOffHours)
                val excessStr = if (excessH > 0.0) String.format(java.util.Locale.US, " (+%.1fh excess cooldown)", excessH) else " (within safe 16h limit)"
                appendLine(String.format(java.util.Locale.US, "   • Inter-Day Continuous Off-Gap: %.1f h%s", interDayOffH, excessStr))
            }
            if (config.decoupleDhwScheduleEnabled && dhwWindows.isNotEmpty()) {
                val lagMin = (config.dhwCoilWarmupLagHours * 60.0).roundToInt()
                appendLine(
                    String.format(
                        java.util.Locale.US,
                        "   • DHW Thermal Model: Cooling -%.2f K/h (-%.1f K/day), Coil Lag %d min, Lift +%.1f K/h -> Target %.1f°C",
                        config.dhwStandingLossRateKPerHour,
                        config.dhwStandingLossRateKPerHour * 24.0,
                        lagMin,
                        config.dhwActiveLiftRateKPerHour,
                        config.dhwComfortTargetTempC
                    )
                )
                for ((wIdx, dhwWin) in dhwWindows.withIndex()) {
                    val dSh = dhwWin.startMinutes / 60
                    val dSm = dhwWin.startMinutes % 60
                    val dEh = dhwWin.endMinutes / 60
                    val dEm = dhwWin.endMinutes % 60
                    val dDurH = dhwWin.durationMinutes / 60.0
                    val disNote = if (isSundayDisinfection) {
                        " [Thermal Disinfection Window - Space Heating Paused]"
                    } else {
                        " [${dedicatedDhwResult?.strategyLabel ?: "Dedicated Budget/Efficiency"}]"
                    }
                    val prefixLbl = if (dhwWindows.size > 1) "Dedicated DHW Window ${wIdx + 1}" else "Dedicated DHW Window"
                    appendLine(String.format(java.util.Locale.US, "   • %s: %02d:%02d – %02d:%02d (%.2fh, %.2f kWh @ %.1f ct)%s", prefixLbl, dSh, dSm, dEh, dEm, dDurH, dhwWin.estimatedElectricityKwh, dhwWin.averageGrossCtPerKwh, disNote))
                }
            }
        }

        val isDisinfectionDay = date.dayOfWeek == java.time.DayOfWeek.SUNDAY ||
            (config.thermalDisinfectionWeeklyDay.equals("Su", ignoreCase = true) && date.dayOfWeek == java.time.DayOfWeek.SUNDAY)
        val disElecKwh = if (isDisinfectionDay && config.thermalDisinfectionEnabled) config.thermalDisinfectionEnergyKwh else 0.0
        val disSlot = (config.thermalDisinfectionTimeMinutes / 15).coerceIn(0, 95)
        val disPrice = if (disSlot in slotGrossCt.indices) slotGrossCt[disSlot] else if (slotGrossCt.isNotEmpty()) slotGrossCt.average() else 30.0
        val disCostEuro = if (disElecKwh > 0.0) disElecKwh * (disPrice / 100.0) else 0.0

        return DailySwitchSchedulePlan(
            date = dateStr,
            dayOfWeekCode = dayCode,
            sharedWindows = listOf(sharedWindow),
            plannedOperationMinutes = plannedMinutes,
            budgetCutMinutes = budgetCutMinutes,
            estimatedDailyCostEuro = finalMetrics.windowCostEuro,
            dailyBudgetEuro = config.dailyBudgetEuro,
            targetHeatingTempC = config.targetHeatingTempC,
            heatingWindows = heatingWindows,
            heatingSwitchPoints = heatingSwitchPoints,
            dhwWindows = dhwWindows,
            dhwSwitchPoints = dhwSwitchPoints,
            estimatedElectricityKwh = finalMetrics.windowElectricityKwh,
            estimatedDailyTotalElectricityKwh = finalMetrics.dailyElectricityKwh + disElecKwh,
            estimatedDailyTotalCostEuro = finalMetrics.dailyCostEuro + disCostEuro,
            estimatedSetbackElectricityKwh = setbackElecKwh,
            estimatedSetbackCostEuro = setbackCostEuro,
            estimatedSetbackHeatingElectricityKwh = setbackHeatingKwh,
            estimatedSetbackHeatingCostEuro = setbackHeatingCostEuro,
            estimatedSetbackActiveMinutes = finalMetrics.setbackActiveMinutes,
            estimatedAveragePowerKw = finalMetrics.avgPowerKw,
            estimatedModulationPct = finalMetrics.modulationPct,
            estimatedDhwElectricityKwh = finalMetrics.dhwElectricityKwh,
            estimatedDhwCostEuro = finalMetrics.dhwCostEuro,
            physicsBreakdown = breakdown,
            estimatedAvgOutdoorTempC = winOutdoorT,
            estimatedCop = cop
        )
    }

    private fun computeRequiredDhwSlots(
        date: LocalDate,
        todayDate: LocalDate,
        nowHourOfDay: Double,
        rasterMinutes: Int,
        avgOutdoorTempC: Double = 8.0
    ): Pair<Int, Double> {
        val rasterH = rasterMinutes / 60.0
        val liveTemp = config.liveDhwTankTempC
        if (date == todayDate && liveTemp != null && liveTemp >= 51.0) {
            return (60 / rasterMinutes).coerceAtLeast(1) to liveTemp
        }
        val projectedStartTempC = when {
            date == todayDate && liveTemp != null -> {
                val hoursUntilNoonCharge = max(0.0, 12.5 - nowHourOfDay)
                max(35.0, liveTemp - hoursUntilNoonCharge * config.dhwStandingLossRateKPerHour)
            }
            date == todayDate.plusDays(1) && liveTemp != null -> {
                // Propagate cold live tank temps into tomorrow's Day-Ahead plan rather than hardcoding 41.5°C
                val hoursUntilTomorrowNoon = max(12.0, (24.0 - nowHourOfDay) + 12.0)
                if (liveTemp < 43.0) {
                    max(34.0, liveTemp - min(18.0, hoursUntilTomorrowNoon * 0.5) * config.dhwStandingLossRateKPerHour)
                } else {
                    min(41.5, max(35.0, liveTemp - 24.0 * config.dhwStandingLossRateKPerHour))
                }
            }
            else -> {
                // Typical post-24h starting tank temp after -6.9 K/day cooling from ~48.5°C
                41.5
            }
        }
        val requiredLiftK = max(6.8, config.dhwComfortTargetTempC - projectedStartTempC)
        // In freezing weather (< 4°C), Bosch 'low' DHW mode ramps condenser slowly; extend lag & reduce effective lift rate
        val isColdFreezing = avgOutdoorTempC < 4.0
        val coldLiftFactor = if (isColdFreezing) {
            (1.0 - (4.0 - avgOutdoorTempC) * 0.07).coerceIn(0.55, 1.0)
        } else 1.0
        val effectiveLiftRate = max(1.5, config.dhwActiveLiftRateKPerHour * coldLiftFactor)
        val effectiveLagH = config.dhwCoilWarmupLagHours + if (isColdFreezing) 0.25 else 0.0
        val requiredHours = effectiveLagH + (requiredLiftK / effectiveLiftRate)
        val maxDhwMinutes = if (isColdFreezing || projectedStartTempC < 39.0) 195 else 180
        val computedSlots = (requiredHours / rasterH).roundToInt().coerceIn(
            (120 / rasterMinutes).coerceAtLeast(1),
            (maxDhwMinutes / rasterMinutes).coerceAtLeast(1)
        )
        val configuredMinSlots = (config.dhwTargetDurationMinutes / rasterMinutes).coerceIn(
            (120 / rasterMinutes).coerceAtLeast(1),
            (180 / rasterMinutes).coerceAtLeast(1)
        )
        return max(computedSlots, configuredMinSlots) to projectedStartTempC
    }

    /**
     * Dedicated Budget + Carnot Efficiency + Standing-Heat-Loss Minimization DHW Optimizer.
     * Always schedules a single contiguous DHW permission window (150–195 min) so the heat pump clears
     * the ~75-min coil/lower-tank warmup lag and completes charging to Ausschalttemperatur in one clean
     * cycle without wasting energy on short split blocks. (HPC 410 terminates DHW automatically once
     * target tank temperature is reached.)
     */
    private fun optimizeDedicatedDhwSchedule(
        date: LocalDate,
        todayDate: LocalDate,
        nowHourOfDay: Double,
        dateStr: String,
        dayCode: String,
        usableN: Int,
        rasterMinutes: Int,
        scoredSlots: List<ScoredRasterSlot>,
        prefixGross: DoubleArray,
        prefixNet: DoubleArray,
        prefixOutdoorT: DoubleArray,
        controlSimulator: ControlUnitSimulator?
    ): DedicatedDhwOptimizationResult {
        val avgDhwOutdoorT = if (scoredSlots.isNotEmpty()) scoredSlots.map { it.outdoorTempC }.average() else 8.0
        val (dhwSlotsCount, projectedStartTempC) = computeRequiredDhwSlots(date, todayDate, nowHourOfDay, rasterMinutes, avgDhwOutdoorT)
        val rasterH = rasterMinutes / 60.0

        // Score every slot under pure Budget + Carnot Efficiency + Standing-Loss Penalty
        val prefixEffCost = DoubleArray(usableN + 1)
        for (s in 0 until usableN) {
            val outT = scoredSlots[s].outdoorTempC
            val copDhw = (1.0 / (0.00542 * max(4.0, 49.0 - outT) + 0.060)).coerceIn(1.8, 5.8)
            val grossCt = scoredSlots[s].totalGrossCtPerKwh
            val slotHour = scoredSlots[s].startMinutes / 60.0
            // Charging many hours before daytime/evening hot water draw increases standing heat loss (~1.05%/h)
            val standingPenalty = 1.0 + 0.0105 * max(0.0, 13.5 - slotHour)
            // Late evening (> 17:30) misses daytime hot water comfort
            val eveningPenalty = 1.0 + 0.025 * max(0.0, slotHour - 17.5)
            val effCost = (grossCt / copDhw) * standingPenalty * eveningPenalty
            prefixEffCost[s + 1] = prefixEffCost[s] + effCost
        }

        // Single contiguous DHW recharge block in [04:00 .. 20:00] (eliminates wasted 60-min split coil warmups)
        val safeLenA = dhwSlotsCount.coerceIn(1, usableN)
        val minSlotA = (240 / rasterMinutes).coerceIn(0, max(0, usableN - safeLenA))
        val maxSlotA = (1200 / rasterMinutes).coerceIn(minSlotA + safeLenA, usableN)

        var bestStartA = minSlotA
        var bestScoreA = Double.MAX_VALUE
        for (s in minSlotA..(maxSlotA - safeLenA)) {
            val e = s + safeLenA
            val avgScore = (prefixEffCost[e] - prefixEffCost[s]) / safeLenA.toDouble()
            if (avgScore < bestScoreA) {
                bestScoreA = avgScore
                bestStartA = s
            }
        }

        fun buildDhwTimeWindow(startSlot: Int, slotCount: Int): TimeWindow {
            val endSlot = (startSlot + slotCount).coerceIn(startSlot + 1, usableN)
            val len = max(1, endSlot - startSlot)
            val avgGrossDhw = (prefixGross[endSlot] - prefixGross[startSlot]) / len
            val avgNetDhw = (prefixNet[endSlot] - prefixNet[startSlot]) / len
            val outT = (prefixOutdoorT[endSlot] - prefixOutdoorT[startSlot]) / len
            val dhwPowerKw = controlSimulator?.predictElectricalPowerKw(48.0, outT)
                ?: (config.ratedMaxElecPowerKw * 0.48 + config.parasiticBaselinePowerKw)
            val durH = len * rasterH
            val elecKwh = dhwPowerKw * durH
            val dhwCost = elecKwh * (avgGrossDhw / 100.0)
            return TimeWindow(
                date = dateStr,
                dayOfWeekCode = dayCode,
                startMinutes = scoredSlots[startSlot].startMinutes,
                endMinutes = scoredSlots[endSlot - 1].endMinutes,
                setpoint = config.dhwOnSetpoint,
                averageGrossCtPerKwh = avgGrossDhw,
                averageSpotNetCtPerKwh = avgNetDhw,
                estimatedWindowCostEuro = dhwCost,
                estimatedElectricityKwh = elecKwh,
                estimatedAveragePowerKw = dhwPowerKw,
                estimatedModulationPct = 48.0
            )
        }

        val wA = buildDhwTimeWindow(bestStartA, safeLenA)
        val slotsSet = (bestStartA until bestStartA + safeLenA).toSet()
        return DedicatedDhwOptimizationResult(
            dhwWindows = listOf(wA),
            dhwSlotIndices = slotsSet,
            requiredSlots = safeLenA,
            projectedStartTempC = projectedStartTempC,
            strategyLabel = "Single Contiguous Budget/Efficiency"
        )
    }

    private fun computeWindowMetrics(
        startIdx: Int,
        endIdx: Int,
        dailyEnergyNeedKwh: Double,
        prefixHeatCostCoeff: DoubleArray,
        prefixPumpCost: DoubleArray,
        prefixInvCop: DoubleArray,
        prefixFixedEuro: DoubleArray,
        prefixOutdoorT: DoubleArray,
        rasterH: Double,
        hourlyTemps: DoubleArray,
        slotGrossCt: DoubleArray,
        rasterMinutes: Int,
        controlSimulator: ControlUnitSimulator?,
        initialReturnTempC: Double? = null,
        dhwSlotIndices: Set<Int> = emptySet()
    ): WindowEvalResult {
        val on = endIdx - startIdx
        val durH = on * rasterH
        if (durH <= 0.0) return WindowEvalResult(0.0, 0.0, 0.0, 0.0, 0.0, 0.0)

        return if (config.autoPowerModulationEnabled) {
            if (config.useEmpiricalGroundTruthModulation && controlSimulator != null) {
                val sim = controlSimulator.simulateSchedule(
                    comfortStartMinute = startIdx * rasterMinutes,
                    comfortEndMinute = endIdx * rasterMinutes,
                    hourlyTemps = hourlyTemps,
                    slotGrossCtPerKwh = slotGrossCt,
                    rasterMinutes = rasterMinutes,
                    initialReturnTempC = initialReturnTempC,
                    targetDailyThermalEnergyNeedKwh = null,
                    dhwSlotIndices = dhwSlotIndices
                )
                WindowEvalResult(
                    windowCostEuro = sim.windowCostEuro,
                    dailyCostEuro = sim.totalCostEuro,
                    windowElectricityKwh = sim.windowElectricityKwh,
                    dailyElectricityKwh = sim.totalElectricityKwh,
                    avgPowerKw = sim.averageActivePowerKw,
                    modulationPct = sim.averageModulationPct,
                    dhwElectricityKwh = sim.dhwElectricityKwh,
                    dhwCostEuro = sim.dhwCostEuro,
                    setbackHeatingElectricityKwh = sim.setbackHeatingElectricityKwh,
                    setbackHeatingCostEuro = sim.setbackHeatingCostEuro,
                    setbackStandbyElectricityKwh = sim.setbackStandbyElectricityKwh,
                    setbackStandbyCostEuro = sim.setbackStandbyCostEuro,
                    setbackActiveMinutes = sim.setbackActiveMinutes,
                    eheaterElectricityKwh = sim.eheaterElectricityKwh,
                    eheaterCostEuro = sim.eheaterCostEuro,
                    eheaterMinutes = sim.eheaterMinutes
                )
            } else {
                val targetThermalKw = dailyEnergyNeedKwh / durH
                val physicalThermalKw = targetThermalKw.coerceIn(config.heatPumpMinThermalKw, config.heatPumpMaxThermalKw)
                val physicalModPct = (physicalThermalKw / config.heatPumpMaxThermalKw * 100.0).coerceIn(20.0, 100.0)
                val modThermalKw = (physicalModPct / 100.0) * config.heatPumpMaxThermalKw

                val deltaHeatCoeff = prefixHeatCostCoeff[endIdx] - prefixHeatCostCoeff[startIdx]
                val deltaPumpCost = prefixPumpCost[endIdx] - prefixPumpCost[startIdx]
                val euroCost = modThermalKw * deltaHeatCoeff + deltaPumpCost

                val deltaInvCop = prefixInvCop[endIdx] - prefixInvCop[startIdx]
                val rawElecKwh = (modThermalKw * deltaInvCop * rasterH) + (config.circulationPumpKw * durH)
                val clampedElecKwh = rawElecKwh.coerceIn(config.minElecPowerKw * durH, config.maxElecPowerKw * durH)
                val avgPowerKw = clampedElecKwh / durH

                val offH = kotlin.math.max(0.0, 24.0 - durH)
                val setbackContinuousPowerKw = config.customMeasuredParasiticLoadKw ?: (config.circulationPumpKw + 0.005)
                val setbackElecKwh = setbackContinuousPowerKw * offH
                val avgGrossCt = if (slotGrossCt.isNotEmpty()) slotGrossCt.average() else 30.0
                val setbackCostEuro = setbackElecKwh * (avgGrossCt / 100.0)

                val dhwElecKwh = if (config.dhwModelingEnabled) config.dhwDailyEnergyKwh else 0.0
                val avgGrossInWin = if (on > 0 && slotGrossCt.isNotEmpty()) {
                    val sliceEnd = min(endIdx, slotGrossCt.size)
                    val sliceStart = min(startIdx, sliceEnd)
                    if (sliceStart < sliceEnd) slotGrossCt.slice(sliceStart until sliceEnd).average() else avgGrossCt
                } else avgGrossCt
                val dhwCostEuro = dhwElecKwh * (avgGrossInWin / 100.0)

                WindowEvalResult(
                    windowCostEuro = euroCost,
                    dailyCostEuro = euroCost + setbackCostEuro + dhwCostEuro,
                    windowElectricityKwh = clampedElecKwh,
                    dailyElectricityKwh = clampedElecKwh + setbackElecKwh + dhwElecKwh,
                    avgPowerKw = avgPowerKw,
                    modulationPct = physicalModPct,
                    dhwElectricityKwh = dhwElecKwh,
                    dhwCostEuro = dhwCostEuro
                )
            }
        } else {
            val euroCost = prefixFixedEuro[endIdx] - prefixFixedEuro[startIdx]
            val kwh = config.estimatedPowerKw * durH
            val offH = kotlin.math.max(0.0, 24.0 - durH)
            val setbackContinuousPowerKw = config.customMeasuredParasiticLoadKw ?: (config.circulationPumpKw + 0.005)
            val setbackElecKwh = setbackContinuousPowerKw * offH
            val avgGrossCt = if (slotGrossCt.isNotEmpty()) slotGrossCt.average() else 30.0
            val setbackCostEuro = setbackElecKwh * (avgGrossCt / 100.0)
            WindowEvalResult(
                windowCostEuro = euroCost,
                dailyCostEuro = euroCost + setbackCostEuro,
                windowElectricityKwh = kwh,
                dailyElectricityKwh = kwh + setbackElecKwh,
                avgPowerKw = config.estimatedPowerKw,
                modulationPct = 0.0,
                dhwElectricityKwh = 0.0,
                dhwCostEuro = 0.0
            )
        }
    }

    private fun windowsToSwitchPoints(
        dayOfWeekCode: String,
        windows: List<TimeWindow>,
        onSetpoint: String,
        offSetpoint: String
    ): List<SwitchPoint> {
        val points = mutableListOf<SwitchPoint>()
        for (w in windows) {
            points.add(SwitchPoint(dayOfWeekCode, onSetpoint, w.startMinutes))
            if (w.endMinutes < 1440) {
                points.add(SwitchPoint(dayOfWeekCode, offSetpoint, w.endMinutes))
            } else {
                points.add(SwitchPoint(dayOfWeekCode, offSetpoint, 1425)) // 23:45 safety cutoff
            }
        }
        return points.sortedBy { it.time }
    }

    private fun toBoschDayOfWeek(dow: java.time.DayOfWeek): String = when (dow) {
        java.time.DayOfWeek.MONDAY -> "Mo"
        java.time.DayOfWeek.TUESDAY -> "Tu"
        java.time.DayOfWeek.WEDNESDAY -> "We"
        java.time.DayOfWeek.THURSDAY -> "Th"
        java.time.DayOfWeek.FRIDAY -> "Fr"
        java.time.DayOfWeek.SATURDAY -> "Sa"
        java.time.DayOfWeek.SUNDAY -> "Su"
    }
}
