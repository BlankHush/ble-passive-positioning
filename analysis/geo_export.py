"""Export of tracks and test points to GeoJSON (for viewing on an OpenStreetMap basemap, e.g. in QGIS or uMap)."""
import json
import numpy as np


def point_rows(s, est, gps, cum, B):
    """Attributes of the test points of session s.
       est - rows of estimate.csv (online estimates made by the app),
       gps - GPS track [(t_ms, lat, lon)], cum - distance walked at each GPS fix, m,
       B   - BuildingDensity instance (density.py)."""
    T = [p[0] for p in gps]; rows = []
    for r in est:
        t = int(r['t_phone_ms'])
        rows.append(dict(session=int(s),
                         t_s=round((t - gps[0][0]) / 1000, 1),
                         route_km=round(np.interp(t, T, cum) / 1000, 3),
                         inside=r['inside'] == '1',
                         building_density_pct=round(100 * B.density(
                             float(r['true_lat']), float(r['true_lon'])), 1),
                         err_m=round(float(r['err_m']), 1) if r['err_m'] else None,
                         lat=float(r['true_lat']), lon=float(r['true_lon'])))
    return rows

def to_geojson(sessions, gps, est, rows, path):
    feats = []
    for s in sessions:
        feats.append({"type": "Feature",
                      "properties": {"name": f"GPS (truth), session {s}"},
                      "geometry": {"type": "LineString", "coordinates":
                                   [[lo, la] for _, la, lo in gps[s]]}})
        feats.append({"type": "Feature",
                      "properties": {"name":
                                     f"BLE estimate (12 s delay), session {s}"},
                      "geometry": {"type": "LineString", "coordinates":
                                   [[float(r['est_lon']), float(r['est_lat'])]
                                    for r in est[s]]}})
    for r in rows:
        props = {k: r[k] for k in ('session', 't_s', 'route_km', 'inside',
                                   'building_density_pct', 'err_m')}
        feats.append({"type": "Feature", "properties": props,
                      "geometry": {"type": "Point",
                                   "coordinates": [r['lon'], r['lat']]}})
    json.dump({"type": "FeatureCollection", "features": feats}, open(path, 'w'))
