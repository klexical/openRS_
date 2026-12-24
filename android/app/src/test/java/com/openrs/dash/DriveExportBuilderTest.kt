package com.openrs.dash

import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.data.DtcResult
import com.openrs.dash.data.DtcStatus
import com.openrs.dash.data.FreezeFrame
import com.openrs.dash.diagnostics.FreezeFrameParser
import com.openrs.dash.diagnostics.DriveExportBuilder
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * Tests for [DriveExportBuilder] — CSV, GPX, profile JSON, summary, and DTC exports.
 */
class DriveExportBuilderTest {

    // ═══════════════════════════════════════════════════════════════════════
    // Test fixtures
    // ═══════════════════════════════════════════════════════════════════════

    private fun testDrive(
        startTime: Long = 1700000000000L,
        endTime: Long = 1700003600000L,     // +1 hour
        distanceKm: Double = 42.5,
        avgSpeedKph: Double = 42.5,
        maxSpeedKph: Double = 180.0,
        peakRpm: Int = 6500,
        peakBoostPsi: Double = 21.3,
        peakLateralG: Double = 1.05,
        fuelUsedL: Double = 8.2,
        driveModeBreakdown: String = """{"Normal":0.6,"Sport":0.3,"Track":0.1}""",
        peakOilTempC: Double = 115.0,
        peakCoolantTempC: Double = 98.0,
        startOilTempC: Double = 45.0,
        endOilTempC: Double = 105.0,
        startCoolantTempC: Double = 40.0,
        endCoolantTempC: Double = 92.0,
        aggressionScore: Int = 65
    ) = DriveEntity(
        id = 1,
        startTime = startTime,
        endTime = endTime,
        hasGps = true,
        distanceKm = distanceKm,
        avgSpeedKph = avgSpeedKph,
        maxSpeedKph = maxSpeedKph,
        peakRpm = peakRpm,
        peakBoostPsi = peakBoostPsi,
        peakLateralG = peakLateralG,
        fuelUsedL = fuelUsedL,
        driveModeBreakdown = driveModeBreakdown,
        peakOilTempC = peakOilTempC,
        peakCoolantTempC = peakCoolantTempC,
        startOilTempC = startOilTempC,
        endOilTempC = endOilTempC,
        startCoolantTempC = startCoolantTempC,
        endCoolantTempC = endCoolantTempC,
        aggressionScore = aggressionScore
    )

    private fun testPoint(
        driveId: Long = 1,
        timestamp: Long = 1700000000000L,
        lat: Double = 52.5200,
        lng: Double = 13.4050,
        speedKph: Double = 100.0,
        rpm: Int = 4500,
        gear: String = "3",
        boostPsi: Double = 15.5,
        coolantTempC: Double = 90.0,
        oilTempC: Double = 105.0,
        ambientTempC: Double = 22.0,
        rduTempC: Double = 55.0,
        ptuTempC: Double = 65.0,
        fuelLevelPct: Double = 72.0,
        lateralG: Double = 0.35,
        throttlePct: Double = 80.0,
        driveMode: String = "Sport",
        longitudinalG: Double = 0.15,
        brakePressure: Double = 0.0,
        steeringAngle: Double = -12.5,
        isRaceReady: Boolean = true
    ) = DrivePointEntity(
        driveId = driveId,
        timestamp = timestamp,
        lat = lat,
        lng = lng,
        speedKph = speedKph,
        rpm = rpm,
        gear = gear,
        boostPsi = boostPsi,
        coolantTempC = coolantTempC,
        oilTempC = oilTempC,
        ambientTempC = ambientTempC,
        rduTempC = rduTempC,
        ptuTempC = ptuTempC,
        fuelLevelPct = fuelLevelPct,
        lateralG = lateralG,
        throttlePct = throttlePct,
        driveMode = driveMode,
        longitudinalG = longitudinalG,
        brakePressure = brakePressure,
        steeringAngle = steeringAngle,
        isRaceReady = isRaceReady
    )

    private fun testDtc(
        module: String = "PCM",
        code: String = "P0300",
        description: String = "Random/Multiple Cylinder Misfire Detected",
        status: DtcStatus = DtcStatus.ACTIVE,
        freezeFrame: FreezeFrame? = null
    ) = DtcResult(module, code, description, status, freezeFrame)

    // ═══════════════════════════════════════════════════════════════════════
    // CSV tests
    // ═══════════════════════════════════════════════════════════════════════

    // ── Track files: drive CSV with or without GPS (main e5080c8), routes only with GPS ──

    private val noGps get() = testDrive().copy(hasGps = false)

    @Test fun `GPS drive with points gets GPX then CSV with coordinates`() {
        val files = DriveExportBuilder.driveTrackFiles(testDrive(), listOf(testPoint()), "ts", "d.gpx", "d.csv")
        assertEquals(listOf("d.gpx", "d.csv"), files.map { it.first })
        assertTrue(files[1].second.lines()[2].startsWith("1700000000000,52.520000,13.405000,100.00,4500,"))
        assertTrue(DriveExportBuilder.hasRoute(testDrive(), listOf(testPoint())))
    }

    @Test fun `no-GPS drive with telemetry gets a CSV without coordinates and no route`() {
        val pts = listOf(testPoint(timestamp = 1000, rpm = 3000), testPoint(timestamp = 2000, rpm = 4200))
        val files = DriveExportBuilder.driveTrackFiles(noGps, pts, "ts", "d.gpx", "d.csv")
        assertEquals(listOf("d.csv"), files.map { it.first })
        assertFalse(DriveExportBuilder.hasRoute(noGps, pts))
        val lines = files[0].second.lines().filter { it.isNotBlank() }
        assertEquals(4, lines.size)                                   // format line, header, 2 recorded samples
        val header = lines[1].split(",")
        for ((i, row) in lines.drop(2).withIndex()) {
            val cols = row.split(",")
            assertEquals(header.size, cols.size)
            assertEquals("", cols[header.indexOf("lat")])
            assertEquals("", cols[header.indexOf("lng")])
            assertEquals(listOf("3000", "4200")[i], cols[header.indexOf("rpm")])
            assertEquals("100.00", cols[header.indexOf("speed_kph")])
            assertEquals("105.0", cols[header.indexOf("oil_c")])
        }
    }

    @Test fun `empty drive gets no track files, GPS or not`() {
        for (d in listOf(testDrive(), noGps)) {
            assertTrue(DriveExportBuilder.driveTrackFiles(d, emptyList(), "ts", "d.gpx", "d.csv").isEmpty())
            assertFalse(DriveExportBuilder.hasRoute(d, emptyList()))
        }
    }

    @Test fun `track files follow the export components`() {
        val pts = listOf(testPoint())
        assertEquals(listOf("d.csv"), DriveExportBuilder.driveTrackFiles(testDrive(), pts, "ts", null, "d.csv").map { it.first })
        assertEquals(listOf("d.gpx"), DriveExportBuilder.driveTrackFiles(testDrive(), pts, "ts", "d.gpx", null).map { it.first })
        assertTrue(DriveExportBuilder.driveTrackFiles(noGps, pts, "ts", "d.gpx", null).isEmpty())
    }

    @Test fun `csv starts with schema version comment`() {
        val csv = DriveExportBuilder.buildCsv(listOf(testPoint()))
        // rc.4 bumped schema v1 → v2 for the 3 new boost-sweep columns.
        assertTrue(csv.startsWith("# openrs_csv_v2"))
    }

    @Test fun `csv header has expected column count`() {
        val csv = DriveExportBuilder.buildCsv(listOf(testPoint()))
        val lines = csv.lines().filter { it.isNotBlank() }
        val header = lines[1] // line 0 is schema comment
        val headerCols = header.split(",")
        // rc.4: 32 (v1 base) + 3 boost-sweep columns = 35; rc.7 (#207): + boost_source, baro_kpa = 37;
        // rc.8 (#271): + map_f40b_kpa_abs, map_f40b_saturated = 39
        assertEquals(39, headerCols.size)
    }

    @Test fun `csv data row column count matches header`() {
        val csv = DriveExportBuilder.buildCsv(listOf(testPoint()))
        val lines = csv.lines().filter { it.isNotBlank() }
        val headerCols = lines[1].split(",").size
        val dataCols = lines[2].split(",").size
        assertEquals(headerCols, dataCols)
    }

    @Test fun `csv contains all expected column names`() {
        val csv = DriveExportBuilder.buildCsv(emptyList())
        val header = csv.lines()[1]
        val expected = listOf(
            "timestamp_ms", "lat", "lng", "speed_kph", "rpm", "gear", "boost_psi",
            "coolant_c", "oil_c", "ambient_c", "rdu_c", "ptu_c", "fuel_pct",
            "tire_press_lf_psi", "tire_press_rf_psi", "tire_press_lr_psi", "tire_press_rr_psi",
            "tire_temp_lf_c", "tire_temp_rf_c", "tire_temp_lr_c", "tire_temp_rr_c",
            "wheel_fl_kph", "wheel_fr_kph", "wheel_rl_kph", "wheel_rr_kph",
            "lateral_g", "longitudinal_g", "brake_pressure", "steering_angle",
            "throttle_pct", "drive_mode", "race_ready"
        )
        for (col in expected) {
            assertTrue("Missing column: $col", header.contains(col))
        }
    }

    @Test fun `csv renders correct values`() {
        val pt = testPoint(timestamp = 1700000000000L, lat = 52.52, lng = 13.405, rpm = 4500)
        val csv = DriveExportBuilder.buildCsv(listOf(pt))
        val dataLine = csv.lines().filter { it.isNotBlank() }[2]
        assertTrue(dataLine.startsWith("1700000000000,"))
        assertTrue(dataLine.contains("52.520000"))
        assertTrue(dataLine.contains("13.405000"))
        assertTrue(dataLine.contains(",4500,"))
    }

    @Test fun `csv empty points produces header only`() {
        val csv = DriveExportBuilder.buildCsv(emptyList())
        val lines = csv.lines().filter { it.isNotBlank() }
        assertEquals(2, lines.size) // schema comment + header
    }

    @Test fun `csv multiple points produces correct row count`() {
        val points = (1..5).map { testPoint(timestamp = 1700000000000L + it * 1000) }
        val csv = DriveExportBuilder.buildCsv(points)
        val lines = csv.lines().filter { it.isNotBlank() }
        assertEquals(7, lines.size) // schema + header + 5 data rows
    }

    @Test fun `csv escape handles commas in gear`() {
        val result = DriveExportBuilder.csvEscape("3,4")
        assertEquals("\"3,4\"", result)
    }

    @Test fun `csv escape handles quotes`() {
        val result = DriveExportBuilder.csvEscape("he said \"hello\"")
        assertEquals("\"he said \"\"hello\"\"\"", result)
    }

    @Test fun `csv escape passes simple values through`() {
        assertEquals("Sport", DriveExportBuilder.csvEscape("Sport"))
        assertEquals("3", DriveExportBuilder.csvEscape("3"))
    }

    // ── #523: a reading not yet received is an empty field in every format, never its sentinel ──

    /** A point recorded before any of these readings arrived: the recorder stores the VehicleState sentinels as they are. */
    private fun notYetReceivedPoint(fuelLevelPct: Double = 0.0) = testPoint(
        coolantTempC = -99.0, oilTempC = -99.0, ambientTempC = -99.0, rduTempC = -99.0, ptuTempC = -99.0,
        fuelLevelPct = fuelLevelPct,
    ).copy(
        tirePressLF = -1.0, tirePressRF = -1.0, tirePressLR = -1.0, tirePressRR = -1.0,
        tireTempLF = -99.0, tireTempRF = -99.0, tireTempLR = -99.0, tireTempRR = -99.0,
        tipActualKpa = 0.0, boostTargetKpa = 0.0, wgdcPct = -1.0,
    )

    @Test fun dutyCsvDistinguishesLegacyMeasuredZeroFromMigrationDefaults() {
        val zero = testPoint().copy(wgdcPct = 0.0, noReading = null, boostSource = null)
        val gap = zero.copy(wgdcPct = -1.0)
        val invalid = zero.copy(wgdcPct = 199.21875)
        fun values(vararg points: DrivePointEntity): List<String> {
            val csv = DriveExportBuilder.buildCsv(points.toList())
            return points.indices.map { csvRow(csv, headerLine = 1, row = it + 1).getValue("wgdc_pct") }
        }
        assertEquals(listOf("", ""), values(zero, zero))
        assertEquals(listOf("0.0", "", ""), values(zero, gap, invalid))
        assertEquals(listOf("0.0"), values(zero.copy(boostSource = "CAN_0F8")))
        assertEquals(listOf("0.0"), values(zero.copy(noReading = 0)))
        assertEquals(listOf("", ""), values(gap, invalid))
    }

    private fun csvRow(csv: String, headerLine: Int, row: Int = 1): Map<String, String> {
        val lines = csv.lines().filter { it.isNotBlank() }
        val header = lines[headerLine].split(",")
        val values = lines[headerLine + row].split(",")
        assertEquals("one field per column", header.size, values.size)
        return header.zip(values).toMap()
    }

    private val notYetReceivedCsvColumns = listOf(
        "coolant_c", "oil_c", "ambient_c", "rdu_c", "ptu_c", "fuel_pct",
        "tire_press_lf_psi", "tire_press_rf_psi", "tire_press_lr_psi", "tire_press_rr_psi",
        "tire_temp_lf_c", "tire_temp_rf_c", "tire_temp_lr_c", "tire_temp_rr_c",
        "tip_actual_kpa", "boost_target_kpa", "wgdc_pct",
    )

    @Test fun `csv writes readings not yet received as empty fields`() {
        // fuel 0.0 = VehicleState's default before 0x380 arrives; -1.0 = the point's own default
        for (fuel in listOf(0.0, -1.0)) {
            val r = csvRow(DriveExportBuilder.buildCsv(listOf(notYetReceivedPoint(fuel))), headerLine = 1)
            notYetReceivedCsvColumns.forEach { assertEquals("$it (fuel $fuel)", "", r.getValue(it)) }
            assertEquals("4500", r.getValue("rpm"))                      // the rest of the row is unchanged
            assertEquals("100.00", r.getValue("speed_kph"))
        }
    }

    @Test fun `csv keeps received readings, including the low ones`() {
        val pt = testPoint(coolantTempC = -20.0, fuelLevelPct = 0.4).copy(
            tirePressLF = 0.0, tireTempLF = -30.0, tipActualKpa = 101.3, boostTargetKpa = 100.0, wgdcPct = 0.0,
        )
        val r = csvRow(DriveExportBuilder.buildCsv(listOf(pt)), headerLine = 1)
        assertEquals("-20.0", r.getValue("coolant_c"))
        assertEquals("0.4", r.getValue("fuel_pct"))
        assertEquals("0.00", r.getValue("tire_press_lf_psi"))
        assertEquals("-30.0", r.getValue("tire_temp_lf_c"))
        assertEquals("101.30", r.getValue("tip_actual_kpa"))
        assertEquals("100.00", r.getValue("boost_target_kpa"))
        assertEquals("0.0", r.getValue("wgdc_pct"))
    }

    @Test fun `gpx leaves out readings not yet received`() {
        val gpx = DriveExportBuilder.buildGpx(testDrive(), listOf(notYetReceivedPoint()), "ts")
        listOf("coolantC", "oilC", "ambientC", "rduC", "ptuC", "fuelPct").forEach {
            assertFalse("openrs:$it", gpx.contains("<openrs:$it>"))
        }
        assertTrue(gpx.contains("<openrs:rpm>4500</openrs:rpm>"))
        assertFalse(gpx.contains("-99.0"))
    }

    @Test fun `gpx keeps a received fuel level`() {
        val gpx = DriveExportBuilder.buildGpx(testDrive(), listOf(testPoint(fuelLevelPct = 40.4)), "ts")
        assertTrue(gpx.contains("<openrs:fuelPct>40.4</openrs:fuelPct>"))
    }

    @Test fun `racechrono csv writes temperatures not yet received as empty fields`() {
        val r = csvRow(DriveExportBuilder.buildRaceChronoCsv(listOf(notYetReceivedPoint())), headerLine = 0)
        assertEquals("", r.getValue("Coolant Temp (C)"))
        assertEquals("", r.getValue("Oil Temp (C)"))
        assertEquals("4500", r.getValue("RPM (rpm)"))
    }

    @Test fun `trackaddict csv writes temperatures not yet received as empty fields`() {
        val r = csvRow(DriveExportBuilder.buildTrackAddictCsv(listOf(notYetReceivedPoint())), headerLine = 0)
        assertEquals("", r.getValue("Coolant Temp (F)"))
        assertEquals("", r.getValue("Oil Temp (F)"))
        assertEquals("4500", r.getValue("RPM"))
    }

    // ═══════════════════════════════════════════════════════════════════════
    // GPX tests
    // ═══════════════════════════════════════════════════════════════════════

    @Test fun `gpx has valid XML declaration`() {
        val gpx = DriveExportBuilder.buildGpx(testDrive(), listOf(testPoint()), "20240101_120000")
        assertTrue(gpx.startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"))
    }

    @Test fun `gpx contains track segment`() {
        val gpx = DriveExportBuilder.buildGpx(testDrive(), listOf(testPoint()), "20240101_120000")
        assertTrue(gpx.contains("<trkseg>"))
        assertTrue(gpx.contains("</trkseg>"))
    }

    @Test fun `gpx contains track points`() {
        val gpx = DriveExportBuilder.buildGpx(testDrive(), listOf(testPoint(lat = 52.52, lng = 13.405)), "ts")
        assertTrue(gpx.contains("""<trkpt lat="52.52" lon="13.405">"""))
    }

    @Test fun `gpx contains openrs extensions`() {
        val gpx = DriveExportBuilder.buildGpx(testDrive(), listOf(testPoint(rpm = 4500, boostPsi = 15.5)), "ts")
        assertTrue(gpx.contains("<openrs:rpm>4500</openrs:rpm>"))
        assertTrue(gpx.contains("<openrs:boostPsi>15.50</openrs:boostPsi>"))
    }

    /**
     * #390: the extension namespace is this repository's URL. A namespace-aware reader finds the openrs: elements only
     * under the namespace the file declares, so the test resolves them as such a reader does, not by prefix.
     */
    @Test fun `gpx extension elements are in the project's namespace`() {
        val gpx = DriveExportBuilder.buildGpx(testDrive(), listOf(testPoint(rpm = 4500)), "ts")
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(org.xml.sax.InputSource(java.io.StringReader(gpx)))
        val ns = "https://github.com/klexical/openRS_"
        assertEquals(ns, doc.documentElement.lookupNamespaceURI("openrs"))
        assertEquals("4500", doc.getElementsByTagNameNS(ns, "rpm").item(0)?.textContent)
        assertEquals(1, doc.getElementsByTagNameNS(ns, "oilPtuMapping").length)
    }

    @Test fun `gpx splits segments on pause gaps`() {
        val points = listOf(
            testPoint(timestamp = 1000L),
            testPoint(timestamp = 2000L),
            testPoint(timestamp = 10000L), // 8s gap > 5s threshold
            testPoint(timestamp = 11000L)
        )
        val gpx = DriveExportBuilder.buildGpx(testDrive(), points, "ts")
        val segmentCount = Regex("<trkseg>").findAll(gpx).count()
        assertEquals(2, segmentCount)
    }

    @Test fun `gpx no segment split for small gaps`() {
        val points = listOf(
            testPoint(timestamp = 1000L),
            testPoint(timestamp = 2000L),
            testPoint(timestamp = 3000L)
        )
        val gpx = DriveExportBuilder.buildGpx(testDrive(), points, "ts")
        val segmentCount = Regex("<trkseg>").findAll(gpx).count()
        assertEquals(1, segmentCount)
    }

    // ── #524: no made-up elevation, and times to the millisecond ──

    @Test fun `gpx points 500 ms apart get two distinct millisecond times and no ele element`() {
        val points = listOf(testPoint(timestamp = 1700000000000L), testPoint(timestamp = 1700000000500L))
        val gpx = DriveExportBuilder.buildGpx(testDrive(), points, "ts")
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(org.xml.sax.InputSource(java.io.StringReader(gpx)))
        val gpxNs = "http://www.topografix.com/GPX/1/1"
        val trkpts = doc.getElementsByTagNameNS(gpxNs, "trkpt")
        val times = (0 until trkpts.length).map {
            (trkpts.item(it) as org.w3c.dom.Element).getElementsByTagNameNS(gpxNs, "time").item(0).textContent
        }
        assertEquals(listOf("2023-11-14T22:13:20.000Z", "2023-11-14T22:13:20.500Z"), times)
        assertEquals(0, doc.getElementsByTagNameNS(gpxNs, "ele").length)
        assertTrue(gpx.contains("<time>2023-11-14T22:13:20.000Z</time>"))    // the metadata's drive start, same form
    }

    @Test fun `gpx metadata includes timestamp`() {
        val gpx = DriveExportBuilder.buildGpx(testDrive(), listOf(testPoint()), "ts")
        assertTrue(gpx.contains("<metadata>"))
        assertTrue(gpx.contains("<time>"))
    }

    @Test fun `gpx empty points still has valid structure`() {
        val gpx = DriveExportBuilder.buildGpx(testDrive(), emptyList(), "ts")
        assertTrue(gpx.contains("<trkseg>"))
        assertTrue(gpx.contains("</trkseg>"))
        assertTrue(gpx.contains("</gpx>"))
        assertFalse(gpx.contains("<trkpt"))
    }

    @Test fun `gpx extensions include all temp sensors`() {
        val gpx = DriveExportBuilder.buildGpx(testDrive(), listOf(testPoint()), "ts")
        assertTrue(gpx.contains("<openrs:coolantC>"))
        assertTrue(gpx.contains("<openrs:oilC>"))
        assertTrue(gpx.contains("<openrs:ambientC>"))
        assertTrue(gpx.contains("<openrs:rduC>"))
        assertTrue(gpx.contains("<openrs:ptuC>"))
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Summary text tests
    // ═══════════════════════════════════════════════════════════════════════

    @Test fun `summary contains drive stats`() {
        val summary = DriveExportBuilder.buildSummary(testDrive(distanceKm = 42.5, peakRpm = 6500), listOf(testPoint()))
        assertTrue(summary.contains("42.50 km"))
        assertTrue(summary.contains("6500"))
    }

    @Test fun `summary contains fuel info`() {
        val summary = DriveExportBuilder.buildSummary(testDrive(fuelUsedL = 8.2), listOf(testPoint()))
        assertTrue(summary.contains("8.20 L"))
    }

    @Test fun `summary contains duration`() {
        val drive = testDrive(startTime = 1000000L, endTime = 1003600L) // 3600ms = ~3.6s
        val summary = DriveExportBuilder.buildSummary(drive, emptyList())
        assertTrue(summary.contains("Duration"))
    }

    @Test fun `summary contains drive mode breakdown`() {
        val summary = DriveExportBuilder.buildSummary(testDrive(), emptyList())
        assertTrue(summary.contains("Normal"))
        assertTrue(summary.contains("Sport"))
    }

    @Test fun `summary distinguishes candidate samples from confirmed knock (#824)`() {
        val withPulls = DriveExportBuilder.buildSummary(testDrive().copy(pullCount = 5, knockPullCount = 2), emptyList())
        assertTrue(withPulls.contains("historical"))
        assertTrue(withPulls.contains("2 of 5 WOT pulls with research samples"))
        assertTrue(withPulls.contains("Knock not checked"))
        assertTrue(!withPulls.contains("Knock Pulls"))
        val unknown = DriveExportBuilder.buildSummary(testDrive().copy(pullCount = 5, knockPullCount = null), emptyList())
        assertTrue(unknown.contains("Knock not checked"))
        assertTrue(!unknown.contains("0 of 5"))
        val legacy = DriveExportBuilder.buildSummary(testDrive(), emptyList())
        assertTrue(!legacy.contains("Knock Pulls"))
    }

    @Test fun `boost sweep exports wgdc at peak and per-gear breakdown (#175)`() {
        val pts = listOf(
            testPoint(gear = "3").copy(tipActualKpa = 240.0, boostTargetKpa = 250.0, wgdcPct = 80.0),
            testPoint(gear = "4").copy(tipActualKpa = 250.0, boostTargetKpa = 250.0, wgdcPct = 90.0)
        )
        val sweep = JSONObject(DriveExportBuilder.buildProfileJson(testDrive(), pts)).getJSONObject("boostSweep")
        assertEquals(85.0, sweep.getDouble("avgWgdcAtPeakPct"), 1e-9)
        val byGear = sweep.getJSONArray("byGear")
        assertEquals(2, byGear.length())
        assertEquals(3, byGear.getJSONObject(0).getInt("gear"))
        assertEquals(1, byGear.getJSONObject(1).getInt("samples"))
        val summary = DriveExportBuilder.buildSummary(testDrive(), pts)
        assertTrue(summary.contains("85% at peak"))
        assertTrue(summary.contains("Gear 4"))
    }

    @Test fun `summary of a drive still recording measures duration to the last point`() {
        // Diag export mid-drive printed "0h 0m 0s" — endTime is only written at stopDrive
        val start = 1700000000000L
        val pts = listOf(testPoint(timestamp = start + 1_000), testPoint(timestamp = start + 400_752))
        val summary = DriveExportBuilder.buildSummary(testDrive(startTime = start, endTime = 0L), pts)
        assertTrue(summary.contains("Duration    : 0h 6m 40s"))
        assertTrue(summary.contains("IN PROGRESS"))
        assertTrue(!DriveExportBuilder.buildSummary(testDrive(), pts).contains("IN PROGRESS"))
    }

    @Test fun `summary has separator lines`() {
        val summary = DriveExportBuilder.buildSummary(testDrive(), emptyList())
        val separators = summary.lines().count { it.contains("═══") }
        assertEquals(3, separators)
    }

    @Test fun `summary point count reflects input`() {
        val pts = (1..15).map { testPoint(timestamp = 1700000000000L + it * 1000) }
        val summary = DriveExportBuilder.buildSummary(testDrive(), pts)
        assertTrue(summary.contains("15"))
    }

    // ═══════════════════════════════════════════════════════════════════════
    // DTC text report tests
    // ═══════════════════════════════════════════════════════════════════════

    @Test fun `dtc text groups by module`() {
        val dtcs = listOf(
            testDtc(module = "PCM", code = "P0300"),
            testDtc(module = "BCM", code = "B1234"),
            testDtc(module = "PCM", code = "P0301")
        )
        val text = DriveExportBuilder.buildDtcText(dtcs)
        assertTrue(text.contains("─── PCM"))
        assertTrue(text.contains("─── BCM"))
        assertTrue(text.contains("P0300"))
        assertTrue(text.contains("P0301"))
        assertTrue(text.contains("B1234"))
    }

    @Test fun `dtc text shows status label`() {
        val dtcs = listOf(testDtc(status = DtcStatus.ACTIVE))
        val text = DriveExportBuilder.buildDtcText(dtcs)
        assertTrue(text.contains("[Active]"))
    }

    @Test fun `dtc text shows total count`() {
        val dtcs = listOf(
            testDtc(module = "PCM", code = "P0300"),
            testDtc(module = "BCM", code = "B1234")
        )
        val text = DriveExportBuilder.buildDtcText(dtcs)
        assertTrue(text.contains("Total: 2 fault code(s) across 2 module(s)"))
    }

    @Test fun `dtc text handles empty description`() {
        val dtcs = listOf(testDtc(description = ""))
        val text = DriveExportBuilder.buildDtcText(dtcs)
        assertTrue(text.contains("(no description)"))
    }

    // ═══════════════════════════════════════════════════════════════════════
    // DTC JSON report tests
    // ═══════════════════════════════════════════════════════════════════════

    @Test fun `dtc json has correct structure`() {
        val dtcs = listOf(testDtc())
        val json = JSONObject(DriveExportBuilder.buildDtcJson(dtcs))
        assertEquals(1, json.getInt("version"))
        assertTrue(json.has("timestamp"))
        assertTrue(json.getString("app").contains("openRS_"))
        assertEquals(1, json.getInt("totalCodes"))
    }

    @Test fun `dtc json codes array has correct fields`() {
        val dtcs = listOf(testDtc(module = "PCM", code = "P0300", status = DtcStatus.ACTIVE))
        val json = JSONObject(DriveExportBuilder.buildDtcJson(dtcs))
        val code = json.getJSONArray("codes").getJSONObject(0)
        assertEquals("PCM", code.getString("module"))
        assertEquals("P0300", code.getString("code"))
        assertEquals("ACTIVE", code.getString("status"))
        assertTrue(code.has("severity"))
    }

    @Test fun `dtc json includes freeze frame when present`() {
        val dtc = byteArrayOf(3, 0, 0)
        val reply = byteArrayOf(0x59, 4) + dtc + byteArrayOf(8, 1, 1, 0xF4.toByte(), 5, 0x7C)
        val ff = requireNotNull(FreezeFrameParser.parseRecord(dtc, 1, reply))
        val dtcs = listOf(testDtc(freezeFrame = ff))
        val json = JSONObject(DriveExportBuilder.buildDtcJson(dtcs))
        val code = json.getJSONArray("codes").getJSONObject(0)
        assertTrue(code.has("freezeFrame"))
        val ffJson = code.getJSONObject("freezeFrame")
        assertEquals(1, ffJson.getInt("recordNumber"))
        val entries = ffJson.getJSONArray("entries")
        assertEquals(0, entries.length())
        assertEquals(1, ffJson.getInt("identifierCount"))
        assertEquals(3, ffJson.getInt("dataLength"))
        assertEquals(setOf("recordNumber", "identifierCount", "dataLength", "entries"), ffJson.keys().asSequence().toSet())
    }

    @Test fun `dtc json omits freeze frame when absent`() {
        val dtcs = listOf(testDtc(freezeFrame = null))
        val json = JSONObject(DriveExportBuilder.buildDtcJson(dtcs))
        val code = json.getJSONArray("codes").getJSONObject(0)
        assertFalse(code.has("freezeFrame"))
    }

    @Test fun `dtc json multiple codes`() {
        val dtcs = listOf(
            testDtc(module = "PCM", code = "P0300"),
            testDtc(module = "BCM", code = "B1234"),
            testDtc(module = "ABS", code = "C0035")
        )
        val json = JSONObject(DriveExportBuilder.buildDtcJson(dtcs))
        assertEquals(3, json.getInt("totalCodes"))
        assertEquals(3, json.getJSONArray("codes").length())
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Profile JSON tests
    // ═══════════════════════════════════════════════════════════════════════

    @Test fun `profile json has version 2`() {
        val json = JSONObject(DriveExportBuilder.buildProfileJson(testDrive(), listOf(testPoint())))
        assertEquals(2, json.getInt("version"))
    }

    @Test fun `profile json contains drive summary`() {
        val drive = testDrive(distanceKm = 42.5, maxSpeedKph = 180.0, aggressionScore = 65)   // an old row's stored score
        val json = JSONObject(DriveExportBuilder.buildProfileJson(drive, listOf(testPoint())))
        val driveObj = json.getJSONObject("drive")
        assertEquals(42.5, driveObj.getDouble("distanceKm"), 0.01)
        assertEquals(180.0, driveObj.getDouble("maxSpeedKph"), 0.01)
        assertFalse("the removed score is not exported, even from a row that stored one (#790)", driveObj.has("aggressionScore"))
    }

    @Test fun `profile json contains thermal progression`() {
        val drive = testDrive(startOilTempC = 45.0, peakOilTempC = 115.0, endOilTempC = 105.0)
        val json = JSONObject(DriveExportBuilder.buildProfileJson(drive, listOf(testPoint())))
        val thermal = json.getJSONObject("thermalProgression")
        val oil = thermal.getJSONObject("oil")
        assertEquals(45.0, oil.getDouble("startC"), 0.01)
        assertEquals(115.0, oil.getDouble("peakC"), 0.01)
        assertEquals(105.0, oil.getDouble("endC"), 0.01)
    }

    @Test fun `profile json builds peak events`() {
        val points = listOf(
            testPoint(rpm = 3000, boostPsi = 10.0, lateralG = 0.3, speedKph = 80.0),
            testPoint(rpm = 6500, boostPsi = 21.0, lateralG = 1.1, speedKph = 180.0, timestamp = 1700000001000L)
        )
        val json = JSONObject(DriveExportBuilder.buildProfileJson(testDrive(), points))
        val peaks = json.getJSONArray("peaks")
        assertTrue(peaks.length() > 0)
        // Verify peaks contain the maximum values
        val peakTypes = (0 until peaks.length()).map { peaks.getJSONObject(it).getString("type") }
        assertTrue(peakTypes.contains("RPM"))
        assertTrue(peakTypes.contains("BOOST"))
    }

    @Test fun `profile json builds mode timeline`() {
        val points = listOf(
            testPoint(driveMode = "Normal", timestamp = 1700000000000L),
            testPoint(driveMode = "Normal", timestamp = 1700000001000L),
            testPoint(driveMode = "Sport", timestamp = 1700000002000L),
            testPoint(driveMode = "Sport", timestamp = 1700000003000L)
        )
        val drive = testDrive(startTime = 1700000000000L, endTime = 1700000003000L)
        val json = JSONObject(DriveExportBuilder.buildProfileJson(drive, points))
        val timeline = json.getJSONArray("modeTimeline")
        assertEquals(2, timeline.length())
        assertEquals("Normal", timeline.getJSONObject(0).getString("mode"))
        assertEquals("Sport", timeline.getJSONObject(1).getString("mode"))
    }

    @Test fun `profile json mode timeline handles single mode`() {
        val points = listOf(
            testPoint(driveMode = "Track", timestamp = 1700000000000L),
            testPoint(driveMode = "Track", timestamp = 1700000001000L)
        )
        val json = JSONObject(DriveExportBuilder.buildProfileJson(testDrive(), points))
        val timeline = json.getJSONArray("modeTimeline")
        assertEquals(1, timeline.length())
        assertEquals("Track", timeline.getJSONObject(0).getString("mode"))
    }

    @Test fun `profile json empty points produces empty arrays`() {
        val json = JSONObject(DriveExportBuilder.buildProfileJson(testDrive(), emptyList()))
        assertEquals(0, json.getJSONArray("peaks").length())
        assertEquals(0, json.getJSONArray("modeTimeline").length())
    }

    @Test fun `profile json peak events skip zero values`() {
        val points = listOf(
            testPoint(rpm = 0, boostPsi = 0.0, lateralG = 0.0, speedKph = 0.0)
        )
        val json = JSONObject(DriveExportBuilder.buildProfileJson(testDrive(), points))
        assertEquals(0, json.getJSONArray("peaks").length())
    }

    @Test fun `profile json peak events include GPS coords`() {
        val points = listOf(
            testPoint(lat = 52.52, lng = 13.405, rpm = 6000)
        )
        val json = JSONObject(DriveExportBuilder.buildProfileJson(testDrive(), points))
        val peaks = json.getJSONArray("peaks")
        val rpmPeak = (0 until peaks.length())
            .map { peaks.getJSONObject(it) }
            .first { it.getString("type") == "RPM" }
        assertEquals(52.52, rpmPeak.getDouble("lat"), 0.001)
        assertEquals(13.405, rpmPeak.getDouble("lng"), 0.001)
    }

    // ═══════════════════════════════════════════════════════════════════════
    // RaceChrono CSV tests
    // ═══════════════════════════════════════════════════════════════════════

    @Test fun `racechrono csv has expected columns`() {
        val csv = DriveExportBuilder.buildRaceChronoCsv(listOf(testPoint()))
        val header = csv.lines().first()
        assertTrue(header.contains("Timestamp (s)"))
        assertTrue(header.contains("Speed (m/s)"))
        assertTrue(header.contains("Lateral Acceleration (G)"))
        assertTrue(header.contains("RPM (rpm)"))
        assertTrue(header.contains("Throttle Position (%)"))
    }

    @Test fun `racechrono csv speed is in meters per second`() {
        val pt = testPoint(speedKph = 108.0) // 108 kph = 30 m/s
        val csv = DriveExportBuilder.buildRaceChronoCsv(listOf(pt))
        val dataLine = csv.lines().filter { it.isNotBlank() }[1]
        assertTrue(dataLine.contains("30.00"))
    }

    @Test fun `racechrono csv timestamp is relative seconds`() {
        val points = listOf(
            testPoint(timestamp = 1700000000000L),
            testPoint(timestamp = 1700000005000L) // +5s
        )
        val csv = DriveExportBuilder.buildRaceChronoCsv(points)
        val lines = csv.lines().filter { it.isNotBlank() }
        assertTrue(lines[1].startsWith("0.000,"))
        assertTrue(lines[2].startsWith("5.000,"))
    }

    @Test fun `racechrono csv empty points produces header only`() {
        val csv = DriveExportBuilder.buildRaceChronoCsv(emptyList())
        val lines = csv.lines().filter { it.isNotBlank() }
        assertEquals(1, lines.size) // header only
    }

    @Test fun `racechrono csv has no schema version comment`() {
        val csv = DriveExportBuilder.buildRaceChronoCsv(listOf(testPoint()))
        assertFalse(csv.startsWith("#"))
    }

    @Test fun `racechrono csv column count matches data`() {
        val csv = DriveExportBuilder.buildRaceChronoCsv(listOf(testPoint()))
        val lines = csv.lines().filter { it.isNotBlank() }
        val headerCols = lines[0].split(",").size
        val dataCols = lines[1].split(",").size
        assertEquals(headerCols, dataCols)
    }

    // ═══════════════════════════════════════════════════════════════════════
    // TrackAddict CSV tests
    // ═══════════════════════════════════════════════════════════════════════

    @Test fun `trackaddict csv has expected columns`() {
        val csv = DriveExportBuilder.buildTrackAddictCsv(listOf(testPoint()))
        val header = csv.lines().first()
        assertTrue(header.contains("Speed (MPH)"))
        assertTrue(header.contains("Lateral Gs"))
        assertTrue(header.contains("RPM"))
        assertTrue(header.contains("Coolant Temp (F)"))
    }

    @Test fun `trackaddict csv speed is in mph`() {
        val pt = testPoint(speedKph = 160.934) // ~100 mph
        val csv = DriveExportBuilder.buildTrackAddictCsv(listOf(pt))
        val dataLine = csv.lines().filter { it.isNotBlank() }[1]
        assertTrue(dataLine.contains("100.0"))
    }

    @Test fun `trackaddict csv temps are in fahrenheit`() {
        val pt = testPoint(coolantTempC = 100.0) // 100°C = 212°F
        val csv = DriveExportBuilder.buildTrackAddictCsv(listOf(pt))
        val dataLine = csv.lines().filter { it.isNotBlank() }[1]
        assertTrue(dataLine.contains("212.0"))
    }

    @Test fun `trackaddict csv column count matches data`() {
        val csv = DriveExportBuilder.buildTrackAddictCsv(listOf(testPoint()))
        val lines = csv.lines().filter { it.isNotBlank() }
        val headerCols = lines[0].split(",").size
        val dataCols = lines[1].split(",").size
        assertEquals(headerCols, dataCols)
    }

    // ── rc.5: fuel trim drift export ────────────────────────────────────────

    @Test fun `profile json carries fuel trim averages when present`() {
        val drive = testDrive().copy(avgStftPct = 1.5, avgLtftPct = 6.25, trimSamples = 14)
        val ft = JSONObject(DriveExportBuilder.buildProfileJson(drive, listOf(testPoint()))).getJSONObject("fuelTrim")
        assertEquals(1.5, ft.getDouble("avgStftPct"), 1e-9)
        assertEquals(6.25, ft.getDouble("avgLtftPct"), 1e-9)
        assertEquals(14, ft.getInt("samples"))
    }

    @Test fun `profile json omits fuel trim for drives without warm samples`() {
        val json = JSONObject(DriveExportBuilder.buildProfileJson(testDrive(), listOf(testPoint())))
        assertFalse(json.has("fuelTrim"))
    }

    @Test fun `summary prints signed fuel trims`() {
        val drive = testDrive().copy(avgStftPct = -2.0, avgLtftPct = 6.25, trimSamples = 14)
        val text = DriveExportBuilder.buildSummary(drive, listOf(testPoint()))
        assertTrue(text.contains("STFT -2.0%  LTFT +6.3%  (14 warm samples)"))
    }

    @Test fun `tyre export preserves half tenths across all four wheel columns`() {
        val pt = testPoint().copy(tirePressLF = 33.95, tirePressRF = 35.75, tirePressLR = 36.05, tirePressRR = 37.15)
        val r = csvRow(DriveExportBuilder.buildCsv(listOf(pt)), headerLine = 1)
        assertEquals(listOf(33.95, 35.75, 36.05, 37.15),
            listOf("lf", "rf", "lr", "rr").map { r.getValue("tire_press_${it}_psi").toDouble() })
    }

    @Test fun loadedBoostDoesNotImplyAMeasuredDuty() {
        for (duty in listOf(-1.0, 199.21875, 0.0, 94.9981689453125, 95.001220703125)) {
            val points = listOf(testPoint().copy(tipActualKpa = 202.0, boostTargetKpa = 210.0, wgdcPct = duty))
            val sweep = org.json.JSONObject(DriveExportBuilder.buildProfileJson(testDrive(), points)).getJSONObject("boostSweep")
            val summary = DriveExportBuilder.buildSummary(testDrive(), points)
            val csv = csvRow(DriveExportBuilder.buildCsv(points), headerLine = 1).getValue("wgdc_pct")
            assertTrue(sweep.has("maxWgdcPct") && sweep.has("wgdcSaturated"))
            if (duty !in 0.0..100.0) {
                assertTrue(sweep.isNull("avgWgdcAtPeakPct"))
                assertEquals(duty, points.single().wgdcPct, 0.0)
                assertTrue(sweep.isNull("maxWgdcPct") && sweep.isNull("wgdcSaturated"))
                assertTrue(summary.contains("WGDC max unavailable"))
                assertTrue(csv.isEmpty())
            } else {
                assertEquals(duty, sweep.getDouble("maxWgdcPct"), 0.0)
                assertEquals(duty >= 95, sweep.getBoolean("wgdcSaturated"))
                assertEquals(duty, csv.toDouble(), 0.0)
                if (duty == 0.0) assertTrue(summary.contains("WGDC max 0%"))
                if (duty in 94.5..<95.0) assertTrue(summary.contains("WGDC max <95%, <95% at peak"))
                if (duty >= 95) assertTrue(summary.contains("WGDC max 95%, 95% at peak"))
            }
        }
    }
}
