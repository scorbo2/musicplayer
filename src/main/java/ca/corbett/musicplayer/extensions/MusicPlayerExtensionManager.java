package ca.corbett.musicplayer.extensions;

import ca.corbett.extensions.AppExtensionInfo;
import ca.corbett.extensions.ExtensionManager;
import ca.corbett.extras.properties.KeyStrokeProperty;
import ca.corbett.musicplayer.Actions;
import ca.corbett.musicplayer.Version;
import ca.corbett.musicplayer.audio.AudioMetadata;
import ca.corbett.musicplayer.audio.PlaylistUtil;
import ca.corbett.musicplayer.extensions.builtin.ExtraAnimations;
import ca.corbett.musicplayer.extensions.builtin.ExtraThemes;
import ca.corbett.musicplayer.extensions.builtin.ExtraVisualizers;
import ca.corbett.musicplayer.extensions.builtin.QuickLoadExtension;
import ca.corbett.musicplayer.ui.AppTheme;
import ca.corbett.musicplayer.ui.AudioPanelIdleAnimation;
import ca.corbett.musicplayer.ui.LyricsEditDialog;
import ca.corbett.musicplayer.ui.TrackInfoDialog;
import ca.corbett.musicplayer.ui.VisualizationManager;

import javax.swing.filechooser.FileNameExtensionFilter;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/**
 * Manages extensions for musicplayer, and provides wrapper methods to make it
 * easy for the application code to interrogate extensions as to their capabilities.
 * <p>
 *     Extensions are loaded from the ${EXTENSIONS_DIR} at application startup.
 *     If you installed the application via the installer script, this directory
 *     is already configured for you. You can override it by setting the EXTENSIONS_DIR
 *     system property when launching the application, as shown below:
 * </p>
 * <pre>java -DEXTENSIONS_DIR=/path/to/extensions/dir -jar musicplayer.jar</pre>
 *
 * @author scorbo2
 * @since 2025-03-26
 */
public class MusicPlayerExtensionManager extends ExtensionManager<MusicPlayerExtension> {

    private static final Logger logger = Logger.getLogger(MusicPlayerExtensionManager.class.getName());

    private static MusicPlayerExtensionManager instance;

    protected MusicPlayerExtensionManager() {
        // Load all the built-in extensions:
        addExtension(new ExtraThemes(), true);
        addExtension(new ExtraAnimations(), true);
        addExtension(new ExtraVisualizers(), true);
        addExtension(new QuickLoadExtension(), true);

        // Let's try to scan for dynamically loaded extensions:
        File extDir = Version.EXTENSIONS_DIR;
        if (extDir.exists() && extDir.canRead() && extDir.isDirectory()) {
            int count = getLoadedExtensionCount();
            loadExtensions(extDir, MusicPlayerExtension.class, Version.NAME, Version.VERSION);
            if (getLoadedExtensionCount() > count) {
                logger.info("Successfully loaded " + (getLoadedExtensionCount() - count) + " dynamic extensions");
            }
            else {
                logger.info("Extension manager: found no extensions in extension dir: " + extDir.getAbsolutePath());
            }
        }
        else {
            logger.warning("Supplied extension dir does not exist or is not readable: " + extDir.getAbsolutePath());
        }

        // Issue #131 (design doc §5.4): turn "extension silently misbehaves" into a diagnosable
        // log line by warning about any target major-version mismatch:
        warnOnTargetVersionMismatch();
    }

    /**
     * Issue #131 (design doc §5.4): logs a warning for every loaded extension whose target
     * application major version differs from the running application's.
     * <p>
     * The scan performed by {@link ExtensionManager#loadExtensions} already filters out dynamically
     * loaded jars whose <em>extInfo.json</em> declares a mismatched major version, so this is
     * mostly a belt-and-braces diagnostic: extensions added programmatically via
     * {@link ExtensionManager#addExtension}, or loaded through other paths, bypass that scan
     * entirely. An extension compiled against a different major version is exactly the case where
     * silent misbehavior is most likely, and a warning at load time is the difference between a
     * diagnosable log line and a user-visible mystery.
     * </p>
     */
    private void warnOnTargetVersionMismatch() {
        int appMajorVersion = AppExtensionInfo.extractMajorVersion(Version.VERSION);
        for (MusicPlayerExtension extension : getAllLoadedExtensions()) {
            AppExtensionInfo info = extension.getInfo();
            if (info == null) {
                continue;
            }
            int targetMajorVersion = info.getTargetAppMajorVersion();
            if (targetMajorVersion != appMajorVersion) {
                logger.warning("Extension \"" + info.getName() + "\" v" + info.getVersion()
                    + " targets MusicPlayer major version "
                    + ((targetMajorVersion == AppExtensionInfo.INVALID) ? "(unspecified)" : String.valueOf(targetMajorVersion))
                    + ", but this application is major version " + appMajorVersion
                    + " (full version: " + Version.VERSION + "); it may not work correctly.");
            }
        }
    }

    public static MusicPlayerExtensionManager getInstance() {
        if (instance == null) {
            instance = new MusicPlayerExtensionManager();
        }

        return instance;
    }

    /**
     * Overridden here just for logging purposes.
     */
    @Override
    public void activateAll() {
        super.activateAll();
        logger.info("Extension manager initialized with " + getEnabledLoadedExtensions().size() + " active extensions.");
    }

    /**
     * Overridden here just for logging purposes.
     */
    @Override
    public void deactivateAll() {
        super.deactivateAll();
        logger.info("Extension manager: all extensions have been shut down.");
    }

    /**
     * Returns a combined List of all media player actions supplied by
     * all enabled and loaded extensions. These will be returned in the
     * order in which extensions were loaded.
     *
     * @return A List of MPAction instances. May be empty but not null.
     */
    public List<Actions.MPAction> getMediaPlayerActions() {
        List<Actions.MPAction> allActions = new ArrayList<>();
        for (MusicPlayerExtension extension : getEnabledLoadedExtensions()) {
            List<Actions.MPAction> list = extension.getMediaPlayerActions();
            if (list != null && !list.isEmpty()) {
                allActions.addAll(list);
            }
        }
        return allActions;
    }

    /**
     * Returns a combined List of all playlist actions supplied by
     * all enabled and loaded extensions. These will be returned in the
     * order in which extensions were loaded.
     *
     * @return A List of MPAction instances. May be empty but not null.
     */
    public List<Actions.MPAction> getPlaylistActions() {
        List<Actions.MPAction> allActions = new ArrayList<>();
        for (MusicPlayerExtension extension : getEnabledLoadedExtensions()) {
            List<Actions.MPAction> list = extension.getPlaylistActions();
            if (list != null && !list.isEmpty()) {
                allActions.addAll(list);
            }
        }
        return allActions;
    }

    /**
     * Returns a list of supported playlist file extensions - this represents
     * the file formats that we can save/load playlists to/from.
     */
    public List<FileNameExtensionFilter> getPlaylistFileExtensionFilters() {
        List<FileNameExtensionFilter> list = new ArrayList<>();

        // Add the built-in one first:
        list.add(PlaylistUtil.MPLIST);

        // Now gather any additional ones from extensions:
        for (MusicPlayerExtension extension : getEnabledLoadedExtensions()) {
            FileNameExtensionFilter filter = extension.getCustomPlaylistExtensionFilter();
            if (filter != null) {
                list.add(filter);
            }
        }

        return list;
    }

    /**
     * Returns the first extension that claims it can load/save playlists of the given
     * file type, or null if no such extension makes that claim. If more than one extension
     * can support the given file format, we return the first one based on extension
     * load order.
     */
    public MusicPlayerExtension findExtensionForPlaylistFormat(File targetFile) {
        for (MusicPlayerExtension extension : getEnabledLoadedExtensions()) {
            FileNameExtensionFilter filter = extension.getCustomPlaylistExtensionFilter();
            if (filter != null && filter.accept(targetFile)) {
                return extension;
            }
        }
        return null;
    }

    /**
     * Returns a list of custom themes from all registered and enabled extensions that
     * supply at least one.
     *
     * @return a List of application themes supplied by extensions
     */
    public List<AppTheme.Theme> getCustomThemes() {
        List<AppTheme.Theme> themes = new ArrayList<>();

        for (MusicPlayerExtension extension : getEnabledLoadedExtensions()) {
            List<AppTheme.Theme> list = extension.getCustomThemes();
            if (list != null && !list.isEmpty()) {
                themes.addAll(list);
            }
        }

        return themes;
    }

    /**
     * Returns a combined list of all idle animations supplied by all extensions that
     * supply at least one.
     *
     * @return a List of idle animations supplied by all extensions.
     */
    public List<AudioPanelIdleAnimation.Animation> getCustomIdleAnimations() {
        List<AudioPanelIdleAnimation.Animation> animations = new ArrayList<>();

        for (MusicPlayerExtension extension : getEnabledLoadedExtensions()) {
            List<AudioPanelIdleAnimation.Animation> list = extension.getCustomIdleAnimations();
            if (list != null && !list.isEmpty()) {
                animations.addAll(list);
            }
        }

        return animations;
    }

    /**
     * Returns a list of all Visualizer instances from all extensions that supply at least one.
     *
     * @return a List of all Visualizers supplied by all extensions.
     */
    public List<VisualizationManager.Visualizer> getCustomVisualizers() {
        List<VisualizationManager.Visualizer> visualizers = new ArrayList<>();

        for (MusicPlayerExtension extension : getEnabledLoadedExtensions()) {
            List<VisualizationManager.Visualizer> list = extension.getCustomVisualizers();
            if (list != null && !list.isEmpty()) {
                visualizers.addAll(list);
            }
        }

        return visualizers;
    }

    /**
     * Returns all KeyStrokeProperty instances supplied by enabled extensions.
     * Extensions can supply KeyStrokeProperty instances as part of their usual
     * configuration properties. We have a separate getter for them here as a
     * convenience when registering keyboard shortcuts with our KeyStrokeManager.
     * Properties from currently-disabled extensions will not be included.
     *
     * @return A List of KeyStrokeProperty instances supplied by enabled extensions.
     */
    public List<KeyStrokeProperty> getKeyStrokeProperties() {
        return getAllEnabledExtensionProperties()
            .stream()
            .filter(p -> p instanceof KeyStrokeProperty)
            .map(p -> (KeyStrokeProperty)p)
            .toList();
    }

    /**
     * Queries all extensions to see if any of them care to provide a TrackInfoDialog
     * for the given audio file. The first extension that returns one will be used.
     * If no extension supports this feature, null is returned.
     *
     * @param metadata The metadata for the track to be displayed.
     * @return A TrackInfoDialog instance, or null.
     */
    public TrackInfoDialog getTrackInfoDialog(AudioMetadata metadata) {
        TrackInfoDialog dialog = null;
        for (MusicPlayerExtension extension : getEnabledLoadedExtensions()) {
            dialog = extension.getTrackInfoDialog(metadata);
            if (dialog != null) {
                break;
            }
        }
        return dialog;
    }

    /**
     * Queries all extensions to see if any of them care to provide a LyricsEditDialog
     * for the given audio file. The first extension that returns one will be used.
     * If no extension supports this feature, null is returned.
     *
     * @param metadata The metadata for the track to be edited.
     * @return A LyricsEditDialog instance, or null.
     */
    public LyricsEditDialog getLyricsEditDialog(AudioMetadata metadata) {
        LyricsEditDialog dialog = null;
        for (MusicPlayerExtension extension : getEnabledLoadedExtensions()) {
            dialog = extension.getLyricsEditDialog(metadata);
            if (dialog != null) {
                break;
            }
        }
        return dialog;
    }
}

