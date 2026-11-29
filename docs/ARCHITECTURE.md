# BREAST Heatpump System Architecture Documentation

*Languages / Sprachen / 语言: **English** | [Deutsch](ARCHITECTURE_DE.md) | [中文](ARCHITECTURE_ZH.md)*

This document describes the software architecture, data flow, background scheduling mechanisms, and physical heating plant integration of the **BREAST Heatpump** (*Bosch Reverse Engineered API Smart Tool for Heatpump*) application.

---

## 1. High-Level Architecture Diagram

```mermaid
flowchart TD
    subgraph UI ["Presentation Layer (de.breast.ui)"]
        MA["MainActivity\n(Adaptive System Theme & Edge-to-Edge)"]
        Dashboard["Schedule Cards\n& Sliders (Temp & Duration)"]
        BudgetCard["Card 4: Operating Budget\n& Avg Power Draw (kW)"]
        AutoCard["Card 5: Background Sync\n& EPEX Daemon"]
        CurveView["HeatingCurveChartView\n& Fullscreen Visualizer"]
        SettingsAct["SettingsActivity\n(Tariff Compositor & Empirical Calibration)"]
    end

    subgraph Core ["Optimization & Physics Engine (de.breast.optimizer)"]
        HolisticOpt["HolisticScheduleOptimizer\n(Multi-Objective MPC Engine)"]
        ControlTwin["ControlUnitSimulator\n(Closed-Loop Rego Twin & Screed ODE)"]
        BldgModel["BuildingEnergyBalanceModel\n(Heat Loss H & Thermal Inertia)"]
        CopModel["CopThermodynamicModel\n(Carnot Efficiency Curve)"]
        Scheduler["SwitchProgramScheduler\n(Static Lowest-Price Finder & Budget Cut)"]
    end

    subgraph Daemon ["Background Execution (de.breast.daemon)"]
        AutoDaemon["AutoScheduleDaemon\n(Hourly Check State Machine & Idempotency)"]
        JobSvc["SpotScheduleJobService\n(JobScheduler Daily Sync)"]
        AlarmMgr["AlarmManager Tick\n(1–60 min Telemetry Alarm)"]
        BootRx["BootCompletedReceiver\n(Auto-Restore on Reboot)"]
    end

    subgraph Data ["Persistence & Telemetry (de.breast.auth & telemetry)"]
        Prefs["AndroidPrefsStores\n(Tokens, Settings, Sync State)"]
        Sqlite["SqliteTelemetryStore\n(breast_telemetry.db)"]
        AdaptiveObs["AdaptiveThermalObserver\n(Online Screed Learning & EMA)"]
    end

    subgraph External ["External Services & APIs"]
        SpotAPI["EPEX Spot DE-LU\n(Vattenfall, Energy-Charts & aWATTar)"]
        WeatherAPI["Open-Meteo Weather API\n(Hourly Outdoor Temp Forecast)"]
        SingleKey["Bosch SingleKey ID\n(OAuth2 + PKCE S256)"]
        PointT["Bosch PointT Cloud API\n(pointt-api.bosch-thermotechnology.com)"]
    end

    subgraph Hardware ["Heating Plant Hardware (Utility Room)"]
        K30["Connect-Key K30 RF\n(Gateway 101845229)"]
        HPC410["Bosch HPC 410 & CUHP\n(EMS 2.0 Bus Controller)"]
        Pump["CS7400iAW 9 OR-S\n(Inverter Air/Water Heat Pump)"]
        Buffer["120L Heating Buffer Tank\n(Trennspeicher / Decoupler)"]
        Floor["Underfloor Heating\n(HC1 - Flow max 50°C)"]
        DHW["Warm Water Cylinder\n(DHW1 - 3-Way Valve)"]
    end

    %% UI to Core & Data
    MA --> Dashboard & BudgetCard & AutoCard & CurveView
    Dashboard --> HolisticOpt & Scheduler
    BudgetCard --> Prefs
    CurveView --> Sqlite & Prefs
    SettingsAct --> Prefs

    %% Optimization Model Coupling
    HolisticOpt --> ControlTwin
    HolisticOpt --> BldgModel
    HolisticOpt --> CopModel
    HolisticOpt --> WeatherAPI
    HolisticOpt --> SpotAPI

    %% Core & Daemon Data Flow
    AutoDaemon --> HolisticOpt
    AutoDaemon --> Scheduler
    AutoDaemon --> PointT
    AutoDaemon --> SpotAPI
    JobSvc --> AutoDaemon
    AlarmMgr --> PointT
    AlarmMgr --> Sqlite
    BootRx --> JobSvc & AlarmMgr

    %% Storage & Online Learning connections
    Scheduler --> Prefs
    AutoDaemon --> Prefs & Sqlite
    Sqlite --> AdaptiveObs
    AdaptiveObs --> BldgModel

    %% External & Hardware Connections
    PointT <--> K30
    K30 <--> HPC410
    HPC410 --> Pump
    Pump --> Buffer & DHW
    Buffer --> Floor
    SingleKey -.-> PointT
```

---

## 2. Component Breakdown

### 2.1 Presentation Layer (`de.breast.ui`)
* **`MainActivity.kt`**:
  * Programmatic Android View architecture styled with an adaptive `UiPalette` supporting **Light & Dark modes** and **Android 15 Edge-to-Edge** with `WindowInsetsCompat.Type.ime()` automatic scroll adjustment.
  * **Card 1 (Hero Header)**: SingleKey ID connection status, live setpoint, and last sync timestamp.
  * **Card 2 (Target Comfort & Runtime)**:
    * `SeekBar` for Target Comfort Temperature (`15.0°C .. 30.0°C`, step `0.5°C`).
    * `SeekBar` for Target Daily Runtime (`0.5 h .. 16.0 h`, step `0.5 h`).
  * **Card 3 (Schedule Visualizer)**: Live Today & Tomorrow schedule cards displaying active heating windows, average spot price, estimated daily cost in EUR, and translated switch points. Reconciles day rollover automatically via `AutoScheduleDaemon.reconcileStateForDay()` against SQLite `enforced_schedules` and presents a localized **Schedule Comparison Modal** (`ScheduleChallengeStrings`) whenever a foreground challenger differs from the active DB or Bosch heat pump schedule. Pull-to-refresh (`performSwipeToRefresh`) is strictly read-only (live telemetry + UI reconciliation, never pushing schedules).
  * **Card 4 (Operating Budget & Heat Pump Power)**:
    * Hard daily budget cap input field (€/day).
    * Dynamic power model / power draw input field (kW) supporting automatic inverter modulation (`Auto (~0.6kW)`) and manual fixed power override.
    * Instant text watchers committing inputs immediately to persistent preferences.
  * **Card 5 (Background Automation & EPEX Spot Sync)**: Hourly daemon toggle, sync status badge, battery optimization shortcut, and full 7-day schedule inspector.
  * **Card 6 (Heating Curve & Telemetry View)**: Interactive non-linear supply curve with live sensor badges.
  * **Card 7 (Developer / Debug Console)**: Collapsible diagnostic terminal, telemetry toggle, recording frequency slider (`1 min .. 60 min`), and database management.
* **`HeatingCurveChartView.kt` & `HeatingCurveFullscreenActivity.kt`**:
  * Renders the manufacturer's non-linear supply water curve:

    ```math
    T_{\text{supply}} = T_{\text{base}} + \frac{T_{\text{design}} - T_{\text{base}}}{(-10 - 20)^\alpha} \cdot (T_{\text{outdoor}} - 20)^\alpha + \Delta T_{\text{parallel}}
    ```

  * Interactive fullscreen view supporting reference curves [1–5], steady-state and transient scatter points, live crosshair marker, and persistent chip selections synchronized with the dashboard.
* **`SettingsActivity.kt`**:
  * **Electricity Tariff Compositor & Multi-Model Pricing**:
    * Dynamic EPEX Spot Compositor: manual adjustment of net Base Working Price (`Arbeitspreis`), Monthly Base Fee (`Grundpreis`), and configurable VAT (`MwSt`) with one-tap presets (0%, 7%, 19%, 20%).
    * Direct precision decimal text input boxes (`EditText`) across all pricing parameters (supporting European comma `,` and standard dot `.`) without touch slider friction.
    * Peak / Off-Peak (ToU HT/NT): two-tier pricing model with custom HT/NT rates, night off-peak timetable, and weekend off-peak toggle. Synthesizes 15-minute price slots so downstream MPC optimization targets off-peak hours without external APIs.
    * Flat Rate (`Festpreis`): single-rate mode with direct text input where MPC optimizes schedule timing based on thermodynamic Carnot COP and solar gains.
    * Real-time contract letter preview displaying formula, floor gross price (at 0 ct spot), sample delivered rate (at 5 ct spot), and monthly base fee.
  * **Empirical Calibration & Telemetry Controls**:
    * Nocturnal Setback Analysis & building heat loss estimation with 25k historical anchor.
    * Inverter Modulation PID Model calibration with 2x2 metric chips and dynamic temperature operating corridor table.
    * Optimization preference selector (Comfort, Balanced, Efficiency, Budget).
    * Screed pre-heat buffering limit slider, parasitic load & submeter baseline configuration.
  * **Android 15 Edge-to-Edge Theme & Window Architecture**:
    * Custom `@style/Theme.BreastApp` theme inheriting from `@android:style/Theme.DeviceDefault.DayNight` with `windowNoTitle=true` and `windowActionBar=false`.
    * Window insets handling with `WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()` ensuring UI content begins below the camera punch-hole cutout and status bar.
    * Clean single-entry navigation with sole `⚙ Settings` button in `topNavBar` (removed duplicate hero card button).
    * Horizontally scrollable empirical model badge rows (`HorizontalScrollView`) with single-line vertical centering (`Gravity.CENTER_VERTICAL`) preventing badge squishing or multi-line wrapping.

---

### 2.2 Optimization Engine (`de.breast.optimizer`)

> [!NOTE]
> For the complete mathematical and physical rationale governing the equilibrium zero-line anchor ($\Delta t = 0$), net arbitrage inequality, concrete screed phase lag, and German dynamic tariff breakdown, see the dedicated specification: [HEAT_PUMP_OPTIMIZATION_PLAN.md](HEAT_PUMP_OPTIMIZATION_PLAN.md).

#### A. Holistic Schedule Optimizer (`HolisticScheduleOptimizer.kt`)
* Implements a **Model Predictive Control (MPC)** solver evaluating candidate continuous operating windows against a multi-objective cost function:

  ```math
  J = w_{\text{budget}} \cdot J_{\text{budget}} + w_{\text{cop}} \cdot J_{\text{cop}} + w_{\text{comfort}} \cdot J_{\text{comfort}}
  ```

* **Objectives:**
  1. **Budget Utility ($``J_{\text{budget}}``$):** Formulated as average electricity cost per kWh ($``\bar{c}_{\text{gross}}``$) plus peak arbitrage penalty and an explicit runtime deficit penalty:

     ```math
     \text{Penalty}_{\text{deficit}} = 2.5 \cdot (\max(0, t_{\text{target}} - t_{\text{dur}}))^{1.6}
     ```

     Guiding the solver to find the cheapest hours for the requested duration rather than greedily cutting runtime.
  2. **COP Utility ($``J_{\text{cop}}``$):** Normalized thermodynamic efficiency favoring warmer outdoor periods.
  3. **Comfort Utility ($``J_{\text{comfort}}``$):** Penalizes indoor temperature deviations from setpoint based on simulated building heat loss.
* **4 Optimization Preferences & Proportional Expansion Corridors:**
  * **Non-Negative Runtime Corridors ($+0.0\text{ h}$ Firm Floor):** Anchored to user slider target across all modes, eliminating unwanted shrinkage or mild-weather collapse.
  * **Harmonized Quantizer:** Discrete steps of $Q = 0.5\text{ h}$ ($30\text{ min}$) align continuous expansion $``\Delta H = \text{round}\left(\frac{T_{\text{set}} \cdot r}{Q}\right) \cdot Q``$ with user controls and 15-minute grid slots.
  * **Comfort Priority:** $w = [0.15, 0.25, 0.60]$, expansion $r = +20\%$, corridor $``[0.0\text{h}, \text{quantize}(0.20 \cdot T_{\text{set}})]``$. Minimizes indoor temperature variance and screed cooling during occupancy.
  * **Balanced (Recommended):** $w = [0.35, 0.35, 0.30]$, expansion $r = +25\%$, corridor $``[0.0\text{h}, \text{quantize}(0.25 \cdot T_{\text{set}})]``$. Harmonious trade-off between spot price, thermodynamic COP lift, and comfort, expanding into cheap midday solar hours.
  * **Efficiency (COP / Bang for Buck) Priority:** $w = [0.15, 0.35, 0.50]$, expansion $r = +35\%$, corridor $``[0.0\text{h}, \text{quantize}(0.35 \cdot T_{\text{set}})]``$. Maximizes delivered thermal heat per euro ($``\frac{\text{COP}}{c_{\text{gross}}}``$) with an active daytime bonus encouraging running longer at low modulation ($25\%\text{–}35\%$) across solar noon hours ($10:00\text{–}16:30$) within budget.
  * **Budget Priority:** $w = [0.70, 0.15, 0.15]$, expansion $r = +0\%$. **Strict Nominal Runtime Lock** ($[0.0\text{h}, 0.0\text{h}]$ relative to target runtime slider). Evaluates the single cheapest continuous spot price window of that exact duration without voluntary stretching or shrinking.
* **Double-Tracked 24h Total Metrics:** Explicitly separates active heating window energy and cost from full 24h day totals, incorporating continuous secondary underfloor circulation pump and electronics draw ($50\text{ W}$ parasitic baseline) across idle periods.
* **Thermodynamic Audit Section 5:** Exposes live dynamic corridor parameters, expansion ratio, quantizer step size, candidate slot evaluation bounds, and selected duration delta in the audit modal.
* **Two-Stage Budget Evaluation & Marginal Cost Edge Shaving:**
  * **Stage 1 (Corridor Evaluation):** Evaluates candidate windows strictly within the duration corridor. If any candidate fits within `dailyBudgetEuro`, the best candidate is selected and `budgetCutMinutes = 0` (zero false budget-cut notifications).
  * **Stage 2 (Marginal Cost Edge Shaving):** If and only if every window in the target corridor breaches `dailyBudgetEuro`, the optimizer takes the cheapest corridor candidate and iteratively trims 15-minute slots from whichever boundary has a higher marginal cost per delivered thermal unit:

    ```math
    c_{\text{heat}}(t) = \frac{c_{\text{gross}}(t)}{\text{COP}(t)}
    ```

    Slots are shaved from the start edge ($S$) if $``c_{\text{heat}}(S) \ge c_{\text{heat}}(E-1)``$, or the end edge ($E-1$) otherwise, until total estimated cost $\le \text{dailyBudgetEuro}$ (or until reaching the 90-minute minimum compressor runtime). Sets `isBudgetForcedCut = true` and accurately reports `budgetCutMinutes`.

#### B. Physical Models & Digital Twin
* **`ControlUnitSimulator.kt`**:
  * Closed-loop digital twin simulating the exact state machine of the Bosch HPC 410 / Rego control unit.
  * Evaluates return water temperature tracking against target supply curve, with cut-in hysteresis ($-1.2\text{ K}$) and cut-out ($+0.5\text{ K}$).
  * Concrete floor screed thermal differential ODE:

    ```math
    C_s \frac{dT_s}{dt} = \dot{Q}_{\text{in}} - \dot{Q}_{\text{floor}}
    ```

  * Accounts for standby electrical draw (15 W idle power).
* **`BuildingEnergyBalanceModel.kt`**:
  * 3-state building thermal inertia model calculating building heat loss rate:

    ```math
    Q_{\text{loss}}(t) = H \cdot (T_{\text{in}}(t) - T_{\text{outdoor}}(t))
    ```

  * Simulates floor screed and 120L buffer tank thermal storage and cooling rates during setback hours.
* **`CopThermodynamicModel.kt`**:
  * Models heat pump Carnot COP scaling with temperature lift:

    ```math
    \text{COP}(t) = \eta_C \cdot \frac{T_{\text{supply}}(t) + 273.15}{T_{\text{supply}}(t) - T_{\text{outdoor}}(t)}
    ```

    where $``\eta_C \approx 0.45 - 0.52``$.
* **Empirical Ground-Truth COP Interpolation & Inverter Dynamics**:
  * Replaces flat static power assumptions with an empirical thermodynamic regression calibrated against month-to-date hardware telemetry ($``448\text{ kWh}_{\text{th}}``$ delivered vs $``64\text{ kWh}_{\text{el}}``$ compressor power, average COP $7.00$):

    ```math
    \text{COP}(\Delta T_{\text{lift}}) = \frac{1}{0.0068 \cdot (T_{\text{supply}} - T_{\text{outdoor}}) + 0.0062}
    ```

    Unifying mild autumn weather ($\text{COP} \approx 8.70$ at $16\text{ K}$ lift) and deep January winter ($\text{COP} = 4.09$ at $35\text{ K}$ lift).
  * Models the physical compressor inverter minimum floor at **`28.0%`** ($\approx 25\text{ Hz}$), outputting $``\dot{Q}_{\text{min}} \approx 3.0\text{ kW}_{\text{th}}``$ at $``P_{\text{el}} \approx 0.35\text{ kW}``$ in mild weather.
  * Dynamically computes compressor electrical draw and adds the continuous parasitic baseline ($``P_{\text{parasitic}} = 50\text{ W}``$ continuous, ~ $1.20\text{ kWh/day}$) covering the secondary underfloor pump and electronics, with dedicated external submeter calibration support.

#### C. Static Scheduler (`SwitchProgramScheduler.kt`)
* Discretizes the 24-hour day into 15-minute `RasterSlot` segments aligned with EPEX Spot Day-Ahead tariffs.
* Finds the exact contiguous window minimizing total euro cost for the user's slider runtime.
* Enforces hard budget caps by trimming slots down to minimum continuous run blocks (90 min).
* Safely grounds the 23:45 boundary slot so ON states never bleed across midnight.

---

### 2.3 Telemetry & Thermal Analytics Engine (`de.breast.telemetry`)
* **`HeatPumpTelemetrySnapshot.kt`**: Immutable snapshot capturing outdoor temperature, flow supply, return, condenser temperature, delta $T$, modulation %, demand mode (`ch`, `dhw`, `frost`, `idle`), DHW tank temperature, and hourly spot electricity price. Provides `extractCleanScreedReturnTempC()` to exclude DHW coil and post-DHW purge return spikes (`36–66°C`) from space-heating screed calculations.
* **`SqliteTelemetryStore.kt`**: Native SQLite database (`breast_telemetry.db`, `DB_VERSION = 3`) using `SQLiteOpenHelper` with two tables: `telemetry_snapshots` (indexed on `epoch_seconds`) and `enforced_schedules` (deduplicated `STATUS_ENFORCED` / `STATUS_SUPERSEDED` ledger of every BREAST-applied schedule).
* **`AdaptivePowerObserver.kt`**: Learns compressor reference power (`estimatedPowerKw`) strictly from completed yesterday's Bosch `/recordings/heatSources/emon/ch/compressor` energy divided by `Europe/Berlin` local-day active runtime via EMA, protected by a monotonic `lastLearnedPowerDate` guard.
* **`AndroidPrefsSpotCache`**: Persists fetched EPEX Day-Ahead `SpotPriceSlot` entries in SharedPreferences so 15-minute `ScheduleAlarmReceiver` and foreground telemetry polls attach exact `spot_gross_ct` / `spot_net_ct` without extra network calls.
* **`HeatingCurveAnalyzer.kt`**:
  * Evaluates operating points against Bosch underfloor specifications and measures thermal decay rate ($``\Delta T_{\text{return}} / \Delta t``$) during off hours.
  * **Target Temperature Consistency Filter**: Filters out telemetry rows where the target temperature was modified or transient, ensuring pure equilibrium heating curve analysis.
  * Routes nocturnal cooling calculations directly through `SetbackHeatLossEstimator` with strict astronomical filtering.
* **`SetbackHeatLossEstimator.kt`**:
  * **NOAA Astronomical Solar Position Model**: Isolates pure nocturnal periods by calculating exact solar sunset and sunrise for the user's geographic coordinates; enforces that data collection begins strictly $\ge 2\text{ hours}$ after sunset to eliminate solar insolation and wall thermal lag. Seamlessly bridges nocturnal blocks across calendar midnight (e.g. 19:00 to 04:15 next morning).
  * **Strict Operating Setback Verification**: Enforces that the heat pump is genuinely in setback mode ($``T_{\text{setpoint}} \le 18.5^\circ\text{C}``$ or $``T_{\text{setpoint}} \le T_{\text{comfort}} - 2.0\text{ K}``$, compressor OFF, modulation $0\%$, heating and DHW idle, hydraulic loop equalized $\le 1.5\text{ K}$). Immediately truncates when comfort heating engages (e.g. at 04:15 CET).
  * **Model 3: 2R2C State-Space Dynamic Capacitance Observer**: Differentiates between active floor screed buffer discharge and whole-building equilibrium decay:

    ```math
    \alpha = \left(1.0 - \frac{\max(0.0, T_{\text{return, avg}} - T_{\text{comfort}})}{\Delta T_{\text{charge}}}\right).coerceIn(0.0, 1.0)
    ```


    ```math
    C_{\text{eff}} = C_{\text{screed}} + \alpha \cdot C_{\text{indoor}}
    ```

    When the floor is warm ($``T_{\text{return}} \ge T_{\text{comfort}} + 1.0\text{ K}``$), $``C_{\text{eff}} = C_{\text{screed}} = 4.8\text{ kWh/K}``$. When the house has cooled to room temperature ($``T_{\text{return}} \le T_{\text{comfort}}``$), the entire building envelope decays together, giving $``C_{\text{eff}} = C_{\text{screed}} + C_{\text{indoor}} = 13.3\text{ kWh/K}``$.
  * **Multi-Point Least-Squares Linear Regression**: Fits continuous cooling slope and coefficient of determination $R^2$ across all $N$ block samples ($R^2 \ge 0.70$, cooling rate $\ge 0.04\text{ K/h}$).
  * **Multi-Night $R^2 \times \text{Duration}$ Weighted Regression**: Combines valid nocturnal cooldown windows across multiple nights into an aggregate building heat loss coefficient ($W/K$), rendered with user-friendly local CET timestamps.
* **`AdaptiveThermalObserver.kt`**:
  * **Continuous Online Screed Learning**: Listens to live telemetry stream and tracks return temperature decay during nocturnal setback blocks ($\ge 2\text{ hours}$ post-sunset until morning restart).
  * **Exponential Moving Average (EMA) Parameter Adaptation**: Computes continuous cooling rate and updates the building heat loss coefficient $``H_{\text{bld}}``$ and decay constant $\kappa$ via exponential moving average ($``\alpha_{\text{learn}} = 0.20``$) whenever statistical fit confidence meets $R^2 \ge 0.65$.
  * **Closed-Loop Model Injection**: Injects live estimated screed return temperature directly into `BuildingEnergyBalanceModel` to continuously refine the thermal energy requirement prediction without manual calibration.
* **Parasitic Electrical Baseline & Submeter Calibration**:
  * Unmetered continuous loads (secondary underfloor heating pump ~25W, mainboards, CUHP and K30 gateway ~15W) are decoupled from compressor motor power.
  * Standardized generous baseline rule of thumb: $``P_{\text{parasitic}} = 50\text{ W}``$ continuous (~ $1.2\text{ kWh/day}$).
  * Integrated dedicated calibration variable in `UserSettingsStore` and `HolisticOptimizationConfig` to ingest measured power from external physical submeters (e.g., Shelly 3EM, Eastron SDM).

---

### 2.4 Autonomous Daemon & Background Scheduling (`de.breast.daemon`)
* **`AutoScheduleDaemon.kt`**: State machine executing hourly price checks and interactive foreground challenges:
  * Reconciles midnight day rollover (`reconcileStateForDay()`) before every early return so Today/Tomorrow state promotes cleanly from `enforced_schedules` / `lastSyncedTomorrowDate`.
  * Strict background policy (`forcePush = false`): runs once per day on Day-Ahead release (`>= 12:00 CET`) plus missed-day catch-up, skipping already-enforced DB dates and halting if live Bosch HC1 switch points or `operationMode` diverge.
  * Foreground interactive policy (`interactiveChallengeCheck = true`): auto-enforces fresh dates without prompting, and emits `ScheduleChallenge` objects (`BREAST_DB`, `MANUAL_OVERRIDE`, `LEGACY_HP`) for user confirmation before overwriting active schedules.
  * Preserves `protectedDays` returned by `SwitchProgramScheduler` so hardware-locked running schedules never drift from dashboard summaries.
* **`SpotScheduleJobService.kt`**: Android `JobScheduler` implementation for battery-efficient background execution.
* **`AlarmManager` High-Frequency Ticker**: Uses `AlarmManager.setAndAllowWhileIdle()` to collect telemetry at the user-defined frequency (`1 min .. 60 min`) through Android Doze mode.
* **`BootCompletedReceiver.kt`**: Restores background jobs and alarms upon device restart or package update.

---

### 2.5 API & Authentication Layer
* **`SingleKeyAuthManager.kt`**: Handles Bosch SingleKey ID OAuth2 with PKCE (`S256`), token storage, and automatic refresh token rotation.
* **`PointTApiClient.kt`**: REST client for Bosch PointT Cloud API (`pointt-api.bosch-thermotechnology.com`). Transmits modern naked top-level array switch program payloads with wrapped fallback.
* **`SpotPriceClient.kt`**: Fetches EPEX Spot `DE-LU` prices from Vattenfall Davis, Fraunhofer Energy-Charts, and aWATTar APIs, applying the configurable `ElectricityTariffConfig` compositor (VAT rate, base net surcharges, supplier margin). Automatically compiles synthetic 15-minute price slots when Peak / Off-Peak (ToU HT/NT) or Flat-rate pricing models are active.
* **`WeatherForecastClient.kt`**: Queries Open-Meteo for hourly outdoor temperature forecasts used by the MPC building energy balance model.

---

## 3. Physical Heating Plant Integration

The software models and controls the following physical installation:

```mermaid
flowchart TD
    subgraph Outdoor ["Outdoor Unit: CS7400iAW 9 OR-S"]
        A1["Inverter Compressor<br/>(Modulating 20%..100%, Pel = 0.5..2.2 kW)"]
        A2["Single-phase 230V / 16A Connection"]
    end

    subgraph Indoor ["Indoor Hydraulic Tower: AWM 9 / AWMB 9"]
        B1["Master Controller: Bosch HPC 410"]
        B2["Internal EMS 2.0 Bus & CUHP Board"]
        B3["9.0 kW Staged Auxiliary Electric Heater"]
        B4["Motorized 3-Way Diverter Valve"]
    end

    subgraph DHW ["Domestic Hot Water Circuit"]
        C1["DHW Cylinder (50°C)"]
    end

    subgraph Heating ["Space Heating Circuit"]
        D1["120L Heating Buffer Tank (Trennspeicher)"]
        D2["Secondary Circulation Pump"]
        D3["Underfloor Heating Manifold (Floor Screed / Estrich)"]
    end

    Outdoor --> Indoor
    B4 -->|"Position 1: Warm Water Priority"| DHW
    B4 -->|"Position 2: Space Heating"| D1
    D1 --> D2 --> D3
```

### Hydraulic Decoupling via the 120L Buffer
* During Domestic Hot Water heating, the 3-way valve diverts primary heat pump output away from the heating circuit. The secondary circulation pump draws heat from the 120L buffer into the underfloor heating without interruption.
* Combined with the thermal mass of the floor screed, the building maintains steady indoor comfort during DHW runs.
* **Decoupled DHW & Cold-Weather Sizing:** Supports decoupled `dhw1` scheduling into warm/cheap daytime troughs plus a dedicated Sunday `11:30–13:30` thermal disinfection blackout window. In freezing weather (`< 4°C`) or with cold live tank temperatures, `computeRequiredDhwSlots()` extends DHW duration up to `165 min` (`2.75h`) so Bosch's `low` mode finishes recharging before `off`, while frost-aware inter-day off-gap penalties prevent `21–22h` setback gaps that trigger unscheduled `demand = frost` heating.

### Post-DHW Cycle Hydraulic Transition & Sensor Flush Dynamics
* **Apparent Circuit Cooldown:** During a DHW cycle, the primary heat exchanger operates at high temperature ($50^\circ\text{C}-58^\circ\text{C}$) while the floor heating circuit extracts heat into the screed, allowing floor return water to cool toward room temperature ($22^\circ\text{C}-25^\circ\text{C}$). When DHW completes, the motorized 3-way diverter valve pivots back to space heating. The primary pump flushes this cool floor return water past the indoor unit sensors (`T_supply`, `T_return`), causing observed temperatures to drop rapidly from $55^\circ\text{C}$ to $23^\circ\text{C}$ within seconds. This represents hydraulic sensor flushing, not an actual loss of stored domestic hot water heat.
* **Compressor Deceleration & Pressure Equalization:** During 3-way valve transit, the compressor unloads or pauses to prevent high refrigerant pressure faults (`HD-Wächter`) and plate heat exchanger thermal shock. A built-in anti-short-cycle delay (~3 minutes) allows refrigerant pressures to safely equalize.
* **Space Heating Reheat Demand:** Once the cool floor return water reaches the return sensor (`TR1`/`TC0`), the HPC 410 calculates that actual return temperature is below the heating curve setpoint by more than the switching hysteresis ($\ge 1.2\text{ K}$), automatically commanding the compressor to fire up and reheat the underfloor screed.
