package ca.corbett.musicplayer.ui;

import java.util.Random;

/**
 * Owns the "DVD logo"-style bouncing motion of the text overlay drawn on top of the
 * visualization: its position, its per-axis direction (+/-1), and the clamp-and-reverse
 * logic applied when a step would carry it outside the allowed area.
 *
 * <p>Extracted from the {@link VisualizationThread} render loop (Issue #136 follow-up) so the
 * physics can be unit-tested without a window, a buffer strategy, or a live render thread.
 * This class holds no drawing state: the caller draws the overlay image at the position
 * reported by {@link #getX()} / {@link #getY()}.
 *
 * <p>The area's bottom edge and the overlay's size are passed in per update rather than
 * stored, because the render loop shrinks the bottom edge on any frame where the active
 * visualizer reserves a bottom gutter, and the overlay image is re-rendered periodically,
 * so its size can change between frames.
 *
 * <p>Known degenerate case (preserved from the original inline implementation, and pinned by
 * a unit test): if the overlay image is larger than the allowed area, the two clamp checks
 * fight each other and the position stays pinned at the origin.
 *
 * @author scorbo2
 * @since 2026-12-23
 */
public class BouncingTextOverlay {

    private int x;
    private int y;
    private int deltaX; // pixels per frame on the X axis; normally +1 or -1
    private int deltaY; // pixels per frame on the Y axis; normally +1 or -1

    /**
     * Creates a bouncing overlay with an explicit starting position and directions. Direction
     * values are not validated: the physics treats them as plain per-frame pixel steps, so any
     * sign or magnitude works (the {@link #randomWithin(int, int)} factory uses +/-1).
     *
     * @param startX initial X position, in pixels
     * @param startY initial Y position, in pixels
     * @param deltaX per-frame step on the X axis
     * @param deltaY per-frame step on the Y axis
     */
    public BouncingTextOverlay(int startX, int startY, int deltaX, int deltaY) {
        x = startX;
        y = startY;
        this.deltaX = deltaX;
        this.deltaY = deltaY;
    }

    /**
     * Creates a bouncing overlay at a random starting position within the given area, with a
     * random +/-1 direction on each axis. This preserves the pre-extraction initialization
     * behavior of the render loop.
     *
     * @param width  width of the area the overlay may occupy, in pixels
     * @param height height of the area the overlay may occupy, in pixels
     * @return a newly seeded overlay
     * @throws IllegalArgumentException if width or height is not positive (Random.nextInt contract)
     */
    public static BouncingTextOverlay randomWithin(int width, int height) {
        Random rand = new Random();
        int startX = rand.nextInt(width);
        int startY = rand.nextInt(height);
        int startDeltaX = rand.nextInt(10) > 5 ? 1 : -1;
        int startDeltaY = rand.nextInt(10) > 5 ? 1 : -1;
        return new BouncingTextOverlay(startX, startY, startDeltaX, startDeltaY);
    }

    /**
     * Advances the overlay one step along each axis, bouncing it back if the step would carry
     * it outside the allowed area. Call this once per rendered frame, then draw the overlay
     * image at {@link #getX()} / {@link #getY()}.
     *
     * @param areaWidth     right edge of the allowed area, in pixels (normally the window width)
     * @param areaBottom    bottom edge of the allowed area, in pixels (window height, or less
     *                      when the active visualizer reserves a bottom gutter)
     * @param overlayWidth  current width of the overlay image, in pixels
     * @param overlayHeight current height of the overlay image, in pixels
     */
    public void advanceAndBounce(int areaWidth, int areaBottom, int overlayWidth, int overlayHeight) {
        x += deltaX;
        if (x > (areaWidth - overlayWidth)) {
            x = areaWidth - overlayWidth;
            deltaX = -deltaX;
        }
        if (x < 0) {
            x = 0;
            deltaX = -deltaX;
        }

        y += deltaY;
        if (y > (areaBottom - overlayHeight)) {
            y = areaBottom - overlayHeight;
            deltaY = -deltaY;
        }
        if (y < 0) {
            y = 0;
            deltaY = -deltaY;
        }
    }

    /**
     * @return the current X position, in pixels
     */
    public int getX() {
        return x;
    }

    /**
     * @return the current Y position, in pixels
     */
    public int getY() {
        return y;
    }

    /**
     * @return the current per-frame step on the X axis
     */
    public int getDeltaX() {
        return deltaX;
    }

    /**
     * @return the current per-frame step on the Y axis
     */
    public int getDeltaY() {
        return deltaY;
    }
}