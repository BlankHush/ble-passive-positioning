package com.example.blemapper

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.DatabaseUtils
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.blemapper.ui.theme.BleMapperTheme
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

data class SessionInfo(
    val id: Long, val startMs: Long, val endMs: Long?,
    val mode: String?, val purpose: String?, val note: String?
)

/* Map layers */
data class MapData(
    val track: List<TrackPoint> = emptyList(),
    val trackErr: DoubleArray? = null,                // error at each track point, m (NaN = outside the surveyed area)
    val refTracks: List<List<TrackPoint>> = emptyList(),
    val field: List<TrackPoint> = emptyList(),        // centres of the "surveyed area" cells
    val estTrail: List<TrackPoint> = emptyList(),     // BLE estimates
    val devices: List<DeviceEstimate> = emptyList(),
    val current: TrackPoint? = null,                  // current position by GPS
    val currentAcc: Float = 0f,
    val estimate: TrackPoint? = null,                 // BLE estimate (delayed)
    val estimateTruth: TrackPoint? = null,            // GPS position at the same moment
    val showEnds: Boolean = true
)

private val GREEN = Color(0xFF2E7D32)
private val RED = Color(0xFFC62828)
private val GRAY = Color(0xFF9E9E9E)
private val BLUE = Color(0xFF1565C0)
private val LIGHT_BLUE = Color(0xFF64B5F6)
private val ORANGE = Color(0xFFEF6C00)
private val PURPLE = Color(0xFF6A1B9A)


class MainActivity : ComponentActivity() {

    private var info by mutableStateOf("")
    private var tab by mutableStateOf(0)
    private var fsSource by mutableStateOf(-1)    // full-screen map: 0 record, 1 model, 2 devices

    /* "Record" tab */
    private var viewId by mutableStateOf(-1L)
    private var viewTrack by mutableStateOf<List<TrackPoint>>(emptyList())
    private var viewMeta by mutableStateOf("")
    private var mode by mutableStateOf("walk")
    private var purpose by mutableStateOf("train")
    private var note by mutableStateOf("")

    /* "Model" tab */
    private var sessions by mutableStateOf<List<SessionInfo>>(emptyList())
    private var trainSel by mutableStateOf<Set<Long>>(emptySet())
    private var testSel by mutableStateOf(-1L)
    private var model by mutableStateOf<Model?>(null)
    private var modelMsg by mutableStateOf("")
    private var busy by mutableStateOf(false)
    private var validation by mutableStateOf<ValidationResult?>(null)
    private var colorMethod by mutableStateOf(1)
    private var showEst by mutableStateOf(false)

    /* "Devices" tab */
    private var devResult by mutableStateOf<DeviceMapper.Result?>(null)
    private var devMsg by mutableStateOf("")
    private var showMobile by mutableStateOf(false)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        permissionLauncher.launch(perms.toTypedArray())

        Recorder.blacklistCount.value =
            DatabaseUtils.queryNumEntries(Db.get(this).readableDatabase, "blacklist").toInt()
        loadSessions()
        thread {
            val m = ModelStore.ensure(this)
            runOnUiThread {
                model = m
                modelMsg = if (m != null) ModelStore.describe(m) else "Model not trained"
            }
        }

        enableEdgeToEdge()
        setContent {
            BleMapperTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    MainScreen(Modifier.padding(innerPadding))
                }
            }
        }
    }

    /* ---------- Service control ---------- */
    private fun serviceIntent(action: String) =
        Intent(this, RecorderService::class.java).setAction(action)

    private fun hasLocation(): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            == PackageManager.PERMISSION_GRANTED
        ) return true
        info = "Precise location permission is required"
        permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION))
        return false
    }

    private fun startRecording() {
        if (!hasLocation()) return
        info = ""
        viewId = -1L
        val i = serviceIntent(RecorderService.ACTION_START)
            .putExtra(RecorderService.EXTRA_MODE, mode)
            .putExtra(RecorderService.EXTRA_PURPOSE, purpose)
            .putExtra(RecorderService.EXTRA_NOTE, note.trim())
        ContextCompat.startForegroundService(this, i)
    }

    private fun sendToService(action: String) {
        startService(serviceIntent(action))
    }

    private fun startCalibration() {
        if (!hasLocation()) return
        ContextCompat.startForegroundService(this, serviceIntent(RecorderService.ACTION_CALIBRATE))
    }

    private fun clearBlacklist() {
        Db.get(this).writableDatabase.delete("blacklist", null, null)
        Recorder.blacklistCount.value = 0
        Recorder.calibStatus.value = "own-device list cleared"
    }

    /* ---------- Sessions ---------- */
    private fun loadSessions() {
        val list = ArrayList<SessionInfo>()
        Db.get(this).readableDatabase.rawQuery(
            "SELECT id, start_ms, end_ms, mode, purpose, note FROM session ORDER BY id", null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    SessionInfo(
                        c.getLong(0), c.getLong(1), if (c.isNull(2)) null else c.getLong(2),
                        c.getString(3), c.getString(4), c.getString(5)
                    )
                )
            }
        }
        sessions = list
        if (trainSel.isEmpty()) {
            val saved = ModelStore.savedSessions(this)
            trainSel = saved.ifEmpty { list.filter { it.purpose == "train" }.map { it.id } }.toSet()
        }
    }

    private fun sessionLine(s: SessionInfo): String {
        val df = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault())
        val dur = s.endMs?.let { "${(it - s.startMs) / 60000} min" } ?: "in progress"
        val n = if (s.note.isNullOrBlank()) "" else " · ${s.note}"
        return "#${s.id} · ${df.format(Date(s.startMs))} · $dur · ${Labels.mode(s.mode)} · ${Labels.purpose(s.purpose)}$n"
    }

    private fun sessionMeta(id: Long): String {
        val s = sessions.firstOrNull { it.id == id } ?: return ""
        val parts = mutableListOf(Labels.mode(s.mode), Labels.purpose(s.purpose))
        if (!s.note.isNullOrBlank()) parts += s.note
        return parts.joinToString(" · ")
    }

    private fun stepView(dir: Int) {
        loadSessions()
        val ids = sessions.map { it.id }
        if (ids.isEmpty()) return
        val pos = if (viewId < 0) ids.size else ids.indexOf(viewId).coerceAtLeast(0)
        val np = (pos + dir).coerceIn(0, ids.size)
        if (np == ids.size) {
            viewId = -1L
            viewTrack = emptyList()
            viewMeta = ""
        } else {
            viewId = ids[np]
            viewTrack = GpsTrack.load(Db.get(this).readableDatabase, viewId).points()
            viewMeta = sessionMeta(viewId)
        }
    }

    /* ---------- Model ---------- */
    private fun trainModel() {
        val sel = trainSel.sorted()
        busy = true
        modelMsg = "training…"
        thread {
            val res: Pair<Model?, String> = try {
                val m = ModelStore.train(this, sel)
                m to ModelStore.describe(m)
            } catch (e: Exception) {
                null to "training error: ${e.message}"
            }
            runOnUiThread {
                res.first?.let {
                    model = it
                    validation = null
                }
                modelMsg = res.second
                busy = false
            }
        }
    }

    private fun validate() {
        val m = model ?: return
        val s = testSel
        busy = true
        modelMsg = "testing on session #$s…"
        thread {
            val res: Pair<ValidationResult?, String> = try {
                Validator.run(this, m, s) to ModelStore.describe(m)
            } catch (e: Exception) {
                null to "testing error: ${e.message}"
            }
            runOnUiThread {
                validation = res.first
                modelMsg = res.second
                busy = false
            }
        }
    }

    private fun modelMapData(): MapData {
        val field = model?.fieldPoints ?: emptyList()
        val v = validation ?: return MapData(field = field)
        return MapData(
            track = v.truth,
            trackErr = v.err[colorMethod],
            field = field,
            estTrail = if (showEst) v.est[colorMethod] else emptyList()
        )
    }

    /* ---------- Devices ---------- */
    private fun buildDevices() {
        busy = true
        devMsg = "building…"
        thread {
            val res: Pair<DeviceMapper.Result?, String> = try {
                val r = DeviceMapper.build(this)
                val st = r.stationary
                val pub = st.count { it.cls == "public" }
                r to "Stationary devices: ${st.size} (public $pub, static ${st.size - pub}); " +
                        "mobile excluded: ${r.mobileCount}"
            } catch (e: Exception) {
                null to "error: ${e.message}"
            }
            runOnUiThread {
                res.first?.let { devResult = it }
                devMsg = res.second
                busy = false
            }
        }
    }

    private fun devicesMapData(): MapData {
        val r = devResult ?: return MapData()
        return MapData(refTracks = r.tracks, devices = if (showMobile) r.devices else r.stationary, showEnds = false)
    }

    private fun exportDevices() {
        val r = devResult ?: return
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        devMsg = try {
            openDownloadStream("blemapper_devices_$stamp.csv").bufferedWriter().use { w ->
                w.write("mac,class,lat,lon,observations,max_rssi,spread_m,mobile")
                w.newLine()
                for (d in r.devices) {
                    w.write("${d.mac},${d.cls},${d.lat},${d.lon},${d.obs},${d.maxRssi},${d.spread},${if (d.mobile) 1 else 0}")
                    w.newLine()
                }
            }
            "Device map exported → Downloads/BleMapper"
        } catch (e: Exception) {
            "Export error: ${e.message}"
        }
    }

    /* ---------- CSV export (Downloads/BleMapper) ---------- */
    private fun exportCsv() {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        info = try {
            val counts = listOf("ble", "gps", "session", "blacklist", "estimate", "pause").map { t ->
                t to exportTable(t, "blemapper_${t}_$stamp.csv")
            }
            "Exported: " + counts.joinToString { "${it.first} ${it.second}" } + " → Downloads/BleMapper"
        } catch (e: Exception) {
            "Export error: ${e.message}"
        }
    }

    private fun exportTable(table: String, fileName: String): Int {
        var rows = 0
        openDownloadStream(fileName).bufferedWriter().use { w ->
            Db.get(this).readableDatabase.rawQuery("SELECT * FROM $table", null).use { c ->
                w.write(c.columnNames.joinToString(","))
                w.newLine()
                while (c.moveToNext()) {
                    val vals = (0 until c.columnCount).map { i ->
                        when (c.getType(i)) {
                            Cursor.FIELD_TYPE_NULL -> ""
                            Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i).toString()
                            else -> c.getString(i).replace(",", ";")
                        }
                    }
                    w.write(vals.joinToString(","))
                    w.newLine()
                    rows++
                }
            }
        }
        return rows
    }

    private fun openDownloadStream(fileName: String): OutputStream {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "text/csv")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/BleMapper")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("failed to create the file")
            contentResolver.openOutputStream(uri) ?: throw IOException("failed to open the file")
        } else {
            val dir = getExternalFilesDir(null) ?: throw IOException("no storage access")
            FileOutputStream(File(dir, fileName))
        }
    }

    /* ---------- Screen ---------- */
    @Composable
    private fun MainScreen(modifier: Modifier = Modifier) {
        val usb by Recorder.usbStatus.collectAsState()
        val gps by Recorder.gpsStatus.collectAsState()
        val sid by Recorder.sessionId.collectAsState()
        val last by Recorder.lastSessionId.collectAsState()
        val meta by Recorder.currentMeta.collectAsState()
        val paused by Recorder.paused.collectAsState()
        val bleN by Recorder.bleRows.collectAsState()
        val gpsN by Recorder.gpsRows.collectAsState()
        val dev by Recorder.devicesInWindow.collectAsState()
        val line by Recorder.lastLine.collectAsState()
        val live by Recorder.track.collectAsState()
        val acc by Recorder.currentAcc.collectAsState()
        val calibrating by Recorder.calibrating.collectAsState()
        val calibStatus by Recorder.calibStatus.collectAsState()
        val blCount by Recorder.blacklistCount.collectAsState()
        val liveTest by Recorder.liveTest.collectAsState()
        val est by Recorder.estimate.collectAsState()
        val estTruth by Recorder.estimateTruth.collectAsState()
        val estTrail by Recorder.estTrail.collectAsState()
        val liveInfo by Recorder.liveInfo.collectAsState()

        val recording = sid >= 0
        val showingLive = viewId < 0
        val shown = if (showingLive) live else viewTrack
        val trackTitle = when {
            viewId >= 0 -> "Route: session #$viewId ($viewMeta)"
            recording -> "Route: current session #$sid"
            last >= 0 -> "Route: last session #$last"
            else -> "Route: no data (◀ — earlier sessions)"
        }
        val liveNow = recording && showingLive && liveTest
        val recordMap = MapData(
            track = shown,
            current = if (recording && showingLive) live.lastOrNull() else null,
            currentAcc = acc,
            estimate = if (liveNow) est else null,
            estimateTruth = if (liveNow) estTruth else null,
            estTrail = if (showingLive && liveTest) estTrail else emptyList(),
            field = if (liveNow) (model ?: ModelStore.model)?.fieldPoints ?: emptyList() else emptyList()
        )

        if (fsSource >= 0) {
            BackHandler { fsSource = -1 }
            val data = when (fsSource) {
                0 -> recordMap
                1 -> modelMapData()
                else -> devicesMapData()
            }
            val title = when (fsSource) {
                0 -> trackTitle
                1 -> "Test: session #${validation?.session ?: "—"}"
                else -> "Device map"
            }
            FullscreenMap(data, title, modifier) { fsSource = -1 }
            return
        }

        Column(
            modifier = modifier
                .fillMaxSize()
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("BLE Mapper", style = MaterialTheme.typography.headlineSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Choice("Record", tab == 0, Modifier.weight(1f)) { tab = 0 }
                Choice("Model", tab == 1, Modifier.weight(1f)) {
                    tab = 1
                    loadSessions()
                }
                Choice("Devices", tab == 2, Modifier.weight(1f)) { tab = 2 }
            }

            when (tab) {
                /* ===== Record ===== */
                0 -> {
                    Text("Board: $usb")
                    Text("GPS: $gps")
                    Text(
                        "Session: " + when {
                            recording && paused -> "paused, #$sid ($meta)"
                            recording -> "recording, #$sid ($meta)"
                            last >= 0 -> "finished #$last"
                            else -> "not recording"
                        }
                    )
                    Text("Recorded: $bleN BLE lines, $gpsN GPS points")
                    if (recording && !paused) {
                        Text("Devices in the last window: $dev")
                        Text("Last line:\n$line", style = MaterialTheme.typography.bodySmall)
                    }
                    if (liveTest && liveInfo.isNotEmpty()) {
                        Text("BLE estimate\n$liveInfo", style = MaterialTheme.typography.titleSmall)
                    }

                    if (!recording) {
                        Text("Mode", style = MaterialTheme.typography.titleSmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Choice("Walking", mode == "walk", Modifier.weight(1f)) { mode = "walk" }
                            Choice("Vehicle", mode == "vehicle", Modifier.weight(1f)) { mode = "vehicle" }
                        }
                        Text("Purpose", style = MaterialTheme.typography.titleSmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Choice("Training", purpose == "train", Modifier.weight(1f)) { purpose = "train" }
                            Choice("Testing", purpose == "test", Modifier.weight(1f)) { purpose = "test" }
                            Choice("Other", purpose == "other", Modifier.weight(1f)) { purpose = "other" }
                        }
                        if (purpose == "test") {
                            val m = model
                            Text(
                                if (m != null) "A BLE estimate will be shown during the session. ${ModelStore.describe(m)}"
                                else "Model not trained — train it on the Model tab, otherwise there will be no estimate",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        OutlinedTextField(
                            value = note,
                            onValueChange = { note = it },
                            label = { Text("Where is the board (pocket, hand, by the window…)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Button(
                        onClick = { if (recording) sendToService(RecorderService.ACTION_STOP) else startRecording() },
                        enabled = !calibrating,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (recording) "Stop session" else "Start session")
                    }
                    if (recording) {
                        OutlinedButton(
                            onClick = {
                                sendToService(if (paused) RecorderService.ACTION_RESUME else RecorderService.ACTION_PAUSE)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (paused) "Resume recording" else "Pause (board can be unplugged)")
                        }
                        if (!paused) {
                            Button(
                                onClick = { sendToService(RecorderService.ACTION_RECONNECT) },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Reconnect board")
                            }
                        }
                    }

                    if (!recording) {
                        Text("Own devices in the exclusion list: $blCount", style = MaterialTheme.typography.titleSmall)
                        OutlinedButton(
                            onClick = { startCalibration() },
                            enabled = !calibrating,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (calibrating) "Calibrating…" else "Calibrate own devices (30 s)")
                        }
                        if (calibStatus.isNotEmpty()) {
                            Text(calibStatus, style = MaterialTheme.typography.bodySmall)
                        }
                        if (blCount > 0 && !calibrating) {
                            OutlinedButton(onClick = { clearBlacklist() }, modifier = Modifier.fillMaxWidth()) {
                                Text("Clear own-device list")
                            }
                        }
                    }

                    Text(trackTitle, style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(onClick = { stepView(-1) }, modifier = Modifier.weight(1f)) { Text("◀ earlier") }
                        Button(onClick = { stepView(+1) }, modifier = Modifier.weight(1f)) { Text("later ▶") }
                    }
                    MapView(recordMap, Modifier.fillMaxWidth().height(320.dp))
                    Text(trackSummary(shown), style = MaterialTheme.typography.bodySmall)
                    if (recording && showingLive) {
                        Text(
                            "Blue dot — you now (GPS)" +
                                    if (liveTest) {
                                        "; orange — BLE estimate for ${LocParams.LAG_SEC} s ago, " +
                                                "light blue — where you were at that moment (GPS); pale cells — surveyed area"
                                    } else {
                                        ""
                                    },
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Button(onClick = { fsSource = 0 }, modifier = Modifier.fillMaxWidth()) {
                        Text("Full-screen map")
                    }
                    Button(onClick = { exportCsv() }, modifier = Modifier.fillMaxWidth()) {
                        Text("Export CSV")
                    }
                    if (info.isNotEmpty()) {
                        Text(info, style = MaterialTheme.typography.bodySmall)
                    }
                }

                /* ===== Model ===== */
                1 -> {
                    val mdl = model
                    Text("Model: WKNN + tracking", style = MaterialTheme.typography.titleMedium)
                    Text(modelMsg, style = MaterialTheme.typography.bodySmall)
                    Text("Mark sessions for training and one for testing", style = MaterialTheme.typography.titleSmall)
                    if (sessions.isEmpty()) Text("No sessions yet")
                    for (s in sessions) {
                        Text(sessionLine(s), style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Choice("Training", s.id in trainSel, Modifier.weight(1f)) {
                                trainSel = if (s.id in trainSel) trainSel - s.id else trainSel + s.id
                                if (testSel == s.id) testSel = -1L
                            }
                            Choice("Testing", testSel == s.id, Modifier.weight(1f)) {
                                testSel = if (testSel == s.id) -1L else s.id
                                trainSel = trainSel - s.id
                            }
                        }
                    }
                    Button(
                        onClick = { trainModel() },
                        enabled = !busy && !recording && trainSel.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Train on marked (${trainSel.size})")
                    }
                    val canTest = mdl != null && testSel >= 0 && testSel !in mdl.sessions
                    Button(onClick = { validate() }, enabled = !busy && canTest, modifier = Modifier.fillMaxWidth()) {
                        Text(if (testSel >= 0) "Test on session #$testSel" else "Select a session to test")
                    }
                    if (mdl != null && testSel >= 0 && testSel in mdl.sessions) {
                        Text("This session is part of the training set — retrain without it", style = MaterialTheme.typography.bodySmall)
                    }

                    val v = validation
                    if (v != null) {
                        Text("Test result on session #${v.session}", style = MaterialTheme.typography.titleSmall)
                        for (i in Validator.METHOD_NAMES.indices) {
                            Text(
                                "${Validator.METHOD_NAMES[i]}: ${v.stats[i]}\n" +
                                        "   where model devices are heard: ${v.statsHeard[i].short()}",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Text("Baseline (always the area centre): ${v.baseline}", style = MaterialTheme.typography.bodySmall)
                        Text(
                            "${v.truth.size} fingerprints: ${v.outside} outside the area, ${v.unheard} inside without model devices",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text("Error band for method", style = MaterialTheme.typography.titleSmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Choice("Online", colorMethod == 0, Modifier.weight(1f)) { colorMethod = 0 }
                            Choice("Delayed", colorMethod == 1, Modifier.weight(1f)) { colorMethod = 1 }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Choice("Whole rec.", colorMethod == 2, Modifier.weight(1f)) { colorMethod = 2 }
                            Choice("Point-wise", colorMethod == 3, Modifier.weight(1f)) { colorMethod = 3 }
                        }
                        Choice(if (showEst) "Hide estimates" else "Show estimates", showEst, Modifier.fillMaxWidth()) {
                            showEst = !showEst
                        }
                        Text(
                            "Thin line — GPS track. Band width = 2 × error: the band edge lies at the error distance " +
                                    "from the track (compare with the scale bar). No band — outside the surveyed area; " +
                                    "pale cells — surveyed area; orange dots — estimates",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    MapView(modelMapData(), Modifier.fillMaxWidth().height(320.dp))
                    Button(onClick = { fsSource = 1 }, modifier = Modifier.fillMaxWidth()) {
                        Text("Full-screen map")
                    }
                }

                /* ===== Devices ===== */
                else -> {
                    Text("Device map (WiGLE-like)", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Each device with a permanent address is placed at the weighted centre of its 5 strongest readings. " +
                                "If these readings are spread wider than ${LocParams.MOBILE_M.toInt()} m, the device is considered mobile " +
                                "(it travels with someone) and is left out of the map and the model. RPAs and own devices are ignored.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Button(onClick = { buildDevices() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text("Build from all sessions")
                    }
                    if (devMsg.isNotEmpty()) Text(devMsg, style = MaterialTheme.typography.bodySmall)
                    Choice(
                        if (showMobile) "Hide mobile devices" else "Show mobile (grey)",
                        showMobile, Modifier.fillMaxWidth()
                    ) { showMobile = !showMobile }
                    MapView(devicesMapData(), Modifier.fillMaxWidth().height(320.dp))
                    Text(
                        "Blue — public, purple — static random, grey — mobile; grey lines — travelled routes",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Button(onClick = { fsSource = 2 }, modifier = Modifier.fillMaxWidth()) {
                        Text("Full-screen map")
                    }
                    val r = devResult
                    if (r != null) {
                        Text("Most frequently seen", style = MaterialTheme.typography.titleSmall)
                        for (d in r.stationary.take(10)) {
                            Text(
                                "${d.mac} · ${d.cls} · ${d.obs} readings · max ${d.maxRssi} dBm",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Button(onClick = { exportDevices() }, modifier = Modifier.fillMaxWidth()) {
                            Text("Export device map (CSV)")
                        }
                    }
                }
            }
        }
    }
}

/* Choice button: selected one is filled, others are outlined */
@Composable
private fun Choice(text: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val pad = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
    if (selected) {
        Button(onClick = onClick, modifier = modifier, contentPadding = pad) { Text(text, maxLines = 1) }
    } else {
        OutlinedButton(onClick = onClick, modifier = modifier, contentPadding = pad) { Text(text, maxLines = 1) }
    }
}

/* ---------- Route summary ---------- */
private fun trackSummary(points: List<TrackPoint>): String {
    if (points.size < 2) return "Route points: ${points.size}"
    val lat0 = points[0].lat
    val kx = 111320.0 * cos(Math.toRadians(lat0))
    val ky = 110540.0
    var len = 0.0
    var minX = Double.MAX_VALUE
    var maxX = -Double.MAX_VALUE
    var minY = Double.MAX_VALUE
    var maxY = -Double.MAX_VALUE
    for (i in points.indices) {
        val x = (points[i].lon - points[0].lon) * kx
        val y = (points[i].lat - lat0) * ky
        minX = min(minX, x)
        maxX = maxOf(maxX, x)
        minY = min(minY, y)
        maxY = maxOf(maxY, y)
        if (i > 0) {
            val dx = (points[i].lon - points[i - 1].lon) * kx
            val dy = (points[i].lat - points[i - 1].lat) * ky
            len += sqrt(dx * dx + dy * dy)
        }
    }
    return String.format(
        Locale.US, "Length %.0f m · extent %.0f × %.0f m · %d points · green — start, red — end",
        len, maxX - minX, maxY - minY, points.size
    )
}

private fun niceLength(maxMeters: Double): Double {
    if (maxMeters <= 0.0) return 1.0
    val p = 10.0.pow(floor(log10(maxMeters)))
    return when {
        maxMeters >= 5 * p -> 5 * p
        maxMeters >= 2 * p -> 2 * p
        else -> p
    }
}

private fun lengthLabel(m: Double): String = when {
    m >= 1000.0 -> String.format(Locale.US, "%.0f km", m / 1000.0)
    m >= 1.0 -> String.format(Locale.US, "%.0f m", m)
    else -> String.format(Locale.US, "%.1f m", m)
}

private fun DrawScope.drawPolyline(pts: List<Offset>, color: Color, width: Float) {
    if (pts.size < 2) return
    val path = Path()
    path.moveTo(pts[0].x, pts[0].y)
    for (i in 1 until pts.size) path.lineTo(pts[i].x, pts[i].y)
    drawPath(path, color, style = Stroke(width = width, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

/* ---------- Map with all layers ---------- */
@Composable
private fun MapView(
    data: MapData,
    modifier: Modifier = Modifier,
    zoom: Float = 1f,
    pan: Offset = Offset.Zero,
    follow: Boolean = false
) {
    val lineColor = MaterialTheme.colorScheme.primary
    val bg = MaterialTheme.colorScheme.surfaceVariant
    val textColor = MaterialTheme.colorScheme.onSurfaceVariant
    val fieldColor = lineColor.copy(alpha = 0.13f)
    // opaque light tint so that overlapping band segments do not get darker
    val bandColor = Color(
        red = bg.red + (lineColor.red - bg.red) * 0.35f,
        green = bg.green + (lineColor.green - bg.green) * 0.35f,
        blue = bg.blue + (lineColor.blue - bg.blue) * 0.35f
    )
    val measurer = rememberTextMeasurer()

    Canvas(modifier = modifier.clipToBounds().background(bg)) {
        val all = ArrayList<TrackPoint>()
        all.addAll(data.track)
        data.refTracks.forEach { all.addAll(it) }
        all.addAll(data.field)
        data.devices.forEach { all.add(TrackPoint(it.lat, it.lon)) }
        data.current?.let { all.add(it) }
        data.estimate?.let { all.add(it) }
        if (all.isEmpty()) return@Canvas

        val proj = Proj(all[0].lat, all[0].lon)
        var minX = Double.MAX_VALUE
        var maxX = -Double.MAX_VALUE
        var minY = Double.MAX_VALUE
        var maxY = -Double.MAX_VALUE
        for (p in all) {
            val x = proj.x(p.lon)
            val y = proj.y(p.lat)
            minX = min(minX, x)
            maxX = maxOf(maxX, x)
            minY = min(minY, y)
            maxY = maxOf(maxY, y)
        }
        val spanX = (maxX - minX).coerceAtLeast(10.0)
        val spanY = (maxY - minY).coerceAtLeast(10.0)
        val pad = 24.0
        val w = size.width - 2 * pad
        val h = size.height - 2 * pad
        val scale = min(w / spanX, h / spanY)
        val offX = pad + (w - spanX * scale) / 2
        val offY = pad + (h - spanY * scale) / 2
        val center = Offset(size.width / 2f, size.height / 2f)

        fun base(p: TrackPoint) = Offset(
            (offX + (proj.x(p.lon) - minX) * scale).toFloat(),
            (size.height - (offY + (proj.y(p.lat) - minY) * scale)).toFloat()
        )

        val cur = data.current
        val effPan = if (follow && cur != null) (center - base(cur)) * zoom else pan
        fun pt(p: TrackPoint) = (base(p) - center) * zoom + center + effPan
        val pxPerMeter = scale * zoom

        // surveyed area
        if (data.field.isNotEmpty()) {
            val cell = (LocParams.CELL_M * pxPerMeter).toFloat()
            for (c in data.field) {
                val o = pt(c)
                drawRect(fieldColor, topLeft = Offset(o.x - cell / 2, o.y - cell / 2), size = Size(cell, cell))
            }
        }
        // routes walked (device map)
        for (t in data.refTracks) drawPolyline(t.map { pt(it) }, GRAY, 3f)

        // main track
        if (data.track.size >= 2) {
            val errs = data.trackErr
            if (errs == null) {
                drawPolyline(data.track.map { pt(it) }, lineColor, 5f)
                if (pxPerMeter > 3.0) for (p in data.track) drawCircle(Color.White, radius = 3.5f, center = pt(p))
            } else {
                // error map: band around the GPS track, half-width = error in metres (map scale)
                val pts = data.track.map { pt(it) }
                for (i in 1 until pts.size) {
                    val e0 = errs[i - 1]
                    val e1 = errs[i]
                    if (e0.isNaN() || e1.isNaN()) continue          // outside the surveyed area: no band
                    val wPx = (2.0 * (e0 + e1) / 2.0 * pxPerMeter).toFloat().coerceAtLeast(4f)
                    drawLine(bandColor, pts[i - 1], pts[i], strokeWidth = wPx, cap = StrokeCap.Round)
                }
                drawPolyline(pts, lineColor, 2.5f)
            }
            if (data.showEnds) {
                drawCircle(GREEN, radius = 12f, center = pt(data.track.first()))
                drawCircle(RED, radius = 12f, center = pt(data.track.last()))
            }
        }

        // BLE estimates
        for (e in data.estTrail) drawCircle(ORANGE.copy(alpha = 0.6f), radius = 4f, center = pt(e))

        // devices
        for (d in data.devices) {
            val c = when {
                d.mobile -> GRAY
                d.cls == "public" -> BLUE
                else -> PURPLE
            }
            drawCircle(c, radius = 7f, center = pt(TrackPoint(d.lat, d.lon)))
        }

        // delayed BLE estimate and the GPS position at that moment
        val est = data.estimate
        val estTruth = data.estimateTruth
        if (est != null && estTruth != null) drawLine(ORANGE, pt(estTruth), pt(est), strokeWidth = 3f)
        if (estTruth != null) {
            drawCircle(Color.White, radius = 9f, center = pt(estTruth))
            drawCircle(LIGHT_BLUE, radius = 7f, center = pt(estTruth))
        }
        if (est != null) {
            drawCircle(Color.White, radius = 13f, center = pt(est))
            drawCircle(ORANGE, radius = 10f, center = pt(est))
        }
        // current position by GPS
        if (cur != null) {
            val accPx = (data.currentAcc * pxPerMeter).toFloat()
            if (accPx > 12f) drawCircle(BLUE.copy(alpha = 0.15f), radius = accPx, center = pt(cur))
            drawCircle(Color.White, radius = 13f, center = pt(cur))
            drawCircle(BLUE, radius = 10f, center = pt(cur))
        }

        // scale bar
        val barM = niceLength(size.width * 0.3 / pxPerMeter)
        val barPx = (barM * pxPerMeter).toFloat()
        val x0 = 24f
        val y0 = size.height - 24f
        drawLine(textColor, Offset(x0, y0), Offset(x0 + barPx, y0), strokeWidth = 4f)
        drawLine(textColor, Offset(x0, y0 - 10f), Offset(x0, y0 + 2f), strokeWidth = 4f)
        drawLine(textColor, Offset(x0 + barPx, y0 - 10f), Offset(x0 + barPx, y0 + 2f), strokeWidth = 4f)
        drawText(
            textMeasurer = measurer,
            text = lengthLabel(barM),
            topLeft = Offset(x0, y0 - 52f),
            style = TextStyle(color = textColor, fontSize = 12.sp)
        )
    }
}

/* ---------- Full-screen map: zoom, pan, "follow me" ---------- */
@Composable
private fun FullscreenMap(data: MapData, title: String, modifier: Modifier = Modifier, onClose: () -> Unit) {
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var follow by remember { mutableStateOf(false) }

    Column(
        modifier = modifier.fillMaxSize().padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Button(onClick = onClose) { Text("Close") }
        }
        if (data.current != null) {
            Choice(
                if (follow) "Following you (tap to turn off)" else "Follow me",
                follow, Modifier.fillMaxWidth()
            ) {
                follow = !follow
                if (!follow) pan = Offset.Zero
            }
        }
        Text(
            if (follow) "Two fingers — zoom; the map keeps you centred"
            else "Two fingers — zoom, one — pan, double tap — reset",
            style = MaterialTheme.typography.bodySmall
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .pointerInput(Unit) {
                    detectTransformGestures { centroid, panChange, zoomChange, _ ->
                        val newZoom = (zoom * zoomChange).coerceIn(0.5f, 200f)
                        if (follow) {
                            zoom = newZoom
                        } else {
                            val c = Offset(size.width / 2f, size.height / 2f)
                            val k = newZoom / zoom
                            pan = (centroid - c) - (centroid - c - pan) * k + panChange
                            zoom = newZoom
                        }
                    }
                }
                .pointerInput(Unit) {
                    detectTapGestures(onDoubleTap = {
                        zoom = 1f
                        pan = Offset.Zero
                    })
                }
        ) {
            MapView(data, Modifier.fillMaxSize(), zoom, pan, follow && data.current != null)
        }
    }
}