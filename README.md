# Muse-Mouse

Human-like mouse movement for automation and demos. A driver that
moves the cursor the way a person does — not a script. Available in
two flavours that read the same script format: one Java file, and
one Python file.

**Works on Windows, macOS and Linux — Java (just a JDK) or Python
(just pynput).** The Java driver is pure Java AWT Robot with zero
OS-specific code: no native libraries, no installers, no per-OS
build. The Python driver is pure Python + pynput, also zero
OS-specific code. Both were developed and tested on Linux, but the
code is portable by design (see [Help wanted](#help-wanted) below).

<!-- Badges go here (CI, release, license). -->

## See it move

![Muse-Mouse demo — the cursor moves between buttons, clicks at varied spots, types, and circles an element, all at a natural human pace](demo/demo.gif)

*Watch the cursor, not the window: it travels visibly, lands
imprecisely, rests perfectly still — never a teleport, never a blur,
never a shiver. The demo is a generic test window; the movement is the
point.*

## The problem

Mouse movement in automation looks robotic, and anyone watching the
cursor notices it instantly — in a demo, a test, a tutorial, a bot
that drives a real desktop:

- **Teleporting** — the cursor vanishes from one button and reappears
  on the next in a single frame.
- **Metronome timing** — every move takes the same time, every pause
  is the same length, so the whole session ticks like a clock.
- **Pixel-perfect lines** — dead-straight paths that always land on
  the exact same pixel of a button.
- **Frozen rests** — the cursor sits perfectly motionless for seconds,
  or, worse, jitters with a fake "human" tremor that reads as
  shivering.

A real hand does none of these things. It accelerates and decelerates,
undershoots and corrects, hesitates before it clicks, fidgets when
bored, and rests completely still when it is not being used.

## What this is

Muse-Mouse is a driver that moves the mouse like a person, in two
flavours that share one script format: a single self-contained Java
file — `HumanMouseDriver.java` — and a Python port —
`python/human_mouse.py`. The Java one uses only `java.awt.Robot`, so
it needs nothing beyond a JDK. The Python one uses `pynput`, so it
needs nothing beyond Python and a `pip install`. You drive either
one with a plain-text script, one action per line:

```
move 640 360 80
clickbox 652 215 732 243
type 1000
clickboxm 742 215 836 243
```

Each line is a human action: an aimed move, a click, a slow typed name,
a scroll burst, a highlight circle, a fidget. The driver turns each one
into a full human movement — timed, shaped, and corrected the way a hand
does it — instead of a straight line at constant speed.

It also ships with `SKILL.md`, a skill document you can hand to any AI
agent (Muse, Claude, ChatGPT, or any other). The agent reads the rules
and the model, writes the script for your task, and runs the driver. No
agent-specific code, no special setup — the skill is agent-agnostic.

Use it wherever a cursor has to look human: driving a demo, automating
a desktop task, testing a UI the way a person would use it, or making
a tutorial that does not look like a bot is at the keyboard. Recording
the screen is only one way to watch it — see
[Seeing it (optional)](#seeing-it--optional) if you want a video of it.

## How it works

The driver implements a small motor-control model, rebuilt from the
research literature. In plain language:

**Fitts's law timing.** Every aimed move's duration comes from
`MT = a + b*log2(D/W + 1)`, where `D` is the distance and `W` is the
target's width. A move takes longer when the target is far away *and*
when it is small — a 200px move to an 80px-wide target takes about
350–400ms, while the same distance to a 50px target takes about 420ms.
The constants `a` and `b` are jittered a little per session, so no two
runs have identical timing.

**A lognormal velocity pulse.** Speed along the move follows an
asymmetric bell curve that peaks at 32–38% of the move: a sharp rise,
then a long deceleration tail as the hand homes in. A symmetric
smoothstep peaks at 50% and looks wrong; a human peaks early.

![Velocity profile — the lognormal pulse (solid) peaks at ~35% of the move with a long tail, while a symmetric smoothstep (dashed) peaks at 50%](docs/velocity-profile.png)

*The velocity profile of a 200px move in ~400ms. The solid curve is what
the driver does; the dashed curve is the symmetric smoothstep it replaced.*

**Submovement structure.** A real move is a big ballistic stroke plus
small corrections. The primary stroke undershoots to 85–93% of the
distance most of the time (~73% of moves), overshoots to 102–108%
about 15% of the time (only for moves over ~90px, with a sideways
component), or lands cleanly (~12%). Then 0–2 corrective submovements
follow, each a short smooth glide of 80–150ms — never a snap. This is
the single highest-leverage change: it is what stops the movement from
looking like the same gesture repeated.

**Gaussian click points.** A click lands on a point drawn from a
Gaussian centred on the button, clamped to a safe inset box — so clicks
cluster near the middle and rarely hit the edge, and never land on the
same pixel twice. About 15% of the time the first click misses 8–18px
above or below the button, pauses, then clicks correctly. Never more
than that; too many misclicks looks broken.

**Reaction time.** Before an aimed move starts, the driver waits
~200–300ms (ex-Gaussian, never under 100ms) — the hand deciding and
then going. After landing, it waits 40–250ms before pressing, and the
press itself lasts 60–120ms. A press 10ms after arrival is a known
inhuman tell.

**Lognormal typing.** Per-character gaps are lognormal (120–280ms),
common letter pairs are typed faster, there are occasional 300–600ms
hesitations, and about 2% of the time a digit is mistyped and fixed
with backspace. Names are typed slow, with no typos and no bursts.
After typing, a 200–600ms pause while the hand travels back to the
mouse.

**Bursty scrolling.** Scrolling happens in bursts of 2–4 notches with
accelerate–cruise–decelerate spacing, read pauses of 0.4–3s between
bursts, and an occasional overshoot of 1–2 notches followed by a small
corrective scroll back.

**Sloppy highlight circles.** Circles drawn to highlight something are
sloppy ellipses: random entry angle, radius breathing in and out
mid-loop, angular speed varying by about ±38%, sometimes only a
270-degree arc, sometimes retracing part of the path. Never a
geometrically perfect loop.

**Stateful fidget.** While waiting, the driver stays in one fidget
mode — circling, drifting, wiggling — for a stretch, and fidgets more
the longer the wait goes on. Fidget moves use a quick jerky mover, not
the full aimed move.

**Rest is perfectly still.** When the cursor is at rest — waiting for a
build, reading a result, pausing between steps — it does not move at
all. Zero drift, zero tremor, zero micro-movement. A real hand resting
on a mouse that is not being touched does not move the cursor, and any
sub-pixel wander rounded to whole pixels reads on video as trembling.
An earlier version had an 8–12 Hz tremor and a slow wander; both read
as shivering and were removed. Movement happens only during deliberate
actions: moves, fidgets, circles.

## Quick start

### Java driver

Requirements: **JDK 17 or newer**, any OS.

```bash
# Compile
javac HumanMouseDriver.java

# Run a script
java HumanMouseDriver demo.txt
```

### Python driver

Requirements: **Python 3.8 or newer**, any OS.

```bash
# Install (in a venv, or --break-system-packages on Debian/Ubuntu)
pip install -r python/requirements.txt

# Run a script
python python/human_mouse.py demo.txt
```

Both drivers read the **same script format**, so one script works
with either — pick whichever fits your setup, or run the same demo
through both and compare. The Python driver prints the same debug
lines (`[aim] ...`, `[misclick]`) with `HUMAN_MOUSE_DEBUG=1`.

A tiny example script:

```
# move to the field, click it, type an amount, click Deposit
move 570 229 130
click 570 229 130
type 1000
clickbox 652 215 732 243
wait 1500
```

What you will see: the cursor travels to the field in an arc (not a
straight line), pauses briefly, clicks, types `1000` with human rhythm,
travels to the Deposit button at a natural pace, lands on a random spot
inside it, and clicks. Then it rests, perfectly still.

To see what the driver is doing, run it with `HUMAN_MOUSE_DEBUG=1` —
it prints a line per move with the Fitts timing, the reach
(undershoot / overshoot / clean), and the number of corrections:

```
[aim] D=200 W=80 ID=1.81 MT=372 reach=0.91 corr=1 actual=389ms
```

## The script format

One action per line. `#` comments and blank lines are ignored. There is
no fixed per-line gap — every action folds its own settle and transition
into itself, so the script never ticks like a metronome.

| Action | Description |
|---|---|
| `move x y [w]` | Aimed move to a point (`w` = target width, default 80) |
| `click x y [w]` | Aimed move + click |
| `clickat x y [w]` | Alias for `click` |
| `clickbox x1 y1 x2 y2` | Click a Gaussian point inside a box |
| `clickboxm x1 y1 x2 y2` | Same, with a 15% misclick first |
| `jump x y` | Aimed move (v1 compatibility; same natural move) |
| `rclick x y [w]` | Aimed move + right click |
| `fidget ms` | Stateful idle fidgeting for `ms` |
| `circle cx cy r loops` | Sloppy highlight ellipse around a point |
| `wheel n` | Scroll `n` notches in bursts with read pauses |
| `wait ms` | Rest in place — perfectly still |
| `rest [ms]` | Variable rest, lognormal around `ms` (default 1000) |
| `readpause [ms]` | Reading pause, 0.5–5s (default base 1500) |
| `buildwait [ms]` | Build wait, lognormal around `ms` (default 9500) |
| `park x y` | Slow wander to a neutral spot, then rest |
| `type <text>` | Human typing (lognormal gaps, bigram bursts) |
| `typeslow <text>` | Slow typing — for a name; no typos, no bursts |
| `key <k>` | Key press (`C+`/`S+`/`A+` modifiers, `ENTER`, `F6`, arrows, …) |
| `press` / `release` | Mouse button down / up |
| `pastefile <path>` | Paste a file's contents via the clipboard |
| `shot <path>` | Screenshot (Java: own screen capture; Python: Pillow ImageGrab, mss fallback — no ffmpeg needed) |

A full example script is in `examples/banking-demo.txt`.

## Using it with an AI agent

Give your agent the `SKILL.md` file in this repo. It is written to be
agent-agnostic: it contains the 12 rules, the motor model, the action
list, and the measured numbers, with no assumptions about which agent
is reading it.

The workflow is:

1. You describe the task: the app, the steps, what the mouse should do.
2. The agent measures or asks for the coordinates of the controls
   (fields, buttons, dialogs) on your screen.
3. The agent writes the script — one action per line — following the
   rules in `SKILL.md`.
4. The agent runs the driver on the script, and the mouse moves like a
   person. You watch it live, or record it if you want a video (see
   [Seeing it (optional)](#seeing-it--optional)).
5. If the movement looks off, the agent fixes it — one correction per
   take, checked against the frames or by watching it run.

Works with Muse, Claude, ChatGPT, or any agent that can run a command
and read a file. The driver itself has no agent-specific code at all.

## Using it on Windows / macOS / Linux

The Java driver is pure Java AWT Robot — `Robot`, key/mouse events,
the clipboard, and screen capture. There is **zero OS-specific code**
in it: no native libraries, no installers, no per-OS build. One file,
one JDK, every desktop OS. The Python driver is the same idea in
Python — `pynput` for mouse and keyboard, Pillow for screenshots —
also zero OS-specific code: one file, one `pip install`, every
desktop OS.

The only per-OS difference is how you get a desktop to move the mouse
on:

- **Windows / macOS:** run it on your normal desktop. No setup.
  `java HumanMouseDriver demo.txt` (or
  `python python/human_mouse.py demo.txt`) just moves your real cursor.
- **Linux:** it needs a display. On a real desktop, run it normally.
  On a headless machine or VM, use Xvfb:
  ```bash
  Xvfb :99 -screen 0 1280x720x24 &
  DISPLAY=:99 java HumanMouseDriver demo.txt
  # or: DISPLAY=:99 python python/human_mouse.py demo.txt
  ```
  (The Xvfb setup was only how demos were run in the Linux VM this
  was built in — it is not part of the driver.)

If you want a video of the movement, see
[Seeing it (optional)](#seeing-it--optional).

## The 12 rules

These are the soul of the project. Each one came from a direct
correction while refining a real demo video, and each one is
non-negotiable.

1. **The mouse must visibly move, and never in a robotic way.**
2. **Never teleport.** The cursor must be seen travelling across
   several frames.
3. **Never too fast either.** ~300–400ms for a ~200px move — a natural
   human pace, not a frantic blur.
4. **Cut pointless pauses, keep demo pauses.**
5. **Do not speed up typing.** Names are typed slow.
6. **Overshoot and correct.** Land imprecisely, never on the same
   pixel twice.
7. **Fidget when idle or bored.** Jump around, circle a little.
8. **Clicks land on a different spot every time.**
9. **Occasional misclicks, but few.** About 15%.
10. **Wide highlight circles** around the thing being demoed — the
    input box before typing, never the play button.
11. **Never circle the Run/play button.** During a build the mouse
    rests on Run and does nothing.
12. **Less perfect smooth swiping, more jumping movement** — but the
    jumping is a fast visible flick, never an instant teleport.

## Measured numbers

The cheat sheet, measured from the research and validated on video:

- **Fitts:** a ≈ 62ms (±20%/session), b ≈ 152ms/bit (±20%/session).
  200px/80px ≈ 350–400ms; 200px/50px ≈ 420ms.
- **Lognormal pulse:** sigma 0.18–0.28, peak at 32–38% of MT.
- **Primary reach:** undershoot 0.85–0.93, overshoot 1.02–1.08,
  clean 1.00. Overshoot only when D > 90px.
- **Corrections:** 0–2, each 80–150ms, threshold ≈1.5px, second one
  ~25% of the time.
- **Click:** dwell 40–250ms, hold 60–120ms (lognormal ≈100ms),
  drift 1–2px during press, Gaussian landing (sigma = box/6).
- **Reaction:** ex-Gaussian, mean ≈230ms, clamped 150–400ms.
- **Tremor:** removed. **Rest wander:** removed. At rest the cursor
  is perfectly still (0px).
- **OU drift (moving only):** theta 3.5/s, sigma 0.5. SDN k = 0.04.
  Sample dt gamma, mean 7.8ms, clamp 2–25ms.
- **Typing:** gap lognormal median 180ms (120–280), hold median 85ms
  (50–130); bigram ×0.65; hesitation 8% at 300–600ms; typo 2% on
  digits only. Slow typing: gap median 320ms (200–450), hold median
  180ms (120–280). Hand-transition 200–600ms after typing.
- **Scroll:** bursts 2–4 notches, base interval ≈95ms, read pause
  0.4–3s, overshoot ≈20% of the time.
- **Tempo:** Markov state clamped 0.85–1.25, practice 1.05 down to
  0.95 over the first ~25 moves.

## How it was built

This started with a simple problem: a demo of a student's Java
banking app, where the mouse was the thing that looked wrong. The
movement was refined through **11 takes of direct feedback** —
teleporting, too fast, too perfect, too slow, circling the wrong
thing — until the rules above were the spec. Then the driver was
rebuilt from the research literature:

- Fitts (1954) — movement time from distance and target width.
- Meyer et al. (1988) — the two-component model: ballistic primary
  stroke plus corrective submovements.
- Flash & Hogan (1985) — minimum-jerk trajectories.
- Plamondon (1995) — the sigma-lognormal model of human movement.

The implementations that informed the rebuild, and that are worth
reading:

- [SigmaDrift](https://github.com/ck0i/SigmaDrift) — sigma-lognormal
  velocity pulses, two-phase surge, OU drift, signal-dependent noise.
- [nothingtoseehere](https://github.com/Super-44/nothingtoseehere) —
  Fitts timing, asymmetric minimum-jerk, two-component submovements.
- [ghost-cursor](https://github.com/xetera/ghost-cursor) — Bezier
  paths through random control points plus Fitts timing.

[A mouse-movement GAN project](https://github.com/sockheadrps/AiMouseMovement)
was also checked and is data-gathering only — no trained model exists —
so it contributed nothing but a cautionary tale.

Two fixes came from watching the video, not from the literature:
**v2.1** removed the 8–12 Hz tremor (it read as shivering once rounded
to whole pixels), and **v2.2** removed the slow rest wander too (at rest
the cursor is now perfectly still, verified by pixel comparison:
frames 1.5s apart during a rest differ by only a handful of pixels).

## Seeing it (optional)

Recording is not the point of this project — the movement is — but if
you want a video of the cursor, ffmpeg works on any OS (the drivers'
`shot` actions need no ffmpeg: Java uses its own screen capture,
Python uses Pillow; this is only for making a video):

```bash
# Linux (X11)
ffmpeg -f x11grab -framerate 30 -s 1280x720 -i :99 \
  -c:v libx264 -pix_fmt yuv420p -crf 23 demo.mp4

# macOS
ffmpeg -f avfoundation -framerate 30 -i "1" \
  -c:v libx264 -pix_fmt yuv420p -crf 23 demo.mp4

# Windows
ffmpeg -f gdigrab -framerate 30 -i desktop \
  -c:v libx264 -pix_fmt yuv420p -crf 23 demo.mp4
```

(For macOS, check the capture device index with
`ffmpeg -f avfoundation -list_devices true -i ""` first — `1` is
usually the screen.) Start the recording, run the driver, stop the
recording cleanly (SIGINT for ffmpeg) so the file finalises.

## Contributing

Issues and pull requests are welcome. If the mouse looks wrong when
you run it, say which rule it breaks and what you saw — one correction
per take, with a frame or a timestamp, is how this got good.

## Help wanted

This was built and tested on Linux only. The driver is portable by
design — pure Java AWT Robot, zero OS-specific code — but it has never
actually run on Windows or macOS. If you use it there, please report
back: does it compile with your JDK, does the cursor move the way the
README describes, does anything behave differently? Even a one-line
"works on Windows 11, JDK 21" in an issue would help a lot.

## License (MIT)

Muse-Mouse is released under the MIT License. See `LICENSE`.
