# BREAST Heatpump Unit Test Catalog

This document indexes and explains every automated JVM unit test in the **BREAST Heatpump** repository (`125` tests total across `2` test classes).

## Running the Test Suite

Gradle requires JDK 17 (bundled with Android Studio's JBR on Windows):

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat testDebugUnitTest --console=plain
```

HTML and XML reports are written to:
- `app/build/reports/tests/testDebugUnitTest/index.html`
- `app/build/test-results/testDebugUnitTest/TEST-*.xml`

## Test Suite Overview

| Test File | Suite Class | Tests | Focus |
| :--- | :--- | :---: | :--- |
| [`BreastCoreTest.kt`](../app/src/test/java/de/breast/BreastCoreTest.kt) | `de.breast.BreastCoreTest` | 121 | Auth/PKCE, Keystore encryption, tariffs, spot/weather clients, static & holistic MPC schedulers, digital twin (`ControlUnitSimulator`), telemetry classification, online thermal/power observers, daemon state machine & challenger flows, i18n, and presenters |
| [`HeatingCurveAnalyzerTest.kt`](../app/src/test/java/de/breast/telemetry/HeatingCurveAnalyzerTest.kt) | `de.breast.telemetry.HeatingCurveAnalyzerTest` | 4 | Heating-curve regression minimum sample guards, steady-state vs. cold-start transient filtering, and 24-hour bucketing |
| **Total** | | **125** | |

---

## 1. Authentication, Security & Input Controls (8 tests)

| # | Test Name | Location | What It Verifies |
| :-: | :--- | :--- | :--- |
| 1 | `PKCE S256 challenge matches RFC 7636 test vector` | [`BreastCoreTest.kt#L64`](../app/src/test/java/de/breast/BreastCoreTest.kt#L64) | Confirms `SingleKeyAuthManager.computeS256CodeChallenge` produces the exact RFC 7636 Base64URL SHA-256 vector. |
| 2 | `extractAuthorizationCode handles full Bosch custom scheme redirect URL and raw code` | [`BreastCoreTest.kt#L71`](../app/src/test/java/de/breast/BreastCoreTest.kt#L71) | Verifies extracting the OAuth `code` parameter both from a full `com.bosch.tt.dashtt.pointt://app/login?code=...` redirect URI and from a raw code string. |
| 3 | `HeatingTemperatureSlider snaps continuous values to 0_5C increments within bounds` | [`BreastCoreTest.kt#L78`](../app/src/test/java/de/breast/BreastCoreTest.kt#L78) | Ensures room setpoint slider snaps arbitrary doubles to `0.5°C` steps and clamps within min/max bounds. |
| 4 | `OperationDurationSlider snaps runtime hours to 0_5h increments within bounds` | [`BreastCoreTest.kt#L88`](../app/src/test/java/de/breast/BreastCoreTest.kt#L88) | Ensures daily operation duration slider snaps to `0.5h` steps and clamps within allowed hours. |
| 5 | `Price input text parsing supports European comma and standard dot decimals` | [`BreastCoreTest.kt#L2597`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2597) | Checks tariff input parsing accepts both German/Austrian comma (`21,3446`) and dot (`21.3446`) decimal separators. |
| 6 | `Price input formatting formats clean decimals without trailing zero clutter` | [`BreastCoreTest.kt#L2622`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2622) | Confirms tariff display formatter trims redundant trailing zeroes while preserving precision (`21.3446`, `21.345`). |
| 7 | `KeystoreSecretStore encrypt and decrypt round trip preserves secret string` | [`BreastCoreTest.kt#L3072`](../app/src/test/java/de/breast/BreastCoreTest.kt#L3072) | Verifies AES-GCM encryption produces opaque ciphertext that does not leak plaintext tokens and round-trips cleanly. |
| 8 | `KeystoreSecretStore decrypt handles invalid or corrupted ciphertext safely` | [`BreastCoreTest.kt#L3086`](../app/src/test/java/de/breast/BreastCoreTest.kt#L3086) | Ensures empty strings, truncated bytes, and invalid Base64 return `null` without crashing. |

---

## 2. Spot Prices, Weather Forecasts & Electricity Tariff Compositor (11 tests)

| # | Test Name | Location | What It Verifies |
| :-: | :--- | :--- | :--- |
| 9 | `SpotPriceClient hasCompleteDayPrices correctly detects complete 24h coverage` | [`BreastCoreTest.kt#L438`](../app/src/test/java/de/breast/BreastCoreTest.kt#L438) | Checks that partial slot lists fail completeness while full 24-hour coverage returns `true`. |
| 10 | `SpotPriceClient parseVattenfallSpotPricesJson parses 15-minute slots and computes gross tariff` | [`BreastCoreTest.kt#L455`](../app/src/test/java/de/breast/BreastCoreTest.kt#L455) | Validates Vattenfall Davis JSON parsing into 15-minute `SpotPriceSlot` objects and gross price calculation `(net * 1.19 + surcharge)`. |
| 11 | `SpotPriceSource fromId resolves IDs correctly` | [`BreastCoreTest.kt#L500`](../app/src/test/java/de/breast/BreastCoreTest.kt#L500) | Verifies lookup of `vattenfall`, `energy_charts`, `awattar`, and fallback behavior on unknown provider IDs. |
| 12 | `SpotPriceClient fetchDayAheadPrices activates fallback when primary source is incomplete` | [`BreastCoreTest.kt#L508`](../app/src/test/java/de/breast/BreastCoreTest.kt#L508) | Confirms that when the primary source (Energy-Charts) only returns today's slots, the client automatically falls back to the secondary source (aWATTar) for complete today+tomorrow coverage. |
| 13 | `WeatherForecastClient generates synthetic diurnal curve with cold morning and warm afternoon` | [`BreastCoreTest.kt#L699`](../app/src/test/java/de/breast/BreastCoreTest.kt#L699) | Checks the offline fallback synthetic weather model produces a warmer afternoon (`14:00`) than early morning (`06:00`). |
| 14 | `WeatherForecastClient parseOpenMeteoJson correctly parses DWD ICON response` | [`BreastCoreTest.kt#L714`](../app/src/test/java/de/breast/BreastCoreTest.kt#L714) | Validates Open-Meteo DWD ICON JSON deserialization into `HourlyWeatherForecast` records. |
| 15 | `VattenfallTariffConfig computes exact gross price and base floor from invoice` | [`BreastCoreTest.kt#L739`](../app/src/test/java/de/breast/BreastCoreTest.kt#L739) | Verifies Vattenfall invoice math: `0 ct` spot floor (`25.40 ct/kWh` gross), `12.203365 ct` net sample (`39.92 ct/kWh` gross), and monthly base fee. |
| 16 | `ElectricityTariffConfig computes gross price matching utility letter contract breakdown` | [`BreastCoreTest.kt#L2458`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2458) | Tests configurable VAT presets (`19%` DE, `20%` AT, `7%` reduced) and net working price surcharges against contract math. |
| 17 | `TimeOfUseTimetable accurately classifies night off-peak day peak and weekend full-day off-peak` | [`BreastCoreTest.kt#L2481`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2481) | Confirms HT/NT classification across weekday daytime peak, cross-midnight off-peak (`22:30`, `03:00`, `05:59`), and weekend off-peak. |
| 18 | `ElectricityTariffConfig generateSyntheticSlots generates full 24h slots with exact peak and off-peak pricing` | [`BreastCoreTest.kt#L2527`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2527) | Validates synthetic 96-slot 15-minute ToU generation (`24.0 ct` off-peak at `02:00`, `38.0 ct` peak at `12:00`). |
| 19 | `ElectricityTariffConfig FLAT_RATE uses true net price without falsely triggering zero-price extension` | [`BreastCoreTest.kt#L5547`](../app/src/test/java/de/breast/BreastCoreTest.kt#L5547) | Confirms low flat-rate tariffs (`22.0 ct` gross) compute true net price (`gross / (1 + vat)`) instead of clamping `spotNet` to `0.0`, preventing false zero-price runtime extension and steering holistic schedules into warmer daytime hours. |

---

## 3. Static Switch Program Scheduler & Window Parsing (10 tests)

| # | Test Name | Location | What It Verifies |
| :-: | :--- | :--- | :--- |
| 20 | `SwitchProgramScheduler finds 1 shared contiguous lowest-price window of 6 hours with 2 setpoints per day` | [`BreastCoreTest.kt#L100`](../app/src/test/java/de/breast/BreastCoreTest.kt#L100) | Verifies static lowest-price search selects a single 6h contiguous block and emits 2 switch points (`ON`/`OFF`) for HC1 and DHW1. |
| 21 | `SwitchProgramScheduler cuts single contiguous window below 6 hours when dailyBudgetEuro is exceeded` | [`BreastCoreTest.kt#L148`](../app/src/test/java/de/breast/BreastCoreTest.kt#L148) | Confirms static scheduler truncates duration below 6h when the configured euro cap is exceeded. |
| 22 | `detectOnAndOffSetpoints preserves low as ON when off is present on DHW` | [`BreastCoreTest.kt#L184`](../app/src/test/java/de/breast/BreastCoreTest.kt#L184) | Ensures hardware setpoint auto-detection maps `low`/`off` correctly for DHW and `comfort2`/`eco` for HC1. |
| 23 | `SwitchProgramScheduler places explicit OFF switchpoint at 23_45 so next day never inherits ON state` | [`BreastCoreTest.kt#L200`](../app/src/test/java/de/breast/BreastCoreTest.kt#L200) | Verifies evening windows ending at midnight ground cleanly with an OFF switch point so ON states never bleed across midnight. |
| 24 | `hasCompleteDayPrices detects when tomorrow Day-Ahead prices are published between 12_00 and 15_00` | [`BreastCoreTest.kt#L239`](../app/src/test/java/de/breast/BreastCoreTest.kt#L239) | Checks scheduler day-coverage helper detects when tomorrow's 24h Day-Ahead feed arrives. |
| 25 | `SwitchProgramScheduler expands window into contiguous zero or negative price slots` | [`BreastCoreTest.kt#L260`](../app/src/test/java/de/breast/BreastCoreTest.kt#L260) | Confirms a 6h target seamlessly expands to absorb a contiguous 10h (`06:00–16:00`) `0.0 EUR/MWh` block when enabled. |
| 26 | `SwitchProgramScheduler strictly adheres to targetOperationHoursPerDay when zero extension and weather adaptation are disabled` | [`BreastCoreTest.kt#L298`](../app/src/test/java/de/breast/BreastCoreTest.kt#L298) | Verifies static mode locks strictly to `360 min` (6.0h) when zero-price extension and weather adaptation are turned off. |
| 27 | `computeDaySignature generates canonical sorted signature for day switch points` | [`BreastCoreTest.kt#L335`](../app/src/test/java/de/breast/BreastCoreTest.kt#L335) | Checks deterministic time-sorted signature encoding (`600:comfort2;1080:eco`) used for manual override detection. |
| 28 | `SwitchProgramScheduler isHalfRunTimeReached accurately detects 50 percent threshold and window bounds` | [`BreastCoreTest.kt#L3093`](../app/src/test/java/de/breast/BreastCoreTest.kt#L3093) | Tests boundary minutes before start, in first half (`20%`, `49.7%`), exactly at `50%`, past midpoint, and after completion. |
| 29 | `SwitchProgramScheduler parseWindowsFromSummary and parseWindowsFromSwitchPoints extract correct time bounds` | [`BreastCoreTest.kt#L3114`](../app/src/test/java/de/breast/BreastCoreTest.kt#L3114) | Validates parsing `TimeWindow` bounds back from both formatted UI summaries and raw Bosch `SwitchPoint` lists. |

---

## 4. Holistic MPC Optimizer — Corridors, Budget & Preferences (27 tests)

| # | Test Name | Location | What It Verifies |
| :-: | :--- | :--- | :--- |
| 30 | `HolisticScheduleOptimizer expands schedule on 0-cent or negative price day without premature cutoff` | [`BreastCoreTest.kt#L611`](../app/src/test/java/de/breast/BreastCoreTest.kt#L611) | Verifies negative spot prices (`-20 EUR/MWh`, `10:00–16:00`) are fully absorbed into the scheduled heating window. |
| 31 | `HolisticScheduleOptimizer prioritizes midday Carnot window over colder nighttime window` | [`BreastCoreTest.kt#L647`](../app/src/test/java/de/breast/BreastCoreTest.kt#L647) | Confirms warm midday (`14°C`, `21 ct`) beats cold night (`0°C`, `19 ct`) due to superior Carnot COP. |
| 32 | `HolisticScheduleOptimizer respects OptimizationPreference and balances parabolic budget` | [`BreastCoreTest.kt#L962`](../app/src/test/java/de/breast/BreastCoreTest.kt#L962) | Checks Comfort, Balanced, Efficiency, and Budget modes steer windows differently around midday troughs and evening peaks. |
| 33 | `test translation of holistic plan into discrete Bosch switch points and daemon force push` | [`BreastCoreTest.kt#L1014`](../app/src/test/java/de/breast/BreastCoreTest.kt#L1014) | End-to-end check that a holistic plan translates into `comfort2`/`eco` Bosch switch points and dry-run pushes cleanly through the daemon. |
| 34 | `HolisticScheduleOptimizer respects targetDailyRuntimeHours slider setting` | [`BreastCoreTest.kt#L1129`](../app/src/test/java/de/breast/BreastCoreTest.kt#L1129) | Confirms larger slider durations produce proportionally longer planned operating windows. |
| 35 | `HolisticScheduleOptimizer strictly obeys hard daily budget limit` | [`BreastCoreTest.kt#L1180`](../app/src/test/java/de/breast/BreastCoreTest.kt#L1180) | Verifies a binding `1.50 €` hard cap truncates runtime to stay at or below budget on an expensive day. |
| 36 | `HolisticScheduleOptimizer in Budget Priority adheres to target runtime and does not severely undercut duration` | [`BreastCoreTest.kt#L1224`](../app/src/test/java/de/breast/BreastCoreTest.kt#L1224) | Guards against the historical Budget Priority undercutting bug so `6.0h` stays near `360 min` rather than collapsing. |
| 37 | `non-holistic scheduling strictly cuts duration to adhere to dailyBudgetEuro` | [`BreastCoreTest.kt#L1273`](../app/src/test/java/de/breast/BreastCoreTest.kt#L1273) | Guards against the non-holistic budget bypass bug: `6.0h` @ `0.50 €/h` with `1.50 €` cap trims strictly to `<= 1.50 €`. |
| 38 | `HolisticScheduleOptimizer dynamically modulates inverter power based on thermal building demand and COP instead of flat power` | [`BreastCoreTest.kt#L1315`](../app/src/test/java/de/breast/BreastCoreTest.kt#L1315) | Verifies mild-weather (`11°C`) inverter modulation avoids false budget cuts that occurred under flat `2.0 kW` assumptions. |
| 39 | `Real-world telemetry comparison - mild autumn day draws ~2 kWh over 3_5h instead of over-estimating to 7 kWh` | [`BreastCoreTest.kt#L1370`](../app/src/test/java/de/breast/BreastCoreTest.kt#L1370) | Validates mild `14.5°C` well-insulated building consumption matches realistic `~2 kWh` draw instead of `7 kWh`. |
| 40 | `HolisticScheduleOptimizer uses empirical ground-truth modulation to accurately estimate runtime electricity` | [`BreastCoreTest.kt#L1562`](../app/src/test/java/de/breast/BreastCoreTest.kt#L1562) | Confirms `useEmpiricalGroundTruthModulation = true` yields realistic `1.3–3.2 kWh` at `12°C` (`~31%` modulation). |
| 41 | `HolisticScheduleOptimizer preserves target duration and reports zero budget cut when budget is generous` | [`BreastCoreTest.kt#L1688`](../app/src/test/java/de/breast/BreastCoreTest.kt#L1688) | Verifies Stage-1 corridor evaluation leaves `budgetCutMinutes == 0` when `5.00 €` budget is unthreatened. |
| 42 | `HolisticScheduleOptimizer curtails duration below normal corridor and reports budget cut when budget is strictly binding` | [`BreastCoreTest.kt#L1743`](../app/src/test/java/de/breast/BreastCoreTest.kt#L1743) | Confirms Stage-2 curtailment triggers under a tight `0.65 €` cap and accurately reports positive `budgetCutMinutes`. |
| 43 | `HolisticScheduleOptimizer in Budget Priority strictly locks to exact target duration when within budget` | [`BreastCoreTest.kt#L1799`](../app/src/test/java/de/breast/BreastCoreTest.kt#L1799) | Ensures Budget Priority (`r = 0.00`) schedules exactly `480 min` (8.0h) when within budget. |
| 44 | `HolisticScheduleOptimizer in Budget Priority trims least cost-effective edges via marginal cost when budget is exceeded` | [`BreastCoreTest.kt#L1844`](../app/src/test/java/de/breast/BreastCoreTest.kt#L1844) | Checks that binding budgets trim higher `c_gross / COP` cold morning slots before warmer afternoon slots. |
| 45 | `HolisticScheduleOptimizer in Efficiency Priority expands into longer daytime window to maximize bang for buck` | [`BreastCoreTest.kt#L1891`](../app/src/test/java/de/breast/BreastCoreTest.kt#L1891) | Confirms Efficiency mode expands `>= 6.0h` into warm daytime hours to cruise at higher COP and lower modulation. |
| 46 | `OptimizationPreference dynamically harmonizes extra runtime with scheduler quantifier` | [`BreastCoreTest.kt#L1941`](../app/src/test/java/de/breast/BreastCoreTest.kt#L1941) | Unit-tests `calculateHarmonizedExtraHours` across Budget (`0%`), Comfort (`+20%`), Balanced (`+25%`), and Efficiency (`+35%`) snapped to `0.5h` steps. |
| 47 | `HolisticScheduleOptimizer evaluates dynamically harmonized candidate slot corridors` | [`BreastCoreTest.kt#L1970`](../app/src/test/java/de/breast/BreastCoreTest.kt#L1970) | Confirms Balanced mode with `8.0h` target enforces the `[8.0h, 10.0h]` corridor floor and ceiling. |
| 48 | `HolisticScheduleOptimizer target comfort return is physically consistent with 0_65 heating curve slope` | [`BreastCoreTest.kt#L2414`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2414) | Verifies target comfort return formula at `8°C` / `21.5°C` (`24.8°C` return) matches the `0.65` Bosch curve slope. |
| 49 | `HolisticScheduleOptimizer schedules heating cleanly into off-peak window under Time-of-Use pricing` | [`BreastCoreTest.kt#L2553`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2553) | Checks Budget mode places heating inside the `00:00–06:00` `24 ct` NT off-peak window under synthetic ToU slots. |
| 50 | `HolisticScheduleOptimizer provides nuanced progressive adjustment when budget is partially binding` | [`BreastCoreTest.kt#L3382`](../app/src/test/java/de/breast/BreastCoreTest.kt#L3382) | Verifies progressive descending duration search picks `150 min` (2.5h) to satisfy `0.50 €` instead of dropping straight to the `90 min` floor. |
| 51 | `Budget cut ignores target running time and reduces to minimum 1_5 hours floor when budget is extreme` | [`BreastCoreTest.kt#L3427`](../app/src/test/java/de/breast/BreastCoreTest.kt#L3427) | Confirms extreme `0.10 €` budgets clamp cleanly at the `90 min` (1.5h) anti-short-cycling minimum floor. |
| 52 | `Tomorrow Nov 8 real-world schedule test - Efficiency Priority schedules midday window due to superior Carnot COP and heat cost` | [`BreastCoreTest.kt#L3740`](../app/src/test/java/de/breast/BreastCoreTest.kt#L3740) | Replays real Nov 8 spot/weather data (`1.8°C` night vs `7.5°C` midday) and verifies Efficiency Priority chooses midday (`start >= 08:00`) for COP `5.3` vs `4.1`. |
| 53 | `HolisticScheduleOptimizer shifts away from sub-zero pre-dawn eHeater trap into warmer daytime window` | [`BreastCoreTest.kt#L4932`](../app/src/test/java/de/breast/BreastCoreTest.kt#L4932) | Replays a freezing morning (`-0.6°C`, `44.5 ct`) vs warmer daytime (`+2.2°C`, `49.8 ct`) and confirms the real COP-1.0 `eHeater` penalty shifts start time into daytime (`>= 07:00`). |
| 54 | `HolisticScheduleOptimizer expands runtime corridor in sub-zero weather while respecting BUDGET lock` | [`BreastCoreTest.kt#L5043`](../app/src/test/java/de/breast/BreastCoreTest.kt#L5043) | Verifies sub-zero `BALANCED` mode (`-0.8°C`) lifts runtime corridor to `>= 10.0h` and logs expansion + `19.5°C` setback in Physics Audit, while `BUDGET` preserves the strict `8.0h` lock. |
| 55 | `HolisticScheduleOptimizer keeps cheap midnight sub-zero window when hardware Bivalenzpunkt locks out eHeater` | [`BreastCoreTest.kt#L5118`](../app/src/test/java/de/breast/BreastCoreTest.kt#L5118) | Replays Nov 30 (`-0.8°C` midnight `48 ct` vs `+1.2°C` daytime `60.5 ct`, prev end `11:30`) with `Bivalenzpunkt = -6°C`, `Cap = 2 kW`, `Delay = 500 K·min`, confirming BREAST captures the midnight valley with `0.0 kWh` `eHeater`. |
| 56 | `HolisticScheduleOptimizer includes setback heating in 24h total energy cost and physics audit` | [`BreastCoreTest.kt#L5407`](../app/src/test/java/de/breast/BreastCoreTest.kt#L5407) | Verifies raised `eco = 19.5°C` setback heating is included in 24h kWh/€ totals, itemized in Physics Audit (`Setback Heating (eco 19.5°C)`), and surfaced as `+ X.X Eco` in the schedule card summary. |

---

## 5. Decoupled DHW, Sunday Disinfection & Inter-Day Continuity (8 tests)

| # | Test Name | Location | What It Verifies |
| :-: | :--- | :--- | :--- |
| 57 | `HolisticScheduleOptimizer with dhwModelingEnabled integrates DHW electricity and cost into active window and daily total` | [`BreastCoreTest.kt#L3577`](../app/src/test/java/de/breast/BreastCoreTest.kt#L3577) | Verifies single-compressor 3-way diverter valve accounting tracks DHW kWh/€ cleanly without double-counting CH electricity. |
| 58 | `HolisticScheduleOptimizer excludes space heating during Sunday thermal disinfection window and decouples DHW` | [`BreastCoreTest.kt#L3802`](../app/src/test/java/de/breast/BreastCoreTest.kt#L3802) | Ensures mild Sunday schedules reserve `11:30–13:30` (`690–810m`) for `dhw1` thermal disinfection and keep `hc1` non-overlapping. |
| 59 | `HolisticScheduleOptimizer penalizes long inter-day off gap and biases next day window early` | [`BreastCoreTest.kt#L3862`](../app/src/test/java/de/breast/BreastCoreTest.kt#L3862) | Confirms that when yesterday's window ended early (`08:00`), inter-day cooldown penalties pull today's window earlier to avoid excessive slab cooling. |
| 60 | `AutoScheduleDaemon formats and syncs decoupled HC1 and DHW1 switch programs and extracts end minute` | [`BreastCoreTest.kt#L3913`](../app/src/test/java/de/breast/BreastCoreTest.kt#L3913) | Verifies decoupled HC1/DHW1 summary formatting and `extractEndMinute` parsing for inter-day continuity. |
| 61 | `HolisticScheduleOptimizer schedules dedicated single-block DHW 150-180 min when live tank temp is low` | [`BreastCoreTest.kt#L4062`](../app/src/test/java/de/breast/BreastCoreTest.kt#L4062) | Checks dedicated DHW optimizer allocates a single contiguous `150–180 min` window in the midday solar trough when tank temp is `42.4°C` and reports `1.84 kW` rated power. |
| 62 | `HolisticScheduleOptimizer extends DHW window in freezing weather with cold tank and labels Sunday disinfection` | [`BreastCoreTest.kt#L4747`](../app/src/test/java/de/breast/BreastCoreTest.kt#L4747) | Regression for cold-tank bug: freezing (`-0.5°C`) tomorrow schedules with `37.4°C` tank extend single-block DHW to `165–195 min`, and Sunday audit never claims `37.4°C satisfied`. |
| 63 | `HolisticScheduleOptimizer avoids excessive 22h inter-day off-gap in freezing frost-risk weather` | [`BreastCoreTest.kt#L4846`](../app/src/test/java/de/breast/BreastCoreTest.kt#L4846) | Regression for Nov 21/25/28 `22h` gaps: at `0.5°C` with yesterday ending `07:30`, frost-gap penalties keep the inter-day gap `<= 18h`. |
| 64 | `HolisticScheduleOptimizer never splits DHW into short 60-min windows on dual-trough days` | [`BreastCoreTest.kt#L5180`](../app/src/test/java/de/breast/BreastCoreTest.kt#L5180) | Regression for Dec 2 split-window warmup waste: verifies dual-trough spot days schedule one contiguous `>= 150 min` DHW window calibrated to the real `75 min` coil warmup lag. |

---

## 6. Closed-Loop Digital Twin (`ControlUnitSimulator`), COP & Energy Model (12 tests)

| # | Test Name | Location | What It Verifies |
| :-: | :--- | :--- | :--- |
| 65 | `CopThermodynamicModel calculates realistic COP and scales with outdoor temperature` | [`BreastCoreTest.kt#L555`](../app/src/test/java/de/breast/BreastCoreTest.kt#L555) | Validates Carnot COP scales realistically between winter (`0°C`, `~3.0–4.5`) and mild spring (`15°C`, substantially higher). |
| 66 | `BuildingEnergyBalanceModel computes dynamic heating demand and screed buffering` | [`BreastCoreTest.kt#L579`](../app/src/test/java/de/breast/BreastCoreTest.kt#L579) | Checks 24h heat-loss calculation (`16.5 K × 0.150 kW/K = 2.475 kW`, `59.4 kWh/day`) and nominal required hours. |
| 67 | `ControlUnitSimulator reproduces Bosch HPC 410 operational logic on 8C day with 00_00-07_15 window` | [`BreastCoreTest.kt#L1611`](../app/src/test/java/de/breast/BreastCoreTest.kt#L1611) | Confirms delayed cut-in due to residual screed warmth at `00:00`, hysteresis cycling, and active compressor time below full window duration. |
| 68 | `ControlUnitSimulator scales up active run time in freezing 0C weather` | [`BreastCoreTest.kt#L1653`](../app/src/test/java/de/breast/BreastCoreTest.kt#L1653) | Verifies freezing `0°C` days drive longer compressor runtime and higher electricity draw than mild days. |
| 69 | `Verification of User Active Setup - Comfort 22C with 9_25h window produces realistic ~3 kWh electricity` | [`BreastCoreTest.kt#L2108`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2108) | Replays user's real `11.5°C` mild-day `08:30–17:45` setup and verifies duty-cycle equilibrium (`3.5–6.5h` active compressor, realistic `~3 kWh`). |
| 70 | `BuildingEnergyBalanceModel utilizes live measured screed return temp to sharply calibrate reheat need` | [`BreastCoreTest.kt#L2312`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2312) | Confirms a warm live screed (`25.5°C` vs `26.0°C` target) reduces modeled reheat energy vs. theoretical cold-start assumptions. |
| 71 | `ControlUnitSimulator correctly returns standby parasitic load when compressor modulation is zero` | [`BreastCoreTest.kt#L2356`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2356) | Ensures `0%` modulation returns `0.050 kW` parasitic baseline rather than being clamped to active compressor minimum (`0.45 kW`). |
| 72 | `ControlUnitSimulator simulates physical Bosch controller continuous heating on 4_4C cold day matching eMon ground truth` | [`BreastCoreTest.kt#L3937`](../app/src/test/java/de/breast/BreastCoreTest.kt#L3937) | Validates continuous heating behavior on a cold `4.4°C` November day (`00:00–10:00`) from `23.0°C` initial return matching eMon telemetry. |
| 73 | `ControlUnitSimulator applies single-phase 8A 1_84 kW linear power law and pauses CH during DHW diverter slots` | [`BreastCoreTest.kt#L4025`](../app/src/test/java/de/breast/BreastCoreTest.kt#L4025) | Verifies `1.84 * (mod/100) + 0.05` single-phase power math and confirms CH pauses during 7 DHW diverter slots (`<= 375 min` active CH). |
| 74 | `ControlUnitSimulator models freezing-fog icing derating and triggers Stage-1 eHeater on sustained sub-zero cold start` | [`BreastCoreTest.kt#L4887`](../app/src/test/java/de/breast/BreastCoreTest.kt#L4887) | Verifies zero derating at `+4°C`, `< 0.85` icing derating at `-0.5°C`, Stage-1 `eHeater` trigger (`>= 1.5 kWh`) on `-0.5°C` cold start, and `0.0 kWh` `eHeater` at `+1.8°C`. |
| 75 | `ControlUnitSimulator higher setback temperature reduces sub-zero eHeater consumption` | [`BreastCoreTest.kt#L4994`](../app/src/test/java/de/breast/BreastCoreTest.kt#L4994) | Compares `17.0°C` vs `19.5°C` setback at `-0.5°C`, verifying that a warmer setback floor reduces Stage-1 `eHeater` consumption during the comfort ramp. |
| 76 | `ControlUnitSimulator models closed-loop setback heating at eco 19_5C matching Dec 8-10 telemetry` | [`BreastCoreTest.kt#L5329`](../app/src/test/java/de/breast/BreastCoreTest.kt#L5329) | Replays mild `6.9°C` Dec 8–9 telemetry with `eco = 19.5°C`, verifying closed-loop part-load setback cruising (`1.5–6.5 kWh`, exact 24h energy conservation, clean comfort-window modulation) vs `eco = 16.0°C`. |

---

## 7. Telemetry Classification, Heating Curve & Nocturnal Setback Loss (14 tests)

| # | Test Name | Location | What It Verifies |
| :-: | :--- | :--- | :--- |
| 77 | `SetbackHeatLossEstimator accurately estimates building heat loss from return temperature cooldown` | [`BreastCoreTest.kt#L757`](../app/src/test/java/de/breast/BreastCoreTest.kt#L757) | Verifies 4h nocturnal setback (`25.0°C -> 23.3°C` at `10.8°C` outdoor) yields accurate `Hbld` and cooling slope. |
| 78 | `SetbackHeatLossEstimator strictly filters out daytime snapshots and enforces 2h after sunset rule` | [`BreastCoreTest.kt#L799`](../app/src/test/java/de/breast/BreastCoreTest.kt#L799) | Checks NOAA solar gating for Berlin (`52.52°N, 13.405°E`) rejects midday (`12:00 UTC`) and early post-sunset samples. |
| 79 | `SetbackHeatLossEstimator Model 3 accurately handles both warm screed discharge and prolonged whole-building cooldown` | [`BreastCoreTest.kt#L859`](../app/src/test/java/de/breast/BreastCoreTest.kt#L859) | Tests 2R2C dynamic capacitance expansion (`C_screed = 4.8` vs `C_screed + C_indoor = 13.3 kWh/K`) across warm-slab and prolonged whole-house decay. |
| 80 | `HeatingCurveAnalyzer integrates SetbackHeatLossEstimator to report clean nocturnal cooling rate without daytime distortion` | [`BreastCoreTest.kt#L921`](../app/src/test/java/de/breast/BreastCoreTest.kt#L921) | Confirms curve analyzer delegates nocturnal cooling estimation cleanly without daytime solar bias. |
| 81 | `SetbackHeatLossEstimator incorporates 25k historical heat loss baseline into nocturnal blocks` | [`BreastCoreTest.kt#L2062`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2062) | Verifies Bayesian weighted blending of fresh nocturnal blocks with the 25k historical `W/K` prior anchor. |
| 82 | `testBoschPointTActualHeatDemandDeserializationAndResolution` | [`BreastCoreTest.kt#L3640`](../app/src/test/java/de/breast/BreastCoreTest.kt#L3640) | Ensures authoritative `actualHeatDemand` classifies high-temp winter CH (`38°C/33°C`) as `isHeatingActive` rather than mislabeling it as DHW. |
| 83 | `HeatPumpTelemetrySnapshot classifies frost regime heating as active heating and reverse-cycle as defrost` | [`BreastCoreTest.kt#L3994`](../app/src/test/java/de/breast/BreastCoreTest.kt#L3994) | Verifies `demand = frost` with `Sup > Ret` is `isHeatingActive`, while `Sup < Ret - 0.2 K` is classified as `isDefrostActive`. |
| 84 | `extractCleanScreedReturnTempC excludes DHW coil spikes and prevents 0-percent modulation collapse` | [`BreastCoreTest.kt#L4674`](../app/src/test/java/de/breast/BreastCoreTest.kt#L4674) | Regression for Nov 20–26 `0%` mod bug: ignores `42.2°C` DHW and post-DHW purge frames (`ret > sup + 1.5`), and verifies optimizer rejects raw `46.9°C` input. |
| 85 | `SetbackHeatLossEstimator rejects null modulation and short post-compressor cycling gaps during raised eco setback` | [`BreastCoreTest.kt#L5221`](../app/src/test/java/de/breast/BreastCoreTest.kt#L5221) | Regression for Dec 5–8 raised `eco = 19.5°C` nocturnal cycling skew: rejects snapshots with `null` modulation and short `1.5h` `0%`-mod pauses between active compressor pulses. |
| 86 | `SetbackHeatLossEstimator trims 30-min post-compressor pipe transient on long zero-mod nocturnal decay` | [`BreastCoreTest.kt#L5277`](../app/src/test/java/de/breast/BreastCoreTest.kt#L5277) | Verifies the `30 min` post-compressor settling trim removes steep initial pipe-flush drop and recovers the true `0.25 K/h` passive cooling rate over the remaining `3.0h` zero-modulation tail. |
| 87 | `analyzeHeatingCurve returns null when fewer than 5 valid heating snapshots exist` | [`HeatingCurveAnalyzerTest.kt#L14`](../app/src/test/java/de/breast/telemetry/HeatingCurveAnalyzerTest.kt#L14) | Ensures insufficient telemetry (< 5 valid CH points) returns `null` safely. |
| 88 | `analyzeHeatingCurve correctly fits linear slope and estimates flow temperatures` | [`HeatingCurveAnalyzerTest.kt#L33`](../app/src/test/java/de/breast/telemetry/HeatingCurveAnalyzerTest.kt#L33) | Validates curve fitting against an ideal floor curve (`T_flow = 33.0 - 0.45 * T_out` across `5°C`, `10°C`, `15°C`). |
| 89 | `analyzeHeatingCurve filters out initial cold-start warmup transients when steady state data exists` | [`HeatingCurveAnalyzerTest.kt#L60`](../app/src/test/java/de/breast/telemetry/HeatingCurveAnalyzerTest.kt#L60) | Verifies first-15-min cold-start ramp points (`20/22/24°C`) are excluded so steady-state equilibrium (`33.0°C` at `0°C`) is undistorted. |
| 90 | `build24hHourlyProfile correctly buckets snapshots and computes averages` | [`HeatingCurveAnalyzerTest.kt#L90`](../app/src/test/java/de/breast/telemetry/HeatingCurveAnalyzerTest.kt#L90) | Tests 24-hour hourly bucketing and mean calculations across snapshots. |

---

## 8. Empirical Modulation, DHW & Adaptive Online Observers (11 tests)

| # | Test Name | Location | What It Verifies |
| :-: | :--- | :--- | :--- |
| 91 | `EmpiricalModulationAnalyzer extracts ground-truth regression and predicts inverter power` | [`BreastCoreTest.kt#L1422`](../app/src/test/java/de/breast/BreastCoreTest.kt#L1422) | Verifies steady-state extraction across `10°C` and `12°C` runs fits `~46% @ 10°C` and predicts inverter power. |
| 92 | `EmpiricalModulationAnalyzer returns null on insufficient data` | [`BreastCoreTest.kt#L1486`](../app/src/test/java/de/breast/BreastCoreTest.kt#L1486) | Ensures analyzer returns `null` when too few steady-state heating samples exist. |
| 93 | `EmpiricalModulationAnalyzer ignores tainted snapshots with mismatched target setpoint` | [`BreastCoreTest.kt#L1506`](../app/src/test/java/de/breast/BreastCoreTest.kt#L1506) | Confirms `25.5°C` test spikes (`55%` mod) are excluded when calibrating the `21.5°C` setpoint curve (`~31%`). |
| 94 | `EmpiricalModulationAnalyzer incorporates 25k historical prior anchor into new telemetry regression` | [`BreastCoreTest.kt#L2015`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2015) | Verifies weighted blending pulls sparse recent modulation fits toward the 25k historical prior (`42% @ 10°C`). |
| 95 | `AdaptiveThermalObserver continuously learns Hbld and cooling rate from nocturnal telemetry via EMA` | [`BreastCoreTest.kt#L2174`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2174) | Validates clean 5h deep-night setback data updates `Hbld` and cooling rate via EMA and flags `isUpdated = true`. |
| 96 | `AdaptivePowerObserver continuously learns compressor electrical power from recorded energy and modulation via EMA` | [`BreastCoreTest.kt#L2238`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2238) | Verifies eMon `2.50 kWh / 5.0h @ 35% mod` infers `P_ref`, updates `estimatedPowerKw` via EMA, and records date `2026-11-06`. |
| 97 | `AdaptivePowerObserver rejects cycles with insufficient duration or negligible energy` | [`BreastCoreTest.kt#L2294`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2294) | Confirms short 15-minute defrost/transient bursts below `minActiveHours` are ignored. |
| 98 | `AdaptiveThermalObserver correctly evaluates timestamp ordering across timezone formats` | [`BreastCoreTest.kt#L2371`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2371) | Ensures an older UTC (`...Z`) block is recognized as earlier than a stored `+01:00` Berlin timestamp and skipped. |
| 99 | `EmpiricalDhwAnalyzer correctly identifies DHW cycles, calculates COP, electrical power, and cost` | [`BreastCoreTest.kt#L3471`](../app/src/test/java/de/breast/BreastCoreTest.kt#L3471) | Validates DHW cycle detection, `~50°C` condenser avg, `3.0–3.6` COP, `1.2–1.6 kW` power, and `0.8–1.5 kWh` cycle energy. |
| 100 | `EmpiricalModulationAnalyzer isolates space heating and excludes high-modulation DHW cycles` | [`BreastCoreTest.kt#L3526`](../app/src/test/java/de/breast/BreastCoreTest.kt#L3526) | Confirms `81%` modulation DHW spikes (even with `chStatus = "on"`) are excluded so space-heating `R²` remains `> 0.85`. |
| 101 | `AdaptivePowerObserver filters by Berlin local date and enforces monotonic lastLearnedPowerDate` | [`BreastCoreTest.kt#L4794`](../app/src/test/java/de/breast/BreastCoreTest.kt#L4794) | Regression for Nov 28 ping-pong bug: older dates never regress `lastLearnedPowerDate` or bump cycles, and `2026-11-28T23:30Z` maps to Berlin date `2026-11-29`. |

---

## 9. Autonomous Daemon, Enforced DB Ledger, Rollover & Challenger Modal (14 tests)

| # | Test Name | Location | What It Verifies |
| :-: | :--- | :--- | :--- |
| 102 | `AutoScheduleDaemon halts auto-sync and leaves heat pump untouched when manualAdjustmentDetected is active` | [`BreastCoreTest.kt#L353`](../app/src/test/java/de/breast/BreastCoreTest.kt#L353) | Verifies background daemon aborts immediately with `"manual adjustment detected, no further change"` when manual override flag is set. |
| 103 | `AutoScheduleDaemon does not automatically overwrite today schedule in background once already applied` | [`BreastCoreTest.kt#L393`](../app/src/test/java/de/breast/BreastCoreTest.kt#L393) | Confirms background ticks before 12:00 CET leave today's already-applied schedule untouched even if slider settings changed. |
| 104 | `AutoScheduleDaemon locks running schedule when half of runtime reached and preserves today on tomorrow sync` | [`BreastCoreTest.kt#L3141`](../app/src/test/java/de/breast/BreastCoreTest.kt#L3141) | Checks Midday Lock (`13:00`) preserves today (`10:00–15:00`), promotes yesterday's tomorrow card, and only pushes tomorrow. |
| 105 | `AutoScheduleDaemon allows today schedule sync before midday on force push` | [`BreastCoreTest.kt#L3218`](../app/src/test/java/de/breast/BreastCoreTest.kt#L3218) | Ensures a `10:00` force push with no active running schedule syncs both today and tomorrow. |
| 106 | `AutoScheduleDaemon preserves today schedule summary and settings when midday locked even when settings changed` | [`BreastCoreTest.kt#L3290`](../app/src/test/java/de/breast/BreastCoreTest.kt#L3290) | Confirms evening (`23:00`) force sync updates tomorrow without clobbering today's locked summary or applied temperature metadata. |
| 107 | `AutoScheduleDaemon strict background enforces tomorrow once on Day-Ahead publish and deduplicates DB` | [`BreastCoreTest.kt#L4260`](../app/src/test/java/de/breast/BreastCoreTest.kt#L4260) | Verifies strict background pushes fresh Day-Ahead tomorrow at `13:10`, records `ENFORCED` row in DB, and performs zero PUTs at `14:10` even if prices shift. |
| 108 | `AutoScheduleDaemon strict background pauses when live HP switch points differ from DB` | [`BreastCoreTest.kt#L4330`](../app/src/test/java/de/breast/BreastCoreTest.kt#L4330) | Confirms live Bosch HC1 switch-point drift (`180..720` vs DB `135..690`) halts background sync with zero PUTs and flags `manualAdjustmentDetected`. |
| 109 | `AutoScheduleDaemon foreground interactiveChallengeCheck detects MANUAL_OVERRIDE and enforces after confirmation` | [`BreastCoreTest.kt#L4382`](../app/src/test/java/de/breast/BreastCoreTest.kt#L4382) | Tests two-step foreground flow: auto-enforces fresh tomorrow, emits `MANUAL_OVERRIDE` challenge for modified today, then pushes and marks prior DB row `SUPERSEDED` once approved. |
| 110 | `AutoScheduleDaemon interactiveChallengeCheck emits BREAST_DB half-run challenge without overwriting HP` | [`BreastCoreTest.kt#L4456`](../app/src/test/java/de/breast/BreastCoreTest.kt#L4456) | Verifies pre-midday (`09:30`) foreground sync against an active DB schedule (`00:00–06:00`) emits `BREAST_DB` challenge with `isHalfRunTimeReached = true` without writing to HP. |
| 111 | `AutoScheduleDaemon heals drifted todayWindowSummary when SwitchProgramScheduler protects live HP schedule` | [`BreastCoreTest.kt#L4514`](../app/src/test/java/de/breast/BreastCoreTest.kt#L4514) | Regression for `07:59` drift bug: heals stale `13:30–23:30` UI summary back to live HP/DB `02:15–11:30` when today is protected. |
| 112 | `AutoScheduleDaemon reconcileStateForDay promotes yesterday tomorrow slot and clears stale dates` | [`BreastCoreTest.kt#L4570`](../app/src/test/java/de/breast/BreastCoreTest.kt#L4570) | Unit-tests day rollover promotion (`Nov 18 -> Nov 19`) and clearing of stale yesterday cards when neither prefs nor DB has today. |
| 113 | `AutoScheduleDaemon morning early return before 12h rolls over Nov 18 state to Nov 19` | [`BreastCoreTest.kt#L4608`](../app/src/test/java/de/breast/BreastCoreTest.kt#L4608) | Regression for Nov 19 `09:56` stuck-panel bug: verifies morning early return persists rolled-over `2026-11-19` Today state with zero HP PUTs. |
| 114 | `reconcileStateForDay promotes tomorrow applied temperature and heals stale midday-locked setpoint from DB` | [`BreastCoreTest.kt#L5478`](../app/src/test/java/de/breast/BreastCoreTest.kt#L5478) | Regression for stale `"Target modified (21.5°C vs applied 22.0°C)"` banner: verifies midnight rollover promotes `tomorrowAppliedSliderTempC` and same-day reconciliation heals stale `lastAppliedSliderTempC` from SQLite `enforced_schedules`. |
| 115 | `PointTApiClient parseHolidayStartStopRange parses Bosch holiday ranges and active date bounds` | [`BreastCoreTest.kt#L5584`](../app/src/test/java/de/breast/BreastCoreTest.kt#L5584) | Verifies Bosch `/system/holidayModes/hmX/startStop` ISO date and timestamp range parsing and inclusive active-date bounds used by the daemon's automatic vacation pause guard. |

---

## 10. Trilingual Localization (`BreastI18n`) & UI Presenters (10 tests)

| # | Test Name | Location | What It Verifies |
| :-: | :--- | :--- | :--- |
| 116 | `BreastI18n localization provides complete strings across EN, DE, and ZH without blank fields` | [`BreastCoreTest.kt#L2642`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2642) | Guards `AppStrings` JVM classloading and verifies every UI string across `EN`, `DE`, and `ZH` is non-blank. |
| 117 | `BreastI18n notification localization provides complete localized strings across EN, DE, and ZH` | [`BreastCoreTest.kt#L2718`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2718) | Ensures all notification channel names, descriptions, auth alerts, and sync status formats are non-blank across `EN`, `DE`, and `ZH`. |
| 118 | `BreastI18n helper methods dynamically translate physics audit, plan summaries, and curve summaries` | [`BreastCoreTest.kt#L2778`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2778) | Verifies dynamic translation helpers localize switch-point labels (`HEATING ON`, `SETBACK`, `DHW low/off`) and physics summaries into `DE` and `ZH`. |
| 119 | `ScheduleChallengeStrings localization is non-blank across EN, DE, and ZH` | [`BreastCoreTest.kt#L4242`](../app/src/test/java/de/breast/BreastCoreTest.kt#L4242) | Confirms all 11 schedule comparison modal strings (`ScheduleChallengeStrings`) load cleanly and are non-blank in `EN`, `DE`, and `ZH`. |
| 120 | `SetbackSliderStrings are non-blank and well-formatted across EN, DE, ZH` | [`BreastCoreTest.kt#L4983`](../app/src/test/java/de/breast/BreastCoreTest.kt#L4983) | Confirms standalone `SetbackSliderStrings` (keeping `AppStrings` safely below the JVM 255-parameter cap) load cleanly and format temperatures in `EN`, `DE`, and `ZH`. |
| 121 | `EheaterSettingsStrings are non-blank across EN, DE, ZH` | [`BreastCoreTest.kt#L5104`](../app/src/test/java/de/breast/BreastCoreTest.kt#L5104) | Confirms standalone `EheaterSettingsStrings` load cleanly with non-blank titles, descriptions, and labels across `EN`, `DE`, and `ZH`. |
| 122 | `SettingsAnalysisPresenter buildSetbackUiModel executes cleanly across EN, DE, and ZH without formatting crashes` | [`BreastCoreTest.kt#L2823`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2823) | Exercises `String.format` and badge construction for nocturnal setback diagnostics (with/without 25k prior) across all 3 languages. |
| 123 | `SettingsAnalysisPresenter buildModulationUiModel executes cleanly across EN, DE, and ZH without formatting crashes` | [`BreastCoreTest.kt#L2906`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2906) | Exercises inverter modulation UI model formatting, anchor chips, and corridor tables across `EN`, `DE`, and `ZH`. |
| 124 | `SettingsAnalysisPresenter buildPowerUiModel executes cleanly across EN, DE, and ZH without formatting crashes` | [`BreastCoreTest.kt#L2966`](../app/src/test/java/de/breast/BreastCoreTest.kt#L2966) | Exercises adaptive eMon power calibration UI model formatting across `EN`, `DE`, and `ZH`. |
| 125 | `SettingsAnalysisPresenter executeSafeClearDatabase in dev mode safely copies and deletes copy while preserving real database` | [`BreastCoreTest.kt#L3025`](../app/src/test/java/de/breast/BreastCoreTest.kt#L3025) | Verifies dev-mode DB clear copies and purges only the temporary copy so real user telemetry is never destroyed. |
