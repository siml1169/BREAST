# BREAST Heatpump Engineering Postmortem & Technical Discoveries

This document is the deduplicated engineering record of reverse-engineering breakthroughs, production incident root-cause analyses, technical dead-ends, and architectural resolutions for **BREAST Heatpump** (*Bosch Reverse Engineered API Smart Tool for Heatpump*). Entries are organized by subsystem so overlapping historical investigations are consolidated rather than repeated.

---

## Part I — Bosch Hardware, Auth & PointT Cloud Protocol

### 1.1 Bosch SingleKey ID OAuth2 + PKCE Integration
* **Problem:** Bosch's SingleKey ID authorization server (`https://singlekey-id.com/auth/connect/authorize`) rejects `localhost` or custom HTTP redirects for the official PointT client ID (`762162C0-FA2D-4540-AE66-6489F189FADC`), enforcing the Android custom scheme `com.bosch.tt.dashtt.pointt://app/login?code=...`.
* **Resolution:** Implemented an in-app `WebViewClient` interceptor in [`MainActivity.kt`](../app/src/main/java/de/breast/ui/MainActivity.kt) that captures the redirect `code`, exchanges it via RFC 7636 **PKCE (`S256`)** in [`SingleKeyAuthManager.kt`](../app/src/main/java/de/breast/auth/SingleKeyAuthManager.kt), encrypts tokens in Android Keystore (`KeystoreSecretStore.kt`), and refreshes expired access tokens transparently via `refresh_token`.

### 1.2 PointT SwitchProgram Payload Format (`HTTP 400 / 422`)
* **Problem:** Writing switch programs to `/heatingCircuits/hc1/switchPrograms/{A|B}` initially failed with `HTTP 400` / `HTTP 422`.
* **Root Cause:** Legacy KM200 gateways expect a wrapped `{ "switchPoints": [...] }` object, whereas modern **K30 / PointT** gateways (verified via decompiled `com.bosch.tt.dashtt` `@JvmInline value class PutSwitchPoints`) require a **top-level JSON array** `[ {"dayOfWeek": "Mo", "setpoint": "comfort2", "time": 180} ]` and return `HTTP 204 No Content`. Additionally, the Bosch **HPC 410** controller enforces a strict **2 switch points per day (1 contiguous ON/OFF block)** limit on `hc1`.
* **Resolution:** [`PointTApiClient.putSwitchProgramDetailed()`](../app/src/main/java/de/breast/api/PointTApiClient.kt) sends the top-level JSON array first with fallback to the wrapped format, and `SwitchProgramResource.maxNbOfSwitchPointsPerDay` defaults to `2` across the client and schedulers.

### 1.3 Hardware Profile, K30 RF Cloud-Only API & `/recordings/` Energy Unlock
* **Hardware Identified (`/system/info`):** Bosch Compress 7400i AW (`CS7400iAW 9 OR-S`) single-phase 230V inverter heat pump (8A single-phase compressor rating $\approx 1.84\text{ kW}$ @ $100\%$ modulation; AWM 9 indoor unit with 9.0 kW staged `eheater` and 120L `Trennspeicher` buffer), controlled by `HPC410` (FW `73.03`) + `CUHP` (FW `01.20`) via **Connect-Key K30 RF** (FW `15.00.01`).
* **Local API Dead-End:** Unlike the dual-button **K40 RF** (which exposes a local LAN HTTP API), the single-button **K30 RF** has no local web server and communicates exclusively through the PointT Cloud.
* **Cloud Telemetry & Energy Recordings Discovery:**
  * Real-time operational state is read from `/heatSources/actualModulation` and `/heatSources/actualHeatDemand` (`["ch"]`, `["dhw"]`, `["frost"]`, or `[]`).
  * Direct `GET` requests to `/recordings/heatSources/emon/*` return `HTTP 403 Forbidden` unless an explicit query parameter `?interval=YYYY-MM-DD` (daily) or `?interval=YYYY-MM` (monthly) is supplied. Providing `?interval=` unlocks unredacted `kWh` history for `emon/ch/compressor`, `emon/dhw/eheater`, `emon/total/compressor`, and `emon/total/outputProduced` (confirming peak-winter seasonal COP $4.09$ in January 2026).

---

## Part II — Hydraulic Coupling, DHW Dynamics & Cold-Snap Incidents

### 2.1 Evolution from Unified Scheduling to Decoupled CH / DHW & Sunday Disinfection
* **Initial Design:** Early versions kept CH (`hc1`) and DHW (`dhw1`) on a unified switch window, relying on the 120L buffer tank to bridge 45-minute *Warmwasservorrang* (3-way diverter valve) cycles.
* **Why It Evolved:** Running DHW inside a cold overnight CH trough lowered DHW COP and conflicted with Bosch's Sunday 12:00 thermal disinfection (`eheater` + 0% compressor). BREAST moved to **decoupled DHW scheduling** (placing DHW in warmer/cheaper daytime troughs) with a dedicated Sunday `11:30–13:30` disinfection blackout window so CH does not collide with the 3-way valve.

### 2.2 DHW Coil Return Temp Contaminating `liveStartingReturnTempC` (Nov 2026 Cold-Snap Incident)
* **Symptom:** Across a 14-day production run (Nov 15–29, 2026), **4 schedules** (Nov 20, Nov 22, Nov 23, Nov 26) predicted **`0.0%` modulation and `0.28–0.45 kWh`** (pure 45W standby) despite freezing `1–4°C` ambient forecasts, blinding the optimizer to price and COP differences across candidate windows.
* **Root Cause:** Every affected schedule was computed around `13:06–14:06 CET` while Bosch was actively running DHW (`demand = dhw`). During DHW, the heat-exchanger return sensor measures the **DHW coil loop (`36.7–56.8°C`)**, not the floor screed (`23–26°C`). Passing raw `latestSnap?.returnTempC` into `HolisticOptimizationConfig.liveStartingReturnTempC` caused `ControlUnitSimulator` to treat the floor slab as `42–57°C` (far above the `27–31°C` target) and predict zero heating demand.
* **Resolution:**
  1. Added [`HeatPumpTelemetrySnapshot.extractCleanScreedReturnTempC()`](../app/src/main/java/de/breast/telemetry/HeatPumpTelemetrySnapshot.kt), scanning recent history while skipping `isDhwActive`, `isThermalDisinfectionActive`, `isDefrostActive`, out-of-range returns (`!in 14.0..33.5°C`), and post-DHW hot-coil purge frames (`returnTempC > supplyTempC + 1.5°C`).
  2. Added a defensive `14.0..33.5°C` guard directly inside [`HolisticScheduleOptimizer.kt`](../app/src/main/java/de/breast/optimizer/HolisticScheduleOptimizer.kt) so contaminated return readings can never enter `projectedMidnightReturn`.

### 2.3 Freezing-Weather `105-min` `low` DHW Cutoff & Misleading Sunday Status (Nov 2026 Incident)
* **Symptom:** On Nov 25 (`12:00–13:45`), Nov 26 (`04:00–05:45`), and Nov 28 (`12:30–14:15`), Bosch ran `demand = dhw` for the entire `105-min` (`1.75h`) window in `low` mode, yet the condenser only climbed slowly (`31 -> 41–46°C`) and top tank temperature stayed flat or dropped (`45.4 -> 45.0°C`, `40.6 -> 40.7°C`, `37.4 -> 36.8°C`) before the `off` switch point terminated charging. By Nov 29 morning the tank cooled to **`34.0°C`**. Meanwhile, Nov 29's physics breakdown logged `"Storage temperature 37.4°C satisfied"`.
* **Root Cause:**
  1. `computeRequiredDhwSlots()` in [`HolisticScheduleOptimizer.kt`](../app/src/main/java/de/breast/optimizer/HolisticScheduleOptimizer.kt) ignored `liveDhwTankTempC` whenever `date != todayDate` (which is **every** Day-Ahead tomorrow schedule), hardcoding `41.5°C` and capping duration at `90–135 min` (`105 min` actual) without accounting for slower condenser lift in freezing ambient temperatures (`< 4°C`).
  2. The breakdown `else` branch printed `"Storage temperature %.1f°C satisfied"` whenever compressor DHW modeling was skipped — including Sundays when thermal disinfection handled DHW.
* **Resolution:**
  1. Propagated live cold tank temperatures forward into tomorrow's Day-Ahead `projectedStartTempC`.
  2. Scaled effective DHW lift rate and coil warm-up lag when `avgOutdoorTempC < 4.0°C`, raising the cold-weather/cold-tank DHW cap to **`165 min` (`2.75h`)**.
  3. Updated Sunday audit breakdown text to explicitly state `"Handled by Sunday Thermal Disinfection (live tank ...)"`.

---

## Part III — Scheduling State Machine, Protection & Rollover Incidents

### 3.1 Midnight Boundary Handling (`24:00` Single SwitchPoint Leakage)
* **Problem:** Ending a cheap block at `24:00` with a forced `23:45` OFF point wasted 15 minutes of cheap power, while omitting the OFF point risked inheriting the ON state across midnight into the next day.
* **Resolution:** [`SwitchProgramScheduler.kt`](../app/src/main/java/de/breast/optimizer/SwitchProgramScheduler.kt) supports windows extending cleanly to `24:00` while explicitly grounding the leading state when the subsequent day's program is written.

### 3.2 Hardware-Protected Schedule UI Drift (`07:59` Incident) & Enforced Schedule Ledger
* **Symptom (Nov 15, 2026):** At `07:59 CET`, `SwitchProgramScheduler` correctly protected today's running `02:15–11:30` window on the heat pump (half-runtime reached), yet `AutoScheduleDaemon` overwrote `ScheduleSyncState.todayWindowSummary` with a recalculated `13:30–23:30` window, making the dashboard lie about what Bosch was actually executing.
* **Root Cause:** `syncSchedulesToHeatPumpDetailed` did not return `protectedDays`, and `AutoScheduleDaemon` blindly persisted the discarded `todayPlan` into `ScheduleSyncState`. Separately, foreground sync wiped `lastSyncedTodayDate` / `lastSyncedTomorrowDate` and relied on a 3-tap timer barrier instead of comparing against an authoritative persisted ledger.
* **Resolution:**
  1. Added SQLite `DB_VERSION = 3` table `enforced_schedules` (`EnforcedScheduleRecord`) in [`SqliteTelemetryStore.kt`](../app/src/main/java/de/breast/telemetry/SqliteTelemetryStore.kt) with deduplication (`STATUS_ENFORCED` / `STATUS_SUPERSEDED`).
  2. Returned `protectedDays` and `liveTodayWindows` from [`SwitchProgramScheduler.kt`](../app/src/main/java/de/breast/optimizer/SwitchProgramScheduler.kt), filtered protected days out of DB/UI writes, and self-healed drifted `todayWindowSummary` entries from live HP switch points.
  3. Split background vs. foreground policy in [`AutoScheduleDaemon.kt`](../app/src/main/java/de/breast/daemon/AutoScheduleDaemon.kt) and [`MainActivity.kt`](../app/src/main/java/de/breast/ui/MainActivity.kt): background stays strictly **once-per-day Day-Ahead (`>= 12:00 CET`) + missed-day catch-up**, while foreground Sync raises an interactive **Schedule Comparison Modal** (`BREAST_DB` / `MANUAL_OVERRIDE` / `LEGACY_HP`) whenever a challenger differs from the active schedule.

### 3.3 Midnight Day-Rollover Stall & Pull-to-Refresh Side Effects (Nov 19, 2026 Incident)
* **Symptom:** After midnight on Nov 19 (`09:56 CET`), the **Scheduled Lowest-Price Windows** panel remained stuck displaying yesterday (`2026-11-18`) as "Today", and dragging down to refresh could invoke `AutoScheduleDaemon.runHourlyCheckCycle(forcePush = false)` and push schedules to the heat pump.
* **Root Cause:** Early returns before `12:00 CET` in `AutoScheduleDaemon.runHourlyCheckCycle` (already-applied DB date, `manualAdjustmentDetected`, or `!shouldPushNow`) exited without promoting `lastSyncedTomorrowDate == todayStr` to Today, and `MainActivity.refreshUiStatus()` rendered `ScheduleSyncState` verbatim without checking the current `Europe/Berlin` date or `enforced_schedules`.
* **Resolution:**
  1. Added [`AutoScheduleDaemon.reconcileStateForDay()`](../app/src/main/java/de/breast/daemon/AutoScheduleDaemon.kt) and invoked it at the start of `runHourlyCheckCycle()` (persisting immediately before any early return) and inside `MainActivity.refreshUiStatusSuspend()`.
  2. Converted `performSwipeToRefresh()` in [`MainActivity.kt`](../app/src/main/java/de/breast/ui/MainActivity.kt) to be **strictly read-only**: fetches live telemetry, reconciles Today/Tomorrow cards from DB, and forces a full UI redraw without ever pushing switch programs.

### 3.4 Budget Cap Enforcement & Multi-Objective Arbitrage Bugs (Consolidated)
* **Issue A — Multi-Objective Budget Undercutting:** Formulating `rawBudget` as total daily euro spend caused normalized cost to approach $0$ as runtime shrank, so Budget Priority ($w_{\text{budget}} = 0.60$) collapsed `6.0h` requests down to `1.5h`.
  * *Fix:* Redefined $J_{\text{budget}} = \bar{c}_{\text{gross}}$ (price-arbitrage rate per kWh) with a non-negative runtime floor and explicit deficit penalty $2.5 \cdot (\max(0, t_{\text{target}} - t_{\text{dur}}))^{1.6}$, plus Two-Stage Budget Evaluation with Marginal Cost Edge Shaving ($c_{\text{gross}} / \text{COP}$).
* **Issue B — Non-Holistic Mode Budget Bypass:** `AndroidPrefsStores.buildScheduleConfig()` previously set `dailyBudgetEuro = if (isHolistic) dailyBudgetEuro else null`, disabling budget cuts in Standard mode, while `EditText` inputs only persisted on focus loss.
  * *Fix:* Unconditionally passed `dailyBudgetEuro`, added real-time `addTextChangedListener` persistence, and called `saveInputsToSettings()` before manual syncs.
* **Known Limitation (Noted Nov 29):** `dailyBudgetEuro` currently caps the active CH window cost (`metrics.euroCost`); Sunday `12:00` eHeater disinfection (`+3.33 €`) and setback draw are reported in the 24h total (`8.27 €` on Nov 29) without triggering a CH budget cut.

---

## Part IV — Telemetry, Thermodynamics & Adaptive Calibration

### 4.1 Empirical Linear Regression vs. Physical HPC410 Non-Linear Curvature
* **Problem:** Fitting $T_{\text{supply}} = a - b \cdot T_{\text{outdoor}}$ over narrow mild-weather bands ($10^\circ\text{C}–16^\circ\text{C}$) produced erratic slopes ($0.05–1.20$) unrelated to the real Bosch heating curve.
* **Resolution:** Replaced linear regression with the physical **Bosch HPC 410 / Buderus Logamatic** exponential curve:
  $$T_{\text{supply}} = T_{\text{base}} + \frac{T_{\text{design}} - T_{\text{base}}}{(-10 - 20)^\alpha} \cdot (T_{\text{outdoor}} - 20)^\alpha + \Delta T_{\text{parallel}}, \quad \alpha \approx 0.8$$
  overlaying live steady-state and transient telemetry directly against the manufacturer reference curve.

### 4.2 `AdaptivePowerObserver` Yesterday/Today Ping-Pong & UTC Date Mismatch (Nov 2026 Incident)
* **Symptom:** `learned_power_cycle_count` inflated from `89` (Nov 19) to `153` (Nov 28) — `+64` cycles in 9 days — and Nov 28 `13:07` logs showed both `2026-11-27` (`P_ref = 0.42 kW`) and incomplete `2026-11-28` (`E = 11.00 kWh, t = 11.6h -> P_ref = 0.70 kW`) calibrating back-to-back in one run.
* **Root Cause:**
  1. `AutoScheduleDaemon` passed `listOf(yesterday, today)` whenever `now >= 12:00`, while `AdaptivePowerObserver` persisted only a single `lastLearnedPowerDate` string — causing every afternoon run to overwrite `yesterday -> today` and re-learn both dates on the next run.
  2. `AdaptivePowerObserver.performOnlineCalibration()` filtered snapshots by `s.timestampIso.startsWith(dateStr)` (**UTC** prefix) rather than `Europe/Berlin` local calendar day, shifting the `23:00–24:00 CET` hour across Bosch eMon daily buckets.
* **Resolution:**
  1. Restricted `AutoScheduleDaemon` to calibrate strictly on **completed `today.minusDays(1)`**.
  2. Enforced a monotonic `date <= lastLearnedPowerDate` guard in [`AdaptivePowerObserver.kt`](../app/src/main/java/de/breast/telemetry/AdaptivePowerObserver.kt) and switched snapshot filtering to `Instant.ofEpochSecond(s.epochSeconds).atZone(SpotPriceClient.BERLIN_ZONE).toLocalDate() == targetDate`.

### 4.3 Sub-3°C `demand = frost` Out-of-Window Heating & `22h` Inter-Day Gaps (Nov 2026 Incident)
* **Symptom:** Once outdoor temps dropped below `3°C` (Nov 20–29), Bosch ran `14–16.3 h/day` in `demand = frost`, with **`5.9–8.0 h/day` outside BREAST's scheduled cheap windows** (e.g., `51–93%` modulation during `eco @ 17.0°C` overnight/evening). Three days (Nov 21: `21.8h`, Nov 25: `21.2h`, Nov 28: `22.2h`) exceeded the nominal `16h` off-gap limit.
* **Root Cause:** Below `~3°C`, Bosch K30's `eco @ 17.0°C` reduced/frost mode does not shut the compressor off completely once the screed cools toward `22.5°C`. Meanwhile, `maxAllowedInterDayOffHours = 16.0` in [`HolisticScheduleOptimizer.kt`](../app/src/main/java/de/breast/optimizer/HolisticScheduleOptimizer.kt) applied only a mild penalty (`0.5 * excess^1.3`) to `rawComfort`, which spot-price weights easily overrode.
* **Resolution:** Strengthened the inter-day gap penalty in freezing weather (`avgDayOutdoorT <= 4.0°C`) across `rawComfort`, `rawEfficiency`, and `rawBudget` (`frostGapBudgetPenalty`) so the optimizer avoids `21–22h` gaps that trigger expensive evening frost-mode rebounds.

### 4.4 Missing Spot Prices (`94% NULL`) in 15-Minute Telemetry Snapshots (Nov 2026 Incident)
* **Symptom:** `73–80` of `~80` daily snapshots in `telemetry_snapshots` had `spot_gross_ct = NULL`.
* **Root Cause:** Only `AutoScheduleDaemon.runHourlyCheckCycle()` attached spot prices; `ScheduleAlarmReceiver` (`ACTION_TELEMETRY_TICK`) and `MainActivity` manual/pull-to-refresh polls called `getHeatPumpTelemetry(gatewayId)` without spot context.
* **Resolution:** Added [`AndroidPrefsSpotCache`](../app/src/main/java/de/breast/auth/AndroidPrefsStores.kt) populated whenever `AutoScheduleDaemon` fetches Day-Ahead slots (with one-time cache-miss seeding in `ScheduleAlarmReceiver`), wiring `spotPriceGrossCt` and `spotPriceNetCt` into all 15-minute background and foreground telemetry polls.

### 4.5 Sub-Zero Pre-Dawn `eHeater` Saturation Trips (`8 kWh` Resistive Burn, Nov 24 & Nov 29 Incidents)
* **Symptom:** Starting a `+5 K` setback-to-comfort ramp (`17.0°C -> 22.0°C`) during sub-zero pre-dawn frost (`-0.4°C` to `-0.7°C` on Nov 24 `05:01–06:39` and Nov 29 `04:01–06:16`) saturated the compressor at `100%` while evaporator icing cut $\Delta T$ from `4.5 K` to `2.1 K`, tripping the Bosch HPC 410 Stage-1 `eheater` (`+3.0 kW` @ COP 1.0 → **`8 kWh` / `~2.63 €` net waste** on Nov 29) even though the compressor held `34°C` supply at `61–87%` mod once warm.
* **Root Cause:** `ControlUnitSimulator` capped modulation at `100%` without modeling evaporator icing derating (`-2.0°C..+1.0°C`) or the HPC 410 `Zuheizer` saturation integral, making cheap sub-zero pre-dawn slots appear cheaper than warmer daytime windows (`+1–2°C`, `0 kWh` `eheater`).
* **Resolution:**
  1. Added `computeCompressorThermalDerating()` (ambient air density + freezing-fog icing dip centered at `-0.5°C`) and a Bosch HPC 410 Stage-1 `eheater` saturation integral (`>= 95%` mod, `Tout <= 0.0°C`, `>= 90 min` return deficit → `+3.0 kW` @ COP 1.0) to [`ControlUnitSimulator.kt`](../app/src/main/java/de/breast/optimizer/ControlUnitSimulator.kt).
  2. Priced the real COP-1.0 `eheater` economic waste into `rawBudget` and `rawEfficiency` in [`HolisticScheduleOptimizer.kt`](../app/src/main/java/de/breast/optimizer/HolisticScheduleOptimizer.kt) (while strictly preserving the 2 switch points/day cap) and surfaced predicted CH `eheater` kWh/€ in the Physics & Thermodynamic Audit modal.

---

## Part V — Android Platform & Runtime Engineering

### 5.1 Background Execution: `JobScheduler` vs. `AlarmManager`
* **Problem:** Android `JobScheduler` enforces a 15-minute minimum period and defers periodic jobs under Doze, breaking high-frequency telemetry logging.
* **Resolution:** Dual execution in [`AutoScheduleDaemon.kt`](../app/src/main/java/de/breast/daemon/AutoScheduleDaemon.kt): `JobScheduler` (`SpotScheduleJobService`) handles daily Day-Ahead syncs, while `AlarmManager.setAndAllowWhileIdle()` (`ScheduleAlarmReceiver`, `android:exported="false"`) drives exact `1–60 min` telemetry ticks and is restored across reboots by `BootCompletedReceiver`.

### 5.2 Android 15 (`targetSdk 35`) Edge-to-Edge IME Overlap
* **Problem:** Android 15 enforces Edge-to-Edge rendering where `adjustResize` alone fails to push `ScrollView` inputs above the soft keyboard.
* **Resolution:** Configured `ScrollView.isFillViewport = true`, applied `ViewCompat.setOnApplyWindowInsetsListener` for `systemBars() or displayCutout() or ime()`, and scrolled focused fields cleanly into view in [`MainActivity.kt`](../app/src/main/java/de/breast/ui/MainActivity.kt).

### 5.3 JVM 255-Parameter Limit on Kotlin `data class AppStrings` (`ClassFormatError`)
* **Symptom (Nov 15, 2026):** Adding 11 localized fields for the schedule comparison dialog to `AppStrings` compiled cleanly with `kotlinc` but threw `java.lang.ClassFormatError: Too many arguments in method signature in class file de/breast/ui/AppStrings` at JVM classload time (caught by unit tests before device deployment).
* **Root Cause:** JVM/ART methods cap parameter descriptors at 255 slots; Kotlin `data class` constructors and generated `copy$default` methods (which add `this`, bitmask `int`s, and a marker `Object`) hit that ceiling around ~245 properties.
* **Resolution:** Extracted the modal strings into a separate `ScheduleChallengeStrings` data class (`BreastI18n.challengeStringsFor(lang)`) alongside `NotificationStrings` and `DisinfectionStrings` in [`BreastI18n.kt`](../app/src/main/java/de/breast/ui/BreastI18n.kt).

---

## Part VI — Prior Art & Open-Source Lineage

BREAST Heatpump builds on foundational reverse-engineering work by the Bosch Thermotechnology open-source community:
1. **`guim31/gladys-bosch-homecom` (Guillaume Morin):** PointT cloud API domain (`pointt-api.bosch-thermotechnology.com/pointt-api/api/v1`), `/gateways` routes, and resource/recording JSON structures.
2. **`serbanb11/bosch-homecom-hass` (@serbanb11):** Architectural distinction between **K30 RF** (cloud-only) and **K40 RF** (local LAN API).
3. **`karl2510/homecom_alt` (@karl2510):** Bosch SingleKey ID OAuth2 PKCE flow, client ID scopes (`pointt.gateway.resource.dashapp`, `pointt.castt.flow.token-exchange`), and mobile redirect scheme.
4. **`pschmitt/bosch-thermostat-client-python` (Pawel Schmitt & contributors):** Bosch/Buderus nested resource tree mapping and thermostat characteristics.
5. **Weather & Spot Price Infrastructure:** Open-Meteo / DWD ICON for hourly ambient & solar forecasts; Vattenfall Davis, Fraunhofer ISE Energy-Charts, and aWATTar for EPEX Spot `DE-LU` prices.
