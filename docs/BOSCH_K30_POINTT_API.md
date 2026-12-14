# Bosch K30 RF / PointT Cloud API Reference (Hydronic Heat Pumps)

> **General technical reference** compiled from live read-only `refEnum` tree discovery on a **Bosch K30 RF (`K30RF_v1`, `WG_ICOMLX_EMS2`, `EMS2_0`)** gateway paired with a **Bosch HPC 410 / Compress 7400i AW** air-to-water heat pump, cross-referenced with open-source Bosch/Buderus/IVT PointT repositories.
>
> *This document contains only generic API schemas, resource paths, types, and value ranges — no gateway IDs, serial numbers, tokens, Wi-Fi details, or site-specific schedules.*

---

## 1. Architecture & Cloud ACL Behavior

- **Base URL:** `https://pointt-api.bosch-thermotechnology.com/pointt-api/api/v1`
- **Auth:** SingleKey ID OAuth2 (`Authorization: Bearer <access_token>`)
- **Gateway discovery:** `GET /gateways` returns `[{"deviceId": "<numeric_id>", "deviceType": "k30" | "k40" | ...}]`. Use the numeric `deviceId`, **not** the printed hardware serial number.
- **Resource endpoint:** `GET` / `PUT /gateways/{deviceId}/resource{path}`
- **Bulk endpoint:** `POST /bulk` (used by HomeCom Easy and `homecom_alt`; prone to ~15 s partial timeouts returning `406` on unresponsive nodes, so sequential or bounded single `GET`s are often more deterministic).

### Critical Finding: Parent `HTTP 403` vs. Leaf `HTTP 200`

Bosch's PointT Cloud API Gateway enforces a **strict path-level allowlist ACL**. Non-allowlisted paths return `HTTP 403 Forbidden` directly from the cloud edge (~60 ms), whereas allowlisted paths are forwarded to the K30 (~170–250 ms) and return `HTTP 200` or `HTTP 404`.

Crucially, **many intermediate `refEnum` containers return `HTTP 403` even when the K30 advertises them as children — while specific leaf endpoints underneath them return `HTTP 200`**:

| Parent Container (`HTTP 403`) | Live Accessible Leaf Path (`HTTP 200`) |
| :--- | :--- |
| `/holidayMode` *(unlisted in `/system`)* | `/holidayMode/activeModes` |
| `/system/silentMode` | `/system/silentMode/enabled` (`W=1`) |
| `/system/globalSeasonOptimizer` | `/system/globalSeasonOptimizer/currentMode` |
| `/system/iSRC` | `/system/iSRC/supportStatus` |
| `/heatSources/hs1/refrigerant` | `/heatSources/hs1/refrigerant/status`, `/heatSources/hs1/refrigerant/compressorActualSpeed` |
| `/heatSources/Source` | `/heatSources/Source/eHeater/status` |
| `/heatSources/compressor` | `/heatSources/compressor/status` |
| `/heatSources/emon` | `/heatSources/emon/chConsumption`, `dhwConsumption`, `totalConsumption` |
| `/heatSources/workingTime` | `/heatSources/workingTime/totalSystem` |
| `/dhwCircuits/dhw1/switchPrograms` | `/dhwCircuits/dhw1/switchPrograms/A` (`W=1`) |

> **Implication for discovery:** Pure recursive `refEnum` crawling maps every non-ACL-blocked container cleanly, but cannot enumerate hidden children beneath `403` parent nodes.

### Safe Crawling & Rate-Limit Observations

- A read-only BFS crawl of `149` sequential `GET` requests paced at **`850 ms` delay** (~`0.8–0.9 req/s` including RTT), skipping `/recordings` and sensitive/license nodes (`/gateway/thirdPartyLicenseInformation`, `password`/`token`/`secret`/`xmpp`), completed in ~3 minutes with **`0` `HTTP 429` responses** (`96` `HTTP 200`, `21` `refEnum` nodes, `24` writable leaves).

---

## 2. Live-Verified `HTTP 200` Resource Catalog (`K30RF_v1` + `HPC 410`)

### 2.1 Heating Circuit (`/heatingCircuits/hc1`)

| Path | Type | Access | Values / Range | Notes |
| :--- | :--- | :---: | :--- | :--- |
| `/heatingCircuits/hc1/operationMode` | `stringValue` | **RW** | `manual`, `auto` | Schedule vs. manual mode |
| `/heatingCircuits/hc1/activeSwitchProgram` | `stringValue` | **RW** | `A`, `B` | Active time program |
| `/heatingCircuits/hc1/switchProgramMode` | `stringValue` | **RW** | `level` | Level-based switching (`comfort2`/`eco`) |
| `/heatingCircuits/hc1/switchPrograms/A`, `B` | `switchProgram` | **RW** | Max `2` switch points/day, `15 min` raster | Hardware-enforced 2-switch/day cap on HPC 410 |
| `/heatingCircuits/hc1/temperatureLevels/comfort2` | `floatValue` | **RW** | `20.0..30.0 °C` (0.5 K step) | Active ("Heizen") room setpoint |
| `/heatingCircuits/hc1/temperatureLevels/eco` | `floatValue` | **RW** | `5.0..21.0 °C` (0.5 K step) | Setback ("Absenken") room setpoint |
| `/heatingCircuits/hc1/currentRoomSetpoint` | `floatValue` | RO | `°C` | Active target setpoint |
| `/heatingCircuits/hc1/temporaryRoomSetpoint` | `floatValue` | **RW** | `5.0..30.0 °C` (`-1.0` = inactive) | Temporary override |
| `/heatingCircuits/hc1/roomtemperature` | `floatValue` | RO | `°C` (`-32768.0` if no room sensor) | Sentinel `-32768.0` when purely weather-compensated |
| `/heatingCircuits/hc1/maxFlowTemp` | `floatValue` | **RW** | `30.0..60.0 °C` | `Max. Vorlauftemperatur` ceiling |
| `/heatingCircuits/hc1/suWiSwitchMode` | `stringValue` | **RW** | `off`, `automatic`, `forced` | Summer/winter switchover mode |
| `/heatingCircuits/hc1/suWiThreshold` | `floatValue` | **RW** | `10.0..30.0 °C` | Summer/winter outdoor threshold |
| `/heatingCircuits/hc1/currentSuWiMode` | `stringValue` | RO | `forced`, `off`, `cooling` | Active summer/winter state |
| `/heatingCircuits/hc1/controlType` | `stringValue` | **RW** | `wdcoptimized`, `wdcsimplified` | Weather-compensated curve mode (optimized vs. simplified) |
| `/heatingCircuits/hc1/heatingType` | `stringValue` | RO | `radiator`, `convector`, `floor` | Configured emitter type |
| `/heatingCircuits/hc1/heatCoolMode` | `stringValue` | RO | `heat`, `cool`, `heatCool` | Circuit thermal capability |
| `/heatingCircuits/hc1/overallStatus` | `stringValue` | RO | `ch_enabled`, `ch_disabled` | Effective circuit enable status |

### 2.2 Domestic Hot Water (`/dhwCircuits/dhw1`)

| Path | Type | Access | Values / Range | Notes |
| :--- | :--- | :---: | :--- | :--- |
| `/dhwCircuits/dhw1/operationMode` | `stringValue` | **RW** | `Off`, `low`, `high`, `ownprogram`, `eco` | DHW operating mode |
| `/dhwCircuits/dhw1/switchPrograms/A` | `switchProgram` | **RW** | Max `6` switch points/day | Parent `/switchPrograms` is `403`, leaf `/A` is `200` |
| `/dhwCircuits/dhw1/actualTemp` | `floatValue` | RO | `°C` | Live cylinder temperature (`TW1`) |
| `/dhwCircuits/dhw1/currentSetpoint` | `floatValue` | RO | `°C` (`0.0` when off) | Active DHW setpoint |
| `/dhwCircuits/dhw1/temperatureLevels/high`, `low`, `eco`, `off` | `floatValue` | **RW** (`off` RO) | `30.0..51.0 °C` (`high`), `30.0..41.0 °C` (`low`/`eco`) | Level setpoints |
| `/dhwCircuits/dhw1/charge` | `stringValue` | **RW** | `start`, `stop` | One-shot DHW boost ("Extra Warmwasser") |
| `/dhwCircuits/dhw1/chargeDuration` | `floatValue` | **RW** | `15.0..2880.0 mins` | One-shot charge duration |
| `/dhwCircuits/dhw1/singleChargeSetpoint` | `floatValue` | **RW** | `50.0..70.0 °C` | One-shot charge target |
| `/dhwCircuits/dhw1/tdMode` | `stringValue` | RO | `on`, `off` | Thermal disinfection enabled flag |
| `/dhwCircuits/dhw1/tdweekDay` | `stringValue` | RO | `Mo`..`Su`, `Ed` | Thermal disinfection day |
| `/dhwCircuits/dhw1/tddayTime` | `floatValue` | RO | `mins` from midnight (e.g. `720.0` = `12:00`) | Thermal disinfection start time |
| `/dhwCircuits/dhw1/reduceTempOnAlarm` | `stringValue` | **RW** | `off`, `on` | Alarm temperature reduction |
| `/dhwCircuits/dhw1/overallStatus` | `stringValue` | RO | `dhw_enabled`, `dhw_disabled` | Effective DHW status |

### 2.3 Heat Sources & Refrigerant Cycle (`/heatSources`)

| Path | Type | Access | Values / Range | Notes |
| :--- | :--- | :---: | :--- | :--- |
| `/heatSources/actualSupplyTemperature` | `floatValue` | RO | `°C` | System flow temp (`T0`) |
| `/heatSources/returnTemperature` | `floatValue` | RO | `°C` | System return temp (`TC0`) |
| `/heatSources/hs1/supplyFlowCondenserTemp` | `floatValue` | RO | `°C` | Heat pump condenser outlet (`TC3`) |
| `/heatSources/actualModulation` | `floatValue` | RO | `0..100 %` | Inverter compressor modulation |
| `/heatSources/hs1/refrigerant/compressorActualSpeed` | `integerValue` | RO | `0..100 %` | Mirrors `actualModulation` closely |
| `/heatSources/hs1/refrigerant/status` | `stringValue` | RO | `off`, `heating`, `cooling`, `dhw`, `pool`, `pool_heat`, `defrost`, `alarm` | **Authoritative defrost & cycle state** (unlike `actualHeatDemand`, which never emits `defrost`) |
| `/heatSources/actualHeatDemand` | `arrayData` | RO | `""`, `ch`, `dhw`, `frost` | Demand source(s); `frost` can appear during cold setback runs |
| `/heatSources/chStatus` | `stringValue` | RO | `off`, `on` | Space heating circulation/status |
| `/heatSources/numberOfStarts` | `floatValue` | RO | Total count | Cumulative compressor starts (useful for cycling/longevity tracking) |
| `/heatSources/hs1/numberOfStarts` | `emonValue` | RO | `[{"ch":N},{"dhw":N},{"cooling":N},{"total":N}]` | Per-domain compressor start counters (CH vs. DHW vs. total) |
| `/heatSources/hs1/workingTime` | `emonValue` | RO | `unit="s"`, `[{"ch":S},{"dhw":S},{"cooling":S},{"total":S}]` | Per-domain compressor runtime in seconds (divide by `3600` for hours) |
| `/heatSources/workingTime/totalSystem` | `floatValue` | RO | `s` | Total system runtime in seconds |
| `/heatSources/hs1/type`, `/heatSources/hs1/heatPumpType` | `stringValue` | RO | `Heatpump`, `air_water` | Appliance classification |
| `/heatSources/standbyMode` | `stringValue` | RO | `off`, `on` | Heat-source standby state |
| `/heatSources/emStatus` | `stringValue` | RO | `notConnected`, `inactive`, `activeCh`, `activeDhw` | External energy manager status |
| `/heatSources/info` | `systeminfo` | RO | Metadata | Heat-source hardware info |
| `/recordings/heatSources/emon/{ch\|dhw\|total}/{compressor\|eheater\|outputProduced}?interval=YYYY-MM-DD` | `yRecording` | RO | Hourly/daily Wh buckets | Energy monitoring history |

### 2.4 System, Holiday Mode & Gateway (`/holidayMode`, `/system`, `/gateway`)

| Path | Type | Access | Values / Range | Notes |
| :--- | :--- | :---: | :--- | :--- |
| `/holidayMode/activeModes` | `arrayData` | RO | `[""]` when inactive; `["hm1"]`..`["hm5"]` when active | **Active K30 Holiday Mode flag** (`hc1/operationMode` stays `"auto"` during holidays) |
| `/holidayMode/list` | `holidayModeArray` | RO | Array of `{id, startDate, endDate, heatingMode, fixTemperature, dhwMode, assignedTo}` | **Full K30 Holiday schedule list** (upcoming & active vacation periods with exact `YYYY-MM-DD` bounds and setpoints) |
| `/holidayMode/configuration` | `configData` | RO | `heatingMode`: `FIX_TEMPERATURE`/`OFF`; `dhwMode`: `SATURDAY`/`OFF`/`OFF_TD`; `fixTemperature`: `5.0..30.0 °C`; `assignedTo`: `hc1`/`dhw1` | Allowed options & bounds for K30 holiday periods |
| `/system/silentMode/enabled` | `stringValue` | **RW** | `off`, `auto`, `on` | Outdoor unit silent mode (parent `/system/silentMode` is `403`) |
| `/system/silentMode/startTime`, `/system/silentMode/stopTime` | `integerValue` | **RW** | `0..1425 mins` (step `15`) | Scheduled silent-mode window start/stop (minutes from midnight) |
| `/system/sensors/temperatures/outdoor_t1` | `floatValue` | RO | `°C` | Outdoor temperature sensor (`T1`) |
| `/system/globalSeasonOptimizer/currentMode` | `stringValue` | RO | `off`, `heating`, `cooling` | Global season optimizer state |
| `/system/variableTariff/supportStatus` | `arrayData` | RO | `not_supported`, `vta_gateway`, `in_evaluation`, `blocked` | Bosch native variable-tariff capability |
| `/system/iSRC/supportStatus` | `stringValue` | RO | `NOT_SUPPORTED_INCOMPATIBLE_CONTROLLER`, `SUPPORTED`, ... | Smart room control support |
| `/system/type`, `/system/bus`, `/system/country`, `/system/dateTime`, `/system/info` | various | RO (`dateTime` RW) | `heatpump_single`, `EMS2_0`, `DE`, ISO timestamp | System metadata |
| `/gateway/versionFirmware`, `/gateway/versionHardware`, `/gateway/swPrefix`, `/gateway/dateTime`, `/gateway/tzInfo/timeZone` | `stringValue` | RO (`timeZone` RW) | e.g. `15.00.01`, `K30RF_v1`, `WG_ICOMLX_EMS2` | Gateway metadata |
| `/notifications` | `errorList` | RO | Active fault/warning array | System notifications |

---

## 3. Holiday Mode Findings & Open-Source Cross-Reference

Cross-referencing 10 open-source Bosch/Buderus/IVT repositories (`serbanb11/homecom_alt`, `serbanb11/bosch-homecom-hass`, `bosch-thermostat/bosch-thermostat-client-python`, `BassXT/buderus`, `ebertmi/mybuderus-ha`, `matthewholm/ivt-aero-pointt-discovery`, `chrisahx/homecom-cli`, `CaseyRo/ha_bosch`, `GrayTheZebra/ioBroker.bosch-homecom`, and `garnser/home-assistant-ivt_anywhere2`) plus offline REST path inspection of HomeCom Easy:

1. **Full K30 Holiday Schedule API (Live-Verified `HTTP 200`):**
   - `/holidayMode/list` (`type: "holidayModeArray"`, `writeable: 0`) returns every configured holiday period with exact `id`, `startDate`, `endDate`, `heatingMode`, `fixTemperature`, `dhwMode`, and `assignedTo`.
   - `/holidayMode/configuration` (`type: "configData"`, `writeable: 0`) exposes allowed options: `heatingMode ∈ [FIX_TEMPERATURE, OFF]`, `dhwMode ∈ [SATURDAY, OFF, OFF_TD]` (where `OFF_TD` keeps thermal disinfection active while regular DHW is off), `fixTemperature ∈ [5.0..30.0 °C]`, and `assignedTo ∈ [hc1, dhw1]`.
   - `/holidayMode/activeModes` (`type: "arrayData"`, `writeable: 0`) reports `[""]` when inactive and `["hm1"]`..`["hm5"]` when a holiday slot is actively running.
2. **Legacy / Blocked Holiday Paths (Do NOT Use on K30):**
   - `HTTP 403` (blocked by cloud ACL): `/holidayMode`, `/holidayMode/hm1`, `/holidayMode/hm1/startStop`, `/heatingCircuits/hc1/holidayModes`, `/dhwCircuits/dhw1/holidayModes`
   - `HTTP 404` (not present on K30/HPC410): `/system/holidayModes`, `/system/holidayMode`, `/heatingCircuits/hc1/holidayMode/activated`, `/dhwCircuits/dhw1/holidayMode/activated`, `/system/awayMode/enabled` (CT200-only)
3. **Why Holiday Detection Matters for External Schedulers (BREAST):** As confirmed in `bosch-homecom-hass#82`, during an active Bosch Holiday Mode, `hc1/operationMode` continues reporting `"auto"` and `dhw1/operationMode` continues reporting `"ownprogram"`. Polling `/holidayMode/activeModes` (and `/holidayMode/list` for upcoming dates) lets BREAST cleanly pause background schedule writes before/during a vacation and auto-resume once the holiday ends.

---

## 4. Notable Blocked (`403`) or Unsupported (`404`) Paths on `K30RF_v1`

- **Cloud-ACL blocked (`HTTP 403`):** `/heatingCircuits/hc1/heatCurve`, `/heatingCircuits/hc1/roomTempOffset`, `/system/dampedOutdoorTemp`, `/system/minOutdoorTemp`, `/system/powerConstraints`, `/system/powerLimitation`, `/system/components`, `/system/switchPrograms`, `/heatSources/smartGridMode`, `/heatSources/pumpCirculationSpeed`, `/heatSources/currentSupplySetpoint`, `/heatSources/nominalCHPower`, `/heatSources/sensors`, `/dhwCircuits/dhw1/circulationPump`, `/dhwCircuits/dhw1/tdsetPoint`, `/dhwCircuits/dhw1/tdrunningStatus`, `/gateway/query`.
- **Unsupported on HPC 410 / K30 RF (`HTTP 404`):** `/heatSources/hs1/defrostActive` *(use `/heatSources/hs1/refrigerant/status` instead)*, `/heatSources/hs1/activefailure`, `/heatSources/hs1/failurelist`, `/heatSources/compressor/powerElecActual`, `/heatSources/eHeater/powerElecActual`, `/heatSources/systemPressure`, `/heatSources/hs1/operationHours` *(use `/heatSources/hs1/workingTime` instead)*, `/heatSources/currentEmergencyMode`, `/heatingCircuits/hc1/boostMode`, `/heatingCircuits/hc1/setpointOptimization`, `/heatingCircuits/hc1/awayTemperature`, `/system/seasonOptimizer/mode`, `/system/silentMode/powerReduction`, `/system/powerGuard/active`, `/system/sensors/temperatures/supply_t1_setpoint`.

---

## 5. BREAST Integration Criteria (Signal vs. Noise)

Each newly verified endpoint was evaluated for real-world impact on scheduling, physics modeling, or longevity before adding any extra cloud polling:

| Endpoint | Integrated in BREAST? | Rationale |
| :--- | :---: | :--- |
| `/holidayMode/activeModes` | **Yes** | Prevents BREAST from overwriting vacation schedules while `hc1/operationMode` still reads `"auto"`. |
| `/heatSources/hs1/refrigerant/status` | **Yes** | Fixes defrost detection (`actualHeatDemand` never emits `"defrost"`), preventing defrost cycles from polluting heating-curve regressions, setback heat-loss decay, and screed return extraction; also surfaces live `Defrost` / `Alarm` state. |
| `/heatSources/numberOfStarts` | **Yes** | Tracks cumulative compressor starts in SQLite telemetry so daily cycling/short-cycling can be measured objectively for compressor longevity. |
| `/heatSources/hs1/refrigerant/compressorActualSpeed` | No | Redundant with `/heatSources/actualModulation`; adds cloud latency with no new signal. |
| `/heatingCircuits/hc1/maxFlowTemp`, `suWiThreshold`, `controlType` | No | Set-and-forget commissioning settings; polling periodically adds no scheduling value. |
| `/system/silentMode/enabled` | No (for now) | Already scheduled via HPC 410 `"auto"` mode; documented here if a remote toggle is desired later. |
| `/heatingCircuits/hc1/overallStatus`, `/dhwCircuits/dhw1/overallStatus`, `/system/globalSeasonOptimizer/currentMode`, `/heatSources/standbyMode` | No | Redundant with existing telemetry signals. |
