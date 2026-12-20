package ca.corbett.musicplayer.ui;

import org.junit.jupiter.api.Test;

import java.io.File;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Covers the immutability guarantees of {@link VisualizationTrackInfo} and its Builder
 * (Issue #107): snapshots must be independent of each other, of their builder, and of any
 * subsequent modifications, and null text values must be normalized so that consumers can
 * never trip over them.
 *
 * @author scorbo2
 * @since 2026-12-19
 */
class VisualizationTrackInfoTest {

    private static final File SOME_FILE = new File("/some/track.mp3");

    @Test
    void testBuilderProducesSnapshotWithAllValues() {
        VisualizationTrackInfo info = new VisualizationTrackInfo.Builder()
            .sourceFile(SOME_FILE)
            .title("Some Title")
            .artist("Some Artist")
            .album("Some Album")
            .currentTimeSeconds(42)
            .totalTimeSeconds(300)
            .build();

        assertSame(SOME_FILE, info.getSourceFile());
        assertEquals("Some Title", info.getTitle());
        assertEquals("Some Artist", info.getArtist());
        assertEquals("Some Album", info.getAlbum());
        assertEquals(42, info.getCurrentTimeSeconds());
        assertEquals(300, info.getTotalTimeSeconds());
    }

    @Test
    void testEmptyBuilderDefaultsToEmptyStringsAndZeroes() {
        VisualizationTrackInfo info = new VisualizationTrackInfo.Builder().build();

        assertNull(info.getSourceFile());
        assertEquals("", info.getTitle());
        assertEquals("", info.getArtist());
        assertEquals("", info.getAlbum());
        assertEquals(0, info.getCurrentTimeSeconds());
        assertEquals(0, info.getTotalTimeSeconds());
    }

    @Test
    void testNullTextValuesAreNormalizedToEmptyStrings() {
        // The old mutable design allowed a published snapshot to be observed mid-update with
        // null text values, which could NPE the visualization overlay (Issue #107). The
        // builder must never let that happen:
        VisualizationTrackInfo info = new VisualizationTrackInfo.Builder()
            .sourceFile(SOME_FILE)
            .title(null)
            .artist(null)
            .album(null)
            .build();

        assertNotNull(info.getTitle());
        assertNotNull(info.getArtist());
        assertNotNull(info.getAlbum());
        assertEquals("", info.getTitle());
        assertEquals("", info.getArtist());
        assertEquals("", info.getAlbum());
    }

    @Test
    void testCopyBuilderSeedsFromBaseSnapshot() {
        VisualizationTrackInfo base = new VisualizationTrackInfo.Builder()
            .sourceFile(SOME_FILE)
            .title("Old Title")
            .artist("Old Artist")
            .album("Old Album")
            .currentTimeSeconds(10)
            .totalTimeSeconds(200)
            .build();

        VisualizationTrackInfo updated = new VisualizationTrackInfo.Builder(base)
            .title("New Title")
            .build();

        assertSame(SOME_FILE, updated.getSourceFile());
        assertEquals("New Title", updated.getTitle());
        assertEquals("Old Artist", updated.getArtist()); // carried over from base
        assertEquals("Old Album", updated.getAlbum());   // carried over from base
        assertEquals(10, updated.getCurrentTimeSeconds()); // carried over from base
        assertEquals(200, updated.getTotalTimeSeconds());  // carried over from base
    }

    @Test
    void testNullBaseBehavesLikeEmptyBuilder() {
        VisualizationTrackInfo info = new VisualizationTrackInfo.Builder(null)
            .title("Only Title")
            .build();

        assertNull(info.getSourceFile());
        assertEquals("Only Title", info.getTitle());
        assertEquals("", info.getArtist());
        assertEquals(0, info.getCurrentTimeSeconds());
    }

    @Test
    void testSnapshotsAreIndependentOfBuilderMutations() {
        VisualizationTrackInfo.Builder builder = new VisualizationTrackInfo.Builder()
            .sourceFile(SOME_FILE)
            .title("First")
            .currentTimeSeconds(1);
        VisualizationTrackInfo first = builder.build();

        // Mutate the builder after building: the previously built snapshot must not change:
        builder.title("Second").currentTimeSeconds(2);
        VisualizationTrackInfo second = builder.build();

        assertEquals("First", first.getTitle());
        assertEquals(1, first.getCurrentTimeSeconds());
        assertEquals("Second", second.getTitle());
        assertEquals(2, second.getCurrentTimeSeconds());
    }

    @Test
    void testSnapshotIsNotAffectedByChangesToBase() {
        VisualizationTrackInfo base = new VisualizationTrackInfo.Builder()
            .title("Base Title")
            .totalTimeSeconds(100)
            .build();

        VisualizationTrackInfo derived = new VisualizationTrackInfo.Builder(base)
            .title("Derived Title")
            .build();

        // The base must be untouched by the derived snapshot:
        assertEquals("Base Title", base.getTitle());
        assertEquals("Derived Title", derived.getTitle());
        assertEquals(100, base.getTotalTimeSeconds());
        assertEquals(100, derived.getTotalTimeSeconds());
    }

    @Test
    void testEqualsAndHashCode() {
        VisualizationTrackInfo one = new VisualizationTrackInfo.Builder()
            .sourceFile(SOME_FILE)
            .title("T")
            .artist("A")
            .album("B")
            .currentTimeSeconds(5)
            .totalTimeSeconds(60)
            .build();
        VisualizationTrackInfo same = new VisualizationTrackInfo.Builder()
            .sourceFile(SOME_FILE)
            .title("T")
            .artist("A")
            .album("B")
            .currentTimeSeconds(5)
            .totalTimeSeconds(60)
            .build();
        VisualizationTrackInfo different = new VisualizationTrackInfo.Builder(same)
            .currentTimeSeconds(6)
            .build();

        assertEquals(one, same);
        assertEquals(one.hashCode(), same.hashCode());
        assertNotEquals(one, different);
        assertNotEquals(one, null);
        assertNotEquals(one, "not a track info");
    }
}