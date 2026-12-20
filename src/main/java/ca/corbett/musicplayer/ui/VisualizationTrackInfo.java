package ca.corbett.musicplayer.ui;

import java.io.File;
import java.util.Objects;

/**
 * An immutable snapshot of information about the currently playing track.
 * <p>
 * Instances of this class are published to the visualization thread (Issue #107).
 * The application builds a new snapshot via {@link Builder} whenever the current
 * track or its metadata changes, and hands the finished instance to the render
 * loop through a volatile reference. Consumers - including third-party visualizer
 * extensions - therefore always see a stable, internally consistent view of the
 * data, and can never observe a partially updated object or race against a
 * concurrent writer.
 * </p>
 * <p>
 * Note that this class used to be mutable and shared across threads, which caused
 * data races. It is now immutable by design: do not add setters. If you need to
 * reflect a change, build a new snapshot from the existing one via the Builder.
 * </p>
 *
 * @author scorbo2
 * @since 2017-12-06
 */
public class VisualizationTrackInfo {

    private final File sourceFile;
    private final String title;
    private final String artist;
    private final String album;
    private final int currentTimeSeconds;
    private final int totalTimeSeconds;

    /**
     * Use {@link Builder} to create instances of this class.
     *
     * @param builder The builder holding the values for the new snapshot.
     */
    private VisualizationTrackInfo(Builder builder) {
        this.sourceFile = builder.sourceFile;
        // Normalize null text values to empty strings so that consumers never
        // have to null-check, and can't accidentally throw an NPE (Issue #107):
        this.title = (builder.title == null) ? "" : builder.title;
        this.artist = (builder.artist == null) ? "" : builder.artist;
        this.album = (builder.album == null) ? "" : builder.album;
        this.currentTimeSeconds = builder.currentTimeSeconds;
        this.totalTimeSeconds = builder.totalTimeSeconds;
    }

    public File getSourceFile() {
        return sourceFile;
    }

    /**
     * Returns the title of the track, or an empty string if none is known.
     * Never returns null.
     */
    public String getTitle() {
        return title;
    }

    /**
     * Returns the artist of the track, or an empty string if none is known.
     * Never returns null.
     */
    public String getArtist() {
        return artist;
    }

    /**
     * Returns the album of the track, or an empty string if none is known.
     * Never returns null.
     */
    public String getAlbum() {
        return album;
    }

    public int getCurrentTimeSeconds() {
        return currentTimeSeconds;
    }

    public int getTotalTimeSeconds() {
        return totalTimeSeconds;
    }

    @Override
    public boolean equals(Object object) {
        if (!(object instanceof VisualizationTrackInfo other)) { return false; }
        return Objects.equals(sourceFile, other.sourceFile)
            && Objects.equals(title, other.title)
            && Objects.equals(artist, other.artist)
            && Objects.equals(album, other.album)
            && currentTimeSeconds == other.currentTimeSeconds
            && totalTimeSeconds == other.totalTimeSeconds;
    }

    @Override
    public int hashCode() {
        return Objects.hash(sourceFile, title, artist, album, currentTimeSeconds, totalTimeSeconds);
    }

    @Override
    public String toString() {
        return "VisualizationTrackInfo{"
            + "sourceFile=" + sourceFile
            + ", title='" + title + '\''
            + ", artist='" + artist + '\''
            + ", album='" + album + '\''
            + ", currentTimeSeconds=" + currentTimeSeconds
            + ", totalTimeSeconds=" + totalTimeSeconds
            + '}';
    }

    /**
     * A mutable builder for creating {@link VisualizationTrackInfo} snapshots.
     * <p>
     * A builder can start out empty, or be seeded with the values of an existing
     * snapshot (which is the usual way to produce an updated snapshot: copy the
     * old one, change what changed, and build). Snapshots produced by a builder
     * are independent of each other: mutating a builder after calling build()
     * does not affect any previously built snapshot.
     * </p>
     */
    public static class Builder {

        private File sourceFile;
        private String title;
        private String artist;
        private String album;
        private int currentTimeSeconds;
        private int totalTimeSeconds;

        /**
         * Creates a new, empty Builder. All text values will be normalized to
         * empty strings, and all numeric values will default to zero.
         */
        public Builder() {
        }

        /**
         * Creates a new Builder seeded with the values from the given snapshot.
         * A null snapshot is treated the same as an empty Builder.
         *
         * @param base The snapshot to copy values from. Can be null.
         */
        public Builder(VisualizationTrackInfo base) {
            if (base != null) {
                this.sourceFile = base.sourceFile;
                this.title = base.title;
                this.artist = base.artist;
                this.album = base.album;
                this.currentTimeSeconds = base.currentTimeSeconds;
                this.totalTimeSeconds = base.totalTimeSeconds;
            }
        }

        public Builder sourceFile(File sourceFile) {
            this.sourceFile = sourceFile;
            return this;
        }

        public Builder title(String title) {
            this.title = title;
            return this;
        }

        public Builder artist(String artist) {
            this.artist = artist;
            return this;
        }

        public Builder album(String album) {
            this.album = album;
            return this;
        }

        public Builder currentTimeSeconds(int currentTimeSeconds) {
            this.currentTimeSeconds = currentTimeSeconds;
            return this;
        }

        public Builder totalTimeSeconds(int totalTimeSeconds) {
            this.totalTimeSeconds = totalTimeSeconds;
            return this;
        }

        /**
         * Produces a new immutable snapshot from the current state of this builder.
         *
         * @return A new VisualizationTrackInfo instance.
         */
        public VisualizationTrackInfo build() {
            return new VisualizationTrackInfo(this);
        }
    }
}