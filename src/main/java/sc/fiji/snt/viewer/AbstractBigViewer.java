/*-
 * #%L
 * Fiji distribution of ImageJ for the life sciences.
 * %%
 * Copyright (C) 2010 - 2026 Fiji developers.
 * %%
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 * 
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 * 
 * You should have received a copy of the GNU General Public
 * License along with this program.  If not, see
 * <http://www.gnu.org/licenses/gpl-3.0.html>.
 * #L%
 */

package sc.fiji.snt.viewer;

import bdv.util.Prefs;
import bdv.viewer.SourceAndConverter;
import mpicbg.spim.data.generic.AbstractSpimData;
import net.imglib2.RealPoint;
import net.imglib2.realtransform.AffineTransform3D;
import sc.fiji.snt.*;
import sc.fiji.snt.gui.ColorChooserButton;
import sc.fiji.snt.gui.FileInspector;
import sc.fiji.snt.gui.FileDrop;
import sc.fiji.snt.gui.ContextMenuCommand;
import sc.fiji.snt.gui.GuiUtils;
import sc.fiji.snt.analysis.RoiConverter;
import sc.fiji.snt.util.ImpUtils;
import ij.ImagePlus;
import ij.gui.Roi;
import sc.fiji.snt.util.BigDataUtils;
import sc.fiji.snt.gui.ScriptInstaller;
import sc.fiji.snt.gui.IconFactory;
import sc.fiji.snt.gui.MaterializeRegionDialog;
import sc.fiji.snt.gui.SNTCommandFinder;
import sc.fiji.snt.gui.SWCImportDialog;
import sc.fiji.snt.tracing.SearchInterface;
import sc.fiji.snt.util.BoundingBox;
import sc.fiji.snt.util.IOUtils;
import sc.fiji.snt.util.ImgUtils;
import sc.fiji.snt.util.PointInImage;
import sc.fiji.snt.util.SNTColor;
import sc.fiji.snt.util.SNTPoint;
import sc.fiji.snt.analysis.graph.DirectedWeightedGraph;

import javax.swing.*;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.File;
import java.util.*;
import java.util.List;
import java.util.concurrent.Future;

import static sc.fiji.snt.viewer.AbstractBigViewer.Actions.getDefaultDir;
import static sc.fiji.snt.viewer.AbstractBigViewer.Actions.setDefaultDir;

/**
 * Abstract base for SNT's BigDataViewer-family viewers ({@link Bvv}, {@link Bdv}, etc.).
 *
 * <p>Provides shared infrastructure for tree/path management, calibration, and bookmark
 * support, leaving viewer-specific rendering, source loading, and camera control to
 * concrete subclasses.
 *
 * <p>The {@link AnnotationOverlay} interface defined here is the common contract that
 * all viewer overlays must satisfy so that {@code BookmarkManager} can drive them
 * without knowing the concrete viewer type.
 *
 * @author Tiago Ferreira
 * @see Bvv
 * @see Bdv
 */
public abstract class AbstractBigViewer {

    static { net.imagej.patcher.LegacyInjector.preinit(); } // required for _every_ class that imports ij. classes

    /** Most recently instantiated viewer; scripting convenience. */
    protected static volatile AbstractBigViewer lastInstance;

    /** The SNT instance this viewer is tethered to, or null if no SNT instance is available. */
    protected final SNT snt;
    /** Seeds deleted with D/Backspace (most recent first), for undo */
    private final java.util.Deque<SeedUndo> deletedSeeds = new java.util.ArrayDeque<>();
    private static final int MAX_UNDO_DELETIONS = 100;

    /** Seed edits that can be undone: seeds that were deleted (restored on undo) or added (removed on undo) */
    private record SeedUndo(List<sc.fiji.snt.seed.SeedPoint> seeds, boolean deleted) {}

    /** What the M key adds in the viewer when seeds are listed */
    public enum MarkMode {
        /** Prompt the user on first use */
        ASK,
        /** Bookmark markers */
        MARKERS,
        /** Seed points */
        SEEDS
    }

    private static final String MARK_MODE_KEY = "viewer-m-mode";

    /** Returns the (temporary) M key behavior stored in the preferences of {@code snt} */
    public static MarkMode getMarkMode(final SNT snt) {
        try {
            return MarkMode.valueOf(snt.getPrefs().getTemp(MARK_MODE_KEY, MarkMode.ASK.name()));
        } catch (final IllegalArgumentException ex) {
            return MarkMode.ASK;
        }
    }

    /** Stores the (temporary) M key behavior in the preferences of {@code snt} */
    public static void setMarkMode(final SNT snt, final MarkMode mode) {
        snt.getPrefs().setTemp(MARK_MODE_KEY, mode.name());
    }

    /** Whether the last item picked in the viewer by clicking was a bookmark marker (otherwise, a seed) */
    private volatile boolean lastPickedBookmark;

    /**
     * Records the kind of item last picked by clicking on it in the viewer, so that the delete shortcut knows what
     * to act on
     *
     * @param bookmark true if a bookmark marker was picked, false if a seed was
     */
    public void notePicked(final boolean bookmark) {
        lastPickedBookmark = bookmark;
    }

    protected boolean tracingEnabled;

    private KeyframeRecorder keyframeRecorder;
    private GuiUtils guiUtils;

    /** @return SNT instance this viewer is tethered to, or null if no SNT instance is available. */
    public SNT getSNT() { return snt; }

    /**
     * @return whether this viewer's own Start/Stop Tracing toggle is on, i.e. whether
     *         {@link AbstractTracer#handleClick(MouseEvent)} will act on the next click (start/extend/fork
     *         a path) rather than ignoring it outright. Exposed so other click-consuming features sharing
     *         this viewer's display component (e.g. {@code SeedOverlayBigViewerHandler}'s Alt+Click, which
     *         collides with Alt+Click-to-fork below) can back off while tracing-by-click is live, since
     *         {@code AbstractTracer} reacts in {@code mouseReleased} - always dispatched before
     *         {@code mouseClicked} - so a later listener's {@code MouseEvent#consume()} cannot undo it.
     */
    public boolean isTracingEnabled() { return tracingEnabled; }

    // ---- Edit Mode (node-level editing of a single path; see BigViewerEditor) ----

    private BigViewerEditor editor;
    /** Key bindings id used for the (transient) Edit Mode shortcuts. See {@link #installEditKeybindings} */
    protected static final String EDIT_KEYBINDINGS_ID = "snt-edit";

    /** @return whether this viewer is currently in Edit Mode (node-level editing of a single selected path) */
    public boolean isEditModeEnabled() {
        return editor != null && editor.isActive();
    }

    /**
     * Toggles Edit Mode: node-level editing of the single selected path, mirroring the Edit-path commands of the
     * classic canvas. Only available in SNT-tethered viewers. Entering requires exactly one selected path and
     * suspends tracing for the duration.
     */
    public void toggleEditMode() {
        if (snt == null) {
            getGuiUtils().error("Edit Mode is only available in SNT-tethered viewers");
            return;
        }
        if (editor == null) editor = new BigViewerEditor(this, snt);
        editor.toggle();
    }

    /**
     * Called by SNT when Edit Mode is (de)activated from any front-end, including this one
     * (see {@code SNT#enterEditMode(Path)})
     */
    public void onSntEditModeChanged(final boolean enabled) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(() -> onSntEditModeChanged(enabled));
            return;
        }
        if (disposed) return; // see BigViewerEditor#onViewerDisposed
        if (editor == null) {
            if (!enabled || snt == null) return;
            editor = new BigViewerEditor(this, snt);
        }
        editor.onSntEditModeChanged(enabled);
    }

    /** Re-evaluates the Edit Mode markers after a selection change (they are only shown for a selected path) */
    protected void refreshEditNodesOnSelectionChange() {
        if (editor != null && editor.isActive()) editor.refreshNodes();
    }

    /** Called by SNT when nodes of the path being edited were modified in place by another front-end */
    public void onSntEditedPathModified() {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(this::onSntEditedPathModified);
            return;
        }
        if (disposed) return;
        invalidatePathGeometry();
        if (editor != null && editor.isActive()) editor.refreshNodes();
    }

    /** Called by SNT when the active node (or its lock state) was changed by another front-end */
    public void onSntActiveNodeChanged() {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(this::onSntActiveNodeChanged);
            return;
        }
        if (!disposed && editor != null && editor.isActive()) editor.refreshActiveMarker();
    }

    /** Called by SNT when the path being edited has changed while in Edit Mode */
    public void onSntEditingPathChanged() {
        if (editor == null || !editor.isActive()) return;
        if (SwingUtilities.isEventDispatchThread()) editor.refreshNodes();
        else SwingUtilities.invokeLater(editor::refreshNodes);
    }

    /**
     * World position of the cursor, as used by Edit Mode to place/move nodes. The default is the position reported
     * by {@link #getGlobalMouseCoordinates(RealPoint)} (appropriate for an orthogonal slicing view); {@link Bvv}
     * overrides it to resolve depth the same way its tracer does.
     *
     * @return calibrated (x,y,z) position, or null if it could not be resolved
     */
    protected double[] resolveCursorWorldPosition() {
        final RealPoint pos = new RealPoint(3);
        getGlobalMouseCoordinates(pos);
        return pos.positionAsDoubleArray();
    }

    /**
     * Discards cached path geometry and repaints. Needed after in-place edits of a Path (e.g., a moved node), which
     * the structural fingerprint of the cached screen data does not detect
     */
    protected void invalidatePathGeometry() {
        if (pathOverlay != null) pathOverlay.overlayRenderer.invalidateCache();
        syncOverlays();
    }

    private BigViewerMenu contextMenu;
    /** The viewer's tracer (set when it is built), or null if tracing is unavailable. See {@link #menuTracer()} */
    private AbstractTracer menuTracer;
    /** Path rendering layer, shared by Bvv and Bdv */
    Bvv.PathOverlay pathOverlay;

    /**
     * Attaches the context menu (see {@link BigViewerMenu}) to the viewer's display. To be called once the display
     * exists. No-op in standalone viewers
     */
    protected void installContextMenu() {
        if (snt == null) return;
        if (editor == null) editor = new BigViewerEditor(this, snt);
        // Joining a session that is already in Edit Mode (e.g., started from the tracing canvas)
        if (snt.isEditModeEnabled() && !editor.isActive()) SwingUtilities.invokeLater(() -> {
            if (!disposed) editor.onSntEditModeChanged(true);
        });
        if (contextMenu == null) contextMenu = new BigViewerMenu(this, snt, editor);
        contextMenu.install();
    }

    /**
     * Runs a command of the viewer's context menu without displaying it
     *
     * @param cmd the command
     * @return null if the command was run, otherwise the reason why it was not
     */
    public String runContextCommand(final ContextMenuCommand cmd) {
        return (contextMenu == null) ? "Viewer menu is not available" : contextMenu.run(cmd);
    }

    /**
     * Displays the viewer's context menu at the center of the display, with the item of a command armed
     *
     * @param cmd the command
     */
    public void revealContextCommand(final ContextMenuCommand cmd) {
        if (contextMenu != null) contextMenu.reveal(cmd);
    }

    /**
     * Runs the equivalent of a tracing canvas menu item without displaying the viewer's menu
     *
     * @param canvasItem the item of the tracing canvas menu
     * @return null if the item was run, otherwise the reason why it was not
     */
    public String runContextItem(final javax.swing.JMenuItem canvasItem) {
        return (contextMenu == null) ? "Viewer menu is not available" : contextMenu.run(canvasItem);
    }

    /**
     * Displays the viewer's context menu with the equivalent of a tracing canvas menu item armed
     *
     * @param canvasItem the item of the tracing canvas menu
     */
    public void revealContextItem(final javax.swing.JMenuItem canvasItem) {
        if (contextMenu != null) contextMenu.reveal(canvasItem);
    }

    /** @return the tracer, or null if tracing is unavailable. For use by the context menu */
    AbstractTracer menuTracer() {
        return menuTracer;
    }

    /**
     * Starts a Sholl analysis centered at the node nearest to a position: as in the tracing canvas, the nearest
     * node of the selected paths or, if none is selected, of the rendered path nearest to it
     *
     * @param pos the calibrated (x,y,z) position, or null if it could not be resolved
     */
    void startShollAtNearestNode(final double[] pos) {
        if (snt == null) return;
        if (pos == null) {
            showViewerMessage("Could not resolve cursor position");
            return;
        }
        // As in the tracing canvas: nearest node of the selected paths or, if none is selected, of the
        // rendered path nearest to the position (see AbstractTracer#findNearestRenderedPath). The version in
        // use (fitted or not) is searched, since that is the one analyzed by the Sholl command
        final Collection<Path> selected = snt.getSelectedPaths();
        final Collection<Path> candidates;
        if (selected != null && !selected.isEmpty()) {
            candidates = selected;
        } else {
            final Path nearest = (menuTracer == null) ? null : menuTracer.findNearestRenderedPath(pos);
            candidates = (nearest == null) ? List.of() : List.of(nearest);
        }
        final PathAndFillManager.NodeRef ref = snt.getPathAndFillManager().nearestNodeInUse(candidates, pos[0],
                pos[1], pos[2]);
        if (ref == null) {
            showViewerMessage("No nodes to analyze: No rendered paths near cursor");
            return;
        }
        final PointInImage center = ref.path().getNode(ref.index());
        snt.startSholl(center);
    }

    /**
     * Places a marker (bookmark) at a position captured earlier than this call (e.g., by the context menu, since
     * the live cursor position is unreliable once a menu is open)
     *
     * @param pos the calibrated (x,y,z) position, or null if it could not be resolved
     */
    void placeMarker(final double[] pos) {
        if (pos == null) {
            showViewerMessage("Could not resolve cursor position");
            return;
        }
        if (snt != null && snt.getUI() != null && !snt.isStreamMode()) {
            // Classic mode: bookmarks live in the Bookmarks tab of SNT's UI (the same used by Shift+B on the image
            // canvas), which takes calibrated (world) coordinates
            snt.getUI().getBookmarkManager().add(pos[0], pos[1], pos[2], snt.getChannel(), getCurrentTimepoint());
            showViewerMessage(String.format("Bookmark added at (%.1f, %.1f, %.1f)", pos[0], pos[1], pos[2]));
            return;
        }
        getMarkerManager().add(pos[0], pos[1], pos[2]);
        showViewerMessage(String.format("Marker placed at (%.1f, %.1f, %.1f)", pos[0], pos[1], pos[2]));
    }

    /**
     * Locks/unlocks this viewer's tracing-mode toolbar buttons to "No tracing", as for a global SNT pause. Also used
     * to suspend tracing-by-click while in Edit Mode. Does nothing if this viewer has no tracer
     *
     * @param locked whether tracing is currently suspended
     */
    public void setTracingLockedByPause(final boolean locked) {
        if (menuTracer != null) menuTracer.setLockedByPause(locked);
    }

    /** @return the key bindings of the viewer's frame, or null if the frame does not exist (yet) */
    protected abstract org.scijava.ui.behaviour.util.InputActionBindings getKeybindings();

    /**
     * Adds transient key bindings (taking precedence over the viewer's own and the permanent SNT ones) for the
     * duration of Edit Mode. Counterpart of {@link #removeEditKeybindings()}
     */
    protected void installEditKeybindings(final InputMap inputMap, final ActionMap actionMap) {
        final org.scijava.ui.behaviour.util.InputActionBindings kb = getKeybindings();
        if (kb == null) return;
        kb.addInputMap(EDIT_KEYBINDINGS_ID, inputMap);
        kb.addActionMap(EDIT_KEYBINDINGS_ID, actionMap);
    }

    /** Removes the bindings added by {@link #installEditKeybindings(InputMap, ActionMap)} */
    protected void removeEditKeybindings() {
        final org.scijava.ui.behaviour.util.InputActionBindings kb = getKeybindings();
        if (kb == null) return;
        kb.removeInputMap(EDIT_KEYBINDINGS_ID);
        kb.removeActionMap(EDIT_KEYBINDINGS_ID);
    }

    protected GuiUtils getGuiUtils() {
        // Re-create if the frame is not the one the instance was parented to (not yet available, or recreated)
        final JFrame frame = getViewerFrame();
        if (guiUtils == null || guiUtils.getParent() != frame) {
            guiUtils = new GuiUtils(frame);
        }
        return guiUtils;
    }

    /**
     * Enables tracing on this viewer, as if the user had clicked its manual/interactive
     * tracing-mode toggle button (see {@code AbstractTracer#getToggleAction(boolean)}), so a
     * click on the canvas traces instead of panning it. Shows an error dialog and leaves tracing
     * off if {@code manual} is {@code false} (semi-automated tracing) and no image data is
     * available to trace on. Does nothing if this viewer has no tracer (e.g. a standalone viewer
     * with no attached SNT instance, or the toolbar has not been built yet).
     *
     * @param manual {@code true} for manual (point-and-click) tracing, {@code false} for
     *               semi-automated (auto-trace) tracing
     * @see #isTracingEnabled()
     */
    public void enableTracing(final boolean manual) {
        if (menuTracer != null) menuTracer.enableTracingExternally(manual);
    }

    /**
     * @return whether this viewer currently has a path in progress, i.e. the user has clicked to start
     *         (or extend/fork) a path but has not yet finished or discarded it. Always {@code false} if
     *         this viewer has no tracer (see {@link #enableTracing(boolean)}).
     * @see #isTracingEnabled()
     */
    public boolean isPathInProgress() {
        return menuTracer != null && menuTracer.isPathInProgress();
    }

    /**
     * Suspends tracing-by-click so that clicks reach other tools sharing the display (e.g., a region
     * selection box), exactly as holding Space does: the mode buttons switch to "No tracing" without
     * any prompting. Callers should not suspend while {@link #isPathInProgress()}.
     *
     * @return a task resuming the tracing mode that was active. It does nothing if tracing was off
     *         when suspended, or if tracing has been turned back on since
     */
    public Runnable suspendTracing() {
        if (menuTracer == null || !tracingEnabled) return () -> {};
        menuTracer.setTracingActiveForHold(false);
        return () -> {
            if (!tracingEnabled) menuTracer.setTracingActiveForHold(true);
        };
    }

    // AWT only synthesizes mouseClicked if the pointer does not move *at all* between press and release.
    // Trackpads (macOS in particular) routinely introduce a pixel or two of drift during what feels like a
    // stationary click, which silently suppresses mouseClicked entirely: no event is delivered at all, not
    // even to a listener sitting at the very top of mousePressed/mouseReleased. AbstractTracer and Bvv's own
    // registerRecenterListener listener both detect clicks themselves from press+release within
    // this tolerance instead of relying on that zero-movement guarantee
    protected static final int CLICK_MOVE_TOLERANCE_PX = 4;

    /**
     * Trees currently rendered in this viewer, keyed by unique display label.
     * Insertion order is preserved so the first-added tree stays first.
     * <p>
     * {@code SNT#updateTracingViewers(boolean, boolean)} fires off a new background {@code Thread} for every
     * {@code syncPathManagerList()} call, with no coordination between successive calls - during active interactive
     * tracing (many calls in quick succession) more than one of these can run at the same time. All reads/writes
     * of this plain, non-thread-safe {@link LinkedHashMap} (here, {@link #addTree(Tree, boolean)},
     * {@link #removeTree(String)}, {@link #clearAllTrees()}, {@link #syncPathManagerList()},
     * {@link #getRenderedTrees()}) must go through {@link #renderedTreesLock} to avoid a
     * {@link java.util.ConcurrentModificationException}
     */
    protected final Map<String, Tree> renderedTrees = new LinkedHashMap<>();

    /** Guards all access to {@link #renderedTrees} (and {@link #syncedPathManagerLabels}) */
    final Object renderedTreesLock = new Object();

    /**
     * Labels of the trees rendered by the last {@link #syncPathManagerList()} call. Needed because
     * that method's own diff (remove labels that are still current, then re-add) never catches a
     * tree that has been entirely deleted from the Path Manager (all its paths removed): such a tree
     * simply stops appearing in {@link sc.fiji.snt.PathAndFillManager#getTrees()} altogether, so it
     * would otherwise never be pruned from {@link #renderedTrees} and would linger in the scene
     * forever. Comparing against this set is what lets a fully-deleted tree be detected and removed
     */
    protected final Set<String> syncedPathManagerLabels = new HashSet<>();

    /**
     * Keys of {@link #renderedTrees} that are overlays only, i.e., that are not mirrored from the Path Manager (see
     * {@link #addOverlays(File[])}). They are never pruned by {@link #syncPathManagerList()}, and are not offered to
     * interactive operations (see {@link #getInteractiveTrees()}). Guarded by {@link #renderedTreesLock}
     */
    protected final Set<String> overlayLabels = new HashSet<>();

    /** Source file/URL of each dataset shown (keyed by identity: an {@link AbstractSpimData} or a {@link BigDataUtils.N5Sources}) */
    protected final Map<Object, String> datasetPaths = new IdentityHashMap<>();

    /** Local OME-Zarr containers backing the loaded sources (see {@link #registerOmeZarrSource}) */
    private final List<java.io.File> omeZarrSources = new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * Registers the path of a source so that a unit set through {@link #showCalibrationDialog} can be saved to it.
     * Ignored unless {@code path} is a local OME-Zarr (OME-NGFF v0.5) directory
     *
     * @param path the path of the loaded dataset
     */
    public void registerOmeZarrSource(final String path) {
        final java.io.File f = ImgUtils.getLocalOmeZarrDir(path);
        SNTUtils.log("registerOmeZarrSource: '" + path + "' " + (f != null ? "registered" : "ignored (not a local OME-Zarr v0.5)"));
        if (f != null && !omeZarrSources.contains(f)) omeZarrSources.add(f);
    }

    /** Voxel sizes [x, y, z] for the primary loaded volume, in {@link #calUnit} units. */
    protected double[] cal;

    /** Pixel dimensions [x, y, z] of the primary loaded volume. */
    protected long[] dims;

    /** Rendering options shared across all path/annotation overlays in this viewer. */
    protected PathRenderingOptions renderingOptions = new PathRenderingOptions();

    /** Physical unit for calibration values (e.g., "um", "pixel"). */
    protected String calUnit;

    /** Lazily initialized bookmark/marker manager panel. */
    protected sc.fiji.snt.BookmarkManager markerManager;

    // Backing components for tracingStatusRow(), shared by Bvv/Bdv (both build an identical row);
    // kept as fields (rather than local variables) so each subclass's own Tracer inner class can
    // keep them in sync (progress, undo-availability, etc.) from outside tracingStatusRow() itself.
    protected JProgressBar tracingStatusBar;
    protected JButton tracingCancelButton;
    protected JButton tracingUndoButton;
    protected JToggleButton secondaryLayerIndicator; // Persistent indicator of SNT#isTracingOnSecondaryImageActive()

    protected AbstractBigViewer() {
        this(null);
    }

    protected AbstractBigViewer(final SNT snt) {
        this.snt = snt;
        // Standalone instances: apply SNT's L&F before any Swing component is created (tethered ones inherit SNT's)
        if (snt == null) GuiUtils.LAF.setLookAndFeel();
        lastInstance = this;
        renderingOptions.setStyle(getDefaultRenderingStyle());
        renderingOptions.load(getClass());
    }

    /**
     * Gets the path rendering style used when no preference has been stored.
     * Centerlines by default; overridden by viewers that favor frusta.
     *
     * @return the default style
     */
    public PathRenderingOptions.Style getDefaultRenderingStyle() {
        return PathRenderingOptions.Style.LINE_SIMPLE;
    }

    private volatile boolean disposed;

    /** @return whether {@link #dispose()} has been called */
    public final boolean isDisposed() {
        return disposed;
    }

    /**
     * Releases the resources held by this viewer (overlays, timers, cached data, ...) and closes its window. Called
     * when the window is dismissed. Safe to call from any thread, and more than once
     */
    public final void dispose() {
        synchronized (renderedTreesLock) {
            if (disposed) return;
            disposed = true;
            renderedTrees.clear();
            overlayLabels.clear();
            syncedPathManagerLabels.clear();
        }
        try {
            stopPlayback();
            if (editor != null) editor.onViewerDisposed();
            disposeViewer();
        } catch (final RuntimeException ex) {
            SNTUtils.log("Viewer disposal failed: " + ex.getMessage());
        } finally {
            if (lastInstance == this) lastInstance = null;
        }
    }

    /**
     * Viewer-specific part of {@link #dispose()}, called at most once. Implementations must not call
     * {@code dispose()} themselves, and should leave the bookkeeping of the tethered {@link sc.fiji.snt.SNTUI} to it
     */
    protected void disposeViewer() {
        // nothing to do by default
    }

    /**
     * Replaces the rendered trees with the current contents of the Path Manager.
     * Only available in SNT-tethered instances.
     *
     * @return true if paths were synced; false if the path manager is empty
     * @throws IllegalArgumentException if this is a standalone viewer
     */
    public boolean syncPathManagerList() {
        if (snt == null)
            throw new IllegalArgumentException("Only available in SNT-tethered instances");
        if (disposed) return false;
        final java.util.Collection<Tree> trees = snt.getPathAndFillManager().getTrees();
        // getTrees() builds each Tree from a label HashMap (PathAndFillManager#getTrees()), so within a single call
        // every Tree has a distinct, stable label - unlike renderedTrees' own keys, which are
        // getUniqueLabel()-disambiguated and can carry a "(n)" suffix from a  genuinely-ambiguous historical add
        // (e.g. two files loaded with the same name). Removing and re-adding every tree on every sync routes new/kept
        // trees back through getUniqueLabel() and mints a brand new suffixed key even for an already-tracked tree
        // Here we match by bare label and update matching entries IN PLACE (same key, fresh Tree reference) so
        // unchanged trees are never removed from renderedTrees at  all, are never touched by getUniqueLabel(), and
        // keep their cached screen geometry; only genuinely new trees go through addTree(), and only genuinely deleted
        // ones are removed
        final java.util.Map<String, Tree> newByLabel = new java.util.LinkedHashMap<>();
        for (final Tree t : trees) newByLabel.put(t.getLabel(), t);
        synchronized (renderedTreesLock) {
            final java.util.Iterator<java.util.Map.Entry<String, Tree>> it = renderedTrees.entrySet().iterator();
            while (it.hasNext()) {
                final java.util.Map.Entry<String, Tree> entry = it.next();
                if (overlayLabels.contains(entry.getKey())) continue; // not from the Path Manager
                final Tree replacement = newByLabel.remove(entry.getValue().getLabel());
                if (replacement != null) entry.setValue(replacement); // same key: reuse, don't re-add
                else it.remove(); // no longer in the Path Manager
            }
            // Whatever remains in newByLabel was never rendered before: genuinely new trees
            newByLabel.values().forEach(t -> addTree(t, false)); // reentrant lock, safe to call here
            syncedPathManagerLabels.clear();
            syncedPathManagerLabels.addAll(trees.stream().map(Tree::getLabel)
                    .collect(java.util.stream.Collectors.toSet()));
        }
        syncOverlays();
        return !trees.isEmpty();
    }

    /**
     * Creates a {@link JToolBar} whose minimum width is zero, allowing
     * horizontal glue components to absorb all available shrinkage before
     * any buttons are clipped at the panel edge.
     */
    static JToolBar createToolbar() {
        return new JToolBar() {
            @Override
            public Dimension getMinimumSize() {
                return new Dimension(0, super.getPreferredSize().height);
            }
        };
    }

    private static final String LEVELS_CARD = "Coarse ↔ Fine Data Exchange";
    private JComponent resolutionLevelsCard;

    /**
     * Adds the "Fiji Hand-off" card, collapsed. Its buttons do not track the state of the viewer: actions
     * report unmet preconditions when triggered. Call it after adding the other cards, so that it is listed last
     * (see also {@link #readdResolutionLevelsCard(bdv.ui.CardPanel)})
     */
    protected void addResolutionLevelsCard(final bdv.ui.CardPanel cp, final Actions actions) {
        if (cp == null) return;
        final JToolBar bar = createToolbar();
        bar.setFloatable(false);
        final JPopupMenu extractMenu = new JPopupMenu();
        if (snt == null) // SNT-linked viewers have this one in SNT's UI
            extractMenu.add(new JMenuItem(actions.materializeRegionAction()));
        extractMenu.add(new JMenuItem(actions.extractMatchingAction()));
        final JButton extract = GuiUtils.Buttons.OptionsButton("Extract", IconFactory.GLYPH.CROP, null, 1f,
                extractMenu);
        extract.setToolTipText("<html>Extract a region as an image, at a given resolution level");
        bar.add(extract);
        bar.addSeparator();
        final JPopupMenu scaleMenu = new JPopupMenu();
        scaleMenu.add(new JMenuItem(actions.scaleImageAction()));
        scaleMenu.add(new JMenuItem(actions.scaleRoisAction()));
        final JButton scale = GuiUtils.Buttons.OptionsButton("Scale Images/ROIs", IconFactory.GLYPH.RESIZE, null, 1f,
                scaleMenu);
        scale.setToolTipText("<html>Map images and ROIs between resolution levels");
        bar.add(scale);
        final JPopupMenu overlayMenu = new JPopupMenu();
        overlayMenu.add(new JMenuItem(actions.overlayAction()));
        overlayMenu.add(new JMenuItem(actions.importMarkersAction()));
        overlayMenu.add(new JMenuItem(actions.imageAsSourceAction()));
        overlayMenu.addSeparator();
        overlayMenu.add(new JMenuItem(actions.clearOverlaysAction()));
        final JButton overlay = GuiUtils.Buttons.OptionsButton("Load", IconFactory.GLYPH.LAYERS,
                null, 1f, overlayMenu);
        overlay.setToolTipText("<html>Bring reconstructions (display only), markers (markers table) and images "
                + "(as sources) into the viewer");
        bar.add(overlay);
        resolutionLevelsCard = bar;
        cp.addCard(LEVELS_CARD, bar, false);
        resizeCardPanelsAsNeeded(bar);
    }

    /** Moves the "Fiji Hand-off" card (if any) to the end of the card panel, e.g., after cards were reordered */
    protected void readdResolutionLevelsCard(final bdv.ui.CardPanel cp) {
        if (cp == null || resolutionLevelsCard == null) return;
        cp.removeCard(LEVELS_CARD);
        cp.addCard(LEVELS_CARD, resolutionLevelsCard, false);
    }

    /** Recursively finds the widest preferred width among any JToolBar descendants of {@code c} */
    private static int widestToolbarPreferredWidth(final Container c) {
        int widest = 0;
        for (final Component comp : c.getComponents()) {
            if (comp instanceof JToolBar) {
                widest = Math.max(widest, comp.getPreferredSize().width);
            } else if (comp instanceof Container) {
                widest = Math.max(widest, widestToolbarPreferredWidth((Container) comp));
            }
        }
        return widest;
    }

    /**
     * Collapses the stock "Groups" card. Must be called on the EDT
     *
     * @param cardPanel the viewer's card panel
     */
    protected static void collapseGroupsCard(final bdv.ui.CardPanel cardPanel) {
        cardPanel.setCardExpanded(bdv.ui.BdvDefaultCards.DEFAULT_SOURCEGROUPS_CARD, false);
    }

    void resizeCardPanelsAsNeeded(final JComponent... refPanels) {
        // Ensure the card panel is wide enough to show all controls without clipping. Toolbars built by createToolbar()
        // report a zeroed minimum width by design, so GridBagLayout's minimum-size pass never sees their real
        // button-row width. Recover it from each toolbar's preferred width instead (glue there contributes zero)
        // and widen cardPrefW to fit the widest one too. With several reference panels, the widest one wins
        int widest = 0;
        for (final JComponent refPanel : refPanels) {
            if (refPanel == null) continue;
            widest = Math.max(widest, Math.max(refPanel.getMinimumSize().width,
                    widestToolbarPreferredWidth(refPanel)));
        }
        final int cardPrefW = widest + 20; // extra padding avoids clipping at frame edge
        SwingUtilities.invokeLater(() -> {
            final javax.swing.JSplitPane split = getViewerSplitPanel();
            if (split == null) return;
            final java.awt.Component cards = split.getRightComponent();
            if (cards == null) return;
            cards.setPreferredSize(new java.awt.Dimension(cardPrefW, cards.getPreferredSize().height));
            final JFrame frame = getViewerFrame();
            final int frameW = frame != null ? frame.getWidth() : 0;
            if (frameW > cardPrefW)
                split.setDividerLocation(frameW - cardPrefW - split.getDividerSize());
            if (frame != null) frame.revalidate();
        });
    }

    /**
     * Returns the top-level Swing window for this viewer, or null if not yet open.
     */
    public abstract JFrame getViewerFrame();

    /**
     * Returns the JSplitPane that separates the viewer canvas from the card panel.
     * Both BDV and BVV frames expose this via their own getSplitPanel() methods,
     * but those classes share no common supertype above JFrame, so this method
     * lets subclasses expose the split pane without the abstract method returning
     * a viewer-specific frame type.
     */
    protected abstract javax.swing.JSplitPane getViewerSplitPanel();

    /**
     * Returns the width of the viewer canvas in logical pixels,
     * or 0 if the viewer is not yet initialized.
     */
    public abstract int getViewerWidth();

    /**
     * Returns the height of the viewer canvas in logical pixels,
     * or 0 if the viewer is not yet initialized.
     */
    public abstract int getViewerHeight();

    /**
     * Returns the viewer canvas itself, i.e., the actual Component {@link #getViewerWidth()}/
     * {@link #getViewerHeight()} measure, or {@code null} if the viewer is not yet initialized.
     * Unlike those two, callers can use this to locate the canvas on screen (e.g. via
     * {@code SwingUtilities.convertPoint()}) - the canvas is not necessarily centered in, or even
     * the same size as, the frame's content pane, since {@link #getViewerSplitPanel()} may also be
     * hosting a side panel next to it
     */
    public abstract Component getViewerCanvas();

    /**
     * Retrieves the current scene as an image.
     *
     * @return the bitmap image of the current scene, or {@code null} if the viewer is not initialized
     */
    public abstract ImagePlus snapshot();

    /**
     * Saves a snapshot of the current scene as a PNG image.
     *
     * @param filePath the absolute path of the destination file. If a directory, or {@code null}, a timestamped
     *                 file is created (in {@code ~/Desktop/SNTsnapshots/} if {@code null})
     * @return true, if the file was successfully saved
     */
    public boolean saveSnapshot(final String filePath) {
        try {
            final ImagePlus snapshot = snapshot();
            if (snapshot == null) return false;
            File outFile;
            if (filePath == null) {
                outFile = getSnapshotFile(null);
            } else if (filePath.toLowerCase().endsWith(".png")) {
                outFile = new File(filePath);
            } else {
                outFile = new File(filePath);
                if (outFile.isDirectory()) outFile = getSnapshotFile(filePath);
            }
            outFile.mkdirs();
            ImpUtils.save(snapshot, outFile.getAbsolutePath());
            showViewerMessage("Snapshot saved: " + outFile.getName());
            return true;
        } catch (final IllegalArgumentException | java.io.IOException e) {
            SNTUtils.error("IOException", e);
            return false;
        }
    }

    /**
     * Gets a timestamped file for a new snapshot, creating its parent folder if needed.
     *
     * @param directory the base directory ({@code null} defaults to the user's home), in which a
     *                  {@code Desktop/SNTsnapshots} folder is used
     */
    protected File getSnapshotFile(final String directory) throws java.io.IOException {
        final java.nio.file.Path dir = java.nio.file.Paths.get(
                (directory != null) ? directory : System.getProperty("user.home"), "Desktop", "SNTsnapshots");
        java.nio.file.Files.createDirectories(dir);
        final String ts = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss-SSS").format(new java.util.Date());
        return dir.resolve(getClass().getSimpleName().toUpperCase() + "-" + ts + ".png").toFile();
    }

    /**
     * Returns a snapshot of the current viewer-to-screen (world-to-screen) transform.
     * The returned object is a copy; callers may modify it freely.
     */
    public abstract AffineTransform3D getViewerTransform();

    /**
     * Animates the viewer transform to {@code target} over {@code durationMs} milliseconds.
     * Use {@code durationMs = 0} for an immediate jump.
     *
     * @param target     the desired world-to-screen transform
     * @param durationMs animation duration in milliseconds (0 = immediate)
     */
    public abstract void setViewerTransform(AffineTransform3D target, long durationMs);

    /**
     * Displays a short status message in the viewer's overlay area.
     * <p>
     * This is bdv-core/bvv-core's fading toast: it auto-dismisses after a few seconds. For an ongoing,
     * non-auto-dismissing indication of a long-running operation, use {@link #updateStatus} instead.
     *
     * @param msg the message to show
     */
    public abstract void showViewerMessage(String msg);

    /**
     * Displays a message in a banner centered at the bottom of the viewer's canvas. Unlike
     * {@link #showViewerMessage}, the text is wrapped and the display time scales with its length, making
     * it suitable for warnings, errors and hints that may take longer to read. A click dismisses it. Falls
     * back to {@link #showViewerMessage} if the canvas is not available. Safe to call from any thread.
     *
     * @param msg the message to show (plain text)
     */
    public void showViewerBanner(final String msg) {
        if (msg == null || msg.isBlank()) return;
        final Component canvas = getViewerCanvas();
        if (canvas == null || !canvas.isShowing()) {
            showViewerMessage(msg);
            return;
        }
        final int maxChars = 60;
        final String text = (msg.length() <= maxChars) ? msg
                : "<html><div width=" + com.formdev.flatlaf.util.UIScale.scale(380) + ">"
                + GuiUtils.Text.escapeHtml(msg);
        final int timeoutMs = Math.clamp(2500L + 50L * msg.length(), 4000, 12000);
        GuiUtils.displayBanner(text, java.awt.Color.BLACK, canvas, SwingConstants.SOUTH, true, timeoutMs);
    }

    /**
     * Updates the persistent progress bar docked at the bottom of this viewer's card panel.
     * Unlike {@link #showViewerMessage}, it stays visible until reset.
     * <ul>
     *   <li>{@code nSteps = 0}: hides the bar</li>
     *   <li>{@code nSteps < 0}: indeterminate mode (animated, no percentage)</li>
     *   <li>{@code nSteps > 0}: determinate mode showing {@code step/nSteps}</li>
     * </ul>
     * Safe to call from any thread.
     *
     * @param message short status message displayed inside the bar
     * @param step    current step (0-based; ignored in indeterminate mode)
     * @param nSteps  total steps (0 = hide, negative = indeterminate)
     */
    public void updateStatus(final String message, final int step, final int nSteps) {
        SwingUtilities.invokeLater(() -> {
            if (progressBar == null) return;
            if (nSteps == 0) {
                progressBar.setIndeterminate(false);
                progressBar.setVisible(false);
                progressBar.setValue(0);
                progressBar.setString("");
            } else if (nSteps < 0) {
                progressBar.setIndeterminate(true);
                progressBar.setString(message == null ? "" : message);
                progressBar.setVisible(true);
            } else {
                progressBar.setIndeterminate(false);
                progressBar.setMaximum(nSteps);
                progressBar.setValue(step);
                progressBar.setString(message == null ? "" : message);
                progressBar.setVisible(true);
            }
        });
    }

    /** Progress bar docked at the bottom of the card panel: see {@link #initProgressBar} */
    private JProgressBar progressBar;

    /**
     * Creates the progress bar driven by {@link #updateStatus(String, int, int)} and docks it at the
     * bottom of the card panel, below all cards and without a card header. This avoids the viewport
     * flicker caused by adding the bar to the frame's BorderLayout.SOUTH.
     *
     * @param cardPanel the viewer's card panel
     */
    protected void initProgressBar(final bdv.ui.CardPanel cardPanel) {
        progressBar = new JProgressBar(0, 100);
        progressBar.setStringPainted(true);
        progressBar.setString("");
        progressBar.setVisible(false);
        addToCardPanelBottom(cardPanel, progressBar);
    }

    /**
     * Forces {@code snt}'s image metadata (dimensions, calibration, pixel data, channel/frame) to be
     * re-read from this viewer's currently active {@code Source}, the same resync {@link AbstractTracer}
     * performs on its own before starting a new path (see {@code AbstractTracer#syncChannelFromActiveSource()}).
     * <p>
     * That resync is otherwise only triggered by the first click of a new path, so {@code snt}'s
     * calibration can be stale (or still at whatever {@code BigDataLoaderCmd}'s best-effort fallback
     * produced at load time) for anything that reads it beforehand - such as {@code
     * SNT#buildMaterializedCrop(BoundingBox)}. Callers that need calibration to reflect exactly what
     * this viewer is currently rendering, before the user has traced anything, should call this first.
     * <p>
     * A no-op if no tracer has been created yet, or if the active source can't be resolved.
     */
    public abstract void resyncCalibrationFromActiveSource();

    /** Keeps SNT's channel/frame current as the active source/timepoint changes, see AbstractTracer#onActiveSourceChanged() */
    protected void registerActiveSourceListener(final bdv.viewer.ViewerState state) {
        state.changeListeners().add(change -> {
            if (change == bdv.viewer.ViewerStateChange.CURRENT_SOURCE_CHANGED
                    || change == bdv.viewer.ViewerStateChange.CURRENT_TIMEPOINT_CHANGED
                    || change == bdv.viewer.ViewerStateChange.NUM_SOURCES_CHANGED) {
                if (menuTracer != null) menuTracer.onActiveSourceChanged();
            }
        });
    }

    /**
     * Stacks all the sources of the viewer (full resolution) into a single lazy image with axes X,Y,Z,C and, if
     * requested, T. Channel order matches the source order in the viewer, i.e., the channel assigned to paths traced
     * in it. Only voxels that are actually sampled are read
     *
     * @param includeTime if true, all timepoints are stacked along a T axis. If false, only the current timepoint is used
     * @param spacing     the voxel spacing of the spatial axes (calibrated units)
     * @param unit        the spatial unit
     * @return the stacked image, or null if it cannot be built: no sources, a single source without time axis (nothing
     * to stack), non-3D or non-RealType sources, or sources with mismatching pixel type or dimensions
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public net.imagej.ImgPlus<?> getSourcesAsImg(final boolean includeTime, final double[] spacing, final String unit) {
        final var state = getViewerState();
        if (state == null) return null;
        final List<SourceAndConverter<?>> sacs = state.getSources();
        final int nT = includeTime ? Math.max(1, state.getNumTimepoints()) : 1;
        if (sacs.isEmpty() || (sacs.size() == 1 && nT == 1)) return null;
        Class<?> refType = null;
        long[] refDims = null;
        final List<net.imglib2.RandomAccessibleInterval> perT = new ArrayList<>(nT);
        for (int t = 0; t < nT; t++) {
            final int tp = includeTime ? t : getCurrentTimepoint() - 1; // SNT is 1-based, BDV sources 0-based
            final List<net.imglib2.RandomAccessibleInterval> perC = new ArrayList<>(sacs.size());
            for (final SourceAndConverter<?> sac : sacs) {
                final var src = sac.getSpimSource();
                if (!src.isPresent(tp)) return null;
                final net.imglib2.RandomAccessibleInterval rai = src.getSource(tp, 0);
                if (rai == null || rai.numDimensions() != 3 || !(src.getType() instanceof net.imglib2.type.numeric.RealType))
                    return null;
                final long[] dims = rai.dimensionsAsLongArray();
                if (refType == null) {
                    refType = src.getType().getClass();
                    refDims = dims;
                } else if (refType != src.getType().getClass() || !java.util.Arrays.equals(refDims, dims)) {
                    return null;
                }
                perC.add(net.imglib2.view.Views.zeroMin(rai));
            }
            perT.add(net.imglib2.view.Views.stack((List) perC));
        }
        final net.imglib2.RandomAccessibleInterval stacked = (nT > 1) ? net.imglib2.view.Views.stack((List) perT) : perT.getFirst();
        return ImgUtils.wrapWithSpacing(stacked, spacing, unit);
    }

    /**
     * @return the number of sources (channels) currently in the viewer
     */
    public int getSourceCount() {
        final var state = getViewerState();
        return (state == null) ? 0 : state.getSources().size();
    }

    /**
     * Gets the (full resolution) data of a source at the current timepoint
     *
     * @param index the 0-based index of the source
     * @return the zero-min 3D data, or null if unavailable
     */
    public net.imglib2.RandomAccessibleInterval<?> getSourceData(final int index) {
        try {
            final var rai = getSourceData(index, 0);
            return (rai == null || rai.numDimensions() != 3) ? null : net.imglib2.view.Views.zeroMin(rai);
        } catch (final IllegalStateException ex) {
            return null;
        }
    }

    /**
     * Describes the resolution levels of a source at the current timepoint
     *
     * @param index the 0-based index of the source
     * @return the levels (dimensions, voxel size and position of the first voxel, in world units), finest first.
     * Empty if unavailable
     */
    public java.util.List<sc.fiji.snt.util.BigDataUtils.LevelInfo> getSourceLevels(final int index) {
        final var state = getViewerState();
        if (state == null || index < 0 || index >= state.getSources().size()) return java.util.List.of();
        final var src = state.getSources().get(index).getSpimSource();
        final int tp = getCurrentTimepoint() - 1;
        if (!src.isPresent(tp)) return java.util.List.of();
        final java.util.List<sc.fiji.snt.util.BigDataUtils.LevelInfo> levels = new ArrayList<>();
        for (int l = 0; l < src.getNumMipmapLevels(); l++) {
            final var rai = src.getSource(tp, l);
            if (rai == null || rai.numDimensions() != 3) break;
            levels.add(new sc.fiji.snt.util.BigDataUtils.LevelInfo(l, rai.dimensionsAsLongArray(),
                    sc.fiji.snt.util.BigDataUtils.transformScale(src, tp, l),
                    sc.fiji.snt.util.BigDataUtils.levelOrigin(src, tp, l)));
        }
        return levels;
    }

    /**
     * Like {@link #resyncCalibrationFromActiveSource()} but a no-op if nothing changed since the last sync. For
     * commands that read {@code snt}'s pixel data or channel/frame (e.g., GWDT tracing) and may run before any click
     */
    public void ensureActiveSourceSynced() {
        if (menuTracer != null) menuTracer.ensureActiveSourceSynced();
    }

    /** Scope for {@link #applyAutoBrightness(BrightnessScope)}: which source(s) to recompute. */
    protected enum BrightnessScope { CURRENT, ACTIVE, ALL }

    /**
     * Recomputes the display range (brightness/contrast) for the source(s) selected by {@code scope}, from
     * data percentiles, on a bounded background thread - see {@link ViewerSettingsUtils#initBrightnessSafely}. Called
     * automatically with {@link BrightnessScope#ALL} right after a source is first added, and re-invocable
     * on demand (any scope) via the "Auto Brightness/Contrast" scene-control button (see {@link
     * #autoBrightnessButton}). Does nothing if this viewer isn't yet backed by an underlying BDV/BVV scene (e.g.
     * {@code show(...)} hasn't been called).
     *
     * @param scope which source(s) to recompute
     */
    protected abstract void applyAutoBrightness(BrightnessScope scope);

    /**
     * Docks a component at the bottom of a {@link bdv.ui.CardPanel}, below all cards, without a
     * card header. Uses MigLayout's {@code "dock south"} constraint. If the CardPanel's container
     * layout ever changes away from MigLayout this degrades gracefully: the component simply
     * won't appear (no crash, no viewport flicker). Shared by {@link Bvv} and {@link Bdv}'s own
     * progress bars.
     */
    protected static void addToCardPanelBottom(final bdv.ui.CardPanel cardPanel, final JComponent comp) {
        final JComponent container = cardPanel.getComponent();
        try {
            container.add(comp, "growx, dock south");
        } catch (final Exception ignored) {
            // Layout manager does not support MigLayout constraints: fall back
            // to default add so the component is at least in the hierarchy
            SNTUtils.log("CardPanel layout is not MigLayout; progress bar may not render correctly");
            container.add(comp);
        }
        container.revalidate();
    }

    /**
     * Displays the main tracing data (the currently active channel/frame of the image
     * being traced) from the associated SNT instance. Only available in SNT-tethered
     * instances.
     *
     * @throws IllegalArgumentException if this is a standalone viewer, or no valid
     *                                  image data is available
     */
    public abstract void showLoadedData();

    /**
     * Displays the secondary tracing data (the filtered/processed layer used for
     * cost-function-based tracing) from the associated SNT instance. Only available
     * in SNT-tethered instances.
     *
     * @throws IllegalArgumentException if this is a standalone viewer, or no
     *                                  secondary data is available
     */
    public abstract void showSecondaryData();

    /**
     * Removes the secondary tracing data layer previously added by {@link #showSecondaryData()}
     * from this viewer, if one is currently displayed. No-op otherwise (e.g., standalone
     * viewers, untethered instances, or when no secondary layer has been shown yet).
     *
     * @see SNT#flushSecondaryData()
     */
    public abstract void hideSecondaryData();

    /**
     * Refreshes the persistent "secondary layer active" indicator shown in this viewer's
     * SNT Controls card, reflecting {@link SNT#isTracingOnSecondaryImageActive()}. No-op if
     * this is not a tethered, tracer-enabled instance (i.e., the indicator was never built).
     * Safe to call from any thread.
     */
    public abstract void updateSecondaryLayerIndicator();

    /** Resets the view to frame all loaded data. */
    public abstract void resetView();

    /** Returns true if the viewer window is currently visible and usable. */
    public abstract boolean isOpen();

    /** Requests a repaint of the viewer canvas. */
    public abstract void repaint();

    /**
     * Synchronizes all active rendering overlays (paths, markers) with the current
     * state of {@link #renderedTrees} and any pending annotation changes.
     */
    public abstract void syncOverlays();

    /**
     * Sets whether paths are rendered as frusta (tubes) or simple centerlines,
     * and triggers an overlay cache invalidation.
     *
     * @param display {@code true} to render frusta using per-node radii;
     *                {@code false} for fast centerline rendering
     */
    public abstract void setDisplayRadii(boolean display);

    /**
     * Returns the annotation overlay for this viewer.
     * The overlay renders point markers in the viewer's world coordinate space.
     * May return null if the viewer has not been opened yet.
     */
    public abstract AnnotationOverlay annotations();

    /**
     * Returns the default sphere radius (in physical units) for newly placed markers.
     * Implementations typically derive this from their rendering-options or a sensible default.
     */
    public abstract float getDefaultMarkerSize();

    /**
     * Returns the default color for newly placed markers, or null to use the viewer's
     * own fallback color.
     */
    public abstract Color getDefaultMarkerColor();

    /**
     * Returns this viewer's current timepoint (1-based, matching {@link sc.fiji.snt.Path#getFrame()}'s
     * convention), or 1 if no data is loaded / timepoint tracking is unavailable.
     */
    public abstract int getCurrentTimepoint();

    /**
     * Navigates this viewer to the specified timepoint (1-based, matching
     * {@link sc.fiji.snt.Path#getFrame()}'s convention). Does nothing if no data is loaded.
     *
     * @param timepoint the 1-based timepoint to navigate to; values &lt; 1 are coerced to 1
     */
    public abstract void setCurrentTimepoint(int timepoint);

    /**
     * Animation duration used by {@link #flyTo(BoundingBox)} itself, exposed so a caller that needs
     * to run something else only once the camera has actually settled there (e.g. a rotation that
     * must pivot on the box {@link #flyTo(BoundingBox)} just framed, not on wherever the camera was
     * beforehand - see {@code GuidedTutorial#showCurrentStep()}) knows how long to wait first
     */
    public static final long FLY_TO_DURATION_MS = 300;

    /**
     * Animates the camera to frame the given world-coordinate bounding box: an isotropic scale is
     * computed so the box's width/height fit the viewport, and the transform is translated to
     * center the box's centroid on screen. Any existing rotation is dropped.
     * <p>
     * A degenerate box (zero width/height - e.g. a single-node selection, whose origin and
     * originOpposite are the same point) cannot be "fit" (there is nothing to scale to), so this
     * recenters on the centroid at the viewer's <em>current</em> zoom level instead.
     *
     * @param box the world-coordinate bounding box to frame; a no-op if {@code null}, its corners
     *            are not real (e.g. an empty/uncomputed box), or the viewport has not yet been realized
     * @return {@code true} if the transform was computed and applied; {@code false} otherwise
     */
    public boolean flyTo(final BoundingBox box) {
        if (box == null || !box.origin().isReal() || !box.originOpposite().isReal()) return false;
        final int cw = getViewerWidth(), ch = getViewerHeight();
        if (cw <= 0 || ch <= 0) return false;
        final double physW = box.width(), physH = box.height();
        final double scale;
        if (physW > 0 && physH > 0) {
            scale = Math.min(cw / physW, ch / physH);
        } else {
            // Degenerate (point-like) box: can't compute a fit scale, so keep the current zoom
            // and just recenter. Column norm rather than a raw matrix entry so this is correct
            // even if the current transform happens to carry rotation.
            final AffineTransform3D current = getViewerTransform();
            final double currentScale = Math.sqrt(
                    current.get(0, 0) * current.get(0, 0) +
                    current.get(1, 0) * current.get(1, 0) +
                    current.get(2, 0) * current.get(2, 0));
            scale = (currentScale > 0 && Double.isFinite(currentScale)) ? currentScale : 1;
        }
        final SNTPoint centroid = box.getCentroid();
        final AffineTransform3D target = new AffineTransform3D();
        target.set(scale, 0, 0);
        target.set(scale, 1, 1);
        target.set(scale, 2, 2);
        target.set(cw / 2.0 - scale * centroid.getX(), 0, 3);
        target.set(ch / 2.0 - scale * centroid.getY(), 1, 3);
        target.set(-scale * centroid.getZ(), 2, 3);
        setViewerTransform(target, FLY_TO_DURATION_MS);
        return true;
    }

    /**
     * Animates the camera so that the given world position lands at the center of the viewport,
     * keeping the current rotation and scale, and jumps to the given timepoint if it differs
     * from the current one.
     *
     * @param x     the X coordinate (world/physical units)
     * @param y     the Y coordinate (world/physical units)
     * @param z     the Z coordinate (world/physical units)
     * @param t     the (1-based) timepoint to display
     * @param label text shown in the viewer message
     */
    public void flyTo(final double x, final double y, final double z, final int t, final String label) {
        final AffineTransform3D current = getViewerTransform();
        // screenPos = R * worldPos + t, so t_new = screenCenter - R * worldPos
        final double[] mapped = new double[3];
        current.apply(new double[] { x, y, z }, mapped);
        final double rx = mapped[0] - current.get(0, 3);
        final double ry = mapped[1] - current.get(1, 3);
        final double rz = mapped[2] - current.get(2, 3);
        final AffineTransform3D target = current.copy();
        target.set(getViewerWidth() / 2.0 - rx, 0, 3);
        target.set(getViewerHeight() / 2.0 - ry, 1, 3);
        target.set(-rz, 2, 3);
        setViewerTransform(target, 300);
        if (getCurrentTimepoint() != t) setCurrentTimepoint(t);
        showViewerMessage(String.format("Flying to %s", label));
    }

    private PathPlayer pathPlayer;
    private PathPlayer.AbortListener pathPlayerAbort;

    /**
     * Sets the viewer transform at once (no animation). Used by {@link PathPlayer}, which updates the transform at
     * every tick. The default implementation relies on a minimal-duration animation.
     *
     * @param target the transform to be applied
     */
    protected void setViewerTransformImmediate(final AffineTransform3D target) {
        setViewerTransform(target, 1);
    }

    /**
     * Plays a walkthrough of the specified paths: the view is centered on a point traveling along each path at constant
     * speed (translation only: the current rotation is preserved). Playback is non-blocking, and can be aborted by
     * clicking on the display or by calling {@link #stopPlayback()}. Since the distance covered per tick does not
     * depend on rendering speed, playbacks are reproducible, and the elapsed time reported by
     * {@link PathPlayer#getSummary()} reflects how well the viewer keeps up.
     *
     * @param paths the paths to be played, in order
     * @param speed the travel speed, in world units per second (&lt;= 0 for the default of 50)
     * @param fov   the width of the field of view, in world units, or &lt;= 0 to keep the current zoom
     * @return the player, or null if the viewer is not ready. Use it to register callbacks or retrieve the summary
     */
    public PathPlayer playPaths(final Collection<Path> paths, final double speed, final double fov) {
        if (paths == null || paths.isEmpty() || isDisposed() || getViewerWidth() <= 0) return null;
        stopPlayback();
        final PathPlayer player = new PathPlayer(this, paths, speed, fov);
        if (pathPlayerAbort == null) {
            pathPlayerAbort = new PathPlayer.AbortListener();
            addMouseListenerToDisplay(pathPlayerAbort);
        }
        pathPlayerAbort.current = player;
        pathPlayer = player;
        return player.play();
    }

    /** Stops the playback started by {@link #playPaths(Collection, double, double)}, if any */
    public void stopPlayback() {
        final PathPlayer p = pathPlayer;
        pathPlayer = null;
        if (pathPlayerAbort != null) pathPlayerAbort.current = null;
        if (p != null && p.isPlaying()) p.stop();
    }

    /**
     * Prompts for an XYZ location (physical units), pre-filled with the clipboard contents if
     * these look like coordinates, and flies to it at the current timepoint.
     */
    public void promptGoTo() {
        final String clipText = GuiUtils.Text.getClipboard();
        final String pos = getGuiUtils().getString(
                "Location XYZ coordinates, in physical units (comma/space separated): ",
                "Go To Location...",
                (GuiUtils.Text.containsNumber(clipText) && GuiUtils.Text.containsSeparator(clipText))
                        ? clipText.trim() : null);
        if (pos == null) return;
        try {
            final PointInImage pim = SNTPoint.fromString(pos);
            flyTo(pim.x, pim.y, pim.z, getCurrentTimepoint(),
                    String.format("%.2f, %.2f, %.2f", pim.x, pim.y, pim.z));
        } catch (final Throwable ex) {
            getGuiUtils().error("Could not extract a valid location from \"" + pos + "\".");
        }
    }

    /**
     * The world-space point currently displayed at the center of this viewer, i.e. the inverse
     * of {@link #flyTo}'s centroid-to-screen-center mapping: applies the inverse viewer transform
     * to the viewport's center screen point, at the focal plane (viewer-space Z = 0).
     * <p>
     * Correct as-is for an orthogonal slicing view (the displayed slice <em>is</em> the focal
     * plane). {@link Bvv} overrides this to prefer the depth of whatever is actually visible
     * there (see {@link Bvv#findSceneCenterMaxima()}), falling back to this same focal-plane
     * result when that ray finds nothing.
     *
     * @return the world-space scene center, or {@code null} if the viewport has not yet been
     * realized
     */
    public SNTPoint getSceneCenter() {
        final int cw = getViewerWidth(), ch = getViewerHeight();
        if (cw <= 0 || ch <= 0) return null;
        final AffineTransform3D t = getViewerTransform();
        final double[] world = new double[3];
        t.applyInverse(world, new double[]{cw / 2.0, ch / 2.0, 0});
        return new PointInImage(world[0], world[1], world[2]);
    }

    /**
     * Creates and returns a new {@link sc.fiji.snt.BookmarkManager} for this viewer.
     * Called exactly once (lazily) by {@link #getMarkerManager()}.
     */
    protected abstract sc.fiji.snt.BookmarkManager createMarkerManager();

    /**
     * Writes the current global (world-space) mouse position into {@code pos}.
     * Callers must supply a pre-allocated {@link RealPoint} with at least 3 dimensions.
     *
     * @param pos 3D point to receive the world-space cursor position
     */
    public abstract void getGlobalMouseCoordinates(RealPoint pos);

    /**
     * Returns the currently active source, or null if none.
     */
    protected abstract SourceAndConverter<?> getCurrentSource();

    /**
     * Adds a mouse listener to the viewer's canvas component so that
     * click events on the display surface can be handled (e.g. for hit testing
     * annotation markers).
     *
     * @param ml the listener to add
     */
    public abstract void addMouseListenerToDisplay(java.awt.event.MouseListener ml);

    /**
     * Looks up a named action from the viewer's keybindings action map.
     * Returns null if the action is not registered or the viewer is not ready.
     *
     * @param name the action key (e.g., "align XY plane")
     */
    protected abstract Action getViewerAction(String name);

    /**
     * Keystrokes bound to BDV/BVV native commands intentionally kept out of the command palette by
     * {@link #registerNativeCommands}: per-source selection/visibility digits, continuous pan/zoom/
     * rotate stepping, timepoint stepping, and bookmark set/recall/rotation. These read as noise in
     * a command finder
     */
    protected static final KeyStroke[] NATIVE_KEYS_EXCLUDED_FROM_PALETTE = buildExcludedNativeKeys();

    private static KeyStroke[] buildExcludedNativeKeys() {
        final List<KeyStroke> keys = new ArrayList<>();
        for (int vk = KeyEvent.VK_0; vk <= KeyEvent.VK_9; vk++) {
            keys.add(KeyStroke.getKeyStroke(vk, 0));
            keys.add(KeyStroke.getKeyStroke(vk, InputEvent.SHIFT_DOWN_MASK));
        }
        for (final int vk : new int[]{KeyEvent.VK_LEFT, KeyEvent.VK_RIGHT, KeyEvent.VK_UP, KeyEvent.VK_DOWN,
                KeyEvent.VK_COMMA, KeyEvent.VK_PERIOD, KeyEvent.VK_OPEN_BRACKET, KeyEvent.VK_CLOSE_BRACKET,
                KeyEvent.VK_N, KeyEvent.VK_M, KeyEvent.VK_B, KeyEvent.VK_O}) {
            keys.add(KeyStroke.getKeyStroke(vk, 0));
        }
        keys.add(KeyStroke.getKeyStroke(KeyEvent.VK_B, InputEvent.SHIFT_DOWN_MASK));
        return keys.toArray(new KeyStroke[0]);
    }

    /**
     * Registers this viewer's native (library-level) single-shot commands -- i.e., entries of the BDV/BVV keybindings
     * {@link ActionMap}, as opposed to SNT's own overlaid commands (see {@link Actions}) -- in {@code commandFinder},
     * so they become searchable/runnable from the command palette. Meant to be called once per viewer instance, only
     * while {@link SNT#isStreamMode() Stream mode} is active
     * <p>
     * Continuous, held-key or mouse-drag behaviors (pan, rotate, zoom, scroll) are not picked up  by this scrape: they
     * live elsewhere so they are excluded by construction. {@code excludedTriggers} additionally drops named actions
     * bound to specific keys that clutter the palette.
     * </p>
     *
     * @param commandFinder    the palette to register into; a no-op if null
     * @param actionMap        the viewer's concatenated keybindings {@link ActionMap}
     * @param inputMap         the viewer's concatenated keybindings {@link InputMap}, used only to
     *                         resolve {@code excludedTriggers} to the action keys they are bound to
     * @param path             palette category shown for every registered entry, e.g. {@code List.of("Bvv Viewer")}
     * @param icon             icon applied to every registered entry via {@code Action.SMALL_ICON}; may be null
     * @param excludedNames    action-map keys to skip outright, matched case-insensitively against the raw
     *                         (un-prettified) key -- for contextual/"abort this in-progress gesture" natives
     *                         that have no single dedicated trigger key, or SNT press/release-pair overlays
     *                         (e.g., "hide annotations (hold)") that only make sense as a held key, never as
     *                         a one-shot palette command
     * @param excludedTriggers keystrokes whose bound action should be skipped (the keystroke itself
     *                         does not need to be a valid trigger for this viewer; unresolved ones are ignored)
     */
    protected void registerNativeCommands(final SNTCommandFinder commandFinder, final ActionMap actionMap,
            final InputMap inputMap, final List<String> path, final Icon icon, final Set<String> excludedNames,
            final KeyStroke... excludedTriggers) {
        if (commandFinder == null || actionMap == null) return;
        final Set<Object> excludedKeys = new HashSet<>();
        if (inputMap != null) {
            for (final KeyStroke ks : excludedTriggers) {
                final Object actionKey = inputMap.get(ks);
                if (actionKey != null) excludedKeys.add(actionKey);
            }
        }
        final Object[] keys = actionMap.allKeys();
        if (keys == null) return;
        for (final Object key : keys) {
            if (!(key instanceof final String name) || excludedKeys.contains(key)) continue;
            if (excludedNames != null && excludedNames.contains(name.toLowerCase())) continue;
            final Action nativeAction = actionMap.get(key);
            if (nativeAction == null || !nativeAction.isEnabled()) continue;
            final String label = humanizeActionMapKey(name);
            final AbstractAction wrapper = new AbstractAction(label) {
                @Override
                public void actionPerformed(final ActionEvent e) {
                    nativeAction.actionPerformed(e);
                }
            };
            if (icon != null) wrapper.putValue(Action.SMALL_ICON, icon);
            commandFinder.registerKeywords(label, path, null, wrapper, null);
        }
    }

    /**
     * Turns a raw action-map key (e.g., "align XY plane", "snt-capture-keyframe") into a palette-friendly
     * label ("Align XY Plane", "Capture Keyframe"). Reuses {@link GuiUtils.Text#toTitleCase(String)}, but --
     * unlike that method, which upper-cases a leading "snt" word to flag SNT's own bindings among BDV/BVV's
     * defaults in the plain keyboard-shortcuts dialog -- drops the "snt" prefix entirely here: in the
     * palette, SNT's own commands are already distinguished by their {@code path} category and icon, so
     * repeating "SNT" in every label would just be noise.
     */
    private static String humanizeActionMapKey(final String rawKey) {
        return GuiUtils.Text.toTitleCase(rawKey.replaceFirst("(?i)^snt[- _]+", ""));
    }

    /**
     * Action-map keys that {@link #registerNativeCommands} should always skip, shared by every
     * BDV/BVV-family viewer: natives that only make sense mid-gesture (aborting an in-progress
     * bookmark placement or manual transform, neither of which has a dedicated trigger key of its
     * own), and SNT's own press/release-pair or modal-pick overlays -- present under the same literal
     * keys in both {@code Bvv} and {@code Bdv} -- which are meaningless as a one-shot palette command
     * (see, e.g., {@code Actions#hideAnnotationsPressAction}).
     */
    protected static final Set<String> NATIVE_NAMES_EXCLUDED_FROM_PALETTE = Set.of(
            "abort bookmark", "abort manual transformation",
            "snt-pick-sigma-point", "snt-hide-annotations-press", "snt-hide-annotations-release");

    /**
     * Wires {@code commandFinder}'s own show/toggle shortcut ({@link SNTCommandFinder#getAccelerator()})
     * into this viewer's keybindings, so it fires while the Bvv/Bdv window itself has focus. Standard
     * Swing accelerators (as installed by {@link SNTCommandFinder#attach(JDialog)}) don't reach here:
     * BDV/BVV's behavior-based trigger layer intercepts keystrokes before a component's ordinary
     * InputMap/ActionMap ever sees them (see the identical constraint noted where {@code sntIMap}/
     * {@code sntAMap} are built in {@code Bvv}/{@code Bdv}), so the shortcut has to be added to that
     * same {@code sntIMap}/{@code sntAMap} pair instead, alongside SNT's other viewer-overlay bindings.
     *
     * @param sntIMap       the viewer's own SNT-overlay {@link InputMap}, not yet installed via {@code addInputMap}
     * @param sntAMap       the matching {@link ActionMap}, not yet installed via {@code addActionMap}
     * @param commandFinder the palette whose accelerator should open/focus it; a no-op if null
     */
    protected static void registerCommandFinderAccelerator(final InputMap sntIMap, final ActionMap sntAMap,
            final SNTCommandFinder commandFinder) {
        if (commandFinder == null) return;
        final String actionKey = "snt-toggle-command-finder";
        sntIMap.put(commandFinder.getAccelerator(), actionKey);
        sntAMap.put(actionKey, commandFinder.getToggleVisibilityAction());
    }

    /** Ctrl (Cmd on macOS) + G: prompts for a location to fly to */
    protected static final KeyStroke GO_TO_KEYSTROKE = KeyStroke.getKeyStroke(KeyEvent.VK_G, menuShortcutMask());

    /**
     * Menu shortcut modifier (Cmd on macOS, Ctrl elsewhere). Safe to call from static initializers in headless
     * JVMs, where {@code Toolkit.getMenuShortcutKeyMaskEx()} throws a {@link java.awt.HeadlessException}.
     */
    private static int menuShortcutMask() {
        try {
            return java.awt.Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx();
        } catch (final java.awt.HeadlessException ignored) {
            return System.getProperty("os.name", "").toLowerCase().contains("mac")
                    ? InputEvent.META_DOWN_MASK : InputEvent.CTRL_DOWN_MASK;
        }
    }

    /** Script-ready lines of the keyframes captured with the K hotkey since the last reset */
    private final List<String> capturedKeyframes = new ArrayList<>();

    // Whether M should add a seed instead of a marker. Only relevant if seeds are listed. Asks once (the choice
    // can be changed in the Seeds tab). Canceling the prompt adds a marker this time
    private boolean shouldAddSeed() {
        if (snt == null || snt.getSeedOverlay() == null || snt.getSeedOverlay().isEmpty()) return false;
        MarkMode mode = getMarkMode(snt);
        if (mode == MarkMode.ASK) {
            final Boolean seeds = getGuiUtils().getConfirmation2(
                    "<HTML>Seeds are listed. What should the <b>M</b> key add?<br>"
                            + "(This can be changed later from the <b>+</b> menu of the Seeds tab.)",
                    "Add Seeds or Markers?", "Seeds", "Bookmark Markers");
            if (seeds == null) return false;
            mode = seeds ? MarkMode.SEEDS : MarkMode.MARKERS;
            setMarkMode(snt, mode);
        }
        return mode == MarkMode.SEEDS;
    }

    // Adds a seed at the cursor. Type and radius are those of the last seed listed (the radius of the most recent
    // seed of that type, if the last has none). Confidence is 1 (user-placed), and the source is "manual"
    private void addSeedAtCursor() {
        final double[] p = resolveCursorWorldPosition();
        if (p == null) {
            showViewerMessage("Could not resolve cursor position");
            return;
        }
        final sc.fiji.snt.seed.SeedOverlay overlay = snt.getSeedOverlay();
        final int last = overlay.size() - 1;
        if (last < 0) return;
        final String lastType = overlay.get(last).type;
        final String type = (lastType == null || lastType.isEmpty()) ? "tip" : lastType;
        double radius = 0;
        for (int i = last; i >= 0; i--) { // Usually stops at once
            final sc.fiji.snt.seed.SeedPoint sp = overlay.get(i);
            if (type.equals(sp.type) && sp.radius > 0) {
                radius = sp.radius;
                break;
            }
        }
        final sc.fiji.snt.seed.SeedPoint seed = new sc.fiji.snt.seed.SeedPoint(p[0], p[1], p[2], 1d, radius,
                snt.getChannel(), snt.getFrame(), type, "manual");
        overlay.add(seed);
        synchronized (deletedSeeds) {
            deletedSeeds.push(new SeedUndo(List.of(seed), false));
            while (deletedSeeds.size() > MAX_UNDO_DELETIONS) deletedSeeds.removeLast();
        }
        showViewerMessage("Seed added (" + type + "). Undo: " + GuiUtils.ctrlKey() + "+Z");
    }

    /**
     * Registers SNT's viewer keybindings shared by Bvv and Bdv: {@code M} (marker), {@code H}
     * (hold to hide annotations), {@code L} (secondary layer), {@code P} (pick sigma point) and,
     * if a tracer is available, the tracing shortcuts (G, Shift+G, Enter, Esc, Z, Space). They must
     * go through BDV/BVV's keybindings system, since its input trigger layer shadows ordinary Swing
     * InputMaps. Same {@code sntIMap}/{@code sntAMap} constraints as
     * {@link #registerCommandFinderAccelerator}.
     *
     * @param sntIMap   the viewer's own SNT-overlay {@link InputMap}, not yet installed
     * @param sntAMap   the matching {@link ActionMap}, not yet installed
     * @param actions   the viewer's {@link Actions}
     * @param addMarker the action bound to {@code M}
     * @param tracer    the viewer's tracer, or {@code null} if tracing is unavailable
     */
    protected void registerSntKeybindings(final InputMap sntIMap, final ActionMap sntAMap,
            final Actions actions, final Action addMarker, final AbstractTracer tracer) {
        // M adds a bookmark marker or, if seeds are listed and the user chose so (asked once), a seed
        sntIMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_M, 0), "snt-add-marker");
        sntAMap.put("snt-add-marker", new AbstractAction("Add Marker/Seed") {
            @Override
            public void actionPerformed(final ActionEvent e) {
                if (shouldAddSeed()) addSeedAtCursor();
                else addMarker.actionPerformed(e);
            }
        });
        // Same shortcut as in the classic canvas
        sntIMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_A, InputEvent.SHIFT_DOWN_MASK | InputEvent.ALT_DOWN_MASK),
                "snt-sholl-nearest-node");
        sntAMap.put("snt-sholl-nearest-node", new AbstractAction("Sholl Analysis at Nearest Node") {
            @Override
            public void actionPerformed(final ActionEvent e) {
                startShollAtNearestNode(resolveCursorWorldPosition());
            }
        });
        sntIMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_H, 0, false), "snt-hide-annotations-press");
        sntIMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_H, 0, true), "snt-hide-annotations-release");
        sntAMap.put("snt-hide-annotations-press", actions.hideAnnotationsPressAction());
        sntAMap.put("snt-hide-annotations-release", actions.hideAnnotationsReleaseAction());
        sntIMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_L, 0), "snt-toggle-secondary-layer");
        sntAMap.put("snt-toggle-secondary-layer", actions.toggleSecondaryLayerTracingAction());
        sntIMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_P, 0), "snt-pick-sigma-point");
        sntAMap.put("snt-pick-sigma-point", actions.pickSigmaPointAction());
        sntIMap.put(GO_TO_KEYSTROKE, "snt-go-to-location");
        sntAMap.put("snt-go-to-location", actions.goToAction());
        sntIMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_E, InputEvent.SHIFT_DOWN_MASK), "snt-toggle-edit-mode");
        sntAMap.put("snt-toggle-edit-mode", new AbstractAction("Toggle Edit Mode") {
            @Override
            public void actionPerformed(final ActionEvent e) {
                toggleEditMode();
            }
        });
        // Backspace/Delete: deletes the last marker or seed(s) picked by clicking on it in the viewer. Speeds up the
        // curation of false positives. Seed deletions can be undone with Ctrl/Cmd+Z (markers: press M to re-add)
        final Action deleteSeeds = new AbstractAction("Delete Selected Marker/Seed(s)") {
            @Override
            public void actionPerformed(final ActionEvent e) {
                if (snt == null) return;
                if (lastPickedBookmark) {
                    final sc.fiji.snt.BookmarkManager bm = (snt.getUI() == null) ? null : snt.getUI().getBookmarkManager();
                    final int nb = (bm == null) ? 0 : bm.deleteSelected();
                    if (nb > 0) showViewerMessage(nb + ((nb == 1) ? " marker deleted" : " markers deleted"));
                    return;
                }
                if (snt.getSeedOverlay() == null) return;
                final List<sc.fiji.snt.seed.SeedPoint> selected = new ArrayList<>(snt.getSeedOverlay().getSelectedSeeds());
                final int n = snt.getSeedOverlay().removeSelected();
                if (n <= 0) return;
                synchronized (deletedSeeds) {
                    deletedSeeds.push(new SeedUndo(selected, true));
                    while (deletedSeeds.size() > MAX_UNDO_DELETIONS) deletedSeeds.removeLast();
                }
                showViewerMessage(n + ((n == 1) ? " seed deleted" : " seeds deleted") + " (undo: "
                        + GuiUtils.ctrlKey() + "+Z)");
            }
        };
        sntIMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_BACK_SPACE, 0), "snt-delete-selected-seeds");
        sntIMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0), "snt-delete-selected-seeds");
        sntAMap.put("snt-delete-selected-seeds", deleteSeeds);
        sntIMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_Z, java.awt.Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx()),
                "snt-undo-seed-deletion");
        sntAMap.put("snt-undo-seed-deletion", new AbstractAction("Undo Seed Edit") {
            @Override
            public void actionPerformed(final ActionEvent e) {
                if (snt == null || snt.getSeedOverlay() == null) return;
                final SeedUndo last;
                synchronized (deletedSeeds) {
                    last = deletedSeeds.isEmpty() ? null : deletedSeeds.pop();
                }
                if (last == null) {
                    showViewerMessage("Nothing to undo");
                    return;
                }
                final int n = last.seeds().size();
                if (last.deleted()) {
                    snt.getSeedOverlay().addAll(last.seeds());
                    snt.getSeedOverlay().setSelectedSeeds(last.seeds());
                    showViewerMessage(n + ((n == 1) ? " seed restored" : " seeds restored"));
                } else {
                    snt.getSeedOverlay().removeAll(last.seeds());
                    showViewerMessage(n + ((n == 1) ? " added seed removed" : " added seeds removed"));
                }
            }
        });
        if (tracer == null) return;
        // Grab Nearest Path/Add Nearest Path to Selection: mirrors InteractiveTracerCanvas's
        // G/Shift+G shortcuts on the classic canvas (see AbstractTracer#getSelectNearestPathAction).
        // NB: this intentionally shadows BDV/BVV's own native "toggle grouping" (plain G)
        sntIMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_G, 0), "snt-select-nearest-path");
        sntAMap.put("snt-select-nearest-path", tracer.getSelectNearestPathAction(false));
        sntIMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_G, InputEvent.SHIFT_DOWN_MASK), "snt-append-nearest-path");
        sntAMap.put("snt-append-nearest-path", tracer.getSelectNearestPathAction(true));
        sntIMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_G, InputEvent.ALT_DOWN_MASK), "snt-deselect-last-path");
        sntAMap.put("snt-deselect-last-path", tracer.getDeselectPathAction(false));
        sntIMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_G, InputEvent.SHIFT_DOWN_MASK | InputEvent.ALT_DOWN_MASK),
                "snt-select-none");
        sntAMap.put("snt-select-none", tracer.getDeselectPathAction(true));
        // Finish/discard the in-progress tracing path without a canvas click: a double click to finish is
        // itself a click, and its first (clickCount==1) event is indistinguishable from an ordinary
        // "extend path" click, so it lands a spurious node right next to the previous. Enter/Esc avoids
        // this since neither is a MouseEvent
        sntIMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "snt-finish-path");
        sntAMap.put("snt-finish-path", tracer.getFinishPathAction());
        sntIMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "snt-discard-path");
        sntAMap.put("snt-discard-path", tracer.getDiscardPathAction());
        sntIMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_Z, 0), "snt-undo-segment"); // see Tracer#undoLastSegment
        sntAMap.put("snt-undo-segment", tracer.getUndoSegmentAction());
        // Space: a quick tap flips tracing on/off permanently (like clicking No tracing/Manual/Interactive);
        // holding it past a threshold instead changes to "No tracing" for as long as it's held and snaps
        // back on release (mirrors InteractiveTracerCanvas#mousePressed hold-Space-to-pan convention). See
        // AbstractTracer#getToggleTracingHoldPressAction/ReleaseAction for the tap/hold logic (shadows BDV's own native
        // Space binding)
        sntIMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0, false), "snt-toggle-tracing-hold-press");
        sntIMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0, true), "snt-toggle-tracing-hold-release");
        sntAMap.put("snt-toggle-tracing-hold-press", tracer.getToggleTracingHoldPressAction());
        sntAMap.put("snt-toggle-tracing-hold-release", tracer.getToggleTracingHoldReleaseAction());
    }

    /**
     * Registers the keyframe hotkeys: {@code K} captures a {@link Keyframe} and appends it to a running
     * script-ready {@code kfs} block that is printed to the console and copied to the clipboard, and
     * {@code Shift+K} clears that block. Same {@code sntIMap}/{@code sntAMap} constraints as
     * {@link #registerCommandFinderAccelerator}.
     *
     * @param sntIMap the viewer's own SNT-overlay {@link InputMap}, not yet installed
     * @param sntAMap the matching {@link ActionMap}, not yet installed
     */
    protected void registerKeyframeCapture(final InputMap sntIMap, final ActionMap sntAMap) {
        sntIMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_K, 0), "snt-capture-keyframe");
        sntAMap.put("snt-capture-keyframe", new AbstractAction() {
            @Override
            public void actionPerformed(final ActionEvent e) {
                try {
                    final String line = String.format("    new Keyframe(\"%s\")\n\t.frames(60).accel(\"symmetric\"),",
                            captureKeyframe().toString(false));
                    final String block;
                    synchronized (capturedKeyframes) {
                        capturedKeyframes.add(line);
                        block = "def kfs = [\n" + String.join("\n", capturedKeyframes) + "\n]";
                        showViewerMessage("Keyframe #" + capturedKeyframes.size() + " captured (copied)");
                    }
                    System.out.println(block);
                    GuiUtils.Text.copyToClipboard(block);
                } catch (final Exception ex) {
                    SNTUtils.log("Keyframe capture failed: " + ex.getMessage());
                }
            }
        });
        sntIMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_K, InputEvent.SHIFT_DOWN_MASK), "snt-clear-keyframes");
        sntAMap.put("snt-clear-keyframes", new AbstractAction() {
            @Override
            public void actionPerformed(final ActionEvent e) {
                synchronized (capturedKeyframes) {
                    capturedKeyframes.clear();
                }
                showViewerMessage("Captured keyframes cleared");
            }
        });
    }

    /**
     * Captures the current viewer state as a {@link Keyframe}: transform, camera/slab parameters
     * (BVV only), timepoint, and visible actors.
     *
     * @return the current state as a Keyframe
     * @throws IllegalStateException if no viewer is active
     */
    public Keyframe captureKeyframe() {
        return recorder().capture();
    }

    private KeyframeRecorder recorder() {
        if (keyframeRecorder == null) keyframeRecorder = new KeyframeRecorder(this);
        return keyframeRecorder;
    }

    /**
     * Gets the time without new render passes after which a recorded frame is considered fully refined.
     *
     * @return the settle time in milliseconds
     * @see #setRenderSettleTime(long)
     */
    public long getRenderSettleTime() {
        return recorder().getSettleMillis();
    }

    /**
     * Sets the time without new render passes after which a recorded frame is considered fully refined and is captured
     * by {@link #renderFrames(List, String)}. The viewer renders progressively (coarse first): values that are too
     * small may yield low-resolution frames, while large values slow down recording. Default is 250 ms.
     *
     * @param millis the settle time in milliseconds (non-negative)
     */
    public void setRenderSettleTime(final long millis) {
        recorder().setSettleMillis(millis);
    }

    /**
     * Plays back an animation between keyframes in the viewer without saving frames. The frame count
     * of each transition is read from {@link Keyframe#frames} on the destination keyframe.
     *
     * @param keyframes ordered list of keyframes (at least 2)
     * @see #renderFrames(List, String)
     */
    public void playback(final List<Keyframe> keyframes) {
        renderFrames(keyframes, null);
    }

    /**
     * Plays back keyframes {@code from} to {@code to} (both inclusive, 0-based).
     *
     * @param keyframes ordered list of all keyframes
     * @param from      start index
     * @param to        end index
     * @see #playback(List)
     */
    public void playback(final List<Keyframe> keyframes, final int from, final int to) {
        renderFrames(keyframes.subList(from, to + 1), null);
    }

    /**
     * Renders an animation between keyframes, saving each frame as a PNG. The transform is
     * interpolated using {@code SimilarityTransformAnimator} and the timepoint linearly (if specified
     * in both keyframes); visibility and slab bounds snap at keyframe boundaries. The first keyframe's
     * {@link Keyframe#frames} is ignored. Must be called from a non-EDT thread: blocks until done.
     *
     * @param keyframes ordered list of keyframes (at least 2)
     * @param outputDir directory for the PNGs (created if needed); if {@code null}, frames are played
     *                  back live without saving
     * @throws IllegalArgumentException if arguments are inconsistent
     * @throws IllegalStateException    if no viewer is active
     */
    public void renderFrames(final List<Keyframe> keyframes, final String outputDir) {
        recorder().render(keyframes, outputDir);
    }

    /** Returns the viewer's state (sources, groups, timepoint) or {@code null} if not yet live */
    protected abstract bdv.viewer.SynchronizedViewerState getViewerState();

    /**
     * Loads viewer settings (display ranges, colors, etc.) from an XML file.
     *
     * @param path the path of the settings file
     * @throws Exception if the settings could not be loaded
     */
    protected abstract void loadViewerSettings(String path) throws Exception;

    /**
     * Saves viewer settings (display ranges, colors, etc.) to an XML file.
     *
     * @param path the path of the settings file
     * @throws Exception if the settings could not be saved
     */
    protected abstract void saveViewerSettings(String path) throws Exception;

    /** Preference key: whether to restore saved settings when a dataset is opened (ask/always/never) */
    private static final String PREF_AUTOLOAD_SETTINGS = "viewer.settings.autoload";
    private String settingsTitle;
    private String settingsId;
    private File promptedSettingsFile;
    private int restoredSettingsCount = -1;

    /** Tag identifying the viewer type in the names of settings files (e.g., "bdv" or "bvv") */
    protected abstract String getSettingsTag();

    /** The directory for viewer settings: a subfolder of SNT's workspace. Null if unavailable */
    private File getSettingsDir() {
        return (snt == null) ? null : new File(snt.getPrefs().getWorkspaceDir(), "viewer-settings");
    }

    /**
     * The settings file proposed when saving: it is named after the dataset and stored in the
     * workspace if it exists. Null if not available (e.g., standalone viewer)
     */
    private File getSuggestedSettingsFile() {
        final File dir = getSettingsDir();
        final var names = ViewerSettingsUtils.idToName(getViewerState(), getConverterSetups());
        if (dir == null || names.isEmpty() || !dir.getParentFile().isDirectory()) return null;
        dir.mkdirs();
        final String title = (settingsTitle != null) ? settingsTitle : names.values().iterator().next();
        final String id = (settingsId != null) ? settingsId : title;
        return new File(dir, ViewerSettingsUtils.settingsFileName(title, id, names.size(), getSettingsTag()));
    }

    /** Suffix of settings files saved next to their source, e.g., "bvv-display-settings.xml" */
    private String sidecarSuffix() {
        return getSettingsTag() + "-display-settings.xml";
    }

    /**
     * The settings file proposed when saving/loading: named after the source dataset, e.g.,
     * "stack.ims" -> "stack.ims_bvv-display-settings.xml", and stored next to it. If more than one
     * source is known, the first is used. If the source is unknown or remote, falls back to
     * {@link #getSuggestedSettingsFile()} or to a generic name in the default directory.
     */
    private File getProposedSettingsFile() {
        final File sidecar = getSidecarSettingsFile();
        if (sidecar != null && (sidecar.isFile() || sidecar.getParentFile().canWrite())) return sidecar;
        final File suggested = getSuggestedSettingsFile();
        return (suggested != null) ? suggested : new File(getDefaultDir(), sidecarSuffix());
    }

    /** The (possibly non-existent) settings file next to the primary source. Null if not applicable */
    private File getSidecarSettingsFile() {
        return ViewerSettingsUtils.sidecarFile(getPrimarySourcePath(), getSettingsTag());
    }

    /** Loads a display settings file, reporting the outcome in the viewer */
    private void loadSettingsFile(final File f) {
        try {
            loadViewerSettings(f.getAbsolutePath());
            showViewerMessage(String.format("%s loaded", f.getName()));
            setDefaultDir(f);
        } catch (final Exception ex) {
            getGuiUtils().error(ex.getMessage());
        }
    }

    /**
     * Allows files to be imported by dropping them onto a component (e.g., the viewer's card panel):
     * reconstructions (SWC, TRACES, etc.) as in {@link #add(File[])}, display settings files as in
     * {@link #loadViewerSettings(String)}, CSV files into the {@link #getMarkerManager() marker
     * manager}, and datasets (IMS, BDV XML, N5 and OME-Zarr) as additional sources, after confirmation. Children added to the component later are covered as they do not define drop targets
     */
    protected void installFileDrop(final bdv.ui.CardPanel c) {
        if (c == null || c.getComponent() == null) return;
        // Dropped items are classified in the background, within a fixed time budget (see FileInspector), so
        // that folders may be huge, or on slow or stalled drives
        new FileDrop(c.getComponent(), files -> FileInspector.shared().inspect(files, this::routeDrop));
    }

    // Runs on the EDT. Classification is by name (and sentinel files), so only what is left (XML files, folder
    // contents, Imaris sidecars) needs to be read, and that is done in the background
    private void routeDrop(final FileInspector.Result result) {
        final List<File> csvs = new ArrayList<>();
        final List<File> datasets = new ArrayList<>();
        final List<File> toScan = new ArrayList<>(); // reconstruction files, archives, and folders
        final List<File> xmls = new ArrayList<>(); // display settings or Neurolucida
        final List<String> unreachable = new ArrayList<>();
        for (final FileInspector.Item item : result.items()) {
            final File f = item.file();
            switch (item.kind()) {
                case CSV -> csvs.add(f);
                case IMS, BDV_XML, ZARR_DIR, N5_DIR -> datasets.add(f);
                case XML -> xmls.add(f);
                case TRACES, SWC, JSON, NDF, RECONSTRUCTION_ZIP, DIRECTORY -> toScan.add(f);
                case UNREACHABLE, MISSING -> unreachable.add(f.getName());
                default -> { /* not supported by viewers */ }
            }
        }
        if (!unreachable.isEmpty()) {
            getGuiUtils().error(GuiUtils.Text.htmlLines(GuiUtils.Text.summarize(unreachable)
                    + " could not be accessed in time. Is the drive or network share available?"));
        }
        final List<File> recs = new ArrayList<>();
        final File[] settings = { null };
        final boolean[] needsSidecar = { false }; // an .ims file without a BDV XML next to it
        new SwingWorker<Void, Void>() {

            @Override
            protected Void doInBackground() {
                try {
                    for (final File f : xmls) {
                        if (!ViewerSettingsUtils.isDisplaySettingsFile(f)) toScan.add(f);
                        else if (settings[0] == null) settings[0] = f;
                    }
                    for (final File f : datasets) {
                        if (IOUtils.getType(f) == IOUtils.FileType.IMS) {
                            final String p = f.getAbsolutePath();
                            needsSidecar[0] |= !new File(p.substring(0, p.length() - 4) + ".xml").exists();
                        }
                    }
                    if (!toScan.isEmpty()) recs.addAll(IOUtils.listReconstructionSources(toScan.toArray(File[]::new)));
                } catch (final RuntimeException ex) {
                    SNTUtils.error("Could not process dropped item(s)", ex);
                }
                return null;
            }

            @Override
            protected void done() {
                final File sf = settings[0];
                if (sf != null) loadSettingsFile(sf);
                // marker manager is built lazily: EDT only
                csvs.forEach(f -> getMarkerManager().load(f));
                // Display settings and markers are harmless mid-path. Paths and sources are not
                if ((!recs.isEmpty() || !datasets.isEmpty()) && snt != null && snt.getUI() != null
                        && snt.getUI().isBusy()) {
                    getGuiUtils().error("Please finish the current operation (e.g., complete or cancel the current path, "
                            + "or pause tracing) before importing data.", "Import Not Possible");
                    return;
                }
                if (!recs.isEmpty()) {
                    add(recs.toArray(new File[0]));
                } else if (sf == null && csvs.isEmpty() && datasets.isEmpty() && unreachable.isEmpty()) {
                    getGuiUtils().error("None of the dropped item(s) could be imported.");
                }
                if (!datasets.isEmpty()) addDatasets(datasets, needsSidecar[0]);
            }
        }.execute();
    }

    /**
     * Hook for subclasses: displays a dataset resolved by {@link BigDataUtils#resolvePathToSource(String)}, in
     * addition to the ones already displayed. Called on the EDT
     *
     * @param source an {@link AbstractSpimData} or a {@link BigDataUtils.N5Sources} instance
     * @param path   the file path
     */
    protected void showDataset(final Object source, final String path) {
        throw new UnsupportedOperationException("Adding datasets is not supported by this viewer");
    }

    // Dropped datasets (IMS, BDV XML, N5 and OME-Zarr) are added to the viewer, after confirmation. Resolving
    // a dataset may be slow (or may write an XML sidecar file for IMS files): it is done in the background
    private void addDatasets(final List<File> files, final boolean needsSidecar) {
        final boolean linked = snt != null && snt.isStreamMode();
        if (linked && !getGuiUtils().showWarningOnce(snt.getPrefs(), "stream-add-sources-skipnag",
                GuiUtils.Text.htmlLines("Adding extra sources to an SNT Stream session is supported "
                        + "on a best-effort basis. The recommended strategy is to specify all paths at once, "
                        + "using the \"Big Data\" prompt."), "Stream Session")) {
            return;
        }
        final String names = GuiUtils.Text.summarize(files.stream().map(File::getName).toList());
        final List<String> lines = new ArrayList<>();
        lines.add("Add " + names + " to this viewer?");
        if (needsSidecar) lines.add("A BDV XML file will be created next to the Imaris file(s).");
        if (linked) lines.add("Its dimensions and voxel size must match those of the current dataset.");
        final String msg = GuiUtils.Text.htmlLines(lines.toArray(String[]::new));
        if (!getGuiUtils().getConfirmation(msg, "Add Dataset?", "Yes. Continue", "Cancel")) return;
        new SwingWorker<Map<File, Object>, Void>() {

            final Map<File, String> failures = new LinkedHashMap<>();

            @Override
            protected Map<File, Object> doInBackground() {
                final Map<File, Object> resolved = new LinkedHashMap<>();
                for (final File f : files) {
                    try {
                        final Object source = BigDataUtils.resolvePathToSource(f.getAbsolutePath());
                        if (source instanceof AbstractSpimData<?> || source instanceof BigDataUtils.N5Sources)
                            resolved.put(f, source);
                        else failures.put(f, "not a streamable dataset");
                    } catch (final RuntimeException ex) {
                        SNTUtils.error("Could not open " + f, ex);
                        failures.put(f, String.valueOf(ex.getMessage()));
                    }
                }
                return resolved;
            }

            @Override
            protected void done() {
                try {
                    get().forEach((f, source) -> {
                        try {
                            if (linked) {
                                final String mismatch = mismatchWithSession(source);
                                if (mismatch != null) {
                                    failures.put(f, mismatch);
                                    return;
                                }
                            }
                            showDataset(source, f.getAbsolutePath());
                        } catch (final RuntimeException ex) {
                            SNTUtils.error("Could not display " + f, ex);
                            failures.put(f, String.valueOf(ex.getMessage()));
                        }
                    });
                } catch (final InterruptedException | java.util.concurrent.ExecutionException ex) {
                    SNTUtils.error("Opening of dropped dataset(s) failed", ex);
                    failures.put(files.getFirst(), "unexpected error");
                }
                if (!failures.isEmpty()) {
                    final List<String> lines = new ArrayList<>();
                    lines.add("These dataset(s) could not be opened:");
                    failures.forEach((f, reason) -> lines.add("&bull; " + GuiUtils.Text.escapeHtml(f.getName()) + ": "
                            + GuiUtils.Text.escapeHtml(reason)));
                    getGuiUtils().error(GuiUtils.Text.htmlLines(lines.toArray(String[]::new)));
                }
            }
        }.execute();
    }

    // A SNT Stream session traces on whichever source is active (see syncChannelFromActiveSource()), but paths, calibration
    // and world origin offset were set from the initial dataset. Another dataset can only be added if it shares that
    // geometry (e.g., a companion channel). Returns null if it does, or a description of the first mismatch
    private String mismatchWithSession(final Object source) {
        final BigDataUtils.Geometry g = BigDataUtils.geometryOf(source);
        if (g == null) return "its geometry could not be determined";
        final ij.measure.Calibration cal = snt.getCalibration();
        return g.mismatch(snt.getFullImageDimensions(), new double[] { cal.pixelWidth, cal.pixelHeight, cal.pixelDepth },
                snt.getWorldOriginOffset());
    }

    /**
     * Initializes the display range of the sources. If saved settings for this dataset exist, and
     * the user agrees to restore them, they are loaded instead of computing the display range
     *
     * @param state  the viewer state
     * @param setups the converter setups
     * @param title  the dataset title (null to use the name of the first source)
     * @param id     the dataset identifier, e.g., path (null to use the title)
     * @param label  short description of the viewer/dataset, for logging
     */
    protected void initBrightnessOrRestore(final bdv.viewer.ViewerState state, final bdv.viewer.ConverterSetups setups,
            final String title, final String id, final String label) {
        try {
            if (restoreSavedSettings(state, setups, title, id)) return;
        } catch (final Exception ex) {
            SNTUtils.log("Could not restore saved settings (" + ex.getMessage() + ")");
        }
        ViewerSettingsUtils.initBrightnessSafely(state, setups, label);
    }

    private boolean restoreSavedSettings(final bdv.viewer.ViewerState state, final bdv.viewer.ConverterSetups setups,
            final String title, final String id) {
        if (java.awt.GraphicsEnvironment.isHeadless()) return false;
        final var names = ViewerSettingsUtils.idToName(state, setups);
        if (names.isEmpty()) return false;
        if (restoredSettingsCount == names.size()) return true; // do not override what was restored
        settingsTitle = (title != null) ? title : names.values().iterator().next();
        settingsId = (id != null) ? id : settingsTitle;
        // Standalone viewers (no SNT instance, e.g., loaded by BigDataLoaderCmd) have no prefs or workspace:
        // only the settings file next to the source applies
        final String pref = (snt == null) ? "never" : snt.getPrefs().get(PREF_AUTOLOAD_SETTINGS, "ask");
        if (snt != null && "never".equals(pref)) return false;
        if (restoreSidecar(names)) return true;
        if (snt == null) return false;
        final File f = new File(getSettingsDir(),
                ViewerSettingsUtils.settingsFileName(settingsTitle, settingsId, names.size(), getSettingsTag()));
        if (!f.isFile() || f.equals(promptedSettingsFile) || !ViewerSettingsUtils.isCompatible(f, names)) return false;
        promptedSettingsFile = f;
        final boolean[] restored = { false };
        runOnEdt(() -> {
            boolean load = "always".equals(pref);
            if (!load) {
                final boolean[] reply = getGuiUtils().getConfirmationAndOption(
                        "Saved display settings were found for this dataset (" + f.getName() + "). Load them?",
                        "Saved Settings Found", "Remember my choice", false, new String[] { "Load", "Skip" });
                load = reply[0];
                if (reply[1]) snt.getPrefs().set(PREF_AUTOLOAD_SETTINGS, load ? "always" : "never");
            }
            if (!load) return;
            try {
                loadViewerSettings(f.getAbsolutePath());
                restoredSettingsCount = names.size();
                restored[0] = true;
            } catch (final Exception ex) {
                SNTUtils.log("Could not load " + f.getName() + ": " + ex.getMessage());
            }
        });
        return restored[0];
    }

    /**
     * Restores the settings file stored next to the primary source, if present and compatible. Failures
     * (e.g., a corrupt file) are logged
     *
     * @return true if settings were restored
     */
    private boolean restoreSidecar(final java.util.Map<Integer, String> names) {
        final String src = getPrimarySourcePath();
        File sidecar = ViewerSettingsUtils.findSidecarFile(src, getSettingsTag());
        if (sidecar == null) // BDV and BVV share the settings format: accept the other viewer's file
            sidecar = ViewerSettingsUtils.findSidecarFile(src, "bdv".equals(getSettingsTag()) ? "bvv" : "bdv");
        if (sidecar == null || !sidecar.isFile() || !ViewerSettingsUtils.isCompatible(sidecar, names)) return false;
        final File sidecarFile = sidecar;
        final boolean[] ok = { false };
        runOnEdt(() -> {
            try {
                loadViewerSettings(sidecarFile.getAbsolutePath());
                ok[0] = true;
            } catch (final Exception | Error ex) {
                SNTUtils.log("Could not load " + sidecarFile.getName() + ": " + ex.getMessage());
            }
        });
        if (ok[0]) {
            restoredSettingsCount = names.size();
            SNTUtils.log("Restored display settings from " + sidecarFile.getName());
        }
        return ok[0];
    }

    /**
     * Restores the settings file stored next to the primary source, if any, without touching the display
     * range otherwise. For viewers that rely on their own auto-brightness (e.g., BDV)
     */
    protected void restoreSidecarSettings(final bdv.viewer.ViewerState state, final bdv.viewer.ConverterSetups setups) {
        try {
            restoreSavedSettings(state, setups, null, null);
        } catch (final Exception ex) {
            SNTUtils.log("Could not restore saved settings (" + ex.getMessage() + ")");
        }
    }

    private static void runOnEdt(final Runnable r) {
        try {
            GuiUtils.runOnEDT(r);
        } catch (final RuntimeException ex) {
            SNTUtils.log("Settings prompt failed: " + ex);
        }
    }

    /** Maps current converter setup ids to source names */
    protected java.util.Map<Integer, String> setupIdToName() {
        return ViewerSettingsUtils.idToName(getViewerState(), getConverterSetups());
    }

    /** Displays the dialog listing the viewer's keyboard shortcuts */
    protected abstract void showShortcuts(GuiUtils gui);

    /** Resolves a source by 0-based index, falling back to the active source if out of range */
    private SourceAndConverter<?> resolveSource(final int sourceIndex) {
        final var state = getViewerState();
        if (state == null) return null;
        final var sources = state.getSources();
        return (sourceIndex >= 0 && sourceIndex < sources.size()) ? sources.get(sourceIndex) : getCurrentSource();
    }

    /**
     * Returns the display range (brightness min/max) of a source in the viewer.
     *
     * @param sourceIndex 0-based index of the source (e.g., channel), or a negative value for the active source
     * @return {min, max} in raw intensity units, or {@code null} if unavailable
     * @see #getSourceData(int, int)
     */
    public double[] getDisplayRange(final int sourceIndex) {
        final var setups = getConverterSetups();
        final SourceAndConverter<?> sac = (setups == null) ? null : resolveSource(sourceIndex);
        final var cs = (sac == null) ? null : setups.getConverterSetup(sac);
        return (cs == null) ? null : new double[]{cs.getDisplayRangeMin(), cs.getDisplayRangeMax()};
    }

    /**
     * Returns the pixel data of a source in the viewer at the current timepoint.
     * Unlike {@link SNT#getLoadedData()}, which holds a single channel, this gives access to any source.
     *
     * @param sourceIndex 0-based index of the source (e.g., channel), or a negative value for the active source
     * @param level       the resolution level (0: full resolution). Clamped to the levels available
     * @return the source's data
     * @throws IllegalStateException if the viewer has no live state or the source cannot be resolved/read
     * @see #getNumResolutionLevels(int)
     * @see #getDownsamplingFactors(int, int)
     */
    public net.imglib2.RandomAccessibleInterval<?> getSourceData(final int sourceIndex, final int level) {
        final var state = getViewerState();
        if (state == null)
            throw new IllegalStateException(getClass().getSimpleName() + " has no live viewer state (open=" + isOpen() + ")");
        final SourceAndConverter<?> sac = resolveSource(sourceIndex);
        if (sac == null)
            throw new IllegalStateException("No source at index " + sourceIndex + " and no active source ("
                    + state.getSources().size() + " source(s) in viewer)");
        final int t = getCurrentTimepoint() - 1; // SNT is 1-based, BDV sources 0-based
        final var src = sac.getSpimSource();
        final var rai = src.getSource(t, clampLevel(src.getNumMipmapLevels(), level));
        if (rai == null)
            throw new IllegalStateException("Source '" + src.getName() + "' has no data at timepoint " + t);
        return rai;
    }

    /**
     * Returns the name of a source in the viewer.
     *
     * @param sourceIndex 0-based index of the source (e.g., channel), or a negative value for the active source
     * @return the source name, or {@code null} if unavailable
     */
    public String getSourceName(final int sourceIndex) {
        final SourceAndConverter<?> sac = resolveSource(sourceIndex);
        return (sac == null) ? null : sac.getSpimSource().getName();
    }

    /**
     * Returns the number of resolution levels of a source in the viewer.
     *
     * @param sourceIndex 0-based index of the source (e.g., channel), or a negative value for the active source
     * @return the number of levels (1 if the source has no pyramid or is unavailable)
     */
    public int getNumResolutionLevels(final int sourceIndex) {
        final SourceAndConverter<?> sac = resolveSource(sourceIndex);
        return (sac == null) ? 1 : Math.max(1, sac.getSpimSource().getNumMipmapLevels());
    }

    /**
     * Returns how much coarser a resolution level is than full resolution, along each axis.
     *
     * @param sourceIndex 0-based index of the source (e.g., channel), or a negative value for the active source
     * @param level       the resolution level (clamped to the levels available)
     * @return {x, y, z} downsampling factors (all 1 for level 0)
     */
    public double[] getDownsamplingFactors(final int sourceIndex, final int level) {
        final double[] factors = {1, 1, 1};
        final SourceAndConverter<?> sac = resolveSource(sourceIndex);
        if (sac == null) return factors;
        final var src = sac.getSpimSource();
        final int l = clampLevel(src.getNumMipmapLevels(), level);
        if (l == 0) return factors;
        final int t = Math.max(0, getCurrentTimepoint() - 1);
        final double[] voxel0 = BigDataUtils.transformScale(src, t, 0);
        final double[] voxelL = BigDataUtils.transformScale(src, t, l);
        for (int d = 0; d < 3; d++) {
            if (voxel0[d] > 0) factors[d] = voxelL[d] / voxel0[d];
        }
        return factors;
    }

    private static int clampLevel(final int numLevels, final int level) {
        return Math.max(0, Math.min(level, numLevels - 1));
    }

    /**
     * Adds a source to the scene, like any other source
     *
     * @param source the source
     * @param min    the lower limit of the display range
     * @param max    the upper limit of the display range
     */
    protected abstract void addSceneSource(bdv.viewer.Source<?> source, double min, double max);

    /** Returns the viewer's per-source display settings (levels, LUTs) or {@code null} if not yet live */
    protected abstract bdv.viewer.ConverterSetups getConverterSetups();

    /**
     * Returns the current {@code {dCam, nearClip, farClip}}. Defaults to BVV's defaults: viewers
     * without a perspective camera (BDV) keep this implementation.
     */
    protected double[] getCamParams() {
        return new double[] { BvvUtils.DEFAULT_D_CAM, BvvUtils.DEFAULT_NEAR_CLIP, BvvUtils.DEFAULT_FAR_CLIP };
    }

    /** Applies camera/slab parameters from a {@link Keyframe}. No-op by default */
    protected void applyCamParams(final double dCam, final double nearClip, final double farClip) {}

    /**
     * Runs {@code trigger} (which updates the viewer and requests a repaint) and blocks until the
     * resulting frame has been rendered. Must not be called on the EDT. The default implementation
     * waits a fixed interval.
     *
     * @param trigger      the action that changes the scene
     * @param settleMillis the time without new render passes after which the frame is considered
     *                     fully refined (implementations may ignore it)
     * @throws InterruptedException if interrupted while waiting
     */
    protected void awaitRender(final Runnable trigger, final long settleMillis) throws InterruptedException {
        trigger.run();
        Thread.sleep(150);
    }

    /**
     * Adds a Tree to the viewer overlay, assigning it a unique display label.
     *
     * @param tree the Tree to render; must not be null or empty
     */
    public void addTree(final Tree tree) {
        addTree(tree, true);
    }

    /**
     * Internal add with optional immediate overlay sync.
     * Subclasses may override if they need to track per-tree state beyond the shared map.
     */
    protected void addTree(final Tree tree, final boolean syncNow) {
        addTree(tree, syncNow, false);
    }

    private void addTree(final Tree tree, final boolean syncNow, final boolean overlayOnly) {
        if (tree == null || tree.isEmpty())
            throw new IllegalArgumentException("Tree cannot be null or empty");
        // See renderedTreesLock: getUniqueLabel() also reads renderedTrees, so it must be
        // inside the same lock as the put() below, or a concurrent mutation could hand out a label
        // that collides with one just added by another thread
        synchronized (renderedTreesLock) {
            final String label = getUniqueLabel(tree);
            renderedTrees.put(label, tree);
            if (overlayOnly) overlayLabels.add(label);
        }
        if (syncNow) syncOverlays();
    }

    /**
     * Script-friendly dispatcher: accepts a {@link Tree}, {@link DirectedWeightedGraph},
     * {@code File[]}, or any {@code Collection} of supported objects.
     *
     * @param o the object to add
     * @throws IllegalArgumentException if the type is not supported
     */
    public void add(final Object o) {
        add(o, true);
    }

    /**
     * Internal dispatcher with deferred sync support for batch operations.
     */
    protected void add(final Object o, final boolean syncNow) {
        switch (o) {
            case Tree t -> addTree(t, syncNow);
            case DirectedWeightedGraph g -> addTree(g.getTree(), syncNow);
            case SNTPoint p -> addPoint(p);
            case Collection<?> c -> addCollection(c, syncNow);
            case null, default -> {
                assert o != null;
                throw new IllegalArgumentException("Unsupported type: " + o.getClass().getSimpleName());
            }
        }
    }

    /**
     * Adds a marker at {@code p} via the (lazily-created) {@link #getMarkerManager()}, which
     * auto-syncs the overlay itself once a marker is added (see BookmarkManager's model listener),
     * so there is no {@code syncNow} equivalent to honor here.
     * <p>
     * Dispatched onto the EDT when necessary: unlike {@link #addTree}, first-time
     * {@link #getMarkerManager()} access lazily builds Swing components, which is unsafe off-EDT
     * (see the matching guard in {@code Bvv#attachControlPanel}).
     */
    private void addPoint(final SNTPoint p) {
        if (SwingUtilities.isEventDispatchThread()) {
            getMarkerManager().add(p.getX(), p.getY(), p.getZ());
        } else {
            SwingUtilities.invokeLater(() -> getMarkerManager().add(p.getX(), p.getY(), p.getZ()));
        }
    }

    /** Adds all elements of a collection, optionally syncing once at the end. */
    protected void addCollection(final Collection<?> collection, final boolean syncNow) {
        for (final Object o : collection)
            add(o, false);
        if (syncNow) syncOverlays();
    }

    /**
     * Loads reconstruction files (SWC, JSON, TRACES) and adds them to the viewer.
     * Trees are colored with distinct colors and the overlay is synced once at the end.
     * Subclasses may override for async loading with progress feedback (see Bvv).
     *
     * @param reconstructionFiles the files to load; null or empty is silently ignored
     */
    public void add(final File[] reconstructionFiles) {
        if (reconstructionFiles == null || reconstructionFiles.length == 0) return;
        final org.scijava.util.ColorRGB[] colors = SNTColor.getDistinctColors(reconstructionFiles.length);
        for (int i = 0; i < reconstructionFiles.length; i++) {
            try {
                final Collection<Tree> trees = Tree.listFromFile(reconstructionFiles[i].getAbsolutePath());
                if (trees == null) continue;
                final int idx = i;
                trees.forEach(t -> t.setColor(colors[idx]));
                addCollection(trees, false);
            } catch (final Exception ex) {
                SNTUtils.log("Could not load " + reconstructionFiles[i].getName() + ": " + ex.getMessage());
            }
        }
        syncOverlays();
    }

    /**
     * Removes the tree with the given label from the overlay.
     *
     * @param treeLabel the display label of the tree to remove
     * @return true if a tree with that label existed and was removed
     */
    public boolean removeTree(final String treeLabel) {
        final boolean existed;
        synchronized (renderedTreesLock) {
            existed = renderedTrees.remove(treeLabel) != null;
            overlayLabels.remove(treeLabel);
        }
        if (existed) syncOverlays();
        return existed;
    }

    /** Removes all rendered trees from the overlay. */
    public void clearAllTrees() {
        synchronized (renderedTreesLock) {
            renderedTrees.clear();
            overlayLabels.clear();
        }
        syncOverlays();
    }

    /**
     * Returns a snapshot of the currently rendered trees (insertion order). Deliberately an independent copy, not a
     * live view over {@link #renderedTrees} - see {@link #renderedTreesLock}': a live view (the previous behavior) is
     * vulnerable to a {@link java.util.ConcurrentModificationException} if another thread mutates {@link #renderedTrees}
     * while this collection is being iterated, which for a caller like {@code Bvv.OverlayRenderer#updatePaths(Collection)}
     * (iterating well after this method returns) is a real, previously-observed race during active interactive tracing.
     *
     * @return collection of rendered trees (insertion order)
     */
    public Collection<Tree> getRenderedTrees() {
        synchronized (renderedTreesLock) {
            return List.copyOf(renderedTrees.values());
        }
    }

    /**
     * Loads reconstruction files (SWC, JSON, TRACES) and renders them as overlays only: unlike {@link #add(File[])},
     * the trees are not meant to mirror the Path Manager. In SNT-tethered viewers, they survive
     * {@link #syncPathManagerList()} and cannot be picked by interactive operations (e.g., forking). Each file gets a
     * distinct color. Safe to call from any thread
     *
     * @param reconstructionFiles the files to load; null or empty is silently ignored
     * @return the number of trees overlaid
     * @see #clearOverlays()
     */
    public int addOverlays(final File[] reconstructionFiles) {
        return addOverlays(reconstructionFiles, null, null);
    }

    // See loadTrees(). The messages of files that could not be loaded are added to errors, if not null
    private int addOverlays(final File[] reconstructionFiles, final double[] swcSettings, final List<String> errors) {
        if (reconstructionFiles == null || reconstructionFiles.length == 0) return 0;
        final org.scijava.util.ColorRGB[] colors = SNTColor.getDistinctColors(reconstructionFiles.length);
        int n = 0;
        for (int i = 0; i < reconstructionFiles.length; i++) {
            try {
                final Collection<Tree> trees = loadTrees(reconstructionFiles[i], swcSettings);
                if (trees == null) continue;
                for (final Tree tree : trees) {
                    if (tree.isEmpty()) continue;
                    tree.setColor(colors[i]);
                    addTree(tree, false, true);
                    n++;
                }
            } catch (final Exception ex) {
                SNTUtils.log("Could not load " + reconstructionFiles[i].getName() + ": " + ex.getMessage());
                if (errors != null) errors.add(reconstructionFiles[i].getName() + ": " + ex.getMessage());
            }
        }
        syncOverlays();
        return n;
    }

    /**
     * Removes the trees added by {@link #addOverlays(File[])}, leaving all other trees (e.g., those of the Path
     * Manager) untouched.
     *
     * @return the number of trees removed
     */
    public int clearOverlays() {
        final int n;
        synchronized (renderedTreesLock) {
            n = overlayLabels.size();
            renderedTrees.keySet().removeAll(overlayLabels);
            overlayLabels.clear();
        }
        if (n > 0) syncOverlays();
        return n;
    }

    /**
     * Returns a snapshot of the rendered trees that can take part in interactive operations: all except the
     * overlay-only ones (see {@link #addOverlays(File[])}), whose paths are not known to the Path Manager.
     *
     * @return the trees (insertion order)
     */
    protected Collection<Tree> getInteractiveTrees() {
        synchronized (renderedTreesLock) {
            final List<Tree> trees = new ArrayList<>(renderedTrees.size());
            renderedTrees.forEach((label, tree) -> {
                if (!overlayLabels.contains(label)) trees.add(tree);
            });
            return trees;
        }
    }

    /**
     * Returns the marker manager panel, creating it lazily on first call via
     * {@link #createMarkerManager()}.
     *
     * @return the marker manager for this viewer
     */
    public sc.fiji.snt.BookmarkManager getMarkerManager() {
        if (markerManager == null)
            markerManager = createMarkerManager();
        return markerManager;
    }

    /**
     * Checks whether a {@link sc.fiji.snt.BookmarkManager} has already been created for this
     * viewer, without triggering its (lazy, non-trivial) creation as {@link #getMarkerManager()}
     * would. Useful for display/logging code that wants to report marker counts only if the
     * panel is already in use.
     */
    public boolean hasMarkerManager() {
        return markerManager != null;
    }


    /**
     * Sets the voxel calibration for the viewer.
     *
     * @param spacing voxel sizes [x, y, z]
     * @param unit    physical unit string (e.g., "um")
     */
    public void setCalibration(final double[] spacing, final String unit) {
        this.cal = spacing;
        this.calUnit = unit;
    }

    /** Returns the current voxel sizes, or null if not set. */
    public double[] getCalibration() {
        return cal;
    }

    /**
     * Returns the world-space bounding box of the primary loaded volume. The box is anchored at the
     * translation of the first source's {@code sourceTransform} (the same value
     * {@link sc.fiji.snt.SNT#getWorldOriginOffset()} is built from in Stream mode), or at (0,0,0)
     * if no source is available. Only the translation is considered: rotation/shear is ignored
     *
     * @return the volume's bounding box, or null if dimensions/calibration are not yet known
     */
    public BoundingBox getBoundingBox() {
        if (dims == null || cal == null) return null;
        final double[] o = primarySourceTranslation();
        final BoundingBox box = new BoundingBox();
        box.setOrigin(new PointInImage(o[0], o[1], o[2]));
        box.setOriginOpposite(new PointInImage(o[0] + dims[0] * cal[0], o[1] + dims[1] * cal[1],
                o[2] + dims[2] * cal[2]));
        return box;
    }

    /** Translation of the first source's sourceTransform (timepoint 0, level 0), or zeros if unavailable */
    protected double[] primarySourceTranslation() {
        final double[] t = new double[3];
        try {
            final var state = getViewerState();
            if (state == null || state.getSources().isEmpty()) return t;
            final AffineTransform3D at = new AffineTransform3D();
            state.getSources().getFirst().getSpimSource().getSourceTransform(0, 0, at);
            for (int d = 0; d < 3; d++) t[d] = at.get(d, 3);
        } catch (final Exception ignored) {
            // defensive: fall back to a zero offset
        }
        return t;
    }

    /**
     * Returns the file path/URL of the primary loaded volume, for display/logging purposes
     * (e.g., a Notes entry documenting the dataset being traced).
     * <p>
     * Only sources registered through {@link #datasetPaths} (i.e., datasets opened via
     * {@code AbstractSpimData}-based {@code show(...)} overloads, such as N5/Zarr/BDV/IMS data)
     * are tracked. There is no guaranteed order if more than one source is loaded; this simply
     * returns the first entry found.
     * </p>
     *
     * @return the source path/URL, or null if unknown/not applicable
     */
    public String getPrimarySourcePath() {
        return datasetPaths.values().stream().findFirst().orElse(null);
    }

    /**
     * Returns the distinct file paths/URLs of all datasets tracked by this viewer (see
     * {@link #getPrimarySourcePath()} for the tracking caveat)
     *
     * @return the source paths/URLs (unordered, possibly empty)
     */
    public java.util.List<String> getSourcePaths() {
        return datasetPaths.values().stream().distinct().toList();
    }

    /**
     * Gets the source file path/URL of a dataset shown in this viewer.
     *
     * @param dataset an {@link AbstractSpimData} or {@link BigDataUtils.N5Sources} instance shown in this viewer
     * @return the path/URL, or an empty string if unknown
     */
    String getDatasetPath(final Object dataset) {
        String filePath = datasetPaths.getOrDefault(dataset, "");
        if (filePath.isEmpty() && dataset instanceof AbstractSpimData<?> spimData) {
            try {
                if (spimData.getBasePathURI() != null) {
                    filePath = new File(spimData.getBasePathURI()).getAbsolutePath();
                }
            } catch (final Exception ignored) {}
        }
        return filePath;
    }

    /** Records the source path/URL of a dataset (ignored if the path is null or blank) */
    void registerDatasetPath(final Object dataset, final String path) {
        if (dataset != null && path != null && !path.isBlank()) datasetPaths.put(dataset, path);
    }

    /**
     * Derives the best available physical unit string.
     * Subclasses may override to add viewer-specific fallbacks
     * (e.g., reading units from source VoxelDimensions).
     */
    public String getPhysicalUnit() {
        if (calUnit != null && !calUnit.isBlank() && !"pixel".equalsIgnoreCase(calUnit))
            return calUnit;
        if (snt != null) {
            final String u = snt.getSpacingUnits();
            if (u != null && !u.isBlank() && !"pixel".equalsIgnoreCase(u))
                return sc.fiji.snt.util.BoundingBox.sanitizedUnit(u);
        }
        return "px";
    }

    /**
     * Returns a display label for the tree that is unique within {@link #renderedTrees}.
     * Derived from the tree's own label, appending "(2)", "(3)" etc. as needed.
     */
    protected String getUniqueLabel(final Tree tree) {
        String base = tree.getLabel();
        if (base == null || base.isBlank()) base = "Tree";
        if (!renderedTrees.containsKey(base)) return base;
        int n = 2;
        while (renderedTrees.containsKey(base + " (" + n + ")")) n++;
        return base + " (" + n + ")";
    }

    /** Returns true if path/tree overlay rendering is currently enabled. */
    protected abstract boolean isPathRenderingEnabled();

    /** Enables or disables path/tree overlay rendering. */
    protected abstract void setPathRenderingEnabled(boolean enabled);

    /**
     * Applies a world-space offset to all rendered path annotations.
     *
     * @param offsetX x offset in calibrated units
     * @param offsetY y offset in calibrated units
     * @param offsetZ z offset in calibrated units
     */
    public abstract void setPathOverlayOffset(double offsetX, double offsetY, double offsetZ);

    /** Returns the rendering options shared across this viewer's overlays. */
    public PathRenderingOptions getRenderingOptions() { return renderingOptions; }

    /**
     * Builds the "Options" button (Import Reconstructions.../Remove All Annotations...) shared by
     * Bvv/Bdv's own SNT Annotations toolbar.
     */
    protected JButton optionsButton(final Actions actions) {
        final JPopupMenu menu = new JPopupMenu();
        menu.add(new JMenuItem(actions.importAction()));
        menu.addSeparator();
        menu.add(new JMenuItem(actions.clearAllPathsAction()));
        return GuiUtils.Buttons.OptionsButton(IconFactory.GLYPH.TOOL, 1f, menu);
    }

    /**
     * Builds the "Auto Brightness/Contrast" options button (Current Source.../Active Source(s).../All
     * Sources...) for the scene-control toolbar. See {@link #applyAutoBrightness(BrightnessScope)}.
     */
    protected JButton autoBrightnessButton(final Actions actions) {
        final JPopupMenu menu = new JPopupMenu();
        menu.add(new JMenuItem(actions.autoBrightnessCurrentAction()));
        menu.add(new JMenuItem(actions.autoBrightnessActiveAction()));
        menu.addSeparator();
        menu.add(new JMenuItem(actions.autoBrightnessAllAction()));
        final JButton button = GuiUtils.Buttons.OptionsButton(IconFactory.GLYPH.ADJUST, 1f, menu);
        button.setToolTipText("<html>Recompute brightness/contrast from data percentiles.<br>Useful to retry "
                + "after loading large/remote datasets,<br>where the automatic estimate is bounded by a timeout<br>"
                + "and may fall back to a default range.</html>");
        return button;
    }

    /**
     * Builds the second row shown below the SNT Annotations toolbar whenever this viewer has an
     * active {@link AbstractTracer} (undo/cancel controls, secondary-layer toggle, progress bar).
     * Shared by Bvv/Bdv, which both keep the returned components (see {@link #tracingStatusBar},
     * {@link #tracingCancelButton}, {@link #tracingUndoButton}, {@link #secondaryLayerIndicator})
     * in sync from their own {@link AbstractTracer} subclass.
     */
    protected JComponent tracingStatusRow(final Actions actions, final AbstractTracer tracer) {
        assert tracer != null;
        tracingStatusBar = new JProgressBar();
        tracingStatusBar.setStringPainted(true);
        tracingStatusBar.setString("");
        tracingCancelButton = GuiUtils.Buttons.toolbarButton(IconFactory.GLYPH.CIRCLE_XMARK, IconFactory.defaultColor(), 1f);
        tracingCancelButton.setToolTipText("<HTML>Interactive tracing:<br>Cancel the current search");
        tracingCancelButton.setEnabled(false);
        tracingCancelButton.addActionListener(e -> tracer.cancelCurrentSearch());
        tracingUndoButton = new JButton(tracer.getUndoSegmentAction());
        tracingUndoButton.setText(null);
        IconFactory.assignIcon(tracingUndoButton, IconFactory.GLYPH.UNDO, (Color) null, .9f);
        tracingUndoButton.setToolTipText("<HTML>Tracing: Undo last segment (or press Z)");
        tracer.updateUndoButtonState();
        secondaryLayerIndicator = new JToggleButton();
        secondaryLayerIndicator.setEnabled(snt != null);
        secondaryLayerIndicator.setSelected(snt != null && snt.isTracingOnSecondaryImageActive());
        IconFactory.assignIcon(secondaryLayerIndicator, IconFactory.GLYPH.LAYERS, IconFactory.GLYPH.LAYERS);
        secondaryLayerIndicator.setToolTipText("Toggle tracing on secondary layer (or press 'L')");
        secondaryLayerIndicator.addActionListener(actions.toggleSecondaryLayerTracingAction());
        final JToolBar row = new JToolBar();
        row.setFloatable(false);
        row.add(tracingUndoButton);
        row.addSeparator();
        row.add(secondaryLayerIndicator);
        row.addSeparator();
        row.add(tracingStatusBar);
        row.add(tracingCancelButton);
        updateSecondaryLayerIndicator();
        return row;
    }

    protected class Actions {
        // State for hide-annotations (H key) press/release tracking
        float lastClippingDistance = 100f;
        private boolean hideActive;
        private boolean pathsWereVisible;
        private boolean annotationsWereVisible;

        Action loadSettingsAction() {
            return new AbstractAction("Load Display Settings...", IconFactory.menuIcon(IconFactory.GLYPH.IMPORT)) {
                @Override
                public void actionPerformed(final ActionEvent e) {
                    final File proposed = getProposedSettingsFile();
                    final File f = getGuiUtils().getFile(proposed.isFile() ? proposed
                            : new File(proposed.getParentFile(), ".xml"), "xml");
                    if (SNTUtils.fileAvailable(f)) loadSettingsFile(f);
                }
            };
        }

        Action saveSettingsAction() {
            return new AbstractAction("Save Display Settings...", IconFactory.menuIcon(IconFactory.GLYPH.EXPORT)) {
                @Override
                public void actionPerformed(final ActionEvent e) {
                    final File f = getGuiUtils().getSaveFile("Save Display Settings...", getProposedSettingsFile(), "xml");
                    if (f != null) {
                        try {
                            saveViewerSettings(f.getAbsolutePath());
                            showViewerMessage(String.format("%s saved", f.getName()));
                            setDefaultDir(f);
                        } catch (final Exception ex) {
                            getGuiUtils().error(ex.getMessage());
                        }
                    }
                }
            };
        }

        Action goToAction() {
            final Action a = new AbstractAction("Go to Location...", IconFactory.menuIcon('\ue4be', true)) {
                @Override
                public void actionPerformed(final ActionEvent e) {
                    promptGoTo();
                }
            };
            a.putValue(Action.ACCELERATOR_KEY, GO_TO_KEYSTROKE);
            return a;
        }

        Action materializeRegionAction() {
            return new AbstractAction("Materialize Region...", IconFactory.menuIcon(IconFactory.GLYPH.CROP)) {
                @Override
                public void actionPerformed(final ActionEvent e) {
                    materializeRegion();
                }
            };
        }

        /** Adds the active image to the scene as a source, see {@link #imageAsSource()} */
        Action imageAsSourceAction() {
            return new AbstractAction("Fiji's Active Image as Source...", IconFactory.menuIcon(IconFactory.GLYPH.IMAGE)) {
                @Override
                public void actionPerformed(final ActionEvent e) {
                    imageAsSource();
                }
            };
        }

        /** Extracts the region of an open image at another level, see {@link #extractMatchingRegion()} */
        Action extractMatchingAction() {
            return new AbstractAction("Matching Region of Fiji's Active Image...",
                    IconFactory.menuIcon(IconFactory.GLYPH.IMAGE)) {
                @Override
                public void actionPerformed(final ActionEvent e) {
                    extractMatchingRegion();
                }
            };
        }

        /** Maps ROIs between resolution levels, see {@link #scaleRois()} */
        Action scaleRoisAction() {
            return new AbstractAction("Scale Existing ROIs...", IconFactory.menuIcon('\uf5ee', true)) {
                @Override
                public void actionPerformed(final ActionEvent e) {
                    scaleRois();
                }
            };
        }

        /** Maps an image between resolution levels, see {@link #scaleImage()} */
        Action scaleImageAction() {
            return new AbstractAction("Scale Fiji's Active Image...", IconFactory.menuIcon(IconFactory.GLYPH.IMAGE)) {
                @Override
                public void actionPerformed(final ActionEvent e) {
                    scaleImage();
                }
            };
        }

        /** Renders reconstruction files as overlays only, see {@link #addOverlays(File[])} */
        Action overlayAction() {
            return new AbstractAction("Unscaled SWC(s)...", IconFactory.menuIcon(IconFactory.GLYPH.IMPORT)) {
                @Override
                public void actionPerformed(final ActionEvent e) {
                    final File[] files = getGuiUtils().getReconstructionFiles(getDefaultDir());
                    if (files == null || files.length == 0) return;
                    setDefaultDir(files[0]);
                    overlayReconstructions(files);
                }
            };
        }

        /** Adds markers from a CSV file to the markers table, see {@link #importMarkers()} */
        Action importMarkersAction() {
            return new AbstractAction("Unscaled Markers (CSV)...", IconFactory.menuIcon(IconFactory.GLYPH.MAP_PIN)) {
                @Override
                public void actionPerformed(final ActionEvent e) {
                    importMarkers();
                }
            };
        }

        Action clearOverlaysAction() {
            return new AbstractAction("Remove Displayed Reconstructions", IconFactory.menuIcon(IconFactory.GLYPH.TRASH)) {
                @Override
                public void actionPerformed(final ActionEvent e) {
                    final int n = clearOverlays();
                    showViewerMessage((n > 0) ? n + " reconstruction(s) removed" : "No displayed reconstructions to remove");
                }
            };
        }

        Action showHelpAction() {
            return new AbstractAction("Shortcuts...", IconFactory.menuIcon('\uf11c', true)) {
                @Override
                public void actionPerformed(final ActionEvent e) {
                    showShortcuts(getGuiUtils());
                }
            };
        }

        /** Opens the keyframe recording recipe in the Script Editor */
        Action showMovieHelpAction() {
            return new AbstractAction("Scripted Movies...", IconFactory.menuIcon('\uf008', true)) {
                @Override
                public void actionPerformed(final ActionEvent e) {
                    try {
                        ScriptInstaller.newRecipe("BigViewerRecording.groovy", null, null);
                    } catch (final java.io.IOException ex) {
                        GuiUtils.errorPrompt("Script could not be loaded: " + ex.getMessage());
                    }
                }
            };
        }

        /**
         * Creates an {@link Action} that calls {@code onToggle} with the toggle button's
         * selected state whenever triggered. Useful for wiring toolbar toggle buttons to
         * viewer overlay state (scale bar, text overlay, etc.).
         *
         * @param name         action name (used for accessibility)
         * @param initialState initial selected state (returned when source is not a button)
         * @param onToggle     consumer called with the new boolean state on each action event
         * @return the constructed action
         */
        protected static Action overlayToggleAction(final String name, final boolean initialState,
                                                    final java.util.function.Consumer<Boolean> onToggle) {
            return new AbstractAction(name) {
                @Override
                public void actionPerformed(final ActionEvent e) {
                    final boolean selected = (e.getSource() instanceof AbstractButton btn)
                            ? btn.isSelected() : !initialState;
                    onToggle.accept(selected);
                }
            };
        }

        /**
         * Creates an action that fits the view to the bounding box of the currently
         * selected source, with a short animation.
         */
        Action fitToCurrentSourceAction() {
            return new AbstractAction("Fit Source", IconFactory.menuIcon(IconFactory.GLYPH.EXPAND)) {
                @Override
                public void actionPerformed(final ActionEvent e) {
                    final SourceAndConverter<?> src = getCurrentSource();
                    if (src == null) {
                        showViewerMessage("No source selected");
                        return;
                    }
                    final AffineTransform3D srcToWorld = new AffineTransform3D();
                    src.getSpimSource().getSourceTransform(0, 0, srcToWorld);
                    final net.imglib2.RandomAccessibleInterval<?> rai = src.getSpimSource().getSource(0, 0);
                    if (rai == null) return;
                    final long[] min = new long[3], max = new long[3];
                    for (int d = 0; d < 3; d++) {
                        min[d] = rai.min(d);
                        max[d] = rai.max(d);
                    }
                    double minX = Double.MAX_VALUE, maxX = -Double.MAX_VALUE;
                    double minY = Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
                    double minZ = Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
                    final double[] corner = new double[3], world = new double[3];
                    for (int i = 0; i < 8; i++) {
                        corner[0] = (i & 1) == 0 ? min[0] : max[0];
                        corner[1] = (i & 2) == 0 ? min[1] : max[1];
                        corner[2] = (i & 4) == 0 ? min[2] : max[2];
                        srcToWorld.apply(corner, world);
                        minX = Math.min(minX, world[0]);
                        maxX = Math.max(maxX, world[0]);
                        minY = Math.min(minY, world[1]);
                        maxY = Math.max(maxY, world[1]);
                        minZ = Math.min(minZ, world[2]);
                        maxZ = Math.max(maxZ, world[2]);
                    }
                    final BoundingBox box = new BoundingBox();
                    box.setOrigin(new PointInImage(minX, minY, minZ));
                    box.setOriginOpposite(new PointInImage(maxX, maxY, maxZ));
                    flyTo(box); // silently no-ops if the viewport isn't realized yet or the box is degenerate
                    showViewerMessage("View fitted to source");
                }
            };
        }

        /**
         * Shared worker for the {@code autoBrightness*Action()}s below: recomputes the display range on a
         * background thread so the EDT is never blocked - see {@link #applyAutoBrightness(BrightnessScope)}.
         */
        private void runAutoBrightness(final BrightnessScope scope) {
            showViewerMessage("Computing display range...");
            final Thread worker = new Thread(() -> {
                applyAutoBrightness(scope);
                SwingUtilities.invokeLater(() -> {
                    showViewerMessage("Display range updated");
                    repaint();
                });
            }, "SNT-Auto-Brightness");
            worker.setDaemon(true);
            worker.start();
        }

        /** Recomputes brightness/contrast for the current (selected) source only. */
        Action autoBrightnessCurrentAction() {
            return new AbstractAction("Current Source", IconFactory.menuIcon('\uf058', true)) {
                @Override
                public void actionPerformed(final ActionEvent e) { runAutoBrightness(BrightnessScope.CURRENT); }
            };
        }

        /** Recomputes brightness/contrast for every currently active source. */
        Action autoBrightnessActiveAction() {
            return new AbstractAction("Active Source(s)", IconFactory.menuIcon('\uf14a', true)) {
                @Override
                public void actionPerformed(final ActionEvent e) { runAutoBrightness(BrightnessScope.ACTIVE); }
            };
        }

        /** Recomputes brightness/contrast for every source in the scene. */
        Action autoBrightnessAllAction() {
            return new AbstractAction("All Sources", IconFactory.menuIcon(IconFactory.GLYPH.CHECK_DOUBLE)) {
                @Override
                public void actionPerformed(final ActionEvent e) { runAutoBrightness(BrightnessScope.ALL); }
            };
        }

        Action syncPathManagerAction() {
            return new AbstractAction("Sync Path Manager Changes", IconFactory.menuIcon(IconFactory.GLYPH.SYNC)) {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    showViewerMessage((syncPathManagerList()) ? "Path Manager synced" : "No paths to sync");
                }
            };
        }

        Action clearAllPathsAction() {
            return new AbstractAction("Remove All Annotations...", IconFactory.menuIcon(IconFactory.GLYPH.TRASH)) {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    final String message = (snt != null && snt.isTreeIsolationActive())
                            ? "Remove all reconstructions, including structures currently hidden by the "
                                    + "isolation filter? (undoable action)"
                            : "Remove all reconstructions? (undoable action)";
                    if (getGuiUtils().getConfirmation(message, "Remove All Annotations?")) {
                        clearAllTrees();
                        showViewerMessage("Annotations cleared");
                    }
                }
            };
        }

        Action showMarkerManagerAction() {
            return new AbstractAction("Marker Manager", IconFactory.menuIcon(IconFactory.GLYPH.MARKER)) {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    // The SNTUI-tab-vs-floating-dialog redirect lives in BookmarkManager#toggleViewerPanel()
                    // itself, so it also applies to direct/scripted calls, not just this menu action
                    getMarkerManager().toggleViewerPanel();
                }
            };
        }

        Action importAction() {
            return new AbstractAction("Import Reconstructions...", IconFactory.menuIcon(IconFactory.GLYPH.IMPORT)) {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    final File[] files = getGuiUtils().getReconstructionFiles(getDefaultDir());
                    if (files == null || files.length == 0) return;
                    setDefaultDir(files[0]);
                    add(files);
                }
            };
        }

        Action hideAnnotationsPressAction() {
            return new AbstractAction("Hide annotations (hold)") {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    if (hideActive) return;
                    final boolean hasPaths = isPathRenderingEnabled() && !getRenderedTrees().isEmpty();
                    final boolean hasAnnotations = annotations() != null
                            && annotations().isVisible() && annotations().getCount() > 0;
                    if (!hasPaths && !hasAnnotations) {
                        showViewerMessage("Nothing to hide");
                        return;
                    }
                    pathsWereVisible = isPathRenderingEnabled();
                    annotationsWereVisible = annotations() != null && annotations().isVisible();
                    setPathRenderingEnabled(false);
                    if (annotations() != null) annotations().setVisible(false);
                    hideActive = true;
                }
            };
        }

        Action hideAnnotationsReleaseAction() {
            return new AbstractAction("Restore annotations") {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    if (!hideActive) return;
                    setPathRenderingEnabled(pathsWereVisible);
                    if (annotations() != null) annotations().setVisible(annotationsWereVisible);
                    hideActive = false;
                }
            };
        }

        /**
         * Toggles {@link SNT#isTracingOnSecondaryImageActive()}, mirroring the 'L' hotkey and
         * "Trace/Fill on Secondary Layer" checkbox in the classic (in-core image) UI. Unlike
         * classic mode, where activating the secondary layer requires selecting it in SNTUI,
         * here the layer is already displayed as a source in this viewer (see
         * {@link #showSecondaryData()}), so this action just flips whether the tracer should
         * search on it.
         */
        Action toggleSecondaryLayerTracingAction() {
            return new AbstractAction("Trace/Fill on Secondary Layer") {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    if (snt == null) return;
                    snt.enableSecondaryLayerTracing(!snt.isTracingOnSecondaryImageActive());
                    showViewerMessage("Secondary layer tracing "
                            + ((snt.isTracingOnSecondaryImageActive()) ? "enabled" : "disabled"));
                }
            };
        }

        /**
         * Reads the world position currently under the cursor and feeds it to {@link
         * SNTUI#launchSigmaPaletteAroundStreamed(int, int, int)}, mirroring {@code
         * InteractiveTracerCanvas}'s classic-mode click handling for {@link
         * SNTUI#WAITING_FOR_SIGMA_POINT_I}. Does nothing _unless_ the Sigma palette is actually
         * waiting for a point (i.e., "Select visually..." was just pressed in the Compute Secondary
         * Image dialog)
         *
         */
        Action pickSigmaPointAction() {
            return new AbstractAction("Pick Point for Sigma Preview") {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    if (snt == null || snt.getUI() == null
                            || snt.getUI().getState() != SNTUI.WAITING_FOR_SIGMA_POINT_I) {
                        return;
                    }
                    final RealPoint pos = new RealPoint(3);
                    getGlobalMouseCoordinates(pos);
                    // pos is a true-world coordinate (like resolveClickWorldPosition()); BDV/BVV's own
                    // rendering always shows the full, uncropped volume regardless of what the classic
                    // canvas has materialized, so this must stay crop-independent too, same as the rest
                    // of BDV/BVV tracing this session - getDefaultCanvasPixelOffset() paired with
                    // launchSigmaPaletteAroundStreamed() (which reads getFullSourceData()), not the live,
                    // possibly crop-local getActiveCanvasPixelOffset()/getLoadedData()
                    final sc.fiji.snt.util.PointInCanvas offset = snt.getDefaultCanvasPixelOffset();
                    final int x = (int) Math.round(pos.getDoublePosition(0) / snt.getPixelWidth() + offset.x);
                    final int y = (int) Math.round(pos.getDoublePosition(1) / snt.getPixelHeight() + offset.y);
                    // +1: launchSigmaPaletteAroundStreamed expects a 1-based Z-slice index (see ImagePlus#getZ())
                    final int z = (int) Math.round(pos.getDoublePosition(2) / snt.getPixelDepth() + offset.z) + 1;
                    snt.getUI().launchSigmaPaletteAroundStreamed(x, y, z);
                }
            };
        }

        Action toggleVisibilityAction(final JComponent... componentsToDisableWhenHidden) {
            return new AbstractAction("Show/Hide All Annotations") {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    final boolean hasContent = !getRenderedTrees().isEmpty()
                            || (annotations() != null && annotations().getCount() > 0);
                    final AbstractButton btn = (e.getSource() instanceof AbstractButton) ? (AbstractButton)e.getSource() : null;
                    if (!hasContent) {
                        if (btn != null) btn.setSelected(false);
                        showViewerMessage("No annotations exist");
                        return;
                    }
                    // btn's selected state IS the hide flag: EYE/EYE_SLASH swap is handled by the
                    // default/selected icon pair assigned by the caller (see IconFactory#assignDoubleIcon),
                    // so this listener only needs to drive the underlying model
                    final boolean hide = (btn != null) ? btn.isSelected() : isPathRenderingEnabled();
                    setPathRenderingEnabled(!hide);
                    if (annotations() != null) annotations().setVisible(!hide);
                    if (componentsToDisableWhenHidden != null) {
                        for (final JComponent component : componentsToDisableWhenHidden) component.setEnabled(!hide);
                    }
                    showViewerMessage(hide ? "Annotations hidden" : "Annotations visible");
                }
            };
        }

        /**
         * Builds the "Options" dropdown for the annotations/paths toolbar group: lets paths, seed
         * annotations and marker annotations be hidden independently of one another and of the combined
         * {@link #toggleVisibilityAction} eye button. Each item's checkbox/icon is resynced from the live
         * model right before the popup opens, since any of these layers can also change visibility from
         * elsewhere.
         */
        GuiUtils.Buttons.OptionsButton visibilityOptionsButton(final JCheckBoxMenuItem allAnnotationsMenuItem) {
            // Selected == hidden for every item here, matching allAnnotationsMenuItem's own convention
            // (see #toggleVisibilityAction), so the EYE/EYE_SLASH pair assigned below always lines up
            // with what the checkbox means, and the label spells out the action a click will take
            final JCheckBoxMenuItem pathsItem = new JCheckBoxMenuItem("Hide Paths");
            IconFactory.assignDoubleIcon(pathsItem, IconFactory.GLYPH.EYE, IconFactory.GLYPH.EYE_SLASH, IconFactory.GLYPH.ROUTE);
            pathsItem.addItemListener(e -> {
                if (getRenderedTrees().isEmpty()) {
                    pathsItem.setSelected(false);
                    showViewerMessage("No paths exist");
                } else {
                    setPathRenderingEnabled(!pathsItem.isSelected());
                }
                pathsItem.setText(pathsItem.isSelected() ? "Show Paths" : "Hide Paths");
            });
            final JCheckBoxMenuItem seedsItem = new JCheckBoxMenuItem("Hide Seeds");
            IconFactory.assignDoubleIcon(seedsItem, IconFactory.GLYPH.EYE, IconFactory.GLYPH.EYE_SLASH, IconFactory.GLYPH.SEEDLING);
            seedsItem.addItemListener(e -> {
                if (snt != null && !snt.getSeedOverlay().isEmpty()) {
                    snt.getSeedOverlay().setVisible(!seedsItem.isSelected());
                } else {
                    seedsItem.setSelected(false);
                    showViewerMessage("Seed overlay not available");
                }
                seedsItem.setText(seedsItem.isSelected() ? "Show Seeds" : "Hide Seeds");
            });
            final JCheckBoxMenuItem markersItem = new JCheckBoxMenuItem("Hide Markers");
            IconFactory.assignDoubleIcon(markersItem, IconFactory.GLYPH.EYE, IconFactory.GLYPH.EYE_SLASH, IconFactory.GLYPH.MARKER);
            markersItem.addItemListener(e -> {
                if (hasMarkerManager()) {
                    getMarkerManager().setVisible(!markersItem.isSelected());
                } else {
                    markersItem.setSelected(false);
                    showViewerMessage("Bookmark Manager not available");
                }
                markersItem.setText(markersItem.isSelected() ? "Show Markers" : "Hide Markers");
            });

            final JPopupMenu menu = new JPopupMenu();
            menu.add(allAnnotationsMenuItem);
            GuiUtils.MenuItems.addSeparator(menu, "Show/Hide Independently:");
            menu.add(pathsItem);
            menu.add(seedsItem);
            menu.add(markersItem);

            final GuiUtils.Buttons.OptionsButton optionsButton =
                    GuiUtils.Buttons.OptionsButton(IconFactory.GLYPH.EYE, 1f, menu);

            // EYE and EYE_SLASH rarely share the same font-metrics width, so swapping the button's icon
            // between them (below) would otherwise nudge the whole toolbar by a pixel or two on every
            // toggle; pad both to whichever is wider so the button's footprint never changes
            final Icon eyeIcon = IconFactory.dropdownMenuIcon(IconFactory.GLYPH.EYE, 1f, IconFactory.defaultColor());
            final Icon eyeSlashIcon = IconFactory.dropdownMenuIcon(IconFactory.GLYPH.EYE_SLASH, 1f, IconFactory.defaultColor());
            final int eyeIconRefWidth = Math.max(eyeIcon.getIconWidth(), eyeSlashIcon.getIconWidth());
            final Icon fixedEyeIcon = IconFactory.fixedWidthIcon(eyeIcon, eyeIconRefWidth);
            final Icon fixedEyeSlashIcon = IconFactory.fixedWidthIcon(eyeSlashIcon, eyeIconRefWidth);

            // Single source of truth for this popup's state, called both eagerly (whenever
            // allAnnotationsMenuItem's own selection changes, e.g. from the toolbar) and defensively
            // right before the popup opens, so the items are never left stale (holding 'H' is the one
            // exception: that transient hide bypasses these checkboxes entirely by design)
            final Runnable resyncMenu = () -> {
                final boolean hideAll = allAnnotationsMenuItem.isSelected();
                optionsButton.setIcon(hideAll ? fixedEyeSlashIcon : fixedEyeIcon);

                final boolean pathsExist = !getRenderedTrees().isEmpty();
                pathsItem.setSelected(pathsExist && !isPathRenderingEnabled());
                pathsItem.setEnabled(pathsExist && !hideAll);

                final boolean seedsExist = snt != null && !snt.getSeedOverlay().isEmpty();
                seedsItem.setSelected(seedsExist && !snt.getSeedOverlay().isVisible());
                seedsItem.setEnabled(seedsExist && !hideAll);

                final boolean markersExist = hasMarkerManager() && getMarkerManager().getCount() > 0;
                markersItem.setSelected(markersExist && !getMarkerManager().isVisible());
                markersItem.setEnabled(markersExist && !hideAll);
            };
            allAnnotationsMenuItem.addItemListener(e -> resyncMenu.run());
            menu.addPopupMenuListener(new javax.swing.event.PopupMenuListener() {
                @Override
                public void popupMenuWillBecomeVisible(final javax.swing.event.PopupMenuEvent e) {
                    resyncMenu.run();
                }
                @Override
                public void popupMenuWillBecomeInvisible(final javax.swing.event.PopupMenuEvent e) {}
                @Override
                public void popupMenuCanceled(final javax.swing.event.PopupMenuEvent e) {}
            });
            resyncMenu.run();
            return optionsButton;
        }

        Action togglePersistentAnnotationsAction() {
            return new AbstractAction("Toggle Annotations Around Cursor") {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    if (!(e.getSource() instanceof AbstractButton toggleButton)) return;
                    if (renderingOptions.isClippingEnabled()) {
                        lastClippingDistance = renderingOptions.clippingDistance;
                        renderingOptions.setClippingDistance(0);
                    } else {
                        final Double newDist = getGuiUtils().getDouble(
                                "<html>Only annotations within this distance from the cursor will be displayed.<br>"
                                        + "Set it to 0, or cancel this prompt to disable this option.",
                                "Annotations Near Cursor",
                                lastClippingDistance, 0d,
                                java.util.Arrays.stream(dims != null ? dims : new long[]{1000})
                                        .asDoubleStream().max().orElse(1000d),
                                calUnit != null ? calUnit : "px");
                        if (newDist == null) {
                            toggleButton.setSelected(false);
                            return;
                        }
                        renderingOptions.setClippingDistance(newDist == 0 ? 0 : newDist.floatValue());
                    }
                    toggleButton.setSelected(renderingOptions.isClippingEnabled());
                    repaint();
                    showViewerMessage(renderingOptions.isClippingEnabled()
                            ? "Visibility: Around cursor" : "Visibility: All visible");
                }
            };
        }

        Action setCanvasOffsetAction() {
            return new AbstractAction("Annotations Offset...") {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    if (!(e.getSource() instanceof AbstractButton toggleButton)) return;

                    final SNTPoint offset = getGuiUtils().getCoordinates(
                            "Offsets (" + calUnit + "): ", "Paths Offset (Calibrated Distances)",
                            renderingOptions.pathOffset, 2, SNTPoint.of(0, 0, 0));
                    if (offset == null) {
                        toggleButton.setSelected(false);
                        return;
                    }
                    setPathOverlayOffset(offset.getX(), offset.getY(), offset.getZ());
                    showViewerMessage((renderingOptions.pathOffset==null) ? "Offset removed" : "Offset applied");
                    toggleButton.setSelected(renderingOptions.pathOffset != null);
                }
            };
        }

        protected static File getDefaultDir() {
            return SNTPrefs.lastKnownDir(); // never null
        }

        protected static void setDefaultDir(final File newDir) {
            SNTPrefs.setLastKnownDir(newDir);
        }

    }

    /**
     * Prompts the user for voxel spacing and its physical unit, and updates calibration.
     * <p>
     * Confirming here also propagates to {@code snt} via {@link SNT#setImageMetadata}.Dimensions are left untouched
     * (passed as 0, which {@code setImageMetadata} treats as "no change").
     *
     * @param parent component used to anchor the dialog
     */
    public void showCalibrationDialog(final java.awt.Component parent) {
        final double[] curCal = getCalibration();
        final double[] defaultSpacing = {
                curCal != null && curCal.length > 0 ? curCal[0] : 1.0,
                curCal != null && curCal.length > 1 ? curCal[1] : 1.0,
                curCal != null && curCal.length > 2 ? curCal[2] : 1.0
        };
        final String[] labels = {"X", "Y", "Z"};
        final JPanel panel = new JPanel(new FlowLayout());
        panel.add(new JLabel("Voxel spacing:"));
        final JSpinner[] spinners = new JSpinner[3];
        for (int i = 0; i < 3; i++) {
            panel.add(new JLabel(labels[i]));
            spinners[i] = GuiUtils.Fields.doubleSpinner(defaultSpacing[i], 0.0001, 100000, 0.001, 4);
            panel.add(spinners[i]);
        }
        panel.add(new JLabel("Unit"));
        final JTextField unitField = new JTextField(getPhysicalUnit(), 6);
        panel.add(unitField);
        final int bgArgb = Prefs.scaleBarBgColor();
        final ColorChooserButton fgButton = new ColorChooserButton(new Color(Prefs.scaleBarColor(), true), "Foreground");
        final ColorChooserButton bgButton = new ColorChooserButton(new Color(bgArgb, true), "Background");
        fgButton.setName("Scale Bar Foreground Color");
        bgButton.setName("Scale Bar Background Color");
        final JPanel colorRow = new JPanel(new FlowLayout());
        colorRow.add(new JLabel("Scale bar colors:"));
        colorRow.add(fgButton);
        colorRow.add(bgButton);
        final JPanel content = new JPanel(new java.awt.GridLayout(0, 1));
        content.add(panel);
        content.add(colorRow);
        final int result = JOptionPane.showConfirmDialog(SwingUtilities.getWindowAncestor(parent), content,
                "Spatial Calibration & Scale Bar Options", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (result != JOptionPane.OK_OPTION) return;
        Prefs.scaleBarColor(fgButton.getSelectedColor().getRGB());
        // The chooser may return opaque colors: keep the translucency of the default background
        final Color bg = bgButton.getSelectedColor();
        Prefs.scaleBarBgColor((bg.getAlpha() == 255) ? (bg.getRGB() & 0x00ffffff) | (bgArgb & 0xff000000) : bg.getRGB());
        repaint();
        final double[] spacing = {
                ((Number) spinners[0].getValue()).doubleValue(),
                ((Number) spinners[1].getValue()).doubleValue(),
                ((Number) spinners[2].getValue()).doubleValue()
        };
        final String unit = BoundingBox.sanitizedUnit(unitField.getText());
        setCalibration(spacing, unit);
        if (snt != null) {
            snt.setImageMetadata(0, 0, 0, spacing[0], spacing[1], spacing[2], unit);
        }
        SNTUtils.log("Calibration overridden: " + spacing[0] + "x" + spacing[1] + "x" + spacing[2] + " " + unit);
        final String ngffUnit = BoundingBox.UNSET_SPACING_UNIT.equals(unit) ? null : unit;
        for (final java.io.File zarr : omeZarrSources) {
            final ImgUtils.OmeZarrCalibration stored = ImgUtils.getOmeZarrCalibration(zarr.getAbsolutePath());
            if (stored == null) continue;
            boolean spacingChanged = false;
            for (int d = 0; d < 3; d++)
                spacingChanged |= Math.abs(spacing[d] - stored.spacing()[d]) > 1e-6 * Math.abs(stored.spacing()[d]);
            final boolean unitChanged = ngffUnit != null && !BoundingBox.sanitizedUnit(ngffUnit)
                    .equals(BoundingBox.sanitizedUnit(stored.unit()));
            if (!spacingChanged && !unitChanged) continue;
            if (!new GuiUtils(parent).getConfirmation("<HTML>Calibration differs from the one stored in '"
                            + GuiUtils.Text.escapeHtml(zarr.getName()) + "'.<br>Save it so it is used next time?",
                    "Update OME-Zarr", "Save", "No")) continue;
            if (!ImgUtils.setOmeZarrCalibration(zarr.getAbsolutePath(), spacingChanged ? spacing : null, ngffUnit))
                GuiUtils.errorPrompt("Could not update '" + zarr.getName() + "'. " + GuiUtils.consoleHint() + ".");
        }
    }

    // Reads a region of the displayed sources into a new image (viewers without SNT)
    private void materializeRegion() {
        if (isPathInProgress()) {
            getGuiUtils().error("Please finish or cancel the current path first.", "Path In Progress");
            return;
        }
        final MaterializeRegionDialog dialog = new MaterializeRegionDialog(this);
        if (!dialog.succeeded()) return;
        final BoundingBox box = dialog.getResolvedBoundingBox();
        final boolean all = dialog.isAllSourcesScope();
        final boolean fast = dialog.isFastMaterialization();
        final int level = dialog.getLevel();
        updateStatus("Materializing region...", 0, -1);
        new SwingWorker<ImagePlus, Void>() {
            @Override
            protected ImagePlus doInBackground() {
                return ViewerMaterializer.crop(AbstractBigViewer.this, box, all, fast, level);
            }

            @Override
            protected void done() {
                updateStatus(null, 0, 0);
                try {
                    get().show();
                } catch (final Exception ex) {
                    final Throwable cause = (ex.getCause() == null) ? ex : ex.getCause();
                    getGuiUtils().error("Region could not be materialized: " + cause.getMessage());
                }
            }
        }.execute();
    }

    // Open images (other than imp) of the same size that have region metadata
    private static List<ImagePlus> taggedImagesLike(final ImagePlus imp) {
        final List<ImagePlus> found = new ArrayList<>();
        for (final ImagePlus other : ImpUtils.getOpenImages()) {
            if (other == imp || ImpUtils.getCropMetadata(other) == null) continue;
            if (other.getWidth() == imp.getWidth() && other.getHeight() == imp.getHeight()
                    && other.getNSlices() == imp.getNSlices()) found.add(other);
        }
        return found;
    }

    /**
     * Adds the active image to the scene as a source, at the position it was extracted from (see
     * {@link ImpUtils#getCropMetadata(ImagePlus)}), and with the resolution levels of the active source. Levels other
     * than that of the image are computed on demand (see {@link BigDataUtils#lazyLevelsSource}), so that large
     * volumes can be inspected at full resolution without storing them. Untagged images can take the location of
     * another open image of the same size, e.g., masks computed on a crop
     */
    private void imageAsSource() {
        final GuiUtils gui = getGuiUtils();
        final ImagePlus imp = ImpUtils.getCurrentImage();
        if (imp == null) {
            gui.error("Please select the image to add.", "No Image");
            return;
        }
        if (imp.getNChannels() > 1 || imp.getNFrames() > 1 || imp.getBitDepth() == 24) {
            gui.error("Only single-channel, single-timepoint, grayscale images are supported.", "Unsupported Image");
            return;
        }
        if (getCurrentSource() == null) {
            gui.error("There is no source to take the resolution levels from.", "No Source");
            return;
        }
        if (ImpUtils.getCropMetadata(imp) == null) {
            final List<ImagePlus> refs = taggedImagesLike(imp);
            if (refs.isEmpty()) {
                gui.error("<HTML>The image has no region metadata, and no open image of the same size has it.<br>"
                        + "Images from Extract carry it (also when saved as TIFF).", "No Metadata");
                return;
            }
            final String[] titles = refs.stream().map(ImagePlus::getTitle).toArray(String[]::new);
            final String choice = gui.getChoice("Take the location of '" + imp.getTitle() + "' from:", "Location",
                    titles, titles[0]);
            if (choice == null) return;
            final ImpUtils.CropMetadata copied = ImpUtils.getCropMetadata(refs.get(Arrays.asList(titles)
                    .indexOf(choice)));
            ImpUtils.setCropMetadata(imp, copied.voxelMin(), copied.channel(), copied.frame(), copied.level(),
                    copied.downsampling());
        }
        final boolean likelyLabels = imp.getProcessor().isColorLut()
                || (imp.getBitDepth() == 8 && imp.getProcessor().isBinary());
        final String labelsOption = "Labels or binary mask (never interpolated)";
        final String kind = gui.getChoice("Image contains:", "Open Image as Source",
                new String[] { labelsOption, "Intensity values (interpolated)" },
                likelyLabels ? labelsOption : "Intensity values (interpolated)");
        if (kind == null) return;
        final boolean labels = labelsOption.equals(kind);
        final bdv.viewer.Source<?> reference = getCurrentSource().getSpimSource();
        final int t = Math.max(0, getCurrentTimepoint() - 1);
        updateStatus("Adding image as source...", 0, -1);
        new SwingWorker<double[], Void>() {
            private bdv.viewer.Source<?> source;

            @Override
            protected double[] doInBackground() {
                source = BigDataUtils.lazyLevelsSource(imp, reference, t, labels,
                        ImgUtils.LabelReduction.FOREGROUND);
                final ij.process.StackStatistics stats = new ij.process.StackStatistics(imp);
                final int bits = imp.getBitDepth();
                // Images of more than 16 bits are converted to 16 bits (see BigDataUtils#lazyLevelsSource)
                if (bits == 8 || bits == 16) return new double[] { stats.min, stats.max, stats.max };
                return labels ? new double[] { 0, Math.min(65535, stats.max), stats.max }
                        : new double[] { 0, 65535, stats.max };
            }

            @Override
            protected void done() {
                updateStatus(null, 0, 0);
                try {
                    final double[] range = get();
                    addSceneSource(source, range[0], (range[1] > range[0]) ? range[1] : range[0] + 1);
                    if (labels && range[2] > 65535)
                        showViewerMessage("Label IDs above 65535 wrap around in the display");
                } catch (final Exception ex) {
                    final Throwable cause = (ex.getCause() == null) ? ex : ex.getCause();
                    gui.error("Image could not be added: " + cause.getMessage());
                }
            }
        }.execute();
    }

    /**
     * Extracts the region covered by the active image (an image extracted from the active source, or tagged as such,
     * see {@link ImpUtils#getCropMetadata(ImagePlus)}) at another resolution level. The result has the same
     * footprint as the image, and carries its own metadata
     */
    private void extractMatchingRegion() {
        final GuiUtils gui = getGuiUtils();
        if (isPathInProgress()) {
            gui.error("Please finish or cancel the current path first.", "Path In Progress");
            return;
        }
        if (getNumResolutionLevels(-1) < 2) {
            gui.error("The active source has a single resolution level.", "Single Level");
            return;
        }
        final ImagePlus imp = ImpUtils.getCurrentImage();
        final ImpUtils.CropMetadata tag = ImpUtils.getCropMetadata(imp);
        if (tag == null) {
            gui.error("<HTML>The active Fiji image has no region metadata. Images from <i>Materialize Region</i> "
                    + "have it.<br>Masks or processed images without such metadata can get it using "
                    + "<i>Scale Images/ROIs<br>› Scale Fiji Image...</i>", "No Metadata");
            return;
        }
        final String[] labels = levelLabels();
        final String choice = gui.getChoice("Extract the region of '" + imp.getTitle() + "' at:", "Matching Region",
                labels, labels[(tag.level() == 0) ? labels.length - 1 : 0]);
        if (choice == null) return;
        final int level = Arrays.asList(labels).indexOf(choice);
        final SNT.VoxelBounds bounds;
        try {
            bounds = ViewerMaterializer.resolveVoxelBounds(this, tag,
                    new long[] { imp.getWidth(), imp.getHeight(), imp.getNSlices() }, level);
        } catch (final IllegalArgumentException | IllegalStateException ex) {
            gui.error(ex.getMessage(), "Region Not Available");
            return;
        }
        updateStatus("Materializing region...", 0, -1);
        new SwingWorker<ImagePlus, Void>() {
            @Override
            protected ImagePlus doInBackground() {
                return ViewerMaterializer.crop(AbstractBigViewer.this, bounds, false, true, level);
            }

            @Override
            protected void done() {
                updateStatus(null, 0, 0);
                try {
                    get().show();
                    if (bounds.clamped()) showViewerMessage("Region clipped to the extent of the data");
                } catch (final Exception ex) {
                    final Throwable cause = (ex.getCause() == null) ? ex : ex.getCause();
                    gui.error("Region could not be materialized: " + cause.getMessage());
                }
            }
        }.execute();
    }

    /**
     * Maps the ROIs selected in the ROI Manager (all of them if none is selected, or the ROI of the active image if
     * the manager is empty) from the grid of the active image to the grid of the whole volume at another resolution
     * level (or all of them), adding the results to the ROI Manager. The grid of the active image is read from its
     * metadata (see {@link ImpUtils#getCropMetadata(ImagePlus)}). Untagged images are assumed to cover the whole
     * volume, at a level that the user is prompted for
     */
    private void scaleRois() {
        if (getNumResolutionLevels(-1) < 2) {
            getGuiUtils().error("The active source has a single resolution level.", "Single Level");
            return;
        }
        final GuiUtils gui = getGuiUtils();
        final ImagePlus imp = ImpUtils.getCurrentImage();
        if (imp == null) {
            gui.error("No image currently open in Fiji.<br" +
                    "Please open the image the ROIs were drawn on and rerun.", "No Image");
            return;
        }
        final List<Roi> rois = RoiConverter.getSelectedRois(imp);
        if (rois.isEmpty()) {
            gui.error("There are no ROIs to scale. Add them to the ROI Manager or draw one on the image.", "No ROIs");
            return;
        }
        final int nLevels = getNumResolutionLevels(-1);
        final ScaleDialog dialog = new ScaleDialog("Scale ROIs", imp, true, false);
        if (!dialog.show()) return;
        final ImpUtils.CropMetadata from = dialog.from();
        final boolean all = dialog.toLevel() < 0;
        final int onlyLevel = dialog.toLevel();
        final List<Roi> result = new ArrayList<>();
        int attempted = 0;
        for (int l = 0; l < nLevels; l++) {
            if (!all && l != onlyLevel) continue;
            // No need to map to the grid that the ROIs are already on
            if (all && l == from.level() && Arrays.equals(from.voxelMin(), new long[3])) continue;
            final ImpUtils.CropMetadata to = ImpUtils.CropMetadata.ofLevel(l, getDownsamplingFactors(-1, l));
            result.addAll(RoiConverter.scale(rois, from, to, " (level " + l + ")"));
            attempted += rois.size();
        }
        RoiConverter.addToRoiManager(result);
        final int n = result.size();
        final int skipped = attempted - n;
        showViewerMessage(n + " ROI(s) added to the ROI Manager" + ((skipped > 0) ? " (" + skipped
                + " of unsupported type skipped)" : ""));
    }

    /**
     * Maps the active image to the grid of the whole volume at another resolution level. Labels and masks are never
     * interpolated, intensity values are (see {@link ImpUtils#rescaleLabels} and
     * {@link ImpUtils#rescaleIntensity}). The result covers the footprint of the image, and is shown as a new image.
     * The grid of the active image is read from its metadata (see {@link ImpUtils#getCropMetadata(ImagePlus)}), as in
     * {@link #scaleRois()}
     */
    private void scaleImage() {
        if (getNumResolutionLevels(-1) < 2) {
            getGuiUtils().error("The active source has a single resolution level.", "Single Level");
            return;
        }
        final GuiUtils gui = getGuiUtils();
        final ImagePlus imp = ImpUtils.getCurrentImage();
        if (imp == null) {
            gui.error("No image currently open in Fiji.", "No Image");
            return;
        }
        if (imp.getNChannels() > 1 || imp.getNFrames() > 1 || imp.getBitDepth() == 24) {
            gui.error( imp.getTitle() + " cannot be parsed.<br>" +
                    "Only single-channel, single-timepoint, grayscale images are supported.", "Unsupported Image");
            return;
        }
        final ScaleDialog dialog = new ScaleDialog("Scale Image", imp, false, true);
        if (!dialog.show()) return;
        final ImpUtils.CropMetadata from = dialog.from();
        final int level = dialog.toLevel();
        final ImpUtils.CropMetadata to = ImpUtils.CropMetadata.ofLevel(level, getDownsamplingFactors(-1, level));
        final boolean intensity = dialog.intensity();
        final ImgUtils.LabelReduction reduction = dialog.reduction();
        final long needed = ImpUtils.rescaledImageBytes(imp, from, to);
        final long available = ViewerMaterializer.memoryBudget();
        if (needed > available) {
            gui.error(String.format("The result (%.2f GB) exceeds the memory available (%.2f GB). Choose a coarser "
                    + "level, or crop the image first.", needed / 1e9, available / 1e9), "Not Enough Memory");
            return;
        }
        updateStatus("Scaling image...", 0, -1);
        new SwingWorker<ImagePlus, Void>() {
            @Override
            protected ImagePlus doInBackground() {
                return intensity ? ImpUtils.rescaleIntensity(imp, from, to)
                        : ImpUtils.rescaleLabels(imp, from, to, reduction);
            }

            @Override
            protected void done() {
                updateStatus(null, 0, 0);
                try {
                    get().show();
                } catch (final Exception ex) {
                    final Throwable cause = (ex.getCause() == null) ? ex : ex.getCause();
                    gui.error("Image could not be scaled: " + cause.getMessage());
                }
            }
        }.execute();
    }

    // Loading may take long: off the EDT
    private void overlayReconstructions(final File[] selected) {
        final File[] files = selected.clone();
        // SWC files may need an offset, scaling or be in pixel coordinates (e.g., from outside SNT): the settings
        // of the import dialog, previewing the first one, apply to all SWC files selected
        double[] swc = null;
        int first = -1;
        for (int i = 0; i < files.length && first < 0; i++) {
            final String name = files[i].getName().toLowerCase();
            if (name.endsWith(".swc") || name.endsWith(".eswc")) first = i;
        }
        if (first >= 0) {
            final SWCImportDialog dialog = new SWCImportDialog(
                    SwingUtilities.getWindowAncestor(getGuiUtils().getParent()), files[first], null);
            if (!dialog.succeeded()) return;
            files[first] = dialog.getFile();
            final double[] o = dialog.getOffsets();
            final double[] s = dialog.getScalingFactors();
            final boolean px = dialog.isAssumePixelCoordinates();
            if (px || o[0] != 0 || o[1] != 0 || o[2] != 0 || s[0] != 1 || s[1] != 1 || s[2] != 1 || s[3] != 1)
                swc = new double[] { px ? 1 : 0, o[0], o[1], o[2], s[0], s[1], s[2], s[3] };
        }
        final double[] swcSettings = swc;
        updateStatus("Loading reconstructions...", 0, -1);
        final List<String> errors = Collections.synchronizedList(new ArrayList<>());
        new SwingWorker<Integer, Void>() {
            @Override
            protected Integer doInBackground() {
                return addOverlays(files, swcSettings, errors);
            }

            @Override
            protected void done() {
                updateStatus(null, 0, 0);
                try {
                    final int n = get();
                    if (errors.isEmpty()) {
                        showViewerMessage(n + " reconstruction(s) overlaid");
                    } else if (n == 0) {
                        getGuiUtils().error("Reconstructions could not be loaded:<br>" + String.join("<br>", errors));
                    } else {
                        showViewerMessage(n + " reconstruction(s) overlaid. " + errors.size() + " file(s) failed: "
                                + errors.getFirst());
                    }
                } catch (final Exception ex) {
                    final Throwable cause = (ex.getCause() == null) ? ex : ex.getCause();
                    getGuiUtils().error("Reconstructions could not be overlaid: " + cause.getMessage());
                }
            }
        }.execute();
    }

    // The trees of a file. swcSettings, if not null, are {pixel coordinates (0/1), offset xyz, scaling xyz and
    // radius} for SWC files
    private Collection<Tree> loadTrees(final File file, final double[] swcSettings) {
        final String name = file.getName().toLowerCase();
        if (swcSettings == null || !(name.endsWith(".swc") || name.endsWith(".eswc")))
            return Tree.listFromFile(file.getAbsolutePath());
        final ij.measure.Calibration cal = ViewerMaterializer.calibration(this); // pixel coordinates: level 0
        final PathAndFillManager pafm = new PathAndFillManager(cal.pixelWidth, cal.pixelHeight, cal.pixelDepth,
                cal.getUnit());
        final double[] v = swcSettings;
        // Offsets are applied before the conversion to world units, which ignores the origin of the source
        final double[] origin = primarySourceTranslation();
        final boolean px = v[0] == 1;
        final double ox = v[1] + ((px && cal.pixelWidth > 0) ? origin[0] / cal.pixelWidth : 0);
        final double oy = v[2] + ((px && cal.pixelHeight > 0) ? origin[1] / cal.pixelHeight : 0);
        final double oz = v[3] + ((px && cal.pixelDepth > 0) ? origin[2] / cal.pixelDepth : 0);
        if (!pafm.importSWC(file.getAbsolutePath(), px, ox, oy, oz, v[4], v[5], v[6], v[7], false))
            throw new IllegalArgumentException(file.getName() + " does not seem to contain valid SWC data");
        return pafm.getTrees();
    }

    /**
     * Adds markers from a CSV file to the markers table. The file can be an export of the markers table (world
     * units) or a plain table of positions in pixels of a level of the current source, e.g., from Fiji's Point
     * Tool. Pixel positions are mapped to world units using the voxel size and origin of that level
     */
    private void importMarkers() {
        final GuiUtils gui = getGuiUtils();
        final File file = gui.getFile(getDefaultDir(), "csv");
        if (file == null) return;
        setDefaultDir(file);
        final String world = "World (calibrated) units";
        final String[] levels = levelLabels();
        final String[] choices = new String[levels.length + 1];
        choices[0] = world;
        for (int l = 0; l < levels.length; l++)
            choices[l + 1] = "Pixels of " + levels[l].substring(0, 1).toLowerCase() + levels[l].substring(1);
        final String choice = gui.getChoice("Coordinates in '" + file.getName() + "' are in:", "Import Markers",
                choices, choices[0]);
        if (choice == null) return;
        final int level = Arrays.asList(choices).indexOf(choice) - 1;
        java.util.function.UnaryOperator<double[]> toWorld = null;
        if (level >= 0) {
            final var state = getViewerState();
            final int idx = (state == null) ? 0 : Math.max(0, state.getSources().indexOf(getCurrentSource()));
            final var levelInfos = getSourceLevels(idx);
            if (level >= levelInfos.size()) {
                gui.error("The resolution levels of the current source are not available.");
                return;
            }
            final double[] s = levelInfos.get(level).spacing();
            final double[] o = levelInfos.get(level).origin();
            toWorld = p -> new double[] { o[0] + p[0] * s[0], o[1] + p[1] * s[1], o[2] + p[2] * s[2] };
        }
        try {
            final int n = getMarkerManager().append(file, toWorld, Color.CYAN);
            getMarkerManager().showPanel();
            showViewerMessage(n + " marker(s) added");
        } catch (final Exception ex) {
            gui.error("Markers could not be imported: " + ex.getMessage());
        }
    }

    // Labels of the resolution levels of the current source
    private String[] levelLabels() {
        final String[] labels = new String[getNumResolutionLevels(-1)];
        for (int l = 0; l < labels.length; l++)
            labels[l] = ViewerMaterializer.levelLabel(l, getDownsamplingFactors(-1, l));
        return labels;
    }

    /**
     * The prompt of {@link #scaleRois()} and {@link #scaleImage()}: the level the active image comes from (read from
     * its metadata or, if it has none, asked for: the image is then assumed to cover the whole volume), the target
     * level and, for images, what they contain and how to downsample labels
     */
    private final class ScaleDialog {

        private static final String LABELS = "Labels or binary mask (never interpolated)";
        private static final String INTENSITY = "Intensity values (interpolated)";
        private static final String MOST_FREQUENT = "Most frequent label";
        private static final String NON_ZERO = "Most frequent non-zero label (keeps thin structures)";

        private final String title;
        private final ImagePlus imp;
        private final ImpUtils.CropMetadata tagged;
        // Open tagged images of the same size, that untagged images can take their location from
        private final List<ImagePlus> refs = new java.util.ArrayList<>();
        private final JComboBox<String> refCombo = new JComboBox<>();
        private final JLabel note = new JLabel("<html><i>No resolution metadata: assumed to cover the whole volume");
        private final int nLevels;
        private final JComboBox<String> fromCombo;
        private final JComboBox<String> toCombo;
        private final JComboBox<String> kindCombo;
        private final JComboBox<String> ruleCombo;
        private final JPanel panel = new JPanel(new GridBagLayout());

        ScaleDialog(final String title, final ImagePlus imp, final boolean allLevels, final boolean imageOptions) {
            this.title = title;
            this.imp = imp;
            tagged = ImpUtils.getCropMetadata(imp);
            if (tagged == null) refs.addAll(taggedImagesLike(imp));
            final String[] labels = levelLabels();
            nLevels = labels.length;
            fromCombo = new JComboBox<>(labels);
            toCombo = new JComboBox<>(labels);
            if (allLevels) toCombo.addItem("All levels");
            kindCombo = new JComboBox<>();
            ruleCombo = new JComboBox<>(new String[] { MOST_FREQUENT, NON_ZERO });
            ruleCombo.setSelectedItem(NON_ZERO);
            int row = 0;
            addRow(row++, "Image:", new JLabel(imp.getTitle()));
            if (tagged != null) {
                addRow(row++, "Image level:", new JLabel(describe(tagged)));
            } else {
                if (!refs.isEmpty()) {
                    refCombo.addItem("None (whole volume)");
                    for (final ImagePlus ref : refs) refCombo.addItem(ref.getTitle());
                    refCombo.setSelectedIndex(1);
                    refCombo.addActionListener(e -> refChanged());
                    addRow(row++, "Location from:", refCombo);
                }
                addRow(row++, "Image level:", fromCombo);
                addRow(row++, "", note);
                refChanged();
            }
            addRow(row++, "Scale to:", toCombo);
            if (imageOptions) {
                // Binary masks and images with a color LUT are most likely labels. Non-integer 32-bit data is
                // rejected when scaling (ImpUtils#rescaleLabels), instead of scanning the pixels here
                final boolean likelyLabels = imp.getProcessor().isColorLut()
                        || (imp.getBitDepth() == 8 && imp.getProcessor().isBinary());
                kindCombo.addItem(LABELS);
                kindCombo.addItem(INTENSITY);
                kindCombo.setSelectedItem(likelyLabels ? LABELS : INTENSITY);
                addRow(row++, "Image contains:", kindCombo);
                addRow(row++, "Downsampling:", ruleCombo);
                kindCombo.addActionListener(e -> update());
                fromCombo.addActionListener(e -> update());
                toCombo.addActionListener(e -> update());
                update();
            }
        }

        private void addRow(final int row, final String label, final JComponent field) {
            final GridBagConstraints c = new GridBagConstraints();
            c.gridy = row;
            c.insets = new Insets(2, 4, 2, 4);
            c.gridx = 0;
            c.anchor = GridBagConstraints.EAST;
            panel.add(new JLabel(label), c);
            c.gridx = 1;
            c.anchor = GridBagConstraints.WEST;
            c.fill = GridBagConstraints.HORIZONTAL;
            panel.add(field, c);
        }

        // Level and, for regions, the calibrated position of the first voxel
        private String describe(final ImpUtils.CropMetadata tag) {
            final String level = ViewerMaterializer.levelLabel(tag.level(), tag.downsampling());
            if (Arrays.equals(tag.voxelMin(), new long[3])) return level;
            final double[] o = ViewerMaterializer.regionOrigin(AbstractBigViewer.this, tag);
            if (o == null) return level + " (region)";
            return String.format(java.util.Locale.ROOT, "<html>%s, region at (%.1f, %.1f, %.1f) %s", level, o[0],
                    o[1], o[2], ViewerMaterializer.calibration(AbstractBigViewer.this).getUnits());
        }

        private void refChanged() {
            final boolean copied = refCombo.getSelectedIndex() > 0;
            fromCombo.setEnabled(!copied);
            note.setText(copied ? "<html><i>Level and location taken from the selected image"
                    : "<html><i>No resolution metadata: assumed to cover the whole volume");
            update();
        }

        // Metadata of the image, or of the image it takes its location from
        private ImpUtils.CropMetadata effectiveTag() {
            if (tagged != null) return tagged;
            final int i = refCombo.getSelectedIndex();
            return (i > 0) ? ImpUtils.getCropMetadata(refs.get(i - 1)) : null;
        }

        // The rule is only relevant for labels, when a voxel of the result covers several voxels of the image
        private void update() {
            final boolean labels = LABELS.equals(kindCombo.getSelectedItem());
            ruleCombo.setEnabled(labels && coarsening());
        }

        private boolean coarsening() {
            final int to = toCombo.getSelectedIndex();
            if (to < 0 || to >= nLevels) return false;
            final ImpUtils.CropMetadata tag = effectiveTag();
            final double[] ff = (tag != null) ? tag.downsampling()
                    : getDownsamplingFactors(-1, fromCombo.getSelectedIndex());
            final double[] ft = getDownsamplingFactors(-1, to);
            for (int d = 0; d < 3; d++)
                if (ff[d] / ft[d] < 1) return true;
            return false;
        }

        boolean show() {
            final boolean ok = JOptionPane.showConfirmDialog(getGuiUtils().getParent(), panel, title,
                    JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION;
            // Keep the location with the image, so that it is also known to other actions (and saved to file)
            final ImpUtils.CropMetadata copied = (ok && tagged == null) ? effectiveTag() : null;
            if (copied != null) ImpUtils.setCropMetadata(imp, copied.voxelMin(), copied.channel(), copied.frame(),
                    copied.level(), copied.downsampling());
            return ok;
        }

        ImpUtils.CropMetadata from() {
            final ImpUtils.CropMetadata tag = effectiveTag();
            if (tag != null) return tag;
            final int l = fromCombo.getSelectedIndex();
            return ImpUtils.CropMetadata.ofLevel(l, getDownsamplingFactors(-1, l));
        }

        /** @return the target level, or -1 for all levels */
        int toLevel() {
            final int l = toCombo.getSelectedIndex();
            return (l >= nLevels) ? -1 : l;
        }

        boolean intensity() {
            return INTENSITY.equals(kindCombo.getSelectedItem());
        }

        ImgUtils.LabelReduction reduction() {
            return NON_ZERO.equals(ruleCombo.getSelectedItem()) ? ImgUtils.LabelReduction.FOREGROUND
                    : ImgUtils.LabelReduction.MAJORITY;
        }
    }

    /**
     * Adds the entries common to the scene-control "Options" menu of Bvv/Bdv: navigation, restore view
     * (display settings) and help. Viewer-specific entries should be added to the menu beforehand
     */
    protected void addSharedSceneOptions(final JPopupMenu menu, final Actions actions) {
        GuiUtils.MenuItems.addSeparator(menu, "Navigation:");
        menu.add(new JMenuItem(actions.goToAction()));
        GuiUtils.MenuItems.addSeparator(menu, "Restore View:");
        menu.add(new JMenuItem(actions.loadSettingsAction()));
        menu.add(new JMenuItem(actions.saveSettingsAction()));
        GuiUtils.MenuItems.addSeparator(menu, "Help:");
        menu.add(new JMenuItem(actions.showHelpAction()));
        menu.add(new JMenuItem(actions.showMovieHelpAction()));
    }

    /**
     * Completes a scene-control toolbar started with {@link #buildBaseSceneControlToolbar()} by appending
     * the trailing "Options" button holding the given menu
     *
     * @return the toolbar, for chaining
     */
    protected JToolBar finishSceneControlToolbar(final JToolBar bar, final JPopupMenu menu) {
        bar.add(Box.createHorizontalGlue());
        bar.addSeparator();
        bar.add(GuiUtils.Buttons.OptionsButton(IconFactory.GLYPH.OPTIONS, 1f, menu));
        return bar;
    }

    /**
     * Builds the shared scene-control toolbar: fit-source button, align-plane
     * buttons (XY, XZ, YZ), minimap toggle, text-overlay toggle, scale-bar toggle.
     * Subclasses call this and may prepend or append viewer-specific buttons.
     *
     * @return a partially populated JToolBar ready for additional buttons
     */
    protected JToolBar buildBaseSceneControlToolbar() {
        final JToolBar bar = createToolbar();
        final Actions actions = new Actions();
        bar.add(GuiUtils.Buttons.toolbarButton(actions.fitToCurrentSourceAction(),
                "Fit view to the current (selected) source"));
        bar.add(autoBrightnessButton(actions));
        bar.add(Box.createHorizontalGlue());
        bar.addSeparator();
        // Action names match those registered by BDV/BVV NavigationActions
        final java.util.HashMap<String, List<IconFactory.GLYPH>> planes = new java.util.LinkedHashMap<>();
        planes.put("align XY plane", List.of(IconFactory.GLYPH.X, IconFactory.GLYPH.Y));
        planes.put("align XZ plane", List.of(IconFactory.GLYPH.X, IconFactory.GLYPH.Z));
        planes.put("align ZY plane", List.of(IconFactory.GLYPH.Z, IconFactory.GLYPH.Y));
        final javax.swing.ButtonGroup alignGroup = new javax.swing.ButtonGroup();
        for (final Map.Entry<String, List<IconFactory.GLYPH>> entry : planes.entrySet()) {
            final Action a = getViewerAction(entry.getKey());
            if (a == null) continue;
            final String key = entry.getKey();
            Action modAction = new AbstractAction() {
                    @Override
                    public void actionPerformed(ActionEvent e) {
                        a.actionPerformed(e);
                        showViewerMessage(key.substring(key.indexOf(" ") + 1));
                    }
                };
            final JButton btn = GuiUtils.Buttons.toolbarButton(modAction, key);
            btn.setIcon(IconFactory.doubleIcon(entry.getValue().get(0), entry.getValue().get(1), .95f, null, 0));
            alignGroup.add(btn);
            bar.add(btn);
        }
        bar.add(Box.createHorizontalGlue());
        bar.addSeparator();
        final JToggleButton multiboxToggle = GuiUtils.Buttons.toolbarToggleButton(
                Actions.overlayToggleAction("Minimap", Prefs.showMultibox(),
                        show -> { Prefs.showMultibox(show); repaint(); }),
                "Show/hide minimap", IconFactory.GLYPH.NAVIGATE, IconFactory.GLYPH.NAVIGATE);
        multiboxToggle.setSelected(Prefs.showMultibox());
        bar.add(multiboxToggle);
        final JToggleButton textToggle = GuiUtils.Buttons.toolbarToggleButton(
                Actions.overlayToggleAction("Text Overlay", Prefs.showTextOverlay(),
                        show -> { Prefs.showTextOverlay(show); repaint(); }),
                "Show/hide text overlay (right-click: set position)", IconFactory.GLYPH.TEXT, IconFactory.GLYPH.TEXT);
        textToggle.setSelected(Prefs.showTextOverlay());
        textToggle.addMouseListener(new java.awt.event.MouseAdapter() {
            private void handlePopup(final java.awt.event.MouseEvent ev) {
                if (ev.isPopupTrigger()) { ev.consume(); promptTextOverlayPosition(textToggle); }
            }
            @Override public void mousePressed(final java.awt.event.MouseEvent ev)  { handlePopup(ev); }
            @Override public void mouseReleased(final java.awt.event.MouseEvent ev) { handlePopup(ev); }
        });
        bar.add(textToggle);
        final JToggleButton scaleBarToggle = GuiUtils.Buttons.toolbarToggleButton(
                Actions.overlayToggleAction("Scale Bar", Prefs.showScaleBar(),
                        show -> { Prefs.showScaleBar(show); repaint(); }),
                "Show/hide scale bar (right-click: calibration and colors)",
                IconFactory.GLYPH.RULER, IconFactory.GLYPH.RULER);
        scaleBarToggle.setSelected(Prefs.showScaleBar());
        scaleBarToggle.addMouseListener(new java.awt.event.MouseAdapter() {
            private void handlePopup(final java.awt.event.MouseEvent ev) {
                if (ev.isPopupTrigger()) { ev.consume(); showCalibrationDialog(scaleBarToggle); }
            }
            @Override public void mousePressed(final java.awt.event.MouseEvent ev)  { handlePopup(ev); }
            @Override public void mouseReleased(final java.awt.event.MouseEvent ev) { handlePopup(ev); }
        });
        bar.add(scaleBarToggle);
        return bar;
    }

    private void promptTextOverlayPosition(final JToggleButton toggle) {
        final String[] choices = {"Top center", "Top right"};
        final String current = (Prefs.sourceNameOverlayPosition() == Prefs.OverlayPosition.TOP_RIGHT)
                ? choices[1] : choices[0];
        final String choice = getGuiUtils().getChoice(
                "Position of the source name overlay:", "Text Overlay Position", choices, current);
        if (choice == null) return;
        Prefs.sourceNameOverlayPosition(choices[1].equals(choice)
                ? Prefs.OverlayPosition.TOP_RIGHT : Prefs.OverlayPosition.TOP_CENTER);
        Prefs.showTextOverlay(true);
        toggle.setSelected(true);
        repaint();
    }

    /**
     * Common contract for all viewer annotation overlays.
     *
     * <p>Concrete implementations live inside each viewer subclass (e.g.,
     * {@link Bvv.AnnotationOverlay}, {@link Bdv.AnnotationOverlay}) and handle the
     * viewer-specific projection and rendering. Components such as
     * {@link sc.fiji.snt.BookmarkManager} depend only on this interface.
     */
    public interface AnnotationOverlay {

        /**
         * Adds a single annotation marker at the given world-space position.
         *
         * @param p      the position (world coordinates)
         * @param radius sphere radius in physical units
         * @param color  fill color
         */
        void addAnnotation(SNTPoint p, float radius, Color color);

        /**
         * Owner-scoped variant of {@link #addAnnotation(SNTPoint, float, Color)}. Independent
         * callers (e.g. {@code BookmarkManager} and {@code SeedOverlayBigViewerHandler}) pass a
         * distinct, stable {@code owner} key (typically their own {@code Class} object) so their
         * annotations are tracked as a separate layer: clearing/replacing one owner's layer never
         * touches another owner's. All layers - including the legacy ownerless one used by
         * {@link #addAnnotation(SNTPoint, float, Color)} - are rendered together. Implementations
         * that don't support per-owner layers may fall back to the shared/ownerless behavior.
         *
         * @param owner  identifies the layer this annotation belongs to
         * @param p      the position (world coordinates)
         * @param radius sphere radius in physical units
         * @param color  fill color
         */
        default void addAnnotation(Object owner, SNTPoint p, float radius, Color color) {
            addAnnotation(p, radius, color);
        }

        /**
         * Removes all annotations, from every layer/owner, and triggers a repaint.
         */
        void clear();

        /**
         * Removes every layer's annotations and triggers a repaint. Equivalent to {@link #clear()}
         * for implementations without per-owner layers; named separately from the owner-scoped
         * {@link #clear(Object)} to make the "wipe everything" intent explicit at call sites.
         */
        default void clearAll() { clear(); }

        /**
         * Owner-scoped variant of {@link #clear()}: removes only {@code owner}'s annotations,
         * leaving every other owner's layer (and the legacy ownerless one) untouched, and triggers
         * a repaint. Implementations that don't support per-owner layers may fall back to
         * {@link #clear()}, which - unlike this method - clears everything.
         *
         * @param owner identifies the layer to clear
         */
        default void clear(Object owner) { clear(); }

        /** Returns the number of annotations currently in the overlay, across all layers. */
        int getCount();

        /** Returns true if the overlay is currently rendered. */
        boolean isVisible();

        /**
         * Shows or hides the overlay without removing its annotations.
         *
         * @param visible true to show, false to hide
         */
        void setVisible(boolean visible);

        /**
         * Propagates the current annotation list to the underlying renderer
         * and requests a repaint. Call after bulk modifications.
         */
        void updateScene();

        /**
         * Highlights the annotation at the given model index by rendering it in
         * a contrasting color. Pass -1 to clear any existing highlight.
         *
         * @param index model index of the annotation to highlight, or -1 for none
         */
        default void setSelectedIndex(int index) {}

        /**
         * Owner-scoped variant of {@link #setSelectedIndex(int)}: {@code index} is local to
         * {@code owner}'s own layer (e.g. a row index into that owner's model), not a global index
         * into the combined, all-layers annotation list. Implementations that don't support
         * per-owner layers may fall back to {@link #setSelectedIndex(int)}.
         *
         * @param owner identifies the layer {@code index} is relative to
         * @param index layer-local index of the annotation to highlight, or -1 for none
         */
        default void setSelectedIndex(Object owner, int index) { setSelectedIndex(index); }

        /**
         * Returns the model index of the annotation whose rendered circle/sphere
         * contains the given screen point, or -1 if none is hit.
         *
         * @param screenX x coordinate in viewer-display pixels
         * @param screenY y coordinate in viewer-display pixels
         */
        default int hitTest(int screenX, int screenY) { return -1; }

        /**
         * Owner-scoped variant of {@link #hitTest(int, int)}: only considers {@code owner}'s own
         * annotations, and - if one is hit - returns an index local to that owner's layer (parallel
         * to what {@link #replaceAll(Object, java.util.List, java.util.List, java.util.List)} was
         * given for that owner), not a global index into the combined, all-layers list.
         * Implementations that don't support per-owner layers may fall back to
         * {@link #hitTest(int, int)}.
         *
         * @param owner   identifies the layer to hit-test against
         * @param screenX x coordinate in viewer-display pixels
         * @param screenY y coordinate in viewer-display pixels
         */
        default int hitTest(Object owner, int screenX, int screenY) { return hitTest(screenX, screenY); }

        /**
         * Replaces all annotations atomically and requests a single repaint.
         * Prefer this over calling clear() + addAnnotation() in a loop, which
         * would trigger one repaint per call and may cause visible flicker.
         *
         * @param points list of positions (world coordinates); null entries are skipped
         * @param sizes  sphere radii in physical units, parallel to points
         * @param colors fill colors, parallel to points; null entries use Color.YELLOW
         */
        default void replaceAll(final java.util.List<SNTPoint> points,
                                final java.util.List<Float>    sizes,
                                final java.util.List<Color>    colors) {
            clear(); // clears data; subclasses may suppress the repaint here
            for (int i = 0; i < points.size(); i++) {
                final Color c = (colors.get(i) != null) ? colors.get(i) : Color.YELLOW;
                addAnnotation(points.get(i), sizes.get(i), c);
            }
        }

        /**
         * Owner-scoped variant of {@link #replaceAll(java.util.List, java.util.List, java.util.List)}:
         * atomically replaces only {@code owner}'s layer, leaving every other owner's annotations
         * (and the legacy ownerless layer) untouched. This is the method independent features
         * sharing one big-viewer overlay - e.g. bookmarks/markers and detector-derived seeds -
         * should use, so that one feature's sync never wipes another's markers. Implementations
         * that don't support per-owner layers may fall back to
         * {@link #replaceAll(java.util.List, java.util.List, java.util.List)}, which - unlike this
         * method - replaces the single shared/ownerless layer instead.
         *
         * @param owner  identifies the layer to replace
         * @param points list of positions (world coordinates); null entries are skipped
         * @param sizes  sphere radii in physical units, parallel to points
         * @param colors fill colors, parallel to points; null entries use Color.YELLOW
         */
        default void replaceAll(final Object owner,
                                final java.util.List<SNTPoint> points,
                                final java.util.List<Float>    sizes,
                                final java.util.List<Color>    colors) {
            replaceAll(points, sizes, colors);
        }
    }

    /**
     * Auto-recenter strategy for BVV's "center the view on the clicked point" behavior while tracing
     * (see {@code Bvv#registerRecenterListener}). Does not affect the double-click recenter available
     * outside tracing mode. Not used by {@link Bdv}.
     */
    public enum RecenterStrategy {
        /** Never auto-recenter the view on a tracing click. */
        NEVER,
        /** Skip the recenter when the click already lands close to the focal plane; gate subsequent
         *  tracing clicks behind a brief settle window after a recenter does fire, so tile streaming
         *  has a chance to catch up. Recommended default for data streamed from disk/network. */
        ADAPTIVE,
        /** Recenter on every tracing click, regardless of distance from the focal plane. */
        ALWAYS,
    }

    /**
     * Configuration options for path rendering.
     * Controls thickness, transparency, and other visual properties.
     */
    public static class PathRenderingOptions {
        private float thicknessMultiplier = 1.0f;
        private float transparency = 1.0f; // 1.0 = opaque, 0.0 = transparent
        private boolean usePathRadius = false;
        private float minThickness = 1.0f;
        private float maxThickness = 100.0f;
        SNTPoint pathOffset; // the viewer's "Annotations Offset..." toggle
        public boolean displayCustomPathColors;
        public boolean requireShiftToFork;
        public boolean activateFinishedPath;
        /** See {@link RecenterStrategy}. Only consulted by {@link Bvv}. */
        public RecenterStrategy strategy = RecenterStrategy.ADAPTIVE;

        float clippingDistance;

        /**
         * Gets the thickness multiplier for path rendering.
         *
         * @return thickness multiplier (default: 1.0)
         */
        public float getThicknessMultiplier() {
            return thicknessMultiplier;
        }

        /**
         * Sets the thickness multiplier for path rendering.
         *
         * @param multiplier thickness multiplier (1.0 = normal, 2.0 = double thickness, etc.)
         */
        public void setThicknessMultiplier(float multiplier) {
            this.thicknessMultiplier = Math.max(0.1f, multiplier);
        }

        /**
         * Gets the transparency level for path rendering.
         *
         * @return transparency (1.0 = opaque, 0.0 = fully transparent)
         */
        public float getTransparency() {
            return transparency;
        }

        /**
         * Sets the transparency level for path rendering.
         *
         * @param transparency transparency level (1.0 = opaque, 0.0 = fully transparent)
         */
        public void setTransparency(float transparency) {
            this.transparency = Math.clamp(transparency, 0.0f, 1.0f);
        }

        /**
         * Gets whether to use path radius for thickness calculation.
         *
         * @return true if using path radius
         */
        public boolean isUsePathRadius() {
            return usePathRadius;
        }

        /**
         * Sets whether to use path radius for thickness calculation.
         *
         * @param usePathRadius true to use path radius, false for uniform thickness
         */
        @SuppressWarnings("unused")
        public void setUsePathRadius(boolean usePathRadius) {
            this.usePathRadius = usePathRadius;
        }

        /**
         * Gets the minimum thickness for path rendering.
         *
         * @return minimum thickness in pixels
         */
        public float getMinThickness() {
            return minThickness;
        }

        /**
         * Sets the minimum thickness for path rendering.
         *
         * @param minThickness minimum thickness in physical (world-space) units
         */
        @SuppressWarnings("unused")
        public void setMinThickness(float minThickness) {
            this.minThickness = Math.max(0.1f, minThickness);
        }

        /**
         * Gets the maximum thickness for path rendering.
         *
         * @return maximum thickness in pixels
         */
        public float getMaxThickness() {
            return maxThickness;
        }

        /**
         * Sets the maximum thickness for path rendering.
         *
         * @param maxThickness maximum thickness in pixels
         */
        @SuppressWarnings("unused")
        public void setMaxThickness(float maxThickness) {
            this.maxThickness = Math.max(1.0f, maxThickness);
        }

        /**
         * Returns whether paths are rendered as tapered frustums (true) or simple
         * lines (false). Line rendering is dramatically faster for large datasets.
         *
         * @return true if frustum/radius rendering is active
         */
        public boolean isDisplayRadii() {
            return displayRadii;
        }

        /**
         * Controls whether paths are rendered as tapered frustums with per-node
         * radii ({@code true}) or as simple anti-aliased lines ({@code false}).
         * <p>
         * Line rendering uses Java2D's {@link java.awt.BasicStroke} with
         * {@code ROUND_CAP} / {@code ROUND_JOIN}, which is GPU-accelerated and
         * avoids all manual geometry and per-node {@code fillOval} calls.
         * This is the preferred mode for datasets with many paths.
         *
         * @param displayRadii {@code true} for frustum rendering, {@code false}
         *                     for fast line rendering
         */
        public void setDisplayRadii(final boolean displayRadii) {
            this.displayRadii = displayRadii;
        }
        private boolean displayRadii;

        /** Path rendering styles. Combines {@link #isDisplayRadii()} and {@link #isUsePathRadius()} */
        public enum Style {
            /** Centerlines of uniform width */
            LINE_SIMPLE,
            /** Centerlines with width from path radii */
            LINE_RADII,
            /** Tapered frusta from path radii */
            FRUSTA
        }

        /** Gets the rendering style matching the current display flags */
        public Style getStyle() {
            if (displayRadii) return Style.FRUSTA;
            return usePathRadius ? Style.LINE_RADII : Style.LINE_SIMPLE;
        }

        /** Sets the display flags according to the specified style */
        public void setStyle(final Style style) {
            displayRadii = style == Style.FRUSTA;
            usePathRadius = style != Style.LINE_SIMPLE;
        }

        private static final String KEY_STYLE = "style";
        private static final String KEY_MULT = "thicknessMultiplier";
        private static final String KEY_MIN = "minThickness";
        private static final String KEY_MAX = "maxThickness";
        private static final String KEY_TRANSP = "transparency";

        private static org.scijava.prefs.PrefService prefs() {
            try {
                final org.scijava.Context ctx = SNTUtils.getContext();
                return (ctx == null) ? null : ctx.getService(org.scijava.prefs.PrefService.class);
            } catch (final Exception ignored) {
                return null;
            }
        }

        /**
         * Restores persisted settings. Values not previously saved are left
         * untouched. Settings are stored per viewer type (e.g., Bvv, Bdv)
         *
         * @param viewerClass the viewer class the settings are scoped to
         */
        void load(final Class<?> viewerClass) {
            final org.scijava.prefs.PrefService ps = prefs();
            if (ps == null) return;
            try {
                final String styleName = ps.get(viewerClass, KEY_STYLE);
                if (styleName != null) setStyle(Style.valueOf(styleName));
                setThicknessMultiplier(ps.getFloat(viewerClass, KEY_MULT, thicknessMultiplier));
                setMinThickness(ps.getFloat(viewerClass, KEY_MIN, minThickness));
                setMaxThickness(ps.getFloat(viewerClass, KEY_MAX, maxThickness));
                setTransparency(ps.getFloat(viewerClass, KEY_TRANSP, transparency));
            } catch (final RuntimeException ex) {
                SNTUtils.log("Could not restore rendering options: " + ex.getMessage());
            }
        }

        /**
         * Persists the current settings (see {@link #load(Class)})
         *
         * @param viewerClass the viewer class the settings are scoped to
         */
        public void save(final Class<?> viewerClass) {
            final org.scijava.prefs.PrefService ps = prefs();
            if (ps == null) return;
            ps.put(viewerClass, KEY_STYLE, getStyle().name());
            ps.put(viewerClass, KEY_MULT, String.valueOf(thicknessMultiplier));
            ps.put(viewerClass, KEY_MIN, String.valueOf(minThickness));
            ps.put(viewerClass, KEY_MAX, String.valueOf(maxThickness));
            ps.put(viewerClass, KEY_TRANSP, String.valueOf(transparency));
        }

        /** Removes persisted settings for the specified viewer type */
        public void clearSaved(final Class<?> viewerClass) {
            final org.scijava.prefs.PrefService ps = prefs();
            if (ps == null) return;
            for (final String k : new String[] { KEY_STYLE, KEY_MULT, KEY_MIN, KEY_MAX, KEY_TRANSP })
                ps.remove(viewerClass, k);
        }


        /**
         * Enables or disables 'clipped visibility' for path overlays.
         * When enabled, only path nodes within the specified distance from cursor are displayed.
         * When disabled, paths are always visible regardless of cursor positon
         *
         * @param clippingDistance the clippingDistance (in real world units). Set to zero to disable clipping
         */
        @SuppressWarnings("unused")
        public void setClippingDistance(final float clippingDistance) {
            this.clippingDistance = clippingDistance;
        }

        /**
         * Gets whether 'clipped visibility' is enabled
         *
         * @return true if persistent visibility is enabled
         * @see #setClippingDistance(float)
         */
        public boolean isClippingEnabled() {
            return clippingDistance > 0;
        }

        // Slab clipping
        private double slabZMin = Double.NEGATIVE_INFINITY;
        private double slabZMax = Double.POSITIVE_INFINITY;
        /** Controls whether paths (not annotations) are clipped to the slab. */
        private boolean clipPathsToSlab = false;
        /** Controls whether annotations/markers are clipped to the slab. */
        private boolean clipAnnotationsToSlab = false;

        /**
         * Sets the world-Z bounds of the current slab. Called by the slab position/
         * thickness controls so the overlay renderer can cull paths outside the slab.
         */
        public void setSlabZBounds(final double zMin, final double zMax) {
            this.slabZMin = zMin;
            this.slabZMax = zMax;
        }

        /** Clears slab Z bounds (reverts to no slab culling). */
        public void clearSlabZBounds() {
            this.slabZMin = Double.NEGATIVE_INFINITY;
            this.slabZMax = Double.POSITIVE_INFINITY;
        }

        /** Returns true if a slab view is currently active. */
        public boolean isSlabActive() {
            return slabZMin != Double.NEGATIVE_INFINITY;
        }

        /** Returns {@code true} if path rendering is restricted to the slab Z range. */
        public boolean isClipPathsToSlab() { return clipPathsToSlab; }

        /** Restricts path rendering to the slab Z range when {@code true}. */
        public void setClipPathsToSlab(final boolean clip) { this.clipPathsToSlab = clip; }

        /** Returns {@code true} if annotation/marker rendering is restricted to the slab Z range. */
        public boolean isClipAnnotationsToSlab() { return clipAnnotationsToSlab; }

        /** Restricts annotation/marker rendering to the slab Z range when {@code true}. */
        public void setClipAnnotationsToSlab(final boolean clip) { this.clipAnnotationsToSlab = clip; }

        public double getSlabZMin() { return slabZMin; }
        public double getSlabZMax() { return slabZMax; }
    }

    /**
     * Viewer-agnostic tracing state machine shared by {@link Bvv} and {@link Bdv}: manual/A*-assisted
     * path construction from mouse clicks, fork-point resolution against currently rendered paths,
     * single-step segment undo, and the batch-retrace channel/frame lock (see
     * {@link sc.fiji.snt.SNT#getBatchRetraceChannelFrame()}).
     * <p>
     * Concrete subclasses  supply only the genuinely
     * viewer-specific bits: how a click resolves to a world position, how the path/click-highlight
     * overlays are obtained, how the active channel/frame is derived from the viewer's own
     * source-selection UI, and (optionally) how a status row/undo button reflect tracing state.
     */
    protected abstract class AbstractTracer extends MouseAdapter {

        private Path tempPath;
        private Path.PathNode previousNode;
        private PointInImage previousForkPoint;

        // Set by getExtendSelectedPathAction(): the already-registered path that the next
        // finished segment should be appended onto (see #finishPath/#combineWithPendingPath),
        // instead of being registered as a new, independent path
        private Path toBeCombinedPath;

        // Undo mechanism, ported from SNT#confirmedSegmentSizes/SNT#undoLastSegment: each traced
        // segment auto-confirms into tempPath (there is no separate temporary/confirm step here, as
        // in the classic 2D canvas), so the "confirmed" node count of each segment is pushed here as
        // it lands, and popped by undoLastSegment() to walk the path back one click at a time. Single-
        // step undo only; no redo.
        private final Deque<Integer> confirmedSegmentSizes = new ArrayDeque<>();

        // Guards against a click being processed while a segment is still being traced in the background
        // This keeps tempPath mutations single-threaded
        private volatile boolean computing;
        // Set when a finish (clickCount >= 2) arrives while computing is true: honored by done() once
        // the in-flight segment lands, instead of silently dropping the finish request.
        private volatile boolean pendingFinish;
        private boolean manualTrace; // true: purely manual trace; false: A* search

        // The viewer's own "No tracing" / manual / interactive toolbar buttons (see
        // #installTracingModeButtons), kept here so #setLockedByPause can drive their selected/enabled
        // state directly, regardless of whether a change originates from a click or from a global
        // SNT_PAUSED/TRACING_PAUSED transition (see SNT#pause/SNT#pauseTracing).
        private JToggleButton noTracingButton, manualTracingButton, interactiveTracingButton;

        // Whether a global SNT_PAUSED/TRACING_PAUSED state is currently forcing "No tracing" here (see #setLockedByPause).
        // While true, manualTracingButton/interactiveTracingButton are disabled - not just deselected - so the toolbar
        // can't show tracing as active while every click is actually a no-op (see #handleClick's busy/paused early-return,
        // which bails on the same two states)
        private boolean lockedByPause;
        // Space key tap-vs-hold state (see #getToggleTracingHoldPressAction()/ #getToggleTracingHoldReleaseAction()): a
        // quick press+release commits a permanent flip of tracingEnabled (like clicking the button); a press held past
        // SPACE_HOLD_THRESHOLD_MS previews "No tracing" for as long as it's held and snaps back on release. All 4 fields
        // below are only ever touched on the EDT, so no synchronization is needed despite the Timer involved
        private static final int SPACE_HOLD_THRESHOLD_MS = 200;
        // True from the first "pressed" KeyStroke event until the matching "released" one is processed. Guards against
        // OS key-repeat re-firing the press handler while the key stays down, and against a stray release (e.g. focus
        // lost mid-press) being processed twice
        private boolean spaceKeyDown;
        // Set once SPACE_HOLD_THRESHOLD_MS has elapsed while the key is still down: distinguishes a genuine hold from a
        // quick tap at release time, regardless of whether the hold actually changed anything (see #spaceHoldEngaged)
        private boolean spaceHoldThresholdReached;
        // Set only if the hold threshold was reached AND tracing was actually on at that point (so the preview actually
        // suspended it). Holding while already "No tracing" reaches the threshold but never sets this, matching the
        // pre-tap/hold behavior of that combination being a no-op either way (tap or hold)
        private boolean spaceHoldEngaged;
        // tracingEnabled's value at the moment the hold threshold was reached, so release can restore it exactly once
        // the preview ends
        private boolean tracingEnabledBeforeHold;
        private javax.swing.Timer spaceHoldThresholdTimer;
        // The Future for the A* search currently active (if any), so a Cancel button (if the viewer has
        // one; see Bvv#tracingStatusRow()) can stop it. Null when idle, or during manual tracing
        private volatile Future<?> currentSearchFuture;

        // Where the button went down, used by mouseReleased to decide whether this was a "click"
        // (see AbstractBigViewer#CLICK_MOVE_TOLERANCE_PX) rather than a drag (e.g. BVV's own rotate/pan).
        private Point pressPoint;

        // Alt/Shift as they stood at mousePressed, OR'd with mouseReleased's own modifiers in
        // handleClick(): chording a modifier key with a click is prone to the key coming up a moment
        // before the mouse button does, which would otherwise make AWT report it as already released
        // by the time mouseReleased(MouseEvent) fires, silently dropping a fork request (see #handleClick)
        private boolean pressAltDown, pressShiftDown;

        // Wall-clock time (System.currentTimeMillis()) until which trace clicks are deferred because a
        // recenter animation is either still running or has just finished (tiles for the new focal
        // region may still be streaming in). 0 (or already elapsed) means the scene is considered
        // settled. Only meaningful for viewers with a recenter-on-click behavior (currently just Bvv;
        // see Bvv#registerRecenterListener); left permanently at 0 otherwise
        protected volatile long tracingSettleUntilMs = 0;

        // Optional early release for the window above: when set and it returns true (e.g., the camera animation that
        // armed the window has delivered its final transform), the scene is considered settled even if
        // tracingSettleUntilMs has not elapsed. The time window then acts only as a hard cap
        protected volatile java.util.function.BooleanSupplier settleDone = null;
        /** The click that armed the current settle window; it is never dropped by it */
        protected volatile java.awt.event.MouseEvent settleArmedBy = null;

        /** Whether a camera transform is still pending, i.e., click positions cannot be resolved reliably yet */
        protected boolean isSceneSettling() {
            if (System.currentTimeMillis() >= tracingSettleUntilMs) return false;
            final java.util.function.BooleanSupplier done = settleDone;
            return done == null || !done.getAsBoolean();
        }

        protected AbstractTracer(final SNT snt) {
            if (snt == null || snt.getPathAndFillManager() == null) {
                throw new IllegalArgumentException("Tracer can only be initialized with a valid SNT instance");
            }
            menuTracer = this;
            addMouseListenerToDisplay(this);
        }

        @Override
        public void mousePressed(final MouseEvent e) {
            pressPoint = e.getPoint();
            pressAltDown = e.isAltDown();
            pressShiftDown = e.isShiftDown();
        }

        @Override
        public void mouseReleased(final MouseEvent e) {
            final Point start = pressPoint;
            pressPoint = null;
            if (start == null) return; // press wasn't seen by this listener; nothing to compare against
            if (!SwingUtilities.isLeftMouseButton(e)) return; // right-click opens the Edit Mode context menu
            if (start.distance(e.getPoint()) > CLICK_MOVE_TOLERANCE_PX) return; // a real drag, not a click
            handleClick(e);
        }

        /** Click-handling logic, formerly {@code mouseClicked(MouseEvent)}; see {@link #mouseReleased} */
        private void handleClick(final MouseEvent e) {
            if (!tracingEnabled) {
                return;
            }
            // tracingEnabled only reflects whether *this* viewer's own Start/Stop tracing toggle is on -
            // it knows nothing about SNT's global pause/busy state (Pause Tracing, Pause SNT, an I/O
            // op in flight, etc.), so without this check a paused/busy SNTUI was silently ignored and
            // clicks kept advancing the path underneath the "Tracing Paused"/"SNT Paused" canvas label.
            // Mirrors the busy/paused cases of InteractiveTracerCanvas#handleCanvasClick's switch.
            if (snt != null && snt.getUI() != null) {
                final int state = snt.getUI().getState();
                if (state == SNTUI.LOADING || state == SNTUI.SAVING
                        || state == SNTUI.TRACING_PAUSED || state == SNTUI.SNT_PAUSED) {
                    return;
                }
            }

            // AWT's click count keeps incrementing for any click that lands within the platform's multi-click
            // time/distance window of the previous one. Treating >=2 as "finish" ensures fast multiple clicking
            // does not silently fall through as ordinary tracing input
            if (e.getClickCount() >= 2) { // Path Finished
                if (computing) {
                    // A segment triggered by this same click sequence is still being traced in the background (every
                    // finish is preceded by a clickCount==1 event that itself extends the path). Defer instead of
                    // dropping: done() will finish once that segment lands, so the commit always sees a fully
                    // up-to-date tempPath
                    pendingFinish = true;
                    return;
                }
                finishPath();
                return;
            }
            if (computing) {
                return; // a segment is still being traced; ignore further clicks until it lands
            }

            if (e != settleArmedBy && isSceneSettling()) {
                // An animated camera transform is still interpolating (or has just finished but tiles for the new focal
                // region may still be streaming in): either Bvv's own ADAPTIVE recenter-on- click (see
                // Bvv#registerRecenterListener) or an externally-triggered jump such as flyTo()/a bookmark/a
                // seed/GuidedTutorial's rotate() (see #setViewerTransform, which arms this window for any of those).
                // Resolving a click's world position against a transform that's still moving would silently place a bad
                // node or miss a fork target, so the click is dropped instead; the status row (set by the recenter
                // listener, where applicable) already reads "Stabilizing..."
                BvvProfiler.count("click.dropped (settling)");
                showViewerBanner("Scene still stabilizing, please click again");
                return;
            }

            if (previousNode == null) {
                if (startNewPathBlocked()) return;

                confirmedSegmentSizes.clear(); // just in case of abnormal prior state
                updateUndoButtonState();

                // this is the first click: we are starting a new Path. Lock in the channel/frame (and, for A*,
                // the pixel data) for the whole path now, rather than re-checking on every segment, so a single
                // path can't silently span two channels if the user switches the active source mid-trace
                ensureActiveSourceSynced();
                final double[] cc1 = resolveClickWorldPosition(e);
                if (cc1 == null) return; // msg already displayed

                // Is this new starting node supposed to be a fork point on an existing path? OR'd with
                // the modifiers captured at mousePressed (see #pressAltDown/#pressShiftDown above)
                final boolean altDown = e.isAltDown() || pressAltDown;
                final boolean shiftDown = e.isShiftDown() || pressShiftDown;
                final boolean joiner_modifier_down = (renderingOptions.requireShiftToFork) ? shiftDown && altDown : altDown;

                if (!joiner_modifier_down) {
                    previousNode = new Path.PathNode(cc1);
                    previousForkPoint = null;
                    highlightClickedLocation(previousNode, false);
                    return;
                }

                beginFork(cc1);
                return;
            }

            // this is the second (or Nth) click: highlight it and trace the segment from the
            // previous click to here, forking off an existing path if the join modifier is down
            final double[] cc2 = resolveClickWorldPosition(e);
            if (cc2 == null) {
                return; // msg already displayed
            }
            final Path.PathNode currentNode = new Path.PathNode(cc2);
            highlightClickedLocation(currentNode, false);
            traceSegmentAsync(previousNode, currentNode, previousForkPoint);
            previousNode = currentNode;
            previousForkPoint = null; // reset fork point
        }

        /**
         * Resolves the mouse event to a calibrated (x,y,z) world position. Viewer-specific: BVV resolves
         * this via ray-max intensity picking with a focal-plane fallback ; BDV
         * resolves it directly from the orthographic slice cursor position .
         *
         * @param e the mouse event that triggered the click
         * @return calibrated world position, or {@code null} if it could not be resolved (a message has
         *         already been shown to the user in that case)
         */
        protected abstract double[] resolveClickWorldPosition(MouseEvent e);

        /**
         * Returns the path overlay used to preview/draw the in-progress {@code tempPath}, lazily
         * initializing it first if necessary.
         */
        protected abstract Bvv.PathOverlay ensurePathOverlay();

        /**
         * Returns the annotation overlay used to highlight clicked node locations, lazily initializing
         * it first if necessary.
         */
        protected abstract Bvv.AnnotationOverlay ensureTracingOverlay();

        /** Clears the click-highlight overlay's contents, if one has been initialized. No-op otherwise. */
        protected abstract void clearTracingOverlayContents();

        /** Disposes of the click-highlight overlay, if one has been initialized, and forgets it. */
        protected abstract void disposeTracingOverlay();

        /** Stops pending timers and searches, and disposes of the click-highlight overlay. Called on viewer disposal */
        protected void dispose() {
            if (spaceHoldThresholdTimer != null) {
                spaceHoldThresholdTimer.stop();
                spaceHoldThresholdTimer = null;
            }
            final Future<?> search = currentSearchFuture;
            if (search != null) search.cancel(true);
            disposeTracingOverlay();
        }

        /**
         * Refreshes the path overlay so a stale preview segment (from a just-discarded/finished path) is
         * no longer shown, if a path overlay has already been initialized. Deliberately does *not* force
         * lazy initialization (unlike {@link #ensurePathOverlay()}): if nothing has been drawn yet, there
         * is nothing to clear and no reason to instantiate the overlay machinery early.
         */
        protected void clearPathOverlayPreview() {
            // no-op by default
        }

        /**
         * Re-derives the pixel data, calibration, and channel/frame that A* search and path metadata
         * should use, from whichever source is currently "active" in the viewer's own source-selection
         * UI and the viewer's current timepoint. If the current source can't be resolved for any reason
         * (should not normally happen), this should leave whatever image data/channel/frame SNT already
         * had.
         */
        protected abstract void syncChannelFromActiveSource();

        // Identity of what the last full sync was done against. Skips re-reading pixel data when nothing changed
        private SourceAndConverter<?> syncedSource;
        private int syncedFrame = -1;
        private Object syncedData;
        private boolean syncedCrop;

        /** Full sync (pixel data, calibration, channel/frame) that also records what was synced against */
        protected final void forceSyncFromActiveSource() {
            syncChannelFromActiveSource();
            syncedSource = getCurrentSource();
            final int[] cf = peekActiveChannelFrame();
            syncedFrame = (cf == null) ? -1 : cf[1];
            syncedData = snt.getLoadedIterable();
            syncedCrop = snt.isMaterializedCrop();
        }

        /**
         * Runs the full sync only if the active source/timepoint, or the data held by SNT (e.g., a crop being
         * materialized or closed), changed since the last one. Cheap otherwise
         */
        protected final void ensureActiveSourceSynced() {
            if (snt == null) return;
            // Never swap data under a path being traced, or under a batch re-trace running on another channel/frame
            if (previousNode != null || computing) return;
            final SourceAndConverter<?> current = getCurrentSource();
            final int[] cf = peekActiveChannelFrame();
            if (current == null || cf == null) return;
            final int[] batchLock = snt.getBatchRetraceChannelFrame();
            if (batchLock != null && (batchLock[0] != cf[0] || batchLock[1] != cf[1])) return;
            if (current == syncedSource && cf[1] == syncedFrame && snt.getLoadedIterable() == syncedData
                    && snt.isMaterializedCrop() == syncedCrop) return;
            forceSyncFromActiveSource();
        }

        /**
         * Called when the active source or timepoint of the viewer changes. Only updates channel/frame (no pixel
         * access), so labels and path metadata are current. Pixel data is synced on demand, see
         * {@link #ensureActiveSourceSynced()}. Ignored while a path is being traced, while a batch re-trace is
         * locked to another channel/frame, or while a crop is materialized (its canvas owns channel/frame then)
         */
        protected final void onActiveSourceChanged() {
            if (snt == null || previousNode != null || computing || snt.isMaterializedCrop()) return;
            final int[] cf = peekActiveChannelFrame();
            if (cf == null) return;
            final int[] batchLock = snt.getBatchRetraceChannelFrame();
            if (batchLock != null && (batchLock[0] != cf[0] || batchLock[1] != cf[1])) return;
            snt.setChannelAndFrame(cf[0], cf[1]);
        }

        /**
         * Resolves what {@link #syncChannelFromActiveSource()} would set channel/frame to, without
         * mutating anything. Used to check whether starting a new path now would change the
         * channel/frame away from one a background batch re-trace is locked to.
         *
         * @return {@code {channel, frame}} (1-based), or null if the active source can't be resolved
         */
        protected abstract int[] peekActiveChannelFrame();

        /**
         * Updates a tracing status row (progress bar/label + Cancel button), if the viewer has one.
         * No-op by default; overridden by viewers that expose such UI
         *
         * @param busy    {@code true} while a search is ongoing; {@code false} to reset to idle
         * @param message short status text (ignored/cleared when {@code !busy})
         */
        protected void setTracingStatus(final boolean busy, final String message) {
            // no-op by default
        }

        /**
         * Notifies the viewer that the manual-vs-A* tracing mode was just toggled, so it can enable/
         * disable any UI that only makes sense for one mode (e.g. the status row/Cancel button, which
         * only apply to A* search). No-op by default; overridden by viewers with such UI (see
         */
        protected void onManualTraceModeChanged(final boolean manualTraceFlag) {
            // no-op by default
        }

        /**
         * Notifies the viewer that whether there is a confirmed segment available to undo has changed,
         * so it can enable/disable an Undo button. No-op by default; overridden by viewers with such UI
         *
         * @param hasUndo {@code true} if {@link #undoLastSegment()} would currently do something
         */
        protected void updateUndoButtonState(final boolean hasUndo) {
            // no-op by default
        }

        /**
         * Finds the rendered Path nearest a 3D world position, restricted to what's currently rendered
         * in this viewer's scene ({@link #getRenderedTrees()}) rather than every path in the whole
         * project. Used to auto-select the path a fork click is most likely aimed at, before running the
         * precise fork-point search scoped to just that one path.
         * <p>
         * When tree isolation is active ({@link SNT#isTreeIsolationActive()}), the isolated arbor is
         * favored: a path in another arbor only wins if it is closer by more than
         * {@link SNTPrefs#NEAREST_PATH_ISOLATION_BIAS}, so a pick that just grazes a neighboring structure
         * still resolves to the arbor already in focus
         *
         * @param worldPos calibrated (x,y,z) position to search from
         * @return the nearest rendered path, or {@code null} if nothing is currently rendered
         * @see #handleClick(MouseEvent) Mirrors {@code InteractiveTracerCanvas#selectNearestPathToMousePointer},
         */
        protected Path findNearestRenderedPath(final double[] worldPos) {
            final PointInImage wPos = SNTPoint.of(worldPos[0], worldPos[1], worldPos[2]);
            final boolean isolated = snt != null && snt.isTreeIsolationActive();
            final int isolatedID = isolated ? snt.getIsolatedTreeID() : -1;

            Path nearestOverall = null;
            double nearestOverallDistSq = Double.MAX_VALUE;
            Path nearestIsolated = null;
            double nearestIsolatedDistSq = Double.MAX_VALUE;
            for (final Tree tree : getInteractiveTrees()) {
                final boolean inIsolatedTree = isolated && tree.getTreeID() == isolatedID;
                for (final Path path : tree.list()) {
                    for (int i = 0; i < path.size(); i++) {
                        final Path.PathNode node = path.getNode(i);
                        final double distSq = node.distanceSquaredTo(wPos);
                        if (distSq < nearestOverallDistSq) {
                            nearestOverallDistSq = distSq;
                            nearestOverall = path;
                        }
                        if (inIsolatedTree && distSq < nearestIsolatedDistSq) {
                            nearestIsolatedDistSq = distSq;
                            nearestIsolated = path;
                        }
                    }
                }
            }
            if (!isolated || nearestIsolated == null) return nearestOverall;
            final double biasSq = SNTPrefs.NEAREST_PATH_ISOLATION_BIAS * SNTPrefs.NEAREST_PATH_ISOLATION_BIAS;
            return (nearestOverallDistSq * biasSq < nearestIsolatedDistSq) ? nearestOverall : nearestIsolated;
        }

        /**
         * Builds the G/Shift+G action: selects the rendered path nearest the current cursor position,
         * mirroring {@code InteractiveTracerCanvas#selectNearestPathToMousePointer} on the classic
         * canvas. No click is required, {@link #resolveClickWorldPosition} is called with a null event
         * since both viewer overrides resolve the live cursor position rather than one carried by a
         * {@link MouseEvent}
         *
         * @param addToExistingSelection {@code true} for Shift+G (add to selection), {@code false} for
         *        G (replace selection)
         * @see #findNearestRenderedPath(double[])
         */
        protected AbstractAction getSelectNearestPathAction(final boolean addToExistingSelection) {
            return new AbstractAction((addToExistingSelection) ? ContextMenuCommand.APPEND.label()
                    : ContextMenuCommand.GRAB.label()) {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    if (snt == null || snt.getPathAndFillManager().size() == 0) {
                        showViewerMessage("Nothing to select: There are no traced paths");
                        return;
                    }
                    selectNearestPath(resolveClickWorldPosition(null), addToExistingSelection);
                }
            };
        }

        /**
         * Builds the Alt+G/Shift+Alt+G action: removes the last selected path from the selection, or clears it
         *
         * @param clearAll {@code true} for Shift+Alt+G (select none), {@code false} for Alt+G (deselect last)
         * @see SNT#deselectLastPath()
         * @see SNT#selectNone()
         */
        protected AbstractAction getDeselectPathAction(final boolean clearAll) {
            return new AbstractAction((clearAll) ? ContextMenuCommand.SELECT_NONE.label()
                    : ContextMenuCommand.DESELECT_LAST.label()) {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    deselectPaths(clearAll);
                }
            };
        }

        /**
         * Deselects the last selected path, or all paths
         *
         * @param clearAll whether to clear the whole selection (true) or only its last path (false)
         */
        protected void deselectPaths(final boolean clearAll) {
            if (snt == null || snt.getPathAndFillManager().size() == 0) {
                showViewerMessage("Nothing to deselect: There are no traced paths");
            } else if (clearAll) {
                if (!snt.selectNone()) showViewerMessage("Nothing selected");
            } else if (snt.deselectLastPath() == null) {
                showViewerMessage("Nothing selected");
            }
        }

        /**
         * Selects the rendered path nearest to a position. The core of {@link #getSelectNearestPathAction(boolean)},
         * for callers (e.g., the context menu) that need a position captured earlier than the action's invocation
         *
         * @param worldPos the calibrated position, or null if it could not be resolved
         * @param addToExistingSelection whether to add to (true) or replace (false) the current selection
         */
        protected void selectNearestPath(final double[] worldPos, final boolean addToExistingSelection) {
            if (snt == null || snt.getPathAndFillManager().size() == 0) {
                showViewerMessage("Nothing to select: There are no traced paths");
                return;
            }
            if (worldPos == null) {
                showViewerMessage("Could not resolve cursor position");
                return;
            }
            final Path nearest = findNearestRenderedPath(worldPos);
            if (nearest == null) {
                showViewerMessage("No rendered paths near cursor");
                return;
            }
            snt.selectPath(nearest, addToExistingSelection);
            showViewerMessage(nearest.getName() + " selected");
        }

        /**
         * Converts a screen-space pixel radius into a world-space distance, using the scale of the
         * current viewer transform. Used to make on-screen "pick" tolerances (e.g. snapping to an
         * existing node to fork from) scale-invariant with respect to zoom.
         * <p>
         * Same technique as BvvUtils#colMagnitudes(AffineTransform3D): sum-of-squares of a
         * transform's linear part, applied to the viewer transform rather than a source transform.
         * BVV/BDV viewer transforms are similarity transforms (rotation + uniform scale), so the three
         * columns should agree closely; averaging them is a simplification, not an exact per-axis fix.
         * <p>
         * NB> this ignores perspective foreshortening (scale technically also depends on depth along
         * the camera axis in BVV). Good enough here because clicks are first centered onto the focal
         * plane (see {@code Bvv#registerRecenterListener}), where foreshortening is minimal
         *
         * @param screenPx the desired pick radius, in screen pixels
         * @return the equivalent world-space distance at the current zoom level, or {@code screenPx}
         *          unscaled if the viewer transform isn't available (should not normally happen)
         */
        protected double pickRadiusWorld(final double screenPx) {
            final AffineTransform3D t = getViewerTransform();
            if (t == null) return screenPx;
            double sumSq = 0;
            for (int r = 0; r < 3; r++)
                for (int c = 0; c < 3; c++) { final double v = t.get(r, c); sumSq += v * v; }
            final double screenPxPerWorldUnit = Math.sqrt(sumSq / 3.0);
            return (screenPxPerWorldUnit > 0) ? screenPx / screenPxPerWorldUnit : screenPx;
        }

        // Screen-space distance within which two fork-point candidates are considered equally close, in which
        // case the one nearer the click's depth (viewer Z) wins (see #findForkHit)
        private static final double FORK_POINT_TIE_TOLERANCE_SCREEN_PX = 3;

        private record ForkHit(Path path, int segStart, double t, double distPx, double absDz) {
            boolean isBetterThan(final ForkHit other) {
                if (other == null) return true;
                if (Math.abs(distPx - other.distPx) <= FORK_POINT_TIE_TOLERANCE_SCREEN_PX)
                    return absDz < other.absDz;
                return distPx < other.distPx;
            }
        }

        /**
         * Finds the point on any rendered path closest to a world position in viewer (screen) space,
         * i.e., ignoring depth along the viewing axis. Distances are in screen pixels
         *
         * @param worldPos calibrated (x,y,z) position
         * @param maxPx    maximum accepted distance, in screen pixels
         * @return the closest hit (segment start index and parametric position along that segment),
         *         or {@code null} if nothing is within {@code maxPx}
         */
        private ForkHit findForkHit(final double[] worldPos, final double maxPx) {
            final AffineTransform3D tf = getViewerTransform();
            if (tf == null) return null;
            final double[] c = new double[3];
            tf.apply(worldPos, c);
            ForkHit best = null;
            final double maxPxSq = maxPx * maxPx; // compare squared distances: sqrt only for actual candidates
            final double[] a = new double[3];
            final double[] b = new double[3];
            final double[] w = new double[3];
            for (final Tree tree : getInteractiveTrees()) {
                for (final Path path : tree.list()) {
                    if (!path.isActiveVersion() || path.size() == 0) continue;
                    Path.PathNode node = path.getNode(0);
                    w[0] = node.x; w[1] = node.y; w[2] = node.z;
                    tf.apply(w, a);
                    if (path.size() == 1) {
                        final double d2 = (a[0] - c[0]) * (a[0] - c[0]) + (a[1] - c[1]) * (a[1] - c[1]);
                        if (d2 <= maxPxSq) {
                            final ForkHit h = new ForkHit(path, 0, 0, Math.sqrt(d2), Math.abs(a[2] - c[2]));
                            if (h.isBetterThan(best)) best = h;
                        }
                        continue;
                    }
                    for (int i = 1; i < path.size(); i++) {
                        node = path.getNode(i);
                        w[0] = node.x; w[1] = node.y; w[2] = node.z;
                        tf.apply(w, b);
                        final double dx = b[0] - a[0];
                        final double dy = b[1] - a[1];
                        final double len2 = dx * dx + dy * dy;
                        double t = (len2 > 0) ? ((c[0] - a[0]) * dx + (c[1] - a[1]) * dy) / len2 : 0;
                        t = Math.max(0, Math.min(1, t));
                        final double ex = a[0] + t * dx - c[0];
                        final double ey = a[1] + t * dy - c[1];
                        final double d2 = ex * ex + ey * ey;
                        if (d2 <= maxPxSq) {
                            final double dz = Math.abs(a[2] + t * (b[2] - a[2]) - c[2]);
                            final ForkHit h = new ForkHit(path, i - 1, t, Math.sqrt(d2), dz);
                            if (h.isBetterThan(best)) best = h;
                        }
                        System.arraycopy(b, 0, a, 0, 3);
                    }
                }
            }
            return best;
        }

        private sc.fiji.snt.analysis.curation.PlausibilityMonitor liveMonitor() {
            final sc.fiji.snt.SNTUI ui = snt.getUI();
            if (ui == null) return null;
            final sc.fiji.snt.analysis.curation.PlausibilityMonitor m = ui.getPlausibilityMonitor();
            return (m != null && m.isEnabled()) ? m : null;
        }

        private void clearLiveCheckContext() {
            final sc.fiji.snt.SNTUI ui = snt.getUI();
            if (ui != null) ui.getPlausibilityMonitor().clearForkContext();
        }

        /**
         * Mirrors SNT's classic hooks (fork initiated + segment completed) for the first segment of a
         * new path: a forked segment already carries its parent path and branch point index
         */
        private void runLiveChecksOnFirstSegment(final Path first) {
            final sc.fiji.snt.analysis.curation.PlausibilityMonitor m = liveMonitor();
            if (m == null) return;
            final Path parent = first.getParentPath();
            if (parent == null) {
                m.clearForkContext();
                return;
            }
            m.onForkInitiated(parent, first.getBranchPointIndex());
            reportLiveWarnings(m.onSegmentCompleted(first));
        }

        /** Mirrors SNT's classic path finalization hook */
        private void runLiveChecksOnFinishedPath(final Path finished) {
            final sc.fiji.snt.analysis.curation.PlausibilityMonitor m = liveMonitor();
            if (m == null) return;
            if (finished.getParentPath() == null) {
                m.clearForkContext();
                return;
            }
            reportLiveWarnings(m.onPathFinalized(finished));
        }

        private void reportLiveWarnings(final java.util.List<sc.fiji.snt.analysis.curation.PlausibilityCheck.Warning> w) {
            if (w != null && !w.isEmpty()) showViewerBanner("Warning: " + w.getFirst().message());
        }

        /**
         * Commits {@code tempPath} to the Path Manager and resets tracing state. Called directly
         * from {@code mouseReleased} when no segment is in flight, or deferred from {@code done()}
         * (via {@code pendingFinish}) when a finish click arrived while one was still being traced.
         */
        private void finishPath() {
            // Nothing pending: ignore a stray finish click
            final boolean inProgress = previousNode != null || (tempPath != null && tempPath.size() > 0);
            if (!inProgress) return;

            // edge case: single click followed directly by finish, with no segment ever traced: tempPath
            // was never initialized, so build a fresh one-node path here
            if (tempPath == null) {
                tempPath = new Path(cal[0], cal[1], cal[2], calUnit);
            }
            // A single node is treated as a single-point soma
            if (tempPath.size() == 0 && previousNode != null) tempPath.addNode(previousNode);
            if (tempPath.size() == 1) tempPath.setSWCType(Path.SWC_SOMA);

            // tempPath's own canvasOffset defaults to (0,0,0): it is either the very first segment's
            // own Path object (SNT#runHeadlessTrace() already stamps that with activeCanvasPixelOffset,
            // but only as of when that segment completed) or later segments merged in via Path#add(),
            // which does not copy canvasOffset at all. Re-stamp here, from the live value, right before
            // committing, so this path renders correctly on the classic canvas (crop or not) regardless
            // of how many segments/clicks it took, or whether materialization changed state in between
            tempPath.setCanvasOffset(snt.getActiveCanvasPixelOffset());

            // Add path to path manager and reset, or fold onto a pending "Continue Extending" path
            if (toBeCombinedPath != null) {
                combineWithPendingPath(tempPath);
            } else {
                snt.getPathAndFillManager().addPath(tempPath);
                if (renderingOptions.activateFinishedPath) snt.selectPath(tempPath, false);
                showViewerMessage("Path finished");
                runLiveChecksOnFinishedPath(tempPath);
            }
            clearTracingOverlayContents();
            syncPathManagerList();
            tempPath = null;
            previousNode = null;
            confirmedSegmentSizes.clear();
            updateUndoButtonState();
        }

        /**
         * Appends {@code newSegment} directly onto {@link #toBeCombinedPath}'s last node instead of
         * registering it as an independent path, then clears {@link #toBeCombinedPath}. Mirrors
         * InteractiveTracerCanvas's "Continue Extending Path", restricted to the strict last-node case:
         * if the two don't meet there within {@link SNTPrefs#getBigViewerPickRadius()} of each other
         * (the same pick tolerance the Alt+Click fork gesture already uses), nothing is merged and
         * {@code newSegment} is registered as an ordinary standalone path instead, leaving the pending
         * path untouched either way
         *
         * @see #getExtendSelectedPathAction()
         */
        private void combineWithPendingPath(final Path newSegment) {
            final Path base = toBeCombinedPath;
            setToBeCombinedPath(null);
            final double dist = (newSegment.size() == 0) ? Double.MAX_VALUE
                    : base.lastNode().distanceTo(newSegment.getNode(0));
            final double tolerance = pickRadiusWorld(SNTPrefs.getBigViewerPickRadius());
            if (newSegment.size() < 2 || dist > tolerance) {
                snt.getPathAndFillManager().addPath(newSegment);
                if (renderingOptions.activateFinishedPath) snt.selectPath(newSegment, false);
                getGuiUtils().error((newSegment.size() < 2)
                        ? "Nothing traced to extend " + base.getName() + " with; kept as a separate path"
                        : String.format("Too far from %s's end (%.2f%s); kept as a separate path",
                                base.getName(), dist, calUnit));
                return;
            }
            base.add(newSegment);
            snt.getPathAndFillManager().resetListeners(base);
            snt.selectPath(base, false);
            showViewerMessage(base.getName() + " extended");
        }

        /**
         * Builds the Enter-key action: finishes the in-progress path, same as a double click, but
         * without the spurious node a double click's own first (clickCount==1) click would leave
         * behind. Deferred via {@code pendingFinish} if a segment is still being traced, exactly
         * like the click-based finish path.
         */
        protected AbstractAction getFinishPathAction() {
            return new AbstractAction("Finish Path") {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    if (!tracingEnabled) return;
                    if (computing) {
                        pendingFinish = true;
                        return;
                    }
                    finishPath();
                }
            };
        }

        /**
         * Builds the Escape-key action: discards the in-progress path (see {@link
         * #discardCurrentPath()}) without exiting tracing mode, so the user can immediately start a
         * new path.
         */
        protected AbstractAction getDiscardPathAction() {
            return new AbstractAction("Discard Path") {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    discardCurrentPath();
                }
            };
        }

        /**
         * Discards the current in-progress path: cancels any in-flight segment search, clears
         * {@code tempPath}/{@code previousNode} and the preview overlay, and resets the tracing
         * status row. Unlike {@link #exit()}, {@code tracingEnabled} is left untouched, so the user
         * stays in tracing mode and can start a new path right away. No-op if tracing is disabled
         * or there is nothing pending.
         */
        protected void discardCurrentPath() {
            if (!tracingEnabled) return;
            final boolean hadSomethingToDiscard = previousNode != null || (tempPath != null && tempPath.size() > 0);
            cancelCurrentSearch(); // no-op if idle; stops an in-flight A* search rather than orphaning it
            setToBeCombinedPath(null); // discard a pending "Continue Extending" request too, if any
            previousNode = null;
            tempPath = null;
            clearLiveCheckContext();
            pendingFinish = false;
            computing = false;
            confirmedSegmentSizes.clear();
            updateUndoButtonState();
            setTracingStatus(false, null);
            clearTracingOverlayContents();
            clearPathOverlayPreview(); // get rid of the stale preview segment
            if (hadSomethingToDiscard) showViewerMessage("Path discarded");
        }

        /**
         * Runs {@link SNT#manualTrace(SNTPoint, SNTPoint, PointInImage)} (or, for A*, {@link
         * SNT#autoTrace(SNTPoint, SNTPoint, PointInImage, SearchProgressCallback, java.util.function.Consumer)})
         * off the EDT and applies the result (stitching into {@code tempPath} and refreshing the
         * preview overlay) back on the EDT once done. Keeps the click handler itself non-blocking.
         * <p>
         * For A* search, also drives a tracing status row if the viewer has one (see {@link #setTracingStatus}):
         * a progress callback updates it roughly once a second and the {@link Future} handle captured on submission
         * lets {@link #cancelCurrentSearch()} stop a runaway search.
         */
        private void traceSegmentAsync(final Path.PathNode start, final Path.PathNode end,
                                       final PointInImage forkPoint) {
            computing = true;
            setTracingStatus(!manualTrace, "Tracing...");
            final SearchProgressCallback progress = new SearchProgressCallback() {
                @Override
                public void pointsInSearch(final SearchInterface source, final long inOpen, final long inClosed) {
                    setTracingStatus(true, String.format("Tracing... %,d nodes explored", inClosed));
                }

                @Override
                public void finished(final SearchInterface source, final boolean success) {
                    // no-op: done() below already handles completion/result application
                }

                @Override
                public void threadStatus(final SearchInterface source, final int currentStatus) {
                    // no-op
                }
            };
            new SwingWorker<Path, Void>() {
                @Override
                protected Path doInBackground() {
                    // NB: must use the headless autoTrace overload here, NOT autoTrace(start,end,forkPoint).
                    // The 3-arg overload is the *interactive* entry point (meant for SNTUI/2D-canvas tracing)
                    return (manualTrace)
                            ? snt.manualTrace(start, end, forkPoint)
                            : snt.autoTrace(start, end, forkPoint, progress, f -> currentSearchFuture = f);
                }

                @Override
                protected void done() {
                    computing = false;
                    final boolean cancelled = currentSearchFuture != null && currentSearchFuture.isCancelled();
                    currentSearchFuture = null;
                    setTracingStatus(false, null);
                    try {
                        final Path result = get();
                        if (result == null) {
                            if (cancelled) showViewerMessage("Search cancelled");
                            else showViewerBanner("Segment could not be traced (out of bounds?)");
                        } else if (tempPath == null) {
                            tempPath = result;
                            // Renders in the same selectedColor as toBeCombinedPath (see recolor()),
                            // so the in-progress segment visually pairs with the path it will extend
                            if (toBeCombinedPath != null) tempPath.setSelected(true);
                            pushConfirmedSegmentSize(result.size());
                            runLiveChecksOnFirstSegment(result);
                        } else {
                            final int sizeBefore = tempPath.size();
                            tempPath.add(result);
                            pushConfirmedSegmentSize(tempPath.size() - sizeBefore);
                        }
                        if (result != null) drawSegment(tempPath);
                    } catch (final Exception ex) {
                        showViewerBanner(java.util.Objects.toString(ex.getMessage(), ex.getClass().getSimpleName()));
                        SNTUtils.error("Error tracing segment", ex); // only displayed in debug mode
                    } finally {
                        // Honor a finish request that arrived while this segment was still in flight,
                        // regardless of whether it succeeded: the user's finish click should never be
                        // silently lost, and tempPath (even if this segment failed) still reflects
                        // whatever was successfully traced so far.
                        if (pendingFinish) {
                            pendingFinish = false;
                            finishPath();
                        }
                    }
                }
            }.execute();
        }

        /**
         * Cancels the A* search currently in flight (if any), via {@link Future#cancel(boolean)}.
         * {@code BiSearch}'s loop already checks for thread interruption, so this actually stops the
         * search. Has no effect during manual tracing (nothing to cancel) or when idle.
         */
        protected void cancelCurrentSearch() {
            final Future<?> f = currentSearchFuture;
            if (f != null) f.cancel(true);
        }

        /**
         * @return whether a path is currently in progress on this viewer, i.e. at least one click has
         *         landed (see {@link #handleClick(MouseEvent)}) but the path has not yet been finished
         *         (see {@link #finishPath()}) or discarded (see {@link #discardCurrentPath()}). Mirrors
         *         the same check {@link #finishPath()} and {@link #discardCurrentPath()} use internally
         *         to decide whether there is anything to commit/discard.
         */
        protected boolean isPathInProgress() {
            return previousNode != null || (tempPath != null && tempPath.size() > 0);
        }

        /**
         * Records the node count of a segment that was just auto-confirmed into {@code tempPath}, for
         * {@link #undoLastSegment()} to later pop. Mirrors {@code SNT#confirmedSegmentSizes}/{@code
         * SNT#confirmTemporary}, capped the same way at {@link SNTPrefs#MAX_UNDO_STEPS}.
         *
         * @param nodesAdded number of nodes the segment actually contributed to {@code tempPath}
         */
        private void pushConfirmedSegmentSize(final int nodesAdded) {
            confirmedSegmentSizes.push(nodesAdded);
            if (confirmedSegmentSizes.size() > SNTPrefs.MAX_UNDO_STEPS)
                confirmedSegmentSizes.removeLast(); // drop oldest
            updateUndoButtonState();
        }

        /**
         * Recomputes whether anything is currently available to undo and notifies the viewer (see
         * {@link #updateUndoButtonState(boolean)}). Safe to call at any time, including before any
         * undo-related UI exists.
         */
        protected void updateUndoButtonState() {
            updateUndoButtonState(!confirmedSegmentSizes.isEmpty());
        }

        /** @return whether {@link #undoLastSegment()} would currently do something */
        protected boolean canUndoSegment() {
            return tracingEnabled && !confirmedSegmentSizes.isEmpty();
        }

        /**
         * Undoes the most recently confirmed segment, one click at a time (single-step; no redo).
         * Ported from {@code SNT#undoLastSegment()}: pops the last segment's node count off {@link
         * #confirmedSegmentSizes} and removes that many trailing nodes from {@code tempPath}. If that
         * empties {@code tempPath} entirely (undone back to the very first point), this falls back to
         * {@link #discardCurrentPath()}, exactly as the classic 2D canvas cancels the whole path in
         * that case. No-op if tracing is disabled, nothing has been confirmed yet, or a segment is
         * currently being traced (undoing mid-search would race with {@code done()}).
         */
        protected void undoLastSegment() {
            if (!tracingEnabled) return;
            if (confirmedSegmentSizes.isEmpty()) {
                showViewerMessage("No segment to undo");
                return;
            }
            if (computing) {
                showViewerMessage("A segment is still being traced; please wait before undoing");
                return;
            }
            final int nodesToRemove = confirmedSegmentSizes.pop();
            for (int i = 0; i < nodesToRemove; i++)
                tempPath.removeNode(tempPath.size() - 1);

            if (tempPath.size() == 0) {
                // Undone back to the very first point: equivalent to discarding the path outright
                discardCurrentPath();
                return;
            }
            previousNode = new Path.PathNode(tempPath.lastNode());
            previousForkPoint = null;
            updateUndoButtonState();
            drawSegment(tempPath);
            showViewerMessage("Segment undone");
        }

        /**
         * Builds the undo action shared by an Undo button (if any) and the Cmd/Ctrl+Z hotkey.
         *
         * @see #undoLastSegment()
         */
        protected AbstractAction getUndoSegmentAction() {
            return new AbstractAction("Undo Last Segment") {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    undoLastSegment();
                }
            };
        }

        /**
         * Builds the "Continue Extending Path" action: marks the currently selected path as {@link #toBeCombinedPath},
         * so the next finished segment is appended onto its last node instead of being registered as a new path (see
         * #combineWithPendingPath). Mirrors InteractiveTracerCanvas's menu item of the same name
         */
        protected AbstractAction getExtendSelectedPathAction() {
            return new AbstractAction("Continue Extending Path") {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    if (snt == null || !snt.isTracingActive()) {
                        getGuiUtils().error("Tracing functions currently disabled.");
                        return;
                    }
                    if (!tracingEnabled) {
                        getGuiUtils().error("Enable tracing (manual or interactive) first.");
                        return;
                    }
                    if (previousNode != null || computing) {
                        getGuiUtils().error("Please finish or discard the current path first.");
                        return;
                    }
                    final Path activePath = snt.getSingleSelectedPath();
                    if (activePath == null) {
                        getGuiUtils().error(
                                "No path selected. Please select a single path to be extended.");
                        return;
                    }
                    setToBeCombinedPath(activePath);
                    showViewerMessage(activePath.getName() + ": click to extend, Enter to finish");
                }
            };
        }

        /**
         * Whether starting a new path is currently disallowed: a background A* batch re-trace is reading
         * this SNT instance's shared image-data fields, and the active channel/frame differs from the one
         * it uses. An error message is displayed in that case
         */
        private boolean startNewPathBlocked() {
            assert snt != null;
            // If a background A* batch re-trace is running (PathManagerUI's "Re-trace with A*..."),
            // its workers are reading this SNT instance's shared image-data fields concurrently.
            // Refuse to start a new path on a *different* channel/frame than the batch is using.
            // That would trigger the resync below and race with it
            final int[] batchLock = snt.getBatchRetraceChannelFrame();
            if (batchLock != null) {
                final int[] candidate = peekActiveChannelFrame();
                if (candidate == null || candidate[0] != batchLock[0] || candidate[1] != batchLock[1]) {
                    getGuiUtils().error("An A* batch re-trace is running on channel "
                            + batchLock[0] + " / frame " + batchLock[1] + ". Starting a new path on a "
                            + "different channel/frame is disabled until it finishes.");
                    return true;
                }
            }
            return false;
        }

        /**
         * Starts a new path forked off the rendered path closest to a (calibrated) position, or displays
         * an error if there is none
         */
        private void beginFork(final double[] cc1) {
            // Fork requested: resolve it *before* committing to starting a path at all. The fork modifier is an
            // explicit request to attach to an existing branch, so if that request can't be honored, the click should
            // be a clean no-op
            showViewerMessage("Forking...");
            // Fork point search happens in viewer (screen) space: depth along the viewing axis is ignored,
            // since the picked 3D position (slice cursor in BDV, ray-max in BVV) rarely lies exactly on the
            // path that is visibly under the cursor. A 3D distance would reject such clicks
            final ForkHit hit = findForkHit(cc1, SNTPrefs.getBigViewerPickRadius());
            if (hit == null) {
                getGuiUtils().error(String.format("<html>No rendered path within %.0f pixels of the cursor."
                        + "<br>Move closer to the path you want to branch off.</html>",
                        SNTPrefs.getBigViewerPickRadius()), "No Fork Point Found");
                return;
            }
            final Path nearestPath = hit.path();

            // Fork point found: only now commit to starting the path
            snt.selectPath(nearestPath, false);
            previousNode = new Path.PathNode(cc1);
            highlightClickedLocation(previousNode, true);
            // Materialize the closest position on the path's line segments as a real node, so that the
            // branch point is geometrically accurate even when waypoints are sparse
            if (hit.t() <= 1e-6) {
                previousForkPoint = nearestPath.getNode(hit.segStart());
            } else if (hit.t() >= 1 - 1e-6) {
                previousForkPoint = nearestPath.getNode(hit.segStart() + 1);
            } else {
                final Path.PathNode n1 = nearestPath.getNode(hit.segStart());
                final Path.PathNode n2 = nearestPath.getNode(hit.segStart() + 1);
                final double t = hit.t();
                nearestPath.insertNode(hit.segStart() + 1, new PointInImage(n1.x + t * (n2.x - n1.x),
                        n1.y + t * (n2.y - n1.y), n1.z + t * (n2.z - n1.z)));
                previousForkPoint = nearestPath.getNode(hit.segStart() + 1);
                syncOverlays(); // so the new node is reflected next repaint, not just on the next full sync
            }
        }

        /**
         * Builds the "Fork at nearest point" action for a position captured earlier than the action's
         * invocation (e.g., where the context menu was opened). Same outcome as an Alt+Click while tracing
         *
         * @param worldPos the calibrated position, or null if it could not be resolved
         */
        protected AbstractAction getForkAction(final double[] worldPos) {
            return new AbstractAction(ContextMenuCommand.FORK.label()) {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    if (snt == null || !snt.isTracingActive() || !tracingEnabled) {
                        getGuiUtils().error("Tracing functions currently disabled.");
                        return;
                    }
                    if (previousNode != null || computing) {
                        getGuiUtils().error("Please finish or discard the current path first.");
                        return;
                    }
                    if (worldPos == null) {
                        showViewerMessage("Could not resolve cursor position");
                        return;
                    }
                    if (startNewPathBlocked()) return;
                    confirmedSegmentSizes.clear();
                    updateUndoButtonState();
                    ensureActiveSourceSynced();
                    beginFork(worldPos);
                }
            };
        }

        private void highlightClickedLocation(final Path.PathNode node, final boolean highlightAsForkPoint) {
            // Bdv returns null here (bookmarks use their own color cycle)
            final Color base = (getDefaultMarkerColor() != null) ? getDefaultMarkerColor() : Color.YELLOW;
            ensureTracingOverlay().addAnnotation(node,
                    (highlightAsForkPoint) ? getDefaultMarkerSize() * 2 : getDefaultMarkerSize(),
                    (highlightAsForkPoint) ? SNTColor.contrastHueColor(base, Color.BLACK) : base);
        }

        private void drawSegment(final Path segment) {
            final Tree tree = new Tree();
            tree.add(segment);
            //color will be set to getDefaultMarkerColor()
            ensurePathOverlay().updatePaths(tree);
        }

        protected void exit() {
            cancelCurrentSearch(); // stops active A* search if any
            setToBeCombinedPath(null);
            previousNode = null;
            tempPath = null;
            computing = false;
            pendingFinish = false;
            confirmedSegmentSizes.clear();
            updateUndoButtonState();
            setTracingStatus(false, null);
            disposeTracingOverlay();
            clearPathOverlayPreview(); // get rid of temp path
        }

        /**
         * @return the action for the manual/interactive tracing-mode buttons ("No tracing" has its own
         *         {@link #getDisableTracingAction()}). With the three buttons now in a real, mutually-
         *         exclusive {@link ButtonGroup} (see {@link #installTracingModeButtons}), this action only
         *         ever fires when {@code manualTraceFlag}'s button is newly selected - a radio button that
         *         is already selected does not re-fire on click - so unlike the old none-selected-allowed
         *         group, there is no "turn off" branch to handle here anymore.
         */
        protected AbstractAction getToggleAction(final boolean manualTraceFlag) {
            return new AbstractAction("Start/Stop tracing") {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {

                    final AbstractButton button = (e.getSource() instanceof AbstractButton) ? (AbstractButton) e.getSource() : null;
                    tracingEnabled = true;
                    AbstractTracer.this.manualTrace = manualTraceFlag;

                    onManualTraceModeChanged(manualTraceFlag);

                    final boolean sntAware = snt != null && snt.getPathAndFillManager() != null;
                    final boolean tracingPossible = manualTraceFlag || (sntAware && snt.accessToValidImageData());
                    final String tracingDescription = (manualTraceFlag) ? "Manual tracing" : "Semi-automated tracing";

                    if (!tracingPossible) {
                        getGuiUtils().error(tracingDescription + " is not available.");
                        tracingEnabled = false;
                        AbstractTracer.this.manualTrace = true;
                        if (button != null) button.setEnabled(false);
                        if (noTracingButton != null) noTracingButton.setSelected(true);
                    } else {
                        showViewerMessage(tracingDescription + " enabled");
                    }
                }
            };
        }

        /** @return the action for the "No tracing" button; see {@link #disableTracing()}. */
        protected AbstractAction getDisableTracingAction() {
            return new AbstractAction("No tracing") {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    if (snt != null && !snt.isTracingActive()) {
                        getGuiUtils().error(
                                "<HTML>SNT is currently paused.<br>" +
                                        "Use <i>Quick Toggles</i> or the right-click menu to resume tracing functions.");
                    }
                    disableTracing();
                }
            };
        }

        /**
         * Turns tracing-by-click off: prompts to finish/discard an unfinished path (if any), then runs
         * {@link #exit()}'s bookkeeping. No-op if tracing is already off. Shared by
         * {@link #getDisableTracingAction} and {@link #setLockedByPause}, so a global pause disables
         * tracing exactly the same way clicking "No tracing" would.
         */
        private void disableTracing() {
            if (!tracingEnabled) return;
            tracingEnabled = false;
            if (isPathInProgress()) { // includes a lone first node (previousNode set, tempPath still empty)
                final int ans = getGuiUtils()
                        .yesNoDialog("An unfinished path exists. Would you like to finish it?", "Unfinished Path",
                        "Yes. Finish Path", "No. Discard Path");
                if (ans == JOptionPane.YES_OPTION) {
                    finishPath();
                } else if (ans == JOptionPane.NO_OPTION) {
                    discardCurrentPath();
                }
            }
            exit();
            showViewerMessage("Tracing disabled");
        }

        /**
         * @return the action bound to Space's key-down in Bdv/Bvv. Doesn't act immediately: starts a
         *         {@value #SPACE_HOLD_THRESHOLD_MS}ms timer to tell a quick tap from a genuine hold
         *         (decided at key-up by {@link #getToggleTracingHoldReleaseAction()}) - a tap commits
         *         a permanent flip of {@code tracingEnabled} (like clicking the button), a hold past
         *         the threshold previews "No tracing" for as long as it's held (mirrors the classic
         *         canvas's own hold-Space-to-pan convention, see {@code
         *         InteractiveTracerCanvas#mousePressed}) and snaps back on release. No-op (repeated
         *         OS key-repeat "pressed" events while already down are ignored) if a press is
         *         already in progress.
         */
        protected AbstractAction getToggleTracingHoldPressAction() {
            return new AbstractAction("Toggle/suspend tracing (Space)") {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    if (spaceKeyDown) return; // OS key-repeat while already held; ignore
                    spaceKeyDown = true;
                    spaceHoldThresholdReached = false;
                    spaceHoldEngaged = false;
                    spaceHoldThresholdTimer = new javax.swing.Timer(SPACE_HOLD_THRESHOLD_MS, ev -> {
                        spaceHoldThresholdReached = true;
                        if (tracingEnabled) {
                            // Only a hold starting from a tracing mode has anything to preview; a
                            // hold starting from "No tracing" is left a no-op, same as before tap
                            // detection existed
                            spaceHoldEngaged = true;
                            tracingEnabledBeforeHold = true;
                            setTracingActiveForHold(false);
                        }
                    });
                    spaceHoldThresholdTimer.setRepeats(false);
                    spaceHoldThresholdTimer.start();
                }
            };
        }

        /**
         * @return the action bound to Space's key-up. Stops the pending threshold timer (see {@link
         *         #getToggleTracingHoldPressAction()}) and either restores the pre-hold state (if the
         *         threshold was reached and actually engaged a preview), does nothing (threshold
         *         reached but nothing was previewed - a hold that started from "No tracing"), or, for
         *         a quick tap (threshold never reached), commits a permanent flip of {@code
         *         tracingEnabled}. The permanent-flip branch is a no-op (with a status message,
         *         instead of {@link #getToggleAction(boolean)}'s blocking error dialog) if turning
         *         tracing on isn't currently possible. No-op overall if no press was seen (e.g. focus
         *         was lost mid-press, so this release has no matching press).
         */
        protected AbstractAction getToggleTracingHoldReleaseAction() {
            return new AbstractAction("Commit/resume tracing state (Space)") {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    if (!spaceKeyDown) return;
                    spaceKeyDown = false;
                    if (spaceHoldThresholdTimer != null) {
                        spaceHoldThresholdTimer.stop();
                        spaceHoldThresholdTimer = null;
                    }
                    if (spaceHoldThresholdReached) {
                        if (spaceHoldEngaged) {
                            spaceHoldEngaged = false;
                            setTracingActiveForHold(tracingEnabledBeforeHold);
                        }
                        // else: was held while already "No tracing" - stays a no-op
                        return;
                    }
                    // Quick tap: commit a permanent flip
                    if (!tracingEnabled) {
                        final boolean sntAware = snt != null && snt.getPathAndFillManager() != null;
                        final boolean tracingPossible = manualTrace || (sntAware && snt.accessToValidImageData());
                        if (!tracingPossible) {
                            showViewerMessage("Tracing not available");
                            return;
                        }
                    }
                    setTracingActiveForHold(!tracingEnabled);
                }
            };
        }

        /**
         * Shared by {@link #getToggleTracingHoldPressAction()}/{@link
         * #getToggleTracingHoldReleaseAction()}: applies {@code active} to {@link #tracingEnabled}
         * ({@code AbstractTracer}'s own field, not the button-driven flow), the extend-path button,
         * the tracing-mode {@link ButtonGroup}'s selection, and a status message - without any of
         * {@link #getToggleAction(boolean)}/{@link #disableTracing()}'s prompting or {@link #exit()}
         * bookkeeping, since both the tap and the hold-preview paths bypass that heavier flow.
         */
        private void setTracingActiveForHold(final boolean active) {
            tracingEnabled = active;
            if (active) {
                final JToggleButton modeButton = (manualTrace) ? manualTracingButton : interactiveTracingButton;
                if (modeButton != null) modeButton.setSelected(true);
                showViewerMessage("Tracing mode active");
            } else {
                if (noTracingButton != null) noTracingButton.setSelected(true);
                showViewerMessage("Panning mode active");
            }
        }

        /**
         * Wires the three mutually-exclusive tracing-mode buttons built by the viewer's own toolbar code
         * (e.g. {@code Bvv#sntToolbar}/{@code Bdv#sntAnnotationsCard}) into this tracer, so
         * {@link #setLockedByPause} can drive their selected/enabled state directly. Call once, right
         * after adding the buttons to their {@link ButtonGroup}.
         *
         * @param noTracing   the "No tracing" button; selected whenever {@code tracingEnabled} is false
         * @param manual      the manual-tracing button (see {@link #getToggleAction(boolean)} with {@code true})
         * @param interactive the interactive/auto-tracing button (see {@link #getToggleAction(boolean)} with {@code false})
         */
        protected void installTracingModeButtons(final JToggleButton noTracing, final JToggleButton manual,
                                                   final JToggleButton interactive) {
            this.noTracingButton = noTracing;
            this.manualTracingButton = manual;
            this.interactiveTracingButton = interactive;
        }

        /**
         * Enables tracing exactly as {@link #getToggleAction(boolean)}'s own toolbar button would, for callers outside
         * the toolbar itself (see {@link AbstractBigViewer#enableTracing(boolean)}).
         *
         * @param manual as in {@link #getToggleAction(boolean)}
         */
        protected void enableTracingExternally(final boolean manual) {
            getToggleAction(manual).actionPerformed(
                    new java.awt.event.ActionEvent(this, java.awt.event.ActionEvent.ACTION_PERFORMED, null));
            if (tracingEnabled) { // false if the action above bailed (e.g. no image data for A*)
                final JToggleButton modeButton = manual ? manualTracingButton : interactiveTracingButton;
                if (modeButton != null) modeButton.setSelected(true);
            }
        }
        
        /**
         * Sets (or clears) {@link #toBeCombinedPath}: pending from "Continue Extending Path" (see
         * {@link #getExtendSelectedPathAction()}) until consumed or canceled (successful combine, fallback to a
         * standalone path, or discard)
         */
        private void setToBeCombinedPath(final Path path) {
            toBeCombinedPath = path;
        }

        /**
         * Locks/unlocks this viewer's tracing-mode buttons to "No tracing", in response to a global
         * SNT_PAUSED/TRACING_PAUSED transition (see {@code SNT#pause(boolean, boolean)}/
         * {@code SNT#pauseTracing(boolean, boolean)}) - the Bvv/Bdv counterpart of
         * {@code SNT#setCanvasLabelAllPanes}'s "Tracing Paused"/"SNT Paused" canvas label for the classic
         * canvas. While locked: tracing is turned off exactly as {@link #getDisableTracingAction} would
         * (prompting to finish/discard an unfinished path first), and the manual/interactive buttons are
         * disabled outright - not just deselected - so the user can't click straight back into a state the
         * toolbar would then be lying about (every click is a no-op while paused; see #handleClick's own
         * busy/paused early-return, which bails on these same two states). Unlocking re-enables the
         * buttons but leaves "No tracing" selected by design: whichever mode was active before the pause
         * is <b>not</b> auto-restored - the user re-picks it explicitly.
         *
         * @param locked whether a global pause is currently in effect
         */
        protected void setLockedByPause(final boolean locked) {
            if (locked == lockedByPause) return;
            lockedByPause = locked;
            if (locked) {
                disableTracing(); // no-op if already off; otherwise same prompt+exit as the button itself
                if (noTracingButton != null) noTracingButton.setSelected(true);
                if (manualTracingButton != null) manualTracingButton.setEnabled(false);
                if (interactiveTracingButton != null) interactiveTracingButton.setEnabled(false);
            } else {
                if (manualTracingButton != null) manualTracingButton.setEnabled(true);
                if (interactiveTracingButton != null) interactiveTracingButton.setEnabled(true);
                // "No tracing" stays selected here: no auto-restore of the pre-pause mode
            }
        }

    }
}
