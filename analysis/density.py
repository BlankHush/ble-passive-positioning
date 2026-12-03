"""Building density from OpenStreetMap data (building polygons from Overpass, as GeoJSON).

density(lat, lon) -> share of a circle of radius R covered by buildings (0..1).
Buildings are rasterised once onto a 2 m grid in local metres, so the computation is fast
and does not need shapely/geopandas.
"""
import json, math
import numpy as np
from matplotlib.path import Path


class BuildingDensity:
    def __init__(self, geojson_path, cell=2.0):
        d = json.load(open(geojson_path))
        polys = [f['geometry']['coordinates'][0] for f in d['features']
                 if f['geometry']['type'] == 'Polygon']
        lats = [p[1] for poly in polys for p in poly]; lons = [p[0] for poly in polys for p in poly]
        self.lat0 = (min(lats) + max(lats)) / 2; self.lon0 = (min(lons) + max(lons)) / 2
        self.kx = 111320 * math.cos(math.radians(self.lat0)); self.ky = 110540
        self.polys_xy = [np.array([self.xy(p[1], p[0]) for p in poly]) for poly in polys]
        allxy = np.vstack(self.polys_xy)
        self.x0, self.y0 = allxy.min(0) - 100; x1, y1 = allxy.max(0) + 100
        self.cell = cell
        nx = int((x1 - self.x0) / cell) + 1; ny = int((y1 - self.y0) / cell) + 1
        self.grid = np.zeros((ny, nx), dtype=bool)
        for P in self.polys_xy:                  # rasterise building outlines
            mn = P.min(0); mx = P.max(0)
            i0 = max(int((mn[0] - self.x0) / cell), 0); i1 = min(int((mx[0] - self.x0) / cell) + 1, nx - 1)
            j0 = max(int((mn[1] - self.y0) / cell), 0); j1 = min(int((mx[1] - self.y0) / cell) + 1, ny - 1)
            xs = self.x0 + (np.arange(i0, i1 + 1) + 0.5) * cell
            ys = self.y0 + (np.arange(j0, j1 + 1) + 0.5) * cell
            XX, YY = np.meshgrid(xs, ys)
            inside = Path(P).contains_points(np.c_[XX.ravel(), YY.ravel()]).reshape(XX.shape)
            self.grid[j0:j1 + 1, i0:i1 + 1] |= inside
        self.n_buildings = len(polys)

    def xy(self, lat, lon):
        return ((lon - self.lon0) * self.kx, (lat - self.lat0) * self.ky)

    def density(self, lat, lon, R=50.0):
        x, y = self.xy(lat, lon)
        c = self.cell; r = int(R / c) + 1
        i = int((x - self.x0) / c); j = int((y - self.y0) / c)
        ny, nx = self.grid.shape
        if i - r < 0 or j - r < 0 or i + r >= nx or j + r >= ny:
            return float('nan')               # point outside the downloaded area
        sub = self.grid[j - r:j + r + 1, i - r:i + r + 1]
        yy, xx = np.mgrid[-r:r + 1, -r:r + 1]
        mask = (xx * xx + yy * yy) * c * c <= R * R
        return float(sub[mask].mean())
