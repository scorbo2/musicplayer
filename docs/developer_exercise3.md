<-- [Back to musicplayer documentation](../README.md)

# Exercise 3: A non-trivial visualizer implementation

In exercise 2 we built a visualizer that moved a string of text around the screen. It worked, but it had
nothing to do with the music. This exercise is about the interesting kind of visualizer: one that actually
*reacts* to the audio.

MusicPlayer 5.0 ships the infrastructure for exactly that. The application already decodes every track to
raw PCM in a background thread (it has always done so, to build the little waveform in the playlist), and
5.0 turns that decode pass into a per-track **spectrum analysis**: a time-indexed timeline of frequency-band
energies, updated roughly 50 times a second. Your visualizer just has to ask for it.

## First, read the reference implementation

The application packages a reference audio-reactive visualizer:
[`SpectrumBarsVisualizer`](../src/main/java/ca/corbett/musicplayer/extensions/builtin/ExtraVisualizers.java),
in the built-in `ExtraVisualizers` extension. It draws a classic graphic equalizer - one bar per spectrum
band (32 bands with the standard analysis), centered on the horizontal mid-line of the screen and mirrored
above and below it - and it is driven live by the current track's spectrum.

It exists as much for developers as for users. It is deliberately simple, heavily commented, and it is the
canonical, in-repo example of the 5.0 audio-reactive contract. **If you are building your own audio-reactive
visualizer, copy from this class.** Everything in the rest of this document is a guided tour of the choices
it makes.

For a *complex* example of a visualizer in a completely different style - full-screen landscape imagery with
programmable "tour guides" - I also invite you to check out the
[ext-mp-scenery](https://github.com/scorbo2/ext-mp-scenery) extension. Full source code is of course included.

## The render contract: `VisualizerContext`

Since 5.0, the preferred render entry point is `renderFrame(VisualizerContext)` (Issue #131). The context is
an immutable, per-frame bundle of everything a visualizer might need:

| Method | What it gives you |
|---|---|
| `getGraphics()` | The frame's `Graphics2D` - the accelerated on-screen surface. Draw to it directly. |
| `getTrackInfo()` | An immutable snapshot of the current track, or `null` if nothing is playing. |
| `getAudio()` | Live audio analysis of the current track (see below). Never null. |
| `getWaveform()` | Read-only view of the track's waveform peaks. Never null. |
| `getGeneration()` | Identifies the track the audio and waveform views belong to. Changes when the track changes (or is cleared). |
| `getGraphicsConfiguration()` | The configuration owning the render surface - use it for offscreen images (may be null; tolerate it). |
| `getDeltaTimeSeconds()` | Seconds elapsed since the previous frame. Use it for all motion (see below). |
| `getFrameTimeNanos()` / `getFrameCount()` | Monotonic timestamp and zero-based frame index. |
| `getWidth()` / `getHeight()` | The render surface size, for this frame. |

Two rules of the road:

1. **Take your dimensions from the context, per frame**, not from the `initialize(width, height)` arguments.
   The window can be resized or moved to a monitor of a different resolution, and the context is always
   current. (`SpectrumBarsVisualizer` ignores the `initialize()` dimensions entirely for this reason.)
2. **Don't retain the context.** It is frame-scoped and its graphics are not thread-safe. Use it within the
   `renderFrame()` call and let it go.
3. **Reset per-track state when `getGeneration()` changes.** If your visualizer accumulates anything across
   frames - a scroll offset, a smoothing buffer, a particle system, a rotation angle - that state belongs to
   the track you were rendering a moment ago, not the one that just started. Compare the generation against the
   last one you saw and clear your accumulators when it moves:

```java
private long lastGeneration = -1L;

@Override
public void renderFrame(VisualizerContext context) {
    if (context.getGeneration() != lastGeneration) {
        lastGeneration = context.getGeneration();
        smoothedException.flush();   // start the new track from a clean slate
        rotationDegrees = 0f;
    }
    // ... render this frame ...
}
```

Generations come from a process-wide counter, so treat them as "newer is larger" - never as a track number or
an index into anything. You do not need this check if your visualizer is stateless and renders each frame
purely from the current values (`SpectrumBarsVisualizer` is).

Audio, waveform and generation arrive as one immutable snapshot (`VisualizerData`), published to the render
loop through a single reference. That is why a frame can never show this track's spectrum behind the previous
track's waveform - the views in one context are guaranteed to describe the same track.

Why does the legacy `renderFrame(Graphics2D, VisualizationTrackInfo)` still exist? Because extensions are
downloaded dynamically at runtime: changing the old signature would orphan every 4.x jar in the wild. The
new method's default implementation delegates to the legacy one, so old extensions keep working untouched -
but new visualizers should override the context-based method. (The full story is in
[developer_extensions.md](developer_extensions.md).)

## Reading the audio: `AudioAnalysis`

`context.getAudio()` returns an `AudioAnalysis` - a pull-based, read-only view of the current track's audio
analysis. "Pull" is the key word: nothing is ever dispatched *to* your visualizer. You ask for data, into an
array you own, on the render thread:

| Method | Returns |
|---|---|
| `isAvailable()` | `true` if real data exists, `false` for the neutral fallback (see below). |
| `getSpectrum(float[] dest)` | Fills `dest` with normalized (0..1) band energies at the current position. Caller-supplied array, so reads are allocation-free. |
| `getBandCount()` | Number of bands `getSpectrum()` will fill. Stable for the lifetime of one analysis (32 with the standard analysis). |
| `getLevel()` | Overall RMS level, 0..1. |
| `getBass()` / `getMid()` / `getTreble()` | Energy in the lowest / middle / highest third of the spectrum, 0..1. |
| `getPositionMillis()` | Current playback position, interpolated between the coarse 250 ms progress ticks. |
| `getPlaybackState()` | `PLAYING`, `PAUSED`, or `STOPPED`. |

Bands are ordered low frequency (band 0) to high frequency (band N-1), and every value is normalized to
0..1. Note that the band count is *stable per analysis but not globally fixed* - it can differ between
tracks - so size your scratch arrays defensively rather than hard-coding 32:

```java
// From SpectrumBarsVisualizer: re-check the band count every frame; the comparison is
// essentially free, and re-sizing only allocates when the count actually changes.
private void ensureScratchBuffers(int bandCount) {
    if (spectrumBuffer == null || spectrumBuffer.length != bandCount) {
        spectrumBuffer = new float[bandCount];
        displayLevels = new float[bandCount];
    }
}
```

That is the whole input side of an audio-reactive visualizer: one pull into a pre-allocated array, per frame.

## Graceful degradation: branch on `isAvailable()`

The decode pass is asynchronous, so there are real windows where no analysis exists yet: playback started
before the track finished decoding, playback is stopped, or there is no track at all. The contract's answer
is `isAvailable()`:

- When it returns `false`, every other read returns a **neutral value** (zero), `getSpectrum()` fills your
  array with zeros, and nothing ever returns null or throws.
- Your job is to render a **defined standby frame** in that state - never a black screen, never an
  exception. The visualizer must always show *something*.

`SpectrumBarsVisualizer` handles it with an explicit branch, plus an "idle floor" so the equalizer never
disappears entirely:

```java
// From SpectrumBarsVisualizer.renderFrame():
if (audio.isAvailable()) {
    audio.getSpectrum(spectrumBuffer);
}
else {
    // No data yet: zero the buffer explicitly, so the decay envelope releases every bar
    // toward its idle level - the defined standby frame. (Without the explicit zeroing,
    // a track that stops mid-song would leave stale spectrum in the buffer, and the bars
    // would freeze at those values forever.)
    Arrays.fill(spectrumBuffer, 0f);
}
```

```java
// From SpectrumBarsVisualizer.drawBars(): the idle floor guarantees a visible stub
// even in total silence:
float level = Math.max(displayLevels[band], IDLE_LEVEL);
```

Pause is handled for free, by the way: while paused, `isAvailable()` stays `true` and the analysis position
is frozen, so the spectrum holds its last shape instead of collapsing.

## Frame-rate-independent motion: `getDeltaTimeSeconds()`

The render loop is a sleep-to-cadence loop, not a vsync-locked one: the achieved frame rate depends on the
machine, the graphics pipeline, and how heavy your visualizer is. Any animation advanced by a fixed
per-frame increment will therefore run at different speeds on different machines. Since 5.0, the fix is to
use `context.getDeltaTimeSeconds()` - the actual elapsed time - for every bit of motion.

`SpectrumBarsVisualizer`'s only continuous motion is the decay of its bars, and it uses the classic
fast-attack / slow-release envelope you'll recognize from hardware level meters: bars snap up instantly on
transients, then fall at a fixed rate per *second*:

```java
// From SpectrumBarsVisualizer.updateDisplayLevels():
double deltaSeconds = Math.min(Math.max(rawDeltaSeconds, 0.0), MAX_DELTA_SECONDS);
float decayAmount = (float) (DECAY_PER_SECOND * deltaSeconds);

for (int band = 0; band < displayLevels.length; band++) {
    float target = spectrumBuffer[band];
    if (target >= displayLevels[band]) {
        displayLevels[band] = target;  // attack: instant
    }
    else {
        // release: fall at a fixed rate per second, never below the current target
        displayLevels[band] = Math.max(target, displayLevels[band] - decayAmount);
    }
}
```

Note the **clamping** of the delta. After a stall - a GC pause, a debugger breakpoint, an occluded window -
the delta can be large, and an unclamped envelope would produce a huge one-frame jump when rendering
resumes. Clamp it to whatever your animation can tolerate (this visualizer uses 100 ms).

## Performance guardrails

Audio-reactive visualizers run every frame, forever, so a few habits keep them cheap (the measurements
behind all of this live in `docs/visualizer_improvements.md`):

- **No allocations in the render loop.** Allocate scratch arrays once (or on band-count change, as above)
  and reuse them. `getSpectrum(float[])` is designed for exactly this.
- **Draw to the surface you're given.** An offscreen `BufferedImage` is software-rasterized regardless of
  the graphics pipeline, so rendering into your own buffer and blitting pays the cost twice. If you genuinely
  need an offscreen image (sprite caching and the like), create it via
  `context.getGraphicsConfiguration().createCompatibleImage(w, h)`, and rebuild it only when its inputs
  change - not every frame.
- **Simple primitives are cheap; effects are not.** A handful of axis-aligned `fillRect` calls is nearly
  free; full-screen gradients, antialiased paths, and alpha layers are where frames go to die. The reference
  visualizer sets no rendering hints at all, and that is a deliberate choice: keeping the frame cost low is
  what makes the reactive behavior the obvious thing on screen.

## Configuration properties

The reference visualizer exposes one user-facing setting - the bar color - as a `ColorProperty`, published
through the extension's `createConfigProperties()` exactly as exercise 2 described. It re-reads the value in
`reloadUI()`, so a change made in application settings takes effect without restarting the visualizer. The
pattern is small enough to quote in full:

```java
// Registration (ExtraVisualizers.createConfigProperties()):
props.addAll(spectrumBars.getProperties());

// The property itself (SpectrumBarsVisualizer.getProperties()):
props.add(new ColorProperty(BAR_COLOR_PROP, "Bar color:", ColorSelectionType.SOLID)
              .setSolidColor(DEFAULT_BAR_COLOR));

// Live updates: implement UIReloadable and re-read the property in reloadUI().
```

## Where to go from here

You now have everything needed to build an audio-reactive visualizer: the context contract, the analysis
API, the degradation rules, and the timing rules - plus a packaged, commented implementation to copy from.
Some ideas to stretch with:

- A bass-driven pulse or zoom, using `getBass()` instead of the full spectrum.
- Peak-hold caps on the bars (a second, slower-decaying array per band).
- A scrubbing waveform, via `context.getWaveform()`.

And when you want to see how a much larger visualizer is organized, the
[ext-mp-scenery](https://github.com/scorbo2/ext-mp-scenery) extension presents gently scrolling landscape
images with programmable "tour guides" that can pop up to provide commentary on the current track or the
current landscape. Full source code is of course included.

[Go back to documentation overview](../README.md)