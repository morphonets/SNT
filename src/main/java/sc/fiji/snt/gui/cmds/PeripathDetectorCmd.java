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

package sc.fiji.snt.gui.cmds;

import ij.ImagePlus;
import ij.plugin.frame.RoiManager;
import net.imagej.Dataset;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.type.numeric.RealType;
import org.scijava.command.Command;
import org.scijava.module.MutableModuleItem;
import org.scijava.plugin.Parameter;
import org.scijava.plugin.Plugin;
import org.scijava.widget.ChoiceWidget;
import sc.fiji.snt.Path;
import sc.fiji.snt.SNTUtils;
import sc.fiji.snt.analysis.RoiConverter;
import sc.fiji.snt.analysis.detection.Detection;
import sc.fiji.snt.analysis.detection.PeripathDetector;
import sc.fiji.snt.seed.SeedConfidence;
import sc.fiji.snt.seed.SeedOverlay;
import sc.fiji.snt.seed.SeedPoint;
import sc.fiji.snt.util.BoundingBox;
import sc.fiji.snt.util.ImgUtils;
import sc.fiji.snt.util.PointInCanvas;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * SciJava command for detecting varicosities/spines/puncta flanking traced paths.
 * Provides the GUI dialog for {@link PeripathDetector}.
 *
 * @author Tiago Ferreira
 */
@Plugin(type = Command.class, label = "Detect Maxima Around Paths", initializer = "init")
public class PeripathDetectorCmd extends CommonDynamicCmd {

    static { net.imagej.patcher.LegacyInjector.preinit(); } // required for _every_ class that imports ij. classes

    private static final String RADIUS_ABSOLUTE = "Absolute (physical units)";
    private static final String RADIUS_MULTIPLIER = "Multiplier of node radii";
    private static final String OUTPUT_BOOKMARKS = "Bookmarked locations";
    private static final String OUTPUT_ROIS = "ROIs";
    public static final String OUTPUT_SEEDS = "Seed point";

    @Parameter(label = "Detection channel", min = "1",
            description = "Image channel for maxima detection (1-based index)")
    private int channel;

    @Parameter(label = "Inner radius", stepSize = "0.1")
    private double innerRadiusMultiplierOrAbsolute;

    @Parameter(label = "Inner radius mode", choices = {RADIUS_ABSOLUTE, RADIUS_MULTIPLIER},
            callback = "innerRadiusModeChanged",
            style = ChoiceWidget.RADIO_BUTTON_HORIZONTAL_STYLE,
            description = "<HTML>"
                    + "<b>" + RADIUS_MULTIPLIER + "</b>:<br>"
                    + "Inner boundary as a fraction of each node's radius.<br>"
                    + "E.g., 0.5 starts searching at half the local dendrite thickness.<br>"
                    + "Use values &lt; 1 to detect maxima near the membrane edge.<br><br>"
                    + "<b>" + RADIUS_ABSOLUTE + "</b>:<br>"
                    + "Fixed inner radius in calibrated units.")
    private String innerRadiusMode;

    @Parameter(label = "Outer radius", stepSize = "0.1")
    private double outerRadiusMultiplierOrAbsolute;

    @Parameter(label = "Outer radius mode", choices = {RADIUS_ABSOLUTE, RADIUS_MULTIPLIER},
            callback = "outerRadiusModeChanged",
            style = ChoiceWidget.RADIO_BUTTON_HORIZONTAL_STYLE,
            description = "<HTML>"
                    + "<b>" + RADIUS_MULTIPLIER + "</b>:<br>"
                    + "Outer search radius as a multiple of each node's radius.<br>"
                    + "E.g., 2.0 searches up to 2× the local dendrite thickness.<br><br>"
                    + "<b>" + RADIUS_ABSOLUTE + "</b>:<br>"
                    + "Fixed outer search radius in calibrated units.")
    private String outerRadiusMode;

    @Parameter(label = "Prominence", min = "0",
            description = "Noise tolerance for maxima detection. Higher values = fewer, "
                    + "more prominent detections. In image intensity units.")
    private double prominence = 10.0;

    @Parameter(label = "Merging distance (0 = auto)", min = "0",
            description = "Minimum distance between detections (physical units). "
                    + "Nearby detections are merged, keeping the brightest. "
                    + "Set to 0 for automatic (= outer radius).")
    private double mergingDistance = 0;

    @Parameter(label = "Percentile clip (%)", min = "0", max = "45", required = false,
            description = "<HTML>Robustness margin for seed confidence normalization. The Nth/(100-N)th<br>"
                    + "percentile of detection scores are mapped to confidence N/100 and (1-N/100),<br>"
                    + "with outliers beyond that range clamped to [0,1]. Set to 0 for plain min-max<br>"
                    + "normalization. Ignored unless Output is set to \"" + OUTPUT_SEEDS + "\".")
    private double percentileClip = 10.0;

    @Parameter(label = "Output", choices = {OUTPUT_ROIS, OUTPUT_BOOKMARKS, OUTPUT_SEEDS})
    private String outputChoice;

    @Parameter(label = "Paths", required = false, persist = false)
    private Collection<Path> paths;

    // By default, reassign each detection to the nearest path when paths are close together.
    private final boolean ASSIGN_TO_NEAREST_PATH = true;


    @SuppressWarnings("unused")
    private void init() {
        super.init(true);
        if (snt == null) return;
        if (paths == null || paths.isEmpty()) {
            paths = snt.getUI().getPathManager().getSelectedPaths(true);
        }
        if (noPathsError()) return;
        // Prefer fitted paths when unfitted ones lack radii
        paths = paths.stream()
                .map(p -> (!p.hasRadii() && p.getFitted() != null && p.getFitted().hasRadii())
                        ? p.getFitted() : p)
                .collect(Collectors.toList());
        channel = snt.getChannel();
        // NB: not snt.getImagePlus() != null -- that is null in Stream mode unless a materialized crop
        // is active. snt.getDataset() already handles that case: it falls back to a Dataset built from
        // the currently-streamed data when no resident ImagePlus exists
        final Dataset dataset = snt.accessToValidImageData() ? snt.getDataset() : null;
        if (dataset != null) {
            // Maxima detection below reads the image via Views.extendZero(), which silently returns 0
            // for any node/window falling outside the sampled data's bounds. While a materialized crop is
            // active, that data is just the crop's small region, so paths extending past it would be
            // biased toward "low intensity" with no indication anything was cut off
            warnIfMaterializedCropActive();
            if (dataset.getChannels() == 1) {
                // Only 1 channel available
                resolveInput("channel");
            } else {
                // Set channel max from loaded image
                final MutableModuleItem<Integer> mItem = getInfo().getMutableInput("channel", Integer.class);
                mItem.setMaximumValue((int) dataset.getChannels());
            }
            // Pre-fill prominence from image stats if available
            final double[] stats = new double[]{snt.getStats().min, snt.getStats().max};
            prominence = (stats[1] - stats[0]) * 0.05; // 5% of dynamic range
        }
        innerRadiusModeChanged();
        outerRadiusModeChanged();

        final MutableModuleItem<String> outputChoiceItem = getInfo().getMutableInput("outputChoice", String.class);
        // ROI output needs a classic canvas to attach the PointRoi to; Seed output needs neither a
        // canvas nor an ImagePlus (detection still needs valid image data, but that is already
        // enforced unconditionally at the top of run(), regardless of output choice)
        if (snt.getImagePlus() == null)
            outputChoiceItem.setChoices(List.of(OUTPUT_BOOKMARKS, OUTPUT_SEEDS));
        resolveInput("percentileClip"); // simplify prompt for now. Adopt P10 default
        percentileClip = 10d;
    }

    @SuppressWarnings("unused")
    private void innerRadiusModeChanged() {
        final MutableModuleItem<Double> mItem = getInfo().getMutableInput("innerRadiusMultiplierOrAbsolute", Double.class);
        if (innerRadiusMode == null || RADIUS_ABSOLUTE.equals(innerRadiusMode)) {
            mItem.setMinimumValue(0.0);
        } else {
            mItem.setMinimumValue(0.0);
            mItem.setMaximumValue(1.0);
            if (innerRadiusMultiplierOrAbsolute == 0) innerRadiusMultiplierOrAbsolute = 1.0;
        }
    }

    @SuppressWarnings("unused")
    private void outerRadiusModeChanged() {
        final MutableModuleItem<Double> mItem = getInfo().getMutableInput("outerRadiusMultiplierOrAbsolute", Double.class);
        if (outerRadiusMode == null || RADIUS_ABSOLUTE.equals(outerRadiusMode)) {
            mItem.setMinimumValue(0.01);
            if (outerRadiusMultiplierOrAbsolute == 0) outerRadiusMultiplierOrAbsolute = 5d;
        } else {
            mItem.setMinimumValue(1.01);
            mItem.setMaximumValue(20d);
            if (outerRadiusMultiplierOrAbsolute == 0) outerRadiusMultiplierOrAbsolute = 2d;
        }
    }

    private boolean noPathsError() {
        if (paths == null || paths.isEmpty()) {
            error("No paths selected for analysis.");
            return true;
        }
        return false;
    }

    @Override
    public void run() {
        if (noPathsError()) return;
        // NB: not snt.getImagePlus() == null -- see the same note in init() above. Requiring only
        // accessToValidImageData() lets detection work in Stream mode for the case of the currently active channel,
        // via snt.getLoadedData() below
        if (snt == null || !snt.accessToValidImageData()) {
            error("Maxima detection requires valid image data to be loaded.");
            return;
        }

        // Short-circuit ROI output as early as possible, before running (possibly expensive)
        // detection: matches the fall-through condition of the ROI branch further below (anything
        // that isn't "Bookmarked locations"/"Seed point" picked appropriately, since headless
        // invocations have no BookmarkManager to add to either)
        final boolean seedsOutput = OUTPUT_SEEDS.equals(outputChoice);
        final boolean bookmarksOutput = ui != null && OUTPUT_BOOKMARKS.equals(outputChoice);
        final boolean roiOutput = !seedsOutput && !bookmarksOutput;
        if (roiOutput && snt.getImagePlus() == null) {
            error(String.format("ROI output requires a %s. Use 'Bookmarked locations' or 'Seed point' output instead.",
                    (snt.isStreamMode() ? "materialized crop" : "valid image")));
            return;
        }

        // Extract the detection channel
        final RandomAccessibleInterval<? extends RealType<?>> detectionImg;
        if (snt.getChannel() == channel) {
            detectionImg = snt.getLoadedData();
        } else if (snt.getImagePlus() != null) {
            detectionImg = ImgUtils.getCtSlice3d(snt.getImagePlus(), channel, snt.getFrame());
        } else if (snt.getDataset() != null && snt.getDataset().getChannels() >= channel) {
            // Stream mode: SNT#getDataset() stacks all the sources of the viewer
            detectionImg = ImgUtils.getCtSlice(snt.getDataset(), channel - 1, snt.getFrame() - 1);
        } else {
            // Stream mode, sources could not be stacked: only the active channel's data is available
            error("Detection on a channel other than the active one (" + snt.getChannel() + ")"
                    + " requires either a materialized crop or Classic mode. Set 'Detection channel' to "
                    + snt.getChannel() + ".");
            return;
        }

        // Detection always reads from detectionImg (see PeripathDetector). When a materialized crop is active,
        // extendZero()s to 0 outside the crop's small world extent. A path that never enters the crop would then
        // just report "no maxima found". See SkeletonizerCmd's use of getMaterializedCropWorldBounds()
        // pre-filter to just the paths that intersect the crop
        Collection<Path> pathsToProcess = paths;
        if (snt.isMaterializedCrop()) {
            final BoundingBox cropBounds = snt.getMaterializedCropWorldBounds();
            if (cropBounds != null) {
                pathsToProcess = paths.stream()
                        .filter(p -> p.getNodes().stream().anyMatch(cropBounds::contains))
                        .collect(Collectors.toList());
                if (pathsToProcess.isEmpty()) {
                    error("No selected paths intersect the materialized region.");
                    return;
                }
            }
        }

        // Build config
        final PeripathDetector.Config cfg = new PeripathDetector.Config()
                .prominence(prominence)
                .assignToNearestPath(ASSIGN_TO_NEAREST_PATH);
        if (RADIUS_ABSOLUTE.equals(innerRadiusMode)) {
            cfg.innerRadius(innerRadiusMultiplierOrAbsolute);
        } else {
            cfg.innerRadiusMultiplier(innerRadiusMultiplierOrAbsolute);
        }
        if (RADIUS_ABSOLUTE.equals(outerRadiusMode)) {
            cfg.outerRadius(outerRadiusMultiplierOrAbsolute);
        } else {
            cfg.outerRadiusMultiplier(outerRadiusMultiplierOrAbsolute);
        }
        if (mergingDistance > 0) {
            cfg.mergingDistance(mergingDistance);
        }
        // Sanity check: inner must be less than outer (only checkable in absolute mode)
        if (RADIUS_ABSOLUTE.equals(innerRadiusMode) && RADIUS_ABSOLUTE.equals(outerRadiusMode)
                && innerRadiusMultiplierOrAbsolute >= outerRadiusMultiplierOrAbsolute) {
            error("Inner radius must be less than outer radius.");
            return;
        }
        SNTUtils.log("PeripathDetectorCmd: " + cfg);

        // Run detection
        // Temporarily stamp each path's canvasOffset/spacing from the live session state, so
        // PeripathDetector's cross-section sampling reads the correct voxel from detectionImg. Same
        // save/apply/restore idiom as SNT#makePathVolume(): bulk-added paths (addTree()/SWC import/
        // .traces loading) never get canvasOffset/spacing stamped otherwise, and detectionImg is always
        // the CURRENTLY ACTIVE grid (getLoadedData()/getCtSlice3d()), matching
        // snt.getActiveCanvasPixelOffset() (crop-relative while a materialized crop is active)
        final List<PointInCanvas> originalOffsets = new ArrayList<>(pathsToProcess.size());
        final List<ij.measure.Calibration> originalSpacings = new ArrayList<>(pathsToProcess.size());
        final PointInCanvas liveOffset = snt.getActiveCanvasPixelOffset();
        final ij.measure.Calibration liveCal = snt.getCalibration();
        for (final Path p : pathsToProcess) {
            originalOffsets.add(p.getCanvasOffset());
            originalSpacings.add(p.getCalibration());
            p.setCanvasOffset(liveOffset);
            p.setSpacing(liveCal);
        }
        try {
            setStatus("Detecting maxima...");
            final List<Detection> results = PeripathDetector.detect(pathsToProcess, detectionImg, cfg);
            setStatus(null);

            if (results.isEmpty()) {
                error("No maxima detected with current parameters.");
                return;
            }

            SNTUtils.log("Detected " + results.size() + " maxima");

            // Group results by path, resolving fitted paths back to their unfitted originals so
            // that labels and counts match PathManagerUI -- but only when that original is still
            // registered (see PathAndFillManager#isDeFactoPath(Path)); otherwise v.path is itself
            // the de facto path and redirecting would update a count nobody displays
            final Map<Path, List<Detection>> resultsByPath = results.stream()
                    .collect(Collectors.groupingBy(v ->
                        snt.getPathAndFillManager().isDeFactoPath(v.path)
                                ? v.path : v.path.getUnfitted()
                    ));

            // Update spine/varicosity counts on paths
            resultsByPath.forEach((p, detections) -> p.setSpineOrVaricosityCount(
                    p.getSpineOrVaricosityCount() + detections.size()));

            if (ui != null)
                ui.getPathManager().applyDefaultTags("No. of Spine/Varicosity Markers");

            if (bookmarksOutput) {

                // Add to bookmark manager, tagged per path
                // NB: Detection#xyzct()/RoiConverter (ROI branch below) read each Path's CURRENT
                // canvasOffset/calibration to convert back to pixel space, so this must run while
                // paths are still stamped with the live offset set above. Restoring it beforehand
                // (see finally below) would silently shift every marker by the session's world-origin
                // offset for any bulk-loaded Path (import/.traces/demo), whose own canvasOffset
                // otherwise defaults to (0,0,0) - see PathAndFillManager#assignSpatialSettings()'s NB.
                resultsByPath.forEach((path, detections) -> {
                    final List<double[]> locs = detections.stream()
                            .map(Detection::xyzct)
                            .collect(Collectors.toList());
                    ui.getBookmarkManager().add(path.getName() + " Max. ", locs, path.getColor());
                });
                resetUI();
                ui.selectTab("Bookmarks");
                ui.showStatus(results.size() + " maxima added to Bookmark Manager.", true);

            } else if (seedsOutput) {

                // Unlike xyzct() (pixel space, for ROI/Bookmark output), Detection#x/y/z are already
                // real-world coordinates (back-projected from the sampled cross-section), so no
                // canvasOffset/world-origin correction is needed here (contrast SomaDetectorCmd#toSeedPoint,
                // whose SomaUtils.SomaResult starts from a raw voxel index instead)
                final double[] scores = new double[results.size()];
                for (int i = 0; i < results.size(); i++) scores[i] = results.get(i).score;
                final double[] confidences = SeedConfidence.percentileClipNormalize(scores, percentileClip);
                final SeedOverlay overlay = snt.getSeedOverlay();
                final List<SeedPoint> newSeeds = new ArrayList<>(results.size());
                for (int i = 0; i < results.size(); i++) {
                    final Detection d = results.get(i);
                    final double radius = d.path.getNodeRadius(d.nodeIndex);
                    // CT of the image that was scanned (not of the path): seeds detected in different
                    // channels must be distinguishable, e.g., to colocalize them
                    newSeeds.add(new SeedPoint(d.x, d.y, d.z, confidences[i], radius,
                            channel, snt.getFrame(), "maximum", "peripath-detector"));
                }
                // addAll() fires SeedOverlay's listeners once, not once per detection: with results
                // in the thousands, add() in a loop meant a full viewer-side resync (and a
                // background-thread AnnotationOverlay mutation racing the PainterThread's render
                // pass) on every single seed
                overlay.addAll(newSeeds);
                resetUI();
                if (ui != null) {
                    ui.selectTab("Seeds");
                    ui.showStatus(results.size() + " maxima added as seeds.", true);
                }

            } else {
                // Add to ROI Manager: one grouped PointRoi per path
                // imp/roiOutput already validated up front, before detection ran - see the guard at
                // the top of run()
                final ImagePlus imp = snt.getImagePlus();
                RoiManager rm = RoiManager.getInstance2();
                if (rm == null) rm = new RoiManager();
                for (final Map.Entry<Path, List<Detection>> entry : resultsByPath.entrySet()) {
                    final Path path = entry.getKey();
                    final String name = path.getName() + " (" + entry.getValue().size() + " maxima)";
                    rm.addRoi(RoiConverter.toPointRoi(entry.getValue(), imp, name, path.getColor()));
                }
                resetUI();
                rm.runCommand("sort");
                rm.runCommand("show all");
            }
        } finally {
            setStatus(null);
            // Restore each Path's original canvasOffset/spacing only now that all output (bookmarks/
            // ROIs) has been built from the live-offset-stamped state above
            int i = 0;
            for (final Path p : pathsToProcess) {
                p.setCanvasOffset(originalOffsets.get(i));
                p.setSpacing(originalSpacings.get(i));
                i++;
            }
        }
    }
}
