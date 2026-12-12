package de.breast.optimizer

import de.breast.spot.SpotPriceSlot
import de.breast.weather.HourlyWeatherForecast
import java.time.LocalDate
import kotlin.math.max
import kotlin.math.min

/**
 * Result of forward-simulating a candidate schedule through the heat pump control unit state machine.
 */
data class ScheduleSimulationResult(
    val simulatedSlots: List<SimulatedSlotMetrics>,
    val totalElectricityKwh: Double,
    val totalCostEuro: Double,
    val windowElectricityKwh: Double = 0.0,
    val windowCostEuro: Double = 0.0,
    val dhwElectricityKwh: Double = 0.0,
    val dhwCostEuro: Double = 0.0,
    val setbackHeatingElectricityKwh: Double = 0.0,
    val setbackHeatingCostEuro: Double = 0.0,
    val setbackStandbyElectricityKwh: Double = 0.0,
    val setbackStandbyCostEuro: Double = 0.0,
    val setbackActiveMinutes: Int = 0,
    val setbackCycleStartsCount: Int = 0,
    val eheaterElectricityKwh: Double = 0.0,
    val eheaterCostEuro: Double = 0.0,
    val eheaterMinutes: Int = 0,
    val activeCompressorMinutes: Int,
    val cycleStartsCount: Int,
    val averageActivePowerKw: Double,
    val averageModulationPct: Double,
    val minReturnTempC: Double,
    val maxReturnTempC: Double,
    val endReturnTempC: Double
)

data class SimulatedSlotMetrics(
    val index: Int,
    val startMinute: Int,
    val endMinute: Int,
    val isComfortSetpoint: Boolean,
    val outdoorTempC: Double,
    val targetReturnTempC: Double,
    val returnTempC: Double,
    val isCompressorActive: Boolean,
    val modulationPct: Double,
    val electricalPowerKw: Double,
    val electricityKwh: Double,
    val slotCostEuro: Double,
    val isEheaterActive: Boolean = false,
    val isSetbackHeatingActive: Boolean = false
)

/**
 * Digital Twin simulating the closed-loop operational logic of the Bosch Compress 7400i AW 9 / HPC 410 control unit.
 *
 * Reproduces the actual physical controller behavior:
 * 1. Weather-compensated heating curve target temperature T_target(T_out, setpoint)
 * 2. Return temperature hysteresis / degree-minute deficit switching logic
 * 3. Inverter PID compressor modulation vs. outdoor ambient temperature
 * 4. Hydronic radiant floor screed thermal mass and building heat loss ODE
 */
class ControlUnitSimulator(
    val buildingLossKwPerK: Double = 0.150,
    val screedThermalMassKwhPerK: Double = 5.0,
    val indoorThermalMassKwhPerK: Double = 8.5,
    val calibratedModAt10C: Double = 42.0,
    val calibratedModSlopePerK: Double = 5.0,
    val cutInHysteresisK: Double = 1.2,
    val cutOutHysteresisK: Double = 0.5,
    val heatingCurveSlope: Double = 0.65,
    val parallelShiftK: Double = 0.0,
    val comfortRoomTempC: Double = 21.5,
    val setbackRoomTempC: Double = 17.0,
    val nominalThermalKw: Double = 9.0,
    val circulationPumpKw: Double = 0.04,
    val standbyPowerKw: Double = 0.03,
    val parasiticBaselinePowerKw: Double = 0.050, // Generous 50W continuous baseline (secondary pump ~25W + electronics ~15W + primary pump)
    val baselineInternalGainsKw: Double = 0.35, // 350W domestic internal & solar heat gains
    val dhwDailyElectricityKwh: Double = 0.0,
    val dhwCycleDurationMinutes: Int = 105,
    val dhwCyclePowerKw: Double = 0.93,
    val ratedMaxElecPowerKw: Double = 1.84,
    val minElecPowerKw: Double = 0.25,
    val maxElecPowerKw: Double = 2.40,
    val estimatedElectricalPowerKw: Double? = null,
    val eheaterEnabled: Boolean = true,
    val eheaterStagePowerKw: Double = 3.0,
    val eheaterMaxOutdoorTempC: Double = 0.0,
    val eheaterTriggerDelayMinutes: Int = 90
) {
    /**
     * Models ambient air-density capacity loss below +2°C plus freezing-fog evaporator icing/defrost
     * derating centered at -0.5°C ([-2.25°C, +1.25°C]). Above +2°C returns 1.0 (no derating).
     */
    fun computeCompressorThermalDerating(outdoorTempC: Double): Double {
        if (outdoorTempC >= 2.0) return 1.0
        val ambientFactor = (1.0 - max(0.0, 2.0 - outdoorTempC) * 0.025).coerceIn(0.60, 1.0)
        val icingProximity = max(0.0, 1.0 - kotlin.math.abs(outdoorTempC + 0.5) / 1.75)
        val icingFactor = 1.0 - 0.18 * icingProximity
        return (ambientFactor * icingFactor).coerceIn(0.50, 1.0)
    }
    /**
     * Calculates the target return temperature according to the Bosch HPC 410 heating curve.
     * Flow temperature is determined by room setpoint, outdoor temperature, and curve slope.
     * In an underfloor heating system with steady water flow, target return is approx Flow - 4.5 K.
     */
    fun estimateTargetReturnTempC(outdoorTempC: Double, targetRoomTempC: Double): Double {
        val flowTemp = targetRoomTempC + heatingCurveSlope * (20.0 - outdoorTempC) + parallelShiftK
        return (flowTemp - 4.5).coerceIn(16.0, 45.0)
    }

    /**
     * Predicts steady-state compressor modulation percentage from outdoor ambient temperature.
     */
    fun predictModulationPct(outdoorTempC: Double): Double {
        val raw = calibratedModAt10C + calibratedModSlopePerK * (10.0 - outdoorTempC)
        return raw.coerceIn(20.0, 100.0)
    }

    /**
     * Predicts part-load compressor modulation during setback (`eco`) maintenance cruising.
     * Empirically calibrated from 21 days of Bosch HPC 410 telemetry (Nov 20 - Dec 10):
     * setback maintenance cruises at ~48% of comfort ramp modulation, clamped to [28%, 65%].
     */
    fun predictSetbackModulationPct(outdoorTempC: Double): Double {
        return (predictModulationPct(outdoorTempC) * 0.48).coerceIn(28.0, 65.0)
    }

    /**
     * Converts modulation percentage to compressor electrical power draw in kW
     * using single-phase linear multiplication (230V × 8A = 1.84 kW @ 100% modulation)
     * plus parasitic baseline load.
     */
    fun predictElectricalPowerKw(modulationPct: Double, outdoorTempC: Double? = null): Double {
        if (modulationPct <= 0.0) return parasiticBaselinePowerKw
        val effectiveRatedKw = if (estimatedElectricalPowerKw != null && estimatedElectricalPowerKw > 0.1) {
            if (kotlin.math.abs(estimatedElectricalPowerKw - 0.92) < 0.01) {
                ratedMaxElecPowerKw
            } else {
                val pCompAt50 = max(0.15, estimatedElectricalPowerKw - parasiticBaselinePowerKw)
                (pCompAt50 * 2.0).coerceIn(0.40, 4.00)
            }
        } else {
            ratedMaxElecPowerKw
        }
        val compKw = (modulationPct.coerceIn(0.0, 100.0) / 100.0) * effectiveRatedKw
        return (compKw + parasiticBaselinePowerKw).coerceIn(minElecPowerKw, maxElecPowerKw)
    }

    /**
     * Runs forward closed-loop simulation across the 24-hour day for a specified comfort window.
     *
     * @param comfortStartMinute The minute of the day (0..1440) when comfort mode begins (e.g. 0 for 00:00).
     * @param comfortEndMinute The minute of the day when comfort mode ends (e.g. 435 for 07:15).
     * @param hourlyTemps 24 hourly outdoor temperatures from DWD ICON weather forecast.
     * @param slotGrossCtPerKwh Array of electricity prices for each raster slot (e.g. 96 slots).
     * @param rasterMinutes Duration of each slot in minutes (typically 15).
     * @param initialReturnTempC Starting screed return temperature at midnight (derived from recent telemetry or warm baseline).
     * @param targetDailyThermalEnergyNeedKwh Daily thermal energy requirement. When satisfied, compressor achieves equilibrium and shuts off.
     * @param dhwSlotIndices Specific raster slot indices where the 3-way diverter valve switches to DHW mode (pausing space heating).
     */
    fun simulateSchedule(
        comfortStartMinute: Int,
        comfortEndMinute: Int,
        hourlyTemps: DoubleArray,
        slotGrossCtPerKwh: DoubleArray,
        rasterMinutes: Int = 15,
        initialReturnTempC: Double? = null,
        targetDailyThermalEnergyNeedKwh: Double? = null,
        dhwSlotIndices: Set<Int> = emptySet()
    ): ScheduleSimulationResult {
        val slotsPerDay = 1440 / rasterMinutes
        val rasterH = rasterMinutes / 60.0
        val simulatedSlots = ArrayList<SimulatedSlotMetrics>(slotsPerDay)

        val effectiveDhwSlots: Set<Int> = if (dhwSlotIndices.isNotEmpty()) {
            dhwSlotIndices
        } else if (dhwDailyElectricityKwh > 0.0) {
            val comfortStartSlot = (comfortStartMinute / rasterMinutes).coerceIn(0, slotsPerDay - 1)
            val comfortEndSlot = (comfortEndMinute / rasterMinutes).coerceIn(comfortStartSlot + 1, slotsPerDay)
            val comfortCount = comfortEndSlot - comfortStartSlot
            val fallbackCount = (dhwCycleDurationMinutes / rasterMinutes).coerceIn(1, max(1, comfortCount / 2))
            val midStart = comfortStartSlot + max(0, (comfortCount - fallbackCount) / 2)
            (midStart until min(comfortEndSlot, midStart + fallbackCount)).toSet()
        } else {
            emptySet()
        }

        val midnightOutdoorT = if (hourlyTemps.isNotEmpty()) hourlyTemps[0] else 8.0
        val targetComfortReturn = estimateTargetReturnTempC(midnightOutdoorT, comfortRoomTempC)
        val defaultInitialReturn = if (comfortStartMinute == 0) {
            targetComfortReturn - (cutInHysteresisK * 0.4)
        } else {
            estimateTargetReturnTempC(midnightOutdoorT, setbackRoomTempC)
        }
        var currentReturnT = initialReturnTempC ?: defaultInitialReturn
        var compressorActive = false
        var setbackCompressorActive = false
        var cycleStartsCount = 0
        var setbackCycleStartsCount = 0
        var totalElectricityKwh = 0.0
        var totalCostEuro = 0.0
        var windowElectricityKwh = 0.0
        var windowCostEuro = 0.0
        var dhwElecKwh = 0.0
        var dhwCostEuro = 0.0
        var setbackHeatingElecKwh = 0.0
        var setbackHeatingCostEuro = 0.0
        var setbackStandbyElecKwh = 0.0
        var setbackStandbyCostEuro = 0.0
        var setbackActiveMinutes = 0
        var eheaterElecKwh = 0.0
        var eheaterCostEuro = 0.0
        var eheaterMinutes = 0
        var saturatedSubZeroMinutes = 0
        var activeMinutes = 0
        var sumActiveMod = 0.0
        var sumActivePower = 0.0
        var activeSlotCount = 0
        var accumulatedThermalKwh = 0.0

        var minReturnT = currentReturnT
        var maxReturnT = currentReturnT

        for (i in 0 until slotsPerDay) {
            val startMin = i * rasterMinutes
            val endMin = startMin + rasterMinutes
            val hourOfDay = (startMin / 60).coerceIn(0, 23)
            val outdoorT = if (hourOfDay < hourlyTemps.size) hourlyTemps[hourOfDay] else 8.0
            val grossCt = if (i < slotGrossCtPerKwh.size) slotGrossCtPerKwh[i] else 30.0

            val isComfort = startMin >= comfortStartMinute && endMin <= comfortEndMinute
            val isDhwSlot = i in effectiveDhwSlots
            val currentTargetRoom = if (isComfort) comfortRoomTempC else setbackRoomTempC
            val targetReturnT = estimateTargetReturnTempC(outdoorT, currentTargetRoom)

            val needMoreHeat = targetDailyThermalEnergyNeedKwh == null || accumulatedThermalKwh < targetDailyThermalEnergyNeedKwh
            val thermalSatisfied = targetDailyThermalEnergyNeedKwh != null && accumulatedThermalKwh >= targetDailyThermalEnergyNeedKwh

            val modPct: Double
            var thermalKw: Double
            var elecPowerKw: Double
            val slotCompressorActive: Boolean
            var slotSetbackHeatingActive = false
            var slotEheaterActive = false
            var slotEheaterPowerKw = 0.0

            if (isDhwSlot) {
                // Single-compressor 3-way diverter valve switched to DHW cylinder:
                // Space heating to floor screed is paused (thermalKw = 0.0) -> no double counting!
                modPct = 48.0
                elecPowerKw = predictElectricalPowerKw(modPct, outdoorT)
                thermalKw = 0.0
                slotCompressorActive = false
                compressorActive = false
                setbackCompressorActive = false
                saturatedSubZeroMinutes = 0
            } else if (!isComfort) {
                // Closed-loop setback (eco) hysteresis switching logic:
                // Bosch HPC 410 continues regulating return temperature against the lowered eco
                // heating curve (e.g. 19.5°C -> ~23.5°C return @ 7°C outdoor), waking the inverter
                // at low part-load modulation (~28-48%) whenever the screed drops below cut-in.
                compressorActive = false
                saturatedSubZeroMinutes = 0
                if (!setbackCompressorActive) {
                    if (currentReturnT <= (targetReturnT - cutInHysteresisK) && needMoreHeat) {
                        setbackCompressorActive = true
                        setbackCycleStartsCount++
                    }
                } else {
                    if (currentReturnT >= (targetReturnT + cutOutHysteresisK) || thermalSatisfied) {
                        setbackCompressorActive = false
                    }
                }

                slotCompressorActive = false
                slotSetbackHeatingActive = setbackCompressorActive
                if (setbackCompressorActive) {
                    modPct = predictSetbackModulationPct(outdoorT)
                    elecPowerKw = predictElectricalPowerKw(modPct, outdoorT)
                    val derating = computeCompressorThermalDerating(outdoorT)
                    // Daytime/setback cruising runs outside Silent Mode cap: derive thermal output
                    // from physical compressor electrical input × reciprocal Carnot COP × derating.
                    val setbackFlowT = targetReturnT + 4.5
                    val liftK = max(4.0, setbackFlowT - outdoorT)
                    val setbackCop = (1.0 / (0.00542 * liftK + 0.060)).coerceIn(1.8, 8.5)
                    val ratedCompKw = max(0.15, (modPct / 100.0) * ratedMaxElecPowerKw)
                    thermalKw = ratedCompKw * setbackCop * derating
                    setbackActiveMinutes += rasterMinutes
                    accumulatedThermalKwh += thermalKw * rasterH
                } else {
                    modPct = 0.0
                    thermalKw = 0.0
                    elecPowerKw = standbyPowerKw
                }
            } else {
                // Closed-loop control unit hysteresis switching logic for Comfort Space Heating
                setbackCompressorActive = false
                if (!compressorActive) {
                    if (currentReturnT <= (targetReturnT - cutInHysteresisK) && needMoreHeat) {
                        compressorActive = true
                        cycleStartsCount++
                    }
                } else {
                    if (currentReturnT >= (targetReturnT + cutOutHysteresisK) || thermalSatisfied) {
                        compressorActive = false
                    }
                }

                slotCompressorActive = compressorActive
                if (compressorActive) {
                    modPct = predictModulationPct(outdoorT)
                    elecPowerKw = predictElectricalPowerKw(modPct, outdoorT)
                    val derating = computeCompressorThermalDerating(outdoorT)
                    thermalKw = (modPct / 100.0) * nominalThermalKw * derating
                    activeMinutes += rasterMinutes
                    sumActiveMod += modPct
                    sumActivePower += elecPowerKw
                    activeSlotCount++

                    // Bosch HPC 410 Zuheizer (eHeater Stage 1) saturation integral model:
                    // When compressor is pinned >= 95% in sub-zero air (<= eheaterMaxOutdoorTempC)
                    // and cannot close the return deficit within eheaterTriggerDelayMinutes, Stage 1
                    // immersion heater (+3.0 kW @ COP 1.0) engages until the deficit clears.
                    val returnDeficitK = targetReturnT - currentReturnT
                    if (eheaterEnabled && modPct >= 95.0 && outdoorT <= eheaterMaxOutdoorTempC && returnDeficitK > 0.8) {
                        saturatedSubZeroMinutes += rasterMinutes
                    } else if (outdoorT > eheaterMaxOutdoorTempC + 0.5 || returnDeficitK <= 0.3) {
                        saturatedSubZeroMinutes = 0
                    }

                    if (eheaterEnabled &&
                        saturatedSubZeroMinutes >= eheaterTriggerDelayMinutes &&
                        outdoorT <= eheaterMaxOutdoorTempC &&
                        returnDeficitK > 0.5
                    ) {
                        slotEheaterActive = true
                        slotEheaterPowerKw = eheaterStagePowerKw
                        elecPowerKw += slotEheaterPowerKw
                        thermalKw += slotEheaterPowerKw // Pure resistive COP = 1.0
                        val ehSlotKwh = slotEheaterPowerKw * rasterH
                        eheaterElecKwh += ehSlotKwh
                        eheaterCostEuro += ehSlotKwh * (grossCt / 100.0)
                        eheaterMinutes += rasterMinutes
                    }

                    accumulatedThermalKwh += thermalKw * rasterH
                } else {
                    modPct = 0.0
                    thermalKw = 0.0
                    elecPowerKw = parasiticBaselinePowerKw
                    saturatedSubZeroMinutes = 0
                }
            }

            val slotKwh = elecPowerKw * rasterH
            val slotCostEuro = slotKwh * (grossCt / 100.0)
            totalElectricityKwh += slotKwh
            totalCostEuro += slotCostEuro

            if (isDhwSlot) {
                dhwElecKwh += slotKwh
                dhwCostEuro += slotCostEuro
            } else if (isComfort) {
                windowElectricityKwh += slotKwh
                windowCostEuro += slotCostEuro
            } else if (slotSetbackHeatingActive) {
                setbackHeatingElecKwh += slotKwh
                setbackHeatingCostEuro += slotCostEuro
            } else {
                setbackStandbyElecKwh += slotKwh
                setbackStandbyCostEuro += slotCostEuro
            }

            // 2R2C State-Space Coupled Capacitance & Building Heat Loss ODE
            val netBuildingLossKw = max(0.0, buildingLossKwPerK * max(0.0, currentTargetRoom - outdoorT) - baselineInternalGainsKw)
            val deltaFloor = currentReturnT - currentTargetRoom
            val alpha = when {
                deltaFloor >= 1.0 -> 0.0
                deltaFloor <= 0.0 -> 1.0
                else -> 1.0 - deltaFloor
            }
            val effectiveCapacityKwh = screedThermalMassKwhPerK + alpha * indoorThermalMassKwhPerK
            val netThermalKw = thermalKw - netBuildingLossKw
            val deltaReturnT = (netThermalKw / max(0.5, effectiveCapacityKwh)) * rasterH
            currentReturnT += deltaReturnT

            if (currentReturnT < minReturnT) minReturnT = currentReturnT
            if (currentReturnT > maxReturnT) maxReturnT = currentReturnT

            simulatedSlots.add(
                SimulatedSlotMetrics(
                    index = i,
                    startMinute = startMin,
                    endMinute = endMin,
                    isComfortSetpoint = isComfort,
                    outdoorTempC = outdoorT,
                    targetReturnTempC = targetReturnT,
                    returnTempC = currentReturnT,
                    isCompressorActive = slotCompressorActive || slotSetbackHeatingActive || isDhwSlot,
                    modulationPct = modPct,
                    electricalPowerKw = elecPowerKw,
                    electricityKwh = slotKwh,
                    slotCostEuro = slotCostEuro,
                    isEheaterActive = slotEheaterActive,
                    isSetbackHeatingActive = slotSetbackHeatingActive
                )
            )
        }

        val avgActiveMod = if (activeSlotCount > 0) sumActiveMod / activeSlotCount else 0.0
        val avgActivePower = if (activeSlotCount > 0) sumActivePower / activeSlotCount else standbyPowerKw

        return ScheduleSimulationResult(
            simulatedSlots = simulatedSlots,
            totalElectricityKwh = totalElectricityKwh,
            totalCostEuro = totalCostEuro,
            windowElectricityKwh = windowElectricityKwh,
            windowCostEuro = windowCostEuro,
            dhwElectricityKwh = dhwElecKwh,
            dhwCostEuro = dhwCostEuro,
            setbackHeatingElectricityKwh = setbackHeatingElecKwh,
            setbackHeatingCostEuro = setbackHeatingCostEuro,
            setbackStandbyElectricityKwh = setbackStandbyElecKwh,
            setbackStandbyCostEuro = setbackStandbyCostEuro,
            setbackActiveMinutes = setbackActiveMinutes,
            setbackCycleStartsCount = setbackCycleStartsCount,
            eheaterElectricityKwh = eheaterElecKwh,
            eheaterCostEuro = eheaterCostEuro,
            eheaterMinutes = eheaterMinutes,
            activeCompressorMinutes = activeMinutes,
            cycleStartsCount = cycleStartsCount,
            averageActivePowerKw = avgActivePower,
            averageModulationPct = avgActiveMod,
            minReturnTempC = minReturnT,
            maxReturnTempC = maxReturnT,
            endReturnTempC = currentReturnT
        )
    }
}
