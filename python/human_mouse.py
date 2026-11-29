#!/usr/bin/env python3
"""HumanMouseDriver (Python port) -- moves the mouse like a person, not a script.

A faithful port of HumanMouseDriver.java (v2.2). Same one-action-per-line
script format, same motor model, same numbers -- so one script works with
either driver. Uses pynput for mouse and keyboard (direct position control,
cross-platform) and Pillow for screenshots.

Model (from SigmaDrift / nothingtoseehere / ghost-cursor, re-implemented
from first principles, no copied code):
  - Fitts's law timing: MT = a + b*log2(D/W + 1), a/b jittered per session.
  - Sigma-lognormal velocity pulse: peak velocity at 32-38% of the move,
    sharp rise, long deceleration tail. Never constant velocity.
  - Submovement structure: primary stroke covers 85-93% (undershoot),
    102-108% (overshoot, ~15%, only for moves over ~90px), or lands
    cleanly (~12%). Then 0-2 short corrective glides, never snaps.
  - Path: lognormal progress + curvature term (peak at 40% of the
    stroke), low-frequency sinusoidal wobble, gentle Ornstein-Uhlenbeck
    drift, signal-dependent noise. NO rapid tremor: an 8-12 Hz sine,
    rounded to whole pixels, flips the cursor between adjacent pixels
    and reads on video as shivering, so it was removed (v2.1).
  - Timing: gamma-distributed sample intervals, Markov tempo state
    (fast clusters with fast, slow with slow), a slow practice effect
    (the session starts careful and gets faster).
  - Clicks: Gaussian landing point, arrival-to-press pause, lognormal
    press hold, 1-2px drift during the press.
  - Typing: lognormal gaps, bigram bursts, rare hesitations, rare
    typo+backspace (digits only, never the name).
  - Scrolling: bursts of 2-4 notches, accelerate-cruise-decelerate
    spacing, read pauses, occasional overshoot-and-correct.
  - Circles: sloppy ellipses, random entry angle, breathing radius,
    varying angular speed, sometimes a 270-degree arc or a retrace.
  - Fidget: stateful modes (circle / drift / wiggle), intensifying
    with wait length, quick jerky mover, never the full aimed move.
  - Rest means PERFECTLY STILL (v2.2): wait, rest, readpause,
    buildwait, the reaction pause and the click dwell do not move the
    cursor at all. A real hand resting on a mouse that is not being
    touched does not move the cursor.

Script actions (one per line, '#' comments and blank lines ignored):
  move x y [w]        aimed move to a point (w = target width, default 80)
  click x y [w]       aimed move + click
  clickat x y [w]     alias for click
  clickbox x1 y1 x2 y2            click a Gaussian point inside a box
  clickboxm x1 y1 x2 y2           same, with a 15% misclick first
  jump x y            aimed move (v1 compatibility; same natural move)
  rclick x y [w]      aimed move + right click
  fidget ms           stateful idle fidgeting for ms
  circle cx cy r loops  sloppy highlight ellipse around a point
  wheel n             scroll n notches in bursts with read pauses
  wait ms             rest in place (perfectly still)
  rest [ms]           variable rest, lognormal around ms (default 1000)
  readpause [ms]      reading pause 0.5-5s (default base 1500)
  buildwait [ms]      build wait, lognormal around ms (default 9500)
  park x y            slow wander to a neutral spot, then rest
  type <text>         human typing (lognormal gaps, bigram bursts)
  typeslow <text>     slow typing (the name; no typos, no bursts)
  key <k>             key press (C+/S+/A+ modifiers, ENTER, F6, ...)
  press / release     mouse button down / up
  pastefile <path>    paste a file's contents via the clipboard
  shot <path>         screenshot (Pillow ImageGrab, mss fallback)

Cross-platform: pynput works on Windows, macOS and Linux with just a
Python install. No OS-specific code anywhere in here.

Install: pip install -r requirements.txt
  (On Debian/Ubuntu, use a venv, or pip install --break-system-packages.)
Run:     python human_mouse.py <script>
         (Linux headless/VM: run on a display, e.g. DISPLAY=:99)
Debug:   HUMAN_MOUSE_DEBUG=1 prints per-move Fitts diagnostics.
"""

import math
import os
import random
import sys
import time

from pynput.keyboard import Controller as KeyboardController, Key
from pynput.mouse import Button, Controller as MouseController

RNG = random.Random()
MOUSE = MouseController()
KEYBOARD = KeyboardController()
DEBUG = os.environ.get("HUMAN_MOUSE_DEBUG") is not None

# Per-session Fitts constants, jittered +/-20% each run.
FITTS_A = 62 * (1 + (RNG.random() - 0.5) * 0.4)
FITTS_B = 152 * (1 + (RNG.random() - 0.5) * 0.4)
# Markov tempo state: fast moves cluster with fast, slow with slow.
MARKOV_TEMPO = 1.0
MOVE_COUNT = 0

# Current cursor position (tracked so the model knows where it is).
# Set from the real cursor position at startup; the Java driver assumes
# the screen centre instead.
CUR_X = 640
CUR_Y = 360

BIGRAMS = {
    "th", "he", "in", "er", "an", "re", "on", "at", "en", "nd", "ti",
    "es", "or", "te", "of", "ed", "is", "it", "al", "ar", "st", "to",
    "nt", "ng", "se", "ha", "as", "ou", "io", "le", "ve", "co", "me",
    "de", "hi", "ri", "ro", "ic", "ne", "ea", "ce", "li", "ch", "ll",
    "be", "ma", "si", "om", "ur", "ca", "el", "ta", "la", "ee", "oo",
    "ss", "tt", "mm", "nn", "pp", "rr", "dd", "ff", "gg",
}


def now_ms():
    """Monotonic clock in milliseconds (for durations, not wall time)."""
    return time.monotonic() * 1000.0


def sleep_ms(ms):
    if ms <= 0:
        return
    time.sleep(ms / 1000.0)


def jround(x):
    """Round to the nearest integer, halves up -- like Java Math.round."""
    return int(math.floor(x + 0.5))


# ---------- distributions ----------

def normal_cdf(z):
    return 0.5 * (1.0 + math.erf(z / math.sqrt(2.0)))


def lognormal_cdf(t, mu, sigma):
    if t <= 0:
        return 0.0
    return normal_cdf((math.log(t) - mu) / sigma)


def lognormal_pdf(t, mu, sigma):
    if t <= 0:
        return 0.0
    z = (math.log(t) - mu) / sigma
    return math.exp(-z * z / 2.0) / (t * sigma * math.sqrt(2.0 * math.pi))


def lognormal_sample(mu, sigma):
    return math.exp(mu + sigma * RNG.gauss(0, 1))


def exp_sample(mean):
    return -mean * math.log(1.0 - RNG.random())


# Inter-sample interval, Gamma(shape 3.5, mean 7.8ms) approximated by
# a clamped normal with the same mean and sd (sqrt(3.5)*2.23 = 4.17).
def gamma_dt():
    return max(2.0, min(25.0, 7.8 * (1.0 + 0.53 * RNG.gauss(0, 1))))


# ---------- tempo ----------

def tempo():
    # Practice effect: the session starts careful and gets faster.
    # Kept narrow so a ~200px move stays near the 300-400ms band.
    practice = 1.05 - 0.10 * min(1.0, MOVE_COUNT / 25.0)
    return MARKOV_TEMPO * practice


def update_tempo():
    global MARKOV_TEMPO, MOVE_COUNT
    MARKOV_TEMPO += RNG.gauss(0, 1) * 0.06
    MARKOV_TEMPO += (1.0 - MARKOV_TEMPO) * 0.10  # mean reversion
    MARKOV_TEMPO = max(0.85, min(1.25, MARKOV_TEMPO))
    MOVE_COUNT += 1


# ---------- rest / drift ----------

# Rest: the cursor stays PERFECTLY STILL. No drift, no tremor, no
# micro-movement at all. A real hand resting on a mouse that is not
# being touched does not move the cursor, and any sub-pixel wander
# rounded to whole pixels reads on video as trembling. When the
# script wants movement while waiting it uses fidget or circle;
# this function is only ever called for a rest.
def micro_drift(ms):
    if ms <= 0:
        return
    sleep_ms(ms)


# Reaction time before an aimed move: ~200-300ms of near-zero
# movement (ex-Gaussian: 180 + N(0,30) + Exp(50)). Never under 100ms.
def reaction():
    rt = 180 + 30 * RNG.gauss(0, 1) + exp_sample(50)
    rt = max(150, min(400, rt))
    micro_drift(rt)


# ---------- the aimed move ----------

# The one natural aimed move. Fitts-timed, sigma-lognormal velocity
# pulse, primary stroke + 0-2 short corrective glides. The cursor is
# always seen travelling; it never teleports and never zips in a blur.
def aim_move(tx, ty, target_w):
    global CUR_X, CUR_Y
    reaction()
    sx, sy = CUR_X, CUR_Y
    dx, dy = tx - sx, ty - sy
    dist = math.hypot(dx, dy)
    if dist < 3:
        CUR_X, CUR_Y = tx, ty
        return
    w = target_w if target_w > 0 else 80
    id_ = math.log2(dist / w + 1)
    mt = (FITTS_A + FITTS_B * id_) * math.exp(0.08 * RNG.gauss(0, 1))
    mt = max(80, mt) * tempo()
    # Primary stroke coverage: undershoot most of the time, overshoot
    # ~15% (only for moves over ~90px), clean landing ~12%.
    reach = 1.0
    overshoot = False
    roll = RNG.random()
    if dist > 90 and roll < 0.15:
        reach = 1.02 + RNG.random() * 0.06
        overshoot = True
    elif roll < 0.27:
        reach = 1.0
    else:
        reach = 0.85 + RNG.random() * 0.08
    # Lognormal pulse: peak velocity at 32-38% of the move.
    sigma = 0.18 + RNG.random() * 0.10
    peak_t = mt * (0.32 + RNG.random() * 0.06)
    mu = math.log(peak_t) + sigma * sigma
    ux, uy = dx / dist, dy / dist
    px, py = -uy, ux
    theta = math.atan2(dy, dx)
    # Vertical moves curve more than horizontal ones.
    dir_factor = 0.5 + 0.8 * abs(math.sin(theta)) - 0.15 * abs(math.cos(theta))
    curv_amp = dist * 0.025 * dir_factor * RNG.gauss(0, 1)
    wob_amp = 1.0 + RNG.random() * 2.0
    wob_freq = 1.0 + RNG.random()
    wob_phase = RNG.random() * 2 * math.pi
    # No rapid tremor on the move path: an 8-12 Hz sine, rounded to
    # whole pixels every sample, flips the cursor between adjacent
    # pixels and reads on video as shivering. The path gets its
    # character from the wobble and the OU drift below, both slow.
    ou_a = 0.0
    ou_p = 0.0
    t0 = now_ms()
    move_start = t0
    while True:
        t = now_ms() - t0
        if t >= mt:
            break
        s = lognormal_cdf(t, mu, sigma)
        if s >= 0.995:
            break
        speed = reach * dist * lognormal_pdf(t, mu, sigma)
        dt_ms = gamma_dt()
        dt_sec = dt_ms / 1000.0
        # Ornstein-Uhlenbeck drift, per axis (along / perpendicular).
        # Small diffusion (0.5): gentle path variation, not jitter.
        ou_a += -3.5 * ou_a * dt_sec + 0.5 * math.sqrt(dt_sec) * RNG.gauss(0, 1)
        ou_p += -3.5 * ou_p * dt_sec + 0.5 * math.sqrt(dt_sec) * RNG.gauss(0, 1)
        # Curvature term, normalised to peak 1.0 at s = 0.4.
        curv = curv_amp * (s * s * (1 - s) ** 3) / 0.03456
        wob = wob_amp * math.sin(2 * math.pi * wob_freq * s + wob_phase)
        sdn_a = 0.04 * speed * RNG.gauss(0, 1)
        sdn_p = 0.04 * speed * RNG.gauss(0, 1)
        along = s * reach * dist + ou_a + sdn_a
        lat = curv + wob + ou_p + sdn_p
        MOUSE.position = (jround(sx + ux * along + px * lat),
                          jround(sy + uy * along + py * lat))
        sleep_ms(dt_ms)
    # Primary endpoint, exact. Overshoot gets a lateral component.
    end_lat = (1 if RNG.random() < 0.5 else -1) * (3 + RNG.random() * 5) if overshoot else 0
    ex = jround(sx + ux * reach * dist + px * end_lat)
    ey = jround(sy + uy * reach * dist + py * end_lat)
    MOUSE.position = (ex, ey)
    CUR_X, CUR_Y = ex, ey
    # Corrective submovements: short smooth glides, never snaps.
    # A correction is needed when the primary missed by more than
    # ~1.5px; a second fine adjustment happens ~25% of the time
    # even when the remaining error is tiny (SigmaDrift's second
    # correction), so a 1px landing error does not trigger a fuss.
    corrections = 0
    rem = math.hypot(tx - CUR_X, ty - CUR_Y)
    while corrections < 2:
        need = rem > 1.5
        fine_tune = corrections == 1 and rem > 0.5 and RNG.random() < 0.25
        if not need and not fine_tune:
            break
        sleep_ms(max(30, min(120, lognormal_sample(math.log(60), 0.3))))
        glide_correct(tx, ty, 80 + RNG.randrange(70))
        corrections += 1
        rem = math.hypot(tx - CUR_X, ty - CUR_Y)
    sleep_ms(max(30, min(80, lognormal_sample(math.log(55), 0.3))))
    update_tempo()
    if DEBUG:
        dur = int(now_ms() - move_start)
        print(f"[aim] D={dist:.0f} W={w:.0f} ID={id_:.2f} MT={mt:.0f} "
              f"reach={reach:.2f} corr={corrections} actual={dur}ms", flush=True)


# One corrective submovement: a short smooth glide (3-6 steps,
# 80-150ms) with an early velocity peak. Never a snap.
def glide_correct(tx, ty, dur_ms):
    global CUR_X, CUR_Y
    sx, sy = CUR_X, CUR_Y
    dx, dy = tx - sx, ty - sy
    dist = math.hypot(dx, dy)
    if dist < 0.5:
        return
    steps = 3 + RNG.randrange(4)
    start = now_ms()
    for i in range(1, steps + 1):
        t = i / steps
        tw = t ** 0.75  # time warp: peak velocity early
        e = tw * tw * (3 - 2 * tw)
        MOUSE.position = (int(sx + dx * e), int(sy + dy * e))
        elapsed = now_ms() - start
        sleep = dur_ms * t - elapsed
        if sleep > 0:
            sleep_ms(sleep)
    fx = tx + RNG.randrange(3) - 1
    fy = ty + RNG.randrange(3) - 1
    MOUSE.position = (fx, fy)
    CUR_X, CUR_Y = fx, fy


# Short smooth glide with no reaction time (circle entries, wanders).
def glide_to(tx, ty, dur_ms):
    global CUR_X, CUR_Y
    sx, sy = CUR_X, CUR_Y
    dist = math.hypot(tx - sx, ty - sy)
    if dist < 3:
        CUR_X, CUR_Y = tx, ty
        return
    steps = 8 + RNG.randrange(6)
    start = now_ms()
    for i in range(1, steps + 1):
        t = i / steps
        tw = t ** 0.8
        e = tw * tw * (3 - 2 * tw)
        MOUSE.position = (int(sx + (tx - sx) * e), int(sy + (ty - sy) * e))
        elapsed = now_ms() - start
        sleep = dur_ms * t - elapsed
        if sleep > 2:
            sleep_ms(sleep)
    CUR_X, CUR_Y = tx, ty


# Quick jerky mover for fidgets and wanders: 3-5 uneven steps, no
# overshoot correction, lands within +/-3px. Never the full aimMove.
def jerk_move(tx, ty):
    global CUR_X, CUR_Y
    sx, sy = CUR_X, CUR_Y
    dist = math.hypot(tx - sx, ty - sy)
    if dist < 3:
        CUR_X, CUR_Y = tx, ty
        return
    steps = 3 + RNG.randrange(3)
    fracs = [0.5 + RNG.random() for _ in range(steps)]
    total = sum(fracs)
    acc = 0.0
    for i in range(steps):
        acc += fracs[i] / total
        MOUSE.position = (int(sx + (tx - sx) * acc), int(sy + (ty - sy) * acc))
        sleep_ms(8 + RNG.randrange(8))
    fx = tx + RNG.randrange(7) - 3
    fy = ty + RNG.randrange(7) - 3
    MOUSE.position = (fx, fy)
    CUR_X, CUR_Y = fx, fy


# ---------- clicks ----------

def click():
    global CUR_X, CUR_Y
    # Arrival-to-press pause (the decision): 40-250ms, never ~10ms.
    dwell = lognormal_sample(math.log(110), 0.45)
    micro_drift(max(40, min(250, dwell)))
    MOUSE.press(Button.left)
    # Press hold, lognormal around ~100ms, with a 1-2px drift.
    hold = lognormal_sample(math.log(95), 0.20)
    hold = max(60, min(120, hold))
    dir_x = 1 if RNG.random() < 0.5 else -1
    dir_y = 1 if RNG.random() < 0.5 else -1
    start = now_ms()
    steps = 2 + RNG.randrange(2)
    for _ in range(steps):
        sleep_ms(hold / steps)
        CUR_X += dir_x * (1 if RNG.random() < 0.5 else 0)
        CUR_Y += dir_y * (1 if RNG.random() < 0.5 else 0)
        MOUSE.position = (CUR_X, CUR_Y)
    elapsed = now_ms() - start
    if elapsed < hold:
        sleep_ms(hold - elapsed)
    MOUSE.release(Button.left)
    sleep_ms(max(50, min(180, lognormal_sample(math.log(100), 0.3))))


def rclick():
    dwell = lognormal_sample(math.log(110), 0.45)
    micro_drift(max(40, min(250, dwell)))
    MOUSE.press(Button.right)
    hold = lognormal_sample(math.log(95), 0.20)
    hold = max(60, min(120, hold))
    sleep_ms(hold)
    MOUSE.release(Button.right)
    sleep_ms(max(50, min(180, lognormal_sample(math.log(100), 0.3))))


# Click a point inside a box, drawn from a Gaussian centred on the
# button and clamped to the box -- never uniform across the box, and
# never the same pixel twice. With allow_miss, 15% of the time the
# first click lands 8-18px above or below the box, then it corrects.
def click_box(x1, y1, x2, y2, allow_miss):
    cx = (x1 + x2) // 2
    cy = (y1 + y2) // 2
    w = x2 - x1
    h = y2 - y1
    if allow_miss and RNG.random() < 0.15:
        if DEBUG:
            print("[misclick] first click missed the box", flush=True)
        mx = x1 + RNG.randrange(w + 1)
        my = (y1 - (8 + RNG.randrange(10)) if RNG.random() < 0.5
              else y2 + (8 + RNG.randrange(10)))
        aim_move(mx, my, w)
        click()
        sleep_ms(max(250, min(600, lognormal_sample(math.log(380), 0.3))))
    px = jround(cx + RNG.gauss(0, 1) * (w / 6.0))
    py = jround(cy + RNG.gauss(0, 1) * (h / 6.0))
    px = max(x1, min(x2, px))
    py = max(y1, min(y2, py))
    aim_move(px, py, w)
    click()


# ---------- fidget ----------

# Stateful fidgeting: stay in one mode (circle / drift / wiggle) for
# a stretch, and fidget harder the longer the wait goes on.
def fidget(ms):
    global CUR_X, CUR_Y
    start = now_ms()
    end = start + ms
    mode = RNG.randrange(3)
    mode_start = start
    while now_ms() < end:
        frac = (now_ms() - start) / ms
        intensity = 1.0 + 0.8 * frac
        if (now_ms() - mode_start > 600 + RNG.randrange(900)
                and RNG.random() < 0.5):
            mode = RNG.randrange(3)
            mode_start = now_ms()
        if mode == 0:
            rad = int((8 + RNG.randrange(14)) * intensity)
            steps = 10 + RNG.randrange(8)
            ccx, ccy = CUR_X, CUR_Y
            a0 = RNG.random() * 2 * math.pi
            for i in range(steps + 1):
                a = a0 + 2 * math.pi * i / steps
                MOUSE.position = (ccx + int(math.cos(a) * rad),
                                  ccy + int(math.sin(a) * rad))
                sleep_ms(12 + RNG.randrange(14))
            CUR_X = ccx + int(math.cos(a0) * rad)
            CUR_Y = ccy + int(math.sin(a0) * rad)
        elif mode == 1:
            nx = CUR_X + int((RNG.randrange(41) - 20) * intensity)
            ny = CUR_Y + int((RNG.randrange(31) - 15) * intensity)
            jerk_move(nx, ny)
            sleep_ms(60 + RNG.randrange(120))
        else:
            for _ in range(4 + RNG.randrange(4)):
                MOUSE.position = (CUR_X + RNG.randrange(7) - 3,
                                  CUR_Y + RNG.randrange(7) - 3)
                sleep_ms(30 + RNG.randrange(40))
        sleep_ms(80 + RNG.randrange(200))


# ---------- sloppy highlight circle ----------

# Circle widely around a point as if highlighting it. Random entry
# angle, elliptical, breathing radius, varying angular speed,
# sometimes only a 270-degree arc, sometimes a partial retrace.
# Never a geometrically perfect loop.
def circle(cx, cy, radius, loops):
    global CUR_X, CUR_Y
    rx = radius * (0.85 + RNG.random() * 0.30)
    ry = radius * (0.85 + RNG.random() * 0.30)
    entry = RNG.random() * 2 * math.pi
    ex = cx + int(math.cos(entry) * rx)
    ey = cy + int(math.sin(entry) * ry)
    glide_to(ex, ey, 200 + RNG.randrange(150))
    total_angle = loops * 2 * math.pi
    if RNG.random() < 0.25:
        total_angle = max(1.5 * math.pi,
                          (loops - 1) * 2 * math.pi + 1.5 * math.pi)
    phase1 = RNG.random() * 2 * math.pi
    phase2 = RNG.random() * 2 * math.pi
    steps = 40 * loops
    angle = entry
    for i in range(1, steps + 1):
        frac = i / steps
        # Warped progress: angular speed varies by about +/-38%.
        wfrac = frac + 0.03 * math.sin(2 * math.pi * frac * 2 + phase1)
        a = entry + total_angle * wfrac
        breathe = (1 + 0.12 * math.sin(2 * a + phase1)
                   + 0.05 * math.sin(5 * a + phase2))
        MOUSE.position = (cx + int(math.cos(a) * rx * breathe),
                          cy + int(math.sin(a) * ry * breathe))
        sleep_ms(12 + RNG.randrange(10))
        angle = a
    CUR_X = cx + int(math.cos(angle) * rx)
    CUR_Y = cy + int(math.sin(angle) * ry)
    if RNG.random() < 0.3:
        back = (60 + RNG.randrange(60)) * math.pi / 180.0
        start_a = angle
        bsteps = 8 + RNG.randrange(6)
        for i in range(1, bsteps + 1):
            a = start_a - back * i / bsteps
            breathe = (1 + 0.12 * math.sin(2 * a + phase1)
                       + 0.05 * math.sin(5 * a + phase2))
            MOUSE.position = (cx + int(math.cos(a) * rx * breathe),
                              cy + int(math.sin(a) * ry * breathe))
            sleep_ms(12 + RNG.randrange(10))
        CUR_X = cx + int(math.cos(start_a - back) * rx)
        CUR_Y = cy + int(math.sin(start_a - back) * ry)
    sleep_ms(150 + RNG.randrange(200))


# ---------- scrolling ----------

# Scroll in bursts of 2-4 notches with accelerate-cruise-decelerate
# spacing, read pauses between bursts, and an occasional overshoot
# of 1-2 notches followed by a small corrective scroll back.
def wheel(notches):
    # pynput: positive dy scrolls up; Java's wheel(1) scrolls down.
    direction = 1 if notches > 0 else -1
    n = abs(notches)
    if n == 0:
        return
    done = 0
    overshoot = RNG.random() < 0.2 and n >= 3
    while done < n:
        burst = min(n - done, 2 + RNG.randrange(3))
        base = max(60, min(160, lognormal_sample(math.log(95), 0.25)))
        for i in range(burst):
            MOUSE.scroll(0, -direction)
            prof = 1.4 - 0.8 * math.sin(math.pi * (i + 1) / (burst + 1))
            sleep_ms(base * prof)
            done += 1
        if done < n:
            rp = max(400, min(3000, lognormal_sample(math.log(1100), 0.5)))
            micro_drift(rp)
    if overshoot:
        sleep_ms(300 + RNG.randrange(400))
        extra = 1 + RNG.randrange(2)
        for _ in range(extra):
            MOUSE.scroll(0, -direction)
            sleep_ms(90 + RNG.randrange(60))
        sleep_ms(300 + RNG.randrange(400))
        for _ in range(extra):
            MOUSE.scroll(0, direction)
            sleep_ms(90 + RNG.randrange(60))


# ---------- typing ----------

def press_char_hold(ch, hold_ms):
    # pynput resolves the keysym for the character, including the shift
    # modifier for uppercase letters and symbols, so the character is
    # pressed exactly as given. The hold is the time the key stays down.
    KEYBOARD.press(ch)
    sleep_ms(hold_ms)
    KEYBOARD.release(ch)


# Human typing: lognormal gaps (120-280ms), bigram bursts for common
# pairs, occasional 300-600ms hesitation, rare ~2% typo on a digit
# followed by backspace-and-retype (amounts only, never the name).
# Ends with a 200-600ms hand-transition pause before the next move.
def type_text(s):
    prev = ""
    for ch in s:
        if ch == "\n":
            key("ENTER")
            prev = ""
            continue
        gap = lognormal_sample(math.log(180), 0.30)
        gap = max(120, min(280, gap))
        if prev and (prev + ch).lower() in BIGRAMS:
            gap *= 0.65
        if RNG.random() < 0.08:
            gap += 300 + RNG.random() * 300
        sleep_ms(gap)
        if ch.isdigit() and RNG.random() < 0.02:
            wrong = ch
            while wrong == ch:
                wrong = str(RNG.randrange(10))
            press_char_hold(wrong, max(50, min(130, lognormal_sample(math.log(85), 0.25))))
            sleep_ms(150 + RNG.randrange(150))
            key("BACKSPACE")
            sleep_ms(120 + RNG.randrange(120))
        hold = lognormal_sample(math.log(85), 0.25)
        press_char_hold(ch, max(50, min(130, hold)))
        prev = ch
    sleep_ms(max(200, min(600, lognormal_sample(math.log(350), 0.35))))


# Deliberately slow typing, for a name being entered on camera.
# No typos, no bigram bursts, occasional hesitation.
def type_slow(s):
    for ch in s:
        if ch == "\n":
            key("ENTER")
            continue
        gap = lognormal_sample(math.log(320), 0.30)
        gap = max(200, min(450, gap))
        if RNG.random() < 0.05:
            gap += 300 + RNG.random() * 200
        sleep_ms(gap)
        hold = lognormal_sample(math.log(180), 0.25)
        press_char_hold(ch, max(120, min(280, hold)))
    sleep_ms(max(300, min(700, lognormal_sample(math.log(450), 0.35))))


# ---------- keys, paste, screenshot ----------

KEY_MAP = {
    "ENTER": Key.enter,
    "TAB": Key.tab,
    "SPACE": Key.space,
    "ESC": Key.esc,
    "F4": Key.f4,
    "F6": Key.f6,
    "DOWN": Key.down,
    "UP": Key.up,
    "LEFT": Key.left,
    "RIGHT": Key.right,
    "HOME": Key.home,
    "END": Key.end,
    "PGDN": Key.page_down,
    "PGUP": Key.page_up,
    "DELETE": Key.delete,
    "BACKSPACE": Key.backspace,
}


def key(k):
    ctrl = shift = alt = False
    kk = k
    if kk.startswith("C+"):
        ctrl = True
        kk = kk[2:]
    if kk.startswith("S+"):
        shift = True
        kk = kk[2:]
    if kk.startswith("A+"):
        alt = True
        kk = kk[2:]
    code = KEY_MAP.get(kk)
    if code is None:
        code = kk[0]  # single character key
    if ctrl:
        KEYBOARD.press(Key.ctrl)
    if shift:
        KEYBOARD.press(Key.shift)
    if alt:
        KEYBOARD.press(Key.alt)
    KEYBOARD.press(code)
    sleep_ms(50 + RNG.randrange(50))
    KEYBOARD.release(code)
    if alt:
        KEYBOARD.release(Key.alt)
    if shift:
        KEYBOARD.release(Key.shift)
    if ctrl:
        KEYBOARD.release(Key.ctrl)
    sleep_ms(80 + RNG.randrange(80))


def paste_file(path):
    with open(path, "r", encoding="utf-8") as f:
        content = f.read()
    # Clipboard via tkinter (stdlib, cross-platform). The Tk window
    # owns the clipboard on X11, so it stays alive until after the paste.
    try:
        import tkinter as tk
        root = tk.Tk()
        root.withdraw()
        root.clipboard_clear()
        root.clipboard_append(content)
        root.update()
    except Exception as e:
        print(f"[pastefile] clipboard unavailable: {e}", flush=True)
        return
    sleep_ms(300)
    key("C+v")
    sleep_ms(max(200, min(600, lognormal_sample(math.log(350), 0.35))))
    try:
        root.destroy()
    except Exception:
        pass


# Screenshot: Pillow's ImageGrab first (cross-platform), mss as a
# fallback, and a warning instead of a crash if neither is available.
# No ffmpeg, no hardcoded display.
def shot(path):
    try:
        from PIL import ImageGrab
        img = ImageGrab.grab()
        img.save(path)
        return
    except Exception as e:
        print(f"[shot] ImageGrab failed ({e}); trying mss", flush=True)
    try:
        import mss
        with mss.mss() as sct:
            sct.shot(output=path)
        return
    except Exception as e:
        print(f"[shot] screenshot unavailable: {e}", flush=True)


# ---------- waits / parks ----------

def rest(base_ms):
    ms = base_ms * math.exp(RNG.gauss(0, 1) * 0.25)
    ms = max(base_ms * 0.5, min(base_ms * 1.6, ms))
    micro_drift(ms)


def read_pause(base_ms):
    ms = lognormal_sample(math.log(base_ms), 0.5)
    micro_drift(max(500, min(5000, ms)))


# Build wait: the mouse stays where it is (resting on Run), but the
# wait itself varies instead of being a fixed constant.
def build_wait(base_ms):
    ms = lognormal_sample(math.log(base_ms), 0.12)
    micro_drift(max(base_ms * 0.8, min(base_ms * 1.2, ms)))


# Slow wander to a neutral spot (status message, history, empty
# space) instead of always going straight to the next control.
def park(x, y):
    wander_move(x, y)
    sleep_ms(max(400, min(900, lognormal_sample(math.log(600), 0.3))))


def wander_move(tx, ty):
    global CUR_X, CUR_Y
    sx, sy = CUR_X, CUR_Y
    dist = math.hypot(tx - sx, ty - sy)
    if dist < 10:
        micro_drift(400)
        return
    segs = 3 + RNG.randrange(3)
    for i in range(1, segs + 1):
        f = i / segs
        wx = sx + (tx - sx) * f + (RNG.random() - 0.5) * 30
        wy = sy + (ty - sy) * f + (RNG.random() - 0.5) * 30
        jerk_move(int(wx), int(wy))
        sleep_ms(80 + RNG.randrange(120))
    jerk_move(tx, ty)


# ---------- main ----------

def main():
    global CUR_X, CUR_Y
    if len(sys.argv) < 2:
        print("usage: python human_mouse.py <script>", file=sys.stderr)
        return 1
    # Start where the cursor actually is.
    try:
        CUR_X, CUR_Y = MOUSE.position
    except Exception:
        CUR_X, CUR_Y = 640, 360
    if DEBUG:
        print(f"[init] fittsA={FITTS_A:.1f} fittsB={FITTS_B:.1f}", flush=True)
    with open(sys.argv[1], "r", encoding="utf-8") as f:
        lines = f.read().splitlines()
    for raw in lines:
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        p = line.split()
        cmd = p[0]
        if cmd == "move":
            aim_move(int(p[1]), int(p[2]), float(p[3]) if len(p) > 3 else 80)
        elif cmd == "click":
            aim_move(int(p[1]), int(p[2]), float(p[3]) if len(p) > 3 else 60)
            click()
        elif cmd == "clickat":
            aim_move(int(p[1]), int(p[2]), float(p[3]) if len(p) > 3 else 60)
            click()
        elif cmd == "clickbox":
            click_box(int(p[1]), int(p[2]), int(p[3]), int(p[4]), False)
        elif cmd == "clickboxm":
            click_box(int(p[1]), int(p[2]), int(p[3]), int(p[4]), True)
        elif cmd == "jump":
            aim_move(int(p[1]), int(p[2]), 100)
        elif cmd == "rclick":
            aim_move(int(p[1]), int(p[2]), float(p[3]) if len(p) > 3 else 60)
            rclick()
        elif cmd == "fidget":
            fidget(int(p[1]))
        elif cmd == "circle":
            circle(int(p[1]), int(p[2]), int(p[3]), int(p[4]))
        elif cmd == "wheel":
            wheel(int(p[1]))
        elif cmd == "wait":
            micro_drift(int(p[1]))
        elif cmd == "rest":
            rest(int(p[1]) if len(p) > 1 else 1000)
        elif cmd == "readpause":
            read_pause(int(p[1]) if len(p) > 1 else 1500)
        elif cmd == "buildwait":
            build_wait(int(p[1]) if len(p) > 1 else 9500)
        elif cmd == "park":
            park(int(p[1]), int(p[2]))
        elif cmd == "type":
            type_text(line[5:] if len(line) > 5 else "")
        elif cmd == "typeslow":
            type_slow(line[9:] if len(line) > 9 else "")
        elif cmd == "press":
            MOUSE.press(Button.left)
        elif cmd == "release":
            MOUSE.release(Button.left)
        elif cmd == "key":
            key(p[1])
        elif cmd == "pastefile":
            paste_file(p[1])
        elif cmd == "shot":
            shot(p[1])
        else:
            print(f"unknown: {line}", flush=True)
        # No fixed per-line metronome gap. Every action folds its own
        # settle / transition into itself.
    print("script done", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
