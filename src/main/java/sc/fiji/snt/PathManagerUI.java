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

import com.jidesoft.swing.Searchable;
import ij.ImagePlus;
import ij.gui.Roi;
import ij.measure.Calibration;
import net.imagej.ImageJ;
import net.imagej.lut.LUTService;
import org.scijava.command.Command;
import org.scijava.command.CommandModule;
import org.scijava.command.CommandService;
import org.scijava.display.DisplayService;
import org.scijava.prefs.PrefService;
import org.scijava.table.TableDisplay;
import org.scijava.util.ColorRGB;
import sc.fiji.snt.analysis.*;
import sc.fiji.snt.gui.*;
import sc.fiji.snt.gui.cmds.*;
import sc.fiji.snt.io.SWCExportException;
import sc.fiji.snt.plugin.*;
import sc.fiji.snt.tracing.auto.SomaUtils;
import sc.fiji.snt.util.*;
import sc.fiji.snt.viewer.AbstractBigViewer;

import javax.swing.Timer;
import javax.swing.*;
import javax.swing.event.TreeSelectionEvent;
import javax.swing.event.TreeSelectionListener;
import javax.swing.tree.*;
import java.awt.*;
import java.awt.event.*;
import java.io.File;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;


/**
 * Implements the <i>Path Manager</i> Dialog.
 *
 * @author Tiago Ferreira
 */
public class PathManagerUI extends JDialog implements PathAndFillListener,
        TreeSelectionListener
{

    static { net.imagej.patcher.LegacyInjector.preinit(); } // required for _every_ class that imports ij. classes

    private static final long serialVersionUID = 1L;
    private static final String FIT_URI = "https://imagej.net/plugins/snt/manual#refinefit";
    private static final String SYM_MARKER = "M:"; //"\uD83D\uDD88"; // not displayed in macOS
    private static final String SYM_RADIUS = "MR:"; //"\u25CB";
    private static final String SYM_LENGTH = "L:";//"\uD800\uDCB3"; // not displayed in macOS
    private static final String SYM_TREE = "ID:"; //"\uD800\uDCB7"; // not displayed in macOS
    private static final String SYM_ORDER ="ORD:"; //"\uD800\uDC92"; // not displayed in macOS
    private static final String SYM_CHILDREN = "NC:";
    private static final String SYM_ANGLE ="DEG:";

    // Pre-compiled patterns for tag operations (avoid repeated regex compilation)
    private static final Pattern CHANNEL_TAG_PATTERN = Pattern.compile(" ?\\[Ch:\\d+]");
    private static final Pattern FRAME_TAG_PATTERN = Pattern.compile(" ?\\[T:\\d+]");
    private static final Pattern SLICE_TAG_PATTERN = Pattern.compile(" ?\\[Z:\\d+]");
    private static final Pattern TREE_TAG_PATTERN = Pattern.compile(" ?\\[" + SYM_TREE + ".*]");
    private static final Pattern CHILDREN_TAG_PATTERN = Pattern.compile(" ?\\[" + SYM_CHILDREN + "\\d+]");
    private static final Pattern ANGLE_TAG_PATTERN = Pattern.compile(" ?\\[" + SYM_ANGLE + "\\d+.\\d+]|\\[" + SYM_ANGLE + "NaN]");
    private static final Pattern ORDER_TAG_PATTERN = Pattern.compile(" ?\\[" + SYM_ORDER + "\\d+]");
    private static final Pattern LENGTH_TAG_PATTERN = Pattern.compile(" ?\\[" + SYM_LENGTH + "\\d+\\.?\\d+\\s?.+\\w+]");
    private static final Pattern RADIUS_TAG_PATTERN = Pattern.compile(" ?\\[" + SYM_RADIUS + "\\d+\\.?\\d+\\s?.+\\w+]");
    private static final Pattern MARKER_TAG_PATTERN = Pattern.compile(" ?\\[" + SYM_MARKER + "\\d+]");

    private final HelpfulJTree tree;
    private final JScrollPane treeScrollPane;
    private final SNT plugin;
    private final PathAndFillManager pathAndFillManager;
    private SNTTable table;
    private MeasureUI measureUI;

    // --- Arbor navigation toolbar ---
    private final NavigationToolBar navToolbar;
    private HelpfulTreeModel fullTreeModel; // full, unfiltered model for the tree

    protected static final String TABLE_TITLE = "SNT Measurements";
    protected final GuiUtils guiUtils;
    private final JMenuBar menuBar;
    private final JMenu swcTypeMenu;
    private final JMenu tagsMenu;
    private final ProofReadingTagsToolBar proofReadingToolBar;
    private ButtonGroup swcTypeButtonGroup;
    private final ColorMenu colorMenu;
    private FitHelper fittingHelper;
    private MultiSpectralRefineHelper multiSpectralRefineHelper;
    private AStarRefineHelper aStarRefineHelper;
    private final PathManagerUISearchableBar searchableBar;

    /**
     * Instantiates a new Path Manager Dialog.
     *
     * @param plugin the {@link SNT} instance to be associated
     *               with this Path Manager. It is assumed that its {@link SNTUI} is
     *               available.
     */
    public PathManagerUI(final SNT plugin) {

        super(plugin.getUI(), "Path Manager");
        getRootPane().putClientProperty("JRootPane.menuBarEmbedded", false);
        this.plugin = plugin;
        guiUtils = new GuiUtils(this);
        pathAndFillManager = plugin.getPathAndFillManager();
        pathAndFillManager.addPathAndFillListener(this);

        tree = new HelpfulJTree();
        tree.setVisibleRowCount(30);
        tree.setDoubleBuffered(true);
        tree.addTreeSelectionListener(this);
        SNTUI.InternalUtils.addHoldToToggleKeyListener(tree, plugin);

        proofReadingToolBar = new ProofReadingTagsToolBar();
        add(proofReadingToolBar, BorderLayout.PAGE_START);

        final JScrollPane scrollPane = new JScrollPane();
        treeScrollPane = scrollPane;
        scrollPane.getViewport().add(tree);
        navToolbar = new NavigationToolBar(tree);
        final JPanel treePanel = new JPanel(new BorderLayout());
        treePanel.add(navToolbar, BorderLayout.NORTH);
        treePanel.add(scrollPane, BorderLayout.CENTER);
        add(treePanel, BorderLayout.CENTER);

        // Search Bar TreeSearchable
        searchableBar = new PathManagerUISearchableBar(this);

        // Create all the menu items:
        final MultiPathActionListener multiPathListener = new MultiPathActionListener();
        final SinglePathActionListener singlePathListener = new SinglePathActionListener(multiPathListener);

        GuiUtils.Windows.removeIcon(this);
        menuBar = new JMenuBar();
        setJMenuBar(menuBar);

        final JMenu editMenu = new JMenu("Edit");
        menuBar.add(editMenu);
        editMenu.add(getDeleteMenuItem(multiPathListener));
        editMenu.add(getDuplicateMenuItem(singlePathListener));
        editMenu.add(getRenameMenuItem(singlePathListener));

        GuiUtils.MenuItems.addSeparator(editMenu, "Connectivity:", "https://imagej.net/plugins/snt/manual#auto-connect");
        JMenuItem jmi = new JMenuItem(MultiPathActionListener.AUTO_CONNECT_CMD, IconFactory.menuIcon(IconFactory.GLYPH.MAGIC));
        jmi.setToolTipText("<HTML>Connects 2 paths (parent-child) at an inferred fork point.<br>" +
                "Suggests parent based on path properties.");
        jmi.addActionListener(multiPathListener);
        editMenu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.DISCONNECT_CMD, IconFactory.menuIcon(IconFactory.GLYPH.UNLINK));
        jmi.setToolTipText("Disconnects selected path(s) from all of their connections");
        jmi.addActionListener(multiPathListener);
        editMenu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.MERGE_PRIMARY_PATHS_CMD, IconFactory.menuIcon(IconFactory.GLYPH.ARROWS_TO_CIRCLE));
        jmi.setToolTipText("Connect selected primary paths to a shared root placed at their\n" +
                "averaged origin, or the centroid of a ROI-defining soma");
        jmi.addActionListener(multiPathListener);
        editMenu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.COMBINE_CMD, IconFactory.menuIcon(IconFactory.GLYPH.CUBES));
        jmi.setToolTipText("<HTML>Merges selected paths into one (<b>without spatial ordering</b>).<br>" +
                "Children are reparented.");
        jmi.addActionListener(multiPathListener);
        editMenu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.CONCATENATE_CMD, IconFactory.menuIcon(IconFactory.GLYPH.LINK));
        jmi.setToolTipText("<HTML>Joins paths <b>end-to-end</b> in spatial order.<br>" +
                "Order and orientation are auto-detected from endpoint proximity.<br>Children are reparented.");
        jmi.addActionListener(multiPathListener);
        editMenu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.REVERSE_CMD, IconFactory.menuIcon(IconFactory.GLYPH.ARROWS_LR));
        editMenu.add(jmi);
        jmi.setToolTipText("Reverses orientation of primary path(s), with option to update child connections");
        jmi.addActionListener(multiPathListener);

        GuiUtils.MenuItems.addSeparator(editMenu, "Attributes:", "https://imagej.net/plugins/snt/manual#specify-channelframe");
        jmi = new JMenuItem(MultiPathActionListener.SPECIFY_CT_POSITION_CMD);
        jmi.setToolTipText("Changes CT position of selected path(s)");
        IconFactory.assignDoubleLetterIcon(jmi, 'C', 'T', true);
        jmi.addActionListener(multiPathListener);
        editMenu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.SPECIFY_RADIUS_CMD);
        jmi.setToolTipText("Assigns a fixed radius to selected path(s)");
        jmi.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.CIRCLE));
        jmi.addActionListener(multiPathListener);
        editMenu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.SPECIFY_COUNTS_CMD);
        jmi.setToolTipText("Assigns a no. of varicosities/spines to selected path(s)");
        jmi.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.MAP_PIN));
        jmi.addActionListener(multiPathListener);
        editMenu.add(jmi);

        GuiUtils.MenuItems.addSeparator(editMenu, "Geometry:", "https://imagej.net/plugins/snt/manual#correct-z-shrinkage");
        jmi = new JMenuItem(MultiPathActionListener.Z_CORRECTION_CMD, IconFactory.menuIcon('\ue4b8', true));
        jmi.setToolTipText("Corrects Z-axis shrinkage from tissue processing (e.g., cut/mounted thickness ratio)");
        jmi.addActionListener(multiPathListener);
        editMenu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.DOWNSAMPLE_CMD, IconFactory.menuIcon(IconFactory.GLYPH.ARROWS_LR_TO_LINE));
        jmi.setToolTipText("Simplifies paths by reducing node count (Ramer-Douglas-Peucker algorithm)");
        jmi.addActionListener(multiPathListener);
        editMenu.add(jmi);

        GuiUtils.MenuItems.addSeparator(editMenu, "Repair:", "https://imagej.net/plugins/snt/manual#rebuild");
        jmi = new JMenuItem(MultiPathActionListener.REBUILD_CMD);
        jmi.setToolTipText("<HTML>Analyzes and re-computes all hierarchical connections in the list.<br>"
                + "Applies to all paths, regardless of selection");
        jmi.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.FIRST_AID));
        jmi.addActionListener(multiPathListener);
        editMenu.add(jmi);


        tagsMenu = new JMenu("Tag");
        menuBar.add(tagsMenu);
        swcTypeMenu = new JMenu("Type");
        swcTypeMenu.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.ID));
        tagsMenu.add(swcTypeMenu);
        assembleSWCtypeMenu(false);
        colorMenu = new ColorMenu(MultiPathActionListener.COLORS_MENU);
        colorMenu.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.COLOR));
        colorMenu.addActionListener(multiPathListener);
        colorMenu.addSeparator();
        jmi = new JMenuItem(MultiPathActionListener.ASSIGN_CUSTOM_COLOR);
        ScriptRecorder.setRecordingCall(jmi, null);
        jmi.setToolTipText("Tags selected paths with unlisted color");
        jmi.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.EYE_DROPPER));
        jmi.addActionListener(multiPathListener);
        colorMenu.add(jmi);
        colorMenu.addSeparator();
        jmi = new JMenuItem(MultiPathActionListener.ASSIGN_DISTINCT_COLORS);
        jmi.setToolTipText("Tags selected paths with distinct colors");
        jmi.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.SHUFFLE));
        jmi.addActionListener(multiPathListener);
        colorMenu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.ASSIGN_DISTINCT_COLORS_CB);
        jmi.setToolTipText("Tags selected paths with distinct colors safe for color vision deficiency (CVD)");
        jmi.putClientProperty("cmdFinder-keywords", "colorblind");
        jmi.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.SHUFFLE));
        jmi.addActionListener(multiPathListener);
        colorMenu.add(jmi);
        tagsMenu.add(colorMenu);

        final JMenu imageTagsMenu = new JMenu("Image Properties");
        imageTagsMenu.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.IMAGE));
        imageTagsMenu.add(new TagMenuItem(MultiPathActionListener.CHANNEL_TAG_CMD));
        imageTagsMenu.add(new TagMenuItem(MultiPathActionListener.FRAME_TAG_CMD));
        imageTagsMenu.add(new TagMenuItem(MultiPathActionListener.SLICE_TAG_CMD));
        imageTagsMenu.addSeparator();
        jmi = new JMenuItem(MultiPathActionListener.SLICE_LABEL_TAG_CMD);
        jmi.setIcon(IconFactory.menuIcon('\uF02B', true));
        jmi.setToolTipText("Applies 'Slice labels' (AKA 'image subtitles') as custom tag(s).\n"
                + "NB: Unless explicitly set, most images do not have meaningful slice labels");
        jmi.addActionListener(multiPathListener);
        imageTagsMenu.add(jmi);
        tagsMenu.add(imageTagsMenu);

        final JMenu morphoTagsMenu = new JMenu("Morphometry");
        morphoTagsMenu.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.RULER));
        morphoTagsMenu.add(new TagMenuItem(MultiPathActionListener.TREE_TAG_CMD));
        morphoTagsMenu.add(tagAngleMenuItem());
        morphoTagsMenu.add(new TagMenuItem(MultiPathActionListener.LENGTH_TAG_CMD));
        morphoTagsMenu.add(new TagMenuItem(MultiPathActionListener.MEAN_RADIUS_TAG_CMD));
        morphoTagsMenu.add(new TagMenuItem(MultiPathActionListener.N_CHILDREN_TAG_CMD));
        morphoTagsMenu.add(new TagMenuItem(MultiPathActionListener.COUNT_TAG_CMD));
        morphoTagsMenu.add(new TagMenuItem(MultiPathActionListener.ORDER_TAG_CMD));
        tagsMenu.add(morphoTagsMenu);
        tagsMenu.add(proofReadingToolBar.getToggleMenuItem());
        tagsMenu.addSeparator();
        jmi = new JMenuItem(MultiPathActionListener.CUSTOM_TAG_CMD, IconFactory.menuIcon(IconFactory.GLYPH.TAG));
        jmi.setToolTipText("Ad hoc tags");
        jmi.addActionListener(multiPathListener);
        tagsMenu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.REPLACE_TAG_CMD, IconFactory.menuIcon(IconFactory.GLYPH.SEARCH_ARROW));
        jmi.addActionListener(multiPathListener);
        tagsMenu.add(jmi);
        tagsMenu.addSeparator();
        jmi = new JMenuItem(MultiPathActionListener.REMOVE_TAGS_CMD);
        jmi.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.TRASH));
        jmi.addActionListener(multiPathListener);
        tagsMenu.add(jmi);

        final JMenu fitMenu = new JMenu("Refine");
        menuBar.add(fitMenu);
        GuiUtils.MenuItems.addSeparator(fitMenu, "Fitting:", "https://imagej.net/plugins/snt/manual#refinefit-");
        jmi = new JMenuItem(MultiPathActionListener.FIT_CMD, IconFactory.menuIcon(IconFactory.GLYPH.CROSSHAIR));
        jmi.setToolTipText("<HTML>Fits selected path(s) to the signal (refined radii and node positions).<br>"
                + "Existing fits are re-used unless you choose to recompute them");
        jmi.addActionListener(multiPathListener);
        fitMenu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.UNFIT_CMD, IconFactory.menuIcon(IconFactory.GLYPH.UNDO));
        jmi.setToolTipText("<HTML>Reverts selected path(s) to their raw (unfitted) geometry.<br>"
                + "Reversible: fits are kept in memory and can be re-applied");
        jmi.addActionListener(multiPathListener);
        fitMenu.add(jmi);
        jmi = new JMenuItem(SinglePathActionListener.EXPLORE_FIT_CMD);
        jmi.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.EXPLORE));
        jmi.setToolTipText("Displays fitting details for single paths");
        jmi.addActionListener(singlePathListener);
        fitMenu.add(jmi);
        jmi = new JMenuItem("Parameters...", IconFactory.menuIcon(IconFactory.GLYPH.SLIDERS));
        jmi.setToolTipText("Options for fitting operations");
        jmi.addActionListener(e -> {
            if (!plugin.accessToValidImageData()) {
                guiUtils.error("No valid image data is accessible for fitting.");
                return;
            }
            if (fittingHelper == null) fittingHelper = new FitHelper();
            fittingHelper.showPrompt();
        });
        fitMenu.add(jmi);
        fitMenu.addSeparator();
        jmi = new JMenuItem(MultiPathActionListener.RESET_FITS, IconFactory.menuIcon(IconFactory.GLYPH.BROOM));
        jmi.setToolTipText("<HTML>Permanently discards the fits of selected path(s).<br>"
                + "Not reversible: use Un-fit to temporarily revert to raw geometry");
        jmi.addActionListener(multiPathListener);
        fitMenu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.FLATTEN_FITS, IconFactory.menuIcon('\uf06d', true));
        jmi.setToolTipText("Makes the fitted geometry permanent (discarding the raw/unfitted flavor)");
        jmi.addActionListener(multiPathListener);
        fitMenu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.INTERPOLATE_MISSING_RADII,
                IconFactory.menuIcon(IconFactory.GLYPH.DOTCIRCLE));
        jmi.setToolTipText("Corrects fitted nodes with invalid radius");
        jmi.addActionListener(multiPathListener);
        fitMenu.add(jmi);

        GuiUtils.MenuItems.addSeparator(fitMenu, "Re-tracing:", "https://imagej.net/plugins/snt/manual#re-trace-with-a");
        jmi = new JMenuItem(MultiPathActionListener.A_STAR_REFINE_CMD, IconFactory.menuIcon(IconFactory.GLYPH.ROUTE));
        jmi.setToolTipText("<HTML>Re-traces selected path(s) with A*, using their existing nodes as waypoints."
                + "<br>Intended for paths traced manually (e.g. against data streamed from disk/network),"
                + "<br>to be refined once A* search is practical (data cached, or e.g., overnight run).");
        jmi.addActionListener(multiPathListener);
        fitMenu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.MULTI_SPECTRAL_REFINE_CMD,
                IconFactory.menuIcon('\uf75b', true));
        jmi.setToolTipText("Refines paths in multispectral (Brainbow) images");
        jmi.addActionListener(multiPathListener);
        fitMenu.add(jmi);
        jmi = new JMenuItem("Clear Re-trace Progress...", IconFactory.menuIcon(IconFactory.GLYPH.BROOM));
        jmi.setToolTipText("<HTML>Deletes the paths saved by earlier re-trace runs."
                + "<br>Unused progress is also removed automatically after " + RetraceCache.DEFAULT_MAX_AGE_DAYS
                + " days");
        jmi.addActionListener(e -> clearRetraceProgress());
        fitMenu.add(jmi);

        fitMenu.addSeparator();
        jmi = GuiUtils.MenuItems.openHelpURL("<HTML>Help on <i>Refining/Fitting", FIT_URI);
        fitMenu.add(jmi);

        final JMenu fillMenu = new JMenu("Fill");
        menuBar.add(fillMenu);
        jmi = new JMenuItem(MultiPathActionListener.FILL_OUT_CMD, IconFactory.menuIcon(IconFactory.GLYPH.FILL));
        jmi.setToolTipText("Initiates filling procedures for selected path(s)");
        jmi.addActionListener(multiPathListener);
        fillMenu.add(jmi);
        fillMenu.addSeparator();
        jmi = GuiUtils.MenuItems.openURL("<HTML>Help on <i>Filling", FillManagerUI.FILLING_URI);
        jmi.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.QUESTION_CIRCLE));
        fillMenu.add(jmi);

        final JMenu process = new JMenu("Process");
        menuBar.add(process);
        GuiUtils.MenuItems.addSeparator(process, "Convert & Export:", "https://imagej.net/plugins/snt/manual#convert-to-rois");
        jmi = new JMenuItem(MultiPathActionListener.CONVERT_TO_ROI_CMD, IconFactory.menuIcon(IconFactory.GLYPH.BEZIER_CURVE));
        jmi.setToolTipText("Converts selected path(s) into ROIs (polylines and points)");
        jmi.addActionListener(multiPathListener);
        process.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.CONVERT_TO_SKEL_CMD, IconFactory.menuIcon(IconFactory.GLYPH.X_RAY));
        jmi.setToolTipText("Rasterizes selected path(s) into a skeletonized image");
        jmi.addActionListener(multiPathListener);
        process.add(jmi);
        jmi = new JMenuItem(SinglePathActionListener.STRAIGHTEN, IconFactory.menuIcon(IconFactory.GLYPH.STAIRS));
        jmi.setToolTipText("Creates a 'linear image' from the pixels associated with single paths");
        jmi.addActionListener(singlePathListener);
        process.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.CONVERT_TO_SWC_CMD);
        jmi.setToolTipText("Exports selected path(s) into dedicated SWC file(s).\nConnectivity constrains apply");
        jmi.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.EXPORT));
        jmi.addActionListener(multiPathListener);
        process.add(jmi);
        GuiUtils.MenuItems.addSeparator(process, "Semantic Segmentation:", "https://imagej.net/plugins/snt/manual#load-labkit-with-selected-paths");
        jmi = new JMenuItem(MultiPathActionListener.SEND_TO_LABKIT_CMD, IconFactory.menuIcon(IconFactory.GLYPH.KIWI_BIRD));
        jmi.setToolTipText("Starts a Labkit session loaded with labels from selected paths");
        jmi.addActionListener(multiPathListener);
        process.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.SEND_TO_TWS_CMD, IconFactory.menuIcon(IconFactory.GLYPH.KIWI_BIRD));
        jmi.setToolTipText("Starts a Trainable Weka Segmentation session loaded with labels from selected paths");
        jmi.addActionListener(multiPathListener);
        jmi.setEnabled(!plugin.isStreamMode());
        process.add(jmi);

        final JMenu advanced = new JMenu("Analyze");
        menuBar.add(advanced);

        final JMenu colorMapMenu = new JMenu("Color Mapping");
        colorMapMenu.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.COLOR2));
        jmi = new JMenuItem(MultiPathActionListener.COLORIZE_TREES_CMD);
        jmi.setToolTipText("Color codes complete arbors using connectivity-dependent metrics");
        jmi.addActionListener(multiPathListener);
        colorMapMenu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.COLORIZE_PATHS_CMD);
        jmi.setToolTipText("Color codes selected path(s) independently of their connectivity");
        jmi.addActionListener(multiPathListener);
        colorMapMenu.add(jmi);
        colorMapMenu.addSeparator();
        jmi = new JMenuItem(MultiPathActionListener.COLORIZE_REMOVE_CMD);
        jmi.setToolTipText("Removes existing color mappings of selected path(s)");
        jmi.addActionListener(multiPathListener);
        colorMapMenu.add(jmi);

        final JMenu distributionMenu = new JMenu("Frequency Analysis");
        distributionMenu.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.CHART));
        jmi = new JMenuItem(MultiPathActionListener.HISTOGRAM_TREES_CMD);
        jmi.setToolTipText("Computes frequency histograms for measurements of complete arbors");
        jmi.addActionListener(multiPathListener);
        distributionMenu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.HISTOGRAM_PATHS_CMD);
        jmi.setToolTipText("Computes frequency histograms for selected path(s), independently of their connectivity");
        jmi.addActionListener(multiPathListener);
        distributionMenu.add(jmi);
        distributionMenu.addSeparator();
        jmi = new JMenuItem(MultiPathActionListener.HISTOGRAM_2D_CMD);
        jmi.setToolTipText("Computes distributions of 2-dimensional data (3D histograms)");
        jmi.addActionListener(multiPathListener);
        distributionMenu.add(jmi);

        final JMenu measureMenu = new JMenu("Measurements");
        measureMenu.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.TABLE));
        jmi = new JMenuItem(MultiPathActionListener.MEASURE_TREES_CMD);
        jmi.setToolTipText("Measures complete arbors");
        jmi.addActionListener(multiPathListener);
        measureMenu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.MEASURE_PATHS_CMD);
        jmi.setToolTipText("Measures selected path(s) independently of their connectivity");
        jmi.addActionListener(multiPathListener);
        ScriptRecorder.setRecordingCall(jmi, "snt.getUI().getPathManager().runCommand(\"Measure Path(s)...\")");
        measureMenu.add(jmi);

        GuiUtils.MenuItems.addSeparator(advanced, "Statistics & Plots:", "https://imagej.net/plugins/snt/manual#measurements-");
        advanced.add(measureMenu);
        advanced.add(distributionMenu);
        jmi = new JMenuItem(MultiPathActionListener.MULTI_METRIC_PLOT_CMD, IconFactory.menuIcon(IconFactory.GLYPH.CHART_AREA));
        jmi.setToolTipText("Plots a Path metric against several others");
        jmi.addActionListener(multiPathListener);
        ScriptRecorder.setRecordingCall(jmi, "snt.getUI().getPathManager().runCommand(\"Multimetric Plot...\")");
        advanced.add(jmi);
        GuiUtils.MenuItems.addSeparator(advanced, "Visualization:", "https://imagej.net/plugins/snt/manual#color-mapping-");
        advanced.add(colorMapMenu);
        GuiUtils.MenuItems.addSeparator(advanced, "Intensity Profilers:", "https://imagej.net/plugins/snt/manual#node-profiler");
        jmi = new JMenuItem(SinglePathActionListener.NODE_PROFILER, IconFactory.menuIcon(IconFactory.GLYPH.CHART_MAGNIFIED));
        jmi.setToolTipText("Cross-section profiles of single paths");
        jmi.addActionListener(singlePathListener);
        ScriptRecorder.setRecordingCall(jmi, "snt.getUI().getPathManager().runCommand(\"Node Profiler...\")");
        advanced.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.PLOT_PROFILE_CMD, IconFactory.menuIcon(IconFactory.GLYPH.CHART_LINE));
        jmi.setToolTipText("Multi-channel plots of pixel intensities along selected path(s)");
        jmi.addActionListener(multiPathListener);
        ScriptRecorder.setRecordingCall(jmi, "snt.getUI().getPathManager().runCommand(\"Path Profiler...\")");
        advanced.add(jmi);
        GuiUtils.MenuItems.addSeparator(advanced, "Specialized:", "https://imagej.net/plugins/snt/manual#spinevaricositieslabels-");
        advanced.add(getSpineUtilsMenu(multiPathListener));
        advanced.add(getTimeSequenceMenu(multiPathListener));
        advanced.addSeparator();
        jmi = new JMenuItem("More in Analysis Menu...", IconFactory.menuIcon(IconFactory.GLYPH.EXTERNAL_LINK));
        jmi.setToolTipText("<HTML>Analyses that operate on whole cells (e.g., Sholl, Strahler, Root Angle)<br>"
                + "are listed in the Analysis menu of SNT's main window");
        jmi.putClientProperty("cmdFinder-ignore", true);
        jmi.addActionListener(e -> {
            final SNTUI ui = plugin.getUI();
            if (ui == null) return;
            ui.setVisible(true);
            ui.toFront();
            SwingUtilities.invokeLater(() -> {
                final JMenuBar bar = ui.getJMenuBar();
                for (int i = 0; i < bar.getMenuCount(); i++) {
                    final JMenu m = bar.getMenu(i);
                    if (m != null && "Analysis".equals(m.getText())) {
                        GuiUtils.MenuItems.revealMenuItem(m);
                        return;
                    }
                }
            });
        });
        advanced.add(jmi);

        final JPopupMenu popup = new JPopupMenu();
        popup.putClientProperty("owner", this); // see SNTCommandFinder#revealMenuItem()
        popup.add(getDeleteMenuItem(multiPathListener));
        popup.add(getDuplicateMenuItem(singlePathListener));
        popup.add(getRenameMenuItem(singlePathListener));
        popup.addSeparator();
        popup.add(navToolbar.zoomToPathsButton(true));
        popup.addSeparator();
        popup.add(new JTreeMenuItem(JTreeMenuItem.COLLAPSE_ALL_CMD));
        popup.add(new JTreeMenuItem(JTreeMenuItem.COLLAPSE_SELECTED_LEVEL));
        popup.addSeparator();
        popup.add(new JTreeMenuItem(JTreeMenuItem.EXPAND_ALL_CMD));
        popup.add(new JTreeMenuItem(JTreeMenuItem.EXPAND_SELECTED_LEVEL));
        popup.addSeparator();
        JMenuItem pjmi = popup.add(MultiPathActionListener.APPEND_ALL_CHILDREN_CMD);
        pjmi.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.CHILDREN));
        pjmi.addActionListener(multiPathListener);
        pjmi = popup.add(MultiPathActionListener.APPEND_DIRECT_CHILDREN_CMD);
        pjmi.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.CHILD));
        pjmi.addActionListener(multiPathListener);
        popup.addSeparator();
        popup.add(new JTreeMenuItem(JTreeMenuItem.SELECT_NONE_CMD));
        popup.addSeparator();
        popup.add(new JTreeCheckboxMenuItem(JTreeCheckboxMenuItem.TOGGLE_NAV_TOOLBAR, navToolbar.isVisible()));
        tree.setComponentPopupMenu(popup);
        tree.addMouseListener(new MouseAdapter() {

            @Override
            public void mouseReleased(final MouseEvent me) { // Required for Windows
                handleMouseEvent(me);
            }

            @Override
            public void mousePressed(final MouseEvent me) {
                handleMouseEvent(me);
            }

            @Override
            public void mouseClicked(final MouseEvent me) {
                if (me.getClickCount() != 2 || !SwingUtilities.isLeftMouseButton(me)) return;
                final TreePath tp = tree.getPathForLocation(me.getX(), me.getY());
                if (tp == null) return;
                final DefaultMutableTreeNode node = (DefaultMutableTreeNode) tp.getLastPathComponent();
                if (node.isRoot()) return;
                if (plugin.isStreamMode()) {
                    navToolbar.zoomToBoundingBox(List.of((Path) node.getUserObject()));
                } else if (tree.isExpanded(tp)) {
                    tree.collapsePath(tp);
                } else {
                    tree.expandPath(tp);
                }
            }

            private void handleMouseEvent(final MouseEvent e) {
                if (!e.isConsumed() && tree.getRowForLocation(e.getX(), e.getY()) == -1) {
                    tree.clearSelection(); // Deselect when clicking on 'empty space'
                    e.consume();
                }
            }
        });

        add(searchableBar, BorderLayout.PAGE_END);
        //       navToolbar.sync();
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(final WindowEvent ignored) {
                setVisible(false);
            }
        });
        pack();
        addCallOuts();
    }

    private void addCallOuts() { // group callouts by "plugin" (similarly to SNTUI), see CalloutManager#groupFor
        final String group = CalloutManager.groupFor(plugin);
        int n = CalloutManager.size() + 1;
        CalloutManager.add(this, CalloutManager.AUTO,
                "Traced paths are listed here. The Path Manager allows you<br>" +
                        "to select, tag, measure, and analyze groups of paths.", group, n++);
        CalloutManager.add(menuBar, CalloutManager.AUTO,
                "These menu commands apply to selected<br>" +
                        "paths or <i>all</i> paths if none are selected.", group, n++);
        CalloutManager.add(proofReadingToolBar, CalloutManager.AUTO,
                "The <i>Proofreading Toolbar</i> allows you<br>" +
                        "to tag paths by completion level.", group, n++);
        CalloutManager.add(navToolbar, CalloutManager.AUTO,
                "The <i>Navigation Toolbar</i> allows you to select<br>" +
                        "structures and zoom into path selections.", group, n++);
        CalloutManager.add(searchableBar, CalloutManager.AUTO,
                "The <i>Filtering Toolbar</i> allows you to select paths based<br>" +
                        "on morphological, locational, or annotation criteria.", group, n);
    }

    private JMenu getSpineUtilsMenu(final MultiPathActionListener multiPathListener) {
        final JMenu menu = new JMenu("Spines/Varicosities/Labels");
        final String tooltip = "Assumes spine/varicosity markers have already been assigned to selected path(s)";
        menu.setIcon(IconFactory.menuIcon('\ue29c', true));

        // Detection (automated)
        GuiUtils.MenuItems.addSeparator(menu, "Automated Detectors:", "https://imagej.net/plugins/snt/spines-varicosities#label-proximity");
        JMenuItem jmi = new JMenuItem(MultiPathActionListener.DETECT_LABEL_PROXIMITY_CMD);
        jmi.setToolTipText("Detects contact points between paths and labeled surfaces from a segmentation image");
        jmi.addActionListener(multiPathListener);
        ScriptRecorder.setRecordingCall(jmi, "snt.getUI().getPathManager().runCommand(\"" + MultiPathActionListener.DETECT_LABEL_PROXIMITY_CMD + "\")");
        menu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.DETECT_PERIMAXIMA_CMD);
        jmi.setToolTipText("Locates bright intensity peaks (synaptic/spine markers) flanking selected paths");
        jmi.addActionListener(multiPathListener);
        ScriptRecorder.setRecordingCall(jmi, "snt.getUI().getPathManager().runCommand(\"" + MultiPathActionListener.DETECT_PERIMAXIMA_CMD + "\")");
        menu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.DETECT_SWELLINGS_CMD);
        jmi.setToolTipText("Detects boutons, varicosities, and blebs along selected paths using radius swelling profiles");
        jmi.addActionListener(multiPathListener);
        ScriptRecorder.setRecordingCall(jmi, "snt.getUI().getPathManager().runCommand(\"" + MultiPathActionListener.DETECT_SWELLINGS_CMD + "\")");
        menu.add(jmi);

        // Post-annotation analysis (requires markers already assigned)
        GuiUtils.MenuItems.addSeparator(menu, "Post-Annotation:", "https://imagej.net/plugins/snt/spines-varicosities#compute-densities-from-annotations");
        jmi = new JMenuItem(MultiPathActionListener.DENSITIES_EXTRACT_CMD);
        jmi.setToolTipText(tooltip);
        jmi.addActionListener(multiPathListener);
        ScriptRecorder.setRecordingCall(jmi, "snt.getUI().getPathManager().runCommand(\"" + MultiPathActionListener.DENSITIES_EXTRACT_CMD + "\")");
        menu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.DENSITIES_COLOR_CODING_CMD);
        jmi.setToolTipText(tooltip);
        jmi.addActionListener(multiPathListener);
        menu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.DENSITIES_PROFILE_CMD);
        jmi.setToolTipText(tooltip);
        jmi.addActionListener(multiPathListener);
        ScriptRecorder.setRecordingCall(jmi, "snt.getUI().getPathManager().runCommand(\"Density Profiles...\")");
        menu.add(jmi);
        GuiUtils.MenuItems.addSeparator(menu, "External Tools:", "https://imagej.net/plugins/spot-spine");
        jmi = new JMenuItem("Start Spot Spine...");
        if (plugin.isStreamMode()) jmi.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.CROP));
        jmi.addActionListener(e -> plugin.getContext().getService(CommandService.class).run(SpotSpineLoaderCmd.class, true, new HashMap<>()));
        menu.add(jmi);
        menu.addSeparator();
        jmi = GuiUtils.MenuItems.showHelpOnCountingSpines(plugin.isStreamMode(), null);
        menu.add(jmi);
        return menu;
    }

    private JMenu getTimeSequenceMenu(final MultiPathActionListener multiPathListener) {
        final JMenu menu = new JMenu("Time-lapses");
        final String tooltip = "Assumes selected path(s) belong to a time-lapse series";
        menu.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.VIDEO));

        // 'Generic' commands that do not require matching paths across time
        JMenuItem jmi = new JMenuItem(MultiPathActionListener.TIME_COLOR_CODING_CMD, IconFactory.menuIcon(IconFactory.GLYPH.COLOR2));
        jmi.setToolTipText(tooltip);
        jmi.addActionListener(multiPathListener);
        ScriptRecorder.setRecordingCall(jmi, "snt.getUI().getPathManager().runCommand(\"" + MultiPathActionListener.TIME_COLOR_CODING_CMD + "\")");
        menu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.TIME_PROFILER_CMD, IconFactory.menuIcon(IconFactory.GLYPH.CHART_LINE));
        jmi.setToolTipText("Timelapse version of " + MultiPathActionListener.PLOT_PROFILE_CMD
                +".\nMonitor intensities profiles across time, e.g., calcium dynamics along neurites.");
        jmi.addActionListener(multiPathListener);
        ScriptRecorder.setRecordingCall(jmi, "snt.getUI().getPathManager().runCommand(\"" + MultiPathActionListener.TIME_PROFILER_CMD + "\")");
        menu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.TIME_PROFILE_UNMATCHED_CMD, IconFactory.menuIcon(IconFactory.GLYPH.CHART_AREA));
        jmi.setToolTipText("Plots a measurement across time");
        jmi.addActionListener(multiPathListener);
        ScriptRecorder.setRecordingCall(jmi, "snt.getUI().getPathManager().runCommand(\"" + MultiPathActionListener.TIME_PROFILE_UNMATCHED_CMD + "\")");
        menu.add(jmi);

        // Commands that require paths to be matched across time
        GuiUtils.MenuItems.addSeparator(menu, "Neurite-based Analysis:", "https://imagej.net/plugins/snt/analysis#growth-analysis");
        jmi = new JMenuItem(MultiPathActionListener.MATCH_PATHS_ACROSS_TIME_CMD, IconFactory.menuIcon('\ue4af', true));
        jmi.setToolTipText(tooltip);
        jmi.addActionListener(multiPathListener);
        ScriptRecorder.setRecordingCall(jmi, "snt.getUI().getPathManager().runCommand(\"" + MultiPathActionListener.MATCH_PATHS_ACROSS_TIME_CMD + "\")");
        menu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.TIME_PROFILE_MATCHED_CMD, IconFactory.menuIcon(IconFactory.GLYPH.CHART_AREA));
        jmi.setToolTipText(tooltip);
        jmi.addActionListener(multiPathListener);
        ScriptRecorder.setRecordingCall(jmi, "snt.getUI().getPathManager().runCommand(\"" + MultiPathActionListener.TIME_PROFILE_MATCHED_CMD + "\")");
        menu.add(jmi);
        jmi = new JMenuItem(MultiPathActionListener.GROWTH_ANALYSIS_CMD, IconFactory.menuIcon('\ue4b7', true));
        jmi.setToolTipText("Growth rate and growth phase analysis for matched time-lapse paths");
        jmi.addActionListener(multiPathListener);
        ScriptRecorder.setRecordingCall(jmi, "snt.getUI().getPathManager().runCommand(\"" + MultiPathActionListener.GROWTH_ANALYSIS_CMD + "\")");
        menu.add(jmi);

        // Other
        menu.addSeparator();
        jmi = GuiUtils.MenuItems.openHelpURL("Time-lapse Utilities Help",
                "https://imagej.net/plugins/snt/walkthroughs#time-lapse-analysis");
        menu.add(jmi);
        return menu;
    }

    private JMenuItem getRenameMenuItem(final SinglePathActionListener singlePathListener) {
        final JMenuItem renameMitem = new JMenuItem(
                SinglePathActionListener.RENAME_CMD);
        renameMitem.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.PEN));
        renameMitem.addActionListener(singlePathListener);
        renameMitem.setToolTipText("<HTML>Renames the selected path. If multiple paths are selected,<br>"
                + "renames them using Find/Replace pattern matching");
        return renameMitem;
    }

    private JMenuItem getDuplicateMenuItem(final SinglePathActionListener singlePathListener) {
        final JMenuItem duplicateMitem = new JMenuItem(
                SinglePathActionListener.DUPLICATE_CMD);
        duplicateMitem.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.CLONE));
        duplicateMitem.addActionListener(singlePathListener);
        duplicateMitem.setToolTipText("Duplicates a full path and its children or a sub-section");
        ScriptRecorder.setRecordingCall(duplicateMitem, "snt.getUI().getPathManager().runCommand(\"Duplicate...\")");
        return duplicateMitem;
    }

    private JMenuItem getDeleteMenuItem(final MultiPathActionListener multiPathListener) {
        final JMenuItem deleteMitem = new JMenuItem(
                MultiPathActionListener.DELETE_CMD);
        deleteMitem.setToolTipText("Deletes selected path(s)");
        deleteMitem.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.TRASH));
        deleteMitem.addActionListener(multiPathListener);
        return deleteMitem;
    }

    private void assembleSWCtypeMenu(final boolean applyPromptOptions) {
        swcTypeMenu.removeAll();
        swcTypeButtonGroup = new ButtonGroup();
        final SWCTypeOptionsCmd optionsCmd = new SWCTypeOptionsCmd();
        optionsCmd.setContext(plugin.getContext());
        final TreeMap<Integer, Color> map = optionsCmd.getColorMap();
        map.put(-1, null);
        final boolean assignColors = optionsCmd.isColorPairingEnabled();
        map.forEach((key, value) -> {

            final Color color = (assignColors) ? value : null;
            final JRadioButtonMenuItem rbmi = new JRadioButtonMenuItem(Path
                    .getSWCtypeName(key, true), IconFactory.nodeIcon(color));
            rbmi.setName(String.valueOf(key)); // store SWC type flag as name
            swcTypeButtonGroup.add(rbmi);
            rbmi.addActionListener(e -> {
                final Collection<Path> selectedPaths = getSelectedPaths(true);
                if (selectedPaths.isEmpty()) {
                    guiUtils.error("There are no traced paths.");
                    selectSWCTypeMenuEntry(-1);
                    return;
                }
                setSWCType(selectedPaths, key, color);
                refreshManager(true, assignColors, selectedPaths);
            });
            swcTypeMenu.add(rbmi);
        });
        final JMenuItem jmi = new JMenuItem("Options...", IconFactory.menuIcon(IconFactory.GLYPH.SLIDERS));
        jmi.addActionListener(e -> {

            class GetOptions extends SwingWorker<Boolean, Object> {

                @Override
                public Boolean doInBackground() {
                    try {
                        final CommandService cmdService = plugin.getContext().getService(
                                CommandService.class);
                        final CommandModule cm = cmdService.run(SWCTypeOptionsCmd.class,
                                true).get();
                        return !cm.isCanceled();
                    }
                    catch (final InterruptedException | ExecutionException e1) {
                        SNTUtils.error(e1);
                    }
                    return false;
                }

                @Override
                protected void done() {
                    try {
                        assembleSWCtypeMenu(get());
                    }
                    catch (final InterruptedException | ExecutionException exc) {
                        SNTUtils.error(exc);
                    }
                }
            }
            (new GetOptions()).execute();

        });
        swcTypeMenu.addSeparator();
        swcTypeMenu.add(jmi);
        if (applyPromptOptions && pathAndFillManager.size() > 0 && guiUtils
                .getConfirmation(plugin.isTreeIsolationActive()
                        ? "Apply new color options to all paths, including structures currently hidden by "
                                + "the isolation filter?"
                        : "Apply new color options to all paths?", "Apply Colors"))
        {
            final List<Path> allPaths = pathAndFillManager.getPathsFiltered();
            if (assignColors) {
                allPaths.forEach(p -> p.setColor(map.get(p.getSWCType())));
            }
            else {
                allPaths.forEach(p -> p.setColor((Color)null));
            }
            refreshManager(false, true, allPaths);
        }
    }

    private void setSWCType(final Collection<Path> paths, final int swcType,
                            final Color color)
    {
        for (final Path p : paths) {
            p.setSWCType(swcType);
            p.setColor(color);
        }
    }

    private void resetPathsColor(final Collection<Path> paths) {
        for (final Path p : paths) {
            p.setColor((Color)null);
        }
        plugin.setUnsavedChanges(true);
        refreshManager(true, true, paths);
    }

    private void deletePaths(final Collection<Path> pathsToBeDeleted) {
        final boolean all = pathsToBeDeleted.size() == pathAndFillManager.size();
        boolean rebuild = false;
        for (final Path p : pathsToBeDeleted) {
            if (plugin !=null && p.isBeingEdited()) plugin.enableEditMode(false);
            if (!p.connectedPaths.isEmpty()) {
                rebuild = true;
            }
            p.disconnectFromAll();
        }
        // NB: We use pathAndFillManager.deletePaths(Collection): it fires a single resetListeners() at the end,
        // so that PathManagerUI#setPathList() (that triggers a full HelpfulTreeModel rebuild) runs only once
        pathAndFillManager.deletePaths(pathsToBeDeleted);
        if (all) {
            pathAndFillManager.resetIDs();
            deselectAllTagsMenu();
        } else if (rebuild) {
            pathAndFillManager.rebuildRelationships();
        }
        refreshManager(false, true, pathAndFillManager.getPathsFiltered());
    }

    /**
     * Gets the paths currently selected in the Manager's {@link JTree} list as {@link Tree}s.
     *
     * @param ifNoneSelectedGetAll if true and no paths are currently selected, all
     *                             Paths in the list are considered
     * @return the map of selected paths ({@link Tree#getLabel() as keys}
     * @see #getSelectedPaths(boolean)
     */
    public Map<String, Tree> getSelectedPathsOrganizedByTrees(final boolean ifNoneSelectedGetAll) {
        final HashMap<String, Tree> trees = new HashMap<>();
        final Collection<Path> paths = getSelectedPaths(ifNoneSelectedGetAll);
        if (paths.isEmpty()) return trees;
        for (final Path p : paths) {
            final String tLabel = p.getTreeLabel();
            if (trees.get(tLabel) == null) {
                final Tree tree = new Tree();
                tree.setLabel(tLabel);
                tree.add(p);
                trees.put(tLabel, tree);
            } else {
                trees.get(tLabel).add(p);
            }
        }
        return trees;
    }

    /**
     * Gets the paths currently selected in the Manager's {@link JTree} list.
     *
     * @param ifNoneSelectedGetAll if true and no paths are currently selected,
     *          all Paths in the list will be returned
     * @return the selected paths. Note that children of a Path are not returned
     *         if unselected.
     */
    public List<Path> getSelectedPaths(final boolean ifNoneSelectedGetAll) {
        return GuiUtils.callOnEDT(() -> {
            if (ifNoneSelectedGetAll && tree.getSelectionCount() == 0) {
                // If the view is filtered (e.g., "Hide others is toggled in navigation bar"), prefer the paths actually
                // listed in the JTree. Detect filtering by comparing against the full model captured during last rebuild.
                final TreeModel current = tree.getModel();
                if (current != null && current != fullTreeModel) {
                    final List<Path> visible = getPathsFromCurrentTreeModel();
                    if (!visible.isEmpty()) return visible;
                }
                // Fallback to backend when unfiltered or if something went wrong.
                return pathAndFillManager.getPathsFiltered();
            }
            final List<Path> result = new ArrayList<>();
            final TreePath[] selectedPaths = tree.getSelectionPaths();
            if (selectedPaths == null) {
                return result;
            }
            for (final TreePath tp : selectedPaths) {
                final DefaultMutableTreeNode node = (DefaultMutableTreeNode) (tp.getLastPathComponent());
                if (!node.isRoot()) {
                    final Path p = (Path) node.getUserObject();
                    result.add(p);
                }
            }
            return result;
        });
    }

    /**
     * Returns all {@link Path} objects currently listed by the JTree's model.
     * This reflects any active filtering (e.g., "Hide others in navigation bar")
     * because it walks the tree model rather than querying the backend manager.
     */
    private List<Path> getPathsFromCurrentTreeModel() {
        final TreeModel m = tree.getModel();
        if (m == null) return Collections.emptyList();
        final Object rootObj = m.getRoot();
        final DefaultMutableTreeNode rootNode =
                (rootObj instanceof DefaultMutableTreeNode) ? (DefaultMutableTreeNode) rootObj : null;
        if (rootNode == null) return Collections.emptyList();
        final List<Path> out = new ArrayList<>();
        for (final Enumeration<?> e = rootNode.depthFirstEnumeration(); e.hasMoreElements();) {
            final Object n = e.nextElement();
            if (!(n instanceof DefaultMutableTreeNode dmtn)) continue;
            final Object uo = dmtn.getUserObject();
            if (uo instanceof Path p) out.add(p);
        }
        return out;
    }

    protected boolean selectionExists() {
        return tree.getSelectionCount() > 0;
    }

    protected synchronized void cancelFit(final boolean updateUIState) {
        if (fittingHelper != null) fittingHelper.cancelFit(updateUIState);
    }

    private void exportSelectedPaths(final Collection<Path> selectedPaths) {

        List<SWCPoint> swcPoints;
        try {
            swcPoints = pathAndFillManager.getSWCFor(selectedPaths);
        }
        catch (final SWCExportException see) {
            guiUtils.error(see.getMessage());
            return;
        }

        final SWCExportDialog sed = new SWCExportDialog(plugin.getUI(), plugin.getImagePlus(), null, false);
        sed.setTitle("Export Selected Path(s) to SWC...");
        sed.setLocationRelativeTo(this);
        sed.setVisible(true);
        if (!sed.succeeded())
            return;
        final File saveFile = sed.getFile();
        plugin.statusService.showStatus("Exporting SWC data to " + saveFile.getAbsolutePath());
        try {
            final PrintWriter pw = new PrintWriter(new OutputStreamWriter(
                    Files.newOutputStream(saveFile.toPath()), StandardCharsets.UTF_8));
            pathAndFillManager.flushSWCPoints(swcPoints, pw, sed.getFileHeader());
            pw.close();
        }
        catch (final IOException ioe) {
            guiUtils.error("Saving to " + saveFile.getAbsolutePath() + " failed:\n" + ioe.getMessage());
        }
    }

    private void updateCmdsOneSelected(final Path p) {
        assert SwingUtilities.isEventDispatchThread();
        colorMenu.selectSWCColor(new SNTColor(p.getColor()));
        selectSWCTypeMenuEntry(p.getSWCType());
    }

    private void updateCmdsManyOrNoneSelected(
            final Collection<Path> selectedPaths)
    {
        assert SwingUtilities.isEventDispatchThread();

        // Update Type & Tags Menu entries only if a real selection exists
        if (tree.getSelectionCount() == 0) {
            colorMenu.selectNone();
            selectSWCTypeMenuEntry(-1);
            return;
        }

        final Path firstPath = selectedPaths.iterator().next();
        final Color firstColor = firstPath.getColor();
        if (!allWithColor(selectedPaths, firstColor)) {
            colorMenu.selectNone();
            return;
        }

        final int type = firstPath.getSWCType();
        if (allWithSWCType(selectedPaths, type)) {
            colorMenu.selectSWCColor(new SNTColor(firstColor, type));
            selectSWCTypeMenuEntry(type);
        }
        else {
            colorMenu.selectColor(firstColor);
            selectSWCTypeMenuEntry(-1);
        }
    }

    private void selectSWCTypeMenuEntry(final int index) {
        if (index < 0 && swcTypeButtonGroup != null) {
            swcTypeButtonGroup.clearSelection();
            return;
        }
        for (final Component component : swcTypeMenu.getMenuComponents()) {
            if (!(component instanceof JRadioButtonMenuItem mi)) continue;
            if (Integer.parseInt(mi.getName()) == index) {
                mi.setSelected(true);
                break;
            }
        }
    }

    private boolean allWithSWCType(final Collection<Path> paths, final int type) {
        if (paths == null || paths.isEmpty()) return false;
        for (final Path p : paths) {
            if (p.getSWCType() != type) return false;
        }
        return true;
    }

    private boolean allWithColor(final Collection<Path> paths,
                                 final Color color)
    {
        if (paths == null || paths.isEmpty()) return false;
        for (final Path p : paths) {
            if (p.getColor() != color) return false;
        }
        return true;
    }

    private void assignDistinctColors(final List<Path> paths) {
        final ColorRGB[] colors = SNTColor.getDistinctColors(paths.size());
        int idx = 0;
        for (final Path p : paths)
            p.setColor(colors[idx++]);
        refreshManager(true, true, paths);
        plugin.setUnsavedChanges(true);
    }

    private void assignDistinctColorsColorblindSafe(final List<Path> paths) {
        final Color[] colors = SNTColor.getDistinctColorsColorblindSafeAWT(paths.size());
        int idx = 0;
        for (final Path p : paths)
            p.setColor(colors[idx++]);
        refreshManager(true, true, paths);
        plugin.setUnsavedChanges(true);
    }

    private boolean allUsingFittedVersion(final Collection<Path> paths) {
        if (paths == null || paths.isEmpty()) return false;
        for (Path p : paths) {
            if (!p.getUseFitted())
                return false;
        }
        return true;
    }

    @Override
    public void dispose() {
        closeTable();
        if (measureUI != null) measureUI.dispose();
        for (final AbstractRefineHelper<?> helper : new AbstractRefineHelper[]{fittingHelper, multiSpectralRefineHelper, aStarRefineHelper}) {
            if (helper != null) helper.cancel(false);
        }
        if (tree != null) tree.removeAll();
        // plugin.dispose() called by SNTUI
        fittingHelper = null;
        multiSpectralRefineHelper = null;
        aStarRefineHelper = null;
        measureUI = null;
        swcTypeButtonGroup = null;
        super.dispose();
    }

    /* (non-Javadoc)
     * @see javax.swing.event.TreeSelectionListener#valueChanged(javax.swing.event.TreeSelectionEvent)
     */
    @Override
    public void valueChanged(final TreeSelectionEvent e) {
        assert SwingUtilities.isEventDispatchThread();
        if (!pathAndFillManager.enableUIupdates) return;
        final Collection<Path> selectedPaths = getSelectedPaths(true);
        final int selectionCount = tree.getSelectionCount();
        if (selectionCount == 1) {
            final Path p = selectedPaths.iterator().next();
            updateHyperstackPosition(p);
            updateCmdsOneSelected(p);
        }
        else {
            updateCmdsManyOrNoneSelected(selectedPaths);
        }
        pathAndFillManager.setSelected((selectionCount == 0) ? null : selectedPaths,
                this);
        navToolbar.selectionModelChanged(selectedPaths);
    }

    private void updateHyperstackPosition(final Path p) {
        final ImagePlus imp = plugin.getImagePlus();
        // Keep slice where it is for tracing ergonomics
        if (imp != null) imp.setPosition(p.getChannel(), imp.getSlice(), p.getFrame()); // 1-based indices
    }

    private void clearRetraceProgress() {
        final File workspace = plugin.getPrefs().getWorkspaceDir();
        final File root = (workspace == null) ? null : RetraceCache.folderIn(workspace);
        final long size = RetraceCache.sizeOf(root);
        if (size == 0) {
            guiUtils.centeredMsg("There is no saved re-trace progress.", "Nothing to Delete");
            return;
        }
        if (!guiUtils.getConfirmation("Discard the saved progress of previous re-trace runs ("
                + SNTUtils.formatBytes(size) + ")? Those paths will be re-traced from scratch next time.",
                "Clear Re-trace Progress")) return;
        final int n = RetraceCache.clearAll(root);
        displayTmpMsg(n + " file(s) deleted");
    }

    private void displayTmpMsg(final String msg) {
        assert SwingUtilities.isEventDispatchThread();
        guiUtils.tempMsg(msg);
    }

    /* (non-Javadoc)
     * @see PathAndFillListener#setSelectedPaths(java.util.HashSet, java.lang.Object)
     */
    @Override
    public void setSelectedPaths(final Collection<Path> selectedPaths, final Object source) {
        SwingUtilities.invokeLater(() -> {
            if (source == PathManagerUI.this || !pathAndFillManager.enableUIupdates) return;
            if (navToolbar != null) navToolbar.selectedPathsChangedElsewhere(selectedPaths);
            tree.clearSelection();
            tree.setSelectedPaths(selectedPaths);
            if (pathAndFillManager.enableUIupdates) {
                final TreePath first = tree.getSelectionPath();
                if (first != null) {
                    final Rectangle rowBounds = tree.getPathBounds(first);
                    if (rowBounds != null && !tree.getVisibleRect().contains(rowBounds)) {
                        rowBounds.height = tree.getVisibleRect().height;
                        tree.scrollRectToVisible(rowBounds);
                    }
                }
            }
        });
    }

    /* (non-Javadoc)
     * @see PathAndFillListener#setPathList(Path, boolean)
     */
    @Override
    public void setPathList(final Path justAdded, final boolean expandAll)
    {

        SwingUtilities.invokeLater(() -> {

            // Save the selection and expanded states:
            final Set<Path> selectedPathsBefore = tree.getSelectedPaths();
            final Set<Path> expandedPathsBefore = tree.getExpandedPaths();

            // see the same fix/rationale in NavigationToolbar#applyHideOthers
            final boolean existingEnableUIupdates = pathAndFillManager.enableUIupdates;
            pathAndFillManager.enableUIupdates = false;
            try {
                /* Always rebuild from the PathAndFillManager's own live state */
                final HelpfulTreeModel model = new HelpfulTreeModel();
                final Path[] primaryPaths = pathAndFillManager.getPathsStructured();
                // See PathAndFillManager#isDeFactoPath(Path): a primary path that is itself a fitted
                // version of another path is normally skipped, since its un-fitted counterpart is
                // expected to be registered here and displayed in its place instead. Only true skip
                // it when that counterpart is actually present -- otherwise this path is the only
                // remaining representative of its root and must still be shown
                for (final Path primaryPath : primaryPaths) {
                    if (pathAndFillManager.isDeFactoPath(primaryPath))
                        model.addNode(model.root(), primaryPath);
                }
                tree.setModel(fullTreeModel = model);
                if (navToolbar != null) navToolbar.initFromFullModel();

                // Set back the expanded state:
                if (expandAll)
                    GuiUtils.Trees.expandAllNodes(tree);
                else {
                    expandedPathsBefore.add(justAdded);
                    tree.setExpandedPaths(expandedPathsBefore);
                }

                // Set back the selection state
                tree.setSelectedPaths(selectedPathsBefore);
            } finally {
                pathAndFillManager.enableUIupdates = existingEnableUIupdates;
            }
        });
    }

    /* Should be called only outside PathManagerUI */
    protected Tree getSingleTree() {
        final Collection<Tree> trees = pathAndFillManager.getTrees();
        if (trees.size() == 1) {
            restoreFullModelAsNeeded(trees);
            return trees.iterator().next();
        }
        final ArrayList<String> treeLabels = new ArrayList<>(trees.size());
        trees.forEach(t -> treeLabels.add(t.getLabel()));
        Collections.sort(treeLabels);
        final String defChoice = plugin.getPrefs().getTemp("singletree", treeLabels.getFirst());
        final GuiUtils gUtilsActive = (hasFocus()) ? guiUtils : new GuiUtils(plugin.getActiveWindow());
        final String choice = gUtilsActive.getChoice("Multiple rooted structures exist. Which one should be considered?",
                "Which Structure?", treeLabels.toArray(new String[trees.size()]), defChoice);
        if (choice != null) {
            plugin.getPrefs().setTemp("singletree", choice);
            for (final Tree t : trees) {
                if (t.getLabel().equals(choice)) {
                    // Scope to the chosen structure only: passing the full 'trees' collection here would make the size
                    // check in restoreFullModelAsNeeded() always trigger a full-model reset (and clear the current
                    // selection) whenever more than one structure exists, even if the choice matches  the structure the
                    // nav toolbar is already isolating
                    restoreFullModelAsNeeded(Collections.singleton(t));
                    return t;
                }
            }
        }
        return null; // user pressed canceled prompt. No need to check if full model needs to be reinstated
    }

    /* Should be called only outside PathManagerUI (#getMultipleTreesInternal() being the only exception)  */
    protected Collection<Tree> getMultipleTrees() {
        final Collection<Tree> trees = pathAndFillManager.getTrees();
        if (trees.isEmpty()) {
            return trees;
        }
        if (trees.size() == 1) {
            restoreFullModelAsNeeded(trees);
            return trees;
        }
        final ArrayList<String> treeLabels = new ArrayList<>(trees.size() + 1);
        trees.forEach(t -> treeLabels.add(t.getLabel()));
        Collections.sort(treeLabels);
        treeLabels.addFirst("   -- All --  ");
        final GuiUtils gUtilsActive = (hasFocus()) ? guiUtils : new GuiUtils(plugin.getActiveWindow());
        final List<String> choices = gUtilsActive.getMultipleChoices("Which Structure(s)?",
                treeLabels.toArray(new String[trees.size()]),"   -- All --  ");
        if (choices == null)
            return null; // no need to restore full model
        if (choices.contains("   -- All --  ")) {
            restoreFullModelAsNeeded(trees);
            return trees;
        }
        final List<Tree> toReturn = new ArrayList<>();
        for (final Tree t : trees) {
            if (choices.contains(t.getLabel())) {
                toReturn.add(t);
            }
        }
        restoreFullModelAsNeeded(toReturn);
        return (toReturn.isEmpty()) ? null : toReturn;
    }

    private Collection<Tree> getMultipleTreesInternal() {
        if (tree.getModel() == fullTreeModel)
            return this.getMultipleTrees();
        // the navigationToolbar is currently filtering for a single arbor
        return List.of(pathAndFillManager.getTree(navToolbar.arborChoice));
    }

    private Collection<Tree> getMultipleTreesFromScriptCall(final String description) {
        Collection<Tree> result = null;
        final Collection<Tree> trees = pathAndFillManager.getTrees();
        if (trees.size() == 1 || description.toLowerCase().contains("all")) {
            result = trees;
        } else for (final Tree t : trees) {
            if (t.getLabel().equals(description)) {
                result = Collections.singleton(t);
                break;
            }
        }
        restoreFullModelAsNeeded(result);
        return result;
    }

    /* Currently GUI Operations work as follows: Only commands called from PathMangerUI respect navigation toolbar
     * filtering. Outside commands use all tree(s) currently available. This method ensures that navigation toolbar
     * filtering is disable if user decided to perform an operation on a tree that is currently hidden by the nav.
     * toolbar filtering.
     */
    private void restoreFullModelAsNeeded(final Collection<Tree> treesChosenByUserElsewhere) {
        // do nothing if user did not select a valid collection or the navToolbar filtering is not active
        if (treesChosenByUserElsewhere == null || treesChosenByUserElsewhere.isEmpty() ||
                tree.getModel() == fullTreeModel || navToolbar == null)
            return;
        // if user selected more than one arbor or if user choice does not match the arbor currently being filtered,
        // // then filtering needs to be disabled
        if (treesChosenByUserElsewhere.size() > 1 ||
                (navToolbar.arborChoice != null && !navToolbar.arborChoice.equals(treesChosenByUserElsewhere.iterator().next().getLabel()))) {
            navToolbar.restoreFullModelState();
        }
    }

    protected void quickMeasurementsCmdError(final GuiUtils guiUtils) {
        guiUtils.error("Selected paths do not fulfill requirements for retrieval of choiceless measurements. "
                + "This can happen if e.g., paths are disconnected, or have been tagged with different type "
                + "flags combined in an unexpected way. Please use the options in the \"Measure\" prompt to "
                + "retrieve measurements.");
        updateTable();
    }

    /* (non-Javadoc)
     * @see PathAndFillListener#setFillList(java.lang.String[])
     */
    @Override
    public void setFillList(final List<Fill> fillList) {
        // ignored
    }

    public JToolBar getNavigationToolBar() {
        return navToolbar;
    }

    public JToolBar getProofReadingToolBar() {
        return proofReadingToolBar;
    }

    public JToolBar getFilteringToolBar() {
        return searchableBar;
    }

    /**
     * Base class for parallel path-processing helpers (fitting, multispectral
     * refinement, etc.). Encapsulates the shared SwingWorker + ExecutorService
     * pattern: show an optional parameter dialog, propagate settings from the
     * first worker to the rest, invoke all workers in parallel, then apply
     * results sequentially on the EDT.
     *
     * @param <T> the {@link Callable} type (e.g. {@link PathFitter},
     *            {@link MultiSpectralRefiner})
     */
    private abstract class AbstractRefineHelper<T extends Callable<Path>> {

        boolean promptHasBeenDisplayed;
        SwingWorker<Object, Object> worker;
        List<T> workers;

        /** The SciJava Command class used to configure parameters. */
        abstract Class<? extends Command> commandClass();

        /** Build a human-readable status string for the progress dialog. */
        abstract String statusMessage(int nPaths, int nThreads);

        /**
         * Read preferences from the first worker and propagate them to the
         * rest. Called inside {@code doInBackground()} before invokeAll.
         */
        abstract void propagateSettings(List<T> workers);

        /**
         * Apply results sequentially on the EDT after all parallel work is
         * done. Called inside {@code done()}.
         */
        abstract void applyResults(List<T> workers);

        /**
         * Whether the user should be prompted to adjust parameters. Returns
         * {@code null} if the user canceled, {@code true} to show the
         * parameter dialog, {@code false} to proceed directly.
         */
        abstract Boolean displayPromptRequired();

        /** Optional hook called in the {@code finally} block of {@code doInBackground()}. */
        void cleanup() {
            // default no-op
        }

        /** Optional hook called at the end of {@code done()}, before nulling workers. */
        void postExecute() {
            // default no-op
        }

        /**
         * Optional hook called in {@code done()}, after {@link #applyResults(List)}: a short summary to be left on
         * display over the path list for a few seconds, or null for none
         */
        String completionSummary() {
            return null;
        }

        void showPrompt() {
            showPromptAndThen(false);
        }

        void showPromptAndThen(final boolean thenExecute) {
            new SwingWorker<String, Object>() {
                @Override
                public String doInBackground() {
                    final CommandService cmdService = plugin.getContext().getService(CommandService.class);
                    try {
                        final CommandModule cm = cmdService.run(commandClass(), true).get();
                        if (!cm.isCanceled()) return "";
                    } catch (final InterruptedException | ExecutionException ignored) {
                        // do nothing
                    }
                    return null;
                }

                @Override
                protected void done() {
                    try {
                        promptHasBeenDisplayed = get() != null;
                    } catch (final InterruptedException | ExecutionException ex) {
                        SNTUtils.error(ex.getMessage(), ex);
                        promptHasBeenDisplayed = false;
                    }
                    if (thenExecute && promptHasBeenDisplayed) AbstractRefineHelper.this.execute();
                }
            }.execute();
        }

        protected synchronized void cancel(final boolean updateUIState) {
            if (worker != null) {
                synchronized (worker) {
                    worker.cancel(true);
                    if (updateUIState) plugin.getUI().resetState();
                    worker = null;
                }
            }
        }

        void executeUsingPromptAsNeeded() {
            if (workers == null || workers.isEmpty()) return;
            final Boolean prompt = displayPromptRequired();
            if (prompt == null) return; // user canceled
            if (prompt) {
                showPromptAndThen(true);
            } else {
                execute();
            }
        }

        void execute() {
            assert SwingUtilities.isEventDispatchThread();
            final SNTUI ui = plugin.getUI();
            final int preState = ui.getState();
            ui.changeState(SNTUI.FITTING_PATHS);
            final int nPaths = workers.size();
            final int processors = Math.min(nPaths, SNTPrefs.getThreads());
            final String statusMsg = statusMessage(nPaths, processors);
            ui.showStatus(statusMsg, false);
            setEnabledCommands(false);
            final GuiUtils.Overlay msg = guiUtils.overlayMsg(statusMsg, treeScrollPane);

            worker = new SwingWorker<>() {
                @Override
                protected Object doInBackground() {
                    try (final ExecutorService es = Executors.newFixedThreadPool(processors)) {
                        try {
                            propagateSettings(workers);
                            final AtomicInteger finished = new AtomicInteger();
                            final List<Callable<Path>> tasks = new ArrayList<>(nPaths);
                            for (final T w : workers) {
                                tasks.add(() -> {
                                    try {
                                        return w.call();
                                    } finally {
                                        final int n = finished.incrementAndGet();
                                        msg.setMessage(statusMsg + "\n" + n + "/" + nPaths + " done");
                                        msg.setProgress(n / (double) nPaths);
                                    }
                                });
                            }
                            final List<Future<Path>> results = es.invokeAll(tasks);
                            for (final Future<Path> result : results) result.get();
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                            msg.dispose();
                            // isCancelled() is true here this interruption came from our own cancel()
                            // (e.g. PathManagerUI#dispose() during shutdown)
                            if (!isCancelled()) {
                                guiUtils.error("An exception occurred. " + GuiUtils.consoleHint() + ".");
                                SNTUtils.error(e);
                            } else {
                                SNTUtils.log(statusMessage(0, 0) + " cancelled");
                            }
                        } catch (final ExecutionException | RuntimeException e) {
                            msg.dispose();
                            guiUtils.error("An exception occurred. " + GuiUtils.consoleHint() + ".");
                            SNTUtils.error(e);
                        } finally {
                            cleanup();
                            // shutdownNow(), not shutdown(): the latter only stops new submissions and lets
                            // already-running per-path tasks (AStarRefiner/PathFitter/MultiSpectralRefiner)
                            // finish on their own time
                            try { es.shutdownNow(); } catch (final Exception ignored) {}
                        }
                    }
                    return null;
                }

                @Override
                protected void done() {
                    if (workers != null) applyResults(workers);
                    refreshManager(true, false, getSelectedPaths(true));
                    final String summary = completionSummary();
                    if (summary == null) {
                        msg.dispose();
                    } else {
                        msg.setMessage(summary);
                        msg.disposeAfter(4000);
                    }
                    plugin.changeUIState(preState);
                    setEnabledCommands(true);
                    ui.showStatus(null, false);
                    postExecute();
                    workers = null;
                }
            };
            worker.execute();
        }
    }

    private class FitHelper extends AbstractRefineHelper<PathFitter> {

        // Alias for external callers that use the original field name
        List<PathFitter> pathsToFit;
        private FittingProgress progress;

        @Override
        Class<? extends Command> commandClass() {
            return PathFitterCmd.class;
        }

        @Override
        String statusMessage(final int nPaths, final int nThreads) {
            return (nThreads == 1) ? "Fitting 1 path..."
                    : "Fitting " + nPaths + " paths (" + nThreads + " threads)...";
        }

        @Override
        void propagateSettings(final List<PathFitter> workers) {
            final PathFitter ref = workers.getFirst();
            ref.readPreferences();
            progress = new FittingProgress(plugin.getUI(),
                    plugin.statusService, workers.size());
            for (int i = 0; i < workers.size(); i++) {
                final PathFitter pf = workers.get(i);
                pf.applySettings(ref);
                pf.setProgressCallback(i, progress);
            }
        }

        @Override
        void cleanup() {
            if (progress != null) progress.done();
        }

        @Override
        void applyResults(final List<PathFitter> workers) {
            workers.forEach(PathFitter::applyFit);
            // Wire up parent-child connections on the newly created fitted
            // copies so branch points render correctly
            workers.forEach(w -> w.getPath().rebuildConnectionsOfFittedVersion());
        }

        @Override
        Boolean displayPromptRequired() {
            final boolean prompt = !promptHasBeenDisplayed && plugin.getUI() != null
                    && plugin.getUI().askUserConfirmation;
            final String[] options = new String[] { "Yes. Adjust parameters...", "No. Use defaults.",
                    "No. Use last used settings." };
            if (prompt) {
                final String choice = guiUtils.getChoice(
                        "You have not yet adjusted fitting parameters. It is recommended that you do so at least once. Adjust them now?",
                        "Adjust Parameters?", options, options[0]);
                if (choice == null) {
                    return null;
                } else if (choice.equals(options[0])) {
                    return true;
                } else if (choice.equals(options[1])) {
                    plugin.getContext().getService(PrefService.class).clear(PathFitterCmd.class);
                    return false;
                }
            }
            return false;
        }

        // Backwards-compatible aliases
        protected synchronized void cancelFit(final boolean updateUIState) {
            cancel(updateUIState);
        }

        // No override of showPromptAndThen(): canceling the parameter
        // dialog now correctly cancels the operation, matching the behavior
        // of MultiSpectralRefineHelper and the base class.

        public void fitUsingPromptAsNeeded() {
            workers = pathsToFit;
            executeUsingPromptAsNeeded();
        }

        @SuppressWarnings("unused")
        public void fit() {
            workers = pathsToFit;
            execute();
        }

        @Override
        void postExecute() {
            pathsToFit = null;
        }
    }

    private class MultiSpectralRefineHelper extends AbstractRefineHelper<MultiSpectralRefiner> {

        // Alias for external callers that use the original field name
        List<MultiSpectralRefiner> refiners;

        @Override
        Class<? extends Command> commandClass() {
            return MultiSpectralRefinerCmd.class;
        }

        @Override
        String statusMessage(final int nPaths, final int nThreads) {
            return "Refining " + nPaths + " path(s) [nCorrect, " + nThreads + " thread(s)]...";
        }

        @Override
        void propagateSettings(final List<MultiSpectralRefiner> workers) {
            final MultiSpectralRefiner ref = workers.getFirst();
            ref.readPreferences();
            for (int i = 1; i < workers.size(); i++) {
                workers.get(i).applySettings(ref);
            }
        }

        @Override
        void applyResults(final List<MultiSpectralRefiner> workers) {
            int count = 0;
            for (final MultiSpectralRefiner r : workers) {
                if (r.succeeded()) { r.apply(); count++; }
            }
            SNTUtils.log("Multispectral refinement: " + count + "/" + workers.size() + " paths refined");
        }

        @Override
        Boolean displayPromptRequired() {
            // Always show the parameter dialog: spectral unmixing typically
            // requires iterative parameter tuning across multiple runs
            return true;
        }

        @Override
        void postExecute() {
            plugin.setUnsavedChanges(true);
            refiners = null;
        }

        public void refineUsingPromptAsNeeded() {
            workers = refiners;
            executeUsingPromptAsNeeded();
        }
    }

    /**
     * Post-hoc A* re-tracing of selected path(s): treats each path's existing nodes as waypoints
     * and re-derives the geometry between them with a fresh A* search, using whichever search
     * parameters are currently configured. Intended for paths traced manually (e.g. against data
     * streamed from disk/network, where running A* live is impractical).
     *
     * @see AStarRefiner
     */
    private class AStarRefineHelper extends AbstractRefineHelper<AStarRefiner> {

        // Alias for external callers that use the original field name
        List<AStarRefiner> refiners;

        @Override
        Class<? extends Command> commandClass() {
            // No parameter dialog: re-tracing simply reuses whichever A* search settings (cost
            // function, hessian, etc.) are already configured on the live SNT instance
            return null;
        }

        @Override
        String statusMessage(final int nPaths, final int nThreads) {
            return (nThreads == 1) ? "Re-tracing 1 path with A*..."
                    : "Re-tracing " + nPaths + " paths with A* (" + nThreads + " threads)...";
        }

        @Override
        void propagateSettings(final List<AStarRefiner> workers) {
            // no shared settings to propagate: each worker reuses the live SNT instance's
            // current, already-configured A* search parameters directly (see AStarRefiner)

            // Lock the channel/frame this batch is reading pixel data from. While set, BVV refuses
            // to start interactive tracing on a *different* channel/frame (same-channel tracing is
            // left unaffected see Bvv.Tracer#handleClick()), since workers below read this SNT
            // instance's shared image-data fields concurrently and switching them mid-batch would
            // race. Cleared in cleanup()
            plugin.setBatchRetraceChannelFrame(plugin.getChannel(), plugin.getFrame());
        }

        @Override
        void cleanup() {
            plugin.setBatchRetraceChannelFrame(null, null);
        }

        private String summary;

        @Override
        String completionSummary() {
            final String s = summary;
            summary = null;
            return s;
        }

        @Override
        void applyResults(final List<AStarRefiner> workers) {
            int count = 0;
            for (final AStarRefiner r : workers) {
                if (r.succeeded()) {
                    r.apply();
                    count++;
                }
            }
            final long restored = workers.stream().filter(r -> r.succeeded() && r.wasCached()).count();
            SNTUtils.log("A* re-trace: " + count + "/" + workers.size() + " path(s) re-traced"
                    + ((restored > 0) ? " (" + restored + " restored from saved progress)" : ""));
            summary = (restored > 0) ? "Done: " + (count - restored) + " re-traced, " + restored
                    + " restored from saved progress" : null;
            if (count < workers.size()) {
                guiUtils.centeredMsg((workers.size() - count) + "/" + workers.size()
                        + " path(s) could not be re-traced. " + GuiUtils.consoleHint() + ".", "Some Paths Not Re-traced");
            }
        }

        @Override
        Boolean displayPromptRequired() {
            return false; // no parameters to configure; go straight to execute()
        }

        @Override
        void postExecute() {
            plugin.setUnsavedChanges(true);
            refiners = null;
        }

        protected synchronized void cancelRetrace(final boolean updateUIState) {
            cancel(updateUIState);
        }

        public void retraceUsingPromptAsNeeded() {
            workers = refiners;
            executeUsingPromptAsNeeded();
        }
    }

    /** This class defines the model for the JTree hosting traced paths */
    class HelpfulTreeModel extends DefaultTreeModel {

        private static final long serialVersionUID = 1L;
        private final Map<Path, DefaultMutableTreeNode> pathToNodeMap = new HashMap<>();

        HelpfulTreeModel() {
            super(new DefaultMutableTreeNode(HelpfulJTree.ROOT_LABEL));
        }

        HelpfulTreeModel(final Path[] primaryPaths, final String treeLabel) {
            this();
            for (final Path primaryPath : primaryPaths) {
                if (treeLabel.equals(primaryPath.getTreeLabel()))
                    addNode(root(), primaryPath);
            }
        }

        DefaultMutableTreeNode root() {
            return (DefaultMutableTreeNode) root;
        }

        void addNode(final MutableTreeNode parent, final Path childPath) {
            final DefaultMutableTreeNode newNode = new DefaultMutableTreeNode(childPath);
            pathToNodeMap.put(childPath, newNode);
            insertNodeInto(newNode, parent, parent.getChildCount());
            childPath.getChildren().forEach(p -> addNode(newNode, p));
        }

        Map<Path, DefaultMutableTreeNode> getPathToNodeMap() {
            return pathToNodeMap;
        }
    }

    /** This class defines the JTree hosting traced paths */
    private class HelpfulJTree extends JTree {

        private static final long serialVersionUID = 1L;
        private static final String ROOT_LABEL = "All Paths";
        private final Searchable searchable;

        public HelpfulJTree() {
            super(new DefaultMutableTreeNode(HelpfulJTree.ROOT_LABEL));
            //putClientProperty(com.formdev.flatlaf.FlatClientProperties.TREE_WIDE_SELECTION, true );
            setLargeModel(true);
            setCellRenderer(new NodeRender());
            getSelectionModel().setSelectionMode(TreeSelectionModel.DISCONTIGUOUS_TREE_SELECTION);
            setExpandsSelectedPaths(true);
            setScrollsOnExpand(true);
            setRootVisible(false);
            setShowsRootHandles(true);
            // Native double-click toggle is replaced by our own handler below, so that in
            // stream mode double-click can zoom to the path instead of expanding/collapsing
            setToggleClickCount(0);
            setRowHeight(getFontMetrics(getFont()).getHeight()); // otherwise viewport too small!?
            searchable = SNTSearchableBar.newTreeSearchable(this);
            final Timer timer = new Timer(400, ev -> getSNT().getUI().getRecorder(false)
                    .recordCmd(String.format("snt.getUI().getPathManager().applySelectionFilter(\"%s\")",
                            searchable.getSearchingText())));
            timer.setRepeats(false);
            searchable.addSearchableListener(e -> {
                if (!timer.isRunning() && getSNT().getUI().getRecorder(false) != null && searchable.getSearchingText() != null
                        && !searchable.getSearchingText().isEmpty()) {
                    timer.start();
                }
            });
        }

        @Override
        public void setModel(final TreeModel newModel) {
            super.setModel(newModel);
            if (searchableBar != null)
                searchableBar.setStatusLabelPlaceholder(String.format("%d Path(s) listed", getNumberOfNodes()));
        }

        @Override
        protected void paintComponent(final Graphics g) {
            super.paintComponent(g);
            if (getModel() != null && getModel().getChildCount(getRoot()) < 1) { // if no model yet: avoid NPE until setPathList provides one
                GuiUtils.drawDragAndDropPlaceHolder(this, (Graphics2D) g);
            }
        }

        private DefaultMutableTreeNode getRoot() {
            final TreeModel m = getModel();
            if (m == null) return null;
            return (DefaultMutableTreeNode) m.getRoot();
        }

        public Set<Path> getSelectedPaths() {
            final TreePath[] selectionTreePath = getSelectionPaths();
            final Set<Path> selectedPaths = new HashSet<>();
            if (selectionTreePath == null)
                return selectedPaths;
            for (final TreePath tp : selectionTreePath) {
                final DefaultMutableTreeNode node = (DefaultMutableTreeNode) tp.getLastPathComponent();
                if (!node.isRoot()) {
                    selectedPaths.add((Path) node.getUserObject());
                }
            }
            return selectedPaths;
        }

        public Set<Path> getExpandedPaths() {
            final Set<Path> set = new HashSet<>();
            final TreeModel model = getModel();
            if (!(model instanceof HelpfulTreeModel))
                return set;

            final Map<Path, DefaultMutableTreeNode> pathToNodeMap = ((HelpfulTreeModel) model).getPathToNodeMap();
            for (final Map.Entry<Path, DefaultMutableTreeNode> entry : pathToNodeMap.entrySet()) {
                final TreePath treePath = new TreePath(entry.getValue().getPath());
                if (isExpanded(treePath)) {
                    set.add(entry.getKey());
                }
            }
            return set;
        }

        public void setSelectedPaths(final Collection<Path> set) {
            assert SwingUtilities.isEventDispatchThread();
            if (set == null || set.isEmpty()) return;

            final TreeModel model = getModel();
            if (!(model instanceof HelpfulTreeModel)) return;

            final Map<Path, DefaultMutableTreeNode> pathToNodeMap = ((HelpfulTreeModel) model).getPathToNodeMap();
            final boolean updateCTposition = set.size() == 1;

            for (final Path path : set) {
                final DefaultMutableTreeNode node = pathToNodeMap.get(path);
                if (node != null) {
                    addSelectionPath(new TreePath(node.getPath()));
                    if (updateCTposition && plugin != null) {
                        updateHyperstackPosition(path);
                    }
                }
            }
        }

        public void setExpandedPaths(final Collection<Path> set) {
            assert SwingUtilities.isEventDispatchThread();
            if (set == null || set.isEmpty()) return;

            final TreeModel model = getModel();
            if (!(model instanceof HelpfulTreeModel)) return;

            final Map<Path, DefaultMutableTreeNode> pathToNodeMap = ((HelpfulTreeModel) model).getPathToNodeMap();

            for (final Path path : set) {
                final DefaultMutableTreeNode node = pathToNodeMap.get(path);
                if (node != null) {
                    expandPath(new TreePath(node.getPath()));
                }
            }
        }

        public void repaintSelectedNodes() {
            final TreePath[] selectedPaths = getSelectionPaths();
            if (selectedPaths != null) {
                final DefaultTreeModel model = (DefaultTreeModel) getModel();
                for (final TreePath tp : selectedPaths) {
                    final DefaultMutableTreeNode node = (DefaultMutableTreeNode) (tp.getLastPathComponent());
                    model.nodeChanged(node);
                }
            }
        }

        public void reload() {
            final List<TreePath> expanded = new ArrayList<>();
            for (int i = 0; i < getRowCount() - 1; i++) {
                TreePath currPath = getPathForRow(i);
                TreePath nextPath = getPathForRow(i + 1);
                if (currPath.isDescendant(nextPath))
                    expanded.add(currPath);
            }
            // DefaultTreeModel#reload() invalidates every TreePath, which clears the JTree's selection as side effect:
            // snapshot it first and reapply it after, so callers of PathManagerUI#update()/#reload() do not silently
            // lose the current Path Manager selection (see restoreFullModelState())
            final Set<Path> selectedPathsBefore = getSelectedPaths();
            // see the same fix/rationale in NavigationToolbar#applyHideOthers
            final boolean existingEnableUIupdates = pathAndFillManager.enableUIupdates;
            pathAndFillManager.enableUIupdates = false;
            try {
                ((DefaultTreeModel) getModel()).reload();
                for (final TreePath path : expanded) expandPath(path);
                setSelectedPaths(selectedPathsBefore);
            } finally {
                pathAndFillManager.enableUIupdates = existingEnableUIupdates;
            }
        }

        int getNumberOfNodes() {
            return getNumberOfNodes(getModel(), getRoot()) - 1;// exclude hidden root
        }

        private int getNumberOfNodes(final TreeModel model, final Object node) {
            int count = 1;
            int nChildren = model.getChildCount(node);
            for (int i = 0; i < nChildren; i++) {
                count += getNumberOfNodes(model, model.getChild(node, i));
            }
            return count;
        }

    }

    private static class NodeRender extends DefaultTreeCellRenderer {

        private static final long serialVersionUID = 1L;
        private final TagChips chips = new TagChips();

        public NodeRender() {
            super();
            setClosedIcon(IconFactory.nodeIcon(null, false, false));
            setOpenIcon(IconFactory.nodeIcon(null, false, true));
            setLeafIcon(IconFactory.nodeIcon(null, true, false));
        }

        @Override
        public Component getTreeCellRendererComponent(final JTree tree,
                                                      final Object value, final boolean selected, final boolean expanded,
                                                      final boolean isLeaf, final int row, final boolean focused) {
            final Component c = super.getTreeCellRendererComponent(tree, value,
                    selected, expanded, isLeaf, row, focused);
            chips.clear();

            final TreePath tp = tree.getPathForRow(row);
            if (tp == null) return c;
            final DefaultMutableTreeNode node = (DefaultMutableTreeNode) tp.getLastPathComponent();
            if (node == null || node.isRoot()) return c;
            final Path p = (Path) node.getUserObject();

            // Color icon (unchanged logic)
            if (p.hasNodeColors())
                setIcon(IconFactory.nodeIconMulticolor(isLeaf, expanded));
            else if (p.getColor() != null)
                setIcon(IconFactory.nodeIcon(p.getColor(), isLeaf, expanded));

            // Fast exit for the common case: no tags at all
            // Use getName() for {} extraction and getText() for [] detection so
            // all bracket-delimited content is caught without calling getSWCType()
            final String name = p.getName();
            final String displayed = getText(); // set by the super call above
            final int curly = name.indexOf('{');
            final int bracket = displayed.indexOf('[');
            if (curly < 0 && bracket < 0) return c;

            // Metadata tags: scan displayed (= toString()) so [axon], [Single Point],
            // and [] blocks appended after {} are all captured
            chips.setChips((curly >= 0) ? TagChips.parseCustom(name) : null,
                    (bracket >= 0) ? TagChips.parseMeta(displayed) : null);

            // Clean display text. Base is derived from getName() so toString()
            if (!chips.isEmpty()) {
                final String base = (curly >= 0) ? name.substring(0, curly).trim() : name;
                // strip any [] embedded in name that appear before '{'
                setText(bracket >= 0 ? TagChips.stripMeta(base) : base);
            }
            return c;
        }

        @Override
        public Dimension getPreferredSize() {
            final Dimension d = super.getPreferredSize();
            return new Dimension(d.width + chips.extraWidth(this), d.height);
        }

        @Override
        protected void paintComponent(final Graphics g) {
            super.paintComponent(g);
            chips.paint(g, this);
        }
    }

    private void setEnabledCommands(final boolean enabled) {
        assert SwingUtilities.isEventDispatchThread();
        tree.setEnabled(enabled);
        menuBar.setEnabled(enabled);
    }

    /**
     * Repaints the Path Manager view for the given paths. Public hook used by
     * external mutators (e.g. the Curation Assistant's review-tag actions in
     * {@code CurationManager}) that change path names directly and need the
     * table to pick the change up; bypasses the heavier viewer-update pass
     * because path mutations like tag-suffix edits don't affect 3D viewers.
     *
     * @param paths the paths whose representation in the manager needs to
     *              refresh; {@code null} or empty repaints the current
     *              selection.
     */
    public void refreshForPaths(final Collection<Path> paths) {
        refreshManager(false, false, paths);
    }

    private void refreshManager(final boolean refreshCmds,
                                final boolean refreshViewers, final Collection<Path> selectedPaths)
    {
        if (refreshViewers)
            plugin.updateAllViewers(); // will call #update()
        else if (tree.getSelectionCount() == 0)
            tree.reload();
        else
            tree.repaintSelectedNodes();
        if (refreshCmds && selectedPaths != null) {
            if (selectedPaths.size() == 1)
                updateCmdsOneSelected(selectedPaths.iterator().next());
            else
                updateCmdsManyOrNoneSelected(selectedPaths);
        }
    }

    /**
     * Refreshes (Repaints) the Path Manager JTree. Gets called by
     * {@link SNT#isOnlySelectedPathsVisible()} to reflect changes in path colors,
     * etc.
     */
    public void update() {
        update(false);
    }

    /**
     * Refreshes (Repaints) the Path Manager JTree.
     *
     * @param selectedPathsOnly Whether only selected nodes in the JTree should be
     *                          updated (repainted). If {@code false} all nodes are
     *                          updated.
     */
    public void update(final boolean selectedPathsOnly) {
        if (!SwingUtilities.isEventDispatchThread()) {
            // JTree is not thread-safe, and a queued setPathList() may still be rebuilding its model.
            // Queued events run in order, so this will run after it
            SwingUtilities.invokeLater(() -> update(selectedPathsOnly));
            return;
        }
        if (selectedPathsOnly)
            tree.repaintSelectedNodes();
        else
            tree.reload();
    }

    /** Reloads the contents of {@link PathAndFillManager} */
    public void reload() {
        setPathList(null, true);
    }

    private void closeTable() {
        final TableDisplay tableDisplay = getTableDisplay();
        if (tableDisplay != null) tableDisplay.close();
        table = null;
    }

    private boolean tableIsBeingDisplayed() {
        return getTableDisplay() != null;
    }

    protected void updateTable() {
        final TableDisplay tableDisplay = getTableDisplay();
        if (tableDisplay != null) tableDisplay.update();
    }

    private TableDisplay getTableDisplay() {
        if (table == null) return null;
        final List<TableDisplay> displays = plugin.getContext().getService(DisplayService.class)
                .getDisplaysOfType(TableDisplay.class);
        if (displays == null) return null;
        for (final TableDisplay d : displays) {
            if (d != null && d.isDisplaying(table)) return d;
        }
        return null;
    }

    protected SNTTable getTable() {
        if (table == null || !tableIsBeingDisplayed()) {
            // Create a new table if it does not exist or is cached but it has been closed.
            // Resetting the table on the latter scenario improves GUI usability.
            table = new SNTTable();
        }
        return table;
    }

    /**
     * Gets the SNT instance associated with this Path Manager.
     *
     * @return the SNT instance
     */
    public SNT getSNT() {
        return plugin;
    }

    /**
     * Gets the PathAndFillManager instance.
     *
     * @return the PathAndFillManager instance
     */
    public PathAndFillManager getPathAndFillManager() {
        return pathAndFillManager;
    }

    /**
     * Gets the JTree component used to display paths.
     *
     * @return the JTree component
     */
    public JTree getJTree() {
        return tree;
    }

    /**
     * Gets the Searchable interface for the JTree.
     *
     * @return the Searchable interface
     */
    public Searchable getSearchable() {
        return tree.searchable;
    }

    /**
     * Selects paths matching a morphometric criteria.
     *
     * @param property The morphometric property ("Length", "Path order", etc.) as
     *                 listed in the "Morphology filter" menu (case-sensitive).
     * @param min      the lowest value (exclusive) in the filter
     * @param max      the highest value (exclusive) in the filter
     * @throws IllegalArgumentException if {@code property} was not recognized. Note
     *                                  that some filtering options listed in the
     *                                  GUI may not be supported.	 */
    public void applySelectionFilter(final String property, Number min, Number max) throws IllegalArgumentException {
        searchableBar.doMorphoFiltering(getSelectedPaths(true),
                (property.endsWith("...")) ? property.replace("...", "") : property, min, max);
    }

    /**
     * Sets whether selection filters should be combined. This is equivalent to toggling the 'filter' button
     * in Path Manager's UI
     *
     * @param enable if true, selection filters are combined
     */
    public void setCombinedSelectionFilters(final boolean enable) {
        searchableBar.setSubFilteringEnabled(enable);
    }

    /**
     * Applies a custom tag/ color to selected Path(s).
     *
     * @param customTagOrColor The tag (or color) to be applied to selected Paths. Specifying "null color" will remove
     *                         color tags from selected paths.
     */
    @SuppressWarnings("unused")
    public void applyTag(final String customTagOrColor) throws IllegalArgumentException {
        final ColorRGB color = ("null color".equalsIgnoreCase(customTagOrColor)) ? null : new ColorRGB(customTagOrColor);
        if (color != null && color.getRed() == 0 && color.getGreen() == 0 && color.getBlue() == 0) {
            // then parsing failed
            applyCustomTags(getSelectedPaths(true), customTagOrColor);
            update();
        } else {
            final Collection<Path> paths = getSelectedPaths(true);
            paths.forEach( p-> p.setColor(color));
            refreshManager(true, true, paths);
        }
    }

    /**
     * Applies a default (built-in) tag to selected Path(s).
     *
     * @param defaultTags The tags to be applied to selected Paths, as listed in the
     *                    "Tag" menu, e.g.,
     *                    {@value MultiPathActionListener#CHANNEL_TAG_CMD},
     *                    {@value MultiPathActionListener#FRAME_TAG_CMD},
     *                    {@value MultiPathActionListener#COUNT_TAG_CMD}, etc.
     */
    public void applyDefaultTags(final String... defaultTags) throws IllegalArgumentException {
        final Collection<Path> paths = getSelectedPaths(true);
        for (final String tag : defaultTags) {
            removeOrReapplyDefaultTag(paths, tag, true, false);
        }
        refreshManager(false, false, paths);
    }

    void applyActiveTags(final Collection<Path> paths) {
        final List<String> activeTags = guessTagsCurrentlyActive();
        activeTags.forEach( tag -> removeOrReapplyDefaultTag(paths, tag, true, false));
    }

    String untaggedPathName(final Path p) {
        return MultiPathActionListener.TAG_DEFAULT_PATTERN.matcher(p.getName()).replaceAll("");
    }

    /** Should be the only method called for toggling built-in tags **/
    private void removeOrReapplyDefaultTag(final Collection<Path> paths, final String cmd, final boolean reapply, final boolean interactiveUI) {
        switch (cmd) {
            case MultiPathActionListener.CHANNEL_TAG_CMD -> {
                paths.forEach(p -> p.setName(CHANNEL_TAG_PATTERN.matcher(p.getName()).replaceAll("")));
                if (reapply)
                    paths.forEach(p -> p.setName(p.getName() + " [Ch:" + p.getChannel() + "]"));
            }
            case MultiPathActionListener.FRAME_TAG_CMD -> {
                paths.forEach(p -> p.setName(FRAME_TAG_PATTERN.matcher(p.getName()).replaceAll("")));
                if (reapply)
                    paths.forEach(p -> p.setName(p.getName() + " [T:" + p.getFrame() + "]"));
            }
            case MultiPathActionListener.SLICE_TAG_CMD -> {
                paths.forEach(p -> p.setName(SLICE_TAG_PATTERN.matcher(p.getName()).replaceAll("")));
                if (reapply)
                    paths.forEach(p -> p.setName(p.getName() + " [Z:" + (p.getZUnscaled(0) + 1) + "]"));
            }
            case MultiPathActionListener.TREE_TAG_CMD -> {
                paths.forEach(p -> p.setName(TREE_TAG_PATTERN.matcher(p.getName()).replaceAll("")));
                if (reapply)
                    paths.forEach(p -> p.setName(p.getName() + " [" + SYM_TREE + p.getTreeLabel() + "]"));
            }
            case MultiPathActionListener.N_CHILDREN_TAG_CMD -> {
                paths.forEach(p -> p.setName(CHILDREN_TAG_PATTERN.matcher(p.getName()).replaceAll("")));
                if (reapply)
                    paths.forEach(p -> p.setName(p.getName() + " [" + SYM_CHILDREN + p.getChildren().size() + "]"));
            }
            case "Extension Angle...", PathStatistics.PATH_EXT_ANGLE_XY, PathStatistics.PATH_EXT_ANGLE_XZ,
                 PathStatistics.PATH_EXT_ANGLE_ZY, PathStatistics.PATH_EXT_ANGLE, PathStatistics.PATH_EXT_ANGLE_REL -> {
                paths.forEach(p -> p.setName(ANGLE_TAG_PATTERN.matcher(p.getName()).replaceAll("")));
                if (reapply) {
                    final boolean relative = cmd.toLowerCase().contains("rel");
                    paths.forEach(p -> {
                        double value;
                        if (cmd.contains("XZ"))
                            value = p.getExtensionAngleXZ();
                        else if (cmd.contains("ZY"))
                            value = p.getExtensionAngleZY();
                        else if (cmd.contains("XY"))
                            value = p.getExtensionAngleXY();
                        else
                            value = p.getExtensionAngle3D(relative);
                        p.setName(String.format(Locale.US, "%s [%s%.1f]", p.getName(), SYM_ANGLE, value));
                    });
                }
            }
            case MultiPathActionListener.ORDER_TAG_CMD -> {
                paths.forEach(p -> p.setName(ORDER_TAG_PATTERN.matcher(p.getName()).replaceAll("")));
                if (reapply)
                    paths.forEach(p -> p.setName(p.getName() + " [" + SYM_ORDER + p.getOrder() + "]"));
            }
            case MultiPathActionListener.LENGTH_TAG_CMD -> {
                paths.forEach(p -> p.setName(LENGTH_TAG_PATTERN.matcher(p.getName()).replaceAll("")));
                if (reapply) {
                    paths.forEach(p -> {
                        final String lengthTag = " [" + SYM_LENGTH + p.getRealLengthString() + p.spacing_units + "]";
                        p.setName(p.getName() + lengthTag);
                    });
                }
            }
            case MultiPathActionListener.MEAN_RADIUS_TAG_CMD -> {
                paths.forEach(p -> p.setName(RADIUS_TAG_PATTERN.matcher(p.getName()).replaceAll("")));
                if (reapply) {
                    paths.forEach(p -> {
                        final String radiusTag = " [" + SYM_RADIUS + SNTUtils.formatDouble(p.getMeanRadius(), 3) + p.spacing_units + "]";
                        p.setName(p.getName() + radiusTag);
                    });
                }
            }
            case MultiPathActionListener.COUNT_TAG_CMD -> {
                paths.forEach(p -> p.setName(MARKER_TAG_PATTERN.matcher(p.getName()).replaceAll("")));
                if (reapply) {
                    paths.forEach(p -> {
                        final String countTag = " [" + SYM_MARKER + p.getSpineOrVaricosityCount() + "]";
                        p.setName(p.getName() + countTag);
                    });
                }
            }
            case MultiPathActionListener.SLICE_LABEL_TAG_CMD -> {
                if (reapply) { // Special case: not toggleable: Nothing to remove
                    if (noValidImagePlusError()) return;
                    int errorCounter = 0;
                    for (final Path p : paths) {
                        try {
                            String label = plugin.getImagePlus().getStack().getShortSliceLabel(
                                    plugin.getImagePlus().getStackIndex(p.getChannel(), p.getZUnscaled(0) + 1, // 1-based index,
                                            p.getFrame()));
                            if (label == null || label.isEmpty()) {
                                errorCounter++;
                                continue;
                            }
                            label = label.replace("[", "(");
                            label = label.replace("]", ")");
                            final String existingTags = extractTagsFromPath(p);
                            if (!existingTags.contains(label))
                                p.setName(p.getName() + " {" + label + ((existingTags.isEmpty()) ? ""
                                        : ", ") + existingTags + "}");
                        } catch (final IllegalArgumentException | IndexOutOfBoundsException ignored) {
                            errorCounter++;
                        }
                    }
                    if (errorCounter > 0) {
                        final String errorMsg = "It was not possible to retrieve labels for " +
                                errorCounter + "/" + paths.size() + " paths.";
                        if (interactiveUI)
                            guiUtils.error(errorMsg);
                        else
                            System.out.println(errorMsg);
                    }
                }
            }
            default -> throw new IllegalArgumentException("Unrecognized tag '" + cmd + "'. Not a default option?");
        }
        selectTagCheckBoxMenu(cmd, reapply);
        if (interactiveUI) refreshManager(false, false, paths);
    }

    /**
     * Selects paths matching a text-based criteria, or a list of SWC type flags
     *
     * @param query The matching text, as it would have been typed in the "Text filtering" box.
     *              If query encodes an integer list (e.g., "[1,3,5]"), paths are selected based on their SWC type flag
     */
    public void applySelectionFilter(final String query) throws IllegalArgumentException {
        if (query != null && query.startsWith("[") && query.endsWith("]")) {
            final String q =  query.substring( 1, query.length() - 1);
            final List<Integer> types = Arrays.stream(q.split("\\s*,\\s*")).map(Integer::parseInt).toList();
            if (!types.isEmpty()) {
                final Collection<Path> paths = searchableBar.getPaths();
                paths.removeIf(path -> !types.contains(path.getSWCType()));
                tree.setSelectedPaths(paths);
            }
            return;
        }
        final List<Integer> hits = searchableBar.getSearchable().findAll(query);
        if (hits != null && !hits.isEmpty()) {
            final int[] array = hits.stream().mapToInt(i -> i).toArray();
            tree.addSelectionRows(array);
        }
    }

    /**
     * Selects paths matching a morphometric criteria.
     *
     * @param property The morphometric property ("Length", "Path order", etc.) as
     *                 listed in the "Morphology filter" menu (case-sensitive).
     * @param criteria the filtering criteria.
     * @throws IllegalArgumentException if {@code property} was not recognized. Note
     *                                  that some filtering options listed in the
     *                                  GUI may not be supported.
     */
    public void applySelectionFilter(final String property, Number criteria) throws IllegalArgumentException {
        searchableBar.doMorphoFiltering(getSelectedPaths(true),
                (property.endsWith("...")) ? property.replace("...", "") : property, criteria, criteria);
    }

    /**
     * Gets the collection of paths listed in the Path Manager as a {@link Tree}
     * object. All paths are retrieved if none are currently selected.
     *
     * @return the Tree holding the Path collection
     */
    public Tree geSelectedPathsAsTree() {
        return new Tree(getSelectedPaths(true));
    }

    /**
     * Clears the current path selection.
     */
    public void clearSelection() {
        SwingUtilities.invokeLater(tree::clearSelection);
    }

    /**
     * Selects all paths.
     */
    public void selectAll() {
        tree.setSelectionInterval(0, tree.getRowCount());
    }

    /**
     * Selects a specific path in the Path Manager.
     *
     * @param path the path to be selected. If the path is not found in the manager,
     *             the selection remains unchanged. If null active selection (if any)
     *             is cleared.
     */
    public void select(final Path path) {
        SwingUtilities.invokeLater(() -> {
            tree.clearSelection();
            if (path != null) tree.setSelectedPaths(List.of(path));
        });
    }

    /**
     * Runs a menu command.
     *
     * @param cmd The command to be run, exactly as listed in the PathManagerUI's
     *            menu bar or Right-click contextual menu
     * @throws IllegalArgumentException if {@code cmd} was not found.
     */
    public void runCommand(final String cmd) throws IllegalArgumentException {
        if (!runCustomCommand(cmd) && !plugin.getUI().runCustomCommand(cmd))
            plugin.getUI().runSNTCommandFinderCommand(cmd);
    }

    protected boolean runCustomCommand(final String cmd) {
        if (MultiPathActionListener.DELETE_CMD.equals(cmd)) {
            deletePaths(getSelectedPaths(true));
            return true;
        } else if (MultiPathActionListener.REBUILD_CMD.equals(cmd)) {
            rebuildRelationShips();
            return true;
        } else if (MultiPathActionListener.MATCH_PATHS_ACROSS_TIME_CMD.equals(cmd)) {
            final HashMap<String, Object> inputs = new HashMap<>();
            inputs.put("paths", getSelectedPaths(true));
            inputs.put("applyDefaults", true);
            (plugin.getUI().new DynamicCmdRunner(PathMatcherCmd.class, inputs)).run();
            return true;
        } else if (MultiPathActionListener.ASSIGN_DISTINCT_COLORS.equals(cmd)) {
            assignDistinctColors(getSelectedPaths(true));
            return true;
        } else if (MultiPathActionListener.ASSIGN_DISTINCT_COLORS_CB.equals(cmd)) {
            assignDistinctColorsColorblindSafe(getSelectedPaths(true));
            return true;
        }
        return false;
    }

    /**
     * Runs a menu command with options.
     *
     * @param cmd  The command to be run, exactly as listed in the PathManagerUI's
     *             menu bar or Right-click contextual menu
     * @param args the option(s) that would fill the command's prompt. e.g.,
     *             'runCommand("Branch-based Color Mapping...", "X coordinates", "Cyan Hot.lut")'
     * @throws IllegalArgumentException if {@code cmd} was not found, or if it is
     *                                  not supported.
     */
    public void runCommand(final String cmd, String... args) throws IllegalArgumentException, IOException {
        final boolean noArgs = args == null || args.length == 0 || args[0].trim().isEmpty();
        if (noArgs) {
            runCommand(cmd);
            return;
        }
        switch (cmd) {
            case MultiPathActionListener.HISTOGRAM_TREES_CMD -> {
                if (args.length == 1) {
                    runDistributionAnalysisCmd("All", args[0], false);
                } else {
                    runDistributionAnalysisCmd(args[0], args[1], (args.length > 2) && Boolean.parseBoolean(args[2]));
                }
            }
            case MultiPathActionListener.HISTOGRAM_PATHS_CMD -> runHistogramPathsCmd(getSelectedPaths(true), args[0], //
                    (args.length > 1) && Boolean.parseBoolean(args[1]), //
                    (args.length > 2) ? args[2] : null, //
                    (args.length > 3) && Boolean.parseBoolean(args[3]));
            case MultiPathActionListener.COLORIZE_TREES_CMD -> {
                if (args.length == 2) {
                    runColorCodingCmd("All", args[0], args[1]);
                } else if (args.length > 2) {
                    runColorCodingCmd(args[0], args[1], args[2]);
                } else {
                    throw new IllegalArgumentException("Not enough arguments...");
                }
            }
            case (MultiPathActionListener.HISTOGRAM_2D_CMD) -> {
                final Map<String, Object> input = new HashMap<>();
                input.put("tree", new Tree(getSelectedPaths(true)));
                input.put("dataset", plugin.getDataset()); // null safe
                input.put("measurementChoice1", args[0]);
                if (args.length > 1) input.put("measurementChoice2", args[1]);
                if (args.length > 2) input.put("colorMapChoice", args[2]);
                final CommandService cmdService = plugin.getContext().getService(CommandService.class);
                cmdService.run(TwoDHistCmd.class, true, input);
            }
            case MultiPathActionListener.COLORIZE_PATHS_CMD -> {
                if (args.length > 1) {
                    runColorCodingCmd(geSelectedPathsAsTree(), true, args[0], args[1]);
                } else {
                    throw new IllegalArgumentException("Not enough arguments...");
                }
            }
            case MultiPathActionListener.CONVERT_TO_ROI_CMD -> {
                if (args.length == 1) {
                    runRoiConverterCmd(args[0], null);
                } else {
                    runRoiConverterCmd(args[0], args[1]);
                }
            }
            case MultiPathActionListener.COLORIZE_REMOVE_CMD -> {
                ColorMapper.unMap(getSelectedPaths(true));
                plugin.updateAllViewers();
            }
            case null, default ->
                    throw new IllegalArgumentException("Unsupported command or invalid options for '" + cmd + "'");
        }
    }

    private void runRoiConverterCmd(final String type, final String view) throws IllegalArgumentException {
        final Map<String, Object> input = new HashMap<>();
        input.put("tree", geSelectedPathsAsTree());
        input.put("imp", plugin.getImagePlus());
        input.put("roiChoice", type);
        input.put("viewChoice", (view==null) ? "XY (default)" : view);
        input.put("useSWCcolors", false);
        input.put("avgWidth", true);
        input.put("discardExisting", false);
        final CommandService cmdService = plugin.getContext().getService(CommandService.class);
        cmdService.run(ROIExporterCmd.class, true, input);
    }

    private void runColorCodingCmd(final String singleTreeDescriptor, final String metric, final String lutName) throws IllegalArgumentException, IOException {
        final Collection<Tree> trees = getMultipleTreesFromScriptCall(singleTreeDescriptor);
        if (trees == null) throw new IllegalArgumentException("Not a recognized choice "+ singleTreeDescriptor);
        runColorCodingCmd(trees.iterator().next(), false, metric, lutName);
    }

    private void runColorCodingCmd(final Tree tree, final boolean onlyConnectivitySafeMetrics, final String metric, final String lutName) throws IllegalArgumentException, IOException {
        final Map<String, Object> input = new HashMap<>();
        input.put("trees", List.of(tree));
        input.put("measurementChoice", metric);
        input.put("lutChoice", lutName);
        input.put("runFigCreator", false);
        input.put("dataset", plugin.getDataset()); // null safe
        input.put("removeColorCoding", null);
        input.put("onlyConnectivitySafeMetrics", onlyConnectivitySafeMetrics);
        final LUTService lutService = plugin.getContext().getService(LUTService.class);
        input.put("colorTable", lutService.loadLUT(lutService.findLUTs().get(lutName)));
        final CommandService cmdService = plugin.getContext().getService(CommandService.class);
        cmdService.run(TreeMapperCmd.class, true, input);
    }

    private void runHistogramPathsCmd(final Collection<Path> paths, final String metric1, final Boolean polar1,
                                      final String metric2, final Boolean polar2) {
        final Map<String, Object> input = new HashMap<>();
        final Tree tree = new Tree(paths);
        tree.setLabel("Selected Paths");
        input.put("tree", tree);
        input.put("calledFromPathManagerUI", true);
        input.put("onlyConnectivitySafeMetrics", true);
        if (metric1 != null) input.put("measurementChoice1", metric1);
        if (polar1 != null) input.put("polar1", polar1);
        if (metric2 != null) input.put("measurementChoice2", metric2);
        if (polar2 != null) input.put("polar2", polar2);
        input.put("dataset", plugin.getDataset()); // null safe
        final CommandService cmdService = plugin.getContext().getService(CommandService.class);
        cmdService.run(DistributionBPCmd.class, true, input);
    }

    private void runDistributionAnalysisCmd(final String treeCollectionDescriptor, final String metric, final boolean polar) throws IllegalArgumentException {
        final Collection<Tree> trees = getMultipleTreesFromScriptCall(treeCollectionDescriptor);
        if (trees == null) throw new IllegalArgumentException("Not a recognized choice "+ treeCollectionDescriptor);
        runDistributionAnalysisCmd(trees, metric, polar);
    }

    private void runDistributionAnalysisCmd(final Collection<Tree> trees, final String metric, final Boolean polar) {
        final CommandService cmdService = plugin.getContext().getService(CommandService.class);
        final Map<String, Object> input = new HashMap<>();
        input.put("trees", trees);
        input.put("calledFromPathManagerUI", true);
        if (metric != null) input.put("measurementChoice", metric);
        if (polar != null) input.put("polar", polar);
        cmdService.run(DistributionCPCmd.class, true, input);
    }

    protected boolean measurementsUnsaved() {
        return validTableMeasurements() && table.hasUnsavedData();
    }

    private boolean validTableMeasurements() {
        return table != null && table.getRowCount() > 0 && table
                .getColumnCount() > 0;
    }

    protected void measureCells() {
        if (measureUI != null) {
            if (plugin.isUnsavedChanges() || guiUtils.getConfirmation("A Measurements prompt seems to be already open. Close it?",
                    "Measurements Prompt Already Open")) {
                measureUI.dispose();
                measureUI = null;
            } else {
                measureUI.toFront();
            }
        }
        if (measureUI == null) {
            final Collection<Tree> trees = getMultipleTreesInternal();
            if (trees == null) return;
            measureUI = new MeasureUI(plugin, trees);
            measureUI.addWindowListener(new WindowAdapter() {
                @Override
                public void windowClosing(final WindowEvent e) {
                    measureUI = null;
                }
            });
            measureUI.setVisible(true);
        }
    }

    private final class JTreeMenuItem extends JMenuItem implements ActionListener {

        private static final long serialVersionUID = 1L;
        private static final String COLLAPSE_ALL_CMD = "Collapse All";
        private static final String COLLAPSE_SELECTED_LEVEL= "Collapse Selected Level";
        private static final String EXPAND_ALL_CMD = "Expand All";
        private static final String EXPAND_SELECTED_LEVEL = "Expand Selected Level";
        private static final String SELECT_NONE_CMD = "Deselect / Select All";

        private JTreeMenuItem(final String tag) {
            super(tag);
            setIcon(tag);
            addActionListener(this);
            if (SELECT_NONE_CMD.equals(tag)) {
                setToolTipText("Commands processing multiple paths will\n"
                        + "process the entire list when no selection exists");
                ScriptRecorder.setRecordingCall(this, "snt.getUI().getPathManager().clearSelection()");
            }
        }

        void setIcon(final String tag) {
            final IconFactory.GLYPH iconGlyph = switch (tag) {
                case COLLAPSE_ALL_CMD -> IconFactory.GLYPH.ARROWS_DLUR;
                case COLLAPSE_SELECTED_LEVEL -> IconFactory.GLYPH.CARET_DOWN;
                case EXPAND_ALL_CMD -> IconFactory.GLYPH.RESIZE;
                case EXPAND_SELECTED_LEVEL -> IconFactory.GLYPH.CARET_UP;
                case SELECT_NONE_CMD -> IconFactory.GLYPH.CHECK_DOUBLE;
                default -> null;
            };
            if (iconGlyph != null) setIcon(IconFactory.menuIcon(iconGlyph));
        }

        @Override
        public void actionPerformed(final ActionEvent e) {
            switch (e.getActionCommand()) {
                case SELECT_NONE_CMD -> tree.clearSelection();
                case EXPAND_ALL_CMD -> GuiUtils.Trees.expandAllNodes(tree);
                case COLLAPSE_ALL_CMD -> GuiUtils.Trees.collapseAllNodes(tree);
                case COLLAPSE_SELECTED_LEVEL, EXPAND_SELECTED_LEVEL -> {
                    final TreePath selectedPath = tree.getSelectionPath();
                    if (selectedPath == null) {
                        guiUtils.error("No path selected.");
                        return;
                    }
                    if (EXPAND_SELECTED_LEVEL.equals(e.getActionCommand()))
                        GuiUtils.Trees.expandNodesOfSameLevel(tree, selectedPath);
                    else
                        GuiUtils.Trees.collapseNodesOfSameLevel(tree, selectedPath);
                }
                default -> SNTUtils.error("Unexpectedly got an event from an unknown source: " + e);
            }
        }
    }

    private final class JTreeCheckboxMenuItem extends JCheckBoxMenuItem implements ItemListener {

        private static final long serialVersionUID = 1L;
        private static final String TOGGLE_NAV_TOOLBAR = "Navigation Toolbar";

        private JTreeCheckboxMenuItem(final String text, final boolean state) {
            super(text, state);
            setIcon(text);
            addItemListener(this);
        }

        void setIcon(final String text) {
            if (TOGGLE_NAV_TOOLBAR.equals(text)) {
                IconFactory.assignIcon(this, IconFactory.GLYPH.NAVIGATE);
            }
        }

        @Override
        public void itemStateChanged(final ItemEvent e) {
            final AbstractButton button = (AbstractButton) e.getItemSelectable();
            if (TOGGLE_NAV_TOOLBAR.equals(button.getActionCommand())) {
                navToolbar.setVisible(e.getStateChange() == ItemEvent.SELECTED);
            } else {
                SNTUtils.error("Unexpectedly got an event from an unknown source: " + e);
            }
        }
    }

    /** A compiled Find/Replace pair (see {@link #promptFindReplace(String, String)}) */
    private record FindReplace(Pattern pattern, String replacement) {

        boolean matches(final String input) {
            return pattern.matcher(input).find();
        }

        String apply(final String input) {
            return pattern.matcher(input).replaceAll(Matcher.quoteReplacement(replacement));
        }
    }

    /**
     * Prompts for a Find/Replace pair, honoring the [Cc] (case sensitive) and [.*] (wildcards) options of the
     * search bar. Without wildcards the Find string is matched literally
     *
     * @param title       the prompt title
     * @param defaultFind the initial content of the Find field
     * @return the pair, or null if the prompt was canceled or no Find string was entered
     */
    private FindReplace promptFindReplace(final String title, final String defaultFind) {
        final boolean caseSensitive = getSearchable().isCaseSensitive();
        final boolean wildcards = getSearchable().isWildcardEnabled();
        final String[] labels = {"<HTML>Find", "<HTML>Replace&nbsp;"};
        if (caseSensitive) labels[0] += " <i>[Cc]</i> ";
        if (wildcards) labels[0] += " <i>[.*]</i> ";
        labels[0] += "&nbsp;";
        final String[] input = guiUtils.getStrings(title, labels, new String[]{defaultFind, ""},
                "<HTML>Use <i>[Cc]</i> and <i>[.*]</i> in the search bar to refine matching");
        if (input == null || input[0] == null || input[0].isEmpty() || input[1] == null)
            return null; // user pressed cancel or chose no inputs
        final StringBuilder regex = new StringBuilder(caseSensitive ? "" : "(?i)");
        if (wildcards) {
            // Literal text between wildcards: '*' matches any run of characters, '?' any single one
            final StringBuilder literal = new StringBuilder();
            for (final char c : input[0].toCharArray()) {
                if (c == '*' || c == '?') {
                    if (!literal.isEmpty()) regex.append(Pattern.quote(literal.toString()));
                    literal.setLength(0);
                    regex.append((c == '*') ? ".*" : ".");
                } else {
                    literal.append(c);
                }
            }
            if (!literal.isEmpty()) regex.append(Pattern.quote(literal.toString()));
        } else {
            regex.append(Pattern.quote(input[0]));
        }
        try {
            return new FindReplace(Pattern.compile(regex.toString()), input[1]);
        } catch (final IllegalArgumentException ex) {
            guiUtils.error("Find pattern invalid: " + ex.getMessage());
            return null;
        }
    }

    /** ActionListener for commands operating exclusively on a single path */
    private class SinglePathActionListener implements ActionListener {

        private static final String RENAME_CMD = "Rename...";
        private static final String DUPLICATE_CMD = "Duplicate...";
        private static final String EXPLORE_FIT_CMD = "Explore/Preview Fit";
        private static final String STRAIGHTEN = "Straighten...";
        private static final String NODE_PROFILER = "Node Profiler...";
        private final MultiPathActionListener multiPathActionListener;

        SinglePathActionListener(final MultiPathActionListener fallbackMultiPathActionListener) {
            this.multiPathActionListener = fallbackMultiPathActionListener;
        }

        @Override
        public void actionPerformed(final ActionEvent e) {

            // Rename: no selection means all paths, as in multi-path commands. Other commands need a selection
            final boolean isRename = RENAME_CMD.equals(e.getActionCommand());
            final List<Path> selectedPaths = getSelectedPaths(isRename);
            if (isRename && selectedPaths.size() > 1) {
                // Multiple paths: rename by Find/Replace pattern
                multiPathActionListener.commands.get(MultiPathActionListener.RENAME_BY_PATTERN_CMD)
                        .execute(selectedPaths, MultiPathActionListener.RENAME_BY_PATTERN_CMD);
                return;
            } else if (selectedPaths.size() != 1) {
                guiUtils.error("This command accepts only a single path. Please re-run after having only one path selected.");
                return;
            }
            final Path p = selectedPaths.getFirst();
            switch (e.getActionCommand()) {
                case RENAME_CMD -> {
                    final String s = guiUtils.getString(
                            "Rename this path to (clear to reset name):", "Rename Path", p
                                    .getName());
                    if (s == null) return; // user pressed cancel
                    synchronized (getPathAndFillManager()) {
                        if (s.trim().isEmpty()) {
                            p.setName("");
                        } else if (getPathAndFillManager().getPathFromName(s, false) != null) {
                            guiUtils.error("There is already a path named:\n('" + s + "')");
                            return;
                        } else {// Otherwise this is OK, change the name:
                            p.setName(s);
                            plugin.setUnsavedChanges(true);
                        }
                        refreshManager(false, false, Collections.singleton(p));
                    }
                }
                case DUPLICATE_CMD -> {
                    final HashMap<String, Object> inputs = new HashMap<>();
                    inputs.put("path", p);
                    (plugin.getUI().new DynamicCmdRunner(DuplicateCmd.class, inputs)).run();
                }
                case EXPLORE_FIT_CMD -> {
                    if (!plugin.accessToValidImageData()) {
                        guiUtils.error("No valid image data is accessible for fitting.");
                        return;
                    }
                    // Streamed data (e.g. BVV), or a materialized crop (single- or multichannel - see
                    // activeCTForPixelSampling()): PathFitter (see exploreFit()/new PathFitter(plugin, p)) always
                    // samples plugin.getLoadedData(), which is fundamentally single-channel/single-frame
                    // regardless of how many channels the resident ImagePlus/crop actually has (see
                    // SNT#getLoadedData()). Unlike the bulk FitCommand (which already calls
                    // resolveActiveCTPathSelection()), this single-path action had no such check - a path off
                    // the active channel/frame would otherwise be silently fitted against the wrong data
                    final int[] activeCT = activeCTForPixelSampling();
                    if (activeCT != null && (p.getChannel() != activeCT[0] || p.getFrame() != activeCT[1])) {
                        guiUtils.error("This path is not associated with the active channel ("
                                + activeCT[0] + ")/frame (" + activeCT[1] + "), which is all "
                                + "that streamed data can currently fit against.");
                        return;
                    }
                    if (!plugin.uiReadyForModeChange() && plugin.getEditingPath() != null
                            && !p.equals(plugin.getEditingPath())) {
                        guiUtils.error("Please finish current operation before exploring fit.");
                        return;
                    }
                    if (fittingHelper == null)
                        fittingHelper = new FitHelper();
                    exploreFit(p, fittingHelper);
                }
                case STRAIGHTEN -> straightenPath(p);
                case NODE_PROFILER -> {
                    // NB: not noValidImagePlusError(): NodeProfiler, like PathProfiler, only ever reads pixel data
                    // via the supplied Dataset, which plugin.getDataset() now also builds from streamed data
                    // (e.g. BVV's ctSlice3d) when no ImagePlus is resident
                    if (!plugin.accessToValidImageData()) {
                        guiUtils.error("No valid image data is accessible for profiling.");
                        return;
                    }
                    // See PlotProfileCommand
                    final net.imagej.Dataset dataset = plugin.getDataset();
                    final int[] activeCT = activeCTForPixelSampling();
                    if (activeCT != null && isSingleSlice(dataset)
                            && (p.getChannel() != activeCT[0] || p.getFrame() != activeCT[1])) {
                        guiUtils.error("This path is not associated with the active channel ("
                                + activeCT[0] + ")/frame (" + activeCT[1] + "), which is all "
                                + "that streamed data can currently profile against.");
                        return;
                    }
                    final HashMap<String, Object> input = new HashMap<>();
                    input.put("path", p);
                    input.put("dataset", dataset);
                    (plugin.getUI().new DynamicCmdRunner(NodeProfiler.class, input)).run();
                }
                default -> SNTUtils.error("Unexpectedly got an event from an unknown source: " + e);
            }
        }
    }

    private void exploreFit(final Path p, final FitHelper fittingHelper) {
        assert SwingUtilities.isEventDispatchThread();

        // Announce computation
        final SNTUI ui = plugin.getUI();
        final String statusMsg = "Fitting " + p.toString();
        ui.showStatus(statusMsg, false);
        setEnabledCommands(false);
        new Thread(() -> {

            final Path existingFit = p.getFitted();

            // No image is displayed if run on EDT
            final SwingWorker<?, ?> worker = new SwingWorker<>() {

                @Override
                protected Object doInBackground() throws Exception {

                    try {

                        final Boolean prompt = fittingHelper.displayPromptRequired();
                        if (prompt == null) {
                            return null; // user pressed cancel
                        } else if (prompt) {
                            final CommandService cmdService = plugin.getContext().getService(CommandService.class);
                            final CommandModule cm = cmdService.run(PathFitterCmd.class, true).get();
                            if (cm.isCanceled())
                                return null;
                        }
                        // discard existing fit, in case a previous fit exists
                        p.setUseFitted(false);
                        p.setFitted(null);

                        // Compute verbose fit using settings from last PathFitterCmd run
                        final PathFitter fitter = new PathFitter(plugin, p);
                        fitter.setShowAnnotatedView(true);
                        fitter.readPreferences();
                        final Future<Path> future;
                        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
                            future = executor.submit(fitter);
                        }
                        future.get();

                    } catch (InterruptedException | ExecutionException
                             | RuntimeException e) {
                        guiUtils.error(
                                "Unfortunately an exception occurred. " + GuiUtils.consoleHint());
                        SNTUtils.error(e);
                    }
                    return "";
                }

                @Override
                protected void done() {
                    try {
                        if (get() != null) { // otherwise user pressed cancel in a prompt
                            // this is just a preview cmd: Reinstate previous fit, if any
                            p.setFitted(null);
                            p.setFitted(existingFit);
                            // Show both original and fitted paths
                            if (plugin.showOnlySelectedPaths)
                                ui.togglePathsChoice();
                            plugin.enableEditMode(true);
                            plugin.setEditingPath(p);
                            promptForExploreFitManual();
                        }
                    } catch (final InterruptedException | ExecutionException e) {
                        SNTUtils.error(e);
                    } finally {
                        setEnabledCommands(true);
                    }
                }
            };
            worker.execute();
        }).start();
    }

    private void promptForExploreFitManual() {
        if (!plugin.getUI().askUserConfirmation || !plugin.getPrefs().getBoolean("efprompt", true))
            return;
        final boolean[] options = guiUtils.getConfirmationAndOption(
                "You can peruse the fit by navigating the <i>Cross-section View</i> stack. " //
                        + "Cross section planes will automatically synchronize with tracing canvas(es).<br>"
                        + "Would you like to open the online manual for further details?", //
                "Fly-through Animation Usage", "Do not remind me again about this",
                true, new String[] {"Yes. Open Manual", "Dismiss"});
        if (options != null && options[0])
            GuiUtils.openURL("https://imagej.net/plugins/snt/manual#explorepreview-fit");
        plugin.getPrefs().set("efprompt", options !=null && !options[1]);
    }

    private void straightenPath(final Path p) {
        if (noValidImagePlusError()) return;
        if (p.size() < 2) {
            guiUtils.error("Path must have at least two nodes.");
            return;
        }
        final String defChoice = plugin.getPrefs().getTemp("straight-w", "40");
        final Double width = guiUtils.getDouble("Width of straightened image (in pixels):", "Width...",
                Integer.valueOf(defChoice));
        if (width == null)
            return;
        if (Double.isNaN(width)) {
            guiUtils.error("Invalid value. Width must be a valid non-negative integer.");
            return;
        }
        plugin.getPrefs().setTemp("straight-w", String.valueOf(width.intValue()));
        try {
            final PathStraightener straightener = new PathStraightener(p, plugin);
            straightener.setWidth(width.intValue());
            straightener.straighten().show();
        } catch (final Exception ex) {
            guiUtils.error("An exception occurred during straightening. This typically happens when "
                    + "decomposed polyline(s) of small paths become too short. " + GuiUtils.consoleHint() + ".");
            SNTUtils.error(ex);
        }
    }

    private void applyCustomTags(final Collection<Path> selectedPaths, String customTag) {
        customTag = customTag.replace("[", "(");
        customTag = customTag.replace("]", ")");
        for (final Path p : selectedPaths) {
            p.setName(p.getName() + " {" + customTag + "}");
        }
    }

    private void selectTagCheckBoxMenu(final String name, final boolean select) {
        for (final Component c1 : tagsMenu.getMenuComponents()) {
            if ((c1 instanceof JMenu)) {
                for (final Component c2 : ((JMenu) c1).getMenuComponents()) {
                    if (c2 instanceof JCheckBoxMenuItem && ((JCheckBoxMenuItem) c2).getActionCommand().equals(name))
                        ((JCheckBoxMenuItem) c2).setSelected(select);
                }
            } else if (c1 instanceof JCheckBoxMenuItem && ((JCheckBoxMenuItem) c1).getActionCommand().equals(name))
                ((JCheckBoxMenuItem) c1).setSelected(select);
        }
    }

    private List<String> guessTagsCurrentlyActive() {
        List<String> selected = new ArrayList<>();
        for (final Component c1 : tagsMenu.getMenuComponents()) {
            if ((c1 instanceof JMenu)) {
                for (final Component c2 : ((JMenu) c1).getMenuComponents()) {
                    if (c2 instanceof JCheckBoxMenuItem && ((JCheckBoxMenuItem) c2).isSelected())
                        selected.add(((JCheckBoxMenuItem) c2).getActionCommand());
                }
            } else if (c1 instanceof JCheckBoxMenuItem && c1 != proofReadingToolBar.toggleMenuItem && ((JCheckBoxMenuItem) c1).isSelected())
                selected.add(((JCheckBoxMenuItem) c1).getActionCommand());
        }
        return selected;
    }

    private void deselectAllTagsMenu() {
        for (final Component c1 : tagsMenu.getMenuComponents()) {
            if ((c1 instanceof JMenu)) {
                for (final Component c2 : ((JMenu) c1).getMenuComponents()) {
                    if (c2 instanceof JCheckBoxMenuItem)
                        ((JCheckBoxMenuItem) c2).setSelected(false);
                }
            } else if (c1 instanceof JCheckBoxMenuItem && c1 != proofReadingToolBar.toggleMenuItem )
                ((JCheckBoxMenuItem) c1).setSelected(false);
        }
    }

    /** ActionListener for JCheckBoxMenuItem's "default tags" */
    private final class TagMenuItem extends JCheckBoxMenuItem implements ActionListener {

        private static final long serialVersionUID = 1L;

        private TagMenuItem(final String tag) {
            super(tag, false);
            addActionListener(this);
            switch (tag) {
                case MultiPathActionListener.SLICE_TAG_CMD -> {
                    setToolTip("Z:");
                    setIcon(IconFactory.menuIcon('Z', true));
                }
                case MultiPathActionListener.CHANNEL_TAG_CMD -> {
                    setToolTip("Ch:");
                    setIcon(IconFactory.menuIcon('C', true));
                }
                case MultiPathActionListener.FRAME_TAG_CMD -> {
                    setToolTip("T:");
                    setIcon(IconFactory.menuIcon('T', true));
                }
                case MultiPathActionListener.LENGTH_TAG_CMD -> {
                    setIcon(IconFactory.menuIcon(IconFactory.GLYPH.RULER_VERTICAL));
                    setToolTip(SYM_LENGTH);
                }
                case MultiPathActionListener.TREE_TAG_CMD -> {
                    setIcon(IconFactory.menuIcon(IconFactory.GLYPH.ID_ALT));
                    setToolTip(SYM_TREE);
                }
                case MultiPathActionListener.N_CHILDREN_TAG_CMD -> {
                    setIcon(IconFactory.menuIcon(IconFactory.GLYPH.CHILDREN));
                    setToolTip(SYM_CHILDREN);
                }
                case MultiPathActionListener.MEAN_RADIUS_TAG_CMD -> {
                    setIcon(IconFactory.menuIcon(IconFactory.GLYPH.CIRCLE));
                    setToolTip(SYM_RADIUS);
                }
                case MultiPathActionListener.COUNT_TAG_CMD -> {
                    setIcon(IconFactory.menuIcon(IconFactory.GLYPH.MAP_PIN));
                    setToolTip(SYM_MARKER);
                }
                case MultiPathActionListener.ORDER_TAG_CMD -> {
                    setIcon(IconFactory.menuIcon(IconFactory.GLYPH.BRANCH_CODE));
                    setToolTip(SYM_ORDER);
                }
                default -> {
                }
                // do nothing
            }
            ScriptRecorder.setRecordingCall(this, "snt.getUI().getPathManager().applyDefaultTags(\"" + tag + "\")");
        }

        private void setToolTip(final String symbol) {
            setToolTipText("List symbol: '[" + symbol + "]'");
        }

        @Override
        public void actionPerformed(final ActionEvent e) {
            final List<Path> selectedPaths = getSelectedPaths(true);
            if (selectedPaths.isEmpty()) {
                guiUtils.error("There are no traced paths.");
                setSelected(false);
                return;
            }
            removeOrReapplyDefaultTag(selectedPaths, getActionCommand(), isSelected(), true);
        }

    }

    private JMenuItem tagAngleMenuItem() {
        final JMenuItem jmi = new JMenuItem("Extension Angle...", IconFactory.menuIcon(IconFactory.GLYPH.ANGLE_RIGHT));
        jmi.setToolTipText("List symbol: '[" + SYM_ANGLE + "]'");
        ScriptRecorder.setRecordingCall(jmi, "snt.getUI().getPathManager().runCommand(\"Extension Angle...\")");
        jmi.addActionListener(e -> {
            final List<Path> selectedPaths = getSelectedPaths(true);
            if (selectedPaths.isEmpty()) {
                guiUtils.error("There are no traced paths.");
                return;
            }
            final HashMap<String, Object> input = new HashMap<>();
            input.put("paths", selectedPaths);
            input.put("tagOnly", true);
            (plugin.getUI().new DynamicCmdRunner(FilterOrTagPathsByAngleCmd.class, input)).run();
        });
        return jmi;

    }

    /** ActionListener for commands that can operate on multiple paths */
    private class MultiPathActionListener implements ActionListener {

        private static final String APPEND_ALL_CHILDREN_CMD = "Append All Children To Selection";
        private static final String APPEND_DIRECT_CHILDREN_CMD = "Append Direct Children To Selection";
        private static final String ASSIGN_DISTINCT_COLORS = "Distinct Colors";
        private static final String ASSIGN_DISTINCT_COLORS_CB = "Distinct Colors (CVD)";
        private static final String ASSIGN_CUSTOM_COLOR = "Other... "; // must be unique: space to differentiate CUSTOM_TAG_CMD
        private static final String COLORS_MENU = "Color";
        private static final String DELETE_CMD = "Delete...";
        private static final String AUTO_CONNECT_CMD = "Auto-connect...";
        private static final String COMBINE_CMD = "Combine...";
        private static final String CONCATENATE_CMD = "Concatenate...";
        private static final String REVERSE_CMD = "Reverse...";
        private static final String MERGE_PRIMARY_PATHS_CMD = "Create Shared Root (Soma)...";
        private static final String REBUILD_CMD = "Rebuild...";
        private static final String DOWNSAMPLE_CMD = "Downsample...";
        private static final String Z_CORRECTION_CMD = "Correct Z-Shrinkage...";
        private static final String CUSTOM_TAG_CMD = "Other...";
        private static final String RENAME_BY_PATTERN_CMD = "Rename by Pattern...";
        private static final String FIT_CMD = "Fit Path(s)...";
        private static final String UNFIT_CMD = "Un-fit Path(s)";
        private static final String REPLACE_TAG_CMD = "Replace...";
        private static final String LENGTH_TAG_CMD = "Length";
        private static final String MEAN_RADIUS_TAG_CMD = "Mean Radius";
        private static final String ORDER_TAG_CMD = "Path Order";
        private static final String TREE_TAG_CMD = "Arbor ID";
        private static final String N_CHILDREN_TAG_CMD = "No. of Children";
        private static final String CHANNEL_TAG_CMD = "Traced Channel";
        private static final String FRAME_TAG_CMD = "Traced Frame";
        private static final String SLICE_TAG_CMD = "Z-slice of First Node";
        private static final String COUNT_TAG_CMD = "No. of Spine/Varicosity Markers";
        private static final String SLICE_LABEL_TAG_CMD = "Slice Labels";

        private static final String REMOVE_TAGS_CMD = "Remove Tags...";
        private static final String FILL_OUT_CMD = "Fill Out...";
        private static final String RESET_FITS = "Discard Fit(s)...";
        private static final String FLATTEN_FITS = "Flatten Fit(s)...";
        private static final String SPECIFY_CT_POSITION_CMD = "Specify Channel/Frame...";
        private static final String SPECIFY_RADIUS_CMD = "Specify Constant Radius...";
        private static final String SPECIFY_COUNTS_CMD = "Specify No. Spine/Varicosity Markers...";
        private static final String DISCONNECT_CMD = "Disconnect...";
        private static final String INTERPOLATE_MISSING_RADII = "Correct Radii...";
        private static final String MULTI_SPECTRAL_REFINE_CMD = "Multispectral Refinement...";
        private static final String A_STAR_REFINE_CMD = "Re-trace with A*...";

        private static final String CONVERT_TO_ROI_CMD = "Convert to ROIs...";
        private static final String SEND_TO_LABKIT_CMD = "Load Labkit With Selected Path(s)...";
        private static final String SEND_TO_TWS_CMD = "Load TWS With Selected Path(s)...";
        private static final String CONVERT_TO_SKEL_CMD = "Skeletonize...";
        private static final String CONVERT_TO_SWC_CMD = "Export Selection as SWC...";
        private static final String PLOT_PROFILE_CMD = "Path Profiler...";

        // color mapping commands
        private static final String COLORIZE_TREES_CMD = "Cell-based Color Mapping...";
        private static final String COLORIZE_PATHS_CMD = "Path-based Color Mapping...";
        private static final String COLORIZE_REMOVE_CMD = "Remove Existing Color Mapping(s)...";

        // measure commands
        private static final String MEASURE_TREES_CMD = "Measure Cell(s)...";
        private static final String MEASURE_PATHS_CMD = "Measure Path(s)...";
        // distribution commands
        private static final String HISTOGRAM_PATHS_CMD = "Path-based Distributions...";
        private static final String HISTOGRAM_TREES_CMD = "Cell-based Distributions...";
        private static final String HISTOGRAM_2D_CMD = "Two-Dimensional Histograms...";

        // timelapse analysis, etc.
        private static final String MATCH_PATHS_ACROSS_TIME_CMD = "Match Paths Across Time...";
        private static final String TIME_PROFILE_UNMATCHED_CMD = "Time Profile (Morphometry)...";
        private static final String TIME_PROFILE_MATCHED_CMD = "Summarized Growth...";
        private static final String TIME_PROFILER_CMD = "Time Profile (Intensities)...";
        private static final String TIME_COLOR_CODING_CMD = "Color Code Paths Across Time...";
        private static final String GROWTH_ANALYSIS_CMD = "Growth Analysis...";
        private static final String MULTI_METRIC_PLOT_CMD = "Multimetric Plot...";
        private static final String DENSITIES_EXTRACT_CMD = "Compute Densities from Annotations...";
        private static final String DENSITIES_COLOR_CODING_CMD = "Color Code Paths Using Densities...";
        private static final String DENSITIES_PROFILE_CMD = "Density Profiles...";
        private static final String DETECT_PERIMAXIMA_CMD = "Detect Maxima Around Paths...";
        private static final String DETECT_SWELLINGS_CMD = "Detect Swellings Along Paths...";
        private static final String DETECT_LABEL_PROXIMITY_CMD = "Detect Label Proximity...";

        // Custom tag definition: anything flanked by curly braces
        private static final Pattern TAG_CUSTOM_PATTERN = Pattern.compile(" ?\\{.*}");
        private static final Pattern TAG_DEFAULT_PATTERN = Pattern.compile(" ?\\[.*]");

        // Command interface for handling path operations
        private interface PathCommand {
            void execute(List<Path> selectedPaths, String cmd);

            boolean canExecute(List<Path> selectedPaths);
        }

        // Command registry
        private final Map<String, PathCommand> commands = new HashMap<>();

        // Initialize commands in constructor
        private void initializeCommands() {
            // Selection commands
            commands.put(APPEND_ALL_CHILDREN_CMD, new AppendChildrenCommand(true));
            commands.put(APPEND_DIRECT_CHILDREN_CMD, new AppendChildrenCommand(false));

            // Color commands
            commands.put(ASSIGN_DISTINCT_COLORS, new AssignDistinctColorsCommand());
            commands.put(ASSIGN_DISTINCT_COLORS_CB, new AssignDistinctColorsColorblindSafeCommand());
            commands.put(ASSIGN_CUSTOM_COLOR, new AssignCustomColorCommand());
            commands.put(COLORS_MENU, new ColorMenuCommand());
            commands.put(COLORIZE_TREES_CMD, new ColorizeTreesCommand());
            commands.put(COLORIZE_PATHS_CMD, new ColorizePathsCommand());
            commands.put(COLORIZE_REMOVE_CMD, new ColorizeRemoveCommand());
            commands.put(TIME_COLOR_CODING_CMD, new TimeColorCodingCommand());
            commands.put(DENSITIES_COLOR_CODING_CMD, new SpineColorCodingCommand());

            // Analysis commands
            commands.put(PLOT_PROFILE_CMD, new PlotProfileCommand());
            commands.put(MEASURE_TREES_CMD, new MeasureTreesCommand());
            commands.put(MEASURE_PATHS_CMD, new MeasurePathsCommand());
            commands.put(HISTOGRAM_PATHS_CMD, new HistogramPathsCommand());
            commands.put(HISTOGRAM_TREES_CMD, new HistogramTreesCommand());
            commands.put(HISTOGRAM_2D_CMD, new Histogram2DCommand());

            // Time analysis/varicosity commands
            commands.put(TIME_PROFILE_UNMATCHED_CMD, new TimeProfileUngroupedCommand());
            commands.put(TIME_PROFILE_MATCHED_CMD, new TimeProfileGroupedCommand());
            commands.put(TIME_PROFILER_CMD, new TimeProfilerCommand());
            commands.put(DENSITIES_PROFILE_CMD, new SpineProfileCommand());
            commands.put(MULTI_METRIC_PLOT_CMD, new MultiMetricPlotCommand());
            commands.put(DENSITIES_EXTRACT_CMD, new SpineExtractCommand());
            commands.put(MATCH_PATHS_ACROSS_TIME_CMD, new MatchPathsAcrossTimeCommand());
            commands.put(GROWTH_ANALYSIS_CMD, new GrowthAnalysisCommand());
            commands.put(DETECT_PERIMAXIMA_CMD, new DetectVaricositiesCommand());
            commands.put(DETECT_SWELLINGS_CMD, new DetectSwellingsCommand());
            commands.put(DETECT_LABEL_PROXIMITY_CMD, new DetectLabelProximityCommand());

            // Modification commands
            commands.put(RENAME_BY_PATTERN_CMD, new RenameByPatternCommand());
            commands.put(REVERSE_CMD, new ReverseCommand());
            commands.put(CONCATENATE_CMD, new ConcatenateCommand());
            commands.put(COMBINE_CMD, new CombineCommand());
            commands.put(AUTO_CONNECT_CMD, new AutoConnectCommand());
            commands.put(MERGE_PRIMARY_PATHS_CMD, new MergePrimaryPathsCommand());
            commands.put(DISCONNECT_CMD, new DisconnectCommand());
            commands.put(REBUILD_CMD, new RebuildCommand());
            commands.put(DOWNSAMPLE_CMD, new DownsampleCommand());
            commands.put(Z_CORRECTION_CMD, new ZCorrectionCommand());

            // Tag commands
            commands.put(CUSTOM_TAG_CMD, new CustomTagCommand());
            commands.put(REPLACE_TAG_CMD, new ReplaceTagCommand());
            commands.put(REMOVE_TAGS_CMD, new RemoveTagsCommand());
            commands.put(SLICE_LABEL_TAG_CMD, new SliceLabelTagCommand());

            // Export/conversion commands
            commands.put(CONVERT_TO_ROI_CMD, new ConvertToRoiCommand());
            commands.put(CONVERT_TO_SWC_CMD, new ConvertToSwcCommand());
            commands.put(CONVERT_TO_SKEL_CMD, new ConvertToSkelCommand());
            commands.put(SEND_TO_LABKIT_CMD, new SendToLabkitCommand());
            commands.put(SEND_TO_TWS_CMD, new SendToTwsCommand());

            // Path property commands
            commands.put(FILL_OUT_CMD, new FillOutCommand());
            commands.put(SPECIFY_CT_POSITION_CMD, new SpecifyCTPosCommand());
            commands.put(SPECIFY_RADIUS_CMD, new SpecifyRadiusCommand());
            commands.put(SPECIFY_COUNTS_CMD, new SpecifyCountsCommand());
            commands.put(INTERPOLATE_MISSING_RADII, new InterpolateMissingRadiiCommand());
            commands.put(RESET_FITS, new ResetFitsCommand());
            commands.put(FLATTEN_FITS, new FlattenFitsCommand());
            commands.put(MULTI_SPECTRAL_REFINE_CMD, new MultiSpectralRefineCommand());
            commands.put(A_STAR_REFINE_CMD, new AStarRefineCommand());

            // Utility commands
            commands.put(DELETE_CMD, new DeleteCommand());

            // Fit command (special case with dynamic text)
            commands.put(FIT_CMD, new FitCommand());
            commands.put(UNFIT_CMD, new UnfitCommand());
        }

        private void selectChildren(final List<Path> paths, final boolean recursive) {
            final List<Path> toAdd = new ArrayList<>();
            for (final Path p : paths) {
                if (recursive) {
                    TreeUtils.collectDescendants(p, toAdd);
                } else {
                    TreeUtils.collectChildren(p, toAdd);
                }
            }
            paths.addAll(toAdd);
            refreshManager(true, false, paths);
            tree.setSelectedPaths(paths);
        }

        // Constructor
        public MultiPathActionListener() {
            initializeCommands();
        }

        @Override
        public void actionPerformed(final ActionEvent e) {
            final String cmd = e.getActionCommand();
            final List<Path> selectedPaths = getSelectedPaths(true);

            if (selectedPaths.isEmpty()) {
                guiUtils.error("There are no traced paths.");
                return;
            }

            // Execute command
            PathCommand command = commands.get(cmd);
            if (command != null) {
                if (command.canExecute(selectedPaths)) {
                    command.execute(selectedPaths, cmd);
                }
            } else {
                SNTUtils.error("Unexpectedly got an event from an unknown source: " + e);
            }
        }

        // Command implementations
        private class AppendChildrenCommand implements PathCommand {
            private final boolean includeAll;

            public AppendChildrenCommand(boolean includeAll) {
                this.includeAll = includeAll;
            }

            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                if (tree.getSelectionCount() == 0) {
                    guiUtils.error("No Path(s) are currently selected.");
                } else {
                    selectChildren(selectedPaths, includeAll);
                }
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class AssignDistinctColorsCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                removeColorNodesPrompt(selectedPaths);
                assignDistinctColors(selectedPaths);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class AssignDistinctColorsColorblindSafeCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                removeColorNodesPrompt(selectedPaths);
                assignDistinctColorsColorblindSafe(selectedPaths);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class AssignCustomColorCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final Color color = guiUtils.getColor("Choose New Color Tag for Selected Path(s):",
                        null, (String[]) null);
                if (color != null) applyColorToSelectedPaths(new SNTColor(color), selectedPaths);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class ColorMenuCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                applyColorToSelectedPaths(colorMenu.getSelectedSWCColor(), selectedPaths);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class PlotProfileCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                // NB: not noValidImagePlusError() (requires a RAM-resident ImagePlus): PathProfiler only ever
                // reads pixel data via the supplied Dataset: plugin.getDataset()  builds one from streamed
                // data (e.g. BVV's ctSlice3d) when no ImagePlus is resident, so gate on that instead
                if (!plugin.accessToValidImageData()) {
                    guiUtils.error("No valid image data is accessible for profiling.");
                    return;
                }
                final net.imagej.Dataset dataset = plugin.getDataset();
                if (activeCTForPixelSampling() != null && isSingleSlice(dataset)) {
                    // Streamed data whose sources could not be stacked (see SNT#getDataset()), or a crop that is
                    // itself still single-channel (see SNT#getMaterializedCropChannel()): getDataset() then falls
                    // back to wrapping just that one active CT slice, unlike a resident ImagePlus's (or a genuinely
                    // multichannel crop's) full multichannel/multi-frame Dataset. Paths off that channel/frame
                    // can't be profiled from it. NB: intentionally NOT gated on plugin.isMaterializedCrop()
                    // alone - a multichannel crop (see Materialize_Multichannel_Region.groovy) makes
                    // activeCTForPixelSampling() return null too, same as a resident multichannel ImagePlus,
                    // so every path's own channel/frame is used unrestricted via the full Dataset instead
                    selectedPaths = resolveActiveCTPathSelection(selectedPaths);
                    if (selectedPaths == null) return;
                }
                warnOnTimeLapse(selectedPaths);
                final HashMap<String, Object> input = new HashMap<>();
                input.put("tree", new Tree(selectedPaths));
                input.put("dataset", dataset);
                (plugin.getUI().new DynamicCmdRunner(PathProfiler.class, input)).run();
            }

            private void warnOnTimeLapse(final List<Path> selectedPaths) {
                final boolean timelapse = selectedPaths.stream().anyMatch(p -> p.getFrame() != 1);
                if (!timelapse) return;
                Boolean nag = plugin.getPrefs().getTemp("timeprofile-nag", true);
                if (nag) {
                    nag = guiUtils.getConfirmation2(
                            "Intensity profiles across time (e.g., calcium dynamics) can be obtained using " +
                            "Analyze › Time-lapses › " + MultiPathActionListener.TIME_PROFILER_CMD,
                            "Tip: Time-lapse Profiles",
                            "Got it", "Got It. Stop Reminding Me");
                    plugin.getPrefs().setTemp("timeprofile-nag", nag);
                }
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class MeasureTreesCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                selectionDoesNotReflectCompleteTreesWarning(selectedPaths);
                measureCells();
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class MeasurePathsCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final HashMap<String, Object> inputs = new HashMap<>();
                inputs.put("paths", selectedPaths);
                inputs.put("table", getTable());
                (plugin.getUI().new DynamicCmdRunner(PathAnalyzerCmd.class, inputs)).run();
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class ReverseCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                // Filter to primary paths only
                final List<Path> primaryPaths = selectedPaths.stream()
                        .filter(p -> p.getOrder() < 2)
                        .toList();

                if (primaryPaths.isEmpty()) {
                    guiUtils.error("Only primary paths can be reversed.");
                    return;
                }

                // Count children across all selected primary paths
                final int totalChildren = primaryPaths.stream().mapToInt(TreeUtils::countDescendants).sum();

                // Warn if some selected paths are not primary
                if (primaryPaths.size() < selectedPaths.size()) {
                    if (!guiUtils.getConfirmation(
                            (selectedPaths.size() - primaryPaths.size()) + " of the selected paths are not primary " +
                                    "and will be skipped. Continue with " + primaryPaths.size() + " primary path(s)?",
                            "Non-Primary Paths Excluded")) {
                        return;
                    }
                }

                // Analyze for "Orient Tree" option: collect all paths in the tree(s)
                final Set<Path> treePaths = collectTreePaths(primaryPaths);
                final PointInImage rootLocation = findTreeRoot(treePaths);
                final List<Path> misorientedPaths = (rootLocation != null)
                        ? TreeUtils.findPathsNeedingReversal(treePaths, rootLocation)
                        : Collections.emptyList();
                final boolean canOrientTree = !misorientedPaths.isEmpty();

                // Build options
                final String optionSimple = "Reverse orientation only";
                final String optionWithChildren = "Reverse and update " + totalChildren + " child branch point(s)";
                final String optionOrientTree = "Orient tree toward root (" + misorientedPaths.size() + " path(s) need reversal)";

                final List<String> optionList = new ArrayList<>();
                optionList.add(optionSimple);
                if (totalChildren > 0) {
                    optionList.add(optionWithChildren);
                }
                if (canOrientTree) {
                    optionList.add(optionOrientTree);
                }
                final String[] options = optionList.toArray(new String[0]);

                final String message = buildReverseMessage(primaryPaths.size(), totalChildren,
                        misorientedPaths.size(), treePaths.size(), optionSimple);

                final String choice = guiUtils.getChoice(message, "Reverse Path(s)", options, options[0]);
                if (choice == null) return;

                displayTmpMsg(choice.equals(optionOrientTree)
                        ? orientTreeTowardRoot(misorientedPaths)
                        : reversePaths(primaryPaths, choice.equals(optionWithChildren)));
                plugin.updateAllViewers();
                plugin.setUnsavedChanges(true);
            }

            private String buildReverseMessage(final int nPrimary, final int totalChildren,
                                               final int nMisoriented, final int nTreePaths, final String optionSimple) {
                final boolean canOrientTree = nMisoriented > 0;
                if (totalChildren == 0 && !canOrientTree) {
                    return String.format(
                            """
                                    Reverse %d primary path(s)?
                                    
                                    This will flip the orientation so that the starting node
                                    becomes the end node and vice versa.""",
                            nPrimary);
                }
                final StringBuilder sb = new StringBuilder();
                sb.append("Reverse <b>").append(nPrimary).append("</b> primary path(s)");
                if (totalChildren > 0) {
                    sb.append(" affecting <b>").append(totalChildren).append("</b> child path(s)");
                }
                sb.append("?<br><br>Choose operation:");
                sb.append("<br><b>").append(optionSimple).append("</b>: Flips node order. Children remain attached but ")
                        .append("their branch point indices become invalid (use with caution).");
                if (totalChildren > 0) {
                    sb.append("<br><b>Reverse and update...</b>: Flips node order and recalculates all ")
                            .append("child branch point indices to maintain correct connections.");
                }
                if (canOrientTree) {
                    sb.append("<br><b>Orient tree toward root</b>: Only reverses paths pointing away from the root ")
                            .append("(").append(nMisoriented).append(" of ").append(nTreePaths)
                            .append(" paths). Child branch points are updated automatically.");
                }
                return sb.toString();
            }

            /** Reverses only the misoriented paths (updating child branch points) and returns a feedback message. */
            private String orientTreeTowardRoot(final List<Path> misorientedPaths) {
                int updatedChildrenCount = 0;
                for (final Path p : misorientedPaths) {
                    updatedChildrenCount += reverseWithChildrenUpdate(p);
                }
                return "Oriented tree: reversed " + misorientedPaths.size() + " path(s), updated "
                        + updatedChildrenCount + " child branch point(s)";
            }

            /** Reverses all given paths, optionally updating child branch points, and returns a feedback message. */
            private String reversePaths(final List<Path> primaryPaths, final boolean updateChildren) {
                int updatedChildrenCount = 0;
                for (final Path p : primaryPaths) {
                    if (updateChildren) {
                        updatedChildrenCount += reverseWithChildrenUpdate(p);
                    } else {
                        p.reverse();
                    }
                }
                String feedback = "Reversed " + primaryPaths.size() + " path(s)";
                if (updateChildren && updatedChildrenCount > 0) {
                    feedback += ", updated " + updatedChildrenCount + " child branch point(s)";
                }
                return feedback;
            }

            /**
             * Collects all paths in the tree(s) containing the given primary paths.
             * Includes the primary paths and all their descendants.
             */
            private Set<Path> collectTreePaths(final List<Path> primaryPaths) {
                final Set<Path> allPaths = new HashSet<>();
                for (final Path primary : primaryPaths) {
                    allPaths.add(primary);
                    collectDescendants(primary, allPaths);
                }
                return allPaths;
            }

            /**
             * Recursively collects all descendants of a path.
             */
            private void collectDescendants(final Path path, final Set<Path> collected) {
                for (final Path child : path.getChildren()) {
                    collected.add(child);
                    collectDescendants(child, collected);
                }
            }

            /**
             * Finds the root location for a set of tree paths.
             * Uses the first node of the primary path (path with no parent).
             */
            private PointInImage findTreeRoot(final Set<Path> treePaths) {
                for (final Path p : treePaths) {
                    if (p.isPrimary() && p.size() > 0) {
                        return p.firstNode();
                    }
                }
                return null;
            }


            /**
             * Reverses a path and updates all children's branch point indices.
             * <p>
             * When a path is reversed, node indices change:
             * - Old index i becomes new index (size - 1 - i)
             * <p>
             * Children store their branch point as an index into the parent,
             * so we need to recalculate these indices after reversal.
             *
             * @param path the path to reverse
             * @return the number of children whose branch points were updated
             */
            private int reverseWithChildrenUpdate(final Path path) {
                final List<Path> children = new ArrayList<>(path.getChildren()); // Copy to avoid ConcurrentModificationException
                final int oldSize = path.size();

                // Store old branch point indices before reversal
                final Map<Path, Integer> oldIndices = new HashMap<>();
                for (final Path child : children) {
                    oldIndices.put(child, child.getBranchPointIndex());
                }

                // Reverse the path
                path.reverse();

                // Update children's branch point indices
                int updatedCount = 0;
                for (final Path child : children) {
                    final Integer oldIndex = oldIndices.get(child);
                    if (oldIndex != null && oldIndex >= 0) {
                        // Calculate new index: old index i becomes (size - 1 - i)
                        final int newIndex = oldSize - 1 - oldIndex;
                        updateBranchPointIndex(child, newIndex);
                        updatedCount++;
                    }
                }

                return updatedCount;
            }

            /**
             * Updates a child's branch point index directly.
             * This is a workaround since Path doesn't expose a setter for branchPointIndex.
             * <p>
             * NOTE: This requires adding a package-private or protected method to Path,
             * OR using the existing setBranchFrom with the new node coordinates.
             */
            private void updateBranchPointIndex(final Path child, final int newIndex) {
                // Get the parent path and the node at the new index
                final Path parent = child.getParentPath();
                if (parent == null || newIndex < 0 || newIndex >= parent.size()) {
                    return;
                }

                // Get the actual PointInImage at the new index
                final PointInImage newBranchPoint = parent.getNode(newIndex);

                // Detach and reattach with the correct branch point
                // This is safe because we're just updating the index, not changing the parent
                child.detachFromParent();
                child.setBranchFrom(parent, newBranchPoint);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class ConcatenateCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final int n = selectedPaths.size();
                if (n < 2) {
                    guiUtils.error("You must have at least two paths selected.");
                    return;
                }
                if (mixedCTPathSelectionError(selectedPaths)) {
                    return;
                }
                // Order paths by endpoint proximity
                final List<Path> orderedPaths = TreeUtils.orderByEndpointProximity(selectedPaths);
                if (orderedPaths.isEmpty()) {
                    guiUtils.error("Selected paths do not form a continuous chain.\n" +
                            "Ensure path endpoints are spatially close to each other.");
                    return;
                }

                // Check connectivity with a reasonable tolerance
                final double tolerance = estimateTolerance(orderedPaths);
                if (!TreeUtils.canFormContinuousChain(orderedPaths, tolerance)) {
                    guiUtils.error("Selected paths have large gaps between endpoints.\n" +
                            "Use 'Combine' instead for non-continuous paths.");
                    return;
                }

                if (!guiUtils.getConfirmation("Concatenate " + n +
                                " paths in detected spatial order? (this operation cannot be undone!)",
                        "Confirm Destructive Operation?")) {
                    return;
                }

                // Orient paths for end-to-start merging
                TreeUtils.orientPathsForMerging(orderedPaths);

                // Preserve IDs from first path
                final Path firstPath = orderedPaths.getFirst();
                final int origId = firstPath.getID();
                final int origTreeId = firstPath.getTreeID();

                // Sync canvas offsets to first path
                for (int i = 1; i < orderedPaths.size(); i++) {
                    TreeUtils.syncCanvasOffset(orderedPaths.get(i), firstPath);
                }

                // Merge paths
                final Path mergedPath = TreeUtils.mergePaths(orderedPaths, true);
                if (mergedPath == null) {
                    guiUtils.error("Failed to merge paths.");
                    return;
                }

                // Delete original paths (disconnect first, then a single batch deletion as w/ PathManagerUI#deletePaths(Collection)
                orderedPaths.forEach(Path::disconnectFromAll);
                getPathAndFillManager().deletePaths(orderedPaths);

                // Add merged path and restore IDs
                getPathAndFillManager().addPath(mergedPath, false, false);
                mergedPath.setIDs(origId, origTreeId);

                // Clean up invalid tags
                List.of(CHANNEL_TAG_CMD, COUNT_TAG_CMD, LENGTH_TAG_CMD, ORDER_TAG_CMD, MEAN_RADIUS_TAG_CMD,
                        N_CHILDREN_TAG_CMD, TREE_TAG_CMD, "Extension Angle...").forEach(tag -> {
                    removeOrReapplyDefaultTag(List.of(mergedPath), tag, false, false);
                });
                refreshManager(true, true, List.of(mergedPath));
                plugin.setUnsavedChanges(true);
            }

            /**
             * Estimates a reasonable tolerance for endpoint connectivity based on
             * average node spacing in the paths.
             */
            private double estimateTolerance(final List<Path> paths) {
                double totalLength = 0;
                int totalNodes = 0;
                for (final Path p : paths) {
                    totalLength += p.getLength();
                    totalNodes += p.size();
                }
                if (totalNodes <= paths.size()) {
                    return 10.0; // fallback for very short paths
                }
                final double avgSpacing = totalLength / (totalNodes - paths.size());
                return avgSpacing * 3; // Allow 3x average spacing as tolerance
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return true;
            }
        }

        private class TimeProfileUngroupedCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final HashMap<String, Object> inputs = new HashMap<>();
                inputs.put("paths", selectedPaths);
                inputs.put("includeMatchingOptions", false);
                (plugin.getUI().new DynamicCmdRunner(PathTimeAnalysisCmd.class, inputs)).run();
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class TimeProfileGroupedCommand extends TimeProfileUngroupedCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final HashMap<String, Object> inputs = new HashMap<>();
                inputs.put("paths", selectedPaths);
                inputs.put("includeMatchingOptions", true);
                (plugin.getUI().new DynamicCmdRunner(PathTimeAnalysisCmd.class, inputs)).run();
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class TimeProfilerCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                if (noValidImagePlusError(
                        "This option requires the entire image to be loaded into memory (RAM). Note that a "
                                + "materialized region is a single time point image that does not allow for "
                                + "timelapse profiling.",
                        "This option requires the entire image to be loaded into memory.")) return;
                final HashMap<String, Object> inputs = new HashMap<>();
                inputs.put("tree", new Tree(selectedPaths));
                inputs.put("imp", plugin.getImagePlus());
                (plugin.getUI().new DynamicCmdRunner(TimeProfiler.class, inputs)).run();
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class DetectVaricositiesCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                if (!plugin.accessToValidImageData()) {
                    guiUtils.error("Varicosity/Spine detection requires valid image data.");
                    return;
                }
                // PeripathDetectorCmd always samples a single, fixed-frame image (plugin.getFrame() - it
                // has no frame parameter of its own, unlike its channel picker, which deliberately lets
                // the user sample any channel regardless of a path's own recorded channel). A path
                // recorded on a different frame would otherwise be silently processed against the wrong
                // timepoint's data
                selectedPaths = resolveActiveFramePathSelection(selectedPaths);
                if (selectedPaths == null) return;
                final HashMap<String, Object> inputs = new HashMap<>();
                inputs.put("paths", selectedPaths);
                (plugin.getUI().new DynamicCmdRunner(PeripathDetectorCmd.class, inputs)).run();
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class DetectSwellingsCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                if (!plugin.accessToValidImageData()) {
                    guiUtils.error("Swelling detection requires valid image data.");
                    return;
                }
                // See the same NB in DetectVaricositiesCommand above: AlongPathDetectorCmd's optional
                // intensity filtering (when enabled) also always samples plugin.getFrame()'s data, with no
                // per-command frame override
                selectedPaths = resolveActiveFramePathSelection(selectedPaths);
                if (selectedPaths == null) return;
                final HashMap<String, Object> inputs = new HashMap<>();
                inputs.put("paths", selectedPaths);
                (plugin.getUI().new DynamicCmdRunner(AlongPathDetectorCmd.class, inputs)).run();
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        // NB: DetectLabelProximityCommand (LabelProximityDetectorCmd) is intentionally NOT gated here:
        // it tests purely spatial proximity to an externally-supplied label image and never reads a
        // path's own channel/frame at all (see LabelProximityDetector), so there is no active-C/T concept
        // for it to be validated against.
        private class DetectLabelProximityCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final HashMap<String, Object> inputs = new HashMap<>();
                inputs.put("paths", selectedPaths);
                (plugin.getUI().new DynamicCmdRunner(LabelProximityDetectorCmd.class, inputs)).run();
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class GrowthAnalysisCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final HashMap<String, Object> inputs = new HashMap<>();
                inputs.put("paths", selectedPaths);
                (plugin.getUI().new DynamicCmdRunner(GrowthAnalyzerCmd.class, inputs)).run();
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class SpineProfileCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final HashMap<String, Object> inputs = new HashMap<>();
                inputs.put("paths", selectedPaths);
                inputs.put("anyMetric", MULTI_METRIC_PLOT_CMD.equals(cmd));
                (plugin.getUI().new DynamicCmdRunner(PathSpineAnalysisCmd.class, inputs)).run();
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class MultiMetricPlotCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final HashMap<String, Object> inputs = new HashMap<>();
                inputs.put("paths", selectedPaths);
                inputs.put("anyMetric", true);
                (plugin.getUI().new DynamicCmdRunner(PathSpineAnalysisCmd.class, inputs)).run();
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class SpineExtractCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final HashMap<String, Object> inputs = new HashMap<>();
                inputs.put("paths", selectedPaths);
                (plugin.getUI().new DynamicCmdRunner(AnnotationDensityCmd.class, inputs)).run();
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class MatchPathsAcrossTimeCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final HashMap<String, Object> inputs = new HashMap<>();
                inputs.put("paths", selectedPaths);
                (plugin.getUI().new DynamicCmdRunner(PathMatcherCmd.class, inputs)).run();
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class TimeColorCodingCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final Tree tree = new Tree(selectedPaths);
                if (tree.isEmpty() || delineationsExistError(List.of(tree))) return;
                final Map<String, Object> input = new HashMap<>();
                input.put("trees", List.of(tree));
                input.put("onlyConnectivitySafeMetrics", true);
                input.put("measurementChoice", TreeColorMapper.PATH_FRAME);
                input.put("runFigCreator", false);
                input.put("dataset", plugin.getDataset());
                final CommandService cmdService = plugin.getContext().getService(CommandService.class);
                cmdService.run(TreeMapperCmd.class, true, input);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class SpineColorCodingCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final Tree tree = new Tree(selectedPaths);
                if (tree.isEmpty() || delineationsExistError(List.of(tree))) return;
                final Map<String, Object> input = new HashMap<>();
                input.put("trees", List.of(tree));
                input.put("onlyConnectivitySafeMetrics", true);
                input.put("measurementChoice", TreeColorMapper.PATH_AVG_SPINE_DENSITY);
                input.put("runFigCreator", false);
                input.put("dataset", plugin.getDataset());
                final CommandService cmdService = plugin.getContext().getService(CommandService.class);
                cmdService.run(TreeMapperCmd.class, true, input);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class ConvertToRoiCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final Map<String, Object> input = new HashMap<>();
                input.put("tree", new Tree(selectedPaths));
                input.put("imp", plugin.getImagePlus()); // null safe
                if (plugin.is2D())
                    input.put("viewChoice", "XY (default)");
                plugin.getContext().getService(CommandService.class).run(ROIExporterCmd.class, true, input);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class SendToLabkitCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final Map<String, Object> input = new HashMap<>();
                input.put("paths", selectedPaths);
                plugin.getContext().getService(CommandService.class).run(LabkitLoaderCmd.class, true, input);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class SendToTwsCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final Map<String, Object> input = new HashMap<>();
                input.put("paths", selectedPaths);
                input.put("imp", plugin.getImagePlus());
                plugin.getContext().getService(CommandService.class).run(TWSLoaderCmd.class, true, input);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class InterpolateMissingRadiiCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final Map<String, Object> input = new HashMap<>();
                input.put("paths", selectedPaths);
                plugin.getContext().getService(CommandService.class).run(InterpolateRadiiCmd.class, true, input);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class ColorizeTreesCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                selectionDoesNotReflectCompleteTreesWarning(selectedPaths);
                final Collection<Tree> trees = getMultipleTreesInternal();
                if (trees == null || trees.isEmpty() || delineationsExistError(trees))
                    return;
                final Map<String, Object> input = new HashMap<>();
                input.put("trees", trees);
                input.put("dataset", plugin.getDataset());
                plugin.getContext().getService(CommandService.class).run(TreeMapperCmd.class, true, input);
                refreshManager(false, true, selectedPaths);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class ColorizePathsCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final Tree tree = new Tree(selectedPaths);
                if (!delineationsExistError(List.of(tree))) runColorMapper(tree, true);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class ColorizeRemoveCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                if (guiUtils.getConfirmation(
                        "Remove color mappings from selected paths (color tags may also be reset)?",
                        "Confirm?")) {
                    ColorMapper.unMap(selectedPaths);
                    plugin.updateAllViewers();
                }
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class Histogram2DCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final Map<String, Object> input = new HashMap<>();
                input.put("tree", new Tree(selectedPaths));
                input.put("onlyConnectivitySafeMetrics", true);
                input.put("dataset", plugin.getDataset()); // null safe
                final CommandService cmdService = plugin.getContext().getService(CommandService.class);
                cmdService.run(TwoDHistCmd.class, true, input);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class HistogramTreesCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                selectionDoesNotReflectCompleteTreesWarning(selectedPaths);
                final Collection<Tree> trees = getMultipleTreesInternal();
                if (trees == null) return;
                runDistributionAnalysisCmd(trees, null, null);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class HistogramPathsCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                runHistogramPathsCmd(selectedPaths, null, null, null, null);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class ReplaceTagCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                replaceTags(selectedPaths);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class CustomTagCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final Set<String> existingTags = extractTagsFromPaths(selectedPaths);
                final Set<String> tags = guiUtils.getStringSet(
                        "Enter one or more tags (comma separated list):<br>" +
                                "(Clearing the field will remove existing tags)", "Custom Tags",
                        existingTags);
                if (tags == null) return; // user pressed cancel
                if (tags.isEmpty() && existingTags.isEmpty()) {
                    return;
                } else if (tags.isEmpty()) {
                    deleteCustomTags(selectedPaths, false);
                    return;
                }

                // remove any existing tags to avoid duplicates. New tags will contain these
                selectedPaths.forEach(p -> p.setName(TAG_CUSTOM_PATTERN.matcher(p.getName()).replaceAll("")));
                applyCustomTags(selectedPaths, GuiUtils.toString(tags));
                refreshManager(false, false, selectedPaths);
                plugin.setUnsavedChanges(true);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class RenameByPatternCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final FindReplace fr = promptFindReplace(
                        String.format("Renaming %d Path(s) by Pattern", selectedPaths.size()),
                        PathManagerUI.this.getSearchable().getSearchingText());
                if (fr == null || fr.replacement().isEmpty())
                    return; // user pressed cancel, or nothing to find/replace
                int replacements = 0;
                for (final Path p : selectedPaths) {
                    if (fr.matches(p.getName())) {
                        replacements++;
                        p.setName(fr.apply(p.getName()));
                    }
                }
                if (replacements > 0) {
                    refreshManager(false, false, selectedPaths);
                    plugin.setUnsavedChanges(true);
                    displayTmpMsg(String.format("%d/%d path(s) renamed.", replacements, selectedPaths.size()));
                } else {
                    guiUtils.error(String.format("None of the %d paths matched the specified pattern.", selectedPaths.size()));
                }
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class SliceLabelTagCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                removeOrReapplyDefaultTag(selectedPaths, SLICE_LABEL_TAG_CMD, true, true);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class ConvertToSkelCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final Map<String, Object> input = new HashMap<>();
                final Tree tree = new Tree(selectedPaths);
                tree.setLabel("Paths");
                input.put("tree", tree);
                final CommandService cmdService = plugin.getContext().getService(CommandService.class);
                cmdService.run(SkeletonizerCmd.class, true, input);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class ConvertToSwcCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                exportSelectedPaths(selectedPaths);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class FillOutCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                // NB: not noValidImagePlusError() (requires a RAM-resident ImagePlus): initPathsToFill()
                // reads pixel data via getLoadedData()/getSecondaryData(), same as AStarRefineCommand
                // above, which works fine against streamed data (e.g. BVV's ctSlice3d) with no ImagePlus
                // resident at all
                if (!plugin.accessToValidImageData()) {
                    guiUtils.error("No valid image data is accessible for filling.");
                    return;
                }
                // getLoadedData()/getSecondaryData() are fundamentally single-channel/single-frame (see
                // AStarRefineCommand's identical use of this check further below in this file) - a path
                // off the active channel/frame would otherwise be silently filled against the wrong data
                selectedPaths = resolveActiveCTPathSelection(selectedPaths);
                if (selectedPaths == null) return;
                plugin.initPathsToFill(new HashSet<>(selectedPaths),
                        plugin.getPrefs().getBoolean(SNTPrefs.SPLIT_FILLS_KEY, true));
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class SpecifyCTPosCommand implements PathCommand {
            @Override
            public void execute(final List<Path> selectedPaths, String cmd) {

                final Number[] pos = guiUtils.getTwoNumbers("New CT position:  ", "Modify Assigned CT Position",
                        new Number[]{selectedPaths.getFirst().getChannel(), selectedPaths.getFirst().getFrame()},
                        new String[]{"Channel", "Frame"}, 0);
                if (pos == null) {
                    return; // user pressed cancel
                }
                if (Double.isNaN(pos[0].doubleValue()) || pos[0].intValue() < 0 ||
                        Double.isNaN(pos[1].doubleValue()) || pos[1].intValue() < 0) {
                    guiUtils.error("Invalid channel/frame position.");
                    return;
                }
                selectedPaths.forEach(p -> p.setCTposition(pos[0].intValue(), pos[1].intValue()));
                if (navToolbar != null) {
                    navToolbar.restoreFullModelState();
                }
                applyActiveTags(selectedPaths);
                displayTmpMsg("Command finished.");
                plugin.updateAllViewers();
                plugin.setUnsavedChanges(true);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class SpecifyRadiusCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                if (allUsingFittedVersion(selectedPaths)) {
                    guiUtils.error("This command only applies to unfitted paths.");
                    return;
                }
                final double rad = 2 * plugin.getMinimumSeparation();
                final Double userRad = guiUtils.getDouble(
                        "Please specify a constant radius to be applied to all the nodes " +
                                "of selected path(s). This setting only applies to unfitted " +
                                "paths and <b>overrides</b> any existing values.<br>NB: You can use " +
                                "the <i>Transform Paths</i> script to scale existing radii.",
                        "Assign Constant Radius", rad);
                if (userRad == null) {
                    return; // user pressed cancel
                }
                if (Double.isNaN(userRad) || userRad < 0) {
                    guiUtils.error("Invalid value.");
                    return;
                }
                final boolean noRadius = userRad == 0d;
                if (noRadius && !guiUtils.getConfirmation(
                        "Discard thickness information from selected paths?",
                        "Confirm?")) {
                    return;
                }
                // See PathAndFillManager#isDeFactoPath(Path): a fitted-version path is only
                // skipped when its un-fitted original is still registered elsewhere. E.g.,
                // zeroing/assigning a constant radius on an orphaned fitted path -- keeping its
                // xyz refinement while discarding/overriding just its thickness -- is legitimate
                // and should not be silently ignored
                int skipped = 0;
                for (final Path p : selectedPaths) {
                    if (pathAndFillManager.isDeFactoPath(p)) {
                        p.setRadius(userRad);
                    } else {
                        skipped++;
                    }
                }
                removeOrReapplyDefaultTag(selectedPaths, MultiPathActionListener.MEAN_RADIUS_TAG_CMD, !noRadius, false);
                displayTmpMsg("Command finished." + ((skipped > 0) ? " " + skipped + " fitted path(s) ignored." : ""));
                plugin.updateAllViewers();
                plugin.setUnsavedChanges(true);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class SpecifyCountsCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final Double userCounts = guiUtils.getDouble(
                        "Please specify the no. of markers (e.g., spines or varicosities) to be associated to selected path(s).",
                        "Spine/Varicosity Counts", 0);
                if (userCounts == null) {
                    return; // user pressed cancel
                }
                if (Double.isNaN(userCounts) || userCounts < 0) {
                    guiUtils.error("Invalid value.");
                    return;
                }
                selectedPaths.forEach(p -> p.setSpineOrVaricosityCount(userCounts.intValue()));
                plugin.setUnsavedChanges(true);
                removeOrReapplyDefaultTag(selectedPaths, MultiPathActionListener.COUNT_TAG_CMD, true, false);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class DeleteCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                boolean assumeAll = tree.getSelectionCount() == 0 || tree.getSelectionCount() == tree.getNumberOfNodes();
                String message;
                if (!assumeAll) {
                    message = "Delete the selected " + selectedPaths.size() + " path(s)?";
                } else if (plugin.isTreeIsolationActive()) {
                    message = "Delete all " + selectedPaths.size() + " listed path(s)? (Structures currently "
                            + "hidden will <i>not</i> be affected.)";
                } else {
                    message = "Are you really sure you want to delete all paths?";
                }
                if (guiUtils.getConfirmation(message, "Confirm Deletion?")) {
                    deletePaths(selectedPaths);
                }
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class RemoveTagsCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                removeTagsThroughPrompt(selectedPaths);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class AutoConnectCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                if (selectedPaths.size() != 2) {
                    guiUtils.error("This command requires exactly 2 paths to be selected.");
                    return;
                }
                if (mixedCTPathSelectionError(selectedPaths)) {
                    return;
                }
                autoConnect(selectedPaths.get(0), selectedPaths.get(1));
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return true; // Let execute() handle validation and show appropriate error
            }
        }

        private void autoConnect(final Path p1, final Path p2) {
            // Check if already connected
            final boolean alreadyConnected = p1.isConnectedTo(p2) || p2.isConnectedTo(p1) ||
                    (p1.getChildren() != null && p1.getChildren().contains(p2)) ||
                    (p2.getChildren() != null && p2.getChildren().contains(p1));
            if (alreadyConnected) {
                guiUtils.error("There is already a parent-child relationship between the two paths.");
                return;
            }

            // Analyze paths to suggest parent/child and compute distances
            final ConnectionAnalysis analysis = analyzeConnection(p1, p2);

            // Build choice labels with info
            final String choice1 = formatPathChoice(p1, analysis.suggestedParent == p1);
            final String choice2 = formatPathChoice(p2, analysis.suggestedParent == p2);
            final String[] choices = new String[]{choice1, choice2};
            final String defaultChoice = (analysis.suggestedParent == p1) ? choice1 : choice2;

            // Build info text showing connection distances
            final String infoText = String.format(
                    "Connection distance: %.2f %s (child's %s → parent)",
                    analysis.minDistance, plugin.spacing_units,
                    analysis.childStartIsCloser ? "start" : "end");

            // Build checkbox label if reversal would help
            final String checkboxLabel;
            final boolean showCheckbox = !analysis.childStartIsCloser;
            if (showCheckbox) {
                checkboxLabel = String.format(
                        "Reverse child orientation (reduces distance from %.2f to %.2f %s)",
                        analysis.distanceFromStart, analysis.distanceFromEnd, plugin.spacing_units);
            } else {
                checkboxLabel = null;
            }

            // Show dialog
            final Object[] result = guiUtils.getChoiceWithOptionAndInfo(
                    "Auto-Connect Paths",
                    "Which path should be the parent?",
                    choices, defaultChoice,
                    infoText,
                    checkboxLabel, true); // Default checkbox to true if shown

            if (result == null) return; // User cancelled

            // Parse result
            final String selectedChoice = (String) result[0];
            final boolean reverseChild = (Boolean) result[1];

            // Determine parent and child based on selection
            final Path parent = selectedChoice.equals(choice1) ? p1 : p2;
            final Path child = (parent == p1) ? p2 : p1;

            // Perform the connection
            performConnection(parent, child, reverseChild);
        }

        /**
         * Analyzes two paths to suggest parent/child relationship and compute distances.
         */
        private ConnectionAnalysis analyzeConnection(final Path p1, final Path p2) {
            // Compute distances from both ends of each path to the other
            final double p1StartToP2 = minDistanceToPath(p1.firstNode(), p2);
            final double p1EndToP2 = minDistanceToPath(p1.lastNode(), p2);
            final double p2StartToP1 = minDistanceToPath(p2.firstNode(), p1);
            final double p2EndToP1 = minDistanceToPath(p2.lastNode(), p1);

            // Find the minimum distance configuration
            double minDist = p1StartToP2;
            Path suggestedParent = p2;
            Path suggestedChild = p1;
            boolean childStartIsCloser;

            if (p1EndToP2 < minDist) {
                minDist = p1EndToP2;
            }
            if (p2StartToP1 < minDist) {
                minDist = p2StartToP1;
                suggestedParent = p1;
                suggestedChild = p2;
            }
            if (p2EndToP1 < minDist) {
                suggestedParent = p1;
                suggestedChild = p2;
            }

            // Also consider path order: primary paths should generally be parents
            // Override suggestion if one is primary and other isn't
            if (p1.isPrimary() && !p2.isPrimary()) {
                suggestedParent = p1;
                suggestedChild = p2;
            } else if (p2.isPrimary() && !p1.isPrimary()) {
                suggestedParent = p2;
                suggestedChild = p1;
            }
            // If both same order, prefer longer path as parent
            else if (p1.getOrder() == p2.getOrder() && p1.size() > p2.size() * 1.5) {
                suggestedParent = p1;
                suggestedChild = p2;
            } else if (p1.getOrder() == p2.getOrder() && p2.size() > p1.size() * 1.5) {
                suggestedParent = p2;
                suggestedChild = p1;
            }

            // Recompute which end of the child is closer for the suggested configuration
            final double distFromStart = minDistanceToPath(suggestedChild.firstNode(), suggestedParent);
            final double distFromEnd = minDistanceToPath(suggestedChild.lastNode(), suggestedParent);
            childStartIsCloser = distFromStart <= distFromEnd;

            return new ConnectionAnalysis(
                    suggestedParent, suggestedChild,
                    Math.min(distFromStart, distFromEnd),
                    distFromStart, distFromEnd,
                    childStartIsCloser);
        }

        /**
         * Computes the minimum distance from a point to any node on a path.
         */
        private double minDistanceToPath(final PointInImage point, final Path path) {
            double minDist = Double.MAX_VALUE;
            for (int i = 0; i < path.size(); i++) {
                final double dist = point.distanceTo(path.getNode(i));
                if (dist < minDist) {
                    minDist = dist;
                }
            }
            return minDist;
        }

        /**
         * Formats a path choice label with relevant info.
         */
        private String formatPathChoice(final Path path, final boolean isRecommended) {
            final String orderInfo = path.isPrimary() ? "primary" : "order " + path.getOrder();
            final String recommendation = isRecommended ? " (recommended)" : "";
            return String.format("\"%s\": %s, %d nodes%s", removeTags(path), orderInfo, path.size(), recommendation);
        }

        /**
         * Performs the actual connection between parent and child paths.
         */
        private void performConnection(final Path parent, final Path child, final boolean reverseChild) {
            // Sync canvas offset before any operations
            TreeUtils.syncCanvasOffset(child, parent);

            // Detach child from current parent if needed
            if (child.getParentPath() != null) {
                child.detachFromParent();
            }

            // Reverse child if requested
            if (reverseChild) {
                child.reverse();
            }

            // Find the closest point on parent to child's start
            final PointInImage childStart = child.firstNode();
            final PointInImage branchPoint = parent.nearestNodeTo(childStart, Double.MAX_VALUE);

            if (branchPoint == null) {
                guiUtils.error("Could not find a suitable branch point on the parent path.");
                return;
            }

            // Insert branch point node at child's start if needed and establish connection
            final double distance = childStart.distanceTo(branchPoint);
            if (distance > 0) {
                // Insert the branch point as the first node of the child
                child.insertNode(0, branchPoint);
            }

            // Establish the parent-child connection
            child.setBranchFrom(parent, branchPoint);

            // Update tree IDs
            child.setIDs(child.getID(), parent.getTreeID());
            child.getChildren().forEach(c -> c.setIDs(c.getID(), parent.getTreeID()));

            // Rebuild relationships and refresh
            rebuildRelationShips();

            // Select both paths after operation
            SwingUtilities.invokeLater(() -> tree.setSelectedPaths(List.of(parent, child)));

            plugin.setUnsavedChanges(true);
        }

        /**
         * Holds the result of analyzing a potential connection between two paths.
         */
        private record ConnectionAnalysis(
                Path suggestedParent,
                Path suggestedChild,
                double minDistance,
                double distanceFromStart,
                double distanceFromEnd,
                boolean childStartIsCloser) {
        }

        private class CombineCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final int n = selectedPaths.size();
                if (n < 2) {
                    guiUtils.error("You must have at least two paths selected.");
                    return;
                }
                if (mixedCTPathSelectionError(selectedPaths)) {
                    return;
                }
                if (!guiUtils.getConfirmation("Combine " + n +
                                " selected paths into one? (this operation cannot be undone!)",
                        "Confirm Destructive Operation?")) {
                    return;
                }

                // Use the first selected path as the base
                final Path basePath = selectedPaths.getFirst();
                final List<Path> pathsToMerge = new ArrayList<>(selectedPaths.subList(1, n));

                // Sync canvas offsets to base path
                for (final Path p : pathsToMerge) {
                    TreeUtils.syncCanvasOffset(p, basePath);
                }

                // Collect all children that need reparenting
                final List<Path> allChildren = new ArrayList<>();
                for (final Path p : pathsToMerge) {
                    allChildren.addAll(new ArrayList<>(p.getChildren()));
                }

                // Merge all paths into base
                for (final Path p : pathsToMerge) {
                    // Detach children first
                    for (final Path child : new ArrayList<>(p.getChildren())) {
                        child.detachFromParent();
                    }

                    // Detach from parent if connected
                    if (p.getParentPath() != null) {
                        p.detachFromParent();
                    }

                    // Add nodes to base path
                    basePath.add(p);

                    // Delete the merged path
                    p.disconnectFromAll();
                    getPathAndFillManager().deletePath(p);
                }

                // Reparent children to the combined path
                for (final Path child : allChildren) {
                    final PointInImage origBranchPoint = child.getBranchPoint();
                    if (origBranchPoint != null) {
                        final PointInImage closest = basePath.nearestNodeTo(origBranchPoint, Double.MAX_VALUE);
                        if (closest != null) {
                            child.setBranchFrom(basePath, closest);
                        }
                    }
                }

                // Clean up invalid tags
                List.of(CHANNEL_TAG_CMD, COUNT_TAG_CMD, LENGTH_TAG_CMD, ORDER_TAG_CMD, MEAN_RADIUS_TAG_CMD,
                        N_CHILDREN_TAG_CMD, TREE_TAG_CMD, "Extension Angle...").forEach(tag -> {
                    removeOrReapplyDefaultTag(List.of(basePath), tag, false, false);
                });
                refreshManager(true, true, List.of(basePath));
                plugin.setUnsavedChanges(true);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return true;
            }
        }

        private class DisconnectCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                if (!guiUtils.getConfirmation("Disconnect " + selectedPaths.size() + " path(s) from all connections? "
                                + "Connectivity will be re-assessed for <i>all</i> paths and IDs will be reset.",
                        "Confirm Disconnect?"))
                    return;
                for (final Path p : selectedPaths)
                    p.disconnectFromAll();
                rebuildRelationShips(); // will call refreshManager()
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class MergePrimaryPathsCommand implements PathCommand {

            private Roi getRoi() {
                return (plugin.getImagePlus() == null) ? null : plugin.getImagePlus().getRoi();
            }

            private record DialogResult(boolean useRoi, boolean autoOrient) {}

            private DialogResult getUserChoices(final int nPrimaryPaths, final boolean roiAvailable) {
                final String[] choices;
                final String defaultChoice = "Averaged origin of selected paths";
                if (roiAvailable) {
                    choices = new String[]{"Averaged origin of selected paths", "Centroid of soma ROI"};
                } else {
                    choices = new String[]{"Averaged origin of selected paths"};
                }
                final String infoMsg = "The " + nPrimaryPaths + " primary paths will become children of a new " +
                        "single-node root. This operation cannot be undone.<br><br>" +
                        "<b>Auto-orient</b>: Reverses paths whose end node is closer to the root than their start node, " +
                        "ensuring all paths point away from the shared root.";
                final String checkboxLabel = "Auto-orient paths toward root";
                final Object[] result = guiUtils.getChoiceWithOptionAndInfo(
                        "Create Shared Root", // title
                        "Place shared root at:", // msg
                        choices,
                        defaultChoice,
                        infoMsg,
                        checkboxLabel,
                        true); // default checkbox to true

                if (result == null) return null;

                final boolean useRoi = "Centroid of soma ROI".equals(result[0]);
                final boolean autoOrient = (Boolean) result[1];

                return new DialogResult(useRoi, autoOrient);
            }

            private void noRoiError() {
                final String msg = "No active ROI exists. Make sure the soma ROI is active, or " +
                        "run Auto-trace > Detect Soma(s)... with ROI output.";
                final String ttl = "Invalid Merge Condition";
                if (plugin.accessToValidImageData()) { // OK if valid image data is not ImagePlus
                    if (guiUtils.getConfirmation(msg, ttl, "Run Soma Detection Now", "Dismiss")) {
                        plugin.getUI().runCommand(SomaDetectorCmd.class, null);
                    }
                } else {
                    guiUtils.error(msg, ttl);
                }
            }

            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                if (selectedPaths.size() < 2) {
                    guiUtils.error("You must have at least two primary paths selected.");
                    return;
                }
                final List<Path> primaryPaths = new ArrayList<>();
                for (final Path path : selectedPaths) {
                    if (path.isPrimary()) {
                        primaryPaths.add(path);
                    }
                }
                if (primaryPaths.size() < 2) {
                    guiUtils.error(
                            "There must be at least two primary paths selected.",
                            "Invalid Merge Condition");
                    return;
                }
                if (mixedCTPathSelectionError(primaryPaths)) {
                    return;
                }

                // Check if ROI is available
                final Roi roi = getRoi();
                final DialogResult dialogResult = getUserChoices(primaryPaths.size(), true); // roi != null to make option dynamic
                if (dialogResult == null) {
                    return; // user pressed cancel
                }

                // Determine the root location
                final PointInImage rootLocation;
                final Path newSoma;

                if (dialogResult.useRoi()) {
                    if (roi == null) {
                        noRoiError();
                        return;
                    }
                    // Create a single-node path from the ROI
                    newSoma = SomaUtils.roiToSomaPath(roi, primaryPaths.getFirst());
                    rootLocation = newSoma.getNode(0);
                } else {
                    // Use suggested root location based on path analysis
                    final PointInImage suggestedRoot = TreeUtils.suggestRootLocation(primaryPaths, null);

                    // If auto-orient is enabled, use the suggested root; otherwise use averaged start nodes
                    if (dialogResult.autoOrient() && suggestedRoot != null) {
                        rootLocation = suggestedRoot;
                    } else {
                        // Original behavior: average of current start nodes
                        final List<PointInImage> rootNodes = new ArrayList<>();
                        for (final Path path : primaryPaths) {
                            rootNodes.add(path.getNode(0));
                        }
                        rootLocation = SNTPoint.average(rootNodes);
                    }

                    // Create a single node path from the root location
                    newSoma = primaryPaths.getFirst().createPath();
                    newSoma.setIsPrimary(true);
                    newSoma.setName("Shared root");
                    newSoma.addNode(rootLocation);
                }

                // Auto-orient paths if requested
                if (dialogResult.autoOrient()) {
                    final List<Path> pathsToReverse = TreeUtils.findPathsNeedingReversal(primaryPaths, rootLocation);
                    for (final Path p : pathsToReverse) {
                        reversePathWithChildren(p);
                    }
                }

                // Add the soma path
                pathAndFillManager.addPath(newSoma, false, true);

                // Sync canvas offsets of all primary paths to the new soma
                for (final Path primaryPath : primaryPaths) {
                    TreeUtils.syncCanvasOffset(primaryPath, newSoma);
                }

                // Create a copy of rootLocation for each path to avoid sharing the same object
                // Now connect all paths to the new soma
                for (final Path primaryPath : primaryPaths) {
                    final PointInImage connectionPoint = new PointInImage(rootLocation.x, rootLocation.y, rootLocation.z);
                    connectionPoint.onPath = newSoma;
                    primaryPath.insertNode(0, connectionPoint);
                    primaryPath.setBranchFrom(newSoma, connectionPoint);
                }

                rebuildRelationShips(); // will call refreshManager()
            }

            /**
             * Reverses a path and updates all children's branch point indices.
             * This ensures parent-child relationships remain valid after reversal.
             *
             * @param path the path to reverse
             */
            private void reversePathWithChildren(final Path path) {
                final List<Path> children = new ArrayList<>(path.getChildren()); // Copy to avoid ConcurrentModificationException
                final int oldSize = path.size();

                // Store old branch point indices before reversal
                final Map<Path, Integer> oldIndices = new HashMap<>();
                for (final Path child : children) {
                    oldIndices.put(child, child.getBranchPointIndex());
                }

                // Reverse the path
                path.reverse();

                // Update children's branch point indices
                for (final Path child : children) {
                    final Integer oldIndex = oldIndices.get(child);
                    if (oldIndex != null && oldIndex >= 0) {
                        // Calculate new index: old index i becomes (size - 1 - i)
                        final int newIndex = oldSize - 1 - oldIndex;
                        updateChildBranchPointIndex(child, newIndex);
                    }
                }
            }

            /**
             * Updates a child's branch point index after parent reversal.
             */
            private void updateChildBranchPointIndex(final Path child, final int newIndex) {
                final Path parent = child.getParentPath();
                if (parent == null || newIndex < 0 || newIndex >= parent.size()) {
                    return;
                }
                final PointInImage newBranchPoint = parent.getNode(newIndex);
                child.detachFromParent();
                child.setBranchFrom(parent, newBranchPoint);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return true;
            }
        }

        private class RebuildCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final List<Path> allPaths = pathAndFillManager.getPaths();

                if (allPaths.isEmpty()) {
                    guiUtils.error("No paths exist to rebuild.");
                    return;
                }

                // Run analysis
                final RelationshipAnalysis analysis = analyzeRelationships(allPaths);

                // Build the dialog message based on analysis results
                final String message = buildAnalysisMessage(analysis);
                final String title = "Rebuild Path Relationships";

                if (analysis.hasIssues()) {
                    // Issues found - show detailed analysis and offer to rebuild
                    if (guiUtils.getConfirmation(message, title, "Rebuild", "Cancel")) {
                        rebuildRelationShips();
                        showRebuildSummary(analysis);
                    }
                } else {
                    // No issues - ask if they want to rebuild anyway
                    if (guiUtils.getConfirmation(message, title, "Rebuild Anyway", "Cancel")) {
                        rebuildRelationShips();
                        displayTmpMsg("Relationships rebuilt successfully.");
                    }
                }
            }

            private String buildAnalysisMessage(final RelationshipAnalysis analysis) {
                final StringBuilder sb = new StringBuilder("<HTML><body>");

                if (analysis.hasIssues()) {
                    sb.append("<b>Analysis found ").append(analysis.totalIssues()).append(" issue(s):</b><ul>");

                    if (analysis.orphanedPaths > 0) {
                        sb.append("<li>").append(analysis.orphanedPaths)
                                .append(" orphaned path(s) (no parent, not primary)</li>");
                    }
                    if (analysis.inconsistentTreeIds > 0) {
                        sb.append("<li>").append(analysis.inconsistentTreeIds)
                                .append(" path(s) with inconsistent tree IDs</li>");
                    }
                    if (analysis.inconsistentOrders > 0) {
                        sb.append("<li>").append(analysis.inconsistentOrders)
                                .append(" path(s) with incorrect order values</li>");
                    }
                    if (analysis.disconnectedChildren > 0) {
                        sb.append("<li>").append(analysis.disconnectedChildren)
                                .append(" child path(s) not in parent's children list</li>");
                    }
                    if (analysis.phantomFittedPaths > 0) {
                        sb.append("<li>").append(analysis.phantomFittedPaths)
                                .append(" phantom fitted path(s) (will be converted to standalone paths)</li>");
                    }
                    sb.append("</ul>");

                    // Add orientation warning if present
                    if (analysis.hasOrientationWarnings()) {
                        sb.append("<br><b>Orientation warning:</b> ")
                                .append(analysis.misorientedPaths)
                                .append(" path(s) may be pointing away from their tree root.<br>")
                                .append("<i>Use Edit › Reverse... › \"Orient tree toward root\" to fix.</i><br>");
                    }

                    // Add spatial calibration/offset warnings if present
                    if (analysis.hasSpatialWarnings()) {
                        sb.append("<br><b>Spatial calibration warning:</b><ul>");
                        if (analysis.inconsistentCalibrations > 0) {
                            sb.append("<li>").append(analysis.inconsistentCalibrations)
                                    .append(" path(s) have different voxel spacing than their parent</li>");
                        }
                        if (analysis.inconsistentCanvasOffsets > 0) {
                            sb.append("<li>").append(analysis.inconsistentCanvasOffsets)
                                    .append(" path(s) have different canvas offset than their parent</li>");
                        }
                        sb.append("</ul>");
                        sb.append("<i>This may cause rendering/connection issues. Consider re-importing affected paths.</i><br>");
                    }

                    // Add orphaned fitted-path warning if present
                    if (analysis.hasOrphanedFittedPathWarnings()) {
                        sb.append("<br><b>Fitted-path warning:</b> ")
                                .append(analysis.orphanedFittedPaths)
                                .append(" fitted path(s) have no un-fitted original registered in this session.<br>")
                                .append("<i>Their pre-fit geometry is not available; re-import from the source file ")
                                .append("if the raw, un-fitted trace is needed.</i><br>");
                    }

                    sb.append("<br>Rebuilding will:<ul>")
                            .append("<li>Reset tree IDs (").append(analysis.currentTreeCount)
                            .append(" tree(s) will be renumbered 1-").append(analysis.currentTreeCount).append(")</li>")
                            .append("<li>Recalculate all path orders</li>")
                            .append("<li>Reestablish parent-child connections</li>")
                            .append("</ul>");
                } else {
                    sb.append("<b>✓ No structural issues detected</b><br><br>");

                    // Still show orientation warning if present
                    if (analysis.hasOrientationWarnings()) {
                        sb.append("<b>Orientation warning:</b> ")
                                .append(analysis.misorientedPaths)
                                .append(" path(s) may be pointing away from their tree root.<br>")
                                .append("<i>Use Edit › Reverse... › \"Orient tree toward root\" to fix.</i><br><br>");
                    }

                    // Still show spatial warnings if present
                    if (analysis.hasSpatialWarnings()) {
                        sb.append("<b>Spatial calibration warning:</b><ul>");
                        if (analysis.inconsistentCalibrations > 0) {
                            sb.append("<li>").append(analysis.inconsistentCalibrations)
                                    .append(" path(s) have different voxel spacing than their parent</li>");
                        }
                        if (analysis.inconsistentCanvasOffsets > 0) {
                            sb.append("<li>").append(analysis.inconsistentCanvasOffsets)
                                    .append(" path(s) have different canvas offset than their parent</li>");
                        }
                        sb.append("</ul>");
                        sb.append("<i>This may cause rendering/connection issues.</i><br><br>");
                    }

                    // Still show orphaned fitted-path warning if present
                    if (analysis.hasOrphanedFittedPathWarnings()) {
                        sb.append("<b>Fitted-path warning:</b> ")
                                .append(analysis.orphanedFittedPaths)
                                .append(" fitted path(s) have no un-fitted original registered in this session.<br>")
                                .append("<i>Their pre-fit geometry is not available; re-import from the source file ")
                                .append("if the raw, un-fitted trace is needed.</i><br><br>");
                    }

                    sb.append("All ").append(analysis.totalPaths).append(" path(s) in ")
                            .append(analysis.currentTreeCount).append(" tree(s) appear to have valid connections.<br><br>");
                    sb.append("Rebuild anyway? This will reset all tree IDs and recalculate orders.");
                }

                sb.append("</body></HTML>");
                return sb.toString();
            }

            private void showRebuildSummary(final RelationshipAnalysis analysisBefore) {
                final String msg = String.format("Rebuilt %d path(s) in %d tree(s). Fixed %d issue(s).",
                        analysisBefore.totalPaths,
                        analysisBefore.currentTreeCount,
                        analysisBefore.totalIssues());
                displayTmpMsg(msg);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return true;
            }
        }

        /**
         * Analyzes path relationships to detect structural issues.
         *
         * @param paths the paths to analyze
         * @return analysis results
         */
        private RelationshipAnalysis analyzeRelationships(final List<Path> paths) {
            int orphanedPaths = 0;
            int inconsistentTreeIds = 0;
            int inconsistentOrders = 0;
            int disconnectedChildren = 0;
            int misorientedPaths = 0;
            int inconsistentCalibrations = 0;
            int inconsistentCanvasOffsets = 0;
            final Set<Integer> treeIds = new HashSet<>();
            // Group paths by tree for orientation analysis
            final Map<Integer, List<Path>> pathsByTree = new HashMap<>();

            for (final Path p : paths) {
                // See PathAndFillManager#isDeFactoPath(Path)
                if (p == null || !pathAndFillManager.isDeFactoPath(p)) continue;

                // Track tree IDs
                treeIds.add(p.getTreeID());

                // Group by tree for orientation analysis
                pathsByTree.computeIfAbsent(p.getTreeID(), k -> new ArrayList<>()).add(p);

                // Check for orphaned paths (not primary but no parent)
                if (!p.isPrimary() && p.getParentPath() == null) {
                    orphanedPaths++;
                }

                // Check for tree ID consistency (children should have same tree ID as parent)
                if (p.getParentPath() != null && p.getTreeID() != p.getParentPath().getTreeID()) {
                    inconsistentTreeIds++;
                }

                // Check for order consistency (child order should be parent order + 1)
                if (p.getParentPath() != null) {
                    final int expectedOrder = p.getParentPath().getOrder() + 1;
                    if (p.getOrder() != expectedOrder) {
                        inconsistentOrders++;
                    }
                } else if (p.isPrimary() && p.getOrder() != 1) {
                    // Primary paths should have order 1
                    inconsistentOrders++;
                }

                // Check if this path is properly registered in its parent's children list
                if (p.getParentPath() != null && !p.getParentPath().getChildren().contains(p)) {
                    disconnectedChildren++;
                }

                // Check for calibration consistency within tree (compare with parent)
                if (p.getParentPath() != null) {
                    // Check for calibration consistency within tree (compare with parent)
                    final Calibration childCal = p.getCalibration();
                    final Calibration parentCal = p.getParentPath().getCalibration();
                    if (childCal != null && parentCal != null && !childCal.equals(parentCal)) {
                        inconsistentCalibrations++;
                    }
                    // Check for canvas offset consistency within tree
                    final PointInCanvas childOffset = p.getCanvasOffset();
                    final PointInCanvas parentOffset = p.getParentPath().getCanvasOffset();
                    if (childOffset != null && parentOffset != null && !childOffset.isSameLocation(parentOffset)) {
                        inconsistentCanvasOffsets++;
                    }
                }
            }

            for (final List<Path> treePaths : pathsByTree.values()) {
                // Find the root of this tree
                PointInImage rootLocation = null;
                for (final Path p : treePaths) {
                    if (p.isPrimary() && p.size() > 0) {
                        rootLocation = p.firstNode();
                        break;
                    }
                }
                if (rootLocation != null) {
                    misorientedPaths += TreeUtils.findPathsNeedingReversal(treePaths, rootLocation).size();
                }
            }

            // Count actual paths (excluding redundant fitted versions -- see PathAndFillManager#isDeFactoPath(Path))
            final int totalPaths = (int) paths.stream()
                    .filter(p -> p != null && pathAndFillManager.isDeFactoPath(p))
                    .count();

            // Count primary paths (trees)
            final int treeCount = (int) paths.stream()
                    .filter(p -> p != null && pathAndFillManager.isDeFactoPath(p) && p.isPrimary())
                    .count();

            // See PathAndFillManager#getOrphanedFittedPaths(): fitted-version paths whose
            // un-fitted original was never registered with this manager. Typically means this
            // data came from a route that substituted the fitted flavor in place of the raw one
            // before registration (e.g. Tree(Collection<Path>) via Tree.listFromFile()), so the
            // pre-fit geometry no longer exists in this session
            final int orphanedFittedPaths = pathAndFillManager.getOrphanedFittedPaths().size();

            // See PathAndFillManager#getPhantomFittedPaths(): fitted-version paths masquerading
            // as ordinary paths because their un-fitted original could not even be resolved on
            // load (e.g. a corrupted/hand-edited traces file). Unlike orphanedFittedPaths, these
            // are fixable, so rebuilding repairs them (see #rebuildRelationShips())
            final int phantomFittedPaths = pathAndFillManager.getPhantomFittedPaths().size();

            return new RelationshipAnalysis(
                    totalPaths,
                    treeCount,
                    orphanedPaths,
                    inconsistentTreeIds,
                    inconsistentOrders,
                    disconnectedChildren,
                    misorientedPaths,
                    inconsistentCalibrations,
                    inconsistentCanvasOffsets,
                    orphanedFittedPaths,
                    phantomFittedPaths
            );
        }

        /**
         * Holds the results of relationship analysis.
         */
        private record RelationshipAnalysis(
                int totalPaths,
                int currentTreeCount,
                int orphanedPaths,
                int inconsistentTreeIds,
                int inconsistentOrders,
                int disconnectedChildren,
                int misorientedPaths,
                int inconsistentCalibrations,
                int inconsistentCanvasOffsets,
                int orphanedFittedPaths,
                int phantomFittedPaths) {

            boolean hasIssues() {
                return totalIssues() > 0;
            }

            boolean hasOrientationWarnings() {  // <-- NEW METHOD
                return misorientedPaths > 0;
            }

            boolean hasSpatialWarnings() {
                return inconsistentCalibrations > 0 || inconsistentCanvasOffsets > 0;
            }

            /**
             * True if one or more registered paths are fitted-version paths whose un-fitted
             * original was never registered with this manager (see
             * {@link PathAndFillManager#isDeFactoPath(Path)}). Rebuilding relationships cannot
             * fix this -- the pre-fit geometry is simply gone from this session -- so it is
             * surfaced as a warning, not counted in {@link #totalIssues()}.
             */
            boolean hasOrphanedFittedPathWarnings() {
                return orphanedFittedPaths > 0;
            }

            boolean hasPhantomFittedPathWarnings() {
                return phantomFittedPaths > 0;
            }

            int totalIssues() {
                return orphanedPaths + inconsistentTreeIds + inconsistentOrders + disconnectedChildren
                        + phantomFittedPaths;
                // NB: misorientedPaths, spatial warnings, and orphaned fitted paths are warnings,
                // not counted as rebuild issues (rebuilding relationships cannot fix those)
            }

        }

        private class DownsampleCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                dowsamplePaths(selectedPaths);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class ZCorrectionCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                applyZCorrection(selectedPaths);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private void applyZCorrection(final List<Path> selectedPaths) {
            final Double factor = guiUtils.getDouble(
                    "<HTML>Z-shrinkage correction factor:<ul>" +
                    "<li>Ratio of <i>cut thickness / mounted thickness</i></li>" +
                    "<li>Values &gt;1 expand Z; values &lt;1 compress Z</li>" +
                    "<li>This operation cannot be undone</li></ul>",
                    "Correct Z-Shrinkage (" + selectedPaths.size() + " path(s))", 1.0);
            if (factor == null) return;
            if (Double.isNaN(factor) || factor <= 0) {
                guiUtils.error("The correction factor must be a positive number.", "Invalid Input");
                return;
            }
            if (factor == 1d) return;

            // Warn if corrected Z values would exceed image bounds
            int oobNodes = 0;
            if (plugin.accessToValidImageData()) {
                final double maxZ = plugin.depth - 1;
                for (final Path p : selectedPaths) {
                    final Path pathToUse = p.getVersionInUse();
                    for (int node = 0; node < pathToUse.size(); node++) {
                        final double newZ = pathToUse.getNodeWithoutChecks(node).z * factor;
                        if (newZ < 0 || newZ > maxZ) oobNodes++;
                    }
                }
                if (oobNodes > 0 && !guiUtils.getConfirmation(oobNodes + " node(s) will fall outside image " +
                        "bounds (0–" + (int) maxZ + "). You may need to resize image to accommodate the new range. " +
                        "Are you sure you want to continue?", "Out-of-Bounds range")) {
                    return;
                }
            }
            for (final Path p : selectedPaths) {
                final Path pathToUse = p.getVersionInUse();
                for (int node = 0; node < pathToUse.size(); node++) {
                    final PointInImage current = pathToUse.getNodeWithoutChecks(node);
                    pathToUse.moveNode(node, current.x, current.y, current.z * factor);
                }
            }
            plugin.updateAllViewers();
            plugin.setUnsavedChanges(true);
            if (oobNodes > 0) {
                // Mirror the same handling used by PathAndFillManager#checkForAppropriateImageDimensions():
                // flag the canvas as needing a resize, and log/queue a WARN notice
                plugin.getPrefs().setTemp(SNTPrefs.RESIZE_REQUIRED, true);
                SNTUtils.warn(oobNodes + " node(s) now lay outside the image volume after Z-correction (×"
                        + SNTUtils.formatDouble(factor, 3) + ")");
            }
            displayTmpMsg("Z-correction applied (×" + SNTUtils.formatDouble(factor, 3) + ")");
        }

        private class ResetFitsCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                if (!guiUtils.getConfirmation("Discard existing fits?", "Confirm Discard?")) return;
                for (final Path p : selectedPaths) {
                    p.discardFit();
                }
                refreshManager(true, false, selectedPaths);
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        /**
         * Converges fitted/unfitted flavors into a single "ground truth": copies each path's fitted
         * node data onto itself in place ({@link Path#replaceNodesWithFittedVersion()}) and discards
         * the now-redundant fitted counterpart, so nothing is left that a later save/reload cycle
         * could orphan (see {@code SNTUI#warnOnOrphanedFittedPaths()})
         */
        private class FlattenFitsCommand implements PathCommand {
            @Override
            public void execute(final List<Path> selectedPaths, final String cmd) {
                final List<Path> active = selectedPaths.stream().filter(Path::getUseFitted).toList();
                final List<Path> inactive = selectedPaths.stream()
                        .filter(p -> p.getFitted() != null && !p.getUseFitted()).toList();
                if (active.isEmpty() && inactive.isEmpty()) {
                    // A fitted flavor's ID is set to -originalID (see Path#setFitted(Path)); a
                    // negative ID with no live fittedVersionOf back-link means the raw original
                    // this flavor belongs to is gone -- a "phantom" fit rather than something to
                    // flatten (see PathAndFillManager#getPhantomFittedPaths())
                    final int repaired = pathAndFillManager.repairPhantomFittedPaths();
                    if (repaired > 0) {
                        refreshManager(true, false, null);
                        displayTmpMsg(repaired + " phantom fitted path(s) converted to standalone "
                                + "paths (their raw/unfitted original was missing)");
                    } else {
                        guiUtils.error("None of the selected path(s) have fitted data to flatten.");
                    }
                    return;
                }
                final List<Path> toFlatten = new ArrayList<>(active);
                if (inactive.isEmpty()) {
                    if (!guiUtils.getConfirmation("Flatten " + active.size() + " fitted path(s)? The "
                            + "raw (unfitted) node data will be permanently discarded.",
                            "Flatten Fit(s)?")) return;
                } else if (active.isEmpty()) {
                    if (!guiUtils.getConfirmation("None of the " + inactive.size() + " selected "
                            + "path(s) are currently displaying their fit. Flatten anyway, switching "
                            + "them to the fitted geometry?", "Flatten Fit(s)?")) return;
                    toFlatten.addAll(inactive);
                } else {
                    final boolean[] result = guiUtils.getConfirmationAndOption(
                            "Flatten " + active.size() + " fitted path(s)? The raw (unfitted) node "
                                    + "data will be permanently discarded.", "Flatten Fit(s)?",
                            "Also flatten " + inactive.size() + " path(s) with an inactive fit "
                                    + "(currently displaying raw/unfitted geometry)", false);
                    if (!result[0]) return;
                    if (result[1]) toFlatten.addAll(inactive);
                }
                toFlatten.forEach(Path::replaceNodesWithFittedVersion);
                refreshManager(true, false, toFlatten);
            }

            @Override
            public boolean canExecute(final List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class FitCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                selectedPaths = resolveActiveCTPathSelection(selectedPaths);
                if (selectedPaths == null) return;

                // Existing fits are re-used unless the user asks to recompute them
                boolean recompute = false;
                int nFitted = 0;
                for (final Path p : selectedPaths) {
                    if (p.getFitted() != null) nFitted++;
                }
                if (nFitted > 0 && plugin.getUI().askUserConfirmation) {
                    final String[] options = {"Use existing fit(s)", "Recompute"};
                    final String choice = guiUtils.getChoice(String.format(
                            "%d of %d selected path(s) already have a fit.", nFitted, selectedPaths.size()),
                            "Fit Path(s)", options, options[0]);
                    if (choice == null) return; // user pressed cancel
                    recompute = choice.equals(options[1]);
                }

                final boolean imageNotAvailable = !plugin.accessToValidImageData();
                final ArrayList<PathFitter> pathsToFit = new ArrayList<>();
                int skippedFits = 0;

                try {
                    for (final Path p : selectedPaths) {
                        if (p.getFitted() != null && !recompute) {
                            p.setUseFitted(true);
                        } else if (imageNotAvailable) {
                            // Keep a tally of how many computations we are skipping
                            skippedFits++;
                        } else {
                            pathsToFit.add(new PathFitter(plugin, p));
                        }
                    }
                } catch (final IllegalArgumentException ex) {
                    guiUtils.centeredMsg(ex.getMessage(), "Error");
                    return;
                }

                if (skippedFits == selectedPaths.size()) {
                    noValidImagePlusError();
                }
                else if (!pathsToFit.isEmpty()) {
                    if (fittingHelper == null) fittingHelper = new FitHelper();
                    fittingHelper.pathsToFit = pathsToFit;
                    fittingHelper.fitUsingPromptAsNeeded(); // call refreshManager
                    if (skippedFits > 0) {
                        guiUtils.centeredMsg("Since no image data is available, " + skippedFits + "/"
                                + selectedPaths.size() + " fits could not be computed", "Valid Image Data Unavailable");
                    }
                    plugin.setUnsavedChanges(true);
                }
                else {
                    plugin.setUnsavedChanges(true);
                    refreshManager(true, false, selectedPaths);
                }
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class UnfitCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                int unfitted = 0;
                for (final Path p : selectedPaths) {
                    if (p.getUseFitted()) {
                        p.setUseFitted(false);
                        unfitted++;
                    }
                }
                if (unfitted == 0) {
                    displayTmpMsg("None of the selected path(s) are using a fit.");
                    return;
                }
                plugin.setUnsavedChanges(true);
                refreshManager(true, false, selectedPaths);
                displayTmpMsg(String.format("%d/%d path(s) un-fitted.", unfitted, selectedPaths.size()));
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        /**
         * Reports how many of the paths to be re-traced have saved progress, without creating any folder.
         * Returns an HTML snippet to be appended to the confirmation message, empty if nothing has been saved.
         * Leaves the (temporary) cache set on each refiner: the caller sets the definitive one
         */
        private String describeSavedProgress(final List<AStarRefiner> refiners) {
            final File workspace = plugin.getPrefs().getWorkspaceDir();
            final RetraceCache existing = (workspace == null) ? null
                    : RetraceCache.peek(RetraceCache.folderIn(workspace), plugin.getSourceFingerprint());
            if (existing == null || existing.size() == 0) return "";
            refiners.forEach(r -> r.setCache(existing));
            final long n = refiners.stream().filter(AStarRefiner::hasSavedResult).count();
            if (n == 0)
                return "<p>Progress saved for this image does not match the selected paths or the current settings.</p>";
            return "<p><b>Saved progress found for " + n + " of " + refiners.size() + " path(s).</b> If the option "
                    + "below is on, these are restored without searching.</p>";
        }

        /** Returns the cache holding re-traced paths for the current image, or null (after notifying) if unavailable */
        private RetraceCache createRetraceCache() {
            final File workspace = (plugin.getUI() == null) ? null : plugin.getUI().getOrPromptForWorkspace();
            if (workspace == null) {
                guiUtils.centeredMsg("No workspace is available. Re-tracing will proceed without saving progress.",
                        "Progress Not Saved");
                return null;
            }
            try {
                final File root = RetraceCache.folderIn(workspace);
                RetraceCache.prune(root, RetraceCache.DEFAULT_MAX_AGE_DAYS);
                return new RetraceCache(root, plugin.getSourceFingerprint());
            } catch (final IOException ex) {
                SNTUtils.error("Could not create re-trace progress folder", ex);
                guiUtils.centeredMsg("The folder for saving progress could not be created. Re-tracing will proceed "
                        + "without saving it. " + GuiUtils.consoleHint() + ".", "Progress Not Saved");
                return null;
            }
        }

        private class AStarRefineCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                // NB: intentionally NOT noValidImagePlusError(), which requires the image
                // to be fully loaded into RAM (accessToValidImagePlus()):
                if (!plugin.accessToValidImageData()) {
                    guiUtils.error("No valid image data is accessible for tracing.");
                    return;
                }
                selectedPaths = resolveActiveCTPathSelection(selectedPaths);
                if (selectedPaths == null) return;
                // Snapshot now, so every path in this batch shares identical settings, immune to
                // changes made mid-run via the A* controls:
                final SNT.SearchSettingsSnapshot settings = plugin.snapshotSearchSettings();
                final ArrayList<AStarRefiner> refiners = new ArrayList<>();
                for (final Path p : selectedPaths) {
                    if (p.size() >= 2)
                        refiners.add(new AStarRefiner(plugin, p, settings));
                }
                if (refiners.isEmpty()) {
                    guiUtils.error("No valid paths to re-trace (paths must have at least 2 nodes).");
                    return;
                }
                final String confirmMsg =
                        "Re-trace " + refiners.size() + " path(s) using the current auto-tracing settings?<ul>"
                                + "<li>Data structure: " + plugin.getSearchImageType() + "</li>"
                                + "<li>Cost function: " + plugin.getCostType() + "</li>"
                                + "<li>Secondary (filtered) image: "
                                + (plugin.isTracingOnSecondaryImageActive() ? "In use (" + plugin.getFilterType() + ")" : "Not in use") + "</li>"
                                + "</ul>Existing waypoints are kept; geometry between them is re-derived using a full A* search. "
                                + "These settings are locked in for the whole batch and won't be affected by later changes.";
                // Resume option: on by default for streamed data (long runs, costly interruptions), off otherwise.
                // Not offered if the settings or the image cannot be fingerprinted (e.g., secondary image computed in session,
                // or an image not saved to disk)
                final boolean canResume = settings.fingerprint() != null && plugin.getSourceFingerprint() != null;
                final String savedProgressMsg = canResume ? describeSavedProgress(refiners) : "";
                final String resumePref = plugin.isStreamMode() ? "retrace-resume-stream" : "retrace-resume-incore";
                final boolean[] choice;
                if (canResume) {
                    choice = guiUtils.getConfirmationAndOption(confirmMsg + savedProgressMsg, "Confirm A* Re-trace",
                            "Save progress so an interrupted re-trace can be resumed",
                            plugin.getPrefs().getBoolean(resumePref, plugin.isStreamMode()));
                    if (choice[0]) plugin.getPrefs().set(resumePref, choice[1]);
                } else {
                    choice = new boolean[]{guiUtils.getConfirmation(confirmMsg, "Confirm A* Re-trace"), false};
                }
                if (!choice[0]) return;
                final RetraceCache retraceCache = (choice[1]) ? createRetraceCache() : null;
                refiners.forEach(r -> r.setCache(retraceCache)); // null if not saving progress
                aStarRefineHelper = new AStarRefineHelper();
                aStarRefineHelper.refiners = refiners;
                aStarRefineHelper.retraceUsingPromptAsNeeded();
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        private class MultiSpectralRefineCommand implements PathCommand {
            @Override
            public void execute(List<Path> selectedPaths, String cmd) {
                final ImagePlus imp = plugin.getImagePlus();
                if (imp == null || imp.getNChannels() < 2) {
                    guiUtils.error((plugin.isStreamMode())
                            ? "Multispectral refinement requires a multichannel image (at least 2 channels) to be loaded into memory (RAM)."
                            : "Multispectral refinement requires a multichannel image (at least 2 channels).");
                    return;
                }
                final ArrayList<MultiSpectralRefiner> refiners = new ArrayList<>();
                for (final Path p : selectedPaths) {
                    if (p.size() >= 2)
                        refiners.add(new MultiSpectralRefiner(imp, p));
                }
                if (refiners.isEmpty()) {
                    guiUtils.error("No valid paths to refine (paths must have at least 2 nodes).");
                    return;
                }
                if (multiSpectralRefineHelper == null)
                    multiSpectralRefineHelper = new MultiSpectralRefineHelper();
                multiSpectralRefineHelper.refiners = refiners;
                multiSpectralRefineHelper.refineUsingPromptAsNeeded();
            }

            @Override
            public boolean canExecute(List<Path> selectedPaths) {
                return !selectedPaths.isEmpty();
            }
        }

        @SuppressWarnings("deprecated")
        private void dowsamplePaths(final List<Path> selectedPaths) {
            final double minSep = plugin.getMinimumSeparation();
            final Double userMaxDeviation = guiUtils.getDouble(
                    "Maximum distance (in " + plugin.spacing_units + ") to remove nodes:<ul>" +
                            "<li>Smallest voxel size: " + SNTUtils.formatDouble(minSep, 3) + " " + plugin.spacing_units + "</li>" +
                            "<li>Values below current node spacing have no effect</li>" +
                            "<li>Paths with fewer than 3 nodes are skipped</li>" +
                            "<li>This operation cannot be undone</li></ul>",
                    "Downsample " + selectedPaths.size() + " Path(s)", 2 * minSep);
            if (userMaxDeviation == null) return;
            final double maxDeviation = userMaxDeviation;
            if (Double.isNaN(maxDeviation) || maxDeviation <= 0) {
                guiUtils.error(
                        "The maximum permitted distance must be a positive number",
                        "Invalid Input");
                return;
            }
            if (!guiUtils.getConfirmation("Downsample " + selectedPaths.size() + " path(s)? " +
                    "This operation cannot be undone.", "Confirm Downsample?")) {
                return;
            }
            for (final Path p : selectedPaths) {
                p.getVersionInUse().downsample(maxDeviation);
            }
            // Make sure that the 3D viewer and the stacks are redrawn:
            if (plugin.univ != null) {
                selectedPaths.forEach(p -> {
                    p.removeFrom3DViewer(plugin.univ);
                    //noinspection deprecation
                    p.addTo3DViewer(plugin.univ, p.getColor(), null);
                });
            }
            plugin.updateAllViewers();
            plugin.setUnsavedChanges(true);
        }

        void removeColorNodesPrompt(final Collection<Path> selectedPaths) {
            final boolean hasNodes = selectedPaths.stream().anyMatch(Path::hasNodeColors);
            if (!hasNodes) return;
            final boolean nag = plugin.getPrefs().getTemp("nodecolors-nag", true);
            boolean reset = plugin.getPrefs().getTemp("nodecolors", true);
            if (nag) {
                final boolean[] options = guiUtils.getPersistentConfirmation("Selected path(s) have been color-coded, " +
                        "or have multiple node colors. Discard existing colors and apply single hue?", "Discard Node Colors?");
                plugin.getPrefs().setTemp("nodecolors", reset = options[0]);
                plugin.getPrefs().setTemp("nodecolors-nag", !options[1]);
            }
            if (reset)
                selectedPaths.forEach( p-> p.setNodeColors(null));
        }

        boolean delineationsExistError(final Collection<Tree> trees) {
            return DelineationsManager.hasDelineationLabels(trees) && !new GuiUtils().getConfirmation(
                    "Some paths have assigned delineations that may be lost. Proceed nevertheless?",
                    "Ignore Delineations?");
        }

        void runColorMapper(final Tree tree, final boolean safeMetricsOnly) {
            if (tree == null || tree.isEmpty()) return;
            final Map<String, Object> input = new HashMap<>();
            input.put("trees", List.of(tree));
            input.put("onlyConnectivitySafeMetrics", safeMetricsOnly);
            input.put("dataset", plugin.getDataset()); // null safe
            final CommandService cmdService = plugin.getContext().getService(CommandService.class);
            cmdService.run(TreeMapperCmd.class, true, input); // will call #update() via SNT#updateAllViewers();
        }

        void applyColorToSelectedPaths(final SNTColor color, final Collection<Path> selectedPaths) {
            removeColorNodesPrompt(selectedPaths);
            selectedPaths.forEach(p -> 	p.setColor(color.color()));
            refreshManager(true, true, selectedPaths);
            plugin.setUnsavedChanges(true);
            if (plugin.getUI().getRecorder(false) != null)
                plugin.getUI().getRecorder(false)
                        .recordCmd(String.format("snt.getUI().getPathManager().applyTag(\"%s\")", color));
        }

        private void removeTagsThroughPrompt(final List<Path> selectedPaths) {
            final String[] choices = new String[3];
            choices[0] = "Color tags";
            choices[1] = "Custom tags (undoable operation)";
            choices[2] = "Metadata and morphometry tags";
            final String defChoice = plugin.getPrefs().getTemp("remove-tags", choices[2]);
            final String choice = guiUtils.getChoice(
                    "Remove which type of tags?<br>NB: SWC-type tags are always preserved. "
                            + "Programmatic colors, metadata, and morphometry tags can be re-applied after deletion.",
                    "Remove Tags", choices, defChoice);
            if (choice == null) {
                return;
            }
            plugin.getPrefs().setTemp("remove-tags", choice);
            if (choices[0].equals(choice)) {
                resetPathsColor(selectedPaths); // will call refreshManager
                return;
            }
            if (choices[1].equals(choice)) {
                deleteCustomTags(selectedPaths, true); // will call refreshManager
                return;
            }
            if (choices[2].equals(choice)) {
                selectedPaths.forEach(p -> p.setName(TAG_DEFAULT_PATTERN.matcher(p.getName()).replaceAll("")));
                if (selectedPaths.size() == pathAndFillManager.size()) deselectAllTagsMenu();
                refreshManager(false, false, selectedPaths);
            }
        }

        private void replaceTags(final List<Path> selectedPaths) {
            final FindReplace input = promptFindReplace("Replace Tag(s)...",
                    GuiUtils.toString(extractTagsFromPaths(selectedPaths)));
            if (input == null) return; // user pressed cancel, or nothing to find
            // Tag delimiters are not allowed in the replacement
            final FindReplace fr = new FindReplace(input.pattern(), input.replacement()
                    .replace("[", "(").replace("]", ")").replace("{", "").replace("}", ""));
            int counter = 0;
            for (final Path p : selectedPaths) {
                final String existingTags = extractTagsFromPath(p);
                if (fr.matches(existingTags)) {
                    final String replacedTags = fr.apply(existingTags);
                    p.setName(removeTags(p) + ((replacedTags.isEmpty()) ? "" : "{" + replacedTags + "}"));
                    counter++;
                }
            }
            refreshManager(false, false, selectedPaths);
            guiUtils.centeredMsg(counter + " occurrence(s) replaced.", "Operation Completed");
        }

        private void deleteCustomTags(final List<Path> paths, final boolean deleteWithoutConfirmation) {
            if (deleteWithoutConfirmation || !plugin.getUI().askUserConfirmation || guiUtils.getConfirmation("Remove custom tags from "
                    + ((paths.size() == pathAndFillManager.size()) ? "all " : "the selected ")
                    + paths.size() + " paths?", "Confirm Tag Removal?")) {
                paths.forEach(p -> p.setName(TAG_CUSTOM_PATTERN.matcher(p.getName()).replaceAll("")));
                plugin.setUnsavedChanges(true);
                refreshManager(false, false, paths);
            }
        }

        private boolean allPathNamesContain(final Collection<Path> selectedPaths,
                                            final String string)
        {
            if (string == null || string.trim().isEmpty()) return false;
            for (final Path p : selectedPaths) {
                if (!p.getName().contains(string)) return false;
            }
            return true;
        }

        void selectionDoesNotReflectCompleteTreesWarning(final Collection<Path> selectedPaths) {
            if (selectedPaths.isEmpty() || !selectionExists()
                    || plugin.getPrefs().getTemp("misc-paths-skipnag", false)) {
                return;
            }
            final int refId = selectedPaths.iterator().next().getTreeID();
            if (getSelectedPaths(false).stream().anyMatch(path -> path.getTreeID() != refId)
                    || pathAndFillManager.getTree(refId).size() != selectedPaths.size()) {
                final Boolean skipNag = guiUtils.getPersistentWarning("Current selection of " + selectedPaths.size() +
                        " path(s) is going to be ignored because this command operates on whole tree(s).", "Ignored Selection");
                if (skipNag != null) plugin.getPrefs().setTemp("misc-paths-skipnag", skipNag);
            }
        }

        private String getDescription(final Collection<Path> selectedPaths) {
            String description;
            final int n = selectedPaths.size();
            if (n == getPathAndFillManager().getPathsFiltered().size()) {
                description = "All Paths";
            }
            else if (n == 1) {
                description = selectedPaths.iterator().next().getName();
            }
            else if (n > 1 && allPathNamesContain(selectedPaths, getSearchable()
                    .getSearchingText()))
            {
                description = "Filter [" + getSearchable().getSearchingText() + "]";
            }
            else {
                description = "Path IDs [" + Path.pathsToIDListString(new ArrayList<>(
                        selectedPaths)) + "]";
            }
            return description;
        }

    }

    private void rebuildRelationShips() {
        final List<String> activeTags = guessTagsCurrentlyActive();
        if (navToolbar != null) navToolbar.restoreFullModelState();
        tree.clearSelection(); // existing selections could change after the rebuild
        pathAndFillManager.repairPhantomFittedPaths();
        pathAndFillManager.rebuildRelationships();
        activeTags.forEach( tag -> removeOrReapplyDefaultTag(pathAndFillManager.getPaths(), tag, true, false));
        refreshManager(true, true, null);
        plugin.setUnsavedChanges(true);
    }

    private boolean noValidImagePlusError() {
        return noValidImagePlusError(null, null);
    }

    private boolean noValidImagePlusError(final String streamModeMsgOverride) {
        return noValidImagePlusError(streamModeMsgOverride, null);
    }

    /**
     * @param streamModeMsgOverride  custom message to show (in place of the default) when
     *                               {@link SNTUI#accessToValidImagePlus()} fails while in Stream mode. Pass
     *                               {@code null} for the default, one-size-fits-most wording.
     * @param classicModeMsgOverride custom message to show (in place of the default) when
     *                               {@link SNTUI#accessToValidImagePlus()} fails outside Stream mode. Pass
     *                               {@code null} for the default wording.
     */
    private boolean noValidImagePlusError(final String streamModeMsgOverride, final String classicModeMsgOverride) {
        final boolean invalidImage = !plugin.getUI().accessToValidImagePlus();
        if (invalidImage) {
            guiUtils.error((plugin.isStreamMode())
                    ? (streamModeMsgOverride != null) ? streamModeMsgOverride
                            : "This option requires the entire image to be loaded into memory (RAM) or a materialized region."
                    : (classicModeMsgOverride != null) ? classicModeMsgOverride
                            : "This option requires valid image data to be loaded.");
        }
        return invalidImage;
    }

    private boolean mixedCTPathSelectionError(final List<Path> selectedPaths) {
        final int channel = selectedPaths.getFirst().getChannel();
        final int frame = selectedPaths.getFirst().getFrame();
        for (final Path path : selectedPaths) {
            if (path.getChannel() != channel || path.getFrame() != frame) {
                guiUtils.error(
                        "Selected paths span multiple channels or frames.\n" +
                                "All paths must belong to the same channel and frame.",
                        "Selection Spans Different CT Positions");
                return true;
            }
        }
        return false;
    }

    /** Whether a dataset holds a single C/T slice, e.g., Stream mode data that could not be stacked per source */
    private static boolean isSingleSlice(final net.imagej.Dataset dataset) {
        return dataset == null || (dataset.getChannels() <= 1 && dataset.getFrames() <= 1);
    }

    /**
     * @return the {@code {channel, frame}} pair pixel-sampling commands (profilers, fitting, A* re-tracing) must
     *         validate a Path's own channel/frame against, or {@code null} if no such restriction applies - i.e., a
     *         fully resident, multichannel/multiframe {@link ij.ImagePlus} is loaded and no crop is materialized, so
     *         any channel/frame can be sampled directly from it. When a crop has been materialized (see
     *         {@link SNT#isMaterializedCrop()}) this is the crop's own captured channel/frame (see
     *         {@link SNT#getMaterializedCropChannel()}/{@link SNT#getMaterializedCropFrame()}), NOT
     *         {@link SNT#getChannel()}/{@link SNT#getFrame()} (reset to 1/1 by
     *         {@link SNT#initialize(ij.ImagePlus)} for the crop's own, trivial C/T dimensions). A genuinely
     *         multichannel crop makes {@link SNT#getMaterializedCropChannel()} return {@code null} (its channel
     *         component is ambiguous - see that method), which this method treats the same as no restriction
     *         at all, below. Otherwise (streamed data, no crop), it is simply
     *         {@link SNT#getChannel()}/{@link SNT#getFrame()}, the CT slice actually wrapped by
     *         {@link SNT#getDataset()}.
     */
    private int[] activeCTForPixelSampling() {
        final Integer cropChannel = plugin.getMaterializedCropChannel();
        if (cropChannel != null) return new int[] { cropChannel, plugin.getMaterializedCropFrame() };
        return (plugin.getImagePlus() == null) ? new int[] { plugin.getChannel(), plugin.getFrame() } : null;
    }

    /**
     * For commands that sample pixel data (fitting, A* re-tracing, etc.): those always read against whichever
     * channel/frame is currently "active" (see {@link #activeCTForPixelSampling()} - normally the live {@link SNT}
     * instance's own {@link SNT#getChannel()}/{@link SNT#getFrame()}, but the materialized crop's own captured
     * channel/frame when a crop is installed, since materializing resets those fields to 1/1). A path stamped with a
     * *different* channel/frame than the active one would silently be processed against the wrong image data.
     * <p>
     * Unlike {@link #mixedCTPathSelectionError(List)} (which just blocks any selection spanning multiple C/T positions,
     * for operations like Concatenate/Combine/Merge that must act on every selected path together), this is for
     * operations where each path is processed independently
     * user to decide.
     *
     * @param selectedPaths the paths to check
     * @return {@code selectedPaths} unchanged if all already match the active channel/frame (no dialog is shown); a
     * filtered sublist containing only the matching paths if the selection was mixed and the user chose to proceed with
     * those; or {@code null} if the user canceled, or if none of the selected paths match the active
     * channel/frame. {@code null} means "abort, do nothing further"
     */
    private List<Path> resolveActiveCTPathSelection(final List<Path> selectedPaths) {
        final int[] activeCT = activeCTForPixelSampling();
        final int activeChannel = (activeCT != null) ? activeCT[0] : plugin.getChannel();
        final int activeFrame = (activeCT != null) ? activeCT[1] : plugin.getFrame();
        final List<Path> matching = new ArrayList<>();
        for (final Path p : selectedPaths) {
            if (p.getChannel() == activeChannel && p.getFrame() == activeFrame) matching.add(p);
        }
        if (matching.size() == selectedPaths.size()) return selectedPaths; // common case: nothing mixed
        if (matching.isEmpty()) {
            guiUtils.error("None of the " + selectedPaths.size() + " selected paths are associated with the "
                            + "active channel (" + activeChannel + ")/frame (" + activeFrame + ").",
                    "Selection Spans Different CT Positions");
            return null;
        }
        final boolean processOnlyActiveCTPaths = guiUtils.getConfirmation(String.format(
                        "Some of %d selected paths are not associated with the active channel (%d)/frame (%d), and cannot "
                                + "be processed. What would you like to do?", selectedPaths.size(), activeChannel, activeFrame),
                "Selection Spans Different CT Positions", "Process Only Active CT Paths", "Cancel");
        return processOnlyActiveCTPaths ? matching : null;
    }

    /**
     * Frame-only counterpart of {@link #resolveActiveCTPathSelection(List)}, for commands (varicosity/
     * swelling detection) that let the user pick ANY channel to sample intensity from - independent of a
     * path's own recorded channel, since that is the whole point of their channel picker - but have no
     * way to select a different frame at all: they always sample against {@link SNT#getFrame()}'s data.
     * A path recorded on a different frame would otherwise be silently processed against the wrong
     * timepoint, with no dialog or filtering to catch it.
     *
     * @param selectedPaths the paths to check
     * @return {@code selectedPaths} unchanged if all already match the active frame (no dialog is
     * shown); a filtered sublist containing only the matching paths if the selection was mixed and the
     * user chose to proceed with those; or {@code null} if the user canceled, or if none of the selected
     * paths match the active frame. {@code null} means "abort, do nothing further"
     */
    private List<Path> resolveActiveFramePathSelection(final List<Path> selectedPaths) {
        // See SNT#getMaterializedCropFrame(): a materialized crop resets plugin.getFrame() to 1 (crop.imp()
        // always reports T=1), so the crop's true source frame must be read from there instead, or a crop
        // built from a frame other than 1 would report zero matching paths and block detection on data that
        // is actually correct for them. Deliberately NOT SNT#getMaterializedCropChannel(): that one returns
        // null for a genuinely multichannel crop (its channel component becomes ambiguous), which is not a
        // concern here - frame stays meaningful either way, unlike channel
        final Integer cropFrame = plugin.getMaterializedCropFrame();
        final int activeFrame = (cropFrame != null) ? cropFrame : plugin.getFrame();
        final List<Path> matching = new ArrayList<>();
        for (final Path p : selectedPaths) {
            if (p.getFrame() == activeFrame) matching.add(p);
        }
        if (matching.size() == selectedPaths.size()) return selectedPaths; // common case: nothing mixed
        if (matching.isEmpty()) {
            guiUtils.error("None of the " + selectedPaths.size() + " selected paths are associated with the "
                            + "active frame (" + activeFrame + ").",
                    "Selection Spans Different Frames");
            return null;
        }
        final boolean processOnlyActiveFramePaths = guiUtils.getConfirmation(String.format(
                        "Some of %d selected paths are not associated with the active frame (%d), and cannot "
                                + "be processed. What would you like to do?", selectedPaths.size(), activeFrame),
                "Selection Spans Different Frames", "Process Only Active Frame Paths", "Cancel");
        return processOnlyActiveFramePaths ? matching : null;
    }

    /**
     * return true if the path name contains any tag delimiters ({ or [).
     */
    public static boolean hasTags(final Path p) {
        final String name = p.getName();
        return name.indexOf('{') >= 0 || name.indexOf('[') >= 0;
    }

    public static String extractTagsFromPath(final Path p) {
        final String name = p.getName();
        final int openingDlm = name.indexOf('{');
        final int closingDlm = name.lastIndexOf('}');
        if (closingDlm > openingDlm) {
            return name.substring(openingDlm + 1, closingDlm);
        }
        return "";
    }

    public static String removeTags(final Path p) {
        final String name = p.getName();
        final int delimiterIdx = name.indexOf('{');
        if (delimiterIdx == -1) {
            return name;
        } else {
            return name.substring(0, delimiterIdx).trim();
        }
    }

    public static Set<String> extractTagsFromPaths(final Collection<Path> paths) {
        return TagUtils.getUniqueTags(paths.stream().map(Path::getName).toList(), false);
    }

    /** Builds the top navigation toolbar */
    private class NavigationToolBar extends JToolBar {

        private final JComboBox<String> arborChoiceCombo;
        private final JToggleButton hideOthersButton;
        private final JToggleButton showAllArborsButton;
        private final JButton sortArborsButton;
        private String arborChoice = null; // currently chosen tree label
        private boolean navSyncGuard = false;   // prevents feedback loops between combobox and jtree

        NavigationToolBar(final JTree jTree) {
            super("Navigation Toolbar", HORIZONTAL);

            // Tweak look so that toolbar blends in with JTree's background, etc.
            setFloatable(false);

            arborChoiceCombo = new JComboBox<>();
            sortArborsButton = sortButton();
            showAllArborsButton = GuiUtils.Buttons.toolbarToggleButton(showAllAction(), "Show all structures",
                    IconFactory.GLYPH.EYE, IconFactory.GLYPH.EYE, IconFactory.secondaryColor());
            showAllArborsButton.setSelected(true);
            hideOthersButton = GuiUtils.Buttons.toolbarToggleButton(hideOthersAction(), "Show only selected structure",
                    IconFactory.GLYPH.EYE_LOW_VISION, IconFactory.GLYPH.EYE_LOW_VISION, IconFactory.secondaryColor());

            // assemble combo box
            arborChoiceCombo.setToolTipText("Jump to a structure (arbor / rooted tree)");
            arborChoiceCombo.setPrototypeDisplayValue("XXXXXXXXXXXXXX"); // 14 chars - safe cross-platform!?
            arborChoiceCombo.addActionListener(e -> {
                if (navSyncGuard) return;
                readArborChoice();
                if (arborChoice == null) return;
                if (hideOthersButton.isSelected())
                    applyHideOthers(true);
                else
                    expandAndRevealTree(arborChoice);
            });

            // add sorter, choice combo, and prev/next button
            add(sortArborsButton);
            addSeparator();
            add(arborChoiceCombo);
            //add(nextArborButton);

            // add show all/selected as a group
            GuiUtils.Buttons.addToGroup(List.of(showAllArborsButton, hideOthersButton));
            add(hideOthersButton);
            add(showAllArborsButton);
            addSeparator();

            // zoom/go to
            add(zoomToPathsButton(false));
            add(zoomToNodeButton());
            addSeparator();

            add(bookmarkButton());
            setVisible(plugin.getPrefs().getBoolean("navBar", true));
        }

        private void readArborChoice() {
            final String label = (String) arborChoiceCombo.getSelectedItem();
            arborChoice = (label == null || label.isEmpty()) ? null : label;
            // Keep the toggle enabled if filtering is active, even if combo shows no selection
           // hideOthersButton.setEnabled(arborChoice != null || hideOthersButton.isSelected());
        }

        private Collection<Path> getSelectedPathsUsingToolbarOptions(final boolean ifNoneSelectedGetAll) {
            // if no rows are selected and combo box choice is empty return null:
            final boolean nothingInCombo = arborChoice == null || arborChoiceCombo.getSelectedIndex() == -1;
            if (nothingInCombo && !selectionExists()) {
                return null;
            }
            // if no rows are selected, 'hide others' is not active, and a valid combo box choice exists,
            // retrieve only the arbor listed in the combo box:
            if (!nothingInCombo && tree.getModel() == fullTreeModel && !selectionExists()) {
                return pathAndFillManager.getTree(arborChoice).list();
            }
            //... otherwise retrieve paths as usual
            return getSelectedPaths(ifNoneSelectedGetAll);
        }

        private JButton sortButton() {
            final JButton b = new JButton(); //
            IconFactory.assignIcon(b, IconFactory.GLYPH.SORT, IconFactory.GLYPH.SORT, IconFactory.secondaryColor(),1f);
            b.setToolTipText("Sort Structures...");
            b.setActionCommand("Sort Structures...");
            b.addActionListener( e -> {
                sortArbors(); // full model will be restored
                arborChoiceCombo.setSelectedIndex(-1);
            });
            return b;
        }

        private Action showAllAction() {
            return new AbstractAction("Show All Structures") {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    restoreFullModelState(); // Reset to full model, clear filtering, and ensure hide others is off
                    arborChoiceCombo.setSelectedIndex(-1);
                }
            };
        }

        private Action hideOthersAction() {
            return new AbstractAction("Show Only Selected Structure") {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    if (arborChoiceCombo.getSelectedIndex() == -1) {
                        showAllArborsButton.setSelected(true);
                        guiUtils.error("No structure selected. Choose one from the list first.");
                    } else
                        applyHideOthers(hideOthersButton.isSelected());
                }
            };
        }

        private PointInImage getRefLocation() {
            final String clipText = GuiUtils.Text.getClipboard();
            final String pos = guiUtils.getString(
                    "Nearest location XYZ coordinates (comma/space separated): ",
                    "Nearest Node To Location...",
                    (GuiUtils.Text.containsNumber(clipText) && GuiUtils.Text.containsSeparator(clipText)) ? clipText.trim() : null);
            if (pos == null)  return null;
            PointInImage result;
            try {
                result =  SNTPoint.fromString(pos);
            } catch (final Throwable ignored) {
                result = null;
            }
            if (result == null) guiUtils.error("Could not extract a valid location from \"" + pos + "\".");
            return result;
        }

        private JButton zoomToNodeButton() {
            final GuiUtils.VisitingZoom visitingZoom = new GuiUtils.VisitingZoom();
            final ActionListener action = e -> {
                final Collection<Path> paths = getSelectedPathsUsingToolbarOptions(true);
                if (paths == null || paths.isEmpty()) {
                    guiUtils.error("No path(s) selected.");
                    return;
                }
                Path.PathNode result = null;
                final String cmd = e.getActionCommand();

                // special case: user input required:
                final PointInImage ref = ("Node Nearest To...".equals(cmd)) ? getRefLocation() : null;

                // "Global extremum" items resolve to a single node across the entire selection (radius, intensity,
                // angle). Other items remain per-path so multi-select gives a population-level overview.
                final String filter = switch (cmd) {
                    case "Smallest Radius Node" -> "min radius";
                    case "Largest Radius Node"  -> "max radius";
                    case "Sharpest Angle Node"  -> "min angle";
                    case "Dimmest Node"         -> "min value";
                    case "Brightest Node"       -> "max value";
                    default -> null;
                };
                if (filter != null) {
                    // For "Brightest/Dimmest Node": node intensities (Path#getNode(i).v) are shared with other
                    // features (delineations, color coding, ...), so we snapshot the existing values, overwrite
                    // them transiently for the search, then restore
                    final boolean intensitySearch = "min value".equals(filter) || "max value".equals((filter));
                    final Map<Path, double[]> snapshot = intensitySearch ? TreeUtils.snapshotNodeValues(new Tree(paths)) : null;
                    try {
                        // Abort the whole operation if there is no image to sample intensities from:
                        // ensureNodeValues has already shown the error. Proceeding would search
                        // unpopulated values and zoom to an arbitrary node.
                        if (intensitySearch && !ensureNodeValues(paths)) return;
                        Path.PathNode globalExtremum = null;
                        for (final Path path : paths) {
                            final Path.PathNode local = path.getNode(filter);
                            if (local == null) continue;
                            if (globalExtremum == null || isBetter(filter, local, globalExtremum)) {
                                globalExtremum = local;
                            }
                        }
                        if (globalExtremum != null) result = globalExtremum;
                    } finally {
                        if (snapshot != null) TreeUtils.restoreNodeValues(snapshot);
                    }
                } else {
                    for (final Path path : paths) {
                        switch (cmd) {
                            case "First Node" -> result = path.getNode(0);
                            case "First Branch Point" -> {
                                final TreeSet<Integer> junctions = path.findJunctionIndices();
                                if (junctions.size() > 1) {
                                    final var it = junctions.iterator();
                                    it.next(); // skip first (root)
                                    result = path.getNode(it.next());
                                }
                            }
                            case "Last Branch Point" -> {
                                final TreeSet<Integer> junctions = path.findJunctionIndices(); // sorted
                                if (!junctions.isEmpty()) result = path.getNode(junctions.last());
                            }
                            case "Midpoint" -> result = path.getNode(path.size() / 2);
                            case "Last Node" -> result = path.getNode(path.size() - 1);
                            case "Node Nearest To..." -> {
                                if (ref != null) result = path.nearestNodeTo(ref, Double.MAX_VALUE);
                            }
                            default -> {} // Do nothing
                        }
                    }
                }
                if (result == null) {
                    if (!"Node Nearest To...".equals(cmd)) {
                        final String msg = switch (cmd) {
                            case "Smallest Radius Node", "Largest Radius Node" -> "radii";
                            case "Brightest Node", "Dimmest Node" -> "intensity values (no image, or sampling failed)";
                            case "Sharpest Angle Node" -> "computable angles (paths too short)";
                            default -> "branch-points";
                        };
                        guiUtils.error(String.format("Selected path(s) have no %s.", msg));
                    }
                } else {
                    zoomToNode(result, visitingZoom);
                }
            };

            final JPopupMenu menu = new JPopupMenu();
            List.of("-Position in Path:", "First Node", "Last Node", "Midpoint", "Node Nearest To...",
                            "-Structure:", "First Branch Point", "Last Branch Point", "Sharpest Angle Node",
                            "-Thickness:", "Smallest Radius Node", "Largest Radius Node",
                            "-Intensity:", "Brightest Node", "Dimmest Node" )
                    .forEach(cmd -> {
                        if (cmd.startsWith("-")) {
                            GuiUtils.MenuItems.addSeparator(menu, cmd.substring(1));
                        } else {
                            final JMenuItem mi = new JMenuItem(cmd);
                            mi.addActionListener(action);
                            menu.add(mi);
                        }
                    });
            menu.addSeparator();
            final JMenu zMenu = visitingZoom.zoomControls("Zoom to Node", "nodes");
            zMenu.setEnabled(!plugin.isStreamMode());
            zMenu.setText("Visiting Zoom Level");
            zMenu.setToolTipText("The magnification to be used when zooming into a node");
            menu.add(zMenu);
            final JButton button = GuiUtils.Buttons.OptionsButton(IconFactory.GLYPH.MAGNIFIED_LOCATION,
                    IconFactory.secondaryColor(), 1f, menu, true);
            button.setActionCommand("Zoom To Nodes");
            //Too much noise in command Finder: exclude menu
            button.putClientProperty("cmdFinder-ignore", "Zoom To Nodes");
            button.setToolTipText("Zoom to notable node(s) of selected path(s)");
            return button;
        }

        /**
         * Compares {@code candidate} against {@code current} under the natural ordering of the filter
         * (lower-is-better for "min ..." filters, higher-is-better for "max ..."). Used to find a single global
         * extremum across a path selection.
         */
        private boolean isBetter(final String filter, final Path.PathNode candidate, final Path.PathNode current) {
            return switch (filter) {
                case "min radius" -> candidate.radius < current.radius;
                case "max radius" -> candidate.radius > current.radius;
                case "min value"  -> candidate.v < current.v;
                case "max value"  -> candidate.v > current.v;
                case "min angle"  -> {
                    // Compare via parent path's angle at the node index. Cheaper:
                    // PathNode#v is unrelated; fall back to recomputing through the PointInImage's onPath reference
                    final double cA = candidate.onPath.getAngle(candidate.onPath.getNodeIndex(candidate));
                    final double oA = current.onPath.getAngle(current.onPath.getNodeIndex(current));
                    yield cA < oA;
                }
                case "max angle" -> {
                    final double cA = candidate.onPath.getAngle(candidate.onPath.getNodeIndex(candidate));
                    final double oA = current.onPath.getAngle(current.onPath.getNodeIndex(current));
                    yield cA > oA;
                }
                default -> false;
            };
        }

        /**
         * Populates per-node intensity values via {@link PathProfiler} for any
         * path in {@code paths} that does not already carry them.
         *
         * @return {@code true} if values could be assigned; {@code false} when no
         *         valid image is available (in which case an error has already been
         *         shown and the caller should abort the intensity-based operation)
         */
        private boolean ensureNodeValues(final Collection<Path> paths) {
            // NB: not noValidImagePlusError() (requires a RAM-resident ImagePlus): PathProfiler only ever
            // reads pixel data via the supplied Dataset, which plugin.getDataset() also builds from streamed
            // data (e.g. BVV's ctSlice3d) when no ImagePlus is resident - same precedent as PlotProfileCommand
            if (!plugin.accessToValidImageData()) {
                guiUtils.error("No valid image data is accessible for this operation.");
                return false;
            }
            // Resolve once: in Stream mode getDataset() stacks the viewer sources, which is wasteful to repeat per path
            final net.imagej.Dataset dataset = plugin.getDataset();
            for (final Path p : paths) {
                // Always (re)assign with point sampling so the values array is densely populated
                try {
                    final PathProfiler profiler = new PathProfiler(p, dataset);
                    profiler.setShape(ProfileProcessor.Shape.NONE);
                    profiler.assignValues(p);
                } catch (final Exception ex) {
                    // Out of bounds, missing channel, etc.: leave path without values.
                }
            }
            return true;
        }

        AbstractButton zoomToPathsButton(final boolean asMenuItem) {
            final String actName = "Zoom To Selected Path(s)";
            final AbstractButton button;
            if (asMenuItem) {
                button = new JMenuItem(actName, IconFactory.menuIcon(IconFactory.GLYPH.SEARCH_PLUS));
            } else {
                button = new JButton(IconFactory.buttonIcon(IconFactory.GLYPH.SEARCH_PLUS, IconFactory.secondaryColor(), 1f));
                button.setActionCommand(actName);
                button.setToolTipText(actName);
            }
            button.addActionListener( e -> {
                final Collection<Path> paths = getSelectedPathsUsingToolbarOptions(true);
                zoomToBoundingBox(paths);
                if (paths != null && paths.size()==1) doubleClickZoomTipIfNeeded();
            });
            return button;
        }

        private void doubleClickZoomTipIfNeeded() {
            if (!plugin.isStreamMode() || plugin.getPrefs().getTemp("stream-dclick-zoom-tip-skipnag", false)) return;
            final Boolean skipNag = guiUtils.getPersistentWarning("Tip: Double-click a single path in the list "
                    + "to zoom to it directly, without using this button.", "Navigation Tip");
            if (skipNag != null) plugin.getPrefs().setTemp("stream-dclick-zoom-tip-skipnag", skipNag);
        }

        private JButton bookmarkButton() {
            final ActionListener action = e -> {
                final Collection<Path> paths = getSelectedPathsUsingToolbarOptions(true);
                if (paths == null || paths.isEmpty()) {
                    guiUtils.error("No path(s) selected.");
                    return;
                }
                final String cmd = e.getActionCommand();
                final Map<Path, Set<Integer>> map = new LinkedHashMap<>(paths.size());
                String suffix = null;
                switch (cmd) {
                    case "Branch Points" -> {
                        suffix = "BP";
                        for (final Path p : paths) {
                            final TreeSet<Integer> junctionIndices = p.findJunctionIndices(); // sorted indices
                            // exclude the starting node if its itself
                            if (!junctionIndices.isEmpty() && p.getBranchPoint() != null && !p.isPrimary())
                                junctionIndices.pollFirst();
                            if (!junctionIndices.isEmpty()) map.put(p, junctionIndices);
                        }
                    }
                    case "Start Points" -> {
                        suffix = "SP";
                        for (final Path path : paths) map.put(path, Set.of(0));

                    }
                    case "End Points" -> {
                        suffix = "EP";
                        for (final Path path : paths) map.put(path, Set.of(path.size()-1));
                    }
                    case "Manually Tagged Nodes" -> {
                        suffix = "";
                        for (final Path path : paths) {
                            if (Arrays.stream(path.getNodeColors()).noneMatch(Objects::isNull))
                                continue; // see Tag Active Node... command in InteractiveTracerCanvas
                            final TreeSet<Integer> result = new TreeSet<>();
                            for (int i = 0; i < path.size(); i++) {
                                final Color c = path.getNodeColor(i);
                                if (c != null) result.add(i);
                            }
                            if (!result.isEmpty()) map.put(path, result);
                        }
                    }
                    default -> { /* no-op */ }
                }
                if (map.isEmpty()) {
                    guiUtils.error(String.format("No %s in selected path(s).", cmd.toLowerCase()));
                } else {
                    plugin.getUI().getBookmarkManager().add(map, suffix);
                    plugin.getUI().selectTab("Bookmarks");
                }
            };

            final JPopupMenu menu = new JPopupMenu();
            List.of("-Topology:","Branch Points","End Points","Start Points","-Annotations:","Manually Tagged Nodes")
                    .forEach(cmd -> {
                        if (cmd.startsWith("-")) {
                            GuiUtils.MenuItems.addSeparator(menu, cmd.substring(1));
                        } else {
                            final JMenuItem mi = new JMenuItem(cmd);
                            mi.addActionListener(action);
                            menu.add(mi);
                        }
                    });
            final JButton button = GuiUtils.Buttons.OptionsButton(IconFactory.GLYPH.BOOKMARK, IconFactory.secondaryColor(),
                    .9f, menu, true);
            button.putClientProperty("cmdFinder", "Bookmarks");
            button.setToolTipText("Bookmark key locations along selected path(s).\n"
                    + "For QC locations (invalid radius, putative crossovers, etc.), use the Curation Assistant.");
            return button;
        }

        void sortArbors() {
            if (tree.getModel() != fullTreeModel) {
                restoreFullModelState();
            }
            final List<Path> primaryPaths = Arrays.asList(pathAndFillManager.getPathsStructured());
            if (primaryPaths.size() == 1) {
                guiUtils.error("Only a single root path exists.");
                return;
            }
            final String[] choices = { "Arbor ID", "Cell label", "Primary path name", "Primary path length",
                    "Primary path mean radius", "Traced channel", "Traced frame" };
            final String choice = guiUtils.getChoice("Sort by:", "Sort Root-level Paths", choices, choices[0]);
            if (choice == null)
                return;
            switch (choice) {
                case "Arbor ID" -> primaryPaths.sort(Comparator.comparingInt(Path::getTreeID));
                case "Cell label" -> primaryPaths.sort(Comparator.comparing(Path::getTreeLabel));
                case "Primary path name" -> primaryPaths.sort(Comparator.comparing(Path::getName));
                case "Primary path length" -> primaryPaths.sort(Comparator.comparingDouble(Path::getLength));
                case "Primary path mean radius" -> primaryPaths.sort(Comparator.comparingDouble(Path::getMeanRadius));
                case "Traced channel" -> primaryPaths.sort(Comparator.comparingInt(Path::getChannel));
                case "Traced frame" -> primaryPaths.sort(Comparator.comparingInt(Path::getFrame));
                default -> {
                    guiUtils.error("Not a recognized sorting option.");
                    return;
                }
            }
            final HelpfulTreeModel model = (HelpfulTreeModel) tree.getModel();
            final DefaultMutableTreeNode jTreeRoot = ((DefaultMutableTreeNode) model.getRoot());
            final List<Path> selectedPathsBefore = getSelectedPaths(false);
            final boolean existingEnableUIupdates = pathAndFillManager.enableUIupdates;
            pathAndFillManager.enableUIupdates = false;
            try {
                jTreeRoot.removeAllChildren();
                // See PathAndFillManager#isDeFactoPath(Path)
                for (final Path primaryPath : primaryPaths) {
                    if (pathAndFillManager.isDeFactoPath(primaryPath))
                        model.addNode(jTreeRoot, primaryPath);
                }
                model.reload();
                if (selectedPathsBefore != null && !selectedPathsBefore.isEmpty()) {
                    tree.setSelectedPaths(selectedPathsBefore);
                }
            } finally {
                pathAndFillManager.enableUIupdates = existingEnableUIupdates;
            }
        }

        private boolean canExecuteZoomOperation(final Collection<Path> paths) {
            if (paths == null || paths.isEmpty()) {
                guiUtils.error("No path(s) selected.");
                return false;
            }
            if (plugin.getImagePlus() == null && (plugin.getUI() == null || plugin.getUI().getActiveBigViewer() == null)) {
                guiUtils.error("Image is not available.");
                return false;
            }
            return true;
        }

        private void zoomToNode(final Path.PathNode node, GuiUtils.VisitingZoom visitingZoom) {
            assert node != null && node.onPath != null;
            final Path nodeAsPath = node.onPath.createPath();
            nodeAsPath.addNode(node);
            final List<Path> nodeAsPathCollection = List.of(nodeAsPath);
            if (!canExecuteZoomOperation(nodeAsPathCollection)) return;
            ImpUtils.zoomTo(plugin.getImagePlus(), visitingZoom.fraction(), node, node.onPath);
            zoomOtherPanesAsNeeded(nodeAsPathCollection, visitingZoom.fraction());
            if (!node.onPath.isEditableNodeLocked()) {
                // If path editable node is not locked, highlight it temporarily
                final int editNodeIndex = node.onPath.getEditableNodeIndex();
                final Timer timer = new Timer(600, ae -> node.onPath.setEditableNode(editNodeIndex));
                timer.setRepeats(false);
                node.onPath.setEditableNode(node.onPath.getNodeIndex(node));
                timer.start();
            }
        }

        private void zoomToBoundingBox(final Collection<Path> paths) {
            if (!canExecuteZoomOperation(paths)) return;
            double zoom = GuiUtils.VisitingZoom.DEFAULT_PERCENT / 100d;
            if (plugin.getImagePlus() != null) {
                final double prevMag = plugin.getImagePlus().getCanvas().getMagnification();
                zoom = ImpUtils.zoomTo(plugin.getImagePlus(), paths);
                plugin.setCanvasLabelAllPanes((zoom == prevMag) ? "Selected paths already in view" :
                        String.format("Zoomed to selected paths: (%.0f%%)", zoom * 100));
            }
            zoomOtherPanesAsNeeded(paths, zoom);
            final Timer timer = new Timer(600, ae -> plugin.setCanvasLabelAllPanes(null));
            timer.setRepeats(false);
            timer.start();
        }

        private void zoomOtherPanesAsNeeded(final Collection<Path> paths, final double magnification) {
            // Sync side views to same zoom level if enabled
            if (!plugin.getSinglePane()) {
                final ImagePlus zyImp = plugin.getImagePlus(SNT.ZY_PLANE);
                if (zyImp != null)
                    ImpUtils.zoomTo(zyImp, magnification, paths, RoiConverter.ZY_PLANE);
                final ImagePlus xzImp = plugin.getImagePlus(SNT.XZ_PLANE);
                if (xzImp != null)
                    ImpUtils.zoomTo(xzImp, magnification, paths, RoiConverter.XZ_PLANE);
            }
            flyActiveBigViewerToBoundingBoxAsNeeded(paths);
        }

        /**
         * Flies the active Bdv/Bvv viewer (if any) to the bounding box of {@code paths}, via
         * {@link AbstractBigViewer#flyTo(sc.fiji.snt.util.BoundingBox)}
         *
         * @param paths the paths whose bounding box the viewer should frame
         */
        private void flyActiveBigViewerToBoundingBoxAsNeeded(final Collection<Path> paths) {
            final AbstractBigViewer viewer = plugin.getUI().getActiveBigViewer();
            if (viewer != null) {
                viewer.flyTo(new Tree(new ArrayList<>(paths)).getBoundingBox());
            }
        }

        void restoreFullModelState() {
            arborChoice = null;
            // Swapping the model clears the JTree's selection as a side effect: snapshot it first and reapply it after,
            // so that operations relying on the current Path Manager selection are not silently broken by this
            final Set<Path> selectedPathsBefore = tree.getSelectedPaths();
            // see the same fix/rationale in NavigationToolbar#applyHideOthers
            final boolean existingEnableUIupdates = pathAndFillManager.enableUIupdates;
            pathAndFillManager.enableUIupdates = false;
            try {
                tree.setModel(fullTreeModel);
                tree.setSelectedPaths(selectedPathsBefore);
                hideOthersButton.setSelected(false);
                plugin.clearIsolatedTreeID(); // undo any active canvas/Bdv/Bvv isolation from applyHideOthers(true)
                // Re-enable sorting now that the full (multi-arbor) model is restored:  applyHideOthers(true) disables it
                // while a single arbor is isolated, and this path (e.g. the "show all structures" button) must undo that
                sortArborsButton.setEnabled(getAllTreeLabels().size() > 1);
                GuiUtils.Trees.expandAllNodes(tree);
            } finally {
                pathAndFillManager.enableUIupdates = existingEnableUIupdates;
            }
        }

        /** After the model is rebuilt, ensure the filter state matches what's available. */
        void ensureFilterStateConsistentWithModel() {
            // Only relevant if filtering is currently ON
            if (fullTreeModel == tree.getModel()) return;
            // If there's no chosen arbor, turn filtering off
            if (arborChoice == null || arborChoice.isEmpty()) {
                hideOthersButton.setSelected(false);
                applyHideOthers(false);
                return;
            }
            // Check whether the chosen arbor still exists in the backend
            if (getAllTreeLabels().stream().noneMatch( label -> arborChoice.equals(label))) {
                // The arbor was deleted: disable filter, clear combo, and restore full model
                hideOthersButton.setSelected(false);
                arborChoiceCombo.setSelectedIndex(-1);
                applyHideOthers(false);
            }
        }

        void selectedPathsChangedElsewhere(final Collection<Path> selectedPaths) {
            // NB: use getTreeLabel() directly on every path, not the isPrimary()-filtered
            // getTreeLabels() helper: a keystroke-driven pick (e.g. G/Shift+G in a tracing
            // viewer) typically lands on a non-primary (branch) path, which getTreeLabels()
            // would silently drop, making a same-arbor pick look like an out-of-arbor one
            final Set<String> labels = selectedPaths.stream().map(Path::getTreeLabel)
                    .filter(Objects::nonNull).collect(Collectors.toSet());
            // NB: must be the *whole* current selection collapsing into the isolated arbor, not
            // merely containing it - a Shift+click/Shift+G add that grows the selection into a
            // second arbor must fall through below even though the isolated arbor is still part
            // of it, since staying isolated would hide the very path the user just added
            if (labels.size() == 1 && labels.contains(arborChoice)) return;
            // Selection moved outside the isolated arbor. If isolation is active and the *entire*
            // new selection collapsed into a single (different) arbor, follow it there instead of
            // dropping the filter and flashing every arbor back into view; otherwise (no isolation
            // active, or a selection now spanning multiple arbors, e.g. a cross-arbor Shift+G) fall
            // back to showing everything, so the full selection stays visible
            if (hideOthersButton.isSelected() && labels.size() == 1) {
                final String newLabel = labels.iterator().next();
                selectArborInTop(newLabel);
                // Only reframe when the new arbor isn't already on screen: for a boundary pick
                // between adjacent structures the neighbor is typically already in view, so
                // recentering would just be disruptive (see zoomToBoundingBox); but for a distant
                // arbor, skipping it entirely leaves the newly isolated structure invisible
                final boolean alreadyInView = isTreeInCurrentView(pathAndFillManager.getTree(newLabel));
                applyHideOthers(true, !alreadyInView);
            } else {
                restoreFullModelState();  // subsequent selection of path will update combobox
            }
        }

        /**
         * Whether any part of {@code tree}'s XY bounding box already falls within the classic
         * canvas's current visible area (so isolating it without re-centering would still leave it
         * on screen). Conservatively returns {@code true} (i.e. "don't bother reframing") when there
         * is no classic canvas to check against, e.g. only a Bdv/Bvv viewer is open
         */
        private boolean isTreeInCurrentView(final Tree tree) {
            final ImagePlus imp = plugin.getImagePlus();
            if (imp == null || imp.getCanvas() == null || tree == null || tree.isEmpty()) return true;
            final Rectangle bbox = RoiConverter.get2DBoundingBox(tree.list(), RoiConverter.XY_PLANE).getBounds();
            return bbox.intersects(imp.getCanvas().getSrcRect());
        }

        void initFromFullModel() {
            arborChoice = null;
            ensureFilterStateConsistentWithModel();
            populateArborChoices();
        }

        /** Populate the combobox from current trees and enable/disable controls. */
        private void populateArborChoices() {
            final List<String> labels = getAllTreeLabels();
            navSyncGuard = true;
            try {
                arborChoiceCombo.removeAllItems();
                for (String s : labels) arborChoiceCombo.addItem(s);
                final boolean single = labels.size() <= 1;
                sortArborsButton.setEnabled(!single);
                showAllArborsButton.setEnabled(!single);
                arborChoiceCombo.setEnabled(!single);
                hideOthersButton.setEnabled(!single);
                if (arborChoice != null && labels.contains(arborChoice)) {
                    arborChoiceCombo.setSelectedItem(arborChoice);
                } else if (!labels.isEmpty()) {
                    arborChoiceCombo.setSelectedIndex(0);
                    arborChoice = labels.getFirst();
                } else {
                    arborChoice = null;
                    arborChoiceCombo.setSelectedIndex(-1);
                }
            } finally {
                navSyncGuard = false;
            }
        }

        private List<String> getAllTreeLabels() {
            return getTreeLabels(getPathAndFillManager().getPathsFiltered());
        }

        private List<String> getTreeLabels(final Collection<Path> paths) {
            return paths.stream()
                    .filter(Path::isPrimary)
                    .map(Path::getTreeLabel)
                    .filter(Objects::nonNull)
                    .distinct()
                    .sorted(String.CASE_INSENSITIVE_ORDER)
                    .toList();
        }

        /** Expand the tree and scroll to the first occurrence of the given arbor label. */
        private void expandAndRevealTree(final String label) {
            if (label == null) return;
            //GuiUtils.Trees.expandAllNodes(tree);
            for (int row = 0; row < tree.getRowCount(); row++) {
                final TreePath tp = tree.getPathForRow(row);
                if (tp == null) continue;
                final Object uo = ((DefaultMutableTreeNode) tp.getLastPathComponent()).getUserObject();
                if (uo instanceof Path p && label.equals(p.getTreeLabel())) {
                    tree.scrollRowToVisible(row);
                    break;
                }
            }
        }

        /**
         * Show only the chosen arbor (in both the JTree and every tracing viewer - classic canvas,
         * legacy 3D viewer, and Bdv/Bvv, via {@link SNT#setIsolatedTreeID(int)}) or restore the full
         * list/display.
         */
        private void applyHideOthers(final boolean hide) {
            applyHideOthers(hide, true);
        }

        /**
         * @param zoom whether to fly/zoom the active viewers to the isolated arbor's bounding box.
         *        {@code false} for an implicit retarget (e.g. following a keystroke pick into a
         *        neighboring arbor) where reframing the view would fight the user's own panning
         */
        private void applyHideOthers(final boolean hide, final boolean zoom) {
            if (fullTreeModel == null || arborChoice == null) return;

            // 1) Remember the current selection so we can restore it after swapping models
            final List<Path> prevSelection = getSelectedPaths(false);
            // Swapping the JTree's model below clears its selection as a side effect and fires a synchronous
            // TreeSelectionEvent - which would otherwise reentrantly run valueChanged() -> selectionModelChanged() ->
            // pathAndFillManager.setSelected() with a transient empty selection, *before* isolatedTreeID has even been
            // updated a few lines down. That stray broadcast is harmless on its own (selectionModelChanged() just
            // re-pins arborChoice), but it is wasted work that can interleave with an in-flight caller (e.g. a
            // G/Shift+G  pick already mid-dispatch via PathManagerUI#setSelectedPaths) in ways that are hard to  reason
            // about. Suppress it for the duration of this swap, matching the enableUIupdates convention this class and
            // PathAndFillManager already use around bulk model mutations
            final boolean existingEnableUIupdates = pathAndFillManager.enableUIupdates;
            pathAndFillManager.enableUIupdates = false;
            try {
                // 2) Apply model
                if (hide) {
                    final Path[] primaryPaths = pathAndFillManager.getPathsStructured();
                    tree.setModel(new HelpfulTreeModel(primaryPaths, arborChoice));
                    sortArborsButton.setEnabled(false);
                    // Mirror the JTree's own filtering in the tracing viewers: getTree(String) returns
                    // null if arborChoice no longer matches any tree (e.g. deleted between UI updates),
                    // in which case clearing isolation is the safer fallback over isolating a stale ID
                    final Tree isolatedTree = pathAndFillManager.getTree(arborChoice);
                    plugin.setIsolatedTreeID((isolatedTree != null) ? isolatedTree.getTreeID() : -1);
                    if (zoom && isolatedTree != null) zoomToBoundingBox(isolatedTree.list()); // zoom to selected choice
                } else {
                    hideOthersButton.setSelected(false); // ensure sync
                    tree.setModel(fullTreeModel); // will call reload
                    sortArborsButton.setEnabled(true);
                    plugin.clearIsolatedTreeID();
                }
                GuiUtils.Trees.expandAllNodes(tree);
                // 3) Restore selection if that exists in the new model
                if (prevSelection != null && !prevSelection.isEmpty()) {
                    final List<Path> toRestore = hide
                            ? prevSelection.stream()
                            .filter(p -> arborChoice.equals(p.getTreeLabel()))
                            .collect(Collectors.toList())
                            : prevSelection;

                    if (!toRestore.isEmpty()) {
                        tree.setSelectedPaths(toRestore);
                    }
                }
            } finally {
                pathAndFillManager.enableUIupdates = existingEnableUIupdates;
            }
        }

        /** Programmatically select an arbor label in the combobox without triggering listeners. */
        private void selectArborInTop(final String label) {
            navSyncGuard = true;
            try {
                arborChoiceCombo.setSelectedItem(label);
                arborChoice = label;
            } finally {
                navSyncGuard = false;
            }
        }

        void selectionModelChanged(final Collection<Path> selectedPaths) {
            // Reflect a coherent, single-arbor selection
            final Set<String> selectedLabels = selectedPaths.stream()
                    .map(Path::getTreeLabel)
                    .collect(Collectors.toSet());

            if (selectedLabels.size() == 1) {
                selectArborInTop(selectedLabels.iterator().next());
                return;
            }

            // If the list is filtered, keep the top choice pinned even if the user clicks empty space
            if (hideOthersButton.isSelected() && arborChoice != null) {
                selectArborInTop(arborChoice);
            } else if (arborChoiceCombo != null) {
                navSyncGuard = true;
                try {
                    arborChoiceCombo.setSelectedIndex(-1); // only when not filtered
                } finally {
                    navSyncGuard = false;
                }
            }
        }

        @Override
        public void setVisible(final boolean b) {
            super.setVisible(b);
            if (!b && fullTreeModel != null) restoreFullModelState();
            plugin.getPrefs().set("navBar", b);
        }

    }

    private class ProofReadingTagsToolBar extends JToolBar {

        final Map<String, Color> tagsMap;
        final JCheckBoxMenuItem toggleMenuItem;
        SNTChart ringChart;

        ProofReadingTagsToolBar() {
            super("Proofreading Tags", HORIZONTAL);
            setFocusable(false);
            setFloatable(true);
            final boolean isVisible = plugin.getPrefs().getBoolean("proofReadBar", true);
            toggleMenuItem = new JCheckBoxMenuItem("Proofreading Toolbar", isVisible);
            toggleMenuItem.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.GLASSES));
            toggleMenuItem.addItemListener(e -> {
                super.setVisible(toggleMenuItem.isSelected());
                plugin.getPrefs().set("proofReadBar", toggleMenuItem.isSelected());
            });
            tagsMap = new TreeMap<>();
            initializeTagColors();
            rebuildToolbar();
            setVisible(isVisible);
        }

        private void initializeTagColors() {
            // Load colors from preferences or use defaults
            tagsMap.put("active", loadTagColor("active", "B7E3F2"));
            tagsMap.put("complete", loadTagColor("complete", "C1E561"));
            tagsMap.put("partial", loadTagColor("partial", "FFF8BF"));
            tagsMap.put("unsure", loadTagColor("unsure", "FFDF9E"));
            tagsMap.put("wrong", loadTagColor("wrong", "EBB8BC"));
        }

        private Color loadTagColor(final String tagName, final String defaultTagColor) {
            final String key = "proofReadTag." + tagName;
            return SNTColor.fromHex(plugin.getPrefs().get(key, defaultTagColor));
        }

        private void saveTagColor(final String tagName, final Color tagColor ) {
            final String key = "proofReadTag." + tagName;
            plugin.getPrefs().set(key, (tagColor == null) ? null : SNTColor.colorToString(tagColor)); // setting to null removes pref
        }

        private void rebuildToolbar() {
            removeAll();
            add(summaryButton());
            addSeparator();
            tagsMap.forEach((name, color) -> add(tagButton(name, color)));
            add(clearButton());
            addExtras();
            revalidate();
            repaint();
        }

        @Override
        public void setVisible(boolean aFlag) {
            toggleMenuItem.setSelected(aFlag);
            super.setVisible(aFlag);
        }

        JCheckBoxMenuItem getToggleMenuItem() {
            return toggleMenuItem;
        }

        void addExtras() {
            final JPopupMenu popupMenu = new JPopupMenu();
            final JMenuItem customizeItem = new JMenuItem("Change Tag Colors...", IconFactory.menuIcon(IconFactory.GLYPH.EYE_DROPPER));
            customizeItem.addActionListener(e -> showColorCustomizationDialog());
            popupMenu.add(customizeItem);
            final JMenuItem hideItem = new JMenuItem("Hide " + getName(), IconFactory.menuIcon('\uf070', true));
            hideItem.addActionListener(e -> setVisible(false));
            popupMenu.add(hideItem);
            popupMenu.addSeparator();
            popupMenu.add(GuiUtils.MenuItems.openHelpURL("Help on Proofreading Tags", "https://imagej.net/plugins/snt/manual#tag-"));
            add(Box.createHorizontalGlue());
            add(GuiUtils.Buttons.OptionsButton(IconFactory.GLYPH.SLIDERS, 1f, popupMenu));
        }

        private void showColorCustomizationDialog() {
            // Create the panel with color chooser buttons
            final JPanel panel = new JPanel(new GridBagLayout());
            final GridBagConstraints c = GuiUtils.defaultGbc();
            c.anchor = GridBagConstraints.CENTER;
            // Stretch every button to the width of the widest one in the column
            c.fill = GridBagConstraints.HORIZONTAL;
            // Create color selection components for each tag
            c.insets = new Insets(0, 0, 5, 0);
            final Map<String, ColorChooserButton> colorButtons = new HashMap<>();
            tagsMap.forEach( (tagName, color) -> {
                final ColorChooserButton colorButton = new ColorChooserButton(color, capitalized(tagName)
                , 1f, ColorChooserButton.RIGHT);
                // Pin the icon+label to the left edge so swatches stay aligned in a
                // column once the buttons are stretched to a common width
                colorButton.setHorizontalAlignment(SwingConstants.LEFT);
                GuiUtils.Buttons.makeRoundRect(colorButton);
                panel.add(colorButton, c);
                colorButtons.put(tagName, colorButton);
                c.gridy++;
            });
            // Add reset button
            c.insets.top += 10;
            final JButton resetButton = new JButton("Reset to Defaults", IconFactory.buttonIcon(IconFactory.GLYPH.UNDO, .9f));
            resetButton.setHorizontalAlignment(SwingConstants.LEFT);
            GuiUtils.Buttons.makeBorderless(resetButton);
            resetButton.addActionListener(e -> {
                tagsMap.keySet().forEach( tagName -> saveTagColor(tagName, null));
                tagsMap.clear();
                initializeTagColors();
                colorButtons.forEach( (tagName, button) -> button.setSelectedColor(tagsMap.get(tagName), true));
            });
            panel.add(resetButton, c);

            // Show the option pane
            final int result = JOptionPane.showConfirmDialog(PathManagerUI.this,
                    panel, "Proofreading Tags", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);

            // save the new colors if user pressed OK
            if (result == JOptionPane.OK_OPTION) {
                colorButtons.forEach( (tagName, button) -> {
                    final Color selectedColor = button.getSelectedColor();
                    if (selectedColor != null) {
                        tagsMap.put(tagName, selectedColor);
                        saveTagColor(tagName, selectedColor);
                    }
                });
                rebuildToolbar();
            }
        }

        JButton summaryButton() {
            final JButton sButton = GuiUtils.Buttons.toolbarButton(IconFactory.GLYPH.CHART_PIE, new Color(0xF8F8F8), .9f);
            sButton.setToolTipText("Summarizes applied tags in a donut chart");
            sButton.setBackground(new Color(0x8F8F8F));
            sButton.addActionListener(e -> summarizeTags());
            return sButton;
        }

        JButton clearButton() {
            final JButton clearButton = GuiUtils.Buttons.toolbarButton(" None ");
            clearButton.setBackground(new Color(0x5D5D5D));
            clearButton.setForeground(Color.WHITE);
            clearButton.addActionListener(e -> {
                final Collection<Path> selectedPaths = getSelectedPaths(true);
                if (selectedPaths.isEmpty()) {
                    guiUtils.error("There are no traced paths.");
                    return;
                }
                selectedPaths.forEach(p -> {
                    final String tags = extractTagsFromPath(p);
                    if (tags.isEmpty()) return;
                    final String cleansedTags = removePreviousTag(tags);
                    if (cleansedTags.isEmpty())
                        p.setName(removeTags(p));
                    else
                        p.setName(String.format("%s {%s}", removeTags(p), cleansedTags));
                    p.setColor((Color) null);
                });
                refreshManager(true, true, selectedPaths);
                plugin.setUnsavedChanges(true);
                if (plugin.getUI().getRecorder(false) != null)
                    plugin.getUI().getRecorder(false)
                            .recordComment(String.format("Proofreading tags removed from %d path(s)", selectedPaths.size()));
            });
            return clearButton;
        }

        String capitalized(final String string) {
            return string.substring(0, 1).toUpperCase() + string.substring(1);
        }

        JButton tagButton(final String tagName, final Color tagColor) {
            final JButton tagButton = GuiUtils.Buttons.toolbarButton(capitalized(tagName));
            tagButton.setBackground(tagColor);
            tagButton.setForeground(SNTColor.contrastColor(tagColor));
            tagButton.putClientProperty("cmdFinder-icon", IconFactory.nodeIcon(tagColor));
            tagButton.addActionListener(e -> {
                final Collection<Path> selectedPaths = getSelectedPaths(true);
                if (selectedPaths.isEmpty()) {
                    guiUtils.error("There are no traced paths.");
                    return;
                }
                selectedPaths.forEach(p -> {
                    String tags = extractTagsFromPath(p);
                    String oldTag = extractPreviousTag(tags);
                    if (oldTag == null) {
                        p.setName(String.format("%s {%s}", removeTags(p), (tags.isEmpty()) ? tagName : tags + ", " + tagName));
                    } else {
                        p.setName(String.format("%s {%s}", removeTags(p), tags.replace(oldTag, tagName)));
                    }
                    p.setColor(tagColor);
                });
                refreshManager(true, true, selectedPaths);
                plugin.setUnsavedChanges(true);
                if (plugin.getUI().getRecorder(false) != null)
                    plugin.getUI().getRecorder(false)
                            .recordComment(String.format("Proofreading tag '%s' applied to %d path(s)", tagName, selectedPaths.size()));
            });
            return tagButton;
        }

        void summarizeTags() {
            final Collection<Path> paths = pathAndFillManager.getPathsFiltered();
            if (paths.isEmpty()) {
                guiUtils.error("There are no traced paths.");
                return;
            }
            final HashMap<String, Double> dataset = new HashMap<>();
            final HashMap<String, Color> colors = new HashMap<>();
            tagsMap.forEach( (tagName, tagColor) -> {
                dataset.put(tagName, 0d);
                colors.put(tagName, tagColor);
            });
            dataset.put("none", 0d);
            colors.put("none", Color.LIGHT_GRAY);
            paths.forEach(p -> {
                final String tag = getFirstTag(p);
                if (tag != null)
                    dataset.put(tag, dataset.get(tag)+1);
                else
                    dataset.put("none", dataset.get("none")+1);
            });
            final SNTChart chart = AnalysisUtils.ringPlot(String.format("Proofreading Tags (All %d Paths)", paths.size()), dataset, colors);
            if (ringChart != null && ringChart.isVisible()) {
                ringChart.replace(chart);
                ringChart.show();
            } else {
                chart.getFrame().setLocationRelativeTo(PathManagerUI.this);
                chart.show();
                ringChart = chart;
            }
        }

        String extractPreviousTag(final String pathTags) {
            for (final String tag : tagsMap.keySet())
                if (pathTags.contains(tag)) return tag;
            return null;
        }

        String removePreviousTag(final String pathTags) {
            for (final String tag : tagsMap.keySet())
                if (pathTags.contains(tag)) {
                    String cleanedPathTags = pathTags.replace(tag, "");
                    cleanedPathTags = Arrays.stream(cleanedPathTags.split(","))
                            .filter(s -> !s.isBlank())
                            .collect(Collectors.joining(","));
                    return cleanedPathTags;
                }
            return pathTags;
        }

        String getFirstTag(final Path path) {
            final String tags = extractTagsFromPath(path);
            if (tags.isEmpty())
                return null;
            for (final String tag : tagsMap.keySet())
                if (tags.contains(tag)) return tag;
            return null;
        }
    }

    /* IDE debug method */
    public static void main(final String[] args) {
        GuiUtils.LAF.setLookAndFeel();
        final ImageJ ij = new ImageJ();
        final ImagePlus imp = new ImagePlus();
        final SNT snt = new SNT(ij.context(), imp);
        final PathManagerUI pm = new PathManagerUI(snt);
        pm.setVisible(true);
    }

}
