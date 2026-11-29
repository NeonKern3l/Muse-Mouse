---
name: human-mouse-movement
description: 'Move the mouse like a real person, not a robot: Fitts-timed moves, a lognormal velocity pulse, undershoot-and-correct submovements, slow idle drift, Gaussian click points, slow name typing and sloppy highlight circles. Use whenever the user asks for human-like mouse movement — driving a demo, automating a desktop task, testing a UI — or says the mouse looks robotic, teleporting, too fast or shivering.'
---

# Human Mouse Movement

Move the mouse like a bored human doing the task, never like a script.
This skill is about the movement itself — the motor model below — not
about recording. Recording the screen is only one way to watch it.

## The 12 rules (learned the hard way, over 11 takes)

These are not suggestions. Every one came from a direct correction.

1. **The mouse must visibly move, and never in a robotic way.**
   No instant jumps, no pixel-perfect straight lines, no metronome timing.
2. **Never teleport.** A move that finishes in one frame reads as the
   cursor vanishing and reappearing. The cursor must be seen travelling
   across several frames between any two points.
3. **Never too fast either.** A ~150ms zip between the input box and the
   buttons reads as a frantic blur. A natural human move between UI
   elements ~200px apart takes **~300-400ms**. That is the target pace.
4. **Cut pointless pauses, keep demo pauses.** Waiting after Run before
   filling the name is pointless, cut it. Pauses while demoing a result
   are part of the demo, keep them.
5. **Do not speed up typing.** The name is typed SLOW (a slow typer).
   Amounts are typed at normal speed. Never make typing faster as a fix.
6. **Overshoot and correct.** Move past the target by 6-14px, pause
   40-110ms, then correct back and land within +/-2px. Land imprecisely,
   never on the same pixel twice.
7. **Fidget when idle or bored.** While waiting, the mouse jumps around
   and circles a little, like a human fiddling. Small circles
   (radius 8-22px), little jumps (+/-20px x, +/-15px y), tiny wiggles.
8. **Clicks land on a different spot every time.** Each click must hit
   a different point inside the button, never the same pixel again and
   again. Pick a random point inside a safe inset box on every click.
9. **Occasional misclicks, but few.** About 15% of the time the first
   click lands 8-18px above or below the button, pauses 250-600ms, then
   clicks correctly. Never more than that; too many misclicks looks
   broken.
10. **Wide highlight circles.** Circle around UI elements as if
    highlighting them while demoing: the name dialog's input box BEFORE
    typing the name, the amount input box after the app opens, the
    balance, and the transaction history at the end. Circles are WIDE
    (radius ~80-100px around an input box), with radius wobble +/-4px.
11. **Never circle the Run/play button.** The build-time fidget around
    the Run button was wrong. During the build wait the mouse RESTS on
    the Run button and does nothing.
12. **Less perfect smooth swiping, more jumping movement.** But the
    "jumping" is a fast visible flick, never an instant teleport
    (rules 2 and 3). Prefer quick flicks (60%) and slower glides (40%).

## The driver v2

Two drivers, same script format, same motor model. Pick whichever
fits your setup:

- `HumanMouseDriver.java` — self-contained Java AWT Robot driver.
  Compile: `javac HumanMouseDriver.java`
  Run: `java HumanMouseDriver <script>`
- `python/human_mouse.py` — Python port using `pynput` (mouse and
  keyboard) and Pillow (screenshots).
  Install: `pip install -r python/requirements.txt`
  Run: `python python/human_mouse.py <script>`

Both implement the human motor model below from first principles
(informed by SigmaDrift, nothingtoseehere and ghost-cursor; no copied
code).

Debug: `HUMAN_MOUSE_DEBUG=1` prints per-move Fitts diagnostics
(`[aim] D=... W=... ID=... MT=... reach=... corr=... actual=...ms`)
and `[misclick]` when a misclick fires — in the same format from
both drivers.

### Script actions

```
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
shot <path>         screenshot (Java: own screen capture;
                      Python: Pillow ImageGrab, mss fallback)
```

There is no fixed per-line gap. Every action folds its own settle and
transition into itself, so the script never ticks like a metronome.

### The v2 motor model

**Fitts's law timing.** Every aimed move's duration comes from
MT = a + b*log2(D/W + 1), with a ~ 62ms and b ~ 152ms/bit, each
jittered +/-20% per session (one draw per driver run), plus a small
per-move jitter. Pass the real target width: a button's box width for
`clickbox`, the field width for a field move. Reference numbers:
200px to an 80px target ~350-400ms; 200px to a 50px target ~420ms.

**Asymmetric velocity profile.** Position along the stroke follows a
sigma-lognormal CDF, so velocity is a lognormal pulse peaking at
32-38% of the move: a sharp rise, then a long deceleration tail.
Never constant velocity, never a symmetric smoothstep.

**Submovement structure (the highest-leverage change).** The primary
stroke covers 85-93% of the distance (undershoot, ~73% of moves),
102-108% (overshoot, ~15%, only for moves over ~90px, with a lateral
sideways component), or lands cleanly (~12%). Then 0-2 corrective
submovements, each a SHORT SMOOTH GLIDE (3-6 steps, 80-150ms) with an
early velocity peak — never a snap or teleport. A second fine
adjustment happens ~25% of the time even when the remaining error is
tiny. The correction threshold is ~1.5px, so a 1px landing error does
not trigger a fussy second correction.

**Path shape.** The stroke is built from the lognormal progress plus a
curvature term (lateral offset peaking at 40% of the stroke, stronger
for vertical moves), a low-frequency sinusoidal wobble (1-3px,
1-2 cycles), gentle Ornstein-Uhlenbeck drift (theta 3.5/s, sigma 0.5)
and signal-dependent noise (k = 0.04 x instantaneous speed). No rapid
tremor on the path (see the rest rule — it reads as shivering).
Path efficiency 0.95-0.99. No per-step white noise — that reads as
vibration.

**Human timing distributions.** Sleeps are gamma/lognormal, never
uniform. Sample intervals are gamma-distributed (mean ~7.8ms). A
Markov tempo state makes fast moves cluster with fast and slow with
slow (it drifts a little each move and mean-reverts), and a slow
practice effect makes the session start careful and get faster as the
demo repeats. The tempo range is kept narrow so a ~200px move stays
near the 300-400ms band.

**Click mechanics.** Arrival-to-press pause 40-250ms (never ~10ms).
Press hold 60-120ms, lognormal around ~100ms. The landing point is
drawn from a GAUSSIAN centred on the button and clamped to the inset
box, not uniform across it. The cursor drifts 1-2px during the press.
Pre-click hover dwell varies with decision difficulty.

**Reaction time.** ~200-300ms of near-zero movement before an aimed
move starts (ex-Gaussian: 180 + N(0,30) + Exp(50)). Never under
100ms. The hand is still during it.

**Rest means perfectly still.** When the cursor is at rest — `wait`,
`rest`, `readpause`, `buildwait`, the reaction pause, the click dwell,
the pause between scroll bursts — it does not move at all. No drift,
no tremor, no micro-movement. A real hand resting on a mouse that is
not being touched does not move the cursor, and any sub-pixel wander
rounded to whole pixels reads on video as trembling. (v2.1 removed the
8-12 Hz tremor but the slow OU wander still trembled; v2.2 removes the
wander too.) When the script wants movement while waiting it uses
`fidget` or `circle` — those are deliberate actions, not rests.

**Typing rhythm.** Per-character gaps are lognormal (120-280ms,
hold 50-130ms). Common bigrams are typed faster (x0.65). Occasional
300-600ms hesitations. A rare ~2% typo on a digit is followed by
backspace-and-retype — only in `type`, only on digits, never in
`typeslow` (the name). After typing, a 200-600ms hand-transition
pause before the next mouse move.

**Scrolling.** Bursts of 2-4 notches with accelerate-cruise-decelerate
spacing inside a burst, read pauses (0.4-3s) between bursts, and an
occasional overshoot of 1-2 notches followed by a small corrective
scroll back.

**Sloppy highlight circles.** Random entry angle, elliptical
(rx and ry differ by up to 15%), radius breathing in and out
mid-loop, angular speed varying by about +/-38%, sometimes only a
270-degree arc on the last loop, sometimes retracing 60-120 degrees
of the path. Never a geometrically perfect loop.

**Stateful fidget.** The driver stays in one fidget mode (circling,
drifting, wiggling) for a stretch of 600-1500ms instead of switching
every gesture, and fidgeting intensifies the longer the wait goes on.
Fidget moves use a quick jerky mover (3-5 uneven steps), not the full
aimed move. Overshoot is gated to moves above ~80-100px.

**Varied demo choreography (script-level).** Use `readpause` after an
error (longer, to read it) and shorter pauses after routine successes.
Use `park` occasionally to drift the cursor to a neutral spot (the
status message, the history) instead of always going straight to the
next control. Use `buildwait` for the build, not a fixed `wait`.

**Build wait.** Vary it (lognormal around the given time, +/-20%).
The mouse still RESTS on Run during the build (rule 11); only the
duration varies.

### Measured numbers cheat sheet

- Fitts: a ~ 62ms (+/-20%/session), b ~ 152ms/bit (+/-20%/session).
  200px/80px ~ 350-400ms; 200px/50px ~ 420ms.
- Lognormal pulse: sigma 0.18-0.28, peak at 32-38% of MT.
- Primary reach: undershoot 0.85-0.93, overshoot 1.02-1.08,
  clean 1.00. Overshoot only when D > 90px.
- Corrections: 0-2, each 80-150ms, threshold ~1.5px, second one
  ~25% of the time.
- Click: dwell 40-250ms, hold 60-120ms (lognormal ~100ms),
  drift 1-2px during press, Gaussian landing (sigma = box/6).
- Reaction: ex-Gaussian, mean ~230ms, clamped 150-400ms.
- Tremor: REMOVED in v2.1. Rest wander: REMOVED in v2.2 — at rest the
  cursor is perfectly still (0px). Any sub-pixel wander reads as
  trembling once rounded to whole pixels.
- OU drift: theta 3.5/s, sigma 0.5 (moving only). SDN k = 0.04. Sample
  dt gamma, mean 7.8ms, clamp 2-25ms.
- Typing: gap lognormal median 180ms (120-280), hold median 85ms
  (50-130); bigram x0.65; hesitation 8% at 300-600ms; typo 2% on
  digits only. Slow typing: gap median 320ms (200-450), hold median
  180ms (120-280). Hand-transition 200-600ms after typing.
- Scroll: bursts 2-4 notches, base interval ~95ms, read pause
  0.4-3s, overshoot ~20% of the time.
- Tempo: Markov state clamped 0.85-1.25, practice 1.05 down to 0.95
  over the first ~25 moves.

## Environment (cross-platform)

- **Requirements:** JDK 17 or newer for the Java driver, or Python
  3.8 or newer plus `pip install -r python/requirements.txt`
  (`pynput`, `Pillow`) for the Python driver. Nothing else — both
  drivers are dependency-light and have no native libraries.
- **Windows / macOS:** run it on the normal desktop. No setup.
- **Linux:** needs a display. On a real desktop, run it normally.
  On a headless machine or VM, use Xvfb, e.g.
  `Xvfb :99 -screen 0 1280x720x24` and `DISPLAY=:99`.
- **Watching it:** run the driver and watch the cursor live. If you
  want a video of it, use ffmpeg (Linux x11grab, macOS avfoundation,
  Windows gdigrab). The drivers' `shot` actions need no ffmpeg
  (Java: own screen capture; Python: Pillow).
- The driver sources must stay plain ASCII: `javac` can default to
  US-ASCII on some systems, so no em-dashes or other non-ASCII in
  comments.

## Workflow

1. **Prepare the desktop.** Close stray windows and tabs, put the
   editor at the top of the file, clear the IDE's output panel.
2. **Write the script** for the task (see "A typical script shape").
3. **Run the driver** on the script and watch the mouse move. Run it
   with `HUMAN_MOUSE_DEBUG=1` first and check the `[aim]` lines:
   MTs near 300-400ms for ~200px moves, a mix of reach values
   (undershoot / overshoot / clean), corr 0-2.
4. **Check the movement.** If you recorded it, verify frame by frame:
   clean start, the name dialog with the circle, slow name typing,
   the demo steps, the final balance and history. Extract frames with
   `ffmpeg -ss <t> -i <video> -frames:v 1 out.png` and read them.
   If you watched it live, check the same things by eye.
5. **Deliver the result** — the task done, and the video if one was
   recorded.

## Hard lessons

- **Killing the app under test can leave error output in the IDE.**
  If the app is run from an IDE, killing its JVM typically writes a
  BUILD FAILED (or equivalent) into the output panel. Never kill it
  before a run; clear the output panel instead.
- **pkill self-kill trap.** `pkill -f <pattern>` matches the shell's
  own command line. Always use bracket-trick patterns
  (e.g. `pkill -f "myapp[0]"`), kill by exact PID when known, and
  never put a pkill and a matching literal command in the same shell
  invocation.
- **Menu clicks and list clicks work; small-button clicks are
  unreliable.** Use the keyboard where possible: ENTER for a default
  button, Ctrl+W to close a tab, Ctrl+F4 to close a document,
  Ctrl+Home to jump to the top of a file.
- **The editor can be left scrolled to the bottom after a run.**
  Reset with an editor click + Ctrl+Home and verify by screenshot.
- **Closing the app window via the title-bar X may not exit the JVM**
  (on some window managers the three title buttons are ~10px apart
  and the click can land on minimise). Not a deliverable issue.

## Measured coordinates — example (1280x720 screen)

These are from the original demo, kept as an example of how to
measure and record coordinates. Measure your own app; do not reuse
these blindly.

- App window (centred): amount field x 507-641, y 218-240;
  Deposit button x 652-732, y 215-243; Withdraw button x 742-836,
  y 215-243.
- Safe inset click boxes: field `515 222 635 236`;
  Deposit `660 222 725 236`; Withdraw `750 222 828 236`.
- Name dialog input field: x 548-769, y 346-368, centre (658, 357).
- Run toolbar button approx (597, 103).

## A typical script shape

Settle + brief fidget, scroll the whole file in wheel bursts with
pauses between them, Ctrl+Home, move to Run, F6, `buildwait` with
the mouse RESTING on Run, circle the name field, typeslow the name,
ENTER, type the passcode, ENTER, circle the balance, circle the
amount box, then the demo steps (click field box, Ctrl+A where
needed, type, click Deposit/Withdraw box, `readpause` after an error,
shorter pause after a success, occasionally `park` the cursor at the
status message or history), circle the history at the end, rest the
mouse, hold ~4.5s.

## When the user corrects the mouse again

Do not guess which knob to turn. Re-read this skill, name the rule
that was broken, change exactly that, re-run, and verify the movement
that shows the fix before delivering. One correction per take;
do not stack unasked changes (e.g. never speed up typing on your
own initiative).
