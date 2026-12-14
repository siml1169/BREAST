package de.breast

import de.breast.api.PointTApiClient
import de.breast.api.SwitchPoint
import de.breast.auth.OAuthTokens
import de.breast.auth.SingleKeyAuthManager
import de.breast.auth.TokenStore
import de.breast.daemon.AutoScheduleDaemon
import de.breast.daemon.CurrentScheduleSource
import de.breast.daemon.ScheduleStateStore
import de.breast.daemon.ScheduleSyncState
import de.breast.optimizer.BuildingEnergyBalanceModel
import de.breast.optimizer.ControlUnitSimulator
import de.breast.optimizer.CopThermodynamicModel
import de.breast.optimizer.HolisticOptimizationConfig
import de.breast.optimizer.HolisticScheduleOptimizer
import de.breast.optimizer.OptimizationPreference
import de.breast.optimizer.HeatingTemperatureSlider
import de.breast.optimizer.OperationDurationSlider
import de.breast.optimizer.SwitchProgramScheduler
import de.breast.optimizer.SwitchScheduleConfig
import de.breast.optimizer.TimeWindow
import de.breast.telemetry.AdaptivePowerObserver
import de.breast.telemetry.AdaptiveThermalObserver
import de.breast.telemetry.PowerParametersStore
import de.breast.telemetry.EmpiricalDhwAnalyzer
import de.breast.telemetry.EmpiricalDhwProfile
import de.breast.telemetry.EmpiricalModulationAnalyzer
import de.breast.telemetry.EmpiricalModulationProfile
import de.breast.telemetry.EnforcedScheduleRecord
import de.breast.telemetry.HeatPumpTelemetrySnapshot
import de.breast.telemetry.HeatingCurveAnalyzer
import de.breast.telemetry.SetbackHeatLossEstimator
import de.breast.telemetry.TelemetryStore
import de.breast.telemetry.TelemetryWindowAverage
import de.breast.weather.HourlyWeatherForecast
import de.breast.weather.WeatherForecastClient
import de.breast.spot.SpotPriceClient
import de.breast.spot.SpotPriceSlot
import de.breast.spot.SpotPriceSource
import de.breast.spot.VattenfallTariffConfig
import de.breast.spot.ElectricityTariffConfig
import de.breast.spot.TariffPricingModel
import de.breast.spot.TimeOfUseTimetable
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class BreastCoreTest {

    @Test
    fun `PKCE S256 challenge matches RFC 7636 test vector`() {
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val expectedChallenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        assertEquals(expectedChallenge, SingleKeyAuthManager.computeS256CodeChallenge(verifier))
    }

    @Test
    fun `extractAuthorizationCode handles full Bosch custom scheme redirect URL and raw code`() {
        val redirectUrl = "com.bosch.tt.dashtt.pointt://app/login?code=ory_ac_abc123-1&state=xyz987&scope=openid"
        assertEquals("ory_ac_abc123-1", SingleKeyAuthManager.extractAuthorizationCode(redirectUrl))
        assertEquals("ory_ac_abc123-1", SingleKeyAuthManager.extractAuthorizationCode("  ory_ac_abc123-1 "))
    }

    @Test
    fun `HeatingTemperatureSlider snaps continuous values to 0_5C increments within bounds`() {
        val slider = HeatingTemperatureSlider(minTempC = 15.0, maxTempC = 30.0, stepSizeC = 0.5)
        assertEquals(30, slider.totalSteps)
        assertEquals(21.5, slider.withValue(21.4).snappedTempC, 1e-6)
        assertEquals(22.0, slider.withValue(21.8).snappedTempC, 1e-6)
        assertEquals(15.0, slider.withValue(10.0).snappedTempC, 1e-6)
        assertEquals(30.0, slider.withValue(35.0).snappedTempC, 1e-6)
    }

    @Test
    fun `OperationDurationSlider snaps runtime hours to 0_5h increments within bounds`() {
        val slider = OperationDurationSlider(minHours = 0.5, maxHours = 16.0, stepHours = 0.5)
        assertEquals(31, slider.totalSteps)
        assertEquals(6.0, slider.withHours(5.9).snappedHours, 1e-6)
        assertEquals(360, slider.withHours(5.9).snappedMinutes)
        assertEquals(4.5, slider.withHours(4.4).snappedHours, 1e-6)
        assertEquals(270, slider.withHours(4.4).snappedMinutes)
        assertEquals(0.5, slider.withHours(0.1).snappedHours, 1e-6)
        assertEquals(16.0, slider.withHours(20.0).snappedHours, 1e-6)
    }

    @Test
    fun `SwitchProgramScheduler finds 1 shared contiguous lowest-price window of 6 hours with 2 setpoints per day`() {
        val date = LocalDate.of(2026, 10, 22)
        val dayStartEpoch = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.0)

        val slots = (0 until 24).map { hour ->
            val eurMwh = when (hour) {
                10, 11, 12, 13, 14, 15 -> -20.0
                else -> 150.0
            }
            SpotPriceSlot(
                startEpochSeconds = dayStartEpoch + hour * 3600L,
                endEpochSeconds = dayStartEpoch + (hour + 1) * 3600L,
                spotEurPerMwh = eurMwh,
                spotNetCtPerKwh = eurMwh / 10.0,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(eurMwh)
            )
        }

        val scheduler = SwitchProgramScheduler(
            SwitchScheduleConfig(
                windowCount = 1,
                maxSwitchPointsPerDay = 2,
                targetOperationHoursPerDay = 6.0,
                temperatureSlider = HeatingTemperatureSlider().withValue(22.0),
                dailyBudgetEuro = null,
                estimatedPowerKw = 2.0
            )
        )

        val plan = scheduler.buildDailySwitchSchedule(date, slots)
        assertNotNull(plan)
        assertEquals("Th", plan!!.dayOfWeekCode)
        assertEquals(22.0, plan.targetHeatingTempC, 1e-6)
        assertEquals(1, plan.sharedWindows.size)
        assertEquals(360, plan.plannedOperationMinutes)
        assertEquals(0, plan.budgetCutMinutes)
        assertEquals(600, plan.sharedWindows[0].startMinutes)
        assertEquals(960, plan.sharedWindows[0].endMinutes)
        assertEquals(2, plan.heatingSwitchPoints.size)
        assertEquals(2, plan.dhwSwitchPoints.size)
        assertEquals(
            plan.heatingSwitchPoints.map { it.time },
            plan.dhwSwitchPoints.map { it.time }
        )
    }

    @Test
    fun `SwitchProgramScheduler cuts single contiguous window below 6 hours when dailyBudgetEuro is exceeded`() {
        val date = LocalDate.of(2026, 10, 22)
        val dayStartEpoch = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.0, regionalSurchargeGrossCtPerKwh = 0.0)

        val slots = (0 until 24).map { hour ->
            SpotPriceSlot(
                startEpochSeconds = dayStartEpoch + hour * 3600L,
                endEpochSeconds = dayStartEpoch + (hour + 1) * 3600L,
                spotEurPerMwh = 250.0,
                spotNetCtPerKwh = 25.0,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(250.0)
            )
        }

        val scheduler = SwitchProgramScheduler(
            SwitchScheduleConfig(
                windowCount = 1,
                maxSwitchPointsPerDay = 2,
                targetOperationHoursPerDay = 6.0,
                dailyBudgetEuro = 2.00,
                estimatedPowerKw = 2.0
            )
        )

        val plan = scheduler.buildDailySwitchSchedule(date, slots)
        assertNotNull(plan)
        assertEquals(240, plan!!.plannedOperationMinutes)
        assertEquals(120, plan.budgetCutMinutes)
        assertEquals(2.00, plan.estimatedDailyCostEuro, 1e-6)
        assertEquals(1, plan.sharedWindows.size)
        assertEquals(2, plan.heatingSwitchPoints.size)
        assertEquals(2, plan.dhwSwitchPoints.size)
    }

    @Test
    fun `detectOnAndOffSetpoints preserves low as ON when off is present on DHW`() {
        val scheduler = SwitchProgramScheduler()
        val dhwPoints = listOf(
            SwitchPoint("Mo", "low", 720),
            SwitchPoint("Mo", "off", 900)
        )
        assertEquals("low" to "off", scheduler.detectOnAndOffSetpoints(dhwPoints, "low", "off"))

        val hcPoints = listOf(
            SwitchPoint("Mo", "comfort2", 690),
            SwitchPoint("Mo", "eco", 1050)
        )
        assertEquals("comfort2" to "eco", scheduler.detectOnAndOffSetpoints(hcPoints, "comfort2", "eco"))
    }

    @Test
    fun `SwitchProgramScheduler places explicit OFF switchpoint at 23_45 so next day never inherits ON state`() {
        val date = LocalDate.of(2026, 10, 22)
        val dayStartEpoch = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.0)

        // Make evening hours (17:00-24:00) the cheapest block
        val slots = (0 until 24).map { hour ->
            val eurMwh = if (hour in 17..23) -30.0 else 120.0
            SpotPriceSlot(
                startEpochSeconds = dayStartEpoch + hour * 3600L,
                endEpochSeconds = dayStartEpoch + (hour + 1) * 3600L,
                spotEurPerMwh = eurMwh,
                spotNetCtPerKwh = eurMwh / 10.0,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(eurMwh)
            )
        }

        val scheduler = SwitchProgramScheduler(
            SwitchScheduleConfig(
                windowCount = 1,
                maxSwitchPointsPerDay = 2,
                targetOperationHoursPerDay = 6.0
            )
        )

        val plan = scheduler.buildDailySwitchSchedule(date, slots)
        assertNotNull(plan)
        assertEquals(1, plan!!.sharedWindows.size)
        assertEquals(1020, plan.sharedWindows[0].startMinutes) // 17:00
        assertEquals(1380, plan.sharedWindows[0].endMinutes)   // 23:00
        assertEquals(360, plan.plannedOperationMinutes)
        assertEquals(2, plan.heatingSwitchPoints.size)
        assertEquals(1020, plan.heatingSwitchPoints[0].time)
        assertEquals("comfort2", plan.heatingSwitchPoints[0].setpoint)
        assertEquals(1380, plan.heatingSwitchPoints[1].time)
        assertEquals("eco", plan.heatingSwitchPoints[1].setpoint)
    }

    @Test
    fun `hasCompleteDayPrices detects when tomorrow Day-Ahead prices are published between 12_00 and 15_00`() {
        val today = LocalDate.of(2026, 10, 22)
        val tomorrow = today.plusDays(1)
        val todayStart = today.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tomorrowStart = tomorrow.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond

        val scheduler = SwitchProgramScheduler()

        val onlyTodaySlots = (0 until 24).map { h ->
            SpotPriceSlot(todayStart + h * 3600L, todayStart + (h + 1) * 3600L, 80.0, 8.0, 27.5)
        }
        assertTrue(scheduler.hasCompleteDayPrices(today, onlyTodaySlots))
        assertFalse(scheduler.hasCompleteDayPrices(tomorrow, onlyTodaySlots))

        val bothDaysSlots = onlyTodaySlots + (0 until 24).map { h ->
            SpotPriceSlot(tomorrowStart + h * 3600L, tomorrowStart + (h + 1) * 3600L, 60.0, 6.0, 25.1)
        }
        assertTrue(scheduler.hasCompleteDayPrices(tomorrow, bothDaysSlots))
    }

    @Test
    fun `SwitchProgramScheduler expands window into contiguous zero or negative price slots`() {
        val date = LocalDate.of(2026, 10, 25)
        val dayStartEpoch = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.0)

        // Simulating today: 0.0 EUR/MWh from 06:00 to 16:00 (10 hours), then expensive 80 EUR/MWh at 16:00-20:00
        val slots = (0 until 24).map { hour ->
            val eurMwh = if (hour in 6..15) 0.0 else if (hour in 16..20) 80.0 else 30.0
            SpotPriceSlot(
                startEpochSeconds = dayStartEpoch + hour * 3600L,
                endEpochSeconds = dayStartEpoch + (hour + 1) * 3600L,
                spotEurPerMwh = eurMwh,
                spotNetCtPerKwh = eurMwh / 10.0,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(eurMwh)
            )
        }

        // Even though targetOperationHours is configured for 6 hours:
        val scheduler = SwitchProgramScheduler(
            SwitchScheduleConfig(
                windowCount = 1,
                maxSwitchPointsPerDay = 2,
                targetOperationHoursPerDay = 6.0,
                zeroPriceExtensionEnabled = true,
                zeroPriceThresholdNetCtPerKwh = 0.5
            )
        )

        val plan = scheduler.buildDailySwitchSchedule(date, slots)
        assertNotNull(plan)
        assertEquals(1, plan!!.sharedWindows.size)
        // Seamlessly absorbs the entire 0-cent block from 06:00 to 16:00 (600 minutes)!
        assertEquals(360, plan.sharedWindows[0].startMinutes) // 06:00
        assertEquals(960, plan.sharedWindows[0].endMinutes)   // 16:00
        assertEquals(600, plan.plannedOperationMinutes)       // 10 hours instead of cutting off at 6 hours!
    }

    @Test
    fun `SwitchProgramScheduler strictly adheres to targetOperationHoursPerDay when zero extension and weather adaptation are disabled`() {
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.50)
        val date = LocalDate.of(2026, 10, 26)
        val dayStartEpoch = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond

        val slots = (0 until 24).map { h: Int ->
            val eurMwh = if (h in 10..18) 0.0 else 120.0
            SpotPriceSlot(
                startEpochSeconds = dayStartEpoch + h * 3600L,
                endEpochSeconds = dayStartEpoch + (h + 1) * 3600L,
                spotEurPerMwh = eurMwh,
                spotNetCtPerKwh = eurMwh / 10.0,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(eurMwh)
            )
        }

        // Target daily runtime = 6.0 hours (static mode: zeroPriceExtension = false, autoWeatherAdaptive = false)
        val scheduler = SwitchProgramScheduler(
            SwitchScheduleConfig(
                windowCount = 1,
                maxSwitchPointsPerDay = 2,
                targetOperationHoursPerDay = 6.0,
                zeroPriceExtensionEnabled = false,
                autoWeatherAdaptiveHoursEnabled = false,
                averageOutdoorTempC = -5.0 // Even if -5°C freezing outside!
            )
        )

        val plan = scheduler.buildDailySwitchSchedule(date, slots)
        assertNotNull(plan)
        assertEquals(1, plan!!.sharedWindows.size)
        // Strictly adheres to exactly 6.0 hours (360 minutes), never distorted by 0-cent prices or weather
        assertEquals(360, plan.plannedOperationMinutes)
        assertEquals(360, plan.sharedWindows[0].durationMinutes)
    }

    @Test
    fun `computeDaySignature generates canonical sorted signature for day switch points`() {
        val scheduler = SwitchProgramScheduler()
        val points = listOf(
            SwitchPoint("Mo", "eco", 1080),
            SwitchPoint("Mo", "comfort2", 600),
            SwitchPoint("Tu", "comfort2", 720)
        )
        val sigMo = scheduler.computeDaySignature(points, "Mo")
        assertEquals("600:comfort2;1080:eco", sigMo)

        val sigTu = scheduler.computeDaySignature(points, "Tu")
        assertEquals("720:comfort2", sigTu)

        val sigWe = scheduler.computeDaySignature(points, "We")
        assertEquals("", sigWe)
    }

    @Test
    fun `AutoScheduleDaemon halts auto-sync and leaves heat pump untouched when manualAdjustmentDetected is active`() = runBlocking {
        val fakeStore = object : ScheduleStateStore {
            var state = ScheduleSyncState(
                lastSyncedTodayDate = "2026-10-25",
                lastAppliedSliderTempC = 21.5,
                manualAdjustmentDetected = true,
                manualAdjustmentHint = "manual adjustment detected, no further change"
            )
            override suspend fun loadState(): ScheduleSyncState = state
            override suspend fun saveState(state: ScheduleSyncState) { this.state = state }
        }

        val fakeTokenStore = object : TokenStore {
            override suspend fun loadTokens(): OAuthTokens? = null
            override suspend fun saveTokens(tokens: OAuthTokens) {}
            override suspend fun clearTokens() {}
            override suspend fun savePendingPkceVerifier(verifier: String) {}
            override suspend fun loadPendingPkceVerifier(): String? = null
        }

        val client = OkHttpClient()
        val auth = SingleKeyAuthManager(client, fakeTokenStore)
        val pointT = PointTApiClient(client, auth)
        val spot = SpotPriceClient(client)

        val daemon = AutoScheduleDaemon(
            spotClient = spot,
            pointTClient = pointT,
            scheduler = SwitchProgramScheduler(),
            stateStore = fakeStore,
            dryRun = true
        )

        val result = daemon.runHourlyCheckCycle(ZonedDateTime.now(SpotPriceClient.BERLIN_ZONE))
        assertFalse(result.pushedToHeatPump)
        assertFalse(result.checkedSpotApi)
        assertTrue(result.logs.any { it.contains("manual adjustment detected, no further change") })
    }

    @Test
    fun `AutoScheduleDaemon does not automatically overwrite today schedule in background once already applied`() = runBlocking {
        val today = LocalDate.now(SpotPriceClient.BERLIN_ZONE).toString()
        val fakeStore = object : ScheduleStateStore {
            var state = ScheduleSyncState(
                lastSyncedTodayDate = today,
                lastAppliedSliderTempC = 21.5,
                appliedScheduleNote = "Calculated schedule applied for $today: Target=21.5°C"
            )
            override suspend fun loadState(): ScheduleSyncState = state
            override suspend fun saveState(state: ScheduleSyncState) { this.state = state }
        }

        val fakeTokenStore = object : TokenStore {
            override suspend fun loadTokens(): OAuthTokens? = null
            override suspend fun saveTokens(tokens: OAuthTokens) {}
            override suspend fun clearTokens() {}
            override suspend fun savePendingPkceVerifier(verifier: String) {}
            override suspend fun loadPendingPkceVerifier(): String? = null
        }

        val client = OkHttpClient()
        val auth = SingleKeyAuthManager(client, fakeTokenStore)
        val pointT = PointTApiClient(client, auth)
        val spot = SpotPriceClient(client)

        // User changed setpoint to 25.5°C:
        val daemon = AutoScheduleDaemon(
            spotClient = spot,
            pointTClient = pointT,
            scheduler = SwitchProgramScheduler(
                SwitchScheduleConfig(temperatureSlider = HeatingTemperatureSlider().withValue(25.5))
            ),
            stateStore = fakeStore,
            dryRun = true
        )

        // Running before afternoon day-ahead release:
        val now = LocalDate.parse(today).atTime(10, 0).atZone(SpotPriceClient.BERLIN_ZONE)
        val result = daemon.runHourlyCheckCycle(now)
        assertFalse(result.pushedToHeatPump)
        assertFalse(result.checkedSpotApi)
        assertTrue(result.logs.any { it.contains("Schedule already applied & noted") })
    }

    @Test
    fun `SpotPriceClient hasCompleteDayPrices correctly detects complete 24h coverage`() {
        val client = SpotPriceClient(OkHttpClient())
        val date = LocalDate.of(2026, 10, 26)
        val dayStart = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond

        val incompleteSlots = (0 until 12).map { h ->
            SpotPriceSlot(dayStart + h * 3600L, dayStart + (h + 1) * 3600L, 50.0, 5.0, 24.0)
        }
        assertFalse(client.hasCompleteDayPrices(date, incompleteSlots))

        val completeSlots = (0 until 24).map { h ->
            SpotPriceSlot(dayStart + h * 3600L, dayStart + (h + 1) * 3600L, 50.0, 5.0, 24.0)
        }
        assertTrue(client.hasCompleteDayPrices(date, completeSlots))
    }

    @Test
    fun `SpotPriceClient parseVattenfallSpotPricesJson parses 15-minute slots and computes gross tariff`() {
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.50)
        val client = SpotPriceClient(OkHttpClient(), tariff)

        val jsonFixture = """
            {
                "StatusCode": "OK",
                "Result": {
                    "DatumVon": "2026-10-26",
                    "DatumBis": "2026-10-26",
                    "Tage": [
                        {
                            "Datum": "2026-10-26",
                            "DurchschnittspreisNetto": 11.657,
                            "PreiseNetto": {
                                "0000": 2.57,
                                "0015": 2.925,
                                "0030": 1.999,
                                "0045": 2.062
                            }
                        }
                    ]
                }
            }
        """.trimIndent()

        val slots = client.parseVattenfallSpotPricesJson(jsonFixture)
        assertEquals(4, slots.size)

        // Slot 0: 00:00 -> 00:15
        val slot0 = slots[0]
        assertEquals(2.57, slot0.spotNetCtPerKwh, 1e-4)
        assertEquals(25.7, slot0.spotEurPerMwh, 1e-4)
        // Gross: 2.57 * 1.19 + 18.50 = 3.0583 + 18.50 = 21.5583 ct/kWh
        val expectedGross0 = 2.57 * 1.19 + 18.50
        assertEquals(expectedGross0, slot0.totalGrossCtPerKwh, 1e-4)
        assertEquals(900L, slot0.endEpochSeconds - slot0.startEpochSeconds)

        // Slot 1: 00:15 -> 00:30
        val slot1 = slots[1]
        assertEquals(2.925, slot1.spotNetCtPerKwh, 1e-4)
        assertEquals(slot0.endEpochSeconds, slot1.startEpochSeconds)
    }

    @Test
    fun `SpotPriceSource fromId resolves IDs correctly`() {
        assertEquals(SpotPriceSource.VATTENFALL, SpotPriceSource.fromId("vattenfall"))
        assertEquals(SpotPriceSource.ENERGY_CHARTS, SpotPriceSource.fromId("energy_charts"))
        assertEquals(SpotPriceSource.AWATTAR, SpotPriceSource.fromId("awattar"))
        assertEquals(null, SpotPriceSource.fromId("unknown_provider"))
    }

    @Test
    fun `SpotPriceClient fetchDayAheadPrices activates fallback when primary source is incomplete`() = runBlocking {
        val today = LocalDate.of(2026, 10, 25)
        val tomorrow = LocalDate.of(2026, 10, 26)
        val todayEpoch = today.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tomorrowEpoch = tomorrow.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond

        // Today slots (24 hours)
        val todaySlots = (0 until 24).map { h ->
            SpotPriceSlot(todayEpoch + h * 3600L, todayEpoch + (h + 1) * 3600L, 10.0, 1.0, 19.69)
        }
        // Tomorrow slots (24 hours)
        val tomorrowSlots = (0 until 24).map { h ->
            SpotPriceSlot(tomorrowEpoch + h * 3600L, tomorrowEpoch + (h + 1) * 3600L, 50.0, 5.0, 24.45)
        }

        // Test client: Energy-Charts only returns today; aWATTar returns both today and tomorrow
        var energyChartsCalled = false
        var awattarCalled = false

        val testClient = object : SpotPriceClient(OkHttpClient()) {
            override fun fetchFromEnergyCharts(startDate: LocalDate, endDate: LocalDate): List<SpotPriceSlot> {
                energyChartsCalled = true
                return todaySlots // Incomplete: missing tomorrow!
            }

            override fun fetchFromAwattar(startDate: LocalDate, endDate: LocalDate): List<SpotPriceSlot> {
                awattarCalled = true
                return todaySlots + tomorrowSlots // Complete!
            }

            override fun fetchFromVattenfall(startDate: LocalDate): List<SpotPriceSlot> {
                error("Should not be called if disabled or lower in cascade")
            }
        }

        // Energy-Charts is Primary, aWATTar is Fallback 1
        val sources = listOf(SpotPriceSource.ENERGY_CHARTS, SpotPriceSource.AWATTAR)
        val result = testClient.fetchDayAheadPrices(today, tomorrow, sources)

        assertTrue("Primary source (Energy-Charts) was queried first", energyChartsCalled)
        assertTrue("Fallback source (aWATTar) was activated when primary was incomplete", awattarCalled)
        assertEquals(48, result.size)
        assertTrue(testClient.hasCompleteDayPrices(today, result))
        assertTrue(testClient.hasCompleteDayPrices(tomorrow, result))
    }

    @Test
    fun `CopThermodynamicModel calculates realistic COP and scales with outdoor temperature`() {
        val model = CopThermodynamicModel(carnotEfficiency = 0.46)

        // At cold winter temp (0°C outdoor, 35°C supply)
        val copWinter = model.calculateCop(outdoorTempC = 0.0, supplyTempC = 35.0)
        // At mild spring temp (15°C outdoor, 28°C supply)
        val copSpring = model.calculateCop(outdoorTempC = 15.0, supplyTempC = 28.0)

        assertTrue("Spring COP ($copSpring) must be substantially higher than Winter COP ($copWinter)", copSpring > copWinter)
        assertTrue("Winter COP should be realistic (~3.0 - 4.5)", copWinter in 3.0..4.5)
        assertTrue("Spring COP should be higher (~5.0 - 6.5)", copSpring in 5.0..6.5)

        // Delivered heat cost: 20 ct/kWh electrical / COP 4.0 = 5.0 ct/kWh_th
        val heatCost = model.computeDeliveredHeatCostCtPerKwh(electricalGrossCtPerKwh = 20.0, cop = 4.0)
        assertEquals(5.0, heatCost, 1e-4)

        // Midday bonus: Peak around 13:00 gives ~1.35x multiplier; 02:00 gives 1.0x
        val middayBonus = model.computeMiddayBonusMultiplier(13)
        val nightBonus = model.computeMiddayBonusMultiplier(2)
        assertEquals(1.35, middayBonus, 1e-2)
        assertEquals(1.0, nightBonus, 1e-2)
    }

    @Test
    fun `BuildingEnergyBalanceModel computes dynamic heating demand and screed buffering`() {
        val model = BuildingEnergyBalanceModel(
            buildingLossCoefficientKwPerK = 0.150, // 150 W/K
            heatPumpNominalThermalPowerKw = 4.5,
            floorScreedThermalCapacityKwhPerK = 5.0,
            maxThermalBufferingK = 1.2
        )

        // Heat loss rate at Tin = 21.5°C, Tout = 5.0°C -> deltaT = 16.5K
        // Loss = 16.5 * 0.150 = 2.475 kW
        val lossKw = model.calculateLossRateKw(21.5, 5.0)
        assertEquals(2.475, lossKw, 1e-3)

        // Over 24h at constant 5°C: 24 * 2.475 = 59.4 kWh
        val temps = List(24) { 5.0 }
        val dailyKwh = model.calculateDailyThermalEnergyNeedKwh(21.5, temps)
        assertEquals(59.4, dailyKwh, 1e-2)

        // Nominal hours at 4.5 kW thermal output: 59.4 / 4.5 = 13.2h
        val nominalHours = model.calculateNominalRequiredHours(dailyKwh)
        assertEquals(13.2, nominalHours, 1e-2)

        // Max buffering: screed capacity 5.0 kWh/K * 1.2K = 6.0 kWh buffer
        // Extra runtime = 6.0 / 4.5 = 1.333h
        val normalHours = model.calculateMaxBufferOperatingHours(nominalHours, hasZeroOrNegativePrices = false)
        val expandedHours = model.calculateMaxBufferOperatingHours(nominalHours, hasZeroOrNegativePrices = true)

        assertEquals(13.2, normalHours, 1e-2)
        assertEquals(13.2 + (6.0 / 4.5), expandedHours, 1e-2)
    }

    @Test
    fun `HolisticScheduleOptimizer expands schedule on 0-cent or negative price day without premature cutoff`() {
        val date = LocalDate.of(2026, 10, 25)
        val dayStartEpoch = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.0)

        // Today scenario: 10:00 to 16:00 (6 hours) has negative spot prices (-20 EUR/MWh = -2 ct/kWh net)
        // Other hours are 150 EUR/MWh (15 ct/kWh net)
        val slots = (0 until 24).map { hour ->
            val eurMwh = if (hour in 10..15) -20.0 else 150.0
            SpotPriceSlot(
                startEpochSeconds = dayStartEpoch + hour * 3600L,
                endEpochSeconds = dayStartEpoch + (hour + 1) * 3600L,
                spotEurPerMwh = eurMwh,
                spotNetCtPerKwh = eurMwh / 10.0,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(eurMwh)
            )
        }

        val optimizer = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                minContinuousRunMinutes = 90,
                zeroPriceThresholdNetCtPerKwh = 0.5
            )
        )

        val plan = optimizer.buildSchedule(date, slots)
        assertNotNull(plan)

        // The schedule should cover the entire 10:00 to 16:00 zero/negative price block
        val window = plan!!.heatingWindows.first()
        assertTrue("Window should start at or before 10:00 (600 min)", window.startMinutes <= 600)
        assertTrue("Window should extend at least until 16:00 (960 min)", window.endMinutes >= 960)
        assertTrue("Duration should be at least 6 hours (360 min)", window.durationMinutes >= 360)
    }

    @Test
    fun `HolisticScheduleOptimizer prioritizes midday Carnot window over colder nighttime window`() {
        val date = LocalDate.of(2026, 10, 25)
        val dayStartEpoch = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond

        // Night (00:00-08:00) has slightly cheaper electricity (19 ct gross) but cold temp (0°C)
        // Midday (11:00-15:00) has slightly higher electricity (21 ct gross) but warm temp (14°C)
        // Rest of day has 30 ct gross
        val slots = (0 until 24).map { hour ->
            val gross = when (hour) {
                in 1..5 -> 19.0 // Cold night: COP ~3.0 -> Heat cost ~6.3 ct
                in 11..14 -> 21.0 // Warm noon: COP ~5.0 -> Heat cost ~4.2 ct (cheaper heat!)
                else -> 30.0
            }
            val net = (gross - 18.0) / 1.19
            SpotPriceSlot(
                startEpochSeconds = dayStartEpoch + hour * 3600L,
                endEpochSeconds = dayStartEpoch + (hour + 1) * 3600L,
                spotEurPerMwh = net * 10.0,
                spotNetCtPerKwh = net,
                totalGrossCtPerKwh = gross
            )
        }

        val weatherForecast = (0 until 24).map { hour ->
            val temp = when (hour) {
                in 0..7 -> 0.0
                in 11..15 -> 14.0
                else -> 6.0
            }
            val hourStr = String.format(java.util.Locale.US, "%02d:00", hour)
            HourlyWeatherForecast(
                dateTime = "2026-10-25T$hourStr",
                outdoorTempC = temp
            )
        }

        val optimizer = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                buildingLossKwPerK = 0.050, // Well-insulated home requiring ~4h heating
                minContinuousRunMinutes = 90
            )
        )

        val plan = optimizer.buildSchedule(date, slots, weatherForecast)
        assertNotNull(plan)

        val window = plan!!.heatingWindows.first()
        // Midday thermodynamic advantage should choose noon window (11:00 - 15:00) over cold night (01:00 - 05:00)
        assertTrue("Window should start around midday (between 10:00 and 13:00, actual startMin=${window.startMinutes})", window.startMinutes in 600..780)
    }

    @Test
    fun `WeatherForecastClient generates synthetic diurnal curve with cold morning and warm afternoon`() {
        val client = WeatherForecastClient(OkHttpClient())
        val date = LocalDate.of(2026, 10, 25)
        val forecast = client.generateSyntheticDiurnalForecast(date, days = 1, baseOutdoorTempC = 8.0, diurnalSwingK = 6.0)

        assertEquals(24, forecast.size)
        val hour6 = forecast[6].outdoorTempC
        val hour14 = forecast[14].outdoorTempC

        assertTrue("Hour 14 ($hour14°C) must be warmer than Hour 6 ($hour6°C)", hour14 > hour6)
        assertEquals(5.0, hour6, 1.0)  // ~ 8 - 3 = 5°C
        assertEquals(11.0, hour14, 1.0) // ~ 8 + 3 = 11°C
    }

    @Test
    fun `WeatherForecastClient parseOpenMeteoJson correctly parses DWD ICON response`() {
        val client = WeatherForecastClient(OkHttpClient())
        val json = """
            {
                "latitude": 52.52,
                "longitude": 13.41,
                "hourly": {
                    "time": ["2026-10-25T00:00", "2026-10-25T01:00", "2026-10-25T12:00"],
                    "temperature_2m": [4.5, 4.2, 12.8],
                    "direct_normal_irradiance": [0.0, 0.0, 450.0],
                    "diffuse_radiation": [0.0, 0.0, 120.0]
                }
            }
        """.trimIndent()

        val parsed = client.parseOpenMeteoJson(json)
        assertEquals(3, parsed.size)
        assertEquals(4.5, parsed[0].outdoorTempC, 1e-3)
        assertEquals(0.0, parsed[0].totalRadiationWm2, 1e-3)

        assertEquals(12.8, parsed[2].outdoorTempC, 1e-3)
        assertEquals(570.0, parsed[2].totalRadiationWm2, 1e-3) // 450 + 120
    }

    @Test
    fun `VattenfallTariffConfig computes exact gross price and base floor from invoice`() {
        val tariff = VattenfallTariffConfig() // Default invoice parameters

        // Base floor at Spot = 0 ct/kWh net: (0 + 21.3446) * 1.19 = 25.40 ct/kWh gross
        val grossAtZero = tariff.computeGrossCtPerKwh(0.0)
        assertEquals(25.400, grossAtZero, 1e-2)
        assertEquals(25.400, tariff.baseFloorGrossCtPerKwh, 1e-2)

        // At user's monthly average spot price of 12.203365 ct/kWh net (122.03365 EUR/MWh)
        // (12.203365 + 21.3446) * 1.19 = 33.547965 * 1.19 = 39.92 ct/kWh gross
        val grossAtAverage = tariff.computeGrossCtPerKwh(122.03365)
        assertEquals(39.922, grossAtAverage, 1e-2)

        // Base monthly fee gross
        assertEquals(13.80, tariff.baseFeeMonthlyGross, 1e-2)
    }

    @Test
    fun `SetbackHeatLossEstimator accurately estimates building heat loss from return temperature cooldown`() {
        val estimator = SetbackHeatLossEstimator(
            floorScreedCapacityKwhPerK = 4.8,
            defaultIndoorTempC = 21.5,
            minDurationHours = 2.0,
            skipInitialTransitionMinutes = 15,
            latitude = 52.5200,
            longitude = 13.4050,
            minHoursAfterSunset = 2.0,
            enforceNocturnalOnly = true
        )

        // Simulate 4 hours of pure night setback at 21:00 UTC (well after sunset + 2h ~17:50 UTC):
        // 16 snapshots (1 every 15 min) from 21:00 to 01:00 UTC
        // Return temp decays from 25.0°C to 23.3°C (rate ~ 0.425 K/h)
        // Outdoor temp is steady at 10.8°C (delta T ~ 10.7 K)
        val startSec = 1792962000L // 2026-10-25 21:00:00 UTC
        val snapshots = (0 until 16).map { i ->
            val tSec = startSec + i * 900L
            val progressH = (i * 15.0) / 60.0
            val retTemp = 25.0 - progressH * 0.425
            HeatPumpTelemetrySnapshot(
                timestampIso = "2026-10-25T${21 + i / 4}:${(i % 4) * 15}:00Z",
                epochSeconds = tSec,
                outdoorTempC = 10.8,
                supplyTempC = retTemp - 0.1, // loop equalized within 0.1K
                returnTempC = retTemp,
                modulationPct = 0.0, // compressor OFF
                setpointTempC = 17.0 // eco / setback setpoint
            )
        }

        val result = estimator.estimateBuildingHeatLoss(snapshots)
        assertNotNull(result)
        // Cooling rate ~ 0.425 K/h
        assertEquals(0.425, result!!.coolingRateKPerHour, 0.05)
        // Discharge = 4.8 * 0.425 = 2.04 kW
        // H_bld = 2.04 kW / 10.7 K = ~190 W/K
        assertTrue("Estimated heat loss should be around ~180-200 W/K (was ${result.estimatedLossWPerK})", result.estimatedLossWPerK in 170..210)
    }

    @Test
    fun `SetbackHeatLossEstimator strictly filters out daytime snapshots and enforces 2h after sunset rule`() {
        // Solar calculator verification for Berlin (Lat 52.52N, Lon 13.405E) on 2026-10-25:
        // Sunset is ~15:52 UTC. Sunset + 2h = 17:52 UTC. Sunrise next morning is ~05:48 UTC.
        val lat = 52.5200
        val lon = 13.4050

        // 1. Daytime 12:00 UTC -> rejected
        assertFalse("12:00 UTC midday must not be considered nocturnal",
            de.breast.telemetry.SolarTimeCalculator.isNocturnal(java.time.Instant.parse("2026-10-25T12:00:00Z"), lat, lon))

        // 2. 16:30 UTC (38 min after sunset, <2h) -> rejected (residual envelope thermal lag)
        assertFalse("16:30 UTC (<2h after sunset) must not be considered nocturnal",
            de.breast.telemetry.SolarTimeCalculator.isNocturnal(java.time.Instant.parse("2026-10-25T16:30:00Z"), lat, lon))

        // 3. 17:30 UTC (1h38m after sunset, <2h) -> rejected
        assertFalse("17:30 UTC (<2h after sunset) must not be considered nocturnal",
            de.breast.telemetry.SolarTimeCalculator.isNocturnal(java.time.Instant.parse("2026-10-25T17:30:00Z"), lat, lon))

        // 4. 18:30 UTC (>2h after sunset, dusk dissipated) -> nocturnal
        assertTrue("18:30 UTC (>2h after sunset) must be nocturnal",
            de.breast.telemetry.SolarTimeCalculator.isNocturnal(java.time.Instant.parse("2026-10-25T18:30:00Z"), lat, lon))

        // 5. 02:00 UTC (deep night) -> nocturnal
        assertTrue("02:00 UTC deep night must be nocturnal",
            de.breast.telemetry.SolarTimeCalculator.isNocturnal(java.time.Instant.parse("2026-10-26T02:00:00Z"), lat, lon))

        // 6. 05:30 UTC (before morning sunrise ~05:48 UTC) -> nocturnal
        assertTrue("05:30 UTC before sunrise must be nocturnal",
            de.breast.telemetry.SolarTimeCalculator.isNocturnal(java.time.Instant.parse("2026-10-26T05:30:00Z"), lat, lon))

        // 7. 06:15 UTC (after sunrise ~05:48 UTC) -> rejected
        assertFalse("06:15 UTC after sunrise must not be considered nocturnal",
            de.breast.telemetry.SolarTimeCalculator.isNocturnal(java.time.Instant.parse("2026-10-26T06:15:00Z"), lat, lon))

        // End-to-end: Midday idle snapshots must be discarded by estimator
        val estimator = SetbackHeatLossEstimator(
            latitude = lat,
            longitude = lon,
            minHoursAfterSunset = 2.0,
            enforceNocturnalOnly = true
        )

        // Midday idle snapshots from 11:00 to 14:00 UTC (3 hours of compressor OFF)
        val middayEpoch = java.time.Instant.parse("2026-10-25T11:00:00Z").epochSecond
        val middaySnapshots = (0 until 12).map { i ->
            HeatPumpTelemetrySnapshot(
                timestampIso = "2026-10-25T${11 + i / 4}:${(i % 4) * 15}:00Z",
                epochSeconds = middayEpoch + i * 900L,
                outdoorTempC = 15.0,
                supplyTempC = 24.0,
                returnTempC = 24.0,
                modulationPct = 0.0,
                setpointTempC = 21.5
            )
        }
        val middayResult = estimator.estimateBuildingHeatLoss(middaySnapshots)
        assertEquals("Midday idle snapshots must be rejected because they are not nocturnal", null, middayResult)
    }

    @Test
    fun `SetbackHeatLossEstimator Model 3 accurately handles both warm screed discharge and prolonged whole-building cooldown`() {
        val estimator = SetbackHeatLossEstimator(
            floorScreedCapacityKwhPerK = 4.8,
            indoorCapacityKwhPerK = 8.5,
            defaultIndoorTempC = 22.0,
            targetSetpointTempC = 22.0,
            minDurationHours = 1.0,
            skipInitialTransitionMinutes = 15,
            latitude = 52.5200,
            longitude = 13.4050,
            minHoursAfterSunset = 2.0,
            enforceNocturnalOnly = true
        )

        // Block A: Prolonged whole-building cooldown (compressor was off all day, water is at 21.5°C <= 22.0°C)
        // Decays slowly from 21.5°C to 20.6°C over 8 hours (0.11 K/h).
        // Under Model 3 (2R2C), participating thermal mass expands to C_screed + C_indoor = 13.3 kWh/K.
        val coldStartSec = 1793040000L // 2026-10-26 20:00:00 UTC (well nocturnal)
        val coldSnapshots = (0 until 16).map { i ->
            val tSec = coldStartSec + i * 1800L // 8 hours
            val retTemp = 21.5 - (i * 0.5) * 0.11
            HeatPumpTelemetrySnapshot(
                timestampIso = "2026-10-26T20:00:00Z",
                epochSeconds = tSec,
                outdoorTempC = 10.0,
                supplyTempC = retTemp - 0.1,
                returnTempC = retTemp,
                modulationPct = 0.0,
                setpointTempC = 17.0 // eco / setback setpoint
            )
        }
        val coldResult = estimator.estimateBuildingHeatLoss(coldSnapshots)
        assertNotNull("Prolonged whole-building cooldown must be accepted and accurately modeled", coldResult)
        assertEquals(0.11, coldResult!!.coolingRateKPerHour, 0.02)
        // Heat loss = 13.3 * 0.11 / (21.5 - 10.0) = 1.463 / 11.5 = ~127 W/K
        assertTrue("Heat loss for whole-building cooldown should be around ~120-145 W/K (was ${coldResult.estimatedLossWPerK})", coldResult.estimatedLossWPerK in 120..145)

        // Block B: Active warm screed discharge (heating finished in afternoon, return water is 24.5°C > 22.0°C)
        // Decays linearly from 24.5°C to 22.9°C over 5 hours (0.32 K/h, R² ~ 1.0)
        val warmStartSec = 1792951434L // 2026-10-25 18:03:54 UTC (well nocturnal)
        val warmSnapshots = (0 until 20).map { i ->
            val tSec = warmStartSec + i * 900L // 5 hours
            val progressH = (i * 15.0) / 60.0
            val retTemp = 24.5 - progressH * 0.32
            HeatPumpTelemetrySnapshot(
                timestampIso = "2026-10-25T18:00:00Z",
                epochSeconds = tSec,
                outdoorTempC = 10.0,
                supplyTempC = retTemp - 0.1,
                returnTempC = retTemp,
                modulationPct = 0.0,
                setpointTempC = 17.0 // eco / setback setpoint
            )
        }
        val warmResult = estimator.estimateBuildingHeatLoss(warmSnapshots)
        assertNotNull("Warm screed discharge must be accepted", warmResult)
        assertEquals(0.32, warmResult!!.coolingRateKPerHour, 0.05)
        // Heat loss = 4.8 * 0.32 / (22.0 - 10.0) = 1.536 / 12.0 = ~128 W/K
        assertTrue("Heat loss should be around ~128 W/K (was ${warmResult.estimatedLossWPerK})", kotlin.math.abs(128 - warmResult.estimatedLossWPerK) <= 15)
    }

    @Test
    fun `HeatingCurveAnalyzer integrates SetbackHeatLossEstimator to report clean nocturnal cooling rate without daytime distortion`() {
        val analyzer = HeatingCurveAnalyzer()
        val baseSec = 1792951434L // 2026-10-25 18:03:54 UTC

        // 5 valid heating points across different outdoor temperatures to fit curve
        val heatingPoints = listOf(
            HeatPumpTelemetrySnapshot("2026-10-25T14:00:00Z", baseSec - 14400L, outdoorTempC = 15.0, supplyTempC = 26.25, returnTempC = 22.5, modulationPct = 40.0, demand = "ch", chStatus = "on", setpointTempC = 22.0),
            HeatPumpTelemetrySnapshot("2026-10-25T14:30:00Z", baseSec - 12600L, outdoorTempC = 10.0, supplyTempC = 28.50, returnTempC = 24.5, modulationPct = 40.0, demand = "ch", chStatus = "on", setpointTempC = 22.0),
            HeatPumpTelemetrySnapshot("2026-10-25T15:00:00Z", baseSec - 10800L, outdoorTempC = 5.0, supplyTempC = 30.75, returnTempC = 26.5, modulationPct = 40.0, demand = "ch", chStatus = "on", setpointTempC = 22.0),
            HeatPumpTelemetrySnapshot("2026-10-25T15:30:00Z", baseSec - 9000L, outdoorTempC = 0.0, supplyTempC = 33.00, returnTempC = 28.5, modulationPct = 40.0, demand = "ch", chStatus = "on", setpointTempC = 22.0),
            HeatPumpTelemetrySnapshot("2026-10-25T16:00:00Z", baseSec - 7200L, outdoorTempC = -5.0, supplyTempC = 35.25, returnTempC = 30.5, modulationPct = 40.0, demand = "ch", chStatus = "on", setpointTempC = 22.0)
        )

        // Nocturnal setback period starting 2h after sunset with warm screed decaying at 0.32 K/h
        val nocturnalPoints = (0 until 12).map { i ->
            val tSec = baseSec + i * 900L // 3 hours
            val progressH = (i * 15.0) / 60.0
            val retTemp = 24.5 - progressH * 0.32
            HeatPumpTelemetrySnapshot(
                timestampIso = "2026-10-25T18:${i * 15}:00Z",
                epochSeconds = tSec,
                outdoorTempC = 10.0,
                supplyTempC = retTemp - 0.1,
                returnTempC = retTemp,
                modulationPct = 0.0,
                setpointTempC = 17.0 // eco / setback setpoint
            )
        }

        val result = analyzer.analyzeHeatingCurve(
            snapshots = heatingPoints + nocturnalPoints,
            targetSetpointTempC = 22.0,
            latitude = 52.5200,
            longitude = 13.4050
        )
        assertNotNull(result)
        assertNotNull("Nocturnal hourly cooling rate must be estimated", result!!.hourlyCoolingRateC)
        assertEquals(0.32, result.hourlyCoolingRateC!!, 0.05)
    }

    @Test
    fun `HolisticScheduleOptimizer respects OptimizationPreference and balances parabolic budget`() {
        val date = LocalDate.of(2026, 10, 25)
        val dayStartEpoch = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig()

        // 24 hours of spot prices: 11:00-15:00 has cheap prices (0 ct net = 25.4 ct gross)
        // Evening 17:00-21:00 has expensive peak (15 ct net = 43.25 ct gross)
        val slots = (0 until 24).map { hour ->
            val net = if (hour in 11..14) 0.0 else 15.0
            SpotPriceSlot(
                startEpochSeconds = dayStartEpoch + hour * 3600L,
                endEpochSeconds = dayStartEpoch + (hour + 1) * 3600L,
                spotEurPerMwh = net * 10.0,
                spotNetCtPerKwh = net,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(net * 10.0)
            )
        }

        val weatherForecast = (0 until 24).map { hour ->
            val temp = if (hour in 11..15) 14.0 else 6.0
            HourlyWeatherForecast(
                dateTime = String.format(java.util.Locale.US, "2026-10-25T%02d:00", hour),
                outdoorTempC = temp
            )
        }

        // 1. Comfort Priority optimizer
        val comfortOpt = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                preference = OptimizationPreference.COMFORT
            )
        )
        val planComfort = comfortOpt.buildSchedule(date, slots, weatherForecast)
        assertNotNull(planComfort)
        val comfWin = planComfort!!.heatingWindows.first()
        // Screed phase delay radiates into evening: window starts around midday
        assertTrue("Comfort window duration must be robust (durationMin=${comfWin.durationMinutes})", comfWin.durationMinutes >= 240)

        // 2. Budget Priority optimizer
        val budgetOpt = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                preference = OptimizationPreference.BUDGET
            )
        )
        val planBudget = budgetOpt.buildSchedule(date, slots, weatherForecast)
        assertNotNull(planBudget)
        val budWin = planBudget!!.heatingWindows.first()
        // Window should capture the cheap 11:00-15:00 period (starts 09:00 - 12:00)
        assertTrue("Budget window should start around cheap period (startMin=${budWin.startMinutes})", budWin.startMinutes in 540..720)
    }

    @Test
    fun `test translation of holistic plan into discrete Bosch switch points and daemon force push`() = runBlocking {
        val date = LocalDate.of(2026, 10, 26) // Monday
        val tariff = VattenfallTariffConfig()
        val berlinZone = SpotPriceClient.BERLIN_ZONE
        val dayStartEpoch = date.atStartOfDay(berlinZone).toInstant().epochSecond

        val slots = (0 until 24).map { hour ->
            val net = if (hour in 11..15) 1.0 else 12.0
            SpotPriceSlot(
                startEpochSeconds = dayStartEpoch + hour * 3600L,
                endEpochSeconds = dayStartEpoch + (hour + 1) * 3600L,
                spotEurPerMwh = net * 10.0,
                spotNetCtPerKwh = net,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(net * 10.0)
            )
        }

        val weatherForecast = (0 until 24).map { hour ->
            HourlyWeatherForecast(
                dateTime = String.format(java.util.Locale.US, "2026-10-26T%02d:00", hour),
                outdoorTempC = if (hour in 11..16) 13.0 else 7.0
            )
        }

        val holisticConfig = HolisticOptimizationConfig(
            targetHeatingTempC = 22.0,
            buildingLossKwPerK = 0.174,
            preference = OptimizationPreference.COMFORT
        )

        val scheduler = SwitchProgramScheduler(
            SwitchScheduleConfig(temperatureSlider = HeatingTemperatureSlider(currentValueC = 22.0))
        )
        val plan = scheduler.buildDailySwitchSchedule(date, slots, weatherForecast, holisticConfig)
        assertNotNull(plan)

        // 1. Verify translation to discrete Bosch switch points
        val hcPoints = plan!!.heatingSwitchPoints
        assertTrue("Must generate at least 2 switch points (ON and OFF)", hcPoints.size >= 2)
        assertEquals("Day code must be Mo", "Mo", hcPoints.first().dayOfWeek)
        assertEquals("First switchpoint must turn on comfort2", "comfort2", hcPoints.first().setpoint)
        assertEquals("Second switchpoint must turn setback eco", "eco", hcPoints[1].setpoint)
        assertTrue("Switch points must align to 15-minute raster", hcPoints.all { it.time % 15 == 0 })
        assertTrue("Switch points must not exceed 23:45 cutoff", hcPoints.all { it.time <= 1425 })

        // 2. Verify dry-run sync translation
        val client = OkHttpClient()
        val fakeTokenStore = object : TokenStore {
            override suspend fun loadTokens(): OAuthTokens? = null
            override suspend fun saveTokens(tokens: OAuthTokens) {}
            override suspend fun clearTokens() {}
            override suspend fun savePendingPkceVerifier(verifier: String) {}
            override suspend fun loadPendingPkceVerifier(): String? = null
        }
        val auth = SingleKeyAuthManager(client, fakeTokenStore)
        val pointT = PointTApiClient(client, auth)

        val syncResult = scheduler.syncSchedulesToHeatPumpDetailed(
            apiClient = pointT,
            gatewayId = "TEST_GATEWAY",
            plans = listOf(plan),
            dryRun = true
        )
        assertTrue(syncResult.isSuccess)
        assertTrue(syncResult.logs.any { it.contains("Would update /heatingCircuits/hc1/switchPrograms/A") })
        assertTrue(syncResult.logs.any { it.contains("Heating=ON") })
        assertTrue(syncResult.logs.any { it.contains("Heating=OFF") })

        // 3. Verify AutoScheduleDaemon forcePush bypasses idempotency
        val currentSignature = "${scheduler.config.targetHeatingTempC}_${scheduler.config.targetOperationHoursPerDay}_${holisticConfig.preference.id}_${holisticConfig.buildingLossKwPerK}_${holisticConfig.targetDailyRuntimeHours}_${holisticConfig.dailyBudgetEuro}_${scheduler.config.dailyBudgetEuro}"
        val fakeStore = object : ScheduleStateStore {
            var state = ScheduleSyncState(
                lastSyncedTodayDate = "2026-10-25",
                lastSyncedTomorrowDate = "2026-10-26",
                lastAppliedSettingsSignature = currentSignature,
                tomorrowWindowSummary = "Old obsolete schedule"
            )
            override suspend fun loadState(): ScheduleSyncState = state
            override suspend fun saveState(state: ScheduleSyncState) { this.state = state }
        }

        val fakeSpotClient = object : SpotPriceClient(client) {
            override suspend fun fetchDayAheadPrices(
                startDate: LocalDate,
                endDate: LocalDate,
                sources: List<SpotPriceSource>
            ): List<SpotPriceSlot> = slots
        }

        val daemon = AutoScheduleDaemon(
            spotClient = fakeSpotClient,
            pointTClient = pointT,
            scheduler = scheduler,
            stateStore = fakeStore,
            dryRun = true,
            holisticConfig = holisticConfig
        )

        val testNow = ZonedDateTime.of(2026, 10, 25, 15, 0, 0, 0, berlinZone)

        // Without forcePush: skipped as already applied
        val skippedRes = daemon.runHourlyCheckCycle(now = testNow, forcePush = false)
        assertFalse("Without forcePush, should skip already synced tomorrow", skippedRes.pushedToHeatPump)

        // With forcePush: forces recalculation & push of tomorrow's holistic schedule
        val forceRes = daemon.runHourlyCheckCycle(now = testNow, forcePush = true)
        assertTrue("With forcePush, should translate and push schedule", forceRes.pushedToHeatPump)

        val finalState = fakeStore.loadState()
        assertNotNull(finalState.tomorrowWindowSummary)
        assertTrue("Summary must include translated switch points", finalState.tomorrowWindowSummary!!.contains("Translated Switch Points:"))
        assertTrue("Summary must include concrete switch point lines", finalState.tomorrowWindowSummary!!.contains("comfort2 @ 22.0°C"))
    }

    @Test
    fun `HolisticScheduleOptimizer respects targetDailyRuntimeHours slider setting`() {
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.50)
        val date = LocalDate.of(2026, 10, 26)
        val dayStart = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond

        val slots = (0 until 24).map { h: Int ->
            val eurMwh = if (h in 11..15) 10.0 else 90.0
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = eurMwh,
                spotNetCtPerKwh = eurMwh / 10.0,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(eurMwh)
            )
        }

        val weatherForecast = (0 until 24).map { h ->
            HourlyWeatherForecast(
                dateTime = String.format(java.util.Locale.US, "2026-10-26T%02d:00", h),
                outdoorTempC = 10.0
            )
        }

        val optimizerShort = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 21.0,
                targetDailyRuntimeHours = 3.0,
                preference = OptimizationPreference.BUDGET
            )
        )
        val planShort = optimizerShort.buildSchedule(date, slots, weatherForecast)
        assertNotNull(planShort)

        val optimizerLong = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 21.0,
                targetDailyRuntimeHours = 8.0,
                preference = OptimizationPreference.BUDGET
            )
        )
        val planLong = optimizerLong.buildSchedule(date, slots, weatherForecast)
        assertNotNull(planLong)

        // Longer target daily runtime produces a longer planned duration
        assertTrue(
            "Longer target daily runtime (${planLong!!.plannedOperationMinutes}m) should exceed shorter target runtime (${planShort!!.plannedOperationMinutes}m)",
            planLong.plannedOperationMinutes > planShort.plannedOperationMinutes
        )
    }

    @Test
    fun `HolisticScheduleOptimizer strictly obeys hard daily budget limit`() {
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.50)
        val date = LocalDate.of(2026, 10, 26)
        val dayStart = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond

        // Expensive day: 100 EUR/MWh (~30 ct gross), 2.0 kW electrical power draw = ~0.60 EUR/hour
        val slots = (0 until 24).map { h: Int ->
            val eurMwh = 100.0
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = eurMwh,
                spotNetCtPerKwh = eurMwh / 10.0,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(eurMwh)
            )
        }

        val weatherForecast = (0 until 24).map { h ->
            HourlyWeatherForecast(
                dateTime = String.format(java.util.Locale.US, "2026-10-26T%02d:00", h),
                outdoorTempC = 0.0 // cold day requiring ~8-10 hours normally
            )
        }

        // Hard budget cap = 1.50 EUR (can only afford ~2.5 hours at 0.60 EUR/h)
        val budgetCap = 1.50
        val optimizer = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 21.0,
                targetDailyRuntimeHours = 8.0,
                estimatedPowerKw = 2.0,
                dailyBudgetEuro = budgetCap,
                preference = OptimizationPreference.BUDGET
            )
        )
        val plan = optimizer.buildSchedule(date, slots, weatherForecast)
        assertNotNull(plan)
        assertTrue(
            "Planned cost (${plan!!.estimatedDailyCostEuro} EUR) must strictly not exceed hard budget limit ($budgetCap EUR)",
            plan.estimatedDailyCostEuro <= budgetCap + 1e-4
        )
    }

    @Test
    fun `HolisticScheduleOptimizer in Budget Priority adheres to target runtime and does not severely undercut duration`() {
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.50)
        val date = LocalDate.of(2026, 10, 26)
        val dayStart = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond

        // Cheap midday hours (11:00-17:00 at 10 EUR/MWh), rest of the day 80 EUR/MWh
        val slots = (0 until 24).map { h: Int ->
            val eurMwh = if (h in 11..16) 10.0 else 80.0
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = eurMwh,
                spotNetCtPerKwh = eurMwh / 10.0,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(eurMwh)
            )
        }

        val weatherForecast = (0 until 24).map { h ->
            HourlyWeatherForecast(
                dateTime = String.format(java.util.Locale.US, "2026-10-26T%02d:00", h),
                outdoorTempC = 8.0
            )
        }

        // Target daily runtime = 6.0 hours (360 minutes) in Budget Priority
        val optimizer = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 21.5,
                targetDailyRuntimeHours = 6.0,
                estimatedPowerKw = 2.0,
                dailyBudgetEuro = null, // No artificial hard cap
                preference = OptimizationPreference.BUDGET
            )
        )
        val plan = optimizer.buildSchedule(date, slots, weatherForecast)
        assertNotNull(plan)
        val plannedMins = plan!!.plannedOperationMinutes
        // Must strictly adhere around 6.0 hours (360 minutes), within +/- 45 minutes tolerance
        assertTrue(
            "Planned duration ($plannedMins min) must adhere to 6.0h target (>= 315 min) and not severely undercut to 1.5h-2h",
            plannedMins >= 315
        )
        assertTrue(
            "Planned duration ($plannedMins min) must not excessively overrun (<= 420 min)",
            plannedMins <= 420
        )
    }

    @Test
    fun `non-holistic scheduling strictly cuts duration to adhere to dailyBudgetEuro`() {
        val date = LocalDate.of(2026, 10, 26)
        val dayStart = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.0, regionalSurchargeGrossCtPerKwh = 0.0)

        // Flat 25.0 ct/kWh gross price
        val slots = (0 until 24).map { h ->
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = 250.0,
                spotNetCtPerKwh = 25.0,
                totalGrossCtPerKwh = 25.0
            )
        }

        // At 2.0 kW and 25.0 ct/kWh, running 1 hour costs 0.50 EUR.
        // If target operation hours = 6.0h (cost = 3.00 EUR),
        // but daily budget is capped at 1.50 EUR:
        val scheduler = SwitchProgramScheduler(
            SwitchScheduleConfig(
                windowCount = 1,
                maxSwitchPointsPerDay = 2,
                targetOperationHoursPerDay = 6.0,
                dailyBudgetEuro = 1.50,
                estimatedPowerKw = 2.0,
                zeroPriceExtensionEnabled = false,
                autoWeatherAdaptiveHoursEnabled = false
            )
        )

        // Non-holistic call: holisticConfig = null
        val plan = scheduler.buildDailySwitchSchedule(date, slots, emptyList(), holisticConfig = null)
        assertNotNull(plan)
        // 1.50 EUR / (2.0 kW * 0.25 EUR/kWh) = 3.0 hours (180 minutes)
        assertEquals(180, plan!!.plannedOperationMinutes)
        assertEquals(180, plan.budgetCutMinutes)
        assertEquals(1.50, plan.estimatedDailyCostEuro, 1e-6)
        assertTrue(plan.estimatedDailyCostEuro <= 1.50 + 1e-6)
    }

    @Test
    fun `HolisticScheduleOptimizer dynamically modulates inverter power based on thermal building demand and COP instead of flat power`() {
        val date = LocalDate.of(2026, 10, 26)
        val dayStart = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.50)

        // Spot prices around 35 ct/kWh gross (8.5 ct/kWh net)
        val slots = (0 until 24).map { h ->
            val net = 8.5
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = net * 10.0,
                spotNetCtPerKwh = net,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(net * 10.0)
            )
        }

        // Mild autumn day at 11.0°C
        val weatherForecast = (0 until 24).map { h ->
            HourlyWeatherForecast(
                dateTime = String.format(java.util.Locale.US, "2026-10-26T%02d:00", h),
                outdoorTempC = 11.0
            )
        }

        // With 5.00 EUR daily budget:
        // Under the old unmodulated flat 2.0 kW model: 6h * 2.0 kW * ~0.35 €/kWh = 4.20–5.20 EUR, which frequently exceeded 5 EUR and got cut short
        // Under dynamic inverter modulation: 6h of heating on an 11°C day requires ~37.8 kWh_th -> ~6.3 kW_th modulation.
        // At COP ~ 5.0, electrical power is only ~1.30 kW, so 6h uses ~7.8 kWh_elec = ~2.20 EUR, well within the 5.00 EUR limit!
        val optimizer = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 21.5,
                targetDailyRuntimeHours = 6.0,
                dailyBudgetEuro = 5.00,
                preference = OptimizationPreference.BUDGET,
                autoPowerModulationEnabled = true
            )
        )

        val plan = optimizer.buildSchedule(date, slots, weatherForecast)
        assertNotNull(plan)
        // Full target duration should be preserved without premature budget cut
        assertTrue("Planned duration should adhere around target 6h (was: ${plan!!.plannedOperationMinutes} min)",
            plan.plannedOperationMinutes in 360..420)
        assertEquals(0, plan.budgetCutMinutes)
        assertTrue("Estimated cost must not exceed 5.00 EUR (was: ${plan.estimatedDailyCostEuro})", plan.estimatedDailyCostEuro <= 5.00)
        assertTrue("Modulated average power must be dynamically calculated between 0.5 kW and 1.6 kW (was: ${plan.estimatedAveragePowerKw})",
            plan.estimatedAveragePowerKw in 0.50..1.6)
        assertTrue("Estimated kWh for 6-7h must be between 2.0 and 11.0 kWh (was: ${plan.estimatedElectricityKwh})",
            plan.estimatedElectricityKwh in 2.0..11.0)
        assertTrue("Estimated modulation percentage must be reasonable (was: ${plan.estimatedModulationPct})",
            plan.estimatedModulationPct in 35.0..80.0)
    }

    @Test
    fun `Real-world telemetry comparison - mild autumn day draws ~2 kWh over 3_5h instead of over-estimating to 7 kWh`() {
        val date = LocalDate.of(2026, 10, 26)
        val dayStart = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.50)

        // Flat 30.0 ct/kWh gross price
        val slots = (0 until 24).map { h ->
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = 50.0,
                spotNetCtPerKwh = 5.0,
                totalGrossCtPerKwh = 30.0
            )
        }

        // Mild 14.5°C autumn day
        val weatherForecast = (0 until 24).map { h ->
            HourlyWeatherForecast(
                dateTime = String.format(java.util.Locale.US, "2026-10-26T%02d:00", h),
                outdoorTempC = 14.5
            )
        }

        // For a well-insulated building (0.10 kW/K loss, e.g. modern KfW55/KfW40 underfloor heating home)
        val optimizer = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 21.0,
                targetDailyRuntimeHours = 3.5,
                buildingLossKwPerK = 0.100, // Modern low-energy construction
                preference = OptimizationPreference.BUDGET,
                autoPowerModulationEnabled = true
            )
        )

        val plan = optimizer.buildSchedule(date, slots, weatherForecast)
        assertNotNull(plan)
        val win = plan!!.sharedWindows.first()

        // In mild weather for an efficient building, heat loss is very low (6.5K * 0.100 = 0.65 kW_th).
        // The Bosch Compress 7400i AW 9 modulates down to ~20-40% modulation.
        // Electrical draw is ~0.45 - 0.70 kW (telemetry verified ~38% modulation).
        // Total electricity consumed over 3.5h is ~1.8 - 2.5 kWh (~0.60 EUR), exactly matching the user's observed 2 kWh!
        assertTrue("Modulated power draw on mild day should be ~0.45-0.75 kW (was: ${win.estimatedAveragePowerKw})",
            win.estimatedAveragePowerKw in 0.40..0.75)
        assertTrue("Total 3.5h electricity consumption should be ~1.4-2.6 kWh (was: ${win.estimatedElectricityKwh})",
            win.estimatedElectricityKwh in 1.4..2.6)
        assertTrue("Cost should be well under 1.00 EUR (was: ${win.estimatedWindowCostEuro})",
            win.estimatedWindowCostEuro < 1.00)
    }

    @Test
    fun `EmpiricalModulationAnalyzer extracts ground-truth regression and predicts inverter power`() {
        val baseEpoch = 1761500000L
        val snapshots = mutableListOf<HeatPumpTelemetrySnapshot>()

        // Run 1: 10 snapshots spaced by 5 minutes at Tout = 10.0°C
        for (i in 0 until 10) {
            val t = baseEpoch + i * 300L
            val mod = if (i < 4) 65.0 else 46.0 // first 15-20 min warmup (65%), then steady 46%
            snapshots.add(
                HeatPumpTelemetrySnapshot(
                    timestampIso = "2026-10-26T10:${i * 5}:00Z",
                    epochSeconds = t,
                    outdoorTempC = 10.0,
                    supplyTempC = 30.0,
                    returnTempC = 25.0,
                    demand = "hc1",
                    chStatus = "on",
                    modulationPct = mod
                )
            )
        }

        // Run 2: 2 hours later, 10 snapshots spaced by 5 minutes at Tout = 12.0°C
        val run2Epoch = baseEpoch + 7200L
        for (i in 0 until 10) {
            val t = run2Epoch + i * 300L
            val mod = if (i < 4) 50.0 else 31.0 // warmup 50%, then steady 31%
            snapshots.add(
                HeatPumpTelemetrySnapshot(
                    timestampIso = "2026-10-26T12:${i * 5}:00Z",
                    epochSeconds = t,
                    outdoorTempC = 12.0,
                    supplyTempC = 29.0,
                    returnTempC = 24.5,
                    demand = "hc1",
                    chStatus = "on",
                    modulationPct = mod
                )
            )
        }

        val analyzer = EmpiricalModulationAnalyzer(warmupThresholdMinutes = 20.0, minHeatingSamples = 5)
        val profile = analyzer.analyzeModulationProfile(snapshots)

        assertNotNull(profile)
        assertEquals(2, profile!!.detectedRunsCount)
        assertTrue("Steady state samples should be extracted (was: ${profile.steadyStateSamples})", profile.steadyStateSamples >= 10)
        assertTrue("Modulation at 10C should be around 46% (was: ${profile.modulationAt10C})", profile.modulationAt10C in 42.0..50.0)
        assertTrue("Slope should be around 5.0 to 10.0 %/K (was: ${profile.modulationSlopePerK})", profile.modulationSlopePerK in 5.0..10.0)

        // Predictions
        val mod10 = profile.predictModulationPct(10.0)
        val mod12 = profile.predictModulationPct(12.0)
        assertTrue("Modulation at 10C should be higher than at 12C", mod10 > mod12)

        // Power prediction: at 12°C should be ~0.45-0.75 kW
        val power12 = profile.predictElectricalPowerKw(12.0)
        assertTrue("Power at 12C should be around ~0.45-0.75 kW (was: $power12)", power12 in 0.45..0.75)

        // Warmup overhead factor
        assertTrue("Warmup overhead factor should be >= 1.0 (was: ${profile.warmupModulationOverheadFactor})", profile.warmupModulationOverheadFactor >= 1.0)
    }

    @Test
    fun `EmpiricalModulationAnalyzer returns null on insufficient data`() {
        val analyzer = EmpiricalModulationAnalyzer(minHeatingSamples = 5)
        assertEquals(null, analyzer.analyzeModulationProfile(emptyList()))

        val fewSnapshots = listOf(
            HeatPumpTelemetrySnapshot(
                timestampIso = "2026-10-26T10:00:00Z",
                epochSeconds = 1761500000L,
                outdoorTempC = 10.0,
                supplyTempC = 30.0,
                returnTempC = 25.0,
                demand = "hc1",
                chStatus = "on",
                modulationPct = 40.0
            )
        )
        assertEquals(null, analyzer.analyzeModulationProfile(fewSnapshots))
    }

    @Test
    fun `EmpiricalModulationAnalyzer ignores tainted snapshots with mismatched target setpoint`() {
        val baseEpoch = 1761500000L
        val snapshots = mutableListOf<HeatPumpTelemetrySnapshot>()

        // 10 normal snapshots at 21.5°C setpoint, Tout = 12.0°C, modulation = 31%
        for (i in 0 until 10) {
            snapshots.add(
                HeatPumpTelemetrySnapshot(
                    timestampIso = "2026-10-26T10:${i * 5}:00Z",
                    epochSeconds = baseEpoch + i * 300L,
                    outdoorTempC = 12.0,
                    supplyTempC = 29.0,
                    returnTempC = 24.5,
                    setpointTempC = 21.5,
                    demand = "hc1",
                    chStatus = "on",
                    modulationPct = 31.0
                )
            )
        }

        // 6 tainted snapshots at 25.5°C setpoint, Tout = 12.0°C, modulation = 55%
        for (i in 0 until 6) {
            snapshots.add(
                HeatPumpTelemetrySnapshot(
                    timestampIso = "2026-10-26T14:${i * 5}:00Z",
                    epochSeconds = baseEpoch + 14400L + i * 300L,
                    outdoorTempC = 12.0,
                    supplyTempC = 34.0,
                    returnTempC = 27.0,
                    setpointTempC = 25.5,
                    demand = "hc1",
                    chStatus = "on",
                    modulationPct = 55.0
                )
            )
        }

        val analyzer = EmpiricalModulationAnalyzer(warmupThresholdMinutes = 0.0, minHeatingSamples = 5)

        // 1. When analyzing specifically for 21.5°C target:
        val profile21 = analyzer.analyzeModulationProfile(snapshots, targetSetpointTempC = 21.5)
        assertNotNull(profile21)
        assertEquals(21.5, profile21!!.matchedSetpointTempC)
        assertTrue("Modulation for 21.5C target should be ~31% (was: ${profile21.avgSteadyModulationPct})",
            profile21.avgSteadyModulationPct in 30.0..32.0)

        // 2. When analyzing with null target (auto-mode detection):
        val profileAuto = analyzer.analyzeModulationProfile(snapshots, targetSetpointTempC = null)
        assertNotNull(profileAuto)
        assertEquals(21.5, profileAuto!!.matchedSetpointTempC)
        assertTrue("Auto-detected modulation should reject 25.5C outlier and match ~31% (was: ${profileAuto.avgSteadyModulationPct})",
            profileAuto.avgSteadyModulationPct in 30.0..32.0)
    }

    @Test
    fun `HolisticScheduleOptimizer uses empirical ground-truth modulation to accurately estimate runtime electricity`() {
        val date = LocalDate.of(2026, 10, 26)
        val dayStart = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.50)

        val slots = (0 until 24).map { h ->
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = 40.0,
                spotNetCtPerKwh = 4.0,
                totalGrossCtPerKwh = 28.0
            )
        }

        val weatherForecast = (0 until 24).map { h ->
            HourlyWeatherForecast(
                dateTime = String.format(java.util.Locale.US, "2026-10-26T%02d:00", h),
                outdoorTempC = 12.0 // 12°C weather
            )
        }

        val optimizer = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 21.0,
                targetDailyRuntimeHours = 3.0,
                preference = OptimizationPreference.BUDGET,
                autoPowerModulationEnabled = true,
                useEmpiricalGroundTruthModulation = true,
                calibratedModulationAt10C = 46.0,
                calibratedModulationSlopePerK = 7.5
            )
        )

        val plan = optimizer.buildSchedule(date, slots, weatherForecast)
        assertNotNull(plan)
        val win = plan!!.sharedWindows.first()

        // At 12°C outdoor temp with empirical modulation:
        // Empirical modulation = 46.0 - 7.5 * 2.0 = 31.0%
        // Thermal output ~ (31.0/100)*9.0 = 2.8 kW
        // Electrical consumption over ~3-4h should be around ~1.3 to 3.2 kWh
        assertTrue("Estimated electricity should match empirical ~1.3 to 3.2 kWh (was: ${win.estimatedElectricityKwh})",
            win.estimatedElectricityKwh in 1.3..3.2)
        assertTrue("Estimated average power should be ~0.45 to 0.85 kW (was: ${win.estimatedAveragePowerKw})",
            win.estimatedAveragePowerKw in 0.45..0.85)
    }

    @Test
    fun `ControlUnitSimulator reproduces Bosch HPC 410 operational logic on 8C day with 00_00-07_15 window`() {
        val simulator = ControlUnitSimulator(
            buildingLossKwPerK = 0.120,
            screedThermalMassKwhPerK = 5.0,
            calibratedModAt10C = 42.0,
            calibratedModSlopePerK = 5.0,
            cutInHysteresisK = 1.2,
            cutOutHysteresisK = 0.5,
            comfortRoomTempC = 21.5,
            setbackRoomTempC = 17.0
        )

        val hourlyTemps = DoubleArray(24) { 8.0 }
        val slotGrossCt = DoubleArray(96) { 28.0 }

        val result = simulator.simulateSchedule(
            comfortStartMinute = 0,
            comfortEndMinute = 435,
            hourlyTemps = hourlyTemps,
            slotGrossCtPerKwh = slotGrossCt,
            rasterMinutes = 15
        )

        // 1. Compressor does NOT start immediately at 00:00 (residual screed heat delays cut-in)
        val slot0 = result.simulatedSlots[0]
        assertFalse("At 00:00 compressor must remain idle due to residual screed temperature", slot0.isCompressorActive)

        // 2. Cycle starts count is at least 1, and compressor active time is significantly less than 7.25h window
        assertTrue("Compressor should cycle at least once (was: ${result.cycleStartsCount})", result.cycleStartsCount >= 1)
        assertTrue("Active compressor time should be between 1.5h and 4.5h (was: ${result.activeCompressorMinutes / 60.0}h)",
            result.activeCompressorMinutes in 90..270)

        // 3. Electrical consumption matches physical reality (~1.5 to 4.5 kWh daily, ~1.5 to 3.8 kWh window, not 8 to 14 kWh!)
        assertTrue("Total electrical consumption should be realistic ~1.5 to 4.5 kWh (was: ${result.totalElectricityKwh})",
            result.totalElectricityKwh in 1.5..4.5)
        assertTrue("Window electrical consumption should be realistic ~1.5 to 3.8 kWh (was: ${result.windowElectricityKwh})",
            result.windowElectricityKwh in 1.5..3.8)
        assertTrue("Total cost should be well under 1.40 EUR (was: ${result.totalCostEuro})",
            result.totalCostEuro < 1.40)
    }

    @Test
    fun `ControlUnitSimulator scales up active run time in freezing 0C weather`() {
        val simulator = ControlUnitSimulator(
            buildingLossKwPerK = 0.150,
            screedThermalMassKwhPerK = 5.0,
            calibratedModAt10C = 42.0,
            calibratedModSlopePerK = 5.0
        )

        val hourlyTempsCold = DoubleArray(24) { 0.0 }
        val slotGrossCt = DoubleArray(96) { 28.0 }

        val resultCold = simulator.simulateSchedule(
            comfortStartMinute = 0,
            comfortEndMinute = 435,
            hourlyTemps = hourlyTempsCold,
            slotGrossCtPerKwh = slotGrossCt,
            rasterMinutes = 15
        )

        val hourlyTempsMild = DoubleArray(24) { 12.0 }
        val resultMild = simulator.simulateSchedule(
            comfortStartMinute = 0,
            comfortEndMinute = 435,
            hourlyTemps = hourlyTempsMild,
            slotGrossCtPerKwh = slotGrossCt,
            rasterMinutes = 15
        )

        assertTrue("Cold 0°C weather must consume more electricity than mild 12°C weather (${resultCold.totalElectricityKwh} vs ${resultMild.totalElectricityKwh})",
            resultCold.totalElectricityKwh > resultMild.totalElectricityKwh)
        assertTrue("Cold 0°C weather active modulation must be higher than mild 12°C (${resultCold.averageModulationPct} vs ${resultMild.averageModulationPct})",
            resultCold.averageModulationPct > resultMild.averageModulationPct)
    }

    @Test
    fun `HolisticScheduleOptimizer preserves target duration and reports zero budget cut when budget is generous`() {
        val date = LocalDate.of(2026, 10, 27)
        val dayStart = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.50)

        // Realistic spot prices around 8.5 ct/kWh net (~35 ct/kWh gross)
        val slots = (0 until 24).map { h ->
            val net = 8.5
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = net * 10.0,
                spotNetCtPerKwh = net,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(net * 10.0)
            )
        }

        // Typical autumn temperatures (8.0°C to 12.0°C)
        val weatherForecast = (0 until 24).map { h ->
            val temp = if (h in 11..16) 12.0 else 8.0
            HourlyWeatherForecast(
                dateTime = String.format(java.util.Locale.US, "2026-10-27T%02d:00", h),
                outdoorTempC = temp
            )
        }

        // User requests 8.0h target daily runtime with 5.00 EUR daily budget in EFFICIENCY mode
        val optimizer = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 21.5,
                targetDailyRuntimeHours = 8.0,
                dailyBudgetEuro = 5.00,
                preference = OptimizationPreference.EFFICIENCY,
                autoPowerModulationEnabled = true,
                useEmpiricalGroundTruthModulation = true
            )
        )

        val plan = optimizer.buildSchedule(date, slots, weatherForecast)
        assertNotNull(plan)
        // In EFFICIENCY mode (minDeltaHours = -0.5), allowable corridor is [7.5h .. maxDelta]
        // Planned duration must be at least 7.5h (450 minutes) and not prematurely cut to 7.0h!
        assertTrue(
            "Planned duration must adhere to target corridor >= 7.5h (was: ${plan!!.plannedOperationMinutes / 60.0}h = ${plan.plannedOperationMinutes} min)",
            plan.plannedOperationMinutes >= 450
        )
        // Crucial bug fix check: budgetCutMinutes must be EXACTLY 0 because 2.xx EUR << 5.00 EUR limit!
        assertEquals(0, plan.budgetCutMinutes)
        assertTrue(
            "Estimated cost must stay well within 5.00 EUR budget (was: ${plan.estimatedDailyCostEuro})",
            plan.estimatedDailyCostEuro <= 5.00
        )
    }

    @Test
    fun `HolisticScheduleOptimizer curtails duration below normal corridor and reports budget cut when budget is strictly binding`() {
        val date = LocalDate.of(2026, 10, 27)
        val dayStart = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.50)

        val slots = (0 until 24).map { h ->
            val net = 8.5
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = net * 10.0,
                spotNetCtPerKwh = net,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(net * 10.0)
            )
        }

        val weatherForecast = (0 until 24).map { h ->
            val temp = if (h in 11..16) 12.0 else 8.0
            HourlyWeatherForecast(
                dateTime = String.format(java.util.Locale.US, "2026-10-27T%02d:00", h),
                outdoorTempC = temp
            )
        }

        // Low budget: 0.65 EUR. A full 7.5h run costs ~1.05 EUR, so the optimizer MUST curtail runtime below 7.5h
        val optimizer = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 21.5,
                targetDailyRuntimeHours = 8.0,
                dailyBudgetEuro = 0.65,
                preference = OptimizationPreference.EFFICIENCY,
                autoPowerModulationEnabled = true,
                useEmpiricalGroundTruthModulation = true
            )
        )

        val plan = optimizer.buildSchedule(date, slots, weatherForecast)
        assertNotNull(plan)
        // Must strictly enforce budget <= 0.65 EUR
        assertTrue(
            "Estimated cost must not exceed 0.65 EUR budget (was: ${plan!!.estimatedDailyCostEuro})",
            plan.estimatedDailyCostEuro <= 0.65 + 1e-6
        )
        // Duration must be curtailed below normal 450 min corridor due to binding budget
        assertTrue(
            "Duration must be cut below normal 450 min corridor due to binding budget (was: ${plan.plannedOperationMinutes} min)",
            plan.plannedOperationMinutes < 450
        )
        // Genuinely reports budget cut minutes
        assertTrue(
            "Budget cut minutes must be positive when budget forces curtailment (was: ${plan.budgetCutMinutes})",
            plan.budgetCutMinutes > 0
        )
    }

    @Test
    fun `HolisticScheduleOptimizer in Budget Priority strictly locks to exact target duration when within budget`() {
        val date = LocalDate.of(2026, 10, 27)
        val dayStart = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.50)

        // Varied spot prices: cheap midday (11:00-16:00 @ 5 ct net), expensive night/morning @ 12 ct net
        val slots = (0 until 24).map { h ->
            val net = if (h in 11..16) 5.0 else 12.0
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = net * 10.0,
                spotNetCtPerKwh = net,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(net * 10.0)
            )
        }

        val weatherForecast = (0 until 24).map { h ->
            HourlyWeatherForecast(
                dateTime = String.format(java.util.Locale.US, "2026-10-27T%02d:00", h),
                outdoorTempC = 10.0
            )
        }

        // User explicitly requests 8.0 hours in Budget Priority with 5.00 EUR budget
        val optimizer = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 21.5,
                targetDailyRuntimeHours = 8.0,
                dailyBudgetEuro = 5.00,
                preference = OptimizationPreference.BUDGET,
                autoPowerModulationEnabled = true,
                useEmpiricalGroundTruthModulation = true
            )
        )

        val plan = optimizer.buildSchedule(date, slots, weatherForecast)
        assertNotNull(plan)
        // In Budget Priority with Delta=0.0h, runtime must strictly equal 8.0 hours (480 minutes)
        assertEquals(480, plan!!.plannedOperationMinutes)
        assertEquals(0, plan.budgetCutMinutes)
        assertTrue(plan.estimatedDailyCostEuro <= 5.00)
    }

    @Test
    fun `HolisticScheduleOptimizer in Budget Priority trims least cost-effective edges via marginal cost when budget is exceeded`() {
        val date = LocalDate.of(2026, 10, 27)
        val dayStart = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.50)

        val slots = (0 until 24).map { h ->
            val net = 8.5
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = net * 10.0,
                spotNetCtPerKwh = net,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(net * 10.0)
            )
        }

        // Cold morning (5.0°C), warm afternoon (12.0°C) -> morning has higher c_heat (lower COP)
        val weatherForecast = (0 until 24).map { h ->
            val temp = if (h in 11..16) 12.0 else 5.0
            HourlyWeatherForecast(
                dateTime = String.format(java.util.Locale.US, "2026-10-27T%02d:00", h),
                outdoorTempC = temp
            )
        }

        // Budget of 0.80 EUR forces trimming from initial 8.0h window
        val optimizer = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 21.5,
                targetDailyRuntimeHours = 8.0,
                dailyBudgetEuro = 0.80,
                preference = OptimizationPreference.BUDGET,
                autoPowerModulationEnabled = true,
                useEmpiricalGroundTruthModulation = true
            )
        )

        val plan = optimizer.buildSchedule(date, slots, weatherForecast)
        assertNotNull(plan)
        // Must strictly meet budget
        assertTrue(plan!!.estimatedDailyCostEuro <= 0.80 + 1e-6)
        // Duration was trimmed
        assertTrue(plan.plannedOperationMinutes < 480)
        assertEquals(480 - plan.plannedOperationMinutes, plan.budgetCutMinutes)
    }

    @Test
    fun `HolisticScheduleOptimizer in Efficiency Priority expands into longer daytime window to maximize bang for buck`() {
        val date = LocalDate.of(2026, 10, 27)
        val dayStart = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.50)

        // Steady spot prices
        val slots = (0 until 24).map { h ->
            val net = 8.0
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = net * 10.0,
                spotNetCtPerKwh = net,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(net * 10.0)
            )
        }

        // Cold night (4°C), peak solar midday (13°C)
        val weatherForecast = (0 until 24).map { h ->
            val temp = if (h in 10..16) 13.0 else 4.0
            HourlyWeatherForecast(
                dateTime = String.format(java.util.Locale.US, "2026-10-27T%02d:00", h),
                outdoorTempC = temp
            )
        }

        // Target 6.0 hours, but generous 5.00 EUR budget in Efficiency Priority
        val optimizer = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 21.5,
                targetDailyRuntimeHours = 6.0,
                dailyBudgetEuro = 5.00,
                preference = OptimizationPreference.EFFICIENCY,
                autoPowerModulationEnabled = true,
                useEmpiricalGroundTruthModulation = true
            )
        )

        val plan = optimizer.buildSchedule(date, slots, weatherForecast)
        assertNotNull(plan)
        // Efficiency Priority actively prefers longer daytime run (>= 6.0h = 360 min) to maximize bang for buck & lower modulation
        assertTrue(
            "Efficiency Priority should expand duration above target 360m (was: ${plan!!.plannedOperationMinutes}m = ${plan.plannedOperationMinutes / 60.0}h)",
            plan.plannedOperationMinutes >= 360
        )
        assertEquals(0, plan.budgetCutMinutes)
        assertTrue(plan.estimatedDailyCostEuro <= 5.00)
    }

    @Test
    fun `OptimizationPreference dynamically harmonizes extra runtime with scheduler quantifier`() {
        // Budget Priority is always locked strictly to 0% extra hours
        for (target in listOf(2.0, 4.0, 6.0, 8.0, 10.0, 12.0, 16.0)) {
            assertEquals(0.0, OptimizationPreference.BUDGET.calculateHarmonizedExtraHours(target, 0.5), 1e-6)
            assertEquals(0.0, OptimizationPreference.BUDGET.calculateHarmonizedExtraHours(target, 0.25), 1e-6)
        }

        // Balanced Priority: +25% expansion harmonized to 0.5h quantifier steps
        assertEquals(1.0, OptimizationPreference.BALANCED.calculateHarmonizedExtraHours(4.0, 0.5), 1e-6)
        assertEquals(1.5, OptimizationPreference.BALANCED.calculateHarmonizedExtraHours(6.0, 0.5), 1e-6)
        assertEquals(2.0, OptimizationPreference.BALANCED.calculateHarmonizedExtraHours(8.0, 0.5), 1e-6)
        assertEquals(2.5, OptimizationPreference.BALANCED.calculateHarmonizedExtraHours(10.0, 0.5), 1e-6)
        assertEquals(3.0, OptimizationPreference.BALANCED.calculateHarmonizedExtraHours(12.0, 0.5), 1e-6)

        // Efficiency Priority: +35% expansion harmonized to 0.5h quantifier steps
        assertEquals(1.5, OptimizationPreference.EFFICIENCY.calculateHarmonizedExtraHours(4.0, 0.5), 1e-6)
        assertEquals(2.0, OptimizationPreference.EFFICIENCY.calculateHarmonizedExtraHours(6.0, 0.5), 1e-6)
        assertEquals(3.0, OptimizationPreference.EFFICIENCY.calculateHarmonizedExtraHours(8.0, 0.5), 1e-6)
        assertEquals(3.5, OptimizationPreference.EFFICIENCY.calculateHarmonizedExtraHours(10.0, 0.5), 1e-6)
        assertEquals(4.0, OptimizationPreference.EFFICIENCY.calculateHarmonizedExtraHours(12.0, 0.5), 1e-6)

        // Comfort Priority: +20% expansion harmonized to 0.5h quantifier steps
        assertEquals(1.0, OptimizationPreference.COMFORT.calculateHarmonizedExtraHours(4.0, 0.5), 1e-6)
        assertEquals(1.0, OptimizationPreference.COMFORT.calculateHarmonizedExtraHours(6.0, 0.5), 1e-6)
        assertEquals(1.5, OptimizationPreference.COMFORT.calculateHarmonizedExtraHours(8.0, 0.5), 1e-6)
        assertEquals(2.0, OptimizationPreference.COMFORT.calculateHarmonizedExtraHours(10.0, 0.5), 1e-6)
    }

    @Test
    fun `HolisticScheduleOptimizer evaluates dynamically harmonized candidate slot corridors`() {
        val date = LocalDate.of(2026, 10, 27)
        val dayStart = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.50)

        val slots = (0 until 24).map { h ->
            val net = 7.0
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = net * 10.0,
                spotNetCtPerKwh = net,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(net * 10.0)
            )
        }

        val weatherForecast = (0 until 24).map { h ->
            HourlyWeatherForecast(
                dateTime = String.format(java.util.Locale.US, "2026-10-27T%02d:00", h),
                outdoorTempC = 12.0
            )
        }

        // Target: 8.0h in Balanced mode (+25% -> +2.0h max corridor allowance)
        val optimizer = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 21.5,
                targetDailyRuntimeHours = 8.0,
                preference = OptimizationPreference.BALANCED,
                durationQuantizerHours = 0.5
            )
        )

        val plan = optimizer.buildSchedule(date, slots, weatherForecast)
        assertNotNull(plan)
        val plannedHours = plan!!.plannedOperationMinutes / 60.0
        // Duration must strictly obey non-negative floor (>= 8.0h) and not exceed 10.0h (8.0h + 2.0h)
        assertTrue("Planned hours $plannedHours must be >= 8.0h floor", plannedHours >= 8.0)
        assertTrue("Planned hours $plannedHours must be <= 10.0h ceiling", plannedHours <= 10.0)
        assertNotNull(plan.physicsBreakdown)
        assertTrue(plan.physicsBreakdown!!.contains("Dynamic Runtime Corridor (Harmonized Quantizer)"))
        assertTrue(plan.physicsBreakdown!!.contains("Scheduler Quantizer Step: 0.50 h (30 min)"))
    }

    @Test
    fun `EmpiricalModulationAnalyzer incorporates 25k historical prior anchor into new telemetry regression`() {
        val baseEpoch = 1761500000L
        val snapshots = mutableListOf<HeatPumpTelemetrySnapshot>()

        // 10 new snapshots at 12°C with raw modulation around 30% (would fit to ~45% at 10°C, slope ~7.5%/K)
        for (i in 0 until 10) {
            snapshots.add(
                HeatPumpTelemetrySnapshot(
                    timestampIso = "2026-10-27T10:${i * 5}:00Z",
                    epochSeconds = baseEpoch + i * 300L,
                    outdoorTempC = 12.0,
                    supplyTempC = 29.0,
                    returnTempC = 24.5,
                    setpointTempC = 21.5,
                    demand = "hc1",
                    chStatus = "on",
                    modulationPct = if (i < 3) 50.0 else 30.0
                )
            )
        }

        val analyzer = EmpiricalModulationAnalyzer(warmupThresholdMinutes = 15.0, minHeatingSamples = 5)

        // Without prior: fits purely to active samples
        val profileWithoutPrior = analyzer.analyzeModulationProfile(snapshots)
        assertNotNull(profileWithoutPrior)
        assertFalse(profileWithoutPrior!!.historicalPriorIncorporated)

        // With 25k historical prior anchor (historical baseline: 42.0% at 10°C, slope 3.5%/K with heavy weight W=100)
        val profileWithPrior = analyzer.analyzeModulationProfile(
            snapshots = snapshots,
            priorModulationAt10C = 42.0,
            priorModulationSlopePerK = 3.5,
            priorWeight = 100.0
        )
        assertNotNull(profileWithPrior)
        assertTrue(profileWithPrior!!.historicalPriorIncorporated)
        assertEquals(100.0, profileWithPrior.historicalPriorWeight, 0.01)

        // The blended modulation at 10°C should be anchored closer to the 42.0% prior than the raw fit
        assertTrue(
            "Blended modulation at 10C should be anchored close to 42% (was: ${profileWithPrior.modulationAt10C})",
            kotlin.math.abs(profileWithPrior.modulationAt10C - 42.0) < kotlin.math.abs(profileWithoutPrior.modulationAt10C - 42.0)
        )
    }

    @Test
    fun `SetbackHeatLossEstimator incorporates 25k historical heat loss baseline into nocturnal blocks`() {
        val baseEpoch = 1761500000L
        // Nocturnal block spanning 3 hours from 22:00 to 01:00 UTC
        val snapshots = (0..36).map { i ->
            val ret = 26.0 - (i / 36.0) * 0.9 // 0.9K drop over 3.0h = 0.30 K/h
            HeatPumpTelemetrySnapshot(
                timestampIso = "2026-10-27T22:00:00Z",
                epochSeconds = baseEpoch + i * 300L,
                outdoorTempC = 10.0,
                supplyTempC = ret,
                returnTempC = ret,
                setpointTempC = 18.0,
                demand = "idle",
                chStatus = "off",
                modulationPct = 0.0
            )
        }

        val estimator = SetbackHeatLossEstimator(
            defaultIndoorTempC = 21.5,
            targetSetpointTempC = 21.5,
            enforceNocturnalOnly = false
        )

        // Without prior
        val resWithout = estimator.estimateBuildingHeatLoss(snapshots)
        assertNotNull(resWithout)
        assertFalse(resWithout!!.historicalPriorIncorporated)

        // With 25k historical baseline: 150 W/K with heavy weight W = 50.0
        val resWithPrior = estimator.estimateBuildingHeatLoss(
            snapshots = snapshots,
            priorHeatLossWPerK = 150,
            priorWeight = 50.0
        )
        assertNotNull(resWithPrior)
        assertTrue(resWithPrior!!.historicalPriorIncorporated)
        assertEquals(50.0, resWithPrior.historicalPriorWeight, 0.01)

        // Weighted loss should be blended towards 150 W/K
        val diffWith = kotlin.math.abs(resWithPrior.weightedLossWPerK!! - 150)
        val diffWithout = kotlin.math.abs((resWithout.weightedLossWPerK ?: resWithout.estimatedLossWPerK) - 150)
        assertTrue("Blended heat loss should be closer to 150 W/K prior", diffWith <= diffWithout)
    }

    @Test
    fun `Verification of User Active Setup - Comfort 22C with 9_25h window produces realistic ~3 kWh electricity`() {
        val simulator = ControlUnitSimulator(
            buildingLossKwPerK = 0.180,
            screedThermalMassKwhPerK = 5.0,
            calibratedModAt10C = 45.97,
            calibratedModSlopePerK = 6.38,
            cutInHysteresisK = 1.2,
            cutOutHysteresisK = 0.5,
            heatingCurveSlope = 0.65,
            comfortRoomTempC = 22.0,
            setbackRoomTempC = 17.0,
            nominalThermalKw = 9.0,
            circulationPumpKw = 0.04,
            parasiticBaselinePowerKw = 0.050
        )

        // 96 slots of 15 min. Mild 11.5°C day, 53.4 ct/kWh gross peak price
        val hourlyTemps = DoubleArray(24) { 11.5 }
        val slotGrossCt = DoubleArray(96) { 53.4 }

        // Scheduled comfort window: 08:30 (510 min) to 17:45 (1065 min) = 9.25 hours (37 slots)
        val dailyEnergyNeedKwh = 18.5 // 13.5 kWh daily loss + 5.0 kWh screed recharge

        val sim = simulator.simulateSchedule(
            comfortStartMinute = 510,
            comfortEndMinute = 1065,
            hourlyTemps = hourlyTemps,
            slotGrossCtPerKwh = slotGrossCt,
            rasterMinutes = 15,
            targetDailyThermalEnergyNeedKwh = dailyEnergyNeedKwh
        )

        println("=== SIMULATION VERIFICATION RESULT ===")
        println("Active Compressor Minutes: ${sim.activeCompressorMinutes} min (${sim.activeCompressorMinutes / 60.0} h)")
        println("Cycle Starts Count: ${sim.cycleStartsCount}")
        println("Average Active Power: ${sim.averageActivePowerKw} kW")
        println("Average Active Modulation: ${sim.averageModulationPct}%")
        println("Window Electricity: ${sim.windowElectricityKwh} kWh")
        println("Window Cost: ${sim.windowCostEuro} EUR")
        println("Total Electricity: ${sim.totalElectricityKwh} kWh")
        println("Total Cost: ${sim.totalCostEuro} EUR")

        // Assert that compressor does NOT run continuously for all 9.25h (555 min)
        assertTrue("Compressor active time should be between 3.5h and 6.5h (was: ${sim.activeCompressorMinutes / 60.0}h)",
            sim.activeCompressorMinutes in 210..390)
        // Assert that active electrical power follows linear 1.84 kW * mod% + parasitic baseline (~0.72 kW at 36.4% mod)
        assertTrue("Active power should be realistic ~0.45 - 0.75 kW (was: ${sim.averageActivePowerKw})",
            sim.averageActivePowerKw in 0.45..0.75)
        // Assert that window electricity is ~2.0 - 4.6 kWh (4.31 kWh at 0.72 kW under 1.84 kW 8A single-phase linear scaling)
        assertTrue("Window electricity should be ~2.0 - 4.6 kWh (was: ${sim.windowElectricityKwh})",
            sim.windowElectricityKwh in 2.0..4.6)
        // Assert that cost is ~1.20 - 2.50 EUR (2.30 EUR at 53.4 ct/kWh peak rate)
        assertTrue("Window cost should be ~1.20 - 2.50 EUR (was: ${sim.windowCostEuro})",
            sim.windowCostEuro in 1.20..2.50)
    }

    private class InMemoryThermalParametersStore(
        override var learnedBuildingLossKwPerK: Double = 0.150,
        override var learnedCoolingRateKPerHour: Double = 0.20,
        override var learnedCycleCount: Int = 0,
        override var lastLearnedTimestampIso: String? = null,
        override val baseBuildingLossKwPerK: Double = 0.150,
        override val sliderTempC: Double = 21.5
    ) : de.breast.telemetry.ThermalParametersStore

    @Test
    fun `AdaptiveThermalObserver continuously learns Hbld and cooling rate from nocturnal telemetry via EMA`() {
        val store = InMemoryThermalParametersStore(
            learnedBuildingLossKwPerK = 0.150,
            learnedCoolingRateKPerHour = 0.20,
            learnedCycleCount = 0
        )
        val observer = de.breast.telemetry.AdaptiveThermalObserver(
            learningRateEma = 0.20,
            minRSquared = 0.65,
            minDurationHours = 1.0,
            latitude = 52.5200,
            longitude = 13.4050
        )

        // Synthesize 5 hours of clean nocturnal setback telemetry (21:00 to 02:00, deep night)
        // 1761516000 is 2026-10-26 21:00:00 UTC (deep night in Berlin)
        val baseEpoch = 1761516000L
        val snapshots = mutableListOf<HeatPumpTelemetrySnapshot>()
        for (i in 0 until 20) {
            val t = baseEpoch + i * 900L // every 15 min
            val hours = i * 0.25
            val retT = 20.8 - (0.16 * hours) // cooling at 0.16 K/h in whole-house coupled setback regime
            snapshots.add(
                HeatPumpTelemetrySnapshot(
                    timestampIso = "2026-10-26T21:${i * 15}:00Z",
                    epochSeconds = t,
                    supplyTempC = retT + 0.2,
                    returnTempC = retT,
                    outdoorTempC = 8.0,
                    setpointTempC = 17.0,
                    modulationPct = 0.0,
                    demand = "off",
                    chStatus = "off"
                )
            )
        }

        val result = observer.performOnlineCalibration(snapshots, store)
        assertNotNull("Calibration result should be non-null for clean nocturnal setback data", result)
        assertTrue("Calibration should flag as updated", result!!.isUpdated)
        assertEquals(1, store.learnedCycleCount)
        assertTrue("R^2 should be very high (was: ${result.rSquared})", result.rSquared > 0.95)

        // Prior Hbld was 0.150. Observed Hbld is ~0.17 - 0.20. With 20% EMA, updated Hbld should shift towards observed:
        assertTrue("Updated Hbld should be between 0.150 and 0.180 (was: ${store.learnedBuildingLossKwPerK})",
            store.learnedBuildingLossKwPerK in 0.150..0.180)
        assertTrue("Updated cooldown rate should be between 0.15 and 0.20 K/h (was: ${store.learnedCoolingRateKPerHour})",
            store.learnedCoolingRateKPerHour in 0.15..0.20)

        // Verify deduplication: re-running with the same data must NOT double-update
        val secondResult = observer.performOnlineCalibration(snapshots, store)
        assertNotNull(secondResult)
        assertFalse("Second run with identical data must not apply duplicate update", secondResult!!.isUpdated)
        assertEquals(1, store.learnedCycleCount)
    }

    private class InMemoryPowerParametersStore(
        override var estimatedPowerKw: Double = 0.70,
        override var learnedPowerCycleCount: Int = 0,
        override var lastLearnedPowerDate: String? = null,
        override val parasiticBaselinePowerKw: Double = 0.05
    ) : PowerParametersStore

    @Test
    fun `AdaptivePowerObserver continuously learns compressor electrical power from recorded energy and modulation via EMA`() {
        val store = InMemoryPowerParametersStore(
            estimatedPowerKw = 0.70,
            learnedPowerCycleCount = 0,
            lastLearnedPowerDate = null
        )
        val observer = AdaptivePowerObserver(learningRateEma = 0.20)

        // Day 1: 5.0h heating, recorded energy = 2.50 kWh (0.50 kW active draw) at 35% average modulation
        val res1 = observer.observeCycle(
            date = "2026-11-06",
            activeHeatingHours = 5.0,
            recordedEnergyKwh = 2.50,
            averageModulationPct = 35.0,
            store = store
        )

        assertNotNull("Observation result should be non-null for valid heating cycle", res1)
        assertTrue("Observation should be flagged as updated", res1!!.isUpdated)
        assertEquals(1, store.learnedPowerCycleCount)
        assertEquals("2026-11-06", store.lastLearnedPowerDate)

        // Previous power was 0.70 kW. Measured draw was 0.50 kW.
        // Under linear modulation scaling (35%/50% = 0.70x), inferred P_ref is ~0.693 kW; 20% EMA nudges down:
        assertTrue("Updated power should nudge down smoothly (was: ${store.estimatedPowerKw})",
            store.estimatedPowerKw in 0.65..0.699)

        // Re-running with same date must deduplicate without double-counting:
        val resDup = observer.observeCycle(
            date = "2026-11-06",
            activeHeatingHours = 5.0,
            recordedEnergyKwh = 2.50,
            averageModulationPct = 35.0,
            store = store
        )
        assertNotNull(resDup)
        assertFalse("Duplicate date must not apply another update", resDup!!.isUpdated)
        assertEquals(1, store.learnedPowerCycleCount)

        // Day 2: 7.0h heating on cold day, recorded energy = 5.60 kWh (0.80 kW draw) at 70% modulation
        val res2 = observer.observeCycle(
            date = "2026-11-07",
            activeHeatingHours = 7.0,
            recordedEnergyKwh = 5.60,
            averageModulationPct = 70.0,
            store = store
        )
        assertNotNull(res2)
        assertTrue("Second day should apply update", res2!!.isUpdated)
        assertEquals(2, store.learnedPowerCycleCount)
        assertEquals("2026-11-07", store.lastLearnedPowerDate)
        assertTrue("Power should adapt smoothly between 0.65 and 0.75 kW (was: ${store.estimatedPowerKw})",
            store.estimatedPowerKw in 0.65..0.75)
    }

    @Test
    fun `AdaptivePowerObserver rejects cycles with insufficient duration or negligible energy`() {
        val store = InMemoryPowerParametersStore(estimatedPowerKw = 0.70)
        val observer = AdaptivePowerObserver(minActiveHours = 0.75, minRecordedEnergyKwh = 0.20)

        // Short 15-minute defrost or transient burst
        val shortCycle = observer.observeCycle(
            date = "2026-11-08",
            activeHeatingHours = 0.25,
            recordedEnergyKwh = 0.15,
            averageModulationPct = 30.0,
            store = store
        )
        assertNull("Short cycles below minActiveHours must be ignored", shortCycle)
        assertEquals(0, store.learnedPowerCycleCount)
        assertEquals(0.70, store.estimatedPowerKw, 1e-6)
    }

    @Test
    fun `BuildingEnergyBalanceModel utilizes live measured screed return temp to sharply calibrate reheat need`() {
        val model = BuildingEnergyBalanceModel(
            buildingLossCoefficientKwPerK = 0.150,
            heatPumpNominalThermalPowerKw = 4.5,
            floorScreedThermalCapacityKwhPerK = 5.0,
            baselineInternalGainsKw = 0.35
        )
        val hourlyTemps = List(24) { 10.0 }

        // Case A: Theoretical projection without live sensor reading
        val projectedNeed = model.calculateDailyThermalEnergyNeedKwh(
            targetRoomTempC = 21.5,
            hourlyOutdoorTempsC = hourlyTemps,
            scheduledComfortHours = 8.0,
            coolingRateKPerHour = 0.20
        )

        // Case B: House retained extra heat; live screed return is warm (e.g. 25.5°C vs 26.0°C target -> only 0.5K deficit)
        val warmScreedNeed = model.calculateDailyThermalEnergyNeedKwh(
            targetRoomTempC = 21.5,
            hourlyOutdoorTempsC = hourlyTemps,
            scheduledComfortHours = 8.0,
            liveStartingReturnTempC = 25.5,
            targetComfortReturnTempC = 26.0
        )

        // Reheat need with warm screed is only 5.0 kWh/K * 0.5 K = 2.5 kWh_th
        // Compared to theoretical projection (~5.6 kWh_th reheat), warm screed requires less total energy
        assertTrue("Warm screed should result in lower thermal energy need ($warmScreedNeed < $projectedNeed)",
            warmScreedNeed < projectedNeed)

        // Case C: House experienced high cooling; live screed return is cold (e.g. 24.0°C vs 26.0°C target -> 2.0K deficit)
        val coldScreedNeed = model.calculateDailyThermalEnergyNeedKwh(
            targetRoomTempC = 21.5,
            hourlyOutdoorTempsC = hourlyTemps,
            scheduledComfortHours = 8.0,
            liveStartingReturnTempC = 24.0,
            targetComfortReturnTempC = 26.0
        )
        assertTrue("Cold screed should dynamically increase thermal energy need ($coldScreedNeed > $warmScreedNeed)",
            coldScreedNeed > warmScreedNeed)
    }

    @Test
    fun `ControlUnitSimulator correctly returns standby parasitic load when compressor modulation is zero`() {
        val sim = ControlUnitSimulator(
            parasiticBaselinePowerKw = 0.050,
            standbyPowerKw = 0.030
        )
        // When modulation is 0.0, power must be the 0.050 kW parasitic baseline, NOT clamped to 0.45 kW active minimum!
        val powerAtZero = sim.predictElectricalPowerKw(modulationPct = 0.0, outdoorTempC = 8.0)
        assertEquals(0.050, powerAtZero, 1e-4)

        // When modulation is active (e.g. 35%), power must scale above 0.45 kW
        val powerAtActive = sim.predictElectricalPowerKw(modulationPct = 35.0, outdoorTempC = 8.0)
        assertTrue("Active power should exceed 0.45 kW minimum (was: $powerAtActive)", powerAtActive >= 0.45)
    }

    @Test
    fun `AdaptiveThermalObserver correctly evaluates timestamp ordering across timezone formats`() {
        val store = InMemoryThermalParametersStore(
            learnedBuildingLossKwPerK = 0.150,
            learnedCoolingRateKPerHour = 0.20,
            learnedCycleCount = 1,
            // Last learned stored in Berlin local offset (+01:00)
            lastLearnedTimestampIso = "2026-10-27T02:00:00+01:00"
        )
        val observer = de.breast.telemetry.AdaptiveThermalObserver(
            learningRateEma = 0.20,
            minRSquared = 0.65,
            minDurationHours = 1.0,
            latitude = 52.5200,
            longitude = 13.4050
        )

        // Synthesize an older block (2026-10-26 21:00:00 UTC = 22:00:00+01:00, which is earlier than 2026-10-27T02:00:00+01:00)
        val baseEpoch = 1761516000L // 2026-10-26T21:00:00Z
        val snapshots = (0 until 20).map { i ->
            val t = baseEpoch + i * 900L
            val hours = i * 0.25
            val retT = 20.8 - (0.16 * hours)
            HeatPumpTelemetrySnapshot(
                timestampIso = "2026-10-26T21:${i * 15}:00Z",
                epochSeconds = t,
                supplyTempC = retT + 0.2,
                returnTempC = retT,
                outdoorTempC = 8.0,
                setpointTempC = 17.0,
                modulationPct = 0.0,
                demand = "off",
                chStatus = "off"
            )
        }

        val result = observer.performOnlineCalibration(snapshots, store)
        assertNotNull(result)
        // Must recognize that 2026-10-26T21:...Z is older than 2026-10-27T02:00:00+01:00 and NOT update
        assertFalse("Older nocturnal block must not update state across timezone string representation", result!!.isUpdated)
        assertEquals(1, store.learnedCycleCount)
    }

    @Test
    fun `HolisticScheduleOptimizer target comfort return is physically consistent with 0_65 heating curve slope`() {
        val date = LocalDate.of(2026, 10, 27)
        val dayStart = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.50)

        val slots = (0 until 24).map { h ->
            val net = 7.0
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = net * 10.0,
                spotNetCtPerKwh = net,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(net * 10.0)
            )
        }

        val weatherForecast = (0 until 24).map { h ->
            HourlyWeatherForecast(
                dateTime = String.format(java.util.Locale.US, "2026-10-27T%02d:00", h),
                outdoorTempC = 8.0
            )
        }

        val optimizer = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 21.5,
                targetDailyRuntimeHours = 8.0,
                preference = OptimizationPreference.BALANCED,
                liveStartingReturnTempC = 24.5
            )
        )

        val plan = optimizer.buildSchedule(date, slots, weatherForecast)
        assertNotNull(plan)
        assertNotNull(plan!!.physicsBreakdown)
        // Target return at 8°C outdoor and 21.5°C room with slope 0.65:
        // Flow = 21.5 + 0.65 * (20 - 8) = 21.5 + 7.8 = 29.3°C; Return = 29.3 - 4.5 = 24.8°C
        assertTrue(
            "Breakdown should report physically consistent target return of ~24.8°C (was: ${plan.physicsBreakdown})",
            plan.physicsBreakdown!!.contains("Target return: 24.8°C")
        )
    }

    @Test
    fun `ElectricityTariffConfig computes gross price matching utility letter contract breakdown`() {
        // Default German tariff: 19% VAT, 21.3446 ct/kWh net working price surcharge (from utility letter)
        val defaultTariff = ElectricityTariffConfig()
        assertEquals(21.3446, defaultTariff.totalNetSurchargeCtPerKwh, 1e-4)
        assertEquals(25.400, defaultTariff.computeGrossCtPerKwh(0.0), 1e-2)
        assertEquals(39.922, defaultTariff.computeGrossCtPerKwh(122.03365), 1e-2)

        // Austrian tariff: 20% VAT
        val austriaTariff = defaultTariff.copy(vatRate = 0.20)
        assertEquals(25.6135, austriaTariff.computeGrossCtPerKwh(0.0), 1e-2)
        // (12.203365 + 21.3446) * 1.20 = 40.2576 ct/kWh
        assertEquals(40.258, austriaTariff.computeGrossCtPerKwh(122.03365), 1e-2)

        // Reduced 7% VAT
        val reducedTariff = defaultTariff.copy(vatRate = 0.07)
        assertEquals(22.839, reducedTariff.computeGrossCtPerKwh(0.0), 1e-2)

        // 0% Tax Exempt
        val exemptTariff = defaultTariff.copy(vatRate = 0.0)
        assertEquals(21.345, exemptTariff.computeGrossCtPerKwh(0.0), 1e-2)
    }

    @Test
    fun `TimeOfUseTimetable accurately classifies night off-peak day peak and weekend full-day off-peak`() {
        val timetable = TimeOfUseTimetable(
            peakPriceGrossCtPerKwh = 38.0,
            offPeakPriceGrossCtPerKwh = 24.0,
            offPeakStartHour = 22,
            offPeakEndHour = 6,
            weekendAllOffPeak = true
        )
        val zone = SpotPriceClient.BERLIN_ZONE

        // Wednesday 14:00 (Weekday Peak)
        val wednesdayDay = java.time.ZonedDateTime.of(2026, 11, 4, 14, 0, 0, 0, zone)
        assertFalse(timetable.isOffPeak(wednesdayDay))
        assertEquals(38.0, timetable.getGrossPrice(wednesdayDay), 1e-3)

        // Wednesday 22:30 (Weekday Off-Peak Night Start)
        val wednesdayNight = java.time.ZonedDateTime.of(2026, 11, 4, 22, 30, 0, 0, zone)
        assertTrue(timetable.isOffPeak(wednesdayNight))
        assertEquals(24.0, timetable.getGrossPrice(wednesdayNight), 1e-3)

        // Thursday 03:00 (Weekday Off-Peak Past Midnight)
        val thursdayEarly = java.time.ZonedDateTime.of(2026, 11, 5, 3, 0, 0, 0, zone)
        assertTrue(timetable.isOffPeak(thursdayEarly))
        assertEquals(24.0, timetable.getGrossPrice(thursdayEarly), 1e-3)

        // Thursday 05:59 (Weekday Off-Peak Before End)
        val thursdayBeforeEnd = java.time.ZonedDateTime.of(2026, 11, 5, 5, 59, 0, 0, zone)
        assertTrue(timetable.isOffPeak(thursdayBeforeEnd))

        // Thursday 06:01 (Weekday Peak After End)
        val thursdayMorning = java.time.ZonedDateTime.of(2026, 11, 5, 6, 1, 0, 0, zone)
        assertFalse(timetable.isOffPeak(thursdayMorning))
        assertEquals(38.0, timetable.getGrossPrice(thursdayMorning), 1e-3)

        // Saturday 12:00 (Weekend All-Day Off-Peak)
        val saturdayNoon = java.time.ZonedDateTime.of(2026, 11, 7, 12, 0, 0, 0, zone)
        assertTrue(timetable.isOffPeak(saturdayNoon))
        assertEquals(24.0, timetable.getGrossPrice(saturdayNoon), 1e-3)

        // Sunday 20:00 (Weekend All-Day Off-Peak)
        val sundayEvening = java.time.ZonedDateTime.of(2026, 11, 8, 20, 0, 0, 0, zone)
        assertTrue(timetable.isOffPeak(sundayEvening))
        assertEquals(24.0, timetable.getGrossPrice(sundayEvening), 1e-3)
    }

    @Test
    fun `ElectricityTariffConfig generateSyntheticSlots generates full 24h slots with exact peak and off-peak pricing`() {
        val date = LocalDate.of(2026, 11, 4) // Wednesday
        val tariff = ElectricityTariffConfig(
            pricingModel = TariffPricingModel.TIME_OF_USE,
            touTimetable = TimeOfUseTimetable(
                peakPriceGrossCtPerKwh = 38.0,
                offPeakPriceGrossCtPerKwh = 24.0,
                offPeakStartHour = 22,
                offPeakEndHour = 6,
                weekendAllOffPeak = true
            )
        )
        val slots = tariff.generateSyntheticSlots(date, date)
        assertEquals(96, slots.size) // 96 x 15-minute intervals = 24 hours

        val client = SpotPriceClient(OkHttpClient(), tariff)
        assertTrue("Synthetic slots must cover full day", client.hasCompleteDayPrices(date, slots))

        // Slot at 02:00 (index 8: 8 * 15m = 2h) must have off-peak rate 24.0 ct/kWh
        assertEquals(24.0, slots[8].totalGrossCtPerKwh, 1e-3)

        // Slot at 12:00 (index 48: 48 * 15m = 12h) must have peak rate 38.0 ct/kWh
        assertEquals(38.0, slots[48].totalGrossCtPerKwh, 1e-3)
    }

    @Test
    fun `HolisticScheduleOptimizer schedules heating cleanly into off-peak window under Time-of-Use pricing`() {
        val date = LocalDate.of(2026, 11, 4) // Wednesday
        val tariff = ElectricityTariffConfig(
            pricingModel = TariffPricingModel.TIME_OF_USE,
            touTimetable = TimeOfUseTimetable(
                peakPriceGrossCtPerKwh = 38.0,
                offPeakPriceGrossCtPerKwh = 24.0,
                offPeakStartHour = 22,
                offPeakEndHour = 6,
                weekendAllOffPeak = true
            )
        )
        val slots = tariff.generateSyntheticSlots(date, date)

        // Uniform mild weather forecast so COP does not overpower price spread
        val weatherForecast = (0 until 24).map { h ->
            HourlyWeatherForecast(
                dateTime = String.format(java.util.Locale.US, "2026-11-04T%02d:00", h),
                outdoorTempC = 7.0
            )
        }

        val optimizer = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 21.5,
                targetDailyRuntimeHours = 6.0,
                preference = OptimizationPreference.BUDGET
            )
        )

        val plan = optimizer.buildSchedule(date, slots, weatherForecast)
        assertNotNull(plan)
        assertEquals(1, plan!!.sharedWindows.size)
        val window = plan.sharedWindows[0]

        // Under 38 ct vs 24 ct pricing with flat weather, the budget optimizer must schedule during off-peak hours (00:00-06:00)
        val startHour = window.startMinutes / 60
        assertTrue(
            "Under TOU pricing, scheduled start ($startHour:00) must be in the off-peak window (00:00 to 06:00 or 22:00 to 24:00)",
            startHour in 0..5 || startHour in 22..23
        )
    }

    @Test
    fun `Price input text parsing supports European comma and standard dot decimals`() {
        fun parseInput(raw: String?): Double? {
            return raw?.trim()?.replace(',', '.')?.toDoubleOrNull()
        }

        // Standard dot notation
        assertEquals(21.3446, parseInput("21.3446")!!, 1e-4)
        assertEquals(13.80, parseInput("13.80")!!, 1e-4)
        assertEquals(19.0, parseInput("19.0")!!, 1e-4)

        // European comma notation (standard on German/Austrian phone keyboards)
        assertEquals(21.3446, parseInput("21,3446")!!, 1e-4)
        assertEquals(13.80, parseInput("13,80")!!, 1e-4)
        assertEquals(19.0, parseInput("19,0")!!, 1e-4)
        assertEquals(38.5, parseInput(" 38,5 ")!!, 1e-4)
        assertEquals(0.0, parseInput("0,0")!!, 1e-4)

        // Invalid or empty input produces null safely
        assertNull(parseInput(""))
        assertNull(parseInput("   "))
        assertNull(parseInput("abc"))
        assertNull(parseInput("21,34,56"))
    }

    @Test
    fun `Price input formatting formats clean decimals without trailing zero clutter`() {
        fun formatPriceValue(value: Double, maxDecimals: Int = 4): String {
            return if (value == value.toLong().toDouble()) {
                String.format(java.util.Locale.US, "%.1f", value)
            } else {
                val s = String.format(java.util.Locale.US, "%.${maxDecimals}f", value)
                s.trimEnd('0').let { if (it.endsWith('.')) "${it}0" else it }
            }
        }

        assertEquals("21.3446", formatPriceValue(21.3446, 4))
        assertEquals("13.8", formatPriceValue(13.80, 2))
        assertEquals("19.0", formatPriceValue(19.0, 2))
        assertEquals("0.0", formatPriceValue(0.0, 2))
        assertEquals("38.0", formatPriceValue(38.0, 2))
        assertEquals("24.5", formatPriceValue(24.50, 2))
        assertEquals("21.345", formatPriceValue(21.3450, 4))
    }

    @Test
    fun `BreastI18n localization provides complete strings across EN, DE, and ZH without blank fields`() {
        for (lang in de.breast.auth.AppLanguage.entries) {
            val strings = de.breast.ui.BreastI18n.get(lang)
            assertNotNull(strings)
            assertTrue("App title must not be blank for $lang", strings.appTitle.isNotBlank())
            assertTrue("Settings title must not be blank for $lang", strings.settingsTitle.isNotBlank())
            assertTrue("Done label must not be blank for $lang", strings.done.isNotBlank())
            assertTrue("Refresh button must not be blank for $lang", strings.refreshTelemetryBtn.isNotBlank())
            assertTrue("Dynamic spot model label must not be blank for $lang", strings.dynamicSpotModel.isNotBlank())
            assertTrue("ToU model label must not be blank for $lang", strings.touModel.isNotBlank())
            assertTrue("Flat rate model label must not be blank for $lang", strings.flatRateModel.isNotBlank())
            assertTrue("Holistic section title must not be blank for $lang", strings.holisticSectionTitle.isNotBlank())
            assertTrue("Sources section title must not be blank for $lang", strings.sourcesSectionTitle.isNotBlank())
            assertTrue("Telemetry recording title must not be blank for $lang", strings.telemetryRecSectionTitle.isNotBlank())
            assertTrue("Audit title must not be blank for $lang", strings.todayPhysicsAuditTitle.isNotBlank())
            assertTrue("Contract formula detail must not be blank for $lang", strings.contractFormulaDetail.isNotBlank())
            assertTrue("ToU summary detail must not be blank for $lang", strings.touSummaryDetail.isNotBlank())
            assertTrue("Flat rate note desc must not be blank for $lang", strings.flatRateNoteDesc.isNotBlank())
            assertTrue("Setback scan message must not be blank for $lang", strings.scanningSetbackMsg.isNotBlank())
            assertTrue("Modulation calibration message must not be blank for $lang", strings.modCalibratedMsg.isNotBlank())
        }

        // Verify language-specific keywords
        val enStrings = de.breast.ui.BreastI18n.get(de.breast.auth.AppLanguage.EN)
        val deStrings = de.breast.ui.BreastI18n.get(de.breast.auth.AppLanguage.DE)
        val zhStrings = de.breast.ui.BreastI18n.get(de.breast.auth.AppLanguage.ZH)

        assertEquals("Settings", enStrings.settingsTitle)
        assertEquals("Einstellungen", deStrings.settingsTitle)
        assertEquals("系统设置", zhStrings.settingsTitle)

        assertEquals("Refresh Telemetry", enStrings.refreshTelemetryBtn)
        assertEquals("Telemetrie aktualisieren", deStrings.refreshTelemetryBtn)
        assertEquals("刷新遥测数据", zhStrings.refreshTelemetryBtn)

        assertEquals("Smart Heat Pump", enStrings.defaultHeatPumpName)
        assertEquals("Smarte Wärmepumpe", deStrings.defaultHeatPumpName)
        assertEquals("智能热泵", zhStrings.defaultHeatPumpName)

        assertEquals("Close", enStrings.close)
        assertEquals("Schließen", deStrings.close)
        assertEquals("关闭", zhStrings.close)

        // Operational demand modes
        assertEquals("Defrost", enStrings.modeDefrost)
        assertEquals("Abtauen", deStrings.modeDefrost)
        assertEquals("除霜", zhStrings.modeDefrost)
        assertEquals("Idle", enStrings.modeIdle)
        assertEquals("Standby", deStrings.modeIdle)
        assertEquals("待机", zhStrings.modeIdle)

        // Telemetry descriptions & keys
        assertEquals(" (+0 K Base)", enStrings.telemetryShiftBase)
        assertEquals(" (+0 K Basis)", deStrings.telemetryShiftBase)
        assertEquals(" (+0 K 基准)", zhStrings.telemetryShiftBase)

        // Cascade Priority
        assertEquals("Priority Cascade:\n", enStrings.cascadePriorityTitle)
        assertEquals("Prioritäts-Kaskade:\n", deStrings.cascadePriorityTitle)
        assertEquals("数据源优先级级联:\n", zhStrings.cascadePriorityTitle)

        // Weather Diagnostics
        assertTrue(deStrings.weatherOfflineMsg.contains("Wetterdienst offline"))
        assertTrue(zhStrings.weatherOfflineMsg.contains("气象接口离线"))

        // Setback & Modulation Analysis
        assertEquals("Heat Loss Rate", enStrings.chipHeatLossRate)
        assertEquals("Wärmeverlustrate", deStrings.chipHeatLossRate)
        assertEquals("散热损耗速率", zhStrings.chipHeatLossRate)

        assertEquals("Baseline Mod", enStrings.chipBaselineMod)
        assertEquals("Basis-Modulation", deStrings.chipBaselineMod)
        assertEquals("基准调制率", zhStrings.chipBaselineMod)
    }

    @Test
    fun `BreastI18n notification localization provides complete localized strings across EN, DE, and ZH`() {
        for (lang in de.breast.auth.AppLanguage.entries) {
            val notif = de.breast.ui.BreastI18n.notificationsFor(lang)
            assertNotNull(notif)
            assertTrue("channelAuthName must not be blank for $lang", notif.channelAuthName.isNotBlank())
            assertTrue("channelAuthDesc must not be blank for $lang", notif.channelAuthDesc.isNotBlank())
            assertTrue("channelSyncName must not be blank for $lang", notif.channelSyncName.isNotBlank())
            assertTrue("channelSyncDesc must not be blank for $lang", notif.channelSyncDesc.isNotBlank())
            assertTrue("channelBgName must not be blank for $lang", notif.channelBgName.isNotBlank())
            assertTrue("channelBgDesc must not be blank for $lang", notif.channelBgDesc.isNotBlank())
            assertTrue("authAlertTitle must not be blank for $lang", notif.authAlertTitle.isNotBlank())
            assertTrue("authAlertTapPrompt must not be blank for $lang", notif.authAlertTapPrompt.isNotBlank())
            assertTrue("syncStatusTitle must not be blank for $lang", notif.syncStatusTitle.isNotBlank())
            assertTrue("syncStatusSummaryFormat must not be blank for $lang", notif.syncStatusSummaryFormat.isNotBlank())
            assertTrue("bgTitleTelemetryAndAuto must not be blank for $lang", notif.bgTitleTelemetryAndAuto.isNotBlank())
            assertTrue("bgContentTelemetryAndAuto must not be blank for $lang", notif.bgContentTelemetryAndAuto.isNotBlank())
            assertTrue("bgBigTextTelemetryAndAuto must not be blank for $lang", notif.bgBigTextTelemetryAndAuto.isNotBlank())
            assertTrue("bgTitleTelemetryOnly must not be blank for $lang", notif.bgTitleTelemetryOnly.isNotBlank())
            assertTrue("bgContentTelemetryOnly must not be blank for $lang", notif.bgContentTelemetryOnly.isNotBlank())
            assertTrue("bgBigTextTelemetryOnly must not be blank for $lang", notif.bgBigTextTelemetryOnly.isNotBlank())
            assertTrue("bgTitleSyncOnly must not be blank for $lang", notif.bgTitleSyncOnly.isNotBlank())
            assertTrue("bgContentSyncOnly must not be blank for $lang", notif.bgContentSyncOnly.isNotBlank())
            assertTrue("bgBigTextSyncOnly must not be blank for $lang", notif.bgBigTextSyncOnly.isNotBlank())
            assertTrue("interval1Min must not be blank for $lang", notif.interval1Min.isNotBlank())
            assertTrue("interval1Hour must not be blank for $lang", notif.interval1Hour.isNotBlank())
            assertTrue("intervalNMinFormat must not be blank for $lang", notif.intervalNMinFormat.isNotBlank())
        }

        val enNotif = de.breast.ui.BreastI18n.notificationsFor(de.breast.auth.AppLanguage.EN)
        val deNotif = de.breast.ui.BreastI18n.notificationsFor(de.breast.auth.AppLanguage.DE)
        val zhNotif = de.breast.ui.BreastI18n.notificationsFor(de.breast.auth.AppLanguage.ZH)

        assertEquals("SingleKey ID Login Alerts", enNotif.channelAuthName)
        assertEquals("SingleKey ID Anmeldehinweise", deNotif.channelAuthName)
        assertEquals("SingleKey ID 登录提醒", zhNotif.channelAuthName)

        assertEquals("Daily Heat Pump Schedule Sync", enNotif.channelSyncName)
        assertEquals("Täglicher Wärmepumpen-Sync", deNotif.channelSyncName)
        assertEquals("每日热泵调度同步", zhNotif.channelSyncName)

        assertEquals("Background Telemetry & Automation Badge", enNotif.channelBgName)
        assertEquals("Hintergrund-Telemetrie & Automatisierungs-Status", deNotif.channelBgName)
        assertEquals("后台遥测与自动化状态常驻通知", zhNotif.channelBgName)

        assertEquals("Bosch SingleKey ID Login Needed", enNotif.authAlertTitle)
        assertEquals("Bosch SingleKey ID Anmeldung erforderlich", deNotif.authAlertTitle)
        assertEquals("需要登录博世 SingleKey ID", zhNotif.authAlertTitle)

        assertEquals("Heat Pump Schedule Updated", enNotif.syncStatusTitle)
        assertEquals("Wärmepumpen-Zeitplan aktualisiert", deNotif.syncStatusTitle)
        assertEquals("热泵运行计划已更新", zhNotif.syncStatusTitle)

        // Test auth error message localization
        val authErr = "No SingleKey ID refresh_token available. Please log in."
        assertEquals("Nicht bei Bosch SingleKey ID angemeldet. Bitte anmelden.", de.breast.ui.BreastI18n.localizeAuthErrorMessage(authErr, de.breast.auth.AppLanguage.DE))
        assertEquals("未登录博世 SingleKey ID，请点击登录。", de.breast.ui.BreastI18n.localizeAuthErrorMessage(authErr, de.breast.auth.AppLanguage.ZH))
        assertEquals(authErr, de.breast.ui.BreastI18n.localizeAuthErrorMessage(authErr, de.breast.auth.AppLanguage.EN))
    }

    @Test
    fun `BreastI18n helper methods dynamically translate physics audit, plan summaries, and curve summaries`() {
        val samplePlan = "02:00 – 06:00 (4.0 h) • Standard Window\nAvg 24.5 ct/kWh gross • Est. 1.85 € win (2.50 € 24h) (5.2 kWh win • 7.1 kWh 24h @ ~35% mod) • Target 21.0 °C\nTranslated Switch Points:\n  ► 02:00  comfort2 @ 21.0°C (HEATING ON)  •  DHW low @ 42°C\n  ► 06:00  setback @ 17.0°C (SETBACK)  •  DHW off"

        val dePlan = de.breast.ui.BreastI18n.localizePlanSummary(samplePlan, de.breast.auth.AppLanguage.DE)
        assertTrue("DE plan must translate Standard Window", dePlan.contains("Standard-Zeitfenster"))
        assertTrue("DE plan must translate Translated Switch Points", dePlan.contains("Schaltpunkte Reglerprogramm:"))
        assertTrue("DE plan must translate HEATING ON", dePlan.contains("(HEIZEN AN)"))
        assertTrue("DE plan must translate SETBACK", dePlan.contains("(ABSENKUNG)"))
        assertTrue("DE plan must translate DHW low", dePlan.contains("Warmwasser 42°C"))
        assertTrue("DE plan must translate DHW off", dePlan.contains("Warmwasser Aus"))

        val zhPlan = de.breast.ui.BreastI18n.localizePlanSummary(samplePlan, de.breast.auth.AppLanguage.ZH)
        assertTrue("ZH plan must translate Standard Window", zhPlan.contains("标准窗口"))
        assertTrue("ZH plan must translate Translated Switch Points", zhPlan.contains("下发至热泵的定时开关点:"))
        assertTrue("ZH plan must translate HEATING ON", zhPlan.contains("(采暖开启)"))
        assertTrue("ZH plan must translate SETBACK", zhPlan.contains("(夜间回落)"))
        assertTrue("ZH plan must translate DHW low", zhPlan.contains("生活热水 42°C"))
        assertTrue("ZH plan must translate DHW off", zhPlan.contains("生活热水 关闭"))

        val sampleAudit = "1. Weather Conditions (DWD ICON Forecast):\n   • 24h Average Outdoor Temp: 5.2°C (Min 2.0°C, Max 8.0°C)\n2. Thermal Demand (2R2C Coupled State-Space):\n   • Building Loss Coeff (Hbld): 0.180 kW/K (Calibrated baseline)\n3. Inverter Modulation & Thermodynamics:\n   • Target Flow Temp: 32.5°C (Carnot Lift: 27.3 K)\n4. Tariff & Cost:\n   • Active Window Operating Cost: 1.85 €\n5. Dynamic Runtime Corridor (Harmonized Quantizer):\n   • Preference Mode: Comfort (+25% expansion allowance)"

        val deAudit = de.breast.ui.BreastI18n.localizePhysicsAudit(sampleAudit, de.breast.auth.AppLanguage.DE)
        assertTrue("DE audit must translate Weather Conditions", deAudit.contains("1. Wetterbedingungen (DWD ICON Vorhersage):"))
        assertTrue("DE audit must translate Thermal Demand", deAudit.contains("2. Wärmebedarf (2R2C gekoppeltes Zustandsraummodell):"))
        assertTrue("DE audit must translate Thermodynamics", deAudit.contains("3. Inverter-Modulation & Thermodynamik:"))
        assertTrue("DE audit must translate Tariff & Cost", deAudit.contains("4. Stromtarif & Kosten:"))
        assertTrue("DE audit must translate Runtime Corridor", deAudit.contains("5. Dynamischer Laufzeitkorridor (Harmonisierter Quantisierer):"))
        assertTrue("DE audit must translate Comfort", deAudit.contains("Komfort"))

        val zhAudit = de.breast.ui.BreastI18n.localizePhysicsAudit(sampleAudit, de.breast.auth.AppLanguage.ZH)
        assertTrue("ZH audit must translate Weather Conditions", zhAudit.contains("1. 气象条件 (德国气象局 DWD ICON 预报):"))
        assertTrue("ZH audit must translate Thermal Demand", zhAudit.contains("2. 需热量解算 (2R2C 状态空间耦合模型):"))
        assertTrue("ZH audit must translate Thermodynamics", zhAudit.contains("3. 变频调制与热力学状态:"))
        assertTrue("ZH audit must translate Tariff & Cost", zhAudit.contains("4. 电价资费与成本明细:"))
        assertTrue("ZH audit must translate Runtime Corridor", zhAudit.contains("5. 动态运行时长走廊 (阶梯量化器):"))
        assertTrue("ZH audit must translate Comfort", zhAudit.contains("舒适优先"))

        val sampleCurve = "Optimal Bosch underfloor curve (Slope 0.45, Flow @0°C: 31.0°C). Very good heat pump efficiency."
        val deCurve = de.breast.ui.BreastI18n.localizeCurveSummary(sampleCurve, de.breast.auth.AppLanguage.DE)
        assertTrue("DE curve summary translated", deCurve.contains("Optimale Bosch Fußboden-Heizkurve"))
        val zhCurve = de.breast.ui.BreastI18n.localizeCurveSummary(sampleCurve, de.breast.auth.AppLanguage.ZH)
        assertTrue("ZH curve summary translated", zhCurve.contains("博世地暖标准最优曲线"))
    }

    @Test
    fun `SettingsAnalysisPresenter buildSetbackUiModel executes cleanly across EN, DE, and ZH without formatting crashes`() {
        val mockResultWithPrior = de.breast.telemetry.SetbackEstimationResult(
            sampleCount = 45,
            durationHours = 3.5,
            coolingRateKPerHour = 0.22,
            avgOutdoorTempC = 2.4,
            avgIndoorTempC = 21.0,
            estimatedLossKwPerK = 0.135,
            estimatedLossWPerK = 135,
            timestampStartIso = "2026-10-28T22:00:00Z",
            timestampEndIso = "2026-10-29T01:30:00Z",
            rSquared = 0.94,
            temperatureDropK = 0.77,
            blockCount = 2,
            weightedLossWPerK = 142,
            effectiveCapacityKwhPerK = 6.4,
            historicalPriorIncorporated = true,
            historicalPriorWeight = 25000.0
        )

        val mockResultWithoutPrior = de.breast.telemetry.SetbackEstimationResult(
            sampleCount = 20,
            durationHours = 2.0,
            coolingRateKPerHour = 0.15,
            avgOutdoorTempC = 5.0,
            avgIndoorTempC = 21.5,
            estimatedLossKwPerK = 0.120,
            estimatedLossWPerK = 120,
            timestampStartIso = "2026-10-28T23:00:00Z",
            timestampEndIso = "2026-10-29T01:00:00Z",
            rSquared = 0.88,
            temperatureDropK = 0.30,
            blockCount = 1,
            weightedLossWPerK = null,
            effectiveCapacityKwhPerK = 5.0,
            historicalPriorIncorporated = false,
            historicalPriorWeight = 0.0
        )

        for (lang in de.breast.auth.AppLanguage.entries) {
            val i18n = de.breast.ui.BreastI18n.get(lang)

            // Test 1: Prior active
            val modelWithPrior = de.breast.ui.SettingsAnalysisPresenter.buildSetbackUiModel(
                result = mockResultWithPrior,
                historicalPriorLoss = 145,
                historicalWeight = 25000.0,
                i18n = i18n
            )
            assertNotNull("Model with prior must not be null for $lang", modelWithPrior)
            assertEquals(142, modelWithPrior!!.chosenLossInt)
            assertTrue("Status text populated", modelWithPrior.statusText.isNotBlank())
            assertEquals(4, modelWithPrior.badges.size)
            assertTrue("Anchor badge present", modelWithPrior.badges.any { it.label == i18n.anchorActiveBadge })
            assertEquals(i18n.chipHeatLossRate, modelWithPrior.chip1.title)
            assertEquals("142 W/K", modelWithPrior.chip1.value)
            assertEquals(5, modelWithPrior.nuanceItems.size)
            assertTrue("Apply button text contains loss", modelWithPrior.applyButtonText.contains("142"))

            // Test 2: Prior inactive
            val modelWithoutPrior = de.breast.ui.SettingsAnalysisPresenter.buildSetbackUiModel(
                result = mockResultWithoutPrior,
                historicalPriorLoss = 145,
                historicalWeight = 0.0,
                i18n = i18n
            )
            assertNotNull("Model without prior must not be null for $lang", modelWithoutPrior)
            assertEquals(120, modelWithoutPrior!!.chosenLossInt)
            assertFalse("Anchor badge absent", modelWithoutPrior.badges.any { it.label == i18n.anchorActiveBadge })
            assertTrue("Apply button text contains loss", modelWithoutPrior.applyButtonText.contains("120"))

            // Test 3: Null result
            val nullModel = de.breast.ui.SettingsAnalysisPresenter.buildSetbackUiModel(
                result = null,
                historicalPriorLoss = 145,
                historicalWeight = 0.0,
                i18n = i18n
            )
            assertNull(nullModel)
        }
    }

    @Test
    fun `SettingsAnalysisPresenter buildModulationUiModel executes cleanly across EN, DE, and ZH without formatting crashes`() {
        val mockProfileWithPrior = de.breast.telemetry.EmpiricalModulationProfile(
            totalHeatingSamples = 520,
            steadyStateSamples = 410,
            detectedRunsCount = 14,
            avgSteadyModulationPct = 38.5,
            avgSteadyOutdoorTempC = 4.2,
            avgSteadyDeltaTC = 4.8,
            inferredSteadyPowerKw = 1.45,
            warmupModulationOverheadFactor = 1.18,
            modulationAt10C = 32.4,
            modulationSlopePerK = 1.65,
            minObservedModulationPct = 28.0,
            maxObservedModulationPct = 72.0,
            evaluationSummary = "Calibrated profile",
            matchedSetpointTempC = 21.5,
            rSquared = 0.93,
            minObservedOutdoorTempC = -2.1,
            maxObservedOutdoorTempC = 11.4,
            avgWarmupModulationPct = 52.0,
            warmupSamplesCount = 42,
            historicalPriorIncorporated = true,
            historicalPriorWeight = 25000.0
        )

        for (lang in de.breast.auth.AppLanguage.entries) {
            val i18n = de.breast.ui.BreastI18n.get(lang)

            // Test 1: Full profile with historical prior
            val model = de.breast.ui.SettingsAnalysisPresenter.buildModulationUiModel(
                profile = mockProfileWithPrior,
                targetTemp = 21.5,
                historicalModAt10C = 30.0,
                historicalWeight = 25000,
                i18n = i18n
            )
            assertNotNull("Modulation model must not be null for $lang", model)
            assertTrue(model!!.statusText.isNotBlank())
            assertEquals(4, model.badges.size)
            assertTrue("Anchor badge present", model.badges.any { it.label == i18n.anchorActiveBadge })
            assertEquals(i18n.chipBaselineMod, model.chip1.title)
            assertEquals("32.4% @ 10°C", model.chip1.value)
            assertEquals(4, model.nuanceItems.size)
            assertTrue("Nuance box title non-blank", model.nuanceTitle.isNotBlank())
            assertTrue("Projections table generated", model.projections.isNotEmpty())
            assertTrue("Apply button text non-blank", model.applyButtonText.contains("32.4"))

            // Test 2: Null profile
            val nullModel = de.breast.ui.SettingsAnalysisPresenter.buildModulationUiModel(
                profile = null,
                targetTemp = 21.5,
                historicalModAt10C = 30.0,
                historicalWeight = 25000,
                i18n = i18n
            )
            assertNull(nullModel)
        }
    }

    @Test
    fun `SettingsAnalysisPresenter buildPowerUiModel executes cleanly across EN, DE, and ZH without formatting crashes`() {
        val mockPowerResult = de.breast.telemetry.PowerObservationResult(
            date = "2026-11-07",
            activeHeatingHours = 6.8,
            recordedEnergyKwh = 4.00,
            averagePowerKw = 0.59,
            averageModulationPct = 78.0,
            inferredReferencePowerKw = 0.45,
            previousEstimatedPowerKw = 0.70,
            updatedEstimatedPowerKw = 0.66,
            cycleCount = 1,
            isUpdated = true,
            logMessage = "Power observation calibrated"
        )

        for (lang in de.breast.auth.AppLanguage.entries) {
            val i18n = de.breast.ui.BreastI18n.get(lang)

            // Test 1: Full result
            val model = de.breast.ui.SettingsAnalysisPresenter.buildPowerUiModel(
                result = mockPowerResult,
                currentPowerKw = 0.70,
                cycleCount = 1,
                lastLearnedDate = "2026-11-07",
                parasiticWatts = 40.0,
                i18n = i18n
            )
            assertNotNull("Power model must not be null for $lang", model)
            assertTrue(model!!.statusText.isNotBlank())
            assertEquals(4, model.badges.size)
            assertTrue("Date badge present", model.badges.any { it.label == "2026-11-07" })
            assertTrue("Energy badge present", model.badges.any { it.label.contains("4.00 kWh") })
            assertEquals(i18n.chipMeasuredPower, model.chip1.title)
            assertEquals("0.59 kW", model.chip1.value)
            assertEquals(i18n.chipAvgModulation, model.chip2.title)
            assertEquals("78.0%", model.chip2.value)
            assertEquals(i18n.chipInferredRef, model.chip3.title)
            assertEquals("0.45 kW", model.chip3.value)
            assertEquals(i18n.chipFilteredPower, model.chip4.title)
            assertEquals("0.66 kW", model.chip4.value)
            assertEquals(4, model.nuanceItems.size)
            assertTrue("Nuance items non-blank", model.nuanceItems.all { it.isNotBlank() })
            assertTrue("Apply button contains 0.66", model.applyButtonText.contains("0.66"))
            assertEquals(0.66, model.calibratedPowerKw, 0.001)

            // Test 2: Null result
            val nullModel = de.breast.ui.SettingsAnalysisPresenter.buildPowerUiModel(
                result = null,
                currentPowerKw = 0.70,
                cycleCount = 1,
                lastLearnedDate = null,
                parasiticWatts = 40.0,
                i18n = i18n
            )
            assertNull(nullModel)
        }
    }

    @Test
    fun `SettingsAnalysisPresenter executeSafeClearDatabase in dev mode safely copies and deletes copy while preserving real database`() {
        val tempDir = java.nio.file.Files.createTempDirectory("breast_test_db").toFile()
        try {
            val originalDb = java.io.File(tempDir, "breast_telemetry.db")
            originalDb.writeText("CRITICAL_USER_TELEMETRY_DATA_SNAPSHOT_12345")
            val cacheDir = java.io.File(tempDir, "cache")
            cacheDir.mkdirs()

            var productionClearCalled = false

            // Action: In Dev Mode (isDevMode = true)
            val result = de.breast.ui.SettingsAnalysisPresenter.executeSafeClearDatabase(
                isDevMode = true,
                originalDbFile = originalDb,
                cacheDir = cacheDir,
                onClearOriginalDb = { productionClearCalled = true }
            )

            // Assertions
            assertTrue("Dev mode reported in result", result.isDevMode)
            assertTrue("Copy was created during verification", result.copyCreated)
            assertTrue("Copy was deleted during cleanup", result.copyDeleted)
            assertTrue("Operation marked successful", result.success)
            assertFalse("Production clear MUST NOT be called in dev mode", productionClearCalled)
            assertTrue("Original database file MUST still exist", originalDb.exists())
            assertEquals(
                "Original database content MUST NOT be modified or cleared",
                "CRITICAL_USER_TELEMETRY_DATA_SNAPSHOT_12345",
                originalDb.readText()
            )

            // Action: In Production Mode (isDevMode = false)
            val prodResult = de.breast.ui.SettingsAnalysisPresenter.executeSafeClearDatabase(
                isDevMode = false,
                originalDbFile = originalDb,
                cacheDir = cacheDir,
                onClearOriginalDb = { productionClearCalled = true; originalDb.delete() }
            )
            assertFalse("Production mode reported", prodResult.isDevMode)
            assertTrue("Production clear was invoked", productionClearCalled)
            assertFalse("Original database was wiped by onClearOriginalDb", originalDb.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `KeystoreSecretStore encrypt and decrypt round trip preserves secret string`() {
        val sampleSecret = "eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9.sensitive_payload_token_98765"
        val encrypted = de.breast.auth.KeystoreSecretStore.encrypt(sampleSecret)

        assertNotNull("Encryption should produce non-null ciphertext", encrypted)
        assertFalse("Ciphertext must not equal plaintext", encrypted == sampleSecret)
        assertFalse("Ciphertext must not contain sensitive token content", encrypted!!.contains("sensitive_payload_token"))

        val decrypted = de.breast.auth.KeystoreSecretStore.decrypt(encrypted)
        assertNotNull("Decryption must succeed", decrypted)
        assertEquals("Decrypted plaintext must match original exactly", sampleSecret, decrypted)
    }

    @Test
    fun `KeystoreSecretStore decrypt handles invalid or corrupted ciphertext safely`() {
        assertNull("Empty string returns null", de.breast.auth.KeystoreSecretStore.decrypt(""))
        assertNull("Truncated bytes return null", de.breast.auth.KeystoreSecretStore.decrypt("AAAA"))
        assertNull("Garbage base64 returns null", de.breast.auth.KeystoreSecretStore.decrypt("bm90X2FfZm9ybWF0dGVkX2NpcGhlcnRleHQ="))
    }

    @Test
    fun `SwitchProgramScheduler isHalfRunTimeReached accurately detects 50 percent threshold and window bounds`() {
        val window = TimeWindow(600, 900) // 10:00 to 15:00, 300 minutes, midpoint = 750 (12:30)

        // Before window
        assertFalse(SwitchProgramScheduler.isHalfRunTimeReached(listOf(window), 480)) // 08:00
        assertFalse(SwitchProgramScheduler.isHalfRunTimeReached(listOf(window), 600)) // 10:00

        // In first half
        assertFalse(SwitchProgramScheduler.isHalfRunTimeReached(listOf(window), 660)) // 11:00 (60m elapsed / 300m = 20%)
        assertFalse(SwitchProgramScheduler.isHalfRunTimeReached(listOf(window), 749)) // 12:29 (149m elapsed / 300m < 50%)

        // At or past midpoint
        assertTrue(SwitchProgramScheduler.isHalfRunTimeReached(listOf(window), 750)) // 12:30 (150m elapsed / 300m = 50%)
        assertTrue(SwitchProgramScheduler.isHalfRunTimeReached(listOf(window), 780)) // 13:00 (180m elapsed / 300m = 60%)
        assertTrue(SwitchProgramScheduler.isHalfRunTimeReached(listOf(window), 900)) // 15:00 (300m elapsed / 300m = 100%)

        // After window
        assertTrue(SwitchProgramScheduler.isHalfRunTimeReached(listOf(window), 960)) // 16:00 (window completed)
    }

    @Test
    fun `SwitchProgramScheduler parseWindowsFromSummary and parseWindowsFromSwitchPoints extract correct time bounds`() {
        val summary1 = "10:00 – 15:00  (5.0 h)  •  Balanced\nAvg 24.5 ct/kWh"
        val parsed1 = SwitchProgramScheduler.parseWindowsFromSummary(summary1)
        assertEquals(1, parsed1.size)
        assertEquals(600, parsed1[0].startMinutes)
        assertEquals(900, parsed1[0].endMinutes)

        val summary2 = "02:30 - 07:15 (4.8 h)"
        val parsed2 = SwitchProgramScheduler.parseWindowsFromSummary(summary2)
        assertEquals(1, parsed2.size)
        assertEquals(150, parsed2[0].startMinutes)
        assertEquals(435, parsed2[0].endMinutes)

        assertNull(SwitchProgramScheduler.parseWindowsFromSummary("").firstOrNull())
        assertNull(SwitchProgramScheduler.parseWindowsFromSummary("No schedule").firstOrNull())

        val pts = listOf(
            SwitchPoint("Fr", "comfort2", 600),
            SwitchPoint("Fr", "eco", 900)
        )
        val parsedPts = SwitchProgramScheduler.parseWindowsFromSwitchPoints(pts, "Fr", "comfort2")
        assertEquals(1, parsedPts.size)
        assertEquals(600, parsedPts[0].startMinutes)
        assertEquals(900, parsedPts[0].endMinutes)
    }

    @Test
    fun `AutoScheduleDaemon locks running schedule when half of runtime reached and preserves today on tomorrow sync`() = runBlocking {
        val client = OkHttpClient()
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.50)
        val berlinZone = ZoneId.of("Europe/Berlin")
        val today = LocalDate.of(2026, 11, 6)
        val tomorrow = LocalDate.of(2026, 11, 7)

        val slots = (0 until 48).map { slotIdx: Int ->
            val date = if (slotIdx < 24) today else tomorrow
            val h = slotIdx % 24
            val startSec = date.atStartOfDay(berlinZone).plusHours(h.toLong()).toInstant().epochSecond
            val eurMwh = if (h in 10..14) 15.0 else 90.0
            SpotPriceSlot(
                startEpochSeconds = startSec,
                endEpochSeconds = startSec + 3600L,
                spotEurPerMwh = eurMwh,
                spotNetCtPerKwh = eurMwh / 10.0,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(eurMwh)
            )
        }

        val scheduler = SwitchProgramScheduler(SwitchScheduleConfig())
        val fakeStore = object : ScheduleStateStore {
            var state = ScheduleSyncState(
                lastSyncedTodayDate = "2026-11-05",
                lastSyncedTomorrowDate = "2026-11-06",
                tomorrowWindowSummary = "10:00 – 15:00  (5.0 h)  •  Comfort\nAvg 22.0 ct/kWh",
                todayWindowSummary = "09:00 – 14:00  (5.0 h)  •  Yesterday"
            )
            override suspend fun loadState(): ScheduleSyncState = state
            override suspend fun saveState(state: ScheduleSyncState) { this.state = state }
        }

        val fakeSpotClient = object : SpotPriceClient(client) {
            override suspend fun fetchDayAheadPrices(
                startDate: LocalDate,
                endDate: LocalDate,
                sources: List<SpotPriceSource>
            ): List<SpotPriceSlot> = slots
        }

        val daemon = AutoScheduleDaemon(
            spotClient = fakeSpotClient,
            pointTClient = PointTApiClient(client, SingleKeyAuthManager(client, object : TokenStore {
                override suspend fun saveTokens(tokens: OAuthTokens) {}
                override suspend fun loadTokens(): OAuthTokens? = null
                override suspend fun clearTokens() {}
                override suspend fun savePendingPkceVerifier(verifier: String) {}
                override suspend fun loadPendingPkceVerifier(): String? = null
            })),
            scheduler = scheduler,
            stateStore = fakeStore,
            dryRun = true
        )

        // Run at 13:00 on Nov 6 (current minute = 780).
        // Today's schedule was 10:00 - 15:00.
        // Since hour=13 >= 12, Midday Lock is engaged!
        val testNow = ZonedDateTime.of(2026, 11, 6, 13, 0, 0, 0, berlinZone)

        val res = daemon.runHourlyCheckCycle(now = testNow, forcePush = true)

        // Today's schedule must NOT be in syncedDates due to midday lock
        assertFalse("Today (2026-11-06) must not be overwritten when midday lock is active", res.syncedDates.contains("2026-11-06"))
        assertTrue("Tomorrow (2026-11-07) must be synced", res.syncedDates.contains("2026-11-07"))

        // State rollover must promote yesterday's tomorrowWindowSummary to todayWindowSummary
        val saved = fakeStore.loadState()
        assertEquals("2026-11-06", saved.lastSyncedTodayDate)
        assertEquals("2026-11-07", saved.lastSyncedTomorrowDate)
        assertNotNull(saved.todayWindowSummary)
        assertTrue("Today's window summary must reflect today's running schedule", saved.todayWindowSummary!!.contains("10:00 – 15:00"))
        assertNotNull(saved.tomorrowWindowSummary)
        assertTrue("Logs must record Midday Lock", res.logs.any { it.contains("Midday Lock active") })
    }

    @Test
    fun `AutoScheduleDaemon allows today schedule sync before midday on force push`() = runBlocking {
        val today = "2026-11-06"
        val tomorrow = "2026-11-07"
        val fakeStore = object : ScheduleStateStore {
            var state = ScheduleSyncState(
                lastSyncedTodayDate = null,
                lastSyncedTomorrowDate = null
            )
            override suspend fun loadState(): ScheduleSyncState = state
            override suspend fun saveState(state: ScheduleSyncState) { this.state = state }
        }

        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.50)
        val berlinZone = SpotPriceClient.BERLIN_ZONE
        val todayStart = LocalDate.parse(today).atStartOfDay(berlinZone).toInstant().epochSecond
        val tomorrowStart = LocalDate.parse(tomorrow).atStartOfDay(berlinZone).toInstant().epochSecond

        val fakeSpotSlots = mutableListOf<SpotPriceSlot>()
        for (h in 0 until 24) {
            fakeSpotSlots.add(
                SpotPriceSlot(
                    startEpochSeconds = todayStart + h * 3600L,
                    endEpochSeconds = todayStart + (h + 1) * 3600L,
                    spotEurPerMwh = 40.0,
                    spotNetCtPerKwh = 4.0,
                    totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(40.0)
                )
            )
            fakeSpotSlots.add(
                SpotPriceSlot(
                    startEpochSeconds = tomorrowStart + h * 3600L,
                    endEpochSeconds = tomorrowStart + (h + 1) * 3600L,
                    spotEurPerMwh = 35.0,
                    spotNetCtPerKwh = 3.5,
                    totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(35.0)
                )
            )
        }

        val okHttpClient = OkHttpClient()
        val fakeSpotClient = object : SpotPriceClient(okHttpClient, tariff) {
            override suspend fun fetchDayAheadPrices(
                startDate: LocalDate,
                endDate: LocalDate,
                sources: List<SpotPriceSource>
            ): List<SpotPriceSlot> = fakeSpotSlots
        }

        val scheduler = SwitchProgramScheduler(SwitchScheduleConfig(timeRasterMinutes = 15))
        val daemon = AutoScheduleDaemon(
            spotClient = fakeSpotClient,
            pointTClient = PointTApiClient(okHttpClient, SingleKeyAuthManager(okHttpClient, object : TokenStore {
                override suspend fun loadTokens(): OAuthTokens? = null
                override suspend fun saveTokens(tokens: OAuthTokens) {}
                override suspend fun clearTokens() {}
                override suspend fun savePendingPkceVerifier(verifier: String) {}
                override suspend fun loadPendingPkceVerifier(): String? = null
            })),
            scheduler = scheduler,
            stateStore = fakeStore,
            dryRun = true
        )

        // Run at 10:00 AM (< 12:00) before midday lock
        val morningNow = ZonedDateTime.of(2026, 11, 6, 10, 0, 0, 0, berlinZone)
        val res = daemon.runHourlyCheckCycle(now = morningNow, forcePush = true)

        assertTrue("Before midday, today (2026-11-06) should be synced on forcePush", res.syncedDates.contains("2026-11-06"))
        assertTrue("Tomorrow (2026-11-07) should be synced", res.syncedDates.contains("2026-11-07"))
    }

    @Test
    fun `AutoScheduleDaemon preserves today schedule summary and settings when midday locked even when settings changed`() = runBlocking {
        val client = OkHttpClient()
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.50)
        val berlinZone = ZoneId.of("Europe/Berlin")
        val today = LocalDate.of(2026, 11, 9)
        val tomorrow = LocalDate.of(2026, 11, 10)

        val slots = (0 until 48).map { slotIdx: Int ->
            val date = if (slotIdx < 24) today else tomorrow
            val h = slotIdx % 24
            val startSec = date.atStartOfDay(berlinZone).plusHours(h.toLong()).toInstant().epochSecond
            val eurMwh = if (h in 0..7) 20.0 else 80.0
            SpotPriceSlot(
                startEpochSeconds = startSec,
                endEpochSeconds = startSec + 3600L,
                spotEurPerMwh = eurMwh,
                spotNetCtPerKwh = eurMwh / 10.0,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(eurMwh)
            )
        }

        val originalTodaySummary = "00:00 – 11:00  (11.0 h)  •  Efficiency Priority\nEst. 3.00 EUR"
        val originalTodayPhysics = "Original Physics Breakdown Efficiency"
        val fakeStore = object : ScheduleStateStore {
            var state = ScheduleSyncState(
                lastSyncedTodayDate = "2026-11-09",
                lastSyncedTomorrowDate = "2026-11-09",
                todayWindowSummary = originalTodaySummary,
                todayPhysicsBreakdown = originalTodayPhysics,
                lastAppliedSliderTempC = 22.0,
                lastAppliedOperationHours = 11.0,
                appliedPreferenceId = "efficiency"
            )
            override suspend fun loadState(): ScheduleSyncState = state
            override suspend fun saveState(state: ScheduleSyncState) { this.state = state }
        }

        val fakeSpotClient = object : SpotPriceClient(client) {
            override suspend fun fetchDayAheadPrices(
                startDate: LocalDate,
                endDate: LocalDate,
                sources: List<SpotPriceSource>
            ): List<SpotPriceSlot> = slots
        }

        val newHolisticConfig = HolisticOptimizationConfig(
            preference = OptimizationPreference.BUDGET,
            targetDailyRuntimeHours = 6.0,
            targetHeatingTempC = 23.0
        )
        val scheduler = SwitchProgramScheduler(SwitchScheduleConfig(
            targetOperationHoursPerDay = 6.0,
            temperatureSlider = HeatingTemperatureSlider(currentValueC = 23.0)
        ))

        val daemon = AutoScheduleDaemon(
            spotClient = fakeSpotClient,
            pointTClient = PointTApiClient(client, SingleKeyAuthManager(client, object : TokenStore {
                override suspend fun saveTokens(tokens: OAuthTokens) {}
                override suspend fun loadTokens(): OAuthTokens? = null
                override suspend fun clearTokens() {}
                override suspend fun savePendingPkceVerifier(verifier: String) {}
                override suspend fun loadPendingPkceVerifier(): String? = null
            })),
            scheduler = scheduler,
            stateStore = fakeStore,
            dryRun = true,
            holisticConfig = newHolisticConfig
        )

        // Run in the evening at 23:00 (midday lock active)
        val eveningNow = ZonedDateTime.of(2026, 11, 9, 23, 0, 0, 0, berlinZone)
        val res = daemon.runHourlyCheckCycle(now = eveningNow, forcePush = true)

        // Today must NOT be in syncedDates
        assertFalse("Today must not be synced when midday lock active", res.syncedDates.contains("2026-11-09"))
        assertTrue("Tomorrow must be synced", res.syncedDates.contains("2026-11-10"))

        val saved = fakeStore.loadState()
        // Today's summary and physics MUST be preserved completely!
        assertEquals("Today's window summary must remain untouched", originalTodaySummary, saved.todayWindowSummary)
        assertEquals("Today's physics breakdown must remain untouched", originalTodayPhysics, saved.todayPhysicsBreakdown)
        assertEquals("Today's applied slider temp must remain untouched", 22.0, saved.lastAppliedSliderTempC ?: 0.0, 1e-4)
        assertEquals("Today's applied operation hours must remain untouched", 11.0, saved.lastAppliedOperationHours ?: 0.0, 1e-4)
        assertEquals("Today's applied preference must remain untouched", "efficiency", saved.appliedPreferenceId)

        // Tomorrow's summary should reflect the new schedule
        assertNotNull("Tomorrow's summary must be generated", saved.tomorrowWindowSummary)
        assertEquals("2026-11-10", saved.lastSyncedTomorrowDate)
    }

    @Test
    fun `HolisticScheduleOptimizer provides nuanced progressive adjustment when budget is partially binding`() {
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.50)
        val date = LocalDate.of(2026, 11, 7)
        val dayStart = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond

        val slots = (0 until 24).map { h: Int ->
            val eurMwh = 150.0
            val grossCt = tariff.computeGrossCtPerKwh(eurMwh)
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = eurMwh,
                spotNetCtPerKwh = eurMwh / 10.0,
                totalGrossCtPerKwh = grossCt
            )
        }

        val scheduler = SwitchProgramScheduler(SwitchScheduleConfig(timeRasterMinutes = 15))

        // Target is 6.0 hours (360 min). Budget is 0.50 Euro.
        // Instead of dropping straight to 90 min (1.5h), it smoothly scales down to 150 min (2.5h) which meets 0.50 Euro!
        val config = HolisticOptimizationConfig(
            targetDailyRuntimeHours = 6.0,
            dailyBudgetEuro = 0.50,
            minContinuousRunMinutes = 90,
            estimatedPowerKw = 1.0,
            buildingLossKwPerK = 0.150,
            preference = OptimizationPreference.COMFORT
        )

        val plan = scheduler.buildDailySwitchSchedule(
            date = date,
            spotSlots = slots,
            weatherForecast = emptyList(),
            holisticConfig = config
        )

        assertNotNull(plan)
        // Nuanced adjustment! 150 min is chosen because it meets 0.50 Euro without dropping straight to 90 min!
        assertEquals("Nuanced adjustment chooses 150 min (2.5h) rather than dropping straight to 90 min", 150, plan!!.plannedOperationMinutes)
        assertEquals(2.5, plan.plannedOperationMinutes / 60.0, 1e-6)
        assertEquals(210, plan.budgetCutMinutes) // 360 - 150 = 210 min cut
    }

    @Test
    fun `Budget cut ignores target running time and reduces to minimum 1_5 hours floor when budget is extreme`() {
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.50)
        val date = LocalDate.of(2026, 11, 7)
        val dayStart = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond

        // Expensive spot prices (e.g. 150 EUR/MWh = 15 ct/kWh net -> ~40 ct/kWh gross)
        val slots = (0 until 24).map { h: Int ->
            val eurMwh = 150.0
            val grossCt = tariff.computeGrossCtPerKwh(eurMwh)
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = eurMwh,
                spotNetCtPerKwh = eurMwh / 10.0,
                totalGrossCtPerKwh = grossCt
            )
        }

        val scheduler = SwitchProgramScheduler(SwitchScheduleConfig(timeRasterMinutes = 15))

        // User set slider to 6.0 hours, but daily budget is capped very tightly at 0.10 Euro (cannot even cover 1.5h)
        val tightBudgetConfig = HolisticOptimizationConfig(
            targetDailyRuntimeHours = 6.0,
            dailyBudgetEuro = 0.10,
            minContinuousRunMinutes = 90, // 1.5 hours
            estimatedPowerKw = 1.0,
            buildingLossKwPerK = 0.150
        )

        val plan = scheduler.buildDailySwitchSchedule(
            date = date,
            spotSlots = slots,
            weatherForecast = emptyList(),
            holisticConfig = tightBudgetConfig
        )

        assertNotNull(plan)
        // 90 minutes = 1.5 hours!
        assertEquals("When even 1.5h exceeds budget, runtime cut reduces to exactly 1.5 hours floor (90 min)", 90, plan!!.plannedOperationMinutes)
        assertEquals(1.5, plan.plannedOperationMinutes / 60.0, 1e-6)
        assertTrue("Budget cut must be noted", plan.budgetCutMinutes > 0)
    }

    @Test
    fun `EmpiricalDhwAnalyzer correctly identifies DHW cycles, calculates COP, electrical power, and cost`() {
        val baseEpoch = 1793176000L
        val dhwSnapshots = listOf(
            HeatPumpTelemetrySnapshot(
                timestampIso = "2026-10-28T08:00:00Z",
                epochSeconds = baseEpoch,
                outdoorTempC = 11.0,
                supplyTempC = 21.0,
                returnTempC = 38.0,
                condenserTempC = 44.0,
                modulationPct = 48.0,
                chStatus = "on",
                spotPriceGrossCt = 30.0
            ),
            HeatPumpTelemetrySnapshot(
                timestampIso = "2026-10-28T08:20:00Z",
                epochSeconds = baseEpoch + 1200L,
                outdoorTempC = 11.2,
                supplyTempC = 21.0,
                returnTempC = 45.0,
                condenserTempC = 50.0,
                modulationPct = 48.0,
                chStatus = "on",
                spotPriceGrossCt = 30.0
            ),
            HeatPumpTelemetrySnapshot(
                timestampIso = "2026-10-28T08:45:00Z",
                epochSeconds = baseEpoch + 2700L,
                outdoorTempC = 11.4,
                supplyTempC = 21.0,
                returnTempC = 50.0,
                condenserTempC = 55.0,
                modulationPct = 48.0,
                chStatus = "on",
                spotPriceGrossCt = 30.0
            )
        )

        val analyzer = EmpiricalDhwAnalyzer()
        val profile = analyzer.analyzeDhwProfile(dhwSnapshots)

        assertEquals("Should detect 1 DHW charging cycle", 1, profile.detectedCyclesCount)
        assertEquals(3, profile.totalDhwSamples)
        assertEquals(45.0, profile.avgCycleDurationMinutes, 0.1)
        assertEquals(48.0, profile.avgCycleModulationPct, 0.1)
        assertTrue("DHW condenser temperature should be around 50°C", profile.avgCondenserTempC in 48.0..52.0)
        assertTrue("DHW thermodynamic COP should be around 3.0 to 3.6", profile.inferredDhwCop in 2.8..3.8)
        assertTrue("DHW cycle electrical power should be ~1.2 to 1.6 kW", profile.avgCyclePowerKw in 1.1..1.7)
        assertTrue("DHW electricity consumption should be ~0.8 to 1.5 kWh", profile.avgCycleElectricityKwh in 0.7..1.6)

        val estimatedCost = profile.predictCycleCostEuro(30.0)
        assertTrue("Cycle cost at 30 ct should be ~0.25 to 0.50 EUR", estimatedCost in 0.20..0.55)
    }

    @Test
    fun `EmpiricalModulationAnalyzer isolates space heating and excludes high-modulation DHW cycles`() {
        val baseEpoch = 1793500000L
        val snapshots = mutableListOf<HeatPumpTelemetrySnapshot>()

        // 8 space heating steady-state samples across outdoor temps 8°C to 14°C:
        // Mod = 42% @ 10°C, slope -5%/K
        val heatingTemps = listOf(8.0, 9.0, 10.0, 11.0, 12.0, 13.0, 14.0, 10.5)
        for ((idx, tOut) in heatingTemps.withIndex()) {
            val mod = (42.0 + 5.0 * (10.0 - tOut)).coerceIn(28.0, 70.0)
            snapshots.add(
                HeatPumpTelemetrySnapshot(
                    timestampIso = "2026-11-01T0${idx}:00:00Z",
                    epochSeconds = baseEpoch + idx * 3600L,
                    outdoorTempC = tOut,
                    supplyTempC = 28.0,
                    returnTempC = 24.0,
                    condenserTempC = 30.0,
                    setpointTempC = 22.0,
                    modulationPct = mod,
                    demand = "ch",
                    chStatus = "on"
                )
            )
        }

        // Add 2 DHW anomaly samples at warm 11.6°C with 81% modulation (like snapshot 684)
        snapshots.add(
            HeatPumpTelemetrySnapshot(
                timestampIso = "2026-11-01T11:05:00Z",
                epochSeconds = baseEpoch + 30000L,
                outdoorTempC = 11.6,
                supplyTempC = 25.1,
                returnTempC = 44.1,
                condenserTempC = 51.6,
                setpointTempC = 22.0,
                modulationPct = 81.0,
                chStatus = "on" // Bosch gateway reports "on" during DHW!
            )
        )

        val analyzer = EmpiricalModulationAnalyzer()
        val profile = analyzer.analyzeModulationProfile(snapshots)

        assertNotNull(profile)
        // Verified: The DHW 81% spike is strictly excluded!
        assertEquals(8, profile!!.totalHeatingSamples)
        assertTrue("Max observed modulation in space heating profile must be below 80%", profile.maxObservedModulationPct < 80.0)
        assertTrue("R² of space heating PID model should remain high without DHW corruption (was: ${profile.rSquared})", profile.rSquared > 0.85)
    }

    @Test
    fun `HolisticScheduleOptimizer with dhwModelingEnabled integrates DHW electricity and cost into active window and daily total`() {
        val date = java.time.LocalDate.of(2026, 11, 7)
        val dayStart = date.atStartOfDay(java.time.ZoneId.of("Europe/Berlin")).toInstant().epochSecond
        val slots = (0 until 24).map { h ->
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = 60.0,
                spotNetCtPerKwh = 6.0,
                totalGrossCtPerKwh = 30.0
            )
        }

        val configWithoutDhw = HolisticOptimizationConfig(
            targetHeatingTempC = 21.5,
            targetDailyRuntimeHours = 6.0,
            dhwModelingEnabled = false,
            buildingLossKwPerK = 0.150
        )

        val configWithDhw = HolisticOptimizationConfig(
            targetHeatingTempC = 21.5,
            targetDailyRuntimeHours = 6.0,
            dhwModelingEnabled = true,
            dhwDailyEnergyKwh = 1.90,
            buildingLossKwPerK = 0.150
        )

        val optimizerWithout = HolisticScheduleOptimizer(configWithoutDhw)
        val optimizerWith = HolisticScheduleOptimizer(configWithDhw)

        val planWithout = optimizerWithout.buildSchedule(date, slots)
        val planWith = optimizerWith.buildSchedule(date, slots)

        assertNotNull(planWithout)
        assertNotNull(planWith)

        val winWithout = planWithout!!.sharedWindows.first()
        val winWith = planWith!!.sharedWindows.first()

        // Single-compressor 3-way diverter valve pauses CH during DHW slots -> no double counting!
        assertTrue("DHW allocation must be captured cleanly in estimatedDhwElectricityKwh (was: ${planWith.estimatedDhwElectricityKwh})",
            planWith.estimatedDhwElectricityKwh > 0.5)
        assertTrue("Space heating window electricity with DHW diverter must be less than or equal to without DHW (no double counting)",
            winWith.estimatedElectricityKwh < winWithout.estimatedElectricityKwh)
        assertEquals(
            "24h total electricity equals CH + DHW + Setback without double counting",
            planWith.estimatedElectricityKwh + planWith.estimatedDhwElectricityKwh + planWith.estimatedSetbackElectricityKwh,
            planWith.estimatedDailyTotalElectricityKwh,
            0.05
        )
        assertEquals(
            "24h total cost equals CH + DHW + Setback cost without double counting",
            planWith.estimatedDailyCostEuro + planWith.estimatedDhwCostEuro + planWith.estimatedSetbackCostEuro,
            planWith.estimatedDailyTotalCostEuro,
            0.02
        )

        assertTrue("Physics audit must document DHW allocation",
            planWith.physicsBreakdown!!.contains("Domestic Hot Water (DHW Model)"))
    }

    @Test
    fun testBoschPointTActualHeatDemandDeserializationAndResolution() {
        val jsonParser = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

        val frostJson = """{"id":"/heatSources/actualHeatDemand","type":"arrayData","writeable":0,"allowedValues":["","ch","dhw","frost"],"values":["frost"]}"""
        val chJson = """{"id":"/heatSources/actualHeatDemand","type":"arrayData","writeable":0,"allowedValues":["","ch","dhw","frost"],"values":["ch"]}"""
        val dhwJson = """{"id":"/heatSources/actualHeatDemand","type":"arrayData","writeable":0,"allowedValues":["","ch","dhw","frost"],"values":["dhw"]}"""
        val emptyJson = """{"id":"/heatSources/actualHeatDemand","type":"arrayData","writeable":0,"allowedValues":["","ch","dhw","frost"],"values":[""]}"""

        val frostNode = jsonParser.decodeFromString<de.breast.api.ResourceNode>(frostJson)
        val chNode = jsonParser.decodeFromString<de.breast.api.ResourceNode>(chJson)
        val dhwNode = jsonParser.decodeFromString<de.breast.api.ResourceNode>(dhwJson)
        val emptyNode = jsonParser.decodeFromString<de.breast.api.ResourceNode>(emptyJson)

        assertEquals(listOf("frost"), frostNode.values)
        assertEquals(listOf("ch"), chNode.values)
        assertEquals(listOf("dhw"), dhwNode.values)
        assertEquals(listOf(""), emptyNode.values)

        fun parseString(node: de.breast.api.ResourceNode?): String? {
            val nodeValues = node?.values?.filter { it.isNotBlank() }
            if (!nodeValues.isNullOrEmpty()) {
                return nodeValues.joinToString(",")
            }
            val prim = node?.value as? kotlinx.serialization.json.JsonPrimitive
            if (prim != null && prim.content.isNotBlank()) return prim.content
            return null
        }

        assertEquals("frost", parseString(frostNode))
        assertEquals("ch", parseString(chNode))
        assertEquals("dhw", parseString(dhwNode))
        assertNull(parseString(emptyNode))

        // In deep freezing winter weather, supply = 38°C and return = 33°C during space heating (CH).
        // Authoritative API mode must cleanly classify as heating without temperature confusion:
        val winterChSnap = HeatPumpTelemetrySnapshot(
            timestampIso = "2026-01-15T03:00:00Z",
            epochSeconds = 1768446000L,
            outdoorTempC = -8.0,
            supplyTempC = 38.5,
            returnTempC = 33.2,
            condenserTempC = 39.0,
            modulationPct = 85.0,
            demand = parseString(chNode),
            chStatus = "on"
        )
        assertFalse("Winter space heating must NOT be flagged as DHW despite high supply/return temps", winterChSnap.isDhwActive)
        assertTrue("Winter space heating must be flagged as isHeatingActive", winterChSnap.isHeatingActive)

        // DHW charging cycle:
        val dhwSnap = HeatPumpTelemetrySnapshot(
            timestampIso = "2026-01-15T14:00:00Z",
            epochSeconds = 1768485600L,
            outdoorTempC = 5.0,
            supplyTempC = 22.0,
            returnTempC = 48.0,
            condenserTempC = 52.0,
            modulationPct = 50.0,
            demand = parseString(dhwNode),
            chStatus = "on"
        )
        assertTrue("DHW cycle must be authoritative isDhwActive from API", dhwSnap.isDhwActive)
        assertFalse("DHW cycle must not be flagged as isHeatingActive", dhwSnap.isHeatingActive)

        // Idle Frost Protection monitoring cycle (modulation = 0%):
        val idleFrostSnap = HeatPumpTelemetrySnapshot(
            timestampIso = "2026-01-15T18:00:00Z",
            epochSeconds = 1768500000L,
            outdoorTempC = 4.0,
            supplyTempC = 22.5,
            returnTempC = 22.7,
            condenserTempC = 23.0,
            modulationPct = 0.0,
            demand = parseString(frostNode),
            chStatus = "on"
        )
        assertFalse("Frost protection is not DHW", idleFrostSnap.isDhwActive)
        assertFalse("Frost protection with 0% modulation is not active defrosting", idleFrostSnap.isDefrostActive)
        assertFalse("Frost protection idle is not space heating active", idleFrostSnap.isHeatingActive)
        assertTrue("Frost protection with 0% modulation is idle (Standby)", idleFrostSnap.isIdle)

        // Active Defrost cycle (compressor active with modulation > 5%):
        val activeDefrostSnap = HeatPumpTelemetrySnapshot(
            timestampIso = "2026-01-15T18:15:00Z",
            epochSeconds = 1768500900L,
            outdoorTempC = 2.0,
            supplyTempC = 22.0,
            returnTempC = 23.0,
            condenserTempC = 24.0,
            modulationPct = 65.0,
            demand = parseString(frostNode),
            chStatus = "on"
        )
        assertFalse("Active defrost is not DHW", activeDefrostSnap.isDhwActive)
        assertTrue("Active defrost with modulation > 5% must be flagged as isDefrostActive", activeDefrostSnap.isDefrostActive)
        assertFalse("Active defrost is not space heating active", activeDefrostSnap.isHeatingActive)
        assertFalse("Active defrost cycle is not idle", activeDefrostSnap.isIdle)
    }

    @Test
    fun `Tomorrow Nov 8 real-world schedule test - Efficiency Priority schedules midday window due to superior Carnot COP and heat cost`() {
        val date = LocalDate.of(2026, 11, 8)
        val dayStart = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 21.01)

        // Tomorrow's typical spot prices: night ~22 ct/kWh net, midday ~21.8 ct/kWh net
        val slots = (0 until 24).map { h ->
            val net = if (h in 11..16) 21.8 else 22.12
            val gross = tariff.computeGrossCtPerKwh(net * 10.0)
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = net * 10.0,
                spotNetCtPerKwh = net,
                totalGrossCtPerKwh = gross
            )
        }

        // Tomorrow's weather: night 1.8°C, midday 7.5°C
        val weatherForecast = (0 until 24).map { h ->
            val temp = when (h) {
                in 0..6 -> 1.8
                in 7..10 -> 4.5
                in 11..16 -> 7.5
                in 17..20 -> 5.0
                else -> 3.0
            }
            HourlyWeatherForecast(
                dateTime = String.format(java.util.Locale.US, "2026-11-08T%02d:00", h),
                outdoorTempC = temp
            )
        }

        val optimizer = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 22.0,
                targetDailyRuntimeHours = 8.0,
                buildingLossKwPerK = 0.185,
                coolingRateKPerHour = 0.38,
                calibratedModulationAt10C = 44.0,
                calibratedModulationSlopePerK = 5.64,
                preference = OptimizationPreference.EFFICIENCY,
                dailyBudgetEuro = 4.0,
                liveStartingReturnTempC = 22.3,
                estimatedPowerKw = 0.7
            )
        )

        val plan = optimizer.buildSchedule(date, slots, weatherForecast)
        assertNotNull(plan)
        val win = plan!!.sharedWindows.first()
        val startH = win.startMinutes / 60
        val startM = win.startMinutes % 60
        val endH = win.endMinutes / 60
        val endM = win.endMinutes % 60
        println("OPTIMIZED WINDOW: $startH:$startM - $endH:$endM (${win.durationMinutes} min), cost = ${plan.estimatedDailyCostEuro} EUR, 24h cost = ${plan.estimatedDailyTotalCostEuro} EUR")

        // Midday window must be chosen over midnight because COP is 5.3 vs 4.1 at nearly identical electricity price
        assertTrue("Efficiency Priority must schedule midday window (start >= 08:00) rather than midnight (was start: ${win.startMinutes}m = ${win.startMinutes / 60.0}h)",
            win.startMinutes >= 480)
    }
    @Test
    fun `HolisticScheduleOptimizer excludes space heating during Sunday thermal disinfection window and decouples DHW`() {
        // Nov 8, 2026 is a Sunday
        val sunday = LocalDate.of(2026, 11, 8)
        val dayStart = sunday.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 21.01)

        val slots = (0 until 24).map { h ->
            val net = 20.0
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = net * 10.0,
                spotNetCtPerKwh = net,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(net * 10.0)
            )
        }

        val weatherForecast = (0 until 24).map { h ->
            HourlyWeatherForecast(
                dateTime = String.format(java.util.Locale.US, "2026-11-08T%02d:00", h),
                outdoorTempC = 6.0
            )
        }

        val optimizer = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 22.0,
                targetDailyRuntimeHours = 8.0,
                decoupleDhwScheduleEnabled = true,
                thermalDisinfectionEnabled = true,
                thermalDisinfectionWeeklyDay = "Su",
                thermalDisinfectionTimeMinutes = 720 // 12:00 Sunday
            )
        )

        val plan = optimizer.buildSchedule(sunday, slots, weatherForecast)
        assertNotNull(plan)
        val p = plan!!

        // 1. DHW window must cover the 11:30–13:30 disinfection blackout (690 to 810 minutes)
        assertEquals(1, p.dhwWindows.size)
        val dhwWin = p.dhwWindows.first()
        assertEquals(690, dhwWin.startMinutes)
        assertEquals(810, dhwWin.endMinutes)

        // 2. Space heating windows must NOT overlap with 11:30–13:30 (690..810)
        for (hw in p.heatingWindows) {
            val overlapsDisinfection = hw.startMinutes < 810 && hw.endMinutes > 690
            assertFalse("Space heating window [${hw.startMinutes}m..${hw.endMinutes}m] must not overlap Sunday disinfection window 11:30–13:30", overlapsDisinfection)
        }

        // 3. DHW switch points must have low @ 11:30 and off @ 13:30
        assertTrue("DHW switch points must contain 11:30 (690m)", p.dhwSwitchPoints.any { it.time == 690 && it.setpoint == "low" })
        assertTrue("DHW switch points must contain 13:30 (810m)", p.dhwSwitchPoints.any { it.time == 810 && it.setpoint == "off" })

        // 4. Physics breakdown mentions thermal disinfection
        assertTrue("Physics breakdown mentions Thermal Disinfection Window", p.physicsBreakdown?.contains("Thermal Disinfection Window") == true)
    }

    @Test
    fun `HolisticScheduleOptimizer penalizes long inter-day off gap and biases next day window early`() {
        val tuesday = LocalDate.of(2026, 11, 10)
        val dayStart = tuesday.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 21.01)

        // Uniform electricity price across the entire day
        val slots = (0 until 24).map { h ->
            val net = 22.0
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = net * 10.0,
                spotNetCtPerKwh = net,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(net * 10.0)
            )
        }

        // Slightly colder at night (3°C) vs afternoon (6°C)
        val weatherForecast = (0 until 24).map { h ->
            val temp = if (h in 11..16) 6.0 else 3.0
            HourlyWeatherForecast(
                dateTime = String.format(java.util.Locale.US, "2026-11-10T%02d:00", h),
                outdoorTempC = temp
            )
        }

        // Yesterday's window ended early in morning at 08:00 (480 minutes).
        val optimizer = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 22.0,
                targetDailyRuntimeHours = 8.0,
                coolingRateKPerHour = 0.35,
                previousDayWindowEndMinute = 480, // 08:00 yesterday
                maxAllowedInterDayOffHours = 16.0,
                liveStartingReturnTempC = 24.5
            )
        )

        val plan = optimizer.buildSchedule(tuesday, slots, weatherForecast)
        assertNotNull(plan)
        val p = plan!!
        val startMin = p.heatingWindows.first().startMinutes

        // With yesterday ending at 08:00 (480m), to keep inter-day off gap reasonable (<= 16-20h),
        // Tuesday must start before 10:00 (600m), avoiding deep screed cooldown.
        assertTrue("Inter-day cooldown penalty must schedule window early in morning (start: ${startMin}m = ${startMin / 60.0}h, expected < 10:00 = 600m)",
            startMin < 600)
        assertTrue("Physics breakdown must detail Inter-Day Continuous Off-Gap", p.physicsBreakdown?.contains("Inter-Day Continuous Off-Gap") == true)
    }

    @Test
    fun `AutoScheduleDaemon formats and syncs decoupled HC1 and DHW1 switch programs and extracts end minute`() {
        val summary = "06:00 – 14:00 (8.0h) | Avg 24.5 ct/kWh gross | Target 22.0°C | Est. 7.2 kWh\n" +
            "  ► Space Heating (HC1):\n" +
            "    ► 06:00  comfort2 @ 22.0°C (HEATING ON)\n" +
            "    ► 14:00  setback @ 17.0°C (SETBACK)\n" +
            "  ► Hot Water (DHW1):\n" +
            "    ► 12:00  low @ 42°C (DHW ON)\n" +
            "    ► 13:00  off (STANDBY)"

        val endMin = AutoScheduleDaemon.extractEndMinute(summary)
        assertEquals(14 * 60, endMin)

        val state = ScheduleSyncState(
            lastSyncedTodayDate = "2026-11-10",
            lastSyncedTomorrowDate = "2026-11-11",
            todayWindowEndMinute = 840,
            tomorrowWindowEndMinute = 960,
            todayWindowSummary = summary
        )
        assertEquals(840, state.todayWindowEndMinute)
        assertEquals(960, state.tomorrowWindowEndMinute)
    }

    @Test
    fun `ControlUnitSimulator simulates physical Bosch controller continuous heating on 4_4C cold day matching eMon ground truth`() {
        // Cold November day: average outdoor temp ~4.4°C
        val simulator = ControlUnitSimulator(
            buildingLossKwPerK = 0.185,
            screedThermalMassKwhPerK = 5.0,
            indoorThermalMassKwhPerK = 8.5,
            calibratedModAt10C = 43.96,
            calibratedModSlopePerK = 5.85,
            cutInHysteresisK = 1.2,
            cutOutHysteresisK = 0.5,
            heatingCurveSlope = 0.65,
            comfortRoomTempC = 22.0,
            setbackRoomTempC = 17.0,
            nominalThermalKw = 4.5,
            circulationPumpKw = 0.04,
            standbyPowerKw = 0.045,
            parasiticBaselinePowerKw = 0.045,
            estimatedElectricalPowerKw = 0.737
        )

        // 24 hourly forecast temperatures matching Nov 11 (mean ~4.4°C)
        val hourlyTemps = DoubleArray(24) { 4.4 }
        val slotGrossCt = DoubleArray(96) { 56.0 }

        // Scheduled 10.0h window: 00:00 (0 min) to 10:00 (600 min)
        // With cold starting screed return (23.0°C), physical controller heats continuously
        val sim = simulator.simulateSchedule(
            comfortStartMinute = 0,
            comfortEndMinute = 600,
            hourlyTemps = hourlyTemps,
            slotGrossCtPerKwh = slotGrossCt,
            rasterMinutes = 15,
            initialReturnTempC = 23.0,
            targetDailyThermalEnergyNeedKwh = null // No artificial early cutoff!
        )

        // Physical controller runs continuously across the 10.0h window without artificial daily cutoff
        assertEquals("Compressor should run for all 40 slots (600 min = 10.0h)", 600, sim.activeCompressorMinutes)
        assertEquals("Single continuous heating cycle", 1, sim.cycleStartsCount)

        // At 4.4°C, modulation is ~76.7%
        assertTrue("Modulation should be ~76-78% (was: ${sim.averageModulationPct}%)",
            sim.averageModulationPct in 75.0..78.5)

        // Power draw under linear single-phase scaling is ~0.90 - 1.15 kW
        assertTrue("Active electrical power should be ~0.90 to 1.15 kW (was: ${sim.averageActivePowerKw} kW)",
            sim.averageActivePowerKw in 0.90..1.15)

        // Window electricity reflects the full 10-hour physical run (~9.0 - 11.5 kWh)
        assertTrue("Window electricity should accurately reflect full runtime (was: ${sim.windowElectricityKwh} kWh)",
            sim.windowElectricityKwh in 9.0..11.5)

        // Verify that passing targetDailyThermalEnergyNeedKwh = null leaves compressorActive intact
        assertTrue("Simulator correctly models continuous physical heating", sim.totalElectricityKwh > 9.0)
    }

    @Test
    fun `HeatPumpTelemetrySnapshot classifies frost regime heating as active heating and reverse-cycle as defrost`() {
        val frostHeatingSnap = HeatPumpTelemetrySnapshot(
            timestampIso = "2026-11-12T06:00:00Z",
            epochSeconds = 1794463200L,
            outdoorTempC = 3.5,
            supplyTempC = 25.0,
            returnTempC = 22.8,
            condenserTempC = 26.0,
            modulationPct = 42.0,
            demand = "frost",
            chStatus = "on"
        )
        assertTrue("Frost regime space heating with supply > return must be isHeatingActive", frostHeatingSnap.isHeatingActive)
        assertFalse("Frost regime space heating with supply > return must NOT be isDefrostActive", frostHeatingSnap.isDefrostActive)

        val reverseCycleDefrostSnap = HeatPumpTelemetrySnapshot(
            timestampIso = "2026-11-12T06:15:00Z",
            epochSeconds = 1794464100L,
            outdoorTempC = 1.5,
            supplyTempC = 21.0,
            returnTempC = 22.0,
            condenserTempC = 23.0,
            modulationPct = 65.0,
            demand = "frost",
            chStatus = "on"
        )
        assertTrue("Reverse-cycle supply < return - 0.2 K must be isDefrostActive", reverseCycleDefrostSnap.isDefrostActive)
        assertFalse("Reverse-cycle defrost must NOT be isHeatingActive", reverseCycleDefrostSnap.isHeatingActive)
    }

    @Test
    fun `ControlUnitSimulator applies single-phase 8A 1_84 kW linear power law and pauses CH during DHW diverter slots`() {
        val sim = ControlUnitSimulator(
            ratedMaxElecPowerKw = 1.84,
            parasiticBaselinePowerKw = 0.05,
            estimatedElectricalPowerKw = 0.92
        )

        val p50 = sim.predictElectricalPowerKw(modulationPct = 50.0, outdoorTempC = 8.0)
        assertEquals(0.92 + 0.05, p50, 1e-3)

        val p48 = sim.predictElectricalPowerKw(modulationPct = 48.0, outdoorTempC = 8.0)
        assertEquals(1.84 * 0.48 + 0.05, p48, 1e-3)

        val temps = DoubleArray(24) { 4.5 }
        val prices = DoubleArray(96) { 30.0 }
        // Comfort 10:00..18:00 (slots 40..72 = 8h); DHW runs 13:30..15:15 (slots 54..61 = 7 slots = 1.75h)
        val dhwSlots = (54 until 61).toSet()
        val res = sim.simulateSchedule(
            comfortStartMinute = 600,
            comfortEndMinute = 1080,
            hourlyTemps = temps,
            slotGrossCtPerKwh = prices,
            rasterMinutes = 15,
            initialReturnTempC = 22.5,
            dhwSlotIndices = dhwSlots
        )

        // During 7 DHW slots, CH runtime stops (32 - 7 = 25 CH slots = 375 min max)
        assertTrue("Active CH minutes must exclude DHW slots (<= 375, was ${res.activeCompressorMinutes})",
            res.activeCompressorMinutes <= 375)
        val expectedDhwKwh = 7 * 0.25 * p48
        assertEquals(expectedDhwKwh, res.dhwElectricityKwh, 0.02)
        val expectedTotalKwh = res.simulatedSlots.sumOf { it.electricityKwh }
        assertEquals(expectedTotalKwh, res.totalElectricityKwh, 1e-4)
    }

    @Test
    fun `HolisticScheduleOptimizer schedules dedicated single-block DHW 150-180 min when live tank temp is low`() {
        val date = LocalDate.of(2026, 11, 13) // Friday
        val dayStart = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 21.01)

        // Cheap solar trough 11:00..15:00
        val slots = (0 until 24).map { h ->
            val net = if (h in 11..15) 6.0 else 18.0
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = net * 10.0,
                spotNetCtPerKwh = net,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(net * 10.0)
            )
        }
        val weather = (0 until 24).map { h ->
            HourlyWeatherForecast(
                dateTime = String.format(java.util.Locale.US, "2026-11-13T%02d:00", h),
                outdoorTempC = if (h in 11..15) 8.5 else 3.5
            )
        }

        val opt = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 21.5,
                targetDailyRuntimeHours = 7.0,
                decoupleDhwScheduleEnabled = true,
                dhwModelingEnabled = true,
                liveDhwTankTempC = 42.4,
                preference = OptimizationPreference.COMFORT
            )
        )
        val plan = opt.buildSchedule(date, slots, weather)!!
        assertEquals("DHW must schedule a single contiguous block (no wasted 60-min split)", 1, plan.dhwWindows.size)
        val totalDhwMinutes = plan.dhwWindows.sumOf { it.durationMinutes }
        assertTrue("DHW total scheduled duration should be 150..180 min when tank is <= 43C (was $totalDhwMinutes min)",
            totalDhwMinutes in 150..180)
        assertTrue("DHW must target midday low-price warm trough",
            plan.dhwWindows.any { it.startMinutes >= 600 && it.endMinutes <= 960 })
        assertTrue("Physics breakdown reports rated 1.84 kW single-phase power",
            plan.physicsBreakdown?.contains("1.84 kW") == true)
    }

    private class InMemoryTelemetryStore : TelemetryStore {
        val snapshots = mutableListOf<HeatPumpTelemetrySnapshot>()
        val enforcedSchedules = mutableListOf<EnforcedScheduleRecord>()
        private var nextId = 1L

        override suspend fun recordSnapshot(snapshot: HeatPumpTelemetrySnapshot) {
            snapshots.add(snapshot)
        }

        override suspend fun getRecentSnapshots(limit: Int): List<HeatPumpTelemetrySnapshot> =
            snapshots.takeLast(limit)

        override suspend fun getSnapshotsSince(epochSeconds: Long): List<HeatPumpTelemetrySnapshot> =
            snapshots.filter { it.epochSeconds >= epochSeconds }

        override suspend fun getSnapshotsForDate(dateStr: String): List<HeatPumpTelemetrySnapshot> =
            snapshots.filter { it.timestampIso.startsWith(dateStr) }

        override suspend fun getSnapshotCount(): Int = snapshots.size
        override suspend fun clearAll() {
            snapshots.clear()
            enforcedSchedules.clear()
        }

        override suspend fun purgeSnapshotsWithSetpointAbove(thresholdC: Double): Int = 0
        override suspend fun exportAsCsv(): String = ""
        override suspend fun exportAsJson(): String = "[]"
        override suspend fun computeWindowAverages(limit: Int): TelemetryWindowAverage? = null

        override suspend fun recordEnforcedSchedule(record: EnforcedScheduleRecord) {
            val existing = enforcedSchedules.lastOrNull {
                it.targetDate == record.targetDate && it.status == EnforcedScheduleRecord.STATUS_ENFORCED
            }
            if (existing != null &&
                existing.hcSignature == record.hcSignature &&
                kotlin.math.abs(existing.targetTempC - record.targetTempC) < 0.05 &&
                existing.preferenceId == record.preferenceId
            ) {
                return
            }
            for (i in enforcedSchedules.indices) {
                if (enforcedSchedules[i].targetDate == record.targetDate &&
                    enforcedSchedules[i].status == EnforcedScheduleRecord.STATUS_ENFORCED
                ) {
                    enforcedSchedules[i] = enforcedSchedules[i].copy(status = EnforcedScheduleRecord.STATUS_SUPERSEDED)
                }
            }
            enforcedSchedules.add(record.copy(id = nextId++))
        }

        override suspend fun getLatestEnforcedSchedule(targetDate: String): EnforcedScheduleRecord? =
            enforcedSchedules.lastOrNull {
                it.targetDate == targetDate && it.status == EnforcedScheduleRecord.STATUS_ENFORCED
            }

        override suspend fun getEnforcedSchedules(limit: Int): List<EnforcedScheduleRecord> =
            enforcedSchedules.sortedByDescending { it.id }.take(limit)
    }

    private fun buildMockBoschEnv(
        initialHcPointsJson: String,
        hcMode: String = "auto",
        comfortTempC: Double = 21.0
    ): Triple<OkHttpClient, MutableList<Pair<String, String>>, PointTApiClient> {
        val putRequests = mutableListOf<Pair<String, String>>()
        val jsonMedia = "application/json".toMediaType()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                val method = req.method
                if (method == "PUT") {
                    val buf = okio.Buffer()
                    req.body?.writeTo(buf)
                    putRequests.add(path to buf.readUtf8())
                    return@addInterceptor Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(204)
                        .message("No Content")
                        .body("".toResponseBody(null))
                        .build()
                }
                val (code, body) = when {
                    path.endsWith("/gateways") -> 200 to """[{"deviceId":"gw-test-1","deviceType":"k30"}]"""
                    path.endsWith("/heatingCircuits/hc1/activeSwitchProgram") -> 200 to """{"id":"/heatingCircuits/hc1/activeSwitchProgram","value":"A"}"""
                    path.endsWith("/dhwCircuits/dhw1/activeSwitchProgram") -> 200 to """{"id":"/dhwCircuits/dhw1/activeSwitchProgram","value":"A"}"""
                    path.endsWith("/heatingCircuits/hc1/switchPrograms/A") -> 200 to """{"id":"/heatingCircuits/hc1/switchPrograms/A","type":"switchProgram","maxNbOfSwitchPoints":42,"maxNbOfSwitchPointsPerDay":6,"switchPointTimeRaster":15,"writeable":1,"switchPoints":$initialHcPointsJson}"""
                    path.endsWith("/dhwCircuits/dhw1/switchPrograms/A") -> 200 to """{"id":"/dhwCircuits/dhw1/switchPrograms/A","type":"switchProgram","maxNbOfSwitchPoints":42,"maxNbOfSwitchPointsPerDay":6,"switchPointTimeRaster":15,"writeable":1,"switchPoints":[{"dayOfWeek":"Su","setpoint":"high","time":135},{"dayOfWeek":"Su","setpoint":"off","time":690}]}"""
                    path.endsWith("/heatingCircuits/hc1/operationMode") -> 200 to """{"id":"/heatingCircuits/hc1/operationMode","value":"$hcMode"}"""
                    path.endsWith("/heatingCircuits/hc1/temperatureLevels/comfort2") -> 200 to """{"id":"/heatingCircuits/hc1/temperatureLevels/comfort2","value":$comfortTempC}"""
                    path.endsWith("/heatingCircuits/hc1/temperatureLevels/eco") -> 200 to """{"id":"/heatingCircuits/hc1/temperatureLevels/eco","value":17.0}"""
                    else -> 404 to "{}"
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "Not Found")
                    .body(body.toResponseBody(jsonMedia))
                    .build()
            }
            .build()
        val auth = SingleKeyAuthManager(client, object : TokenStore {
            override suspend fun saveTokens(tokens: OAuthTokens) {}
            override suspend fun loadTokens(): OAuthTokens = OAuthTokens("fake_access", "fake_refresh", expiresIn = 360000L)
            override suspend fun clearTokens() {}
            override suspend fun savePendingPkceVerifier(verifier: String) {}
            override suspend fun loadPendingPkceVerifier(): String? = null
        })
        return Triple(client, putRequests, PointTApiClient(client, auth))
    }

    private fun buildSpotDay(date: LocalDate, cheapStartHour: Int, cheapEndHour: Int): List<SpotPriceSlot> {
        val zone = SpotPriceClient.BERLIN_ZONE
        val dayStart = date.atStartOfDay(zone).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 18.50)
        return (0 until 24).map { h ->
            val spotEur = if (h in cheapStartHour..cheapEndHour) 20.0 else 180.0
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = spotEur,
                spotNetCtPerKwh = spotEur / 10.0,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(spotEur)
            )
        }
    }

    private fun testScheduler(hours: Double = 5.0, tempC: Double = 21.0) = SwitchProgramScheduler(
        SwitchScheduleConfig(
            targetOperationHoursPerDay = hours,
            temperatureSlider = HeatingTemperatureSlider(currentValueC = tempC)
        )
    )

    @Test
    fun `ScheduleChallengeStrings localization is non-blank across EN, DE, and ZH`() {
        for (lang in de.breast.auth.AppLanguage.entries) {
            val s = de.breast.ui.BreastI18n.challengeStringsFor(lang)
            assertTrue(s.modalTitleFormat.isNotBlank())
            assertTrue(s.currentHeader.isNotBlank())
            assertTrue(s.newHeader.isNotBlank())
            assertTrue(s.originBreastDb.isNotBlank())
            assertTrue(s.originManualHp.isNotBlank())
            assertTrue(s.originLegacyHp.isNotBlank())
            assertTrue(s.halfRunWarningFormat.isNotBlank())
            assertTrue(s.middayWarning.isNotBlank())
            assertTrue(s.keepCurrentBtn.isNotBlank())
            assertTrue(s.switchNewBtn.isNotBlank())
            assertTrue(s.keptToast.isNotBlank())
        }
    }

    @Test
    fun `AutoScheduleDaemon strict background enforces tomorrow once on Day-Ahead publish and deduplicates DB`() = runBlocking {
        val today = LocalDate.of(2026, 11, 15) // Sunday
        val tomorrow = LocalDate.of(2026, 11, 16) // Monday
        val todayStr = today.toString()
        val tomorrowStr = tomorrow.toString()

        val telemetryStore = InMemoryTelemetryStore()
        telemetryStore.recordEnforcedSchedule(
            EnforcedScheduleRecord(
                targetDate = todayStr,
                dayOfWeekCode = "Su",
                hcSignature = "135:comfort2;690:eco",
                startMinute = 135,
                endMinute = 690,
                durationMinutes = 555,
                targetTempC = 21.0,
                enforcedAtIso = "2026-11-14T13:05:00+01:00"
            )
        )

        val stateStore = object : ScheduleStateStore {
            var state = ScheduleSyncState(
                lastSyncedTodayDate = todayStr,
                appliedScheduleSignatures = mapOf("Su" to "135:comfort2;690:eco"),
                todayWindowSummary = "02:15 – 11:30  (9.3 h)"
            )
            override suspend fun loadState(): ScheduleSyncState = state
            override suspend fun saveState(state: ScheduleSyncState) { this.state = state }
        }

        val initialHpJson = """[{"dayOfWeek":"Su","setpoint":"comfort2","time":135},{"dayOfWeek":"Su","setpoint":"eco","time":690}]"""
        val (client, putRequests, pointT) = buildMockBoschEnv(initialHpJson)

        var currentSlots = buildSpotDay(today, 2, 11) + buildSpotDay(tomorrow, 1, 6)
        val spotClient = object : SpotPriceClient(client) {
            override suspend fun fetchDayAheadPrices(startDate: LocalDate, endDate: LocalDate, sources: List<SpotPriceSource>) = currentSlots
        }

        val daemon = AutoScheduleDaemon(
            spotClient = spotClient,
            pointTClient = pointT,
            scheduler = testScheduler(),
            stateStore = stateStore,
            telemetryStore = telemetryStore,
            dryRun = false
        )

        val res1 = daemon.runHourlyCheckCycle(
            now = ZonedDateTime.of(2026, 11, 15, 13, 10, 0, 0, SpotPriceClient.BERLIN_ZONE),
            forcePush = false,
            interactiveChallengeCheck = false
        )
        assertTrue("Tomorrow should be pushed in strict background when Day-Ahead arrives", res1.pushedToHeatPump)
        assertEquals(listOf(tomorrowStr), res1.syncedDates)
        assertTrue("DB must now hold ENFORCED schedule for $tomorrowStr", telemetryStore.getLatestEnforcedSchedule(tomorrowStr) != null)
        assertTrue("PUTs should execute for tomorrow switchProgram", putRequests.any { it.first.contains("/switchPrograms/A") })

        putRequests.clear()
        // Even if prices shift at 14:00, background MUST NOT challenge or overwrite already-enforced tomorrow!
        currentSlots = buildSpotDay(today, 2, 11) + buildSpotDay(tomorrow, 12, 17)
        val res2 = daemon.runHourlyCheckCycle(
            now = ZonedDateTime.of(2026, 11, 15, 14, 10, 0, 0, SpotPriceClient.BERLIN_ZONE),
            forcePush = false,
            interactiveChallengeCheck = false
        )
        assertFalse("Strict background must NOT re-push already-enforced $tomorrowStr", res2.pushedToHeatPump)
        assertTrue("Strict background must perform zero PUTs when dates are already in DB", putRequests.isEmpty())
    }

    @Test
    fun `AutoScheduleDaemon strict background pauses when live HP switch points differ from DB`() = runBlocking {
        val today = LocalDate.of(2026, 11, 15)
        val tomorrow = LocalDate.of(2026, 11, 16)
        val telemetryStore = InMemoryTelemetryStore()
        telemetryStore.recordEnforcedSchedule(
            EnforcedScheduleRecord(
                targetDate = today.toString(),
                dayOfWeekCode = "Su",
                hcSignature = "135:comfort2;690:eco",
                startMinute = 135,
                endMinute = 690,
                durationMinutes = 555,
                targetTempC = 21.0,
                enforcedAtIso = "2026-11-14T13:05:00+01:00"
            )
        )
        val stateStore = object : ScheduleStateStore {
            var state = ScheduleSyncState(
                lastSyncedTodayDate = today.toString(),
                appliedScheduleSignatures = mapOf("Su" to "135:comfort2;690:eco")
            )
            override suspend fun loadState(): ScheduleSyncState = state
            override suspend fun saveState(state: ScheduleSyncState) { this.state = state }
        }

        // HP has been manually changed on controller to 03:00-12:00 (180..720)
        val modifiedHpJson = """[{"dayOfWeek":"Su","setpoint":"comfort2","time":180},{"dayOfWeek":"Su","setpoint":"eco","time":720}]"""
        val (client, putRequests, pointT) = buildMockBoschEnv(modifiedHpJson)
        val spotClient = object : SpotPriceClient(client) {
            override suspend fun fetchDayAheadPrices(startDate: LocalDate, endDate: LocalDate, sources: List<SpotPriceSource>) =
                buildSpotDay(today, 2, 11) + buildSpotDay(tomorrow, 1, 6)
        }

        val daemon = AutoScheduleDaemon(
            spotClient = spotClient,
            pointTClient = pointT,
            scheduler = testScheduler(),
            stateStore = stateStore,
            telemetryStore = telemetryStore,
            dryRun = false
        )
        val res = daemon.runHourlyCheckCycle(
            now = ZonedDateTime.of(2026, 11, 15, 13, 15, 0, 0, SpotPriceClient.BERLIN_ZONE),
            forcePush = false,
            interactiveChallengeCheck = false
        )
        assertFalse("Background must abort before pushing when HP manually edited", res.pushedToHeatPump)
        assertTrue("Zero PUTs on manual HP adjustment", putRequests.isEmpty())
        assertTrue("manualAdjustmentDetected must be set", stateStore.loadState().manualAdjustmentDetected)
    }

    @Test
    fun `AutoScheduleDaemon foreground interactiveChallengeCheck detects MANUAL_OVERRIDE and enforces after confirmation`() = runBlocking {
        val today = LocalDate.of(2026, 11, 15) // Sunday
        val tomorrow = LocalDate.of(2026, 11, 16) // Monday
        val todayStr = today.toString()
        val tomorrowStr = tomorrow.toString()

        val telemetryStore = InMemoryTelemetryStore()
        telemetryStore.recordEnforcedSchedule(
            EnforcedScheduleRecord(
                targetDate = todayStr,
                dayOfWeekCode = "Su",
                hcSignature = "135:comfort2;690:eco",
                startMinute = 135,
                endMinute = 690,
                durationMinutes = 555,
                targetTempC = 21.0,
                enforcedAtIso = "2026-11-14T13:05:00+01:00"
            )
        )
        val stateStore = object : ScheduleStateStore {
            var state = ScheduleSyncState(
                lastSyncedTodayDate = todayStr,
                appliedScheduleSignatures = mapOf("Su" to "135:comfort2;690:eco")
            )
            override suspend fun loadState(): ScheduleSyncState = state
            override suspend fun saveState(state: ScheduleSyncState) { this.state = state }
        }

        val modifiedHpJson = """[{"dayOfWeek":"Su","setpoint":"comfort2","time":180},{"dayOfWeek":"Su","setpoint":"eco","time":720}]"""
        val (client, putRequests, pointT) = buildMockBoschEnv(modifiedHpJson)
        val spotClient = object : SpotPriceClient(client) {
            override suspend fun fetchDayAheadPrices(startDate: LocalDate, endDate: LocalDate, sources: List<SpotPriceSource>) =
                buildSpotDay(today, 12, 16) + buildSpotDay(tomorrow, 1, 6)
        }
        val daemon = AutoScheduleDaemon(
            spotClient = spotClient,
            pointTClient = pointT,
            scheduler = testScheduler(),
            stateStore = stateStore,
            telemetryStore = telemetryStore,
            dryRun = false
        )

        // Step 1: Foreground check before approval -> auto-syncs fresh tomorrow, raises MANUAL_OVERRIDE challenge for today!
        val resPrompt = daemon.runHourlyCheckCycle(
            now = ZonedDateTime.of(2026, 11, 15, 13, 15, 0, 0, SpotPriceClient.BERLIN_ZONE),
            forcePush = true,
            interactiveChallengeCheck = true,
            approvedChallengeDates = emptySet()
        )
        assertTrue("Fresh tomorrow without DB row should auto-enforce without modal", resPrompt.syncedDates.contains(tomorrowStr))
        assertFalse("Modified today must await user approval instead of pushing", resPrompt.syncedDates.contains(todayStr))
        val todayChallenge = resPrompt.pendingChallenges.firstOrNull { it.targetDate == todayStr }
        assertNotNull("Expected ScheduleChallenge for $todayStr", todayChallenge)
        assertEquals(CurrentScheduleSource.MANUAL_OVERRIDE, todayChallenge!!.currentSource)

        // Step 2: User clicks "Switch to New Schedule" -> approvedChallengeDates contains todayStr
        putRequests.clear()
        val resApproved = daemon.runHourlyCheckCycle(
            now = ZonedDateTime.of(2026, 11, 15, 13, 16, 0, 0, SpotPriceClient.BERLIN_ZONE),
            forcePush = true,
            interactiveChallengeCheck = true,
            approvedChallengeDates = setOf(todayStr)
        )
        assertTrue("Approved today challenge must now push to HP", resApproved.syncedDates.contains(todayStr))
        assertTrue("Switch program PUT must execute after user confirmation", putRequests.any { it.first.contains("/switchPrograms/A") })
        val history = telemetryStore.getEnforcedSchedules()
        assertEquals("Old DB row for $todayStr should be SUPERSEDED",
            1, history.count { it.targetDate == todayStr && it.status == EnforcedScheduleRecord.STATUS_SUPERSEDED })
        assertEquals("New DB row for $todayStr should be ENFORCED",
            1, history.count { it.targetDate == todayStr && it.status == EnforcedScheduleRecord.STATUS_ENFORCED })
    }

    @Test
    fun `AutoScheduleDaemon interactiveChallengeCheck emits BREAST_DB half-run challenge without overwriting HP`() = runBlocking {
        val today = LocalDate.of(2026, 11, 15) // Sunday
        val tomorrow = LocalDate.of(2026, 11, 16)
        val todayStr = today.toString()

        // Active BREAST DB window 00:00..06:00 (0..360); check at 09:30 (570 >= half-run 180, before midday 12:00)
        val dbSig = "0:comfort2;360:eco"
        val telemetryStore = InMemoryTelemetryStore()
        telemetryStore.recordEnforcedSchedule(
            EnforcedScheduleRecord(
                targetDate = todayStr,
                dayOfWeekCode = "Su",
                hcSignature = dbSig,
                startMinute = 0,
                endMinute = 360,
                durationMinutes = 360,
                targetTempC = 21.0,
                enforcedAtIso = "2026-11-14T13:00:00+01:00"
            )
        )
        val stateStore = object : ScheduleStateStore {
            var state = ScheduleSyncState(
                lastSyncedTodayDate = todayStr,
                appliedScheduleSignatures = mapOf("Su" to dbSig)
            )
            override suspend fun loadState(): ScheduleSyncState = state
            override suspend fun saveState(state: ScheduleSyncState) { this.state = state }
        }
        val hpJson = """[{"dayOfWeek":"Su","setpoint":"comfort2","time":0},{"dayOfWeek":"Su","setpoint":"eco","time":360}]"""
        val (client, putRequests, pointT) = buildMockBoschEnv(hpJson)
        val spotClient = object : SpotPriceClient(client) {
            override suspend fun fetchDayAheadPrices(startDate: LocalDate, endDate: LocalDate, sources: List<SpotPriceSource>) =
                buildSpotDay(today, 12, 16) + buildSpotDay(tomorrow, 1, 6)
        }
        val daemon = AutoScheduleDaemon(
            spotClient = spotClient,
            pointTClient = pointT,
            scheduler = testScheduler(),
            stateStore = stateStore,
            telemetryStore = telemetryStore,
            dryRun = false
        )

        val res = daemon.runHourlyCheckCycle(
            now = ZonedDateTime.of(2026, 11, 15, 9, 30, 0, 0, SpotPriceClient.BERLIN_ZONE),
            forcePush = true,
            interactiveChallengeCheck = true
        )
        val todayChallenge = res.pendingChallenges.firstOrNull { it.targetDate == todayStr }
        assertNotNull("Expected BREAST_DB challenge for $todayStr", todayChallenge)
        assertEquals(CurrentScheduleSource.BREAST_DB, todayChallenge!!.currentSource)
        assertTrue("Half-runtime warning flag must be true at 09:30 for 00:00-06:00", todayChallenge.isHalfRunTimeReached)
        assertFalse("Protected today must not be written before user confirms", res.syncedDates.contains(todayStr))
        assertTrue("Zero PUTs when only pending challenge exists and tomorrow empty/unaudited or ensure no Su write",
            putRequests.none { it.second.contains("12:00") })
    }

    @Test
    fun `AutoScheduleDaemon heals drifted todayWindowSummary when SwitchProgramScheduler protects live HP schedule`() = runBlocking {
        val today = LocalDate.of(2026, 11, 15) // Sunday
        val tomorrow = LocalDate.of(2026, 11, 16)
        val todayStr = today.toString()

        // Simulate the 07:59 bug state: state.todayWindowSummary had leaked 13:30-23:30, while HP & DB held 02:15-11:30
        val telemetryStore = InMemoryTelemetryStore()
        telemetryStore.recordEnforcedSchedule(
            EnforcedScheduleRecord(
                targetDate = todayStr,
                dayOfWeekCode = "Su",
                hcSignature = "135:comfort2;690:eco",
                startMinute = 135,
                endMinute = 690,
                durationMinutes = 555,
                targetTempC = 21.0,
                summaryText = "02:15 – 11:30  (9.3 h)\nTarget 21.0 °C",
                enforcedAtIso = "2026-11-14T13:05:00+01:00"
            )
        )
        val stateStore = object : ScheduleStateStore {
            var state = ScheduleSyncState(
                lastSyncedTodayDate = todayStr,
                appliedScheduleSignatures = mapOf("Su" to "135:comfort2;690:eco"),
                todayWindowSummary = "13:30 – 23:30  (10.0 h)"
            )
            override suspend fun loadState(): ScheduleSyncState = state
            override suspend fun saveState(state: ScheduleSyncState) { this.state = state }
        }
        val liveHpJson = """[{"dayOfWeek":"Su","setpoint":"comfort2","time":135},{"dayOfWeek":"Su","setpoint":"eco","time":690}]"""
        val (client, _, pointT) = buildMockBoschEnv(liveHpJson)
        val spotClient = object : SpotPriceClient(client) {
            override suspend fun fetchDayAheadPrices(startDate: LocalDate, endDate: LocalDate, sources: List<SpotPriceSource>) =
                buildSpotDay(today, 13, 22) + buildSpotDay(tomorrow, 1, 6)
        }
        val daemon = AutoScheduleDaemon(
            spotClient = spotClient,
            pointTClient = pointT,
            scheduler = testScheduler(),
            stateStore = stateStore,
            telemetryStore = telemetryStore,
            dryRun = false
        )

        val res = daemon.runHourlyCheckCycle(
            now = ZonedDateTime.of(2026, 11, 15, 13, 30, 0, 0, SpotPriceClient.BERLIN_ZONE),
            forcePush = true,
            interactiveChallengeCheck = false
        )
        assertFalse("Midday-protected today must not be in syncedDates", res.syncedDates.contains(todayStr))
        val healedSummary = stateStore.loadState().todayWindowSummary.orEmpty()
        assertTrue("Drifted todayWindowSummary must heal to DB/live 02:15 – 11:30 (was: $healedSummary)",
            healedSummary.startsWith("02:15"))
    }

    @Test
    fun `AutoScheduleDaemon reconcileStateForDay promotes yesterday tomorrow slot and clears stale dates`() {
        val yesterdayState = ScheduleSyncState(
            lastSyncedTodayDate = "2026-11-18",
            todayWindowSummary = "03:00 – 08:00  (5.0 h)",
            todayPhysicsBreakdown = "Nov18 Physics",
            todayWindowEndMinute = 480,
            lastSyncedTomorrowDate = "2026-11-19",
            tomorrowWindowSummary = "01:30 – 06:30  (5.0 h)",
            tomorrowPhysicsBreakdown = "Nov19 Physics",
            tomorrowWindowEndMinute = 390
        )

        val rolled = AutoScheduleDaemon.reconcileStateForDay(
            state = yesterdayState,
            todayStr = "2026-11-19",
            tomorrowStr = "2026-11-20"
        )
        assertEquals("2026-11-19", rolled.lastSyncedTodayDate)
        assertEquals("01:30 – 06:30  (5.0 h)", rolled.todayWindowSummary)
        assertEquals("Nov19 Physics", rolled.todayPhysicsBreakdown)
        assertEquals(390, rolled.todayWindowEndMinute)
        assertNull("Yesterday's tomorrow must clear until Nov 20 publishes", rolled.lastSyncedTomorrowDate)
        assertNull(rolled.tomorrowWindowSummary)
        assertNull(rolled.tomorrowPhysicsBreakdown)

        // If neither yesterday's tomorrow nor DB has Nov 19, Nov 18 must be cleared instead of sticking
        val staleOnlyNov18 = yesterdayState.copy(lastSyncedTomorrowDate = "2026-11-18")
        val cleared = AutoScheduleDaemon.reconcileStateForDay(
            state = staleOnlyNov18,
            todayStr = "2026-11-19",
            tomorrowStr = "2026-11-20"
        )
        assertNull(cleared.lastSyncedTodayDate)
        assertNull(cleared.todayWindowSummary)
        assertNull(cleared.lastSyncedTomorrowDate)
    }

    @Test
    fun `AutoScheduleDaemon morning early return before 12h rolls over Nov 18 state to Nov 19`() = runBlocking {
        val nov19 = LocalDate.of(2026, 11, 19)
        val nov19Str = nov19.toString()

        val telemetryStore = InMemoryTelemetryStore()
        telemetryStore.recordEnforcedSchedule(
            EnforcedScheduleRecord(
                targetDate = nov19Str,
                dayOfWeekCode = "Th",
                hcSignature = "90:comfort2;390:eco",
                startMinute = 90,
                endMinute = 390,
                durationMinutes = 300,
                targetTempC = 21.0,
                summaryText = "01:30 – 06:30  (5.0 h)",
                physicsBreakdown = "Nov19 Physics",
                enforcedAtIso = "2026-11-18T13:05:00+01:00"
            )
        )
        val stateStore = object : ScheduleStateStore {
            var state = ScheduleSyncState(
                lastSyncedTodayDate = "2026-11-18",
                todayWindowSummary = "03:00 – 08:00  (5.0 h)",
                lastSyncedTomorrowDate = nov19Str,
                tomorrowWindowSummary = "01:30 – 06:30  (5.0 h)",
                tomorrowPhysicsBreakdown = "Nov19 Physics",
                tomorrowWindowEndMinute = 390,
                appliedScheduleSignatures = mapOf("Th" to "90:comfort2;390:eco")
            )
            override suspend fun loadState(): ScheduleSyncState = state
            override suspend fun saveState(state: ScheduleSyncState) { this.state = state }
        }

        val (client, putRequests, pointT) = buildMockBoschEnv(
            initialHcPointsJson = """[{"dayOfWeek":"Th","setpoint":"comfort2","time":90},{"dayOfWeek":"Th","setpoint":"eco","time":390}]"""
        )
        val spotClient = object : SpotPriceClient(client) {
            override suspend fun fetchDayAheadPrices(startDate: LocalDate, endDate: LocalDate, sources: List<SpotPriceSource>) =
                emptyList<SpotPriceSlot>()
        }
        val daemon = AutoScheduleDaemon(
            spotClient = spotClient,
            pointTClient = pointT,
            scheduler = testScheduler(),
            stateStore = stateStore,
            telemetryStore = telemetryStore,
            dryRun = false
        )

        // At 09:56 CET on Nov 19, background cron hits early return (today in DB, tomorrow Day-Ahead < 12:00)
        val res = daemon.runHourlyCheckCycle(
            now = ZonedDateTime.of(2026, 11, 19, 9, 56, 0, 0, SpotPriceClient.BERLIN_ZONE),
            forcePush = false,
            interactiveChallengeCheck = false
        )
        assertFalse(res.checkedSpotApi)
        assertTrue(putRequests.isEmpty())
        val updated = stateStore.loadState()
        assertEquals(nov19Str, updated.lastSyncedTodayDate)
        assertEquals("01:30 – 06:30  (5.0 h)", updated.todayWindowSummary)
        assertEquals("Nov19 Physics", updated.todayPhysicsBreakdown)
        assertNull(updated.lastSyncedTomorrowDate)
        assertNull(updated.tomorrowWindowSummary)
    }

    @Test
    fun `extractCleanScreedReturnTempC excludes DHW coil spikes and prevents 0-percent modulation collapse`() {
        val snaps = listOf(
            HeatPumpTelemetrySnapshot(
                timestampIso = "2026-11-25T10:45:00Z",
                epochSeconds = 1_795_603_500L,
                outdoorTempC = 2.6,
                supplyTempC = 33.4,
                returnTempC = 25.4,
                condenserTempC = 34.7,
                setpointTempC = 22.0,
                modulationPct = 81.0,
                demand = "frost",
                chStatus = "on"
            ),
            HeatPumpTelemetrySnapshot(
                timestampIso = "2026-11-25T12:08:00Z",
                epochSeconds = 1_795_608_480L,
                outdoorTempC = 2.6,
                supplyTempC = 26.0,
                returnTempC = 42.2,
                condenserTempC = 46.3,
                setpointTempC = 22.0,
                modulationPct = 48.0,
                demand = "dhw",
                chStatus = "on",
                dhwTempC = 45.1
            ),
            // Post-DHW purge frame where demand cleared briefly but hot coil still has ret > sup + 1.5
            HeatPumpTelemetrySnapshot(
                timestampIso = "2026-11-25T12:20:00Z",
                epochSeconds = 1_795_609_200L,
                outdoorTempC = 2.6,
                supplyTempC = 26.0,
                returnTempC = 31.0,
                condenserTempC = 33.0,
                setpointTempC = 22.0,
                modulationPct = 0.0,
                demand = null,
                chStatus = "on"
            )
        )

        val cleanRet = HeatPumpTelemetrySnapshot.extractCleanScreedReturnTempC(snaps)
        assertEquals(25.4, cleanRet!!, 1e-3)

        // Even if a contaminated 46.9°C DHW return reaches HolisticScheduleOptimizer directly, it must be rejected
        val date = LocalDate.of(2026, 11, 26)
        val slots = buildSpotDay(date, 0, 7)
        val weather = (0 until 24).map { h ->
            HourlyWeatherForecast(String.format(java.util.Locale.US, "2026-11-26T%02d:00", h), 1.0)
        }
        val opt = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 22.0,
                targetDailyRuntimeHours = 8.0,
                liveStartingReturnTempC = 46.9,
                liveOutdoorTempC = 1.0,
                preference = OptimizationPreference.BALANCED
            )
        )
        val plan = opt.buildSchedule(date, slots, weather)!!
        assertTrue(
            "Optimizer must reject 46.9°C DHW return and predict real CH modulation (> 40%, was ${plan.estimatedModulationPct}%)",
            plan.estimatedModulationPct > 40.0
        )
        assertTrue(
            "Optimizer must predict real CH electricity (> 2.0 kWh, was ${plan.estimatedElectricityKwh})",
            plan.estimatedElectricityKwh > 2.0
        )
    }

    @Test
    fun `HolisticScheduleOptimizer extends DHW window in freezing weather with cold tank and labels Sunday disinfection`() {
        val tomorrow = LocalDate.now(SpotPriceClient.BERLIN_ZONE).plusDays(1)
        val slots = buildSpotDay(tomorrow, 11, 15)
        val freezingWeather = (0 until 24).map { h ->
            HourlyWeatherForecast(String.format(java.util.Locale.US, "%sT%02d:00", tomorrow, h), -0.5)
        }
        val opt = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 22.0,
                targetDailyRuntimeHours = 8.0,
                decoupleDhwScheduleEnabled = true,
                dhwModelingEnabled = true,
                thermalDisinfectionEnabled = false,
                liveDhwTankTempC = 37.4,
                preference = OptimizationPreference.BALANCED
            )
        )
        val plan = opt.buildSchedule(tomorrow, slots, freezingWeather)!!
        assertEquals("Freezing DHW schedule must be a single contiguous block", 1, plan.dhwWindows.size)
        val dhwMin = plan.dhwWindows.sumOf { it.durationMinutes }
        assertTrue(
            "Freezing weather (-0.5°C) with cold 37.4°C tank must extend DHW window to 165..195 min (was $dhwMin min)",
            dhwMin in 165..195
        )

        // Sunday thermal disinfection must NOT claim '37.4°C satisfied'
        val sunday = LocalDate.of(2026, 11, 29)
        val sunSlots = buildSpotDay(sunday, 2, 10)
        val sunWeather = (0 until 24).map { h ->
            HourlyWeatherForecast(String.format(java.util.Locale.US, "2026-11-29T%02d:00", h), -0.5)
        }
        val sunOpt = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 22.0,
                targetDailyRuntimeHours = 8.0,
                decoupleDhwScheduleEnabled = true,
                dhwModelingEnabled = true,
                thermalDisinfectionEnabled = true,
                liveDhwTankTempC = 37.4,
                preference = OptimizationPreference.BALANCED
            )
        )
        val sunPlan = sunOpt.buildSchedule(sunday, sunSlots, sunWeather)!!
        val breakdown = sunPlan.physicsBreakdown.orEmpty()
        assertFalse("Sunday breakdown must not claim 37.4°C satisfied", breakdown.contains("37.4°C satisfied"))
        assertTrue("Sunday breakdown must reference Sunday Thermal Disinfection", breakdown.contains("Sunday Thermal Disinfection"))
    }

    @Test
    fun `AdaptivePowerObserver filters by Berlin local date and enforces monotonic lastLearnedPowerDate`() = runBlocking {
        val store = object : PowerParametersStore {
            override var estimatedPowerKw: Double = 0.60
            override var learnedPowerCycleCount: Int = 10
            override var lastLearnedPowerDate: String? = "2026-11-28"
            override val parasiticBaselinePowerKw: Double = 0.045
        }
        val observer = AdaptivePowerObserver()

        // Attempting to incorporate older date (2026-11-27) after 2026-11-28 must NOT overwrite date or increment cycles
        observer.observeCycle(
            date = "2026-11-27",
            activeHeatingHours = 8.0,
            recordedEnergyKwh = 5.0,
            averageModulationPct = 60.0,
            store = store,
            applyToStore = true,
            forceUpdate = false
        )
        assertEquals("lastLearnedPowerDate must stay monotonic at 2026-11-28", "2026-11-28", store.lastLearnedPowerDate)
        assertEquals("Cycle count must not increment for older date", 10, store.learnedPowerCycleCount)

        // Berlin local date check: 2026-11-28T23:30:00Z is 2026-11-29 00:30 CET -> belongs to 2026-11-29, not 2026-11-28
        val ep0 = java.time.Instant.parse("2026-11-28T23:30:00Z").epochSecond
        val snaps = (0 until 6).map { i ->
            val ep = ep0 + i * 900L
            HeatPumpTelemetrySnapshot(
                timestampIso = java.time.Instant.ofEpochSecond(ep).toString(),
                epochSeconds = ep,
                outdoorTempC = 1.0,
                supplyTempC = 30.0,
                returnTempC = 25.0,
                setpointTempC = 22.0,
                modulationPct = 60.0,
                demand = "frost",
                chStatus = "on"
            )
        }
        val res = observer.performOnlineCalibration(
            targetDate = LocalDate.of(2026, 11, 29),
            snapshots = snaps,
            store = store,
            applyToStore = true
        )
        assertNotNull("Snapshots starting 2026-11-28T23:30Z (00:30 CET) must match Berlin date 2026-11-29", res)
        assertEquals("2026-11-29", store.lastLearnedPowerDate)
        assertEquals(11, store.learnedPowerCycleCount)
    }

    @Test
    fun `HolisticScheduleOptimizer avoids excessive 22h inter-day off-gap in freezing frost-risk weather`() {
        val date = LocalDate.of(2026, 11, 28)
        val zone = SpotPriceClient.BERLIN_ZONE
        val dayStart = date.atStartOfDay(zone).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 21.01)

        // Slightly cheaper 06:00-15:00 (22h gap from yesterday's 07:30 end) vs 00:00-09:00 (16.5h gap)
        val slots = (0 until 24).map { h ->
            val spotEur = when (h) {
                in 6..15 -> 120.0
                in 0..5 -> 135.0
                else -> 190.0
            }
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = spotEur,
                spotNetCtPerKwh = spotEur / 10.0,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(spotEur)
            )
        }
        val freezingWeather = (0 until 24).map { h ->
            HourlyWeatherForecast(String.format(java.util.Locale.US, "2026-11-28T%02d:00", h), 0.5)
        }
        val opt = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 22.0,
                targetDailyRuntimeHours = 8.0,
                previousDayWindowEndMinute = 450, // 07:30 yesterday
                maxAllowedInterDayOffHours = 16.0,
                preference = OptimizationPreference.BALANCED
            )
        )
        val plan = opt.buildSchedule(date, slots, freezingWeather)!!
        val startMin = plan.heatingWindows.first().startMinutes
        val offGapHours = ((1440 - 450) + startMin) / 60.0
        assertTrue(
            "In freezing weather (0.5°C), inter-day gap must stay near <= 18h instead of 22h (was ${offGapHours}h, start=${startMin / 60}:${startMin % 60})",
            offGapHours <= 18.0
        )
    }

    @Test
    fun `ControlUnitSimulator models freezing-fog icing derating and triggers Stage-1 eHeater on sustained sub-zero cold start`() {
        val sim = ControlUnitSimulator(
            buildingLossKwPerK = 0.160,
            screedThermalMassKwhPerK = 5.0,
            indoorThermalMassKwhPerK = 8.5,
            calibratedModAt10C = 43.4,
            calibratedModSlopePerK = 5.8,
            comfortRoomTempC = 22.0,
            estimatedElectricalPowerKw = 0.56
        )

        // Mild weather has zero derating; freezing-fog band (-0.5°C) applies icing + ambient derating
        assertEquals(1.0, sim.computeCompressorThermalDerating(4.0), 1e-6)
        assertTrue("Icing band at -0.5°C should derate compressor thermal output below 0.85",
            sim.computeCompressorThermalDerating(-0.5) < 0.85)

        val prices = DoubleArray(96) { 45.0 }

        // Case 1: Sub-zero cold start (-0.5°C) from cool screed (23.1°C) -> triggers Stage-1 eHeater
        val subZeroTemps = DoubleArray(24) { -0.5 }
        val coldRes = sim.simulateSchedule(
            comfortStartMinute = 120,
            comfortEndMinute = 690,
            hourlyTemps = subZeroTemps,
            slotGrossCtPerKwh = prices,
            initialReturnTempC = 23.1
        )
        assertTrue("Sustained sub-zero cold start must trigger Stage-1 eHeater (got ${coldRes.eheaterElectricityKwh} kWh)",
            coldRes.eheaterElectricityKwh >= 1.5)
        assertTrue("eHeater active minutes must be >= 30 min (got ${coldRes.eheaterMinutes})",
            coldRes.eheaterMinutes >= 30)

        // Case 2: Above-freezing daytime start (+1.8°C) -> zero eHeater
        val mildColdTemps = DoubleArray(24) { 1.8 }
        val warmRes = sim.simulateSchedule(
            comfortStartMinute = 540,
            comfortEndMinute = 1020,
            hourlyTemps = mildColdTemps,
            slotGrossCtPerKwh = prices,
            initialReturnTempC = 23.1
        )
        assertEquals("Above-freezing (+1.8°C) start must not trigger eHeater", 0.0, warmRes.eheaterElectricityKwh, 1e-6)
    }

    @Test
    fun `HolisticScheduleOptimizer shifts away from sub-zero pre-dawn eHeater trap into warmer daytime window`() {
        val date = LocalDate.of(2026, 11, 24) // Tuesday (non-Sunday)
        val zone = SpotPriceClient.BERLIN_ZONE
        val dayStart = date.atStartOfDay(zone).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 21.01)

        // Pre-dawn (00:00-07:00) is ~5.5 ct/kWh cheaper gross, but sub-zero (-0.6°C) triggering eHeater;
        // Daytime (09:00-17:00) is +2.0°C (zero eHeater) at moderately higher spot price
        val slots = (0 until 24).map { h ->
            val spotEur = when (h) {
                in 0..7 -> 160.0   // ~44.5 ct gross
                in 8..17 -> 205.0  // ~49.8 ct gross
                else -> 250.0      // ~55.2 ct gross
            }
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = spotEur,
                spotNetCtPerKwh = spotEur / 10.0,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(spotEur)
            )
        }
        val weather = (0 until 24).map { h ->
            val tempC = when (h) {
                in 0..7 -> -0.6
                in 8..16 -> 2.2
                else -> 0.5
            }
            HourlyWeatherForecast(String.format(java.util.Locale.US, "2026-11-24T%02d:00", h), tempC)
        }
        val opt = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 22.0,
                targetDailyRuntimeHours = 8.0,
                buildingLossKwPerK = 0.160,
                calibratedModulationAt10C = 43.4,
                calibratedModulationSlopePerK = 5.8,
                estimatedPowerKw = 0.56,
                liveStartingReturnTempC = 23.0,
                preference = OptimizationPreference.BALANCED
            )
        )
        val plan = opt.buildSchedule(date, slots, weather)!!
        val win = plan.heatingWindows.first()
        assertTrue(
            "Optimizer must avoid sub-zero pre-dawn eHeater trap and start in warmer daytime (>= 07:00, was ${win.startMinutes / 60}:${win.startMinutes % 60})",
            win.startMinutes >= 420
        )
    }

    @Test
    fun `SetbackSliderStrings are non-blank and well-formatted across EN, DE, ZH`() {
        for (lang in de.breast.auth.AppLanguage.entries) {
            val s = de.breast.ui.BreastI18n.setbackSliderStringsFor(lang)
            assertTrue("Label blank for $lang", s.setbackTargetLabel.isNotBlank())
            assertTrue("Desc blank for $lang", s.setbackTargetDesc.isNotBlank())
            assertTrue("Toast blank for $lang", String.format(s.setbackPushedToastFormat, 19.5).contains("19"))
            assertTrue("Synced format blank for $lang", String.format(s.setbackSyncedFromHpFormat, 19.5).contains("19"))
        }
    }

    @Test
    fun `ControlUnitSimulator higher setback temperature reduces sub-zero eHeater consumption`() {
        val prices = DoubleArray(96) { 45.0 }
        val subZeroTemps = DoubleArray(24) { -0.5 }

        // Deep 17.0°C setback allows screed return temp to drop before 06:00 comfort ramp -> trips eHeater
        val deepSetbackSim = ControlUnitSimulator(
            buildingLossKwPerK = 0.160,
            screedThermalMassKwhPerK = 5.0,
            indoorThermalMassKwhPerK = 8.5,
            calibratedModAt10C = 43.4,
            calibratedModSlopePerK = 5.8,
            comfortRoomTempC = 22.0,
            setbackRoomTempC = 17.0,
            estimatedElectricalPowerKw = 0.56
        )
        val deepRes = deepSetbackSim.simulateSchedule(
            comfortStartMinute = 360,
            comfortEndMinute = 840,
            hourlyTemps = subZeroTemps,
            slotGrossCtPerKwh = prices,
            initialReturnTempC = null
        )

        // Warm 19.5°C setback keeps screed closer to comfort target -> avoids or sharply cuts Stage-1 eHeater
        val warmSetbackSim = ControlUnitSimulator(
            buildingLossKwPerK = 0.160,
            screedThermalMassKwhPerK = 5.0,
            indoorThermalMassKwhPerK = 8.5,
            calibratedModAt10C = 43.4,
            calibratedModSlopePerK = 5.8,
            comfortRoomTempC = 22.0,
            setbackRoomTempC = 19.5,
            estimatedElectricalPowerKw = 0.56
        )
        val warmRes = warmSetbackSim.simulateSchedule(
            comfortStartMinute = 360,
            comfortEndMinute = 840,
            hourlyTemps = subZeroTemps,
            slotGrossCtPerKwh = prices,
            initialReturnTempC = null
        )

        assertTrue(
            "Raising setback from 17.0°C to 19.5°C must reduce sub-zero eHeater consumption (deep=${deepRes.eheaterElectricityKwh} kWh, warm=${warmRes.eheaterElectricityKwh} kWh)",
            warmRes.eheaterElectricityKwh < deepRes.eheaterElectricityKwh
        )
    }

    @Test
    fun `HolisticScheduleOptimizer expands runtime corridor in sub-zero weather while respecting BUDGET lock`() {
        val date = LocalDate.of(2026, 11, 30) // Monday
        val zone = SpotPriceClient.BERLIN_ZONE
        val dayStart = date.atStartOfDay(zone).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 21.01)

        val slots = (0 until 24).map { h ->
            val spotEur = if (h in 0..11) 140.0 else 210.0
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = spotEur,
                spotNetCtPerKwh = spotEur / 10.0,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(spotEur)
            )
        }
        val subZeroWeather = (0 until 24).map { h ->
            HourlyWeatherForecast(String.format(java.util.Locale.US, "2026-11-30T%02d:00", h), -0.8)
        }

        // BALANCED mode at -0.8°C with 8.0h target -> automatically expands floor to >= 10.0h
        val balancedOpt = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 22.0,
                setbackTempC = 19.5,
                targetDailyRuntimeHours = 8.0,
                preference = OptimizationPreference.BALANCED
            )
        )
        val balancedPlan = balancedOpt.buildSchedule(date, slots, subZeroWeather)!!
        val balancedHours = balancedPlan.plannedOperationMinutes / 60.0
        assertTrue(
            "Sub-zero BALANCED mode must expand runtime corridor to >= 10.0h (was ${balancedHours}h)",
            balancedHours >= 10.0 - 1e-6
        )
        assertTrue(
            "Physics audit must document Sub-Zero Anti-eHeater Expansion",
            balancedPlan.physicsBreakdown.orEmpty().contains("Sub-Zero Anti-eHeater Expansion")
        )
        assertTrue(
            "Physics audit must report configured setback temp 19.5°C",
            balancedPlan.physicsBreakdown.orEmpty().contains("19.5°C")
        )

        // BUDGET mode must preserve strict 8.0h target lock
        val budgetOpt = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 22.0,
                setbackTempC = 19.5,
                targetDailyRuntimeHours = 8.0,
                preference = OptimizationPreference.BUDGET
            )
        )
        val budgetPlan = budgetOpt.buildSchedule(date, slots, subZeroWeather)!!
        assertEquals(
            "BUDGET mode must strictly preserve 8.0h target lock even in sub-zero weather",
            8.0,
            budgetPlan.plannedOperationMinutes / 60.0,
            1e-6
        )
    }

    @Test
    fun `EheaterSettingsStrings are non-blank across EN, DE, ZH`() {
        for (lang in de.breast.auth.AppLanguage.entries) {
            val s = de.breast.ui.BreastI18n.eheaterSettingsFor(lang)
            assertTrue("Title blank for $lang", s.sectionTitle.isNotBlank())
            assertTrue("Desc blank for $lang", s.sectionDesc.isNotBlank())
            assertTrue("Switch blank for $lang", s.enabledSwitchLabel.isNotBlank())
            assertTrue("Bivalence blank for $lang", s.bivalenceLabel.isNotBlank())
            assertTrue("PowerCap blank for $lang", s.powerCapLabel.isNotBlank())
            assertTrue("PowerCapOff blank for $lang", s.powerCapOffLabel.isNotBlank())
            assertTrue("Delay blank for $lang", s.delayKMinLabel.isNotBlank())
        }
    }

    @Test
    fun `HolisticScheduleOptimizer keeps cheap midnight sub-zero window when hardware Bivalenzpunkt locks out eHeater`() {
        val date = LocalDate.of(2026, 11, 30)
        val zone = SpotPriceClient.BERLIN_ZONE
        val dayStart = date.atStartOfDay(zone).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 21.01)

        // Nov 30 price curve: 00:00-05:59 is ~48 ct gross vs daytime ~60-62 ct gross (~13 ct/kWh cheaper)
        val slots = (0 until 24).map { h ->
            val spotEur = when (h) {
                in 0..5 -> 185.0   // ~48 ct gross
                in 6..19 -> 290.0  // ~60.5 ct gross
                else -> 210.0      // ~51 ct gross
            }
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = spotEur,
                spotNetCtPerKwh = spotEur / 10.0,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(spotEur)
            )
        }
        // Night is -0.8°C, daytime rises to +1.2°C (avg ~0.2°C)
        val weather = (0 until 24).map { h ->
            val t = if (h in 0..7) -0.8 else if (h in 10..17) 1.2 else 0.1
            HourlyWeatherForecast(String.format(java.util.Locale.US, "2026-11-30T%02d:00", h), t)
        }

        val opt = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 22.0,
                setbackTempC = 20.0,
                targetDailyRuntimeHours = 10.0,
                buildingLossKwPerK = 0.160,
                calibratedModulationAt10C = 43.4,
                calibratedModulationSlopePerK = 5.8,
                estimatedPowerKw = 0.69,
                liveStartingReturnTempC = 25.1,
                previousDayWindowEndMinute = 690, // Previous day ended at 11:30
                preference = OptimizationPreference.BALANCED,
                eheaterEnabled = true,
                eheaterBivalenceTempC = -6.0,
                eheaterMaxPowerWithCompKw = 2.0,
                eheaterDelayKMin = 500
            )
        )
        val plan = opt.buildSchedule(date, slots, weather)!!
        val win = plan.heatingWindows.first()
        assertTrue(
            "With Bivalenzpunkt=-6°C locking out eHeater at -0.8°C, optimizer must capture cheap midnight valley (start <= 01:00, was ${win.startMinutes / 60}:${win.startMinutes % 60})",
            win.startMinutes <= 60
        )
        val audit = plan.physicsBreakdown.orEmpty()
        assertTrue("Physics audit must display configured Bivalence <= -6°C, Cap 2 kW, Delay 500 K·min",
            audit.contains("Bivalence <= -6°C") && audit.contains("Cap 2 kW") && audit.contains("Delay 500 K·min"))
        assertTrue("Physics audit must NOT report eHeater kWh when Bivalenzpunkt=-6°C",
            !audit.contains("CH Aux Electric Heater (eHeater, COP 1.0)"))
    }

    @Test
    fun `HolisticScheduleOptimizer never splits DHW into short 60-min windows on dual-trough days`() {
        val date = LocalDate.of(2026, 12, 2) // Wednesday dual-trough price day
        val dayStart = date.atStartOfDay(SpotPriceClient.BERLIN_ZONE).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 21.01)

        // Two equally cheap troughs (04:00-06:00 and 12:00-15:00) that previously triggered Strategy B split
        val slots = (0 until 24).map { h ->
            val net = when (h) {
                in 4..5, in 12..14 -> 10.0
                else -> 22.0
            }
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = net * 10.0,
                spotNetCtPerKwh = net,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(net * 10.0)
            )
        }
        val weather = (0 until 24).map { h ->
            HourlyWeatherForecast(String.format(java.util.Locale.US, "2026-12-02T%02d:00", h), 5.5)
        }
        val opt = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 22.0,
                targetDailyRuntimeHours = 10.0,
                decoupleDhwScheduleEnabled = true,
                dhwModelingEnabled = true,
                liveDhwTankTempC = 43.0,
                preference = OptimizationPreference.BUDGET
            )
        )
        val plan = opt.buildSchedule(date, slots, weather)!!
        assertEquals("Must schedule exactly 1 contiguous DHW window (no wasted 60-min split)", 1, plan.dhwWindows.size)
        val dur = plan.dhwWindows.first().durationMinutes
        assertTrue("Single contiguous DHW window must be >= 150 min to clear ~75-min coil warmup lag (was $dur min)", dur >= 150)
        assertTrue("Physics audit should report 75 min coil lag", plan.physicsBreakdown.orEmpty().contains("Coil Lag 75 min"))
    }

    @Test
    fun `SetbackHeatLossEstimator rejects null modulation and short post-compressor cycling gaps during raised eco setback`() {
        val estimator = SetbackHeatLossEstimator(
            floorScreedCapacityKwhPerK = 4.8,
            defaultIndoorTempC = 21.5,
            targetSetpointTempC = 21.5,
            minDurationHours = 2.0,
            skipInitialTransitionMinutes = 30,
            latitude = 52.5200,
            longitude = 13.4050,
            minHoursAfterSunset = 2.0,
            enforceNocturnalOnly = true
        )

        val baseSec = 1796581200L // 2026-12-06 18:20:00 UTC (19:20 CET, strictly nocturnal)

        // Case A: Missing modulation (null) must NOT be treated as 0% compressor
        val nullModSnaps = (0 until 12).map { i ->
            val ret = 25.0 - (i * 0.25) * 0.30
            HeatPumpTelemetrySnapshot(
                timestampIso = "2026-12-06T18:20:00Z",
                epochSeconds = baseSec + i * 900L,
                outdoorTempC = 2.6,
                supplyTempC = ret,
                returnTempC = ret,
                modulationPct = null,
                setpointTempC = 19.5
            )
        }
        assertNull("Snapshots with null modulationPct must be rejected (require strict 0% compressor)",
            estimator.estimateBuildingHeatLoss(nullModSnaps))

        // Case B: Short 1.5h 0%-mod gap squeezed between evening eco=19.5°C compressor pulses (Dec 6 pattern)
        val cyclingSnaps = mutableListOf<HeatPumpTelemetrySnapshot>()
        // 18:05 UTC: compressor active at 35%
        cyclingSnaps.add(
            HeatPumpTelemetrySnapshot("2026-12-06T18:05:00Z", baseSec - 900L, outdoorTempC = 2.6,
                supplyTempC = 29.5, returnTempC = 26.8, modulationPct = 35.0, demand = "ch", chStatus = "on", setpointTempC = 19.5)
        )
        // 18:20..19:50 UTC (1.5h @ 0% mod): steep post-burst pipe-flush drop 26.8 -> 25.2°C
        for (i in 0..6) {
            val ret = 26.8 - i * (1.6 / 6.0)
            cyclingSnaps.add(
                HeatPumpTelemetrySnapshot("2026-12-06T18:20:00Z", baseSec + i * 900L, outdoorTempC = 2.6,
                    supplyTempC = ret, returnTempC = ret, modulationPct = 0.0, demand = "idle", chStatus = "off", setpointTempC = 19.5)
            )
        }
        // 20:05 UTC: compressor turns back on to hold 19.5°C setback
        cyclingSnaps.add(
            HeatPumpTelemetrySnapshot("2026-12-06T20:05:00Z", baseSec + 7 * 900L, outdoorTempC = 2.6,
                supplyTempC = 29.0, returnTempC = 25.3, modulationPct = 30.0, demand = "ch", chStatus = "on", setpointTempC = 19.5)
        )
        assertNull("Short 1.5h post-compressor pause between eco=19.5°C cycles must be rejected after 30-min settling trim",
            estimator.estimateBuildingHeatLoss(cyclingSnaps))
    }

    @Test
    fun `SetbackHeatLossEstimator trims 30-min post-compressor pipe transient on long zero-mod nocturnal decay`() {
        val estimator = SetbackHeatLossEstimator(
            floorScreedCapacityKwhPerK = 4.8,
            defaultIndoorTempC = 21.5,
            targetSetpointTempC = 21.5,
            minDurationHours = 2.0,
            skipInitialTransitionMinutes = 30,
            latitude = 52.5200,
            longitude = 13.4050,
            minHoursAfterSunset = 2.0,
            enforceNocturnalOnly = true
        )

        val baseSec = 1796581200L // 2026-12-06 18:20:00 UTC (nocturnal)
        val snaps = mutableListOf<HeatPumpTelemetrySnapshot>()

        // Active compressor pulse just before shutoff
        snaps.add(
            HeatPumpTelemetrySnapshot("2026-12-06T18:05:00Z", baseSec - 900L, outdoorTempC = 2.0,
                supplyTempC = 30.0, returnTempC = 26.8, modulationPct = 40.0, demand = "ch", chStatus = "on", setpointTempC = 19.5)
        )
        // First 30 min (t = 0, 15m): steep hydraulic pipe-flush transient 26.8 -> 25.9 -> 25.4
        snaps.add(
            HeatPumpTelemetrySnapshot("2026-12-06T18:20:00Z", baseSec, outdoorTempC = 2.0,
                supplyTempC = 26.8, returnTempC = 26.8, modulationPct = 0.0, demand = "idle", chStatus = "off", setpointTempC = 19.5)
        )
        snaps.add(
            HeatPumpTelemetrySnapshot("2026-12-06T18:35:00Z", baseSec + 900L, outdoorTempC = 2.0,
                supplyTempC = 25.9, returnTempC = 25.9, modulationPct = 0.0, demand = "idle", chStatus = "off", setpointTempC = 19.5)
        )
        // Next 3.0 hours (t = 30m .. 210m): clean steady passive decay at 0.25 K/h from 25.4°C -> 24.65°C
        for (i in 0..12) {
            val tSec = baseSec + 1800L + i * 900L
            val ret = 25.4 - (i * 0.25) * 0.25
            snaps.add(
                HeatPumpTelemetrySnapshot("2026-12-06T18:50:00Z", tSec, outdoorTempC = 2.0,
                    supplyTempC = ret, returnTempC = ret, modulationPct = 0.0, demand = "idle", chStatus = "off", setpointTempC = 19.5)
            )
        }

        val res = estimator.estimateBuildingHeatLoss(snaps)
        assertNotNull("Long 3.5h 0%-mod nocturnal decay (3.0h remaining after 30-min trim) must be accepted", res)
        assertEquals(
            "Trimming initial 30-min pipe transient must recover true ~0.25 K/h passive decay rate (was ${res!!.coolingRateKPerHour})",
            0.25,
            res.coolingRateKPerHour,
            0.03
        )
        assertEquals(3.0, res.durationHours, 0.05)
    }

    @Test
    fun `ControlUnitSimulator models closed-loop setback heating at eco 19_5C matching Dec 8-10 telemetry`() {
        // Replay mild 6.9°C December day (Dec 8-9) with 00:00-10:00 comfort @ 21.5°C and eco setback
        val hourlyTemps = DoubleArray(24) { 6.9 }
        val slotGrossCt = DoubleArray(96) { 50.0 }

        val warmEcoSim = ControlUnitSimulator(
            buildingLossKwPerK = 0.160,
            screedThermalMassKwhPerK = 5.0,
            indoorThermalMassKwhPerK = 8.5,
            calibratedModAt10C = 43.13,
            calibratedModSlopePerK = 5.78,
            comfortRoomTempC = 21.5,
            setbackRoomTempC = 19.5,
            nominalThermalKw = 4.5,
            standbyPowerKw = 0.045,
            parasiticBaselinePowerKw = 0.045,
            estimatedElectricalPowerKw = 0.92
        )
        val warmEcoRes = warmEcoSim.simulateSchedule(
            comfortStartMinute = 0,
            comfortEndMinute = 600,
            hourlyTemps = hourlyTemps,
            slotGrossCtPerKwh = slotGrossCt,
            rasterMinutes = 15,
            initialReturnTempC = 24.8
        )

        // At 6.9°C with eco = 19.5°C, setback heating must activate for several hours (~3-8h)
        assertTrue(
            "Warm eco=19.5°C must trigger active setback heating at 6.9°C (was ${warmEcoRes.setbackActiveMinutes / 60.0}h)",
            warmEcoRes.setbackActiveMinutes >= 150
        )
        assertTrue(
            "Setback heating kWh at eco=19.5°C should be realistic ~1.5-6.5 kWh (was ${warmEcoRes.setbackHeatingElectricityKwh})",
            warmEcoRes.setbackHeatingElectricityKwh in 1.5..6.5
        )
        // Exact energy conservation: window + dhw + setbackHeating + setbackStandby == total
        assertEquals(
            warmEcoRes.windowElectricityKwh + warmEcoRes.dhwElectricityKwh +
                warmEcoRes.setbackHeatingElectricityKwh + warmEcoRes.setbackStandbyElectricityKwh,
            warmEcoRes.totalElectricityKwh,
            1e-6
        )
        // Comfort-window modulation stays clean (unpolluted by low-mod setback cruising)
        assertTrue(
            "Comfort-window average modulation must reflect comfort regime (> 50%, was ${warmEcoRes.averageModulationPct}%)",
            warmEcoRes.averageModulationPct > 50.0
        )

        // Deep eco=16.0°C at 6.9°C stays well below screed return -> much less or zero setback heating
        val deepEcoSim = ControlUnitSimulator(
            buildingLossKwPerK = 0.160,
            screedThermalMassKwhPerK = 5.0,
            indoorThermalMassKwhPerK = 8.5,
            calibratedModAt10C = 43.13,
            calibratedModSlopePerK = 5.78,
            comfortRoomTempC = 21.5,
            setbackRoomTempC = 16.0,
            nominalThermalKw = 4.5,
            standbyPowerKw = 0.045,
            parasiticBaselinePowerKw = 0.045,
            estimatedElectricalPowerKw = 0.92
        )
        val deepEcoRes = deepEcoSim.simulateSchedule(
            comfortStartMinute = 0,
            comfortEndMinute = 600,
            hourlyTemps = hourlyTemps,
            slotGrossCtPerKwh = slotGrossCt,
            rasterMinutes = 15,
            initialReturnTempC = 24.8
        )
        assertTrue(
            "Raised eco=19.5°C must consume significantly more setback heating than deep eco=16.0°C (${warmEcoRes.setbackHeatingElectricityKwh} vs ${deepEcoRes.setbackHeatingElectricityKwh})",
            warmEcoRes.setbackHeatingElectricityKwh > deepEcoRes.setbackHeatingElectricityKwh + 1.0
        )
    }

    @Test
    fun `HolisticScheduleOptimizer includes setback heating in 24h total energy cost and physics audit`() {
        val date = LocalDate.of(2026, 12, 8)
        val zone = SpotPriceClient.BERLIN_ZONE
        val dayStart = date.atStartOfDay(zone).toInstant().epochSecond
        val tariff = VattenfallTariffConfig(vatRate = 0.19, regionalSurchargeGrossCtPerKwh = 21.01)

        val slots = (0 until 24).map { h ->
            val spotEur = if (h in 0..9) 180.0 else 280.0
            SpotPriceSlot(
                startEpochSeconds = dayStart + h * 3600L,
                endEpochSeconds = dayStart + (h + 1) * 3600L,
                spotEurPerMwh = spotEur,
                spotNetCtPerKwh = spotEur / 10.0,
                totalGrossCtPerKwh = tariff.computeGrossCtPerKwh(spotEur)
            )
        }
        val weather = (0 until 24).map { h ->
            HourlyWeatherForecast(String.format(java.util.Locale.US, "2026-12-08T%02d:00", h), 6.9)
        }

        val config = HolisticOptimizationConfig(
            targetHeatingTempC = 21.5,
            setbackTempC = 19.5,
            targetDailyRuntimeHours = 10.0,
            buildingLossKwPerK = 0.160,
            calibratedModulationAt10C = 43.13,
            calibratedModulationSlopePerK = 5.78,
            estimatedPowerKw = 0.92,
            preference = OptimizationPreference.BUDGET,
            dhwModelingEnabled = true,
            decoupleDhwScheduleEnabled = true,
            liveDhwTankTempC = 43.0
        )
        val opt = HolisticScheduleOptimizer(config = config)
        val plan = opt.buildSchedule(date, slots, weather)!!

        assertTrue(
            "Plan must include non-trivial setback heating kWh at eco=19.5°C (was ${plan.estimatedSetbackHeatingElectricityKwh})",
            plan.estimatedSetbackHeatingElectricityKwh >= 1.0
        )
        assertTrue(
            "Plan must track active setback heating minutes (was ${plan.estimatedSetbackActiveMinutes} min)",
            plan.estimatedSetbackActiveMinutes >= 120
        )
        assertEquals(
            "24h total kWh must equal window + DHW + total setback kWh",
            plan.estimatedElectricityKwh + plan.estimatedDhwElectricityKwh + plan.estimatedSetbackElectricityKwh,
            plan.estimatedDailyTotalElectricityKwh,
            0.02
        )
        assertEquals(
            "24h total cost must equal window + DHW + total setback cost",
            plan.estimatedDailyCostEuro + plan.estimatedDhwCostEuro + plan.estimatedSetbackCostEuro,
            plan.estimatedDailyTotalCostEuro,
            0.02
        )
        val audit = plan.physicsBreakdown ?: ""
        assertTrue("Physics Audit must show Setback Heating line (got:\n$audit)", audit.contains("Setback Heating (eco 19.5°C)"))
        assertTrue("Physics Audit must show Setback Heating Cost line", audit.contains("Setback Heating Cost (eco 19.5°C)"))

        // Verify schedule card summary surfaces Eco kWh alongside CH & DHW
        val summary = de.breast.daemon.AutoScheduleDaemon.formatPlanSummary(
            plan = plan,
            cfg = SwitchScheduleConfig(
                temperatureSlider = HeatingTemperatureSlider(currentValueC = 21.5),
                inactiveOffTempC = 19.5
            ),
            holisticConfig = config
        )
        assertTrue("Schedule card summary must surface '+ X.X Eco' when setback heating > 0.1 kWh (got:\n$summary)", summary.contains("Eco"))
    }

    @Test
    fun `reconcileStateForDay promotes tomorrow applied temperature and heals stale midday-locked setpoint from DB`() {
        // Case 1: Midnight rollover after Midday Lock synced tomorrow at 21.5°C while today was locked at 22.0°C
        val staleMiddayState = de.breast.daemon.ScheduleSyncState(
            lastSyncedTodayDate = "2026-12-10",
            lastSyncedTomorrowDate = "2026-12-11",
            lastAppliedSliderTempC = 22.0,
            lastAppliedOperationHours = 10.0,
            appliedPreferenceId = "efficiency",
            tomorrowAppliedSliderTempC = 21.5,
            tomorrowAppliedOperationHours = 10.0,
            tomorrowAppliedPreferenceId = "budget",
            tomorrowWindowSummary = "00:00 – 10:00 (10.0 h) • Target 21.5 °C"
        )
        val rolledOver = de.breast.daemon.AutoScheduleDaemon.reconcileStateForDay(
            state = staleMiddayState,
            todayStr = "2026-12-11",
            tomorrowStr = "2026-12-12"
        )
        assertEquals("2026-12-11", rolledOver.lastSyncedTodayDate)
        assertEquals("Midnight rollover must promote tomorrow's 21.5°C target into lastAppliedSliderTempC",
            21.5, rolledOver.lastAppliedSliderTempC ?: 0.0, 1e-4)
        assertEquals("budget", rolledOver.appliedPreferenceId)
        assertNull("Promoted tomorrow metadata must clear when next day not yet synced", rolledOver.tomorrowAppliedSliderTempC)

        // Case 2: Already-current day with stale cached 22.0°C heals immediately from SQLite enforced_schedules (21.5°C)
        val staleSameDayState = de.breast.daemon.ScheduleSyncState(
            lastSyncedTodayDate = "2026-12-11",
            lastAppliedSliderTempC = 22.0,
            appliedPreferenceId = "efficiency",
            todayWindowSummary = "00:00 – 10:00 (10.0 h) • Target 21.5 °C"
        )
        val dbToday = de.breast.telemetry.EnforcedScheduleRecord(
            id = 28L,
            targetDate = "2026-12-11",
            dayOfWeekCode = "Fr",
            hcSignature = "0:comfort2;600:eco",
            dhwSignature = "705:low;900:off",
            startMinute = 0,
            endMinute = 600,
            durationMinutes = 600,
            targetTempC = 21.5,
            avgGrossCtPerKwh = 44.4,
            avgSpotNetCtPerKwh = 15.4,
            estWindowCostEuro = 4.65,
            estDailyCostEuro = 5.77,
            estElectricityKwh = 10.4,
            estAveragePowerKw = 1.04,
            estModulationPct = 88.0,
            estOutdoorTempC = 2.2,
            estCop = 4.4,
            preferenceId = "budget",
            enforcedAtIso = "2026-12-10T13:38:53+01:00",
            status = de.breast.telemetry.EnforcedScheduleRecord.STATUS_ENFORCED,
            summaryText = "00:00 – 10:00 (10.0 h) • Target 21.5 °C",
            physicsBreakdown = null
        )
        val healed = de.breast.daemon.AutoScheduleDaemon.reconcileStateForDay(
            state = staleSameDayState,
            todayStr = "2026-12-11",
            tomorrowStr = "2026-12-12",
            dbTodayRecord = dbToday
        )
        assertEquals("Same-day reconciliation must heal stale 22.0°C from authoritative DB record (21.5°C)",
            21.5, healed.lastAppliedSliderTempC ?: 0.0, 1e-4)
        assertEquals("budget", healed.appliedPreferenceId)
    }

    @Test
    fun `ElectricityTariffConfig FLAT_RATE uses true net price without falsely triggering zero-price extension`() {
        val date = LocalDate.of(2026, 12, 12)
        // Low 22.0 ct/kWh gross flat rate (below typical 25.4 ct dynamic surcharge floor)
        val tariff = ElectricityTariffConfig(
            pricingModel = TariffPricingModel.FLAT_RATE,
            vatRate = 0.19,
            netSurchargeCtPerKwh = 21.86,
            flatPriceGrossCtPerKwh = 22.0
        )
        val slots = tariff.generateSyntheticSlots(date, date)
        assertEquals(96, slots.size)
        assertEquals(22.0, slots.first().totalGrossCtPerKwh, 1e-4)
        assertEquals(22.0 / 1.19, slots.first().spotNetCtPerKwh, 1e-3)
        assertTrue("Flat rate spotNet must remain > 1.0 ct so zero-price extension never misfires",
            slots.all { it.spotNetCtPerKwh > 1.0 })

        // Verify HolisticScheduleOptimizer respects strict 8.0h Budget runtime without false zero-price stretch
        val weather = (0 until 24).map { h ->
            val tempC = if (h in 11..16) 9.0 else 3.0
            HourlyWeatherForecast(String.format(java.util.Locale.US, "2026-12-12T%02d:00", h), tempC)
        }
        val opt = HolisticScheduleOptimizer(
            config = HolisticOptimizationConfig(
                targetHeatingTempC = 21.5,
                targetDailyRuntimeHours = 8.0,
                preference = OptimizationPreference.BUDGET
            )
        )
        val plan = opt.buildSchedule(date, slots, weather)!!
        assertEquals("Flat-rate Budget Priority must stay at exact 8.0h (480 min) with zero false extension",
            480, plan.plannedOperationMinutes)
        assertTrue("Flat-rate holistic schedule should target warmer daytime hours (start >= 07:00, was ${plan.heatingWindows.first().startMinutes / 60}h)",
            plan.heatingWindows.first().startMinutes >= 420)
    }

    @Test
    fun `PointTApiClient parseHolidayStartStopRange parses Bosch holiday ranges and active date bounds`() {
        val parsed = PointTApiClient.parseHolidayStartStopRange("2026-12-15/2026-12-28")
        assertNotNull(parsed)
        assertEquals(LocalDate.of(2026, 12, 15), parsed!!.first)
        assertEquals(LocalDate.of(2026, 12, 28), parsed.second)

        assertFalse(PointTApiClient.isHolidayRangeActiveOn("2026-12-15/2026-12-28", LocalDate.of(2026, 12, 14)))
        assertTrue(PointTApiClient.isHolidayRangeActiveOn("2026-12-15/2026-12-28", LocalDate.of(2026, 12, 15)))
        assertTrue(PointTApiClient.isHolidayRangeActiveOn("2026-12-15/2026-12-28", LocalDate.of(2026, 12, 21)))
        assertTrue(PointTApiClient.isHolidayRangeActiveOn("2026-12-15/2026-12-28", LocalDate.of(2026, 12, 28)))
        assertFalse(PointTApiClient.isHolidayRangeActiveOn("2026-12-15/2026-12-28", LocalDate.of(2026, 12, 29)))

        // Also handles full ISO timestamps and safely rejects blank/unconfigured placeholders
        assertTrue(PointTApiClient.isHolidayRangeActiveOn("2026-12-15T00:00:00/2026-12-28T23:59:59", LocalDate.of(2026, 12, 20)))
        assertNull(PointTApiClient.parseHolidayStartStopRange(""))
        assertNull(PointTApiClient.parseHolidayStartStopRange("2000-01-01"))

        // Verified K30/K40 /holidayMode/activeModes arrayData parsing
        assertTrue(PointTApiClient.parseActiveHolidayModes(listOf("")).isEmpty())
        assertTrue(PointTApiClient.parseActiveHolidayModes(emptyList()).isEmpty())
        assertEquals(listOf("hm1"), PointTApiClient.parseActiveHolidayModes(listOf("hm1")))
        assertEquals(listOf("hm1", "hm2"), PointTApiClient.parseActiveHolidayModes(listOf("", "hm1", "hm2")))
    }

    @Test
    fun `HeatPumpTelemetrySnapshot classifies refrigerantStatus defrost dhw heating and preserves legacy fallback`() {
        // 1. Live K30 refrigerantStatus="defrost" overrides demand="ch" even before supply drops below return
        val defrostDuringCh = HeatPumpTelemetrySnapshot(
            timestampIso = "2026-12-14T03:00:00Z",
            epochSeconds = 1797217200L,
            outdoorTempC = 0.5,
            supplyTempC = 29.0,
            returnTempC = 28.2,
            condenserTempC = 30.0,
            setpointTempC = 21.5,
            modulationPct = 65.0,
            demand = "ch",
            chStatus = "on",
            refrigerantStatus = "defrost",
            compressorStarts = 2414
        )
        assertTrue("refrigerantStatus=defrost must flag isDefrostActive", defrostDuringCh.isDefrostActive)
        assertFalse("defrost must not be classified as space heating", defrostDuringCh.isHeatingActive)
        assertFalse("defrost must not be classified as DHW", defrostDuringCh.isDhwActive)
        assertFalse("defrost must not be idle", defrostDuringCh.isIdle)

        // 2. Defrost during active DHW demand still flags defrost rather than polluting DHW/screed
        val defrostDuringDhw = defrostDuringCh.copy(demand = "dhw")
        assertTrue(defrostDuringDhw.isDefrostActive)
        assertFalse(defrostDuringDhw.isDhwActive)

        // 3. Authoritative DHW and Heating states from refrigerantStatus
        val dhwSnap = defrostDuringCh.copy(demand = "ch", refrigerantStatus = "dhw")
        assertTrue(dhwSnap.isDhwActive)
        assertFalse(dhwSnap.isHeatingActive)
        assertFalse(dhwSnap.isDefrostActive)

        val heatingSnap = defrostDuringCh.copy(demand = null, chStatus = null, refrigerantStatus = "heating")
        assertTrue(heatingSnap.isHeatingActive)
        assertFalse(heatingSnap.isDhwActive)
        assertFalse(heatingSnap.isDefrostActive)

        val offSnap = defrostDuringCh.copy(modulationPct = 0.0, refrigerantStatus = "off")
        assertTrue(offSnap.isIdle)
        assertFalse(offSnap.isHeatingActive)

        // 4. Clean screed return extractor skips defrost snapshots even when return temp is in range
        val cleanScreedSnap = offSnap.copy(
            epochSeconds = 1797216300L,
            supplyTempC = 25.0,
            returnTempC = 24.8,
            refrigerantStatus = "off"
        )
        val extracted = HeatPumpTelemetrySnapshot.extractCleanScreedReturnTempC(
            listOf(cleanScreedSnap, defrostDuringCh)
        )
        assertEquals("extractCleanScreedReturnTempC must skip refrigerantStatus=defrost frame", 24.8, extracted ?: 0.0, 1e-4)

        // 5. CSV export includes refrigerant_status and compressor_starts columns
        val csvRow = defrostDuringCh.toCsvRow()
        assertTrue(HeatPumpTelemetrySnapshot.CSV_HEADER.endsWith(",refrigerant_status,compressor_starts"))
        assertTrue("CSV row should end with defrost,2414 (was $csvRow)", csvRow.endsWith(",defrost,2414"))
    }

    @Test
    fun `SetbackHeatLossEstimator excludes refrigerant defrost snapshots from nocturnal decay`() {
        val baseEpoch = java.time.Instant.parse("2026-12-13T21:00:00Z").epochSecond
        val snaps = mutableListOf<HeatPumpTelemetrySnapshot>()
        // 16 snapshots over 4 hours; inject a defrost pulse at the midpoint (mod=0 transition edge)
        for (i in 0..16) {
            val epoch = baseEpoch + i * 900L
            val isMidDefrost = (i == 8)
            snaps.add(
                HeatPumpTelemetrySnapshot(
                    timestampIso = java.time.Instant.ofEpochSecond(epoch).toString(),
                    epochSeconds = epoch,
                    outdoorTempC = 1.0,
                    supplyTempC = 26.0 - i * 0.08,
                    returnTempC = 25.8 - i * 0.08,
                    setpointTempC = 19.5,
                    modulationPct = if (isMidDefrost) 0.0 else 0.0,
                    demand = "",
                    chStatus = "off",
                    refrigerantStatus = if (isMidDefrost) "defrost" else "off",
                    compressorStarts = 2413 + if (i >= 8) 1 else 0
                )
            )
        }
        val estimator = SetbackHeatLossEstimator(
            targetSetpointTempC = 21.5,
            minDurationHours = 2.5,
            enforceNocturnalOnly = true
        )
        // Because the midpoint defrost splits the 4h window into two <= 2.0h halves (< 2.5h minDurationHours),
        // no single uncontaminated 2.5h passive block exists.
        val result = estimator.estimateBuildingHeatLoss(snaps)
        assertNull("Defrost snapshot must split/invalidate passive nocturnal cooling block", result)
    }

    @Test
    fun `PointTApiClient parseHolidayModeListJson parses K30 holidayModeArray and evaluates active vs upcoming dates`() {
        val rawK30Json = """
            {"id":"/holidayMode/list","type":"holidayModeArray","writeable":0,"values":[
              {"id":1,"fixTemperature":16,"dhwMode":"OFF","heatingMode":"FIX_TEMPERATURE","endDate":"2026-12-29","assignedTo":["hc1","dhw1"],"startDate":"2026-12-19"},
              {"id":2,"fixTemperature":17.5,"dhwMode":"OFF_TD","heatingMode":"FIX_TEMPERATURE","endDate":"2027-02-10","assignedTo":["hc1","dhw1"],"startDate":"2027-02-01"}
            ]}
        """.trimIndent()

        val periods = PointTApiClient.parseHolidayModeListJson(rawK30Json)
        assertEquals(2, periods.size)
        val first = periods[0]
        assertEquals("2026-12-19", first.startDate)
        assertEquals("2026-12-29", first.endDate)
        assertEquals(16.0, first.fixTemperature ?: 0.0, 1e-4)
        assertEquals("OFF", first.dhwMode)
        assertEquals("CH: 16°C  •  DHW: OFF", first.formatBrief())
        assertEquals("CH: 17.5°C  •  DHW: OFF (TD active)", periods[1].formatBrief())

        val statusOnDec18 = de.breast.api.HolidayModeStatus(
            isActive = false,
            scheduledPeriods = periods
        )
        val dec18 = LocalDate.of(2026, 12, 18)
        val dec19 = LocalDate.of(2026, 12, 19)
        val dec29 = LocalDate.of(2026, 12, 29)
        val dec30 = LocalDate.of(2026, 12, 30)

        assertFalse("Dec 18 is before vacation", statusOnDec18.isHolidayOn(dec18, dec18))
        assertTrue("Dec 19 (tomorrow from Dec 18) must be recognized as holiday", statusOnDec18.isHolidayOn(dec19, dec18))
        assertTrue("Dec 29 end date is inclusive", statusOnDec18.isHolidayOn(dec29, dec18))
        assertFalse("Dec 30 is after vacation", statusOnDec18.isHolidayOn(dec30, dec18))
        assertEquals(first, statusOnDec18.nextUpcomingPeriod(dec18))
        assertEquals(periods[1], statusOnDec18.nextUpcomingPeriod(dec29))
    }

    @Test
    fun `AutoScheduleDaemon skips pushing tomorrow when tomorrow starts Bosch Holiday Mode from holidayMode list`() = runBlocking {
        val putPaths = mutableListOf<String>()
        val jsonMedia = "application/json".toMediaType()
        val mockHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val p = req.url.encodedPath
                if (req.method == "PUT") {
                    putPaths.add(p)
                    return@addInterceptor okhttp3.Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(204)
                        .message("No Content")
                        .body("".toResponseBody(jsonMedia))
                        .build()
                }
                val (code, body) = when {
                    p.endsWith("/gateways") -> 200 to """[{"deviceId":"gw1","deviceType":"k30"}]"""
                    p.endsWith("/holidayMode/list") -> 200 to """{"id":"/holidayMode/list","type":"holidayModeArray","writeable":0,"values":[{"id":1,"fixTemperature":16,"dhwMode":"OFF","heatingMode":"FIX_TEMPERATURE","endDate":"2026-12-29","assignedTo":["hc1","dhw1"],"startDate":"2026-12-19"}]}"""
                    p.endsWith("/holidayMode/activeModes") -> 200 to """{"id":"/holidayMode/activeModes","type":"arrayData","writeable":0,"values":[""]}"""
                    p.endsWith("/heatingCircuits/hc1/activeSwitchProgram") -> 200 to """{"id":"/heatingCircuits/hc1/activeSwitchProgram","value":"B"}"""
                    p.endsWith("/heatingCircuits/hc1/switchPrograms/B") -> 200 to """{"id":"/heatingCircuits/hc1/switchPrograms/B","type":"switchProgram","maxNbOfSwitchPoints":42,"maxNbOfSwitchPointsPerDay":2,"switchPointTimeRaster":15,"writeable":1,"switchPoints":[{"dayOfWeek":"Fr","setpoint":"comfort2","time":600},{"dayOfWeek":"Fr","setpoint":"eco","time":1080}]}"""
                    p.endsWith("/heatingCircuits/hc1/operationMode") -> 200 to """{"id":"/heatingCircuits/hc1/operationMode","value":"auto"}"""
                    p.endsWith("/heatingCircuits/hc1/temperatureLevels/comfort2") -> 200 to """{"id":"/heatingCircuits/hc1/temperatureLevels/comfort2","value":21.5}"""
                    p.endsWith("/dhwCircuits/dhw1/operationMode") -> 200 to """{"id":"/dhwCircuits/dhw1/operationMode","value":"ownprogram"}"""
                    p.endsWith("/dhwCircuits/dhw1/activeSwitchProgram") -> 200 to """{"id":"/dhwCircuits/dhw1/activeSwitchProgram","value":"A"}"""
                    p.endsWith("/dhwCircuits/dhw1/switchPrograms/A") -> 200 to """{"id":"/dhwCircuits/dhw1/switchPrograms/A","type":"switchProgram","writeable":1,"switchPoints":[]}"""
                    else -> 404 to "{}"
                }
                okhttp3.Response.Builder()
                    .request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "Not Found")
                    .body(body.toResponseBody(jsonMedia))
                    .build()
            }
            .build()

        val dec18 = LocalDate.of(2026, 12, 18) // Friday before Saturday Dec 19 vacation
        val dec19 = LocalDate.of(2026, 12, 19)
        val fakeTokenStore = object : TokenStore {
            private var tok: OAuthTokens? = OAuthTokens(
                accessToken = "tok",
                refreshToken = "ref"
            )
            override suspend fun loadTokens(): OAuthTokens? = tok
            override suspend fun saveTokens(tokens: OAuthTokens) { tok = tokens }
            override suspend fun clearTokens() { tok = null }
            override suspend fun savePendingPkceVerifier(verifier: String) {}
            override suspend fun loadPendingPkceVerifier(): String? = null
        }
        val authManager = SingleKeyAuthManager(mockHttp, fakeTokenStore)
        val pointTClient = PointTApiClient(mockHttp, authManager)
        val tariff = ElectricityTariffConfig(
            pricingModel = TariffPricingModel.FLAT_RATE,
            flatPriceGrossCtPerKwh = 32.0
        )
        val spotClient = SpotPriceClient(mockHttp, tariff)
        val fakeStateStore = object : ScheduleStateStore {
            var state = ScheduleSyncState(
                lastSyncedTodayDate = dec18.toString(),
                lastAppliedSliderTempC = 21.5,
                appliedScheduleSignatures = mapOf("Fr" to "10:00->comfort2,18:00->eco")
            )
            override suspend fun loadState(): ScheduleSyncState = state
            override suspend fun saveState(state: ScheduleSyncState) { this.state = state }
        }
        val daemon = AutoScheduleDaemon(
            spotClient = spotClient,
            pointTClient = pointTClient,
            scheduler = SwitchProgramScheduler(
                SwitchScheduleConfig(
                    targetOperationHoursPerDay = 8.0,
                    temperatureSlider = HeatingTemperatureSlider().withValue(21.5)
                )
            ),
            stateStore = fakeStateStore,
            dryRun = false
        )
        val checkTime = ZonedDateTime.of(2026, 12, 18, 13, 30, 0, 0, SpotPriceClient.BERLIN_ZONE)
        val res = daemon.runHourlyCheckCycle(now = checkTime, forcePush = false)

        assertFalse("Must NOT push Dec 19 schedule when Dec 19 starts Bosch Holiday Mode", res.pushedToHeatPump)
        assertTrue("No PUT requests should be sent to Bosch gateway (got $putPaths)", putPaths.isEmpty())
        assertTrue("Log should explain tomorrow is in Bosch Holiday Mode (logs=${res.logs})", res.logs.any { it.contains("2026-12-19") && it.contains("Holiday Mode") })
        val saved = fakeStateStore.loadState()
        assertNotNull("Holiday status must be persisted in ScheduleSyncState", saved.holidayModeStatus)
        assertTrue("Tomorrow summary must show Bosch Holiday Mode (was ${saved.tomorrowWindowSummary})", saved.tomorrowWindowSummary?.contains("Bosch Holiday Mode") == true)
        assertTrue(saved.holidayModeStatus!!.isHolidayOn(dec19, dec18))
    }
}
