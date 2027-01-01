<-- [Back to musicplayer documentation](../README.md)

# Accelerated graphics

Starting in the `5.0` release, the application will request an
accelerated Java2D graphics pipeline on startup. This involves
the following JVM argument:

```
-Dsun.java2d.opengl=true
```

If successful, a significant performance increase (around 2x on
some machines) may be observed in the visualizers.

The requested pipeline will be logged at startup, along with what
was actually received from the JVM.

Note that this setting can only be specified once on startup,
and cannot be changed without restarting the application. As such,
there is no option or preference within the application for it.

## Pipeline types and examples

On a Linux/X11 system, You should see one of these get logged at startup:

- `XRGraphicsConfig`: the normal, non-accelerated pipeline.
- `GLXGraphicsConfig`: the OpenGL-accelerated pipeline.

Example log entry indicating acceleration:

```
[INFO] Requested accelerated Java2D pipeline
[INFO] Active Java2D graphics configuration: GLXGraphicsConfig
```

Example log entry indicating no acceleration:

```
[INFO] Requested standard Java2D pipeline
[INFO] Active Java2D graphics configuration: XRGraphicsConfig
```
