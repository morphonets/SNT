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

package sc.fiji.snt;

import com.formdev.flatlaf.FlatClientProperties;
import com.formdev.flatlaf.extras.FlatSVGIcon;
import ij.ImageListener;
import ij.ImagePlus;
import net.imglib2.RandomAccessibleInterval;
import ij.gui.ImageCanvas;
import ij.gui.ImageWindow;
import ij.measure.Calibration;
import ij.plugin.frame.Recorder;
import ij.process.ImageStatistics;
import ij3d.Content;
import ij3d.ContentConstants;
import ij3d.Image3DUniverse;
import ij3d.ImageWindow3D;
import org.apache.commons.lang3.StringUtils;
import org.scijava.command.Command;
import org.scijava.command.CommandModule;
import org.scijava.command.CommandService;
import sc.fiji.snt.analysis.ColorMapper;
import sc.fiji.snt.analysis.SNTTable;
import sc.fiji.snt.analysis.TreeStatistics;
import sc.fiji.snt.analysis.curation.PlausibilityCheck;
import sc.fiji.snt.analysis.curation.PlausibilityMonitor;
import sc.fiji.snt.analysis.sholl.ShollUtils;
import sc.fiji.snt.event.SNTEvent;
import sc.fiji.snt.gui.*;
import sc.fiji.snt.gui.DemoRunner.Demo;
import sc.fiji.snt.gui.IconFactory.GLYPH;
import sc.fiji.snt.gui.cmds.*;
import sc.fiji.snt.hyperpanes.MultiDThreePanes;
import sc.fiji.snt.io.*;
import sc.fiji.snt.plugin.*;
import sc.fiji.snt.seed.SeedOverlayBigViewerHandler;
import sc.fiji.snt.tracing.auto.AutoTraceConfig;
import sc.fiji.snt.util.*;
import sc.fiji.snt.viewer.AbstractBigViewer;
import sc.fiji.snt.viewer.RegionSelector;
import sc.fiji.snt.viewer.Bdv;
import sc.fiji.snt.viewer.Bvv;
import sc.fiji.snt.viewer.Viewer3D;

import javax.swing.*;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;
import javax.swing.event.ChangeListener;
import javax.swing.event.PopupMenuEvent;
import javax.swing.event.PopupMenuListener;
import java.awt.*;
import java.awt.event.*;
import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.List;
import java.util.Map.Entry;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Implements SNT's main dialog.
 *
 * @author Tiago Ferreira
 */
public class SNTUI extends JDialog {

    static { net.imagej.patcher.LegacyInjector.preinit(); } // required for _every_ class that imports ij. classes

    /* UI */
    private JCheckBox showPathsSelected;
    private JPanel showPathsSelectedRow; // required by updateMaterializationDependentControls()
    private static final int DEFAULT_NEARBY_ZSLICES = 3; // partsNearbyCSpinner's out-of-the-box value
    protected CheckboxSpinner partsNearbyCSpinner;
    protected JCheckBox useSnapWindow;
    private JPanel tracingOptionsPanel; // required by updateMaterializationDependentControls()
    private JCheckBox onlyActiveCTposition;
    private JLabel activeCTposBadge; // See updateActiveCTposBadge()
    protected JSpinner snapWindowXYsizeSpinner;
    protected JSpinner snapWindowZsizeSpinner;
    private JToggleButton showOrHidePathList;
    private JToggleButton showOrHideFillList = new JToggleButton(); // must be initialized
    private JMenuItem quitMenuItem;
    private JLabel statusText;
    private JLabel statusBarText;
    private JButton keepSegment;
    private JButton junkSegment;
    private JButton completePath;
    private JButton rebuildCanvasButton;
    private JCheckBox debugCheckBox;
    private JCheckBox canvasCheckBox;
    private JPanel canvasCheckBoxRow; // see rowWithCropBadge()
    private JButton workspaceIndicator;
    private JSpinner assignDiameterSpinner;
    private JCheckBox assignDiameterCheckBox;
    private JButton assignDiameterResetButton;
    private JCheckBox confirmTemporarySegmentsCheckbox;
    private JRadioButtonMenuItem standardTracingRbmi;

    // UI controls for auto-tracing
    private JComboBox<String> searchAlgoChoice;
    private JPanel aStarPanel;
    private JCheckBox aStarCheckBox;
    private JLabel algorithmChoiceLabel; // searchAlgoChoice trailing label; see applyBvvControlRestrictions()/StreamState
    private SigmaPalette sigmaPalette;
    private JTextArea settingsArea;
    private JRadioButtonMenuItem autoRbmi;

    // UI controls for CT data source
    private final JPanel sourcePanel;

    // UI controls for loading  on 'secondary layer'
    private JCheckBox secLayerActivateCheckbox;
    private JButton secLayerActionButton;
    private CheckboxSpinner secLayerImgOverlayCSpinner;

    // Options buttons kept the same width across "Main" tab rows for visual alignment; see buildDialog()
    private JButton aStarOptionsButton;
    private JButton renderingFilterOptionsButton;
    private JButton pathColorsOptionsButton;

    // UI controls promoted from Options tab
    private JCheckBox diametersCheckBox; // used for quick-toggle access
    private final JPanel optionsPanel; // Options tab group holding diametersCheckBox and its sub-panels. //
    private JSpinner transparencyOutOfBoundsSpinner; // focused by renderingOptionsButton()'s "Adjust Out-of-Plane Opacity..." 

    private final SNTCommandFinder commandFinder;
    private ActiveWorker activeWorker;
    // Worker registered by long-running CommonDynamicCmd subclasses, see registerActiveCmdWorker()
    private SwingWorker<?, ?> activeCmdWorker;
    private volatile Runnable abortHook;
    private volatile int currentState = -1;

    private final PlausibilityMonitor plausibilityMonitor;
    private final CurationManager curationManager;
    private JDialog ontologyBrowserDialog;

    protected SNT plugin;
    protected GuiUtils guiUtils;
    private PathAndFillManager pathAndFillManager;
    private final PathManagerUI pmUI;
    private final FillManagerUI fmUI;
    private final BookmarkManager bookmarkManager;
    private final SeedManager seedManager;
    private final NotesUI notesui;
    private final DelineationsManager delineationsManager;
    /* Reconstruction Viewer */
    protected Viewer3D recViewer;
    protected Frame recViewerFrame;
    private JButton openRecViewer;

    /* SciView */
    protected SciViewSNT sciViewSNT;
    private JButton openSciView;
    private JButton svSyncPathManager;

    /* AbstractBigViewers */
    protected Bvv bvvSNT;
    private AbstractBigViewer lastActiveViewer;
    protected Bdv bdvSNT;
    /** Bridges SeedOverlay into bvvSNT/bdvSNT's AnnotationOverlay; see setBvvOnEDT/setBdvOnEDT */
    private SeedOverlayBigViewerHandler bvvSeedHandler;
    private SeedOverlayBigViewerHandler bdvSeedHandler;

    /**
     * Returns the {@link AbstractBigViewer} (BVV or BDV) currently tethered to this UI, in
     * particular, Stream mode's own viewer or {@code null} if neither is open.
     */
    public AbstractBigViewer getActiveBigViewer() {
        // With both viewers open, the most recently activated one (see setBvvOnEDT/setBdvOnEDT)
        final AbstractBigViewer last = lastActiveViewer;
        if (last != null && !last.isDisposed() && (last == bvvSNT || last == bdvSNT)) return last;
        return (bvvSNT != null) ? bvvSNT : bdvSNT;
    }

    /** @return all tethered Bvv/Bdv viewers (zero, one or two), for operations that must reach every open viewer */
    public java.util.List<AbstractBigViewer> getOpenBigViewers() {
        final java.util.List<AbstractBigViewer> viewers = new java.util.ArrayList<>(2);
        if (bvvSNT != null && !bvvSNT.isDisposed()) viewers.add(bvvSNT);
        if (bdvSNT != null && !bdvSNT.isDisposed()) viewers.add(bdvSNT);
        return viewers;
    }

    /** Flags a viewer as the one the user is currently working with (matters when both Bvv and Bdv are open) */
    private void setLastActiveViewer(final AbstractBigViewer viewer) {
        if (viewer == null || lastActiveViewer == viewer) return;
        lastActiveViewer = viewer;
        syncBookmarksTabContent();
    }

    /**
     * Bvv/Bdv counterpart of {@link sc.fiji.snt.SNT#setCanvasLabelAllPanes(String)}'s "Tracing
     * Paused"/"SNT Paused" canvas label: locks/unlocks whichever of {@link #bvvSNT}/{@link #bdvSNT}
     * is currently attached out of tracing-by-click, in response to a global SNT_PAUSED/TRACING_PAUSED
     * transition (see {@code SNT#pause(boolean, boolean)}/{@code SNT#pauseTracing(boolean, boolean)},
     * which call this right alongside their own {@code setCanvasLabelAllPanes} calls). No-op for
     * whichever of the two is null (at most one is ever attached at a time).
     *
     * @param locked whether a global pause is currently in effect
     */
    void setBigViewersLockedByPause(final boolean locked) {
        if (bvvSNT != null) bvvSNT.setTracingLockedByPause(locked);
        if (bdvSNT != null) bdvSNT.setTracingLockedByPause(locked);
    }

    /** Displays a banner over every open Bvv/Bdv canvas (e.g., to confirm a global state change) */
    private void showBigViewersBanner(final String msg) {
        for (final AbstractBigViewer v : getOpenBigViewers()) v.showViewerBanner(msg);
    }

    /** Bvv/Bdv counterpart of {@link SNT#enableEditMode(boolean)}: (de)activates their Edit Mode interaction layer */
    void setBigViewersEditMode(final boolean enabled) {
        for (final AbstractBigViewer v : getOpenBigViewers()) v.onSntEditModeChanged(enabled);
    }

    /** @return whether a Bvv/Bdv other than {@code viewer} is still open and in Edit Mode */
    public boolean isOtherBigViewerEditing(final AbstractBigViewer viewer) {
        for (final AbstractBigViewer v : getOpenBigViewers()) {
            if (v != viewer && v.isEditModeEnabled()) return true;
        }
        return false;
    }

    /** Re-renders the edited path in Bvv/Bdv after in-place changes made elsewhere (e.g., by the tracing canvas) */
    void refreshBigViewersEditedPath() {
        for (final AbstractBigViewer v : getOpenBigViewers()) v.onSntEditedPathModified();
    }

    /** Updates the active-node markers of Bvv/Bdv, except {@code source}, after the active node has changed */
    void refreshBigViewersActiveNode(final AbstractBigViewer source) {
        for (final AbstractBigViewer v : getOpenBigViewers()) {
            if (v != source) v.onSntActiveNodeChanged();
        }
    }

    /** Notifies Bvv/Bdv that the path being edited has changed while in Edit Mode */
    void refreshBigViewersEditNodes() {
        for (final AbstractBigViewer v : getOpenBigViewers()) v.onSntEditingPathChanged();
    }

    /**
     * Swaps the "Bookmarks" tab's content between this UI's own {@link BookmarkManager} panel
     * (Standard mode, or Stream mode with no active viewer) and the active {@link AbstractBigViewer}'s
     * own marker-manager panel (Stream mode, once a viewer has attached). Called whenever the active
     * viewer changes (see {@link #setBvvOnEDT}/{@link #setBdvOnEDT}), so the tab always reflects
     * whichever {@link BookmarkManager} instance is currently relevant.
     */
    private void syncBookmarksTabContent() {
        final JTabbedPane tp = getJTabbedPaneAddedToContentPane();
        final int idx = InternalUtils.getTabIndex(tp, "Bookmarks");
        if (idx == -1) return;
        final JPanel content = resolveActiveBookmarkManager().getPanel();
        if (tp.getComponentAt(idx) != content) {
            tp.setComponentAt(idx, content);
        }
    }

    /**
     * Resolves whichever {@link BookmarkManager} is currently relevant: the active viewer's marker manager (Stream mode,
     * once its frame exists) or this UI's own {@link #bookmarkManager} otherwise. The viewer's manager is created
     * lazily on first access (see {@link AbstractBigViewer#getMarkerManager()})
     */
    private BookmarkManager resolveActiveBookmarkManager() {
        final AbstractBigViewer activeViewer = getActiveBigViewer();
        return (plugin.isStreamMode() && activeViewer != null && activeViewer.getViewerFrame() != null)
                ? activeViewer.getMarkerManager() : bookmarkManager;
    }

    private final GuiListener listener;

    /* These are the states that the UI can be in: */
    /**
     * Flag specifying that image data is available and the UI is not waiting on any
     * pending operations, thus 'ready to trace'
     */
    public static final int READY = 0;
    static final int WAITING_TO_START_PATH = READY; /* legacy flag */
    static final int PARTIAL_PATH = 1;
    static final int SEARCHING = 2;
    static final int QUERY_KEEP = 3;
    public static final int RUNNING_CMD = 4;
    static final int CACHING_DATA = 5;
    static final int FILLING_PATHS = 6;
    static final int CALCULATING_HESSIAN_I = 7;
    static final int CALCULATING_HESSIAN_II = 8;
    public static final int WAITING_FOR_SIGMA_POINT_I = 9;
    //static final int WAITING_FOR_SIGMA_POINT_II = 10;
    static final int WAITING_FOR_SIGMA_CHOICE = 11;
    /**
     * Flag specifying UI is currently waiting for a save operation to conclude.
     */
    public static final int SAVING = 12;
    /** Flag specifying UI is currently waiting for I/0 operations to conclude */
    public static final int LOADING = 13;
    /** Flag specifying UI is currently waiting for fitting operations to conclude */
    public static final int FITTING_PATHS = 14;
    /**Flag specifying UI is currently waiting for user to edit a selected Path */
    public static final int EDITING = 15;
    /**
     * Flag specifying all SNT are temporarily disabled (all user interactions are
     * waived back to ImageJ)
     */
    public static final int SNT_PAUSED = 16;
    /**
     * Flag specifying tracing functions are (currently) disabled. Tracing is
     * disabled when the user chooses so or when no valid image data is available
     * (e.g., when no image has been loaded and a placeholder display canvas is
     * being used)
     */
    public static final int TRACING_PAUSED = 17;
    /**
     * Flag specifying SNT is running as 'SNT STREAM', i.e., without access to a full in-core
     * materialized image.
     */
    public static final int STREAMING = 18;

    // TODO: Internal preferences: should be migrated to SNTPrefs
    protected boolean confirmTemporarySegments = false; // the new default in v5
    protected boolean finishOnDoubleConfimation = true;
    protected boolean discardOnDoubleCancellation = true;
    protected boolean askUserConfirmation = true;
    private SigmaPaletteListener sigmaPaletteListener;
    private ScriptRecorder recorder;

    /**
     * Instantiates SNT's main UI and associated {@link PathManagerUI} and {@link FillManagerUI} instances.
     *
     * @param plugin the {@link SNT} instance associated with this UI. It is assumed that this instance will be
     *               handling a standard (in-core) image
     */
    public SNTUI(final SNT plugin) {
        this(plugin, false);
    }

    /**
     * Instantiates SNT's main UI and associated {@link PathManagerUI} and {@link FillManagerUI} instances.
     *
     * @param plugin the {@link SNT} instance associated with this UI
     * @param bigDataMode whether the GUI should be set for 'big data', e.g., when datasource is not a standard image
     *                    but an OME-Zarr/N5 (see {@link BigDataLoaderCmd})
     */
    public SNTUI(final SNT plugin, final boolean bigDataMode) {
        this(plugin, null, null, bigDataMode);
    }

    private SNTUI(final SNT plugin, final PathManagerUI pmUI, final FillManagerUI fmUI, final boolean bigDataMode) {
        super(ij.IJ.getInstance(), "SNT v" + SNTUtils.VERSION, false);
        // if embedded, menu bar becomes truncated on M. Windows 10/11
        getRootPane().putClientProperty("JRootPane.menuBarEmbedded", false);
        guiUtils = new GuiUtils(this);
        this.plugin = plugin;
        plugin.setBigDataMode(bigDataMode);

        new ClarifyingKeyListener(plugin).addKeyAndContainerListenerRecursively(this);
        listener = new GuiListener();
        pathAndFillManager = plugin.getPathAndFillManager();
        commandFinder = new SNTCommandFinder(this);
        bookmarkManager = new BookmarkManager(this);
        notesui = new NotesUI(this);
        delineationsManager = new DelineationsManager(this);
        plausibilityMonitor = new PlausibilityMonitor();
        curationManager = new CurationManager(this, plausibilityMonitor);
        plausibilityMonitor.addWarningListener(warnings -> {
            // Canvas overlays only for live checks: full/deep scans populate the table only
            if (!plausibilityMonitor.isLastUpdateFromLiveCheck()) return;
            if (warnings.isEmpty()) {
                SwingUtilities.invokeLater(() -> {
                    clearWarningCanvasLabel();
                    if (plugin.getXYCanvas() != null)
                        plugin.getXYCanvas().clearWarningOverlay();
                });
                return;
            }
            final List<PointInImage> locs = warnings.stream()
                    .map(PlausibilityCheck.Warning::location)
                    .filter(Objects::nonNull).toList();
            final List<Path> affectedPaths = warnings.stream()
                    .flatMap(w -> w.affectedPaths().stream())
                    .distinct().limit(10).toList();
            final PlausibilityCheck.Severity maxSev = warnings.stream()
                    .map(PlausibilityCheck.Warning::severity)
                    .min(Comparator.naturalOrder()) // ERROR < WARNING < INFO
                    .orElse(PlausibilityCheck.Severity.INFO);
            SwingUtilities.invokeLater(() -> {
                // Tier 2 (WARNING/ERROR): canvas label with top warning message
                if (maxSev != PlausibilityCheck.Severity.INFO) {
                    setWarningCanvasLabel(warnings.getFirst().message());
                }
                // Tier 3 (ERROR): viewport tint only if assistant tab not frontmost
                final boolean tint = maxSev == PlausibilityCheck.Severity.ERROR
                        && !isCurationAssistantVisible();
                if (plugin.getXYCanvas() != null)
                    plugin.getXYCanvas().setWarningOverlay(locs, affectedPaths, maxSev, tint);
            });
        });
        initializeStates();
        setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        addWindowListener(new WindowAdapter() {

            @Override
            public void windowClosing(final WindowEvent e) {
                exitRequested();
            }
        });

        GuiUtils.Windows.removeIcon(this);

        assert SwingUtilities.isEventDispatchThread();
        final JTabbedPane tabbedPane = initTabbedPane();
        final GridBagConstraints c1 = GuiUtils.defaultGbc();

        // Main tab
        final JPanel tab1 = InternalUtils.initTab();
        c1.insets.top = InternalUtils.MARGIN * 2;
        c1.anchor = GridBagConstraints.NORTHEAST;
        InternalUtils.addSeparatorWithURL(tab1, "Data Source:", false, plugin.isStreamMode(), c1);
        c1.insets.top = 0;
        ++c1.gridy;
        tab1.add(sourcePanel = sourcePanel(plugin.getImagePlus()), c1);
        ++c1.gridy;
        InternalUtils.addSeparatorWithURL(tab1, "Cursor Auto-snapping:", true, plugin.isStreamMode(), c1);
        ++c1.gridy;
        tab1.add(snappingPanel(), c1);
        ++c1.gridy;
        final JLabel jl = InternalUtils.addSeparatorWithURL(tab1, "Interactive Tracing:", true, false, c1);
        CalloutManager.add(jl, CalloutManager.AUTO,
                "Section headings like this one link<br>directly to online documentation.", calloutGroup(), 6);
        ++c1.gridy;
        tab1.add(aStarPanel(), c1);
        ++c1.gridy;
        tab1.add(secondaryDataPanel(), c1);
        ++c1.gridy;
        InternalUtils.addSeparatorWithURL(tab1, "Computation Settings:", true, false, c1);
        ++c1.gridy;
        c1.fill = GridBagConstraints.BOTH;
        c1.weighty = 1;
        tab1.add(settingsPanel(), c1);
        c1.weighty = 0;
        ++c1.gridy;
        InternalUtils.addSeparatorWithURL(tab1, "Path Display Filters:", true, false, c1);
        ++c1.gridy;
        tab1.add(renderingPanel(), c1);
        ++c1.gridy;
        InternalUtils.addSeparatorWithURL(tab1, "Default Path Colors:", true, false, c1);
        ++c1.gridy;
        tab1.add(colorOptionsPanel(), c1);
        ++c1.gridy;
        // Align all "Main" tab options buttons to the same width, so they look consistent
        GuiUtils.ensureSameWidth(aStarOptionsButton, secLayerActionButton, renderingFilterOptionsButton,
                pathColorsOptionsButton);
        GuiUtils.addSeparator(tab1, "", true, c1); // empty separator
        ++c1.gridy;
        c1.fill = GridBagConstraints.HORIZONTAL;
        c1.insets.bottom = 0;
        tab1.add(hideWindowsPanel(), c1);
        tabbedPane.addTab("Main", tab1);

        // Options Tab
        final JPanel tab2 = InternalUtils.initTab();
        tab2.setLayout(new GridBagLayout());
        final GridBagConstraints c2 = GuiUtils.defaultGbc();
        c2.anchor = GridBagConstraints.NORTHEAST;
        c2.gridwidth = GridBagConstraints.REMAINDER;
        InternalUtils.addSeparatorWithURL(tab2, "Views:", true, plugin.isStreamMode(), c2);
        ++c2.gridy;
        tab2.add(viewsPanel(), c2);
        ++c2.gridy;
        InternalUtils.addSeparatorWithURL(tab2, "Temporary Paths:", true, false, c2);
        ++c2.gridy;
        tab2.add(tracingPanel(), c2);
        ++c2.gridy;
        InternalUtils.addSeparatorWithURL(tab2, "Path Rendering:",
                "https://imagej.net/plugins/snt/manual", true, c2, plugin.isStreamMode());
        ++c2.gridy;
        tab2.add(optionsPanel = pathOptionsPanel(), c2);
        ++c2.gridy;
        InternalUtils.addSeparatorWithURL(tab2, "Misc:", true, false, c2);
        ++c2.gridy;
        c2.weighty = 1;
        tab2.add(miscPanel(), c2);
        tabbedPane.addTab("Options", tab2);

        // 3D tab
        final JPanel tab3 = InternalUtils.initTab();
        tab3.setLayout(new GridBagLayout());
        final GridBagConstraints c3 = GuiUtils.defaultGbc();
        c3.insets.bottom = InternalUtils.MARGIN;
        c3.anchor = GridBagConstraints.NORTHEAST;
        c3.gridwidth = GridBagConstraints.REMAINDER;

        final ViewerPanelBuilder viewerPanelBuilder = new ViewerPanelBuilder();
        InternalUtils.addSeparatorWithURL(tab3, "Reconstruction Viewer:", false, false, c3);
        c3.gridy++;
        final String msg = "A dedicated 3D visualization tool specialized in Neuroanatomy, " +
                "supporting reconstructions, meshes, morphometric annotations, and multi-species atlases.";
        tab3.add(GuiUtils.longSmallMsg(msg, "morphonets-logo-icon.svg", true, tab3), c3);
        c3.gridy++;
        tab3.add(reconstructionViewerPanel(viewerPanelBuilder), c3);

        c3.gridy++;
        InternalUtils.addSeparatorWithURL(tab3, "Big Data Viewer:", true, false, c3);
        ++c3.gridy;
        final String msg5 = "Big Data Viewer (BDV) is an interactive re-slicing browser for images too " +
                "large to fit into memory and a functional tracing canvas. Supports big data formats like N5, Zarr, IMS, etc.";
        tab3.add(GuiUtils.longSmallMsg(msg5, "bdv-logo-dark.svg", !plugin.isStreamMode(), tab3), c3);
        c3.gridy++;
        tab3.add(bdvPanel(viewerPanelBuilder), c3);
        c3.gridy++;

        InternalUtils.addSeparatorWithURL(tab3, "Big Volume Viewer:", false, false, c3);
        ++c3.gridy;
        final String msg4 = "Big Volume Viewer (BVV) is also a functional tracing canvas and the 3D counterpart " +
                "of Big Data Viewer capable of GPU volume rendering. Discrete graphics card recommended.";
        tab3.add(GuiUtils.longSmallMsg(msg4, "bdv-logo-light.svg", !plugin.isStreamMode(), tab3), c3);
        c3.gridy++;
        tab3.add(bvvPanel(viewerPanelBuilder), c3);

        c3.gridy++;
        InternalUtils.addSeparatorWithURL(tab3, "sciview:", false, false, c3);
        ++c3.gridy;
        final String msg3 = "3D visualization framework supporting image volumes, meshes, virtual " +
                "reality, and Cx3D neurodevelopmental simulations. Discrete graphics card recommended.";
        tab3.add(GuiUtils.longSmallMsg(msg3, "sciview-logo-icon.svg", true, tab3), c3);
        c3.gridy++;
        tab3.add(sciViewerPanel(viewerPanelBuilder), c3);

        c3.gridy++;
        InternalUtils.addSeparatorWithURL(tab3, "Legacy 3D Viewer:", true, false, c3);
        ++c3.gridy;
        final String msg2 =
                "The Legacy 3D Viewer is a functional tracing canvas but it depends on " +
                        "outdated services that may not function reliably during complex tasks.";
        tab3.add(GuiUtils.longSmallMsg(msg2, tab3), c3);
        c3.gridy++;
        c3.insets.bottom = 0;
        try {
            tab3.add(legacy3DViewerPanel(), c3);
        } catch (final NoClassDefFoundError ignored) {
            tab3.add(GuiUtils.longSmallMsg("Error: Legacy 3D Viewer could not be initialized!", tab3), c3);
        }

        // On macOS and Windows 11 the tabbed pane becomes too wide after adding
        // new tabs, so we'll discard it from preferred width calculation
        final int preferredWidth = tabbedPane.getPreferredSize().width + InternalUtils.MARGIN * 4;

        tabbedPane.addTab("Assistant", curationManager.getPanel());
        CalloutManager.add(curationManager.getPanel(), CalloutManager.AUTO,
                "The different tabs aggregate controls by workflow. This<br>" +
                        "one hosts the Curation Assistant that can warn you of<br>" +
                        "mistakes in paths as you trace, edit, or complete them.",
                calloutGroup(), 8);
        tabbedPane.addTab("Bookmarks", bookmarkManager.getPanel());
        tabbedPane.addTab("3D", tab3);
        tabbedPane.addTab("Delineations", delineationsManager.getPanel());
        seedManager = new SeedManager(this);
        tabbedPane.addTab("Seeds", seedManager);
        tabbedPane.addTab("Notes", notesui.getPanel());

        // set icons: Main, Options, Assistant, Bookmarks, 3D, Delineations, Seeds, Notes
        IconFactory.assignTabIcon(tabbedPane, 0, GLYPH.HOME);
        IconFactory.assignTabIcon(tabbedPane, 1, GLYPH.TOOL);
        IconFactory.assignTabIcon(tabbedPane, 2, GLYPH.USER_DOCTOR);
        IconFactory.assignTabIcon(tabbedPane, 3, GLYPH.BOOKMARK);
        IconFactory.assignTabIcon(tabbedPane, 4, GLYPH.CUBE);
        IconFactory.assignTabIcon(tabbedPane, 5, GLYPH.LINES_LEANING);
        IconFactory.assignTabIcon(tabbedPane, 6, GLYPH.SEEDLING);
        IconFactory.assignTabIcon(tabbedPane, 7, GLYPH.CLIPBOARD);
        registerTabCommandFinderAliases(tabbedPane); // must be called after icons have been set

        setJMenuBar(createMenuBar(tabbedPane));
        setLayout(new GridBagLayout());
        final GridBagConstraints dialogGbc = GuiUtils.defaultGbc();
        dialogGbc.insets.top = InternalUtils.MARGIN;
        add(statusPanel(), dialogGbc);
        dialogGbc.gridy++;
        dialogGbc.weighty = 1;
        dialogGbc.insets.top = InternalUtils.TEXT_MARGIN * 2;
        add(tabbedPane, dialogGbc);
        dialogGbc.gridy++;
        dialogGbc.weighty = 0;
        dialogGbc.insets.top = InternalUtils.TEXT_MARGIN;
        add(statusBar(), dialogGbc);
        addFileDrop(this, guiUtils);
        curationManager.registerCommands(commandFinder);
        bookmarkManager.registerCommands(commandFinder);
        seedManager.registerCommands(commandFinder);
        pack();
        setPreferredSize(new Dimension(preferredWidth, getPreferredSize().height));
        pack();
        toFront();

        if (pmUI == null) {
            this.pmUI = new PathManagerUI(plugin);
            this.pmUI.setLocation(getX() + getWidth(), getY());
            if (showOrHidePathList != null) {
                this.pmUI.addWindowStateListener(evt -> {
                    if ((evt.getNewState() & Frame.ICONIFIED) == Frame.ICONIFIED) {
                        showOrHidePathList.setText("Show Path Manager");
                        showOrHidePathList.setSelected(false);
                    }
                });
                this.pmUI.addWindowListener(new WindowAdapter() {

                    @Override
                    public void windowClosing(final WindowEvent e) {
                        showOrHidePathList.setText("Show Path Manager");
                        showOrHidePathList.setSelected(false);
                    }
                });
            }
            this.pmUI.getJMenuBar().add(Box.createHorizontalGlue());
            this.pmUI.getJMenuBar().add(commandFinder.getMenuItem(true));
            addFileDrop(this.pmUI, this.pmUI.guiUtils);
            commandFinder.attach(this.pmUI);
        } else {
            this.pmUI = pmUI;
        }
        if (fmUI == null) {
            this.fmUI = new FillManagerUI(plugin, this);
            this.fmUI.setLocationRelativeTo(this);
            if (showOrHidePathList != null) {
                this.fmUI.addWindowStateListener(evt -> {
                    if (showOrHideFillList != null && (evt.getNewState() & Frame.ICONIFIED) == Frame.ICONIFIED) {
                        showOrHideFillList.setText("Show Fill Manager");
                        showOrHideFillList.setSelected(false);
                    }
                });
                this.fmUI.addWindowListener(new WindowAdapter() {

                    @Override
                    public void windowClosing(final WindowEvent e) {
                        showOrHideFillList.setText("Show Fill Manager");
                        showOrHideFillList.setSelected(false);
                    }
                });
            }
            commandFinder.attach(this.fmUI);
        } else {
            this.fmUI = fmUI;
        }
    }

    /**
     * Registers a callout pointing at the tracing canvas or a suitable substitute is no exists. Called from
     * {@link #showCallouts(boolean)}, i.e., freshly re-evaluated every time the tour is opened or advanced,
     * so it always reflects the current image state regardless of when (or whether) an image was loaded
     */
    private void appendImageCalloutToCalloutsReel() {
        // plugin.getTracingCanvas() is never null by itself: a dummy, zero-sized placeholder canvas
        // exists even before any image is loaded, so we need to check for an actual valid image.
        final boolean hasImage = accessToValidImagePlus(); // this includes a materialized crop in stream mode
        final Component fallbackOwner = (plugin.isStreamMode()) ? rebuildCanvasButton : sourcePanel;
        final Component owner = hasImage ? plugin.getTracingCanvas() : fallbackOwner;
        final String imgLabel = (plugin.isStreamMode()) ? "materialized crop" : "image";
        final String imgArticle = (plugin.isStreamMode()) ? "a" : "an";
        final String message = hasImage
                ? "Right-click on the " + imgLabel + " for path editing<br>controls, including paint mode."
                : "Once you load " + imgArticle + " " + imgLabel + ", right-click on it for<br>path editing controls, including paint mode.";
        CalloutManager.add(owner, CalloutManager.AUTO, message, calloutGroup(), CalloutManager.size() + 1);
    }

    private JTabbedPane initTabbedPane() {
        final JTabbedPane tabbedPane = GuiUtils.getTabbedPane();
        tabbedPane.addChangeListener(e -> {
            final JTabbedPane source = (JTabbedPane) e.getSource();
            final int selectedTab = source.getSelectedIndex();
            if (recorder != null) {
                recorder.recordCmd("snt.getUI().selectTab(\"" + source.getTitleAt(selectedTab) +"\")");
            }
        });
        return tabbedPane;
    }

    /**
     * Gets the current UI state.
     *
     * @return the current UI state, e.g., {@link SNTUI#READY},
     *         {@link SNTUI#RUNNING_CMD}, etc.
     */
    public int getState() {
        if (plugin.tracingHalted && currentState == READY)
            currentState = TRACING_PAUSED;
        return currentState;
    }

    /**
     *
     * @return the preferences associated with this instance
     */
    public SNTPrefs getPrefs() {
        return plugin.getPrefs();
    }

    /**
     * Assesses whether the UI is blocked.
     *
     * @return true if the UI is currently unblocked, i.e., ready for
     *         tracing/editing/analysis *
     */
    public boolean isReady() {
        return isVisible() && isIdleState(getState());
    }

    /**
     * Assesses whether SNT is in the middle of an operation that importing data (e.g., through drag-and-drop) could
     * corrupt: an unfinished path, a search, editing, a running command, etc. Unlike {@link #isReady()}, an unfinished
     * path counts as busy even in states that mask it (e.g., Stream mode reports idle while a path is in progress),
     * and the visibility of the dialog is not considered.
     *
     * @return true if SNT is busy, i.e., imports should be deferred
     */
    public boolean isBusy() {
        return !isIdleState(getState()) || (plugin != null && plugin.isPathInProgress());
    }

    // Idle states: SNT is not waiting on, or running, anything
    private static boolean isIdleState(final int state) {
        return state == READY || state == TRACING_PAUSED || state == SNT_PAUSED || state == STREAMING;
    }

    /**
     * Enables/disables debug mode
     *
     * @param enable true to enable debug mode, otherwise false
     */
    public void setEnableDebugMode(final boolean enable) {
        SwingUtilities.invokeLater(() -> debugCheckBox.setSelected(enable));
        if (getReconstructionViewer(false) == null) {
            SNTUtils.setDebugMode(enable);
        } else {
            // will call SNT.setDebugMode(enable);
            getReconstructionViewer(false).setEnableDebugMode(enable);
        }
    }

    /**
     * Pauses/Resume SNT (equivalent to command in image contextual menu).
     * @param pause whether SNT should be paused/resumed
     */
    public void pause(final boolean pause) {
        plugin.pause(pause, true);
        if (plugin.getXYCanvas() != null)
            SwingUtilities.invokeLater(() -> plugin.getXYCanvas().synchronizeControls());
    }

    /**
     * Pauses/Resume tracing functions (equivalent to command in image contextual menu).
     * @param pause whether tracing functions should be paused/resumed
     */
    public void pauseTracing(final boolean pause) {
        plugin.pauseTracing(pause, false);
        if (plugin.getXYCanvas() != null)
            SwingUtilities.invokeLater(() -> plugin.getXYCanvas().synchronizeControls());
    }

    /**
     * Runs a menu command (as listed in the menu bar hierarchy).
     *
     * @param cmd The command to be run, exactly as listed in its menu (either in
     *            this dialog, or {@link PathManagerUI})
     * @throws IllegalArgumentException if {@code cmd} was not found.
     */
    public void runCommand(final String cmd) throws IllegalArgumentException {
        if (!runCustomCommand(cmd) && !getPathManager().runCustomCommand(cmd))
            runSNTCommandFinderCommand(cmd);
    }

    /**
     * Activates the specified tab.
     *
     * @param tabTitle The tab title (e.g., "Main", "3D");
     */
    public void selectTab(final String tabTitle) {
        // "Markers" is accepted as an alias for the "Bookmarks" tab in Stream mode,
        final String resolvedTitle = "markers".equalsIgnoreCase(tabTitle.trim()) ? "Bookmarks" : tabTitle;
        final JTabbedPane tp = getJTabbedPaneAddedToContentPane();
        final int idx = InternalUtils.getTabIndex(tp, resolvedTitle);
        if (idx != -1)
            SwingUtilities.invokeLater(() -> tp.setSelectedIndex(idx));
        else
            throw new IllegalArgumentException("Unrecognized tab: " + tabTitle);
    }

    private void selectAndHighlightTab(final String tabTitle) {
        final JTabbedPane tp = getJTabbedPaneAddedToContentPane();
        final int idx = InternalUtils.getTabIndex(tp, tabTitle);
        if (idx > -1) {
            SwingUtilities.invokeLater(() -> {
                tp.setSelectedIndex(idx);
                InternalUtils.blinkTab(tp, idx);
            });
        }
    }

    private JTabbedPane getJTabbedPaneAddedToContentPane() {
        JTabbedPane tp = null;
        for (final Component component : getContentPane().getComponents()) {
            if (component instanceof JTabbedPane) {
                tp = ((JTabbedPane) component);
                break;
            }
        }
        return tp;
    }

    private boolean isCurationAssistantVisible() {
        final JTabbedPane tp = getJTabbedPaneAddedToContentPane();
        if (tp == null) return false;
        final int idx = tp.indexOfTab("Assistant");
        return idx >= 0 && tp.getSelectedIndex() == idx;
    }

    private void setWarningCanvasLabel(final String label) {
        plugin.showCanvasWarning(label);
    }

    private void clearWarningCanvasLabel() {
        plugin.showCanvasWarning(null);
    }

    /**
     * Runs a menu command with options.
     *
     * @param cmd  The command to be run, exactly as listed in SNTUI's menu bar
     * @param args the option(s) that would fill the command's prompt. e.g.,
     *             'runCommand("Load Demo Dataset/Tutorial...", "Hippocampal
     *             neuron (DIC timelapse)")'
     * @throws IllegalArgumentException if {@code cmd} is not found or supported.
     */
    public void runCommand(final String cmd, final String... args) throws IllegalArgumentException {
        if (args == null || args.length == 1 && args[0].trim().isEmpty()) {
            runCommand(cmd);
            return;
        }
        final int type = InternalUtils.getImportActionType(cmd);
        if (type > -1) {
            // then this is an import action
            new ImportAction(type, new File(args[0])).run();
        } else {
            throw new IllegalArgumentException("Unsupported options for '" + cmd + "'");
        }
    }

    /**
     * Runs a Scijava command associated with SNT.
     *
     * @param cmd  The command class to be run, exactly as listed in SNTUI's menu bar
     * @param inputs the input(s) map
     */
    public void runCommand(final Class<? extends Command> cmd, final HashMap<String, Object> inputs) {
        try {
            (new DynamicCmdRunner(cmd, inputs)).run();
        } catch (final RuntimeException ignored) {
            // .execute(), not .run(): CmdRunner extends ActiveWorker (a SwingWorker). Calling .run()
            // directly, from what is typically the EDT here (this is reached from menu actions/scripts),
            // self-deadlocks: See the identical fix and explanation at loadImageData()'s activeWorker.execute()
            new CmdRunner(cmd, inputs, getState()).execute();
        }
    }

    protected void runSNTCommandFinderCommand(final String cmd) {
        commandFinder.runCommand(cmd);
    }

    /**
     * Returns the command palette instance, so that other components can register their own entries into it.
     */
    public SNTCommandFinder getCommandFinder() {
        return commandFinder;
    }

    protected boolean runCustomCommand(final String cmd) {
        if ("validateImgDimensions".equals(cmd)) {
            validateImgDimensions();
            return true;
        } else if ("cmdPalette".equals(cmd)) {
            commandFinder.toggleVisibility();
            return true;
        } else if ("computeStats".equals(cmd)) {
            if (plugin.accessToValidImageData()) {
                plugin.computeImgStats(plugin.getLoadedData().view(), plugin.getStats());
            }
            return true;
        }
        return false;
    }

    /**
     * Gets the Bookmark Manager pane.
     *
     * @return the {@link BookmarkManager} associated with this UI
     */
    public BookmarkManager getBookmarkManager() {
        return resolveActiveBookmarkManager();
    }

    /**
     * Gets the Bookmark Manager pane.
     *
     * @return the {@link BookmarkManager} associated with this UI
     */
    public NotesUI getNotesPane() {
        return notesui;
    }

    /**
     * Gets the Delineations Manager pane.
     *
     * @return the {@link DelineationsManager} associated with this UI
     */
    public DelineationsManager getDelineationsManager() {
        return delineationsManager;
    }

    /**
     * Launches the autotracing wizard for the active image.
     * <p>
     * The tracer implementation is selected based on image type:
     * <ul>
     *   <li><b>Binary images</b>: {@link BinaryTracerCmd} (topology-based skeletonization)</li>
     *   <li><b>Grayscale images</b>: {@link GWDTTracerCmd} (intensity-weighted distance transform)</li>
     * </ul>
     *
     * @see BinaryTracerCmd
     * @see GWDTTracerCmd
     */
    public void runAutotracingWizard() {
        runAutotracingWizard(false);
    }

    /**
     * Same as {@link #runAutotracingWizard()}
     *
     * @param newCrop whether the image is a crop that was just materialized for this command, for which its notice
     *                that commands run on the crop only is omitted
     */
    public void runAutotracingWizard(final boolean newCrop) {
        if (newCrop) plugin.suppressMaterializedCropNotice(autotracingCmdForImage());
        SwingUtilities.invokeLater(() -> runAutotracingOnImage(autotracingCmdForImage()));
    }

    /**
     * Opens the prompt of the (intensity) auto-tracer pre-populated with a learned configuration, replacing any
     * such prompt that is already open
     *
     * @param multiCell whether the multi-cell tracer is to be used instead of the single-cell one
     * @param learned   the configuration (see {@link sc.fiji.snt.tracing.auto.AutoTraceTrainer})
     * @param newCrop   see {@link #runAutotracingWizard(boolean)}
     */
    public void runAutotracingWithConfig(final boolean multiCell, final AutoTraceConfig learned, final boolean newCrop) {
        final Class<? extends CommonDynamicCmd> clazz = multiCell ? GWDTMultiSomaCmd.class : GWDTTracerCmd.class;
        SwingUtilities.invokeLater(() -> {
            if (!plugin.accessToValidImageData()) {
                noValidImageDataErrorExtended();
                return;
            }
            // isOpen() also brings an open prompt to front: if kept, there is nothing else to do
            if ((GWDTTracerCmd.isOpen() || GWDTMultiSomaCmd.isOpen()) && !guiUtils.getConfirmation(
                    "A tracing prompt is already open. Replace it with one pre-filled with the learned values? "
                            + "Settings changed in the current prompt will be lost.", "Replace Prompt?", "Replace",
                    "Keep Open")) {
                return;
            }
            if (newCrop) plugin.suppressMaterializedCropNotice(clazz);
            final Runnable launch = () -> {
                final HashMap<String, Object> inputs = new HashMap<>();
                if (learned != null) inputs.put("learnedConfig", learned);
                (new DynamicCmdRunner(clazz, inputs)).run();
            };
            if (!GWDTTracerCmd.isOpen() && !GWDTMultiSomaCmd.isOpen()) {
                launch.run();
                return;
            }
            // Only one prompt at a time. Closing is asynchronous, and prompts share their titles: wait until the
            // old one is gone, so that the new one is not skipped as a singleton or confused with it
            GWDTTracerCmd.closeIfOpen();
            GWDTMultiSomaCmd.closeIfOpen();
            final int[] polls = { 0 };
            final javax.swing.Timer timer = new javax.swing.Timer(50, null);
            timer.addActionListener(e -> {
                if ((!GWDTTracerCmd.isOpen() && !GWDTMultiSomaCmd.isOpen()) || ++polls[0] > 40) { // 2 s max
                    timer.stop();
                    launch.run();
                }
            });
            timer.start();
        });
    }

    private Class<? extends CommonDynamicCmd> autotracingCmdForImage() {
        final boolean isBinary = ImpUtils.isBinary(plugin.getImagePlus()) || ImgUtils.isBinary(plugin.getLoadedData());
        return (isBinary) ? BinaryTracerCmd.class : GWDTTracerCmd.class;
    }

    /**
     * Runs the 'secondary layer' wizard prompt for built-in filters
     */
    public void runSecondaryLayerWizard() {
        runSecondaryLayerWizard(false);
    }

    private void runSecondaryLayerWizard(final boolean autoCTwarning) {
        if (!okToReplaceSecLayer())
            return;
        // NB: accessToValidImageData(), not accessToValidImagePlus(): the latter requires a classic
        // ImagePlus and would always reject Stream mode. ComputeSecondaryImg only needs
        // plugin.getLoadedData() (works from either an ImagePlus or a streamed ImgPlus)
        if (!plugin.accessToValidImageData()) {
            noValidImageDataError();
            return;
        }
        if (autoCTwarning) warnOnAutoCTcompatibilityOthers();
        // In Stream mode, stats are not required up front: Frangi is the only filter that needs them, and
        // they are seeded from the Sigma Palette crop or requested on demand by ComputeSecondaryImg.
        // Computing them here would read every chunk of the (lazy or remote) image
        if (!plugin.isStreamMode() && plugin.invalidStatsError(false)) return;
        plugin.flushSecondaryData();
        (new DynamicCmdRunner(ComputeSecondaryImg.class, null, RUNNING_CMD)).run();
    }

    /**
     * Runs the 'secondary layer wizard' in the background, without displaying
     * prompt.
     *
     * @param filter either "Frangi Vesselness", "Tubeness", or "Gaussian Blur"
     * @param scales a list of aprox. thicknesses (radius) of the structures being
     *               traced
     * @throws IllegalArgumentException if no valid image data is currently loaded
     */
    public void runSecondaryLayerWizard(final String filter, final double[] scales) throws IllegalArgumentException {
        if (!plugin.accessToValidImageData()) {
            throw new IllegalArgumentException("No valid image data loaded");
        }
        if (!(filter.startsWith("Frangi Vesselness") || filter.startsWith("Tubeness") || filter.startsWith("Gaussian Blur")
                || filter.startsWith("Median"))) {
            throw new IllegalArgumentException("Invalid filter option");
        }
        plugin.flushSecondaryData();
        if (plugin.getStats().max == 0) {
            final ImageStatistics stats = plugin.getLoadedDataAsImp().getStatistics(ImagePlus.MIN_MAX);
            plugin.getStats().min = stats.min;
            plugin.getStats().max = stats.max;
        }
        final HashMap<String, Object> inputs = new HashMap<>();
        inputs.put("filter", filter);
        inputs.put("sizeOfStructuresString", Arrays.toString(scales).replace("[", "").replace("]", ""));
        inputs.put("calledFromScript", true);
        final CountDownLatch latch = new CountDownLatch(1);
        inputs.put("latch", latch);
        (new DynamicCmdRunner(ComputeSecondaryImg.class, inputs, RUNNING_CMD)).run();
        try {
            // Block this thread until ComputeSecondaryImg calls latch.countDown()
            // Timeout after 5 minutes to prevent infinite blocking
            if (!latch.await(5, TimeUnit.MINUTES)) {
                SNTUtils.error("Secondary image computation timed out after 5 minutes.");
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt(); // Restore interrupt status
            SNTUtils.error("Secondary image computation was interrupted.");
        }
    }

    private void updateStatusText(final String newStatus, final boolean includeStatusBar) {
        updateStatusText(newStatus);
        if (includeStatusBar)
            showStatus(newStatus, true);
    }

    private void updateStatusText(final String newStatus) {
        statusText.setText("<html><strong>" + newStatus + "</strong></html>");
    }

    protected void gaussianCalculated(final boolean succeeded) {
        SwingUtilities.invokeLater(() -> {
            changeState(READY);
            showStatus("Gaussian " + ((succeeded) ? " completed" : "failed"), true);
        });
    }

    /**
     * Updates the dialog, including status bar and 'computation settings' widget.
     */
    public void refresh() {
        updateSettingsString();
        refreshStatus();
    }

    /**
     * Sets filters for visibility of paths, as per respective widget in dialog.
     *
     * @param filter a reference to the visibility filter checkbox. Either the
     *               checkbox complete label or relevant keyword, e.g., "selected",
     *               "Z-slices", "channel", etc. "all" can also be used to toggle all
     *               checkboxes in the widget
     * @param state  whether the filter should be active or not.
     */
    public void setVisibilityFilter(final String filter, final boolean state) {
        final String normFilter = filter.toLowerCase();
        SwingUtilities.invokeLater( () -> {
            if (normFilter.contains("selected")) {
                showPathsSelected.setSelected(state);
            } else if (normFilter.contains("z") || normFilter.contains("slices")) {
                partsNearbyCSpinner.getCheckBox().setSelected(state);
            } else if (normFilter.contains("channel") || normFilter.contains("frame")) {
                onlyActiveCTposition.setSelected(state);
            }
        });
    }

    /**
     * Sets rendering scale of Paths as per respective widget in dialog.
     * @param scale the scale value (-1 for default scale)
     */
    public void setRenderingScale(final double scale) {
        plugin.getXYCanvas().setNodeDiameter(scale);
        if (!plugin.getSinglePane()) {
            plugin.getXZCanvas().setNodeDiameter(scale);
            plugin.getZYCanvas().setNodeDiameter(scale);
        }
        plugin.updateTracingViewers(false);
    }

    protected String geSettingsString() {
        updateSettingsString();
        return settingsArea.getText();
    }

    protected void updateSettingsString() {
        final StringBuilder sb = new StringBuilder();
        sb.append("Data source: ");
        sb.append("\n");
        if (plugin.isStreamMode()) {
            sb.append("    Streamed image");
        } else {
            sb.append("    Channel: ").append(plugin.getChannel()).append("; Frame: ").append(plugin.getFrame());
            sb.append( (plugin.autoCT) ? " (auto-loaded)" : " (manually-loaded)");
        }
        sb.append("\n");
        sb.append("Interactive tracing: ").append((plugin.isAstarEnabled()) ? searchAlgoChoice.getSelectedItem() : "Disabled");
        sb.append("\n");
        sb.append("    Data structure: ").append(plugin.searchImageType);
        sb.append("\n");
        sb.append("    Cost function: ").append(plugin.getCostType());
        if (plugin.getCostType() == SNT.CostType.PROBABILITY || plugin.getCostType() == SNT.CostType.PROBABILITY_FLOOR) {
            sb.append("; Z-fudge: ").append(SNTUtils.formatDouble(plugin.getOneMinusErfZFudge(), 3));
            if (plugin.getCostType() == SNT.CostType.PROBABILITY_FLOOR)
                sb.append("; Floor: ").append(sc.fiji.snt.tracing.cost.OneMinusErfFloor.DEFAULT_FLOOR);
        }
        sb.append("\n");
        sb.append("    Tracing mode: ").append(plugin.rubberBandTracing ? "Live preview" : "Standard");
        sb.append("\n");
        sb.append("    Min-Max: ").append(SNTUtils.formatDouble(plugin.getStats().min, 3)).append("-")
                .append(SNTUtils.formatDouble(plugin.getStats().max, 3));
        sb.append("\n");
        if (plugin.getSecondaryData() != null) {
            sb.append("Secondary layer: Active");
            sb.append("\n");
            sb.append("    Filter: ")
                    .append((plugin.isSecondaryImageFileLoaded()) ? "External" : plugin.getFilterType());
            sb.append("\n");
            sb.append("    Min-Max: ").append(SNTUtils.formatDouble(plugin.getStatsSecondary().min, 3)).append("-")
                    .append(SNTUtils.formatDouble(plugin.getStatsSecondary().max, 3));
        } else {
            sb.append("Secondary layer: Disabled");
        }
        assert SwingUtilities.isEventDispatchThread();
        settingsArea.setText(sb.toString());
        settingsArea.setCaretPosition(0);
        if (fmUI != null) fmUI.updateSettingsString();
    }

    protected void exitRequested() {
        exitRequested(true);
    }

    /**
     * Closes this SNT session, asking for confirmation only if there are unsaved paths or measurements
     *
     * @return true if the session was closed, false if the user canceled
     */
    public boolean close() {
        return exitRequested(false);
    }

    private boolean exitRequested(final boolean requireExplicitConfirmation) {
        assert SwingUtilities.isEventDispatchThread();
        String msg = null;
        if (plugin.isUnsavedChanges() && pmUI.measurementsUnsaved())
            msg = "There are unsaved paths and unsaved measurements. Do you really want to quit?";
        else if (plugin.isUnsavedChanges())
            msg = "There are unsaved paths. Do you really want to quit?";
        else if (pmUI.measurementsUnsaved())
            msg = "There are unsaved measurements. Do you really want to quit?";
        else if (requireExplicitConfirmation)
            msg = "Quit SNT?";
        if (msg != null && !guiUtils.getConfirmation(msg, "Really Quit?"))
            return false;
        abortCurrentOperation();
        getPrefs().setAutosaveFile(null); // forget last saved file
        commandFinder.dispose();
        pmUI.dispose();
        fmUI.dispose();
        if (curationManager != null) curationManager.dispose();
        if (bookmarkManager != null) bookmarkManager.dispose();
        if (seedManager != null) seedManager.dispose();
        if (recViewer != null) recViewer.dispose();
        if (recorder != null) recorder.dispose();
        dispose();
        plugin.dispose(); // will save prefs, dispose pathAndFillManager, etc.
        // Callouts registered under this session (SNTUI, BDV/BVV, PathManagerUI, ...) all share calloutGroup() as their
        // group key; without this, they persist in CalloutManager's registrations list. _Must_ run before plugin is
        // nulled below, since calloutGroup() needs it
        CalloutManager.clearGroup(calloutGroup());

        // NB: If visible Reconstruction Plotter will remain open
        ImagePlus.removeImageListener(listener);
        plugin = null;
        pathAndFillManager = null;
        guiUtils = null;
        recViewerFrame = null;
        if (bvvSNT != null) bvvSNT.dispose();
        if (bdvSNT != null) bdvSNT.dispose();
        if (sciViewSNT != null && sciViewSNT.getSciView() != null && sciViewSNT.getSciView().mainWindow != null)
            sciViewSNT.getSciView().mainWindow.close();
        if (bvvSeedHandler != null) { bvvSeedHandler.dispose(); bvvSeedHandler = null; }
        if (bdvSeedHandler != null) { bdvSeedHandler.dispose(); bdvSeedHandler = null; }
        bvvSNT = null;
        bdvSNT = null;
        sciViewSNT = null;
        GuiUtils.closeAllPlots();
        GuiUtils.Tables.closeAllTables();
        // Pending notices can carry actions that reference this (now-disposed) session's viewers/UI,
        // so we'll wipe any pending notices
        GuiUtils.Notices.clearPendingNotices();
        GuiUtils.LAF.restoreLookAndFeel();
        return true;
    }

    /**
     * This session's {@link CalloutManager} group key: every callout registered by SNTUI, PathManagerUI, Bdv,
     * and Bvv for this session shares it (see {@link CalloutManager#groupFor(Object)}), so they display and
     * dismiss as one chain regardless of which of those windows registered them
     */
    private String calloutGroup() {
        return CalloutManager.groupFor(plugin);
    }

    private void setEnableAutoTracingComponents(final boolean enableAstar) {
        GuiUtils.enableComponents(aStarPanel, enableAstar);
        updateSettingsString();
        updateSecLayerWidgets();
    }

    protected void disableImageDependentComponents() {
        assert SwingUtilities.isEventDispatchThread();
        fmUI.setEnabledNone();
        GuiUtils.enableComponents(sourcePanel, false);
        setEnableAutoTracingComponents(false);
    }

    private void disableEverything() {
        assert SwingUtilities.isEventDispatchThread();
        disableImageDependentComponents();
        quitMenuItem.setEnabled(false);
    }

    /**
     * Factory for UIState instances whose {@code enter()} follows the common pattern of
     * updating the status label, optionally posting a status-bar message, optionally
     * calling {@link #disableEverything()}, and running an optional extra action.
     *
     * @param stateId      the state constant (e.g. {@link #LOADING})
     * @param statusMsg    text for the status label
     * @param statusBarMsg text for the status bar, or {@code null} to skip
     * @param disableAll   whether to call {@link #disableEverything()}
     * @param extra        additional work to run in {@code enter()}, or {@code null}
     */
    private UIState simpleState(final int stateId, final String statusMsg,
                                final String statusBarMsg, final boolean disableAll,
                                final Runnable extra) {
        return new UIState() {
            @Override
            public void enter() {
                updateStatusText(statusMsg);
                if (statusBarMsg != null) showStatus(statusBarMsg, false);
                if (disableAll) disableEverything();
                if (extra != null) extra.run();
            }
            @Override
            public int getStateId() { return stateId; }
        };
    }

    private void updateRebuildCanvasButton() {
        // Defensive: this is reached via SwingUtilities.invokeLater(...) from ImageListener#imageClosed, queued when
        // this session's xy/xz/zy image is closed. During exitRequested(), closing those happens before plugin is
        // nulled. Without this guard, plugin.isStreamMode() below throws a NPE on the EDT right after quitting SNT
        // with a materialized crop (or any main image) open
        if (plugin == null) return;
        if (plugin.isStreamMode()) {
            // Stream mode: No display canvas concept: We materialize a pixel-backed crop from streamed source instead
            rebuildCanvasButton.setText("Materialize Region");
            rebuildCanvasButton.setIcon(IconFactory.buttonIcon(GLYPH.CROP, 1f));
            return;
        }
        final ImagePlus imp = plugin.getImagePlus();
        final String label = (!ImpUtils.isDisplayCanvas(imp)) ? "Create Canvas" : "Resize Canvas";
        rebuildCanvasButton.setText(label);
        rebuildCanvasButton.setIcon(null);
    }

    /**
     * Refreshes the enabled state of controls that require a real, paintable ImagePlus canvas: Classic mode always has
     * such a canvas; in Stream mode these apply exclusively to a materialized crop ({@link SNT#isMaterializedCrop()}),
     * never to the live Bvv/Bdv scene, so this is does nothing outside Stream mode
     */
    private void updateMaterializationDependentControls() {
        if (plugin == null || !plugin.isStreamMode()) return;
        final boolean enable = plugin.isMaterializedCrop();
        // Canvas contextual menu only exists for a materialized crop (getTracingCanvasPopupMenu());
        // its entries may now need to be added to, or dropped from, commandFinder's scraped index
        commandFinder.invalidateIndex();
        if (showPathsSelectedRow != null) GuiUtils.enableComponents(showPathsSelectedRow, enable);
        else showPathsSelected.setEnabled(enable);
        partsNearbyCSpinner.setEnabled(enable && isStackAvailable());
        if (optionsPanel != null) GuiUtils.enableComponents(optionsPanel, enable);
        if (canvasCheckBoxRow != null) GuiUtils.enableComponents(canvasCheckBoxRow, enable);
        else if (canvasCheckBox != null) canvasCheckBox.setEnabled(enable);
        if (tracingOptionsPanel != null) {
            GuiUtils.enableComponents(tracingOptionsPanel, enable);
            // Re-apply on top of the blanket enable above: a 2D crop still has no Z to snap within
            snapWindowZsizeSpinner.setEnabled(enable && isStackAvailable());
        }
        if (seedManager != null) {
            seedManager.updateZoomControlsEnabled();
            // Out-of-bounds count depends on image bounds/origin offset, both of which change here
            seedManager.refreshFromOverlay();
        }
        updateActiveCTposBadge();
    }

    /** Icon + tooltip describing what "Only paths from active channel/frame" currently does. */
    private record ActiveCTposHint(Icon icon, Icon disabledIcon, String tooltip) {}

    /**
     * Unlike the other Path Display Filters, "Only paths from active channel/frame" is not disabled in Stream mode: it
     * always filters the live Bvv/Bdv scene by timepoint, and also filters a materialized crop's own canvas by channel
     * and timepoint if one exists. Channel is deliberately not part of the Bvv/Bdv half (see {@code Bvv#drawOverlays}):
     * BDV/BVV composite channel sources simultaneously.
     */
    private ActiveCTposHint activeCTposHint() {
        if (plugin.isMaterializedCrop()) {
            return new ActiveCTposHint(
                    IconFactory.doubleIcon(GLYPH.CROP, GLYPH.STREAM, 0.9f, IconFactory.defaultColor(), 2),
                    IconFactory.doubleIcon(GLYPH.CROP, GLYPH.STREAM, 0.9f, IconFactory.disabledColor(), 2),
                    "Filters by timepoint on the live Bvv/Bdv scene, and by channel and timepoint on "
                            + "the materialized crop's canvas");
        }
        return new ActiveCTposHint(
                IconFactory.get(GLYPH.STREAM, IconFactory.defaultSize(), IconFactory.defaultColor()),
                IconFactory.get(GLYPH.STREAM, IconFactory.defaultSize(), IconFactory.disabledColor()),
                "Filters by timepoint on the live Bvv/Bdv scene.\n" +
                        "Channel has no effect here: use the viewer's Source panel to isolate channels)");
    }

    /** Refreshes {@link #activeCTposBadge} for the current materialization state. Does nothing outside Stream mode. */
    private void updateActiveCTposBadge() {
        if (activeCTposBadge == null) return;
        final ActiveCTposHint hint = activeCTposHint();
        activeCTposBadge.setIcon(hint.icon());
        activeCTposBadge.setDisabledIcon(hint.disabledIcon());
        activeCTposBadge.setToolTipText(hint.tooltip());
    }

    /**
     * Selects a region in the active BDV/BVV viewer, materializes it, and opens the prompt for automated tracing of
     * the resulting image (Stream mode only). For intensity images, the user is asked whether the region contains a
     * single cell or multiple cells
     */
    public void traceRegionInViewer() {
        materializeRegionInViewer(() -> {
            if (autotracingCmdForImage() == BinaryTracerCmd.class) { // no multi-cell binary tracer
                runAutotracingWizard(true);
                return;
            }
            final String single = "Single cell";
            final String multi = "Multiple cells";
            final String choice = guiUtils.getChoice("How many cells does the region contain?", "Cells in Region",
                    new String[]{single, multi}, (likelyMultiCell()) ? multi : single);
            if (choice != null) runAutotracingWithConfig(multi.equals(choice), null, true);
        });
    }

    /**
     * Selects a region in the active BDV/BVV viewer, materializes it, and opens the prompt for automated tracing of
     * the resulting image, without asking about the number of cells (Stream mode only)
     *
     * @param multiCell whether the multi-cell tracer is to be used instead of the single-cell one. Ignored for
     *                  binary images
     */
    public void traceRegionInViewer(final boolean multiCell) {
        materializeRegionInViewer(() -> {
            if (autotracingCmdForImage() == BinaryTracerCmd.class) runAutotracingWizard(true);
            else runAutotracingWithConfig(multiCell, null, true);
        });
    }

    // Whether the active crop likely contains several cells: more than one soma seed within it
    private boolean likelyMultiCell() {
        final var overlay = plugin.getSeedOverlay();
        final BoundingBox bounds = plugin.getMaterializedCropWorldBounds();
        if (overlay == null || bounds == null) return false;
        return overlay.list().stream().filter(sd -> "soma".equalsIgnoreCase(sd.type) && bounds.contains(sd))
                .limit(2).count() > 1;
    }

    /**
     * Selects a region in the active BDV/BVV viewer and materializes it (Stream mode only), without further prompts
     * other than for a region that is too large
     *
     * @param onMaterialized called (on the EDT) once the region is available. Not called if the selection is canceled
     *                       or fails. May be null
     */
    public void materializeRegionInViewer(final Runnable onMaterialized) {
        materializeRegionInViewer(onMaterialized, null);
    }

    /**
     * Same as {@link #materializeRegionInViewer(Runnable)}
     *
     * @param onMaterialized called (on the EDT) once the region is available. May be null
     * @param onEnded        called (on the EDT) once the attempt is over, whatever its outcome (region available,
     *                       selection canceled, or failure), and after {@code onMaterialized}. May be null
     */
    public void materializeRegionInViewer(final Runnable onMaterialized, final Runnable onEnded) {
        final Runnable ended = (onEnded == null) ? () -> {
        } : onEnded;
        if (!plugin.isStreamMode()) {
            guiError("This option is only available when data is streamed into BDV or BVV.", "Stream Mode Required");
            ended.run();
            return;
        }
        final AbstractBigViewer viewer = getActiveBigViewer();
        if (viewer == null || RegionSelector.of(viewer) == null) {
            guiError("Please display the data in BDV or BVV first.", "No Viewer");
            ended.run();
            return;
        }
        if (plugin.isPathInProgress() || viewer.isPathInProgress()) {
            guiError("Please finish or cancel the current path first.", "Path In Progress");
            ended.run();
            return;
        }
        viewer.resyncCalibrationFromActiveSource();
        RegionSelector.of(viewer).select(null, box -> {
            if (box == null) { // canceled
                ended.run();
                return;
            }
            final long bytes;
            try {
                bytes = plugin.requireMaterializationFits(box, false);
            } catch (final IllegalStateException | IllegalArgumentException ex) {
                guiError(ex.getMessage(), "Cannot Materialize Region");
                ended.run();
                return;
            }
            materializeRegion(box, false, bytes, onMaterialized, ended);
        });
    }

    /**
     * Materializes a real, pixel-backed crop of the streamed source in place as this session's own
     * Display Canvas (Stream mode only), per {@link SNT#materializeDisplayCanvas(BoundingBox)}.
     * Scoped to the current path selection if one exists ({@link PathAndFillManager#getSelectedPaths()}),
     * otherwise to every loaded path, mirroring "Create Canvas"'s own classic-mode behavior of always
     * using every loaded path, since there is no notion of a "selection"
     */
    private void materializeDisplayCanvas() {

        // Calibration otherwise only gets (re)read from the active BVV/BDV: without this, plugin.getCalibration()
        // can still be whatever BigDataLoaderCmd's best-effort fallback produced at load time (or the ardwired default
        // of 1), even though the viewer itself is rendering with the correct, real voxel  size. Resync now, before the
        // dialog's own live estimate and the actual crop both read it
        final AbstractBigViewer activeViewer = getActiveBigViewer();
        if (activeViewer != null) activeViewer.resyncCalibrationFromActiveSource();
        final MaterializeRegionDialog dialog = new MaterializeRegionDialog(this, plugin);
        if (!dialog.succeeded()) return;
        final BoundingBox box = dialog.getResolvedBoundingBox();
        // Reuses the dialog's own last estimate (exactly what is about to be read) rather than  recomputing it here,
        // so this can never disagree with what the dialog's status line just  showed the user
        materializeRegion(box, dialog.isSecondaryLayerScope(), dialog.getEstimatedBytes(), null, null);
    }

    /**
     * Reads a region of the streamed source into memory, in place, per
     * {@link SNT#materializeDisplayCanvas(BoundingBox)}. Warns about unverified calibrations and long reads
     *
     * @param box            the region
     * @param useSecondary   whether to read from the secondary layer
     * @param estimatedBytes the estimated size of the region
     * @param afterInstall   run (on the EDT) once the region is available (may be null)
     * @param onEnded        run (on the EDT) once done, whatever the outcome, after {@code afterInstall} (may be null)
     */
    private void materializeRegion(final BoundingBox box, final boolean useSecondary, final long estimatedBytes,
                                   final Runnable afterInstall, final Runnable onEnded) {
        if (!plugin.isSpacingKnownFromSource()) {
            warnIfCalibrationUnverified();
        }
        if (estimatedBytes >= MaterializeRegionDialog.LARGE_MATERIALIZATION_WARN_BYTES) {
            warnOnLargeMaterialization();
        }

        changeState(LOADING);
        showStatus("Materializing region. Please wait...", false);
        // The actual read (plugin.buildMaterializedCrop(box)) can be disk-/network-bound and slow; running it in
        // doInBackground() keeps the EDT free instead of freezing for the read's duration. installMaterializedCrop(...)
        // below touches Swing/AWT state (ImageWindow show/toFront, initialize()) and must stay on the EDT - done()
        // always runs there, so no explicit dispatching is needed for it.
        // A free EDT means the rebuildCanvasButton stays clickable during the read: without this guard, a second click
        // could launch a second overlapping background read/install, with the two done() calls racing on the EDT
        rebuildCanvasButton.setEnabled(false);
        final AbstractBigViewer viewer = getActiveBigViewer();
        if (viewer != null) viewer.updateStatus("Materializing region...", 0, -1);
        new SwingWorker<SNT.MaterializedCrop, Void>() {
            @Override
            protected SNT.MaterializedCrop doInBackground() {
                return plugin.buildMaterializedCrop(box, useSecondary);
            }

            @Override
            protected void done() {
                if (viewer != null) viewer.updateStatus("", 0, 0); // 0 nSteps hides the bar
                boolean installed = false;
                try {
                    plugin.installMaterializedCrop(get());
                    arrangeCanvases(false);
                    updateMaterializationDependentControls();
                    showStatus("Region materialized...", true);
                    installed = true;
                } catch (final Throwable ex) {
                    // get() wraps whatever doInBackground() threw in an ExecutionException; unwrap so
                    // the message matches what the synchronous call used to show.
                    final Throwable cause = (ex.getCause() != null) ? ex.getCause() : ex;
                    guiError(cause.getMessage(), "Cannot Materialize Region");
                } finally {
                    rebuildCanvasButton.setEnabled(true);
                    resetState();
                }
                // Outside the try block: a failure of the callback is not a failure to materialize
                if (installed && afterInstall != null) afterInstall.run();
                if (onEnded != null) onEnded.run();
            }
        }.execute();
    }

    private void warnOnLargeMaterialization() {
        if (plugin.getPrefs().getTemp("materialize-skipnag", false)) {
            return;
        }
        final Boolean skipnag = guiUtils.getPersistentWarning("The materialized image exceeds " +
                MaterializeRegionDialog.LARGE_MATERIALIZATION_WARN_BYTES_STRING
                + ". Depending on streaming speeds this may take a while. "
                + "Please wait until the image is assembled in RAM.", "Long Operation");
        if (skipnag != null) plugin.getPrefs().setTemp("materialize-skipnag", skipnag);
    }

    /*
     * Called only when SNT#isSpacingKnownFromSource() is false, i.e. the streamed source itself never reported real
     * voxel dimensions and SNT#getCalibration() had to fall back to a loaded Path's own calibration
     */
    private void warnIfCalibrationUnverified() {
        if (plugin.getPrefs().getTemp("materialize-calibration-skipnag", false)) {
            return;
        }
        final Boolean skipnag = guiUtils.getPersistentWarning("The pixel size of the streamed data could not be "
                + "determined automatically. The calibration of loaded paths is being used instead: verify it "
                + "actually matches the currently loaded dataset, otherwise the materialized region may be read "
                + "from the wrong location.", "Unverified Calibration");
        if (skipnag != null) plugin.getPrefs().setTemp("materialize-calibration-skipnag", skipnag);
    }

    /**
     * Registers (or clears, if {@code bvv} is null) the {@link Bvv} instance tethered to this UI.
     *
     * @param bvv the {@link Bvv} instance to tether, or null to detach
     */
    public void setBvv(final Bvv bvv) {
        if (SwingUtilities.isEventDispatchThread()) {
            setBvvOnEDT(bvv);
        } else {
            try {
                SwingUtilities.invokeAndWait(() -> setBvvOnEDT(bvv));
            } catch (final Throwable e) {
                throw new RuntimeException("Failed to set Bvv", e);
            }
        }
    }

    private void setBvvOnEDT(final Bvv bvv) {
        this.bvvSNT = bvv;
        if (bvv != null) lastActiveViewer = bvv;
        // Re-tether the seed overlay bridge to whichever viewer (if any) is now active
        if (bvvSeedHandler != null) { bvvSeedHandler.dispose(); bvvSeedHandler = null; }
        if (bvv != null) bvvSeedHandler = SeedOverlayBigViewerHandler.install(bvv, plugin.getSeedOverlay());
        syncBookmarksTabContent();
        if (bvv != null && bvv.getViewerFrame() != null) {
            if (plugin.isStreamMode()) bvv.getViewerFrame().setTitle("SNT Stream (BVV)");
            bvv.getViewerFrame().setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
            // VolumeViewerFrame's own constructor already registers a WindowListener that unconditionally
            // calls viewer.stop() (halting the render/tile-streaming thread) the instant windowClosing
            // fires, regardless of what any listener added afterward. We'll remove it and re-instate
            for (final WindowListener wl : bvv.getViewerFrame().getWindowListeners()) {
                bvv.getViewerFrame().removeWindowListener(wl);
            }
            bvv.getViewerFrame().addWindowListener(new WindowAdapter() {

                @Override
                public void windowOpened(final WindowEvent e) {
                    if (plugin.isStreamMode()) { // see arrangeDialogsMenuItem in viewsMenu
                        final DialogLayout layout = arrangeCoreDialogs(false);
                        if (layout != null) arrangeStreamViewer(layout);
                    }
                }
                @Override
                public void windowActivated(final WindowEvent e) {
                    if (bvvSNT == bvv) setLastActiveViewer(bvv);
                }
                @Override
                public void windowClosing(final WindowEvent e) {
                    if (plugin.isStreamMode()) {
                        exitRequested();
                        return;
                    }
                    // Always stop/dispose *this* window's own viewer, regardless of whether it is still
                    // the instance tracked in bvvSNT: an older Bvv left orphaned by a later setBvv() call
                    // (e.g. a second demo/tutorial opening its own instance without closing this one first)
                    // must still close itself when its own close button is clicked, rather than reaching
                    // for whatever instance bvvSNT currently happens to hold.
                    bvv.dispose();
                    if (bvvSNT == bvv) { // this window is (still) the tethered/active one; clear UI bookkeeping too
                        bvvSNT = null;
                        if (bvvSeedHandler != null) { bvvSeedHandler.dispose(); bvvSeedHandler = null; }
                        syncBookmarksTabContent();
                    }
                }
            });
            // windowOpened above may already have fired (and been missed) by the time this listener
            // was attached: BvvFunctions.show() makes the frame visible before attachControlPanel()
            // re-invokes setBvv(). Arrange now too, as a fallback
            if (plugin.isStreamMode()) {
                SwingUtilities.invokeLater(() -> {
                    final DialogLayout layout = arrangeCoreDialogs(false);
                    if (layout != null) arrangeStreamViewer(layout);
                });
            }
        }
    }

    /**
     * Registers (or clears, if {@code bdv} is null) the {@link Bdv} instance tethered to this UI.
     *
     * @param bdv the {@link Bdv} instance to tether, or null to detach
     */
    public void setBdv(final Bdv bdv) {
        if (SwingUtilities.isEventDispatchThread()) {
            setBdvOnEDT(bdv);
        } else {
            try {
                SwingUtilities.invokeAndWait(() -> setBdvOnEDT(bdv));
            } catch (final Throwable e) {
                throw new RuntimeException("Failed to set Bdv", e);
            }
        }
    }

    private void setBdvOnEDT(final Bdv bdv) {
        this.bdvSNT = bdv;
        if (bdv != null) lastActiveViewer = bdv;
        // Re-tether the seed overlay bridge to whichever viewer (if any) is now active
        if (bdvSeedHandler != null) { bdvSeedHandler.dispose(); bdvSeedHandler = null; }
        if (bdv != null) bdvSeedHandler = SeedOverlayBigViewerHandler.install(bdv, plugin.getSeedOverlay());
        syncBookmarksTabContent();
        if (bdv != null && bdv.getViewerFrame() != null) {
            if (plugin.isStreamMode()) bdv.getViewerFrame().setTitle("SNT Stream (BDV)");
            bdv.getViewerFrame().setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
            for (final WindowListener wl : bdv.getViewerFrame().getWindowListeners()) {
                bdv.getViewerFrame().removeWindowListener(wl); // see setBdvOnEDT
            }
            bdv.getViewerFrame().addWindowListener(new WindowAdapter() {

                @Override
                public void windowOpened(final WindowEvent e) {
                    if (plugin.isStreamMode()) { // see arrangeDialogsMenuItem in viewsMenu
                        final DialogLayout layout = arrangeCoreDialogs(false);
                        if (layout != null) arrangeStreamViewer(layout);
                    }
                }
                @Override
                public void windowActivated(final WindowEvent e) {
                    if (bdvSNT == bdv) setLastActiveViewer(bdv);
                }
                @Override
                public void windowClosing(final WindowEvent e) {
                    if (plugin.isStreamMode()) {
                        exitRequested();
                        return;
                    }
                    // See the twin comment in setBvvOnEDT's windowClosing: always close *this* window's own
                    // viewer, regardless of whether it is still the instance tracked in bdvSNT.
                    bdv.dispose();
                    if (bdvSNT == bdv) { // this window is (still) the tethered/active one; clear UI bookkeeping too
                        bdvSNT = null;
                        if (bdvSeedHandler != null) { bdvSeedHandler.dispose(); bdvSeedHandler = null; }
                        syncBookmarksTabContent();
                    }
                }
            });
            if (plugin.isStreamMode()) { // see comment in setBvvOnEDT
                SwingUtilities.invokeLater(() -> {
                    final DialogLayout layout = arrangeCoreDialogs(false);
                    if (layout != null) arrangeStreamViewer(layout);
                });
            }
        }
    }

    // State interface for UI state management
    private interface UIState {
        void enter();
        int getStateId();
        default void exit() {}
    }

    // State registry
    private final Map<Integer, UIState> states = new HashMap<>();

    // Initialize UI states
    private void initializeStates() {
        states.put(READY, new ReadyState());
        states.put(TRACING_PAUSED, new TracingPausedState());
        states.put(PARTIAL_PATH, new PartialPathState());
        states.put(SEARCHING, new SearchingState());
        states.put(QUERY_KEEP, new QueryKeepState());
        states.put(FILLING_PATHS, new FillingPathsState());
        states.put(FITTING_PATHS, new FittingPathsState());
        states.put(RUNNING_CMD, new AnimatedCmdState(RUNNING_CMD, "Running Command...", true));
        states.put(CACHING_DATA, simpleState(CACHING_DATA, "Caching data. This could take a while...", null, true, null));
        states.put(CALCULATING_HESSIAN_I, simpleState(CALCULATING_HESSIAN_I, "Calculating Hessian...", "Computing Hessian for main image...", true, null));
        states.put(CALCULATING_HESSIAN_II, simpleState(CALCULATING_HESSIAN_II, "Calculating Hessian (II Image)..", "Computing Hessian (secondary image)...", true, null));
        states.put(WAITING_FOR_SIGMA_POINT_I, simpleState(WAITING_FOR_SIGMA_POINT_I, "Click on a representative structure...", "Adjusting Hessian (main image)...", false, null));
        states.put(WAITING_FOR_SIGMA_CHOICE, simpleState(WAITING_FOR_SIGMA_CHOICE, "Close 'Pick Sigma &amp; Max' to continue...", null, false, null));
        states.put(LOADING, new AnimatedCmdState(LOADING, "Loading Data...", true));
        states.put(SAVING, simpleState(SAVING, "Saving...", null, true, null));
        states.put(EDITING, new EditingState());
        states.put(SNT_PAUSED, new SntPausedState());
        states.put(STREAMING, new StreamState());
    }

    /**
     * Changes this UI to a new state. Does nothing if {@code newState} is the
     * current UI state
     *
     * @param newState the new state, e.g., {@link SNTUI#READY},
     *                 {@link SNTUI#TRACING_PAUSED}, etc.
     */
    public void changeState(final int newState) {
        if (newState == currentState || plugin == null) return; // plugin may be null when exiting

        // Special case: If we are using a BVV as main tracing canvas without accessing any in RAM image, then the
        // default READY state is BVV_TRACING state. A materialized crop, however, behaves like traditional
        // mode from here on (isMaterializedCrop() true even though isStreamMode() stays true - see
        // SNT#isMaterializedCrop()): it has a real resident image, so READY/TRACING_PAUSED must be allowed
        // through as-is rather than masked as STREAMING, or the paused state becomes unobservable to
        // anything checking getState() (e.g. AbstractBigViewer.AbstractTracer#handleClick()), even though
        // the canvas label still (correctly) says "Tracing Paused"/"SNT Paused"
        final int deFactoState = ((newState == READY || newState == TRACING_PAUSED)
                        && plugin.isStreamMode() && !plugin.isMaterializedCrop())
                        ? STREAMING : newState;

        // Call exit() on current state
        UIState oldState = states.get(currentState);
        if (oldState != null) oldState.exit();
        currentState = deFactoState;

        SwingUtilities.invokeLater(() -> {
            if (currentState != deFactoState) return; // Verify state hasn't changed since we queued this
            UIState state = states.get(currentState);
            if (plugin == null) {
                SNTUtils.log("SNT resources disposed");
            } else if (state != null) {
                state.enter();
                SNTUtils.log("UI state: " + getState(currentState));
                plugin.updateTracingViewers(true);
            } else {
                SNTUtils.error("BUG: switching to an unknown state");
            }
        });
    }

    // State implementations
    private class ReadyState implements UIState {
        @Override
        public void enter() {
            keepSegment.setEnabled(false);
            junkSegment.setEnabled(false);
            completePath.setEnabled(false);
            GuiUtils.enableComponents(sourcePanel, true);
            partsNearbyCSpinner.setEnabled(isStackAvailable());
            setEnableAutoTracingComponents(true);
            fmUI.setEnabledWhileNotFilling();
            quitMenuItem.setEnabled(true);
            showPathsSelected.setEnabled(true);
            updateStatusText("Click somewhere to start a new path...");
            showOrHideFillList.setEnabled(true);
            updateRebuildCanvasButton();
        }

        @Override
        public int getStateId() {
            return WAITING_TO_START_PATH;
        }
    }

    private class TracingPausedState implements UIState {
        @Override
        public void enter() {
            keepSegment.setEnabled(false);
            junkSegment.setEnabled(false);
            completePath.setEnabled(false);
            pmUI.valueChanged(null); // Fake a selection change in the path tree
            partsNearbyCSpinner.setEnabled(isStackAvailable());
            setEnableAutoTracingComponents(false);
            plugin.discardFill();
            fmUI.setEnabledWhileNotFilling();
            quitMenuItem.setEnabled(true);
            showPathsSelected.setEnabled(true);
            updateRebuildCanvasButton();
            updateStatusText("Tracing functions disabled...");
        }

        @Override
        public int getStateId() {
            return TRACING_PAUSED;
        }
    }

    private class PartialPathState implements UIState {
        @Override
        public void enter() {
            updateStatusText("Select a point further along the structure...");
            disableEverything();
            keepSegment.setEnabled(false);
            junkSegment.setEnabled(false);
            completePath.setEnabled(true);
            partsNearbyCSpinner.setEnabled(isStackAvailable());
            setEnableAutoTracingComponents(true);
            quitMenuItem.setEnabled(false);
        }

        @Override
        public int getStateId() {
            return PARTIAL_PATH;
        }
    }

    private class SearchingState implements UIState {
        @Override
        public void enter() {
            updateStatusText("Searching for path between points...");
            disableEverything();
        }

        @Override
        public int getStateId() {
            return SEARCHING;
        }
    }

    /**
     * Enables/disables the controls that are specific to the classic ImagePlus-canvas tracing workflow
     * (not applicable while Bvv is the active tracing surface). See {@link #applyBvvControlRestrictions()}
     */
    private void setEnabledImagePlusCanvasControls(final boolean enable) {
        keepSegment.setEnabled(enable);
        junkSegment.setEnabled(enable);
        completePath.setEnabled(enable);
        showPathsSelected.setEnabled(enable);
        partsNearbyCSpinner.setEnabled(enable);
        useSnapWindow.setEnabled(enable);
        onlyActiveCTposition.setEnabled(enable && !ImpUtils.isDisplayCanvas(plugin.getImagePlus()));
        snapWindowXYsizeSpinner.setEnabled(enable);
        snapWindowZsizeSpinner.setEnabled(enable);
        assignDiameterSpinner.setEnabled(enable);
        confirmTemporarySegmentsCheckbox.setEnabled(enable);
        standardTracingRbmi.setEnabled(enable);
    }

    /**
     * Disables the ImagePlus-canvas-only controls plus A* related controls Bvv doesn't support.
     * <p>
     * {@link StreamState#enter()} applies this whenever Bvv becomes the active tracing surface. It
     * must also be re-applied by any transient "busy" state that can be entered <em>while</em> a
     * Bvv session is active (e.g. {@link FittingPathsState}, used by background batch re-trace/fit
     * helpers): {@link UIState#exit()} on the way out of {@code BVV_TRACING} unconditionally
     * re-enables these controls, and unless the new state re-disables them, they sit re-enabled
     * (and, worse, live-editable) for however long that state lasts.
     */
    private void applyBvvControlRestrictions() {
        setEnabledImagePlusCanvasControls(false);
        aStarCheckBox.setEnabled(false);
        searchAlgoChoice.setEnabled(false);
        algorithmChoiceLabel.setEnabled(false);
        if (plugin.isStreamMode()) onlyActiveCTposition.setEnabled(true); // controls frame-visibility in Bdv/Bvv
    }

    private class StreamState implements UIState {

        @Override
        public void enter() {
            updateStatusText("Stream Mode (Experimental)");
            showStatus("In-core image not available...", false);
            disableImageDependentComponents(); // Bvv is not currently aware of these
            setEnableAutoTracingComponents(true); // A* controls are not in Bvv Panel
            applyBvvControlRestrictions();
            updateMaterializationDependentControls();
            quitMenuItem.setEnabled(true);
        }

        @Override
        public void exit() {
            aStarCheckBox.setEnabled(true);
            searchAlgoChoice.setEnabled(true);
            algorithmChoiceLabel.setEnabled(true);
            setEnabledImagePlusCanvasControls(true);
        }

        @Override
        public int getStateId() {
            return STREAMING;
        }
    }


    private class QueryKeepState implements UIState {
        @Override
        public void enter() {
            final String plausibilityNote = (curationManager != null)
                    ? curationManager.getStatusSummary() : null;
            if (plausibilityNote != null) {
                updateStatusText("Keep this new path segment? " + plausibilityNote);
            } else {
                updateStatusText("Keep this new path segment?");
            }
            disableEverything();
            keepSegment.setEnabled(true);
            junkSegment.setEnabled(true);
        }

        @Override
        public int getStateId() {
            return QUERY_KEEP;
        }
    }

    private class FillingPathsState implements UIState {
        @Override
        public void enter() {
            updateStatusText("Filling out selected paths...");
            disableEverything();
            fmUI.setEnabledWhileFilling();
        }

        @Override
        public int getStateId() {
            return FILLING_PATHS;
        }
    }

    private class FittingPathsState implements UIState {
        @Override
        public void enter() {
            updateStatusText("Fitting volumes around selected paths...");
            if (plugin.isStreamMode()) {
                applyBvvControlRestrictions();
                updateMaterializationDependentControls();
            }
        }

        @Override
        public int getStateId() {
            return FITTING_PATHS;
        }
    }

    private class AnimatedCmdState implements UIState {
        static final String[] BRAILLE = {"⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏"};
        final String[] SPINNER_FRAMES = new String[BRAILLE.length];
        final int id;
        final String statusMsg;
        final boolean disableEverything;
        Timer runningAnimationTimer;
        int spinnerIndex = 0;

        AnimatedCmdState(final int id, final String statusMsg, final boolean disableEverything) {
            this.id = id;
            this.statusMsg = statusMsg;
            this.disableEverything = disableEverything;

            for (int i = 0; i < BRAILLE.length; i++) {
                SPINNER_FRAMES[i] = "<html><strong>" + statusMsg + " <span style='font-size:1.1em'>"
                        + BRAILLE[i] + " " + BRAILLE[i] + " " + BRAILLE[i] + "</span></strong></html>";
            }
        }

        @Override
        public void enter() {
            updateStatusText(statusMsg);
            if (disableEverything) disableEverything();
            spinnerIndex = 0;
            runningAnimationTimer = new Timer(150, e -> {
                spinnerIndex = (spinnerIndex + 1) % SPINNER_FRAMES.length;
                statusText.setText(SPINNER_FRAMES[spinnerIndex]);
            });
            runningAnimationTimer.start();
        }

        @Override
        public int getStateId() {
            return id;
        }

        @Override
        public void exit() {
            if (runningAnimationTimer != null) {
                runningAnimationTimer.stop();
                runningAnimationTimer = null;
            }
        }
    }

    private class EditingState implements UIState {
        @Override
        public void enter() {
            if (noPathsError()) return;
            plugin.setCanvasLabelAllPanes(InteractiveTracerCanvas.EDIT_MODE_LABEL);
            updateStatusText("Editing Mode. Tracing functions disabled...");
            disableEverything();
            keepSegment.setEnabled(false);
            junkSegment.setEnabled(false);
            completePath.setEnabled(false);
            partsNearbyCSpinner.setEnabled(isStackAvailable());
            setEnableAutoTracingComponents(false);
            getFillManager().setVisible(false);
            showOrHideFillList.setEnabled(false);
        }

        @Override
        public int getStateId() {
            return EDITING;
        }
    }

    private class SntPausedState implements UIState {
        @Override
        public void enter() {
            updateStatusText("SNT is paused. Core functions disabled...");
            disableEverything();
            keepSegment.setEnabled(false);
            junkSegment.setEnabled(false);
            completePath.setEnabled(false);
            partsNearbyCSpinner.setEnabled(isStackAvailable());
            setEnableAutoTracingComponents(false);
            getFillManager().setVisible(false);
            showOrHideFillList.setEnabled(false);
        }

        @Override
        public int getStateId() {
            return SNT_PAUSED;
        }
    }

    protected void resetState() {
        plugin.pauseTracing(!plugin.accessToValidImageData() || plugin.tracingHalted, false); // will set UI state
    }

    /**
     * Displays an error message.
     *
     * @param msg the error message
     */
    public void error(final String msg) {
        plugin.error(msg); // centered on active window (ImageWindow, etc.)
    }

    /*
     * These guiError(...) overloads mirror GuiUtils#error(...) but additionally log the message via
     * SNTUtils.error(..., false) first, giving every internal validation/failure dialog a permanent record,
     */
    private void guiError(final String msg) {
        //SNTUtils.error(msg, false);
        guiUtils.error(msg);
    }

    private void guiError(final String msg, final String title) {
        //SNTUtils.error(msg, false);
        guiUtils.error(msg, title);
    }

    private void guiError(final String msg, final String title, final String helpURI) {
        //SNTUtils.error(msg, false);
        guiUtils.error(msg, title, helpURI);
    }

    public void showMessage(final String msg, final String title) {
        plugin.showMessage(msg, title);
    }

    private boolean isStackAvailable() {
        return plugin != null && !plugin.is2D();
    }

    /* User inputs for multidimensional images */
    private JPanel sourcePanel(final ImagePlus imp) {
        final JPanel sourcePanel = new JPanel(new GridBagLayout());
        final boolean hasChannels = imp != null && imp.getNChannels() > 1;
        final boolean hasFrames = imp != null && imp.getNFrames() > 1;

        final JSpinner channelSpinner = GuiUtils.Fields.integerSpinner(plugin.channel, 1,
                (hasChannels) ? imp.getNChannels() : 1, 1, true);
        final JSpinner frameSpinner = GuiUtils.Fields.integerSpinner(plugin.frame, 1,
                (hasFrames) ? imp.getNFrames() : 1, 1, true);

        final JButton applyPositionButton = new JButton("Reload");
        registerInCommandFinder(applyPositionButton, null, "Main Tab");
        final ChangeListener spinnerListener = e -> applyPositionButton.setText(
                ((int) channelSpinner.getValue() == plugin.channel && (int) frameSpinner.getValue() == plugin.frame)
                        ? "Reload"
                        : "Apply");
        channelSpinner.addChangeListener(spinnerListener);
        frameSpinner.addChangeListener(spinnerListener);
        channelSpinner.setEnabled(hasChannels);
        frameSpinner.setEnabled(hasFrames);
        applyPositionButton.addActionListener(e -> {
            if (!plugin.accessToValidImageData() && plugin.getLoadedData() == null) {
                guiError("There is no valid image data to be loaded.");
                return;
            }
            if (!plugin.accessToValidImageData() && plugin.getLoadedData() != null) {
                cachedDataFallbackPrompt();
                return;
            }
            if (plugin.getImagePlus() == null) {
                guiError("Tracing image is no longer available.");
                return;
            }
            if (imgDimensionsChanged() && guiUtils.getConfirmation(
                    "Image properties seem to have changed significantly since it was last imported. "
                            + "You may need to re-initialize SNT to avoid conflicts with cached properties. Re-initialize now?",
                    "Modified Image", "Yes. Re-inialize", "No. Attempt Reloading")) {
                plugin.initialize(plugin.getImagePlus());
                return;
            }
            final int newC = (int) channelSpinner.getValue();
            final int newT = (int) frameSpinner.getValue();
            loadImagefromGUI(newC, newT);
        });

        final JCheckBox autoCTcheckbox = new JCheckBox("Auto-load channel/frame when starting new paths", plugin.autoCT);
        registerInCommandFinder(autoCTcheckbox, "Toggle Auto-load CT Position of New Paths",
                "Main Tab", "Data Source");
        GuiUtils.addTooltip(autoCTcheckbox, "Automatically loads the active channel and frame of the starting " +
                "node of newly created paths.<br>" +
                "NB: This option may be incompatible with secondary layers and Z-projection overlays.");
        autoCTcheckbox.addActionListener(e -> {
            plugin.autoCT = autoCTcheckbox.isSelected();
            updateSettingsString();
            if (plugin.autoCT) warnOnAutoCTcompatibilitySelf();
        });

        final JPanel positionPanel = new JPanel(new FlowLayout(FlowLayout.LEADING, autoCTcheckbox.getIconTextGap(), 0));
        positionPanel.add(GuiUtils.leftAlignedLabel("Channel", true));
        positionPanel.add(channelSpinner);
        positionPanel.add(GuiUtils.leftAlignedLabel(" Frame", true));
        positionPanel.add(frameSpinner);
        positionPanel.add(applyPositionButton);

        final GridBagConstraints gdb = GuiUtils.defaultGbc();
        gdb.gridwidth = 1;
        sourcePanel.add(positionPanel, gdb);
        gdb.gridx = 0;
        gdb.gridy++;
        sourcePanel.add(autoCTcheckbox, gdb);
        return sourcePanel;
    }

    private void warnOnAutoCTcompatibilitySelf() {
        if (plugin.getPrefs().getTemp("autoct-skipnag", false)) {
            return;
        }
        final boolean secLayer = plugin.isTracingOnSecondaryImageAvailable() || plugin.isSecondaryImageFileLoaded();
        final AbstractButton overlayCheckbox = commandFinder.getRegisteredComponent("Overlay MIP(s)");
        final boolean overlayMip = overlayCheckbox != null && overlayCheckbox.isSelected();
        if (secLayer || overlayMip) {
            final Boolean skipnag = guiUtils.getPersistentWarning("This option may conflict with " +
                    "<i>Overlay MIP(s)</i> and <i>Trace/Fill on Secondary Layer</i> settings. You should " +
                    "consider disabling them if tracing becomes inaccurate.", "Possible Conflict");
            if (skipnag != null) plugin.getPrefs().setTemp("autoct-skipnag", skipnag);
        }
    }

    private void warnOnAutoCTcompatibilityOthers() {
        if (plugin.autoCT && !plugin.getPrefs().getTemp("autoct-skipnag", false)) {
            final Boolean skipnag = guiUtils.getPersistentWarning("This option may conflict with " +
                    "<i>Auto-load CT position of new paths</i>. You should consider " +
                    "disabling it if tracing becomes inaccurate.", "Possible Conflict");
            if (skipnag != null) plugin.getPrefs().setTemp("autoct-skipnag", skipnag);
        }
    }

    private void cachedDataFallbackPrompt() {
        final ImagePlus cached = plugin.getLoadedDataAsImp();
        if (cached != null && guiUtils.getConfirmation("Image seems to have been closed. Recover cached data?",
                "Original Image Closed", "Recover", "Ignore")) {
            plugin.initialize(cached);
            if (ImpUtils.isVirtualStack(cached))
                guiError("Data was recovered as a virtual stack. Some functionality may not be available.");
        }
    }

    private boolean imgDimensionsChanged() {
        final ImagePlus imp = plugin.getImagePlus();
        if (imp.getWidth() != plugin.getWidth() || plugin.getHeight() != imp.getHeight()
                || plugin.getDepth() != imp.getNSlices() || plugin.getChannel() > imp.getNChannels()
                || plugin.getFrame() > imp.getNFrames())
            return true;
        final Calibration cal = imp.getCalibration();
        return (plugin.getPixelWidth() != cal.pixelWidth || plugin.getPixelHeight() != cal.pixelHeight
                || plugin.getPixelDepth() != cal.pixelDepth);
    }

    protected void loadImagefromGUI(final int newC, final int newT) {
        final boolean reload = newC == plugin.channel && newT == plugin.frame;
        if (!reload && askUserConfirmation
                && !guiUtils
                .getConfirmation(
                        "You are currently tracing position C=" + plugin.channel + ", T=" + plugin.frame
                                + ". Start tracing C=" + newC + ", T=" + newT + "?",
                        "Change Hyperstack Position?")) {
            return;
        }
        // take this opportunity to update 3-pane status
        updateSinglePaneFlag();
        abortCurrentOperation();
        changeState(LOADING);
        plugin.reloadImage(newC, newT); // nullifies hessianData
        if (!reload)
            plugin.getImagePlus().setPosition(newC, plugin.getImagePlus().getZ(), newT);
        plugin.showMIPOverlays(0);
        if (plugin.isSecondaryDataAvailable()) {
            flushSecondaryDataPrompt();
        }
        resetState();
        showStatus(reload ? "Image reloaded into memory..." : null, true);
    }

    private JPanel viewsPanel() {
        final JPanel viewsPanel = new JPanel(new GridBagLayout());
        final GridBagConstraints gdb = GuiUtils.defaultGbc();
        gdb.gridwidth = 3;

        final JCheckBox zoomAllPanesCheckBox = new JCheckBox("Apply zoom changes to all views",
                !plugin.isZoomAllPanesDisabled());
        zoomAllPanesCheckBox.setEnabled(!plugin.isStreamMode());
        registerInCommandFinder(zoomAllPanesCheckBox, "Toggle Apply Zoom Changes to All Views",
                "Options Tab");
        zoomAllPanesCheckBox
                .addItemListener(e -> plugin.disableZoomAllPanes(e.getStateChange() == ItemEvent.DESELECTED));
        viewsPanel.add(zoomAllPanesCheckBox, gdb);
        ++gdb.gridy;

        final CheckboxSpinner mipCS = new CheckboxSpinner(new JCheckBox("Overlay MIP(s) at "),
                GuiUtils.Fields.integerSpinner(20, 10, 80, 1, true));
        registerInCommandFinder(mipCS.getCheckBox(), "Toggle Overlay MIP(s)", "Options Tab");
        mipCS.getSpinner().addChangeListener(e -> mipCS.setSelected(false));
        mipCS.appendLabel(" % opacity");
        mipCS.setEnabled(!plugin.isStreamMode());
        mipCS.getCheckBox().addActionListener(e -> {
            if (!accessToValidImagePlus()) {
                noValidImagePlusError();
                mipCS.setSelected(false);
            } else if (plugin.is2D()) {
                guiError(plugin.getImagePlus().getTitle() + " has no depth. Cannot generate projection.");
                mipCS.setSelected(false);
            } else {
                plugin.showMIPOverlays(false, (mipCS.isSelected()) ? (int) mipCS.getValue() * 0.01 : 0);
                if  (mipCS.isSelected()) warnOnAutoCTcompatibilityOthers();
            }
        });
        mipCS.setToolTipText("Overlay a maximum intensity projection over tracing views");
        viewsPanel.add(mipCS, gdb);
        ++gdb.gridy;

        final String bLabel = (plugin.getSinglePane()) ? "Display" : "Rebuild";
        final JButton refreshPanesButton = new JButton(bLabel + " ZY/XZ Views");
        refreshPanesButton.setEnabled(!plugin.isStreamMode()); // TODO: NPE w/ materialized crops because SNT#xy remains null
        registerInCommandFinder(refreshPanesButton, "Display/Rebuild ZY/XZ Views", "Options Tab");
        refreshPanesButton.addActionListener(e -> {
            if (plugin.isStreamMode()) {
                guiError("This option is not available in Stream mode.");
                return;
            }
            final boolean noImageData = !plugin.accessToValidImageData();
            if (noImageData && pathAndFillManager.size() == 0) {
                guiError("No paths exist to compute side-view canvases.");
                return;
            }
            if (plugin.getImagePlus() == null) {
                guiError("There is no loaded image. Please load one or create a display canvas.",
                        "No Canvas Exist");
                return;
            }
            if (plugin.is2D()) {
                guiError(plugin.getImagePlus().getTitle() + " has no depth. Cannot generate side views!");
                return;
            }
            showStatus("Rebuilding ZY/XZ views...", false);
            changeState(LOADING);
            try {
                plugin.setSinglePane(false);
                plugin.rebuildZYXZpanes();
                arrangeCanvases(false);
                showStatus("ZY/XZ views reloaded...", true);
                refreshPanesButton.setText("Rebuild ZY/XZ views");
            } catch (final Throwable t) {
                final boolean oom = t instanceof OutOfMemoryError;
                if (oom) {
                    guiError(SNTUtils.reportOutOfMemory("loading side views", null, t, false));
                } else {
                    guiUtils.error(t);
                }
                plugin.setSinglePane(true);
                if (noImageData) {
                    plugin.rebuildDisplayCanvases();
                    arrangeCanvases(false);
                }
                showStatus(oom ? "Out of memory error..." : "Side views could not be loaded...", true);
            } finally {
                resetState();
            }
        });

        rebuildCanvasButton = new JButton();
        registerInCommandFinder(rebuildCanvasButton, "Create/Rebuild Canvas", "Options Tab");
        updateRebuildCanvasButton();
        rebuildCanvasButton.addActionListener(e -> {
            if (pathAndFillManager.size() == 0 && !plugin.isStreamMode()) {
                guiError("No paths exist to compute a display canvas.");
                return;
            }
            if (plugin.isStreamMode()) {
                materializeDisplayCanvas();
                return;
            }

            String msg;
            if (accessToValidImagePlus()) {
                msg = "Replace current image with a display canvas and ";
            } else if (!plugin.getPathAndFillManager().allPathsShareSameSpatialCalibration()) {
                msg = "You seem to have loaded paths associated with images with conflicting spatial calibration.";
            } else {
                // Catches paths loaded without ever loading an image, and an image that was loaded then closed.
                // Either way there is no live image to inherit calibration from, so always ask
                msg = "No image is currently associated with these paths.";
            }
            if (!okToCreateCanvas(msg)) return;
            changeState(LOADING);
            showStatus("Resizing Canvas...", false);
            try {
                if (plugin.isUnsavedChanges())
                    plugin.getPathAndFillManager().getBoundingBox(true);
                plugin.closeAndResetAllPanes(); // flush cashed data as needed
                updateSinglePaneFlag();
                plugin.rebuildDisplayCanvases(); // will change UI state
                arrangeCanvases(false);
                showStatus("Canvas rebuilt...", true);
            } catch (final Throwable t) {
                final boolean oom = t instanceof OutOfMemoryError;
                if (oom) {
                    guiError(SNTUtils.reportOutOfMemory("creating a canvas this large", null, t, false));
                } else {
                    guiUtils.error(t);
                }
                showStatus(oom ? "Out of memory error..." : "Canvas could not be rebuilt...", true);
            } finally {
                resetState();
            }
        });
        final JButton invertLutButton = new JButton(IconFactory.buttonIcon('\uf042', true, IconFactory.defaultColor()));
        invertLutButton.setToolTipText("Invert LUT of tracing views / Change background of Display Canvas");
        registerInCommandFinder(invertLutButton, "Invert LUT / Change Canvas Background", "Options Tab", "Views");
        invertLutButton.addActionListener(e -> {
            final ImagePlus imp = plugin.getImagePlus();
            if (imp == null) {
                guiError((plugin.isStreamMode()) ? "No materialized region exists." : "No image available.", "No Image Exists");
            } else if (ImpUtils.isDisplayCanvas(imp) && imp.getNDimensions() == 2 && imp.getBitDepth() == 8) {
                switch(imp.getProcessor().get(0, 0)) {
                    case 0 -> imp.getProcessor().set(128);
                    case 128 -> imp.getProcessor().set(255);
                    default -> imp.getProcessor().set(0);
                }
                imp.updateAndRepaintWindow();
            } else
                Stream.of(plugin.getImagePlus(SNT.XY_PLANE), plugin.getImagePlus(SNT.XZ_PLANE), plugin.getImagePlus(SNT.ZY_PLANE))
                        .filter(Objects::nonNull).forEach(ImpUtils::invertLut);
        });
        invertLutButton.setPreferredSize(new Dimension(
                invertLutButton.getPreferredSize().width,
                rebuildCanvasButton.getPreferredSize().height));
        // Disable fill/weightx (set by defaultGbc) so buttons render at their preferred size
        gdb.fill = GridBagConstraints.NONE;
        gdb.weightx = 0;
        gdb.insets = new Insets(InternalUtils.MARGIN, 0, InternalUtils.MARGIN, 0);
        gdb.gridwidth = 1;
        gdb.gridx = 0;
        viewsPanel.add(invertLutButton, gdb);
        gdb.gridx = 1;
        viewsPanel.add(rebuildCanvasButton, gdb);
        gdb.gridx = 2;
        viewsPanel.add(refreshPanesButton, gdb);
        return viewsPanel;
    }

    private boolean okToCreateCanvas(final String promptMsg) {
        // Stream mode does not reach here: rebuildCanvasButton click handler branches to  materializeDisplayCanvas()
        // before this method is called
        final boolean nag = plugin.getPrefs().getTemp("pathscaling-nag", true);
        boolean reset = plugin.getPrefs().getTemp("pathscaling", true);
        if (nag) {
            final boolean[] options = guiUtils.getPersistentConfirmation(promptMsg //
                            + " Reset spatial calibration of paths?<br>" //
                            + "This will force paths and display canvas(es) to have unitary spacing ("//
                            + "1px&rarr;1" + GuiUtils.micrometer() + "). Path lengths will be preserved.",//
                    "Reset Path Calibrations?");
            plugin.getPrefs().setTemp("pathscaling", reset = options[0]);
            plugin.getPrefs().setTemp("pathscaling-nag", !options[1]);
        }
        if (reset) {
            if (accessToValidImagePlus()) {
                plugin.getImagePlus().close();
                if (plugin.getImagePlus() != null) {
                    // user canceled the "save changes" dialog
                    return false;
                }
                plugin.closeAndResetAllPanes();
                plugin.tracingHalted = true;
            }
            plugin.getPathAndFillManager().resetSpatialSettings(true);
            SNTUtils.log("Spatial calibration reset");
        }
        return true;
    }

    private void validateImgDimensions() {
        if (!plugin.getPrefs().getTemp(SNTPrefs.RESIZE_REQUIRED, false) || plugin.isStreamMode()) {
            // In stream mode there is nothing to suggest: PathAndFillManager has already been sent as queueNotice via SNTUtils.warn()
            return;
        }
        final StringBuilder sb = new StringBuilder("<HTML>To visualize out-of-bounds nodes you can:<ul>");
        String type = "canvas";
        if (plugin.accessToValidImageData()) {
            type = "image";
            sb.append("<li>Use Image&rarr;Adjust&rarr;Canvas Size..., then press <i>Reload</i> in the Main tab</li>");
            sb.append("<li>Close image then use <i>Create Canvas</i> in the Options tab</li>");
        }
        else {
            sb.append("<li>Use the <i>Create/Resize Canvas</i> commands in the Options tab</li>");
        }
        sb.append("<li>Replace current ").append(type).append(" using File&rarr;Choose Tracing Image...</li>");
        GuiUtils.Notices.queueNotice(sb.toString(), null, null);
    }

    private void updateSinglePaneFlag() {
        if (plugin.getImagePlus(MultiDThreePanes.XZ_PLANE) == null
                && plugin.getImagePlus(MultiDThreePanes.ZY_PLANE) == null)
            plugin.setSinglePane(true);
    }

    private JPanel tracingPanel() {
        final JPanel tPanel = new JPanel(new GridBagLayout());
        final GridBagConstraints gdb = GuiUtils.defaultGbc();

        confirmTemporarySegmentsCheckbox = new JCheckBox("Confirm temporary segments",
                confirmTemporarySegments);
        registerInCommandFinder(confirmTemporarySegmentsCheckbox, "Toggle Confirm Temporary Segments",
                "Options Tab");
        tPanel.add(confirmTemporarySegmentsCheckbox, gdb);
        ++gdb.gridy;

        final JCheckBox confirmCheckbox = new JCheckBox("Pressing 'Y' twice finishes path", finishOnDoubleConfimation);
        final JCheckBox finishCheckbox = new JCheckBox("Pressing 'N' twice cancels path", discardOnDoubleCancellation);
        final JPanel subOptionsPanel = new JPanel(new GridBagLayout());
        final GridBagConstraints subGdb = GuiUtils.defaultGbc();
        subGdb.insets.left = (int) new JCheckBox("").getPreferredSize().getWidth();
        subOptionsPanel.add(confirmCheckbox, subGdb);
        ++subGdb.gridy;
        subOptionsPanel.add(finishCheckbox, subGdb);

        confirmTemporarySegmentsCheckbox.addItemListener(e -> {
            final boolean selected = e.getStateChange() == ItemEvent.SELECTED;
            if (selected && plugin.rubberBandTracing) {
                if (!guiUtils.getConfirmation(
                        "Enabling segment confirmation will disable Live Preview tracing. Proceed?",
                        "Disable Live Preview Tracing?")) {
                    // User canceled or dismissed: revert via invokeLater to avoid re-entrant ItemListener call
                    SwingUtilities.invokeLater(() -> confirmTemporarySegmentsCheckbox.setSelected(false));
                    return;
                }
                plugin.rubberBandTracing = false;
                if (standardTracingRbmi != null) standardTracingRbmi.setSelected(true);
            }
            confirmTemporarySegments = selected;
            GuiUtils.enableComponents(subOptionsPanel, confirmTemporarySegments);
            updateSettingsString();
        });
        // Initialize sub-options state
        GuiUtils.enableComponents(subOptionsPanel, confirmTemporarySegments);

        confirmCheckbox.addItemListener(e -> finishOnDoubleConfimation = (e.getStateChange() == ItemEvent.SELECTED));
        finishCheckbox.addItemListener(e -> discardOnDoubleCancellation = (e.getStateChange() == ItemEvent.SELECTED));

        // add tooltips
        GuiUtils.addTooltip(confirmTemporarySegmentsCheckbox,
                "<html>Whether each traced segment requires explicit confirmation (Y) before being added to the path.<br>" +
                        "When disabled, segments are confirmed automatically. Note that double-click finishes a path directly,<br>" +
                        "and the last confirmed segment can always be undone with the 'Z' key.");
        GuiUtils.addTooltip(confirmCheckbox,
                "When confirming segments is enabled: press Y twice in quick succession to finish the path");
        GuiUtils.addTooltip(finishCheckbox,
                "When confirming segments is enabled: press N twice in quick succession to cancel the path");

        tPanel.add(subOptionsPanel, gdb);
        ++gdb.gridy;

        final JCheckBox activateFinishedPathCheckbox = new JCheckBox("Finishing a path selects it",
                plugin.getPrefs().getAutoSelectionOfFinishedPath());
        registerInCommandFinder(activateFinishedPathCheckbox, "Toggle Finishing a Path Selects It",
                "Options Tab");
        GuiUtils.addTooltip(activateFinishedPathCheckbox, "Whether the path being traced should automatically be selected once finished.");
        activateFinishedPathCheckbox.addItemListener(e -> plugin.getPrefs().setAutoSelectionOfFinishedPath(e.getStateChange() == ItemEvent.SELECTED));
        tPanel.add(activateFinishedPathCheckbox, gdb);
        ++gdb.gridy;

        final JCheckBox requireShiftToForkCheckbox = new JCheckBox("Require 'Shift' to branch off a path", plugin.getPrefs().getRequireShiftToFork());
        registerInCommandFinder(requireShiftToForkCheckbox, "Toggle Require 'Shift' to Branch Off a Path",
                "Options Tab");
        GuiUtils.addTooltip(requireShiftToForkCheckbox, "When branching off a path: Use Shift+Alt+click or Alt+click at the forking node? "
                + "NB: Alt+click is a common trigger for window dragging on Linux. Use Super+Alt+click to circumvent OS conflicts.");
        requireShiftToForkCheckbox.addItemListener(e -> plugin.getPrefs().setRequireShiftToFork(e.getStateChange() == ItemEvent.SELECTED));
        tPanel.add(requireShiftToForkCheckbox, gdb);
        return tPanel;

    }

    private JPanel pathOptionsPanel() {
        final JPanel intPanel = new JPanel(new GridBagLayout());
        final GridBagConstraints gdb = GuiUtils.defaultGbc();
        diametersCheckBox = new JCheckBox("Draw diameters", plugin.getDrawDiameters());
        registerInCommandFinder(diametersCheckBox, "Toggle Draw Diameters", "Options Tab");
        diametersCheckBox.addItemListener(e -> plugin.setDrawDiameters(e.getStateChange() == ItemEvent.SELECTED));
        if (plugin.isStreamMode()) {
            // In Stream mode this only affects a materialized crop's canvas, never the
            // live Bvv/Bdv scene. Flag that scope with the same badge used elsewhere
            final JPanel diametersRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
            diametersRow.add(diametersCheckBox);
            intPanel.add(diametersRow, gdb);
        } else {
            intPanel.add(diametersCheckBox, gdb);
        }
        ++gdb.gridy;
        intPanel.add(assignDiameterPanel(), gdb);
        ++gdb.gridy;
        // Indent sub-panels to align their labels with the checkbox icon
        final int indent = diametersCheckBox.getIconTextGap();
        gdb.insets = new Insets(0, indent, 0, 0);
        intPanel.add(transparencyDefPanel(), gdb);
        ++gdb.gridy;
        intPanel.add(transparencyOutOfBoundsPanel(), gdb);
        ++gdb.gridy;
        intPanel.add(nodePanel(), gdb);
        GuiUtils.enableComponents(intPanel, !plugin.isStreamMode());
        return intPanel;
    }

    private JPanel assignDiameterPanel() {
        final double step = plugin.getMinimumSeparation();
        // manualRadius is the live state; it is seeded from the persisted SNTPrefs#loadPluginPrefs()
        // before this panel is ever built
        final boolean enabled = plugin.manualRadius != SNT.SCROLL_DIAMETER_DISABLED;
        final double initVal = plugin.manualRadius > 0 ? plugin.manualRadius * 2 : 0;
        assignDiameterSpinner = GuiUtils.Fields.doubleSpinner(initVal, 0, 999, step, 3);
        assignDiameterSpinner.setEnabled(enabled);
        assignDiameterSpinner.addChangeListener(e -> {
            if (plugin.manualRadius == SNT.SCROLL_DIAMETER_DISABLED) return; // ignore while checkbox is off
            final double d = (double) assignDiameterSpinner.getValue();
            final double current = plugin.manualRadius > 0 ? plugin.manualRadius * 2 : 0d;
            if (d == current) return; // programmatic update, nothing to do
            plugin.manualRadius = (d <= 0) ? 0 : d / 2;
            plugin.updateAllViewers();
        });
        assignDiameterResetButton = resetButton("interactive diameter");
        assignDiameterResetButton.setEnabled(enabled);
        assignDiameterResetButton.addActionListener(e -> {
            plugin.manualRadius = 0;
            assignDiameterSpinner.setValue(0d);
            plugin.updateAllViewers();
            showStatus("Interactive diameter reset", true);
        });
        assignDiameterCheckBox = new JCheckBox("Assign diameter (Ctrl+mouse wheel): ", enabled);
        registerInCommandFinder(assignDiameterCheckBox, "Toggle Ctrl+Scroll Diameter Assignment", "Options Tab");
        assignDiameterCheckBox.addItemListener(e -> {
            final boolean on = e.getStateChange() == ItemEvent.SELECTED;
            plugin.getPrefs().setScrollDiameterEnabled(on);
            if (on) {
                final double d = (double) assignDiameterSpinner.getValue();
                plugin.manualRadius = (d > 0) ? d / 2 : 0;
            } else {
                plugin.manualRadius = SNT.SCROLL_DIAMETER_DISABLED;
            }
            assignDiameterSpinner.setEnabled(on);
            assignDiameterResetButton.setEnabled(on);
            plugin.updateAllViewers();
        });
        final JPanel p = new JPanel();
        p.setOpaque(false);
        p.setLayout(new GridBagLayout());
        final GridBagConstraints c = GuiUtils.defaultGbc();
        c.fill = GridBagConstraints.HORIZONTAL;
        c.gridx = 0;
        c.gridy = 0;
        c.gridwidth = 3;
        c.ipadx = 0;
        p.add(assignDiameterCheckBox);
        c.gridx = 1;
        p.add(assignDiameterSpinner, c);
        c.fill = GridBagConstraints.NONE;
        c.gridx = 2;
        p.add(assignDiameterResetButton);
        GuiUtils.addTooltip(p, "<html>Diameter assigned to path nodes via Ctrl+scroll wheel on the canvas.<br>"
                + "Uncheck to use Ctrl+scroll for native zoom operation.");
        return p;
    }

    protected void updateAssignDiameterSpinner() {
        if (assignDiameterSpinner == null) return;
        final boolean enabled = plugin.manualRadius != SNT.SCROLL_DIAMETER_DISABLED;
        assignDiameterSpinner.setValue(plugin.manualRadius > 0 ? plugin.manualRadius * 2 : 0d);
        assignDiameterSpinner.setEnabled(enabled);
        if (assignDiameterResetButton != null) assignDiameterResetButton.setEnabled(enabled);
        if (assignDiameterCheckBox != null) assignDiameterCheckBox.setSelected(enabled);
    }

    private JPanel nodePanel() {
        final JSpinner nodeSpinner = GuiUtils.Fields.doubleSpinner((plugin.getXYCanvas() == null) ? 1 : plugin.getXYCanvas().nodeDiameter(), 0.5, 100, .5, 1);
        ((JSpinner.DefaultEditor)nodeSpinner.getEditor()).getTextField().addFocusListener(new FocusAdapter() {
            @Override
            public void focusGained(final FocusEvent e) {
                // sync value in case it has been changed by script via #setRenderingScale
                nodeSpinner.setValue(plugin.getXYCanvas().nodeDiameter());
            }
            @Override
            public void focusLost(final FocusEvent e) {
                if (recorder != null)
                    recorder.recordCmd("snt.getUI().setRenderingScale("
                            + SNTUtils.formatDouble((double) nodeSpinner.getValue(), 1) + ")");
            }

        });
        nodeSpinner.addChangeListener(e -> setRenderingScale((double) nodeSpinner.getValue()));
        final JButton defaultsButton = resetButton("node scale");
        defaultsButton.addActionListener(e -> {
            setRenderingScale(-1);
            nodeSpinner.setValue(plugin.getXYCanvas().nodeDiameter());
            if (recorder != null)
                recorder.recordCmd("snt.getUI().setRenderingScale(-1)");
            showStatus("Node scale reset", true);
        });
        final JPanel p = InternalUtils.getGlassPanel();
        final GridBagConstraints c = GuiUtils.defaultGbc();
        c.fill = GridBagConstraints.HORIZONTAL;
        c.gridx = 0;
        c.gridy = 0;
        c.gridwidth = 3;
        c.ipadx = 0;
        p.add(GuiUtils.leftAlignedLabel("Rendering scale: ", true));
        c.gridx = 1;
        p.add(nodeSpinner, c);
        c.fill = GridBagConstraints.NONE;
        c.gridx = 2;
        p.add(defaultsButton);
        GuiUtils.addTooltip(p, "The scaling factor for path nodes"
                + (plugin.isStreamMode() ? ". In Stream mode, applies only to a materialized crop." : ""));
        return p;
    }

    private JPanel transparencyDefPanel() {
        final JSpinner defTransparencySpinner = GuiUtils.Fields.integerSpinner(
                (plugin.getXYCanvas() == null) ? 100 : plugin.getXYCanvas().getDefaultTransparency(), 0, 100, 1, true);
        defTransparencySpinner.addChangeListener(e -> setDefaultTransparency((int)(defTransparencySpinner.getValue())));
        final JButton defTransparencyButton = resetButton("default transparency");
        defTransparencyButton.addActionListener(e -> {
            setDefaultTransparency(100);
            defTransparencySpinner.setValue(100);
            showStatus("Default transparency reset", true);
        });

        final JPanel p = InternalUtils.getGlassPanel();
        final GridBagConstraints c = GuiUtils.defaultGbc();
        c.fill = GridBagConstraints.HORIZONTAL;
        c.gridx = 0;
        c.gridy = 0;
        c.gridwidth = 3;
        c.ipadx = 0;
        p.add(GuiUtils.leftAlignedLabel("Centerline opacity (%): ", true));
        c.gridx = 1;
        p.add(defTransparencySpinner, c);
        c.fill = GridBagConstraints.NONE;
        c.gridx = 2;
        p.add(defTransparencyButton);
        GuiUtils.addTooltip(p, "Rendering opacity (0-100%) for diameters and segments connecting path nodes"
                + (plugin.isStreamMode() ? ". In Stream mode, applies only to a materialized crop." : ""));
        return p;
    }

    private JPanel transparencyOutOfBoundsPanel() {
        transparencyOutOfBoundsSpinner = GuiUtils.Fields.integerSpinner(
                (plugin.getXYCanvas() == null) ? 100 : plugin.getXYCanvas().getOutOfBoundsTransparency(), 0, 100, 1,
                true);
        transparencyOutOfBoundsSpinner.addChangeListener(e -> setOutOfBoundsTransparency((int)(transparencyOutOfBoundsSpinner.getValue())));
        final JButton defaultOutOfBoundsButton = resetButton("default transparency");
        defaultOutOfBoundsButton.addActionListener(e -> {
            setOutOfBoundsTransparency(50);
            transparencyOutOfBoundsSpinner.setValue(50);
            showStatus("Default transparency reset", true);
        });

        final JPanel p = InternalUtils.getGlassPanel();
        final GridBagConstraints c = GuiUtils.defaultGbc();
        c.fill = GridBagConstraints.HORIZONTAL;
        c.gridx = 0;
        c.gridy = 0;
        c.gridwidth = 3;
        c.ipadx = 0;
        p.add(GuiUtils.leftAlignedLabel("Out-of-plane opacity (%): ", true));
        c.gridx = 1;
        p.add(transparencyOutOfBoundsSpinner, c);
        c.fill = GridBagConstraints.NONE;
        c.gridx = 2;
        p.add(defaultOutOfBoundsButton);
        GuiUtils.addTooltip(p, "The opacity (0-100%) of path segments that are out-of-plane. "
                + "Only considered when tracing 3D images and the visibility filter is "
                + "<i>Only nodes within # nearby Z-slices</i>"
                + (plugin.isStreamMode() ? "<br>In Stream mode, applies only to a materialized crop." : ""));
        return p;
    }

    private void setDefaultTransparency(final int value) {
        plugin.getXYCanvas().setDefaultTransparency(value);
        if (!plugin.getSinglePane()) {
            plugin.getXZCanvas().setDefaultTransparency(value);
            plugin.getZYCanvas().setDefaultTransparency(value);
        }
        plugin.updateTracingViewers(false);
    }

    private void setOutOfBoundsTransparency(final int value) {
        plugin.getXYCanvas().setOutOfBoundsTransparency(value);
        if (!plugin.getSinglePane()) {
            plugin.getXZCanvas().setOutOfBoundsTransparency(value);
            plugin.getZYCanvas().setOutOfBoundsTransparency(value);
        }
        plugin.updateTracingViewers(false);
    }

    static final String COLOR_ANNOTATIONS = "Canvas annotations";
    static final String COLOR_FILLS = "Fills";
    static final String COLOR_TEMPORARY = "Temporary paths";
    static final String COLOR_UNCONFIRMED = "Unconfirmed paths";

    private JPanel extraColorsPanel() {

        final InteractiveTracerCanvas canvas = plugin.getXYCanvas();

        // map for JComboBox
        final LinkedHashMap<String, Color> hm = new LinkedHashMap<>();
        hm.put(COLOR_ANNOTATIONS, (canvas == null) ? null : canvas.getAnnotationsColor());
        hm.put(COLOR_FILLS, (canvas == null) ? null : canvas.getFillColor());
        hm.put(COLOR_TEMPORARY, (canvas == null) ? null : canvas.getTemporaryPathColor());
        hm.put(COLOR_UNCONFIRMED, (canvas == null) ? null : canvas.getUnconfirmedPathColor());
        // defaults must not be read from canvases: those may hold persisted user colors
        final HashMap<String, Color> hmDef = new HashMap<>();
        hmDef.put(COLOR_ANNOTATIONS, GuiUtils.Colors.warningColor());
        hmDef.put(COLOR_FILLS, new Color(0, 128, 0));
        hmDef.put(COLOR_TEMPORARY, Color.RED);
        hmDef.put(COLOR_UNCONFIRMED, Color.CYAN);
        // assemble JComboBox, color chooser button, and reset button
        final JComboBox<String> colorChoice = new JComboBox<>();
        for (final Entry<String, Color> entry : hm.entrySet())
            colorChoice.addItem(entry.getKey());
        final String selectedKey = String.valueOf(colorChoice.getSelectedItem());
        final ColorChooserButton cChooser = new ColorChooserButton(hm.get(selectedKey), "Change", 1,
                SwingConstants.RIGHT);
        cChooser.setPreferredSize(new Dimension(cChooser.getPreferredSize().width, colorChoice.getPreferredSize().height));
        cChooser.setMinimumSize(new Dimension(cChooser.getMinimumSize().width, colorChoice.getMinimumSize().height));
        cChooser.setMaximumSize(new Dimension(cChooser.getMaximumSize().width, colorChoice.getMaximumSize().height));
        colorChoice.addActionListener(e -> cChooser.setSelectedColor(hm.get(String.valueOf(colorChoice.getSelectedItem())), false));
        cChooser.addColorChangedListener(newColor -> {
            final String key = String.valueOf(colorChoice.getSelectedItem());

            setColor(key, newColor);
            hm.put(key, newColor);
        });
        final JButton reset = resetButton("default colors");
        reset.addActionListener( e -> {
            final String key = String.valueOf(colorChoice.getSelectedItem());
            final Color color = hmDef.get(key);
            setColor(key, color);
            cChooser.setSelectedColor(color, true);
        });
        final JPanel p = InternalUtils.getGlassPanel();
        final GridBagConstraints gbcLabel = new GridBagConstraints();
        p.add(GuiUtils.leftAlignedLabel("Colors: ", true), gbcLabel);
        final GridBagConstraints gbcComboBox = new GridBagConstraints();
        gbcComboBox.gridx = 1;
        gbcComboBox.fill = GridBagConstraints.HORIZONTAL; // ComboBox should resize horizontally
        gbcComboBox.weightx = 1.0; // Allow the combo box to take up available space
        p.add(colorChoice, gbcComboBox);
        final GridBagConstraints gbcButton1 = new GridBagConstraints();
        gbcButton1.gridx = 2;
        p.add(cChooser, gbcButton1);
        final GridBagConstraints gbcButton2 = new GridBagConstraints();
        gbcButton2.gridx = 3;
        p.add(reset, gbcButton2);
        GuiUtils.enableComponents(p, !plugin.isStreamMode());
        return p;
    }

    private void setColor(final String selectedKey, final Color newColor) {
        // persist so that colors survive canvas rebuilds and restarts
        plugin.getPrefs().setCanvasColor(selectedKey, newColor);
        switch (selectedKey) {
            case COLOR_ANNOTATIONS:
                plugin.setAnnotationsColorAllPanes(newColor);
                plugin.updateTracingViewers(false);
                break;
            case COLOR_FILLS:
                plugin.getXYCanvas().setFillColor(newColor);
                if (!plugin.getSinglePane()) {
                    plugin.getZYCanvas().setFillColor(newColor);
                    plugin.getXZCanvas().setFillColor(newColor);
                }
                plugin.updateTracingViewers(false);
                break;
            case COLOR_UNCONFIRMED:
                plugin.getXYCanvas().setUnconfirmedPathColor(newColor);
                if (!plugin.getSinglePane()) {
                    plugin.getZYCanvas().setUnconfirmedPathColor(newColor);
                    plugin.getXZCanvas().setUnconfirmedPathColor(newColor);
                }
                plugin.updateTracingViewers(true);
                break;
            case COLOR_TEMPORARY:
                plugin.getXYCanvas().setTemporaryPathColor(newColor);
                if (!plugin.getSinglePane()) {
                    plugin.getZYCanvas().setTemporaryPathColor(newColor);
                    plugin.getXZCanvas().setTemporaryPathColor(newColor);
                }
                plugin.updateTracingViewers(true);
                break;
            default:
                throw new IllegalArgumentException("Unrecognized option");
        }
    }
    private JPanel miscPanel() {
        // auto-grab focus of image window
        canvasCheckBox = new JCheckBox("Activate image on mouse hovering",
                plugin.getPrefs().isCanvasAutoActivationEnabled());
        canvasCheckBox.setEnabled(!plugin.isStreamMode());
        registerInCommandFinder(canvasCheckBox, "Toggle Activate Canvas on Mouse Hovering",
                "Options Tab");
        GuiUtils.addTooltip(canvasCheckBox, """
                Whether the image window should be brought to front as soon as the mouse pointer enters it.
                This may be needed to ensure single key shortcuts work as expected when tracing,
                but may hijack cursor too eagerly from other windows.
                """
                + (plugin.isStreamMode() ? "In Stream mode, applies only to a materialized crop, "
                        + "not to the live Bvv/Bdv scene." : ""));
        canvasCheckBox.addItemListener(e -> plugin.getPrefs().setCanvasAutoActivation(e.getStateChange() == ItemEvent.SELECTED));
        // nag level
        final JCheckBox askUserConfirmationCheckBox = new JCheckBox("Skip confirmation dialogs", !askUserConfirmation);
        registerInCommandFinder(askUserConfirmationCheckBox, "Toggle Skip Confirmation Dialogs",
                "Options Tab");
        GuiUtils.addTooltip(askUserConfirmationCheckBox,
                "Whether \"Are you sure?\" type of prompts should precede major operations");
        askUserConfirmationCheckBox
                .addItemListener(e -> askUserConfirmation = e.getStateChange() == ItemEvent.DESELECTED);
        // debug
        debugCheckBox = new JCheckBox("Debug mode", SNTUtils.isDebugMode());
        debugCheckBox.addItemListener(e -> {
            final boolean d = e.getStateChange() == ItemEvent.SELECTED;
            SNTUtils.setDebugMode(d);
            if (recorder != null)
                recorder.recordCmd("snt.getUI().setEnableDebugMode(" + d + ")", true);
        });
        registerInCommandFinder(debugCheckBox,"Toggle Debug Mode", "Options Tab");

        // assemble panel
        final JPanel miscPanel = new JPanel(new GridBagLayout());
        final GridBagConstraints gdb = GuiUtils.defaultGbc();
        final int indent = canvasCheckBox.getIconTextGap();
        gdb.insets = new Insets(0, indent, 0, 0);
        miscPanel.add(extraColorsPanel(), gdb);
        ++gdb.gridy;
        gdb.insets = new Insets(0, 0, 0, 0);
        if (plugin.isStreamMode()) {
            canvasCheckBoxRow = InternalUtils.rowWithCropBadge(canvasCheckBox, true);
            miscPanel.add(canvasCheckBoxRow, gdb);
        } else {
            miscPanel.add(canvasCheckBox, gdb);
        }
        ++gdb.gridy;
        miscPanel.add(askUserConfirmationCheckBox, gdb);
        ++gdb.gridy;
        miscPanel.add(debugCheckBox, gdb);
        ++gdb.gridy;
        final JButton prefsButton = new JButton("Additional Options...");
        prefsButton.addActionListener(e -> (new CmdRunner(PrefsCmd.class)).execute());
        gdb.fill = GridBagConstraints.NONE;
        miscPanel.add(prefsButton, gdb);
        registerInCommandFinder(prefsButton, "Options tab");
        return miscPanel;
    }

    @SuppressWarnings("deprecation")
    private JPanel legacy3DViewerPanel() throws java.lang.NoClassDefFoundError {

        // Build panel
        final JPanel p = new JPanel();
        p.setLayout(new GridBagLayout());
        final GridBagConstraints c = new GridBagConstraints();
        c.ipadx = 0;
        c.insets = new Insets(0, 0, 0, 0);
        c.anchor = GridBagConstraints.LINE_START;
        c.fill = GridBagConstraints.HORIZONTAL;

        if (!GuiUtils.isLegacy3DViewerAvailable()) {
            p.add(new JLabel("Viewer not found in your installation."));
            return p;
        }

        final String VIEWER_NONE = "None";
        final String VIEWER_WITH_IMAGE = "New with image...";
        final String VIEWER_EMPTY = "New without image";

        // Define UI components
        final JComboBox<String> univChoice = new JComboBox<>();
        final JButton applyUnivChoice = new JButton("Apply");
        final JComboBox<String> displayChoice = new JComboBox<>();
        final JButton applyDisplayChoice = new JButton("Apply");
        final JButton refreshList = GuiUtils.Buttons.sync(false);
        refreshList.setToolTipText("Refresh list");
        refreshList.setPreferredSize(new Dimension(refreshList.getPreferredSize().width, applyUnivChoice.getPreferredSize().height));
        final JComboBox<String> actionChoice = new JComboBox<>();
        final JButton applyActionChoice = new JButton("Apply");

        final LinkedHashMap<String, Image3DUniverse> hm = new LinkedHashMap<>();
        hm.put(VIEWER_NONE, null);
        hm.put(VIEWER_WITH_IMAGE, null);
        hm.put(VIEWER_EMPTY, null);

        // Build choices widget for viewers
        univChoice.setPrototypeDisplayValue(VIEWER_WITH_IMAGE);
        for (final Entry<String, Image3DUniverse> entry : hm.entrySet()) {
            univChoice.addItem(entry.getKey());
        }
        univChoice.addActionListener(e -> {
            final boolean none = VIEWER_NONE.equals(String.valueOf(univChoice.getSelectedItem()))
                    || String.valueOf(univChoice.getSelectedItem()).endsWith("Error...");
            applyUnivChoice.setEnabled(!none);
        });
        applyUnivChoice.addActionListener(new ActionListener() {

            private void resetChoice() {
                try {
                    univChoice.setSelectedItem(plugin.get3DUniverse().getWindow().getTitle());
                } catch (final Throwable ignored) {
                    univChoice.setSelectedItem(VIEWER_NONE);
                }
                final boolean validViewer = plugin.use3DViewer && plugin.get3DUniverse() != null;
                displayChoice.setEnabled(validViewer);
                applyDisplayChoice.setEnabled(validViewer);
                actionChoice.setEnabled(validViewer);
                applyActionChoice.setEnabled(validViewer);
            }

            @Override
            public void actionPerformed(final ActionEvent e) {

                assert SwingUtilities.isEventDispatchThread();
                try {

                    applyUnivChoice.setEnabled(false);
                    final String selectedKey = String.valueOf(univChoice.getSelectedItem());
                    if (VIEWER_NONE.equals(selectedKey)) {
                        plugin.set3DUniverse(null);
                        resetChoice();
                        return;
                    }

                    Image3DUniverse univ;
                    univ = hm.get(selectedKey);
                    if (univ == null) {

                        // Presumably a new viewer was chosen. Let's double-check
                        final boolean newViewer = selectedKey.equals(VIEWER_WITH_IMAGE)
                                || selectedKey.equals(VIEWER_EMPTY);
                        if (!newViewer && !guiUtils.getConfirmation(
                                "The chosen viewer does not seem to be available. Create a new one?",
                                "Viewer Unavailable")) {
                            resetChoice();
                            return;
                        }
                        univ = new Image3DUniverse(512, 512);
                    }
                    // If other viewers have been set(!), remember their 'identifying' suffix,
                    // hopefully unique
                    int idSuffix;
                    try {
                        idSuffix = Integer
                                .parseInt(plugin.get3DUniverse().getWindow().getTitle().split("Viewer #")[1].trim());
                    } catch (final Exception ignored) {
                        idSuffix = 0;
                    }

                    if (VIEWER_WITH_IMAGE.equals(selectedKey)) {
                        if (null == plugin.getImagePlus()) {
                            guiError("There is no valid image data to initialize the viewer with.");
                            resetChoice();
                            return;
                        }
                        final int defResFactor = Content.getDefaultResamplingFactor(plugin.getImagePlus(),
                                ContentConstants.VOLUME);
                        final Double userResFactor = guiUtils.getDouble(
                                "Please specify the downsampling factor to render the image volume. The default " +
                                        "factor for current image is " + defResFactor + "×.",
                                "Volume Downsampling Factor", defResFactor);

                        if (userResFactor == null) { // user pressed cancel
                            plugin.set3DUniverse(null);
                            resetChoice();
                            return;
                        }
                        final int resFactor = (Double.isNaN(userResFactor) || userResFactor < 1) ? defResFactor
                                : userResFactor.intValue();
                        plugin.getPrefs().set3DViewerResamplingFactor(resFactor);

                    }
                    ImageWindow3D window = univ.getWindow();
                    if (univ.getWindow() == null) {
                        window = new ImageWindow3D(("SNT Leg. 3D Viewer #" + (idSuffix + 1)), univ);
                        window.setSize(512, 512);
                        try {
                            univ.init(window);
                        } catch (final Throwable ignored) {
                            // see https://github.com/morphonets/SNT/issues/136
                            guiError(
                                    "An exception occurred. Viewer may not be functional. Please consider using previous viewers.");
                        }
                    } else {
                        univ.resetView();
                    }

                    window.addWindowListener(new WindowAdapter() {

                        @Override
                        public void windowClosed(final WindowEvent e) {
                            univChoice.removeItem(((ImageWindow3D) e.getWindow()).getTitle());
                            resetChoice();
                        }
                    });

                    new QueueJumpingKeyListener(plugin, univ);

                    // these calls must occur after proper ImageWindow3D initialization
                    window.setVisible(true);
                    plugin.set3DUniverse(univ);
                    if (VIEWER_WITH_IMAGE.equals(selectedKey))
                        plugin.updateImageContent(plugin.getPrefs().get3DViewerResamplingFactor());

                    refreshList.doClick();
                    showStatus("3D Viewer enabled: " + selectedKey, true);

                } catch (final Throwable ex) {
                    guiError("An error occurred. Legacy 3D viewer may not be available. " + GuiUtils.consoleHint() + ".");
                    SNTUtils.error(ex);
                } finally {
                    resetChoice();
                }
            }
        });

        // Build widget for rendering choices
        displayChoice.addItem("Lines");
        displayChoice.addItem("Lines and discs");
        displayChoice.addItem("Surface reconstructions");
        applyDisplayChoice.addActionListener(e -> {

            switch (String.valueOf(displayChoice.getSelectedItem())) {
                case "Lines":
                    plugin.setPaths3DDisplay(SNT.DISPLAY_PATHS_LINES);
                    break;
                case "Lines and discs":
                    plugin.setPaths3DDisplay(SNT.DISPLAY_PATHS_LINES_AND_DISCS);
                    break;
                default:
                    plugin.setPaths3DDisplay(SNT.DISPLAY_PATHS_SURFACE);
                    break;
            }
        });

        // Build refresh button
        refreshList.addActionListener(e -> {
            try {
                for (final Image3DUniverse univ : Image3DUniverse.universes) {
                    final ImageWindow3D iw3d = univ.getWindow();
                    if (iw3d == null || hm.containsKey(iw3d.getTitle()))
                        continue;
                    hm.put(iw3d.getTitle(), univ);
                    univChoice.addItem(iw3d.getTitle());
                }
            } catch (final Throwable ex) {
                guiError("An error occurred. Legacy 3D viewer may not be available. " + GuiUtils.consoleHint() + ".");
                SNTUtils.error(ex);
            }
            showStatus("Viewers list updated...", true);
        });

        // Build actions
        class ApplyLabelsAction extends AbstractAction {

            static final String LABEL = "Apply Color Labels...";

            @Override
            public void actionPerformed(final ActionEvent e) {
                final File imageFile = openReconstructionFile("labels");
                if (imageFile == null)
                    return; // user pressed cancel
                try {
                    plugin.statusService.showStatus(("Loading " + imageFile.getName()));
                    final ImagePlus colorImp = ImpUtils.open(imageFile);
                    showStatus("Applying color labels...", false);
                    plugin.setColorImage(colorImp);
                    showStatus("Labels image loaded...", true);

                } catch (final Exception exc) {
                    guiError("Could not open " + imageFile.getAbsolutePath() + ". Maybe it is not a valid image?",
                            "IO Error");
                    SNTUtils.error(exc);
                }
            }
        }

        // Assemble widget for actions
        final String COMPARE_AGAINST = "Compare Reconstructions...";
        actionChoice.addItem(ApplyLabelsAction.LABEL);
        actionChoice.addItem(COMPARE_AGAINST);
        applyActionChoice.addActionListener(new ActionListener() {

            final ActionEvent ev = new ActionEvent(this, ActionEvent.ACTION_PERFORMED, null);

            @Override
            public void actionPerformed(final ActionEvent e) {

                if (noPathsError()) return;
                switch (String.valueOf(actionChoice.getSelectedItem())) {
                    case ApplyLabelsAction.LABEL:
                        new ApplyLabelsAction().actionPerformed(ev);
                        break;
                    case COMPARE_AGAINST:
                        (new CmdRunner(ShowCorrespondencesCmd.class)).execute();
                        break;
                    default:
                        break;
                }
            }
        });

        // Set defaults
        univChoice.setSelectedItem(VIEWER_NONE);
        applyUnivChoice.setEnabled(false);
        displayChoice.setEnabled(false);
        applyDisplayChoice.setEnabled(false);
        actionChoice.setEnabled(false);
        applyActionChoice.setEnabled(false);

        // row 1
        c.gridy = 0;
        c.gridx = 0;
        p.add(GuiUtils.leftAlignedLabel("Viewer: ", true), c);
        c.gridx++;
        c.weightx = 1;
        p.add(univChoice, c);
        c.gridx++;
        c.weightx = 0;
        p.add(refreshList, c);
        c.gridx++;
        p.add(applyUnivChoice, c);

        // row 2
        c.gridy++;
        c.gridx = 1;
        c.gridwidth = 1;
        c.anchor = GridBagConstraints.EAST;
        c.fill = GridBagConstraints.NONE;
       // p.add(refreshList, c);

        // row 3
        c.gridy++;
        c.gridx = 0;
        c.anchor = GridBagConstraints.WEST;
        p.add(GuiUtils.leftAlignedLabel("Mode: ", true), c);
        c.gridx++;
        c.fill = GridBagConstraints.HORIZONTAL;
        c.gridwidth=2;
        p.add(displayChoice, c);
        c.gridx++;
        c.fill = GridBagConstraints.NONE;
        c.gridx++;
        c.gridwidth=1;
        p.add(applyDisplayChoice, c);

        // row 4
        c.gridy++;
        c.gridx = 0;
        c.fill = GridBagConstraints.NONE;
        p.add(GuiUtils.leftAlignedLabel("Actions: ", true), c);
        c.gridx++;
        c.fill = GridBagConstraints.HORIZONTAL;
        c.gridwidth=2;
        p.add(actionChoice, c);
        c.gridx++;
        c.fill = GridBagConstraints.NONE;
        c.gridx++;
        c.gridwidth=1;
        p.add(applyActionChoice, c);

        // row 5
        c.gridy++;
        c.gridx = 0;
        c.gridwidth = 4;
        final JCheckBox jcbx = new JCheckBox("Quiet mode (log errors to Console)", ij.IJ.redirectingErrorMessages());
        jcbx.putClientProperty(FlatClientProperties.STYLE_CLASS, "small");
        jcbx.addActionListener(e -> ij.IJ.redirectErrorMessages(jcbx.isSelected()));
        jcbx.setToolTipText("""
                Interactions with the Viewer's canvas may trigger warnings
                and errors that are displayed in pop-up dialogs. Activate
                this option to have such messages displayed discretely in
                a Log window instead.""");
        registerInCommandFinder(jcbx, "Toggle Quiet Mode", "3D Tab", "Legacy 3D Viewer");
        p.add(jcbx, c);
        GuiUtils.enableComponents(p, !plugin.isStreamMode());
        return p;
    }

    /** Inner class to manage 3D viewer panels with consistent styling */
    private class ViewerPanelBuilder {
        private static final String SYNC_BUTTON_TEXT = "Sync Changes";
        private static final String SYNC_TOOLTIP = "Refreshes Viewer contents to reflect Path Manager changes";

        private JPanel createViewerPanel(JButton openButton, JButton syncButton) {
            registerInCommandFinder(openButton, null, "3D Tab");
            GuiUtils.Buttons.makeRoundRect(openButton);
            GuiUtils.Buttons.makeRoundRect(syncButton);
            final JPanel panel = new JPanel(new GridBagLayout());
            final GridBagConstraints gbc = new GridBagConstraints();
            gbc.fill = GridBagConstraints.HORIZONTAL;
            gbc.weightx = 0.85;
            panel.add(openButton, gbc);
            gbc.weightx = 0.15;
            panel.add(syncButton, gbc);
            return panel;
        }

        private JButton createSyncButton(String commandName) {
            final JButton syncButton = new JButton(SYNC_BUTTON_TEXT);
            // not worth registering this in cmdFinder
            // registerInCommandFinder(syncButton, commandName, "3D Tab");
            syncButton.setToolTipText(SYNC_TOOLTIP);
            return syncButton;
        }
    }

    private JPanel reconstructionViewerPanel(final ViewerPanelBuilder viewerPanelBuilder) {
        openRecViewer = new JButton("Open Rec. Viewer");
        openRecViewer.putClientProperty("cmdFinder-keywords", "RV,Reconstruction Viewer,annotations,meshes,render,atlases,CCF,VFB,drosophila,zebrafish,mouse,GPU");
        openRecViewer.putClientProperty("cmdFinder-icon",
                new FlatSVGIcon("gui/morphonets-logo-icon.svg", IconFactory.defaultSize(), IconFactory.defaultSize()));
        openRecViewer.addActionListener(e -> {
            if (noPathsError()) return; // otherwise list in RV controls won't update once paths are added
            class RecWorker extends SwingWorker<Boolean, Object> {

                @Override
                protected Boolean doInBackground() {
                    try {
                        recViewer = new SNTViewer3D();
                    } catch (final NoClassDefFoundError | RuntimeException exc) {
                        guiUtils.error(exc);
                        return false;
                    }
                    if (pathAndFillManager.size() > 0) recViewer.syncPathManagerList();
                    recViewerFrame = recViewer.show();
                    return true;
                }

                @Override
                protected void done() {
                    try {
                        if (!get())
                            no3DCapabilitiesError("Reconstruction Viewer");
                    } catch (final InterruptedException | ExecutionException e) {
                        guiUtils.error(e);
                    } finally {
                        setReconstructionViewer(recViewer);
                    }
                }
            }
            if (recViewer == null) {
                new RecWorker().execute();
            } else if (recViewerFrame != null) { // button should be now disabled. Code below is moot.
                recViewerFrame.setVisible(true);
                recViewerFrame.toFront();
            }
        });

        final JButton syncRecViewer = viewerPanelBuilder.createSyncButton("Sync Reconstruction Viewer");
        syncRecViewer.addActionListener(e -> {
            if (recViewer == null || recViewerFrame == null) {
                guiError("Reconstruction Viewer is not open.");
                openRecViewer.setEnabled(true);
            } else {
                recViewer.syncPathManagerList();
                final String msg = (pathAndFillManager.size() == 0) ? "There are no traced paths" : "Reconstruction Viewer synchronized";
                showStatus(msg, true);
            }
        });

        return viewerPanelBuilder.createViewerPanel(openRecViewer, syncRecViewer);
    }

    private JPanel sciViewerPanel(final ViewerPanelBuilder viewerPanelBuilder) {
        openSciView = new JButton("Open sciview");
        openSciView.putClientProperty("cmdFinder-keywords", "Cx3D,simulation,GPU,virtual reality,VR,meshes");
        openSciView.putClientProperty("cmdFinder-icon",
                new FlatSVGIcon("gui/sciview-logo-icon.svg", IconFactory.defaultSize(), IconFactory.defaultSize()));
        openSciView.addActionListener(e -> {
            if (noPathsError()) return; // for consistency with rec. viewer
            if (!EnableIntegrationCmd.requireOrPrompt(Integration.SCIVIEW,
                    plugin.getContext().getService(CommandService.class))) return;

            // Use SwingWorker pattern like RecWorker for thread safety
            class SciViewWorker extends SwingWorker<Boolean, Object> {

                private SciViewSNT newSciViewSNT;

                @Override
                protected Boolean doInBackground() {
                    // Exceptions propagate to done() via get(), so they are reported once, on the EDT
                    newSciViewSNT = new SciViewSNT(plugin);
                    if (newSciViewSNT.getSciView() == null) // blocks until sciview is ready
                        throw new IllegalStateException("sciview could not be initialized");
                    if (pathAndFillManager.size() > 0) {
                        newSciViewSNT.syncPathManagerList();
                    }
                    return true;
                }

                @Override
                protected void done() {
                    try {
                        if (get()) {
                            sciViewSNT = newSciViewSNT;
                        } else {
                            no3DCapabilitiesError("sciview");
                        }
                    } catch (final ExecutionException ex) {
                        guiUtils.error(ex);
                    } catch (final InterruptedException | CancellationException ignored) {
                        // User canceled or thread interrupted, do nothing
                    } finally {
                        setSciViewSNT(sciViewSNT);
                    }
                }
            }

            // Only open if not already open
            if (sciViewSNT == null || sciViewSNT.getSciView() == null || sciViewSNT.getSciView().isClosed()) {
                openSciView.setEnabled(false); // Disable button while loading
                showStatus("Opening sciview. Please wait...", true);
                new SciViewWorker().execute();
            }
        });

        svSyncPathManager = viewerPanelBuilder.createSyncButton("Sync sciview");
        svSyncPathManager.addActionListener(e -> {
            if (sciViewSNT == null || sciViewSNT.getSciView() == null || sciViewSNT.getSciView().isClosed()) {
                guiError("sciview is not open.");
                openSciView.setEnabled(true);
            } else {
                sciViewSNT.syncPathManagerList();
                final String msg = (pathAndFillManager.size() == 0) ? "There are no traced paths" : "sciview synchronized";
                showStatus(msg, true);
            }
        });

        return viewerPanelBuilder.createViewerPanel(openSciView, svSyncPathManager);
    }

    private JPanel bvvPanel(final ViewerPanelBuilder viewerPanelBuilder) {
        final JButton openBVV = new JButton("Open BVV");
        openBVV.putClientProperty("cmdFinder-keywords", "Big Volume Viewer,annotations,big data,render,GPU,Zarr");
        openBVV.putClientProperty("cmdFinder-icon",
                new FlatSVGIcon("gui/bdv-logo-light.svg", IconFactory.defaultSize(), IconFactory.defaultSize()));
        openBVV.addActionListener(e -> {
            if (!plugin.accessToValidImageData()) {
                noValidImageDataError();
            } else if (plugin.is2D()) {
                error("BVV requires a 3D image: ray-casting cannot render flat (2D) images with no depth.");
            } else {
                if (bvvSNT != null && bvvSNT.getViewerFrame() != null) {
                    bvvSNT.getViewerFrame().toFront();
                    return;
                }
                try {
                    initializeBigViewerFromPrompt(Bvv.class, openBVV);
                } catch (final Throwable exc) {
                    guiUtils.error(exc);
                    no3DCapabilitiesError("BVV");
                }
            }
        });
        final JButton syncBVV = viewerPanelBuilder.createSyncButton("Sync Big Volume Viewer");
        syncBVV.addActionListener(e -> {
            if (bvvSNT == null) {
                guiError("Big Volume Viewer is not open.");
                openBVV.setEnabled(true);
            } else {
                bvvSNT.syncPathManagerList();
                final String msg = (pathAndFillManager.size() == 0) ? "There are no traced paths" : "BVV synchronized";
                showStatus(msg, true);
            }
        });
        final JPanel panel = viewerPanelBuilder.createViewerPanel(openBVV, syncBVV);
        GuiUtils.enableComponents(panel, !plugin.isStreamMode());
        return panel;
    }

    private JPanel bdvPanel(final ViewerPanelBuilder viewerPanelBuilder) {
        final JButton openBDV = new JButton("Open BDV");
        openBDV.putClientProperty("cmdFinder-keywords", "annotations,big data viewer,reslicing,Zarr");
        openBDV.putClientProperty("cmdFinder-icon",
                new FlatSVGIcon("gui/bdv-logo-dark.svg", IconFactory.defaultSize(), IconFactory.defaultSize()));
        openBDV.addActionListener(e -> {
            // NB: accessToValidImageData() alone (matching bvvPanel()'s "Open BVV" handler above),
            // not also requiring plugin.getImagePlus() != null: the latter would always reject Stream
            // mode, even though "Full image" is the only one of the three choices in
            // initializeBigViewerFromPrompt() that actually needs an ImagePlus
            if (!plugin.accessToValidImageData()) {
                noValidImageDataError();
            } else {
                if (bdvSNT != null && bdvSNT.getViewerFrame() != null) {
                    bdvSNT.getViewerFrame().toFront();
                    return;
                }
                try {
                    initializeBigViewerFromPrompt(Bdv.class, openBDV);
                } catch (final Throwable exc) {
                    guiUtils.error(exc);
                }
            }
        });
        final JButton syncBDV = viewerPanelBuilder.createSyncButton("Sync Big Data Viewer");
        syncBDV.addActionListener(e -> {
            if (bdvSNT == null) {
                guiError("Big Data Viewer is not open.");
                openBDV.setEnabled(true);
            } else {
                bdvSNT.syncPathManagerList();
                final String msg = (pathAndFillManager.size() == 0) ? "There are no traced paths" : "BDV synchronized";
                showStatus(msg, true);
            }
        });
        final JPanel panel = viewerPanelBuilder.createViewerPanel(openBDV, syncBDV);
        GuiUtils.enableComponents(panel, !plugin.isStreamMode());
        return panel;
    }

    private <T extends AbstractBigViewer> void initializeBigViewerFromPrompt(final Class<T> viewerClass,
                                                                              final JButton triggerButton) {
        final String[] choices = new String[] { "Full image (all channels/frames)", "Only the channel/frame being traced", "Secondary layer"};
        final String defChoice = plugin.getPrefs().getTemp("bvvChoice", choices[0]);
        final String choice = guiUtils.getChoice("Render which kind of data?", "Render Which Image?", choices, defChoice);
        if (choice == null)
            return;
        if (choices[2].equals(choice) && !plugin.isSecondaryDataAvailable()) {
            noSecondaryDataAvailableError();
            return;
        }
        final boolean isBvv = viewerClass == Bvv.class;
        final ImagePlus imp;
        if (choices[0].equals(choice)) {
            imp = plugin.getImagePlus();
            if (imp == null) {
                noValidImagePlusError();
                return;
            }
        } else {
            imp = null;
        }
        plugin.getPrefs().setTemp("bvvChoice", choice);

        // Loading/rendering can be slow for large volumes: run off the EDT so the UI does not
        // freeze while it happens. Only the resulting card panel construction (already guarded
        // in Bdv#initializeCardPanel/Bvv#attachControlPanel) needs to hop back onto the EDT
        class BigViewerWorker extends SwingWorker<AbstractBigViewer, Object> {

            private volatile boolean secondaryDataGone;

            @Override
            protected AbstractBigViewer doInBackground() {
                SNTUtils.setIsLoading(true, false);
                try {
                    // re-verify: choice was made a moment ago, secondary data could meanwhile be gone
                    if (imp == null && !choices[1].equals(choice) && !plugin.isSecondaryDataAvailable()) {
                        secondaryDataGone = true;
                        return null;
                    }
                    final AbstractBigViewer viewer = isBvv ? new Bvv(plugin) : new Bdv(plugin);
                    if (imp != null) {
                        if (isBvv) ((Bvv) viewer).show(imp); else ((Bdv) viewer).show(imp);
                    } else if (choices[1].equals(choice)) {
                        viewer.showLoadedData();
                    } else {
                        viewer.showSecondaryData();
                    }
                    return viewer;
                } catch (final Throwable exc) {
                    guiUtils.error(exc);
                    return null;
                } finally {
                    SNTUtils.setIsLoading(false, false);
                }
            }

            @Override
            protected void done() {
                triggerButton.setEnabled(true);
                AbstractBigViewer viewer = null;
                try {
                    viewer = get();
                } catch (final InterruptedException | ExecutionException exc) {
                    guiUtils.error(exc);
                } catch (final CancellationException ignored) {
                    // user canceled, do nothing
                }
                if (viewer == null) {
                    if (secondaryDataGone) noSecondaryDataAvailableError();
                    else if (isBvv) no3DCapabilitiesError("BVV");
                    return;
                }
                // Only promote to field once show() succeeded
                // NB: the other viewer type, if open, must remain tracked (it still needs to follow Edit Mode, pauses, etc.)
                if (isBvv) bvvSNT = (Bvv) viewer;
                else bdvSNT = (Bdv) viewer;
                setLastActiveViewer(viewer);
                // NB: WindowListener added in Bvv#attachControlPanel()
                viewer.syncPathManagerList();
            }
        }

        triggerButton.setEnabled(false);
        new BigViewerWorker().execute();
    }

    private void no3DCapabilitiesError(final String viewer) {
        SwingUtilities.invokeLater(() -> guiError(viewer + " could not be initialized. Your installation seems "
                + "to be missing essential 3D libraries. Please use the updater to install any "
                + "missing files. " + GuiUtils.consoleHint() + ".", "Error: Dependencies Missing"));
    }

    private void registerInCommandFinder(final AbstractButton button, final String recordedString,
                                         final String... location) {
        if (commandFinder == null) return;
        if (button instanceof GuiUtils.Buttons.OptionsButton options) {
            commandFinder.register(options.popupMenu, List.of(location));
        } else {
            if (recordedString != null) button.setActionCommand(recordedString);
            commandFinder.register(button, location);
        }
    }

    private JComponent settingsPanel() {
        settingsArea = new JTextArea();
        settingsArea.setRows(4);
        settingsArea.setEditable(false);
        settingsArea.setFont(settingsArea.getFont().deriveFont((float) (settingsArea.getFont().getSize() * .85)));
        settingsArea.setFocusable(false);
        // Calculate the preferred height based on the row height and number of rows
        final JScrollPane sp = new JScrollPane(settingsArea);
        sp.setViewportView(settingsArea);
        final int rowHeight = settingsArea.getFontMetrics(settingsArea.getFont()).getHeight();
        final int preferredHeight = rowHeight * settingsArea.getRows();
        sp.setMinimumSize(new Dimension(sp.getMinimumSize().width, preferredHeight));
        final JPopupMenu pMenu = new JPopupMenu();
        JMenuItem mi = new JMenuItem("Copy", IconFactory.menuIcon(GLYPH.COPY));
        mi.addActionListener(e -> {
            settingsArea.selectAll();
            settingsArea.copy();
            settingsArea.setCaretPosition(0);
        });
        pMenu.add(mi);
        mi = new JMenuItem("Refresh", IconFactory.menuIcon(GLYPH.REDO));
        mi.addActionListener(e -> {
            refresh();
            settingsArea.setCaretPosition(settingsArea.getDocument().getLength());
            new Timer(100, e1 -> settingsArea.setCaretPosition(0)).start(); // visually acknowledge refresh
        });
        pMenu.add(mi);
        mi = new JMenuItem("Log to Script Recorder", IconFactory.menuIcon(GLYPH.CODE));
        mi.addActionListener(e -> {
            updateSettingsString();
            getRecorder(true).recordComment("Current Computation Settings:");
            for (final String s : settingsArea.getText().split("\n")) {
                recorder.recordComment("  " + s);
            }
            recorder.recordComment("");
            SwingUtilities.invokeLater(() -> recorder.setVisible(true));
        });
        pMenu.add(mi);
        pMenu.addSeparator();
        final JMenu cMenu = new JMenu("Contrast Options");
        GuiUtils.MenuItems.contrastOptions(cMenu, settingsArea, false);
        pMenu.add(cMenu);
        settingsArea.setComponentPopupMenu(pMenu);
        return sp;
    }

    private JPanel statusPanel() {
        statusText = new JLabel("Loading SNT...");
        keepSegment = GuiUtils.Buttons.smallButton(InternalUtils.hotKeyLabel("Yes", "Y"));
        keepSegment.addActionListener(listener);
        junkSegment = GuiUtils.Buttons.smallButton(InternalUtils.hotKeyLabel("No", "N"));
        junkSegment.addActionListener(listener);
        completePath = GuiUtils.Buttons.smallButton(InternalUtils.hotKeyLabel("Finish", "F"));
        completePath.addActionListener(listener);
        final JButton abortButton = GuiUtils.Buttons.smallButton(InternalUtils.hotKeyLabel(InternalUtils.hotKeyLabel("Cancel/Esc", "C"), "Esc"));
        abortButton.addActionListener(e -> abortCurrentOperation());
        if (plugin.isStreamMode())
            statusText.setIcon(IconFactory.get(GLYPH.STREAM, statusText.getFont().getSize(), statusText.getForeground()));
        CalloutManager.add(statusText, CalloutManager.AUTO, "Use this panel every time SNT asks you a question.",
                calloutGroup(), 5);
        return InternalUtils.statusPanel(statusText, keepSegment, junkSegment, completePath, abortButton);
    }

    private JPanel secondaryDataPanel() {
        secLayerActivateCheckbox = new JCheckBox(InternalUtils.hotKeyLabel("Trace/Fill on Secondary Layer", "L"));
        GuiUtils.addTooltip(secLayerActivateCheckbox,
                "Use filtered/processed image for path computation\nwhile displaying paths on the original image");
        secLayerActivateCheckbox.addActionListener(listener);
        registerInCommandFinder(secLayerActivateCheckbox, "Toggle Secondary Layer", "Main Tab");
        // Options for externalImagePanel
        final JPopupMenu secLayerMenu = new JPopupMenu();
        secLayerActionButton = GuiUtils.Buttons.OptionsButton(GLYPH.LAYERS, 1f, secLayerMenu);

        GuiUtils.addTooltip(secLayerActionButton, "Actions for handling secondary layer imagery");
        final JMenuItem mi1 = new JMenuItem("Secondary Layer Creation Wizard...",
                IconFactory.menuIcon(IconFactory.GLYPH.WIZARD));
        ScriptRecorder.setRecordingCall(mi1, "snt.getUI().runSecondaryLayerWizard()");
        mi1.setToolTipText("Create a secondary layer using built-in image processing routines");
        mi1.putClientProperty("cmdFinder-keywords", "filter, tubeness, frangi");
        mi1.addActionListener(e -> runSecondaryLayerWizard(true));
        final JMenuItem mi2 = GuiUtils.MenuItems.fromOpenImage();
        mi2.addActionListener(e -> loadSecondaryImage(true));
        mi2.setEnabled(!plugin.isStreamMode());
        final JMenuItem mi3 = GuiUtils.MenuItems.fromFileImage();
        mi3.addActionListener(e -> loadSecondaryImage(false));
        final JMenuItem mi4 = new JMenuItem("Flush Current Layer...", IconFactory.menuIcon(IconFactory.GLYPH.TOILET));
        mi4.addActionListener(e -> {
            if (!noSecondaryDataAvailableError()
                    && guiUtils.getConfirmation("Flush secondary layer? (RAM will be released but "
                    + "tracing on secondary layer will be disabled)", "Discard Existing Layer?")) {
                plugin.flushSecondaryData();
            }
        });
        final JMenuItem mi5 = new JMenuItem("From Labkit/TWS Model...", IconFactory.menuIcon(IconFactory.GLYPH.KIWI_BIRD));
        mi5.addActionListener(e -> {
            if (!okToReplaceSecLayer())
                return;
            if (!plugin.accessToValidImageData()) {
                noValidImageDataError();
                return;
            }
            warnOnAutoCTcompatibilityOthers();
            (new DynamicCmdRunner(WekaModelLoader.class, null)).run();
        });
        ScriptRecorder.setRecordingCall(mi5, "snt.getUI().runCommand(\"From Labkit/TWS Model...\")");
        GuiUtils.MenuItems.addSeparator(secLayerMenu, "Create:", "https://imagej.net/plugins/snt/manual#creating-secondary-layers");
        secLayerMenu.add(mi1);
        GuiUtils.MenuItems.addSeparator(secLayerMenu, "Load Precomputed:", "https://imagej.net/plugins/snt/manual#loading-secondary-layers");
        secLayerMenu.add(mi3);
        secLayerMenu.add(mi2);
        GuiUtils.MenuItems.addSeparator(secLayerMenu, "Load from Model:", "https://imagej.net/plugins/snt/manual#loading-secondary-layers");
        secLayerMenu.add(mi5);
        GuiUtils.MenuItems.addSeparator(secLayerMenu, "Dispose/Disable:", "https://imagej.net/plugins/snt/manual#tracing-on-secondary-image");
        secLayerMenu.add(mi4);
        secLayerMenu.addSeparator();
        final JMenuItem mi6 = GuiUtils.MenuItems.openHelpURL("Help on Secondary Layers",
                "https://imagej.net/plugins/snt/manual#tracing-on-secondary-image");
        secLayerMenu.add(mi6);
        registerInCommandFinder(secLayerActionButton, null, "Main tab", "Interactive tracing (II Layer)");

        // Assemble panel
        JPanel secLayerPanel = new JPanel(new GridBagLayout());
        final GridBagConstraints c = GuiUtils.defaultGbc();
        c.ipadx = 0;

        // row 1
        c.insets.left = (int) new JCheckBox("").getPreferredSize().getWidth();
        final JPanel row1 = new JPanel(new BorderLayout(0,0));
        row1.add(secLayerActivateCheckbox, BorderLayout.CENTER);
        row1.add(secLayerActionButton, BorderLayout.EAST);
        secLayerPanel.add(row1, c);
        c.gridy++;

        // row 2
        c.insets.left *= 2;
        secLayerImgOverlayCSpinner = new CheckboxSpinner(new JCheckBox("Overlay at "),
                GuiUtils.Fields.integerSpinner(20, 10, 80, 1, true));
        registerInCommandFinder(secLayerImgOverlayCSpinner.getCheckBox(), "Toggle Secondary Layer Overlay",
                "Main Tab");
        secLayerImgOverlayCSpinner.getSpinner().addChangeListener(e -> secLayerImgOverlayCSpinner.setSelected(false));
        secLayerImgOverlayCSpinner.getCheckBox().addActionListener(e -> {
            if (plugin.isStreamMode()) {
                guiError("This option is not available for streamed data.");
                return;
            }
            if (!noSecondaryDataAvailableError()) {
                plugin.showMIPOverlays(true,
                        (secLayerImgOverlayCSpinner.isSelected())
                                ? (int) secLayerImgOverlayCSpinner.getValue() * 0.01
                                : 0);
                if (secLayerImgOverlayCSpinner.isSelected()) warnOnAutoCTcompatibilityOthers();
            }
        });
        secLayerImgOverlayCSpinner.appendLabel(" % opacity");
        secLayerPanel.add(secLayerImgOverlayCSpinner, c);
        // We'll disable it completely in stream mode otherwise the overlay will be computed for the whole volume
        GuiUtils.enableComponents(secLayerImgOverlayCSpinner, plugin.isStreamMode());
        c.gridy++;
        return secLayerPanel;
    }

    private void loadSecondaryImage(final boolean fromAlreadyOpenImageOtherwiseFile) {
        if (!plugin.accessToValidImageData()) {
            noValidImageDataError();
            return;
        }
        if (!okToReplaceSecLayer())
            return;
        if (fromAlreadyOpenImageOtherwiseFile) {
            final HashMap<String, Object> inputs = new HashMap<>();
            inputs.put("secondaryLayer", true);
            (new DynamicCmdRunner(ChooseDatasetCmd.class, inputs, LOADING)).run();
        } else {
            warnOnAutoCTcompatibilityOthers();
            final File proposedFile = (plugin.getFilteredImageFile() == null) ? plugin.getPrefs().getRecentDir()
                    : plugin.getFilteredImageFile();
            // An N5/OME-Zarr secondary layer is a directory, not a single file, and SNT#loadSecondaryImage(File)
            // (via BigDataUtils#resolvePathToSource) supports resolving one
            final File file = (plugin.isStreamMode())
                    ? guiUtils.getOpenFileOrDirectory("Choose Secondary Image", proposedFile)
                    : guiUtils.getOpenFile("Choose Secondary Image", proposedFile);

            if (file != null)
                loadSecondaryImageFile(file);
        }
    }

    private void loadSecondaryImageFile(final File imgFile) {
        if (!SNTUtils.fileAvailable(imgFile)) {
            guiError("Current file path is not valid.");
            return;
        }
        plugin.secondaryImageFile = imgFile;
        loadCachedDataImage(true, plugin.secondaryImageFile);
        setFastMarchSearchEnabled(plugin.tubularGeodesicsTracingEnabled);
    }

    void disableSecondaryLayerComponents() {
        assert SwingUtilities.isEventDispatchThread();

        setSecondaryLayerTracingSelected(false);
        if (plugin.tubularGeodesicsTracingEnabled) {
            setFastMarchSearchEnabled(false);
        }
        if (secLayerImgOverlayCSpinner.getCheckBox().isSelected()) {
            secLayerImgOverlayCSpinner.getCheckBox().setSelected(false);
            plugin.showMIPOverlays(true, 0);
        }
        updateSecLayerWidgets();
    }

    protected File openFile(final String extensionWithoutPeriod) {
        final String suggestFilename = plugin.getImageFilenamePrefix();
        final File suggestedFile = SNTUtils.findClosestPair(new File(plugin.getPrefs().getRecentDir(), suggestFilename), extensionWithoutPeriod);
        return guiUtils.getFile(suggestedFile, extensionWithoutPeriod);
    }

    protected File openReconstructionFile(final String extension) {
        final String suggestFilename = plugin.getImageFilenamePrefix();
        final File suggestedFile = SNTUtils.findClosestPair(new File(plugin.getPrefs().getRecentDir(), suggestFilename), extension);
        return guiUtils.getReconstructionFile(suggestedFile, extension);
    }

    private File getProposedSavingFile(final String extensionWithoutDot) {
        final String filename = plugin.getImageFilenamePrefix() + "." + extensionWithoutDot;
        return new File(plugin.getPrefs().getRecentDir(), filename);
    }

    protected File saveFile(final String promptMsg, final String suggestedFileName, final String extensionWithoutDot) {
        final File fFile = (suggestedFileName == null) ? getProposedSavingFile(extensionWithoutDot)
                : new File(plugin.getPrefs().getRecentDir(), suggestedFileName);
        return guiUtils.getSaveFile(promptMsg, fFile, extensionWithoutDot);
    }

    private void loadCachedDataImage(final boolean warnUserOnMemory, final File file) {
        if (file == null) {
            throw new IllegalArgumentException("Secondary image File is null");
        }
        if (warnUserOnMemory && plugin.getImagePlus() != null) {
            final int byteDepth = 32 / 8;
            final ImagePlus tracingImp = plugin.getImagePlus();
            final long megaBytesExtra = (((long) tracingImp.getWidth()) * tracingImp.getHeight()
                    * tracingImp.getNSlices() * byteDepth * 2) / (1024 * 1024);
            final long maxMemory = Runtime.getRuntime().maxMemory() / (1024 * 1024);
            if (megaBytesExtra > 0.8 * maxMemory && !guiUtils.getConfirmation( //
                    "Loading an extra image will likely require " + megaBytesExtra + "MiB of " //
                            + "RAM. Currently only " + maxMemory + " MiB are available. " //
                            + "Consider enabling real-time processing.",
                    "Confirm Loading?")) {
                return;
            }
        }
        loadImageData(file);
    }

    private void loadImageData(final File file) {

        showStatus("Loading image. Please wait...", false);
        changeState(CACHING_DATA);
        activeWorker = new ActiveWorker() {

            @Override
            protected String doInBackground() {

                try {
                    plugin.loadSecondaryImage(file);
                } catch (final IllegalArgumentException | NullPointerException e1) {
                    return ("Could not load " + file.getAbsolutePath() + ":<br>"
                            + e1.getMessage());
                } catch (final IOException e2) {
                    SNTUtils.error(e2);
                    return ("Loading of image failed. " + GuiUtils.consoleHint() + ".");
                } catch (final OutOfMemoryError e3) {
                    return SNTUtils.reportOutOfMemory("loading the image", null, e3, false) + ".";
                } catch (final Exception e4) {
                    SNTUtils.error(e4);
                    return ("An unknown error occurred. " + GuiUtils.consoleHint() + ".");
                }
                return null;
            }

            private void flushData() {
                plugin.flushSecondaryData();
            }

            @Override
            public boolean kill() {
                flushData();
                return cancel(true);
            }

            @Override
            protected void done() {
                try {
                    final String errorMsg = (String) get();
                    if (errorMsg != null) {
                        guiError(errorMsg);
                        flushData();
                    }
                } catch (InterruptedException | ExecutionException e) {
                    SNTUtils.error("ActiveWorker failure", e);
                }
                updateSecLayerWidgets();
                resetState();
                showStatus(null, false);
            }
        };
        // .execute(), not .run(): this is called from the EDT (a menu click). SwingWorker.run() is meant
        // to be invoked by the worker's own background-thread machinery (which .execute() sets up), not
        // called directly by application code. Doing so from the EDT makes SwingWorker's completion path
        // (doneEDT()) detect it's already on the EDT and invoke done() synchronously, nested inside the
        // same call stack that's still completing the task -- done()'s call to get() then blocks forever
        // waiting for a completion state that can only be reached by returning from that very call stack.
        // .execute() properly runs doInBackground() on a background thread and schedules done() via
        // invokeLater() afterward, avoiding the self-deadlock entirely.
        activeWorker.execute();
    }

    protected void updateSecLayerWidgets() {
        secLayerActivateCheckbox.setEnabled(plugin.isAstarEnabled() && plugin.isSecondaryDataAvailable());
        secLayerImgOverlayCSpinner.setEnabled(plugin.isAstarEnabled() && plugin.isTracingOnSecondaryImageAvailable());

    }

    private JMenuBar createMenuBar(final JTabbedPane tabbedPane) {
        final JMenuBar menuBar = new JMenuBar();
        final ScriptInstaller installer = new ScriptInstaller(plugin.getContext(), SNTUI.this);
        menuBar.add(fileMenu(installer));
        menuBar.add(autoTracingMenu(tabbedPane));
        menuBar.add(analysisMenu());
        menuBar.add(installer.getScriptsMenu());
        menuBar.add(viewMenu());
        menuBar.add(GuiUtils.MenuItems.helpMenu(commandFinder));
        menuBar.add(Box.createHorizontalGlue());
        final AbstractButton ab = commandFinder.getMenuItem(true);
        menuBar.add(ab);
        CalloutManager.add(ab, CalloutManager.AUTO,
                "This is your Command Palette: fuzzy-search actions, commands,<br>" +
                        "and shortcuts by keyword. Use <b>" + GuiUtils.ctrlKey() + "+Shift+P</b> to access it.",
                calloutGroup(), 4);
        return menuBar;
    }

    /**
     * Displays a short first-run walkthrough pointing out a few key
     * controls. Callouts already dismissed by the user are skipped; pass
     * {@code forceReplay} to clear that state and show the walkthrough
     * again, e.g., from a "Replay Onboarding Tips" menu command. If a
     * chain is already on screen, {@code forceReplay} advances it instead
     * (repeated clicks of the "tour" button is how users page through it)
     */
    private void showCallouts(final boolean forceReplay) {
        appendImageCalloutToCalloutsReel();
        if (forceReplay) {
            // ensure path manager is visible for the full tour
            setPathListVisible(true, false);
            CalloutManager.showAllOrAdvance(calloutGroup());
        } else {
            CalloutManager.showPending(calloutGroup());
        }
    }

    @SuppressWarnings("deprecation")
    private JMenu fileMenu(final ScriptInstaller installer) {
        final JMenu fileMenu = new JMenu("File");
        final JMenu importSubmenu = new JMenu("Load Tracings");
        importSubmenu.setToolTipText("Import reconstruction file(s)");
        importSubmenu.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.IMPORT));

        // Choose Tracing Image
        final JMenu changeImpMenu = new JMenu("Choose Tracing Image");
        changeImpMenu.setEnabled(!plugin.isStreamMode());
        changeImpMenu.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.IMAGE));
        final JMenuItem fromList = GuiUtils.MenuItems.fromOpenImage();
        fromList.setEnabled(!plugin.isStreamMode()); // can still be run from SNTCmdFInder if enabled
        fromList.addActionListener(e -> {
            if (plugin.isSecondaryDataAvailable()) {
                flushSecondaryDataPrompt();
            }
            (new DynamicCmdRunner(ChooseDatasetCmd.class, null, LOADING)).run();
        });
        ScriptRecorder.setRecordingCall(fromList, "snt.getUI().runCommand(\"From Open Image...\")");
        changeImpMenu.add(getImportActionMenuItem(ImportAction.IMAGE));
        changeImpMenu.add(fromList);
        final JMenuItem fromClipboard = getImportActionMenuItem(ImportAction.IMAGE_CLIPBOARD);
        fromClipboard.setIcon(IconFactory.menuIcon(GLYPH.CLIPBOARD));
        changeImpMenu.add(fromClipboard);
        GuiUtils.MenuItems.addSeparator(fileMenu, "Load:", "https://imagej.net/plugins/snt/manual#-choose-tracing-image");
        fileMenu.add(changeImpMenu);

        // Load
        fileMenu.add(importSubmenu);
        final JMenuItem fromDemo = getImportActionMenuItem(ImportAction.DEMO);
        fromDemo.setIcon(IconFactory.menuIcon(GLYPH.GRADUATION_CAP));
        fromDemo.setToolTipText("Load sample images and/or reconstructions");
        fileMenu.add(fromDemo);
        final JMenuItem loadLabelsMenuItem = new JMenuItem("Load Labels (AmiraMesh)...");
        loadLabelsMenuItem.setToolTipText("Load neuropil labels from an AmiraMesh file");
        loadLabelsMenuItem.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.TAG));
        loadLabelsMenuItem.setEnabled(!plugin.isStreamMode());
        loadLabelsMenuItem.addActionListener(e -> {
            final File openFile = openReconstructionFile("labels");
            if (openFile != null)
                plugin.loadLabelsFile(openFile.getAbsolutePath());
        });
        fileMenu.add(loadLabelsMenuItem);

        // Save
        GuiUtils.MenuItems.addSeparator(fileMenu, "Save & Export:", "https://imagej.net/plugins/snt/manual#save-tracings");
        final JMenuItem saveMenuItem = new JMenuItem("Save Tracings", IconFactory.menuIcon(IconFactory.GLYPH.SAVE));
        saveMenuItem.setToolTipText("Saves tracings to a TRACES (XML) file.\n"
                + "This file may be gzip compressed as per options in the Preferences dialog.");
        saveMenuItem.setAccelerator(
                KeyStroke.getKeyStroke(KeyEvent.VK_S, java.awt.Toolkit.getDefaultToolkit().getMenuShortcutKeyMask()));
        saveMenuItem.addActionListener(e -> saveToXML(false));
        fileMenu.add(saveMenuItem);
        final JMenuItem saveAndOpenNext = new JMenuItem("Save Tracings & Open Next Image",
                IconFactory.menuIcon(IconFactory.GLYPH.NEXT));
        saveAndOpenNext.setToolTipText("Saves current tracings alongside the image file,\nthen loads the next image (alphabetically) in the same folder");
        saveAndOpenNext.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_O,
                java.awt.Toolkit.getDefaultToolkit().getMenuShortcutKeyMask() | KeyEvent.SHIFT_DOWN_MASK));
        saveAndOpenNext.addActionListener(e -> saveTracingsAndOpenSiblingImage(true));
        saveAndOpenNext.setEnabled(!plugin.isStreamMode());
        fileMenu.add(saveAndOpenNext);
        final JMenuItem saveAndOpenPrev = new JMenuItem("Save Tracings & Open Previous Image",
                IconFactory.menuIcon(IconFactory.GLYPH.PREVIOUS));
        saveAndOpenPrev.setToolTipText("Saves current tracings alongside the image file,\nthen loads the previous image (alphabetically) in the same folder");
        saveAndOpenPrev.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_O,
                java.awt.Toolkit.getDefaultToolkit().getMenuShortcutKeyMask() | KeyEvent.ALT_DOWN_MASK));
        saveAndOpenPrev.addActionListener(e -> saveTracingsAndOpenSiblingImage(false));
        saveAndOpenPrev.setEnabled(!plugin.isStreamMode());
        fileMenu.add(saveAndOpenPrev);
        final JMenuItem saveAsMenuItem = new JMenuItem("Save Tracings As...", IconFactory.menuIcon(GLYPH.EXPORT));
        saveAsMenuItem.addActionListener(e -> {
            if (!noPathsError()) {
                final File saveFile = saveFile("Save Traces As...", null, "traces");
                if (saveFile != null && saveToXML(saveFile, true))
                    warnOnPossibleAnnotationLoss();
            }
        });
        fileMenu.add(saveAsMenuItem);
        fileMenu.add(getExportSWCMenuItem());
        final JMenuItem saveTable = GuiUtils.MenuItems.saveTablesAndPlots(GLYPH.TABLE);
        addDynamicCmdAction(saveTable, SaveMeasurementsCmd.class, null, getState());
        fileMenu.add(saveTable);

        // Backup
        GuiUtils.MenuItems.addSeparator(fileMenu, "Backups & Sessions:", "https://imagej.net/plugins/snt/manual#backup-tracings");
        final JMenuItem saveCopyMenuItem = new JMenuItem("Backup Tracings",
                IconFactory.menuIcon('\uf1cd', false));
        saveCopyMenuItem.setToolTipText("Saves paths to a timestamped backup file in the workspace directory");
        saveCopyMenuItem.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_S,
                java.awt.Toolkit.getDefaultToolkit().getMenuShortcutKeyMask() | KeyEvent.SHIFT_DOWN_MASK));
        saveCopyMenuItem.addActionListener(e -> saveToXML(true));
        fileMenu.add(saveCopyMenuItem);
        final JMenuItem restoreMenuItem = new JMenuItem("Revert to Backup...",
                IconFactory.menuIcon(GLYPH.CLOCK_ROTATE_LEFT));
        restoreMenuItem.setToolTipText("Restores data from existing backups in the workspace directory");
        restoreMenuItem.addActionListener(e -> revertFromBackup());
        fileMenu.add(restoreMenuItem);
        final JMenuItem manageBackups = new JMenuItem("Manage Backups...",
                IconFactory.menuIcon('\ue2c5', true));
        addDynamicCmdAction(manageBackups, BackupManagerCmd.class, null, getState());
        fileMenu.add(manageBackups);

        // Session
        final JMenuItem saveSession = new JMenuItem("Save Session...",
                IconFactory.menuIcon('\uf574', true));
        addDynamicCmdAction(saveSession, SaveSessionCmd.class, null, getState());
        fileMenu.add(saveSession);
        final JMenuItem restoreSession = new JMenuItem("Restore Session...",
                IconFactory.menuIcon('\uf56d', true));
        addDynamicCmdAction(restoreSession, RestoreSessionCmd.class, null, getState());
        fileMenu.add(restoreSession);

        // External
        GuiUtils.MenuItems.addSeparator(fileMenu, "External:", "https://imagej.net/plugins/snt/manual#reveal-directory");
        fileMenu.add(showFolderMenu(installer));
        final JMenuItem sendToTrakEM2 = new JMenuItem("Send to TrakEM2",
                IconFactory.menuIcon('T', false));
        sendToTrakEM2.addActionListener(e -> {
            if (!EnableIntegrationCmd.requireOrPrompt(Integration.TRAKEM2,
                    plugin.getContext().getService(CommandService.class))) return;
            if (!plugin.anyListeners())
                error("TrakEM2 is either not running or not listening to SNT events.");
            else
                plugin.notifyListeners(new SNTEvent(SNTEvent.SEND_TO_TRAKEM2));
        });
        fileMenu.add(sendToTrakEM2);

        // System
        fileMenu.addSeparator();
        final JMenuItem restartMenuItem = new JMenuItem("Reset and Restart...",
                IconFactory.menuIcon(IconFactory.GLYPH.RECYCLE));
        restartMenuItem.setToolTipText("Reset all preferences and restart SNT");
        restartMenuItem.addActionListener(e -> {
            // NB: query plugin.getContext() before exitRequested() nulls out the plugin field
            final CommandService cmdService = plugin.getContext().getService(CommandService.class);
            final String[] modes = (plugin.isStreamMode())
                    ? new String[]{"Standard Mode", "SNT Stream (current)"} : new String[]{"Standard Mode (current)", "SNT Stream"};
            final String choice = guiUtils.getChoice("Restart in which mode?", "Reset and Restart",
                    modes, plugin.isStreamMode() ? modes[1] : modes[0]);
            if (choice == null) return; // user dismissed the dialog
            // The choice above already doubles as the "are you sure?" gesture
            // Any unsaved-changes warning is still shown regardless (see exitRequested(boolean))
            if (!exitRequested(false)) return;
            PrefsCmd.wipe();
            SNTPrefs.setFirstRunAfterUpdate(false);
            if (modes[1].equals(choice))
                cmdService.run(BigDataLoaderCmd.class, true);
            else
                cmdService.run(SNTLoaderCmd.class, true);
        });
        fileMenu.add(restartMenuItem);
        fileMenu.addSeparator();
        quitMenuItem = new JMenuItem("Quit", IconFactory.menuIcon(IconFactory.GLYPH.QUIT));
        quitMenuItem.addActionListener(listener);
        fileMenu.add(quitMenuItem);

        // Populate Load Tracings submenu
        final JMenuItem importGuessingType = getImportActionMenuItem(ImportAction.ANY_RECONSTRUCTION);
        importGuessingType.setIcon(IconFactory.menuIcon(GLYPH.MAGIC));
        importSubmenu.add(importGuessingType);
        importSubmenu.add(getImportActionMenuItem(ImportAction.JSON));
        final JMenuItem importNDF = getImportActionMenuItem(ImportAction.NDF);
        importNDF.setToolTipText("Imports a NeuronJ data file");
        importSubmenu.add(importNDF);
        final JMenuItem importNL = getImportActionMenuItem(ImportAction.NEUROLUCIDA);
        importNL.setToolTipText("Imports a Neurolucida XML file (trees and markers)");
        importSubmenu.add(importNL);
        importSubmenu.add(getImportActionMenuItem(ImportAction.SWC));
        importSubmenu.add(getImportActionMenuItem(ImportAction.TRACES));
        final JMenuItem importDirectory = getImportActionMenuItem(ImportAction.SWC_DIR);
        importDirectory.setToolTipText("Imports all the SWC files of a folder or of a zip archive");
        importDirectory.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.FOLDER));
        importSubmenu.add(importDirectory);
        importSubmenu.addSeparator();
        final JMenu remoteSubmenu = new JMenu("Remote Databases");
        remoteSubmenu.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.DATABASE));
        final JMenuItem importFlyCircuit = new JMenuItem("FlyCircuit...");
        remoteSubmenu.add(importFlyCircuit);
        importFlyCircuit.addActionListener(e -> {
            final HashMap<String, Object> inputs = new HashMap<>();
            inputs.put("loader", new FlyCircuitLoader());
            inputs.put("recViewer", null);
            (new DynamicCmdRunner(RemoteSWCImporterCmd.class, inputs, LOADING)).run();
        });
        ScriptRecorder.setRecordingCall(importFlyCircuit, "snt.getUI().runCommand(\"FlyCircuit...\")");
        final JMenuItem importInsectBrainDb = new JMenuItem("InsectBrain...");
        remoteSubmenu.add(importInsectBrainDb);
        importInsectBrainDb.addActionListener(e -> {
            final HashMap<String, Object> inputs = new HashMap<>();
            inputs.put("recViewer", null);
            (new DynamicCmdRunner(InsectBrainImporterCmd.class, inputs, LOADING)).run();
        });
        ScriptRecorder.setRecordingCall(importInsectBrainDb, "snt.getUI().runCommand(\"InsectBrain...\")");
        final JMenuItem importMouselight = new JMenuItem("MouseLight...");
        remoteSubmenu.add(importMouselight);
        importMouselight.addActionListener(e -> {
            final HashMap<String, Object> inputs = new HashMap<>();
            inputs.put("recViewer", null);
            (new DynamicCmdRunner(MLImporterCmd.class, inputs, LOADING)).run();
        });
        ScriptRecorder.setRecordingCall(importMouselight, "snt.getUI().runCommand(\"MouseLight...\")");
        final JMenuItem importNeuroMorpho = new JMenuItem("NeuroMorpho...");
        remoteSubmenu.add(importNeuroMorpho);
        importNeuroMorpho.addActionListener(e -> {
            final HashMap<String, Object> inputs = new HashMap<>();
            inputs.put("loader", new NeuroMorphoLoader());
            inputs.put("recViewer", null);
            (new DynamicCmdRunner(RemoteSWCImporterCmd.class, inputs, LOADING)).run();
        });
        ScriptRecorder.setRecordingCall(importNeuroMorpho, "snt.getUI().runCommand(\"NeuroMorpho...\")");
        importSubmenu.add(remoteSubmenu);
        importSubmenu.addSeparator();
        final JMenuItem urlItem = getImportActionMenuItem(ImportAction.URL);
        urlItem.setIcon(IconFactory.menuIcon(GLYPH.GLOBE));
        importSubmenu.add(urlItem);
        CalloutManager.add(fileMenu, CalloutManager.AUTO,
                "Use <i>File &gt; Load Demo Dataset/Tutorial...</i> to explore SNT<br>using sample images, reconstructions, and tutorials.",
                calloutGroup(), 1);
        return fileMenu;
    }

    private JMenu autoTracingMenu(final JTabbedPane tabbedPane) {
        final JMenu menu = new JMenu("Auto-trace");

        GuiUtils.MenuItems.addSeparator(menu, "Guided Tracing:", "https://imagej.net/plugins/snt/manual#guided-auto-trace");
        final JMenuItem jmiGuided = new JMenuItem("Guided Auto-trace...");
        jmiGuided.setIcon(IconFactory.menuIcon(GLYPH.WIZARD));
        jmiGuided.setToolTipText("<HTML>Reconstructs neurons: walks through data check,<br>example paths, training, region, and tracing");
        jmiGuided.putClientProperty("cmdFinder-keywords", "wizard, guide, assistant, start, help, steps");
        jmiGuided.addActionListener(e -> AutoTraceWizard.show(this, plugin));
        menu.add(jmiGuided);

        final JMenuItem jmiDetect = new JMenuItem("Guided Feature Detection...");
        jmiDetect.setIcon(IconFactory.menuIcon(GLYPH.BINOCULARS));
        jmiDetect.setToolTipText("<HTML>Finds features: helps to choose the detector for somas, tips, tufts,<br> roots, or "
                + "swellings/maxima.<br>Detected features are added as seeds (probabilistic detections)");
        jmiDetect.putClientProperty("cmdFinder-keywords", "wizard, guide, detect, soma, tips, tufts, roots, "
                + "swellings, boutons, varicosities, maxima, puncta, spines, seeds, probabilistic");
        jmiDetect.addActionListener(e -> SeedDetectionWizard.show(this, seedManager));
        menu.add(jmiDetect);

        // Interactive: operates on images already loaded in SNT
        GuiUtils.MenuItems.addSeparator(menu, "Interactive Tracing:", "https://imagej.net/plugins/snt/manual#intensity-image-single-cell");
        final JMenuItem jmiGray = new JMenuItem("Intensity Image (Single Cell)...");
        jmiGray.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.ROBOT));
        jmiGray.setToolTipText("Runs automated tracing on an image already open (a channel of it, or a secondary image layer)");
        jmiGray.putClientProperty("cmdFinder-keywords", "grayscale, raw, gwdt, single, one");
        jmiGray.addActionListener(e -> runAutotracingOnImage(GWDTTracerCmd.class));
        ScriptRecorder.setRecordingCall(jmiGray, "snt.getUI().runAutotracingWizard()");
        menu.add(jmiGray);

        final JMenuItem jmiGrayMulti = new JMenuItem("Intensity Image (Multiple Cells)...");
        jmiGrayMulti.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.ROBOT));
        jmiGrayMulti.setToolTipText("Runs automated tracing on an image with multiple cells");
        jmiGrayMulti.putClientProperty("cmdFinder-keywords", "grayscale, raw, gwdt");
        jmiGrayMulti.addActionListener(e -> runAutotracingOnImage(GWDTMultiSomaCmd.class));
        menu.add(jmiGrayMulti);

        final JMenuItem jmiRegion = new JMenuItem("Region (Select in Viewer)...");
        IconFactory.assignIcon(jmiRegion, (plugin.isStreamMode()) ? GLYPH.CROP : GLYPH.STREAM);
        jmiRegion.setEnabled(plugin.isStreamMode());
        jmiRegion.setToolTipText("<HTML>Draws a region on the data displayed in BDV/BVV, loads it into memory, and<br>"
                + "opens the automated tracing prompt for it (Stream mode only)");
        jmiRegion.putClientProperty("cmdFinder-keywords", "crop, materialize, box, roi, stream, gwdt");
        jmiRegion.addActionListener(e -> traceRegionInViewer());
        menu.add(jmiRegion);

        final JMenuItem jmiBinaryImg = new JMenuItem("Segmented Image...");
        jmiBinaryImg.setIcon(IconFactory.menuIcon('\ue69b', true));
        jmiBinaryImg.setToolTipText("Runs automated tracing on a thresholded/binary image already open");
        jmiBinaryImg.addActionListener(e -> runAutotracingOnImage(BinaryTracerCmd.class));
        ScriptRecorder.setRecordingCall(jmiBinaryImg, "snt.getUI().runAutotracingWizard()");
        menu.add(jmiBinaryImg);
        GuiUtils.MenuItems.addSeparator(menu, "Interactive Detection:", "https://imagej.net/plugins/snt/manual#detect-somas");
        final JMenuItem jmiSoma = new JMenuItem("Detect Soma(s)...");
        jmiSoma.setIcon(IconFactory.menuIcon(GLYPH.MARKER));
        jmiSoma.setToolTipText("Runs automated detection of soma/cell body. Multiple cells supported.\n"
                + "Parameters can be tuned visually in a preview. To add somas as seeds,\n"
                + "use Guided Feature Detection or the Seeds tab.");
        jmiSoma.putClientProperty("cmdFinder-keywords", "wizard, preview, tune, interactive, parameters");
        jmiSoma.addActionListener(e -> {
            if (plugin.accessToValidImageData())
                (new DynamicCmdRunner(SomaDetectorCmd.class, null, RUNNING_CMD)).run();
            else
                noValidImageDataErrorExtended();
        });
        ScriptRecorder.setRecordingCall(jmiSoma, "snt.getUI().runCommand(\"Detect Soma(s)...\")");
        menu.add(jmiSoma);
        final JMenuItem jmiSeeded = new JMenuItem("Detect Features (Advanced)...", IconFactory.menuIcon(GLYPH.SEEDLING));
        jmiSeeded.setToolTipText("Opens the Seeds tab, from which all detectors (somas, tips,\n"
                + "tufts, roots, swellings, maxima) can be run directly");
        jmiSeeded.putClientProperty("cmdFinder-keywords", "probabilistic, markers, big data");
        jmiSeeded.addActionListener(e -> {
            tabbedPane.setSelectedComponent(seedManager);
            seedManager.showDiscoveryHint();
        });
        menu.add(jmiSeeded);

        // From File(s): file-based / batch processing
        GuiUtils.MenuItems.addSeparator(menu, "Batch Processing:", "https://imagej.net/plugins/snt/manual#intensity-image-files-single-cell");
        final JMenuItem jmiGrayFile = getImportActionMenuItem(ImportAction.AUTO_TRACE_GRAYSCALE_IMAGE);
        jmiGrayFile.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.ROBOT));
        jmiGrayFile.putClientProperty("cmdFinder-keywords", "grayscale, raw, wizard, learn parameters");
        jmiGrayFile.setToolTipText("""
                Runs automated tracing on a large image file or
                directory of images with optional SWC export.
                Parameters are entered manually (see Interactive Tracing to learn them).""");
        menu.add(jmiGrayFile);

        final JMenuItem jmiGrayMultiFile = getImportActionMenuItem(ImportAction.AUTO_TRACE_GRAYSCALE_MULTI);
        jmiGrayMultiFile.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.ROBOT));
        jmiGrayMultiFile.putClientProperty("cmdFinder-keywords", "grayscale, raw, wizard, learn parameters");
        jmiGrayMultiFile.setToolTipText("""
                Runs automated tracing of multiple cells on a large
                image file or directory of images with optional SWC export.
                Parameters are entered manually (see Interactive Tracing to learn them).""");
        menu.add(jmiGrayMultiFile);

        final JMenuItem jmiBinaryFile = getImportActionMenuItem(ImportAction.AUTO_TRACE_BINARY_IMAGE);
        jmiBinaryFile.setIcon(IconFactory.menuIcon('\ue69b', true));
        jmiBinaryFile.setToolTipText("""
                Runs automated tracing on a segmented image file or
                directory of images with optional SWC export.
                Parameters are entered manually (see Interactive Tracing to learn them).""");
        menu.add(jmiBinaryFile);
        CalloutManager.add(menu, CalloutManager.AUTO,
                String.format("Use the <i>%s</i> menu for fully-automated reconstruction tasks.<br>" +
                        "Unsure which commands to run?<br>" +
                        "Use <b>Guided Tracing commands</b>: These will walk you through<br>" +
                        "image checks, example paths, and how to use learned parameters<br>" +
                        "to tune auto-tracing.", menu.getText()),
                calloutGroup(), 2);
        return menu;
    }

    private JMenu analysisMenu() {
        final JMenu analysisMenu = new JMenu("Analysis");
        GuiUtils.MenuItems.addSeparator(analysisMenu, "Measurements:", "https://imagej.net/plugins/snt/manual#measure");
        // Measuring options : All Paths
        final JMenuItem measureWithPrompt = GuiUtils.MenuItems.measureOptions();
        measureWithPrompt.addActionListener(e -> {
            if (noPathsError()) return;
            getPathManager().measureCells();
        });
        analysisMenu.add(measureWithPrompt);
        final JMenuItem measureMenuItem = GuiUtils.MenuItems.measureQuick();
        measureMenuItem.addActionListener(e -> {
            if (noPathsError()) return;
            final Tree tree = getPathManager().getSingleTree();
            if (tree == null) return;
            try {
                final TreeStatistics ta = new TreeStatistics(tree);
                ta.setContext(plugin.getContext());
                if (ta.getParsedTree().isEmpty()) {
                    guiError("None of the selected paths could be measured.");
                    return;
                }
                ta.setTable(pmUI.getTable(), PathManagerUI.TABLE_TITLE);
                ta.run();
                ta.dispose();
            }
            catch (final IllegalArgumentException ignored) {
                getPathManager().quickMeasurementsCmdError(guiUtils);
            }
        });
        analysisMenu.add(measureMenuItem);
        GuiUtils.MenuItems.addSeparator(analysisMenu, "Morphometry:", "https://imagej.net/plugins/snt/manual#sholl-analysissholl-analysis-by-focal-point");
        final JMenuItem shollMenuItem = GuiUtils.MenuItems.shollAnalysis();
        shollMenuItem.addActionListener(e -> {
            if (noPathsShollError()) return;
            softWarningOnShollPreview();
            final Tree tree = getPathManager().getSingleTree();
            if (tree == null) return;
            final HashMap<String, Object> inputs = new HashMap<>();
            inputs.put("tree", tree);
            inputs.put("snt", plugin);
            new DynamicCmdRunner(ShollAnalysisTreeCmd.class, inputs).run();
        });
        ScriptRecorder.setRecordingCall(shollMenuItem, "snt.getUI().runCommand(\"Sholl Analysis (Tracings)...\")");
        analysisMenu.add(shollMenuItem);
        analysisMenu.add(shollAnalysisHelpMenuItem());
        final JMenuItem strahlerMenuItem = GuiUtils.MenuItems.strahlerAnalysis();
        strahlerMenuItem.addActionListener(e -> {
            if (noPathsError()) return;
            final Collection<Tree> trees = getPathManager().getMultipleTrees();
            if (trees == null || trees.isEmpty()) return;
            final HashMap<String, Object> inputs = new HashMap<>();
            inputs.put("trees", trees);
            (new CmdRunner(StrahlerCmd.class, inputs, getState())).execute();
        });
        analysisMenu.add(strahlerMenuItem);
        final JMenuItem rootAnalysisMenuItem = GuiUtils.MenuItems.rootAngleAnalysis();
        rootAnalysisMenuItem.addActionListener(e -> {
            if (noPathsError()) return;
            final Collection<Tree> trees = getPathManager().getMultipleTrees();
            if (trees == null || trees.isEmpty()) return;
            final HashMap<String, Object> inputs = new HashMap<>();
            inputs.put("trees", trees);
            (new CmdRunner(RootAngleAnalyzerCmd.class, inputs, getState())).execute();
        });
        analysisMenu.add(rootAnalysisMenuItem);
        final JMenuItem tmdMenuItem = GuiUtils.MenuItems.persistenceAnalysis();
        tmdMenuItem.addActionListener(e -> {
            if (noPathsError()) return;
            final Collection<Tree> trees = getPathManager().getMultipleTrees();
            if (trees == null || trees.isEmpty()) return;
            final HashMap<String, Object> inputs = new HashMap<>();
            inputs.put("trees", trees);
            new DynamicCmdRunner(PersistenceAnalyzerCmd.class, inputs).run();
        });
        ScriptRecorder.setRecordingCall(tmdMenuItem, "snt.getUI().runCommand(\"Persistent Homology...\")");
        analysisMenu.add(tmdMenuItem);
        final JMenuItem convexHullMenuItem = GuiUtils.MenuItems.convexHull();
        convexHullMenuItem.addActionListener(e -> {
            if (noPathsError()) return;
            final Collection<Tree> trees = getPathManager().getMultipleTrees();
            if (trees == null || trees.isEmpty()) return;
            final HashMap<String, Object> inputs = new HashMap<>();
            inputs.put("trees", trees);
            inputs.put("table", getPathManager().getTable());
            inputs.put("calledFromRecViewerInstance", false);
            (new CmdRunner(ConvexHullCmd.class, inputs, getState())).execute();
        });
        analysisMenu.add(convexHullMenuItem);
        analysisMenu.add(compareReconstructionsMenuItem());
        analysisMenu.add(getPathAnalysisMenu());
        GuiUtils.MenuItems.addSeparator(analysisMenu, "Frequency Analysis:", "https://imagej.net/plugins/snt/manual#cell-based-distributions");
        analysisMenu.add(pathManagerMirror("Cell-based Distributions...", GLYPH.CHART,
                "Computes frequency histograms for measurements of complete arbors"));
        analysisMenu.add(pathManagerMirror("Two-Dimensional Histograms...", GLYPH.CHART_AREA,
                "Computes distributions of 2-dimensional data (3D histograms)"));
        GuiUtils.MenuItems.addSeparator(analysisMenu, "Atlas Annotations:", "https://imagej.net/plugins/snt/manual#annotation-graph");
        addAtlasItems(analysisMenu);
        GuiUtils.MenuItems.addSeparator(analysisMenu, "Visualization:", "https://imagej.net/plugins/snt/manual#cell-based-color-mapping");
        analysisMenu.add(pathManagerMirror("Cell-based Color Mapping...", GLYPH.COLOR2,
                "Color codes complete arbors using connectivity-dependent metrics"));
        addFigureItems(analysisMenu);
        analysisMenu.addSeparator();
        analysisMenu.add(pathManagerPointer());
        CalloutManager.add(analysisMenu, CalloutManager.AUTO,
                String.format("Use the <i>%s</i> menu for actions that<br>operate on complete structures.", analysisMenu.getText()),
                calloutGroup(), 3);
        return analysisMenu;
    }

    /**
     * Mirrors a cell-level Path Manager command so that it is also reachable from the Analysis menu. The
     * Path Manager's own entry is the one indexed by the command palette
     */
    private JMenuItem pathManagerMirror(final String cmd, final GLYPH glyph, final String tooltip) {
        final JMenuItem mi = new JMenuItem(cmd, IconFactory.menuIcon(glyph));
        mi.setToolTipText(tooltip);
        mi.putClientProperty("cmdFinder-ignore", true);
        ScriptRecorder.setRecordingCall(mi, "snt.getUI().getPathManager().runCommand(\"" + cmd + "\")");
        mi.addActionListener(e -> {
            if (noPathsError()) return;
            try {
                getPathManager().runCommand(cmd);
            } catch (final IllegalArgumentException ex) {
                guiError("Command could not be run: " + cmd);
            }
        });
        return mi;
    }

    /** Opens the Path Manager's Analyze menu: analyses that also operate on path selections are listed there */
    private JMenuItem pathManagerPointer() {
        final JMenuItem mi = new JMenuItem("More in Path Manager...", IconFactory.menuIcon(GLYPH.EXTERNAL_LINK));
        mi.setToolTipText("<HTML>Analyses that operate on selected paths, or sub-cellular structures,<br>"
                + "are listed in the Analyze menu of the Path Manager");
        mi.putClientProperty("cmdFinder-ignore", true);
        mi.addActionListener(e -> {
            setPathListVisible(true, true);
            SwingUtilities.invokeLater(() -> {
                final JMenuBar bar = pmUI.getJMenuBar();
                for (int i = 0; i < bar.getMenuCount(); i++) {
                    final JMenu m = bar.getMenu(i);
                    if (m != null && "Analyze".equals(m.getText())) {
                        GuiUtils.MenuItems.revealMenuItem(m);
                        return;
                    }
                }
            });
        });
        return mi;
    }

    private void addFigureItems(final JMenu menu) {
        final JMenuItem graphGenerator = GuiUtils.MenuItems.createDendrogram();
        menu.add(graphGenerator);
        graphGenerator.addActionListener(e -> {
            if (noPathsError()) return;
            final Tree tree = getPathManager().getSingleTree();
            if (tree == null) return;
            final HashMap<String, Object> inputs = new HashMap<>();
            inputs.put("tree", tree);
            (new DynamicCmdRunner(GraphGeneratorCmd.class, inputs)).run();
        });
        ScriptRecorder.setRecordingCall(graphGenerator, "snt.getUI().runCommand(\"Create Dendrogram\")");
        final JMenuItem figureGenerator = GuiUtils.MenuItems.renderQuick();
        figureGenerator.addActionListener(e -> {
            if (noPathsError()) return;
            final Collection<Tree> trees = getPathManager().getMultipleTrees();
            if (trees == null || trees.isEmpty()) return;
            final HashMap<String, Object> inputs = new HashMap<>();
            inputs.put("trees", trees);
            (new DynamicCmdRunner(FigCreatorCmd.class, inputs)).run();
        });
        ScriptRecorder.setRecordingCall(figureGenerator, "snt.getUI().runCommand(\"Render Illustrations...\")");
        menu.add(figureGenerator);
        menu.add(getRecPlotterMenuItem());
    }

    private void showOntologyBrowser() {
        if (ontologyBrowserDialog != null && ontologyBrowserDialog.isVisible()) {
            ontologyBrowserDialog.toFront();
            return;
        }
        final OntologyBrowser browser = new OntologyBrowser();
        browser.addAllOntologies();
        ontologyBrowserDialog = browser.showModelessDialog(this, "Ontology Browser");
    }

    private JMenuItem compareReconstructionsMenuItem() {
        final JMenuItem menuItem = new JMenuItem("Compare Arbors/Cell Groups...");
        menuItem.setToolTipText("Statistical comparisons (t-test/ANOVA) between cell groups " +
                "or direct comparison between two files");
        menuItem.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.BINOCULARS));
        menuItem.addActionListener(e -> {
            final String[] choices = { "Compare two files", "Compare groups of cells (two or more)" };
            final String[] desc = { //
                    "Opens the contents of two reconstruction files in Reconstruction Viewer. "//
                            + "A statistical summary of each file is displayed on a dedicated table. "//
                            + "Note that is also possible to compare two files in the legacy 3D Viewer "//
                            + "('Legacy viewer' widget in the '3D' tab).", //
                    "Compares up to 6 groups of cells. Detailed measurements and comparison plots "//
                            + "are retrieved for selected metric(s) along statistical reports (two-sample "//
                            + "t-test/one-way ANOVA). Color-coded montages of analyzed groups can also be "//
                            + "generated."//
            };
            final String defChoice = plugin.getPrefs().getTemp("compare", choices[1]);
            final String choice = guiUtils.getChoice("Which kind of comparison would you like to perform?",
                    "Single or Group Comparison?", choices, desc, defChoice);
            if (choice == null) return;
            plugin.getPrefs().setTemp("compare", choice);
            if (choices[0].equals(choice))
                (new CmdRunner(CompareFilesCmd.class)).execute();
            else {
                (new DynamicCmdRunner(GroupAnalyzerCmd.class, null)).run();
            }
        });
        return menuItem;
    }

    @SuppressWarnings("deprecated")
    private JMenu viewMenu() {
        final JMenu viewMenu = new JMenu("View");
        final JMenuItem arrangeDialogsMenuItem = new JMenuItem("Arrange Dialogs",
                IconFactory.menuIcon(IconFactory.GLYPH.WINDOWS2));
        arrangeDialogsMenuItem.putClientProperty("cmdFinder-keywords", "tidy,clean,clutter");
        arrangeDialogsMenuItem.addActionListener(e -> {
            final DialogLayout layout = arrangeCoreDialogs(true);
            if (layout == null) return; // error already shown (corrupt prefs)
            if (plugin.isStreamMode())
                arrangeStreamViewer(layout); // display-canvas placeholder + viewer frame
            else
                arrangeBigViewerOnly(layout); // canvas is handled by arrangeCanvases(): just the viewer
        });
        GuiUtils.MenuItems.addSeparator(viewMenu, "Windows:", "https://imagej.net/plugins/snt/manual#view");
        viewMenu.add(arrangeDialogsMenuItem);
        final JMenuItem arrangeWindowsMenuItem = new JMenuItem("Arrange Tracing Views");
        arrangeWindowsMenuItem.putClientProperty("cmdFinder-keywords", "tidy,clean,clutter");
        arrangeWindowsMenuItem.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.WINDOWS));
        arrangeWindowsMenuItem.addActionListener(e -> arrangeCanvases(true));
        arrangeWindowsMenuItem.setEnabled(!plugin.isStreamMode());
        viewMenu.add(arrangeWindowsMenuItem);
        final JMenuItem consoleJMI = new JMenuItem("Toggle Fiji Console", IconFactory.menuIcon(GLYPH.CODE));
        consoleJMI.addActionListener(e -> {
            try {
                Window console = GuiUtils.Windows.getConsole();
                if (console == null) {
                    GuiUtils.Windows.showConsole();
                    console = GuiUtils.Windows.getConsole();
                    positionConsole(console);
                } else if (!console.isVisible()) {
                    // NB: Fiji creates the Console frame during its own startup (hidden, at a fixed location),
                    // so it may already exist, but not yet positioned by us
                    positionConsole(console);
                    console.setVisible(true);
                } else {
                    console.setVisible(false);
                }
            } catch (final Exception ex) {
                guiError(
                        "Could not toggle Fiji's built-in Console. Please use Fiji's Window>Console command directly.");
            }
        });
        viewMenu.add(consoleJMI);
        final JMenu hideViewsMenu = new JMenu("Hide Tracing Views");
        hideViewsMenu.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.EYE_SLASH));
        final JCheckBoxMenuItem xyCanvasMenuItem = new JCheckBoxMenuItem("Hide XY View");
        xyCanvasMenuItem.addActionListener(e -> toggleWindowVisibility(MultiDThreePanes.XY_PLANE, xyCanvasMenuItem));
        hideViewsMenu.add(xyCanvasMenuItem);
        final JCheckBoxMenuItem zyCanvasMenuItem = new JCheckBoxMenuItem("Hide ZY View");
        zyCanvasMenuItem.addActionListener(e -> toggleWindowVisibility(MultiDThreePanes.ZY_PLANE, zyCanvasMenuItem));
        hideViewsMenu.add(zyCanvasMenuItem);
        final JCheckBoxMenuItem xzCanvasMenuItem = new JCheckBoxMenuItem("Hide XZ View");
        xzCanvasMenuItem.addActionListener(e -> toggleWindowVisibility(MultiDThreePanes.XZ_PLANE, xzCanvasMenuItem));
        hideViewsMenu.add(xzCanvasMenuItem);
        hideViewsMenu.addSeparator();
        hideViewsMenu.add(getTracerVisibilityMenuItem("BDV"));
        hideViewsMenu.add(getTracerVisibilityMenuItem("BVV"));
        hideViewsMenu.add(getTracerVisibilityMenuItem("Legacy 3D Viewer"));
        hideViewsMenu.setEnabled(!plugin.isStreamMode());
        GuiUtils.MenuItems.addSeparator(viewMenu, "Views:", "https://imagej.net/plugins/snt/manual#view");
        viewMenu.add(hideViewsMenu);
        final JMenuItem showImpMenuItem = new JMenuItem("Display Secondary Image", IconFactory.menuIcon(GLYPH.LAYERS));
        showImpMenuItem.setEnabled(!plugin.isStreamMode());
        showImpMenuItem.addActionListener(e -> {
            if (noSecondaryDataAvailableError())
                return;
            final ImagePlus imp = plugin.getSecondaryDataAsImp();
            if (imp == null) {
                guiError("Somehow image could not be created.", "Secondary Image Unavailable?");
            } else {
                imp.show();
            }
        });
        viewMenu.add(showImpMenuItem);
        return viewMenu;
    }

    private void softWarningOnShollPreview() {
        if (plugin.getPrefs().getTemp("sholl-prev-nag", true)) {
            final Boolean skipNag = guiUtils.getPersistentWarning("This command does not preview sampling radii. " +
                            "Please use <i>Sholl Analysis (by Focal Point)...</i> if you would like to preview them.",
                    "Preview of Radii Disabled");
            if (skipNag != null) plugin.getPrefs().setTemp("sholl-prev-nag", !skipNag);
        }
    }

    private JMenuItem getRecPlotterMenuItem() {
        final JMenuItem plotMenuItem = new JMenuItem("Reconstruction Plotter...", IconFactory.menuIcon(IconFactory.GLYPH.DRAFT));
        plotMenuItem.setToolTipText("Renders traced paths as vector graphics (2D)");
        plotMenuItem.addActionListener( e -> {
            if (noPathsError()) return;
            final Collection<Tree> trees = getPathManager().getMultipleTrees();
            if (trees == null) return;
            final Map<String, Object> input = new HashMap<>();
            input.put("tree", TreeUtils.merge(trees));
            final CommandService cmdService = plugin.getContext().getService(CommandService.class);
            cmdService.run(PlotterCmd.class, true, input);
        });
        return plotMenuItem;
    }

    private void addAtlasItems(final JMenu menu) {
        JMenuItem mi = GuiUtils.MenuItems.createAnnotationGraph();
        mi.addActionListener(e -> {
            if (noPathsError()) return;
            final Collection<Tree> trees = getPathManager().getMultipleTrees();
            if (trees == null) return;
            final HashMap<String, Object> inputs = new HashMap<>();
            inputs.put("trees", trees);
            (new DynamicCmdRunner(AnnotationGraphGeneratorCmd.class, inputs)).run();
        });
        ScriptRecorder.setRecordingCall(mi, "snt.getUI().runCommand(\"Create Annotation Graph\")");
        menu.add(mi);
        mi = GuiUtils.MenuItems.brainAreaAnalysis();
        mi.addActionListener(e -> {
            if (noPathsError()) return;
            final Tree tree = getPathManager().getSingleTree();
            if (tree == null) return;
            final HashMap<String, Object> inputs = new HashMap<>();
            inputs.put("tree", tree);
            new DynamicCmdRunner(BrainAnnotationCmd.class, inputs).run();
        });
        ScriptRecorder.setRecordingCall(mi, "snt.getUI().runCommand(\"Show Brain Area Info...\")");
        menu.add(mi);
        mi = new JMenuItem("Ontology Browser...", IconFactory.menuIcon(GLYPH.ATLAS));
        mi.setToolTipText("Structural ontology of brain regions (mouse/fly)");
        mi.putClientProperty("cmdFinder-keywords", "drosophila,FBbt,CCF,mouse");
        mi.addActionListener(e -> showOntologyBrowser());
        menu.add(mi);
    }

    private JMenu getPathAnalysisMenu() {
        final JMenu menu = new JMenu("Path-based");
        menu.setIcon(IconFactory.menuIcon(GLYPH.ROUTE));
        JMenuItem mi = new JMenuItem("Path Order Analysis", IconFactory.menuIcon(IconFactory.GLYPH.BRANCH_CODE));
        mi.setToolTipText("Horton-Strahler-like analysis based on paths rather than branches");
        mi.addActionListener(e -> {
            if (noPathsError()) return;
            final Tree tree = getPathManager().getSingleTree();
            if (tree == null) return;
            final PathOrderAnalysisCmd pa = new PathOrderAnalysisCmd(tree);
            pa.setContext(plugin.getContext());
            pa.setTable(new SNTTable(), "SNT: Path Order Analysis");
            pa.run();
        });
        menu.add(mi);
        mi = new JMenuItem("Path Properties: Export CSV...", IconFactory.menuIcon(IconFactory.GLYPH.CSV));
        mi.setToolTipText("Export details (metrics, relationships, ...) of existing paths as tabular data");
        mi.addActionListener(e -> {
            final File saveFile = saveFile("Export All Paths as CSV...", "CSV_Properties.csv", "csv");
            if (saveFile == null)
                return; // user pressed cancel
            if (saveFile.exists() && !guiUtils.getConfirmation(
                    "The file " + saveFile.getAbsolutePath() + " already exists. " + "Do you want to replace it?",
                    "Override CSV file?")) {
                return;
            }
            final String savePath = saveFile.getAbsolutePath();
            showStatus("Exporting as CSV to " + savePath, false);
            final int preExportingState = currentState;
            changeState(SAVING);
            // Export here...
            try {
                pathAndFillManager.exportToCSV(saveFile);
            } catch (final IOException ioe) {
                showStatus("Exporting failed.", true);
                guiError("Writing traces to '" + savePath + "' failed. " + GuiUtils.consoleHint() + ".");
                changeState(preExportingState);
                SNTUtils.error(ioe);
                return;
            }
            showStatus("Export complete.", true);
            changeState(preExportingState);
        });
        menu.add(mi);
        return menu;
    }

    private JMenuItem getExportSWCMenuItem() {
        final JMenuItem exportAllSWCMenuItem = new JMenuItem("Export As SWC...", IconFactory.menuIcon(GLYPH.EXPORT));
        exportAllSWCMenuItem.addActionListener( e -> {
            if (plugin.accessToValidImageData() && pathAndFillManager.usingNonPhysicalUnits() && !guiUtils.getConfirmation(
                    "These tracings were obtained from a spatially uncalibrated "
                            + "image but the SWC specification assumes all coordinates to be " + "in "
                            + GuiUtils.micrometer() + ". Do you really want to proceed " + "with the SWC export?",
                    "Warning"))
                return;

            final SWCExportDialog dialog = new SWCExportDialog(SNTUI.this, plugin.getImagePlus(), getProposedSavingFile("swc"));
            if (dialog.succeeded()) {
                saveAllPathsToSwc(dialog.getFile().getAbsolutePath(), dialog.getFileHeader());
                warnOnPossibleAnnotationLoss();
            }
        });
        return exportAllSWCMenuItem;
    }

    private JMenu showFolderMenu(final ScriptInstaller installer) {
        final JMenu menu = new JMenu("Reveal Directory");
        final Icon icon = IconFactory.menuIcon(GLYPH.OPEN_FOLDER);
        menu.setIcon(icon);
        final String[] labels = {"Current Workspace", "Change Workspace...", "-", //
                "Backup(s)", "Sessions", "Re-trace Progress", "Cache", "-", //
                "Current TRACES File", "Image Being Traced", "Last Accessed Folder", "Secondary Layer Image", "-", //
                "Fiji Scripts"};
        Arrays.stream(labels).forEach(label -> {
            if ("-".equals(label)) {
                menu.addSeparator();
            } else {
                final JMenuItem jmi = new JMenuItem(label);
                jmi.putClientProperty("cmdFinder-icon", icon);
                menu.add(jmi);
                if ("Change Workspace...".equals(label)) {
                    jmi.setIcon(IconFactory.menuIcon(GLYPH.HOUSE_LAPTOP, IconFactory.selectedColor()));
                    jmi.addActionListener(e -> promptUserForWorkspaceChange());
                } else {
                    if ("Current Workspace".equals(label))
                        jmi.setIcon(IconFactory.menuIcon(GLYPH.HOUSE_LAPTOP));
                    else if ("Backup(s)".equals(label))
                        jmi.setIcon(IconFactory.menuIcon('\ue2c5', true));
                    else if ("Sessions".equals(label))
                        jmi.setIcon(IconFactory.menuIcon('\uf802', true));
                    else if ("Secondary Layer Image".equals(label))
                        jmi.setIcon(IconFactory.menuIcon(GLYPH.LAYERS));
                    else if ("Image Being Traced".equals(label))
                        jmi.setIcon(IconFactory.menuIcon(GLYPH.IMAGE));
                    else if ("Last Accessed Folder".equals(label))
                        jmi.setIcon(IconFactory.menuIcon(GLYPH.CLOCK_ROTATE_LEFT));
                    else if ("Re-trace Progress".equals(label))
                        jmi.setIcon(IconFactory.menuIcon(GLYPH.ROUTE));
                    else if ("Cache".equals(label))
                        jmi.setIcon(IconFactory.menuIcon(GLYPH.DATABASE));
                    else if ("Current TRACES File".equals(label))
                        jmi.setIcon(IconFactory.menuIcon(GLYPH.FILE));
                    else if ("Fiji Scripts".equals(label))
                        jmi.setIcon(IconFactory.menuIcon(GLYPH.SCROLL));
                    jmi.addActionListener(e -> {
                        File f = null;
                        boolean proceed = true;
                        switch (label) {
                            case "Current Workspace" -> f = getOrPromptForWorkspace();
                            case "Backup(s)" -> f = (getOrPromptForWorkspace() == null) ? null : plugin.getPrefs().getBackupDir();
                            case "Sessions" ->  f = (getOrPromptForWorkspace() == null) ? null : plugin.getPrefs().getSessionsDir();
                            case "Current TRACES File" -> {
                                f = getPrefs().getAutosaveFile();
                                if (f == null) {
                                    guiError("Current tracings do not seem to be associated with a TRACES file.");
                                    proceed = false;
                                }
                            }
                            case "Image Being Traced" -> {
                                if (!accessToValidImagePlus()) {
                                    noValidImagePlusError();
                                    proceed = false;
                                }
                                try {
                                    f = new File(plugin.getImagePlus().getOriginalFileInfo().getFilePath());
                                } catch (final Exception ignored) {
                                    // do nothing
                                }
                            }
                            case "Last Accessed Folder" -> f = plugin.getPrefs().getRecentDir();
                            case "Secondary Layer Image" -> {
                                f = plugin.getFilteredImageFile();
                                proceed = !noSecondaryDataAvailableError();
                            }
                            case "Re-trace Progress" -> {
                                f = (getOrPromptForWorkspace() == null) ? null
                                        : RetraceCache.folderIn(plugin.getPrefs().getWorkspaceDir());
                                if (f != null && !f.isDirectory()) {
                                    guiUtils.centeredMsg("No re-trace progress has been saved yet.", "Nothing to Show");
                                    proceed = false;
                                }
                            }
                            case "Cache" -> f = SNTUtils.getCacheDir();
                            case "Fiji Scripts" -> f = installer.getScriptsDir();
                            default -> {
                            }
                        }
                        if (proceed && f != null) guiUtils.showDirectory(f);

                    });
                }
            }
        });
        return menu;
    }

    private void promptUserForWorkspaceChange() {
        File newDir = guiUtils.getFile(plugin.getPrefs().getWorkspaceDir(), "/");
        if (newDir == null) {
            updateWorkspaceIndicator();
            return; // User canceled
        }
        final String newDirName = newDir.getName().toLowerCase();
        if (!newDirName.endsWith("workspace") && !newDirName.contains("snt")) {
            newDir = new File(newDir, "SNT_workspace");
        }
        final File currentDir = plugin.getPrefs().getWorkspaceDir();
        if (currentDir != null && newDir.exists() && newDir.getAbsolutePath().equals(currentDir.getAbsolutePath())) {
            guiUtils.centeredMsg("Workspace directory unchanged.", "No Change");
            return;
        }
        if (!newDir.exists()) {
            if (!guiUtils.getConfirmation(
                    "Directory does not exist. Create it?<br>" + newDir.getAbsolutePath(),
                    "Create Directory?")) {
                updateWorkspaceIndicator();
                return;
            }
            if (!newDir.mkdirs()) {
                error("Could not create directory:<br>" + newDir.getAbsolutePath());
                updateWorkspaceIndicator();
                return;
            }
        }
        if (!newDir.canWrite()) {
            error("Directory is not writable:<br>" + newDir.getAbsolutePath());
            updateWorkspaceIndicator();
            return;
        }
        plugin.getPrefs().setWorkspaceDir(newDir);
        plugin.getPrefs().ensureWorkspaceExists();
        updateWorkspaceIndicator();
        guiUtils.centeredMsg("Workspace changed to:<br>" + newDir.getAbsolutePath() +
                        "<br>Backups and session data will now be saved here.",
                "Workspace Updated");
    }

    private JPanel renderingPanel() {

        showPathsSelected = new JCheckBox(InternalUtils.hotKeyLabel("1. Only selected paths (hide deselected) ", "1"),
                plugin.showOnlySelectedPaths);
        showPathsSelected.addItemListener(listener);
        CalloutManager.add(showPathsSelected, CalloutManager.AUTO,
                "Underlined, bold characters like this <u><b>1</b></u> highlight<br>the single-key shortcut of an action.",
                calloutGroup(), 7);

        showPathsSelectedRow = new JPanel(new BorderLayout(0, 0));
        final JPanel showPathsSelectedLeft = InternalUtils.rowWithCropBadge(showPathsSelected, plugin.isStreamMode());
        showPathsSelectedRow.add(showPathsSelectedLeft, BorderLayout.CENTER);
        showPathsSelectedRow.add(renderingOptionsButton(), BorderLayout.EAST);


        partsNearbyCSpinner = new CheckboxSpinner(new JCheckBox(InternalUtils.hotKeyLabel("2. Only nodes within ", "2")),
                GuiUtils.Fields.integerSpinner(DEFAULT_NEARBY_ZSLICES, 1, 80, 1, true));
        partsNearbyCSpinner.appendLabel("Z-slices");
        partsNearbyCSpinner.setToolTipText("See Options pane for display settings of out-of-plane nodes");
        if (plugin.isStreamMode())
            partsNearbyCSpinner.appendIcon(GLYPH.CROP, InternalUtils.getCropOnlyTooltip());
        partsNearbyCSpinner.getCheckBox().addItemListener(e -> plugin.justDisplayNearSlices(partsNearbyCSpinner.isSelected(),
                (int) partsNearbyCSpinner.getValue()));
        partsNearbyCSpinner.getSpinner().addChangeListener(e -> plugin.justDisplayNearSlices(true, (int) partsNearbyCSpinner.getValue()));

        final JPanel row3 = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        onlyActiveCTposition = new JCheckBox(InternalUtils.hotKeyLabel(
                "3. Only paths from active channel/frame ", "3"), plugin.showOnlyActiveCTposPaths);
        row3.add(onlyActiveCTposition);
        onlyActiveCTposition.addItemListener(listener);
        if (plugin.isStreamMode()) {
            activeCTposBadge = new JLabel();
            activeCTposBadge.setBorder(BorderFactory.createEmptyBorder(0, InternalUtils.MARGIN, 0, 0));
            row3.add(activeCTposBadge);
            updateActiveCTposBadge();
        }

        registerInCommandFinder(showPathsSelected, "Path Visibility Filter: 1. Only Selected Paths", "Main Tab");
        ScriptRecorder.setRecordingCall(showPathsSelected, "snt.getUI().setVisibilityFilter(\"selected\", {STATE})");
        registerInCommandFinder(partsNearbyCSpinner.getCheckBox(), "Path Visibility Filter: 2. Only Nodes in Nearby Z", "Main Tab");
        ScriptRecorder.setRecordingCall(partsNearbyCSpinner.getCheckBox(), "snt.getUI().setVisibilityFilter(\"z-slices\", {STATE})");
        registerInCommandFinder(onlyActiveCTposition, "Path Visibility Filter: 3. Only Active Channel/Frame", "Main Tab");
        ScriptRecorder.setRecordingCall(onlyActiveCTposition, "snt.getUI().setVisibilityFilter(\"channel/frame\", {STATE})");

        final JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.add(showPathsSelectedRow);
        panel.add(partsNearbyCSpinner);
        panel.add(row3);
        return panel;
    }

    private JButton renderingOptionsButton() {
        final JPopupMenu optionsMenu = new JPopupMenu();
        renderingFilterOptionsButton = GuiUtils.Buttons.OptionsButton(GLYPH.DISPLAY, 1f, optionsMenu);
        GuiUtils.addTooltip(renderingFilterOptionsButton, "More options for display filters");

        JMenuItem jmi = new JMenuItem("Deselect All", IconFactory.menuIcon(GLYPH.SQUARE));
        jmi.addActionListener(e -> {
            // setSelected() fires each control's own ItemListener, which updates plugin/prefs
            showPathsSelected.setSelected(false);
            onlyActiveCTposition.setSelected(false);
            partsNearbyCSpinner.setSelected(false);
            showStatus("Display filters unselected", true);
        });
        optionsMenu.add(jmi);
        jmi = new JMenuItem("Select All", IconFactory.menuIcon('\uf14a', false));
        jmi.addActionListener(e -> {
            // setSelected() fires each control's own ItemListener, which updates plugin/prefs
            showPathsSelected.setSelected(true);
            onlyActiveCTposition.setSelected(true);
            partsNearbyCSpinner.setSelected(true);
            showStatus("All display filters selected", true);
        });
        optionsMenu.add(jmi);
        optionsMenu.addSeparator();
        jmi = new JMenuItem("Adjust Out-of-Plane Opacity...", IconFactory.menuIcon(GLYPH.TOOL));
        jmi.setToolTipText(InternalUtils.hotKeyLabel(
                "Adjust display settings for out-of-plane<br>nodes (filter 2) in the Options tab", "2"));
        jmi.addActionListener(e -> {
            selectTab("Options");
            // Queued after selectTab()'s own invokeLater, so the tab is already showing by the time focus is requested
            SwingUtilities.invokeLater(() -> {
                if (transparencyOutOfBoundsSpinner.getEditor() instanceof JSpinner.DefaultEditor de) {
                    de.getTextField().requestFocusInWindow();
                    de.getTextField().selectAll();
                }
            });
        });
        optionsMenu.add(jmi);
        optionsMenu.addSeparator();
        jmi = new JMenuItem("Reset Defaults", IconFactory.menuIcon(GLYPH.UNDO));
        jmi.addActionListener(e -> {
            showPathsSelected.setSelected(false);
            onlyActiveCTposition.setSelected(true);
            partsNearbyCSpinner.setSelected(false);
            partsNearbyCSpinner.getSpinner().setValue(DEFAULT_NEARBY_ZSLICES);
            showStatus("Display filters reset", true);
        });
        optionsMenu.add(jmi);
        registerInCommandFinder(renderingFilterOptionsButton, null, "Main Tab", "Path Display Filters");
        return renderingFilterOptionsButton;
    }

    private JPanel colorOptionsPanel() {
        final ColorChooserButton colorChooser1 = new ColorChooserButton(SNTPrefs.selectedPathColor(), "Selected: ");
        colorChooser1.setName("Color for Selected Paths");
        colorChooser1.addColorChangedListener(newColor -> {
            if (SNTPrefs.deselectedPathColor().equals(newColor)) {
                guiError("Selected and deselected colors cannot be the same.");
                colorChooser1.setSelectedColor(SNTPrefs.selectedPathColor(), false); // revert only, no need to re-notify
            } else {
                plugin.setSelectedAndDeselectedColors(newColor, SNTPrefs.deselectedPathColor());
            }
        });
        registerInCommandFinder(colorChooser1, "Default color for selected paths", "Main Tab");
        final ColorChooserButton colorChooser2 = new ColorChooserButton(SNTPrefs.deselectedPathColor(), "Deselected: ");
        colorChooser2.setName("Color for Deselected Paths");
        colorChooser2.addColorChangedListener(newColor -> {
            if (SNTPrefs.selectedPathColor().equals(newColor)) {
                guiError("Selected and deselected colors cannot be the same.");
                colorChooser2.setSelectedColor(SNTPrefs.deselectedPathColor(), false); // revert only, no need to re-notify
            } else {
                plugin.setSelectedAndDeselectedColors(SNTPrefs.selectedPathColor(), newColor);
            }
        });
        registerInCommandFinder(colorChooser2, "Default color for deselected paths", "Main Tab");
        final JCheckBox jcheckbox = new JCheckBox("Enforce default colors over Path Manager tags", !plugin.getPrefs().getDisplayCustomPathColors());
        //jcheckbox.putClientProperty(FlatClientProperties.STYLE_CLASS, "small");
        GuiUtils.addTooltip(jcheckbox,
                "Whether default colors above should be used even when color tags have been applied in the Path Manager.<br><br>" +
                        "NB: This option does not affect color-coded paths, or paths with multi-color nodes");
        registerInCommandFinder(jcheckbox, "Toggle Enforce Default Colors", "Main Tab");
        jcheckbox.addActionListener(e -> {
            plugin.getPrefs().setDisplayCustomPathColors(!jcheckbox.isSelected());
            plugin.updateTracingViewers(true);
        });
        final JButton resetButton1 = resetButton("default selected color");
        resetButton1.addActionListener( e-> {
            colorChooser1.setSelectedColor(SNTPrefs.DEFAULT_SELECTED_COLOR, true);
            showStatus("Selected color reset", true);
        });
        final JButton resetButton2 = resetButton("default deselected color");
        resetButton2.addActionListener( e-> {
            colorChooser2.setSelectedColor(SNTPrefs.DEFAULT_DESELECTED_COLOR, true);
            showStatus("Deselected color reset", true);
        });


        // Assemble elements
        final JToolBar toolbar = new JToolBar();
        toolbar.setFloatable(false);
        toolbar.setBackground(null);
        toolbar.setBorder(null); // don't let the toolbar add its own inset
        toolbar.setMargin(null);
        final int gap = jcheckbox.getIconTextGap();
        for (final ColorChooserButton cb : new ColorChooserButton[]{colorChooser1, colorChooser2}) {
            final Insets m = cb.getMargin();
            cb.setMargin(new Insets(m.top, gap, m.bottom, m.right));
        }
        GuiUtils.Buttons.addToGroup(List.of(colorChooser1, resetButton1));
        toolbar.add(colorChooser1);
        toolbar.add(resetButton1);
        toolbar.add(Box.createHorizontalStrut(InternalUtils.MARGIN));
        toolbar.addSeparator();
        toolbar.add(Box.createHorizontalStrut(InternalUtils.MARGIN));
        toolbar.add(colorChooser2);
        toolbar.add(resetButton2);
        GuiUtils.Buttons.addToGroup(List.of(colorChooser2, resetButton2));

        final JPanel topPanel = new JPanel(new BorderLayout());
        topPanel.setBorder(null);
        topPanel.add(toolbar, BorderLayout.WEST);
        topPanel.add(resetPathColorsOptionsButton(colorChooser1, colorChooser2, jcheckbox), BorderLayout.EAST);

        final JPanel bottomPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        bottomPanel.setBorder(null);
        bottomPanel.add(jcheckbox);

        final JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.setBorder(null); // don't let the panel add its own inset
        panel.add(topPanel);
        panel.add(bottomPanel);
        return panel;
    }

    private JButton resetPathColorsOptionsButton(final ColorChooserButton selected, final ColorChooserButton deselected,
            final JCheckBox enforceDefaultColorsCheckbox) {
        final JPopupMenu optionsMenu = new JPopupMenu();
        pathColorsOptionsButton = GuiUtils.Buttons.OptionsButton(GLYPH.DROPLET, 1f, optionsMenu);
        GuiUtils.addTooltip(pathColorsOptionsButton, "More options for default path colors");
        JMenuItem jmi = new JMenuItem("Swap Selected/Deselected Colors", IconFactory.menuIcon(GLYPH.ARROWS_LR));
        jmi.addActionListener(e -> {
            final Color currentSelected = selected.getSelectedColor();
            final Color currentDeselected = deselected.getSelectedColor();
            // Bypass the ColorChooserButtons' own "colors cannot match" guard. Set both
            // colors in one call so only one BVV/BDV resync/repaint happens, not two racing
            // ones (see SNT#setSelectedAndDeselectedColors)
            selected.setSelectedColor(currentDeselected, false);
            deselected.setSelectedColor(currentSelected, false);
            plugin.setSelectedAndDeselectedColors(currentDeselected, currentSelected);
            showStatus("Selected/Deselected colors swapped", true);
        });
        optionsMenu.add(jmi);
        jmi = new JMenuItem("Use Colorblind-Safe Colors", IconFactory.menuIcon(GLYPH.EYE_LOW_VISION));
        jmi.setToolTipText("Applies an Okabe-Ito colorblind-safe yellow/sky-blue pair");
        jmi.addActionListener(e -> {
            selected.setSelectedColor(SNTPrefs.COLORBLIND_SAFE_SELECTED_COLOR, false);
            deselected.setSelectedColor(SNTPrefs.COLORBLIND_SAFE_DESELECTED_COLOR, false);
            plugin.setSelectedAndDeselectedColors(SNTPrefs.COLORBLIND_SAFE_SELECTED_COLOR,
                    SNTPrefs.COLORBLIND_SAFE_DESELECTED_COLOR);
            showStatus("Colorblind-safe path colors applied", true);
        });
        optionsMenu.add(jmi);
        optionsMenu.addSeparator();
        jmi = new JMenuItem("Discard All Path Manager Color Tags/Mappings...", IconFactory.menuIcon(GLYPH.BROOM));
        jmi.addActionListener(e -> {
            if (!noPathsError() && guiUtils.getConfirmation(
                    "Remove color mappings/tags from all paths?", "Reset Path Colors?")) {
                ColorMapper.unMap(pathAndFillManager.getPaths());
                plugin.updateAllViewers();
            }
        });
        optionsMenu.add(jmi);
        optionsMenu.addSeparator();
        jmi = new JMenuItem("Reset Defaults", IconFactory.menuIcon(GLYPH.UNDO));
        jmi.addActionListener(e -> {
            // Bypass the guard/listener on all three settings and drive plugin/prefs directly
            selected.setSelectedColor(SNTPrefs.DEFAULT_SELECTED_COLOR, false);
            deselected.setSelectedColor(SNTPrefs.DEFAULT_DESELECTED_COLOR, false);
            plugin.setSelectedAndDeselectedColors(SNTPrefs.DEFAULT_SELECTED_COLOR, SNTPrefs.DEFAULT_DESELECTED_COLOR);
            enforceDefaultColorsCheckbox.setSelected(SNTPrefs.DEFAULT_ENFORCE_DEFAULT_PATH_COLORS);
            plugin.getPrefs().setDisplayCustomPathColors(!SNTPrefs.DEFAULT_ENFORCE_DEFAULT_PATH_COLORS);
            showStatus("Color settings reset", true);
        });
        optionsMenu.add(jmi);
        registerInCommandFinder(pathColorsOptionsButton, null, "Main tab", "Default Path Colors");
        return pathColorsOptionsButton;
    }

    private JPanel snappingPanel() {

        tracingOptionsPanel = new JPanel(new FlowLayout(FlowLayout.LEADING, 0, 0));
        useSnapWindow = new JCheckBox(InternalUtils.hotKeyLabel("Enable Snapping within XY", "S"), plugin.snapCursor);
        registerInCommandFinder(useSnapWindow, "Toggle Cursor Snapping", "Main Tab");
        useSnapWindow.addItemListener(listener);
        tracingOptionsPanel.add(useSnapWindow);

        snapWindowXYsizeSpinner = GuiUtils.Fields.integerSpinner(plugin.cursorSnapWindowXY * 2,
                SNT.MIN_SNAP_CURSOR_WINDOW_XY, SNT.MAX_SNAP_CURSOR_WINDOW_XY * 2, 2, false);
        snapWindowXYsizeSpinner
                .addChangeListener(e -> plugin.cursorSnapWindowXY = (int) snapWindowXYsizeSpinner.getValue() / 2);
        tracingOptionsPanel.add(snapWindowXYsizeSpinner);

        final JLabel z_spinner_label = GuiUtils.leftAlignedLabel("  Z ", true);
        z_spinner_label.setBorder(new EmptyBorder(0, 2, 0, 0));
        tracingOptionsPanel.add(z_spinner_label);
        snapWindowZsizeSpinner = GuiUtils.Fields.integerSpinner(plugin.cursorSnapWindowZ * 2,
                SNT.MIN_SNAP_CURSOR_WINDOW_Z, SNT.MAX_SNAP_CURSOR_WINDOW_Z * 2, 2, false);
        snapWindowZsizeSpinner.setEnabled(isStackAvailable());
        snapWindowZsizeSpinner
                .addChangeListener(e -> plugin.cursorSnapWindowZ = (int) snapWindowZsizeSpinner.getValue() / 2);
        tracingOptionsPanel.add(snapWindowZsizeSpinner);
        GuiUtils.addTooltip(tracingOptionsPanel, "Whether the mouse pointer should snap to the brightest voxel "
                + "searched within the specified neighborhood (in pixels). When Z=0 snapping occurs in 2D.");
        // ensure same alignment of all other panels using defaultGbc
        final JPanel container = new JPanel(new GridBagLayout());
        container.add(tracingOptionsPanel, GuiUtils.defaultGbc());
        return container;
    }

    @SuppressWarnings("unchecked")
    private JPanel aStarPanel() {
        aStarCheckBox = new JCheckBox("Enable ", plugin.isAstarEnabled());
        registerInCommandFinder(aStarCheckBox, "Toggle Interactive Tracing", "Main Tab");
        aStarCheckBox.addActionListener(e -> {
            boolean enable = aStarCheckBox.isSelected();
            if (!enable && askUserConfirmation
                    && !guiUtils.getConfirmation(
                    "Disable computation of paths? All segmentation tasks will be disabled.",
                    "Enable Manual Tracing?")) {
                aStarCheckBox.setSelected(true);
                return;
            }
            if (enable && !plugin.accessToValidImageData()) {
                aStarCheckBox.setSelected(false);
                noValidImageDataError();
                enable = false;
            } else if (enable) {
                loadImagefromGUI(plugin.channel, plugin.frame);
            }
            plugin.enableAstar(enable);
        });

        searchAlgoChoice = new JComboBox<>();
        searchAlgoChoice.addItem("A* search");
        searchAlgoChoice.addItem("NBA* search");
        searchAlgoChoice.addItem("Fast marching");
        //TODO: ensure choice reflects the current state of plugin when assembling GUI
        searchAlgoChoice.addItemListener(new ItemListener() {

            Object previousSelection = null;

            @Override
            public void itemStateChanged(final ItemEvent e) {
                // This is called twice during a selection change, so handle each state accordingly
                if( e.getStateChange() == ItemEvent.DESELECTED ) {
                    previousSelection = e.getItem();

                } else if ( e.getStateChange() == ItemEvent.SELECTED ) {
                    final int idx = ((JComboBox<String>) e.getSource()).getSelectedIndex();
                    if (idx == 0) {
                        enableTracerThread();
                        setFastMarchSearchEnabled(false);
                    } else if (idx == 1) {
                        enableNBAStar();
                        setFastMarchSearchEnabled(false);
                    } else if (idx == 2 && !setFastMarchSearchEnabled(true)) {
                        searchAlgoChoice.setSelectedItem(previousSelection);
                    }
                    updateSettingsString();
                }
            }
        });

        final JPanel checkboxPanel = new JPanel(new FlowLayout(FlowLayout.LEADING, 0, 0));
        checkboxPanel.add(aStarCheckBox);
        checkboxPanel.add(searchAlgoChoice);
        algorithmChoiceLabel = InternalUtils.cropAwareLabel(plugin.isStreamMode(), " algorithm");
        checkboxPanel.add(algorithmChoiceLabel);

        final JPopupMenu optionsMenu = new JPopupMenu();
        aStarOptionsButton = GuiUtils.Buttons.OptionsButton(GLYPH.MATH, 1f, optionsMenu);
        GuiUtils.addTooltip(aStarOptionsButton, "Algorithm settings");
        GuiUtils.MenuItems.addSeparator(optionsMenu, "Data Structure:", "https://imagej.net/plugins/snt/manual#algorithm-settings");

        final ButtonGroup dataStructureButtonGroup = new ButtonGroup();

        final Map<String, SNT.SearchImageType> searchMap = new LinkedHashMap<>();
        searchMap.put("Map (Lightweight)|Slower but using less RAM", SNT.SearchImageType.MAP);
        searchMap.put("Array (Fast)|Faster but using more RAM", SNT.SearchImageType.ARRAY);
        searchMap.forEach((label, type) -> {
            final String[] labels = label.split("\\|");
            final JRadioButtonMenuItem rbmi = new JRadioButtonMenuItem(labels[0]);
            rbmi.setToolTipText(labels[1]);
            dataStructureButtonGroup.add(rbmi);
            optionsMenu.add(rbmi);
            rbmi.setSelected(plugin.searchImageType == type);
            rbmi.addActionListener(e -> {
                plugin.searchImageType = type;
                showStatus("Active data structure: " + labels[0], true);
                updateSettingsString();
            });
        });

        GuiUtils.MenuItems.addSeparator(optionsMenu, "Cost Function:", "https://imagej.net/plugins/snt/manual#algorithm-settings");
        final ButtonGroup costFunctionButtonGroup = new ButtonGroup();
        final Map<String, SNT.CostType> costMap = new  LinkedHashMap<>();
        costMap.put("Reciprocal of Intensity (Default)", SNT.CostType.RECIPROCAL);
        costMap.put("Difference of Intensity", SNT.CostType.DIFFERENCE);
        costMap.put("Difference of Intensity Squared", SNT.CostType.DIFFERENCE_SQUARED);
        costMap.put("Probability of Intensity", SNT.CostType.PROBABILITY);
        costMap.put("Probability of Intensity (Floored Cost)", SNT.CostType.PROBABILITY_FLOOR);
        costMap.forEach((lbl, type) -> {
            final JRadioButtonMenuItem rbmi = new JRadioButtonMenuItem(lbl);
            rbmi.setToolTipText(type.getDescription());
            costFunctionButtonGroup.add(rbmi);
            optionsMenu.add(rbmi);
            rbmi.setActionCommand(String.valueOf(type));
            rbmi.setSelected(plugin.getCostType() == type);
            rbmi.addActionListener(e -> {
                plugin.setCostType(type);
                updateSettingsString();
                showStatus("Cost function: " + lbl, true);
                SNTUtils.log("Cost function: Now using " + plugin.getCostType());
                if (type == SNT.CostType.PROBABILITY || type == SNT.CostType.PROBABILITY_FLOOR) {
                    plugin.setUseSubVolumeStats(true);
                }
            });
        });
        // Cost-function wizard launcher: compares all four CostTypes on a representative path and lets the ser pick
        // the best one visually (SigmaPalette-style)
        final JMenuItem tuneCost = new JMenuItem("Cost Function Selection Wizard...", IconFactory.menuIcon(GLYPH.WIZARD));
        tuneCost.setToolTipText("Compare cost-function variants on a probe segment to pick the most suitable one");
        tuneCost.putClientProperty("cmdFinder-keywords", "learn parameters, preview, algorithm");
        tuneCost.addActionListener(e -> {
            final CommandService cs = plugin.getContext().getService(CommandService.class);
            if (cs != null) cs.run(CostFunctionSelectionCmd.class, true);
        });
        optionsMenu.add(tuneCost);

        GuiUtils.MenuItems.addSeparator(optionsMenu, "Image Statistics:", "https://imagej.net/plugins/snt/manual#algorithm-settings");
        autoRbmi = new JRadioButtonMenuItem("Compute Real-Time", plugin.getUseSubVolumeStats());
        autoRbmi.setToolTipText("Default. Re-calculates local statistics as you trace new image sections");
        final JRadioButtonMenuItem onceRbmi = new JRadioButtonMenuItem("Compute Now For Whole Image", false);
        onceRbmi.setToolTipText("Saves bulk statistical data to memory to be re-used across the entire image");
        final JRadioButtonMenuItem manRbmi = new JRadioButtonMenuItem("Specify Manually...", !plugin.getUseSubVolumeStats());
        manRbmi.setToolTipText("Advanced. Allows for fine-tuning of the cost function used by A* searches");
        final ButtonGroup minMaxButtonGroup = new ButtonGroup();
        minMaxButtonGroup.add(autoRbmi);
        minMaxButtonGroup.add(onceRbmi);
        minMaxButtonGroup.add(manRbmi);
        optionsMenu.add(autoRbmi);
        optionsMenu.add(onceRbmi);
        optionsMenu.add(manRbmi);
        autoRbmi.addActionListener(e -> plugin.setUseSubVolumeStats(autoRbmi.isSelected()));
        onceRbmi.addActionListener(e -> {
            if (!plugin.accessToValidImageData()) {
                noValidImageDataError();
                return;
            }
            // Streamed sources (N5/Zarr/IMS) have no size ceiling the way an in-RAM image does: this iterates
            // every voxel once, which can take a long time (and hit disk/network hard) depending on dataset
            // size. Warn instead of hard-disabling: it can work fine for smaller streamed datasets
            if (plugin.isStreamMode() && !guiUtils.getConfirmation(
                    "This scans the entire streamed image once to compute statistics. Depending on "
                            + "dataset size and network/disk speed, this can take a long time. Continue?",
                    "Compute Statistics for Whole Image?")) {
                // Revert to whichever mode is actually still in effect
                if (plugin.getUseSubVolumeStats()) autoRbmi.setSelected(true);
                else manRbmi.setSelected(true);
                return;
            }
            SNTUtils.log("Computing statistics for whole image...");
            onceRbmi.setEnabled(false); // guard against re-entrant clicks while computing
            showStatus("Computing statistics...", false);
            new SwingWorker<Void, Void>() {
                @Override
                protected Void doInBackground() {
                    plugin.computeImgStats(plugin.getLoadedIterable(), plugin.getStats());
                    return null;
                }

                @Override
                protected void done() {
                    showStatus(null, false);
                    try {
                        get();
                        plugin.setUseSubVolumeStats(false);
                        onceRbmi.setText("Compute for Whole Image");
                        // stays disabled: statistics for the whole image have now been computed once
                    } catch (final Exception ex) {
                        SNTUtils.error("Failed to compute image statistics", ex);
                        guiError("Could not compute statistics: " + ex.getMessage());
                        onceRbmi.setSelected(false);
                        onceRbmi.setEnabled(true);
                        if (plugin.getUseSubVolumeStats()) autoRbmi.setSelected(true);
                        else manRbmi.setSelected(true);
                    }
                }
            }.execute();
        });
        manRbmi.addActionListener(e -> {
            final boolean successfullySet = setMinMaxFromUser();
            if (successfullySet) {
                plugin.setUseSubVolumeStats(false);
                onceRbmi.setText("Compute Now for Whole Image");
                onceRbmi.setEnabled(true);
            } else if (plugin.getUseSubVolumeStats()) {
                autoRbmi.setSelected(true);
            } else if (plugin.getStats().mean > 0 && plugin.getStats().stdDev > 0) {
                onceRbmi.setSelected(true);
            }
        });
        GuiUtils.MenuItems.addSeparator(optionsMenu, "Tracing Mode:", "https://imagej.net/plugins/snt/manual#algorithm-settings");
        final ButtonGroup tracingModeButtonGroup = new ButtonGroup();
        standardTracingRbmi = new JRadioButtonMenuItem("Standard", !plugin.rubberBandTracing);
        final JRadioButtonMenuItem rubberBandTracingRbmi = new JRadioButtonMenuItem("Live Preview", plugin.rubberBandTracing);
        GuiUtils.addTooltip(rubberBandTracingRbmi, "<html>Continuously previews the path to the cursor position as you move the mouse."
                + "(ala NeuronJ).<br>Click to confirm each segment. <b>Only recommended for 2D images.");
        tracingModeButtonGroup.add(standardTracingRbmi);
        tracingModeButtonGroup.add(rubberBandTracingRbmi);
        optionsMenu.add(standardTracingRbmi);
        optionsMenu.add(rubberBandTracingRbmi);
        if (plugin.isStreamMode()) IconFactory.assignIcon(rubberBandTracingRbmi, GLYPH.CROP);
        standardTracingRbmi.addActionListener(e -> {
            plugin.rubberBandTracing = false;
            if (confirmTemporarySegmentsCheckbox != null) {
                // Uncheck (but keep enabled): confirmTemporarySegments is incompatible with standard mode.
                // setSelected(false) fires the ItemListener, which updates confirmTemporarySegments
                // and disables the sub-options panel automatically.
                confirmTemporarySegmentsCheckbox.setSelected(false);
            }
            updateSettingsString();
            showStatus("Tracing mode: Standard", true);
        });
        rubberBandTracingRbmi.addActionListener(e -> {
            if (plugin.isStreamMode()) {
                error("Live Preview (Rubber Band) tracing is not available for streamed data.");
                standardTracingRbmi.setSelected(true);
                return;
            }
            if (!plugin.is2D() && !guiUtils.getConfirmation("Live Preview (Rubber Band) tracing is optimized for 2D images. "
                    + "It may be too slow with 3D images. Enable it nevertheless?", "3D Image Detected")) {
                // Revert ButtonGroup selection: the radio was already selected by Swing before the listener ran
                standardTracingRbmi.setSelected(true);
                return;
            }
            plugin.rubberBandTracing = true;
            // Rubber band confirms on click: disable segment confirmation, but keep checkbox enabled
            if (confirmTemporarySegmentsCheckbox != null) {
                confirmTemporarySegmentsCheckbox.setSelected(false); // fires ItemListener, sets confirmTemporarySegments=false
            }
            updateSettingsString();
            showStatus("Tracing mode: Live Preview (Rubber Band)", true);
        });
        optionsMenu.addSeparator();
        optionsMenu.add(GuiUtils.MenuItems.openHelpURL("Help on Algorithm Settings",
                "https://imagej.net/plugins/snt/manual#algorithm-settings"));
        aStarPanel = new JPanel(new BorderLayout());
        aStarPanel.add(checkboxPanel, BorderLayout.CENTER);
        aStarPanel.add(aStarOptionsButton, BorderLayout.EAST);
        registerInCommandFinder(aStarOptionsButton, null, "Main tab", "Interactive Tracing", "Algorithm Settings");
        return aStarPanel;
    }

    private void enableTracerThread() {
        plugin.setSearchType(SNT.SearchType.ASTAR);
    }

    private void enableNBAStar() {
        plugin.setSearchType(SNT.SearchType.NBASTAR);
    }

    private JPanel hideWindowsPanel() {
        showOrHidePathList = new JToggleButton("Show Path Manager");
        showOrHidePathList.addActionListener(listener);
        registerInCommandFinder(showOrHidePathList, "Show/Hide Path Manager", "Main Tab");
        // Icon reflects the action, matching the button text: eye while offering to "Show", eye-slash once selected/offering to "Hide"
        IconFactory.assignIcon(showOrHidePathList, GLYPH.EYE, GLYPH.EYE_SLASH, IconFactory.secondaryColor(),
                IconFactory.secondaryColor(), .8f); // Tweak: make icon a tad discrete
        showOrHideFillList = new JToggleButton();
        showOrHideFillList.addActionListener(listener);
        registerInCommandFinder(showOrHideFillList, "Show/Hide Fill Manager", "Main Tab");
        IconFactory.assignIcon(showOrHideFillList, GLYPH.EYE, GLYPH.EYE_SLASH, IconFactory.secondaryColor(),
                IconFactory.secondaryColor(), .8f);
        // GridLayout forces both buttons to always  occupy exactly 50% of the panel width regardless of text length
        final JPanel hideWindowsPanel = new JPanel(new GridLayout(1, 2));
        hideWindowsPanel.add(showOrHidePathList);
        hideWindowsPanel.add(showOrHideFillList);
        return hideWindowsPanel;
    }

    // Defaults for status bar icons: 1f scaling; IconFactory.secondaryColor() throughout
    private JPanel statusBar() {
        final JToolBar toolbar = new JToolBar();

        // onboard tour buttons (start/advance, and pause/resume while the tour is running)
        final JComponent[] tourControls = GuiUtils.Buttons.calloutTourControls(calloutGroup(),
                "SNT's interface", () -> showCallouts(true));
        final JButton calloutTour = (JButton) tourControls[0];
        final JToggleButton resumePauseTour = (JToggleButton) tourControls[1];

        // Hints button (left-aligned)
        final JButton hintsIndicator = new JButton(IconFactory.buttonIcon(GLYPH.BULB_2, IconFactory.secondaryColor(), 1f));
        final int[] hintIndex = {0};
        // Lod Tips common to both modes. Mode-specific tips (traditional ImagePlus vs stream mode) are added on top
        final String mCropReplacement = (plugin.isStreamMode()) ? "Materialized crop — " : "";
        final String ctrlKeyReplacement = GuiUtils.ctrlKey();
        final List<String> hints = CalloutManager.loadTips(SNTUI.class,
                plugin.isStreamMode() ? List.of("gui/hints-common.txt", "gui/hints-stream.txt")
                        : List.of("gui/hints-common.txt", "gui/hints-standard.txt"),
                line -> line.replace("ctrlKey()", ctrlKeyReplacement).replace("mCrop()", mCropReplacement));
        hintsIndicator.setToolTipText("Click for a useful hint");
        hintsIndicator.addActionListener(e -> {
            CalloutManager.showTip(hintsIndicator, hints.get(hintIndex[0]), CalloutManager.AUTO, 10000);
            hintIndex[0] = (hintIndex[0] + 1) % hints.size();
        });

        final JButton kbdSheet = GuiUtils.Buttons.keyboardCheatSheetButton(IconFactory.secondaryColor(), 1f);

        // first section of the toolbar
        toolbar.add(calloutTour);
        toolbar.add(resumePauseTour);
        toolbar.addSeparator();
        toolbar.add(hintsIndicator);
        toolbar.addSeparator();
        toolbar.add(kbdSheet);
        toolbar.addSeparator();

        // Workspace indicator
        toolbar.add(Box.createHorizontalGlue());
        toolbar.addSeparator();
        workspaceIndicator = new JButton();
        workspaceIndicator.addActionListener(e -> {
            if (getPrefs().workspaceIsValid())
                guiUtils.showDirectory(getPrefs().getWorkspaceDir());
            else
                getOrPromptForWorkspace();
        });
        updateWorkspaceIndicator();
        toolbar.add(workspaceIndicator);
        toolbar.addSeparator();

        // Notification center: badged whenever GuiUtils has queued a system notice
        final JButton notification = GuiUtils.Buttons.notificationCenterButton(IconFactory.secondaryColor(), 1f);
        toolbar.add(notification);
        toolbar.addSeparator();

        // Quick Toggles dropdown
        final JButton quickToggles = GuiUtils.Buttons.OptionsButton(GLYPH.BOLT, IconFactory.selectedColor(),
                1f, quickTogglesMenu(), true);
        quickToggles.setToolTipText("Quick Toggles for common actions");
        toolbar.add(quickToggles);

        // Status text (full width, below toolbar)
        statusBarText = new JLabel("Ready to trace...");
        statusBarText.setBorder(new EmptyBorder(0, InternalUtils.MARGIN, 0, 0));
        refreshStatus();
        statusBarText.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(final MouseEvent e) {
                if (e.getClickCount() == 2) {
                    refreshStatus();
                    updateWorkspaceIndicator();
                    if (recorder != null) recorder.recordCmd("snt.getUI().showStatus(\"\", true)");
                }
            }
        });

        // Add callouts of the most important buttons. MAX_VALUE ensures calloutTour will always be the last callout
        CalloutManager.add(notification, CalloutManager.AUTO,
                "Notifications (warnings, suggestions, or<br>non-urgent errors) are displayed here.", calloutGroup(), 9);
        CalloutManager.add(workspaceIndicator, CalloutManager.AUTO,
                "This is the active workspace directory indicator.<br>Click to change it.", calloutGroup(), 10);
        CalloutManager.add(calloutTour, CalloutManager.AUTO,
                "Tour complete! Click this button any time to replay it.", calloutGroup(), Integer.MAX_VALUE);

        // Register components in the palette
        calloutTour.setActionCommand("Onboarding Tour");
        calloutTour.putClientProperty("cmdFinder-keywords", "hints,tips,walkthrough,tutorial,start");
        registerInCommandFinder(calloutTour, null, "Status Bar");
        hintsIndicator.setActionCommand("Productivity Hints");
        registerInCommandFinder(hintsIndicator, null, "Status Bar");
        kbdSheet.setActionCommand("Keyboard Shortcuts Cheatsheet");
        registerInCommandFinder(kbdSheet, null, "Status Bar");
        notification.setActionCommand("Notifications");
        notification.putClientProperty("cmdFinder-keywords", "alerts");
        registerInCommandFinder(notification, null, "Status Bar");
        workspaceIndicator.setActionCommand("Workspace Indicator");
        registerInCommandFinder(workspaceIndicator, null, "Status Bar");
        quickToggles.setActionCommand("Quick Toggles");
        registerInCommandFinder(quickToggles, null, "Status Bar");

        final JPanel panel = new JPanel(new BorderLayout());
        panel.add(toolbar, BorderLayout.NORTH);
        panel.add(statusBarText, BorderLayout.SOUTH);
        return panel;
    }

    private JPopupMenu quickTogglesMenu() {
        final JPopupMenu menu = new JPopupMenu();

        // Display Filters
        GuiUtils.MenuItems.addSeparator(menu, "Path Display Filters:", "https://imagej.net/plugins/snt/manual#path-display-filters");
        final JCheckBoxMenuItem selPaths = GuiUtils.MenuItems.checkboxMenuItem("Only Selected Paths",
                showPathsSelected.isSelected(),
                e -> showPathsSelected.setSelected(((JCheckBoxMenuItem) e.getSource()).isSelected()),
                KeyStroke.getKeyStroke('1'));
        selPaths.setEnabled(showPathsSelected.isEnabled());
        InternalUtils.applyCropOnlyHint(plugin.isStreamMode(), selPaths);
        menu.add(selPaths);
        final JCheckBoxMenuItem nearbyZ = GuiUtils.MenuItems.checkboxMenuItem("Only Nearby Z-slices",
                partsNearbyCSpinner.isSelected(),
                e -> partsNearbyCSpinner.getCheckBox().setSelected(((JCheckBoxMenuItem) e.getSource()).isSelected()),
                KeyStroke.getKeyStroke('2'));
        nearbyZ.setEnabled(partsNearbyCSpinner.isEnabled());
        InternalUtils.applyCropOnlyHint(plugin.isStreamMode(), nearbyZ);
        menu.add(nearbyZ);
        final JCheckBoxMenuItem activeCT = GuiUtils.MenuItems.checkboxMenuItem("Only Active Channel/Frame",
                onlyActiveCTposition.isSelected(),
                e -> onlyActiveCTposition.setSelected(((JCheckBoxMenuItem) e.getSource()).isSelected()),
                KeyStroke.getKeyStroke('3'));
        activeCT.setEnabled(onlyActiveCTposition.isEnabled());
        if (plugin.isStreamMode()) {
            final ActiveCTposHint hint = activeCTposHint();
            activeCT.setIcon(hint.icon());
            activeCT.setDisabledIcon(hint.disabledIcon());
            activeCT.setToolTipText(hint.tooltip());
        }
        menu.add(activeCT);

        // Rendering
        GuiUtils.MenuItems.addSeparator(menu, "Rendering:", "https://imagej.net/plugins/snt/manual#-path-rendering");
        final JCheckBoxMenuItem diameters = GuiUtils.MenuItems.checkboxMenuItem("Draw Diameters",
                diametersCheckBox.isSelected(),
                e -> diametersCheckBox.setSelected(((JCheckBoxMenuItem) e.getSource()).isSelected()),
                null);
        diameters.setEnabled(diametersCheckBox.isEnabled());
        IconFactory.assignDoubleIcon(diameters, GLYPH.CIRCLE, GLYPH.DOTCIRCLE, plugin.isStreamMode() ? GLYPH.CROP : null);
        if (plugin.isStreamMode()) diameters.setToolTipText(InternalUtils.getCropOnlyTooltip());
        menu.add(diameters);

        GuiUtils.MenuItems.addSeparator(menu, "Tracing:", "https://imagej.net/plugins/snt/manual#-cursor-auto-snapping");
        final JCheckBoxMenuItem snap = GuiUtils.MenuItems.checkboxMenuItem("Cursor Auto-snapping",
                useSnapWindow.isSelected(),
                e -> {
                    if (useSnapWindow.isEnabled()) {
                        useSnapWindow.setSelected(((JCheckBoxMenuItem) e.getSource()).isSelected());
                    } else {
                        guiError(String.format("%s is currently disabled.", useSnapWindow.getText()));
                    }
                    ((JCheckBoxMenuItem) e.getSource()).setSelected(useSnapWindow.isSelected()); // re-sync, e.g., no valid image exists
                },
                KeyStroke.getKeyStroke('S'));
        snap.setEnabled(useSnapWindow.isEnabled());
        InternalUtils.applyStreamModeCompositeIcon(plugin.isStreamMode(), snap, GLYPH.POINTER);
        menu.add(snap);
        final JCheckBoxMenuItem secLayer = GuiUtils.MenuItems.checkboxMenuItem("Secondary Layer",
                secLayerActivateCheckbox.isSelected(),
                e -> {
                    if (secLayerActivateCheckbox.isEnabled()) {
                        secLayerActivateCheckbox.doClick();
                    } else {
                        guiError(String.format("%s is currently disabled.", secLayerActivateCheckbox.getText()));
                        ((JCheckBoxMenuItem) e.getSource()).setSelected(false); // re-sync
                    }
                },
                KeyStroke.getKeyStroke('L'));
        secLayer.setEnabled(secLayerActivateCheckbox.isEnabled());
        IconFactory.assignIcon(secLayer, GLYPH.LAYERS);
        menu.add(secLayer);
        final JCheckBoxMenuItem pauseTracing = GuiUtils.MenuItems.checkboxMenuItem("Pause Tracing",
                plugin.tracingHalted,
                e -> {
                    final boolean requested = ((JCheckBoxMenuItem) e.getSource()).isSelected();
                    if (!plugin.isStreamMode() && !accessToTracingCanvas()) {
                        noValidImageDataError();
                    } else {
                        plugin.pauseTracing(((JCheckBoxMenuItem) e.getSource()).isSelected(), true);
                    }
                    // tracingHalted, not currentState: TRACING_PAUSED is redirected to STREAMING
                    final boolean halted = plugin.tracingHalted;
                    ((JCheckBoxMenuItem) e.getSource()).setSelected(halted); // re-sync
                    if (halted == requested) // skip if the change was refused
                        showBigViewersBanner(halted ? "Tracing paused. Resume it from Quick Toggles or contextual menu"
                                : "Tracing resumed");
                },
                KeyStroke.getKeyStroke("shift P"));
        // Not materialized-crop-dependent (see the popupMenuWillBecomeVisible listener below for why),
        // so - unlike the items above it - this does NOT use applyStreamModeCompositeIcon's "materialized
        // crop only" badge/tooltip: that claim would now be wrong.
        IconFactory.assignDoubleIcon(pauseTracing, GLYPH.PAUSE2, GLYPH.PLAY, null);
        pauseTracing.setToolTipText("Pauses tracing-by-click, including in a live Bvv/Bdv scene");
        menu.add(pauseTracing);
        menu.addSeparator();
        final JCheckBoxMenuItem stopSNT = GuiUtils.MenuItems.checkboxMenuItem("Pause SNT",
                currentState == SNT_PAUSED,
                e -> {
                    final boolean requested = ((JCheckBoxMenuItem) e.getSource()).isSelected();
                    plugin.pause(requested, true);
                    // currentState, not getTracingCanvas().isEventsDisabled(): the canvas is null without
                    // a materialized crop (pure streaming), which would NPE here; currentState is set by
                    // the same plugin.pause() call above and (unlike TRACING_PAUSED/READY) SNT_PAUSED is
                    // never redirected to STREAMING by SNTUI#changeState, so it is a reliable, canvas-
                    // independent read of the state that call just produced.
                    final boolean paused = currentState == SNT_PAUSED;
                    ((JCheckBoxMenuItem) e.getSource()).setSelected(paused); // re-sync
                    if (paused == requested) // skip if the change was refused
                        showBigViewersBanner(paused ? "SNT paused. Resume it from Quick Toggles or contextual menu"
                                : "SNT resumed");
                },
                null);
        // Not materialized-crop-dependent (see the popupMenuWillBecomeVisible listener below for why),
        // so - unlike the items above it - this does NOT use applyStreamModeCompositeIcon's "materialized
        // crop only" badge/tooltip: that claim would now be wrong.
        IconFactory.assignDoubleIcon(stopSNT, GLYPH.STOP, GLYPH.PLAY, null);
        stopSNT.setToolTipText("Pauses SNT entirely, including a live Bvv/Bdv scene");
        menu.add(stopSNT);

        menu.addPopupMenuListener(new PopupMenuListener() {
            @Override
            public void popupMenuWillBecomeVisible(final PopupMenuEvent e) {
                selPaths.setSelected(showPathsSelected.isSelected());
                selPaths.setEnabled(showPathsSelected.isEnabled() && currentState != SNT_PAUSED);
                nearbyZ.setSelected(partsNearbyCSpinner.isSelected());
                nearbyZ.setEnabled(partsNearbyCSpinner.isEnabled() && currentState != SNT_PAUSED);
                activeCT.setSelected(onlyActiveCTposition.isSelected());
                activeCT.setEnabled(onlyActiveCTposition.isEnabled() && currentState != SNT_PAUSED);
                if (plugin.isStreamMode()) {
                    // Re-derived on every open: materialization may have changed since construction
                    final ActiveCTposHint hint = activeCTposHint();
                    activeCT.setIcon(hint.icon());
                    activeCT.setDisabledIcon(hint.disabledIcon());
                    activeCT.setToolTipText(hint.tooltip());
                }
                diameters.setSelected(diametersCheckBox.isSelected());
                diameters.setEnabled(diametersCheckBox.isEnabled() && currentState != SNT_PAUSED);
                snap.setSelected(useSnapWindow.isSelected());
                snap.setEnabled(useSnapWindow.isEnabled() && currentState != SNT_PAUSED);
                if (plugin.isStreamMode()) {
                    // Re-derived on every open: materialization may have changed since construction
                    InternalUtils.applyStreamModeCompositeIcon(true, snap, GLYPH.POINTER);
                }
                secLayer.setSelected(secLayerActivateCheckbox.isSelected());
                secLayer.setEnabled(secLayerActivateCheckbox.isEnabled() && currentState != SNT_PAUSED);

                // Pause Tracing/Pause SNT are NOT materialized-crop-dependent, unlike every other item
                // above: SNT#uiReadyForModeChange() already treats STREAMING (pure live Bvv/Bdv browsing,
                // no crop) as ready, and SNT#pause()/pauseTracing()'s own AllPanes calls null-guard when
                // there is no classic canvas at all - so both are perfectly safe to invoke, and now (see
                // AbstractTracer#setLockedByPause) both give real feedback in Bvv/Bdv too, without a crop.
                // Gating them behind materialization here (as a former "traditionalMode" check did) was
                // stricter than either the backend or the comment above ever required.
                pauseTracing.setSelected(plugin.tracingHalted);
                pauseTracing.setEnabled(currentState != SNT_PAUSED);
                stopSNT.setEnabled(true);
                // currentState, not getTracingCanvas().isEventsDisabled(): SNT_PAUSED (unlike TRACING_PAUSED/
                // READY) is never redirected to STREAMING by SNTUI#changeState, so it stays a reliable,
                // canvas-independent test - mirroring pauseTracing.setSelected()'s use of tracingHalted above.
                stopSNT.setSelected(currentState == SNT_PAUSED);
            }

            @Override
            public void popupMenuWillBecomeInvisible(PopupMenuEvent e) {
            } // do nothing

            @Override
            public void popupMenuCanceled(PopupMenuEvent e) {
            } // do nothing

        });
        return menu;
    }

    private void updateWorkspaceIndicator() {
        if (plugin.getPrefs().workspaceIsValid()) {
            workspaceIndicator.setIcon(IconFactory.buttonIcon(GLYPH.HOUSE_LAPTOP, IconFactory.secondaryColor(), 1f));
            workspaceIndicator.setToolTipText("Current workspace:\n" + plugin.getPrefs().getWorkspaceDir().getAbsolutePath() + "\nClick to change");
        } else {
            GuiUtils.Notices.queueNotice("<HTML><b>Workspace directory invalid or unset.</b><br>" +
                    "Click here to configure a new path.", null, this::getOrPromptForWorkspace, GuiUtils.Notices.PendingNotice.WARN);
            workspaceIndicator.setIcon(IconFactory.buttonIcon(GLYPH.HOUSE_LAPTOP, IconFactory.disabledColor(), 1f));
            workspaceIndicator.setToolTipText("Workspace unavailable.\nClick to configure");
        }
    }

    boolean setFastMarchSearchEnabled(final boolean enable) {
        if (enable && isFastMarchSearchAvailable()) {
            plugin.tubularGeodesicsTracingEnabled = true;
            searchAlgoChoice.setSelectedIndex(2);
            return true;
        } else {
            plugin.tubularGeodesicsTracingEnabled = false;
            if (plugin.tubularGeodesicsThread != null) {
                plugin.tubularGeodesicsThread.requestStop();
                plugin.tubularGeodesicsThread = null;
            }
            return false;
        }
    }

    private boolean isFastMarchSearchAvailable() {
        final boolean tgInstalled = Integration.TUBULAR_GEODESICS.isAvailable();
        final boolean tgAvailable = plugin.tubularGeodesicsTracingEnabled;
        if (!tgAvailable || !tgInstalled) {
            final StringBuilder msg = new StringBuilder(
                    "Fast marching requires the <i>TubularGeodesics</i> plugin to be installed ")
                    .append("and an <i>oof.tif</i> secondary image to be loaded. Currently, ");
            if (!tgInstalled && !tgAvailable) {
                msg.append("neither conditions are fulfilled.");
            } else if (!tgInstalled) {
                msg.append("the plugin is not installed.");
            } else {
                msg.append("the secondary image does not seem to be valid.");
            }
            guiError(msg.toString(), "Error", "https://imagej.net/plugins/snt/extending#tubular-geodesics");
        }
        return tgInstalled && tgAvailable;
    }

    private void refreshStatus() {
        showStatus(null, false);
    }

    /**
     * Updates the status bar.
     *
     * @param msg       the text to displayed. Set it to null (or empty String) to
     *                  reset the status bar.
     * @param temporary if true and {@code msg} is valid, text is displayed
     *                  transiently for a couple of seconds
     */
    public void showStatus(final String msg, final boolean temporary) {
        SwingUtilities.invokeLater(() -> {
            if (plugin == null)
                return;

            final boolean validMsg = !(msg == null || msg.isEmpty());
            if (validMsg && !temporary) {
                statusBarText.setText(msg);
                return;
            }

            final String defaultText;
            if (plugin.isStreamMode()) {
                defaultText = "In-core image not available...";
            } else if (!accessToValidImagePlus()) {
                defaultText = "Image data unavailable...";
            } else {
                defaultText = "Tracing "
                        + StringUtils.abbreviate(plugin.getImagePlus().getShortTitle(), 25) + ", C="
                        + plugin.channel + ", T=" + plugin.frame;
            }

            if (!validMsg) {
                statusBarText.setText(defaultText);
                return;
            }

            final Timer timer = new Timer(3000, e -> statusBarText.setText(defaultText));
            timer.setRepeats(false);
            timer.start();
            statusBarText.setText(msg);
        });
    }

    public void setLookAndFeel(final String lookAndFeelName) {
        final ArrayList<Component> components = new ArrayList<>();
        components.add(SNTUI.this);
        components.add(getPathManager());
        components.add(getFillManager());
        if (plugin.getXYCanvas() != null)
            plugin.getXYCanvas().setLookAndFeel(lookAndFeelName);
        if (plugin.getXZCanvas() != null)
            plugin.getXZCanvas().setLookAndFeel(lookAndFeelName);
        if (plugin.getZYCanvas() != null)
            plugin.getZYCanvas().setLookAndFeel(lookAndFeelName);
        final Viewer3D recViewer = getReconstructionViewer(false);
        if (recViewer != null)
            recViewer.setLookAndFeel(lookAndFeelName);
        GuiUtils.LAF.setLookAndFeel(lookAndFeelName, false, components.toArray(new Component[0]));
    }

    /**
     * Returns the workspace directory, prompting user to create it if it doesn't exist.
     * @return workspace directory, or null if user declined creation
     */
    public File getOrPromptForWorkspace() {
        final File f = plugin.getPrefs().getWorkspaceDir();
        if (f != null && f.exists() && f.canWrite()) {
            return f; // Workspace is valid, nothing to do
        }
        final File defaultDir = new File(System.getProperty("user.home"), "SNT_workspace");
        final String CHOICE_0 = "Create directory at default location (home folder)";
        final String CHOICE_1 = "Choose new location...";
        final String CHOICE_2 = "Continue without";
        final String[] options = {CHOICE_0, CHOICE_1, CHOICE_2};
        String msg = "Backup and session features require a workspace, but ";
        if (f == null || f.toPath().toAbsolutePath().normalize().equals(
                defaultDir.toPath().toAbsolutePath().normalize()))
            msg += "no workspace directory is configured";
        else
            msg += "the workspace directory is no longer available at <i>" + f.getAbsolutePath() +"</i>";
        msg += ". What would you like to do?";
        // Show dialog
        final Object[] result = guiUtils.getChoiceWithOptionAndInfo(
                "Workspace Not Available",
                msg,
                options, CHOICE_0,
                null, // no "info text"
                "Do not remind me again", true); // Default checkbox to true

        if (result == null) {
            GuiUtils.Notices.queueNotice("<HTML><b>Workspace directory invalid or unset.</b><br>" +
                    "Click here to configure a new path.", null, this::getOrPromptForWorkspace, GuiUtils.Notices.PendingNotice.WARN);
            return null; // Dialog closed/canceled
        }
        final String choice = (String) result[0];
        final boolean doNotRemind = (boolean) result[1];
        switch (choice) {
            case CHOICE_0 -> {
                plugin.getPrefs().setWorkspaceDir(null);
                if (plugin.getPrefs().ensureWorkspaceExists()) {
                    final String s1 = defaultDir.getAbsolutePath();
                    final int max = 28;
                    final String s2 = s1.length() <= max ? s1 : "..." + s1.substring(s1.length() - max + 3);
                    showStatus("Workspace created: " + s2, true);
                } else {
                    guiError("Could not create default workspace at:<br>" + defaultDir.getAbsolutePath());
                }
                updateWorkspaceIndicator();
            }
            case CHOICE_1 -> promptUserForWorkspaceChange();
            default -> {
                if (doNotRemind)
                    plugin.getPrefs().set("snt.workspace.skipReminder", true);
            }
        }
        return plugin.getPrefs().getWorkspaceDir();
    }

    protected void displayOnStarting() {
        if (plugin.getPrefs().isSomaDisplayTriangle())
            PathNodeCanvas.setSomaRenderMode(PathNodeCanvas.SOMA_RENDER_TRIANGLE);
        syncBookmarksTabContent();
        SwingUtilities.invokeLater(() -> {
            if (plugin.getPrefs().isSaveWinLocations())
                arrangeDialogs();
            arrangeCanvases(false);
            resetState();
            updateSettingsString();
            pathAndFillManager.resetListeners(null, true); // update Path lists
            setPathListVisible(true, false);
            setFillListVisible(false);
            pack();
            pmUI.setSize(getSize()); // set the Path Manager to similar dimensions
            setVisible(true);
            // Skipped in stream/big-data mode: BigDataLoaderCmd (the only caller that starts SNT this way) has more
            // loading left to do after SNTUI becomes visible (e.g. fetching a  remote BVV volume) and closes the
            // splash screen itself, in its own finally block, once hat is actually done.
            if (!plugin.isStreamMode()) SNTUtils.setIsLoading(false, false);
            if (plugin.getImagePlus()!=null) plugin.getImagePlus().getWindow().toFront();
            InternalUtils.ijmLogMessage();
            notifyBinaryAutoTracingAvailableAsAppropriate();
            GuiUtils.notifyIfNewVersion(0);
            GuiUtils.notifyIfOldVersion(5000); // check after 5s to avoid slowing startup
            if (SNTPrefs.firstRun()) {
                GuiUtils.Notices.queueNotice("<HTML><b>You seem to be running SNT for the first time.</b><br>" +
                        "Would you like to run the Onboarding tour now?", null, () -> showCallouts(true));
            }
            getPrefs().set("def-gui-width", ""+getWidth());
            getPrefs().set("def-gui-height", ""+getHeight());
            // check for workspace validity only if user previously wants to be reminded
            if (plugin.getPrefs().getBoolean("snt.workspace.skipReminder", false)) {
                getOrPromptForWorkspace();
            }

        });
    }

    private void notifyBinaryAutoTracingAvailableAsAppropriate() {
        if (plugin.getPrefs().getTemp("autotracing-prompt-armed", true)) {
            if (accessToValidImagePlus() && plugin.getImagePlus().isVisible() && ImpUtils.isBinary(plugin.getImagePlus())) {
                final String impTitle = plugin.getImagePlus().getTitle();
                GuiUtils.Notices.queueNotice(
                        String.format("<HTML><b>%s is eligible for fully automated reconstruction.</b><br>"
                                + "Click here to attempt it now.", GuiUtils.Text.escapeHtml(impTitle)),
                        null, () -> {
                            if (!accessToValidImagePlus() || !ImpUtils.isBinary(plugin.getImagePlus()))
                                guiError(String.format("%s no longer available.", impTitle));
                            else
                                runAutotracingOnImage(BinaryTracerCmd.class);
                        });
            }
        }
        // Re-arm unconditionally: the four setTemp(..., false) call sites (SNTUI's reopen-cached-data and load-demo
        // paths, BinaryTracerCmd, SNTService#initialize) each suppress only the ONE upcoming call to this method
        plugin.getPrefs().setTemp("autotracing-prompt-armed", true);
    }

    private void runAutotracingOnImage(final Class<? extends CommonDynamicCmd> clazz) {
        if (!plugin.accessToValidImageData()) {
            SwingUtilities.invokeLater( (clazz == GWDTTracerCmd.class || clazz == GWDTMultiSomaCmd.class || clazz == SomaDetectorCmd.class)
                ? this::noValidImageDataErrorExtended : this::noValidImageDataError);
            return;
        }
        // Singleton: if dialog is already open, bring it to front
        if (clazz == GWDTTracerCmd.class && GWDTTracerCmd.isOpen()) return;
        if (clazz == GWDTMultiSomaCmd.class && GWDTMultiSomaCmd.isOpen()) return;
        (new DynamicCmdRunner(clazz, new HashMap<>())).run();
    }

    private JButton resetButton(final String description) {
        return GuiUtils.Buttons.undo("Reset " + description);
    }

    /* returns true if min/max successfully set by user */
    private boolean setMinMaxFromUser() {
        final String choice = getPrimarySecondaryImgChoice("Adjust range for which image?");
        if (choice == null) return false;

        final boolean useSecondary = "Secondary".equalsIgnoreCase(choice);
        final float[] defaultValues = new float[2];
        defaultValues[0] = useSecondary ? (float)plugin.getStatsSecondary().min : (float)plugin.getStats().min;
        defaultValues[1] = useSecondary ? (float)plugin.getStatsSecondary().max : (float)plugin.getStats().max;
        String promptMsg = "Enter the min-max range for the A* search";
        if (useSecondary)
            promptMsg += " for secondary image";
        promptMsg +=  ". Values less than or equal to <i>Min</i> maximize the A* cost function. "
                + "Values greater than or equal to <i>Max</i> minimize the A* cost function. "//
                + "The current min-max range is " + defaultValues[0] + "-" + defaultValues[1];
        final float[] minMax = guiUtils.getRange(promptMsg, "Setting Min-Max Range",
                defaultValues);
        if (minMax == null) {
            return false; // user pressed cancel
        }
        if (Double.isNaN(minMax[0]) || Double.isNaN(minMax[1])) {
            guiError("Invalid range. Please specify two valid numbers separated by a single hyphen.");
            return false;
        }
        if (useSecondary) {
            plugin.getStatsSecondary().min = minMax[0];
            plugin.getStatsSecondary().max = minMax[1];
        } else {
            plugin.getStats().min = minMax[0];
            plugin.getStats().max = minMax[1];
        }
        updateSettingsString();
        return true;
    }

    private String getPrimarySecondaryImgChoice(final String promptMsg) {
        if (plugin.isTracingOnSecondaryImageAvailable()) {
            final String[] choices = new String[] { "Primary (Main)", "Secondary" };
            final String defChoice = plugin.getPrefs().getTemp("pschoice", choices[0]);
            final String choice = guiUtils.getChoice(promptMsg, "Which Image?", choices, defChoice);
            if (choice != null) {
                plugin.getPrefs().setTemp("pschoice", choice);
                secLayerActivateCheckbox.setSelected(choices[1].equals(choice));
            }
            return choice;
        }
        return "primary";
    }

    private void arrangeDialogs() {
        Point loc = plugin.getPrefs().getPathWindowLocation();
        if (loc != null)
            pmUI.setLocation(loc);
        loc = plugin.getPrefs().getFillWindowLocation();
        if (loc != null)
            fmUI.setLocation(loc);
    }

    /**
     * Geometry computed by {@link #arrangeCoreDialogs(boolean)}, needed by mode-specific continuations
     * (currently just {@link #arrangeStreamViewer(DialogLayout)}).
     *
     * @param nextColumnX  x coordinate immediately to the right of PathManagerUI (where FillManagerUI,
     *                     and, in Stream mode, the placeholder image window/viewer frame, are placed)
     * @param usableY      top of the usable screen area (excludes taskbar/menu bar)
     * @param usableRight  right edge of the usable screen area
     * @param usableBottom bottom of the usable screen area (excludes taskbar/dock)
     * @param w            preferred dialog width ({@code def-gui-width} pref)
     * @param h            preferred dialog height ({@code def-gui-height} pref)
     */
    private record DialogLayout(int nextColumnX, int usableY, int usableRight, int usableBottom, int w, int h) {}

    /**
     * The (scijava) Console always appears at (0,0), on top of SNTUI. This repositions it, so that it does
     * not occlude the main dialog.
     */
    private void positionConsole(final Window console) {
        if (console == null) return;
        final int w = Integer.parseInt(getPrefs().get("def-gui-width", "-1"));
        final int h = Integer.parseInt(getPrefs().get("def-gui-height", "-1"));
        if (w == -1 || h == -1) return;
        final Rectangle usable = InternalUtils.usableScreenBounds(this);
        console.setBounds(usable.x, usable.y + usable.height - h / 3, w * 2, h / 3);
    }

    /**
     * Positions SNTUI, PathManagerUI, FillManagerUI, and the Console, i.e., the part of "Arrange Dialogs"
     * shared by classic and Stream mode.
     *
     * @return the geometry needed by those continuations, or {@code null} if prefs are corrupt (an
     *         error has already been shown to the user in that case)
     */
    private DialogLayout arrangeCoreDialogs(final boolean warnOnError) {
        final int w = Integer.parseInt(getPrefs().get("def-gui-width", "-1"));
        final int h = Integer.parseInt(getPrefs().get("def-gui-height", "-1"));
        if (w == -1 || h == -1) {
            if (warnOnError) error("Preferences may be corrupt. Please reset them using File>Reset and Restart...");
            return null;
        }
        final Rectangle usable = InternalUtils.usableScreenBounds(this);

        // Position dialogs on the same screen
        setBounds(usable.x, usable.y, w, h);
        pmUI.setBounds(getLocation().x + w + InternalUtils.MARGIN, usable.y, w, h);
        fmUI.setLocation(pmUI.getLocation().x + w + InternalUtils.MARGIN, usable.y);
        positionConsole(GuiUtils.Windows.getConsole());
        final int nextColumnX = pmUI.getLocation().x + w + InternalUtils.MARGIN;
        return new DialogLayout(nextColumnX, usable.y, usable.x + usable.width, usable.y + usable.height, w, h);
    }

    /**
     * Stream-mode continuation of {@link #arrangeCoreDialogs(boolean)}: positions the display-canvas
     * placeholder (if any) above the BVV/BDV viewer frame, both in the "next column" it reserved
     */
    private void arrangeStreamViewer(final DialogLayout layout) {
        int viewerY = layout.usableY();
        final ImagePlus imp = plugin.getImagePlus();
        if (imp != null && imp.getWindow() != null) {
            // it is possible to have a display canvas e.g., for editing during stream mode
            final int placeholderHeight = layout.h() / 3;
            imp.getWindow().setBounds(layout.nextColumnX(), layout.usableY(), layout.w(), placeholderHeight);
            imp.getWindow().toFront();
            viewerY += placeholderHeight + InternalUtils.MARGIN;
        }
        arrangeBigViewer(layout, viewerY);
    }

    /**
     * Classic-mode counterpart of {@link #arrangeStreamViewer(DialogLayout)}: the tracing canvas is
     * already handled by {@link #arrangeCanvases(boolean)}/"Arrange Tracing Views", so this only
     * places an active BVV/BDV viewer frame, if any, in the "next column" {@code layout} reserved
     */
    private void arrangeBigViewerOnly(final DialogLayout layout) {
        arrangeBigViewer(layout, layout.usableY());
    }

    /**
     * Positions the active BVV/BDV viewer frame, if any, in the "next column" {@code layout}
     * reserved, starting at {@code viewerY} and filling the remaining usable area
     */
    private void arrangeBigViewer(final DialogLayout layout, final int viewerY) {
        final AbstractBigViewer viewer = getActiveBigViewer();
        if (viewer == null) return;
        final JFrame viewerFrame = viewer.getViewerFrame();
        if (viewerFrame == null) return;
        viewerFrame.setBounds(layout.nextColumnX(), viewerY,
                layout.usableRight() - layout.nextColumnX(), layout.usableBottom() - viewerY);
        viewerFrame.toFront();
    }

    private void arrangeCanvases(final boolean displayErrorOnFailure) {

        final ImageWindow xy_window = (plugin.getImagePlus()==null) ? null : plugin.getImagePlus().getWindow();
        if (xy_window == null) {
            if (displayErrorOnFailure) {
                if (!plugin.accessToValidImageData() && plugin.getLoadedData() != null) {
                    cachedDataFallbackPrompt();
                    return;
                } else
                    guiError("XY view is not available.");
            }
            return;
        }

        // Adjust and uniformize zoom levels
        final boolean zoomSyncStatus = plugin.isZoomAllPanesDisabled();
        plugin.disableZoomAllPanes(false);
        double zoom = plugin.getImagePlus().getCanvas().getMagnification();
        if (plugin.getImagePlus().getWidth() < 500d && plugin.getImagePlus().getCanvas().getMagnification() == 1) {
            // if the image is rather small (typically a display canvas), zoom it to more manageable dimensions
            zoom = ImageCanvas.getLowerZoomLevel(500d/plugin.getImagePlus().getWidth() * Math.min(1.5, GuiUtils.uiScale()));
        }
        plugin.zoomAllPanes(zoom);
        plugin.disableZoomAllPanes(zoomSyncStatus);

        final GraphicsConfiguration xy_config = xy_window.getGraphicsConfiguration();
        final GraphicsDevice xy_screen = xy_config.getDevice();
        final Rectangle xy_screen_bounds = xy_screen.getDefaultConfiguration().getBounds();

        // Center the main tracing canvas on the screen it was found
        final int x = (xy_screen_bounds.width / 2) - (xy_window.getWidth() / 2) + xy_screen_bounds.x;
        final int y = (xy_screen_bounds.height / 2) - (xy_window.getHeight() / 2) + xy_screen_bounds.y;
        xy_window.setLocation(x, y);

        final ImagePlus zy = plugin.getImagePlus(MultiDThreePanes.ZY_PLANE);
        if (zy != null && zy.getWindow() != null) {
            zy.getWindow().setLocation(x + xy_window.getWidth() + 5, y);
            zy.getWindow().toFront();
        }
        final ImagePlus xz = plugin.getImagePlus(MultiDThreePanes.XZ_PLANE);
        if (xz != null && xz.getWindow() != null) {
            xz.getWindow().setLocation(x, y + xy_window.getHeight() + 2);
            xz.getWindow().toFront();
        }
        xy_window.toFront();
    }

    private void toggleWindowVisibility(final int pane, final JCheckBoxMenuItem mItem) {
        final ImagePlus imp = plugin.getImagePlus(pane);
        if (imp == null) {
            String msg;
            if (pane == MultiDThreePanes.XY_PLANE) {
                msg = "XY view is not available.";
            } else if (plugin.getSinglePane()) {
                msg = "View does not exist. To generate ZY/XZ " + "views run \"Display ZY/XZ views\".";
            } else {
                msg = "View is no longer accessible. " + "You can (re)build it using \"Rebuild ZY/XZ views\".";
            }
            guiError(msg);
            mItem.setSelected(false);
            return;
        }
        // NB: WindowManager list won't be notified
        imp.getWindow().setVisible(!mItem.isSelected());
    }

    private JCheckBoxMenuItem getTracerVisibilityMenuItem(final String viewerDescription) {
        final JCheckBoxMenuItem viewerMenuItem = new JCheckBoxMenuItem("Hide " + viewerDescription);
        final boolean[] adjusting = {false};
        return switch (viewerDescription) {
            case "Legacy 3D Viewer" -> {
                viewerMenuItem.addItemListener(e -> {
                    if (adjusting[0]) return;
                    if (plugin.get3DUniverse() == null || !plugin.use3DViewer) {
                        guiError("Legacy 3D Viewer is not active.");
                        adjusting[0] = true;
                        viewerMenuItem.setSelected(false);
                        adjusting[0] = false;
                    } else
                        plugin.get3DUniverse().getWindow().setVisible(e.getStateChange() == ItemEvent.DESELECTED);
                });
                yield viewerMenuItem;
            }
            case "BDV", "BVV" -> {
                viewerMenuItem.addItemListener(e -> {
                    if (adjusting[0]) return;
                    final AbstractBigViewer viewer = (viewerDescription.contains("BVV")) ? bvvSNT : bdvSNT;
                    if (viewer == null || viewer.getViewerFrame() == null) {
                        guiError(viewerDescription + " is not active.");
                        adjusting[0] = true;
                        viewerMenuItem.setSelected(false);
                        adjusting[0] = false;
                    } else
                        viewer.getViewerFrame().setVisible(e.getStateChange() == ItemEvent.DESELECTED);
                });
                yield viewerMenuItem;
            }
            default -> throw new IllegalArgumentException("Unrecognized option: " + viewerDescription);
        };
    }

    private boolean noPathsShollError() {
        return noPathsError("<br>If you are trying to obtain Sholl profiles directly from images, have " +
                "a look at the <i>Sholl</i> commands in the Neuroanatomy Shortcuts window.");
    }

    private boolean noPathsError(final String extraMsg) {
        final boolean noPaths = pathAndFillManager.size() == 0;
        if (noPaths)
            guiError("There are no traced paths." + extraMsg);
        return noPaths;
    }

    protected boolean noPathsError() {
        return noPathsError("");
    }

    private boolean notReadyToSaveError() {
        final boolean notReady = !isReady();
        if (notReady) error("Please finish current task before saving.");
        return notReady;
    }

    private void setPathListVisible(final boolean makeVisible, final boolean toFront) {
        assert SwingUtilities.isEventDispatchThread();
        if (makeVisible) {
            pmUI.setVisible(true);
            if (toFront)
                pmUI.toFront();
            if (showOrHidePathList != null) {
                showOrHidePathList.setText("Hide Path Manager");
                showOrHidePathList.setSelected(true);
            }
        } else {
            if (showOrHidePathList != null) {
                showOrHidePathList.setText("Show Path Manager");
                showOrHidePathList.setSelected(false);
            }
            pmUI.setVisible(false);
        }
    }

    protected void setFillListVisible(final boolean makeVisible) {
        assert SwingUtilities.isEventDispatchThread();
        if (makeVisible) {
            fmUI.setVisible(true);
            if (showOrHideFillList != null) {
                showOrHideFillList.setText("Hide Fill Manager");
                showOrHideFillList.setSelected(true);
            }
            fmUI.toFront();
        } else {
            if (showOrHideFillList != null) {
                showOrHideFillList.setText("Show Fill Manager");
                showOrHideFillList.setSelected(false);
            }
            fmUI.setVisible(false);
        }
    }

    private JMenuItem shollAnalysisHelpMenuItem() {
        final JMenuItem mi = new JMenuItem("Sholl Analysis (by Focal Point)...");
        mi.setToolTipText("Instructions on how to perform Sholl from a specific node");
        mi.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.DOTCIRCLE));
        mi.addActionListener(e -> {
            final Thread newThread = new Thread(() -> {
                if (noPathsShollError()) return;
                final String modKey = "Alt+Shift";
                final String url1 = ShollUtils.URL + "#analysis-of-traced-cells";
                final String url2 = "https://imagej.net/plugins/snt/analysis#sholl-analysis";
                final String sb = "<html>" +
                        "<div WIDTH=500>" +
                        "To initiate <a href='" + ShollUtils.URL + "'>Sholl Analysis</a>, " +
                        "you must select a focal point. You can do it coarsely by " +
                        "right-clicking near a node and choosing <i>Sholl Analysis at Nearest " +
                        "Node</i> from the contextual menu (Shortcut: \"" + modKey + "+A\")." +
                        "<p><b>Important:</b> If one or more paths are currently selected in the Path " +
                        "Manager, the search for the nearest node is restricted to those paths only, " +
                        "even if a closer node exists elsewhere. If the node you clicked near does not " +
                        "seem to be picked up, clear the selection in the Path Manager first (use its " +
                        "right-click <i>Deselect / Select All</i> command) so that all paths become eligible, " +
                        "or make sure the path holding the node of interest is part of the selection.</p>" +
                        "<p>The node that will actually be used as the center of analysis will be highlighted " +
                        "on the canvas once resolved.</p>" +
                        "<p>Alternatively, for precise positioning of the center of analysis:</p>" +
                        "<ol>" +
                        "<li>Mouse over the path of interest. Press \"G\" to activate it</li>" +
                        "<li>Press \"" + modKey + "\" to select a node along the path</li>" +
                        "<li>Press \"" + modKey + "+A\" to start analysis</li>" +
                        "</ol>" +
                        "A walk-through of this procedure is <a href='" + url2 +
                        "'>available online</a>. " +
                        "For batch processing, run <a href='" + url1 +
                        "'>Analyze>Sholl>Sholl Analysis (From Tracings)...</a>. ";
                GuiUtils.showHTMLDialog(sb, "Sholl Analysis How-to");
            });
            newThread.start();
        });
        return mi;
    }

    public void setSigmaPaletteListener(final SigmaPaletteListener listener) {
        if (sigmaPalette != null && listener == null) {
            sigmaPalette.removeListener(sigmaPaletteListener);
        }
        sigmaPaletteListener = listener;
    }

    /**
     * Gets the Path Manager dialog.
     *
     * @return the {@link PathManagerUI} associated with this UI
     */
    public PathManagerUI getPathManager() {
        return pmUI;
    }

    /**
     * Gets the Fill Manager dialog.
     *
     * @return the {@link FillManagerUI} associated with this UI
     */
    public FillManagerUI getFillManager() {
        return fmUI;
    }

    /** Returns the plausibility monitor used by the Curation Manager (Curation Assistant). */
    public PlausibilityMonitor getPlausibilityMonitor() {
        return plausibilityMonitor;
    }

    /**
     * Registers Command Palette aliases for the tabs that aren't otherwise discoverable through a menu/toolbar entry.
     * Each registration adds a palette entry whose primary label is the tab name, with extra keywords that route
     * searches to it.
     */
    private void registerTabCommandFinderAliases(final JTabbedPane tabbedPane) {
        if (commandFinder == null) return;
        class TabExecuteAction extends AbstractAction {

            TabExecuteAction(final String tabLabel) {
                super(tabLabel);
            }
            @Override
            public void actionPerformed(ActionEvent e) {
                selectTab((String) getValue(Action.NAME));
            }
        }

        class TabRevealAction extends TabExecuteAction {

            TabRevealAction(final String tabLabel) {
                super(tabLabel);
                final int idx = InternalUtils.getTabIndex(tabbedPane, tabLabel);
                putValue(Action.SMALL_ICON, tabbedPane.getIconAt(idx));
            }

            @Override
            public void actionPerformed(ActionEvent e) {
                selectAndHighlightTab((String) getValue(Action.NAME));
            }
        }

        // Main tab
        commandFinder.registerKeywords(
                "Main/Home Tab",
                List.of("Tabs"),
                List.of("data source", "cursor snapping", "display filters", "interactive tracing", "channel", "frame"),
                new TabExecuteAction("Main"),
                new TabRevealAction("Main"));
        // Options tab
        commandFinder.registerKeywords(
                "Options",
                List.of("Tabs"),
                List.of("settings"),
                new TabExecuteAction("Options"),
                new TabRevealAction("Options"));
        // Curation Assistant
        final List<String> qcKeywords = new ArrayList<>(List.of("QC", "validation", "warning", "issues", "plausibility",
                "deep scan", "live monitor"));
        plausibilityMonitor.getLiveChecks().forEach(c -> qcKeywords.add(c.getName()));
        plausibilityMonitor.getDeepChecks().forEach(c -> qcKeywords.add(c.getName()));
        commandFinder.registerKeywords(
                "Curation Assistant",
                List.of("Tabs"),
                qcKeywords,
                new TabExecuteAction("Assistant"),
                new TabRevealAction("Assistant"));
        // Bookmarks tab
        commandFinder.registerKeywords(
                "Bookmarks",
                List.of("Tabs"),
                    List.of("bookmark", "marker", "tagged location", "tagged node", "colocalize", "location",
                            "click-on-point", "export csv"), //
                    new TabExecuteAction("Bookmarks"),
                    new TabRevealAction("Bookmarks"));
            commandFinder.registerKeywords(
                    "3D",
                    List.of("Tabs"),
                List.of("viewer", "big data", "bvv", "bdv", "sciview", "reconstruction", "rec viewer", "legacy"),
                new TabExecuteAction("3D"),
                new TabRevealAction("3D"));
        // Delineations tab
        commandFinder.registerKeywords(
                "Delineations",
                List.of("Tabs"),
                List.of("delineation", "region", "atlas annotation", "assignment", "labels/mask image", "roi"),
                new TabExecuteAction("Delineations"),
                new TabRevealAction("Delineations"));
        // Seeds tab
        commandFinder.registerKeywords(
                "Seeds",
                List.of("Tabs"),
                List.of("seeded tracing", "autotrace", "tufts", "swellings", "maxima", "somas",
                        "candidate points", "prediction", "waypoint", "roi", "labels/mask image", "import csv"),
                new TabExecuteAction("Seeds"),
                new TabRevealAction("Seeds"));
        // Notes tab
        commandFinder.registerKeywords(
                "Notepad",
                List.of("Tabs"),
                List.of("notes", "comment", "record"),
                new TabExecuteAction("Notes"),
                new TabRevealAction("Notes"));
    }

    /** Returns the Curation Manager (Curation Assistant). */
    public CurationManager getCurationManager() {
        return curationManager;
    }

    /**
     * Gets the Reconstruction Viewer.
     *
     * @param initializeIfNull it true, initializes the Viewer if it has not yet
     *                         been initialized
     * @return the reconstruction viewer
     */
    public Viewer3D getReconstructionViewer(final boolean initializeIfNull) {
        if (initializeIfNull && recViewer == null) {
            recViewer = new SNTViewer3D();
            recViewer.show();
            setReconstructionViewer(recViewer);
        }
        return recViewer;
    }

    /**
     * Gets the SciViewSNT instance.
     *
     * @param initializeIfNull whether a new instance should be created if one hasn't
     *                         been initialized
     * @return the SciViewSNT instance
     */
    public SciViewSNT getSciViewSNT(final boolean initializeIfNull) {
        if (initializeIfNull && sciViewSNT == null) {
            sciViewSNT = new SciViewSNT(plugin);
            // Use SwingWorker for thread safety
            new SwingWorker<Void, Void>() {
                @Override
                protected Void doInBackground() {
                    sciViewSNT.getSciView();
                    return null;
                }

                @Override
                protected void done() {
                    setSciViewSNT(sciViewSNT);
                }
            }.execute();
        }
        return sciViewSNT;
    }

    public JPopupMenu getTracingCanvasPopupMenu() {
        return (plugin.getTracingCanvas() == null) ? null : plugin.getTracingCanvas().getComponentPopupMenu();
    }

    public TracerCanvas getTracingCanvas() {
        return plugin.getTracingCanvas();
    }

    protected void setReconstructionViewer(final Viewer3D recViewer) {
        this.recViewer = recViewer;
        openRecViewer.setEnabled(recViewer == null);
    }

    protected void setSciViewSNT(final SciViewSNT sciViewSNT) {
        this.sciViewSNT = sciViewSNT;
        SwingUtilities.invokeLater(() -> {
            final boolean isOpen = this.sciViewSNT != null
                    && this.sciViewSNT.getSciView() != null
                    && !this.sciViewSNT.getSciView().isClosed();
            openSciView.setEnabled(!isOpen);
            svSyncPathManager.setEnabled(isOpen);
        });
    }

    protected void reset() {
        abortCurrentOperation();
        resetState();
        showStatus("Resetting", true);
    }

    /**
     * Closes any tethered {@link Bvv}/{@link Bdv} viewer(s), if open. Unlike {@link #resetUI()}, this does not
     * touch the loaded image or paths: closing a big-viewer *window* isn't data loss the way clearing paths is
     * (the underlying {@code PathAndFillManager} is untouched), so this needs no confirmation and is safe to call
     * unconditionally - e.g. from {@code DemoRunner} before loading a new demo, so a viewer left over from a
     * previous one is never silently orphaned (see {@code AbstractBigViewer}/{@code setBvvOnEDT}'s
     * {@code windowClosing} handler for what "orphaned" means here).
     */
    public void closeBigViewers() {
        closeBigViewer(bvvSNT);
        closeBigViewer(bdvSNT);
    }

    /**
     * Full reset: closes any tethered {@link Bvv}/{@link Bdv} viewer (via {@link #closeBigViewers()}) and the
     * current image, and clears all paths, restoring the UI to its initial, blank-canvas state. Intended for
     * callers that need a guaranteed-fresh session regardless of whatever was open before.
     *
     * @return true if the reset completed; false if it was aborted (e.g. the current image has unsaved changes and the
     * user did not resolve ImageJ's own "Save Changes?" prompt), in which case nothing else was changed
     */
    public boolean resetUI() {
        abortCurrentOperation();
        closeBigViewers();
        if (plugin.getImagePlus() != null) {
            plugin.getImagePlus().close();
            if (plugin.getImagePlus() != null) // user did not resolve the 'Save Changes?' prompt
                return false;
        }
        plugin.closeAndResetAllPanes();
        plugin.getPathAndFillManager().clear();
        resetState();
        showStatus("Resetting", true);
        return true;
    }

    /**
     * Closes {@code viewer} (if non-null) by dispatching {@link WindowEvent#WINDOW_CLOSING} at its frame,
     * rather than disposing it directly, so this runs the exact same stop()+dispose()+SNTUI-detach path
     * that closing the window by hand would trigger (see {@code setBvvOnEDT}/{@code setBdvOnEDT}'s
     * {@code windowClosing} handler).
     */
    private void closeBigViewer(final AbstractBigViewer viewer) {
        if (viewer != null && viewer.getViewerFrame() != null) {
            viewer.getViewerFrame().dispatchEvent(new WindowEvent(viewer.getViewerFrame(), WindowEvent.WINDOW_CLOSING));
        }
    }

    protected void ctPositionChanged() {
        final ImagePlus imp = plugin.getImagePlus();
        final JPanel newSourcePanel = sourcePanel(imp);
        final GridBagLayout layout = (GridBagLayout) newSourcePanel.getLayout();
        sourcePanel.removeAll();
        for (final Component component : newSourcePanel.getComponents()) {
            sourcePanel.add(component, layout.getConstraints(component));
            if (component instanceof JCheckBox)
                component.setEnabled( imp != null && (imp.getNChannels() > 1 || imp.getNFrames() > 1));
        }
        revalidate();
        repaint();
    }

    protected void inputImageChanged() {
        partsNearbyCSpinner.setSpinnerMinMax(1, plugin.getDepth());
        partsNearbyCSpinner.setEnabled(!plugin.is2D());
        onlyActiveCTposition.setEnabled(!ImpUtils.isDisplayCanvas(plugin.getImagePlus()));
        plugin.justDisplayNearSlices(partsNearbyCSpinner.isSelected(), (int) partsNearbyCSpinner.getValue());
        ctPositionChanged();
        if (autoRbmi != null)
            autoRbmi.setSelected(plugin.getUseSubVolumeStats());
        final boolean validImage = plugin.accessToValidImageData();
        plugin.enableAstar(validImage);
        plugin.enableSnapCursor(validImage);
        resetState();
        arrangeCanvases(false);
        notifyBinaryAutoTracingAvailableAsAppropriate();
        listener.tracingImageID = (plugin.getImagePlus() == null) ? 0 : plugin.getImagePlus().getID();
    }

    /**
     * Registers (or clears, if {@code worker} is {@code null}) the {@link SwingWorker} currently executing a
     * long-running {@code CommonDynamicCmd}. Unlike commands launched via {@code DynamicCmdRunner}, these keep
     * running on their own background thread long after the initiating dialog has closed and {@link #currentState}
     * has reverted to whatever it was before the dialog opened, so they cannot rely on the switch inside
     * {@link #abortCurrentOperation()}. Cancellation is not forcible: the running code must itself poll
     * {@link Thread#isInterrupted()} (see {@code AbstractGWDTTracer}'s hot loops) for this to have any effect.
     *
     * @param worker the worker to register, or {@code null} to clear the registration (callers
     *               should always clear it once the command finishes, successfully or not)
     */
    public void registerActiveCmdWorker(final SwingWorker<?, ?> worker) {
        this.activeCmdWorker = worker;
    }

    /**
     * Registers (or clears, if null) an action to be run once when the user aborts the current operation
     * (Cancel/Esc), e.g., to stop a long-running computation that is not handled by a {@code SwingWorker}
     *
     * @param hook the action
     */
    public void setAbortHook(final Runnable hook) {
        this.abortHook = hook;
    }

    protected void abortCurrentOperation() {// FIXME: MOVE TO SNT?
        if (abortHook != null) {
            final Runnable hook = abortHook;
            abortHook = null;
            hook.run();
        }
        if (commandFinder != null)
            commandFinder.setVisible(false);
        if (activeCmdWorker != null && !activeCmdWorker.isDone()) {
            activeCmdWorker.cancel(true);
            activeCmdWorker = null;
        }
        switch (currentState) {
            case (SEARCHING) -> {
                updateStatusText("Cancelling path search...", true);
                plugin.cancelSearch(false);
            }
            case (CACHING_DATA) -> updateStatusText("Unloading cached data", true);
            case (RUNNING_CMD) -> updateStatusText("Requesting command cancellation", true);
            case (CALCULATING_HESSIAN_I), (CALCULATING_HESSIAN_II) ->
                    updateStatusText("Cancelling Hessian generation...", true);
            case (WAITING_FOR_SIGMA_POINT_I) -> {
                if (sigmaPalette != null) sigmaPalette.dismiss();
                showStatus("Sigma adjustment cancelled...", true);
            }
            case (PARTIAL_PATH) -> {
                showStatus("Last temporary path cancelled...", true);
                plugin.cancelTemporary();
                if (plugin.currentPath != null)
                    plugin.cancelPath();
            }
            case (QUERY_KEEP) -> {
                showStatus("Last segment cancelled...", true);
                if (plugin.temporaryPath != null)
                    plugin.cancelTemporary();
                plugin.cancelPath();
            }
            case (FILLING_PATHS) -> {
                showStatus("Filling out cancelled...", true);
                plugin.stopFilling(); // will change UI state
                plugin.discardFill();
                return;
            }
            case (FITTING_PATHS) -> {
                showStatus("Fitting cancelled...", true);
                pmUI.cancelFit(true); // will change UI state
                return; // will change UI state
            }
            case (SNT_PAUSED) -> {
                showStatus("SNT is now active...", true);
                if (plugin.getImagePlus() != null)
                    plugin.getImagePlus().unlock();
                plugin.pause(false, false); // will change UI state
                return; // will change UI state
            }
            case (TRACING_PAUSED) -> {
                if (!plugin.accessToValidImageData()) {
                    showStatus("All tasks terminated", true);
                    return;
                }
                showStatus("Tracing is now active...", true);
                plugin.pauseTracing(false, false); // will change UI state
                return; // will change UI state
            }
            case (EDITING) -> {
                showStatus("Exited from 'Edit Mode'...", true);
                plugin.enableEditMode(false); // will change UI state
                return; // will change UI state
            }
            case (WAITING_FOR_SIGMA_CHOICE) -> {
                showStatus("Close the sigma palette to abort sigma input...", true);
                return; // do nothing: Currently we have no control over the sigma
            }
            // palette window
            case WAITING_TO_START_PATH, STREAMING -> {
                // If user is aborting something in this state, something
                // went awry!?. Try to abort all possible lingering tasks
                pmUI.cancelFit(true);
                plugin.cancelSearch(true);
                if (plugin.currentPath != null)
                    plugin.cancelPath();
                if (plugin.temporaryPath != null)
                    plugin.cancelTemporary();
                showStatus("All tasks terminated", true);
                return;
            }
            default -> {
            }
        }
        if (activeWorker != null && !activeWorker.isDone()) activeWorker.kill();
        changeState(plugin.tracingHalted ? TRACING_PAUSED : WAITING_TO_START_PATH);
    }

    /**
     * Crops a small region around the given point and launches the {@link SigmaPalette} preview
     * grid, exactly as if the user had clicked at that position on the classic-mode tracing canvas
     * (see {@code InteractiveTracerCanvas#startSigmaWizard}). Public (rather than the previous
     * {@code protected}) so it can also be triggered from a Bdv/Bvv viewer action, since there is no
     * classic canvas to click on in Stream mode (see {@code AbstractBigViewer.Actions#pickSigmaPointAction()}).
     *
     * @param x pixel X position (0-based)
     * @param y pixel Y position (0-based)
     * @param z 1-based Z-slice index, matching {@link ImagePlus#getZ()}'s convention
     */
    public void launchSigmaPaletteAround(final int x, final int y, final int z) {
        // Bounds sourced from the RAI backing the data being traced (see SNT#getLoadedData()) rather
        // than plugin.getImagePlus(), so this also works in Stream mode, where no ImagePlus/canvas
        // exists. This is the crop-local grid while a crop is materialized - correct here, since x/y/z
        // (and this method's classic-canvas caller) are themselves expressed in that same local grid
        launchSigmaPaletteAroundData(x, y, z, plugin.getLoadedData(), false);
    }

    /**
     * Crop-independent counterpart of {@link #launchSigmaPaletteAround(int, int, int)}: sources its
     * bounds from {@link SNT#getFullSourceData()} instead of {@link SNT#getLoadedData()}, so a
     * BDV/BVV click that lands outside a materialized crop's (smaller) bounds still previews the
     * region actually clicked, instead of silently clamping to the crop's edge. See {@code
     * AbstractBigViewer.Actions#pickSigmaPointAction()}, which pairs this with {@link
     * SNT#getDefaultCanvasPixelOffset()} to convert the click.
     *
     * @param x pixel X position (0-based), in {@link SNT#getFullSourceData()}'s own grid
     * @param y pixel Y position (0-based), in {@link SNT#getFullSourceData()}'s own grid
     * @param z 1-based Z-slice index, matching {@link ImagePlus#getZ()}'s convention
     */
    public void launchSigmaPaletteAroundStreamed(final int x, final int y, final int z) {
        launchSigmaPaletteAroundData(x, y, z, plugin.getFullSourceData(), true);
    }

    private void launchSigmaPaletteAroundData(final int x, final int y, final int z,
            final RandomAccessibleInterval<?> data, final boolean fullSource) {

        final int either_side_xy = 40;
        final int either_side_z = 15;
        int x_min = x - either_side_xy;
        int x_max = x + either_side_xy;
        int y_min = y - either_side_xy;
        int y_max = y + either_side_xy;
        int z_min = z - either_side_z; // 1-based index
        int z_max = z + either_side_z; // 1-based index

        // SigmaPalette itself is already mode-agnostic (its image comes from
        // SNT#getLoadedDataAsImp(), a lazy wrap that works the same way regardless of mode)
        final int originalWidth = (int) data.dimension(0);
        final int originalHeight = (int) data.dimension(1);
        final int originalDepth = (data.numDimensions() > 2) ? (int) data.dimension(2) : 1;

        if (x_min < 0) x_min = 0;
        if (y_min < 0) y_min = 0;
        if (z_min < 1) z_min = 1;
        if (x_max >= originalWidth) x_max = originalWidth - 1;
        if (y_max >= originalHeight) y_max = originalHeight - 1;
        if (z_max > originalDepth) z_max = originalDepth;

        final double[] sigmas = new double[16];
        for (int i = 0; i < sigmas.length; ++i) {
            sigmas[i] = ((i + 1) * plugin.getMinimumSeparation()) / 2;
        }

        sigmaPalette = new SigmaPalette(plugin, fullSource);
        sigmaPalette.setSeed(x, y, z);
        sigmaPalette.makePalette(x_min, x_max, y_min, y_max, z_min, z_max, sigmas, 4, 4, z);
        sigmaPalette.addListener(sigmaPaletteListener);
        if (sigmaPaletteListener != null) sigmaPalette.setParent(sigmaPaletteListener.getParent());
        updateStatusText("Adjusting σ and max visually...");
    }

    private String getState(final int state) {
        return switch (state) {
            case READY -> "READY";
            case PARTIAL_PATH -> "PARTIAL_PATH";
            case SEARCHING -> "SEARCHING";
            case QUERY_KEEP -> "QUERY_KEEP";
            case CACHING_DATA -> "CACHING_DATA";
            case RUNNING_CMD -> "RUNNING_CMD";
            case FILLING_PATHS -> "FILLING_PATHS";
            case CALCULATING_HESSIAN_I -> "CALCULATING_HESSIAN_I";
            case CALCULATING_HESSIAN_II -> "CALCULATING_HESSIAN_II";
            case WAITING_FOR_SIGMA_POINT_I -> "WAITING_FOR_SIGMA_POINT_I";
            case WAITING_FOR_SIGMA_CHOICE -> "WAITING_FOR_SIGMA_CHOICE";
            case SAVING -> "SAVING";
            case LOADING -> "LOADING";
            case FITTING_PATHS -> "FITTING_PATHS";
            case EDITING -> "EDITING_MODE";
            case SNT_PAUSED -> "PAUSED";
            case TRACING_PAUSED -> "ANALYSIS_MODE";
            case STREAMING -> "BVV_TRACING";
            default -> "UNKNOWN";
        };
    }

    protected void togglePathsChoice() {
        assert SwingUtilities.isEventDispatchThread();
        showPathsSelected.setSelected(!showPathsSelected.isSelected());
    }

    protected void setSecondaryLayerTracingSelected(final boolean enable) {
        assert SwingUtilities.isEventDispatchThread();
        secLayerActivateCheckbox.setSelected(enable);
        updateSettingsString();
        showStatus("Tracing on secondary layer enabled", true);
        updateSecLayerActionButtonIcon(enable);
        if (plugin.isStreamMode()) {
            for (final AbstractBigViewer viewer : getOpenBigViewers()) viewer.updateSecondaryLayerIndicator();
        }
    }

    /**
     * Recolors {@link #secLayerActionButton}'s icon to indicate whether tracing/filling is currently
     * being computed on the secondary layer. Classic mode already gets this feedback from
     * {@link #secLayerActivateCheckbox} becoming checked, but that's easy to overlook in Stream mode
     */
    private void updateSecLayerActionButtonIcon(final boolean active) {
        if (secLayerActionButton == null) return;
        secLayerActionButton.setIcon(IconFactory.dropdownMenuIcon(IconFactory.GLYPH.LAYERS, 1f,
                (active) ? GuiUtils.Colors.selectionColor() : IconFactory.defaultColor()));
    }

    boolean noSecondaryDataAvailableError() {
        if (!plugin.isSecondaryDataAvailable()) {
            guiError("No secondary image has been defined. Please create or load one first.", "Secondary Image Unavailable");
            setSecondaryLayerTracingSelected(false);
            return true;
        }
        return false;
    }

    protected void toggleSecondaryLayerTracing() {
        assert SwingUtilities.isEventDispatchThread();
        if (secLayerActivateCheckbox.isEnabled()) plugin.enableSecondaryLayerTracing(!secLayerActivateCheckbox.isSelected());
    }

    /** Should only be called by {@link SNT#enableAstar(boolean)} */
    protected void enableAStarGUI(final boolean enable) {
        SwingUtilities.invokeLater(() -> {
            aStarCheckBox.setSelected(enable);
            setEnableAutoTracingComponents(true);
            showStatus("A* " + ((enable) ? "enabled" : "disabled"), true);
        });
    }

    protected void togglePartsChoice() {
        assert SwingUtilities.isEventDispatchThread();
        partsNearbyCSpinner.getCheckBox().setSelected(!partsNearbyCSpinner.getCheckBox().isSelected());
    }

    protected void toggleChannelAndFrameChoice() {
        assert SwingUtilities.isEventDispatchThread();
        onlyActiveCTposition.setSelected(!onlyActiveCTposition.isSelected());
    }

    protected boolean accessToValidImagePlus() {
        final ImagePlus imp = plugin.getImagePlus();
        return imp != null && imp.getProcessor() != null
                && !ImpUtils.isDisplayCanvas(imp) && (imp.getWidth() > 1 || imp.getHeight() > 1);
    }

    private boolean accessToTracingCanvas() {
        for (final int pane : List.of(SNT.XY_PLANE, SNT.XY_PLANE, SNT.XY_PLANE)) {
            if (plugin.getCanvas(pane) != null && plugin.getCanvas(pane).getImage() != null
                    && (plugin.getCanvas(pane).getImage().getWidth() > 1
                    || plugin.getCanvas(pane).getImage().getHeight() > 1))
                return true;
        }
        return false;
    }

    /**
     * For commands that only need {@link SNT#accessToValidImageData()} (tolerant of streamed data, e.g.
     * BVV/BDV's {@code ctSlice3d}, with no {@link ij.ImagePlus} residency required at all). NOT for commands
     * that need a genuine, RAM-resident {@link ij.ImagePlus} - see {@link #noValidImagePlusError()} for those.
     */
    protected void noValidImageDataError() {
        guiError((plugin.isStreamMode())
                ? "This option requires valid image data to be accessible: either a materialized crop, or an active streamed source."
                : "This option requires valid image data to be loaded.");
    }

    private void noValidImageDataErrorExtended() {
        guiError((plugin.isStreamMode())
                ? "This option requires valid image data to be accessible: either a materialized crop, or an active "
                  + "streamed source. The image should have bright foreground structures on a dark background."
                : "This option requires valid image data to be loaded. " +
                  "The image should have bright foreground structures on a dark background.");
    }

    /**
     * For commands that specifically need {@link #accessToValidImagePlus()} (a genuine, RAM-resident
     * {@link ij.ImagePlus}) - e.g. ones that read the image's original file path, or otherwise cannot work
     * off streamed data alone. Unlike {@link #noValidImageDataError()}, the message here does not depend on
     * {@link SNT#isStreamMode()}: RAM residency is what is actually missing either way.
     */
    private void noValidImagePlusError() {
        guiError("This option requires the entire image to be loaded into memory (RAM).");
    }

    private boolean okToReplaceSecLayer() {
        return !plugin.isSecondaryDataAvailable() || guiUtils
                .getConfirmation("A secondary layer image is already loaded. Unload it?", "Discard Existing Layer?");
    }

    public SNTTable getTable() {
        return getPathManager().getTable();
    }

    private class GuiListener
            implements ActionListener, ItemListener, ImageListener {

        int tracingImageID;

        // Action command interface
        private interface UIAction {
            boolean canHandle(Object source);
            void execute();
        }

        // Action registry
        private final List<UIAction> actions = new ArrayList<>();

        public GuiListener() {
            ImagePlus.addImageListener(this);
            initializeActions();
        }

        private void initializeActions() {
            actions.add(new SecondaryLayerAction());
            actions.add(new KeepSegmentAction());
            actions.add(new JunkSegmentAction());
            actions.add(new CompletePathAction());
            actions.add(new QuitAction());
            actions.add(new ShowPathListAction());
            actions.add(new ShowFillListAction());
        }

        // Action implementations
        private class SecondaryLayerAction implements UIAction {
            @Override
            public boolean canHandle(Object source) {
                return source == secLayerActivateCheckbox;
            }

            @Override
            public void execute() {
                if (secLayerActivateCheckbox.isSelected()) {
                    if (!plugin.accessToValidImageData()) {
                        plugin.enableSecondaryLayerTracing(false);
                        noValidImageDataError();
                        return;
                    }
                    plugin.enableSecondaryLayerTracing(true);
                    if (plugin.isTracingOnSecondaryImageActive())
                        warnOnAutoCTcompatibilityOthers();
                } else {
                    plugin.enableSecondaryLayerTracing(false);
                }
            }
        }

        private class KeepSegmentAction implements UIAction {
            @Override
            public boolean canHandle(Object source) {
                return source == keepSegment;
            }

            @Override
            public void execute() {
                plugin.confirmTemporary(true);
            }
        }

        private class JunkSegmentAction implements UIAction {
            @Override
            public boolean canHandle(Object source) {
                return source == junkSegment;
            }

            @Override
            public void execute() {
                plugin.cancelTemporary();
            }
        }

        private class CompletePathAction implements UIAction {
            @Override
            public boolean canHandle(Object source) {
                return source == completePath;
            }

            @Override
            public void execute() {
                plugin.finishedPath();
            }
        }

        private class QuitAction implements UIAction {
            @Override
            public boolean canHandle(Object source) {
                return source == quitMenuItem;
            }

            @Override
            public void execute() {
                exitRequested();
            }
        }

        private class ShowPathListAction implements UIAction {
            @Override
            public boolean canHandle(Object source) {
                return source == showOrHidePathList;
            }

            @Override
            public void execute() {
                togglePathListVisibility();
            }
        }

        private class ShowFillListAction implements UIAction {
            @Override
            public boolean canHandle(Object source) {
                return source == showOrHideFillList;
            }

            @Override
            public void execute() {
                toggleFillListVisibility();
            }
        }

        /* ImageListener */
        @Override
        public void imageClosed(final ImagePlus imp) {
            // Forget imp's materialized-crop/display-canvas tags (if any) as soon as it is
            // known to be closed, regardless of which case below matches or returns earl
            try {
                imageClosedImpl(imp);
            } finally {
                ImpUtils.forgetTags(imp);
            }
        }

        private void imageClosedImpl(final ImagePlus imp) {
            // Case 1: A display canvas was closed. Do nothing
            if (ImpUtils.isDisplayCanvas(imp) || "Display Canvas".equals(imp.getTitle())) {
                SwingUtilities.invokeLater(SNTUI.this::updateRebuildCanvasButton);
                return;
            }
            // Case 2: A materialized crop was closed (see SNT#materializeDisplayCanvas(BoundingBox)):
            // restore the full streamed source so any "whole dataset" command (crop-local while a
            // crop is open, see SNT#getLoadedData()) works again. Checked before Case 4
            // below, which would otherwise also match (a crop's own ctSlice3d is non-null too) and
            // incorrectly offer to "reopen from cached data" using the crop's own small pixel data
            else if (ImpUtils.isMaterializedCrop(imp)) {
                plugin.dematerializeDisplayCanvas();
                listener.tracingImageID = 0;
            }
            // Case 3: Image assembled from cached data was closed: nullify it
            else if (plugin.isCachedData(imp)) {
                plugin.flushSecondaryData();
                listener.tracingImageID = 0; // reset image; ids are always negative
            }
            // Case 4: Main image closed but cached data exists
            else if (imp.getID() == listener.tracingImageID && plugin.ctSlice3d != null) {
                // IJ quirk: imp == plugin.getImagePlus() fails. Use unique id instead. Prompt user only when
                // in 'traditional' mode
                if (!plugin.isStreamMode() && !plugin.getPrefs().getTemp("ignore-close-" + imp.getID(), false)
                        && guiUtils.getConfirmation("The tracing image was closed. " +
                        "Reopen from cached data to continue editing?", "Continue Tracing?")) {
                    plugin.getPrefs().setTemp("autotracing-prompt-armed", false);
                    plugin.initialize(plugin.getLoadedDataAsImp()); // will update listener.tracingImageID
                    return;
                } else {
                    plugin.flushSecondaryData();
                }
                // Either no cached data, or user chose to discard
                listener.tracingImageID = 0; // reset
            }
            // Case 5: unrelated, Non-SNT image
            else {
                return;
            }
            plugin.pauseTracing(!plugin.accessToValidImageData(), false);
            SwingUtilities.invokeLater(() -> {
                updateRebuildCanvasButton();
                updateMaterializationDependentControls();
            });
        }

        /*
         * (non-Javadoc)
         *
         * @see ij.ImageListener#imageOpened(ij.ImagePlus)
         */
        @Override
        public void imageOpened(final ImagePlus imp) {
        }

        /*
         * (non-Javadoc)
         *
         * @see ij.ImageListener#imageUpdated(ij.ImagePlus)
         */
        @Override
        public void imageUpdated(final ImagePlus imp) {
        }

        /*
         * (non-Javadoc)
         *
         * @see java.awt.event.ItemListener#itemStateChanged(java.awt.event.ItemEvent)
         */
        @Override
        public void itemStateChanged(final ItemEvent e) {
            assert SwingUtilities.isEventDispatchThread();

            final Object source = e.getSource();

            if (source == useSnapWindow) {
                plugin.enableSnapCursor(useSnapWindow.isSelected());
            } else if (source == showPathsSelected) {
                plugin.setShowOnlySelectedPaths(showPathsSelected.isSelected());
            } else if (source == onlyActiveCTposition) {
                plugin.setShowOnlyActiveCTposPaths(onlyActiveCTposition.isSelected(), true);
            }
        }

        /*
         * (non-Javadoc)
         *
         * @see
         * java.awt.event.ActionListener#actionPerformed(java.awt.event.ActionEvent)
         */
        @Override
        public void actionPerformed(final ActionEvent e) {
            assert SwingUtilities.isEventDispatchThread();

            final Object source = e.getSource();

            // Process actions in order
            for (UIAction action : actions) {
                if (action.canHandle(source)) {
                    action.execute();
                    return;
                }
            }
        }

        private void toggleFillListVisibility() {
            assert SwingUtilities.isEventDispatchThread();
            if (!plugin.accessToValidImageData()) {
                showOrHideFillList.setSelected(false);
                guiError("Paths can only be filled when valid image data is available.");
            } else {
                synchronized (fmUI) {
                    setFillListVisible(!fmUI.isVisible());
                }
            }
        }

        private void togglePathListVisibility() {
            assert SwingUtilities.isEventDispatchThread();
            synchronized (pmUI) {
                setPathListVisible(!pmUI.isVisible(), true);
            }
        }
    }

    /** Dynamic commands don't work well with CmdRunner. Use this class instead to run them */
    class DynamicCmdRunner {

        private final Class<? extends Command> cmd;
        private final int preRunState;
        private final boolean run;
        private final HashMap<String, Object> inputs;
        private java.util.concurrent.Future<?> future;

        // Runs r on the EDT once the command (started by run()) has finished. Not run if the command
        // did not start, was canceled, or failed with an exception. Never blocks the caller
        void whenDone(final Runnable r) {
            final java.util.concurrent.Future<?> f = future;
            if (f == null) return;
            final Thread t = new Thread(() -> {
                try {
                    final Object module = f.get();
                    // A command canceled by the user (e.g., by dismissing its prompt) also completes normally
                    if (module == null || (module instanceof org.scijava.Cancelable c && c.isCanceled())) return;
                } catch (final InterruptedException | java.util.concurrent.ExecutionException
                         | java.util.concurrent.CancellationException ex) {
                    return;
                }
                SwingUtilities.invokeLater(r);
            }, "SNT-after-command");
            t.setDaemon(true);
            t.start();
        }

        public DynamicCmdRunner(final Class<? extends Command> cmd, final HashMap<String, Object> inputs) {
            this(cmd, inputs, getState());
        }

        public DynamicCmdRunner(final Class<? extends Command> cmd, final HashMap<String, Object> inputs,
                                final int uiStateDuringRun) {
            assert SwingUtilities.isEventDispatchThread();
            this.cmd = cmd;
            this.preRunState = getState();
            this.inputs = inputs;
            run = initialize();
            if (run && preRunState != uiStateDuringRun)
                changeState(uiStateDuringRun);
        }

        private boolean initialize() {
            if (preRunState == SNTUI.EDITING && plugin.getEditingPath() != null) {
                guiError(
                        "Please finish editing " + plugin.getEditingPath().getName() + " before running this command.");
                return false;
            }
            return true;
        }

        public void run() {
            if (!run) return;
            try {
                SNTUtils.log("Running "+ cmd.getName());
                final CommandService cmdService = plugin.getContext().getService(CommandService.class);
                future = cmdService.run(cmd, true, inputs);
            } catch (final OutOfMemoryError e) {
                guiError(SNTUtils.reportOutOfMemory("running " + cmd.getSimpleName(), null, e, false));
            } finally {
                if (preRunState != getState())
                    changeState(preRunState);
            }
        }

    }

    /**
     * Registers a menu item for script recording and attaches a DynamicCmdRunner action.
     * This ensures the menu action is logged by the ScriptRecorder when executed.
     *
     * @param menuItem       the menu item to register
     * @param cmd            the Command class to run
     * @param inputsSupplier supplier for command inputs (can be null)
     * @param uiState        the UI state during command execution
     */
    private void addDynamicCmdAction(final AbstractButton menuItem, final Class<? extends Command> cmd,
                                     final Supplier<HashMap<String, Object>> inputsSupplier, final int uiState) {
        final String label = (menuItem.getActionCommand() != null) ? menuItem.getActionCommand() : menuItem.getText();
        ScriptRecorder.setRecordingCall(menuItem, "snt.getUI().runCommand(\"" + label + "\")");
        menuItem.addActionListener(e -> {
            final HashMap<String, Object> inputs = (inputsSupplier != null) ? inputsSupplier.get() : null;
            new DynamicCmdRunner(cmd, inputs, uiState).run();
        });
    }

    private class CmdRunner extends ActiveWorker {

        private final Class<? extends Command> cmd;
        private final int preRunState;
        private final boolean run;
        private final HashMap<String, Object> inputs;

        // Cmd that does not require rebuilding canvas(es) nor changing UI state
        public CmdRunner(final Class<? extends Command> cmd) {
            this(cmd, null, SNTUI.this.getState());
        }

        public CmdRunner(final Class<? extends Command> cmd, final HashMap<String, Object> inputs,
                         final int uiStateduringRun) {
            assert SwingUtilities.isEventDispatchThread();
            this.cmd = cmd;
            this.preRunState = SNTUI.this.getState();
            this.inputs = inputs;
            run = initialize();
            if (run && preRunState != uiStateduringRun)
                changeState(uiStateduringRun);
            activeWorker = this;
        }

        private boolean initialize() {
            if (preRunState == SNTUI.EDITING && plugin.getEditingPath() != null) {
                guiError(
                        "Please finish editing " + plugin.getEditingPath().getName() + " before running this command.");
                return false;
            }
            return true;
        }

        @Override
        public String doInBackground() {
            if (!run) {
                publish("Please finish ongoing task...");
                return "";
            }
            try {
                SNTUtils.log("Running " + cmd.getName());
                final CommandService cmdService = plugin.getContext().getService(CommandService.class);
                final CommandModule cmdModule = cmdService.run(cmd, true, inputs).get();
                return (cmdModule.isCanceled()) ? cmdModule.getCancelReason() : "Command completed";
            } catch (final NullPointerException e1) {
                // NB: A NPE seems to happen if command is DynamicCommand
                return ""; // do nothing
            } catch (final IllegalArgumentException | CancellationException | InterruptedException | ExecutionException e2) {
                SNTUtils.error(e2);
                return "Unfortunately an error occurred. " + GuiUtils.consoleHint() + ".";
            }

        }

        @Override
        protected void process(final List<Object> chunks) {
            final String msg = (String) chunks.getFirst();
            guiError(msg);
        }

        @Override
        protected void done() {
            showStatus("Command terminated...", true);
            if (run && preRunState != SNTUI.this.getState())
                changeState(preRunState);
        }
    }

    static class InternalUtils {

        static final int MARGIN = 4;
        static final int TEXT_MARGIN = (int) (GuiUtils.uiFontSize() / 2);

        /** Usable screen bounds (i.e., excluding taskbar/dock/menu bar) for whatever screen {@code c} is on. */
        static Rectangle usableScreenBounds(final Component c) {
            return GuiUtils.Windows.usableScreenBounds(c);
        }

        static String getImportActionName(final int type) {
            return switch (type) {
                case ImportAction.AUTO_TRACE_BINARY_IMAGE -> "Segmented Image File(s)...";
                case ImportAction.AUTO_TRACE_GRAYSCALE_IMAGE -> "Intensity Image File(s) (Single Cell)...";
                case ImportAction.AUTO_TRACE_GRAYSCALE_MULTI -> "Intensity Image File(s) (Multiple Cells)...";
                case ImportAction.SWC_DIR -> "Directory or Zip of SWCs...";
                case ImportAction.SWC -> "SWC...";
                case ImportAction.IMAGE -> "From File...";
                case ImportAction.ANY_RECONSTRUCTION -> "Guess File Type...";
                case ImportAction.JSON -> "JSON...";
                case ImportAction.DEMO -> "Load Demo Dataset/Tutorial...";
                case ImportAction.NDF -> "NDF...";
                case ImportAction.NEUROLUCIDA -> "Neurolucida XML...";
                case ImportAction.TRACES -> "TRACES...";
                case ImportAction.IMAGE_CLIPBOARD -> "From System Clipboard";
                case ImportAction.URL -> "Remote URL...";
                default -> throw new IllegalArgumentException("Unknown type '" + type + "'");
            };
        }

        static int getImportActionType(final String name) {
            return switch (name) {
                case "Intensity Image File(s) (Single Cell)...", "Intensity Image File(s)...", "Grayscale Image File(s)..." -> ImportAction.AUTO_TRACE_GRAYSCALE_IMAGE; // 2nd form: backwards compatibility
                case "Intensity Image File(s) (Multiple Cells)...", "Grayscale Image File(s) (Multiple Cells)..." -> ImportAction.AUTO_TRACE_GRAYSCALE_MULTI;
                case "Segmented Image File(s)..." -> ImportAction.AUTO_TRACE_BINARY_IMAGE;
                case "Directory or Zip of SWCs...", "Directory of SWCs..." -> ImportAction.SWC_DIR; // 2nd form: backwards compatibility
                case "e(SWC)...", "SWC..." -> ImportAction.SWC;
                case "From File..." -> ImportAction.IMAGE;
                case "Guess File Type..." -> ImportAction.ANY_RECONSTRUCTION;
                case "JSON..." -> ImportAction.JSON;
                case "Load Demo Dataset/Tutorial...", "Load Demo Dataset..." -> ImportAction.DEMO; // 2nd form: backwards compatibility
                case "NDF..." -> ImportAction.NDF;
                case "Neurolucida XML..." -> ImportAction.NEUROLUCIDA;
                case "TRACES..." -> ImportAction.TRACES;
                case "URL..." -> ImportAction.URL;
                default -> -1;
            };
        }

        static void applyStreamModeCompositeIcon(final boolean streamMode, final JMenuItem item, final GLYPH glyph) {
            if (streamMode) {
                item.setIcon(IconFactory.doubleIcon(glyph, GLYPH.CROP, .9f, IconFactory.defaultColor(), 2));
                item.setDisabledIcon(IconFactory.doubleIcon(glyph, GLYPH.CROP, .9f, IconFactory.disabledColor(), 2));
                item.setToolTipText(getCropOnlyTooltip());
            } else {
                IconFactory.assignIcon(item, glyph);
            }
        }

        private static final float CROP_BADGE_SCALING = .9f;

        /** Assigns the (enabled/disabled) crop icons and the crop-only tooltip to a label */
        private static <T extends JLabel> T applyCropBadge(final T label) {
            final float size = IconFactory.defaultSize() * CROP_BADGE_SCALING;
            label.setIcon(IconFactory.get(GLYPH.CROP, size, IconFactory.defaultColor()));
            label.setDisabledIcon(IconFactory.get(GLYPH.CROP, size, IconFactory.disabledColor()));
            label.setToolTipText(getCropOnlyTooltip());
            return label;
        }

        private static JLabel materializedCropBadge() {
            return applyCropBadge(new JLabel());
        }

        static JLabel labelWithTrailingCropIcon(final String text, final boolean enabled) {
            final JLabel label = new JLabel(text);
            // Force the text to position itself on the LEADING (left) side of the icon
            label.setHorizontalTextPosition(SwingConstants.LEADING);
            label.setIconTextGap(MARGIN);
            label.setEnabled(enabled);
            return applyCropBadge(label);
        }

        /** Left-aligned label, flagged as crop-only (trailing icon) when in stream mode */
        static JLabel cropAwareLabel(final boolean streamMode, final String text) {
            return (streamMode) ? labelWithTrailingCropIcon(text, false) : GuiUtils.leftAlignedLabel(text, false);
        }

        /** Left-aligned row holding the component, followed by a crop badge if requested */
        static JPanel rowWithCropBadge(final JComponent component, final boolean badge) {
            final JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
            row.add(component);
            if (badge) {
                final JLabel badgeLabel = materializedCropBadge();
                // Same gap CheckboxSpinner#appendIcon gets from the label's default icon-text gap
                badgeLabel.setBorder(BorderFactory.createEmptyBorder(0, MARGIN, 0, 0));
                row.add(badgeLabel);
            }
            return row;
        }

        /** Flags a menu item as crop-only (icon and tooltip) when in stream mode */
        static void applyCropOnlyHint(final boolean streamMode, final JMenuItem item) {
            if (!streamMode) return;
            IconFactory.assignIcon(item, GLYPH.CROP);
            item.setToolTipText(getCropOnlyTooltip());
        }

        static String getCropOnlyTooltip() {
            return "Applies only to a materialized region, not to the live Bvv/Bdv scene";
        }

        static JLabel addSeparatorWithURL(final JComponent component, final String label, final boolean vgap,
                                        final boolean cropIcon, final GridBagConstraints c) {
            return addSeparatorWithURL(component, label, "https://imagej.net/plugins/snt/manual", vgap, c, cropIcon);
        }

        static JLabel addSeparatorWithURL(final JComponent component, final String label, final String baseUrl,
                                        final boolean vgap, final GridBagConstraints c, final boolean cropIcon) {
            final String anchor = label.toLowerCase().replace(" ", "-").replace(":", "");
            final String uri = baseUrl + "#" + anchor;
            final JLabel jLabel = GuiUtils.leftAlignedLabel(label, true); // help icon handles the link
            final Icon crop = (cropIcon)
                    ? IconFactory.get(GLYPH.CROP, jLabel.getFont().getSize() * .75f, jLabel.getForeground())
                    : null;
            if (Desktop.isDesktopSupported()) { // otherwise the label is not clickable
                GuiUtils.prependHelpIcon(jLabel, uri, crop);
            } else if (crop != null) {
                jLabel.setHorizontalTextPosition(SwingConstants.RIGHT);
                jLabel.setIcon(crop);
            }
            if (cropIcon) {
                jLabel.setToolTipText("These options apply only to a materialized crop, not the live Bdv/Bvv scene");
            }
            GuiUtils.addSeparator(component, jLabel, vgap, c);
            return jLabel;
        }

        static String hotKeyLabel(final String text, final String key) {
            final String label = text.replaceFirst(key, "<u><b>" + key + "</b></u>");
            return (text.startsWith("<HTML>")) ? label : "<HTML>" + label;
        }

        static JPanel initTab() {
            final JPanel tab = new JPanel();
            tab.setBorder(BorderFactory.createEmptyBorder(MARGIN, MARGIN / 2, MARGIN / 2, MARGIN));
            tab.setLayout(new GridBagLayout());
            return tab;
        }

        static JPanel getGlassPanel() {
            final JPanel p = new JPanel();
            p.setLayout(new GridBagLayout());
            p.setOpaque(false);
            return p;
        }

        static int getTabIndex(final JTabbedPane tabbedPane, final String tabTitle) {
            if (tabbedPane == null) return -1;
            int idx = tabbedPane.indexOfTab(tabTitle.trim().split(" ")[0]);
            if (idx > -1) return idx;
            // Try case-insensitive match
            final String key = tabTitle.trim().split(" ")[0].toLowerCase();
            for (int i = 0; i < tabbedPane.getTabCount(); i++) {
                if (tabbedPane.getTitleAt(i).toLowerCase().startsWith(key)) {
                    return i;
                }
            }
            return -1;
        }

        private static void blinkTab(final JTabbedPane tabbedPane, final int tabIndex) {
            if (tabIndex == -1) return;
            final Color originalColor = tabbedPane.getBackgroundAt(tabIndex);
            final Timer blinkTimer = new Timer(500, null);
            blinkTimer.addActionListener(new ActionListener() {
                int currentTick = 0;
                @Override
                public void actionPerformed(final ActionEvent e) {
                    if (++currentTick > 4) {
                        blinkTimer.stop();
                        tabbedPane.setBackgroundAt(tabIndex, originalColor);
                        return;
                    }
                    tabbedPane.setBackgroundAt(tabIndex,
                            (currentTick % 2 == 1) ? GuiUtils.Colors.warningColor() : originalColor);
                }
            });
            blinkTimer.start();
        }

        static void ijmLogMessage() {
            if (ij.IJ.recording()) {
                final String recordString = """
                        // NB: This recorder may not capture SNT's internal commands. Those are
                        // better captured using SNT's own Script Recorder (Scripts -> New -> Record...)
                        """;
                Recorder.recordString(recordString);
            }
        }

        protected static JPanel statusPanel(final JLabel statusText, final JButton... buttons) {
            final JPanel statusPanel = new JPanel(new BorderLayout());
            statusText.setBorder(BorderFactory.createEmptyBorder(TEXT_MARGIN, MARGIN, TEXT_MARGIN, 0));
            statusPanel.add(statusText, BorderLayout.CENTER);
            final JToolBar toolbar = new JToolBar();
            toolbar.setBackground(null); // transparent. Parent may be darker/lighter
            toolbar.setFloatable(false);
            toolbar.setRollover(false);
            toolbar.add(Box.createHorizontalGlue());
            for (int i = 0; i < buttons.length; i++) {
                toolbar.add(buttons[i]);
                if (i < buttons.length - 1) toolbar.addSeparator();
            }
            toolbar.add(Box.createHorizontalGlue());
            statusPanel.add(toolbar, BorderLayout.SOUTH);
            statusPanel.setBorder(IconFactory.bottomBorder('\uf51c', true));
            final JPopupMenu pMenu = new JPopupMenu();
            statusPanel.setComponentPopupMenu(pMenu);
            GuiUtils.MenuItems.contrastOptions(pMenu, statusPanel, true);
            return statusPanel;
        }

        /**
         * Adds hold-to-toggle key bindings to a component: H hides/shows paths,
         * O shows/hides orientation arrows. Mirrors the behavior in
         * {@link QueueJumpingKeyListener} / {@link InteractiveTracerCanvas}.
         *
         * @param component the component to bind keys to
         * @param plugin    the {@link SNT} instance
         */
        static void addHoldToToggleKeyListener(final JComponent component, final SNT plugin) {
            component.addKeyListener(new KeyListener() {
                @Override
                public void keyPressed(final KeyEvent e) {
                    if (e.getKeyCode() == KeyEvent.VK_H) {
                        plugin.setAnnotationsVisible(false);
                        e.consume();
                    } else if (e.getKeyCode() == KeyEvent.VK_O) {
                        PathNodeCanvas.setShowDirectionArrows(true);
                        plugin.repaintAllPanes();
                        e.consume();
                    }
                }
                @Override
                public void keyReleased(final KeyEvent e) {
                    if (e.getKeyCode() == KeyEvent.VK_H) {
                        plugin.setAnnotationsVisible(true);
                        e.consume();
                    } else if (e.getKeyCode() == KeyEvent.VK_O) {
                        PathNodeCanvas.setShowDirectionArrows(false);
                        plugin.repaintAllPanes();
                        e.consume();
                    }
                }
                @Override
                public void keyTyped(final KeyEvent e) { /* unused */ }
            });
        }

        protected static JPanel buttonPanel(final JButton... buttons) {
            final JPanel p = new JPanel();
            p.setBackground(null); // transparent. Parent may be darker/lighter
            p.setLayout(new GridBagLayout());
            final GridBagConstraints c = new GridBagConstraints();
            c.ipadx = 0;
            c.insets = new Insets(0, 0, 0, 0);
            c.anchor = GridBagConstraints.LINE_START;
            c.fill = GridBagConstraints.HORIZONTAL;
            c.gridy = 0;
            c.gridx = 0;
            c.weightx = 0.1;
            for (final JButton button: buttons) {
                p.add(button, c);
                c.gridx++;
            }
            return p;
        }

    }

    private class SNTViewer3D extends Viewer3D {
        SNTViewer3D() {
            super(SNTUI.this.plugin);
        }

        @Override
        public Frame show() {
            final Frame frame = super.show();
            frame.addWindowListener(new WindowAdapter() {

                @Override
                public void windowClosing(final WindowEvent e) {
                    openRecViewer.setEnabled(true);
                    recViewer = null;
                    recViewerFrame = null;
                }
            });
            return frame;
        }
    }

    private static class ActiveWorker extends SwingWorker<Object, Object> {

        @Override
        protected Object doInBackground() throws Exception {
            return null;
        }

        public boolean kill() {
            return cancel(true);
        }
    }

    // Tells the user why an import was refused because SNT isBusy()
    private void reportBusy() {
        final int s = getState();
        UIManager.getLookAndFeel().provideErrorFeedback(this);
        guiError((isIdleState(s) || s == PARTIAL_PATH || s == SEARCHING || s == QUERY_KEEP || s == EDITING)
                ? "Please finish (or cancel) the current path, or pause tracing, before importing data."
                : "SNT is busy. Please wait for the current operation to finish before importing data.",
                "Import Not Possible");
    }

    private void addFileDrop(final Component component, final GuiUtils guiUtils) {
        new FileDrop(component, files -> dropHandler.inspectDrop(files, guiUtils));
    }

    // Imports require an idle SNT. Stream sessions idle in the STREAMING state (see changeState())
    private boolean importBlockedError() {
        if (getState() != -1 && isBusy()) {
            guiUtils.blinkingError(statusText, "Please exit current state before importing data.");
            return true;
        }
        return false;
    }

    private boolean isTabSelected(final String title) {
        final JTabbedPane tp = getJTabbedPaneAddedToContentPane();
        return tp != null && tp.getSelectedIndex() >= 0 && title.equals(tp.getTitleAt(tp.getSelectedIndex()).trim());
    }

    private final DropHandler dropHandler = new DropHandler();

    // Handles items dropped onto SNT's dialog and Path Manager (see addFileDrop())
    private class DropHandler {

        private static final String IMPORT_ACTIONS_HINT =
                "You may still be able to load these file(s) using their dedicated import actions.";

        // True while a drop is being inspected or routed. Only accessed on the EDT
        private boolean dropBusy;

        // Dropped items are inspected in the background (bounded in time and in size, see
        // FileInspector) so that the GUI can never freeze, e.g., by dropping a huge folder
        // or a stalled network share. The result is then routed on the EDT
        private void inspectDrop(final File[] files, final GuiUtils gUtils) {
            if (isBusy()) {
                reportBusy();
                return;
            }
            if (dropBusy) {
                UIManager.getLookAndFeel().provideErrorFeedback(SNTUI.this);
                showStatus("Still processing previously dropped item(s)...", true);
                return;
            }
            dropBusy = true;
            showStatus("Inspecting dropped item(s)...", true);
            // The callback is always called once, on the EDT
            FileInspector.shared().inspect(files, result -> {
                try {
                    routeDrop(result, gUtils);
                } finally {
                    dropBusy = false;
                }
            });
        }

        private void routeDrop(final FileInspector.Result result, final GuiUtils gUtils) {
            if (result.skipped() > 0) {
                gUtils.error(GuiUtils.Text.htmlLines("Too many items dropped at once.", "Detected: " + GuiUtils.Text.escapeHtml(result.describe()) + "."));
                return;
            }
            if (result.items().isEmpty()) {
                gUtils.error("Dropped file(s) not recognized.");
                return;
            }
            if (result.items().size() > 1) {
                routeMultiple(result, gUtils);
                return;
            }
            final FileInspector.Item item = result.items().getFirst();
            final File f = item.file();
            final String name = f.getName().isEmpty() ? f.getPath() : f.getName(); // volume roots have no name
            // In Stream mode, image data comes from the streamed dataset: a session must never be restored from a drop
            if (plugin.isStreamMode() && item.kind().isSession()) {
                gUtils.error(GuiUtils.Text.htmlLines(GuiUtils.Text.escapeHtml(name) + " (" + item.kind().label() + ") cannot be imported in Stream mode.",
                        "Image data is provided by the streamed dataset."));
                return;
            }
            switch (item.kind()) {
                case UNREACHABLE -> gUtils.error(name + " could not be accessed in time. "
                        + "Is the drive or network share available?");
                case MISSING -> gUtils.error(name + " does not exist anymore.");
                case SESSION_DIR, SESSIONS_DIR -> {
                    // The Restore Session dialog lets users review what is restored
                    final HashMap<String, Object> inputs = new HashMap<>();
                    inputs.put("sessionDir", f);
                    new DynamicCmdRunner(RestoreSessionCmd.class, inputs).run();
                }
                case DIRECTORY -> {
                    // Counts are based on file names only: XML files are sniffed later, on import
                    final Map<FileInspector.Kind, Integer> found = item.contents();
                    final int swcs = found.getOrDefault(FileInspector.Kind.SWC, 0);
                    final int others = Stream.of(FileInspector.Kind.TRACES, FileInspector.Kind.JSON,
                            FileInspector.Kind.NDF, FileInspector.Kind.XML)
                            .mapToInt(k -> found.getOrDefault(k, 0)).sum();
                    if (swcs + others == 0) {
                        final String where = GuiUtils.Text.escapeHtml(name);
                        gUtils.error(item.entries() == 0 && !item.truncated()
                                ? GuiUtils.Text.htmlLines(where + " is empty.")
                                : item.hasDetails()
                                ? GuiUtils.Text.htmlLines("No reconstruction files found at the top level of " + where
                                        + ".", "Detected: " + GuiUtils.Text.escapeHtml(item.describe()) + ".")
                                : GuiUtils.Text.htmlLines("No reconstruction files found at the top level of " + where
                                        + "."));
                    } else if (gUtils.getConfirmation(GuiUtils.Text.htmlLines("Import reconstructions from '" + GuiUtils.Text.escapeHtml(name) + "' folder?",
                            "Detected: " + GuiUtils.Text.escapeHtml(item.describe()) + "."), "Import Folder?", "Yes. Continue", "Cancel")) {
                        // SWC-only folders use the multi-SWC importer, which offers extra options
                        new ImportAction((others == 0) ? ImportAction.SWC_DIR : ImportAction.RECONSTRUCTION_DIR, f).run();
                    }
                }
                case ROI_ZIP, ROI -> importDroppedRois(f, gUtils);
                case CSV -> importDroppedCsv(f, gUtils);
                case RECONSTRUCTION_ZIP -> {
                    // Contents are not listed (they are extracted on import): only reconstruction files are read
                    if (gUtils.getConfirmation(GuiUtils.Text.htmlLines("Import reconstructions from '"
                            + GuiUtils.Text.escapeHtml(name) + "' archive?", "Only reconstruction files (SWC, TRACES, etc.) "
                            + "in the archive are read."), "Import Archive?", "Yes. Continue", "Cancel")
                            && proceedWithImport()) {
                        importReconstructions(List.of(f), List.of(), "'" + name + "'", null);
                    }
                }
                case TRACES -> new ImportAction(ImportAction.TRACES, f).run();
                case SWC -> new ImportAction(ImportAction.SWC, f).run();
                case JSON -> new ImportAction(ImportAction.JSON, f).run();
                case NDF -> new ImportAction(ImportAction.NDF, f).run();
                case XML -> new ImportAction(ImportAction.NEUROLUCIDA, f).run();
                case IMAGE -> importDroppedImage(f, gUtils);
                default -> {
                    final String msg = GuiUtils.Text.escapeHtml(name) + " (" + item.kind().label()
                            + ") cannot be imported using drag-and-drop.";
                    gUtils.error(item.kind().isDataset() ? GuiUtils.Text.htmlLines(msg,
                            "Datasets (Imaris, BDV, N5, Zarr) can be dropped onto a BDV/BVV viewer window.")
                            : GuiUtils.Text.htmlLines(msg, IMPORT_ACTIONS_HINT));
                }
            }
        }

        // Max. number of files read by a single folder import
        private static final int MAX_FOLDER_IMPORT_FILES = 500;
        // Only accessed on the EDT
        private SwingWorker<List<Tree>, String> folderImport;

        // Imports the top-level reconstruction files of a folder (any format). The folder is listed and
        // the files are read in the background, so that the GUI is never blocked. Trees are then added
        // in a single step on the EDT
        private void importReconstructionFolder(final File dir) {
            importReconstructions(List.of(), List.of(dir), "the top level of '" + dir.getName() + "'", null);
        }

        // Imports reconstruction files and the top-level reconstruction files of folders. Everything is
        // read in the background. If something was imported, andThen (nullable) runs on the EDT
        private void importReconstructions(final List<File> inputFiles, final List<File> dirs, final String label,
                                           final Runnable andThen) {
            if (folderImport != null && !folderImport.isDone()) {
                guiError("A previous folder import is still running.");
                return;
            }
            if (importBlockedError()) return;
            showStatus("Reading " + label + "...", true);
            final int[] counts = new int[3]; // files read, files that failed, 1 if the file limit was exceeded
            folderImport = new SwingWorker<>() {

                @Override
                protected List<Tree> doInBackground() {
                    final List<File> files = new ArrayList<>(inputFiles);
                    for (final File dir : dirs) {
                        if (files.size() > MAX_FOLDER_IMPORT_FILES) break;
                        files.addAll(IOUtils.listTopLevelReconstructionFiles(dir, MAX_FOLDER_IMPORT_FILES + 1));
                    }
                    counts[2] = (files.size() > MAX_FOLDER_IMPORT_FILES) ? 1 : 0;
                    final int n = Math.min(files.size(), MAX_FOLDER_IMPORT_FILES);
                    final List<Tree> trees = new ArrayList<>();
                    for (int i = 0; i < n; i++) {
                        publish("Importing " + (i + 1) + "/" + n + ": " + files.get(i).getName());
                        try (sc.fiji.snt.util.CloseableIterator<Tree> inFile = Tree.streamFromFile(
                                files.get(i).getAbsolutePath())) {
                            // Archives are read entry by entry, so that progress is reported (and can be canceled)
                            final int before = trees.size();
                            while (!isCancelled() && inFile.hasNext()) {
                                trees.add(inFile.next());
                                if ((trees.size() - before) % 25 == 0) publish("Importing " + (i + 1) + "/" + n + ": "
                                        + files.get(i).getName() + " (" + (trees.size() - before) + " reconstructions)");
                            }
                            if (trees.size() == before) counts[1]++;
                        } catch (final RuntimeException ex) {
                            counts[1]++;
                            SNTUtils.log("Could not import " + files.get(i).getName() + ": " + ex.getMessage());
                        }
                        counts[0]++;
                    }
                    return trees;
                }

                @Override
                protected void process(final List<String> messages) {
                    showStatus(messages.getLast(), true);
                }

                @Override
                protected void done() {
                    try {
                        final List<Tree> trees = get();
                        trees.removeIf(tree -> tree == null || tree.isEmpty());
                        if (trees.isEmpty()) {
                            guiError("No valid reconstructions found in " + label + ".");
                            return;
                        }
                        // The user may have started a path while the files were being read
                        if (isBusy()) {
                            reportBusy();
                            return;
                        }
                        pathAndFillManager.addTreesTaggedByLabel(trees);
                        validateImgDimensions();
                        if (andThen != null) andThen.run();
                        final String msg = trees.size() + " reconstruction(s) imported from " + (counts[0] - counts[1])
                                + " file(s).";
                        if (counts[1] > 0 || counts[2] > 0) {
                            final List<String> lines = new ArrayList<>();
                            lines.add(msg);
                            if (counts[1] > 0) lines.add(counts[1] + " file(s) could not be read.");
                            if (counts[2] > 0) lines.add("More than " + MAX_FOLDER_IMPORT_FILES
                                    + " files were found: only the first " + MAX_FOLDER_IMPORT_FILES
                                    + " were imported.");
                            guiUtils.centeredMsg(GuiUtils.Text.htmlLines(lines.toArray(String[]::new)), "Folder Import");
                        } else {
                            showStatus(msg, true);
                        }
                    } catch (final InterruptedException | ExecutionException | CancellationException ex) {
                        SNTUtils.error("Folder import failed", ex);
                        guiError("Folder import failed. " + GuiUtils.consoleHint() + ".");
                    }
                }
            };
            folderImport.execute();
        }

        // Assigns ROIs to delineations, which are overwritten (after confirmation)
        private void importDroppedRois(final File file, final GuiUtils gUtils) {
            if (noPathsError()) return;
            if (!gUtils.getConfirmation("Import ROIs from " + file.getName() + " as delineations? "
                    + "Existing delineations will be overwritten.", "Import Delineations?", "Yes. Continue", "Cancel")) {
                return;
            }
            loadDroppedRois(List.of(file), file.getName(), gUtils);
        }

        // Reads ROIs in the background and assigns them to delineations. Confirmation is up to the caller
        private void loadDroppedRois(final List<File> files, final String label, final GuiUtils gUtils) {
            showStatus("Reading ROIs...", true);
            new SwingWorker<List<ij.gui.Roi>, Void>() {

                @Override
                protected List<ij.gui.Roi> doInBackground() {
                    final List<ij.gui.Roi> rois = new ArrayList<>();
                    for (final File file : files)
                        rois.addAll(sc.fiji.snt.analysis.RoiConverter.loadRois(file));
                    return rois;
                }

                @Override
                protected void done() {
                    try {
                        final List<ij.gui.Roi> rois = get();
                        if (rois == null || rois.isEmpty()) {
                            gUtils.error("No valid ROIs found in " + label + ".");
                            return;
                        }
                        final int assigned = delineationsManager.load(rois);
                        if (assigned < 1) {
                            gUtils.error("None of the " + rois.size() + " ROI(s) in " + label + " contain paths.");
                        } else {
                            showStatus(assigned + " of " + rois.size() + " ROI(s) assigned to existing paths", true);
                        }
                    } catch (final InterruptedException | ExecutionException | RuntimeException ex) {
                        SNTUtils.error("Import of ROIs failed", ex);
                        gUtils.error("Could not import ROIs from " + label + ". " + GuiUtils.consoleHint() + ".");
                    }
                }
            }.execute();
        }

        // Stream mode: installs a materialized region that was saved to a file. The file is read in the background
        private void importDroppedCrop(final File file, final GuiUtils gUtils) {
            if (importBlockedError()) return;
            showStatus("Reading " + file.getName() + "...", true);
            new SwingWorker<ImagePlus, Void>() {

                @Override
                protected ImagePlus doInBackground() {
                    return ImpUtils.open(file);
                }

                @Override
                protected void done() {
                    try {
                        final ImagePlus imp = get();
                        if (imp == null) {
                            gUtils.error("Could not open " + file.getName() + " as an image.");
                            return;
                        }
                        final SNT.MaterializedCrop crop;
                        try {
                            crop = plugin.cropFromImage(imp);
                        } catch (final IllegalArgumentException | IllegalStateException ex) {
                            gUtils.error(GuiUtils.Text.htmlLines(GuiUtils.Text.escapeHtml(file.getName()) + " cannot be used as a materialized region:",
                                    GuiUtils.Text.escapeHtml(String.valueOf(ex.getMessage())) + "."));
                            return;
                        }
                        if (gUtils.getConfirmation(GuiUtils.Text.htmlLines("Use " + GuiUtils.Text.escapeHtml(file.getName()) + " ("
                                + imp.getWidth() + "x" + imp.getHeight() + "x" + imp.getNSlices()
                                + ") as the materialized region?", "The current region (if any) will be replaced."),
                                "Import Region?", "Yes. Continue", "Cancel")) {
                            plugin.installMaterializedCrop(crop);
                            showStatus("Materialized region imported", true);
                        }
                    } catch (final InterruptedException | ExecutionException | RuntimeException ex) {
                        SNTUtils.error("Import of materialized region failed", ex);
                        gUtils.error("Could not import " + file.getName() + ". " + GuiUtils.consoleHint() + ".");
                    }
                }
            }.execute();
        }

        // On the Delineations tab a dropped image may be a labels image: ask. Elsewhere it is the main image
        private void importDroppedImage(final File file, final GuiUtils gUtils) {
            final boolean onDelineations = isTabSelected("Delineations");
            if (plugin.isStreamMode()) {
                // Image data comes from the streamed dataset: the only image that can be imported as such is a
                // materialized region saved by SNT. On the Delineations tab it may also be a labels image (which
                // must match the full volume, or the active region: see DelineationsManager)
                if (!onDelineations) {
                    importDroppedCrop(file, gUtils);
                    return;
                }
                final String labels = "Labels image (delineations)";
                final String crop = "Materialized region" + (plugin.isMaterializedCrop() ? " (replaces current)" : "");
                final String choice = gUtils.getChoice("Open " + file.getName() + " as:", "Open Image",
                        new String[] { labels, crop }, labels);
                if (choice == null) return;
                if (labels.equals(choice)) delineationsManager.importLabelImageFile(file);
                else importDroppedCrop(file, gUtils);
                return;
            }
            if (!onDelineations) {
                new ImportAction(ImportAction.IMAGE, file).run();
                return;
            }
            final String labels = "Labels image (delineations)";
            final String main = "Main image (tracing)";
            final String choice = gUtils.getChoice("Open " + file.getName() + " as:", "Open Image",
                    new String[] { labels, main }, labels);
            if (choice == null) return;
            if (labels.equals(choice)) delineationsManager.importLabelImageFile(file);
            else new ImportAction(ImportAction.IMAGE, file).run();
        }

        // CSV files may hold seed points or bookmarks: ask. The active tab is the default choice
        private void importDroppedCsv(final File file, final GuiUtils gUtils) {
            final String seeds = "Seed points";
            final String bookmarks = "Bookmarks";
            final boolean onBookmarks = isTabSelected("Bookmarks");
            final String choice = gUtils.getChoice("Import " + file.getName() + " as:", "Import CSV",
                    new String[] { seeds, bookmarks }, onBookmarks ? bookmarks : seeds);
            if (choice == null) return;
            final boolean asSeeds = seeds.equals(choice);
            final JTabbedPane tp = getJTabbedPaneAddedToContentPane();
            if (tp != null) {
                final int idx = tp.indexOfTab(asSeeds ? "Seeds" : "Bookmarks");
                if (idx >= 0) tp.setSelectedIndex(idx);
            }
            if (asSeeds) seedManager.importDroppedCsv(file);
            else resolveActiveBookmarkManager().importDroppedCsv(file);
        }

        // Several items: reconstructions (files and folders), at most one image, and ROIs are combined.
        // Anything else (sessions, CSVs, datasets, unknown items) must be dropped on its own. Confirmed once.
        // Order: image, reconstructions, ROIs (delineations need the paths to exist)
        private void routeMultiple(final FileInspector.Result result, final GuiUtils gUtils) {
            final List<File> recFiles = new ArrayList<>();
            final List<File> dirs = new ArrayList<>();
            final List<File> rois = new ArrayList<>();
            // Two kinds of problems: items that SNT's window cannot import at all (e.g., datasets), and
            // items that can only be imported on their own (e.g., sessions, or CSV files, which need a prompt)
            final List<String> unsupported = new ArrayList<>();
            final List<String> aloneOnly = new ArrayList<>();
            boolean datasets = false;
            final List<File> images = new ArrayList<>();
            for (final FileInspector.Item item : result.items()) {
                final File f = item.file();
                final FileInspector.Kind kind = item.kind();
                if (plugin.isStreamMode() && (kind.isSession() || kind == FileInspector.Kind.IMAGE)) {
                    aloneOnly.add(f.getName());
                    continue;
                }
                switch (kind) {
                    case TRACES, SWC, JSON, NDF, XML, RECONSTRUCTION_ZIP -> recFiles.add(f);
                    case DIRECTORY -> {
                        if (item.hasReconstructions()) dirs.add(f);
                        else unsupported.add(f.getName());
                    }
                    case ROI_ZIP, ROI -> rois.add(f);
                    case IMAGE -> images.add(f);
                    case SESSION_DIR, SESSIONS_DIR, CSV -> aloneOnly.add(f.getName());
                    default -> {
                        unsupported.add(f.getName());
                        datasets |= kind.isDataset();
                    }
                }
            }
            final boolean tooManyImages = images.size() > 1;
            if (!unsupported.isEmpty() || !aloneOnly.isEmpty() || tooManyImages) {
                final boolean nothingLeft = recFiles.isEmpty() && dirs.isEmpty() && rois.isEmpty() && images.isEmpty();
                final List<String> lines = new ArrayList<>();
                lines.add(nothingLeft ? "None of the dropped items can be imported:"
                        : "Some of the dropped items cannot be imported:");
                if (!unsupported.isEmpty())
                    lines.add("&bull; " + GuiUtils.Text.summarize(unsupported) + ": not supported here.");
                if (!aloneOnly.isEmpty())
                    lines.add("&bull; " + GuiUtils.Text.summarize(aloneOnly) + ": must be dropped on their own.");
                if (tooManyImages)
                    lines.add("&bull; " + images.size() + " images: only one image can be opened at a time.");
                if (datasets) lines.add("Datasets (Imaris, BDV, N5, Zarr) can be dropped onto a BDV/BVV viewer window.");
                if (!unsupported.isEmpty() && !datasets) {
                    lines.add("");
                    lines.add(IMPORT_ACTIONS_HINT);
                }
                gUtils.error(GuiUtils.Text.htmlLines(lines.toArray(String[]::new)));
                return;
            }
            // ROIs are assigned to existing paths: without imported reconstructions, paths must already exist
            if (!rois.isEmpty() && recFiles.isEmpty() && dirs.isEmpty() && images.isEmpty() && noPathsError()) return;
            final File image = images.isEmpty() ? null : images.getFirst();
            final List<String> prompt = new ArrayList<>(List.of("Import all dropped items?",
                    "Detected: " + GuiUtils.Text.escapeHtml(result.describe()) + "."));
            if (!rois.isEmpty()) prompt.add("Existing delineations will be overwritten.");
            if (!gUtils.getConfirmation(GuiUtils.Text.htmlLines(prompt.toArray(String[]::new)), "Import Items?", "Yes. Continue",
                    "Cancel")) {
                return;
            }
            // The image import asks for permission on its own
            if (image == null && (!recFiles.isEmpty() || !dirs.isEmpty()) && !proceedWithImport()) return;
            final File img = image;
            final Runnable roiStep = rois.isEmpty() ? null : () -> loadDroppedRois(rois, "the dropped ROI file(s)", gUtils);
            final Runnable rest = () -> {
                if (!recFiles.isEmpty() || !dirs.isEmpty()) {
                    importReconstructions(recFiles, dirs, "dropped items", roiStep);
                } else if (roiStep != null) {
                    roiStep.run();
                }
            };
            // The image is loaded asynchronously, and (re)initializes SNT: wait for it
            if (img != null) new ImportAction(ImportAction.IMAGE, img).then(rest).run();
            else rest.run();
        }
    }

    private void revertFromBackup() {
        final List<File> copies = SNTUtils.getBackupCopies(plugin.getPrefs().getBackupDir()); // list never null
        if (copies.isEmpty()) {
            error("No time-stamped backups seem to exist. Please create one first.");
            return;
        }
        final HashMap<String, File> map = new HashMap<>(copies.size());
        copies.forEach(cp -> map.put(SNTUtils.extractReadableTimeStamp(cp), cp));
        final String[] choices = map.keySet().toArray(new String[0]);
        final String choice = guiUtils.getChoice("Select timepoint for restore (current unsaved changes will be lost):",
                "Revert to Saved State...", choices, choices[0]);
        if (choice == null)
            return; // user pressed cancel
        plugin.loadTracesFile(map.get(choice));
        final File mainFile = plugin.getPrefs().getAutosaveFile();
        if (SNTUtils.fileAvailable(mainFile) && guiUtils.getConfirmation(
                "Data restored from snapshot backup. Shall this state now be saved to the main file, overriding its contents? "
                        + "Alternatively, you can dismiss this prompt and save data manually later on.",
                "Data Restored. Override Main File?", "Yes. Override main file.", "No. Do nothing.")) {
            saveToXML(mainFile, false);
        }
    }

    protected void saveTracingsAndOpenSiblingImage(final boolean next) {
        if (!accessToValidImagePlus()) {
            noValidImagePlusError();
            return;
        }
        // Determine current image file
        final ImagePlus imp = plugin.getImagePlus();
        if (imp == null || imp.getOriginalFileInfo() == null) {
            error("Current image has no associated file. Please save the image first.");
            return;
        }
        final File currentFile = new File(imp.getOriginalFileInfo().directory, imp.getOriginalFileInfo().fileName);
        if (!currentFile.exists()) {
            error("Could not determine location of current image file.");
            return;
        }
        final List<String> extensions = plugin.getPrefs().getNextImgExtensions();
        final File dir = currentFile.getParentFile();
        // Collect and sort image files in the same directory
        final File[] siblings = dir.listFiles(f -> {
            if (!f.isFile()) return false;
            final String name = f.getName().toLowerCase();
            return extensions.stream().anyMatch(name::endsWith);
        });
        if (siblings == null || siblings.length == 0) {
            error("No image files found in " + dir.getAbsolutePath());
            return;
        }
        // Explicit alphabetical sort: in APFS filesystems etc., order is not reliable (hash sorting)
        Arrays.sort(siblings, Comparator.comparing(f -> f.getName().toLowerCase()));

        // Find current index
        int idx = -1;
        for (int i = 0; i < siblings.length; i++) {
            if (siblings[i].getName().equals(currentFile.getName())) {
                idx = i;
                break;
            }
        }
        if (idx == -1) {
            error("Could not locate current image in folder listing.");
            return;
        }
        final int targetIdx = next ? idx + 1 : idx - 1;
        if (targetIdx < 0 || targetIdx >= siblings.length) {
            error((next ? "No next" : "No previous") + " image in folder. Current image is the " +
                    (next ? "last." : "first."));
            return;
        }

        // Save tracings alongside current image (same directory, same name stem, .traces extension)
        final File targetFile = siblings[targetIdx];
        if (pathAndFillManager.size() > 0) {
            final File tracesFile = SNTUtils.getUniquelySuffixedFile(currentFile, ".traces");
            if (!saveToXML(tracesFile, false)) {
                if (!guiUtils.getConfirmation(
                        "Tracings could not be saved. Proceed to next image anyway?",
                        "Save Failed")) {
                    return;
                }
            }
        }
        // Reset and load next image
        plugin.getPrefs().setTemp("ignore-close-" + imp.getID(), true);
        plugin.getPrefs().setAutosaveFile(null);
        new ImportAction(ImportAction.IMAGE, targetFile).run();
    }

    protected void saveToXML(final boolean timeStampedCopy) {
        if (noPathsError() || notReadyToSaveError()) return; // do not create empty files
        if (timeStampedCopy) {
            if (getOrPromptForWorkspace() == null) {
                return;
            }
            final File backupDir = getPrefs().getBackupDir();
            if (backupDir == null || !backupDir.exists()) {
                error("Backup cancelled: No workspace configured/backup folder not found.");
                return;
            }
            final String suffix = SNTUtils.getTimeStamp();
            final String fName = plugin.getImageFilenamePrefix();
            final File targetFile = new File(backupDir, fName + "_" + suffix + ".traces");
            try {
                pathAndFillManager.writeXML(targetFile.getAbsolutePath(), plugin.getPrefs().isSaveCompressedTraces());
                plugin.discreteMsg("Backup added to workspace...");
            } catch (final IOException e) {
                error("Backup could not be saved: " + e);
                SNTUtils.error("Backup could not be saved", e);
            }
            return;
        }
        File targetFile = plugin.getPrefs().getAutosaveFile();
        boolean successfull = false;
        try {
            if (targetFile == null || !targetFile.exists() || !targetFile.canWrite()) {
                targetFile = saveFile("Save Traces As...", null, "traces");
            }
            if (targetFile != null)
                successfull = saveToXML(targetFile, true);
        } catch (final SecurityException ignored) {
            // do nothing
        }
        if (successfull) {
            SNTUtils.log(String.format("Saved to %s...", targetFile.getName()));
            plugin.discreteMsg(String.format("Saved to %s...", targetFile.getName()));
            plugin.getPrefs().setTemp(SNTPrefs.AUTOSAVE_KEY, targetFile.getAbsolutePath());
        } else {
            error("File could not be saved! Please use File> menu instead.");
        }
    }

    protected boolean saveToXML(final File file, final boolean promptForNodeValuesExport) {
        if (noPathsError()) return false; // do not create empty files
        if (promptForNodeValuesExport) promptForNodeValuesExport();
        warnOnOrphanedFittedPaths();
        showStatus("Saving traces to " + file.getAbsolutePath(), false);

        final int preSavingState = currentState;
        changeState(SAVING);
        try {
            pathAndFillManager.writeXML(file.getAbsolutePath(), plugin.getPrefs().isSaveCompressedTraces());
            plugin.setUnsavedChanges(false);
        } catch (final IOException ioe) {
            showStatus("Saving failed.", true);
            guiError(String.format("File could not be saved: %s. %s.", ioe.getMessage(), GuiUtils.consoleHint()));
            changeState(preSavingState);
            plugin.setUnsavedChanges(true);
            SNTUtils.error(ioe);
            return false;
        }
        changeState(preSavingState);
        showStatus("Saving completed.", true);
        return true;
    }

    private void promptForNodeValuesExport() {
        if (plugin.getPrefs().getTemp("nv-export-nag", true)
                && pathAndFillManager.getPaths().stream().anyMatch(Path::hasNodeValues)) {
            plugin.getPrefs().setTemp("nv-export-nag", false);
            final String[] choices = new String[]{
                    "Discard. Ensure file size remains small",
                    "Store and reapply computed tags on file load"};
            final String choice = guiUtils.getChoice("An analysis routine has tagged path nodes with " +
                            "computation values. Typically, this type of data is not critical and can be recreated. " +
                            "How would you like to handle this extra data? " +
                            "<br> NB: This dialog is displayed only once. Dismissing it defaults choice to '<i>Store</i>'.",
                    "Store Computed Data?", choices, choices[0]);
            if (choices[0].equals(choice))
                pathAndFillManager.getPaths().forEach(path -> path.setNodeValues(null));
        }
    }

    /**
     * Repairs any "phantom" fitted paths (see {@link PathAndFillManager#repairPhantomFittedPaths()})
     * and warns (once, with a permanent opt-out) if one or more of the remaining paths about to be
     * saved are "orphaned" fitted paths (see {@link PathAndFillManager#getOrphanedFittedPaths()}):
     * fitted versions whose un-fitted original was never registered in this session, typically
     * because the data was loaded through a route that substitutes the fitted flavor in place of
     * the raw one before registration. Saving such a path writes a {@code fittedversionof}
     * reference to a path ID that is not present anywhere in the saved file -- its pre-fit
     * geometry cannot be recovered by reloading it.
     */
    private void warnOnOrphanedFittedPaths() {
        final int repaired = pathAndFillManager.repairPhantomFittedPaths();
        if (repaired > 0) {
            guiUtils.centeredMsg(String.format(
                    "%d path(s) loaded from a previous session were fitted versions whose "
                    + "raw/unfitted original could not be found (likely from a corrupted or "
                    + "hand-edited traces file). They have been converted into ordinary, "
                    + "standalone paths so the file can be saved normally.", repaired),
                    "Corrupted Fitted Path(s) Repaired");
        }
        final boolean nag = plugin.getPrefs().getTemp("orphanedFitted-nag", true);
        if (!nag) return;
        final int n = pathAndFillManager.getOrphanedFittedPaths().size();
        if (n == 0) return;
        final Boolean prompt = guiUtils.getPersistentWarning(String.format(
                        "Reminder: %d fitted path(s) being saved have no un-fitted original registered in "
                        + "this session (their pre-fit geometry is not available). The saved file will "
                        + "reference that missing original by ID, and will not fully restore the fitted "
                        + "relationship if reloaded.<br>Re-import from the source file instead if the raw, "
                        + "un-fitted trace is needed.", n),
                "Possible Loss of Pre-Fit Geometry");
        if (prompt != null) // do nothing if user dismissed the dialog
            plugin.getPrefs().setTemp("orphanedFitted-nag", !prompt);
    }

    private void warnOnPossibleAnnotationLoss() {
        final boolean nag = plugin.accessToValidImageData() && plugin.getPrefs().getTemp("markerLoss-nag", true);
        if (nag && pathAndFillManager.getPaths().stream().anyMatch(p -> p.getSpineOrVaricosityCount() > 1)) {
            final Boolean prompt = guiUtils.getPersistentWarning(
                    "Reminder: Multipoint ROIs marking spines or varicosities along neurites are not "
                            + "saved by SNT. Those should be saved independently, either by:<ul>"
                            + "<li>Using the File> Save Session... command</li>"
                            + "<li>Storing the ROIs in the image overlay and saving the image as TIFF</li>"
                            + "<li>Using ROI Manager's <i>Save</i> command</li></ul>",
                    "Possible Loss of ROI Markers");
            if (prompt != null) // do nothing if user dismissed the dialog
                plugin.getPrefs().setTemp("markerLoss-nag", !prompt);
        }
    }

    protected boolean saveAllPathsToSwc(final String filePath) {
        return saveAllPathsToSwc(filePath, null);
    }

    protected boolean saveAllPathsToSwc(final String filePath, final String commonFileHeader) {
        final Path[] primaryPaths = pathAndFillManager.getPathsStructured();
        final int n = primaryPaths.length;
        final String prefix = SNTUtils.stripExtension(filePath);
        final StringBuilder errorMessage = new StringBuilder();
        for (int i = 0; i < n; ++i) {
            final File swcFile = pathAndFillManager.getSWCFileForIndex(prefix, i);
            if (swcFile.exists())
                errorMessage.append(swcFile.getAbsolutePath()).append("<br>");
        }
        if (!errorMessage.isEmpty()) {
            errorMessage.insert(0, "The following file(s) would be overwritten:<br>");
            errorMessage.append("<b>Overwrite?</b>");
            if (!guiUtils.getConfirmation(errorMessage.toString(), "Overwrite SWC files?"))
                return false;
        }
        SNTUtils.log("Exporting paths... " + prefix);
        return pathAndFillManager.exportAllPathsAsSWC(primaryPaths, filePath, commonFileHeader);
    }

    private final class ImportAction {

        private static final int TRACES = 0;
        private static final int SWC = 1;
        private static final int SWC_DIR = 2;
        private static final int JSON = 3;
        private static final int IMAGE = 4;
        private static final int ANY_RECONSTRUCTION = 5;
        private static final int DEMO = 6;
        private static final int AUTO_TRACE_BINARY_IMAGE = 7;
        private static final int AUTO_TRACE_GRAYSCALE_IMAGE = 8;
        private static final int AUTO_TRACE_GRAYSCALE_MULTI = 12;
        private static final int NDF = 9;
        private static final int IMAGE_CLIPBOARD = 10;
        private static final int NEUROLUCIDA = 11;
        private static final int URL = 13;
        private static final int RECONSTRUCTION_DIR = 14;

        private final int type;
        private File file;
        private Runnable afterImage; // optional. Run on the EDT once an IMAGE import has finished

        private ImportAction(final int type, final File file) {
            this.type = type;
            this.file = file;
        }

        private ImportAction then(final Runnable r) {
            this.afterImage = r;
            return this;
        }

        private void run() {
            if (importBlockedError()) return;
            final HashMap<String, Object> inputs = new HashMap<>();
            final int priorState = currentState;
            switch (type) {
                case AUTO_TRACE_BINARY_IMAGE, AUTO_TRACE_GRAYSCALE_IMAGE, AUTO_TRACE_GRAYSCALE_MULTI -> {
                    // Skip proceed() prompt: these commands export to disk by
                    // default and do not necessarily affect current paths
                    if (plugin.isSecondaryDataAvailable()) {
                        flushSecondaryDataPrompt();
                    }
                    final Class<? extends Command> cls;
                    if (type == AUTO_TRACE_BINARY_IMAGE) {
                        cls = BinaryTracerFileCmd.class;
                    } else if (type == AUTO_TRACE_GRAYSCALE_MULTI) {
                        cls = GWDTMultiSomaFileCmd.class;
                    } else {
                        cls = GWDTTracerFileCmd.class;
                    }
                    (new DynamicCmdRunner(cls, inputs, RUNNING_CMD)).run();
                }
                case DEMO -> {
                    if (!proceed()) return;
                    if (plugin.isSecondaryDataAvailable()) {
                        flushSecondaryDataPrompt();
                    }
                    final DemoRunner demoRunner = new DemoRunner(SNTUI.this, plugin);
                    if (file != null) { // recorded command
                        try {
                            demoRunner.load(file.getName()); // resolves label or legacy/bare id
                            return;
                        } catch (final IllegalArgumentException ex) {
                            throw new IllegalArgumentException("Invalid recorded option " + ex.getMessage());
                        }
                    }
                    final Demo choice = demoRunner.getChoice();
                    if (choice == null) {
                        changeState(priorState);
                        showStatus(null, true);
                        return;
                    }
                    // Suppress the 'auto-tracing' prompt for this image. This
                    // will be reset once SNT initializes with the new data
                    plugin.getPrefs().setTemp("autotracing-prompt-armed", false);
                    choice.load(); // will reset UI
                }
                case IMAGE, IMAGE_CLIPBOARD -> {
                    if (!proceed()) return;
                    if (plugin.isSecondaryDataAvailable()) {
                        flushSecondaryDataPrompt();
                    }
                    inputs.put("file", (IMAGE == type) ? file : null);
                    inputs.put("clipboard", IMAGE_CLIPBOARD == type);
                    final DynamicCmdRunner imgRunner = new DynamicCmdRunner(OpenDatasetCmd.class, inputs, LOADING);
                    imgRunner.run();
                    if (afterImage != null) imgRunner.whenDone(afterImage);
                }
                case JSON -> {
                    if (!proceed()) return;
                    if (file != null) inputs.put("file", file);
                    (new DynamicCmdRunner(JSONImporterCmd.class, inputs, LOADING)).run();
                }
                case NDF -> {
                    if (!proceed()) return;
                    if (file != null) inputs.put("file", file);
                    (new DynamicCmdRunner(NDFImporterCmd.class, inputs, LOADING)).run();
                }
                case NEUROLUCIDA -> {
                    if (!proceed()) return;
                    if (file == null)
                        file = openReconstructionFile("xml");
                    if (file == null) return;
                    changeState(LOADING);
                    try {
                        final NeurolucidaImporter importer = new NeurolucidaImporter(file);
                        final Collection<Tree> importedTrees = importer.getTrees();
                        importedTrees.forEach(tree -> pathAndFillManager.addTree(tree, tree.getLabel()));
                        final boolean succeed = importedTrees.stream().anyMatch(tree -> tree != null && !tree.isEmpty());
                        if (succeed) {
                            validateImgDimensions();
                            // Load markers as bookmarks
                            final List<double[]> mPts = importer.getMarkerPoints();
                            if (!mPts.isEmpty()) {
                                final boolean hasExisting = bookmarkManager.hasBookmarks();
                                if (hasExisting && !guiUtils.getConfirmation(
                                        "Existing bookmarks will be replaced by " + mPts.size()
                                        + " marker(s) from the imported file. Proceed?",
                                        "Replace Bookmarks?")) {
                                    // User declined: skip marker import
                                } else {
                                    if (hasExisting) bookmarkManager.reset();
                                    final List<String> mLabels = importer.getMarkerLabels();
                                    final List<Color> mColors = importer.getMarkerColors();
                                    for (int mi = 0; mi < mPts.size(); mi++) {
                                        final double[] mp = mPts.get(mi);
                                        bookmarkManager.add(mLabels.get(mi),
                                                List.of(new double[]{mp[0], mp[1], mp[2], 1, 1}),
                                                mColors.get(mi));
                                    }
                                    showStatus(mPts.size() + " marker(s) loaded as bookmarks", true);
                                }
                            }
                        } else {
                            guiError("No valid tree data found in the Neurolucida file.");
                        }
                    } catch (final IOException ex) {
                        guiError("Failed to import Neurolucida file: " + ex.getMessage());
                    }
                    changeState(priorState);
                }
                case SWC_DIR -> {
                    if (!proceed()) return;
                    if (file != null) inputs.put("dir", file);
                    (new DynamicCmdRunner(MultiSWCImporterCmd.class, inputs, LOADING)).run();
                }
                case RECONSTRUCTION_DIR -> {
                    if (!proceed()) return;
                    if (file != null) dropHandler.importReconstructionFolder(file);
                }
                case URL -> {
                    if (!proceed()) return;
                    final String url = guiUtils.getString(
                            "URL of the reconstruction file to import (SWC, TRACES, JSON, NDF, Neurolucida; "
                                    + "a .zip archive of several such files is also accepted):",
                            "Import from URL...", "https://");
                    if (url == null || url.isBlank()) return;
                    changeState(LOADING);
                    boolean succeed = false;
                    try {
                        // Tree.listFromFile() already handles remote URLs directly
                        final Collection<Tree> importedTrees = Tree.listFromFile(url);
                        importedTrees.forEach(tree -> pathAndFillManager.addTree(tree, tree.getLabel()));
                        succeed = importedTrees.stream().anyMatch(tree -> tree != null && !tree.isEmpty());
                        if (succeed && recorder != null)
                            recorder.recordComment("Detected option: \"" + url + "\"");
                        else if (!succeed)
                            guiError("No internet connection or no valid reconstruction(s) found at the specified URL.");
                    } catch (final IllegalArgumentException ex) {
                        guiError("Could not load data from URL: " + ex.getMessage());
                    }
                    if (succeed) validateImgDimensions();
                    changeState(priorState);
                }
                case TRACES, SWC, ANY_RECONSTRUCTION -> {
                    if (!proceed()) return;
                    boolean succeed = false;
                    changeState(LOADING);
                    if (type == SWC) {
                        succeed = loadSWCFile(file);
                    } else if (type == TRACES) {
                        // reset bounding box & spacings of display canvas(es) (if any)
                        // Stream mode has no classic ImagePlus canvas, so accessToValidImagePlus() is always
                        // false there; excluding it here avoids wiping the streamed/BDV-backed image data via
                        // closeAndResetAllPanes() (see accessToValidImageData())
                        if (!accessToValidImagePlus() && !plugin.isStreamMode()) plugin.closeAndResetAllPanes();
                        succeed = plugin.loadTracesFile(file);
                        getPrefs().setAutosaveFile(file);
                    } else {
                        if (file == null)
                            file = openReconstructionFile(null);
                        if (file != null)
                            succeed = plugin.loadTracings(file);
                    }
                    if (succeed)
                        validateImgDimensions();
                    changeState(priorState);
                }
                default -> throw new IllegalArgumentException("Unknown action");
            }
            if (file != null && recorder != null)
                recorder.recordComment("Detected option: \"" + file.getAbsolutePath() + "\"");

        }

        private boolean proceed() {
            return proceedWithImport();
        }
    }

    // Asks for permission to proceed if there are unsaved paths. Shared by all imports, including drag-and-drop
    private boolean proceedWithImport() {
        return !plugin.isUnsavedChanges() || guiUtils.getConfirmation(
                "There are unsaved paths. Do you really want to load new data?", "Proceed with Import?");
    }

    private boolean loadSWCFile(final File file) {
        final SWCImportDialog importDialog = new SWCImportDialog(this, file, plugin.getWorldOriginOffset());
        if (importDialog.succeeded()) {
            final File f = importDialog.getFile();
            final double[] offsets = importDialog.getOffsets();
            final double[] scales = importDialog.getScalingFactors();
            final boolean success = pathAndFillManager.importSWC(f.getAbsolutePath(),
                    importDialog.isAssumePixelCoordinates(),
                    offsets[0], offsets[1], offsets[2], scales[0], scales[1], scales[2], scales[3],
                    importDialog.isReplacePaths());
            if (!success)
                guiError(f.getAbsolutePath() + " does not seem to contain valid SWC data.");
            return success;
        }
        return false;
    }

    private void flushSecondaryDataPrompt() {
        if (!plugin.getUI().askUserConfirmation || !plugin.getPrefs().getTemp("flushsec", true))
            return;
        final boolean[] options = guiUtils.getConfirmationAndOption(
                "A secondary image is currently cached. Reloading a changed image or a different CT position " +
                        "may force the secondary image to be out-of-sync. Would you like to flush the secondary image now?",
                "Flush Secondary Layer?",
                "Do not remind me again about this",
                true, new String[] { "Yes. Flush", "No. Leave As Is"});
        if (options != null && options[0])
            plugin.flushSecondaryData();
        plugin.getPrefs().setTemp("flushsec", options !=null && !options[1]);
    }

    private JMenuItem getImportActionMenuItem(final int type) {
        final JMenuItem jmi = (type == ImportAction.IMAGE) ? GuiUtils.MenuItems.fromFileImage()
                : new JMenuItem(InternalUtils.getImportActionName(type));
        jmi.addActionListener(e -> new ImportAction(type, null).run());
        if (List.of(ImportAction.IMAGE, ImportAction.DEMO, ImportAction.IMAGE_CLIPBOARD).contains(type))
            jmi.setEnabled(!plugin.isStreamMode());
        return jmi;
    }

    public ScriptRecorder getRecorder(final boolean createIfNeeded) {
        if (recorder == null && createIfNeeded) {
            recorder = new ScriptRecorder();
            commandFinder.setRecorder(recorder);
            recorder.addWindowListener(new WindowAdapter() {
                @Override
                public void windowClosed(final WindowEvent e) {
                    recorder = null;
                    commandFinder.setRecorder(null);
                }
            });
        }
        return recorder;
    }

}
