package com.example.blemapper

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.hardware.usb.UsbManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Locale

/* ---------- SQLite database (version 4: + pauses, + estimate kind) ---------- */
class DbHelper(context: Context) : SQLiteOpenHelper(context, "blemapper.db", null, 4) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE session (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "start_ms INTEGER NOT NULL, " +
                    "end_ms INTEGER, " +
                    "mode TEXT, purpose TEXT, note TEXT)"
        )
        db.execSQL(
            "CREATE TABLE gps (" +
                    "session_id INTEGER NOT NULL, " +
                    "t_phone_ms INTEGER NOT NULL, " +
                    "lat REAL NOT NULL, lon REAL NOT NULL, " +
                    "acc_m REAL, speed_ms REAL)"
        )
        db.execSQL(
            "CREATE TABLE ble (" +
                    "session_id INTEGER NOT NULL, " +
                    "t_phone_ms INTEGER NOT NULL, " +
                    "board_ms INTEGER NOT NULL, " +
                    "mac TEXT NOT NULL, addr_type INTEGER NOT NULL, " +
                    "rssi INTEGER NOT NULL, cnt INTEGER NOT NULL)"
        )
        db.execSQL("CREATE INDEX idx_gps_s_t ON gps(session_id, t_phone_ms)")
        db.execSQL("CREATE INDEX idx_ble_s_t ON ble(session_id, t_phone_ms)")
        createBlacklist(db)
        createEstimate(db)
        createPause(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE session ADD COLUMN mode TEXT")
            db.execSQL("ALTER TABLE session ADD COLUMN purpose TEXT")
            db.execSQL("ALTER TABLE session ADD COLUMN note TEXT")
            createBlacklist(db)
        }
        if (oldVersion < 3) {
            createEstimate(db)
        } else if (oldVersion < 4) {
            db.execSQL("ALTER TABLE estimate ADD COLUMN kind INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 4) createPause(db)
    }

    private fun createBlacklist(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS blacklist (" +
                    "mac TEXT PRIMARY KEY, addr_type INTEGER NOT NULL, " +
                    "rssi INTEGER NOT NULL, added_ms INTEGER NOT NULL)"
        )
    }

    /* kind: 0 = estimate without delay, 1 = delayed by LocParams.LAG_SEC */
    private fun createEstimate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS estimate (" +
                    "session_id INTEGER NOT NULL, t_phone_ms INTEGER NOT NULL, " +
                    "est_lat REAL NOT NULL, est_lon REAL NOT NULL, " +
                    "true_lat REAL, true_lon REAL, inside INTEGER NOT NULL, err_m REAL, " +
                    "kind INTEGER NOT NULL DEFAULT 0)"
        )
    }

    private fun createPause(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS pause (" +
                    "session_id INTEGER NOT NULL, start_ms INTEGER NOT NULL, end_ms INTEGER)"
        )
    }
}

/* One database shared by the service and the UI */
object Db {
    @Volatile private var helper: DbHelper? = null
    fun get(context: Context): DbHelper =
        helper ?: synchronized(this) {
            helper ?: DbHelper(context.applicationContext).also { helper = it }
        }
}

/* Labels for modes and purposes */
object Labels {
    fun mode(m: String?) = when (m) {
        "walk" -> "walking"
        "vehicle" -> "vehicle"
        else -> "no mode"
    }

    fun purpose(p: String?) = when (p) {
        "train" -> "training"
        "test" -> "testing"
        "other" -> "other"
        else -> "no purpose"
    }
}

/* BLE address class: public / static / rpa / nonresolvable / reserved */
fun addrClass(mac: String, addrType: Int): String {
    if (addrType == 0) return "public"
    val first = mac.substring(0, 2).toIntOrNull(16) ?: return "reserved"
    return when (first shr 6) {
        3 -> "static"
        1 -> "rpa"
        0 -> "nonresolvable"
        else -> "reserved"
    }
}

data class TrackPoint(val lat: Double, val lon: Double)

/* Recording state: the service writes, the UI displays */
object Recorder {
    val usbStatus = MutableStateFlow("not connected")
    val gpsStatus = MutableStateFlow("no data")
    val sessionId = MutableStateFlow(-1L)       // -1 = not recording
    val lastSessionId = MutableStateFlow(-1L)
    val currentMeta = MutableStateFlow("")
    val paused = MutableStateFlow(false)
    val bleRows = MutableStateFlow(0)
    val gpsRows = MutableStateFlow(0)
    val devicesInWindow = MutableStateFlow(0)
    val lastLine = MutableStateFlow("—")
    val track = MutableStateFlow<List<TrackPoint>>(emptyList())
    val currentAcc = MutableStateFlow(0f)
    val calibrating = MutableStateFlow(false)
    val calibStatus = MutableStateFlow("")
    val blacklistCount = MutableStateFlow(0)
    /* live test (delayed estimate) */
    val liveTest = MutableStateFlow(false)
    val estimate = MutableStateFlow<TrackPoint?>(null)       // position LAG_SEC ago by BLE
    val estimateTruth = MutableStateFlow<TrackPoint?>(null)  // position LAG_SEC ago by GPS
    val estTrail = MutableStateFlow<List<TrackPoint>>(emptyList())
    val liveInfo = MutableStateFlow("")
}

class RecorderService : Service() {

    companion object {
        const val ACTION_START = "com.example.blemapper.START"
        const val ACTION_STOP = "com.example.blemapper.STOP"
        const val ACTION_RECONNECT = "com.example.blemapper.RECONNECT"
        const val ACTION_CALIBRATE = "com.example.blemapper.CALIBRATE"
        const val ACTION_PAUSE = "com.example.blemapper.PAUSE"
        const val ACTION_RESUME = "com.example.blemapper.RESUME"
        const val EXTRA_MODE = "mode"
        const val EXTRA_PURPOSE = "purpose"
        const val EXTRA_NOTE = "note"
        private const val ACTION_USB_PERMISSION = "com.example.blemapper.USB_PERMISSION"
        private const val CHANNEL_ID = "recorder"
        private const val ALERT_CHANNEL_ID = "alerts"
        private const val NOTIF_ID = 1
        private const val ALERT_NOTIF_ID = 2
        private const val CALIB_MS = 30_000L
        private const val NO_DATA_MS = 5_000L
        private const val REOPEN_MS = 10_000L     // after this much silence the port is reopened
        private const val OWN_RSSI = -60
        private const val OWN_PRESENCE = 0.8
    }

    private class CalibStat(val type: Int) {
        var rssiSum = 0L
        var n = 0
        val windows = HashSet<Long>()
    }

    /* Estimate for one fingerprint during a live test */
    private class LiveEval(val truth: TrackPoint?, val inside: Boolean, val err: Double?)

    private lateinit var db: DbHelper
    private lateinit var usbManager: UsbManager
    private lateinit var locationManager: LocationManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var receiverRegistered = false
    private var inForeground = false

    private var port: UsbSerialPort? = null
    private var ioManager: SerialInputOutputManager? = null
    private val lineBuf = StringBuilder()

    @Volatile private var sessionId = -1L
    @Volatile private var calibrating = false
    @Volatile private var paused = false
    @Volatile private var lastLineMs = 0L
    @Volatile private var noDataAlerted = false
    private var pauseRowId = -1L
    private var boardLost = false
    private var lastAutoTry = 0L
    private var curWindow = -1L
    private var curCount = 0

    /* BLE lines are buffered and written in one transaction per board window */
    private val pendingBle = ArrayList<ContentValues>()

    private val calib = HashMap<String, CalibStat>()
    private val calibWindows = HashSet<Long>()

    /* live test */
    @Volatile private var liveTest = false
    @Volatile private var liveModel: Model? = null
    @Volatile private var liveLoc: Localizer? = null
    private var liveBinner = Binner()
    private var livePrevT = -1L
    private val liveHist = ArrayDeque<Pair<Long, Boolean>>()   // (time, whether model devices are heard)
    private val liveErrNow = ArrayList<Double>()
    private val liveErrLag = ArrayList<Double>()
    @Volatile private var blacklist: Set<String> = emptySet()
    private val gpsBuf = ArrayDeque<DoubleArray>()   // recent GPS points: [time, latitude, longitude]

    override fun onCreate() {
        super.onCreate()
        db = Db.get(this)
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startRecording(
                intent.getStringExtra(EXTRA_MODE),
                intent.getStringExtra(EXTRA_PURPOSE),
                intent.getStringExtra(EXTRA_NOTE)
            )
            ACTION_STOP -> stopRecording()
            ACTION_CALIBRATE -> startCalibration()
            ACTION_PAUSE -> pauseRecording()
            ACTION_RESUME -> resumeRecording()
            ACTION_RECONNECT -> when {
                sessionId >= 0 && !paused -> {
                    disconnectUsb()
                    connectUsb(true)
                }
                !inForeground -> stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        finishSession()
        calibrating = false
        Recorder.calibrating.value = false
        releaseAll()
        super.onDestroy()
    }

    /* ---------- Foreground service ---------- */
    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE
    )

    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("BLE Mapper")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openAppIntent())
            .build()

    private fun canNotify(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun updateNotification(text: String) {
        if (inForeground && canNotify()) NotificationManagerCompat.from(this).notify(NOTIF_ID, buildNotification(text))
    }

    private fun goForeground(text: String): Boolean {
        if (inForeground) return true
        return try {
            val nm = NotificationManagerCompat.from(this)
            nm.createNotificationChannel(
                NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
                    .setName("Session recording").build()
            )
            nm.createNotificationChannel(
                NotificationChannelCompat.Builder(ALERT_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
                    .setName("Board alerts").build()
            )
            val notification = buildNotification(text)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else {
                startForeground(NOTIF_ID, notification)
            }
            inForeground = true
            true
        } catch (e: Exception) {
            Recorder.gpsStatus.value = "failed to start the service: ${e.message}"
            stopSelf()
            false
        }
    }

    /* ---------- Session start and stop ---------- */
    private fun startRecording(mode: String?, purpose: String?, note: String?) {
        if (sessionId >= 0 || calibrating) return
        if (!goForeground("Recording a session")) return

        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BleMapper:recording")
            .apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L)
            }

        val v = ContentValues().apply {
            put("start_ms", System.currentTimeMillis())
            put("mode", mode)
            put("purpose", purpose)
            put("note", note)
        }
        val id = db.writableDatabase.insert("session", null, v)
        Recorder.bleRows.value = 0
        Recorder.gpsRows.value = 0
        Recorder.track.value = emptyList()
        Recorder.currentMeta.value = "${Labels.mode(mode)}, ${Labels.purpose(purpose)}"
        paused = false
        Recorder.paused.value = false
        pauseRowId = -1L

        // live test preparation
        blacklist = loadBlacklist(db.readableDatabase)
        synchronized(gpsBuf) { gpsBuf.clear() }
        synchronized(liveErrNow) {
            liveErrNow.clear()
            liveErrLag.clear()
            liveHist.clear()
        }
        liveBinner = Binner()
        livePrevT = -1L
        liveModel = null
        liveLoc = null
        liveTest = purpose == "test"
        Recorder.liveTest.value = liveTest
        Recorder.estimate.value = null
        Recorder.estimateTruth.value = null
        Recorder.estTrail.value = emptyList()
        Recorder.liveInfo.value = if (liveTest) "loading model…" else ""
        if (liveTest) {
            val vMax = LocParams.vMax(mode)
            Thread {
                val m = ModelStore.ensure(applicationContext)
                if (m == null) {
                    Recorder.liveInfo.value = "model not trained — no BLE estimate (see the Model tab)"
                } else {
                    liveLoc = Localizer(m, vMax)
                    liveModel = m
                    Recorder.liveInfo.value = "model loaded, first estimate in ${LocParams.LAG_SEC + 3} s…"
                }
            }.start()
        }

        sessionId = id
        Recorder.sessionId.value = id
        boardLost = false
        noDataAlerted = false
        lastLineMs = SystemClock.elapsedRealtime()

        startGps()
        registerReceivers()
        connectUsb(true)
        mainHandler.post(watchdog)
    }

    private fun stopRecording() {
        if (sessionId < 0) {
            if (!calibrating && !inForeground) stopSelf()
            return
        }
        finishSession()
        releaseAll()
        stopSelf()
    }

    private fun finishSession() {
        val s = sessionId
        if (s < 0) return
        disconnectUsb()            // stop receiving first, then flush the remaining lines
        flushBle()
        closePause()
        paused = false
        Recorder.paused.value = false
        sessionId = -1L
        liveTest = false
        Recorder.liveTest.value = false
        Recorder.estimate.value = null
        Recorder.estimateTruth.value = null
        val v = ContentValues().apply { put("end_ms", System.currentTimeMillis()) }
        db.writableDatabase.update("session", v, "id = ?", arrayOf(s.toString()))
        Recorder.lastSessionId.value = s
        Recorder.sessionId.value = -1L
        Recorder.currentMeta.value = ""
    }

    private fun releaseAll() {
        mainHandler.removeCallbacksAndMessages(null)
        locationManager.removeUpdates(locationListener)
        disconnectUsb()
        Recorder.usbStatus.value = "not connected"
        if (receiverRegistered) {
            unregisterReceiver(usbReceiver)
            receiverRegistered = false
        }
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        NotificationManagerCompat.from(this).cancel(ALERT_NOTIF_ID)
        if (inForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            inForeground = false
        }
    }

    /* ---------- Pause: the board can be safely unplugged, GPS keeps recording ---------- */
    private fun pauseRecording() {
        if (sessionId < 0 || paused) return
        paused = true
        Recorder.paused.value = true
        disconnectUsb()
        flushBle()
        val v = ContentValues().apply {
            put("session_id", sessionId)
            put("start_ms", System.currentTimeMillis())
        }
        pauseRowId = db.writableDatabase.insert("pause", null, v)
        boardLost = false
        NotificationManagerCompat.from(this).cancel(ALERT_NOTIF_ID)
        Recorder.usbStatus.value = "paused — the board can be unplugged"
        updateNotification("Recording paused")
    }

    private fun resumeRecording() {
        if (sessionId < 0 || !paused) return
        closePause()
        paused = false
        Recorder.paused.value = false
        lastLineMs = SystemClock.elapsedRealtime()
        noDataAlerted = false
        updateNotification("Recording a session")
        connectUsb(true)
    }

    private var connectFailures = 0

    private fun closePause() {
        if (pauseRowId < 0) return
        val v = ContentValues().apply { put("end_ms", System.currentTimeMillis()) }
        db.writableDatabase.update("pause", v, "rowid = ?", arrayOf(pauseRowId.toString()))
        pauseRowId = -1L
    }

    /* ---------- Watchdog: auto-reconnect and silence detection ---------- */
    private val watchdog = object : Runnable {
        override fun run() {
            if (sessionId < 0) return
            if (!paused) {
                val now = SystemClock.elapsedRealtime()
                if (port == null) {
                    if (now - lastAutoTry >= 2000) {
                        lastAutoTry = now
                        connectUsb(false)
                    }
                } else if (now - lastLineMs > REOPEN_MS) {
                    // port is open but no data: close it, the next watchdog tick reopens it
                    disconnectUsb()
                    boardLost = true
                    Recorder.usbStatus.value = "no data for ${REOPEN_MS / 1000} s — reconnecting…"
                } else if (!noDataAlerted && now - lastLineMs > NO_DATA_MS) {
                    noDataAlerted = true
                    Recorder.usbStatus.value = "connected, but no data from the board"
                    alert("No data from the board", "The board has sent nothing for more than 5 seconds")
                }
            }
            mainHandler.postDelayed(this, 1000)
        }
    }

    private fun onDataRestored() {
        if (port != null) Recorder.usbStatus.value = "connected"
        NotificationManagerCompat.from(this).cancel(ALERT_NOTIF_ID)
    }

    private fun handleBoardLost(detail: String) {
        if (port == null) return
        disconnectUsb()
        if (sessionId >= 0 && !paused) {
            boardLost = true
            Recorder.usbStatus.value = "board disconnected — plug the cable in, it will reconnect automatically"
            alert("Board disconnected", "BLE recording is suspended until reconnection ($detail)")
        } else if (calibrating) {
            finishCalibration("board disconnected")
        }
    }

    /* ---------- Alerts ---------- */
    private fun vibrate(pattern: LongArray) {
        val vib: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vib.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } else {
            @Suppress("DEPRECATION")
            vib.vibrate(pattern, -1)
        }
    }

    @SuppressLint("MissingPermission")
    private fun alert(title: String, text: String) {
        vibrate(longArrayOf(0, 600, 300, 600, 300, 600))
        if (!canNotify()) return
        val n = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()
        NotificationManagerCompat.from(this).notify(ALERT_NOTIF_ID, n)
    }

    /* ---------- Own-device calibration ---------- */
    private val calibDone = Runnable { if (calibrating) finishCalibration(null) }
    private val calibTimeout = Runnable { if (calibrating) finishCalibration("no data from the board") }

    private fun startCalibration() {
        if (sessionId >= 0 || calibrating) return
        if (!goForeground("Own-device calibration")) return
        calibrating = true
        Recorder.calibrating.value = true
        synchronized(calib) {
            calib.clear()
            calibWindows.clear()
        }
        Recorder.calibStatus.value = "connecting to the board…"
        registerReceivers()
        mainHandler.postDelayed(calibTimeout, 60_000L)
        connectUsb(true)
    }

    private fun finishCalibration(abortMsg: String?) {
        if (!calibrating) return
        calibrating = false
        Recorder.calibrating.value = false
        mainHandler.removeCallbacks(calibDone)
        mainHandler.removeCallbacks(calibTimeout)

        if (abortMsg != null) {
            Recorder.calibStatus.value = "calibration failed: $abortMsg"
        } else {
            val found = ArrayList<Triple<String, Int, Int>>()
            synchronized(calib) {
                val total = calibWindows.size
                for ((mac, st) in calib) {
                    val cls = addrClass(mac, st.type)
                    if (cls != "public" && cls != "static") continue
                    val mean = (st.rssiSum / st.n).toInt()
                    if (total > 0 && st.windows.size >= OWN_PRESENCE * total && mean >= OWN_RSSI) {
                        found.add(Triple(mac, st.type, mean))
                    }
                }
            }
            val w = db.writableDatabase
            for ((mac, type, rssi) in found) {
                val v = ContentValues().apply {
                    put("mac", mac)
                    put("addr_type", type)
                    put("rssi", rssi)
                    put("added_ms", System.currentTimeMillis())
                }
                w.insertWithOnConflict("blacklist", null, v, SQLiteDatabase.CONFLICT_REPLACE)
            }
            Recorder.blacklistCount.value = DatabaseUtils.queryNumEntries(w, "blacklist").toInt()
            Recorder.calibStatus.value = if (found.isEmpty()) {
                "no own devices with a permanent address found"
            } else {
                "added: " + found.joinToString { "${it.first} (${it.third} dBm)" }
            }
        }
        if (sessionId < 0) {
            releaseAll()
            stopSelf()
        }
    }

    /* ---------- GPS (also recorded during pause) ---------- */
    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val ageMs = (SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000
            val t = System.currentTimeMillis() - ageMs
            Recorder.gpsStatus.value = String.format(
                Locale.US, "%.6f, %.6f  ±%.0f m",
                location.latitude, location.longitude, location.accuracy
            )
            Recorder.currentAcc.value = location.accuracy
            synchronized(gpsBuf) {
                gpsBuf.addLast(doubleArrayOf(t.toDouble(), location.latitude, location.longitude))
                while (gpsBuf.size > 60) gpsBuf.removeFirst()
            }
            val s = sessionId
            if (s < 0) return
            val v = ContentValues().apply {
                put("session_id", s)
                put("t_phone_ms", t)
                put("lat", location.latitude)
                put("lon", location.longitude)
                put("acc_m", location.accuracy)
                put("speed_ms", location.speed)
            }
            db.writableDatabase.insert("gps", null, v)
            Recorder.gpsRows.value += 1
            Recorder.track.value += TrackPoint(location.latitude, location.longitude)
        }

        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {
            Recorder.gpsStatus.value = "GPS is turned off in the phone settings"
        }
    }

    @SuppressLint("MissingPermission")
    private fun startGps() {
        try {
            locationManager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER, 1000L, 0f, locationListener, Looper.getMainLooper()
            )
            Recorder.gpsStatus.value = "waiting for satellites…"
        } catch (e: SecurityException) {
            Recorder.gpsStatus.value = "no location permission (${e.message})"
        }
    }

    /* GPS position at time t (interpolated from recent points) */
    private fun gpsAt(t: Long): TrackPoint? = synchronized(gpsBuf) {
        if (gpsBuf.isEmpty()) return null
        var prev: DoubleArray? = null
        for (p in gpsBuf) {
            if (p[0] >= t) {
                val a = prev ?: return if (p[0] - t <= 2000) TrackPoint(p[1], p[2]) else null
                val k = (t - a[0]) / (p[0] - a[0])
                return TrackPoint(a[1] + k * (p[1] - a[1]), a[2] + k * (p[2] - a[2]))
            }
            prev = p
        }
        val last = gpsBuf.last()
        if (t - last[0] <= 2000) TrackPoint(last[1], last[2]) else null
    }

    /* ---------- Live test ---------- */
    private fun evalAt(m: Model, est: TrackPoint, t: Long): LiveEval {
        val truth = gpsAt(t) ?: return LiveEval(null, false, null)
        val inside = m.inside(truth.lat, truth.lon)
        return LiveEval(truth, inside, if (inside) m.meters(est, truth) else null)
    }

    private fun saveEstimate(session: Long, t: Long, est: TrackPoint, e: LiveEval, kind: Int) {
        val v = ContentValues().apply {
            put("session_id", session)
            put("t_phone_ms", t)
            put("est_lat", est.lat)
            put("est_lon", est.lon)
            e.truth?.let {
                put("true_lat", it.lat)
                put("true_lon", it.lon)
            }
            put("inside", if (e.inside) 1 else 0)
            e.err?.let { put("err_m", it) }
            put("kind", kind)
        }
        db.writableDatabase.insert("estimate", null, v)
    }

    private fun liveStep(session: Long, bin: Bin) {
        val m = liveModel ?: return
        val loc = liveLoc ?: return
        val set = m.toSet(bin.rssi)
        val dt = if (livePrevT < 0) 0.0 else (bin.tMid - livePrevT) / 1000.0
        livePrevT = bin.tMid
        val r = loc.step(m.distances(set), dt)

        val estNow = m.point(r[0])
        val evNow = evalAt(m, estNow, bin.tMid)
        saveEstimate(session, bin.tMid, estNow, evNow, 0)

        val info = synchronized(liveErrNow) {
            liveHist.addLast(bin.tMid to set.isNotEmpty())
            while (liveHist.size > LocParams.LAG_BINS + 1) liveHist.removeFirst()
            evNow.err?.let { liveErrNow.add(it) }

            val lagLine: String
            if (r[1] >= 0 && liveHist.size == LocParams.LAG_BINS + 1) {
                val (tPast, heardPast) = liveHist.first()
                val estLag = m.point(r[1])
                val evLag = evalAt(m, estLag, tPast)
                saveEstimate(session, tPast, estLag, evLag, 1)
                evLag.err?.let { liveErrLag.add(it) }
                Recorder.estimate.value = estLag
                Recorder.estimateTruth.value = evLag.truth
                Recorder.estTrail.value += estLag
                lagLine = when {
                    evLag.truth == null -> "no GPS"
                    !evLag.inside -> "outside the surveyed area"
                    else -> String.format(Locale.US, "error %.0f m", evLag.err ?: 0.0) +
                            if (heardPast) "" else " (no devices heard — motion only)"
                }
            } else {
                lagLine = "collecting data…"
            }
            "${LocParams.LAG_SEC} s ago: $lagLine\n" +
                    "Delayed, total: ${ErrStats.of(liveErrLag).short()}\n" +
                    "No delay, total: ${ErrStats.of(liveErrNow).short()}"
        }
        Recorder.liveInfo.value = info
    }

    /* ---------- USB (board) ---------- */
    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION ->
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                        connectUsb(true)
                    } else {
                        Recorder.usbStatus.value = "USB access denied"
                        if (calibrating) finishCalibration("USB access denied")
                    }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> handleBoardLost("cable detached")
            }
        }
    }

    private fun registerReceivers() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(this, usbReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
    }

    private fun connectUsb(ask: Boolean) {
        if (port != null || paused) return
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        if (drivers.isEmpty()) {
            if (ask) {
                Recorder.usbStatus.value = "board not found — check the cable and adapter"
                if (calibrating) finishCalibration("board not found")
            }
            return
        }
        val driver = drivers[0]
        if (!usbManager.hasPermission(driver.device)) {
            if (ask) {
                val intent = Intent(ACTION_USB_PERMISSION).setPackage(packageName)
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                usbManager.requestPermission(driver.device, PendingIntent.getBroadcast(this, 0, intent, flags))
                Recorder.usbStatus.value = "waiting for USB permission…"
            } else if (boardLost) {
                Recorder.usbStatus.value = "board found but no access — tap Reconnect board"
            }
            return
        }
        val connection = usbManager.openDevice(driver.device)
        if (connection == null) {
            if (ask) Recorder.usbStatus.value = "failed to open the device"
            return
        }
        val p = driver.ports[0]
        try {
            p.open(connection)
            p.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            p.setDTR(false)   // keep control lines idle so the board does not reset
            p.setRTS(false)
            port = p
            lineBuf.setLength(0)
            lastLineMs = SystemClock.elapsedRealtime()
            noDataAlerted = false
            ioManager = SerialInputOutputManager(p, serialListener).also { it.start() }
            connectFailures = 0

            if (boardLost) {
                boardLost = false
                Recorder.usbStatus.value = "connected (restored)"
                NotificationManagerCompat.from(this).cancel(ALERT_NOTIF_ID)
                vibrate(longArrayOf(0, 150))
            } else {
                Recorder.usbStatus.value = "connected"
            }

            if (calibrating) {
                synchronized(calib) {
                    calib.clear()
                    calibWindows.clear()
                }
                Recorder.calibStatus.value = "calibrating for 30 s — keep the board next to you"
                mainHandler.removeCallbacks(calibTimeout)
                mainHandler.postDelayed(calibDone, CALIB_MS)
            }
        } catch (e: Exception) {
            runCatching { p.close() }
            runCatching { connection.close() }
            port = null
            connectFailures++
            Recorder.usbStatus.value = "board did not respond (attempt $connectFailures), retrying in 2 s…"
            if (connectFailures == 3 && sessionId >= 0) {
                alert("Board is not responding", "Unplug and re-plug the board cable (${e.message})")
            }
            if (calibrating && ask) finishCalibration("connection error")
        }
    }

    private fun disconnectUsb() {
        ioManager?.stop()
        ioManager = null
        runCatching { port?.close() }
        port = null
    }

    private val serialListener = object : SerialInputOutputManager.Listener {
        override fun onNewData(data: ByteArray) {
            val now = System.currentTimeMillis()
            lineBuf.append(String(data, Charsets.US_ASCII))
            while (true) {
                val idx = lineBuf.indexOf("\n")
                if (idx < 0) break
                val line = lineBuf.substring(0, idx).trim()
                lineBuf.delete(0, idx + 1)
                handleLine(line, now)
            }
            if (lineBuf.length > 4096) lineBuf.setLength(0)
        }

        override fun onRunError(e: Exception) {
            mainHandler.post { handleBoardLost("link error: ${e.message}") }
        }
    }

    /* Write buffered BLE lines in one transaction (under lock, to keep line order) */
    private fun flushBle() {
        synchronized(pendingBle) {
            if (pendingBle.isEmpty()) return
            val w = db.writableDatabase
            w.beginTransaction()
            try {
                for (v in pendingBle) w.insert("ble", null, v)
                w.setTransactionSuccessful()
            } finally {
                w.endTransaction()
            }
            pendingBle.clear()
        }
    }

    /* Parse a line AGG,<board ms>,<MAC>,<type>,<RSSI>,<packets> */
    private fun handleLine(line: String, tPhone: Long) {
        if (!line.startsWith("AGG,")) return
        val f = line.split(',')
        if (f.size != 6) return
        val boardMs = f[1].toLongOrNull() ?: return
        val mac = f[2]
        if (mac.length != 17) return
        val type = f[3].toIntOrNull() ?: return
        val rssi = f[4].toIntOrNull() ?: return
        val cnt = f[5].toIntOrNull() ?: return

        lastLineMs = SystemClock.elapsedRealtime()
        if (noDataAlerted) {
            noDataAlerted = false
            mainHandler.post { onDataRestored() }
        }

        if (boardMs != curWindow) {           // a new board window has started
            Recorder.devicesInWindow.value = curCount
            curWindow = boardMs
            curCount = 0
            flushBle()                         // lines of the previous window go to the database in one transaction
        }
        curCount++
        Recorder.lastLine.value = line

        if (calibrating) {
            synchronized(calib) {
                calibWindows.add(boardMs)
                val st = calib.getOrPut(mac) { CalibStat(type) }
                st.rssiSum += rssi
                st.n++
                st.windows.add(boardMs)
            }
        }

        val s = sessionId
        if (s < 0 || paused) return
        val v = ContentValues().apply {
            put("session_id", s)
            put("t_phone_ms", tPhone)
            put("board_ms", boardMs)
            put("mac", mac)
            put("addr_type", type)
            put("rssi", rssi)
            put("cnt", cnt)
        }
        synchronized(pendingBle) { pendingBle.add(v) }
        Recorder.bleRows.value += 1

        if (liveTest) {
            val ok = usableMac(mac, type, blacklist)
            liveBinner.add(boardMs, tPhone, if (ok) mac else null, rssi)?.let { liveStep(s, it) }
        }
    }
}