package com.example.blemapper

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.util.Locale
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sqrt

/* ---------- Method parameters ---------- */
object LocParams {
    const val WIN_MS = 3000L        // fingerprint width: 3 board windows of 1 s
    const val MIN_WINDOWS = 5       // a MAC must appear in at least 5 training windows
    const val OWN_RSSI = -45.0      // stronger median RSSI = the user's "own" device
    const val K = 5                 // neighbours in per-point WKNN
    const val EMIT_SCALE = 0.15     // weight of fingerprint similarity vs. motion smoothness
    const val FIELD_M = 20.0        // "surveyed area": up to 20 m from training points
    const val CELL_M = 10.0         // surveyed-area cell size
    const val GAP_FACTOR = 1.6      // a gap longer than 1.6 fingerprints restarts tracking
    const val TOP_OBS = 5           // number of strongest observations used to place a device
    const val MIN_OBS = 3           // minimum observations to judge position and mobility
    const val MOBILE_M = 100.0      // strongest observations spread wider = mobile device
    const val LAG_BINS = 4          // online estimate delay: 4 fingerprints = 12 s
    const val LAG_SEC = LAG_BINS * WIN_MS / 1000
    fun vMax(mode: String?) = if (mode == "vehicle") 20.0 else 3.0   // maximum allowed speed, m/s
}

/* Conversion between latitude/longitude and local metres */
class Proj(val lat0: Double, val lon0: Double) {
    private val kx = 111320.0 * cos(Math.toRadians(lat0))
    private val ky = 110540.0
    fun x(lon: Double) = (lon - lon0) * kx
    fun y(lat: Double) = (lat - lat0) * ky
    fun lon(x: Double) = lon0 + x / kx
    fun lat(y: Double) = lat0 + y / ky
}

/* Error statistics: mean, median, 90th percentile */
class ErrStats(val n: Int, val mean: Double, val median: Double, val p90: Double) {
    override fun toString(): String =
        if (n == 0) "no points"
        else String.format(Locale.US, "mean %.1f m · median %.1f m · P90 %.1f m (%d points)", mean, median, p90, n)

    fun short(): String =
        if (n == 0) "no points"
        else String.format(Locale.US, "median %.0f m · P90 %.0f m (%d)", median, p90, n)

    companion object {
        fun of(values: List<Double>): ErrStats {
            if (values.isEmpty()) return ErrStats(0, 0.0, 0.0, 0.0)
            val s = values.sorted()
            fun q(p: Double): Double {
                val pos = p * (s.size - 1)
                val lo = floor(pos).toInt()
                val hi = minOf(lo + 1, s.size - 1)
                return s[lo] + (pos - lo) * (s[hi] - s[lo])
            }
            return ErrStats(s.size, s.average(), q(0.5), q(0.9))
        }
    }
}

/* GPS track of a session, interpolated by phone time */
class GpsTrack(val t: LongArray, val lat: DoubleArray, val lon: DoubleArray) {
    fun at(time: Long): Pair<Double, Double>? {
        if (t.isEmpty() || time < t[0] || time > t[t.size - 1]) return null
        var lo = 0
        var hi = t.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (t[mid] <= time) lo = mid else hi = mid
        }
        if (t[hi] == t[lo]) return lat[lo] to lon[lo]
        val a = (time - t[lo]).toDouble() / (t[hi] - t[lo])
        return (lat[lo] + a * (lat[hi] - lat[lo])) to (lon[lo] + a * (lon[hi] - lon[lo]))
    }

    fun points() = List(t.size) { TrackPoint(lat[it], lon[it]) }

    companion object {
        fun load(db: SQLiteDatabase, session: Long): GpsTrack {
            val t = ArrayList<Long>()
            val la = ArrayList<Double>()
            val lo = ArrayList<Double>()
            db.rawQuery(
                "SELECT t_phone_ms, lat, lon FROM gps WHERE session_id = ? ORDER BY t_phone_ms",
                arrayOf(session.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    t.add(c.getLong(0))
                    la.add(c.getDouble(1))
                    lo.add(c.getDouble(2))
                }
            }
            return GpsTrack(t.toLongArray(), la.toDoubleArray(), lo.toDoubleArray())
        }
    }
}

fun loadBlacklist(db: SQLiteDatabase): Set<String> {
    val s = HashSet<String>()
    db.rawQuery("SELECT mac FROM blacklist", null).use { c -> while (c.moveToNext()) s.add(c.getString(0)) }
    return s
}

/* Is a device usable for the map: persistent address and not in the own-device list */
fun usableMac(mac: String, type: Int, blacklist: Set<String>): Boolean {
    val c = addrClass(mac, type)
    return (c == "public" || c == "static") && mac !in blacklist
}

/* ---------- Fingerprints: mean RSSI of each MAC over 3 board windows ---------- */
class Bin(val tMid: Long, val rssi: Map<String, Double>)

class Binner {
    private var lastBoard = Long.MIN_VALUE
    private var firstWinT = -1L
    private var curBin = Long.MIN_VALUE
    private val winTimes = ArrayList<Long>()
    private val sums = HashMap<String, DoubleArray>()   // [RSSI sum, count]

    /* mac = null: the line only marks the window time. Returns a completed fingerprint */
    fun add(boardMs: Long, tPhone: Long, mac: String?, rssi: Int): Bin? {
        var done: Bin? = null
        if (boardMs != lastBoard) {                 // a new board window has started
            lastBoard = boardMs
            if (firstWinT < 0) firstWinT = tPhone
            val b = Math.floorDiv(tPhone - firstWinT, LocParams.WIN_MS)
            if (b != curBin) {
                done = flush()
                curBin = b
            }
            winTimes.add(tPhone)
        }
        if (mac != null) {
            val s = sums.getOrPut(mac) { DoubleArray(2) }
            s[0] += rssi.toDouble()
            s[1] += 1.0
        }
        return done
    }

    fun flush(): Bin? {
        if (winTimes.isEmpty()) return null
        val tMid = winTimes.average().toLong() - 500   // a line arrives at the end of its window
        val m = HashMap<String, Double>(sums.size)
        for ((k, v) in sums) m[k] = v[0] / v[1]
        winTimes.clear()
        sums.clear()
        return Bin(tMid, m)
    }
}

class MacStat {
    var windows = 0
    var lastWin = -1L
    val rssi = ArrayList<Int>()
}

fun loadBins(
    db: SQLiteDatabase, session: Long, blacklist: Set<String>,
    stats: HashMap<String, MacStat>? = null
): List<Bin> {
    val binner = Binner()
    val out = ArrayList<Bin>()
    var lastBoard = Long.MIN_VALUE
    var winId = session shl 32          // window id unique across all sessions
    db.rawQuery(
        "SELECT board_ms, t_phone_ms, mac, addr_type, rssi FROM ble WHERE session_id = ? ORDER BY rowid",
        arrayOf(session.toString())
    ).use { c ->
        while (c.moveToNext()) {
            val board = c.getLong(0)
            val tp = c.getLong(1)
            val mac = c.getString(2)
            val type = c.getInt(3)
            val rssi = c.getInt(4)
            if (board != lastBoard) {
                lastBoard = board
                winId++
            }
            val ok = usableMac(mac, type, blacklist)
            if (ok && stats != null) {
                val st = stats.getOrPut(mac) { MacStat() }
                if (st.lastWin != winId) {
                    st.lastWin = winId
                    st.windows++
                }
                st.rssi.add(rssi)
            }
            binner.add(board, tp, if (ok) mac else null, rssi)?.let { out.add(it) }
        }
    }
    binner.flush()?.let { out.add(it) }
    return out
}

/* ---------- Strongest observations of a device: position and mobility ---------- */
class TopObs(val type: Int) {
    var obs = 0
        private set
    var maxRssi = -200
        private set
    private val rssi = IntArray(LocParams.TOP_OBS)
    private val lat = DoubleArray(LocParams.TOP_OBS)
    private val lon = DoubleArray(LocParams.TOP_OBS)
    private var n = 0

    fun add(r: Int, la: Double, lo: Double) {
        obs++
        if (r > maxRssi) maxRssi = r
        if (n < rssi.size) {
            rssi[n] = r
            lat[n] = la
            lon[n] = lo
            n++
            return
        }
        var iMin = 0
        for (i in 1 until n) if (rssi[i] < rssi[iMin]) iMin = i
        if (r > rssi[iMin]) {
            rssi[iMin] = r
            lat[iMin] = la
            lon[iMin] = lo
        }
    }

    /* Weighted centre of the strongest observations (weight = signal power) */
    fun center(): TrackPoint {
        var w = 0.0
        var la = 0.0
        var lo = 0.0
        for (i in 0 until n) {
            val wt = 10.0.pow(rssi[i] / 10.0)
            w += wt
            la += wt * lat[i]
            lo += wt * lon[i]
        }
        return TrackPoint(la / w, lo / w)
    }

    /* Largest distance of the strongest observations from their mean, m */
    fun spread(): Double {
        if (n == 0) return 0.0
        var sLat = 0.0
        var sLon = 0.0
        for (i in 0 until n) {
            sLat += lat[i]
            sLon += lon[i]
        }
        val proj = Proj(sLat / n, sLon / n)
        var mx = 0.0
        for (i in 0 until n) {
            val dx = proj.x(lon[i])
            val dy = proj.y(lat[i])
            mx = maxOf(mx, sqrt(dx * dx + dy * dy))
        }
        return mx
    }

    fun isMobile() = n >= LocParams.MIN_OBS && spread() > LocParams.MOBILE_M
}

/* Strongest observations of all devices in the sessions. tracks: where to put GPS tracks (optional) */
fun collectTopObs(
    db: SQLiteDatabase, sessions: List<Long>, blacklist: Set<String>,
    tracks: MutableList<List<TrackPoint>>? = null
): Map<String, TopObs> {
    val acc = HashMap<String, TopObs>()
    for (s in sessions) {
        val gps = GpsTrack.load(db, s)
        if (gps.t.size < 2) continue
        tracks?.add(gps.points())
        db.rawQuery(
            "SELECT mac, addr_type, rssi, t_phone_ms FROM ble WHERE session_id = ? ORDER BY rowid",
            arrayOf(s.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val mac = c.getString(0)
                val type = c.getInt(1)
                if (!usableMac(mac, type, blacklist)) continue
                val p = gps.at(c.getLong(3) - 500) ?: continue
                acc.getOrPut(mac) { TopObs(type) }.add(c.getInt(2), p.first, p.second)
            }
        }
    }
    return acc
}

/* ---------- Model: database of fingerprints with coordinates ---------- */
class Model(
    val proj: Proj,
    val vocabMacs: List<String>,
    val sets: Array<IntArray>,      // sorted vocabulary device ids in each fingerprint
    val x: DoubleArray,
    val y: DoubleArray,
    val field: Set<Long>,           // cells of the "surveyed area"
    val sessions: List<Long>,
    val mobileExcluded: Int         // number of mobile devices excluded from the vocabulary
) {
    private val vocab: Map<String, Int> = vocabMacs.withIndex().associate { it.value to it.index }
    val size: Int get() = sets.size

    val fieldPoints: List<TrackPoint> by lazy {
        field.map { k ->
            val cx = (k shr 32).toInt()
            val cy = k.toInt()
            TrackPoint(proj.lat((cy + 0.5) * LocParams.CELL_M), proj.lon((cx + 0.5) * LocParams.CELL_M))
        }
    }

    fun toSet(rssi: Map<String, Double>): IntArray = rssi.keys.mapNotNull { vocab[it] }.sorted().toIntArray()
    fun distances(set: IntArray) = DoubleArray(sets.size) { jaccard(set, sets[it]) }
    fun inside(lat: Double, lon: Double) = field.contains(cellKey(proj.x(lon), proj.y(lat)))
    fun point(i: Int) = TrackPoint(proj.lat(y[i]), proj.lon(x[i]))

    fun meters(a: TrackPoint, b: TrackPoint): Double {
        val dx = proj.x(a.lon) - proj.x(b.lon)
        val dy = proj.y(a.lat) - proj.y(b.lat)
        return sqrt(dx * dx + dy * dy)
    }

    companion object {
        fun cellKey(x: Double, y: Double): Long {
            val cx = floor(x / LocParams.CELL_M).toLong()
            val cy = floor(y / LocParams.CELL_M).toLong()
            return (cx shl 32) or (cy and 0xffffffffL)
        }

        /* Jaccard distance: 1 − |A∩B| / |A∪B| */
        fun jaccard(a: IntArray, b: IntArray): Double {
            if (a.isEmpty() && b.isEmpty()) return 1.0
            var i = 0
            var j = 0
            var inter = 0
            while (i < a.size && j < b.size) {
                when {
                    a[i] == b[j] -> {
                        inter++
                        i++
                        j++
                    }
                    a[i] < b[j] -> i++
                    else -> j++
                }
            }
            return 1.0 - inter.toDouble() / (a.size + b.size - inter)
        }
    }
}

object ModelBuilder {
    fun build(context: Context, sessions: List<Long>): Model {
        val db = Db.get(context).readableDatabase
        val blacklist = loadBlacklist(db)
        val stats = HashMap<String, MacStat>()
        val bins = ArrayList<Bin>()
        val lats = ArrayList<Double>()
        val lons = ArrayList<Double>()
        for (s in sessions) {
            val gps = GpsTrack.load(db, s)
            for (b in loadBins(db, s, blacklist, stats)) {
                val p = gps.at(b.tMid) ?: continue
                bins.add(b)
                lats.add(p.first)
                lons.add(p.second)
            }
        }
        require(bins.isNotEmpty()) { "the selected sessions have no BLE data with GPS" }
        val proj = Proj(lats.average(), lons.average())

        // vocabulary: frequently heard devices that are neither "own" (by signal strength) nor mobile
        val candidates = stats.filter { (_, st) ->
            st.windows >= LocParams.MIN_WINDOWS && median(st.rssi) <= LocParams.OWN_RSSI
        }.keys
        val top = collectTopObs(db, sessions, blacklist)
        var mobile = 0
        val vocabMacs = candidates.filter { mac ->
            val mob = top[mac]?.isMobile() == true
            if (mob) mobile++
            !mob
        }.sorted()
        require(vocabMacs.isNotEmpty()) { "no stationary devices with a permanent address found" }
        val vocab = vocabMacs.withIndex().associate { it.value to it.index }

        // all fingerprints, including empty ones: they keep the chain continuous for tracking
        val sets = Array(bins.size) { i -> bins[i].rssi.keys.mapNotNull { vocab[it] }.sorted().toIntArray() }
        val xs = DoubleArray(bins.size) { proj.x(lons[it]) }
        val ys = DoubleArray(bins.size) { proj.y(lats[it]) }

        // "surveyed area": cells whose centre is within FIELD_M of a training point
        val field = HashSet<Long>()
        val r = LocParams.FIELD_M
        val c = LocParams.CELL_M
        for (i in xs.indices) {
            val x = xs[i]
            val y = ys[i]
            for (cx in floor((x - r) / c).toLong()..floor((x + r) / c).toLong()) {
                for (cy in floor((y - r) / c).toLong()..floor((y + r) / c).toLong()) {
                    val dx = (cx + 0.5) * c - x
                    val dy = (cy + 0.5) * c - y
                    if (dx * dx + dy * dy <= r * r) field.add((cx shl 32) or (cy and 0xffffffffL))
                }
            }
        }
        return Model(proj, vocabMacs, sets, xs, ys, field, sessions.sorted(), mobile)
    }

    private fun median(v: List<Int>): Double {
        val s = v.sorted()
        val n = s.size
        return if (n % 2 == 1) s[n / 2].toDouble() else (s[n / 2 - 1] + s[n / 2]) / 2.0
    }
}

/* ---------- Tracking: WKNN distances + speed limit (Viterbi) ---------- */
class Localizer(private val model: Model, vMax: Double, private val lagBins: Int = LocParams.LAG_BINS) {
    private val m = model.size
    private val lim = vMax * LocParams.WIN_MS / 1000.0 + 5.0
    private val gapSec = LocParams.GAP_FACTOR * LocParams.WIN_MS / 1000.0
    private val nbr: Array<IntArray>
    private val nbrCost: Array<DoubleArray>
    private var cost: DoubleArray? = null
    private val history = ArrayDeque<IntArray>()   // back-pointers of the last lagBins steps
    private var steps = 0

    init {
        // neighbours of each training point within lim (grid-based, to avoid checking all pairs)
        fun key(cx: Long, cy: Long) = (cx shl 32) or (cy and 0xffffffffL)
        val grid = HashMap<Long, MutableList<Int>>()
        for (i in 0 until m) {
            grid.getOrPut(key(floor(model.x[i] / lim).toLong(), floor(model.y[i] / lim).toLong())) { ArrayList() }.add(i)
        }
        val nb = arrayOfNulls<IntArray>(m)
        val nc = arrayOfNulls<DoubleArray>(m)
        for (j in 0 until m) {
            val cx = floor(model.x[j] / lim).toLong()
            val cy = floor(model.y[j] / lim).toLong()
            val ids = ArrayList<Int>()
            for (dx in -1L..1L) for (dy in -1L..1L) {
                val list = grid[key(cx + dx, cy + dy)] ?: continue
                for (i in list) {
                    val ddx = model.x[i] - model.x[j]
                    val ddy = model.y[i] - model.y[j]
                    if (sqrt(ddx * ddx + ddy * ddy) <= lim) ids.add(i)
                }
            }
            ids.sort()                                   // on equal cost, prefer the smaller id
            nb[j] = ids.toIntArray()
            nc[j] = DoubleArray(ids.size) { k ->
                val ddx = model.x[ids[k]] - model.x[j]
                val ddy = model.y[ids[k]] - model.y[j]
                (sqrt(ddx * ddx + ddy * ddy) / lim).pow(2)
            }
        }
        nbr = Array(m) { nb[it]!! }
        nbrCost = Array(m) { nc[it]!! }
    }

    fun reset() {
        cost = null
        history.clear()
        steps = 0
    }

    /* One step. Returns [current estimate, estimate for lagBins steps ago or −1] */
    fun step(dist: DoubleArray, dtSec: Double): IntArray {
        val prev = cost
        val next = DoubleArray(m)
        val bp = IntArray(m)
        if (prev == null || dtSec > gapSec) {
            val best = if (prev == null) 0 else argmin(prev)
            for (j in 0 until m) {
                next[j] = dist[j] / LocParams.EMIT_SCALE
                bp[j] = best
            }
        } else {
            transition(prev, dist, next, bp)
        }
        normalize(next)
        cost = next
        steps++
        history.addLast(bp)
        while (history.size > lagBins) history.removeFirst()

        val now = argmin(next)
        var delayed = -1
        if (lagBins > 0 && steps > lagBins) {
            var st = now
            for (k in history.size - 1 downTo 0) st = history[k][st]
            delayed = st
        }
        return intArrayOf(now, delayed)
    }

    /* Whole recording: Viterbi algorithm with backtracking */
    fun smooth(dists: List<DoubleArray>, dts: DoubleArray): IntArray {
        val n = dists.size
        if (n == 0) return IntArray(0)
        val back = arrayOfNulls<IntArray>(n)
        var c = DoubleArray(m) { dists[0][it] / LocParams.EMIT_SCALE }
        normalize(c)
        for (t in 1 until n) {
            val nc = DoubleArray(m)
            val bp = IntArray(m)
            if (dts[t] > gapSec) {
                val best = argmin(c)
                for (j in 0 until m) {
                    nc[j] = dists[t][j] / LocParams.EMIT_SCALE
                    bp[j] = best
                }
            } else {
                transition(c, dists[t], nc, bp)
            }
            normalize(nc)
            back[t] = bp
            c = nc
        }
        val path = IntArray(n)
        path[n - 1] = argmin(c)
        for (t in n - 1 downTo 1) path[t - 1] = back[t]!![path[t]]
        return path
    }

    private fun transition(prev: DoubleArray, dist: DoubleArray, next: DoubleArray, bp: IntArray) {
        for (j in 0 until m) {
            var best = Double.POSITIVE_INFINITY
            var bi = j
            val ids = nbr[j]
            val cs = nbrCost[j]
            for (k in ids.indices) {
                val v = prev[ids[k]] + cs[k]
                if (v < best) {
                    best = v
                    bi = ids[k]
                }
            }
            next[j] = best + dist[j] / LocParams.EMIT_SCALE
            bp[j] = bi
        }
    }

    private fun normalize(a: DoubleArray) {
        val mn = a.min()
        for (i in a.indices) a[i] -= mn
    }

    private fun argmin(a: DoubleArray): Int {
        var bi = 0
        for (i in 1 until a.size) if (a[i] < a[bi]) bi = i
        return bi
    }
}

/* Per-point WKNN: k nearest fingerprints, weight 1/distance (selection without a full sort) */
fun wknnPoint(model: Model, dist: DoubleArray, k: Int = LocParams.K): TrackPoint {
    val kk = minOf(k, dist.size)
    val bestIdx = IntArray(kk)
    val bestD = DoubleArray(kk) { Double.POSITIVE_INFINITY }
    var filled = 0
    for (i in dist.indices) {
        val d = dist[i]
        if (filled == kk && d >= bestD[kk - 1]) continue
        var pos = if (filled < kk) filled else kk - 1
        while (pos > 0 && bestD[pos - 1] > d) {      // on ties the smaller id comes first
            if (pos < kk) {
                bestD[pos] = bestD[pos - 1]
                bestIdx[pos] = bestIdx[pos - 1]
            }
            pos--
        }
        bestD[pos] = d
        bestIdx[pos] = i
        if (filled < kk) filled++
    }
    var wx = 0.0
    var wy = 0.0
    var ws = 0.0
    for (q in 0 until filled) {
        val w = 1.0 / (bestD[q] + 1e-6)
        wx += w * model.x[bestIdx[q]]
        wy += w * model.y[bestIdx[q]]
        ws += w
    }
    return TrackPoint(model.proj.lat(wy / ws), model.proj.lon(wx / ws))
}

/* ---------- Model validation on a recorded session ---------- */
class ValidationResult(
    val session: Long,
    val truth: List<TrackPoint>,
    val inside: BooleanArray,
    val heard: BooleanArray,
    val est: List<List<TrackPoint>>,     // per method, see Validator.METHOD_NAMES
    val err: List<DoubleArray>,          // NaN = point outside the surveyed area
    val stats: List<ErrStats>,           // over all points inside the surveyed area
    val statsHeard: List<ErrStats>,      // only where model devices are heard
    val baseline: ErrStats,
    val outside: Int,
    val unheard: Int
)

object Validator {
    val METHOD_NAMES = listOf(
        "Online, no delay",
        "Online, ${LocParams.LAG_SEC} s delay",
        "Whole recording",
        "Point-wise WKNN"
    )

    fun run(context: Context, model: Model, session: Long): ValidationResult {
        val db = Db.get(context).readableDatabase
        val mode: String? = db.rawQuery("SELECT mode FROM session WHERE id = ?", arrayOf(session.toString()))
            .use { c -> if (c.moveToFirst()) c.getString(0) else null }
        val blacklist = loadBlacklist(db)
        val gps = GpsTrack.load(db, session)

        val truth = ArrayList<TrackPoint>()
        val dists = ArrayList<DoubleArray>()
        val times = ArrayList<Long>()
        val heardList = ArrayList<Boolean>()
        for (b in loadBins(db, session, blacklist)) {
            val p = gps.at(b.tMid) ?: continue
            val set = model.toSet(b.rssi)
            truth.add(TrackPoint(p.first, p.second))
            dists.add(model.distances(set))
            times.add(b.tMid)
            heardList.add(set.isNotEmpty())
        }
        require(truth.isNotEmpty()) { "the session has no BLE data with GPS" }

        val n = truth.size
        val dts = DoubleArray(n) { if (it == 0) 0.0 else (times[it] - times[it - 1]) / 1000.0 }
        val loc = Localizer(model, LocParams.vMax(mode))
        val online = IntArray(n)
        val delayed = IntArray(n) { -1 }
        for (t in 0 until n) {
            val r = loc.step(dists[t], dts[t])
            online[t] = r[0]
            if (r[1] >= 0) delayed[t - LocParams.LAG_BINS] = r[1]
        }
        val smooth = loc.smooth(dists, dts)
        for (t in 0 until n) if (delayed[t] < 0) delayed[t] = smooth[t]   // end of recording, same as on stop

        val ests = listOf(
            online.map { model.point(it) },
            delayed.map { model.point(it) },
            smooth.map { model.point(it) },
            dists.map { wknnPoint(model, it) }
        )
        val inside = BooleanArray(n) { model.inside(truth[it].lat, truth[it].lon) }
        val heard = BooleanArray(n) { heardList[it] }
        val errs = ests.map { e -> DoubleArray(n) { i -> if (inside[i]) model.meters(e[i], truth[i]) else Double.NaN } }
        val stats = errs.map { e -> ErrStats.of(e.filter { !it.isNaN() }) }
        val statsHeard = errs.map { e -> ErrStats.of((0 until n).filter { inside[it] && heard[it] }.map { e[it] }) }
        val center = TrackPoint(model.proj.lat0, model.proj.lon0)
        val baseline = ErrStats.of((0 until n).filter { inside[it] }.map { model.meters(center, truth[it]) })
        val outside = inside.count { !it }
        val unheard = (0 until n).count { inside[it] && !heard[it] }
        return ValidationResult(session, truth, inside, heard, ests, errs, stats, statsHeard, baseline, outside, unheard)
    }
}

/* ---------- Device map (similar to WiGLE) ---------- */
class DeviceEstimate(
    val mac: String, val cls: String, val lat: Double, val lon: Double,
    val obs: Int, val maxRssi: Int, val spread: Double
) {
    val mobile: Boolean get() = spread > LocParams.MOBILE_M
}

object DeviceMapper {
    class Result(val devices: List<DeviceEstimate>, val tracks: List<List<TrackPoint>>) {
        val stationary: List<DeviceEstimate> get() = devices.filter { !it.mobile }
        val mobileCount: Int get() = devices.count { it.mobile }
    }

    fun build(context: Context): Result {
        val db = Db.get(context).readableDatabase
        val blacklist = loadBlacklist(db)
        val sessions = ArrayList<Long>()
        db.rawQuery("SELECT id FROM session ORDER BY id", null).use { c -> while (c.moveToNext()) sessions.add(c.getLong(0)) }
        val tracks = ArrayList<List<TrackPoint>>()
        val top = collectTopObs(db, sessions, blacklist, tracks)
        val devices = top.filter { it.value.obs >= LocParams.MIN_OBS }.map { (mac, t) ->
            val c = t.center()
            DeviceEstimate(mac, addrClass(mac, t.type), c.lat, c.lon, t.obs, t.maxRssi, t.spread())
        }.sortedByDescending { it.obs }
        return Result(devices, tracks)
    }
}

/* ---------- Storage of the trained model ---------- */
object ModelStore {
    @Volatile var model: Model? = null
        private set

    private const val PREFS = "model"
    private const val KEY = "train_sessions"

    fun savedSessions(ctx: Context): List<Long> =
        (ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "") ?: "")
            .split(',').mapNotNull { it.trim().toLongOrNull() }

    fun train(ctx: Context, sessions: List<Long>): Model {
        val m = ModelBuilder.build(ctx, sessions)
        model = m
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, sessions.joinToString(",")).apply()
        return m
    }

    /* Model in memory; if absent, rebuild it from the saved list of sessions */
    @Synchronized
    fun ensure(ctx: Context): Model? {
        model?.let { return it }
        val s = savedSessions(ctx)
        if (s.isEmpty()) return null
        return runCatching { train(ctx, s) }.getOrNull()
    }

    fun describe(m: Model) =
        "Model trained on sessions ${m.sessions.joinToString(", ")}: ${m.size} fingerprints, " +
                "${m.vocabMacs.size} devices in vocabulary (${m.mobileExcluded} mobile excluded), ${m.field.size} area cells"
}