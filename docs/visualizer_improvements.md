# Visualizer Improvements — Combined Proposal

**Status:** Draft for review (merged from two independent proposals — see [§0](#0-provenance--reconciliation))
**Target release:** MusicPlayer `5.0` · **No swing-extras release required** (see [§5.5](#55-no-swing-extras-release-required))
**Scope:** (a) audio-reactive visualizers, (b) better utilization of the existing Java2D pipeline.
**Explicitly out of scope:** shipping or binding native libraries (FFM/SDL/OpenGL-via-FFM), new audio backends. See [§9](#9-future-expansion-deferred).

> **Scout/design document only.** No application or extension source code has been changed. The sibling
> repositories (`ext-mp-ai-visualizers`, `ext-mp-scenery`, `swing-extras`) were inspected read-only, and the
> core claims below were re-verified against the actual source before merging.

---

## Goals

1. **Improve visualizer performance without shackling ourselves to platform-specific native dependencies
   outside of what Java gives us.** Concretely: no shipped JNI, no FFM bindings, no per-platform `.so`
   binaries in the jar. Using rendering pipelines that already live *inside the JDK* is acceptable — a human
   reviewer has confirmed the constraint means *"no native libraries distributed with our application."*
2. **Develop a way to allow audio-reactive visualizers**, without breaking extension jars that are downloaded
   dynamically at runtime.

---

## 0. Provenance & Reconciliation

This document merges two independently produced proposals:

- **Mistral** — `visualizer_improvements_mistral.md`. Strong on edge cases, security, per-visualizer hotspots,
  and core-loop hygiene (windowed fallback, `contentsLost`, overlay timing).
- **Qwen** — `visualizer_improvements_qwen.md` (rev 2). Strong on measured on-screen throughput, the OpenGL
  pipeline discovery, the resolved `sync()` question, and the backward-compatible extension contract.

The two are complementary, not contradictory, on most points. Where they genuinely differed, the resolution
below favors the proposal with the better evidence or the one that better serves the two stated goals.

| # | Point of disagreement | Mistral | Qwen | **Resolution in this doc** |
|---|---|---|---|---|
| 1 | `-Dsun.java2d.opengl=true` | "Avoid proprietary `sun.*` pipeline flags as a portable solution." | Measured **2.15×** faster on the on-screen path; ships nothing; human confirmed the constraint allows it. | **Adopt as Step 0**, with mitigations: log the active pipeline at startup, keep a user-facing kill switch, re-benchmark on the dual-monitor rig. (`sun.*` is unsupported and could change in a future JDK — that risk is real but bounded by the fallback story.) |
| 2 | `Toolkit.sync()` | "Profile with and without before removing." | rev 2 measured it at **0.008 ms** and confirmed experimentally it is load-bearing (removing it causes dual-monitor stutter). | **Resolved: keep it, every frame, unconditionally.** Qwen's rev-2 evidence supersedes Mistral's open question. Do not perturb it. |
| 3 | Benchmark basis | Measured **offscreen `BufferedImage`** only (understates the on-screen cost by ~2×). | rev 2 corrected this: re-measured the **on-screen `BufferStrategy`** path that fullscreen actually uses. | **Lead with on-screen numbers** for fullscreen; keep offscreen numbers for the windowed fallback and internal buffers. |
| 4 | Audio API shape | Push-style `onAudioFrame(AudioFrame)` callback / optional `AudioReactive` interface. | Pull-style `AudioAnalysis` service carried on a `VisualizerContext`. | **Adopt Qwen's pull-style + context** (cleaner threading: the render thread is the only consumer; no second dispatch path into extension code). **Fold in Mistral's safeguards**: track generation/sequence, defined neutral/silent semantics, exception isolation, never expose raw PCM. |
| 5 | Audio route | Route A (precomputed timeline) = MVP, Route B (live `SourceDataLine`) = full feature. | Option B (precomputed) for 5.0; Option A (live tap) deferred. | Both converge. **Precomputed timeline ships in 5.0; live tap deferred** to [§9](#9-future-expansion-deferred). |
| 6 | Where new audio classes live | — | Proposed `SpectrumTimeline` + bloom helper in **swing-extras 3.1.0**. | **Place them in musicplayer.** Nothing in the 5.0 plan requires a swing-extras change, and the owner prefers to avoid forcing a swing-extras release. Promote to swing-extras later only if a second consumer appears. |

---

## 1. Executive summary

Two capabilities are being held back by things that are *not* actually hard:

1. **Audio reactivity.** We already decode the file to raw PCM in our own background thread, for a different
   purpose (waveform peaks), and throw the samples away. The data a visualizer needs is already being produced.
   We do **not** need `Clip` to expose samples, and we do **not** need a native audio tap.

2. **Java2D is not inherently slow — the default software pipeline is.** The JDK ships a hardware-accelerated
   OpenGL pipeline that Java2D can use via a single launch flag (`-Dsun.java2d.opengl=true`). On the test rig it
   makes the real fullscreen render path **2.15× faster** with zero code changes and nothing to ship. This is
   the single biggest win available and it costs one line in the launcher.

Neither goal requires leaving pure Java or adding a dependency.

**Recommended sequencing:** pipeline flag first (it re-baselines every other measurement), then the Java2D
allocation/hygiene fixes, then the audio data layer, then the extension-contract change. The contract change is
designed to be **strictly additive** so existing extension jars keep working.

---

## 2. Current state — measured, not guessed

### 2.1 The rendering budget

`VisualizationThread.AnimationSpeed` defines the frame budget (verified: `LOW=90`, `MEDIUM=45`, `HIGH=25`):

| Speed | `delayMs` | Budget |
|---|---|---|
| LOW | 90 | 11.1 fps |
| MEDIUM | 45 | 22.2 fps |
| HIGH (default) | 25 | **40 fps** |

Note this is a *sleep-to-cadence* loop, not a vsync-locked one. Even a fast renderer is capped at 40 fps by the
25 ms sleep at HIGH. A true 60 fps target needs a different pacing policy, not just a faster renderer (see
[§4.8](#48-core-loop-hygiene)).

### 2.2 Measured Java2D throughput at 1920×1080

> **Basis correction (carried from Qwen rev 2).** Offscreen `BufferedImage` rendering is *not* what the
> fullscreen path does. `VisualizationThread` draws into `strategy.getDrawGraphics()` — an on-screen surface.
> The two behave very differently under different pipelines, so on-screen numbers are authoritative for
> fullscreen and offscreen numbers are authoritative for the windowed fallback / internal buffers.

**On-screen `BufferStrategy` path (what fullscreen actually uses), 2000 gradient polys:**

| Pipeline | ms/frame | fps | vs. 25 ms budget |
|---|---|---|---|
| XR (default) | **83.5** | 12.0 | **3.3× over** |
| OpenGL (`-Dsun.java2d.opengl=true`) | **38.8** | 25.8 | 1.55× over |

**Offscreen `BufferedImage` path (windowed fallback / internal buffers):**

| Surface | XR | OpenGL |
|---|---|---|
| `TYPE_INT_ARGB` | 45.0 | 45.6 |
| `createCompatibleImage()` | 41.5 | 41.2 |

Three things fall out of this:

1. The **real** overrun on the default pipeline is **3.3×**, not the ~1.8× an offscreen-only measurement
   suggests. The `ext-mp-ai-visualizers` hexagons were never going to hit 40 fps.
2. The pipeline flag fixes most of it — **but not all of it**. Even accelerated, 38.8 ms still misses the
   25 ms budget, so [§4.2](#42-stop-allocating-in-the-render-loop) is still required.
3. **Offscreen rendering is unaffected by the pipeline.** Any visualizer that pre-renders into its own
   `new BufferedImage(...)` gets no acceleration at all. This is exactly what
   `FloatingHexagons_Qwen36_35B_A3B` does and it needs to change ([§4.3](#43-draw-to-the-surface-youre-given)).

**Supplementary microbenchmark (Mistral, offscreen, 1920×1080).** These confirm *where* the cost is rather than
predicting fullscreen fps:

| Operation | Approx. time / iteration |
|---|---:|
| Opaque full-screen `fillRect` (`TYPE_INT_RGB` / `TYPE_INT_ARGB`) | 0.17 ms |
| Full-screen RGB `drawImage` | 0.29–0.35 ms |
| Full-screen radial gradient, newly created paint | 7.37 ms |
| Full-screen radial gradient, **cached paint** | 7.25 ms |
| 40 gradient hexagons with three glow layers + strokes | 10–12 ms |
| Same artwork **pre-rendered once** and blitted 40× | ~1.7 ms |

The useful conclusion: simple fills/copies are cheap; gradients, antialiased paths, alpha layers, and repeated
scaling dominate. **Caching a `RadialGradientPaint` does not materially help** (7.37 → 7.25 ms) — the
rasterizer is the cost. **Pre-rendering the expensive artwork once** is a several-fold win. This is the
empirical basis for [§4.2](#42-stop-allocating-in-the-render-loop).

### 2.3 Where the time actually goes (once the pipeline is fixed)

Per-frame allocation inside the render loop. From `FloatingHexagons_Qwen36_35B_A3B`:

```java
// Allocated per hexagon, per frame:
Color fillColor = new Color(c[0], c[1], c[2]);
Color lightFill = new Color(...);
Color darkFill  = new Color(...);
RadialGradientPaint fillPaint = new RadialGradientPaint(
    hex.x, hex.y, r * 0.8f,
    new float[]{0f, 0.5f, 1.0f},                    // allocation
    new Color[]{lightFill, fillColor, darkFill},    // allocation
    CycleMethod.NO_CYCLE);
```

Six-plus short-lived objects per hexagon per frame. At 2000 hexagons × 40 fps that's **~480,000 allocations
per second** for the GC to chase. This is the remaining cost after the pipeline fix, and it is entirely
avoidable. (Mistral's framing: the allocation reduction helps GC, but it will not rescue an inherently
expensive per-pixel effect — pair it with sprite pre-rendering, not just object reuse.)

### 2.4 Other findings

- `VisualizationThread:461` — `Toolkit.getDefaultToolkit().sync()` runs every frame. **This is fine. See
  [§4.6](#46-toolkitsync--resolved-leave-it-alone) — resolved, do not touch.**
- `VisualizationThread:425` — `strategy.contentsLost()` is **only logged** (`logger.severe`). A robust
  `BufferStrategy` loop should handle lost/restored contents rather than continuing to present a potentially
  invalid buffer.
- `VisualizationThread:387` — `overlayRenderCountdown -= animationSpeed.delayMs`. The overlay refresh uses the
  *nominal* delay, not elapsed time, so slow frames make the supposed one-second overlay refresh take longer.
- `VisualizationThread:466` — frame pacing uses `System.currentTimeMillis()`. Wall-clock changes and variable
  frame rates make motion speed inconsistent; prefer `System.nanoTime()` for pacing and animation.
- `VisualizationWindow:171` — `createBufferStrategy(2)`, double-buffered only.
- `VisualizationThread:278` — `createCompatibleImage` is commented out (see
  [§4.4](#44-createcompatibleimage--worth-doing-dont-oversell-it)).
- **No delta-time is passed to visualizers.** `RollingWaveVisualizer` does `gradientPosition += speed` per
  frame, so its animation speed is a function of achieved frame rate. Two users on different hardware see
  different animation speeds. This is a latent correctness bug, and it gets *more* visible once
  [§4.1](#41-enable-the-hardware-accelerated-opengl-pipeline--biggest-win-zero-code) changes the achieved frame
  rate.
- `VisualizationTrackInfo.currentTimeSeconds` is an **`int`** of seconds; progress events fire every 250 ms. Far
  too coarse for audio reactivity.
- Only `AlphaComposite.SRC_OVER` is used across all four codebases (11 of 12 call sites).
- The windowed fallback renders into a full-screen `TYPE_INT_ARGB` `BufferedImage` and calls
  `ImagePanel.setImage(image)` every frame (a full Swing repaint per frame). It is documented in-source as
  having terrible performance and must not be used as the fullscreen baseline. See
  [§4.9](#49-the-windowed-fallback-needs-its-own-active-rendering-path).

---

## 3. Part 1 — Audio reactivity

### 3.1 Why the "we can't" belief is wrong

The playback path today:

```
AudioUtil.openPlaybackStream(File)     ← musicplayer, OUR code  (AudioUtil:91)
        ↓  AudioInputStream (PCM_SIGNED 16-bit)
PlaybackThread(audioStream, ...)       ← swing-extras
        ↓  clip.open(audioStream)      (PlaybackThread:61)
javax.sound.sampled.Clip               ← the dead end
```

`Clip` is indeed a dead end: `clip.open()` buffers the stream and its listener API is only
`started()` / `updateProgress(...)` / `stopped(...)`. There is no sample callback and no `SourceDataLine.write`
loop in this path. **But we never needed `Clip` to get samples.** Two facts:

1. **`AudioUtil.openPlaybackStream()` is our chokepoint.** It returns a plain `AudioInputStream` of decoded PCM.
   Nothing about `Clip` prevents us from observing that stream.
2. **We already do exactly this.** `WaveformBuildThread` opens the same stream via `openPlaybackStream()`
   (`WaveformBuildThread:79`), reads it in a loop (`:94`), and decodes samples — raw PCM, in our own code, right
   now, at `MIN_PRIORITY`, honoring a `keepGoing` cancellation flag. The third-party library (`mp3spi`/`jlayer`)
   only does format *decoding*; it has already handed us PCM.

The "limitation" is that we decode it once for waveforms and discard it. The data we need is already being
produced and thrown away.

### 3.2 Design decision: precomputed timeline now, live tap later

**Option A — Live tap.** Replace `Clip` with `SourceDataLine`, a streaming write loop with a natural tap point.

- ✅ Reflects actual output; low memory; no second decode.
- ❌ Requires rewriting swing-extras `PlaybackThread`; new failure modes (underruns, buffering, manual position
  tracking); higher risk; must own pause/resume/seek/stop/end-of-stream/line-errors correctly.

**Option B — Precomputed spectrum timeline.** Extend the *existing* background decode pass to also emit a
compact spectrum timeline, indexed by playback position.

- ✅ **Zero changes to the playback path.** Zero risk to audio.
- ✅ Reuses the existing, already-thread-safe `WaveformPeaks` pattern.
- ✅ Seeking backwards works correctly (random access by time) — arguably *better* than a live tap.
- ✅ Pausing freezes the spectrum naturally.
- ❌ Decodes the file up front (already happens for waveforms) and needs a precise playback-position source.

**Recommendation: Option B for 5.0.** It is the low-hanging fruit and reuses machinery we already trust.
Option A remains the right long-term answer and is recorded in [§9](#9-future-expansion-deferred).

> A second independent decode thread merely guessing synchronization from `currentTimeSeconds` would be the
> wrong shortcut: it adds CPU/disk work and drifts. Capturing microphone or speaker output is not portable and
> would introduce the native/platform complications we're explicitly avoiding.

### 3.3 Cost of Option B — cheaper than it looks

A spectrum timeline does not need full fidelity. Visualizers want ~32–64 logarithmically spaced bands updated
at roughly frame rate.

| Track length | Update rate | Bands | Storage (`short`) |
|---|---|---|---|
| 5 min | 50 Hz | 64 | **3.8 MB** |
| 10 min | 50 Hz | 64 | 7.7 MB |
| 60 min | 30 Hz | 32 | 6.9 MB |

CPU: a 1024-point FFT is tens of microseconds. At 512-sample buckets that's ~86 FFTs per second *of audio*. A
5-minute track is ~26,000 FFTs ≈ **~1 second of CPU, once, in a background thread that is already running.**
Negligible.

Store bands as quantized `short` (0–32767) rather than `float` — halves memory, and visual accuracy does not
suffer.

> **Note:** the spectrum update rate should track the *render* frame rate, not exceed it. At HIGH we render
> 40 fps; 50 Hz of spectrum data is already more than we can display. Make the rate adaptive.

### 3.4 Keep audio out of `VisualizationTrackInfo`

`VisualizationTrackInfo` is deliberately immutable and published via a volatile reference (Issue #107 — a real
data-race fix; the javadoc says *"do not add setters"*). It is rebuilt on 250 ms progress ticks. Audio data
updates at ~50 Hz. Putting it in that snapshot would mean rebuilding an immutable object 50×/second and would
violate the class's documented contract. **Do not do this.**

Instead: audio is a **separate, pull-based service**. The visualizer asks for data into a caller-supplied array.
No allocation, no stale reads, no GC pressure, no contention with the existing snapshot mechanism.

### 3.5 New API

**Placement decision (resolves Qwen open question #3):** these classes live in **musicplayer**, not
swing-extras. Nothing in the 5.0 plan requires a swing-extras change, and the owner prefers to avoid forcing a
swing-extras release. If a second application ever needs the analysis API, promote it to swing-extras then.

In musicplayer (`ca.corbett.musicplayer.audio`) — generic, reusable, testable:

```java
/**
 * Time-indexed spectrum data for a single decoded track.
 * Built by a background decode pass; read by render threads.
 * All read methods are allocation-free and thread-safe.
 */
public class SpectrumTimeline {

    /** Number of frequency bands available. */
    public int getBandCount();

    /** Fill dest with normalized (0..1) band energies at the given playback position. */
    public void getSpectrum(float[] dest, long positionMillis);

    /** Overall RMS level, 0..1. */
    public float getLevel(long positionMillis);

    /** Convenience: energy in the lowest / middle / highest third of the spectrum. */
    public float getBass(long positionMillis);
    public float getMid(long positionMillis);
    public float getTreble(long positionMillis);

    /** True once the decode pass has covered the whole track. */
    public boolean isComplete();

    /** Track generation / sequence id, so stale frames from a prior track or seek are rejected. */
    public long getGeneration();
}
```

In musicplayer (`ca.corbett.musicplayer.ui`) — the visualizer-facing contract:

```java
/**
 * Read-only view of the currently playing track's audio analysis.
 * Obtained by visualizers via VisualizerContext. Never null; if no analysis
 * is available for the current track, methods return neutral values.
 */
public interface AudioAnalysis {

    /** True if real data is available (vs. neutral fallback). */
    boolean isAvailable();

    /** Fill dest with normalized band energies at the current playback position. */
    void getSpectrum(float[] dest);

    int getBandCount();

    float getLevel();
    float getBass();
    float getMid();
    float getTreble();

    /** Current playback position in ms. Interpolated between progress ticks. */
    long getPositionMillis();

    /** Playing / paused / stopped state, so a visualizer can render a defined silent frame. */
    PlaybackState getPlaybackState();
}
```

Also expose the **waveform** while we're here — `WaveformPeaks` already exists per-track and is currently only
used to draw the small waveform in the playlist. Surfacing it makes "scrubbing waveform" visualizers trivial,
and it's free.

**Safeguards folded in from Mistral** (these apply regardless of pull vs. push):

- **Immutable, bounded values.** Never expose a mutable `float[]` that visualizers can modify. Fixed band count,
  fixed update rate, bounded timeline memory.
- **Generation / track id.** A frame from a previous track, a seek, or a stopped playback must not leak into the
  new track. `getGeneration()` lets the render loop reject stale data.
- **Defined silent/neutral semantics.** On pause/stop, publish a defined silent frame or neutral values — never
  a null array that visualizers are expected to guess about.
- **Exception isolation.** An audio read that throws must not kill the render loop. Wrap audio access with the
  same isolation the render loop already applies to `RuntimeException`.
- **Never expose raw PCM** or arbitrary audio-file handles to extensions. Expose the smallest useful feature set.

> **Considered and rejected — Mistral's push-style callback.** Mistral proposed a concrete no-op
> `onAudioFrame(AudioFrame)` on `VisualizationManager.Visualizer` (or an optional `AudioReactive` interface),
> with the audio worker publishing an immutable latest frame and the render loop invoking the callback. That is
> also backward-compatible, but it introduces a *second* dispatch path into extension code and forces careful
> ordering/generation handling between the audio worker and the render thread. The pull-style `AudioAnalysis`
> carried on `VisualizerContext` makes the render thread the sole consumer, which collapses the whole class of
> concurrency bugs Mistral had to guard against. We keep Mistral's *safeguards* but adopt Qwen's *delivery
> mechanism*.

### 3.6 Position tracking

`VisualizationTrackInfo.getCurrentTimeSeconds()` is an `int` of seconds — useless here. Progress events arrive
every 250 ms. `AudioAnalysis.getPositionMillis()` should interpolate between ticks using a monotonic clock,
exactly as `PlaybackThread.run()` already does internally:

```java
lastPlayPositionms = offsetms + (System.currentTimeMillis() - startTime);
```

Publish that as a `volatile long` on the analysis object. Reads are cheap and consistent.

### 3.7 Graceful degradation

The decode pass is asynchronous and cancellable (`WaveformBuildThread` runs at `MIN_PRIORITY` and honors
`keepGoing`). **Playback currently starts before waveform analysis is complete**, and the existing waveform
buckets contain *peak amplitude, not RMS or frequency information* — so the beginning of a track may not have
complete analysis data immediately.

Visualizers must handle "not available yet." `AudioAnalysis.isAvailable()` returning false is the signal;
implementations should return neutral values (zeros) rather than throwing, so a visualizer can render
*something* instead of black-screening. This mirrors how the waveform panel already behaves.

### 3.8 Edge cases an audio implementation must not inherit

From Mistral — these are the cases a correct implementation has to handle deliberately:

- **Pause/resume/seek:** freeze or decay features on pause, flush stale analysis on seek, and restart cleanly on
  resume. The current playback implementation recreates playback threads for pause/resume, so a new engine must
  preserve that behavior deliberately.
- **Track changes and stale workers:** cancel the old decoder/line and reject late frames using the existing
  request/generation concept. Do not let an old FFT result overwrite a new track's frame.
- **Malformed or unusual audio:** handle mono/stereo and more channels, different sample rates, signed/unsigned
  PCM, endianness, partial frames, and decoder failures. Use the actual `AudioFormat` returned by the stream; do
  not assume every fallback stream has the same endianness or channel layout. Bound chunk sizes and analysis
  queues.
- **No audio / stopped playback:** publish a defined silent frame or no frame, never a null array.
- **Extension failures:** the render loop already catches `RuntimeException` around a frame. Audio access gets
  the same isolation so one bad extension cannot kill audio analysis or rendering.
- **Existing scenery stalls:** `SceneryVisualizer.renderFrame()` calls `SceneryLoader.loadRandom()` directly on
  track/interval changes. That loader parses JSON and `SceneryImage` decodes images with `ImageIO` — file I/O
  and image decoding in the animation loop, not a Java2D limitation. Load asynchronously and hand off a
  completed immutable scenery object.
- **Existing album-art handoff:** `AlbumArtVisualizer` uses a raw loader thread and shared image/scroller state.
  New audio code should not copy that pattern; use an immutable publication point and confine visualizer
  mutation to the render thread.

---

## 4. Part 2 — Making better use of Java2D

Ranked by payoff-to-effort.

### 4.1 Enable the hardware-accelerated OpenGL pipeline  *(biggest win, zero code)*

The JDK already contains a hardware-accelerated Java2D pipeline. It is selected by a JVM flag and requires
**nothing** to be shipped, bundled, or bound:

```
-Dsun.java2d.opengl=true
```

Verified on the test machine (Java 25, dual-monitor, X11):

| | Default (`XRGraphicsConfig`) | `-Dsun.java2d.opengl=true` (`GLXGraphicsConfig`) |
|---|---|---|
| Graphics config | `XRGraphicsConfig` | `GLXGraphicsConfig` |
| On-screen, 2000 gradient polys | 83.5 ms | **38.8 ms** |

**2.15× faster on the path that matters, for the price of a flag.**

**On the "no native dependencies" constraint:** we do not ship, bundle, link, or bind any native library — no
JNI, no FFM, no per-platform binaries, no `.so` files in the jar. It is a rendering pipeline *inside the JDK*,
selected at launch, backed by the OpenGL driver already installed on any machine capable of running a desktop
Java app. A human reviewer has confirmed the constraint means *"no native libraries distributed with our
application,"* so this is acceptable. (Mistral's general caution about `sun.*` flags is fair — they are
unsupported and can change between JDK releases — which is why the mitigations below are mandatory, not
optional.)

**Mitigations (required):**

- **Must be set before JVM start.** It cannot be toggled at runtime once the toolkit is initialized, so it
  belongs in the launcher script. Our existing install-scripts tooling already supports `EXTRA_JAVA_ARGS`, so
  this is a simple addition to `installer.props`. Expose it as a user-facing preference the launcher reads, or
  document it as a recommended launch flag.
- **Log the active pipeline at startup** so the flag is diagnosable rather than mysterious.
- **Driver-dependent.** Expect it to help on most desktop GPU setups and possibly not at all on some. If
  visualization looks wrong or performs worse, the user turns the flag off. Provide that fallback story.
- **Re-benchmark on the actual dual-monitor rig** where the `sync()` behavior was observed, since that is the
  environment that matters.

**This should be Step 0.** It is a config change, and every other measurement in this document shifts once it's
on.

### 4.2 Stop allocating in the render loop

Even with [§4.1](#41-enable-the-hardware-accelerated-opengl-pipeline--biggest-win-zero-code) enabled, 38.8 ms
still misses the 25 ms budget. The remaining cost is the per-frame allocation described in [§2.3](#23-where-the-time-actually-goes-once-the-pipeline-is-fixed).
Document it loudly and provide helpers so the easy path is the fast path:

- **Sprite caching.** Render a glow/gradient once into a `BufferedImage` at initialization, then `drawImage()`
  it scaled and translated. A `RadialGradientPaint` rebuilt per frame is pure waste — the gradient shape never
  changes, only its position. (Confirmed by the microbenchmark in [§2.2](#22-measured-java2d-throughput-at-19201080):
  caching the paint saves ~0.1 ms, but pre-rendering the artwork saves ~8–10 ms.)
- **`Paint` reuse.** `RadialGradientPaint` is bound to absolute coordinates, so it can't be reused directly
  across positions. A cached *sprite* can, via `AffineTransform`.
- **Pre-allocated scratch arrays.** Visualizers should allocate their `float[]` spectrum buffers once in
  `initialize()`, not per frame.
- **Pre-scale images.** Album art and scenery should be pre-scaled when their size changes, not resampled every
  frame (see [§4.13](#413-known-visualizer-hotspots)).

### 4.3 Draw to the surface you're given, not your own `BufferedImage`

Per [§2.2](#22-measured-java2d-throughput-at-19201080), offscreen `BufferedImage` rendering gets **no
acceleration from the OpenGL pipeline** — it's software-rasterized either way. So a visualizer that renders into
its own buffer and then blits pays the software cost twice. `FloatingHexagons_Qwen36_35B_A3B` does exactly this:

```java
bgBuffer = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
```

Two options, and they are not equivalent:

- Draw **directly** to the `Graphics2D` supplied in the render call — that's the accelerated on-screen surface
  under the GL pipeline.
- Or, if an offscreen buffer is genuinely needed, create it via
  `GraphicsConfiguration.createCompatibleImage()` and expose that configuration to visualizers through
  `VisualizerContext` ([§5.2](#52-solution-a-single-context-object)).

Either way, visualizers need access to the owning `GraphicsConfiguration`. Right now they have no way to get it.

### 4.4 `createCompatibleImage` — worth doing, don't oversell it

`VisualizationThread:278` has it commented out. Uncommenting is correct, but the measured benefit is **modest**:

| Surface | XR | OpenGL |
|---|---|---|
| `TYPE_INT_ARGB` | 45.0 ms | 45.6 ms |
| `createCompatibleImage()` | 41.5 ms | 41.2 ms |

Roughly **8%**, and roughly the same under both pipelines. Do it because it's correct and free, not because it's
going to move the needle.

### 4.5 Delta time — correctness, not performance

Pass elapsed time per frame into the render context, and use `System.nanoTime()` for pacing and animation rather
than `System.currentTimeMillis()` ([§2.4](#24-other-findings)). This fixes the frame-rate-dependent animation bug
in `RollingWaveVisualizer` and every other visualizer that advances state by a fixed per-frame increment.

It also becomes *more* important after [§4.1](#41-enable-the-hardware-accelerated-opengl-pipeline--biggest-win-zero-code):
changing the pipeline changes the achieved frame rate, so any visualizer whose speed is tied to frame rate will
visibly change behavior. Fix this in the same release.

### 4.6 `Toolkit.sync()` — resolved: leave it alone

**Decision: keep calling it every frame, unconditionally. Do not optimize it.**

The original comment at `VisualizationThread:461` describes real behavior, and it was confirmed experimentally:
on a dual-monitor system, removing `sync()` produces noticeable animation stutter whenever the mouse is not over
the visualizer window; restoring it removes the stutter. That is load-bearing and stays.

Measured cost of `Toolkit.sync()` on the test machine:

| Pipeline | Cost per call | Share of 25 ms budget | Share of 90 ms budget |
|---|---|---|---|
| XR (default) | **0.008 ms** | 0.03% | 0.01% |
| OpenGL | 0.007 ms | 0.03% | 0.01% |

Calling it every other frame would save an average of **0.004 ms per frame**. That is four microseconds. It is
not measurable, it is not worth a line of code, and it introduces a real risk: if the underlying mechanism is
*"the thread must periodically block and reschedule so the scheduler doesn't deprioritize it,"* then reducing the
**frequency** of those blocking events could let deprioritization creep back in — possibly worse than the
baseline, and in a way that is intermittent and hard to reproduce. Bad trade for zero gain.

The genuinely useful conclusion: **the performance concern that motivated this investigation was never real.**
`sync()` is effectively free. It earns its place in the hot loop by costing essentially nothing while fixing a
real perceptual bug. Spend the effort on [§4.1](#41-enable-the-hardware-accelerated-opengl-pipeline--biggest-win-zero-code)
and [§4.2](#42-stop-allocating-in-the-render-loop), where the numbers are in the tens of milliseconds.

Worth noting for the record: the fact that a near-zero-cost call has such a large perceptual effect suggests the
mechanism is *not* about flushing or frame pacing at all — it's the thread-scheduling side effect the original
comment describes. Which is another reason not to perturb it.

### 4.7 Triple buffering

`createBufferStrategy(2)` → `createBufferStrategy(3)`. Cheap; reduces tearing and smooths the stutter that shows
up when a frame overruns.

### 4.8 Core-loop hygiene

From Mistral — small, concrete fixes in `VisualizationThread` that are independent of the pipeline flag:

- **Handle `contentsLost()` properly.** It is currently only logged (`VisualizationThread:425`). A robust
  `BufferStrategy` loop should detect lost contents and rebuild/repaint rather than presenting a potentially
  invalid buffer.
- **Fix overlay timing.** `overlayRenderCountdown` subtracts the *nominal* `animationSpeed.delayMs`
  (`VisualizationThread:387`), so slow frames make the supposed one-second overlay refresh take longer. Use
  actual elapsed time.
- **Revisit the 40 fps cap.** HIGH sleeps to a 25 ms cadence even when rendering is fast. If we want a 60 fps
  target, that needs a pacing policy change, not just a faster renderer. Related to (but distinct from)
  adaptive frame rate in [§10](#10-open-questions).
- **Dispose graphics contexts** and release cached images in `stop()` without flushing images still in use by a
  loader.

### 4.9 The windowed fallback needs its own active-rendering path

The windowed fallback renders into a full-screen `TYPE_INT_ARGB` `BufferedImage` and calls `ImagePanel.setImage`
every frame, requesting a full Swing repaint. It is documented in-source as having terrible performance.

- Do **not** use it as the performance baseline for fullscreen.
- Give it a custom component with its own `BufferStrategy`, or a carefully designed image component that does not
  request a full Swing repaint per frame.
- Remember offscreen rendering gets no GL-pipeline acceleration ([§4.3](#43-draw-to-the-surface-youre-given)), so
  this path stays software-bound regardless of [§4.1](#41-enable-the-hardware-accelerated-opengl-pipeline--biggest-win-zero-code).

### 4.10 Compositing — an honest limitation

Worth being precise, because it's easy to oversell.

**Java2D has no additive (or screen/overlay) blend mode.** `AlphaComposite` offers only `SRC`, `DST`,
`SRC_OVER`, `DST_OVER`, `SRC_ATOP`, `DST_ATOP`, `XOR`, `CLEAR`. There is no true `ADD`. So "just use additive
blending for glow" is **not available** without leaving Java2D.

What *does* work: drawing bright, high-alpha colours over a **black** background with `SRC_OVER` reads as
additive to the eye, because there is no darker content to blend against. This is a genuine and commonly used
trick, and it costs nothing. Document it as the recommended glow technique so extension authors don't go hunting
for a blend mode that does not exist.

Note that [§4.1](#41-enable-the-hardware-accelerated-opengl-pipeline--biggest-win-zero-code) does not change this —
the OpenGL pipeline accelerates Java2D operations, it does not add blend modes to the `AlphaComposite` API.

### 4.11 Bloom without `ConvolveOp`

`ConvolveOp`/`Kernel` exist but are slow at full resolution. The standard cheap approach is
**downscale → blur → upscale → composite**, which gets a respectable bloom for a fraction of the cost. Worth a
helper class — placed in **musicplayer** (not swing-extras, per [§5.5](#55-no-swing-extras-release-required)) —
rather than leaving every visualizer to reinvent it badly.

### 4.12 What Java2D genuinely cannot do

Stated plainly so we don't chase it in a minor release:

- No depth buffer, no z-testing → real 3D requires manual painter's-algorithm sorting.
- No shading pipeline / no shaders → per-pixel lighting is out.
- No true additive or screen blending (see [§4.10](#410-compositing--an-honest-limitation)).

Fake 3D via `AffineTransform` projection plus painter's algorithm is feasible at a few hundred sorted polygons.
It will not scale to ten thousand. That ceiling is real, and it is the argument for
[§9](#9-future-expansion-deferred) — but it is not an argument against doing [§3](#3-part-1--audio-reactivity)
and [§4](#4-part-2--making-better-use-of-java2d) first.

### 4.13 Known visualizer hotspots

From Mistral — concrete, per-visualizer fixes. These are the places to apply
[§4.2](#42-stop-allocating-in-the-render-loop)–[§4.5](#45-delta-time--correctness-not-performance).

| Location | What is expensive | Concrete fix |
|---|---|---|
| `ExtraVisualizers.RollingWaveVisualizer` | Gradient image is sensibly precomputed, but it is `TYPE_INT_ARGB` despite being opaque; tiling loops draw the second tile then restart the loop on that same tile (redundant overdraw); very small wavelengths produce many full-height tile draws; motion is frame-based. | Use an opaque image type where appropriate; remove the duplicate tile; bound/optimize tiling (texture paint or screen-sized cache); use elapsed time. |
| `ExtraVisualizers.AlbumArtVisualizer` | Every frame scales the source image to the destination dimensions, even when stationary. | Pre-scale/cache the fitted or stretched image when the track or size changes; blit it at integer offsets thereafter. |
| `ext-mp-ai-visualizers/.../FloatingHexagons_Copilot.java` | Full-screen radial gradients, per-particle `Color`/`Polygon` allocations, repeated gradient/glow fills. | Cache static background and sprite artwork; reuse paths/paints where possible — but recognize gradient pixel work is the larger cost. |
| `.../FloatingHexagons_Qwen36_35B_A3B.java` | Creates a `Graphics2D` for the background buffer every frame, redraws and copies a full-screen background, creates paths/radial paints/strokes/colors/inner paths per hexagon. Antialiasing and quality hints enabled. Also allocates an offscreen `BufferedImage` ([§4.3](#43-draw-to-the-surface-youre-given)). | Reuse the background `Graphics2D` on its single owning thread; pre-render sprites/backgrounds; use transforms instead of rebuilding geometry; draw to the supplied surface. Do not expect caching paint objects alone to make full-screen gradients cheap. |
| `.../FloatingHexagons_Qwen36_27B_dense.java` | Allocates an unused full-screen `bgBuffer`; draws a full-screen radial gradient; for every particle creates three glow paths, a gradient path/paint, colors, and a stroke with antialiasing enabled. | Remove the dead buffer; pre-render a representative glow/gradient sprite; reduce full-screen alpha/gradient passes. |
| `ext-mp-scenery/.../SceneryVisualizer.java` | `ImageScroller` scales the source image during each render; scenery changes perform loader/I/O work in the render loop (`SceneryLoader.loadRandom()` parses JSON, `SceneryImage` decodes with `ImageIO`); companion border images are rebuilt when comments begin. | Pre-scale scenery on image change; move loading/decoding to a worker; cache companion border variants. |

The per-frame object allocations are real GC pressure, but they are not the whole story: the microbenchmark shows
that caching a `RadialGradientPaint` does **not** materially reduce the cost of filling a full-screen gradient —
the rasterizer is doing the work. Pre-rendering the expensive artwork once is what produces the several-fold
improvement.

---

## 5. Extension contract changes

### 5.1 The problem with adding parameters

Every time we want to hand a visualizer something new, adding a parameter to
`renderFrame(Graphics2D, VisualizationTrackInfo)` breaks the signature — for us *and* for every extension jar in
the wild. Since extensions are downloaded dynamically by the ExtensionManager, a signature break means every
installed jar stops working on upgrade. The existing `renderFrame` is **abstract**
(`VisualizationManager:142`), so replacing it with a new three-argument method is a hard compatibility break.

### 5.2 Solution: a single context object

Introduce a single context object that can grow without further breakage:

```java
public final class VisualizerContext {
    private final Graphics2D graphics;
    private final VisualizationTrackInfo trackInfo;
    private final AudioAnalysis audio;          // new in 5.0
    private final WaveformAccess waveform;      // new in 5.0
    private final GraphicsConfiguration graphicsConfiguration;  // new in 5.0 — see §4.3
    private final long frameTimeNanos;          // new in 5.0
    private final double deltaTimeSeconds;      // new in 5.0
    private final long frameCount;              // new in 5.0
    private final int width;
    private final int height;
    // getters only
}
```

And in `VisualizationManager.Visualizer`:

```java
/**
 * Preferred render entry point (5.0+). Override this in new visualizers.
 * The default implementation delegates to the legacy two-argument
 * renderFrame() so that pre-5.0 extensions continue to work unchanged.
 */
public void renderFrame(VisualizerContext context) {
    renderFrame(context.getGraphics(), context.getTrackInfo());
}

/**
 * @deprecated since 5.0. Use {@link #renderFrame(VisualizerContext)}.
 * Retained for backward compatibility with extensions built against 4.x.
 */
@Deprecated
public abstract void renderFrame(Graphics2D g, VisualizationTrackInfo trackInfo);
```

**Why this is safe:** the new method has a default implementation that bridges to the old one. Existing
extensions override the *old* method and keep working untouched. New extensions override the *new* one. Both
compile, both run, on the same binary.

> **As built (5.0).** The context also carries `getGeneration()` (design rule 4 below). Audio, waveform and
generation are published out of one immutable `VisualizerData` snapshot held behind a single volatile reference
in `AudioPanel`, and `VisualizationThread` reads that reference once per frame — so the three values in any given
context are guaranteed to describe the same track. Publishing them as sibling volatile fields allowed a frame to
pair one track's spectrum with the previous track's waveform.

**Design rules (folded from Mistral) that make this contract sound:**

1. **Do not replace the existing abstract `renderFrame` method** with a new abstract signature.
2. **Publish audio separately from `VisualizationTrackInfo`** ([§3.4](#34-keep-audio-out-of-visualizertrackinfo)).
3. **Dispatch/consume visualizer callbacks on the visualization thread only.** The pull-based `AudioAnalysis`
   makes this automatic — the render thread is the sole consumer. Do not call extension code concurrently from
   the audio decoder and the render thread.
4. **Use a generation/track id** so frames from a previous track, seek, or stop cannot leak into the new track
   ([§3.5](#35-new-api)).
5. **Keep visualizer mutation and `Graphics2D` use on one render thread.** A cached `Graphics2D` is not a license
   for concurrent use.

This makes 5.0 a major release that does **not** break the installed extension base — which matters a lot given
that users install extensions from a network update source.

### 5.3 Migration impact on known extensions

| Extension | Visualizers | Impact |
|---|---|---|
| `ExtraVisualizers` (built-in) | RollingWave, AlbumArt | Update both to new API; fixes delta-time bug. |
| `ext-mp-scenery` | SceneryVisualizer | Works unchanged; should migrate. |
| `ext-mp-ai-visualizers` | 3 × FloatingHexagons | Works unchanged; **should migrate — these are the slow ones, and they also hit [§4.3](#43-draw-to-the-surface-youre-given)**. |
| `ext-mp-now-playing` | — | Unaffected. |
| `ext-mp-stats-tracker` | — | Unaffected. |

### 5.4 Version gating

> **Correction, written at implementation time.** This section used to assert that *"nothing currently
> enforces or even warns on a mismatch."* That is factually wrong, and anyone acting on it would build a
> second version gate on top of the first. `ExtensionManager.jarFileMeetsRequirements()` in swing-extras
> 3.0.0 has **always hard-rejected** a dynamically discovered jar whose *extInfo.json* declares a
> `targetAppVersion` whose major differs from the running app (either direction): the jar is skipped,
> its classes are never loaded, and a `StartupError` is recorded for the Errors tab of the Extension
> Manager dialog. So a major bump never produces a "silently misbehaves" extension — it produces a
> visibly absent one, which is the intended, long-standing behaviour of this ecosystem.

What genuinely did not exist was any signal for extensions that reach the manager through paths which
bypass the jar scan — chiefly the four built-ins registered via `addExtension(...)` — nor any startup log
line at all. Implemented accordingly: `MusicPlayerExtensionManager.warnOnTargetVersionMismatch()` runs
after the jar scan and logs one warning per loaded extension whose target major version differs from
`Version.VERSION`. The built-ins stamp `Version.VERSION` into their own `AppExtensionInfo`, so a healthy
startup stays quiet.

Known gap, left open deliberately: the `StartupError`s recorded by the jar scan are only surfaced if the
user opens the Extension Manager dialog. Logging `ExtensionManager.getStartupErrors()` at startup would
turn "my extension vanished after the upgrade" into a line in the log file.

**Release-process implication.** Because the gate demands an *exact* major-version match, every MusicPlayer
major release must ship alongside re-releases of all extension jars (bump `targetAppVersion`) *and* a
matching `applicationVersions` entry in `version_manifest.json` — the discovery manifest is keyed by
application version, and jars are published under `extensions/<appVersion>/`. Skip that step and users who
upgrade lose both their installed jars and the in-app extension browser at once.

### 5.5 No swing-extras release required

This proposal deliberately places **all** new code — `SpectrumTimeline`, `AudioAnalysis`, `VisualizerContext`,
and the bloom helper — in **musicplayer**. Nothing in the 5.0 plan changes swing-extras' public API, so
**swing-extras stays at 3.0.0 and no swing-extras release is forced as part of these changes.**

- The OpenGL pipeline flag ([§4.1](#41-enable-the-hardware-accelerated-opengl-pipeline--biggest-win-zero-code))
  is launcher config (`installer.props` / `EXTRA_JAVA_ARGS`), not swing-extras.
- The precomputed-timeline route ([§3.2](#32-design-decision-precomputed-timeline-now-live-tap-later)) explicitly
  makes **zero changes to the playback path**, so `PlaybackThread` is untouched.
- Only the *deferred* live-tap route ([§9](#9-future-expansion-deferred)) would require a swing-extras change
  (rewriting `PlaybackThread` to use `SourceDataLine`). That is a reason to defer it, not a blocker for 5.0.

If a second application ever needs `SpectrumTimeline`, promote it to swing-extras then and let it become a 3.1.0
minor bump. Until then, keep it in musicplayer.

---

## 6. Security & robustness

No new security boundary is required for analyzed features, but the audio path should be treated as untrusted
input:

- **Bound** decode buffers, FFT windows, queued frames, and feature-timeline memory. A malformed or extremely
  large file must not create an unbounded worker backlog.
- **Cancel and close** streams/lines on stop and track change; do not leave audio workers alive with references
  to old tracks.
- **Do not expose raw PCM** or arbitrary audio-file handles to extensions. Extensions are already trusted
  arbitrary Java code, not a sandbox, but the visualizer API should expose the smallest useful feature set.
- **Preserve the existing render-loop exception isolation** for audio callbacks as well as rendering.

---

## 7. Quality, style & testing

Follow patterns already present in the core rather than inventing a second concurrency model:

- Keep **immutable snapshots** and volatile/atomic publication for cross-thread data.
- Keep visualizer mutation and `Graphics2D` use on **one render thread**.
- Use **elapsed-time-based motion** and audio timestamps, not frame counts or wall-clock assumptions.
- **Dispose** graphics contexts and release cached images in `stop()` without flushing images still in use by a
  loader.
- **Compatibility tests:** compile/load an old-style visualizer against the new API and assert it still renders.
  Existing visualizer tests (`VisualizationTrackInfoTest`, `WaveformRendererTest`) should keep passing unchanged
  — that is the proof that the compatibility bridge in [§5.2](#52-solution-a-single-context-object) works.
- **Benchmark the on-screen path**, not offscreen — that mistake hid a 2× error in rev 1 of the Qwen proposal.
  Turn the [§2.2](#22-measured-java2d-throughput-at-19201080) harness into an actual test class so regressions
  are visible rather than reported by users. Benchmark at actual target resolutions with the overlay enabled and
  disabled; a fast offscreen microbenchmark does not include `BufferStrategy.show()`, display composition, or
  `Toolkit.sync()`.
- **Startup log line** reporting the active Java2D pipeline, so [§4.1](#41-enable-the-hardware-accelerated-opengl-pipeline--biggest-win-zero-code)
  is diagnosable.
- `SpectrumTimeline` is pure computation over a byte array — very unit-testable. Add tests for mono/stereo,
  pause/resume, seek, stop, track changes, and silent input.

---

## 8. Release plan & phasing

### 8.1 Versioning

| Component | From | To | Why |
|---|---|---|---|
| swing-extras | 3.0.0 | **3.0.0 (unchanged)** | No API change required — see [§5.5](#55-no-swing-extras-release-required). |
| MusicPlayer | 4.2 | **5.0** | Extension contract change (new `renderFrame` overload + context). |

MusicPlayer takes the major bump because the visualizer contract grows, which is exactly the kind of change a
major version exists to signal. swing-extras is untouched.

### 8.2 Suggested phasing

1. **Pipeline flag ([§4.1](#41-enable-the-hardware-accelerated-opengl-pipeline--biggest-win-zero-code)).**
   Launch-config only. Ship it, re-baseline every measurement, and verify on the dual-monitor rig. Everything
   below depends on this being settled.
2. **Java2D fixes ([§4.2](#42-stop-allocating-in-the-render-loop)–[§4.5](#45-delta-time--correctness-not-performance),
   [§4.7](#47-triple-buffering), [§4.8](#48-core-loop-hygiene)) + remove obvious render stalls** (pre-scale
   images, cache expensive sprites/backgrounds, move scenery loading off the render thread). No contract change,
   no new API. Could even ship as 4.3 if we wanted; only the delta-time work touches the render loop.
3. **Audio data layer ([§3](#3-part-1--audio-reactivity)).** `SpectrumTimeline` + `AudioAnalysis` in
   musicplayer, plus the decode-pass extension. Still no contract change — nothing consumes it yet.
4. **Contract change ([§5](#5-extension-contract-changes)).** `VisualizerContext`, the bridged `renderFrame`, and
   wiring `AudioAnalysis` through. This is the 5.0 trigger.
5. **Migrate the known extensions ([§5.3](#53-migration-impact-on-known-extensions)),** starting with the
   hexagon ones to validate the performance claims. Ship a reference **audio-reactive sample visualizer** in
   `ExtraVisualizers` so extension authors have something to copy.

Steps 2 and 3 are independent of each other and can proceed in parallel.

> **Re-measure before adding more effects.** Audio-reactive visuals can easily make the current overdraw problem
> worse; a reactive visualizer still needs a cheap render path.

---

## 9. Future expansion (deferred)

Recorded so the decision is explicit rather than forgotten.

**Native bindings via FFM.** Verified working on this JDK (25): `java.lang.foreign` is final and supported —
`Linker.nativeLinker()`, `Arena`, `MemorySegment`, and `SymbolLookup` all resolve with no incubator flags. This
makes binding SDL2 or Vulkan a real option without JNI. The attractive architecture, if we ever go there:
**render to an offscreen GL surface and blit that single texture into the existing `BufferStrategy`.** That
replaces one `drawImage` call rather than the window, so every Java2D visualizer keeps working untouched.

Deferred because it introduces per-platform native binaries, which collides directly with the ExtensionManager's
"download a jar and it works" model — and with Goal 1. Note that
[§4.1](#41-enable-the-hardware-accelerated-opengl-pipeline--biggest-win-zero-code) captures a large share of the
*performance* benefit of this direction without any of the packaging cost — which is a strong argument for doing
[§4.1](#41-enable-the-hardware-accelerated-opengl-pipeline--biggest-win-zero-code) first and reconsidering whether
FFM is needed at all.

**Live audio tap ([§3.2](#32-design-decision-precomputed-timeline-now-live-tap-later) Option A).** Replacing
`Clip` with `SourceDataLine` in swing-extras. Becomes worth it if we ever want to visualize live/streaming input,
where there is no file to pre-decode, or if tight sample-accurate beat sync becomes a hard requirement. This is
the one deferred item that *would* force a swing-extras release.

---

## 10. Open questions

### Resolved during merge

- ~~Does the OpenGL pipeline fit the "no native dependencies" constraint?~~ **Resolved: yes.** A human reviewer
  confirmed the constraint means "no native libraries distributed with our application." See
  [§4.1](#41-enable-the-hardware-accelerated-opengl-pipeline--biggest-win-zero-code).
- ~~`Toolkit.sync()` — remove it, make it a config property, or call it every Nth frame?~~ **Resolved: keep it,
  every frame, unconditionally.** It costs 0.008 ms (0.03% of budget) and is empirically load-bearing. See
  [§4.6](#46-toolkitsync--resolved-leave-it-alone).
- ~~Should `SpectrumTimeline` live in swing-extras or musicplayer?~~ **Resolved: musicplayer.** Avoids forcing a
  swing-extras release. See [§5.5](#55-no-swing-extras-release-required).
- ~~Push-style `onAudioFrame` callback vs. pull-style `AudioAnalysis`?~~ **Resolved: pull-style**, with Mistral's
  safeguards folded in. See [§3.5](#35-new-api).

### Still open

1. **Spectrum band count** — 32 or 64? 64 is more expressive but doubles memory. Leaning 64 with `short`
   quantization.
2. **Adaptive frame rate** — should the render loop drop toward LOW when a visualizer is overrunning its budget,
   rather than grinding at 40 fps and dropping frames? Related to, but distinct from,
   [§4.7](#47-triple-buffering) and the 40 fps cap in [§4.8](#48-core-loop-hygiene).
3. **Re-benchmark on the dual-monitor rig** once the pipeline flag is on, since that is the environment where the
   `sync()` behavior was observed and the one that matters.
4. **Reference audio-reactive sample visualizer** — strongly recommend shipping one in `ExtraVisualizers`. The
   hexagon experiment showed that AI assistants (and humans) do much better when given a good in-repo example.

---

## 11. Verdict

**🔧 Ship the sequencing in §8 and I'll sign off.**

The audio-reactive door is already open — we're decoding the samples today and discarding them
([§3.1](#31-why-the-we-cant-belief-is-wrong)). And the Java2D "ceiling" was mostly the default software
pipeline, not Java2D: a single JVM flag doubles the throughput of the path that matters
([§4.1](#41-enable-the-hardware-accelerated-opengl-pipeline--biggest-win-zero-code)).

Both goals are achievable **without leaving pure Java or shipping a single native binary**:

- **Goal 1 (performance, no native deps):** the OpenGL pipeline is inside the JDK and ships nothing; the
  remaining wins are allocation hygiene, sprite pre-rendering, and core-loop fixes.
- **Goal 2 (audio reactivity):** the PCM is already being decoded in our own background thread; a precomputed
  spectrum timeline plus a pull-based `AudioAnalysis` on a backward-compatible `VisualizerContext` delivers it
  with zero risk to the playback path and zero breakage to existing extension jars.

The main engineering risks to avoid: bolting live audio onto the current 250 ms/clip-based progress path instead
of designing the PCM/feature pipeline and render-thread handoff properly, and treating offscreen microbenchmarks
as if they were the fullscreen path. Do [§4.1](#41-enable-the-hardware-accelerated-opengl-pipeline--biggest-win-zero-code)
first, re-baseline, then proceed in the order in [§8.2](#82-suggested-phasing).