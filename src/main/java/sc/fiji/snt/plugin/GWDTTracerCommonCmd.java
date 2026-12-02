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

package sc.fiji.snt.plugin;

import ij.ImagePlus;
import ij.gui.Roi;
import net.imagej.ImgPlus;
import net.imagej.axis.Axes;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.type.numeric.RealType;
import org.scijava.ItemVisibility;
import org.scijava.module.MutableModuleItem;
import org.scijava.plugin.Parameter;
import org.scijava.prefs.PrefService;
import org.scijava.widget.Button;
import org.scijava.widget.ChoiceWidget;
import org.scijava.widget.FileWidget;
import org.scijava.widget.NumberWidget;
import sc.fiji.snt.Path;
import sc.fiji.snt.PathAndFillManager;
import sc.fiji.snt.SNT;
import sc.fiji.snt.SNTUI;
import sc.fiji.snt.SNTUtils;
import sc.fiji.snt.Tree;
import sc.fiji.snt.analysis.RoiConverter;
import sc.fiji.snt.seed.SeedOverlay;
import sc.fiji.snt.seed.SeedPoint;
import sc.fiji.snt.gui.cmds.CommonDynamicCmd;
import sc.fiji.snt.gui.cmds.AutoTraceConfigDialog;
import sc.fiji.snt.tracing.auto.AbstractGWDTTracer;
import sc.fiji.snt.tracing.auto.AutoTraceConfig;
import sc.fiji.snt.tracing.auto.AutoTraceTrainer;
import sc.fiji.snt.tracing.auto.GWDTTracer;
import sc.fiji.snt.tracing.auto.GWDTTracerFactory;
import sc.fiji.snt.tracing.auto.SomaUtils;
import sc.fiji.snt.util.ImgUtils;
import sc.fiji.snt.util.PointInCanvas;
import sc.fiji.snt.util.SNTColor;
import sc.fiji.snt.util.TreeUtils;
import sc.fiji.snt.gui.GuiUtils;

import javax.swing.JDialog;
import javax.swing.SwingWorker;
import java.awt.Cursor;
import java.awt.Window;
import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Base command providing shared parameters and logic for GWDT autotracing.
 * Subclassed by {@link GWDTTracerCmd} (interactive, image already loaded) and
 * {@link GWDTTracerFileCmd} (non-interactive, file-based).
 *
 * @author Tiago Ferreira
 * @see GWDTTracerCmd
 * @see GWDTTracerFileCmd
 */
public abstract class GWDTTracerCommonCmd extends CommonDynamicCmd {

    static { net.imagej.patcher.LegacyInjector.preinit(); } // required for _every_ class that imports ij. classes

    protected static final String SOMA_AUTO = "Auto-detect soma: single tree";
    protected static final String SOMA_ROI_AUTO_EDGE = "Auto-detect soma: one tree per primary neurite";
    private static final String SOMA_ROI_EDGE = "Area ROI: one tree per primary neurite";
    private static final String SOMA_ROI_CENTROID = "ROI centroid: single tree";
    private static final String SOMA_ROI_CENTROID_WEIGHTED = "ROI weighted centroid: single tree";
    /**
     * Soma at the single selected bookmark (BDV/BVV marker, {@code M} key, in Stream mode): point only, like
     * {@link #SOMA_SEEDS}
     */
    protected static final String SOMA_BOOKMARK = "Selected bookmark/marker: single tree";

    /** Seeds-based strategy: the selected seed defines the soma location (as a point) */
    protected static final String SOMA_SEEDS = "Selected seed: single tree";


    // Image choice constants
    static final String IMG_TRACED_CHOICE = "Image being traced";
    // Score map strategy constants
    static final String SCORE_MAP_NONE = "None. Disable score mapping";
    static final String SCORE_MAP_TUBENESS = "Tubeness (default)";
    static final String SCORE_MAP_FRANGI = "Frangi";
    static final String SCORE_MAP_OTHER = "Secondary image layer";
    // After-tracing action constants
    static final String AFTER_DO_NOTHING = "Do nothing";
    private static final String AFTER_REPLACE = "Replace existing paths";
    private static final String AFTER_PROOFREAD = "Prepare for proofreading";
    private static final String AFTER_REPLACE_AND_PROOFREAD = "Replace existing paths & prepare for proofreading";

    @Parameter
    protected PrefService prefService;

    // Optional, set by callers that learn parameters beforehand (e.g., the guided auto-trace). Hidden: assigned
    // through the inputs map, and adopted in init()
    @Parameter(required = false, persist = false, visibility = ItemVisibility.INVISIBLE)
    private AutoTraceConfig learnedConfig;

    @Parameter(required = false, persist = false, visibility = ItemVisibility.MESSAGE)
    private String HEADER1 = "<HTML><b>Input Image";

    @Parameter(label = "Intensity image", required = false,
            description = "<HTML>The (non-segmented) image to trace: the active channel is used.<br>" +
                    "Should have bright foreground structures on a dark background.",
            style = ChoiceWidget.LIST_BOX_STYLE)
    protected String imgChoice;

    @Parameter(label = "Path to image(s)", required = false,
            description = "<HTML>Path to an image file or a directory of images",
            style = FileWidget.OPEN_STYLE)
    protected File imgFileChoice;

    // NB: Declared up here (widgets follow declaration order, base class first) so that it is seen without scrolling
    @Parameter(label = LEARN_LABEL, callback = "learnParametersCallback", description = LEARN_DESCRIPTION)
    private Button learnFromSelectedPathsBtn;

    @Parameter(required = false, persist = false, visibility = ItemVisibility.MESSAGE)
    private String learnFromExampleMsg = " ";

    @Parameter(required = false, persist = false, visibility = ItemVisibility.MESSAGE)
    private String HEADER2 = "<HTML>&nbsp;<b>Soma/Root Detection";

    @Parameter(required = false, label = "Soma source", callback = "somaStrategyCallback",
            choices = {SOMA_AUTO, SOMA_ROI_AUTO_EDGE, SOMA_ROI_EDGE, SOMA_ROI_CENTROID, SOMA_ROI_CENTROID_WEIGHTED,
                    SOMA_SEEDS, SOMA_BOOKMARK},
            description = "<HTML>How to determine soma/root location:<dl>" +
                    "<dt><i>" + SOMA_AUTO + "</i></dt>" +
                    "<dd>Soma detected in the image (thickest/brightest region). Ignores any ROIs, seeds and bookmarks</dd>" +
                    "<dt><i>" + SOMA_ROI_AUTO_EDGE + "</i></dt>" +
                    "<dd>Soma contour detected in the image. Separate trees for each neurite exiting it. No ROI needed</dd>" +
                    "<dt><i>" + SOMA_ROI_EDGE + "</i></dt>" +
                    "<dd>An area ROI delineates the soma. Separate trees for each neurite exiting it</dd>" +
                    "<dt><i>" + SOMA_ROI_CENTROID + "</i></dt>" +
                    "<dd>A ROI marks the soma. Single tree rooted at the ROI centroid</dd>" +
                    "<dt><i>" + SOMA_ROI_CENTROID_WEIGHTED + "</i></dt>" +
                    "<dd>As above, but at the intensity-weighted centroid of the traced soma nodes</dd>" +
                    "<dt><i>" + SOMA_SEEDS + "</i></dt>" +
                    "<dd>The selected seed (Seeds tab) marks the soma. Single tree rooted at the seed, which may " +
                    "have been detected on another channel (e.g., DAPI)</dd>" +
                    "<dt><i>" + SOMA_BOOKMARK + "</i></dt>" +
                    "<dd>The selected bookmark (Bookmarks pane) marks the soma. Single tree rooted at the bookmark</dd>" +
                    "</dl>")
    protected String somaStrategyChoice;

    // Reports on the input of the soma source chosen (see somaStrategyCallback())
    @Parameter(required = false, persist = false, visibility = ItemVisibility.MESSAGE)
    private String somaStatusMsg = " ";

    @Parameter(label = "Restrict ROI to active plane",
            description = "<HTML>ROI-based soma sources only: if checked, the ROI applies only to its Z-slice.<br>" +
                    "If unchecked, it applies to all Z-slices.")
    private boolean roiPlaneOnly;

    // Multi-soma commands only (hidden by all others, see isMultiSoma()). Declared here, and not in the multi-soma
    // base class, so that they are listed right under the strategy they belong to. Also hidden when they can be
    // set from the soma wizard (see somaWizardAvailable()): SciJava cannot toggle widgets once the prompt is shown
    @Parameter(label = "Soma threshold", min = "-1", style = "format:#.00",
            description = "<HTML>Auto-detection only: Intensity threshold for soma detection.<br>" +
                    "-1 = automatic (Otsu's method)")
    protected double somaThreshold = -1;

    @Parameter(label = "Min. soma radius", min = "0", style = "format:#.00",
            description = "<HTML>Auto-detection only: Minimum soma radius in <b>spatially calibrated</b> units.<br>" +
                    "Smaller detections are filtered out as noise.<br>" +
                    "0 = no filtering (default)")
    protected double minSomaRadius = 0;

    @Parameter(label = "Min. inter-soma distance", min = "-1", style = "format:#.00",
            description = "<HTML>Auto-detection only: Minimum distance between soma centers in <b>spatially calibrated</b> units.<br>" +
                    "Non-maximum suppression removes detections that are<br>" +
                    "too close together, keeping only the strongest.<br>" +
                    "0 = auto (2x Min. soma radius, when set) otherwise no filtering<br>" +
                    "-1 = disabled (no suppression)")
    protected double minSomaDistance = 0;

    @Parameter(required = false, persist = false, visibility = ItemVisibility.MESSAGE)
    private String HEADER3 = "<HTML><b>Neurite Detection";

    @Parameter(label = "Background threshold", min = "-1", style = "format:#.00",
            description = "<HTML>Intensity cutoff: pixels ≤ this value are background.<br>" +
                    "<b>Lower</b>: Traces more (may include noise).<br>" +
                    "<b>Higher</b>: Traces less (may miss dim neurites).<br>" +
                    "Range: [-1, image max]; Default: -1 (auto)")
    protected double backgroundThreshold = -1.00;

    @Parameter(required = false, persist = false, visibility = ItemVisibility.MESSAGE)
    private String HEADER4 = "<HTML><b>Branch Filtering and Scoring";

    @Parameter(label = "Score map filter", choices = {SCORE_MAP_NONE, SCORE_MAP_TUBENESS, SCORE_MAP_FRANGI, SCORE_MAP_OTHER},
            callback = "scoreMapFilterCallback",
            description = "<HTML>Compute a vesselness (Tubeness/Frangi) score map to prune<br>" +
                    "low-confidence segments. Expensive but effective for noisy data.<br>" +
                    "Tubeness is faster; Frangi may be more selective.<br>" +
                    "Default: Tubeness")
    protected String scoreMapFilter = SCORE_MAP_TUBENESS;

    @Parameter(label = "Min. branch score", min = "0", style = NumberWidget.SPINNER_STYLE,
            description = "<HTML>Minimum branch significance for a branch to be kept.<br>" +
                    "Measured as the sum of normalized intensities along the branch,<br>" +
                    "so brighter/longer branches score higher.<br>" +
                    "<b>Lower</b>: Keeps more short/dim branches.<br>" +
                    "<b>Higher</b>: Removes short/dim branches.<br>" +
                    "Range: [0, ∞); Default: 5.0")
    protected double lengthThreshold = 5.0;

    @Parameter(label = "Branch sensitivity", min = "0", max = "1", stepSize = "0.05",
            style = NumberWidget.SCROLL_BAR_STYLE,
            description = "<HTML>How much signal a branch needs relative to already-traced regions.<br>" +
                    "<b>Lower</b>: Keeps more branches (permissive).<br>" +
                    "<b>Higher</b>: Keeps fewer branches (strict).<br>" +
                    "Range: [0, 1]; Default: 0.3")
    private double srRatio = 0.3;

    @Parameter(label = "Overlap tolerance", min = "0", max = "1", stepSize = "0.05",
            style = NumberWidget.SCROLL_BAR_STYLE,
            description = "<HTML>How much a node can overlap existing traces before being pruned.<br>" +
                    "<b>Lower</b>: Less overlap allowed (stricter).<br>" +
                    "<b>Higher</b>: More overlap allowed (permissive).<br>" +
                    "Range: [0, 1]; Default: 0.1")
    private double sphereOverlapThreshold = 0.1;

    @Parameter(label = "Strict tip filtering",
            description = "<HTML>Remove terminal branches that overlap thicker parent structures.<br>" +
                    "<b>On</b>: Fewer spurious tips, may truncate thin neurites near large structures (e.g., the soma).<br>" +
                    "<b>Off</b>: Preserves thin branches, may include spurious tips.<br>" +
                    "Default: off")
    private boolean leafPruneEnabled;

    @Parameter(required = false, persist = false, visibility = ItemVisibility.MESSAGE)
    private String HEADER4c = "<HTML><b>Post-processing";

    @Parameter(label = "Max. branching angle (°)", min = "-1", max = "180", style = NumberWidget.SCROLL_BAR_STYLE,
            description = "<HTML>Maximum angle (degrees) for branch-point parent re-assignment.<br>" +
                    "Set to -1 to disable branch tuning.<br>" +
                    "Range: [-1, 180]; Default: 90°")
    protected double branchTuneMaxAngle = 90.0;

    @Parameter(label = "Tip extension distance (voxels)",
            description = "<HTML>Maximum distance (in voxels) for A*-based tip extension.<br>" +
                    "Extends leaf tips across gaps larger than the FM gap bridge can handle.<br>" +
                    "Set to 0 to disable. Default: 0 (disabled, experimental)")
    private double tipExtensionDistance = 0;

    // Multi-soma commands only (hidden by all others, see isMultiSoma())
    @Parameter(label = "Min. paths per cell", min = "1",
            description = "<HTML>Minimum number of paths a traced cell must have to be kept.<br>" +
                    "Cells with fewer paths (e.g., soma-only traces with no neurites)<br>" +
                    "are discarded. Default: 2")
    protected int minPathsPerCell = 2;

    @Parameter(label = "Smooth zigzags",
            description = "<HTML>Iteratively smooth out zigzag artifacts at branch junctions.<br>" +
                    "Default: on")
    private boolean zigzagRemovalEnabled = true;

    @Parameter(label = "Remove overshoots",
            description = "<HTML>Trim nodes that extend past branch points into<br>" +
                    "the parent segment.<br>" +
                    "Default: on")
    private boolean overshootRemovalEnabled = true;

    @Parameter(required = false, persist = false, visibility = ItemVisibility.MESSAGE)
    private String HEADER5 = "<HTML><b>Smoothing &amp; Resampling";

    @Parameter(label = "Smoothing window", min = "1", max = "15", stepSize = "2",
            style = NumberWidget.SCROLL_BAR_STYLE,
            description = "<HTML>Moving-average window size for path smoothing.<br>" +
                    "<b>1</b>: Disabled (no smoothing).<br>" +
                    "<b>3–15</b>: Higher = smoother curves.<br>" +
                    "Default: 5")
    private int smoothWindowSize = 5;

    @Parameter(label = "Resample interval", min = "0", max = "10", stepSize = "1",
            style = NumberWidget.SCROLL_BAR_STYLE,
            description = "<HTML>Spacing between resampled points (in voxels).<br>" +
                    "<b>0</b>: Disabled (keep original point density).<br>" +
                    "<b>1–10</b>: Higher = fewer points, smaller files.<br>" +
                    "Default: 2")
    private double resampleStep = 2.0;

    // Multi-soma commands only (hidden by all others, see isMultiSoma()). Declared here, and not in the multi-soma
    // base class, so that they are listed before the options: widgets follow declaration order, base class first
    @Parameter(required = false, persist = false, visibility = ItemVisibility.MESSAGE)
    private String HEADER_TERRITORY = "<HTML><b>Territory Control";

    @Parameter(label = "Territory reach", min = "-1", max = "1.5", stepSize = "0.1",
            style = NumberWidget.SCROLL_BAR_STYLE,
            description = "<HTML>How far each cell's tracing can extend toward its nearest neighbor,<br>" +
                    "as a fraction of the inter-soma distance.<br>" +
                    "<b>0.5</b>: Territories just touch at midpoint.<br>" +
                    "<b>&gt; 0.5</b>: Territories overlap (exclusion mask still prevents re-tracing).<br>" +
                    "<b>-1</b>: Disable territory limits (unlimited spread).<br>" +
                    "Default: 0.5")
    protected double caliperFraction = 0.5;

    @Parameter(label = "Exclusion buffer (voxels)", min = "0", max = "20", stepSize = "1",
            style = NumberWidget.SCROLL_BAR_STYLE,
            description = "<HTML>Dilation radius applied around traced regions between passes.<br>" +
                    "After tracing one soma, traced voxels are expanded by this buffer<br>" +
                    "before being excluded from subsequent runs.<br>" +
                    "<b>0</b>: No buffer (only exact traced voxels excluded).<br>" +
                    "Default: 5")
    protected int exclusionBuffer = 5;

    @Parameter(required = false, persist = false, visibility = ItemVisibility.MESSAGE)
    private String HEADER6 = "<HTML>&nbsp;<br><b>Options";

    @Parameter(label = "Connectivity", choices = {"Low", "Medium", "High"},
            style = ChoiceWidget.RADIO_BUTTON_HORIZONTAL_STYLE,
            description = "<HTML>Neighborhood connectivity for Fast Marching:<br><br>" +
                    "<b>3D images:</b><br>" +
                    "&nbsp;Low = 6-connected (face neighbors)<br>" +
                    "&nbsp;Medium = 18-connected (face + edge)<br>" +
                    "&nbsp;High = 26-connected (all neighbors)<br><br>" +
                    "<b>2D images:</b><br>" +
                    "&nbsp;Low = 4-connected (edge neighbors)<br>" +
                    "&nbsp;Medium/High = 8-connected (edge + corner)<br><br>" +
                    "Higher connectivity is more thorough but slower.<br>" +
                    "Default: Medium")
    private String connectivityChoice = "Medium";

    private static final String DEBUG_MODE_DESCRIPTION = "<HTML>Enable verbose logging to Console";

    @Parameter(label = "Debug mode", persist = false, callback = "debugModeCallback",
            description = DEBUG_MODE_DESCRIPTION)
    protected boolean debugMode;

    @Parameter(label = "After tracing",
            choices = {AFTER_DO_NOTHING, AFTER_REPLACE, AFTER_PROOFREAD, AFTER_REPLACE_AND_PROOFREAD},
            description = "<HTML>What to do after tracing completes:<dl>" +
                    "<dt><i>" + AFTER_DO_NOTHING + "</i></dt>" +
                    "<dd>Keep existing paths; add new traces alongside them</dd>" +
                    "<dt><i>" + AFTER_REPLACE + "</i></dt>" +
                    "<dd>Clear existing paths before adding new ones</dd>" +
                    "<dt><i>" + AFTER_PROOFREAD + "</i></dt>" +
                    "<dd>Keep existing paths, assign unique colors to new traces,<br>" +
                    "auto-calibrate the Curation Manager, and enable live monitoring</dd>" +
                    "<dt><i>" + AFTER_REPLACE_AND_PROOFREAD + "</i></dt>" +
                    "<dd>Replace, assign unique colors, auto-calibrate the<br>" +
                    "Curation Manager from the traced result, and enable<br>" +
                    "live monitoring for immediate proofreading</dd>" +
                    "</dl>")
    String afterTracingChoice = AFTER_DO_NOTHING;

    // NB: Widgets follow declaration order, base class first. To have the button after all the parameters of the
    // command, each concrete command declares it (see APPLY_DEFAULTS_LABEL) and calls applyDefaults() in its callback
    /** Label of the "apply defaults" button, declared by each concrete command */
    protected static final String APPLY_DEFAULTS_LABEL = "  Apply Defaults  ";
    /** Description of the "apply defaults" button */
    protected static final String APPLY_DEFAULTS_DESCRIPTION = "<HTML>Resets all fields above to their default values,<br>"
            + "including values adopted from learned parameters.";

    protected boolean abortRun;
    protected ImgPlus<?> chosenImp;
    /** Populated by auto-detection; null when ROI-based strategy is used. */
    private SomaUtils.SomaResult detectedSoma;

    @SuppressWarnings("unused")
    private void debugModeCallback() {
        SNTUtils.setDebugMode(debugMode);
    }

    /**
     * Toggles visibility of secondary-image inputs that are only relevant when
     * {@code scoreMapFilter == SCORE_MAP_OTHER}. The base implementation handles
     * any {@code secondaryImageSuffix} input declared by subclasses; subclasses
     * may override to control additional related inputs. Safe to call when the
     * input is not declared (no-op in that case).
     */
    @SuppressWarnings("unused")
    protected void scoreMapFilterCallback() {
        // getMutableInput() throws an NPE if the input is not declared
        final MutableModuleItem<String> suffixItem = (getInfo().getInput("secondaryImageSuffix") == null) ? null
                : getInfo().getMutableInput("secondaryImageSuffix", String.class);
        if (suffixItem != null) {
            suffixItem.setVisibility(SCORE_MAP_OTHER.equals(scoreMapFilter)
                    ? ItemVisibility.NORMAL : ItemVisibility.INVISIBLE);
        }
    }

    /**
     * Whether this command traces multiple cells (and thus exposes the auto-detection settings of somata)
     *
     * @return true for multi-soma commands
     */
    protected boolean isMultiSoma() {
        return false;
    }

    /**
     * Whether the soma wizard (previewing detection on the image being traced) can be offered: multi-soma commands
     * tracing an open image that is not streamed
     *
     * @return true if the wizard is available
     */
    protected boolean somaWizardAvailable() {
        return isMultiSoma() && !isFileMode() && snt != null && !snt.isStreamMode();
    }

    /** Called when the soma wizard is chosen from the setup menu. Does nothing by default */
    protected void tuneSomaCallback() {
        // no-op
    }

    /** Adds the entry of the soma wizard to the setup menu. Does nothing by default */
    protected void addSomaSetupItem(final javax.swing.JPopupMenu menu) {
        // no-op
    }

    /** Called when the source of the soma/root location changes. Reports on the input of single-cell commands */
    protected void somaStrategyCallback() {
        if (!isMultiSoma()) updateSomaSourceStatus(false); // called from a widget callback: no need to refresh
    }

    // Reports on the input of the soma source chosen (single-cell commands): ROIs, seeds or bookmarks/markers
    private void updateSomaSourceStatus(final boolean refresh) {
        if (snt == null || somaStrategyChoice == null) return;
        final String info = SNTColor.colorToString(GuiUtils.Colors.infoColor());
        final String err = SNTColor.colorToString(GuiUtils.Colors.errorColor());
        final String noun = (snt.isStreamMode()) ? "marker" : "bookmark";
        String color = info;
        final String txt;
        switch (somaStrategyChoice) {
            case SOMA_SEEDS -> {
                final SeedOverlay overlay = snt.getSeedOverlay();
                final int n = seedCandidates().size();
                final boolean selected = overlay != null && !overlay.getSelectedSeeds().isEmpty();
                if (overlay == null || overlay.isEmpty()) {
                    color = err;
                    txt = "No seeds available";
                } else if (n == 0) {
                    color = err;
                    txt = "No visible seeds (check confidence range or select a seed)";
                } else if (n > 1) {
                    color = err;
                    txt = n + " seeds " + ((selected) ? "selected" : "visible") + ": select a single seed";
                } else {
                    txt = "1 seed will be used";
                }
            }
            case SOMA_BOOKMARK -> {
                final int n = getPixelPositionsOfBookmarks(true).size();
                final int total = getPixelPositionsOfBookmarks(false).size();
                if (n == 0) {
                    color = err;
                    txt = "No " + noun + "s available";
                } else if (n > 1) {
                    color = err;
                    txt = n + " " + noun + "s " + ((n < total) ? "selected" : "available") + ": select a single one";
                } else {
                    txt = "1 " + noun + " will be used";
                }
            }
            case SOMA_ROI_EDGE -> {
                final Roi roi = getRoiFromSNT();
                if (roi == null) {
                    color = err;
                    txt = "No ROI available on the image";
                } else if (!roi.isArea()) {
                    color = err;
                    txt = "The ROI is not an area ROI";
                } else {
                    txt = "Area ROI found";
                }
            }
            case SOMA_ROI_CENTROID, SOMA_ROI_CENTROID_WEIGHTED -> {
                if (getRoiFromSNT() == null) {
                    color = err;
                    txt = "No ROI available on the image";
                } else {
                    txt = "ROI found";
                }
            }
            default -> txt = ""; // auto-detection: no notification needed
        }
        setSomaStatus("<HTML><font color='" + color + "'>" + txt + "</font>", refresh);
    }

    /**
     * Sets the message displayed under the strategy of multi-soma commands
     *
     * @param html    the message
     * @param refresh whether to refresh the prompt (not needed if called from a widget callback)
     */
    protected void setSomaStatus(final String html, final boolean refresh) {
        somaStatusMsg = html;
        if (refresh) javax.swing.SwingUtilities.invokeLater(this::refreshPrompt);
    }

    // The message widget under the setup button reports what the neurite wizard has set
    private String neuriteMsg = " ";

    private void setNeuriteMessage(final String html) {
        neuriteMsg = (html == null) ? " " : html;
        learnFromExampleMsg = neuriteMsg;
    }

    private void resolveMultiSomaInputs() {
        if (!isMultiSoma()) {
            resolveInput("HEADER_TERRITORY");
            resolveInput("caliperFraction");
            resolveInput("exclusionBuffer");
            resolveInput("minPathsPerCell");
        }
        if (isMultiSoma() && !somaWizardAvailable()) return; // settings only reachable through the prompt
        resolveInput("somaThreshold");
        resolveInput("minSomaRadius");
        resolveInput("minSomaDistance");
    }

    protected void initForImage() {
        super.init(true);
        resolveMultiSomaInputs();
        if (!snt.accessToValidImageData()) {
            noValidImgError();
            return;
        }
        warnIfMaterializedCropActive();
        resolveInput("imgFileChoice");
        final MutableModuleItem<String> imgChoiceItem = getInfo().getMutableInput("imgChoice", String.class);
        final List<String> choices = new ArrayList<>();
        choices.add(String.format("%s [C%dT%d]", IMG_TRACED_CHOICE, snt.getChannel(), snt.getFrame()));
        choices.add("Secondary image layer");
        imgChoiceItem.setChoices(choices);
        imgChoice = choices.getFirst();
        // In Stream mode there is no ij.gui.Roi support (no canvas to draw one on)
        final MutableModuleItem<String> strategyItem = getInfo().getMutableInput("somaStrategyChoice", String.class);
        if (strategyItem != null) {
            strategyItem.setLabel("Soma source");
            if (snt.isStreamMode()) {
                strategyItem.setChoices(List.of(SOMA_AUTO, SOMA_SEEDS, SOMA_BOOKMARK));
                strategyItem.setDescription("<HTML>How to determine soma/root location:<dl>" +
                        "<dt><i>" + SOMA_AUTO + "</i></dt>" +
                        "<dd>Soma detected in the image (thickest/brightest region). Ignores any seeds and markers</dd>" +
                        "<dt><i>" + SOMA_SEEDS + "</i></dt>" +
                        "<dd>The selected seed (Seeds tab) marks the soma. Single tree rooted at the seed</dd>" +
                        "<dt><i>" + SOMA_BOOKMARK + "</i></dt>" +
                        "<dd>The selected marker marks the soma. Single tree rooted at the marker</dd>" +
                        "</dl>");
            }
        }
        debugMode = SNTUtils.isDebugMode();
        readPreferences();
        if (snt.isStreamMode()) resolveInput("roiPlaneOnly"); // no ROIs
        if (strategyItem != null && !strategyItem.getChoices().contains(somaStrategyChoice))
            somaStrategyChoice = SOMA_AUTO; // e.g., choice saved by an earlier version
        if (!isMultiSoma()) updateSomaSourceStatus(false);
        if (learnedConfig != null) {
            applyConfig(learnedConfig, RECOMMENDED_ROWS::contains);
            setNeuriteMessage("<HTML><font color='" + SNTColor.colorToString(GuiUtils.Colors.infoColor())
                    + "'>Parameters were learned from example paths. Press <i>Run</i> to trace.<br>"
                    + "If results are not satisfactory, adjust the example paths, press<br>"
                    + "<i>" + (somaWizardAvailable() ? SETUP_LABEL.replace("...", "") + " &gt; Neurite Detection..."
                    : LEARN_LABEL) + "</i>, and trace again.</font>");
        } else {
            suggestLearningIfPathsExist();
        }
    }

    protected void initForFile() {
        super.init(true);
        resolveMultiSomaInputs();
        HEADER1 += "(s)";
        resolveInput("imgChoice");
        if (isMultiSoma()) HEADER2 = "<HTML>&nbsp;<b>Soma Detection"; // only the auto-detection settings remain
        else resolveInput("HEADER2");
        resolveInput("somaStrategyChoice"); // No active ROI in file mode: always auto-detect
        if (!isMultiSoma()) resolveInput("somaStatusMsg");
        resolveInput("roiPlaneOnly");
        resolveInput("debugMode"); // debug mode is always enabled to report progress to console
        resolveInput("learnFromSelectedPathsBtn"); // not offered in file mode (as before)
        resolveInput("learnFromExampleMsg");
        debugMode = SNTUtils.isDebugMode();
        readPreferences();
    }

    protected void readPreferences() {
        somaStrategyChoice = prefService.get(getClass(), "somaStrategyChoice", somaStrategyChoice);
        roiPlaneOnly = prefService.getBoolean(getClass(), "roiPlaneOnly", roiPlaneOnly);
        somaThreshold = prefService.getDouble(getClass(), "somaThreshold", somaThreshold);
        minSomaRadius = prefService.getDouble(getClass(), "minSomaRadius", minSomaRadius);
        minSomaDistance = prefService.getDouble(getClass(), "minSomaDistance", minSomaDistance);
        backgroundThreshold = prefService.getDouble(getClass(), "backgroundThreshold", backgroundThreshold);
        scoreMapFilter = prefService.get(getClass(), "scoreMapFilter", scoreMapFilter);
        lengthThreshold = prefService.getDouble(getClass(), "lengthThreshold", lengthThreshold);
        srRatio = prefService.getDouble(getClass(), "srRatio", srRatio);
        sphereOverlapThreshold = prefService.getDouble(getClass(), "sphereOverlapThreshold", sphereOverlapThreshold);
        leafPruneEnabled = prefService.getBoolean(getClass(), "leafPruneEnabled", leafPruneEnabled);
        branchTuneMaxAngle = prefService.getDouble(getClass(), "branchTuneMaxAngle", branchTuneMaxAngle);
        tipExtensionDistance = prefService.getDouble(getClass(), "tipExtensionDistance", tipExtensionDistance);
        zigzagRemovalEnabled = prefService.getBoolean(getClass(), "zigzagRemovalEnabled", zigzagRemovalEnabled);
        overshootRemovalEnabled = prefService.getBoolean(getClass(), "overshootRemovalEnabled", overshootRemovalEnabled);
        smoothWindowSize = prefService.getInt(getClass(), "smoothWindowSize", smoothWindowSize);
        resampleStep = prefService.getDouble(getClass(), "resampleStep", resampleStep);
        connectivityChoice = prefService.get(getClass(), "connectivityChoice", connectivityChoice);
        afterTracingChoice = prefService.get(getClass(), "afterTracingChoice", afterTracingChoice);
    }

    protected void savePreferences() {
        prefService.put(getClass(), "somaStrategyChoice", somaStrategyChoice);
        prefService.put(getClass(), "roiPlaneOnly", roiPlaneOnly);
        prefService.put(getClass(), "somaThreshold", somaThreshold);
        prefService.put(getClass(), "minSomaRadius", minSomaRadius);
        prefService.put(getClass(), "minSomaDistance", minSomaDistance);
        prefService.put(getClass(), "backgroundThreshold", backgroundThreshold);
        prefService.put(getClass(), "scoreMapFilter", scoreMapFilter);
        prefService.put(getClass(), "lengthThreshold", lengthThreshold);
        prefService.put(getClass(), "srRatio", srRatio);
        prefService.put(getClass(), "sphereOverlapThreshold", sphereOverlapThreshold);
        prefService.put(getClass(), "leafPruneEnabled", leafPruneEnabled);
        prefService.put(getClass(), "branchTuneMaxAngle", branchTuneMaxAngle);
        prefService.put(getClass(), "tipExtensionDistance", tipExtensionDistance);
        prefService.put(getClass(), "zigzagRemovalEnabled", zigzagRemovalEnabled);
        prefService.put(getClass(), "overshootRemovalEnabled", overshootRemovalEnabled);
        prefService.put(getClass(), "smoothWindowSize", smoothWindowSize);
        prefService.put(getClass(), "resampleStep", resampleStep);
        prefService.put(getClass(), "connectivityChoice", connectivityChoice);
        prefService.put(getClass(), "afterTracingChoice", afterTracingChoice);
    }

    @SuppressWarnings("unused")
    protected void applyDefaults() {
        somaStrategyChoice = SOMA_AUTO;
        roiPlaneOnly = false;
        somaThreshold = -1;
        minSomaRadius = 0;
        minSomaDistance = 0;
        backgroundThreshold = -1.00;
        scoreMapFilter = SCORE_MAP_TUBENESS;
        lengthThreshold = 5.0;
        srRatio = 0.3;
        sphereOverlapThreshold = 0.1;
        leafPruneEnabled = false;
        branchTuneMaxAngle = 90.0;
        tipExtensionDistance = 0;
        zigzagRemovalEnabled = true;
        overshootRemovalEnabled = true;
        smoothWindowSize = 5;
        resampleStep = 2.0;
        connectivityChoice = "Medium";
        afterTracingChoice = AFTER_DO_NOTHING;
        scoreMapFilterCallback(); // keep secondaryImageSuffix visibility in sync w/ reset scoreMapFilter
        // Learned values are gone: the window listing them would show stale 'current' values
        disposeLearnDialog();
        setNeuriteMessage(" ");
        if (learnMessage != null) learnMessage.accept(" ");
    }

    /**
     * Creates and configures a tracer from the shared GUI parameters. Returns
     * {@code null} if configuration failed (e.g., missing secondary image for
     * score map).
     *
     * @param img the image to trace
     * @return configured tracer, or null on error
     */
    protected AbstractGWDTTracer<?> createAndConfigureTracer(final ImgPlus<?> img) {
        final boolean scoreMapEnabled = !SCORE_MAP_NONE.equals(scoreMapFilter);
        final AbstractGWDTTracer<?> tracer = GWDTTracerFactory.create(img);
        tracer.setStatusListener(this::setStatus);
        tracer.setVerbose(debugMode);
        tracer.setBackgroundThreshold(backgroundThreshold);
        tracer.setMinBranchIntensityLength(lengthThreshold);
        tracer.setSrRatio(srRatio);
        tracer.setSphereOverlapThreshold(sphereOverlapThreshold);
        tracer.setLeafPruneOverlap(leafPruneEnabled ? 0.9 : 0);
        tracer.setSmoothWindowSize(smoothWindowSize);
        tracer.setResampleStep(resampleStep);
        tracer.setConnectivityType(parseConnectivity(connectivityChoice));
        tracer.setTipExtensionDistance(tipExtensionDistance);
        tracer.setZigzagRemovalEnabled(zigzagRemovalEnabled);
        tracer.setOvershootRemovalEnabled(overshootRemovalEnabled);
        tracer.setBranchTuneMaxAngle(branchTuneMaxAngle < 0 ? Double.NaN : branchTuneMaxAngle);
        tracer.setScoreMapEnabled(scoreMapEnabled);
        if (scoreMapEnabled) {
            if (!SCORE_MAP_OTHER.equals(scoreMapFilter)) {
                tracer.setScoreMapFilterType(
                        SCORE_MAP_FRANGI.equals(scoreMapFilter) ? SNT.FilterType.FRANGI : SNT.FilterType.TUBENESS);
            } else if (!configureSecondaryScoreMap(tracer)) {
                return null;
            }
        }
        return tracer;
    }

    /**
     * Hook for configuring the tracer's score map from a user-supplied secondary
     * image. Invoked only when {@code scoreMapFilter == SCORE_MAP_OTHER}.
     * <p>
     * Default implementation pulls from {@link SNT#getSecondaryData()} (the
     * secondary layer currently loaded in the GUI) and aborts the command via
     * {@link #error(String)} if none is available.
     * <p>
     * Subclasses may override to source the secondary from disk (or elsewhere)
     * and may choose to handle missing/incompatible inputs gracefully by
     * disabling score mapping ({@code tracer.setScoreMapEnabled(false)}) and
     * returning {@code true} so tracing proceeds without it.
     *
     * @param tracer the tracer being configured
     * @return {@code true} to continue (score map configured, or gracefully
     *         disabled); {@code false} to abort the command
     */
    protected boolean configureSecondaryScoreMap(final AbstractGWDTTracer<?> tracer) {
        final RandomAccessibleInterval<? extends RealType<?>> secLayer = snt.getSecondaryData();
        if (secLayer == null) {
            error("No secondary image has been defined. Please create or load one first.");
            return false;
        }
        tracer.setScoreMap(secLayer);
        return true;
    }

    protected void runCommand() {
        javax.swing.SwingUtilities.invokeLater(this::disposeLearnDialog); // no longer relevant
        try {
            chosenImp = getImgFromImgChoice();
            if (chosenImp == null || abortRun) return;

            status("Running GWDT tracing...", false);

            final AbstractGWDTTracer<?> tracer = createAndConfigureTracer(chosenImp);
            if (tracer == null) return;

            // Get ROI/marker and configure strategy
            final double[] seedPhysical;
            final String errorMsg;
            detectedSoma = null;
            if (SOMA_SEEDS.equals(somaStrategyChoice)) {
                setStatus("Reading seed...");
                detectedSoma = somaAtSeed(chosenImp);
                seedPhysical = seedPhysicalFromDetectedSoma(tracer, detectedSoma);
                errorMsg = "Could not locate the soma from the seed. Select exactly one seed (within the image) " +
                        "in the Seeds tab, or choose another soma source.";
            } else if (SOMA_BOOKMARK.equals(somaStrategyChoice)) {
                setStatus("Reading bookmark...");
                detectedSoma = somaAtMarker(chosenImp);
                seedPhysical = seedPhysicalFromDetectedSoma(tracer, detectedSoma);
                errorMsg = (snt.isStreamMode())
                        ? "Could not locate the soma from the marker. Place exactly one marker (\"M\" key) "
                        + "within the image, or choose another soma source."
                        : "Could not locate the soma from the bookmark. Select exactly one bookmark within the "
                        + "image, or choose another soma source.";
            } else {
                final int seedStrategy = parseRoiStrategy();
                if (seedStrategy == GWDTTracer.ROI_UNSET) {
                    // Auto-detect soma using full SomaUtils pipeline (EDT×intensity)
                    setStatus("Detecting soma...");
                    detectedSoma = detectSoma(chosenImp);
                    seedPhysical = seedPhysicalFromDetectedSoma(tracer, detectedSoma);
                    errorMsg = "Automated detection of soma failed. Please Pause SNT, draw a " +
                            "ROI around the soma, and re-run with a ROI-based strategy.";
                } else {
                    final Roi roi = getRoiFromSNT();
                    if (seedStrategy == GWDTTracer.ROI_EDGE && (roi == null || !roi.isArea())) {
                        errorMsg = "The chosen ROI strategy requires an area ROI but none exists.";
                        seedPhysical = null;
                    } else {
                        if (roi != null) {
                            tracer.setSomaRoi(roi, seedStrategy);
                            if (roiPlaneOnly) {
                                // Constrain ROI to the active Z-plane (or the ROI's own Z if set)
                                final int activeZ = getActiveZPosFromSNT();
                                tracer.setSomaRoiZPosition(
                                        (roi.getZPosition() > 0) ? roi.getZPosition() - 1 : Math.max(activeZ, 0));
                            } else {
                                tracer.setSomaRoiZPosition(-1); // apply to all Z-slices
                            }
                        }
                        seedPhysical = getRoiCentroid(roi, chosenImp, getActiveZPosFromSNT());
                        errorMsg = "Could not infer soma from ROI. Please provide a valid soma contour, " +
                                "or re-run with an automated detection strategy.";
                    }
                }
            }
            if (seedPhysical == null) {
                error(errorMsg);
                return;
            }

            tracer.setSeedPhysical(seedPhysical);

            // Run tracing
            final List<Tree> trees = tracer.traceTrees();
            if (trees == null || trees.isEmpty() || (trees.size() == 1 && trees.getFirst().size() < 2)) {
                error("No paths could be extracted. Check parameters and re-run.");
                return;
            }

            applyWorldOriginOffsetIfAny(trees);
            handleTracedTrees(trees);
            savePreferences();

        } catch (final java.util.concurrent.CancellationException ce) {
            // Expected outcome of user-requested cancellation (SNTUI abort/exit); not an error
            SNTUtils.log("GWDT tracing cancelled: " + ce.getMessage());
            resetUI();
        } catch (final Throwable ex) {
            SNTUtils.error(ex);
            error("An exception occurred. " + GuiUtils.consoleHint() + ".");
        } finally {
            setStatus(null);
        }
    }

    /**
     * Shifts each tree by {@code snt}'s current {@link SNT#getWorldOriginOffset() world origin
     * offset}, if any (a no-op when that offset is all-zero, which is the common case). Called
     * once, right after tracing produces valid trees and before {@link #handleTracedTrees}, so
     * that every subclass/override of {@code handleTracedTrees} (whether it loads trees into
     * {@code PathAndFillManager}, exports them to disk, or both - see {@link GWDTTracerFileCmd})
     * sees already-corrected coordinates.
     * <p>
     * The offset is only non-zero when {@code chosenImp}'s pixel data was wired in from a source
     * whose own coordinate frame is not anchored at world (0,0,0) (see
     * {@code BigDataLoaderCmd#applyFallbackCalibration}); leaving it uncorrected would produce
     * shape-correct but uniformly mispositioned trees.
     * <p>
     * Translating the node coordinates alone is only half of the correction interactive tracing
     * applies (see {@code SNT#syncActivePathCanvasState}): every Path's own {@code canvasOffset}
     * must be stamped with the matching (negative, pixel-space) counterpart too, or {@code
     * Path#getXUnscaledDouble()} and friends resolve to the wrong voxel index against whatever RAI
     * {@code chosenImp} was read from, even though the Path's own world coordinates display and
     * measure correctly. {@link SNT#getActiveCanvasPixelOffset()} (not the crop-independent
     * {@link SNT#getDefaultCanvasPixelOffset()}) is used because {@code chosenImp} itself comes
     * from {@link SNT#getLoadedDataAsImg} - the crop-local grid whenever a crop happens to be
     * materialized, the raw streamed source's grid otherwise (see {@code initForImage()}).
     *
     * @param trees the traced trees to correct in place
     */
    protected void applyWorldOriginOffsetIfAny(final List<Tree> trees) {
        final double[] originOffset = snt.getWorldOriginOffset();
        if (originOffset[0] != 0 || originOffset[1] != 0 || originOffset[2] != 0) {
            final PointInCanvas canvasOffset = snt.getActiveCanvasPixelOffset();
            trees.forEach(tree -> {
                tree.translate(originOffset[0], originOffset[1], originOffset[2]);
                tree.list().forEach(path -> path.setCanvasOffset(canvasOffset));
            });
        }
    }

    /**
     * Called after tracing completes with valid trees (already corrected for any world origin
     * offset - see {@link #applyWorldOriginOffsetIfAny}). The default implementation loads trees
     * into PathAndFillManager and optionally triggers proofreading. Subclasses (e.g.,
     * {@link GWDTTracerFileCmd}) may override to export trees to disk instead.
     *
     * @param trees the traced trees (guaranteed non-empty)
     */
    protected void handleTracedTrees(final List<Tree> trees) {
        final boolean replace = AFTER_REPLACE.equals(afterTracingChoice) || AFTER_REPLACE_AND_PROOFREAD.equals(afterTracingChoice);
        final boolean proofread = AFTER_PROOFREAD.equals(afterTracingChoice) || AFTER_REPLACE_AND_PROOFREAD.equals(afterTracingChoice);
        final PathAndFillManager pafm = sntService.getPathAndFillManager();
        if (replace) {
            pafm.clear();
        }
        // Add a soma-tagged path when auto-detection provided a full result
        if (detectedSoma != null) {
            final Path somaPath = detectedSoma.toPath(ImgUtils.getSpacing(chosenImp));
            somaPath.setCTposition(snt.getChannel(), snt.getFrame());
            pafm.addPath(somaPath, false, true);
        }
        for (final Tree tree : trees) {
            tree.assignImage(chosenImp);
            tree.list().forEach(path -> path.setCTposition(snt.getChannel(), snt.getFrame()));
            if (proofread) TreeUtils.assignUniqueColors(tree, "dim");
            pafm.addTree(tree, "GWDT");
        }
        if (trees.size() > 1) {
            ui.getPathManager().applyDefaultTags("Arbor ID");
        }
        resetUI(false, SNTUI.READY);
        if (proofread && ui != null) {
            ui.getCurationManager().calibrateFromTrees(trees);
        }
        status("Successfully traced " + trees.size() + " tree(s)", true);
    }

    // ---- Learning parameters from example paths (image-based commands) ----

    /** Label of the "learn" button, declared by each image-based command (see {@link #learnFromSelectedPaths}) */
    protected static final String LEARN_LABEL = "Learn Parameters...";
    /** Description of the "learn" button */
    protected static final String LEARN_DESCRIPTION = "<HTML>Derive tracing parameters from example paths: those currently<br>"
            + "selected in Path Manager, or reconstruction files (SWC, TRACES, etc.)<br>"
            + "dropped onto the window that opens. Radii, intensity, and branch<br>"
            + "geometry are sampled to auto-fill settings above.";

    private static boolean learnHintQueued; // only nudge once per session

    @SuppressWarnings("unused")
    private void learnParametersCallback() {
        if (somaWizardAvailable()) showSetupMenu();
        else learnFromSelectedPaths(this::setNeuriteMessage);
    }

    /** Label of the button offering the neurite and soma wizards (multi-soma commands) */
    protected static final String SETUP_LABEL = "Interactive Setup...";

    // Menu with the wizards, shown at the pointer: a SciJava button cannot hold a drop-down menu. It is built when
    // requested, so that entries can reflect the current state of the prompt
    private void showSetupMenu() {
        final JDialog prompt = findPrompt();
        if (prompt == null) {
            learnFromSelectedPaths(this::setNeuriteMessage);
            return;
        }
        final javax.swing.JPopupMenu menu = new javax.swing.JPopupMenu();
        addSomaSetupItem(menu);
        final javax.swing.JMenuItem neurites = new javax.swing.JMenuItem("Neurite Detection...");
        neurites.setToolTipText(LEARN_DESCRIPTION);
        neurites.addActionListener(e -> learnFromSelectedPaths(this::setNeuriteMessage));
        menu.add(neurites);
        javax.swing.SwingUtilities.invokeLater(() -> {
            final java.awt.PointerInfo info = java.awt.MouseInfo.getPointerInfo();
            final java.awt.Component invoker = prompt.getRootPane();
            final java.awt.Point pt = (info == null) ? new java.awt.Point(20, 20) : info.getLocation();
            if (info != null) javax.swing.SwingUtilities.convertPointFromScreen(pt, invoker);
            menu.show(invoker, pt.x, pt.y);
        });
    }

    // If there are paths to learn from, nudge the user (once per session) via the notification center
    private void suggestLearningIfPathsExist() {
        if (learnHintQueued || snt == null) return;
        final int n = snt.getPathAndFillManager().size();
        if (n == 0) return;
        learnHintQueued = true;
        GuiUtils.Notices.queueNotice(
                "<HTML>Auto-tracing settings can be learned from your existing paths.<br>"
                        + "Click here (or use the <i>" + (somaWizardAvailable() ? SETUP_LABEL : LEARN_LABEL)
                        + "</i> button in the prompt).",
                null, () -> {
                    if (findPrompt() != null) {
                        learnFromSelectedPaths(this::setNeuriteMessage);
                    } else {
                        msg(String.format("The %s prompt has meanwhile been closed. Reopen the command and use the <i>%s</i> button.",
                                getInfo().getLabel(), somaWizardAvailable() ? SETUP_LABEL : LEARN_LABEL), "Prompt Closed");
                    }
                });
    }

    private AutoTraceConfigDialog configDialog;
    private Consumer<String> learnMessage; // updates the message widget of the "learn" button

    /**
     * Closes the window listing learned parameters, if open
     */
    protected void disposeLearnDialog() {
        if (configDialog != null) configDialog.dispose();
        learnImg = null;
        learnImgFile = null;
    }

    // Updates the widgets of the prompt to reflect the current value of the fields of this command. NB: SciJava only
    // does so after the callback of a widget of the prompt. Neither the input panel (it is not a component) nor any
    // other means of refreshing it are reachable from here, so a widget callback is triggered by flipping the 'debug
    // mode' checkbox and restoring it right away (same EDT event: it is never painted in the flipped state). The
    // callback of this widget only sets SNTUtils' debug mode
    private void refreshPrompt() {
        final JDialog prompt = findPrompt();
        final javax.swing.JCheckBox box = (prompt == null) ? null
                : findCheckBox(prompt.getContentPane(), "verbose logging");
        if (box == null) return;
        final boolean value = box.isSelected();
        box.setSelected(!value);
        box.setSelected(value);
    }

    // Finds the checkbox whose tooltip contains the text
    private static javax.swing.JCheckBox findCheckBox(final java.awt.Component c, final String tooltip) {
        if (c instanceof javax.swing.JCheckBox box && box.getToolTipText() != null
                && box.getToolTipText().contains(tooltip)) return box;
        if (c instanceof java.awt.Container container) {
            for (final java.awt.Component child : container.getComponents()) {
                final javax.swing.JCheckBox box = findCheckBox(child, tooltip);
                if (box != null) return box;
            }
        }
        return null;
    }

    /**
     * Closes the prompt with the given title, if open, as if the user had canceled it, so that the command does not
     * linger as pending
     *
     * @param title the title of the prompt
     */
    protected static void closePrompt(final String title) {
        for (final Window w : Window.getWindows()) {
            if (w instanceof JDialog d && d.isVisible() && title.equals(d.getTitle())) {
                final javax.swing.AbstractButton cancel = findButton(d.getContentPane(), "Cancel");
                if (cancel != null) cancel.doClick();
                else d.dispose();
            }
        }
    }

    private static javax.swing.AbstractButton findButton(final java.awt.Container c, final String text) {
        for (final java.awt.Component child : c.getComponents()) {
            if (child instanceof javax.swing.AbstractButton b && text.equals(b.getText())) return b;
            if (child instanceof java.awt.Container cc) {
                final javax.swing.AbstractButton b = findButton(cc, text);
                if (b != null) return b;
            }
        }
        return null;
    }

    // The visible prompt of this command, or null (NB: Window titles are not unique in general, but are for prompts)
    private JDialog findPrompt() {
        final String title = getInfo().getLabel();
        for (final Window w : Window.getWindows()) {
            if (w instanceof JDialog d && d.isVisible() && d.getTitle() != null && d.getTitle().equals(title)) return d;
        }
        return null;
    }

    /**
     * Opens a window listing tracing parameters learned from example paths, from which the user can cherry-pick the
     * ones to apply to the prompt. If paths are selected in the Path Manager, they are used as the initial examples;
     * otherwise the window waits for reconstruction files to be dropped onto it or chosen with its file chooser. The
     * heavy work (loading, fitting radii, sampling intensities) runs off the EDT. To be called from the callback of
     * the "learn" button of image-based commands, which declare it together with a message widget
     *
     * @param widgetMessage receives the text to display in the message widget of the prompt
     */
    protected void learnFromSelectedPaths(final Consumer<String> widgetMessage) {
        // Widgets of the prompt only refresh after a widget callback, but messages and values are also set by the
        // learning window and by background threads: refresh the prompt explicitly
        final Consumer<String> message = msg -> {
            widgetMessage.accept(msg);
            javax.swing.SwingUtilities.invokeLater(this::refreshPrompt);
        };
        learnMessage = message;
        disposeLearnDialog();
        final AutoTraceConfigDialog.Learner learner = new AutoTraceConfigDialog.Learner() {
            @Override
            public void learnFromFiles(final List<File> files, final Consumer<AutoTraceConfig> onDone,
                                       final Consumer<String> onError) {
                learn(null, files, message, onDone, onError);
            }

            @Override
            public void learnFromSelection(final Consumer<AutoTraceConfig> onDone, final Consumer<String> onError) {
                final Collection<Path> selected = sntService.getSelectedPaths();
                if (selected == null || selected.isEmpty()) {
                    onError.accept("No paths selected in Path Manager.");
                    return;
                }
                learn(new ArrayList<>(selected), null, message, onDone, onError);
            }

            @Override
            public void learnFromAll(final Consumer<AutoTraceConfig> onDone, final Consumer<String> onError) {
                final List<Path> all = sntService.getPaths();
                if (all == null || all.isEmpty()) {
                    onError.accept("Path Manager is empty.");
                    return;
                }
                learn(new ArrayList<>(all), null, message, onDone, onError);
            }
        };
        message.accept(" ");
        configDialog = new AutoTraceConfigDialog(findPrompt(), null, currentLearnableValues(), learner);
        configDialog.setApplyCallback(cfg -> applySelectedConfig(configDialog, cfg, message));
        configDialog.setVisible(true);
        final Collection<Path> selected = sntService.getSelectedPaths();
        if (selected != null && !selected.isEmpty()) configDialog.learnFromSelection();
    }

    // Image of file-based commands, kept while the learning window is open: loading it can be slow
    private ImgPlus<?> learnImg;
    private File learnImgFile;
    private long learnImgStamp;

    private ImgPlus<?> learnImage() {
        if (isFileMode()) {
            final File f = imgFileChoice;
            if (learnImg != null && f != null && f.equals(learnImgFile) && f.lastModified() == learnImgStamp)
                return learnImg;
            learnImg = getImgFromImgChoice();
            learnImgFile = f;
            learnImgStamp = (f == null) ? 0 : f.lastModified();
            return learnImg;
        }
        return getImgFromImgChoice();
    }

    /**
     * Derives a configuration from either example paths or reconstruction files, reporting back on the EDT
     *
     * @param examples the example paths (null if files are specified)
     * @param files    the reconstruction files (ignored if examples are specified)
     */
    private void learn(final List<Path> examples, final List<File> files, final Consumer<String> message,
                       final Consumer<AutoTraceConfig> onDone, final Consumer<String> onError) {
        final ImgPlus<?> chosenImp;
        try {
            chosenImp = learnImage();
        } catch (final Exception ex) {
            learnFailed("Image could not be loaded: " + ex.getMessage(), message, onError);
            return;
        }
        if (chosenImp == null) {
            learnFailed("No valid image available.", message, onError);
            return;
        }
        @SuppressWarnings("unchecked") final RandomAccessibleInterval<? extends RealType<?>> source =
                (RandomAccessibleInterval<? extends RealType<?>>) chosenImp;
        final double[] spacing = ImgUtils.getSpacing(chosenImp);
        final boolean fromFiles = examples == null;
        final boolean live = !isFileMode() && snt != null;
        final double[] voxelOffset = live ? AutoTraceTrainer.voxelOffset(snt) : new double[3];
        final boolean streamed = live && AutoTraceTrainer.isStreamedSource(snt);

        // Loading, fitting radii and sampling intensities can take a while (many paths, lazy data): do it off the
        // EDT, so that the prompt does not freeze, and show progress
        final JDialog prompt = findPrompt();
        final Cursor previousCursor = (prompt == null) ? null : prompt.getCursor();
        if (prompt != null) prompt.setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
        message.accept(" ");
        status("Learning parameters from example paths...", false);
        new SwingWorker<AutoTraceTrainer.Result, Void>() {
            @Override
            protected AutoTraceTrainer.Result doInBackground() {
                return AutoTraceTrainer.train(source, spacing, voxelOffset, streamed, examples, files);
            }

            @Override
            protected void done() {
                try {
                    final AutoTraceTrainer.Result result = get();
                    final AutoTraceConfig config = result.config();
                    final int nPaths = result.nPaths();
                    message.accept("<HTML><font color='" + SNTColor.colorToString(GuiUtils.Colors.infoColor()) + "'>Learned from " + nPaths + " path(s)"
                            + (fromFiles ? " in the file(s). " : ".<br>")
                            + "Choose which values to adopt in the 'Auto-Trace Configuration' window.</font>");
                    status("Learned parameters from " + nPaths + " path(s)", true);
                    SNTUtils.log("AutoTraceConfig derived:\n" + config.getSummary());
                    onDone.accept(config);
                } catch (final InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    onError.accept("Interrupted.");
                } catch (final Exception ex) {
                    final Throwable cause = (ex.getCause() != null) ? ex.getCause() : ex;
                    status(null, true);
                    learnFailed("Parameters could not be learned: " + cause.getMessage(), message, onError);
                } finally {
                    if (prompt != null) prompt.setCursor(previousCursor);
                }
            }
        }.execute();
    }

    private void learnFailed(final String msg, final Consumer<String> message, final Consumer<String> onError) {
        message.accept("<HTML><font color='"+ SNTColor.colorToString(GuiUtils.Colors.errorColor()) +"'>" + msg + "</font>");
        SNTUtils.log("AutoTraceConfig error: " + msg);
        onError.accept(msg);
    }

    // Rows adopted when parameters are learned without user review. Confident ones only: the others
    // (overlap tolerance, reconnection) are heuristics that the user should opt into
    private static final Set<String> RECOMMENDED_ROWS = Set.of("backgroundThreshold", "scoreMapEnabled",
            "lengthThreshold", "branchTuneMaxAngle", "resampleStep");

    private void applySelectedConfig(final AutoTraceConfigDialog dialog, final AutoTraceConfig config,
                                     final Consumer<String> message) {
        final List<String> applied = applyConfig(config, dialog::isSelected);
        message.accept("<HTML><div WIDTH=500><font color='" + SNTColor.colorToString(GuiUtils.Colors.infoColor()) + "'>"
                + ((applied.isEmpty()) ? "No parameters applied." : "Learned: " + String.join(", ", applied) + ".")
                + "</font>");
        SNTUtils.log("AutoTraceConfig: applied selected parameters to dialog");
    }

    private List<String> applyConfig(final AutoTraceConfig config, final Predicate<String> selected) {
        final List<String> applied = new ArrayList<>();
        if (selected.test("backgroundThreshold") && !Double.isNaN(config.getBackgroundThreshold())) {
            backgroundThreshold = config.getBackgroundThreshold();
            applied.add(itemLabel("backgroundThreshold"));
        }
        if (selected.test("lengthThreshold") && !Double.isNaN(config.getMinBranchIntensityLength())) {
            lengthThreshold = config.getMinBranchIntensityLength();
            applied.add(itemLabel("lengthThreshold"));
        }
        if (selected.test("branchTuneMaxAngle") && !Double.isNaN(config.getBranchTuneMaxAngle())) {
            branchTuneMaxAngle = config.getBranchTuneMaxAngle();
            applied.add(itemLabel("branchTuneMaxAngle"));
        }
        if (selected.test("scoreMapEnabled") && config.getScoreMapScales() != null) {
            // Only enable the filter if it is off: do not replace the type (or secondary layer) already in use
            if (SCORE_MAP_NONE.equals(scoreMapFilter)) {
                scoreMapFilter = SCORE_MAP_TUBENESS;
                applied.add(itemLabel("scoreMapFilter"));
            }
        }
        if (selected.test("reconnectMaxBridgeDist") && !Double.isNaN(config.getReconnectMaxBridgeDist())) {
            tipExtensionDistance = config.getReconnectMaxBridgeDist();
            applied.add(itemLabel("tipExtensionDistance"));
        }
        if (selected.test("sphereOverlapThreshold") && !Double.isNaN(config.getSphereOverlapThreshold())) {
            sphereOverlapThreshold = config.getSphereOverlapThreshold();
            applied.add(itemLabel("sphereOverlapThreshold"));
        }
        if (selected.test("resampleStep") && !Double.isNaN(config.getResampleStep())) {
            resampleStep = config.getResampleStep();
            applied.add(itemLabel("resampleStep"));
        }
        return applied;
    }

    private String itemLabel(final String field) {
        final org.scijava.module.ModuleItem<?> item = getInfo().getInput(field);
        return (item == null || item.getLabel() == null) ? field : item.getLabel();
    }

    // Current value of the parameters that a learned configuration can set, formatted as in the dialog
    private Map<String, String> currentLearnableValues() {
        final Map<String, String> current = new LinkedHashMap<>();
        current.put("backgroundThreshold", (backgroundThreshold < 0) ? "Auto"
                : SNTUtils.formatDouble(backgroundThreshold, 2));
        current.put("lengthThreshold", SNTUtils.formatDouble(lengthThreshold, 2));
        current.put("branchTuneMaxAngle", (branchTuneMaxAngle < 0) ? "Disabled"
                : SNTUtils.formatDouble(branchTuneMaxAngle, 2) + "°");
        current.put("scoreMapEnabled", switch (scoreMapFilter) {
            case SCORE_MAP_NONE -> "None";
            case SCORE_MAP_TUBENESS -> "Tubeness";
            case SCORE_MAP_FRANGI -> "Frangi";
            default -> "Secondary layer";
        });
        current.put("sphereOverlapThreshold", SNTUtils.formatDouble(sphereOverlapThreshold, 2));
        current.put("resampleStep", (resampleStep <= 0) ? "0 (disabled)"
                : SNTUtils.formatDouble(resampleStep, 2) + " voxels");
        current.put("reconnectMaxBridgeDist", (tipExtensionDistance <= 0) ? "0 (disabled)"
                : SNTUtils.formatDouble(tipExtensionDistance, 2) + " voxels");
        return current;
    }


    protected abstract boolean isFileMode();

    protected ImgPlus<?> getImgFromImgChoice() {
        if (isCanceled() || abortRun) return null; // honor init()'s cancel
        if (!isFileMode()) snt.syncWithActiveSource(); // source may have changed since the dialog opened
        ImgPlus<?> chosenImp;
        if (isFileMode()) {
            if (!SNTUtils.fileAvailable(imgFileChoice)) {
                error("File path is invalid.");
                return null;
            }
            SNTUtils.log("Loading " + imgFileChoice.getAbsolutePath());
            chosenImp = ImgUtils.open(imgFileChoice);
            if (chosenImp == null) {
                error("Could not load image.");
                return null;
            }
            if (ImgUtils.isRGB(chosenImp) || ImgUtils.isMultiChannelRGB(chosenImp)) {
                error("RGB images are not supported. Please convert to grayscale first.");
                return null;
            }
        } else {
            final boolean secLayer = imgChoice != null && !imgChoice.startsWith(IMG_TRACED_CHOICE);
            chosenImp = snt.getLoadedDataAsImg(secLayer);
            if (chosenImp == null) {
                if (secLayer)
                    error("No secondary image has been defined. Please create or load one first.");
                else
                    noValidImgError();
                return null;
            }
        }
        return (binaryImgError(chosenImp)) ? null : chosenImp;
    }

    protected void noValidImgError() {
        error("This option requires valid image data to be loaded. " +
                "The image should have bright foreground structures on a dark background.");
    }

    private boolean binaryImgError(final ImgPlus<?> img) {
        if (ImgUtils.isBinary(img)) {
            error("Image is not an intensity image. Binary (thresholded) images can be " +
                    "parsed using the 'Auto-trace Segmented Image...' command.");
            return true;
        }
        return false;
    }

    private Roi getRoiFromSNT() {
        final ImagePlus imp = snt.getImagePlus();
        if (imp == null) return null;
        Roi roi = imp.getRoi();
        if (roi == null && imp.getOverlay() != null && imp.getOverlay().size() > 0) {
            roi = imp.getOverlay().get(0);
        }
        return roi;
    }

    private int getActiveZPosFromSNT() {
        final ImagePlus imp = snt.getImagePlus();
        return (imp == null) ? -1 : imp.getZ() - 1;
    }

    private int parseRoiStrategy() {
        if (somaStrategyChoice == null) return GWDTTracer.ROI_UNSET;
        return switch (somaStrategyChoice) {
            case SOMA_ROI_EDGE -> GWDTTracer.ROI_EDGE;
            case SOMA_ROI_CENTROID -> GWDTTracer.ROI_CENTROID;
            case SOMA_ROI_CENTROID_WEIGHTED -> GWDTTracer.ROI_CENTROID_WEIGHTED;
            // Both ROI_UNSET and ROI_AUTO_EDGE trigger auto-detection; they differ
            // in which rooting strategy is applied to the detected contour
            default -> GWDTTracer.ROI_UNSET;
        };
    }

    private double[] getRoiCentroid(final Roi roi, final ImgPlus<?> imgPlus, final int activeZ) {
        final double[] pixelCoords = RoiConverter.get2dCentroid(roi);
        if (pixelCoords == null) return null;

        final double[] spacing = ImgUtils.getSpacing(imgPlus);
        final int zDim = imgPlus.dimensionIndex(Axes.Z);
        final boolean is3D = zDim >= 0 && imgPlus.dimension(zDim) > 1;

        final double x = pixelCoords[0] * spacing[0];
        final double y = pixelCoords[1] * spacing[1];

        if (is3D) {
            final long nSlices = imgPlus.dimension(zDim);
            final int zSlice;
            if (roi.getZPosition() > 0) {
                zSlice = roi.getZPosition() - 1;
            } else if (activeZ >= 0 && activeZ < nSlices) {
                zSlice = activeZ;
            } else {
                zSlice = (int) (nSlices / 2);
            }
            return new double[]{x, y, zSlice * spacing[zDim]};
        }
        return new double[]{x, y};
    }

    /**
     * Detects the soma in the given image using EDT×intensity scoring.
     * Returns a full {@link SomaUtils.SomaResult} with center, contour,
     * radius, and mask, or {@code null} if detection fails.
     */
    private SomaUtils.SomaResult detectSoma(final ImgPlus<?> img) {
        return SomaUtils.detectSoma(img);
    }

    // The seeds that define somata: the selected ones or, if none is selected, all those visible (i.e., within the
    // confidence range of the Seeds tab). Selecting rows is thus optional: it only narrows the choice
    protected List<SeedPoint> seedCandidates() {
        final SeedOverlay overlay = (snt == null) ? null : snt.getSeedOverlay();
        if (overlay == null || overlay.isEmpty()) return new ArrayList<>();
        final Set<SeedPoint> selected = overlay.getSelectedSeeds();
        return (selected.isEmpty()) ? overlay.filtered()
                : overlay.list().stream().filter(selected::contains).toList();
    }

    /**
     * Somata at the location of seeds. Tracing only needs locations: seeds are used as they are, regardless of the
     * channel they were detected on. Seeds outside the image are skipped
     *
     * @param img   the image being traced
     * @param seeds the seeds (world coordinates)
     * @return the somata (with no contour), at most one per seed
     */
    protected List<SomaUtils.SomaResult> seedsToSomas(final ImgPlus<?> img, final List<SeedPoint> seeds) {
        // Seeds are in world coordinates: undo the offset of the data (non-zero in Stream mode) and spacing
        final double[] spacing = ImgUtils.getSpacing(img);
        final double[] offset = snt.getWorldOriginOffset();
        final boolean is3D = img.numDimensions() > 2;
        final double avgXYSpacing = (spacing[0] + spacing[1]) / 2.0;
        final List<SomaUtils.SomaResult> somas = new ArrayList<>(seeds.size());
        for (final SeedPoint seed : seeds) {
            final long x = Math.round((seed.x - offset[0]) / spacing[0]);
            final long y = Math.round((seed.y - offset[1]) / spacing[1]);
            final long z = (is3D) ? Math.round((seed.z - offset[2]) / spacing[2]) : -1;
            if (x < 0 || y < 0 || x >= img.dimension(0) || y >= img.dimension(1)
                    || (is3D && (z < 0 || z >= img.dimension(2)))) continue;
            somas.add(SomaUtils.pointSoma(x, y, (int) z, (seed.radius > 0) ? seed.radius / avgXYSpacing : 0));
        }
        return somas;
    }

    // The soma at the only seed available (null if there is none, or more than one)
    private SomaUtils.SomaResult somaAtSeed(final ImgPlus<?> img) {
        final List<SeedPoint> candidates = seedCandidates();
        if (candidates.size() != 1) return null;
        final List<SomaUtils.SomaResult> somas = seedsToSomas(img, candidates);
        return (somas.isEmpty()) ? null : somas.getFirst();
    }

    // Describes why the soma source chosen (single-cell commands) cannot be used (null if it can)
    private String singleSomaProblem() {
        if (snt == null) return null;
        if (SOMA_SEEDS.equals(somaStrategyChoice)) {
            final SeedOverlay overlay = snt.getSeedOverlay();
            if (overlay == null || overlay.isEmpty()) {
                return "This soma source requires a seed, but there are none. Create one (e.g., with "
                        + "Detect Soma(s)... and Output type: Seed point), or choose another soma source.";
            }
            final int n = seedCandidates().size();
            if (n != 1) {
                return (n == 0) ? "No seeds are visible. Check the confidence range in the Seeds tab, or select a seed."
                        : "Exactly one seed is required, but " + n + " are selected or visible. Select a single seed in "
                        + "the Seeds tab.";
            }
        } else if (SOMA_BOOKMARK.equals(somaStrategyChoice)) {
            final int n = getPixelPositionsOfBookmarks(true).size();
            if (n != 1) {
                return (n == 0)
                        ? ((snt.isStreamMode()) ? "No markers found. Place one marker (\"M\" key) over the soma."
                        : "No bookmarks found. Add one over the soma (Shift+B, or right-click on the image).")
                        : "Exactly one bookmark/marker is required, but " + n + " are selected. Select a single entry.";
            }
        }
        return null;
    }

    /**
     * Checks that the soma source chosen has valid input (e.g., that a single seed exists if seeds are the source). To
     * be called before closing the prompt: if there is a problem it is reported without closing it, so that the
     * settings are not lost
     *
     * @return true if the command can proceed
     */
    protected boolean checkStrategyInput() {
        final String problem = singleSomaProblem();
        if (problem == null) return true;
        if (ui != null) ui.error(problem);
        else msg(problem, "Invalid Soma Source");
        return false;
    }

    /**
     * The soma at the single bookmark/marker (see {@link #getPixelPositionsOfBookmarks(boolean)}), as a point: like
     * seeds, only its location is used. Requires exactly one bookmark/marker, and returns {@code null} (rather than
     * guessing, e.g. "use the first one") if zero or more than one are present, or if it lies outside the image
     *
     * @param img the image being traced
     * @return the soma, or {@code null} if there isn't exactly one bookmark/marker within the image
     */
    private SomaUtils.SomaResult somaAtMarker(final ImgPlus<?> img) {
        final List<long[]> positions = getPixelPositionsOfBookmarks(true);
        if (positions.size() != 1) return null;
        final long[] p = positions.getFirst();
        final boolean is3D = img.numDimensions() > 2;
        final long z = (is3D && p.length > 2) ? p[2] : -1;
        if (p[0] < 0 || p[1] < 0 || p[0] >= img.dimension(0) || p[1] >= img.dimension(1)
                || (is3D && (z < 0 || z >= img.dimension(2)))) return null;
        return SomaUtils.pointSoma(p[0], p[1], (int) z, 0);
    }

    /**
     * Common tail shared by the auto-detection and marker-seeded strategies: given a
     * (possibly-null) detected soma, configures {@code tracer}'s soma Roi/contour (when a contour
     * was found) and converts the soma's pixel center to a physical seed point.
     *
     * @param tracer   the tracer being configured
     * @param detected the detected soma, or {@code null} if detection failed
     * @return the physical seed point, or {@code null} if {@code detected} is {@code null}
     */
    private double[] seedPhysicalFromDetectedSoma(final AbstractGWDTTracer<?> tracer,
                                                    final SomaUtils.SomaResult detected) {
        if (detected == null) return null;
        // Use the detected contour as a soma ROI for rooting.
        // ROI_AUTO_EDGE/ROI_MARKER: one tree per neurite; ROI_UNSET: single tree at centroid
        if (detected.hasContour()) {
            final int autoRoiStrategy = (SOMA_ROI_AUTO_EDGE.equals(somaStrategyChoice))
                    ? GWDTTracer.ROI_EDGE : GWDTTracer.ROI_CENTROID;
            final Roi somaRoi = detected.createContourRoi();
            if (detected.zSlice() >= 0) somaRoi.setPosition(detected.zSlice() + 1);
            tracer.setSomaRoi(somaRoi, autoRoiStrategy);
            tracer.setSomaRoiZPosition(detected.zSlice());
        }
        // Convert center to physical coordinates for seed
        final double[] spacing = ImgUtils.getSpacing(chosenImp);
        final double[] seedPhysical = new double[spacing.length];
        final long[] center = detected.center();
        for (int d = 0; d < Math.min(center.length, spacing.length); d++) {
            seedPhysical[d] = center[d] * spacing[d];
        }
        // Handle Z for 3D images where center is 2D (from a slice)
        if (spacing.length > 2 && center.length <= 2 && detected.zSlice() >= 0) {
            seedPhysical[2] = detected.zSlice() * spacing[2];
        }
        return seedPhysical;
    }

    private int parseConnectivity(final String choice) {
        return switch (choice.toLowerCase()) {
            case "low" -> 1;
            case "high" -> 3;
            default -> 2;
        };
    }

    @Override
    public void cancel(final String reason) {
        super.cancel(reason);
        setStatus(null);
        abortRun = true;
    }

    @Override
    protected void error(final String msg) {
        getInputs().keySet().forEach(this::resolveInput);
        abortRun = true;
        super.error(msg);
        setStatus(null);
    }
}
