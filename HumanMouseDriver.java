import java.awt.*;
import java.awt.datatransfer.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/**
 * HumanMouseDriver v2 -- a Java AWT Robot driver that moves the mouse like
 * a person, not a script.
 *
 * Model (from SigmaDrift / nothingtoseehere / ghost-cursor, re-implemented
 * from first principles in plain Java, no copied code):
 *   - Fitts's law timing: MT = a + b*log2(D/W + 1), a/b jittered per session.
 *   - Sigma-lognormal velocity pulse: peak velocity at 32-38% of the move,
 *     sharp rise, long deceleration tail. Never constant velocity.
 *   - Submovement structure: primary stroke covers 85-93% (undershoot),
 *     102-108% (overshoot, ~15%, only for moves over ~90px), or lands
 *     cleanly (~12%). Then 0-2 short corrective glides, never snaps.
 *   - Path: lognormal progress + curvature term (peak at 40% of the
 *     stroke), low-frequency sinusoidal wobble, gentle Ornstein-Uhlenbeck
 *     drift, signal-dependent noise. NO rapid tremor: an 8-12 Hz sine,
 *     rounded to whole pixels, flips the cursor between adjacent pixels
 *     and reads on video as shivering, so it was removed (v2.1).
 *   - Timing: gamma-distributed sample intervals, Markov tempo state
 *     (fast clusters with fast, slow with slow), a slow practice effect
 *     (the session starts careful and gets faster).
 *   - Clicks: Gaussian landing point, arrival-to-press pause, lognormal
 *     press hold, 1-2px drift during the press.
 *   - Typing: lognormal gaps, bigram bursts, rare hesitations, rare
 *     typo+backspace (digits only, never the name).
 *   - Scrolling: bursts of 2-4 notches, accelerate-cruise-decelerate
 *     spacing, read pauses, occasional overshoot-and-correct.
 *   - Circles: sloppy ellipses, random entry angle, breathing radius,
 *     varying angular speed, sometimes a 270-degree arc or a retrace.
 *   - Fidget: stateful modes (circle / drift / wiggle), intensifying
 *     with wait length, quick jerky mover, never the full aimed move.
 *
 * Script actions (one per line, '#' comments and blank lines ignored):
 *   move x y [w]        aimed move to a point (w = target width, default 80)
 *   click x y [w]       aimed move + click
 *   clickat x y [w]     alias for click
 *   clickbox x1 y1 x2 y2            click a Gaussian point inside a box
 *   clickboxm x1 y1 x2 y2           same, with a 15% misclick first
 *   jump x y            aimed move (v1 compatibility; same natural move)
 *   rclick x y [w]      aimed move + right click
 *   fidget ms           stateful idle fidgeting for ms
 *   circle cx cy r loops  sloppy highlight ellipse around a point
 *   wheel n             scroll n notches in bursts with read pauses
 *   wait ms             rest in place (micro-drift, never frozen)
 *   rest [ms]           variable rest, lognormal around ms (default 1000)
 *   readpause [ms]      reading pause 0.5-5s (default base 1500)
 *   buildwait [ms]      build wait, lognormal around ms (default 9500)
 *   park x y            slow wander to a neutral spot, then rest
 *   type <text>         human typing (lognormal gaps, bigram bursts)
 *   typeslow <text>     slow typing (the name; no typos, no bursts)
 *   key <k>             key press (C+/S+/A+ modifiers, ENTER, F6, ...)
 *   press / release     mouse button down / up
 *   pastefile <path>    paste a file's contents via the clipboard
 *   shot <path>         screenshot via Java's own screen capture
 *                       (cross-platform, no ffmpeg needed)
 *
 * Cross-platform: pure Java AWT Robot, works on Windows, macOS and
 * Linux with just a JDK (17+). No OS-specific code anywhere in here.
 *
 * Compile: javac HumanMouseDriver.java
 * Run:     java HumanMouseDriver <script>
 *          (Linux headless/VM: run on a display, e.g. DISPLAY=:99)
 * Debug:   HUMAN_MOUSE_DEBUG=1 prints per-move Fitts diagnostics.
 */
public class HumanMouseDriver {
    static Robot r;
    static Random rand = new Random();
    static int curX = 640, curY = 360;
    static boolean debug = false;

    // Per-session Fitts constants, jittered +/-20% each run.
    static double fittsA, fittsB;
    // Markov tempo state: fast moves cluster with fast, slow with slow.
    static double markovTempo = 1.0;
    static int moveCount = 0;

    static final Set<String> BIGRAMS = new HashSet<>(Arrays.asList(
        "th","he","in","er","an","re","on","at","en","nd","ti","es","or","te",
        "of","ed","is","it","al","ar","st","to","nt","ng","se","ha","as","ou",
        "io","le","ve","co","me","de","hi","ri","ro","ic","ne","ea","ce","li",
        "ch","ll","be","ma","si","om","ur","ca","el","ta","la","ee","oo","ss",
        "tt","mm","nn","pp","rr","dd","ff","gg"));

    public static void main(String[] args) throws Exception {
        r = new Robot();
        r.setAutoDelay(0);
        debug = System.getenv("HUMAN_MOUSE_DEBUG") != null;
        fittsA = 62 * (1 + (rand.nextDouble() - 0.5) * 0.4);
        fittsB = 152 * (1 + (rand.nextDouble() - 0.5) * 0.4);
        if (debug) System.out.printf("[init] fittsA=%.1f fittsB=%.1f%n", fittsA, fittsB);
        java.util.List<String> lines = Files.readAllLines(Paths.get(args[0]));
        for (String line : lines) {
            line = line.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] p = line.split("\\s+");
            switch (p[0]) {
                case "move": aimMove(Integer.parseInt(p[1]), Integer.parseInt(p[2]),
                        p.length > 3 ? Double.parseDouble(p[3]) : 80); break;
                case "click": aimMove(Integer.parseInt(p[1]), Integer.parseInt(p[2]),
                        p.length > 3 ? Double.parseDouble(p[3]) : 60); click(); break;
                case "clickat": aimMove(Integer.parseInt(p[1]), Integer.parseInt(p[2]),
                        p.length > 3 ? Double.parseDouble(p[3]) : 60); click(); break;
                case "clickbox": clickBox(Integer.parseInt(p[1]), Integer.parseInt(p[2]),
                        Integer.parseInt(p[3]), Integer.parseInt(p[4]), false); break;
                case "clickboxm": clickBox(Integer.parseInt(p[1]), Integer.parseInt(p[2]),
                        Integer.parseInt(p[3]), Integer.parseInt(p[4]), true); break;
                case "jump": aimMove(Integer.parseInt(p[1]), Integer.parseInt(p[2]), 100); break;
                case "rclick": aimMove(Integer.parseInt(p[1]), Integer.parseInt(p[2]),
                        p.length > 3 ? Double.parseDouble(p[3]) : 60); rclick(); break;
                case "fidget": fidget(Integer.parseInt(p[1])); break;
                case "circle": circle(Integer.parseInt(p[1]), Integer.parseInt(p[2]),
                        Integer.parseInt(p[3]), Integer.parseInt(p[4])); break;
                case "wheel": wheel(Integer.parseInt(p[1])); break;
                case "wait": microDrift(Integer.parseInt(p[1])); break;
                case "rest": rest(p.length > 1 ? Integer.parseInt(p[1]) : 1000); break;
                case "readpause": readPause(p.length > 1 ? Integer.parseInt(p[1]) : 1500); break;
                case "buildwait": buildWait(p.length > 1 ? Integer.parseInt(p[1]) : 9500); break;
                case "park": park(Integer.parseInt(p[1]), Integer.parseInt(p[2])); break;
                case "type": type(line.substring(5)); break;
                case "typeslow": typeSlow(line.substring(9)); break;
                case "press": r.mousePress(InputEvent.BUTTON1_DOWN_MASK); break;
                case "release": r.mouseRelease(InputEvent.BUTTON1_DOWN_MASK); break;
                case "key": key(p[1]); break;
                case "pastefile": pasteFile(p[1]); break;
                case "shot": shot(p[1]); break;
                default: System.out.println("unknown: " + line);
            }
            // No fixed per-line metronome gap. Every action folds its own
            // settle / transition into itself.
        }
        System.out.println("script done");
    }

    // ---------- distributions ----------

    static double normalCDF(double z) {
        // Abramowitz & Stegun 7.1.26, |error| < 1.5e-7
        double t = 1.0 / (1.0 + 0.2316419 * Math.abs(z));
        double d = 0.3989423 * Math.exp(-z * z / 2.0);
        double p = d * t * (0.3193815 + t * (-0.3565638 + t * (1.781478 + t * (-1.821256 + t * 1.330274))));
        if (z > 0) p = 1.0 - p;
        return p;
    }

    static double lognormalCDF(double t, double mu, double sigma) {
        if (t <= 0) return 0.0;
        return normalCDF((Math.log(t) - mu) / sigma);
    }

    static double lognormalPDF(double t, double mu, double sigma) {
        if (t <= 0) return 0.0;
        double z = (Math.log(t) - mu) / sigma;
        return Math.exp(-z * z / 2.0) / (t * sigma * Math.sqrt(2 * Math.PI));
    }

    static double lognormalSample(double mu, double sigma) {
        return Math.exp(mu + sigma * rand.nextGaussian());
    }

    static double expSample(double mean) {
        return -mean * Math.log(1.0 - rand.nextDouble());
    }

    // Inter-sample interval, Gamma(shape 3.5, mean 7.8ms) approximated by
    // a clamped normal with the same mean and sd (sqrt(3.5)*2.23 = 4.17).
    static double gammaDt() {
        return Math.max(2.0, Math.min(25.0, 7.8 * (1.0 + 0.53 * rand.nextGaussian())));
    }

    // ---------- tempo ----------

    static double tempo() {
        // Practice effect: the session starts careful and gets faster.
        // Kept narrow so a ~200px move stays near the 300-400ms band.
        double practice = 1.05 - 0.10 * Math.min(1.0, moveCount / 25.0);
        return markovTempo * practice;
    }

    static void updateTempo() {
        markovTempo += rand.nextGaussian() * 0.06;
        markovTempo += (1.0 - markovTempo) * 0.10; // mean reversion
        markovTempo = Math.max(0.85, Math.min(1.25, markovTempo));
        moveCount++;
    }

    // ---------- rest / drift ----------

    // Rest: the cursor stays PERFECTLY STILL. No drift, no tremor, no
    // micro-movement at all. A real hand resting on a mouse that is not
    // being touched does not move the cursor, and any sub-pixel wander
    // rounded to whole pixels reads on video as trembling. When the
    // script wants movement while waiting it uses fidget or circle;
    // this function is only ever called for a rest.
    static void microDrift(long ms) throws Exception {
        if (ms <= 0) return;
        Thread.sleep(ms);
    }

    // Reaction time before an aimed move: ~200-300ms of near-zero
    // movement (ex-Gaussian: 180 + N(0,30) + Exp(50)). Never under 100ms.
    static void reaction() throws Exception {
        double rt = 180 + 30 * rand.nextGaussian() + expSample(50);
        rt = Math.max(150, Math.min(400, rt));
        microDrift((long) rt);
    }

    // ---------- the aimed move ----------

    // The one natural aimed move. Fitts-timed, sigma-lognormal velocity
    // pulse, primary stroke + 0-2 short corrective glides. The cursor is
    // always seen travelling; it never teleports and never zips in a blur.
    static void aimMove(int tx, int ty, double targetW) throws Exception {
        reaction();
        int sx = curX, sy = curY;
        double dx = tx - sx, dy = ty - sy;
        double D = Math.hypot(dx, dy);
        if (D < 3) { curX = tx; curY = ty; return; }
        double W = targetW > 0 ? targetW : 80;
        double id = Math.log(D / W + 1) / Math.log(2);
        double mt = (fittsA + fittsB * id) * Math.exp(0.08 * rand.nextGaussian());
        mt = Math.max(80, mt) * tempo();
        // Primary stroke coverage: undershoot most of the time, overshoot
        // ~15% (only for moves over ~90px), clean landing ~12%.
        double reach;
        boolean overshoot = false;
        double roll = rand.nextDouble();
        if (D > 90 && roll < 0.15) {
            reach = 1.02 + rand.nextDouble() * 0.06;
            overshoot = true;
        } else if (roll < 0.27) {
            reach = 1.0;
        } else {
            reach = 0.85 + rand.nextDouble() * 0.08;
        }
        // Lognormal pulse: peak velocity at 32-38% of the move.
        double sigma = 0.18 + rand.nextDouble() * 0.10;
        double peakT = mt * (0.32 + rand.nextDouble() * 0.06);
        double mu = Math.log(peakT) + sigma * sigma;
        double ux = dx / D, uy = dy / D;
        double px = -uy, py = ux;
        double theta = Math.atan2(dy, dx);
        // Vertical moves curve more than horizontal ones.
        double dirFactor = 0.5 + 0.8 * Math.abs(Math.sin(theta)) - 0.15 * Math.abs(Math.cos(theta));
        double curvAmp = D * 0.025 * dirFactor * rand.nextGaussian();
        double wobAmp = 1.0 + rand.nextDouble() * 2.0;
        double wobFreq = 1.0 + rand.nextDouble();
        double wobPhase = rand.nextDouble() * 2 * Math.PI;
        // No rapid tremor on the move path: an 8-12 Hz sine, rounded to
        // whole pixels every sample, flips the cursor between adjacent
        // pixels and reads on video as shivering. The path gets its
        // character from the wobble and the OU drift below, both slow.
        double ouA = 0, ouP = 0;
        long t0 = System.currentTimeMillis();
        long moveStart = t0;
        while (true) {
            double t = System.currentTimeMillis() - t0;
            if (t >= mt) break;
            double s = lognormalCDF(t, mu, sigma);
            if (s >= 0.995) break;
            double speed = reach * D * lognormalPDF(t, mu, sigma);
            double dtMs = gammaDt();
            double dtSec = dtMs / 1000.0;
            // Ornstein-Uhlenbeck drift, per axis (along / perpendicular).
            // Small diffusion (0.5): gentle path variation, not jitter.
            ouA += -3.5 * ouA * dtSec + 0.5 * Math.sqrt(dtSec) * rand.nextGaussian();
            ouP += -3.5 * ouP * dtSec + 0.5 * Math.sqrt(dtSec) * rand.nextGaussian();
            // Curvature term, normalised to peak 1.0 at s = 0.4.
            double curv = curvAmp * (s * s * Math.pow(1 - s, 3)) / 0.03456;
            double wob = wobAmp * Math.sin(2 * Math.PI * wobFreq * s + wobPhase);
            double sdnA = 0.04 * speed * rand.nextGaussian();
            double sdnP = 0.04 * speed * rand.nextGaussian();
            double along = s * reach * D + ouA + sdnA;
            double lat = curv + wob + ouP + sdnP;
            r.mouseMove((int) Math.round(sx + ux * along + px * lat),
                        (int) Math.round(sy + uy * along + py * lat));
            Thread.sleep((long) dtMs);
        }
        // Primary endpoint, exact. Overshoot gets a lateral component.
        double endLat = overshoot ? (rand.nextBoolean() ? 1 : -1) * (3 + rand.nextDouble() * 5) : 0;
        int ex = (int) Math.round(sx + ux * reach * D + px * endLat);
        int ey = (int) Math.round(sy + uy * reach * D + py * endLat);
        r.mouseMove(ex, ey);
        curX = ex; curY = ey;
        // Corrective submovements: short smooth glides, never snaps.
        // A correction is needed when the primary missed by more than
        // ~1.5px; a second fine adjustment happens ~25% of the time
        // even when the remaining error is tiny (SigmaDrift's second
        // correction), so a 1px landing error does not trigger a fuss.
        int corrections = 0;
        double rem = Math.hypot(tx - curX, ty - curY);
        while (corrections < 2) {
            boolean need = rem > 1.5;
            boolean fineTune = corrections == 1 && rem > 0.5 && rand.nextDouble() < 0.25;
            if (!need && !fineTune) break;
            Thread.sleep((long) Math.max(30, Math.min(120, lognormalSample(Math.log(60), 0.3))));
            glideCorrect(tx, ty, 80 + rand.nextInt(70));
            corrections++;
            rem = Math.hypot(tx - curX, ty - curY);
        }
        Thread.sleep((long) Math.max(30, Math.min(80, lognormalSample(Math.log(55), 0.3))));
        updateTempo();
        if (debug) {
            long dur = System.currentTimeMillis() - moveStart;
            System.out.printf("[aim] D=%.0f W=%.0f ID=%.2f MT=%.0f reach=%.2f corr=%d actual=%dms%n",
                D, W, id, mt, reach, corrections, dur);
        }
    }

    // One corrective submovement: a short smooth glide (3-6 steps,
    // 80-150ms) with an early velocity peak. Never a snap.
    static void glideCorrect(int tx, int ty, long durMs) throws Exception {
        int sx = curX, sy = curY;
        double dx = tx - sx, dy = ty - sy;
        double D = Math.hypot(dx, dy);
        if (D < 0.5) return;
        int steps = 3 + rand.nextInt(4);
        long start = System.currentTimeMillis();
        for (int i = 1; i <= steps; i++) {
            double t = (double) i / steps;
            double tw = Math.pow(t, 0.75); // time warp: peak velocity early
            double e = tw * tw * (3 - 2 * tw);
            r.mouseMove((int) (sx + dx * e), (int) (sy + dy * e));
            long elapsed = System.currentTimeMillis() - start;
            long sleep = (long) (durMs * t) - elapsed;
            if (sleep > 0) Thread.sleep(sleep);
        }
        int fx = tx + rand.nextInt(3) - 1;
        int fy = ty + rand.nextInt(3) - 1;
        r.mouseMove(fx, fy);
        curX = fx; curY = fy;
    }

    // Short smooth glide with no reaction time (circle entries, wanders).
    static void glideTo(int tx, int ty, long durMs) throws Exception {
        int sx = curX, sy = curY;
        double D = Math.hypot(tx - sx, ty - sy);
        if (D < 3) { curX = tx; curY = ty; return; }
        int steps = 8 + rand.nextInt(6);
        long start = System.currentTimeMillis();
        for (int i = 1; i <= steps; i++) {
            double t = (double) i / steps;
            double tw = Math.pow(t, 0.8);
            double e = tw * tw * (3 - 2 * tw);
            r.mouseMove((int) (sx + (tx - sx) * e), (int) (sy + (ty - sy) * e));
            long elapsed = System.currentTimeMillis() - start;
            long sleep = (long) (durMs * t) - elapsed;
            if (sleep > 2) Thread.sleep(sleep);
        }
        curX = tx; curY = ty;
    }

    // Quick jerky mover for fidgets and wanders: 3-5 uneven steps, no
    // overshoot correction, lands within +/-3px. Never the full aimMove.
    static void jerkMove(int tx, int ty) throws Exception {
        int sx = curX, sy = curY;
        double D = Math.hypot(tx - sx, ty - sy);
        if (D < 3) { curX = tx; curY = ty; return; }
        int steps = 3 + rand.nextInt(3);
        double[] frac = new double[steps];
        double sum = 0;
        for (int i = 0; i < steps; i++) { frac[i] = 0.5 + rand.nextDouble(); sum += frac[i]; }
        double acc = 0;
        for (int i = 0; i < steps; i++) {
            acc += frac[i] / sum;
            r.mouseMove((int) (sx + (tx - sx) * acc), (int) (sy + (ty - sy) * acc));
            Thread.sleep(8 + rand.nextInt(8));
        }
        int fx = tx + rand.nextInt(7) - 3;
        int fy = ty + rand.nextInt(7) - 3;
        r.mouseMove(fx, fy);
        curX = fx; curY = fy;
    }

    // ---------- clicks ----------

    static void click() throws Exception {
        // Arrival-to-press pause (the decision): 40-250ms, never ~10ms.
        double dwell = lognormalSample(Math.log(110), 0.45);
        microDrift((long) Math.max(40, Math.min(250, dwell)));
        r.mousePress(InputEvent.BUTTON1_DOWN_MASK);
        // Press hold, lognormal around ~100ms, with a 1-2px drift.
        double hold = lognormalSample(Math.log(95), 0.20);
        hold = Math.max(60, Math.min(120, hold));
        int dirX = rand.nextBoolean() ? 1 : -1;
        int dirY = rand.nextBoolean() ? 1 : -1;
        long start = System.currentTimeMillis();
        int steps = 2 + rand.nextInt(2);
        for (int i = 0; i < steps; i++) {
            Thread.sleep((long) (hold / steps));
            curX += dirX * (rand.nextBoolean() ? 1 : 0);
            curY += dirY * (rand.nextBoolean() ? 1 : 0);
            r.mouseMove(curX, curY);
        }
        long elapsed = System.currentTimeMillis() - start;
        if (elapsed < hold) Thread.sleep((long) (hold - elapsed));
        r.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
        Thread.sleep((long) Math.max(50, Math.min(180, lognormalSample(Math.log(100), 0.3))));
    }

    static void rclick() throws Exception {
        double dwell = lognormalSample(Math.log(110), 0.45);
        microDrift((long) Math.max(40, Math.min(250, dwell)));
        r.mousePress(InputEvent.BUTTON3_DOWN_MASK);
        double hold = lognormalSample(Math.log(95), 0.20);
        hold = Math.max(60, Math.min(120, hold));
        Thread.sleep((long) hold);
        r.mouseRelease(InputEvent.BUTTON3_DOWN_MASK);
        Thread.sleep((long) Math.max(50, Math.min(180, lognormalSample(Math.log(100), 0.3))));
    }

    // Click a point inside a box, drawn from a Gaussian centred on the
    // button and clamped to the box -- never uniform across the box, and
    // never the same pixel twice. With allowMiss, 15% of the time the
    // first click lands 8-18px above or below the box, then it corrects.
    static void clickBox(int x1, int y1, int x2, int y2, boolean allowMiss) throws Exception {
        int cx = (x1 + x2) / 2, cy = (y1 + y2) / 2;
        int w = x2 - x1, h = y2 - y1;
        if (allowMiss && rand.nextDouble() < 0.15) {
            if (debug) System.out.println("[misclick] first click missed the box");
            int mx = x1 + rand.nextInt(w + 1);
            int my = rand.nextBoolean() ? y1 - (8 + rand.nextInt(10)) : y2 + (8 + rand.nextInt(10));
            aimMove(mx, my, w);
            click();
            Thread.sleep((long) Math.max(250, Math.min(600, lognormalSample(Math.log(380), 0.3))));
        }
        int px = (int) Math.round(cx + rand.nextGaussian() * (w / 6.0));
        int py = (int) Math.round(cy + rand.nextGaussian() * (h / 6.0));
        px = Math.max(x1, Math.min(x2, px));
        py = Math.max(y1, Math.min(y2, py));
        aimMove(px, py, w);
        click();
    }

    // ---------- fidget ----------

    // Stateful fidgeting: stay in one mode (circle / drift / wiggle) for
    // a stretch, and fidget harder the longer the wait goes on.
    static void fidget(int ms) throws Exception {
        long start = System.currentTimeMillis();
        long end = start + ms;
        int mode = rand.nextInt(3);
        long modeStart = start;
        while (System.currentTimeMillis() < end) {
            double frac = (double) (System.currentTimeMillis() - start) / ms;
            double intensity = 1.0 + 0.8 * frac;
            if (System.currentTimeMillis() - modeStart > 600 + rand.nextInt(900)
                    && rand.nextDouble() < 0.5) {
                mode = rand.nextInt(3);
                modeStart = System.currentTimeMillis();
            }
            if (mode == 0) {
                int rad = (int) ((8 + rand.nextInt(14)) * intensity);
                int steps = 10 + rand.nextInt(8);
                int ccx = curX, ccy = curY;
                double a0 = rand.nextDouble() * 2 * Math.PI;
                for (int i = 0; i <= steps; i++) {
                    double a = a0 + 2 * Math.PI * i / steps;
                    r.mouseMove(ccx + (int) (Math.cos(a) * rad), ccy + (int) (Math.sin(a) * rad));
                    Thread.sleep(12 + rand.nextInt(14));
                }
                curX = ccx + (int) (Math.cos(a0) * rad);
                curY = ccy + (int) (Math.sin(a0) * rad);
            } else if (mode == 1) {
                int nx = curX + (int) ((rand.nextInt(41) - 20) * intensity);
                int ny = curY + (int) ((rand.nextInt(31) - 15) * intensity);
                jerkMove(nx, ny);
                Thread.sleep(60 + rand.nextInt(120));
            } else {
                for (int i = 0; i < 4 + rand.nextInt(4); i++) {
                    r.mouseMove(curX + rand.nextInt(7) - 3, curY + rand.nextInt(7) - 3);
                    Thread.sleep(30 + rand.nextInt(40));
                }
            }
            Thread.sleep(80 + rand.nextInt(200));
        }
    }

    // ---------- sloppy highlight circle ----------

    // Circle widely around a point as if highlighting it. Random entry
    // angle, elliptical, breathing radius, varying angular speed,
    // sometimes only a 270-degree arc, sometimes a partial retrace.
    // Never a geometrically perfect loop.
    static void circle(int cx, int cy, int radius, int loops) throws Exception {
        double rx = radius * (0.85 + rand.nextDouble() * 0.30);
        double ry = radius * (0.85 + rand.nextDouble() * 0.30);
        double entry = rand.nextDouble() * 2 * Math.PI;
        int ex = cx + (int) (Math.cos(entry) * rx);
        int ey = cy + (int) (Math.sin(entry) * ry);
        glideTo(ex, ey, 200 + rand.nextInt(150));
        double totalAngle = loops * 2 * Math.PI;
        if (rand.nextDouble() < 0.25) {
            totalAngle = Math.max(1.5 * Math.PI, (loops - 1) * 2 * Math.PI + 1.5 * Math.PI);
        }
        double phase1 = rand.nextDouble() * 2 * Math.PI;
        double phase2 = rand.nextDouble() * 2 * Math.PI;
        int steps = (int) (40 * loops);
        double angle = entry;
        for (int i = 1; i <= steps; i++) {
            double frac = (double) i / steps;
            // Warped progress: angular speed varies by about +/-38%.
            double wfrac = frac + 0.03 * Math.sin(2 * Math.PI * frac * 2 + phase1);
            double a = entry + totalAngle * wfrac;
            double breathe = 1 + 0.12 * Math.sin(2 * a + phase1) + 0.05 * Math.sin(5 * a + phase2);
            r.mouseMove(cx + (int) (Math.cos(a) * rx * breathe),
                        cy + (int) (Math.sin(a) * ry * breathe));
            Thread.sleep(12 + rand.nextInt(10));
            angle = a;
        }
        curX = cx + (int) (Math.cos(angle) * rx);
        curY = cy + (int) (Math.sin(angle) * ry);
        if (rand.nextDouble() < 0.3) {
            double back = (60 + rand.nextInt(60)) * Math.PI / 180.0;
            double startA = angle;
            int bsteps = 8 + rand.nextInt(6);
            for (int i = 1; i <= bsteps; i++) {
                double a = startA - back * i / bsteps;
                double breathe = 1 + 0.12 * Math.sin(2 * a + phase1) + 0.05 * Math.sin(5 * a + phase2);
                r.mouseMove(cx + (int) (Math.cos(a) * rx * breathe),
                            cy + (int) (Math.sin(a) * ry * breathe));
                Thread.sleep(12 + rand.nextInt(10));
            }
            curX = cx + (int) (Math.cos(startA - back) * rx);
            curY = cy + (int) (Math.sin(startA - back) * ry);
        }
        Thread.sleep(150 + rand.nextInt(200));
    }

    // ---------- scrolling ----------

    // Scroll in bursts of 2-4 notches with accelerate-cruise-decelerate
    // spacing, read pauses between bursts, and an occasional overshoot
    // of 1-2 notches followed by a small corrective scroll back.
    static void wheel(int notches) throws Exception {
        int dir = notches > 0 ? 1 : -1;
        int n = Math.abs(notches);
        if (n == 0) return;
        int done = 0;
        boolean overshoot = rand.nextDouble() < 0.2 && n >= 3;
        while (done < n) {
            int burst = Math.min(n - done, 2 + rand.nextInt(3));
            long base = (long) Math.max(60, Math.min(160, lognormalSample(Math.log(95), 0.25)));
            for (int i = 0; i < burst; i++) {
                r.mouseWheel(dir);
                double prof = 1.4 - 0.8 * Math.sin(Math.PI * (i + 1) / (burst + 1));
                Thread.sleep((long) (base * prof));
                done++;
            }
            if (done < n) {
                long rp = (long) Math.max(400, Math.min(3000, lognormalSample(Math.log(1100), 0.5)));
                microDrift(rp);
            }
        }
        if (overshoot) {
            Thread.sleep(300 + rand.nextInt(400));
            int extra = 1 + rand.nextInt(2);
            for (int i = 0; i < extra; i++) { r.mouseWheel(dir); Thread.sleep(90 + rand.nextInt(60)); }
            Thread.sleep(300 + rand.nextInt(400));
            for (int i = 0; i < extra; i++) { r.mouseWheel(-dir); Thread.sleep(90 + rand.nextInt(60)); }
        }
    }

    // ---------- typing ----------

    static void pressCharHold(char ch, long holdMs) throws Exception {
        int code = KeyEvent.getExtendedKeyCodeForChar(ch);
        boolean upper = Character.isUpperCase(ch) || "~!@#$%^&*()_+{}|:\"<>?".indexOf(ch) >= 0;
        if (upper) r.keyPress(KeyEvent.VK_SHIFT);
        r.keyPress(code);
        Thread.sleep(holdMs);
        r.keyRelease(code);
        if (upper) r.keyRelease(KeyEvent.VK_SHIFT);
    }

    // Human typing: lognormal gaps (120-280ms), bigram bursts for common
    // pairs, occasional 300-600ms hesitation, rare ~2% typo on a digit
    // followed by backspace-and-retype (amounts only, never the name).
    // Ends with a 200-600ms hand-transition pause before the next move.
    static void type(String s) throws Exception {
        char prev = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\n') { key("ENTER"); prev = 0; continue; }
            double gap = lognormalSample(Math.log(180), 0.30);
            gap = Math.max(120, Math.min(280, gap));
            if (prev != 0 && BIGRAMS.contains(("" + prev + ch).toLowerCase())) gap *= 0.65;
            if (rand.nextDouble() < 0.08) gap += 300 + rand.nextDouble() * 300;
            Thread.sleep((long) gap);
            if (Character.isDigit(ch) && rand.nextDouble() < 0.02) {
                char wrong;
                do { wrong = (char) ('0' + rand.nextInt(10)); } while (wrong == ch);
                pressCharHold(wrong, (long) Math.max(50, Math.min(130, lognormalSample(Math.log(85), 0.25))));
                Thread.sleep(150 + rand.nextInt(150));
                key("BACKSPACE");
                Thread.sleep(120 + rand.nextInt(120));
            }
            double hold = lognormalSample(Math.log(85), 0.25);
            pressCharHold(ch, (long) Math.max(50, Math.min(130, hold)));
            prev = ch;
        }
        Thread.sleep((long) Math.max(200, Math.min(600, lognormalSample(Math.log(350), 0.35))));
    }

    // Deliberately slow typing, for a name being entered on camera.
    // No typos, no bigram bursts, occasional hesitation.
    static void typeSlow(String s) throws Exception {
        for (char ch : s.toCharArray()) {
            if (ch == '\n') { key("ENTER"); continue; }
            double gap = lognormalSample(Math.log(320), 0.30);
            gap = Math.max(200, Math.min(450, gap));
            if (rand.nextDouble() < 0.05) gap += 300 + rand.nextDouble() * 200;
            Thread.sleep((long) gap);
            double hold = lognormalSample(Math.log(180), 0.25);
            pressCharHold(ch, (long) Math.max(120, Math.min(280, hold)));
        }
        Thread.sleep((long) Math.max(300, Math.min(700, lognormalSample(Math.log(450), 0.35))));
    }

    // ---------- keys, paste, screenshot ----------

    static void key(String k) throws Exception {
        int code;
        boolean ctrl = false, shift = false, alt = false;
        String kk = k;
        if (kk.startsWith("C+")) { ctrl = true; kk = kk.substring(2); }
        if (kk.startsWith("S+")) { shift = true; kk = kk.substring(2); }
        if (kk.startsWith("A+")) { alt = true; kk = kk.substring(2); }
        switch (kk) {
            case "ENTER": code = KeyEvent.VK_ENTER; break;
            case "TAB": code = KeyEvent.VK_TAB; break;
            case "SPACE": code = KeyEvent.VK_SPACE; break;
            case "ESC": code = KeyEvent.VK_ESCAPE; break;
            case "F4": code = KeyEvent.VK_F4; break;
            case "F6": code = KeyEvent.VK_F6; break;
            case "DOWN": code = KeyEvent.VK_DOWN; break;
            case "UP": code = KeyEvent.VK_UP; break;
            case "LEFT": code = KeyEvent.VK_LEFT; break;
            case "RIGHT": code = KeyEvent.VK_RIGHT; break;
            case "HOME": code = KeyEvent.VK_HOME; break;
            case "END": code = KeyEvent.VK_END; break;
            case "PGDN": code = KeyEvent.VK_PAGE_DOWN; break;
            case "PGUP": code = KeyEvent.VK_PAGE_UP; break;
            case "DELETE": code = KeyEvent.VK_DELETE; break;
            case "BACKSPACE": code = KeyEvent.VK_BACK_SPACE; break;
            default: code = KeyEvent.getExtendedKeyCodeForChar(kk.charAt(0));
        }
        if (ctrl) r.keyPress(KeyEvent.VK_CONTROL);
        if (shift) r.keyPress(KeyEvent.VK_SHIFT);
        if (alt) r.keyPress(KeyEvent.VK_ALT);
        r.keyPress(code);
        Thread.sleep(50 + rand.nextInt(50));
        r.keyRelease(code);
        if (alt) r.keyRelease(KeyEvent.VK_ALT);
        if (shift) r.keyRelease(KeyEvent.VK_SHIFT);
        if (ctrl) r.keyRelease(KeyEvent.VK_CONTROL);
        Thread.sleep(80 + rand.nextInt(80));
    }

    static void pasteFile(String path) throws Exception {
        String content = Files.readString(Paths.get(path));
        StringSelection ss = new StringSelection(content);
        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(ss, null);
        Thread.sleep(300);
        key("C+v");
        Thread.sleep((long) Math.max(200, Math.min(600, lognormalSample(Math.log(350), 0.35))));
    }

    // Screenshot with the Robot's own screen capture: fully
    // cross-platform (Windows, macOS, Linux), no ffmpeg needed, and
    // it captures whatever display the driver is running on instead
    // of a hardcoded X11 display and size.
    static void shot(String path) throws Exception {
        Rectangle screen = new Rectangle(Toolkit.getDefaultToolkit().getScreenSize());
        BufferedImage img = r.createScreenCapture(screen);
        String fmt = path.toLowerCase().endsWith(".jpg") || path.toLowerCase().endsWith(".jpeg") ? "jpg" : "png";
        javax.imageio.ImageIO.write(img, fmt, new File(path));
    }

    // ---------- waits / parks ----------

    static void rest(long baseMs) throws Exception {
        double ms = baseMs * Math.exp(rand.nextGaussian() * 0.25);
        ms = Math.max(baseMs * 0.5, Math.min(baseMs * 1.6, ms));
        microDrift((long) ms);
    }

    static void readPause(long baseMs) throws Exception {
        double ms = lognormalSample(Math.log(baseMs), 0.5);
        microDrift((long) Math.max(500, Math.min(5000, ms)));
    }

    // Build wait: the mouse stays where it is (resting on Run), but the
    // wait itself varies instead of being a fixed constant.
    static void buildWait(long baseMs) throws Exception {
        double ms = lognormalSample(Math.log(baseMs), 0.12);
        microDrift((long) Math.max(baseMs * 0.8, Math.min(baseMs * 1.2, ms)));
    }

    // Slow wander to a neutral spot (status message, history, empty
    // space) instead of always going straight to the next control.
    static void park(int x, int y) throws Exception {
        wanderMove(x, y);
        Thread.sleep((long) Math.max(400, Math.min(900, lognormalSample(Math.log(600), 0.3))));
    }

    static void wanderMove(int tx, int ty) throws Exception {
        int sx = curX, sy = curY;
        double D = Math.hypot(tx - sx, ty - sy);
        if (D < 10) { microDrift(400); return; }
        int segs = 3 + rand.nextInt(3);
        for (int i = 1; i <= segs; i++) {
            double f = (double) i / segs;
            double wx = sx + (tx - sx) * f + (rand.nextDouble() - 0.5) * 30;
            double wy = sy + (ty - sy) * f + (rand.nextDouble() - 0.5) * 30;
            jerkMove((int) wx, (int) wy);
            Thread.sleep(80 + rand.nextInt(120));
        }
        jerkMove(tx, ty);
    }
}
