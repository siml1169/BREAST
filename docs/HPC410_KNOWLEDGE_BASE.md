# Bosch HPC 410 & Compress 7400i AW Technical Knowledge Base

> **General technical reference** distilled from the official **Bosch HPC 410** manuals bundled in `docs/assets/`:
> - **User Manual (`Bedienungsanleitung`):** [`Bosch_HPC410_6721823213.pdf`](assets/Bosch_HPC410_6721823213.pdf) (`6721823213`, 2020/09)
> - **Installer & Service Manual (`Installationsanleitung für den Fachmann`):** [`Bosch_HPC410_6721823214.pdf`](assets/Bosch_HPC410_6721823214.pdf) (`6721823214`, 2026/01 DACH)
>
> *Keep personal installation records, counter snapshots, and site-specific setting logs in a separate gitignored `*.local.md` file rather than in this public reference.*

---

## 1. Platform Architecture Overview

| Component | Description |
| :--- | :--- |
| **Controller** | **Bosch HPC 410** (EMS-plus / EMS2 bus; Buderus Logamatic HMC 310 equivalent) |
| **Heat Pump Family** | **Bosch Compress 7400i AW** air-to-water inverter monoblock (`OR-S` / `OR-T` outdoor units paired with `AWM`, `AWMB`, or `AWB` indoor units) |
| **Cloud Gateway** | **Bosch K30** Wi-Fi module (SingleKey ID OAuth2 + Bosch PointT REST API) |
| **Primary / Secondary Pumps** | `PC0` (primary modulating charge pump between ODU and indoor buffer/hydraulics) and `PC1` (Heating Circuit 1 circulation pump) |
| **Auxiliary Heater (`Zuheizer`)** | Integrated staged electric immersion heater (typically `2–9 kW` configurable stages) or external bivalent heat source |
| **Switch-Program Hardware Cap** | Officially documented (`6721823214` §2.2, `6721823213` Tab. 3): `hc1` supports **2 switch points / day** (15-min min step); `dhw1` and DHW circulation each support **6 switch points / day** |

---

## 2. Accessing Menus & Shortcuts on the HPC 410

| Action | Button Combination | Purpose |
| :--- | :--- | :--- |
| **User Menu** | Press **`menu`** briefly | Comfort/setback room targets (`comfort2`, `eco`), time programs, DHW mode, holiday, Silent Mode |
| **Installer / Service Menu (`Servicemenü`)** | Hold **`menu`** for **~3–5 seconds** (from home screen) | System configuration: `Anlagendaten`, `Wärmepumpe`, `Elektrischer Zuheizer`, `Heizkreis 1`, `Warmwasser`, `Pumpen`, `Diagnose` |
| **Quick Start (`Schnellstart`)** | Inside `Servicemenü`, hold **`menu` + `info`** simultaneously until popup appears | Artificially raises heat demand to force an immediate compressor start (commissioning/testing) |
| **Info / Diagnostics (`Info`)** | Press **`info`** briefly | Live sensor values (`T1`, `T0`/`TC3`, `TC0`, `TW1`, `TR1`, `TL2`), compressor hours (`Betriebsstunden`), starts (`Kompressorstarts`), fault history |

> **Dynamic Menu Visibility:** The HPC 410 dynamically hides or shows parameters depending on the detected outdoor unit model, indoor unit hydraulics (`AWM` / `AWMB` / `AWB`), commissioning wizard choices, and whether optional sensors (e.g., `CR10` / `CR10H` / `CR100` room controller) are wired to the EMS bus.

---

## 3. Heating Curve (`Heizkurve`) — Complete Manual Reference

Unlike legacy boilers with a single "Slope + Level" pair, the **Bosch HPC 410** supports **two distinct weather-compensated heating-curve modes** under **`Servicemenü` → `Einstellungen Heizung` → `Heizkreis 1`**. The selected **`Regelungsart`** determines which parameters appear and how the curve behaves.

### 3.1 The Two Control Modes (`Regelungsart`)

| Feature | Mode A: `Außentemperaturgeführt` *(Optimierte Heizkurve)* | Mode B: `Außentemperatur mit Fußpunkt` *(Einfache Heizkurve)* |
| :--- | :--- | :--- |
| **Curve Shape** | **Curved (non-linear)** — bent according to emitter physics (`Heizsystem` exponent) | **Straight line (linear)** between two explicit anchor points |
| **Cold-End Parameter** | **`Auslegungstemperatur`** (target flow temp at `Min. Außentemperatur`) | **`Endpunkt`** (target flow temp at `Min. Außentemperatur`) |
| **Warm-End Parameter** | Implicitly anchored to room base (`~20°C`); **`Fußpunkt` is hidden** | **`Fußpunkt`** (explicit target flow temp at `+20°C` outdoor; UFH default `~25°C`) |
| **Emitter Curvature (`Heizsystem`)** | **Active:** `Fußboden` (`n ≈ 1.1`, gentle curve), `Konvektor` (`n ≈ 1.25`), `Heizkörper` (`n ≈ 1.3`, steeper) | Ignored (pure straight line between `Fußpunkt` and `Endpunkt`) |
| **All-Weather Shift** | **`Raumtemperatur-Offset`** + user target room temp (`comfort2` / `eco`) | **`Raumtemperatur-Offset`** + user target room temp (`comfort2` / `eco`) |
| **Best Used When** | Well-balanced systems where physical emitter curvature matches the building | Independent fine-tuning of shoulder-season (`+5°C..+15°C`) vs. deep-winter (`< 0°C`) flow temps |

### 3.2 Every Parameter That Shapes the Heating Curve

1. **`Min. Außentemperatur` (Normaußentemperatur / NAT)** *(Global under `Anlagendaten` / `Einstellungen Heizung`)*
   - Climate-zone design minimum outdoor temperature (commonly `-10°C` to `-16°C` in Central Europe).
   - **Important interaction:** `Auslegungstemperatur` / `Endpunkt` is evaluated **at `Min. Außentemperatur`**. Lowering `Min. Außentemperatur` (e.g., `-10°C → -14°C`) while keeping `Auslegungstemperatur` unchanged **flattens** the curve across all milder temperatures (`0°C..+10°C`).
2. **`Heizsystem`** *(Mode A only)*
   - Options: **`Fußboden`** (underfloor heating), **`Heizkörper`** (radiators), **`Konvektor`** (fan convectors).
   - Selecting `Heizkörper` on an underfloor-heating system bends flow temperatures unnecessarily high in mild/moderate weather (`+2°C..+12°C`), reducing COP.
3. **`Auslegungstemperatur` (Mode A) / `Endpunkt` (Mode B)**
   - Target supply (flow) temperature when outdoor temperature reaches `Min. Außentemperatur`.
   - Typical ranges: **`30°C–38°C`** for modern/well-insulated underfloor heating; **`45°C–55°C`** for low-temperature radiators.
   - Governs **deep-winter (`< 0°C`) warmth** and overall steepness.
4. **`Fußpunkt`** *(Mode B only)*
   - Target supply temperature at `+20°C` outdoor (UFH default typically **`22°C–25°C`**).
   - Governs **shoulder-season (`+5°C..+15°C`) warmth**. Raising `Fußpunkt` with a fixed `Endpunkt` lifts mild-weather flow temp and flattens slope; lowering `Fußpunkt` reduces mild-weather flow temp and steepens slope.
5. **`Max. Vorlauftemperatur`**
   - Hard upper safety ceiling for supply temperature (`T0` / `TC3`) on `Heizkreis 1`.
   - Typical UFH ceiling: **`38°C–42°C`** (protects screed/flooring and prevents extreme head pressure).
6. **`Raumtemperatur-Offset` (Parallelverschiebung) vs. User Target Temp (`comfort2` / `eco`)**
   - Both shift the entire heating curve along the room-temperature axis (`+1 K` room target typically adds `+1.5` to `+3.0 K` supply temperature depending on slope/mode).
   - Keeping **`Raumtemperatur-Offset = 0.0 K`** once the base curve is dialed in ensures user `comfort2` and `eco` targets map cleanly to real room temperatures.
7. **`Gebäudeart` (`Leicht` / `Mittel` / `Schwer`) & `Dämpfung` (`Ja` / `Nein`)** *(under `Anlagendaten`, `6721823214` Tab. 10–11)*
   - `Dämpfung = Ja` feeds a damped moving average (`gedämpfte Außentemperatur`) into the curve based on `Gebäudeart` (default `Mittel`; `Schwer` = strongest damping + longest internal boost duration during warmup). Note: manual footnote 1 notes `Dämpfung = Nein` for faster-reacting control.
8. **`Solareinfluss` (`-5 … -1 K` | `Aus`)** *(`6721823214` Tab. 14)*
   - Allows solar-gain correction to reduce flow temperature when solar irradiance is present (`Aus` disables solar offset).
9. **`Schnelle Aufheizung` (Not a Separate Menu Item on HPC 410)**
   - Confirmed against `6721823214` §9 (`Übersicht des Servicemenüs`, pp. 21–23): the HPC 410 does **not** expose a separate `Schnelle Aufheizung` toggle; warmup boost duration is governed internally by `Gebäudeart` (`Tab. 11`).
10. **`Heizbetrieb ab` / `Sommer-/Winterumschaltung` & `Grenzw. Sofortstart Heizen`** *(`6721823214` Tab. 13)*
    - `Heizbetrieb ab`: `10…17…30°C` (default `17°C`) outdoor threshold for switching heating on/off, with `Einschaltverzög. Heizen` (`1…4…48 h`) and `Ausschaltverzög. Heizen` (`1…1…48 h`), plus `Grenzw. Sofortstart Heizen` (`0…1…10 K` below cutoff for immediate start).
11. **`Raumeinfluss` (`Aus` | `1…10 K`)** *(Requires optional Bosch room remote `CR10` / `CR10H`)*
    - Shifts the heating curve proportionally to room-temperature deviation in the reference room. When `Aus` (or `Fernbedienung = HPC 410`), control is purely weather-compensated.

### 3.3 Practical UFH Curve-Tuning Playbook

> **Thermodynamic Rule of Thumb:** Every **`1 K` lower supply temperature improves heat-pump COP by ~`2.5%`** and reduces compressor discharge pressure.

1. **Preconditions:** Keep individual room thermostats (**ERR**) wide open in main living zones and balance room temperatures via manifold flow meters instead. Wait **24–48 hours** after each adjustment for high-mass concrete screed to settle.
2. **Symptom → Exact Adjustment:**

| Observed Comfort Symptom | Mode A (`Außentemperaturgeführt`) | Mode B (`Außentemperatur mit Fußpunkt`) |
| :--- | :--- | :--- |
| **Too cold / warm at ALL outdoor temps** (`+12°C` AND `-5°C`) | Adjust `Raumtemperatur-Offset` (or `comfort2` target) by `±0.5–1.0 K` | Adjust `Raumtemperatur-Offset` (or shift both `Fußpunkt` & `Endpunkt` equally by `±1–2 K`) |
| **Fine at `+8°C`, too cold / warm below `0°C`** | Raise / lower **`Auslegungstemperatur`** by `±1–2 K` | Raise / lower **`Endpunkt`** by `±1–2 K` |
| **Fine below `0°C`, too cold / warm at `+8°C..+14°C`** | Verify `Heizsystem = Fußboden`; if still off, switch to Mode B or pair `Offset` with opposite `Auslegungstemperatur` | Raise / lower **`Fußpunkt`** by `±1–2 K` |
| **Large recovery ramp / `eHeater` after setback** | Raise **`eco` setback temperature** (`19.0–20.0°C` in sub-zero weather) and check `Zuheizer` guardrails | Raise **`eco` setback temperature** (`19.0–20.0°C` in sub-zero weather) and check `Zuheizer` guardrails |

---

## 4. Auxiliary Electric Heater (`Zuheizer einstellen` / `eHeater`)

Path: **`Servicemenü` → `Zuheizer einstellen`** (`6721823214` §4.2, Tab. 7–8, p. 8)

| Submenu / Parameter | Official Manual Range (Default bold) | General Heat-Pump Optimization Guidance |
| :--- | :--- | :--- |
| **`Allg. → Zuheizer verzögert ein`** | `10 …` **`300`** `… 1000 K·min` | Raise to **`500–900 K·min`** on heavy UFH so the compressor has 2–3 hours to lift screed temperature before resistive assist activates |
| **`Allg. → Betr.art nach EVU Sperre`** | **`Komfort`** / `ECO` | Set to **`ECO`** so startup after a utility lock stays delayed |
| **`Allg. → Zuheizer ausschalten`** | `Ja` / **`Nein`** | Setting **`Ja`** locks out the `eHeater` for space heating completely while **still keeping it available for Extra-Warmwasser, Thermal Disinfection, and Alarm mode** (`6721823214` Tab. 7) |
| **`Elektr. Zuheizer → Betriebsart`** | `3-stufig` (`3/6/9 kW`) / `4-stufig` (`2/4/6/9 kW`) | `4-stufig` allows finer `2 kW` minimum step on `9 kW` heaters |
| **`Elektr. Zuheizer → Bivalenzpunkt`** *(DE only; else `Außentemp.-Grenzwert`)* | `-20 … 20°C` | Lower to the house's real thermal balance point (often **`-5°C` to `-8°C`** in well-insulated homes) to block space-heating `eHeater` during normal frost and freezing fog |
| **`Elektr. Zuheizer → Begrenz. mit Kompresor`** | `0 … max kW` | Cap to **`2–3 kW`** for parallel assist: high stages (`6–9 kW`) spike supply temp, degrade compressor COP, and displace COP ~2.8 compressor heat with COP 1.0 heat |
| **`Elektr. Zuheizer → Leist. Zuheizer begrenzen`** | `0 … max kW` | Keep **`9 kW`** untouched as full emergency backup when running without compressor |
| **`Elektr. Zuheizer → Leist. WW-betr. begrenzen`** | `0 … Leist. Zuheizer begrenzen` | Keep at **`4–6 kW`**: normal DHW (`≤ 50°C`) uses compressor only, while weekly `≥ 60°C` thermal disinfection uses `eHeater` above `~55°C`. Per `6721823214` Tab. 25 (`A01-811` / `A41-4051..4052`), setting DHW `eHeater` power too low for tank volume can trigger a **Thermal Disinfection Failed** alarm if `Maximale Dauer` (`60…180…240 min`) expires |

---

## 5. Heating Circuit 1: Setback, Continuous Heating & Frost Protection

Path: **`Servicemenü` → `Einstellungen Heizung` → `Heizkreis 1`**

- **Setback Behavior (`Heizen` / `Absenken` — No Separate `Absenkart` Menu on HPC 410):**
  - Confirmed against `6721823214` §9 (`Heizkreis 1…4`, p. 22): HPC 410 does **not** have an `Absenkart` submenu. Instead, setback behavior is configured directly in User Menu `Heizen/Kühlen → Temperatureinstellungen → Absenken` (`6721823213` §4.5, p. 6): either a numeric `eco` room temperature (reduced operation) or `Heizung aus` (complete shutoff during setback).
- **`Durchheizen unter` (Continuous Heating Below Outdoor Threshold):**
  - Range: `Aus` or `-30°C … +10°C` (visible only in `Automatikbetrieb`). Below this damped outdoor temp, the controller overrides `eco` setback and heats continuously in comfort mode (`6721823214` p. 12).
  - When using dynamic spot-price scheduling, keep at **`Aus`** or a very deep threshold (e.g., **`-15°C`**) so normal winter frost does not silently override scheduled windows.
- **`Frostschutz` & `Frostschutz Grenztemp.` (Frost Protection Threshold):**
  - `Frostschutz`: `[Außentemperatur]` | `[Raum]` | `[Raum- und Außentemp.]` | `[Aus]`; `Frostschutz Grenztemp.`: `-20 …` **`5`** `… 10°C` (`6721823214` Tab. 13, pp. 10, 12–13).
  - Below this outdoor threshold, `PC1` runs continuously even in setback/standby.
  - **Monoblock Safety & Warranty Note (`6721823214` p. 13):** The manual explicitly warns that frost damage caused by setting `Frostschutz Grenztemp.` too low is excluded from warranty, and that `Raum`-only mode does not protect exterior pipes. On water-outside monoblock units (without glycol), **never set to `0°C`, negative, or `Aus`**; **`+2°C`** (min **`+1°C`**) is the lowest sensible margin above sensor tolerance (`±1 K`) and radiative night cooling.

---

## 6. Domestic Hot Water (`Warmwasser` / `DHW1`) & Thermal Disinfection

- **Operating Levels (`Warmwasser Komfort`, `Eco`, `Eco+`) + `Extra-Warmwasser`** *(`6721823214` §4.4, Tab. 17, pp. 14–15)*:
  - Each level defines **`Einschalttemperatur`** (`15…65°C`), **`Ausschalttemperatur`** (`15…65°C`), and **`Verzögerung Hochlauf`** (`Komfort: 4…10…36 h`, `Eco: 4…30…36 h`, `Eco+: 4…48…50 h`) measured at tank sensor **`TW1`**.
  - Keeping a **`6–8 K`** hysteresis gap limits DHW charging to ~1 clean cycle/day, reducing high-condenser-pressure compressor wear.
- **Thermal Disinfection (`Autom. Therm. Desinfekt.`):**
  - Parameters: `Therm. Desinfektion Tag`, `Zeit` (`00:00…02:00…23:45`), `Temp.` (`60…65…80°C`), **`Maximale Dauer`** (`60…180…240 min`), and `Warmhaltedauer` (`0…1…6 h`).
  - Above `~55°C`, compressor modulation drops to **`0%`** and the electric `eHeater` finishes the lift. If aborted early (e.g., timeout `A01-811`), the HPC 410 retries 24 hours later (`6721823213` p. 11). Requires a thermostatic mixing valve at the tank outlet for scald protection.
- **DHW Circulation Pump (`Zirkulation`):**
  - Supports `[aus]`, `[ein]`, `[Wie Warmwassersystem]`, or `[Eigenes Zeitprogramm]` (up to 6 switch points/day) with `Einschalthäufigkeit Zirk.` (`1×3 min/h` … `6×3 min/h` or `Dauerhaft`). Avoid `Dauerhaft` (24/7 circulation bleeds tank heat and can inflate DHW runtime 30–50%).

---

## 7. Compressor Control, Pumps, Defrost & Longevity Diagnostics

- **`Ein/Aus-Hysterese` (`50 … 1500 K·min`) — Model-Dependent Visibility:**
  - Documented under `Servicemenü → Wärmepumpe`, but **explicitly model-dependent** (primarily exposed on AW-Split and on-off models).
  - On modulating monoblock **Compress 7400i AW** units, Bosch manages the compressor start/stop integral internally in inverter firmware and hides this menu item.
- **Compressor Preheating & Start Preconditions:**
  - In cold weather, crank-case preheating runs before start (up to 2 hours if cold-soaked) until compressor temperature sensor `TR1` is sufficiently above air-inlet sensor `TL2` (typically `+10 K`) to prevent liquid slugging.
- **Pumps (`PC0` / `PC1`) & Temperature Spread (`Temp.diff. TC3/TC0 Heizen`):**
  - Configurable under `Servicemenü → Wärmepumpe → Pumpen` (`6721823214` Tab. 3, p. 7): `Betr.art prim. Heizungsp.` (`[Automatik]` | `[ein]`) and **`Temp.diff. TC3/TC0 Heizen`** (`3…7…10 K`, default `7 K`). Target steady-state UFH **`ΔT = 4–5 K`** (`T_supply − T_return`). Excessively small `ΔT` (`< 3 K`) wastes pump power and increases flow noise; excessively large `ΔT` (`> 7–8 K`) indicates restricted UFH loops or insufficient pump flow, degrading COP and defrost stability.
- **Freezing-Fog Defrost Band (`-2°C … +1°C`, high relative humidity):**
  - Peak evaporator frosting occurs right around **`-0.5°C`**. Reverse-cycle defrosts (`T_supply < T_return` for 5–8 min) run periodically (every 45–90 min), reducing net compressor thermal output by ~15–20%. (`Servicemenü → Wärmepumpe → Manuelle Enteisung` forces manual defrost if needed.)
- **Silent Mode (`Geräuscharmer Betrieb`):**
  - Located under `Servicemenü → Wärmepumpe → Geräuscharmer Betrieb` (`[Nein]` | `[Auto]` | `[ein]`) with `von`, `bis`, and an automatic **`Min. Außentemperatur`** fallback that switches back to normal mode in deep cold (`6721823214` Tab. 2, p. 7). Avoid running Silent Mode during sub-zero heating windows because throttling max compressor speed lowers thermal output and brings `eHeater` assist closer.
- **Saving Changes (`Servicemenü → Alle Einstellungen speichern`):**
  - Per `6721823214` §4.8 (p. 16), saving via `Alle Einstellungen speichern` stores the current commissioning baseline (restorable via `Diagnose → Reset → Reset auf Inbetriebnahmeeinst.`).
- **Compressor Longevity KPI (`Info → Wärmepumpe`):**
  - Divide **`Betriebsstunden Kompressor ÷ Kompressorstarts`**:
    - **`≥ 1.5–2.0 h/start`** (`< 1,500–2,000 starts/year`): Healthy, low-wear inverter operation.
    - **`< 0.7 h/start`**: Check for closed room thermostats (ERR), overly steep heating curve, or low hydraulic flow.

---

## 8. Bosch K30 PointT Cloud API ↔ HPC 410 Mapping

| Parameter / Function | Bosch K30 PointT Endpoint | Writable via Cloud API? | Physical HPC 410 Menu Equivalent |
| :--- | :--- | :---: | :--- |
| **Comfort Target (`comfort2`)** | `/heatingCircuits/hc1/temperatureLevels/comfort2` | Yes | User Menu → Heizen → Heizen |
| **Setback Target (`eco`)** | `/heatingCircuits/hc1/temperatureLevels/eco` | Yes | User Menu → Heizen → Absenken |
| **HC1 Switch Program (max 2 pts/day)** | `/heatingCircuits/hc1/switchPrograms/A` | Yes | User Menu → Zeitprogramm HK1 |
| **DHW Switch Program** | `/dhwCircuits/dhw1/switchPrograms/A` | Yes | User Menu → Warmwasser → Zeitprogramm |
| **Live Outdoor / Supply / Return / DHW** | `/system/sensors/temperatures/outdoor_t1`, `/heatSources/actualSupplyTemperature`, `/heatSources/returnTemperature`, `/dhwCircuits/dhw1/actualTemp` | Read-only | `Info → Temperaturen` |
| **Compressor Modulation & Heat Demand** | `/heatSources/actualModulation`, `/heatSources/actualHeatDemand` | Read-only | `Info → Wärmepumpe` |
| **eMon Sub-Metered Energy** | `/recordings/heatSources/emon/{ch,dhw}/{compressor,eheater}` | Read-only | `Info → Energieverbrauch` |
| **Heating Curve (`Fußpunkt`/`Endpunkt`/`Auslegung`), `Bivalenzpunkt`, `Zuheizer` Caps, `Verzögerung`, `Frostschutz`, `Gebäudeart`** | *Not exposed on K30 PointT API* | **Servicemenü only** | Physical HPC 410 panel (`Servicemenü`) |
