#!/usr/bin/env python3
"""Reference implementation + synthetic-scene test of the Soul Knight AI perception pipeline.

Mirrors app/src/main/java/com/example/soulknightai/perception/*.kt so the algorithm design can be
exercised on a PC.  It has only ever been run on SYNTHETIC scenes (class Scene).  It says nothing
about accuracy on real Soul Knight footage, and it does not exercise the Kotlin port itself.

Run:  python3 tools/perception_reference.py
"""
import math
import sys
from dataclasses import dataclass

import cv2
import numpy as np

DT = 1.0 / 30.0


@dataclass
class P:
    w: int = 960
    h: int = 432
    sat_min: int = 110
    val_min: int = 120
    min_area: int = 12
    max_area: int = 900
    max_aspect: float = 4.0
    move_thr: float = 0.06            # frame widths per second
    ego_resid_ratio: float = 0.50     # valid if aligned residual <= ratio * residual at unrelated offsets
    ego_resid_floor: float = 1.5      # ...or if it is already at the noise floor (flat scenes)
    base_gate: float = 14.0
    hue_gate: float = 18.0
    vel_alpha: float = 0.5
    max_miss: int = 3
    min_static_age: int = 4
    max_tracks: int = 64
    ego_crop: tuple = (0.28, 0.72, 0.14, 0.94)        # x0, x1, y0, y1 (fractions)
    player_zone: tuple = (0.45, 0.36, 0.10, 0.28)      # x, y, w, h (fractions)
    ignore: tuple = (                                  # x, y, w, h (fractions)
        (0.00, 0.00, 0.30, 0.24),
        (0.00, 0.50, 0.28, 0.50),
        (0.72, 0.00, 0.28, 0.26),
        (0.72, 0.45, 0.28, 0.55),
    )
    hp_roi: tuple = (0.02, 0.03, 0.20, 0.05)


def frac_rect(f, w, h):
    x, y, fw, fh = f
    return int(x * w), int(y * h), max(1, int(fw * w)), max(1, int(fh * h))


def hue_diff(a, b):
    d = abs(a - b)
    return min(d, 180.0 - d)


def rgb_to_hs(r, g, b):
    """Hue on OpenCV's 0..180 scale, saturation 0..1 (circular-safe, unlike averaging hue)."""
    mx, mn = max(r, g, b), min(r, g, b)
    d = mx - mn
    if d < 1e-6 or mx < 1e-6:
        return 0.0, 0.0
    if mx == r:
        h = ((g - b) / d) % 6.0
    elif mx == g:
        h = (b - r) / d + 2.0
    else:
        h = (r - g) / d + 4.0
    return h * 30.0, d / mx


def in_zone(x, y, p):
    zx, zy, zw, zh = p.player_zone
    return zx * p.w <= x <= (zx + zw) * p.w and zy * p.h <= y <= (zy + zh) * p.h


# --------------------------------------------------------------------------- camera motion
class Ego:
    PCW, PCH = 256, 192

    def __init__(self, p):
        self.p = p
        self.win = cv2.createHanningWindow((self.PCW, self.PCH), cv2.CV_32F)
        x0, x1, y0, y1 = p.ego_crop
        self.cx0, self.cx1 = int(p.w * x0), int(p.w * x1)
        self.cy0, self.cy1 = int(p.h * y0), int(p.h * y1)

    def _small(self, g):
        c = g[self.cy0:self.cy1, self.cx0:self.cx1]
        return cv2.resize(c, (self.PCW, self.PCH), interpolation=cv2.INTER_AREA).astype(np.float32)

    def _resid(self, cur, prev, sx, sy):
        W, H = self.p.w, self.p.h
        xs, xe = max(self.cx0, sx, 0), min(self.cx1, W, W + sx)
        ys, ye = max(self.cy0, sy, 0), min(self.cy1, H, H + sy)
        if xe - xs < 8 or ye - ys < 8:
            return 1e9
        return float(cv2.absdiff(cur[ys:ye, xs:xe], prev[ys - sy:ye - sy, xs - sx:xe - sx]).mean())

    def estimate(self, prev, cur, last=(0, 0)):
        """Returns (dx, dy, response, residual, valid): content of `cur` = content of `prev` moved by (dx, dy).
        `last` is the previous frame's shift (camera motion is smooth, so it is a strong prior)."""
        (px, py), resp = cv2.phaseCorrelate(self._small(prev), self._small(cur), self.win)
        rx = int(round(px * (self.cx1 - self.cx0) / self.PCW))
        ry = int(round(py * (self.cy1 - self.cy0) / self.PCH))
        best, bx, by = self._resid(cur, prev, 0, 0), 0, 0
        for sx, sy in ((last[0], last[1]), (rx, ry), (-rx, -ry)):   # sign-agnostic phase-correlation candidates
            r = self._resid(cur, prev, sx, sy)
            if r < best:
                best, bx, by = r, sx, sy
        for _ in range(8):                                          # local refinement
            nb = None
            for ddx, ddy in ((1, 0), (-1, 0), (0, 1), (0, -1)):
                r = self._resid(cur, prev, bx + ddx, by + ddy)
                if r < best - 1e-6:
                    best, nb = r, (bx + ddx, by + ddy)
            if nb is None:
                break
            bx, by = nb
        # what an UNRELATED alignment of this very texture costs (two odd offsets; take the larger so a
        # repeating floor pattern cannot make both look aligned)
        unrel = max(self._resid(prev, prev, 37, 23), self._resid(prev, prev, -41, 17))
        valid = best <= max(self.p.ego_resid_floor, self.p.ego_resid_ratio * unrel)
        return bx, by, float(resp), best, valid


# --------------------------------------------------------------------------- blobs
class Blob:
    __slots__ = ("x", "y", "w", "h", "hue", "sat")

    def __init__(self, x, y, w, h, hue, sat):
        self.x, self.y, self.w, self.h, self.hue, self.sat = x, y, w, h, hue, sat


def detect_blobs(rgb, hsv, p, ignore_px):
    m = cv2.inRange(hsv, (0, p.sat_min, p.val_min), (179, 255, 255))
    for x, y, w, h in ignore_px:
        m[y:y + h, x:x + w] = 0
    m = cv2.morphologyEx(m, cv2.MORPH_CLOSE, np.ones((3, 3), np.uint8))
    cnts, _ = cv2.findContours(m, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    out = []
    for c in cnts:
        x, y, w, h = cv2.boundingRect(c)
        area = w * h
        if area < p.min_area or area > p.max_area:
            continue
        if max(w / h, h / w) > p.max_aspect:
            continue
        r, g, b, _ = cv2.mean(rgb[y:y + h, x:x + w], mask=m[y:y + h, x:x + w])
        hue, sat = rgb_to_hs(r, g, b)
        out.append(Blob(x + w / 2.0, y + h / 2.0, float(w), float(h), hue, sat))
    out.sort(key=lambda b: -b.w * b.h)
    return out[:64]


# --------------------------------------------------------------------------- tracker
class Track:
    def __init__(self, tid, b, camx, camy):
        self.id = tid
        self.x, self.y = b.x, b.y
        self.wx, self.wy = b.x + camx, b.y + camy
        self.w, self.h = b.w, b.h
        self.hue, self.sat = b.hue, b.sat
        self.wvx = self.wvy = self.svx = self.svy = 0.0
        self.age = 1
        self.miss = 0
        self.has_vel = False
        self.fixed_votes = 0
        self.screen_fixed = False


class Tracker:
    """Associates blobs across frames in WORLD coordinates (screen + accumulated camera offset)."""

    def __init__(self, p):
        self.p = p
        self.tracks = []
        self.fixed_mem = []
        self.next_id = 1

    def reset(self):
        self.tracks = []

    def _near_fixed(self, x, y):
        return any(math.hypot(x - fx, y - fy) <= 6.0 for fx, fy in self.fixed_mem)

    def _remember(self, x, y):
        if self._near_fixed(x, y):
            return
        self.fixed_mem.append((x, y))
        if len(self.fixed_mem) > 16:
            self.fixed_mem.pop(0)

    def update(self, blobs, camx, camy, dt):
        p = self.p
        move_px = p.move_thr * p.w
        cands = []
        for ti, t in enumerate(self.tracks):
            px, py = t.wx + t.wvx * dt, t.wy + t.wvy * dt
            gate = p.base_gate + 1.5 * math.hypot(t.wvx, t.wvy) * dt
            for bi, b in enumerate(blobs):
                if hue_diff(b.hue, t.hue) > p.hue_gate:
                    continue
                d = math.hypot(b.x + camx - px, b.y + camy - py)
                if d <= gate:
                    cands.append((d, ti, bi))
        cands.sort()
        used_t, used_b = set(), set()
        for d, ti, bi in cands:
            if ti in used_t or bi in used_b:
                continue
            used_t.add(ti)
            used_b.add(bi)
            t, b = self.tracks[ti], blobs[bi]
            nwx, nwy = b.x + camx, b.y + camy
            ivx, ivy = (nwx - t.wx) / dt, (nwy - t.wy) / dt
            isx, isy = (b.x - t.x) / dt, (b.y - t.y) / dt
            if t.has_vel:
                a = p.vel_alpha
                t.wvx += a * (ivx - t.wvx)
                t.wvy += a * (ivy - t.wvy)
                t.svx += a * (isx - t.svx)
                t.svy += a * (isy - t.svy)
            else:
                t.wvx, t.wvy, t.svx, t.svy = ivx, ivy, isx, isy
                t.has_vel = True
            t.x, t.y, t.wx, t.wy = b.x, b.y, nwx, nwy
            t.w, t.h, t.hue = b.w, b.h, b.hue
            t.sat = 0.7 * t.sat + 0.3 * b.sat
            t.age += 1
            t.miss = 0
            # something that stays put on screen while the world scrolls belongs to the HUD / player
            if math.hypot(t.wvx, t.wvy) >= move_px and math.hypot(t.svx, t.svy) < 0.35 * move_px:
                t.fixed_votes += 1
            else:
                t.fixed_votes = max(0, t.fixed_votes - 1)
            if t.fixed_votes >= 3 and not t.screen_fixed:
                t.screen_fixed = True
                self._remember(t.x, t.y)
        keep = []
        for ti, t in enumerate(self.tracks):
            if ti not in used_t:
                t.miss += 1
                t.wx += t.wvx * dt
                t.wy += t.wvy * dt
                t.x, t.y = t.wx - camx, t.wy - camy
            if t.miss <= p.max_miss:
                keep.append(t)
        self.tracks = keep
        for bi, b in enumerate(blobs):
            if bi in used_b or len(self.tracks) >= p.max_tracks:
                continue
            t = Track(self.next_id, b, camx, camy)
            self.next_id += 1
            if self._near_fixed(t.x, t.y):
                t.screen_fixed = True
            self.tracks.append(t)
        return self.tracks


def classify(t, p):
    """Heuristic class + score in [0,1] (NOT a calibrated probability)."""
    if t.screen_fixed or not t.has_vel or t.age < 2:
        return "UNKNOWN", 0.0
    move_px = p.move_thr * p.w
    ws = math.hypot(t.wvx, t.wvy)
    age_f = min(1.0, t.age / 8.0)
    if (t.age >= 2 and ws >= 2 * move_px) or (t.age >= 3 and ws >= move_px):
        kind, margin = "PROJECTILE", min(1.0, ws / (2 * move_px))
    elif t.age >= p.min_static_age and ws < move_px and not in_zone(t.x, t.y, p):
        kind, margin = "COLLECTIBLE", 1.0 - min(1.0, ws / move_px)
    else:
        return "UNKNOWN", 0.0
    return kind, min(1.0, 0.20 + 0.30 * age_f + 0.25 * t.sat + 0.25 * margin)


def hp_fraction(hsv, roi):
    x, y, w, h = roi
    sub = hsv[y:y + h, x:x + w]
    m = cv2.inRange(sub, (0, 140, 100), (10, 255, 255)) | cv2.inRange(sub, (170, 140, 100), (179, 255, 255))
    cols = (m > 0).sum(axis=0)
    return float((cols >= 0.4 * h).sum()) / w


class Perception:
    def __init__(self, p):
        self.p = p
        self.ego = Ego(p)
        self.tracker = Tracker(p)
        self.ignore_px = [frac_rect(f, p.w, p.h) for f in p.ignore]
        self.prev_gray = None
        self.cam = [0.0, 0.0]
        self.last = (0, 0)

    def process(self, rgb, dt=DT):
        p = self.p
        gray = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)
        hsv = cv2.cvtColor(rgb, cv2.COLOR_RGB2HSV)
        ego = (0, 0, 0.0, 0.0, False)
        if self.prev_gray is not None:
            ego = self.ego.estimate(self.prev_gray, gray, self.last)
            if ego[4]:
                self.cam[0] -= ego[0]
                self.cam[1] -= ego[1]
                self.last = (ego[0], ego[1])
            else:
                self.tracker.reset()
                self.last = (0, 0)
        else:
            self.tracker.reset()
        self.prev_gray = gray
        blobs = detect_blobs(rgb, hsv, p, self.ignore_px)
        tracks = self.tracker.update(blobs, self.cam[0], self.cam[1], dt)
        dets, unknown = [], 0
        for t in tracks:
            if t.miss:
                continue
            kind, conf = classify(t, p)
            if kind == "UNKNOWN":
                unknown += 0 if t.screen_fixed else 1
                continue
            dets.append(dict(id=t.id, kind=kind, conf=conf, x=t.x, y=t.y, w=t.w, h=t.h,
                             wv=(t.wvx, t.wvy), sv=(t.svx, t.svy), age=t.age))
        return dict(ego=ego, dets=dets, unknown=unknown,
                    hp=hp_fraction(hsv, frac_rect(p.hp_roi, p.w, p.h)))


# --------------------------------------------------------------------------- synthetic scenes
class Scene:
    """Scrolling dungeon-like world with sub-pixel camera motion, bullets, coins, decorations,
    world-static sparks, a screen-fixed player sprite and HUD, sensor noise, and one room-cut."""

    COLORS = [(255, 60, 60), (255, 0, 200), (255, 220, 0), (0, 255, 255)]

    def __init__(self, p, seed, n, cut_at):
        self.p, self.n, self.cut_at = p, n, cut_at
        r = self.r = np.random.default_rng(seed)
        self.WW, self.WH = 3600, 2000
        T = 24
        base = r.integers(22, 85, (self.WH // T + 1, self.WW // T + 1, 3)).astype(np.float32)
        base = 0.65 * base.mean(axis=2, keepdims=True) + 0.35 * base      # desaturated floor
        world = np.kron(base.astype(np.uint8), np.ones((T, T, 1), np.uint8))[: self.WH, : self.WW]
        noise = r.integers(-4, 5, (self.WH, self.WW, 1), dtype=np.int16)
        self.world = np.ascontiguousarray(np.clip(world.astype(np.int16) + noise, 0, 255).astype(np.uint8))
        self.statics = []
        for kind, color, rad, count in (("coin", (255, 200, 0), 6, 14), ("orb", (40, 140, 255), 5, 14),
                                        ("deco", (230, 40, 60), 5, 17)):
            for _ in range(count):
                wx, wy = int(r.integers(900, 2700)), int(r.integers(600, 1400))
                cv2.circle(self.world, (wx, wy), rad, color, -1, cv2.LINE_AA)
                self.statics.append((wx, wy, kind))
        self.ign = [frac_rect(f, p.w, p.h) for f in p.ignore]
        self.cam = np.array([2300.0, 1000.0])
        self.vel = np.zeros(2)
        self.seg_left = 0
        self.bullets, self.sparks, self.vis = [], [], {}
        self.next_bid = 1
        self.hp = 0.6
        self.t = 0

    def _segment(self):
        r = self.r
        if self.t < 40:
            speed, ang, self.seg_left = 4.2, 0.6, 40
        else:
            speed = float(r.choice([0.0, 0.0, 2.6, 4.1, 5.7]))
            ang = float(r.uniform(0, 2 * math.pi))
            self.seg_left = int(r.integers(15, 45))
        self.vel = np.array([speed * math.cos(ang), speed * math.sin(ang)])

    def step(self):
        r, p = self.r, self.p
        W, H = p.w, p.h
        cut = self.t == self.cut_at
        prev_cam = self.cam.copy()
        if self.seg_left <= 0:
            self._segment()
        self.seg_left -= 1
        self.cam = self.cam + self.vel
        if cut:
            self.cam = np.array([1300.0 + r.uniform(-100, 100), 1100.0 + r.uniform(-100, 100)])
            self.bullets, self.sparks, self.vis = [], [], {}
        self.cam[0] = np.clip(self.cam[0], W / 2 + 12, self.WW - W / 2 - 14)
        self.cam[1] = np.clip(self.cam[1], H / 2 + 12, self.WH - H / 2 - 14)
        tl = self.cam - np.array([W / 2.0, H / 2.0])

        for b in self.bullets:
            b["x"] += b["vx"]
            b["y"] += b["vy"]
            b["life"] -= 1
        self.bullets = [b for b in self.bullets if b["life"] > 0]
        if len(self.bullets) < 7 and r.random() < 0.15:
            ang = r.uniform(0, 2 * math.pi)
            sx = self.cam[0] + 560 * math.cos(ang)
            sy = self.cam[1] + 340 * math.sin(ang)
            aim = math.atan2(self.cam[1] + r.uniform(-60, 60) - sy,
                             self.cam[0] + r.uniform(-60, 60) - sx) + r.normal(0, 0.15)
            spd = r.uniform(4.5, 9.0)
            self.bullets.append(dict(id=self.next_bid, x=sx, y=sy, vx=spd * math.cos(aim), vy=spd * math.sin(aim),
                                     life=int(r.integers(90, 150)), rad=float(r.choice([3.5, 4.5, 5.5])),
                                     col=self.COLORS[int(r.integers(0, 4))]))
            self.next_bid += 1
        self.sparks = [s for s in self.sparks if s["life"] > 0]
        if r.random() < 0.10:      # world-static, 2-frame hit sparks
            self.sparks.append(dict(x=tl[0] + r.uniform(0.3 * W, 0.7 * W), y=tl[1] + r.uniform(0.2 * H, 0.9 * H), life=2))

        x0, y0 = int(math.floor(tl[0])), int(math.floor(tl[1]))
        fx, fy = tl[0] - x0, tl[1] - y0
        crop = self.world[y0:y0 + H + 2, x0:x0 + W + 2]
        M = np.float32([[1, 0, fx], [0, 1, fy]])
        view = cv2.warpAffine(crop, M, (W, H), flags=cv2.INTER_LINEAR | cv2.WARP_INVERSE_MAP,
                              borderMode=cv2.BORDER_REPLICATE)
        view = np.ascontiguousarray(view)

        def circ(x, y, rad, col):
            cv2.circle(view, (int(round(x * 16)), int(round(y * 16))), int(round(rad * 16)), col, -1, cv2.LINE_AA, 4)

        for b in self.bullets:
            circ(b["x"] - tl[0], b["y"] - tl[1], b["rad"], b["col"])
        for s in self.sparks:
            circ(s["x"] - tl[0], s["y"] - tl[1], 4.0, (255, 240, 120))
            s["life"] -= 1
        # screen-fixed player sprite and HUD
        cv2.rectangle(view, (W // 2 - 11, H // 2 - 15), (W // 2 + 10, H // 2 + 14), (60, 110, 235), -1)
        hx, hy, hw, hh = frac_rect(p.hp_roi, W, H)
        cv2.rectangle(view, (hx, hy), (hx + hw - 1, hy + hh - 1), (70, 12, 12), -1)
        cv2.rectangle(view, (hx, hy), (hx + int(round(hw * self.hp)) - 1, hy + hh - 1), (220, 30, 40), -1)
        cv2.circle(view, (110, 340), 60, (120, 120, 120), 3, cv2.LINE_AA)
        cv2.circle(view, (110, 340), 22, (255, 140, 0), -1, cv2.LINE_AA)
        cv2.circle(view, (860, 330), 45, (255, 120, 0), -1, cv2.LINE_AA)
        cv2.circle(view, (W // 2, 18), 6, (255, 200, 0), -1, cv2.LINE_AA)     # HUD icon outside the ignore zones
        frame = view.astype(np.float32) * (1.0 + r.uniform(-0.03, 0.03)) + r.normal(0, 2.0, view.shape).astype(np.float32)
        frame = np.clip(frame, 0, 255).astype(np.uint8)

        def vis_ok(sx, sy):
            return 10 <= sx <= W - 10 and 10 <= sy <= H - 10 and not any(
                ix <= sx < ix + iw and iy <= sy < iy + ih for ix, iy, iw, ih in self.ign)

        def upd(key, ok):
            self.vis[key] = (self.vis.get(key, 0) + 1) if ok else 0
            return self.vis[key]

        gt_b = []
        for b in self.bullets:
            sx, sy = b["x"] - tl[0], b["y"] - tl[1]
            gt_b.append(dict(x=sx, y=sy, vis=upd(("b", b["id"]), vis_ok(sx, sy))))
        gt_s = []
        for i, (wx, wy, kind) in enumerate(self.statics):
            sx, sy = wx - tl[0], wy - tl[1]
            gt_s.append(dict(x=sx, y=sy, kind=kind, vis=upd(("s", i), vis_ok(sx, sy)), zone=in_zone(sx, sy, p)))
        gt = dict(cut=cut, shift=(-(self.cam[0] - prev_cam[0]), -(self.cam[1] - prev_cam[1])),
                  bullets=gt_b, statics=gt_s, sparks=[(s["x"] - tl[0], s["y"] - tl[1]) for s in self.sparks],
                  fixed=[(W / 2.0, H / 2.0), (W / 2.0, 18.0)])
        self.t += 1
        return frame, gt


def nearest_kind(d, gt, tol=10.0):
    best, label = tol, "none"
    pools = [("bullet", [(b["x"], b["y"]) for b in gt["bullets"]]),
             ("spark", gt["sparks"]),
             ("fixed", gt["fixed"])]
    for s in gt["statics"]:
        pools.append((s["kind"], [(s["x"], s["y"])]))
    for name, pts in pools:
        for x, y in pts:
            dist = math.hypot(d["x"] - x, d["y"] - y)
            if dist <= best:
                best, label = dist, name
    return label


def evaluate(p, seed, n=420, cut_at=210):
    sc = Scene(p, seed, n, cut_at)
    per = Perception(p)
    S = dict(ego_n=0, ego_w1=0, ego_exact=0, ego_err=0.0, cut_n=0, cut_flag=0,
             pr_tp=0, pr_fn=0, pd_tot=0, pd_kind={}, co_tp=0, co_fn=0, cd_tot=0, cd_kind={})
    for t in range(n):
        frame, gt = sc.step()
        out = per.process(frame)
        if t > 0:
            e = out["ego"]
            if gt["cut"]:
                S["cut_n"] += 1
                S["cut_flag"] += int(not e[4])
            else:
                tx, ty = gt["shift"]
                err = max(abs(e[0] - tx), abs(e[1] - ty))
                S["ego_n"] += 1
                S["ego_err"] += err
                S["ego_w1"] += int(err <= 1.0)
                S["ego_exact"] += int(err <= 0.5)
        pd = [d for d in out["dets"] if d["kind"] == "PROJECTILE"]
        cd = [d for d in out["dets"] if d["kind"] == "COLLECTIBLE"]
        for b in gt["bullets"]:
            if b["vis"] >= 6:
                hit = any(math.hypot(d["x"] - b["x"], d["y"] - b["y"]) <= 7 for d in pd)
                S["pr_tp" if hit else "pr_fn"] += 1
        for s in gt["statics"]:
            if s["kind"] in ("coin", "orb") and s["vis"] >= 6 and not s["zone"]:
                hit = any(math.hypot(d["x"] - s["x"], d["y"] - s["y"]) <= 7 for d in cd)
                S["co_tp" if hit else "co_fn"] += 1
        for d in pd:
            k = nearest_kind(d, gt)
            S["pd_tot"] += 1
            S["pd_kind"][k] = S["pd_kind"].get(k, 0) + 1
        for d in cd:
            k = nearest_kind(d, gt)
            S["cd_tot"] += 1
            S["cd_kind"][k] = S["cd_kind"].get(k, 0) + 1
    return S


def merge(a, b):
    for k, v in b.items():
        if isinstance(v, dict):
            for kk, vv in v.items():
                a.setdefault(k, {})
                a[k][kk] = a[k].get(kk, 0) + vv
        else:
            a[k] = a.get(k, 0) + v
    return a


def hp_test(p):
    res = []
    for fill in (0.25, 0.6, 1.0):
        img = np.full((p.h, p.w, 3), 40, np.uint8)
        x, y, w, h = frac_rect(p.hp_roi, p.w, p.h)
        cv2.rectangle(img, (x, y), (x + w - 1, y + h - 1), (70, 12, 12), -1)
        cv2.rectangle(img, (x, y), (x + int(round(w * fill)) - 1, y + h - 1), (220, 30, 40), -1)
        hsv = cv2.cvtColor(img, cv2.COLOR_RGB2HSV)
        res.append((fill, hp_fraction(hsv, (x, y, w, h))))
    return res


def pct(a, b):
    return 100.0 * a / b if b else float("nan")


def main():
    p = P()
    tot = {}
    for seed in (11, 23, 37):
        s = evaluate(p, seed)
        merge(tot, s)
        print(f"seed {seed}: bullets tp/fn {s['pr_tp']}/{s['pr_fn']}  coins+orbs tp/fn {s['co_tp']}/{s['co_fn']}  "
              f"ego<=1px {pct(s['ego_w1'], s['ego_n']):.1f}%")
    ego_w1 = pct(tot["ego_w1"], tot["ego_n"])
    ego_ex = pct(tot["ego_exact"], tot["ego_n"])
    cut = pct(tot["cut_flag"], tot["cut_n"])
    pr_rec = pct(tot["pr_tp"], tot["pr_tp"] + tot["pr_fn"])
    pr_prec = pct(tot["pd_kind"].get("bullet", 0), tot["pd_tot"])
    co_rec = pct(tot["co_tp"], tot["co_tp"] + tot["co_fn"])
    co_prec = pct(tot["cd_kind"].get("coin", 0) + tot["cd_kind"].get("orb", 0), tot["cd_tot"])
    hp = hp_test(p)
    hp_err = max(abs(a - b) for a, b in hp)
    print("\n=== synthetic-scene results (3 seeds x 420 frames) ===")
    print(f"camera motion : within 1px {ego_w1:.1f}%  exact {ego_ex:.1f}%  mean err {tot['ego_err'] / tot['ego_n']:.2f}px  "
          f"room-cut flagged invalid {tot['cut_flag']}/{tot['cut_n']}")
    print(f"projectiles   : recall {pr_rec:.1f}% ({tot['pr_tp']}/{tot['pr_tp'] + tot['pr_fn']})  "
          f"precision {pr_prec:.1f}% ({tot['pd_kind'].get('bullet', 0)}/{tot['pd_tot']})  detections by nearest GT: {tot['pd_kind']}")
    print(f"collectibles  : recall {co_rec:.1f}% ({tot['co_tp']}/{tot['co_tp'] + tot['co_fn']})  "
          f"precision(coin/orb only) {co_prec:.1f}% ({tot['cd_kind'].get('coin', 0) + tot['cd_kind'].get('orb', 0)}/{tot['cd_tot']})  "
          f"detections by nearest GT: {tot['cd_kind']}")
    print("hp bar        : " + ", ".join(f"true {a:.2f} -> est {b:.2f}" for a, b in hp))
    checks = {
        "ego within 1px >= 97%": ego_w1 >= 97.0,
        "room cut flagged >= 90%": cut >= 90.0,
        "projectile recall >= 85%": pr_rec >= 85.0,
        "projectile precision >= 90%": pr_prec >= 90.0,
        "collectible recall >= 85%": co_rec >= 85.0,
        "hp error <= 0.06": hp_err <= 0.06,
    }
    for k, v in checks.items():
        print(("PASS  " if v else "FAIL  ") + k)
    print("NOTE: 'decoration' detections are expected false positives for the collectible class "
          "(static saturated scenery is indistinguishable from coins without a learned detector).")
    return 0 if all(checks.values()) else 1


if __name__ == "__main__":
    sys.exit(main())
