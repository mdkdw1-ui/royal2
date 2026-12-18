import hashlib
import hmac
import json
import math
import os
import threading
import time
from typing import Dict, List, Optional, Tuple

import cv2
import numpy as np
from fastapi import Request, FastAPI, File, Form, UploadFile
from fastapi.responses import HTMLResponse, JSONResponse, Response

cv2.setNumThreads(1)  # measured: 2 threads made matchTemplate slower on this box (60ms -> 132ms/call)

VERSION = "2.11"

app = FastAPI(title="Royal2 Zero-Mistake Vision Server v2")

DATA_DIR = os.path.join(os.path.dirname(__file__), "templates_db")
TOKEN_PATH = os.path.expanduser("~/royal2.token")
try:
    ROYAL_TOKEN = open(TOKEN_PATH).read().strip()
except Exception:
    ROYAL_TOKEN = ""
os.makedirs(DATA_DIR, exist_ok=True)
META_PATH = os.path.join(DATA_DIR, "meta.json")

COLOR_NAMES = {1: "빨강", 2: "노랑", 3: "초록", 4: "파랑", 5: "보라"}
COLOR_BGR = {
    1: (60, 60, 255),
    2: (0, 220, 255),
    3: (60, 220, 60),
    4: (255, 140, 40),
    5: (220, 70, 200),
}

# Cell codes (v2, shared with Kotlin):
# -1 = HOLE (playable-board background / unplayable empty cell)
# -2 = BLOCKED (box / stone / vase / nest and other obstacles, no colour, not movable)
#  0 = SPECIAL (rocket / bomb / TNT / light ball / propeller, no colour).
#      A SPECIAL can be swapped with a movable normal gem for a 5-match:
#      the line is evaluated only where the normal gem lands, never where
#      the SPECIAL lands.
#  1..5 = normal gem (red 1, yellow 2, green 3, blue 4, purple 5)
# movable is a separate flag. A locked normal gem (chain / ice) keeps its
# colour and has movable=False: it cannot be a swap pair, but it can be a
# middle cell of a line.


class ZeroMistakeServerEngine:
    def __init__(self):
        self.lock = threading.Lock()
        self.templates: Dict[int, dict] = {}
        self.pitch_ratio: float = 0.105
        self.prev_gray: Optional[np.ndarray] = None
        self.prev_moves: List[dict] = []
        self.prev_grid_hash: Optional[str] = None
        # Cached coarse template scale: pitch is fixed per phone, so the
        # 7-scale search (28 matchTemplate calls, ~70% of analyze time)
        # only needs to run once. Reused while it still finds the board.
        # v2.6: the cache could be poisoned by a mid-animation frame --
        # a wrong scale (0.76/0.84/1.10) can still pass the >=6 coarse-hit
        # check and then fail downstream (no_gems) or silently miss a
        # move (wrong grid, fewer gems), and the cache never recovered.
        # So the scale is cached only after a grid is built, cleared on
        # any board failure, and re-validated with a full search every
        # 8th analyze call.
        self.best_scale: Optional[float] = None
        self._analyze_count: int = 0
        self._stats_cache: dict = {}
        self.latest_debug_jpg: Optional[bytes] = None
        self.latest_stats: dict = {"status": "waiting"}
        self.load_templates()

    def _prepare_template(self, bgr64: np.ndarray) -> dict:
        gray = cv2.cvtColor(bgr64, cv2.COLOR_BGR2GRAY)
        gx = cv2.Sobel(gray, cv2.CV_32F, 1, 0, ksize=3)
        gy = cv2.Sobel(gray, cv2.CV_32F, 0, 1, ksize=3)
        edge = cv2.magnitude(gx, gy)
        return {"bgr64": bgr64, "gray64": gray, "edge64": edge}

    def load_templates(self):
        with self.lock:
            self.templates.clear()
            if os.path.exists(META_PATH):
                try:
                    with open(META_PATH, "r", encoding="utf-8") as f:
                        meta = json.load(f)
                        _pr = float(meta.get("pitch_ratio", 0.105))
                        if math.isfinite(_pr) and 0.05 <= _pr <= 0.20:
                            self.pitch_ratio = _pr
                except Exception:
                    pass
            for c in range(1, 6):
                p = os.path.join(DATA_DIR, f"gem_{c}.png")
                if os.path.exists(p):
                    img = cv2.imread(p, cv2.IMREAD_COLOR)
                    if img is not None:
                        img64 = cv2.resize(img, (64, 64), interpolation=cv2.INTER_AREA)
                        self.templates[c] = self._prepare_template(img64)

    def save_template(self, color: int, img_bytes: bytes, pitch_ratio: float):
        # Reject out-of-range input before it can poison the template set:
        # color 99 used to fall into the purple mask branch and save a
        # gem_99.png that then polluted matching, and pitch_ratio 0/-1/5
        # was stored verbatim and broke every later grid.
        if color not in (1, 2, 3, 4, 5):
            raise ValueError("color must be 1..5")
        if not (math.isfinite(pitch_ratio) and 0.05 <= pitch_ratio <= 0.20):
            raise ValueError("pitch_ratio out of range")
        if len(img_bytes) > 2_000_000:
            raise ValueError("template image too large")
        arr = np.frombuffer(img_bytes, np.uint8)
        img = cv2.imdecode(arr, cv2.IMREAD_COLOR)
        if img is None:
            raise ValueError("Invalid image")
        img64 = cv2.resize(img, (64, 64), interpolation=cv2.INTER_AREA)
        # Guard: refuse an upload whose centre is not the claimed gem
        # colour (tapped a special, a box or another gem). A bad upload
        # would overwrite a good template and the board would stop being
        # found at all, so the old template is kept instead.
        # NOTE: do NOT re-centre by colour centroid here -- a gem's
        # coloured mass is bottom-heavy (centroid y~36-40, not 32), so
        # shifting by it moves each colour by a different amount and
        # breaks the grid phase (11x9 became 11x10/11x11 with phantom
        # columns and false moves).
        hsv = cv2.cvtColor(img64, cv2.COLOR_BGR2HSV)
        h = hsv[:, :, 0].astype(np.int32)
        sat = hsv[:, :, 1].astype(np.int32)
        val = hsv[:, :, 2].astype(np.int32)
        if color == 1:
            mask = (((h <= 10) | (h >= 170)) & (sat > 90) & (val > 70))
        elif color == 2:
            mask = ((h >= 18) & (h <= 35) & (sat > 90) & (val > 70))
        elif color == 3:
            mask = ((h >= 35) & (h <= 90) & (sat > 80) & (val > 60))
        elif color == 4:
            mask = ((h >= 85) & (h <= 130) & (sat > 90) & (val > 70))
        else:
            mask = ((h >= 130) & (h <= 170) & (sat > 70) & (val > 60))
        if float(mask[20:44, 20:44].mean()) < 0.40:
            raise ValueError("template centre is not the claimed gem colour")
        with self.lock:
            cv2.imwrite(os.path.join(DATA_DIR, f"gem_{color}.png"), img64)
            self.pitch_ratio = pitch_ratio
            with open(META_PATH, "w", encoding="utf-8") as f:
                json.dump({"pitch_ratio": self.pitch_ratio}, f)
            self.templates[color] = self._prepare_template(img64)
            self.best_scale = None
            self.prev_moves = []
            self.prev_grid_hash = None

    def clear_templates(self):
        with self.lock:
            for c in range(1, 6):
                p = os.path.join(DATA_DIR, f"gem_{c}.png")
                if os.path.exists(p):
                    os.remove(p)
            self.templates.clear()
            self.best_scale = None
            self.prev_moves = []
            self.prev_grid_hash = None
            self.prev_gray = None
            self.latest_debug_jpg = None
            self.latest_stats = {"status": "waiting"}

    @staticmethod
    def _pearson_zero_norm(patch: np.ndarray, tpl_norm: np.ndarray, n: int) -> float:
        p = patch.astype(np.float32).ravel()
        mean_p = float(np.mean(p))
        sum_p2 = float(np.dot(p, p))
        var_p = sum_p2 - n * mean_p * mean_p
        if var_p <= 1e-4:
            return 0.0
        dot = float(np.dot(p, tpl_norm))
        return dot / math.sqrt(var_p)

    @staticmethod
    def _norm_vec(arr: np.ndarray) -> np.ndarray:
        v = arr.astype(np.float32).ravel()
        v = v - np.mean(v)
        norm = float(np.linalg.norm(v))
        if norm > 1e-6:
            v /= norm
        return v

    def _nms_peaks(self, heatmap: np.ndarray, thr: float, min_dist: int) -> List[Tuple[int, int, float]]:
        ys, xs = np.where(heatmap >= thr)
        if len(xs) == 0:
            return []
        vals = heatmap[ys, xs]
        order = np.argsort(-vals)
        peaks = []
        suppressed = np.zeros(heatmap.shape, dtype=bool)
        h, w = heatmap.shape
        for idx in order:
            y, x, val = int(ys[idx]), int(xs[idx]), float(vals[idx])
            if suppressed[y, x]:
                continue
            peaks.append((x, y, val))
            y0, y1 = max(0, y - min_dist), min(h, y + min_dist + 1)
            x0, x1 = max(0, x - min_dist), min(w, x + min_dist + 1)
            suppressed[y0:y1, x0:x1] = True
            if len(peaks) >= 120:
                break
        return peaks

    @staticmethod
    def _circular_phase(vals: List[float], pitch: float) -> float:
        if not vals or pitch <= 1e-3:
            return 0.0
        ang = [2.0 * math.pi * (v % pitch) / pitch for v in vals]
        sx = sum(math.cos(a) for a in ang)
        sy = sum(math.sin(a) for a in ang)
        theta = math.atan2(sy, sx)
        if theta < 0:
            theta += 2.0 * math.pi
        return theta * pitch / (2.0 * math.pi)

    @staticmethod
    def _robust_median(values: List[float], fallback: float) -> float:
        if not values:
            return float(fallback)
        med = float(np.median(np.array(values, dtype=np.float64)))
        if len(values) < 3:
            return med
        lo = 0.7 * med
        hi = 1.3 * med
        filtered = [v for v in values if lo <= v <= hi]
        if len(filtered) >= 3:
            return float(np.median(np.array(filtered, dtype=np.float64)))
        return med

    def _refine_phase(self, vals: List[float], pitch: float) -> float:
        if not vals or pitch <= 1e-3:
            return 0.0
        phase = self._circular_phase(vals, pitch)
        for _ in range(2):
            inliers: List[float] = []
            for v in vals:
                k = round((v - phase) / pitch)
                err = abs(v - (phase + k * pitch))
                if err <= pitch * 0.22:
                    inliers.append(v)
            if len(inliers) >= 3:
                phase = self._circular_phase(inliers, pitch)
            else:
                break
        return phase

    @staticmethod
    def _has_existing_match3(grid: np.ndarray) -> bool:
        rows, cols = grid.shape
        for r in range(rows):
            run = 1
            for c in range(1, cols):
                if grid[r, c] > 0 and grid[r, c] == grid[r, c - 1]:
                    run += 1
                    if run >= 3:
                        return True
                else:
                    run = 1
        for c in range(cols):
            run = 1
            for r in range(1, rows):
                if grid[r, c] > 0 and grid[r, c] == grid[r - 1, c]:
                    run += 1
                    if run >= 3:
                        return True
                else:
                    run = 1
        return False

    @staticmethod
    def _five_line(grid: np.ndarray, r: int, c: int) -> List[Tuple[int, int]]:
        color = int(grid[r, c])
        if color <= 0:
            return []
        rows, cols = grid.shape
        cc = c
        while cc > 0 and grid[r, cc - 1] == color:
            cc -= 1
        hline = []
        while cc < cols and grid[r, cc] == color:
            hline.append((r, cc))
            cc += 1
        rr = r
        while rr > 0 and grid[rr - 1, c] == color:
            rr -= 1
        vline = []
        while rr < rows and grid[rr, c] == color:
            vline.append((rr, c))
            rr += 1
        # Both directions can be >=5 (cross); report the longer line so
        # sorting/highlighting reflects the real match length.
        if len(hline) >= 5 and len(hline) >= len(vline):
            return hline
        if len(vline) >= 5:
            return vline
        return []

    @staticmethod
    def _setup_windows(grid: np.ndarray, movable: np.ndarray, r: int, c: int) -> List[dict]:
        """Setup (OOXOO) lines through cell (r, c).

        A setup line is 5 consecutive cells with 4 gems of one colour and
        1 hole, where the hole can be swapped with a perpendicular neighbour
        of that colour to complete five in a row. The hole must be a movable
        normal gem or a SPECIAL; the filling neighbour must be a movable
        normal gem of the line colour. Returns dicts with the colour, the 5
        line cells, the hole cell and the filling neighbour cell.
        """
        rows, cols = grid.shape
        out: List[dict] = []
        for dr, dc in ((0, 1), (1, 0)):
            for k in range(5):
                sr, sc = r - dr * k, c - dc * k
                er, ec = sr + dr * 4, sc + dc * 4
                if sr < 0 or sc < 0 or er >= rows or ec >= cols:
                    continue
                cells = [(sr + dr * i, sc + dc * i) for i in range(5)]
                colors = [int(grid[rr, cc]) for rr, cc in cells]
                color = None
                for v in (1, 2, 3, 4, 5):
                    if colors.count(v) == 4:
                        color = v
                        break
                if color is None:
                    continue
                hole_idx = [i for i, v in enumerate(colors) if v != color]
                if len(hole_idx) != 1:
                    continue
                hr, hc = cells[hole_idx[0]]
                hole_val = colors[hole_idx[0]]
                if hole_val < 0:
                    continue
                if hole_val > 0 and not bool(movable[hr, hc]):
                    continue
                for pr, pc in ((hr - dc, hc + dr), (hr + dc, hc - dr)):
                    if 0 <= pr < rows and 0 <= pc < cols:
                        if int(grid[pr, pc]) == color and bool(movable[pr, pc]):
                            out.append({
                                "color": color,
                                "line": cells,
                                "hole": (hr, hc),
                                "fill": (pr, pc),
                            })
                            break
        return out

    @staticmethod
    def _hsv_color(h: float, s: float, v: float) -> Optional[int]:
        if s < 70 or v < 50:
            return None
        if h < 10 or h >= 170:
            return 1
        if 15 <= h < 35:
            return 2
        if 35 <= h < 85:
            return 3
        if 85 <= h < 135:
            return 4
        if 135 <= h < 155:
            return 5
        return None

    @staticmethod
    def _circular_mean_hue(h_patch: np.ndarray) -> float:
        # OpenCV Hue is circular with period 180 (red wraps 179 -> 0).
        # A plain np.mean() of a red patch mixing H 0..5 and 170..179
        # lands near 40-48 (yellow/green). Average the doubled angle
        # instead: angle = 2*pi*H/180, mean sin/cos, atan2 back to 0..179.
        if h_patch.size == 0:
            return 0.0
        h = h_patch.astype(np.float64).ravel()
        angles = 2.0 * np.pi * h / 180.0
        mean_cos = float(np.mean(np.cos(angles)))
        mean_sin = float(np.mean(np.sin(angles)))
        r_len = math.sqrt(mean_cos * mean_cos + mean_sin * mean_sin)
        if r_len < 1e-6:
            return float(np.mean(h))
        hue = math.atan2(mean_sin, mean_cos) * 180.0 / (2.0 * math.pi)
        if hue < 0:
            hue += 180.0
        return float(hue)

    @staticmethod
    def _circular_hue_std(h_patch: np.ndarray) -> float:
        if h_patch.size == 0:
            return 0.0
        h = h_patch.astype(np.float64).ravel()
        angles = 2.0 * np.pi * h / 180.0
        mean_cos = float(np.mean(np.cos(angles)))
        mean_sin = float(np.mean(np.sin(angles)))
        r_len = math.sqrt(mean_cos * mean_cos + mean_sin * mean_sin)
        if r_len >= 0.999:
            return 0.0
        if r_len <= 1e-6:
            return 90.0
        std_rad = math.sqrt(-2.0 * math.log(max(r_len, 1e-6)))
        return float(std_rad * 180.0 / (2.0 * math.pi))

    def _cell_hsv_stats(self, work_hsv: np.ndarray, cx: float, cy: float, pitch_x: float, pitch_y: float) -> Optional[dict]:
        # Same cell is sampled from classify + grid completion + expansion,
        # so cache stats for this one analyze() call only.
        _key = (int(round(cx)), int(round(cy)), int(round(pitch_x)), int(round(pitch_y)))
        _cached = self._stats_cache.get(_key)
        if _cached is not None:
            return _cached
        work_h, work_w = work_hsv.shape[:2]
        if pitch_x <= 1 or pitch_y <= 1:
            return None
        x0 = int(round(cx - pitch_x / 2.0))
        y0 = int(round(cy - pitch_y / 2.0))
        x1 = int(round(cx + pitch_x / 2.0))
        y1 = int(round(cy + pitch_y / 2.0))
        x0c = max(0, x0)
        y0c = max(0, y0)
        x1c = min(work_w, x1)
        y1c = min(work_h, y1)
        if x1c - x0c < 4 or y1c - y0c < 4:
            return None
        cell = work_hsv[y0c:y1c, x0c:x1c]
        if cell.size == 0:
            return None
        ch, cw = cell.shape[:2]

        def _mean_patch(frac: float):
            w = max(2, int(round(cw * frac)))
            h = max(2, int(round(ch * frac)))
            sx = max(0, (cw - w) // 2)
            sy = max(0, (ch - h) // 2)
            patch = cell[sy:sy + h, sx:sx + w]
            if patch.size == 0:
                return (0.0, 0.0, 0.0), patch
            mean_h = ZeroMistakeServerEngine._circular_mean_hue(patch[:, :, 0])
            mean_s = float(np.mean(patch[:, :, 1].astype(np.float64)))
            mean_v = float(np.mean(patch[:, :, 2].astype(np.float64)))
            return (mean_h, mean_s, mean_v), patch

        (c40_h, c40_s, c40_v), _patch40 = _mean_patch(0.40)
        (c30_h, c30_s, c30_v), patch30 = _mean_patch(0.30)
        hue_std = 0.0
        low_s_frac = 0.0
        high_s_frac = 0.0
        dark_frac = 0.0
        bright_frac = 0.0
        brown_gray_ratio = 0.0
        if patch30.size > 0:
            hue_std = ZeroMistakeServerEngine._circular_hue_std(patch30[:, :, 0])
            s30 = patch30[:, :, 1].astype(np.float64)
            v30 = patch30[:, :, 2].astype(np.float64)
            h30 = patch30[:, :, 0].astype(np.float64)
            total30 = float(s30.size)
            low_s_frac = float(np.mean(s30 < 50)) if total30 else 0.0
            high_s_frac = float(np.mean(s30 > 100)) if total30 else 0.0
            dark_frac = float(np.mean(v30 < 50)) if total30 else 0.0
            bright_frac = float(np.mean(v30 > 200)) if total30 else 0.0
            brown30 = (h30 >= 10) & (h30 <= 25) & (s30 >= 80) & (s30 <= 200) & (v30 >= 50) & (v30 <= 150)
            gray30 = (s30 < 50) & (v30 >= 50) & (v30 <= 200)
            brown_gray_ratio = float(np.mean(brown30 | gray30)) if total30 else 0.0

        # Full-cell ratios used to recognise gimmick / background tiles
        # that a centre-patch HSV colour would misread.
        cell_h = cell[:, :, 0].astype(np.float64)
        cell_s = cell[:, :, 1].astype(np.float64)
        cell_v = cell[:, :, 2].astype(np.float64)
        cell_total = float(cell_h.size) if cell_h.size else 1.0
        # Pink shell (closed shell is pink, open shell shows a blue pearl
        # in the centre): H 140..170, low-mid saturation, bright.
        pink_ratio = float(np.mean((cell_h >= 140) & (cell_h <= 170) & (cell_s >= 40) & (cell_s <= 130) & (cell_v > 150)))
        # Pink tile (flat magenta tile, NOT a purple gem): H 155..170,
        # high saturation. A real violet gem is H 135..155, so magenta
        # must not be read as purple (it made false 5-matches).
        magenta_ratio = float(np.mean((cell_h >= 155) & (cell_h <= 170) & (cell_s >= 100) & (cell_v > 100)))
        # Orange pot rim (purple dome in an orange pot): the dome centre
        # reads violet, but the pot rim is saturated orange. A real
        # violet gem has almost no orange pixels.
        orange_ratio = float(np.mean((cell_h >= 8) & (cell_h <= 30) & (cell_s >= 80) & (cell_v >= 80)))
        # Light-blue board background (empty board slot): H 90..120,
        # very low saturation, very bright.
        board_bg_ratio = float(np.mean((cell_h >= 90) & (cell_h <= 120) & (cell_s >= 10) & (cell_s <= 70) & (cell_v > 170)))
        # Brown floor outside the board: H 5..25, mid saturation/value.
        brown_ratio = float(np.mean((cell_h >= 5) & (cell_h <= 25) & (cell_s >= 50) & (cell_s <= 120) & (cell_v >= 120) & (cell_v <= 200)))
        _ = cell_total

        bw_x = max(1, int(round(cw * 0.15)))
        bw_y = max(1, int(round(ch * 0.15)))
        ring_mask = np.ones((ch, cw), dtype=bool)
        ring_mask[bw_y:ch - bw_y, bw_x:cw - bw_x] = False
        ring_h = cell[:, :, 0].astype(np.float64)[ring_mask]
        ring_s = cell[:, :, 1].astype(np.float64)[ring_mask]
        ring_v = cell[:, :, 2].astype(np.float64)[ring_mask]
        ring_total = float(ring_s.size) if ring_s.size else 1.0
        white_ring = (ring_s < 50) & (ring_v > 150)
        brown_ring = (ring_h >= 10) & (ring_h <= 25) & (ring_s >= 80) & (ring_s <= 200) & (ring_v >= 50) & (ring_v <= 150)
        ring_white_ratio = float(np.mean(white_ring)) if ring_s.size else 0.0
        ring_brown_ratio = float(np.mean(brown_ring)) if ring_s.size else 0.0
        ring_ratio = float(np.mean(white_ring | brown_ring)) if ring_s.size else 0.0
        _ = ring_total
        _result = {
            "c40_h": c40_h, "c40_s": c40_s, "c40_v": c40_v,
            "c30_h": c30_h, "c30_s": c30_s, "c30_v": c30_v,
            "hue_std": hue_std,
            "low_s_frac": low_s_frac, "high_s_frac": high_s_frac,
            "dark_frac": dark_frac, "bright_frac": bright_frac,
            "brown_gray_ratio": brown_gray_ratio,
            "ring_white_ratio": ring_white_ratio,
            "ring_brown_ratio": ring_brown_ratio,
            "ring_ratio": ring_ratio,
            "pink_ratio": pink_ratio,
            "magenta_ratio": magenta_ratio,
            "orange_ratio": orange_ratio,
            "board_bg_ratio": board_bg_ratio,
            "brown_ratio": brown_ratio,
        }
        self._stats_cache[_key] = _result
        return _result

    def _classify_cell(self, work_hsv: np.ndarray, cx: float, cy: float, pitch_x: float, pitch_y: float, current_color: int) -> Tuple[int, bool, Optional[int]]:
        stats = self._cell_hsv_stats(work_hsv, cx, cy, pitch_x, pitch_y)
        if stats is None:
            return (-1, False, None)
        # Pink shell: the open shell's blue pearl centre would read as a
        # blue gem and a closed shell as purple/HOLE. Pink wins regardless
        # of the centre colour.
        if stats["pink_ratio"] > 0.10:
            return (-2, False, None)
        # Pink tile: flat magenta tile, not a purple gem. (v2.8)
        if stats["magenta_ratio"] > 0.40:
            return (-2, False, None)
        # Purple pot: violet dome in an orange pot. The centre reads
        # violet but the pot rim is saturated orange; a real violet gem
        # has almost no orange pixels. (v2.8)
        if 135 <= stats["c40_h"] < 155 and stats["orange_ratio"] > 0.15:
            return (-2, False, None)
        # v2.9 obstacle guards (verified on 13-shot corpus, 2026-12-10;
        # every hit below is a visually confirmed non-gem, and no genuine
        # gem in the corpus trips any of them):
        # - Rocket row / blue cup: centre reads yellow, but the cell mixes
        #   a white body with an orange rim, so hue_std is far above a
        #   real yellow gem (genuine <= 3.8, rockets 5.9-11.0, blue cup 7.0).
        # - Monkey / peach tile: centre reads red, but saturation is far
        #   below a real red gem (genuine >= 203; monkeys 77-78, peach
        #   tiles 120-127).
        # - Light-blue cup: centre reads blue, but hue sits at the green
        #   edge and the cell is dim (genuine blue h=107, s>=235,
        #   bright=1.0; cups h=88, s=120-121, bright=0.15-0.16).
        # - Robot helmet: blue-grey, low saturation, very mixed hue
        #   (h=97-99, s=100-102, hue_std 18-20, bright 0.54-0.61;
        #   genuine blue s>=235, hue_std<=4.0).
        _pre_color = self._hsv_color(stats["c40_h"], stats["c40_s"], stats["c40_v"])
        if _pre_color == 2 and stats["hue_std"] > 5:
            return (-2, False, None)
        if _pre_color == 1 and stats["c40_s"] < 150:
            return (-2, False, None)
        if _pre_color == 4 and stats["c40_h"] < 95 and stats["bright_frac"] < 0.30:
            return (-2, False, None)
        if _pre_color == 4 and stats["c40_s"] < 160 and stats["hue_std"] > 10 and stats["c40_h"] < 105:
            return (-2, False, None)
        # Empty board slot / brown floor outside the board: not a gem.
        if stats["board_bg_ratio"] > 0.55:
            return (-1, False, None)
        if stats["brown_ratio"] > 0.5:
            return (-1, False, None)
        hsv_color = self._hsv_color(stats["c40_h"], stats["c40_s"], stats["c40_v"])
        movable_ring = stats["ring_ratio"] <= 0.35
        c30_s = stats["c30_s"]
        c30_v = stats["c30_v"]
        if c30_v < 55 and c30_s < 50:
            return (-1, False, None)
        if stats["hue_std"] > 20 or (stats["low_s_frac"] > 0.3 and stats["high_s_frac"] > 0.3) or (stats["dark_frac"] > 0.2 and stats["bright_frac"] > 0.2):
            return (0, False, None)
        if c30_s < 70 and stats["brown_gray_ratio"] > 0.35:
            return (-2, False, None)
        if hsv_color is not None and stats["c40_s"] > 100:
            return (hsv_color, movable_ring, hsv_color)
        if hsv_color is not None and stats["c40_s"] >= 70:
            return (hsv_color, movable_ring, hsv_color)
        if 1 <= int(current_color) <= 5:
            return (int(current_color), movable_ring, hsv_color)
        return (-1, False, None)

    @staticmethod
    def _grid_hash(rows: int, cols: int, color_grid: np.ndarray, movable_grid: np.ndarray) -> str:
        h = hashlib.sha256()
        h.update(str(rows).encode("utf-8"))
        h.update(b"|")
        h.update(str(cols).encode("utf-8"))
        h.update(b"|")
        h.update(np.ascontiguousarray(color_grid, dtype=np.int32).tobytes())
        h.update(b"|")
        h.update(np.ascontiguousarray(movable_grid, dtype=bool).tobytes())
        return h.hexdigest()

    def _empty_result(self, reason: str, moving: bool = False, mad: float = 0.0) -> dict:
        result: dict = {
            "moving": bool(moving),
            "rows": 0, "cols": 0,
            "cellW": 0, "cellH": 0,
            "gems": [], "moves": [], "setup_moves": [],
            "grid": [], "stable": False, "reason": reason,
            "existing_match3": False,
        }
        if mad:
            result["mad"] = round(float(mad), 2)
        return result


    def _coarse_scale_search(self, templates, half_gray, base_pitch_work, half_w, half_h, scales):
        """Try the given template scales on the half-res image.

        Returns (best_scale, best_score, hits). Each scale costs one
        matchTemplate per template, so callers should pass a single
        cached scale when possible.
        """
        best_scale = 1.0
        best_scale_score = -1.0
        best_coarse_hits = 0
        for s in scales:
            in_sz_h = max(10, int(round(base_pitch_work * s * 0.5 * (40.0 / 64.0))))
            if in_sz_h >= min(half_w, half_h) - 4:
                continue
            sc_score = 0.0
            hits = 0
            min_d = max(6, int(round(in_sz_h * 1.1)))
            for c, tpl in templates.items():
                t_g = cv2.resize(tpl["gray64"][12:52, 12:52], (in_sz_h, in_sz_h), interpolation=cv2.INTER_AREA)
                res = cv2.matchTemplate(half_gray, t_g, cv2.TM_CCOEFF_NORMED)
                peaks = self._nms_peaks(res, 0.70, min_d)
                hits += len(peaks)
                sc_score += sum(v - 0.65 for _, _, v in peaks)
            if sc_score > best_scale_score:
                best_scale_score = sc_score
                best_scale = s
                best_coarse_hits = hits
        return best_scale, best_scale_score, best_coarse_hits

    def analyze(self, img_bytes: bytes, screen_w: int, screen_h: int, roi_top: int) -> dict:
        t0 = time.time()
        self._stats_cache = {}
        arr = np.frombuffer(img_bytes, np.uint8)
        work_bgr = cv2.imdecode(arr, cv2.IMREAD_COLOR)
        if work_bgr is None:
            result = self._empty_result("decode_failed")
            result["error"] = "decode_failed"
            return result

        work_h, work_w = work_bgr.shape[:2]
        scale = work_w / float(max(screen_w, 1))
        work_gray = cv2.cvtColor(work_bgr, cv2.COLOR_BGR2GRAY)
        work_hsv = cv2.cvtColor(work_bgr, cv2.COLOR_BGR2HSV)

        with self.lock:
            templates = dict(self.templates)
            pitch_ratio = self.pitch_ratio

        if len(templates) < 4:
            self._render_debug(work_bgr, [], [], None, "Need >= 4 gems | 0x0 gems=0 moves=0 stable=False reason=need_gems")
            result = self._empty_result("need_gems")
            result["need_gems"] = True
            return result

        with self.lock:
            prev = self.prev_gray
            self.prev_gray = work_gray.copy()
            if prev is not None and prev.shape == work_gray.shape:
                mad = float(np.mean(cv2.absdiff(work_gray, prev)))
            else:
                mad = 0.0

        if mad > 3.5:
            with self.lock:
                self.prev_moves = []
                self.prev_grid_hash = None
            self._render_debug(work_bgr, [], [], None, f"MOVING mad={mad:.1f} | 0x0 gems=0 moves=0 stable=False reason=moving")
            result = self._empty_result("moving", moving=True, mad=mad)
            return result

        half_w = max(120, work_w // 2)
        half_h = max(120, work_h // 2)
        half_gray = cv2.resize(work_gray, (half_w, half_h), interpolation=cv2.INTER_AREA)
        base_pitch_work = max(24.0, pitch_ratio * work_w)

        # Fast path: reuse the cached scale (4 matchTemplate calls).
        # Only if it stops finding the board do we redo the full
        # 7-scale search (28 calls) and refresh the cache.
        # v2.6: a wrong cached scale can pass the >=6 coarse-hit check
        # yet fail downstream, so (a) the scale is cached only after a
        # grid is built (see below), never here; (b) a board failure
        # clears the cache so the next frame does a full search; (c)
        # every 8th call forces a full search to catch a scale that
        # silently produces a wrong grid (fewer gems, missed move).
        self._analyze_count += 1
        force_full_search = (self._analyze_count % 8 == 0)
        if self.best_scale is not None and not force_full_search:
            best_scale, best_scale_score, best_coarse_hits = self._coarse_scale_search(
                templates, half_gray, base_pitch_work, half_w, half_h, (self.best_scale,)
            )
        else:
            best_scale, best_scale_score, best_coarse_hits = self._coarse_scale_search(
                templates, half_gray, base_pitch_work, half_w, half_h,
                (0.76, 0.84, 0.92, 1.00, 1.10, 1.20, 1.30),
            )
        if best_coarse_hits < 6 and self.best_scale is not None and not force_full_search:
            best_scale, best_scale_score, best_coarse_hits = self._coarse_scale_search(
                templates, half_gray, base_pitch_work, half_w, half_h,
                (0.76, 0.84, 0.92, 1.00, 1.10, 1.20, 1.30),
            )

        if best_coarse_hits < 6:
            self.best_scale = None
            self._render_debug(work_bgr, [], [], None, f"NO BOARD hits={best_coarse_hits} | 0x0 gems=0 moves=0 stable=False reason=no_board")
            return self._empty_result("no_board")

        cell_w = int(round(base_pitch_work * best_scale))
        in_sz = max(16, int(round(cell_w * (40.0 / 64.0))))
        out_sz = max(in_sz + 4, int(round(cell_w * (54.0 / 64.0))))
        gx = cv2.Sobel(work_gray, cv2.CV_32F, 1, 0, ksize=3)
        gy = cv2.Sobel(work_gray, cv2.CV_32F, 0, 1, ksize=3)
        work_edge = cv2.magnitude(gx, gy)

        scaled_tpls = {}
        for c, tpl in templates.items():
            ig = cv2.resize(tpl["gray64"][12:52, 12:52], (in_sz, in_sz), interpolation=cv2.INTER_AREA)
            ib = cv2.resize(tpl["bgr64"][12:52, 12:52], (in_sz, in_sz), interpolation=cv2.INTER_AREA)
            ie = cv2.resize(tpl["edge64"][12:52, 12:52], (in_sz, in_sz), interpolation=cv2.INTER_AREA)
            ob = cv2.resize(tpl["bgr64"][5:59, 5:59], (out_sz, out_sz), interpolation=cv2.INTER_AREA)
            scaled_tpls[c] = {
                "ig": ig, "ib": ib,
                "ib_norm": [self._norm_vec(ib[:, :, ch]) for ch in range(3)],
                "ie_norm": self._norm_vec(ie),
                "ob": ob,
                "ob_norm": [self._norm_vec(ob[:, :, ch]) for ch in range(3)],
            }

        # Full-res matching: the half-res peaks were ~2px off in work
        # coordinates, which flipped spool -> BLOCKED and mailboxes ->
        # SPECIAL and lost the blue 5. Accuracy wins over the ~0.9s saved.
        raw_cands = []
        min_d_work = max(10, int(round(cell_w * 0.58)))
        for c, st in scaled_tpls.items():
            res = cv2.matchTemplate(work_gray, st["ig"], cv2.TM_CCOEFF_NORMED)
            for px, py, g_score in self._nms_peaks(res, 0.70, min_d_work):
                raw_cands.append((px, py, c, g_score))

        raw_cands.sort(key=lambda x: -x[3])
        dedup_cands = []
        for cand in raw_cands:
            cx, cy = cand[0] + in_sz / 2.0, cand[1] + in_sz / 2.0
            if any(math.hypot(cx - (d[0] + in_sz / 2.0), cy - (d[1] + in_sz / 2.0)) < cell_w * 0.55 for d in dedup_cands):
                continue
            dedup_cands.append(cand)

        n_in = in_sz * in_sz
        n_out = out_sz * out_sz
        margin = max(2, (out_sz - in_sz) // 2)
        ring_mask = np.ones((out_sz, out_sz), dtype=bool)
        ring_mask[margin:out_sz - margin, margin:out_sz - margin] = False

        verified_gems = []
        rejected_debug = []

        for px, py, _, g_score in dedup_cands:
            if px < 0 or py < 0 or px + in_sz > work_w or py + in_sz > work_h:
                continue
            patch_bgr = work_bgr[py:py + in_sz, px:px + in_sz]
            patch_edge = work_edge[py:py + in_sz, px:px + in_sz]
            cx = px + in_sz / 2.0
            cy = py + in_sz / 2.0

            color_scores = {}
            color_diffs = {}
            for c, st in scaled_tpls.items():
                r_corr = min(
                    self._pearson_zero_norm(patch_bgr[:, :, ch], st["ib_norm"][ch], n_in)
                    for ch in range(3)
                )
                rgb_diff = float(np.mean(cv2.absdiff(patch_bgr, st["ib"])))
                color_scores[c] = r_corr
                color_diffs[c] = rgb_diff

            sorted_cols = sorted(color_scores.items(), key=lambda kv: -kv[1])
            best_c, best_rgb_corr = sorted_cols[0]
            second_rgb_corr = sorted_cols[1][1] if len(sorted_cols) > 1 else 0.0
            best_rgb_diff = color_diffs[best_c]
            template_margin = best_rgb_corr - second_rgb_corr

            c40_x0 = int(round(cx - in_sz * 0.20))
            c40_y0 = int(round(cy - in_sz * 0.20))
            c40_x1 = int(round(cx + in_sz * 0.20))
            c40_y1 = int(round(cy + in_sz * 0.20))
            c40_x0c = max(0, c40_x0)
            c40_y0c = max(0, c40_y0)
            c40_x1c = min(work_w, c40_x1)
            c40_y1c = min(work_h, c40_y1)
            hsv_color: Optional[int] = None
            hsv_s = 0.0
            hsv_v = 0.0
            if c40_x1c > c40_x0c and c40_y1c > c40_y0c:
                hsv_patch = work_hsv[c40_y0c:c40_y1c, c40_x0c:c40_x1c]
                hsv_h = self._circular_mean_hue(hsv_patch[:, :, 0])
                hsv_s = float(np.mean(hsv_patch[:, :, 1].astype(np.float64)))
                hsv_v = float(np.mean(hsv_patch[:, :, 2].astype(np.float64)))
                hsv_color = self._hsv_color(hsv_h, hsv_s, hsv_v)

            if hsv_color is not None and hsv_s > 120 and template_margin < 0.15 and hsv_color != best_c:
                best_c = hsv_color
                best_rgb_corr = color_scores.get(hsv_color, best_rgb_corr)
                best_rgb_diff = color_diffs.get(hsv_color, best_rgb_diff)
                sorted_cols2 = sorted(color_scores.items(), key=lambda kv: -kv[1])
                second_rgb_corr = sorted_cols2[1][1] if len(sorted_cols2) > 1 and sorted_cols2[1][0] != best_c else (sorted_cols2[0][1] if sorted_cols2 and sorted_cols2[0][0] != best_c else 0.0)
                template_margin = best_rgb_corr - second_rgb_corr

            if best_rgb_corr < 0.70 and hsv_color != best_c:
                rejected_debug.append((cx, cy, f"rgb({best_rgb_corr:.2f},{best_rgb_diff:.0f})"))
                continue
            if best_rgb_corr < 0.60:
                rejected_debug.append((cx, cy, f"rgb({best_rgb_corr:.2f},{best_rgb_diff:.0f})"))
                continue
            if best_rgb_diff > 40.0 and hsv_color != best_c:
                rejected_debug.append((cx, cy, f"rgb({best_rgb_corr:.2f},{best_rgb_diff:.0f})"))
                continue
            if template_margin < 0.05 and hsv_color is None:
                rejected_debug.append((cx, cy, "margin"))
                continue
            if template_margin < 0.05 and hsv_color is not None and hsv_color != best_c:
                rejected_debug.append((cx, cy, "margin"))
                continue

            edge_corr = self._pearson_zero_norm(patch_edge, scaled_tpls[best_c]["ie_norm"], n_in)
            if edge_corr < 0.45:
                rejected_debug.append((cx, cy, f"edge({edge_corr:.2f})"))
                continue

            ox0 = int(round(cx - out_sz / 2.0))
            oy0 = int(round(cy - out_sz / 2.0))
            movable = True
            if ox0 >= 0 and oy0 >= 0 and ox0 + out_sz <= work_w and oy0 + out_sz <= work_h:
                opatch = work_bgr[oy0:oy0 + out_sz, ox0:ox0 + out_sz]
                ob = scaled_tpls[best_c]["ob"]
                ob_norm = scaled_tpls[best_c]["ob_norm"]
                o_corr = min(self._pearson_zero_norm(opatch[:, :, ch], ob_norm[ch], n_out) for ch in range(3))
                ring_diff = float(np.mean(np.abs(opatch.astype(np.float32) - ob.astype(np.float32))[ring_mask]))
                # Outer rim compares the template's neighbours, not
                # this gem, so different neighbours alone must not lock
                # it. Only an extreme mismatch (chain/ice covering the
                # gem) locks it here; _classify_cell's white/brown ring
                # check is the primary lock detector.
                if o_corr < 0.20 or ring_diff > 90.0:
                    movable = False
            else:
                movable = False

            verified_gems.append({"cx": cx, "cy": cy, "color": best_c, "movable": movable, "score": best_rgb_corr})

        if len(verified_gems) < 8:
            # v2.6: a poisoned cached scale fails here forever unless the
            # cache is cleared, so the next frame does a full search.
            self.best_scale = None
            self._render_debug(work_bgr, verified_gems, rejected_debug, None, f"gems<8 ({len(verified_gems)}) | 0x0 gems={len(verified_gems)} moves=0 stable=False reason=no_gems")
            return self._empty_result("no_gems")

        dxs, dys = [], []
        for i in range(len(verified_gems)):
            gi = verified_gems[i]
            for j in range(i + 1, len(verified_gems)):
                gj = verified_gems[j]
                dx = abs(gi["cx"] - gj["cx"])
                dy = abs(gi["cy"] - gj["cy"])
                if dy < cell_w * 0.25 and 0.75 * cell_w <= dx <= 1.25 * cell_w:
                    dxs.append(dx)
                if dx < cell_w * 0.25 and 0.75 * cell_w <= dy <= 1.25 * cell_w:
                    dys.append(dy)

        pitch_x = self._robust_median(dxs, float(cell_w))
        pitch_y = self._robust_median(dys, float(cell_w))

        phase_x = self._refine_phase([g["cx"] for g in verified_gems], pitch_x)
        phase_y = self._refine_phase([g["cy"] for g in verified_gems], pitch_y)

        snapped = []
        for g in verified_gems:
            c_idx = int(round((g["cx"] - phase_x) / pitch_x))
            r_idx = int(round((g["cy"] - phase_y) / pitch_y))
            ex = abs(g["cx"] - (phase_x + c_idx * pitch_x))
            ey = abs(g["cy"] - (phase_y + r_idx * pitch_y))
            if ex <= pitch_x * 0.22 and ey <= pitch_y * 0.22:
                g["r_raw"] = r_idx
                g["c_raw"] = c_idx
                snapped.append(g)

        if len(snapped) < 8:
            # v2.6: same as above -- clear the scale cache on failure.
            self.best_scale = None
            self._render_debug(work_bgr, verified_gems, rejected_debug, None, "snap<8 | 0x0 gems=0 moves=0 stable=False reason=no_gems")
            return self._empty_result("no_gems")

        # v2.6: the grid exists, so this scale is trustworthy -- cache it.
        self.best_scale = best_scale

        min_r = min(g["r_raw"] for g in snapped)
        max_r = max(g["r_raw"] for g in snapped)
        min_c = min(g["c_raw"] for g in snapped)
        max_c = max(g["c_raw"] for g in snapped)
        rows = int(max(3, min(12, max_r - min_r + 1)))
        cols = int(max(3, min(12, max_c - min_c + 1)))

        color_grid = np.full((rows, cols), -1, dtype=np.int32)
        movable_grid = np.zeros((rows, cols), dtype=bool)
        best_cell_score = np.full((rows, cols), -1.0, dtype=np.float32)

        for g in snapped:
            r = g["r_raw"] - min_r
            c = g["c_raw"] - min_c
            if 0 <= r < rows and 0 <= c < cols and g["score"] > best_cell_score[r, c]:
                color_grid[r, c] = g["color"]
                movable_grid[r, c] = g["movable"]
                best_cell_score[r, c] = g["score"]

        origin_x = phase_x + min_c * pitch_x
        origin_y = phase_y + min_r * pitch_y

        for r in range(rows):
            for c in range(cols):
                cx = origin_x + c * pitch_x
                cy = origin_y + r * pitch_y
                current = int(color_grid[r, c])
                initial_movable = bool(movable_grid[r, c])
                if current == -1:
                    code, mov, _hsv = self._classify_cell(work_hsv, cx, cy, pitch_x, pitch_y, -1)
                    if code in (1, 2, 3, 4, 5):
                        # Grid completion must not trust HSV alone: a red
                        # mailbox or other red gimmick would otherwise fill
                        # in as a red gem. Require a template RGB match.
                        best_tpl_corr = 0.0
                        tpl_px = int(round(cx - in_sz / 2.0))
                        tpl_py = int(round(cy - in_sz / 2.0))
                        if tpl_px >= 0 and tpl_py >= 0 and tpl_px + in_sz <= work_w and tpl_py + in_sz <= work_h:
                            tpl_patch = work_bgr[tpl_py:tpl_py + in_sz, tpl_px:tpl_px + in_sz]
                            # Evidence must match the claimed colour: a patch
                            # matching the yellow template must not validate
                            # an HSV-red cell. Only when that colour has no
                            # template (purple is optional) fall back to the
                            # best correlation over the templates we have.
                            _claim = scaled_tpls.get(int(code))
                            _pool = {int(code): _claim} if _claim is not None else scaled_tpls
                            for _c, _st in _pool.items():
                                _corr = min(
                                    self._pearson_zero_norm(tpl_patch[:, :, _ch], _st["ib_norm"][_ch], n_in)
                                    for _ch in range(3)
                                )
                                if _corr > best_tpl_corr:
                                    best_tpl_corr = _corr
                        if best_tpl_corr < 0.40:
                            # v2.10: dimmer blue gems (s=232-239) score
                            # 0.04-0.15 against the bright-blue template
                            # (s=247) and would be dropped as BLOCKED,
                            # hiding real blue 5-matches (two-block and
                            # vault boards). But their HSV is unmistakably
                            # a clean blue gem (h=106-107, hue_std<=4,
                            # s>=220, bright~1.0). Blue-mimicking gimmicks
                            # fail these stats: robot helmet hue_std 18-20,
                            # cup s=120, vault dots hue_std 22, TNT
                            # hue_std 8.6. So trust a confident blue HSV
                            # even when the template match is low. (A
                            # position-search fallback was tried and
                            # reverted: it rescued the blues but broke
                            # OLD1's blue 5-match with false positives.)
                            _st = self._cell_hsv_stats(work_hsv, cx, cy, pitch_x, pitch_y)
                            _confident_blue = (
                                code == 4 and _st is not None
                                and _st["hue_std"] <= 4.5
                                and _st["c40_s"] >= 220
                                and _st["bright_frac"] >= 0.95
                            )
                            if _confident_blue:
                                color_grid[r, c] = int(code)
                                movable_grid[r, c] = bool(mov and code in (1, 2, 3, 4, 5))
                            else:
                                # Not a gem shape. Occupied by a gimmick ->
                                # BLOCKED, empty background -> HOLE.
                                # (0.50 rejected a real leaf on a purple board:
                                # its full-patch correlation is 0.49 because
                                # the board background differs from the
                                # template's and a propeller blade covers its
                                # edge. TNT/pot/propeller/door are <= 0.09,
                                # so 0.40 still rejects them.)
                                _stats2 = self._cell_hsv_stats(work_hsv, cx, cy, pitch_x, pitch_y)
                                if _stats2 is not None and (_stats2["board_bg_ratio"] > 0.55 or (_stats2["c40_v"] < 55 and _stats2["c40_s"] < 50)):
                                    color_grid[r, c] = -1
                                else:
                                    color_grid[r, c] = -2
                                movable_grid[r, c] = False
                        else:
                            color_grid[r, c] = int(code)
                            movable_grid[r, c] = bool(mov and code in (1, 2, 3, 4, 5))
                    else:
                        color_grid[r, c] = int(code)
                        movable_grid[r, c] = bool(mov and code in (1, 2, 3, 4, 5))
                else:
                    code, mov, _hsv = self._classify_cell(work_hsv, cx, cy, pitch_x, pitch_y, current)
                    if code in (0, -2):
                        color_grid[r, c] = int(code)
                        movable_grid[r, c] = False
                    elif code in (1, 2, 3, 4, 5):
                        color_grid[r, c] = int(code)
                        movable_grid[r, c] = bool(mov and initial_movable)
                    elif code == -1:
                        color_grid[r, c] = int(current)
                        movable_grid[r, c] = bool(mov and initial_movable)
                    else:
                        movable_grid[r, c] = bool(mov and initial_movable)

        # Grid expansion: the initial grid spans only the min/max of
        # template-verified gems, so a whole column/row with no template
        # gem (e.g. the pink-shell columns) is cut off. Probe up to 3
        # cells in each of the 4 directions, sampling each new row/column
        # with _classify_cell. Include it only when a cell is not a HOLE
        # AND has light-blue board background in its corners, so the
        # UI above the board and the brown floor cannot expand it.
        # Stop that direction at the first row/column with no such cell. Cap at 12.
        for _ in range(3):
            if cols >= 12:
                break
            _codes, _movs = [], []
            for _r in range(rows):
                _px = origin_x - pitch_x
                _py = origin_y + _r * pitch_y
                if not (0 <= _px < work_w and 0 <= _py < work_h):
                    _codes.append(-1)
                    _movs.append(False)
                    continue
                _code, _mov, _ = self._classify_cell(work_hsv, _px, _py, pitch_x, pitch_y, -1)
                _st = self._cell_hsv_stats(work_hsv, _px, _py, pitch_x, pitch_y)
                _bg = float(_st["board_bg_ratio"]) if _st else 0.0
                # Board cells have light-blue board background in their
                # corners. UI above the board and the brown floor below
                # it do not, so they must not expand the grid.
                _codes.append(int(_code) if _bg > 0.02 else -1)
                _movs.append(bool(_mov and _code in (1, 2, 3, 4, 5) and _bg > 0.02))
            if sum(1 for _code in _codes if _code in (1, 2, 3, 4, 5, -2)) < 2:
                break
            color_grid = np.hstack([np.array(_codes, dtype=np.int32).reshape(rows, 1), color_grid])
            movable_grid = np.hstack([np.array(_movs, dtype=bool).reshape(rows, 1), movable_grid])
            cols += 1
            origin_x -= pitch_x
        for _ in range(3):
            if cols >= 12:
                break
            _codes, _movs = [], []
            for _r in range(rows):
                _px = origin_x + cols * pitch_x
                _py = origin_y + _r * pitch_y
                if not (0 <= _px < work_w and 0 <= _py < work_h):
                    _codes.append(-1)
                    _movs.append(False)
                    continue
                _code, _mov, _ = self._classify_cell(work_hsv, _px, _py, pitch_x, pitch_y, -1)
                _st = self._cell_hsv_stats(work_hsv, _px, _py, pitch_x, pitch_y)
                _bg = float(_st["board_bg_ratio"]) if _st else 0.0
                _codes.append(int(_code) if _bg > 0.02 else -1)
                _movs.append(bool(_mov and _code in (1, 2, 3, 4, 5) and _bg > 0.02))
            if sum(1 for _code in _codes if _code in (1, 2, 3, 4, 5, -2)) < 2:
                break
            color_grid = np.hstack([color_grid, np.array(_codes, dtype=np.int32).reshape(rows, 1)])
            movable_grid = np.hstack([movable_grid, np.array(_movs, dtype=bool).reshape(rows, 1)])
            cols += 1
        for _ in range(3):
            if rows >= 12:
                break
            _codes, _movs = [], []
            for _c in range(cols):
                _px = origin_x + _c * pitch_x
                _py = origin_y - pitch_y
                if not (0 <= _px < work_w and 0 <= _py < work_h):
                    _codes.append(-1)
                    _movs.append(False)
                    continue
                _code, _mov, _ = self._classify_cell(work_hsv, _px, _py, pitch_x, pitch_y, -1)
                _st = self._cell_hsv_stats(work_hsv, _px, _py, pitch_x, pitch_y)
                _bg = float(_st["board_bg_ratio"]) if _st else 0.0
                _codes.append(int(_code) if _bg > 0.02 else -1)
                _movs.append(bool(_mov and _code in (1, 2, 3, 4, 5) and _bg > 0.02))
            if sum(1 for _code in _codes if _code in (1, 2, 3, 4, 5, -2)) < 2:
                break
            color_grid = np.vstack([np.array(_codes, dtype=np.int32).reshape(1, cols), color_grid])
            movable_grid = np.vstack([np.array(_movs, dtype=bool).reshape(1, cols), movable_grid])
            rows += 1
            origin_y -= pitch_y
        for _ in range(3):
            if rows >= 12:
                break
            _codes, _movs = [], []
            for _c in range(cols):
                _px = origin_x + _c * pitch_x
                _py = origin_y + rows * pitch_y
                if not (0 <= _px < work_w and 0 <= _py < work_h):
                    _codes.append(-1)
                    _movs.append(False)
                    continue
                _code, _mov, _ = self._classify_cell(work_hsv, _px, _py, pitch_x, pitch_y, -1)
                _st = self._cell_hsv_stats(work_hsv, _px, _py, pitch_x, pitch_y)
                _bg = float(_st["board_bg_ratio"]) if _st else 0.0
                _codes.append(int(_code) if _bg > 0.02 else -1)
                _movs.append(bool(_mov and _code in (1, 2, 3, 4, 5) and _bg > 0.02))
            if sum(1 for _code in _codes if _code in (1, 2, 3, 4, 5, -2)) < 2:
                break
            color_grid = np.vstack([color_grid, np.array(_codes, dtype=np.int32).reshape(1, cols)])
            movable_grid = np.vstack([movable_grid, np.array(_movs, dtype=bool).reshape(1, cols)])
            rows += 1

        existing_match3 = self._has_existing_match3(color_grid)

        grid_hash = self._grid_hash(rows, cols, color_grid, movable_grid)
        with self.lock:
            stable = (self.prev_grid_hash is not None and self.prev_grid_hash == grid_hash)
            self.prev_grid_hash = grid_hash

        def cell_to_screen(rr: int, cc: int) -> Tuple[float, float]:
            wx = origin_x + cc * pitch_x
            wy = origin_y + rr * pitch_y
            return (wx / scale, roi_top + wy / scale)

        sim = color_grid.copy()
        raw_moves = []
        raw_setup_moves = []
        for r in range(rows):
            for c in range(cols):
                c1 = int(sim[r, c])
                if c1 < 0:
                    continue
                if c1 == 0:
                    special1 = True
                elif movable_grid[r, c]:
                    special1 = False
                else:
                    continue
                for dr, dc in ((0, 1), (1, 0)):
                    nr, nc = r + dr, c + dc
                    if nr >= rows or nc >= cols:
                        continue
                    c2 = int(sim[nr, nc])
                    if c2 < 0:
                        continue
                    if c2 == 0:
                        special2 = True
                    elif movable_grid[nr, nc]:
                        special2 = False
                    else:
                        continue
                    if c1 == c2 or (special1 and special2):
                        continue
                    sim[r, c], sim[nr, nc] = c2, c1
                    # Evaluate the line only where the normal gem lands:
                    # after the swap (r, c) holds c2 and (nr, nc) holds c1.
                    # A position now holding a SPECIAL is never evaluated.
                    candidates = []
                    if not special2:
                        _line = self._five_line(sim, r, c)
                        if _line:
                            candidates.append((_line, (r, c), (nr, nc), c2))
                    if not special1:
                        _line = self._five_line(sim, nr, nc)
                        if _line:
                            candidates.append((_line, (nr, nc), (r, c), c1))
                    best_line = None
                    best_target = None
                    best_source = None
                    best_color = None
                    for _line, _target, _source, _color in candidates:
                        if best_line is None or len(_line) > len(best_line):
                            best_line = _line
                            best_target = _target
                            best_source = _source
                            best_color = _color
                    if best_line is not None and best_target is not None and best_source is not None:
                        tr, tc = best_target
                        sr, sc = best_source
                        tx, ty = cell_to_screen(tr, tc)
                        sx, sy = cell_to_screen(sr, sc)
                        raw_moves.append({
                            "targetRow": tr, "targetCol": tc,
                            "sourceRow": sr, "sourceCol": sc,
                            "targetX": tx, "targetY": ty,
                            "sourceX": sx, "sourceY": sy,
                            "color": best_color,
                            "lineCoords": [cell_to_screen(lr, lc) for lr, lc in best_line],
                            "lineCells": [(int(lr), int(lc)) for lr, lc in best_line],
                            "lineLength": len(best_line),
                        })
                    if best_line is None:
                        # No direct 5: does this swap create an OOXOO setup
                        # (4 of one colour + 1 hole, completable next move)?
                        # The board must stay untouched afterwards, so a swap
                        # that also makes a 3-match is not a usable setup.
                        # (A hole at the end of the 5-window leaves a 3- or
                        # 4-run, which the game would clear, so only a
                        # middle hole survives this check.)
                        # Movable flags belong to gems, not cells: after the
                        # swap the hole may hold a movable gem that came
                        # from a SPECIAL cell (movable=False), and judging
                        # it by the cell's old flag rejects a real setup.
                        _mov_sim = movable_grid.copy()
                        _mov_sim[r, c], _mov_sim[nr, nc] = movable_grid[nr, nc], movable_grid[r, c]
                        _setups = self._setup_windows(sim, _mov_sim, r, c) + self._setup_windows(sim, _mov_sim, nr, nc)
                        if _setups and not self._has_existing_match3(sim):
                            seen_setup = set()
                            for _sw in _setups:
                                _key = (tuple(_sw["line"]), _sw["hole"], _sw["fill"])
                                if _key in seen_setup:
                                    continue
                                seen_setup.add(_key)
                                _line = _sw["line"]
                                _color = _sw["color"]
                                if (r, c) in _line and c2 == _color:
                                    _t, _s = (r, c), (nr, nc)
                                elif (nr, nc) in _line and c1 == _color:
                                    _t, _s = (nr, nc), (r, c)
                                else:
                                    _t, _s = (r, c), (nr, nc)
                                tr, tc = _t
                                sr, sc = _s
                                tx, ty = cell_to_screen(tr, tc)
                                sx, sy = cell_to_screen(sr, sc)
                                hr, hc = _sw["hole"]
                                fr, fc = _sw["fill"]
                                hx, hy = cell_to_screen(hr, hc)
                                fx, fy = cell_to_screen(fr, fc)
                                raw_setup_moves.append({
                                    "targetRow": tr, "targetCol": tc,
                                    "sourceRow": sr, "sourceCol": sc,
                                    "targetX": tx, "targetY": ty,
                                    "sourceX": sx, "sourceY": sy,
                                    "color": _color,
                                    "lineCoords": [cell_to_screen(lr, lc) for lr, lc in _line],
                                    "lineCells": [(int(lr), int(lc)) for lr, lc in _line],
                                    "lineLength": 5,
                                    "holeRow": hr, "holeCol": hc,
                                    "fillRow": fr, "fillCol": fc,
                                    "holeX": hx, "holeY": hy,
                                    "fillX": fx, "fillY": fy,
                                })
                    sim[r, c], sim[nr, nc] = c1, c2

        uniq_moves = []
        seen_keys = set()
        for m in raw_moves:
            a = (m["targetRow"], m["targetCol"])
            b = (m["sourceRow"], m["sourceCol"])
            k = (a, b) if a <= b else (b, a)
            if k not in seen_keys:
                seen_keys.add(k)
                uniq_moves.append(m)

        uniq_moves.sort(key=lambda m: (-int(m["lineLength"]), m["targetRow"], m["targetCol"], m["sourceRow"], m["sourceCol"]))

        uniq_setup_moves = []
        seen_setup_keys = set()
        for m in raw_setup_moves:
            a = (m["targetRow"], m["targetCol"])
            b = (m["sourceRow"], m["sourceCol"])
            k = (a, b) if a <= b else (b, a)
            if k not in seen_setup_keys:
                seen_setup_keys.add(k)
                uniq_setup_moves.append(m)
        uniq_setup_moves.sort(key=lambda m: (m["targetRow"], m["targetCol"], m["sourceRow"], m["sourceCol"]))
        uniq_setup_moves = uniq_setup_moves[:3]

        with self.lock:
            self.prev_moves = uniq_moves

        elapsed_ms = (time.time() - t0) * 1000.0
        gems_out = []
        render_gems = []
        for r in range(rows):
            for c in range(cols):
                code = int(color_grid[r, c])
                if code <= 0:
                    continue
                cx = origin_x + c * pitch_x
                cy = origin_y + r * pitch_y
                gems_out.append({"x": cx / scale, "y": roi_top + cy / scale, "color": code, "movable": bool(movable_grid[r, c])})
                render_gems.append({"cx": cx, "cy": cy, "color": code, "movable": bool(movable_grid[r, c])})

        reason = "ok" if uniq_moves else ("setup" if uniq_setup_moves else "no_five")
        grid_info = {
            "rows": rows, "cols": cols,
            "ox": origin_x, "oy": origin_y,
            "px": pitch_x, "py": pitch_y,
            "scale": scale, "roi_top": roi_top,
            "grid": color_grid.tolist(),
            "movable": movable_grid.tolist(),
        }
        title = f"{rows}x{cols} gems={len(gems_out)} moves={len(uniq_moves)} setup={len(uniq_setup_moves)} stable={stable} reason={reason} {elapsed_ms:.0f}ms"
        self._render_debug(
            work_bgr, render_gems, rejected_debug, grid_info, title, uniq_moves,
            setup_moves=uniq_setup_moves,
        )
        return {
            "moving": False,
            "rows": rows, "cols": cols,
            "cellW": pitch_x / scale,
            "cellH": pitch_y / scale,
            "gems": gems_out,
            "moves": [
                {
                    "targetX": m["targetX"], "targetY": m["targetY"],
                    "sourceX": m["sourceX"], "sourceY": m["sourceY"],
                    "color": m["color"],
                    "lineCoords": m["lineCoords"],
                    "lineCells": m["lineCells"],
                    "lineLength": m["lineLength"],
                    "targetRow": m["targetRow"], "targetCol": m["targetCol"],
                    "sourceRow": m["sourceRow"], "sourceCol": m["sourceCol"],
                }
                for m in uniq_moves
            ],
            "setup_moves": [
                {
                    "targetX": m["targetX"], "targetY": m["targetY"],
                    "sourceX": m["sourceX"], "sourceY": m["sourceY"],
                    "color": m["color"],
                    "lineCoords": m["lineCoords"],
                    "lineCells": m["lineCells"],
                    "lineLength": m["lineLength"],
                    "targetRow": m["targetRow"], "targetCol": m["targetCol"],
                    "sourceRow": m["sourceRow"], "sourceCol": m["sourceCol"],
                    "holeRow": m["holeRow"], "holeCol": m["holeCol"],
                    "fillRow": m["fillRow"], "fillCol": m["fillCol"],
                    "holeX": m["holeX"], "holeY": m["holeY"],
                    "fillX": m["fillX"], "fillY": m["fillY"],
                }
                for m in uniq_setup_moves
            ],
            "grid": color_grid.tolist(),
            "stable": bool(stable),
            "reason": reason,
            "existing_match3": bool(existing_match3),
            "ms": round(elapsed_ms, 1),
        }

    def _render_debug(
        self, work_bgr: np.ndarray, gems: list, rejected: list,
        grid_info: Optional[dict], title: str, moves: Optional[list] = None,
        setup_moves: Optional[list] = None,
    ):
        vis = work_bgr.copy()
        if grid_info is not None:
            ox, oy = grid_info["ox"], grid_info["oy"]
            px, py = grid_info["px"], grid_info["py"]
            for r in range(grid_info["rows"]):
                for c in range(grid_info["cols"]):
                    x0 = int(round(ox + (c - 0.5) * px))
                    y0 = int(round(oy + (r - 0.5) * py))
                    x1 = int(round(ox + (c + 0.5) * px))
                    y1 = int(round(oy + (r + 0.5) * py))
                    cv2.rectangle(vis, (x0, y0), (x1, y1), (70, 70, 70), 1)
            grid = grid_info.get("grid") if isinstance(grid_info, dict) else None
            if grid is not None:
                for r in range(grid_info["rows"]):
                    for c in range(grid_info["cols"]):
                        try:
                            code = int(grid[r][c])
                        except Exception:
                            continue
                        cx = int(round(ox + c * px))
                        cy = int(round(oy + r * py))
                        if code == -2:
                            cv2.drawMarker(vis, (cx, cy), (150, 150, 150), cv2.MARKER_CROSS, 14, 2)
                        elif code == 0:
                            pts = np.array([[cx, cy - 10], [cx + 10, cy], [cx, cy + 10], [cx - 10, cy]], dtype=np.int32)
                            cv2.polylines(vis, [pts], True, (0, 235, 255), 2)
                            cv2.circle(vis, (cx, cy), 2, (0, 235, 255), -1)
                        elif code == -1:
                            pass

        for cx, cy, reason in rejected:
            cv2.putText(vis, reason, (int(cx) - 20, int(cy)), cv2.FONT_HERSHEY_SIMPLEX, 0.35, (140, 140, 140), 1)

        for g in gems:
            col = COLOR_BGR.get(g["color"], (255, 255, 255))
            pt = (int(round(g["cx"])), int(round(g["cy"])))
            if g["movable"]:
                cv2.circle(vis, pt, 7, col, -1)
                cv2.circle(vis, pt, 7, (255, 255, 255), 1)
            else:
                cv2.drawMarker(vis, pt, (180, 180, 180), cv2.MARKER_TILTED_CROSS, 12, 2)

        if moves and grid_info is not None:
            sc = grid_info["scale"]
            rt = grid_info["roi_top"]
            for m in moves:
                sx, sy = int(m["sourceX"] * sc), int((m["sourceY"] - rt) * sc)
                tx, ty = int(m["targetX"] * sc), int((m["targetY"] - rt) * sc)
                for lx, ly in m["lineCoords"]:
                    plx, ply = int(lx * sc), int((ly - rt) * sc)
                    cv2.circle(vis, (plx, ply), 14, (0, 215, 255), 2)
                cv2.arrowedLine(vis, (sx, sy), (tx, ty), (0, 255, 130), 4, tipLength=0.35)

        if setup_moves and grid_info is not None:
            sc = grid_info["scale"]
            rt = grid_info["roi_top"]
            for m in setup_moves:
                sx, sy = int(m["sourceX"] * sc), int((m["sourceY"] - rt) * sc)
                tx, ty = int(m["targetX"] * sc), int((m["targetY"] - rt) * sc)
                for lx, ly in m["lineCoords"]:
                    plx, ply = int(lx * sc), int((ly - rt) * sc)
                    cv2.circle(vis, (plx, ply), 14, (0, 165, 255), 2)
                hx, hy = int(m["holeX"] * sc), int((m["holeY"] - rt) * sc)
                cv2.circle(vis, (hx, hy), 9, (0, 165, 255), 2)
                fx, fy = int(m["fillX"] * sc), int((m["fillY"] - rt) * sc)
                cv2.arrowedLine(vis, (fx, fy), (hx, hy), (0, 165, 255), 2, tipLength=0.3)
                cv2.arrowedLine(vis, (sx, sy), (tx, ty), (0, 165, 255), 3, tipLength=0.35)

        cv2.rectangle(vis, (0, 0), (vis.shape[1], 26), (0, 0, 0), -1)
        cv2.putText(vis, title, (8, 18), cv2.FONT_HERSHEY_SIMPLEX, 0.52, (0, 255, 200), 1)
        ok, buf = cv2.imencode(".jpg", vis, [int(cv2.IMWRITE_JPEG_QUALITY), 78])
        if ok:
            with self.lock:
                self.latest_debug_jpg = buf.tobytes()
                self.latest_stats = {"title": title, "ts": time.strftime("%H:%M:%S")}


engine = ZeroMistakeServerEngine()
_record_state: dict = {}


def _authorized(request: Request) -> bool:
    # Fail closed: without ~/royal2.token nothing is served, so opening
    # port 40001 to 0.0.0.0/0 never leaves the server unprotected.
    return bool(ROYAL_TOKEN) and hmac.compare_digest(request.headers.get("X-Royal-Token", ""), ROYAL_TOKEN)


@app.get("/health")
def health(request: Request):
    if not _authorized(request):
        return {"ok": True, "version": VERSION}
    return {"ok": True, "version": VERSION, "templates": sorted(list(engine.templates.keys())), "pitch_ratio": engine.pitch_ratio}


@app.post("/upload_gem")
async def upload_gem(
    request: Request,
    color: int = Form(...),
    pitch_ratio: float = Form(...),
    file: UploadFile = File(...),
):
    if not _authorized(request):
        return Response(status_code=401)
    data = await file.read()
    try:
        engine.save_template(color, data, pitch_ratio)
    except ValueError as e:
        return JSONResponse(status_code=400, content={"ok": False, "error": str(e)})
    return {"ok": True, "registered": sorted(list(engine.templates.keys()))}


@app.post("/clear_gems")
def clear_gems(request: Request):
    if not _authorized(request):
        return Response(status_code=401)
    engine.clear_templates()
    return {"ok": True}


@app.post("/analyze")
async def analyze(
    request: Request,
    screen_w: int = Form(...),
    screen_h: int = Form(...),
    roi_top: int = Form(...),
    file: UploadFile = File(...),
):
    if not _authorized(request):
        return Response(status_code=401)
    if not (100 <= screen_w <= 10000 and 100 <= screen_h <= 10000 and 0 <= roi_top < screen_h):
        return JSONResponse(status_code=400, content={"ok": False, "error": "bad screen geometry"})
    data = await file.read()
    if len(data) > 5_000_000:
        return JSONResponse(status_code=413, content={"ok": False, "error": "frame too large"})
    result = engine.analyze(data, screen_w, screen_h, roi_top)
    try:
        # 실패로 볼 만한 판만 남깁니다. moving/ok/setup은 저장하지 않습니다.
        if result.get("reason") not in ("no_five", "no_board"):
            return result
        import datetime, json
        # 같은 판을 스캔할 때마다 저장하면 디스크가 금방 찹니다.
        # 같은 그리드는 2분 안에 한 번만 남기고, 하루 상한도 둡니다.
        _key = (result.get("reason"), result.get("rows"), result.get("cols"),
                json.dumps(result.get("grid") or []))
        _now = time.time()
        if _record_state.get("key") == _key and _now - _record_state.get("ts", 0) < 120:
            return result
        day = datetime.datetime.now().strftime("%Y%m%d")
        folder = os.path.join(DATA_DIR, "records", day)
        os.makedirs(folder, exist_ok=True)
        if len(os.listdir(folder)) >= 1000:
            return result
        _record_state["key"] = _key
        _record_state["ts"] = _now
        stamp = datetime.datetime.now().strftime("%H%M%S_%f")[:13]
        status = str(result.get("reason", "unknown"))
        with open(os.path.join(folder, f"{stamp}_{status}.jpg"), "wb") as f:
            f.write(data)
        with open(os.path.join(folder, f"{stamp}_{status}.json"), "w") as f:
            json.dump(result, f, ensure_ascii=False)
        # 14일 지난 날짜 폴더만 지웁니다(개수 기준이면 오래된 기록이
        # 14개 폴더 안에 영원히 남거나, 최근 기록이 지워질 수 있습니다).
        base = os.path.join(DATA_DIR, "records")
        _cutoff = (datetime.datetime.now() - datetime.timedelta(days=14)).strftime("%Y%m%d")
        for name in os.listdir(base):
            if len(name) == 8 and name.isdigit() and name < _cutoff:
                import shutil
                shutil.rmtree(os.path.join(base, name), ignore_errors=True)
    except Exception:
        pass
    return result


@app.get("/debug/image")
def debug_image(request: Request):
    if not _authorized(request):
        return Response(status_code=401)
    with engine.lock:
        jpg = engine.latest_debug_jpg
    if not jpg:
        return Response(status_code=204)
    return Response(content=jpg, media_type="image/jpeg")


@app.get("/", response_class=HTMLResponse)
def dashboard(request: Request):
    if not _authorized(request):
        return Response(status_code=401)
    return """<!doctype html>
<html><head><meta charset="utf-8"><title>Royal2 Debug v2</title>
<style>body{background:#111;color:#eee;font-family:sans-serif;text-align:center;margin:16px}
img{max-width:95vw;max-height:85vh;border:1px solid #444}</style></head>
<body>
<h3>OOXOO Zero-Mistake Live Debug v2</h3>
<img id="dbg" src="/debug/image" />
<script>setInterval(()=>{document.getElementById('dbg').src='/debug/image?t='+Date.now();},450);</script>
</body></html>"""
