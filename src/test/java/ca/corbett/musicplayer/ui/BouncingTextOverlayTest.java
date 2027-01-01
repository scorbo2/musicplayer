package ca.corbett.musicplayer.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the bouncing text overlay physics extracted from the {@link VisualizationThread}
 * render loop (Issue #136 follow-up refactor). These tests pin the exact clamp-and-reverse
 * behavior the render loop has always had — including its degenerate case for overlays
 * larger than the allowed area — so the extraction can be proven behavior-preserving.
 *
 * @author scorbo2
 * @since 2026-12-23
 */
class BouncingTextOverlayTest {

    private static final int AREA_WIDTH = 100;
    private static final int AREA_BOTTOM = 100;
    private static final int OVERLAY_WIDTH = 10;
    private static final int OVERLAY_HEIGHT = 10;

    @Test
    void advanceAndBounce_withRoomToMove_shouldStepOnePixelPerAxisInDirectionOfTravel() {
        // GIVEN an overlay mid-field, traveling down and to the right:
        BouncingTextOverlay overlay = new BouncingTextOverlay(10, 10, 1, 1);

        // WHEN we advance it one frame:
        overlay.advanceAndBounce(AREA_WIDTH, AREA_BOTTOM, OVERLAY_WIDTH, OVERLAY_HEIGHT);

        // THEN it should have moved exactly one pixel along each axis:
        assertEquals(11, overlay.getX());
        assertEquals(11, overlay.getY());
    }

    @Test
    void advanceAndBounce_crossingRightEdge_shouldClampToEdgeAndReverseHorizontalDirection() {
        // GIVEN an overlay sitting at the rightmost legal X (AREA_WIDTH - OVERLAY_WIDTH = 90),
        // with its next step carrying it past the edge:
        BouncingTextOverlay overlay = new BouncingTextOverlay(90, 10, 1, -1);

        // WHEN we advance it one frame:
        overlay.advanceAndBounce(AREA_WIDTH, AREA_BOTTOM, OVERLAY_WIDTH, OVERLAY_HEIGHT);

        // THEN it should clamp to the edge and flip its horizontal direction:
        assertEquals(90, overlay.getX());
        assertEquals(-1, overlay.getDeltaX());

        // WHEN we advance it again:
        overlay.advanceAndBounce(AREA_WIDTH, AREA_BOTTOM, OVERLAY_WIDTH, OVERLAY_HEIGHT);

        // THEN it should be traveling back into the field:
        assertEquals(89, overlay.getX());
    }

    @Test
    void advanceAndBounce_crossingLeftEdge_shouldClampToEdgeAndReverseHorizontalDirection() {
        // GIVEN an overlay at X=0, traveling further left:
        BouncingTextOverlay overlay = new BouncingTextOverlay(0, 10, -1, 1);

        // WHEN we advance it one frame:
        overlay.advanceAndBounce(AREA_WIDTH, AREA_BOTTOM, OVERLAY_WIDTH, OVERLAY_HEIGHT);

        // THEN it should clamp to the left edge and flip to traveling right:
        assertEquals(0, overlay.getX());
        assertEquals(1, overlay.getDeltaX());

        // WHEN we advance it again:
        overlay.advanceAndBounce(AREA_WIDTH, AREA_BOTTOM, OVERLAY_WIDTH, OVERLAY_HEIGHT);

        // THEN it should have moved one pixel to the right:
        assertEquals(1, overlay.getX());
    }

    @Test
    void advanceAndBounce_crossingBottomEdge_shouldClampToEdgeAndReverseVerticalDirection() {
        // GIVEN an overlay sitting at the bottommost legal Y (AREA_BOTTOM - OVERLAY_HEIGHT = 90),
        // with its next step carrying it past the edge:
        BouncingTextOverlay overlay = new BouncingTextOverlay(10, 90, 1, 1);

        // WHEN we advance it one frame:
        overlay.advanceAndBounce(AREA_WIDTH, AREA_BOTTOM, OVERLAY_WIDTH, OVERLAY_HEIGHT);

        // THEN it should clamp to the edge and flip its vertical direction:
        assertEquals(90, overlay.getY());
        assertEquals(-1, overlay.getDeltaY());

        // WHEN we advance it again:
        overlay.advanceAndBounce(AREA_WIDTH, AREA_BOTTOM, OVERLAY_WIDTH, OVERLAY_HEIGHT);

        // THEN it should be traveling back up into the field:
        assertEquals(89, overlay.getY());
    }

    @Test
    void advanceAndBounce_crossingTopEdge_shouldClampToEdgeAndReverseVerticalDirection() {
        // GIVEN an overlay at Y=0, traveling further up:
        BouncingTextOverlay overlay = new BouncingTextOverlay(10, 0, 1, -1);

        // WHEN we advance it one frame:
        overlay.advanceAndBounce(AREA_WIDTH, AREA_BOTTOM, OVERLAY_WIDTH, OVERLAY_HEIGHT);

        // THEN it should clamp to the top edge and flip to traveling down:
        assertEquals(0, overlay.getY());
        assertEquals(1, overlay.getDeltaY());

        // WHEN we advance it again:
        overlay.advanceAndBounce(AREA_WIDTH, AREA_BOTTOM, OVERLAY_WIDTH, OVERLAY_HEIGHT);

        // THEN it should have moved one pixel down:
        assertEquals(1, overlay.getY());
    }

    @Test
    void advanceAndBounce_withReservedBottomGutter_shouldClampToGivenBottomInsteadOfFullHeight() {
        // GIVEN a render area whose bottom edge has been pulled up to 60, which is what the
        // render loop does on frames where the visualizer reserves a bottom gutter:
        int gutterBottom = 60;
        BouncingTextOverlay overlay = new BouncingTextOverlay(10, 50, 1, 1);

        // WHEN we advance it one frame (next Y would be 51, past 60 - 10 = 50):
        overlay.advanceAndBounce(AREA_WIDTH, gutterBottom, OVERLAY_WIDTH, OVERLAY_HEIGHT);

        // THEN it should clamp to the gutter-adjusted edge and reverse:
        assertEquals(50, overlay.getY());
        assertEquals(-1, overlay.getDeltaY());
    }

    @Test
    void advanceAndBounce_hittingBottomRightCorner_shouldReverseBothAxes() {
        // GIVEN an overlay in the bottom-right corner, traveling into it:
        BouncingTextOverlay overlay = new BouncingTextOverlay(90, 90, 1, 1);

        // WHEN we advance it one frame:
        overlay.advanceAndBounce(AREA_WIDTH, AREA_BOTTOM, OVERLAY_WIDTH, OVERLAY_HEIGHT);

        // THEN both axes should clamp and reverse:
        assertEquals(90, overlay.getX());
        assertEquals(90, overlay.getY());
        assertEquals(-1, overlay.getDeltaX());
        assertEquals(-1, overlay.getDeltaY());

        // WHEN we advance it again:
        overlay.advanceAndBounce(AREA_WIDTH, AREA_BOTTOM, OVERLAY_WIDTH, OVERLAY_HEIGHT);

        // THEN it should move diagonally back into the field:
        assertEquals(89, overlay.getX());
        assertEquals(89, overlay.getY());
    }

    @Test
    void advanceAndBounce_withOverlayLargerThanArea_shouldPinAtOriginForever() {
        // GIVEN an overlay larger than the allowed area (degenerate case preserved from the
        // original inline implementation: the two clamp checks fight each other every frame):
        BouncingTextOverlay overlay = new BouncingTextOverlay(0, 0, 1, 1);

        // WHEN we advance it repeatedly:
        for (int frame = 0; frame < 10; frame++) {
            overlay.advanceAndBounce(AREA_WIDTH, AREA_BOTTOM, 150, 150);

            // THEN it should stay pinned at the origin, with each axis' direction returning
            // to its original value at the end of every frame:
            assertEquals(0, overlay.getX());
            assertEquals(0, overlay.getY());
            assertEquals(1, overlay.getDeltaX());
            assertEquals(1, overlay.getDeltaY());
        }
    }

    @Test
    void advanceAndBounce_whenOverlayImageGrowsBetweenFrames_shouldClampAgainstNewSize() {
        // GIVEN an overlay mid-field under a 10 px wide overlay image, with the render loop's
        // legal max X currently at 90:
        BouncingTextOverlay overlay = new BouncingTextOverlay(95, 10, 1, 1);

        // WHEN the overlay image is re-rendered wider (30 px, dropping the legal max X to 70)
        // and we advance one frame:
        overlay.advanceAndBounce(AREA_WIDTH, AREA_BOTTOM, 30, OVERLAY_HEIGHT);

        // THEN the clamp should use the new width and pull the overlay back inside:
        assertEquals(70, overlay.getX());
        assertEquals(-1, overlay.getDeltaX());
    }

    @Test
    void randomWithin_shouldSeedPositionInsideAreaAndUnitDirectionOnEachAxis() {
        // GIVEN a large seeding area:
        int areaWidth = 1000;
        int areaHeight = 1000;

        // WHEN we create many randomly seeded overlays:
        for (int trial = 0; trial < 100; trial++) {
            BouncingTextOverlay overlay = BouncingTextOverlay.randomWithin(areaWidth, areaHeight);

            // THEN the starting position should land inside the area:
            assertTrue(overlay.getX() >= 0 && overlay.getX() < areaWidth,
                "X start outside area: " + overlay.getX());
            assertTrue(overlay.getY() >= 0 && overlay.getY() < areaHeight,
                "Y start outside area: " + overlay.getY());

            // ...and each axis should move at exactly one pixel per frame, in either direction.
            assertTrue(Math.abs(overlay.getDeltaX()) == 1, "Bad deltaX: " + overlay.getDeltaX());
            assertTrue(Math.abs(overlay.getDeltaY()) == 1, "Bad deltaY: " + overlay.getDeltaY());
        }
    }
}