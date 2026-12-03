"""Python port of the BleMapper positioning algorithm (android/.../Localization.kt):
3 s binary fingerprints, device vocabulary, per-point WKNN and Viterbi tracking.

Usage:
    from blemodel import Data, train, validate
    D = Data('data/csv')         # CSV files exported by the BleMapper app
    m = train(D, [11])           # train on session 11
    r = validate(D, m, 12)       # test on session 12; r['err'][method] -> errors in metres (NaN outside the surveyed area)
Methods: 0 - online without delay, 1 - online with 12 s delay, 2 - whole recording (Viterbi), 3 - per-point WKNN.
"""
import csv, math, os, bisect
from collections import defaultdict
import numpy as np

WIN_MS = 3000
MIN_WINDOWS = 5
OWN_RSSI = -45
K = 5
EMIT_SCALE = 0.15
FIELD_M = 20.0
CELL_M = 10.0
GAP_MS = 1.6 * WIN_MS
TOP_OBS = 5
MIN_OBS = 3
MOBILE_M = 100.0
LAG_BINS = 4
VMAX = {'walk': 3.0, 'vehicle': 20.0}
METHODS = ['Online (no delay)', 'Online (12 s delay)', 'Whole recording (Viterbi)', 'Per-point WKNN']


def usable(mac, addr_type):
    """Persistent address: public, or static random (two most significant bits = 11)."""
    return addr_type == 0 or (int(mac[:2], 16) >> 6) == 3


class Data:
    def __init__(self, folder):
        f = lambda n: os.path.join(folder, n + '.csv')
        self.gps = defaultdict(list)
        for r in csv.DictReader(open(f('gps'))):
            self.gps[int(r['session_id'])].append((int(r['t_phone_ms']), float(r['lat']), float(r['lon'])))
        for s in self.gps: self.gps[s].sort()
        self.ble = defaultdict(list)
        for r in csv.DictReader(open(f('ble'))):
            self.ble[int(r['session_id'])].append((int(r['t_phone_ms']), r['mac'], int(r['addr_type']), int(r['rssi'])))
        for s in self.ble: self.ble[s].sort()
        self.mode = {}
        for r in csv.DictReader(open(f('session'))):
            self.mode[int(r['id'])] = r['mode'] or 'walk'
        self.black = set(r['mac'] for r in csv.DictReader(open(f('blacklist'))))
        g0 = next(iter(self.gps.values()))[0]
        self.lat0, self.lon0 = g0[1], g0[2]
        self.kx = 111320 * math.cos(math.radians(self.lat0)); self.ky = 110540.0

    def xy(self, lat, lon):
        return ((lon - self.lon0) * self.kx, (lat - self.lat0) * self.ky)

    def latlon(self, x, y):
        return (self.lat0 + y / self.ky, self.lon0 + x / self.kx)

    def pos_at(self, s, t):
        """GPS position (x, y) at time t (linear interpolation); None if too far from GPS fixes."""
        g = self.gps[s]; T = [p[0] for p in g]
        i = bisect.bisect_left(T, t)
        if i == 0 or i >= len(g):
            j = 0 if i == 0 else len(g) - 1
            return self.xy(g[j][1], g[j][2]) if abs(g[j][0] - t) < 2000 else None
        a, b = g[i - 1], g[i]
        if b[0] - a[0] > 5000: return None
        w = (t - a[0]) / (b[0] - a[0])
        return self.xy(a[1] + w * (b[1] - a[1]), a[2] + w * (b[2] - a[2]))

    def bins(self, s):
        """Fingerprints of a session: list of (window end time, set of MACs, GPS position at window centre, {mac: rssi})."""
        rows = [r for r in self.ble[s] if usable(r[1], r[2]) and r[1] not in self.black]
        if not rows: return []
        t0 = self.ble[s][0][0]
        B = defaultdict(lambda: defaultdict(list))
        for t, mac, _, rssi in rows:
            B[(t - t0) // WIN_MS][mac].append(rssi)
        out = []
        for b in sorted(B):
            tc = t0 + b * WIN_MS + WIN_MS // 2
            p = self.pos_at(s, tc)
            if p is None: continue
            out.append((t0 + (b + 1) * WIN_MS, set(B[b]), p, {m: float(np.mean(v)) for m, v in B[b].items()}))
        return out


class Model:
    pass


def train(D, sessions):
    m = Model(); m.sessions = list(sessions)
    fps = []
    for s in sessions: fps += D.bins(s)
    count = defaultdict(int); rss = defaultdict(list); obs = defaultdict(list)
    # board windows (1 s) and RSSI are counted from BLE lines; observations for the mobile-device filter likewise
    for s in sessions:
        for t, mac, at, rssi in D.ble[s]:
            if usable(mac, at) and mac not in D.black:
                count[mac] += 1; rss[mac].append(rssi); obs[mac].append((rssi, s, t))
    vocab = []; mobile = 0
    for mac, c in count.items():
        if c < MIN_WINDOWS or np.median(rss[mac]) > OWN_RSSI: continue
        top = []
        for rssi, s_, t in sorted(obs[mac], key=lambda o: -o[0]):
            p = D.pos_at(s_, t)
            if p is not None: top.append((rssi, p))
            if len(top) == TOP_OBS: break
        if len(top) >= MIN_OBS:
            P = np.array([o[1] for o in top]); w = np.array([10 ** (o[0] / 10) for o in top])
            cen = (P * w[:, None]).sum(0) / w.sum()
            if np.max(np.hypot(*(P - cen).T)) > MOBILE_M:
                mobile += 1; continue
        vocab.append(mac)
    m.vocab = {mac: i for i, mac in enumerate(sorted(vocab))}; m.mobile_excluded = mobile
    m.P = np.array([f[2] for f in fps]); m.X = _matrix(m, [f[1] for f in fps])
    m.field = set()
    r = int(FIELD_M // CELL_M) + 1
    for x, y in m.P:
        cx, cy = int(x // CELL_M), int(y // CELL_M)
        for dx in range(-r, r + 1):
            for dy in range(-r, r + 1):
                ccx, ccy = (cx + dx + 0.5) * CELL_M, (cy + dy + 0.5) * CELL_M
                if math.hypot(ccx - x, ccy - y) <= FIELD_M: m.field.add((cx + dx, cy + dy))
    return m


def _matrix(m, sets):
    X = np.zeros((len(sets), len(m.vocab)), dtype=np.float32)
    for i, s in enumerate(sets):
        for mac in s:
            j = m.vocab.get(mac)
            if j is not None: X[i, j] = 1
    return X


def jaccard(Xte, Xtr):
    inter = Xte @ Xtr.T
    union = Xte.sum(1)[:, None] + Xtr.sum(1)[None, :] - inter
    with np.errstate(invalid='ignore', divide='ignore'):
        d = 1 - inter / union
    d[union == 0] = 1.0
    return d


def inside(m, p):
    return (int(p[0] // CELL_M), int(p[1] // CELL_M)) in m.field


def _neighbors(P, L):
    """State pairs (i -> j) within distance L and the transition cost (d/L)^2."""
    cell = {}
    for i, (x, y) in enumerate(P): cell.setdefault((int(x // L), int(y // L)), []).append(i)
    I, J, C = [], [], []
    for (cx, cy), js in cell.items():
        js = np.array(js)
        for dx in (-1, 0, 1):
            for dy in (-1, 0, 1):
                is_ = cell.get((cx + dx, cy + dy))
                if not is_: continue
                is_ = np.array(is_)
                d = np.hypot(P[is_][:, None, 0] - P[js][None, :, 0], P[is_][:, None, 1] - P[js][None, :, 1])
                ii, jj = np.nonzero(d <= L)
                I.append(is_[ii]); J.append(js[jj]); C.append((d[ii, jj] / L) ** 2)
    I = np.concatenate(I); J = np.concatenate(J); C = np.concatenate(C)
    o = np.argsort(J, kind='stable')
    return I[o], J[o], C[o]


def validate(D, m, s, mode=None):
    mode = mode or D.mode.get(s, 'walk')
    L = VMAX[mode] * WIN_MS / 1000 + 5
    fps = D.bins(s)
    T = np.array([f[0] for f in fps]); truth = np.array([f[2] for f in fps])
    Xte = _matrix(m, [f[1] for f in fps])
    Dm = jaccard(Xte, m.X)                                  # n_test x n_train
    empty = Xte.sum(1) == 0
    n = len(fps)
    est = np.full((4, n, 2), np.nan)
    # per-point WKNN
    idx = np.argsort(Dm, axis=1, kind='stable')[:, :K]
    w = 1 / (np.take_along_axis(Dm, idx, 1) + 1e-3)
    est[3] = (m.P[idx] * w[..., None]).sum(1) / w.sum(1)[:, None]
    # Viterbi
    I, J, C = _neighbors(m.P, L)
    starts = np.r_[0, np.flatnonzero(J[1:] != J[:-1]) + 1]
    jstates = J[starts]
    segs = [0]
    for k in range(1, n):
        if T[k] - T[k - 1] > GAP_MS: segs.append(k)
    segs.append(n)
    for a, b in zip(segs[:-1], segs[1:]):
        cost = None; back = []
        for k in range(a, b):
            emit = np.zeros(len(m.P)) if empty[k] else Dm[k] / EMIT_SCALE
            if cost is None:
                cost = emit.copy(); back.append(None)
            else:
                vals = cost[I] + C
                # minimum within each group of J (J is sorted)
                mins = np.minimum.reduceat(vals, starts)
                # argmin within the group: position of the first minimum
                is_min = vals == np.repeat(mins, np.diff(np.r_[starts, len(vals)]))
                pos = np.flatnonzero(is_min)
                grp = np.searchsorted(starts, pos, side='right') - 1
                first = np.r_[True, grp[1:] != grp[:-1]]
                arg = I[pos[first]]
                new = np.full(len(m.P), np.inf); bp = np.full(len(m.P), -1)
                new[jstates] = mins; bp[jstates] = arg
                cost = new + emit; back.append(bp)
            j = int(np.argmin(cost)); est[0, k] = m.P[j]
            # delayed estimate: backtrack LAG_BINS steps
            jj = j; kk = k
            for _ in range(LAG_BINS):
                if kk == a or back[kk - a] is None: break
                jj = back[kk - a][jj]; kk -= 1
            if kk == k - LAG_BINS: est[1, kk] = m.P[jj]
        # the last LAG_BINS steps have no delayed estimate: take them from the full pass
        j = int(np.argmin(cost))
        for k in range(b - 1, a - 1, -1):
            est[2, k] = m.P[j]
            if back[k - a] is not None: j = back[k - a][j]
        for k in range(max(a, b - LAG_BINS), b):
            if np.isnan(est[1, k, 0]): est[1, k] = est[2, k]
    ins = np.array([inside(m, p) for p in truth])
    err = np.hypot(*(est - truth[None]).transpose(2, 0, 1))
    err[:, ~ins] = np.nan
    return dict(T=T, truth=truth, est=est, inside=ins, empty=empty, err=err,
                ndev=Xte.sum(1), raw_dev=np.array([len(f[1]) for f in fps]))


def stats(e):
    e = e[~np.isnan(e)]
    if len(e) == 0: return dict(n=0, mean=np.nan, med=np.nan, p90=np.nan)
    return dict(n=len(e), mean=float(e.mean()), med=float(np.median(e)), p90=float(np.percentile(e, 90)))
