"""Train the model on some sessions and evaluate it on another one.

Example:
    python evaluate.py path/to/csv --train 11 --test 12
    python evaluate.py path/to/csv --train 2 3 5 7 --test 9 --geojson out.geojson

The CSV folder is the export of the BleMapper app (session.csv, gps.csv, ble.csv, blacklist.csv).
Prints the median, 90th percentile and mean error (metres) of each method over the test points
that lie inside the surveyed area of the model.
"""
import argparse, json
import numpy as np
from blemodel import Data, train, validate, stats, METHODS


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('csv_dir', help='folder with CSV files exported by BleMapper')
    ap.add_argument('--train', type=int, nargs='+', required=True, help='training session ids')
    ap.add_argument('--test', type=int, required=True, help='test session id')
    ap.add_argument('--mode', choices=['walk', 'vehicle'], help='motion mode (default: the mode stored for the test session)')
    ap.add_argument('--geojson', help='optional: write GPS track and delayed online estimates to this GeoJSON file')
    a = ap.parse_args()

    D = Data(a.csv_dir)
    m = train(D, a.train)
    r = validate(D, m, a.test, mode=a.mode)
    print(f'vocabulary: {len(m.vocab)} stationary devices ({m.mobile_excluded} mobile excluded), '
          f'training fingerprints: {len(m.P)}')
    print(f'test fingerprints: {len(r["T"])}, inside surveyed area: {int(r["inside"].sum())}, '
          f'empty: {100 * float(r["empty"][r["inside"]].mean()):.1f} %')
    for k in (3, 0, 1, 2):
        s = stats(r['err'][k])
        print(f'{METHODS[k]:<28} median {s["med"]:6.1f} m   P90 {s["p90"]:7.1f} m   mean {s["mean"]:7.1f} m   (n={s["n"]})')

    if a.geojson:
        to_ll = lambda p: [round(v, 7) for v in reversed(D.latlon(*p))]
        est = [to_ll(p) for p in r['est'][1] if not np.isnan(p[0])]
        feats = [{"type": "Feature", "properties": {"name": f"GPS (truth), session {a.test}"},
                  "geometry": {"type": "LineString", "coordinates": [to_ll(p) for p in r['truth']]}},
                 {"type": "Feature", "properties": {"name": "BLE estimate (12 s delay)"},
                  "geometry": {"type": "LineString", "coordinates": est}}]
        json.dump({"type": "FeatureCollection", "features": feats}, open(a.geojson, 'w'))
        print('written', a.geojson)


if __name__ == '__main__':
    main()
