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
import sc.fiji.snt.Path;
import sc.fiji.snt.SNTUtils;
import sc.fiji.snt.analysis.RoiConverter;
import sc.fiji.snt.analysis.detection.AlongPathDetector;
import sc.fiji.snt.analysis.detection.Detection;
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
 * SciJava command for detecting boutons/varicosities along traced paths using
 * longitudinal radius and intensity profiles. Provides the GUI dialog for
 * {@link AlongPathDetector}.
 *
 * @author Tiago Ferreira
 * @see AlongPathDetector
 * @see PeripathDetectorCmd
 */
@Plugin(type = Command.class, label = "Detect Swellings Along Paths", initializer = "init")
public class AlongPathDetectorCmd extends CommonDynamicCmd {

    static { net.imagej.patcher.LegacyInjector.preinit(); }

    @Parameter(label = "Swelling factor", min = "1.01", max = "10.0", stepSize = "0.1",
            description = "<HTML>A path node is flagged as 'swelled' when its radius exceeds the average<br>"
                    + "of its neighbors by at least this factor. Default: 1.5")
    private double swellingFactor = 1.5;

    @Parameter(label = "No. of neighbors", min = "2", max = "100", stepSize = "2",
            description = "<HTML>Number of neighboring nodes used to compute the local average radius.<br>"
                    + "Neighbors are split evenly on each side of the node being tested.")
    private int numNeighbors = 10;

    @Parameter(label = "Min. intensity", min = "-1",
            description = "<HTML>Minimum centerline intensity for a detection to be accepted.<br>"
                    + "<b>0</b>: disable intensity filtering (radius-only detection).<br>"
                    + "<b>-1</b>: auto-threshold (midpoint brightness of image dynamic range).")
    private double minIntensity = 0;

    @Parameter(label = "Intensity channel", min = "1",
            description = "Image channel for intensity sampling (1-based index)")
    private int channel;

    @Parameter(label = "Merging distance (0 = auto)", min = "0",
            description = "<HTML>Minimum distance between detections (physical units).<br>"
                    + "Adjacent detections are merged, keeping the brightest.<br>"
                    + "Set to 0 for automatic, i.e., 2× mean radius).")
    private double mergingDistance = 0;

    @Parameter(label = "Exclude junctions/tips",
            description = "<HTML>Exclude nodes near branch points and path tips from detection.<br>"
                    + "These locations may have naturally enlarged radii and may produce false positives.")
    private boolean excludeJunctions = true;

    @Parameter(label = "Percentile clip (%)", min = "0", max = "45", required = false,
            description = "<HTML>Robustness margin for seed confidence normalization. The Nth/(100-N)th<br>"
                    + "percentile of detection scores are mapped to confidence N/100 and (1-N/100),<br>"
                    + "with outliers beyond that range clamped to [0,1]. Set to 0 for plain min-max<br>"
                    + "normalization. Ignored unless Output is set to \"" + OUTPUT_SEEDS + "\".")
    private double percentileClip = 10.0;

    private static final String OUTPUT_BOOKMARKS = "Bookmarked locations";
    private static final String OUTPUT_ROIS = "ROIs";
    public static final String OUTPUT_SEEDS = "Seed point";

    @Parameter(label = "Output", choices = {OUTPUT_ROIS, OUTPUT_BOOKMARKS, OUTPUT_SEEDS})
    private String outputChoice;

    @Parameter(label = "Paths", required = false, persist = false)
    private Collection<Path> paths;

    private static final boolean ASSIGN_TO_NEAREST_PATH = true;

    @SuppressWarnings("unused")
    private void init() {
        super.init(true);
        if (snt == null) return;
        if (paths == null || paths.isEmpty()) {
            paths = snt.getUI().getPathManager().getSelectedPaths(true);
        }
        if (noPathsError()) return;

        // If selected paths have no radii but their fitted flavors do have radii, use those instead
        paths = paths.stream()
                .map(p -> (!p.hasRadii() && p.getFitted() != null && p.getFitted().hasRadii()) ? p.getFitted() : p)
                .collect(Collectors.toList());

        channel = snt.getChannel();

        // NB: not snt.getImagePlus() != null -- that is null in Stream mode unless a materialized crop is active
        final Dataset dataset = snt.accessToValidImageData() ? snt.getDataset() : null;
        final boolean hasImage = dataset != null;

        if (hasImage) {
            // Intensity sampling below reads the image via Views.extendZero(), which silently returns 0
            // for any node/window falling outside the sampled data's bounds. While a materialized crop is
            // active, that data is just the crop's small region, so paths extending past it would be
            // biased toward "low intensity" with no indication anything was cut off
            warnIfMaterializedCropActive();
            if (dataset.getChannels() == 1) {
                resolveInput("channel");
            } else {
                final MutableModuleItem<Integer> mItem = getInfo()
                        .getMutableInput("channel", Integer.class);
                mItem.setMaximumValue((int) dataset.getChannels());
            }
        } else {
            // No image: force intensity filtering off and hide related params
            minIntensity = 0;
            final MutableModuleItem<Double> mItem = getInfo()
                    .getMutableInput("minIntensity", Double.class);
            mItem.setMinimumValue(0.0);
            mItem.setMaximumValue(0.0);
            resolveInput("channel");
        }

        final MutableModuleItem<String> outputChoiceItem = getInfo().getMutableInput("outputChoice", String.class);
        // ROI output needs a classic canvas to attach the PointRoi to; Seed output needs
        // neither a canvas nor an image (radius-only detection works without one)
        if (snt.getImagePlus() == null)
            outputChoiceItem.setChoices(List.of(OUTPUT_BOOKMARKS, OUTPUT_SEEDS));
        resolveInput("percentileClip"); // simplify prompt for now. Adopt P10 default
        percentileClip = 10d;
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

        // Short-circuit as early as possible, before running (possibly expensive) detection.
        // Seed output needs only an active SNT session (no image, no canvas); Bookmark output
        // needs a UI; anything else (including headless, which has no BookmarkManager to use
        // either) falls back to requiring a valid image for ROI output
        final boolean seedsOutput = OUTPUT_SEEDS.equals(outputChoice);
        final boolean bookmarksOutput = ui != null && OUTPUT_BOOKMARKS.equals(outputChoice);
        final boolean roiOutput = !seedsOutput && !bookmarksOutput;
        if (roiOutput && (snt == null || snt.getImagePlus() == null)) {
            error(String.format("ROI output requires a %s. Use 'Bookmarked locations' or 'Seed point' output instead.",
                    (snt != null && snt.isStreamMode() ? "materialized crop" : "valid image")));
            return;
        }
        if (seedsOutput && snt == null) {
            error("Seed output requires an active SNT session.");
            return;
        }

        // Check radii availability
        final long withRadii = paths.stream().filter(Path::hasRadii).count();
        if (withRadii == 0) {
            error("Swelling detection requires paths with fitted radii.\n"
                    + "Please fit radii first (right-click paths → Refine/Fit → Fit Radii).");
            return;
        }
        final long withoutRadii = paths.size() - withRadii;
        if (withoutRadii > 0) {
            SNTUtils.log("AlongPathDetectorCmd: " + withoutRadii + " of "
                    + paths.size() + " paths lack radii and will be skipped");
            msg(withoutRadii + " of " + paths.size()
                    + " selected paths lack radii and will be skipped.",
                    "Partial Radii");
        }

        // Resolve intensity threshold: 0 = disabled, <0 = auto, >0 = explicit
        // Treat all negative values as auto-threshold
        final boolean useIntensity = minIntensity != 0;
        final RandomAccessibleInterval<? extends RealType<?>> intensityImg;
        double resolvedMinIntensity = minIntensity;
        if (useIntensity) {
            // NB: not snt.getImagePlus() == null -- see the same note in init() above
            if (snt == null || !snt.accessToValidImageData()) {
                error("Intensity filtering requires valid image data to be loaded.");
                return;
            }
            if (minIntensity < 0) {
                // Auto-threshold: midpoint of image dynamic range
                final double min = snt.getStats().min;
                final double max = snt.getStats().max;
                resolvedMinIntensity = (max + min) / 2.0;
                SNTUtils.log("AlongPathDetectorCmd: auto-threshold = " + resolvedMinIntensity
                        + " (range " + min + "–" + max + ")");
            }
            if (snt.getChannel() == channel) {
                intensityImg = snt.getLoadedData();
            } else if (snt.getImagePlus() != null) {
                intensityImg = ImgUtils.getCtSlice3d(snt.getImagePlus(), channel, snt.getFrame());
            } else if (snt.getDataset() != null && snt.getDataset().getChannels() >= channel) {
                // Stream mode: SNT#getDataset() stacks all the sources of the viewer
                intensityImg = ImgUtils.getCtSlice(snt.getDataset(), channel - 1, snt.getFrame() - 1);
            } else {
                // Stream mode, sources could not be stacked: only the active channel's data is available
                error("Intensity filtering on a channel other than the active one (" + snt.getChannel() + ")"
                        + " requires either a materialized crop or Classic mode. Set 'Intensity channel' to "
                        + snt.getChannel() + ", or filter using radius only (Min. intensity = 0).");
                return;
            }
        } else {
            intensityImg = null;
        }

        // When intensity filtering reads from a materialized crop, extendZero() (see AlongPathDetector)
        // silently returns 0 for any node outside the crop's small world extent, which would then fail
        // the intensity threshold everywhere on a path that never actually enters the crop
        Collection<Path> pathsToProcess = paths;
        if (useIntensity && snt.isMaterializedCrop()) {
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
        final AlongPathDetector.Config cfg = new AlongPathDetector.Config()
                .swellingFactor(swellingFactor)
                .windowSize(Math.max(1, numNeighbors / 2))
                .minIntensity(resolvedMinIntensity)
                .excludeJunctions(excludeJunctions)
                .assignToNearestPath(ASSIGN_TO_NEAREST_PATH);
        if (mergingDistance > 0) {
            cfg.mergingDistance(mergingDistance);
        }
        SNTUtils.log("AlongPathDetectorCmd: " + cfg);

        // Run detection
        // Temporarily stamp each path's canvasOffset/spacing from the live session state. This is needed
        // regardless of whether intensity filtering is active: it is not just AlongPathDetector's own
        // on-skeleton sampling that depends on it, but also Detection#xyzct()/RoiConverter's world->pixel
        // conversion for bookmark/ROI output further below. Same save/apply/restore idiom as
        // SNT#makePathVolume(): bulk-added paths (addTree()/SWC import/.traces loading) never get
        // canvasOffset/spacing stamped otherwise (see PathAndFillManager#assignSpatialSettings()'s NB),
        // so they default to (0,0,0) - wrong whenever the source has a non-zero world-origin offset
        // (Stream mode). snt can be null when this command runs headless against Paths that already
        // carry their own correct canvasOffset; leave those untouched.
        final List<PointInCanvas> originalOffsets = (snt == null) ? null : new ArrayList<>(pathsToProcess.size());
        final List<ij.measure.Calibration> originalSpacings = (snt == null) ? null : new ArrayList<>(pathsToProcess.size());
        if (snt != null) {
            final PointInCanvas liveOffset = snt.getActiveCanvasPixelOffset();
            final ij.measure.Calibration liveCal = snt.getCalibration();
            for (final Path p : pathsToProcess) {
                originalOffsets.add(p.getCanvasOffset());
                originalSpacings.add(p.getCalibration());
                p.setCanvasOffset(liveOffset);
                p.setSpacing(liveCal);
            }
        }
        try {
            setStatus("Detecting swellings...");
            final List<Detection> results = AlongPathDetector.detect(pathsToProcess, intensityImg, cfg);
            setStatus(null);

            if (results.isEmpty()) {
                error("No swellings detected with current parameters.");
                return;
            }

            SNTUtils.log("Detected " + results.size() + " swellings");

            // Group results by path, resolving fitted paths back to their unfitted originals so
            // that labels and counts match PathManagerUI -- but only when that original is still
            // registered (see PathAndFillManager#isDeFactoPath(Path)); otherwise v.path is itself
            // the de facto path and redirecting would update a count nobody displays
            final Map<Path, List<Detection>> resultsByPath = results.stream()
                    .collect(Collectors.groupingBy(v ->
                        snt.getPathAndFillManager().isDeFactoPath(v.path)
                                ? v.path : v.path.getUnfitted()
                    ));

            // Update spine/varicosity counts on the (unfitted) paths
            resultsByPath.forEach((p, detections) -> p.setSpineOrVaricosityCount(
                    p.getSpineOrVaricosityCount() + detections.size()));

            if (ui != null)
                ui.getPathManager().applyDefaultTags("No. of Spine/Varicosity Markers");

            if (ui != null && OUTPUT_BOOKMARKS.equals(outputChoice)) {

                // NB: Detection#xyzct()/RoiConverter (ROI branch below) read each Path's CURRENT
                // canvasOffset/calibration to convert back to pixel space, so this must run while paths
                // are still stamped with the live offset set above - see the identical NB in
                // PeripathDetectorCmd#run()
                resultsByPath.forEach((path, detections) -> {
                    final List<double[]> locs = detections.stream()
                            .map(Detection::xyzct)
                            .collect(Collectors.toList());
                    ui.getBookmarkManager().add(path.getName() + " Swelling ", locs, path.getColor());
                });
                resetUI();
                ui.selectTab("Bookmarks");
                ui.showStatus(results.size() + " swellings added to Bookmark Manager.", true);

            } else if (OUTPUT_SEEDS.equals(outputChoice)) {

                // Unlike xyzct() (pixel space, for ROI/Bookmark output), Detection#x/y/z are already
                // real-world coordinates carried over from the source Path's own nodes, so no
                // canvasOffset/world-origin correction is needed here (contrast SomaDetectorCmd#toSeedPoint,
                // whose SomaUtils.SomaResult starts from a raw voxel index instead)
                final double[] scores = new double[results.size()];
                for (int i = 0; i < results.size(); i++) scores[i] = results.get(i).score;
                final double[] confidences = SeedConfidence.percentileClipNormalize(scores, percentileClip);
                final SeedOverlay overlay = snt.getSeedOverlay();
                // addAll() fires SeedOverlay's listeners once, not once per swelling: add() in
                // a loop let this background command thread keep mutating overlay's seed list
                // while SeedManager's EDT-deferred refresh iterated it, occasionally throwing a
                // ConcurrentModificationException (see PeripathDetectorCmd's identical fix)
                final List<SeedPoint> newSeeds = new ArrayList<>(results.size());
                for (int i = 0; i < results.size(); i++) {
                    final Detection d = results.get(i);
                    final double radius = d.path.getNodeRadius(d.nodeIndex);
                    newSeeds.add(new SeedPoint(d.x, d.y, d.z, confidences[i], radius,
                            d.path.getChannel(), d.path.getFrame(), "swelling", "along-path-detector"));
                }
                overlay.addAll(newSeeds);
                resetUI();
                if (ui != null) {
                    ui.selectTab("Seeds");
                    ui.showStatus(results.size() + " swellings added as seeds.", true);
                }

            } else {
                // imp/roiOutput already validated up front, before detection ran - see the guard at
                // the top of run()
                final ImagePlus imp = snt.getImagePlus();
                RoiManager rm = RoiManager.getInstance2();
                if (rm == null) rm = new RoiManager();
                for (final Map.Entry<Path, List<Detection>> entry : resultsByPath.entrySet()) {
                    final Path path = entry.getKey();
                    final String name = path.getName() + " (" + entry.getValue().size() + " swellings)";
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
            if (snt != null) {
                int i = 0;
                for (final Path p : pathsToProcess) {
                    p.setCanvasOffset(originalOffsets.get(i));
                    p.setSpacing(originalSpacings.get(i));
                    i++;
                }
            }
        }
    }
}
